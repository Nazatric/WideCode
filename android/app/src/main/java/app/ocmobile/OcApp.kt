package app.ocmobile

import app.ocmobile.data.Sync
import app.ocmobile.data.BugReport
import app.ocmobile.runtime.OcUpdater
import app.ocmobile.data.I18n
import android.app.Application
import app.ocmobile.api.EventHub
import app.ocmobile.api.OpenCodeApi
import app.ocmobile.data.Brain
import app.ocmobile.data.Catalog
import app.ocmobile.data.LiveNotify
import app.ocmobile.data.PhoneBridge
import app.ocmobile.data.Devices
import app.ocmobile.data.ChatHub
import app.ocmobile.data.Memory
import app.ocmobile.data.Prefs
import app.ocmobile.data.Scheduler
import app.ocmobile.data.UsageTracker
import app.ocmobile.runtime.RuntimeController
import app.ocmobile.runtime.RuntimePaths
import app.ocmobile.widecode.network.AndroidNetworkMonitor
import app.ocmobile.widecode.network.RecoveryRuntime
import app.ocmobile.widecode.network.RecoveryWakeWorker
import app.ocmobile.widecode.recovery.RecoveryApiClient
import app.ocmobile.widecode.recovery.RecoveryBanner
import app.ocmobile.widecode.recovery.RecoveryNotificationManager
import app.ocmobile.widecode.recovery.RecoveryRepository
import app.ocmobile.widecode.recovery.SecretStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import app.ocmobile.data.Vault
import app.ocmobile.data.Extensions
import app.ocmobile.data.Updates
import kotlinx.coroutines.flow.filter

class OcApp : Application() {
    @OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
    override fun onCreate() {
        // our own toolbar over selected text (Copy / Select all / Reply / Read aloud), via LocalTextToolbar
        androidx.compose.foundation.ComposeFoundationFlags.isNewContextMenuEnabled = false
        super.onCreate()
        Graph.init(this)
    }
}

/** Single place where dependencies are wired up: the app is small, no DI framework needed. */
object Graph {
    lateinit var app: Application
    // one failed background job (a dropped connection, a file gone) shows as a toast instead of closing the app
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + kotlinx.coroutines.CoroutineExceptionHandler { _, e ->
        android.util.Log.e("WideCode", "background job failed", e)
        if (::chats.isInitialized) chats.toasts.tryEmit(e.message?.take(200) ?: "Something went wrong")
    })
    lateinit var prefs: Prefs
    /** False in UI previews, where the app never started. */
    fun isPrefsReady() = ::prefs.isInitialized
    lateinit var paths: RuntimePaths
    lateinit var runtime: RuntimeController
    lateinit var devices: Devices
    lateinit var api: OpenCodeApi
    lateinit var events: EventHub
    lateinit var chats: ChatHub
    lateinit var usage: UsageTracker
    lateinit var catalog: Catalog
    lateinit var ocUpdater: OcUpdater
    /** Android Keystore-backed secrets (the engine password, and anything else that must not sit in plaintext). */
    lateinit var secrets: SecretStore
    /** Recovery state shared by the chat stream, the notifications, and the recovery screen. */
    lateinit var recovery: RecoveryRepository
    lateinit var network: AndroidNetworkMonitor
    lateinit var recoveryNotifications: RecoveryNotificationManager

    fun init(a: Application) {
        app = a
        BugReport.beginLaunch(a)
        BugReport.recordCrashes(a)
        prefs = Prefs(a)
        I18n.lang = prefs.language
        secrets = SecretStore(a)
        recoveryNotifications = RecoveryNotificationManager(a).also { it.ensureChannels() }
        paths = RuntimePaths(a)
        devices = Devices(prefs)
        api = OpenCodeApi(prefs)
        runtime = RuntimeController(a, paths, prefs, api)
        // people who used the app before the welcome screen existed don't see it again
        if (!prefs.onboarded && paths.rootfsReady && prefs.loginSeen) prefs.onboarded = true
        // no local server on this phone: the tour waits for it, so go straight to the app and connect a computer
        if (!paths.localSupported) { prefs.onboarded = true; prefs.loginSeen = true }
        recovery = RecoveryRepository(
            RecoveryApiClient(
                baseUrl = { "http://127.0.0.1:${prefs.serverPort}" },
                password = { prefs.serverPassword },
            ),
        )
        RecoveryRuntime.repository = recovery
        network = AndroidNetworkMonitor(a).also { it.start() }
        RecoveryRuntime.connection = { network.current() }
        recovery.onRetryScheduled = { wakeAtMs ->
            val delay = (wakeAtMs - System.currentTimeMillis()).coerceAtLeast(1_000L)
            RecoveryWakeWorker.schedule(a, delay)
        }
        // Tell the engine what the radio is doing: it stops its backoff while offline and resumes on reconnect.
        scope.launch {
            network.state.collect { s -> recovery.setNetwork(s.online, s.metered) }
        }
        // Notify only for the states a person must act on, and only when the banner actually changes.
        scope.launch {
            recovery.state.distinctUntilChanged { a, b -> a.banner == b.banner }
                .collect { s ->
                    when (s.banner) {
                        RecoveryBanner.NEEDS_USER -> recoveryNotifications.notifyAuthRequired(
                            providerLabel = s.headline?.substringAfter("· ")?.trim() ?: "a provider",
                            message = s.detail,
                            sessionID = s.needsUserSession,
                        )
                        RecoveryBanner.EXHAUSTED -> recoveryNotifications.notifyExhausted(s.detail, s.resumableSessions.firstOrNull())
                        RecoveryBanner.OFFLINE_PAUSED -> recoveryNotifications.notifyPausedOffline(s.resumableSessions.firstOrNull())
                        else -> recoveryNotifications.clear()
                    }
                }
        }
        events = EventHub(api, runtime)
        chats = ChatHub(api, events, prefs)
        usage = UsageTracker(a, api, prefs, events)
        catalog = Catalog(api, prefs, events)
        events.start(scope)
        chats.start()
        catalog.start()
        // Extension events arrive when an install starts, finishes or is denied — and when the agent parks a request.
        // One refresh here keeps the Discover list and any badge built from it agreeing with the engine.
        scope.launch {
            events.events.filter { it.type.startsWith("extension.") }.collect { Extensions.refresh() }
        }
        usage.start()
        ocUpdater = OcUpdater(runtime, scope).also { it.start() }
        // One throttled look on launch: a banner if there is something newer, nothing at all if there is not.
        Updates.lookOnLaunch(scope)
        Sync.start(a)
        Scheduler.load(a)
        PhoneBridge.start()
        LiveNotify.start()
        // the server is up: connect the "phone" MCP to it (the config entry changes only when needed)
        scope.launch { runtime.state.collect { if (it is app.ocmobile.runtime.RuntimeState.Running) PhoneBridge.register() } }
        Memory.sync()
        Brain.install()
        Vault.restore()
        Vault.reconcileAccount()
        scope.launch(Dispatchers.IO) { while (true) { Vault.save(); Vault.reconcileAccount(); delay(30_000) } }
    }
}
