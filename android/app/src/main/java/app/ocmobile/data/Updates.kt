package app.ocmobile.data

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.ocmobile.Graph
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * One line on the home screen when there is something newer: the engine, the app itself, or both.
 *
 * Everything here is a question, never an action. A check runs on launch, at most every twelve hours, off the main
 * thread; the banner says what is available and offers one tap. Nothing downloads itself, nothing swaps the engine out
 * from under a chat, and a dismissal is remembered for that exact version — so the banner never comes back to nag about
 * something the person already declined.
 */
object Updates {
    /** What is newer, ready to render, or null when there is nothing to say. */
    var banner by mutableStateOf<String?>(null)
        private set

    /** The version the banner is about, so a dismissal can be recorded against it. */
    private var version: String? = null

    private const val EVERY_MS = 12 * 3600_000L

    /** The APK side: `Updater.state` is already a StateFlow, so the banner can follow it without a second fetch. */
    fun apk(): StateFlow<Updater.State> = Updater.state

    /** A check on launch: throttled, and never while a remote server is in use. */
    fun lookOnLaunch(scope: CoroutineScope) {
        val p = Graph.prefs
        if (System.currentTimeMillis() - p.updateLookedAt < EVERY_MS) return
        scope.launch {
            p.updateLookedAt = System.currentTimeMillis()
            val next = withContext(Dispatchers.IO) { runCatching { Graph.ocUpdater.look() }.getOrNull() }
            if (next != null && p.updateDismissed != next) {
                version = next
                banner = "OpenCode $next available · Update"
            }
            // The APK's own check already runs on launch; if a release is waiting, say so in the same line.
            val release = (Updater.state.value as? Updater.State.Available)?.r
            if (next == null && release != null && p.updateDismissed != release.tag) {
                version = release.tag
                banner = "WideCode ${release.tag} available · Update"
            }
        }
    }

    /** The tap. An engine update goes through the existing verified flow; an APK update through the installer. */
    fun update(ctx: android.content.Context, scope: CoroutineScope) {
        val release = (Updater.state.value as? Updater.State.Available)?.r
        if (release != null && version == release.tag) {
            Updater.install(ctx, release)
            banner = null
            return
        }
        scope.launch { runCatching { Graph.ocUpdater.check(manual = true) }; banner = null }
    }

    /** Dismissed for this version only: a newer one will ask again. */
    fun dismiss() {
        version?.let { Graph.prefs.updateDismissed = it }
        banner = null
    }
}
