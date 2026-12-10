package app.ocmobile.ui.screens

import app.ocmobile.ui.theme.screenBackdrop
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.ocmobile.BuildConfig
import app.ocmobile.Graph
import app.ocmobile.data.ConnectorSecrets
import app.ocmobile.data.Extensions
import app.ocmobile.api.OcJson
import app.ocmobile.api.str
import app.ocmobile.runtime.RuntimeState
import app.ocmobile.ui.Nav
import app.ocmobile.ui.components.Chip
import app.ocmobile.ui.components.IconBtn
import app.ocmobile.ui.components.OcDialog
import app.ocmobile.ui.components.OcSheet
import app.ocmobile.ui.components.OcSwitch
import app.ocmobile.ui.components.OcTextField
import app.ocmobile.ui.components.Pill
import app.ocmobile.ui.components.SectionLabel
import app.ocmobile.ui.components.Segmented
import app.ocmobile.ui.components.SettingsGroup
import app.ocmobile.ui.components.SettingsRow
import app.ocmobile.ui.components.SmallButton
import app.ocmobile.ui.components.Spinner
import app.ocmobile.ui.components.TopBar
import app.ocmobile.ui.components.Txt
import app.ocmobile.ui.theme.Ic
import app.ocmobile.ui.theme.Oc
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.io.File

// ---------- Connectors (MCP) ----------

/**
 * The connectors screen: MCP servers with their live state and a switch each.
 *
 * It used to be able to spin forever. Three things made that possible and all three are fixed here: the request had a
 * minute-long read timeout with nothing above it, a failure was swallowed into an empty map (which looks exactly like
 * "nothing configured"), and nothing looked at whether the engine was up at all. Now every outcome is a state with a
 * sentence, and the way out is a Retry that is always on screen.
 */
@Composable
fun ConnectorsScreen(nav: Nav) {
    val c = Oc.c
    val scope = rememberCoroutineScope()
    val runtime by Graph.runtime.state.collectAsState()
    var status by remember { mutableStateOf<JsonObject?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(false) }
    var add by remember { mutableStateOf(false) }
    // Why a switch went back to off, per connector: the row is where a person just tapped, so the reason belongs there
    // and not only in a toast that a sheet or a scroll can hide.
    var failures by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    suspend fun load() {
        if (loading) return
        loading = true
        error = null
        try {
            // A phone whose engine is still booting should say so in seconds, not hang for a minute.
            status = kotlinx.coroutines.withTimeout(8_000) { Graph.api.mcpStatus() }
        } catch (e: Exception) {
            error = when {
                e is kotlinx.coroutines.TimeoutCancellationException -> "The engine did not answer in time"
                e is java.io.IOException -> "The engine is not reachable yet"
                else -> e.message ?: "Could not read the connectors"
            }
        } finally {
            loading = false
        }
    }
    LaunchedEffect(Unit) { load() }
    Box(Modifier.fillMaxSize().screenBackdrop("MoreScreens1")) {
        Column(Modifier.fillMaxSize()) {
            TopBar("Connectors", left = { IconBtn(Ic.Back, { nav.pop() }) })
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).navigationBarsPadding().padding(bottom = 120.dp)) {
                val s = status
                if (s == null && loading) {
                    Box(Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) { Spinner(28.dp) }
                } else if (s == null) {
                    Column(Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        // Say which of the two it is: a cold engine comes back by itself, a broken one does not.
                        val starting = runtime is RuntimeState.Starting || runtime is RuntimeState.NotInstalled
                        Txt(error ?: "Could not read the connectors", size = 16.sp, color = c.danger, lineHeight = 23.sp)
                        Txt(
                            if (starting) "The local engine is still starting. This page fills in as soon as it answers."
                            else "Start the local server, or check that the engine is running.",
                            size = 15.sp, color = c.textDim, lineHeight = 21.sp,
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            SmallButton("Try again", { scope.launch { load() } }, filled = true)
                            if (runtime is RuntimeState.Stopped || runtime is RuntimeState.Crashed) {
                                SmallButton("Start the engine", { Graph.runtime.startServer() })
                            }
                        }
                    }
                } else if (s.isEmpty()) {
                    Txt("No MCP servers configured. Connectors give the agent extra tools — databases, browsers, docs.", Modifier.padding(24.dp), size = 16.sp, color = c.textDim, lineHeight = 23.sp)
                } else {
                    SettingsGroup {
                        s.forEach { (name, v) ->
                            val state = v as? JsonObject
                            val st = state?.str("status") ?: "unknown"
                            // "connecting" is on: the switch is what the user asked for, and it stays right while the
                            // handshake runs instead of flicking back and forth.
                            val on = st == "connected" || st == "connecting"
                            val why = state?.str("error")?.takeIf { it.isNotBlank() }
                            val subtitle = failures[name] ?: listOfNotNull(
                                why ?: when (st) {
                                    "connected" -> "connected"
                                    "connecting" -> "connecting…"
                                    "needs_auth" -> "needs a sign-in"
                                    "failed" -> "failed"
                                    else -> st.replace('_', ' ')
                                },
                                ConnectorSecrets.summary(name),
                            ).joinToString(" · ")
                            SettingsRow(name, subtitle = subtitle, icon = Ic.Puzzle, trailing = {
                                OcSwitch(on) { want ->
                                    // Through the extension API when the engine knows this server: that is what writes the
                                    // switch into opencode.jsonc, so "off" survives a restart instead of coming back on.
                                    scope.launch {
                                        failures = failures - name
                                        val known = Extensions.installed.value.firstOrNull { it.kind == "mcp" && it.name == name }
                                        runCatching {
                                            // The phone connector is this app's own bridge: it owns the socket and the
                                            // token, so switching it on has to prove the bridge is listening and write
                                            // the entry before the engine is asked to dial it.
                                            if (name == app.ocmobile.data.PhoneBridge.NAME) {
                                                if (want && !app.ocmobile.data.PhoneBridge.start()) {
                                                    throw IllegalStateException(
                                                        "The app's bridge could not listen on 127.0.0.1:${app.ocmobile.data.PhoneBridge.PORT}. " +
                                                            "Another app may be holding that port; close it and try again.",
                                                    )
                                                }
                                                Graph.prefs.phoneTools = want
                                                runCatching { app.ocmobile.data.PhoneBridge.register() }
                                            }
                                            if (known != null) Extensions.toggle(known.id, want)
                                            else if (want) Graph.api.mcpConnect(name) else Graph.api.mcpDisconnect(name)
                                            // A connector with saved secrets is started by handing them over again: the
                                            // engine's config does not carry them, so a plain connect would start it bare.
                                            if (want) ConnectorSecrets.connect(name)
                                            // The engine's verdict is the answer, not the absence of an exception: a
                                            // connector that fails to connect answers 200 with status "failed" and the
                                            // reason, and that is exactly what the row has to show.
                                            if (want && known != null) {
                                                val record = Extensions.installed.value.firstOrNull { it.id == known.id }
                                                val reason = record?.error ?: record?.status?.takeIf { it == "failed" }
                                                if (record?.status != null && record.status != "connected" && record.status != "connecting") {
                                                    throw IllegalStateException(reason ?: "The engine did not connect $name")
                                                }
                                            }
                                        }.onFailure {
                                            val reason = it.message?.takeIf { m -> m.isNotBlank() } ?: "Could not switch $name"
                                            failures = failures + (name to reason)
                                        }
                                        load()
                                    }
                                }
                            })
                        }
                    }
                }
            }
        }
        Box(Modifier.align(Alignment.BottomEnd).navigationBarsPadding().padding(16.dp)) { Pill("Add connector", { add = true }, icon = Ic.Plus) }
    }
    if (add) AddConnectorDialog({ add = false; scope.launch { load() } })
}

@Composable
private fun AddConnectorDialog(onDone: () -> Unit) {
    val c = Oc.c
    val scope = rememberCoroutineScope()
    var name by remember { mutableStateOf("") }
    var kind by remember { mutableStateOf("remote") }
    var target by remember { mutableStateOf("") }
    var secrets by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }

    /**
     * Validates, then adds.
     *
     * The dialog used to close on any submission and say nothing: an empty name produced a `PUT` for a server called
     * "", the engine answered something the screen never showed, and the list did not change. Every way this can fail
     * now ends in a sentence inside the dialog, and the button says what it is doing while it happens.
     */
    fun submit() {
        if (busy) return
        val server = name.trim().lowercase().replace(Regex("[^a-z0-9_-]+"), "-").trim('-')
        when {
            server.isBlank() -> { error = "Give the connector a name, for example github."; return }
            kind == "remote" && !target.trim().let { it.startsWith("http://") || it.startsWith("https://") } ->
                { error = "A remote connector needs the address of its MCP endpoint, starting with http:// or https://."; return }
            kind == "local" && target.trim().isBlank() ->
                { error = "A local connector needs the command that starts it, for example npx -y some-server."; return }
        }
        val (values, bad) = ConnectorSecrets.parse(secrets)
        if (bad.isNotEmpty()) {
            // A line that is neither KEY=VALUE nor Name: value is not guessed at, because guessing wrong hides a token
            // in a header nobody sends.
            error = "Not a KEY=VALUE line: ${bad.first()}"
            return
        }
        val cfg = if (kind == "remote") buildJsonObject { put("type", "remote"); put("url", target.trim()); put("enabled", true) }
        else buildJsonObject {
            put("type", "local"); put("enabled", true)
            putJsonArray("command") { target.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }.forEach { add(JsonPrimitive(it)) } }
        }
        busy = true
        error = null
        scope.launch {
            runCatching {
                // Two calls on purpose: the file gets the entry without the values, and the running engine gets
                // them in memory, where a connected server needs them and a copied config cannot find them.
                ConnectorSecrets.put(server, values)
                Graph.api.patchConfig(buildJsonObject { put("mcp", buildJsonObject { put(server, cfg) }) })
                Graph.api.mcpAdd(server, ConnectorSecrets.inject(server, cfg))
                // Read it back: a configuration the engine did not actually take is the failure this dialog exists to
                // report, and the list behind it is refreshed from the engine rather than from hope.
                Extensions.refresh()
                val seen = runCatching { Graph.api.mcpStatus() }.getOrNull()?.keys?.contains(server) == true
                if (!seen) throw IllegalStateException("The engine accepted the request but does not list \"$server\". Check Settings → WideCode → Local server and its log.")
            }.onSuccess { onDone() }.onFailure { error = it.message?.takeIf { m -> m.isNotBlank() } ?: "The engine did not accept it" }
            busy = false
        }
    }

    OcDialog("Add connector", { if (!busy) onDone() }, if (busy) "Adding…" else "Add", { submit() }) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            OcTextField(name, { name = it }, placeholder = "Name (e.g. github)")
            Segmented(listOf("remote" to "Remote URL", "local" to "Local command"), kind, { kind = it })
            OcTextField(target, { target = it }, placeholder = if (kind == "remote") "https://…/mcp" else "npx -y @modelcontextprotocol/server-everything", mono = true)
            OcTextField(
                secrets,
                { secrets = it },
                placeholder = if (kind == "remote") "Secrets, one per line: GITHUB_TOKEN=… or X-Api-Key: …" else "Environment, one per line: API_KEY=…",
                singleLine = false,
                minLines = 2,
                mono = true,
            )
            Txt(
                "Secrets are sealed with the phone's Keystore and handed to the engine only while the connector runs; " +
                    "the config file keeps the command, not the values.",
                size = 13.sp, color = c.textDim, lineHeight = 18.sp,
            )
            error?.let { Txt(it, size = 14.sp, color = c.danger, lineHeight = 19.sp) }
            if (busy) Row(verticalAlignment = Alignment.CenterVertically) {
                Spinner(16.dp)
                Spacer(Modifier.width(10.dp))
                Txt("Adding…", size = 14.sp, color = c.textDim)
            }
        }
    }
}

// ---------- Local server ----------

@Composable
fun ServerScreen(nav: Nav) {
    val c = Oc.c
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val rt by Graph.runtime.state.collectAsState()
    val log by Graph.runtime.log.collectAsState()
    val prefs = Graph.prefs
    var showLog by remember { mutableStateOf(false) }
    var tools by remember { mutableStateOf<List<String>?>(null) }
    var reset by remember { mutableStateOf(false) }
    val refreshable = remember { runCatching { Graph.runtime.rootfsNeedsRefresh() }.getOrDefault(false) }
    var refresh by remember { mutableStateOf(false) }
    var space by remember { mutableStateOf<app.ocmobile.runtime.StorageUse?>(null) }
    var cleaning by remember { mutableStateOf(false) }
    var spaceInfo by remember { mutableStateOf(false) }
    var battery by remember { mutableStateOf(false) }
    // Re-read the exemption whenever the screen comes back: Android's dialog does not tell us what was chosen, and the
    // row used to open a generic settings screen that said nothing about this app.
    var unrestrictedNow by remember { mutableStateOf(unrestricted(ctx)) }
    val batteryOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    androidx.compose.runtime.DisposableEffect(batteryOwner) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) unrestrictedNow = unrestricted(ctx)
        }
        batteryOwner.lifecycle.addObserver(observer)
        onDispose { batteryOwner.lifecycle.removeObserver(observer) }
    }
    fun measure() = scope.launch { space = kotlinx.coroutines.withContext(Dispatchers.IO) { app.ocmobile.runtime.Storage.measure(Graph.runtime.paths) } }
    LaunchedEffect(Unit) { measure() }

    Column(Modifier.fillMaxSize().screenBackdrop("MoreScreens2")) {
        TopBar("Local server", left = { IconBtn(Ic.Back, { nav.pop() }) })
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).navigationBarsPadding().padding(bottom = 32.dp)) {
            Column(Modifier.padding(horizontal = 16.dp).fillMaxWidth().clip(Oc.round(24.dp)).background(c.surface).padding(20.dp)) {
                val (label, color) = when (val s = rt) {
                    is RuntimeState.Running -> "Running · WideCode ${s.version}" to c.ok
                    is RuntimeState.Starting -> "Starting…" to c.warn
                    is RuntimeState.Crashed -> s.message to c.danger
                    else -> "Stopped" to c.textDim
                }
                Txt(label, size = 19.sp, color = color)
                Txt("Ubuntu 24.04 (proot) · 127.0.0.1:${prefs.serverPort}", size = 15.sp, color = c.textDim, modifier = Modifier.padding(top = 4.dp))
                Row(Modifier.padding(top = 16.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (rt is RuntimeState.Running || rt is RuntimeState.Starting) SmallButton("Stop", { Graph.runtime.stopServer() }, danger = true)
                    else SmallButton("Start", { Graph.runtime.startServer() }, filled = true)
                    SmallButton("Restart", { Graph.runtime.stopServer(); scope.launch { kotlinx.coroutines.delay(1200); Graph.runtime.startServer() } })
                    SmallButton("Log", { showLog = true })
                }
            }
            Spacer(Modifier.height(16.dp))
            SettingsGroup {
                SettingsRow("Start with the app", icon = Ic.Zap, trailing = { OcSwitch(prefs.autoStartServer) { prefs.autoStartServer = it } })
                SettingsRow("Keep CPU awake while running", icon = Ic.Server, trailing = { OcSwitch(prefs.keepAwake) { prefs.keepAwake = it } })
                SettingsRow("Continue cut-off tasks", subtitle = "When the server comes back, a task it stopped in the middle goes on by itself", icon = Ic.Refresh, trailing = { OcSwitch(prefs.autoResume) { prefs.autoResume = it } })
                SettingsRow("Compatibility mode", subtitle = "PROOT_NO_SECCOMP — try if crashes happen on your phone", icon = Ic.Shield, trailing = { OcSwitch(prefs.noSeccomp) { prefs.noSeccomp = it } })
                // Android 12+ kills "extra" child processes of apps (phantom process killer), and proot has many
                SettingsRow("Server keeps stopping?", subtitle = "Developer options → turn on “Disable child process restrictions”", icon = Ic.Info, onClick = {
                    runCatching { ctx.startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                        .onFailure { Graph.chats.toasts.tryEmit("Turn on Developer options first: tap Build number 7 times in About phone") }
                })
            }
            Spacer(Modifier.height(16.dp))
            SettingsGroup {
                val up = Graph.ocUpdater
                SettingsRow("Version ${prefs.opencodeVersion.ifBlank { "?" }}", subtitle = up.busy ?: prefs.ocUpdateError.ifBlank { "Checked once a day. A new build is tested first and takes over only when it works." }, icon = Ic.Download, onClick = {
                    scope.launch { up.check(manual = true) }
                })
                up.previous?.let { v ->
                    SettingsRow("Go back to the previous version", subtitle = "OpenCode $v is kept", icon = Ic.Undo, onClick = { scope.launch { up.rollback() } })
                }
                SettingsRow("Space used", subtitle = space?.let { "${mbs(it.total)}" + if (it.freeable > 20_000_000) ", ${mbs(it.freeable)} can be freed" else "" } ?: "Counting…", icon = Ic.Server, onClick = { spaceInfo = true })
                fun install(compilers: Boolean) {
                    val lines = mutableStateListOf<String>(); tools = lines
                    scope.launch {
                        val code = Graph.runtime.installDevTools(compilers) { l -> scope.launch(Dispatchers.Main) { lines.add(l) } }
                        lines.add(if (code == 0) "Done" else "Failed (exit $code)")
                        measure()
                    }
                }
                SettingsRow("Install dev tools", subtitle = "git, ripgrep, curl, python3, about 120 MB", icon = Ic.Terminal, onClick = { install(false) })
                SettingsRow("Install compilers", subtitle = "gcc, g++, make for building code, about 250 MB", icon = Ic.Terminal, onClick = { install(true) })
                SettingsRow(
                    "Battery",
                    subtitle = if (unrestrictedNow) "Unrestricted · Android may not stop the server" else "Restricted · Android can stop the server while it is idle",
                    icon = Ic.Zap,
                    onClick = { battery = true },
                )
                // Only when the image here really came from an older base: this deletes Ubuntu to replace it, so it
                // is never shown on a guess and never happens on its own.
                if (refreshable) SettingsRow("Refresh Ubuntu", subtitle = "This image was built from an older base. Refreshing deletes Ubuntu and everything inside it.", icon = Ic.Download, onClick = { refresh = true })
                SettingsRow("Reset environment", subtitle = "Deletes Ubuntu and everything inside it", icon = Ic.Trash, titleColor = c.danger, onClick = { reset = true })
            }
            Txt(
                "Android 12+ may kill background child processes. If the server dies when the screen is off, run once from a computer:\n" +
                    "adb shell device_config put activity_manager max_phantom_processes 2147483647\n" +
                    "adb shell settings put global settings_enable_monitor_phantom_procs false",
                size = 13.sp, color = c.textDim, modifier = Modifier.padding(20.dp), lineHeight = 19.sp, family = Oc.mono,
            )
        }
    }

    if (battery) {
        OcDialog("Battery", { battery = false }) {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Txt(
                    if (unrestrictedNow) "Unrestricted: Android will not stop the server to save power."
                    else "Restricted: Android may stop the server while the phone is idle. The app then has to start it again.",
                    size = 15.sp, color = if (unrestrictedNow) Oc.c.ok else Oc.c.danger, lineHeight = 21.sp,
                )
                if (!unrestrictedNow) {
                    Pill("Ask Android", {
                        battery = false
                        // The direct request is the one that shows this app's own switch. Not every build has it —
                        // some ROMs remove it — so the list of apps is the fallback, and app settings the last resort.
                        val asked = runCatching {
                            ctx.startActivity(
                                Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:" + ctx.packageName))
                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                            )
                        }.isSuccess
                        if (!asked) {
                            val listed = runCatching {
                                ctx.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                            }.isSuccess
                            if (!listed) runCatching {
                                ctx.startActivity(
                                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + ctx.packageName))
                                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                                )
                            }
                        }
                    }, Modifier.fillMaxWidth())
                }
                Txt(
                    "A phone that keeps the app unrestricted still kills long background processes on some builds; the " +
                        "Local server screen has the developer-options switch for that.",
                    size = 13.sp, color = Oc.c.textDim, lineHeight = 18.sp,
                )
            }
        }
    }
    if (showLog) LogSheet(log) { showLog = false }
    tools?.let { lines -> LogSheet(lines, "Installing tools") { tools = null } }
    if (spaceInfo) space?.let { u ->
        OcDialog("Space used", { spaceInfo = false }, if (cleaning) "Freeing…" else "Free ${mbs(u.freeable)}", if (u.freeable <= 0 || cleaning) null else ({
            cleaning = true
            scope.launch {
                kotlinx.coroutines.withContext(Dispatchers.IO) { app.ocmobile.runtime.Storage.clean(Graph.runtime.paths) }
                prefs.ocPrevVersion = ""
                measure().join(); cleaning = false; spaceInfo = false
            }
        }), dismissText = "Close") {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(
                    "OpenCode" to u.opencode, "Previous OpenCode" to u.previous, "Package cache" to u.aptCache,
                    "Your chats and projects" to u.home, "Ubuntu and installed tools" to u.system,
                ).filter { it.second > 0 }.forEach { (name, n) ->
                    Row(Modifier.fillMaxWidth()) {
                        Txt(name, size = 15.sp, modifier = Modifier.weight(1f))
                        Txt(mbs(n), size = 15.sp, color = Oc.c.textDim)
                    }
                }
                Txt(
                    "Freeing deletes the previous OpenCode (it also goes by itself three days after an update) and downloaded packages. Chats, projects and settings stay.",
                    size = 14.sp, color = Oc.c.textDim, lineHeight = 20.sp, modifier = Modifier.padding(top = 6.dp),
                )
            }
        }
    }
    if (reset) OcDialog("Reset environment?", { reset = false }, "Reset", {
        reset = false; Graph.runtime.resetRuntime()
    }, danger = true) { Txt("Ubuntu, OpenCode and all projects under /root will be deleted. Sessions history is lost too.", size = 16.sp, color = Oc.c.textDim) }
    if (refresh) OcDialog("Refresh Ubuntu?", { refresh = false }, "Refresh", {
        refresh = false; scope.launch { Graph.runtime.refreshRootfs() }
    }, danger = true) { Txt("The newer Ubuntu base is unpacked from scratch, so anything installed inside it goes with the old image: projects under /root, dev tools, skills. Back up first if there is work in there.", size = 16.sp, color = Oc.c.textDim) }
}

@Composable
private fun LogSheet(lines: List<String>, title: String = "Server log", onDismiss: () -> Unit) {
    val c = Oc.c
    val clip = LocalClipboardManager.current
    OcSheet(onDismiss, title, skipHalf = false) {
        Row(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            SmallButton("Copy", { clip.setText(AnnotatedString(lines.joinToString("\n"))) })
        }
        Column(Modifier.fillMaxWidth().height(480.dp).verticalScroll(rememberScrollState(), reverseScrolling = true).padding(16.dp)) {
            Txt(lines.joinToString("\n").ifBlank { "(empty)" }, size = 11.sp, family = Oc.mono, color = c.textDim, lineHeight = 15.sp)
        }
    }
}

// ---------- Config editor ----------

@Composable
fun ConfigEditorScreen(nav: Nav) {
    val c = Oc.c
    val scope = rememberCoroutineScope()
    var text by remember { mutableStateOf("") }
    var loaded by remember { mutableStateOf(false) }
    var msg by remember { mutableStateOf<String?>(null) }
    val pretty = remember { Json { prettyPrint = true } }
    suspend fun load() {
        text = runCatching { pretty.encodeToString(JsonObject.serializer(), Graph.api.config()) }.getOrElse { "{}" }; loaded = true
    }
    LaunchedEffect(Unit) { load() }
    Column(Modifier.fillMaxSize().screenBackdrop("MoreScreens3")) {
        TopBar("Config", left = { IconBtn(Ic.Back, { nav.pop() }) }, right = { IconBtn(Ic.Refresh, { scope.launch { load() } }) })
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).navigationBarsPadding().padding(horizontal = 16.dp).padding(bottom = 32.dp)) {
            Txt("Everything OpenCode supports in opencode.json: models, agents, MCP, permissions, formatters, instructions, keybinds. Changes are merged and applied at once.", size = 14.sp, color = c.textDim, modifier = Modifier.padding(bottom = 12.dp), lineHeight = 20.sp)
            if (!loaded) Spinner(26.dp) else OcTextField(text, { text = it; msg = null }, singleLine = false, minLines = 16, mono = true)
            Spacer(Modifier.height(14.dp))
            Pill("Save", {
                val o = runCatching { OcJson.parseToJsonElement(text) as JsonObject }.getOrNull()
                if (o == null) msg = "Not valid JSON object"
                else scope.launch { msg = runCatching { Graph.api.patchConfig(o); "Saved" }.getOrElse { it.message } }
            }, modifier = Modifier.fillMaxWidth())
            msg?.let { Txt(it, size = 15.sp, color = if (it == "Saved") c.ok else c.danger, modifier = Modifier.padding(top = 12.dp)) }
        }
    }
}

// ---------- Profile ----------

@Composable
fun ProfileScreen(nav: Nav) {
    val c = Oc.c
    val ctx = LocalContext.current
    val prefs = Graph.prefs
    var name by remember { mutableStateOf(prefs.userName) }
    var rules by remember { mutableStateOf(app.ocmobile.data.Memory.userRules()) }
    var saved by remember { mutableStateOf(false) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) runCatching {
            val bytes = ctx.contentResolver.openInputStream(uri)!!.use { it.readBytes() }
            val bmp = android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            val side = minOf(bmp.width, bmp.height)
            val sq = android.graphics.Bitmap.createBitmap(bmp, (bmp.width - side) / 2, (bmp.height - side) / 2, side, side)
            val out = android.graphics.Bitmap.createScaledBitmap(sq, 512.coerceAtMost(side), 512.coerceAtMost(side), true)
            val f = File(ctx.filesDir, "avatar-${System.currentTimeMillis()}.jpg")
            f.outputStream().use { out.compress(android.graphics.Bitmap.CompressFormat.JPEG, 90, it) }
            prefs.avatarPath.takeIf { it.isNotBlank() }?.let { File(it).delete() }
            prefs.avatarPath = f.path
        }
    }
    Column(Modifier.fillMaxSize().screenBackdrop("MoreScreens4")) {
        TopBar("Profile", left = { IconBtn(Ic.Back, { nav.pop() }) })
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).navigationBarsPadding().padding(horizontal = 16.dp).padding(bottom = 32.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Avatar(112.dp) { picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }
            Spacer(Modifier.height(14.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SmallButton(if (prefs.avatarPath.isBlank()) "Add photo" else "Change photo", { picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) })
                if (prefs.avatarPath.isNotBlank()) SmallButton("Remove", { File(prefs.avatarPath).delete(); prefs.avatarPath = "" })
            }
            Column(Modifier.fillMaxWidth().padding(top = 24.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Txt("What should we call you?", size = 17.sp, modifier = Modifier.padding(start = 4.dp))
                OcTextField(name, { name = it })
                Pill("Update profile", { prefs.userName = name.trim() }, enabled = name.trim() != prefs.userName, modifier = Modifier.fillMaxWidth())
                Spacer(Modifier.height(10.dp))
                Txt("What personal preferences should OpenCode consider in responses?", size = 19.sp, modifier = Modifier.padding(start = 4.dp))
                Txt("Saved as global AGENTS.md — applies to every project.", size = 14.sp, color = c.textDim, modifier = Modifier.padding(start = 4.dp))
                OcTextField(rules, { rules = it; saved = false }, singleLine = false, minLines = 6, placeholder = "Reply in Russian. Prefer small diffs. Ask before big refactors.")
                Pill(if (saved) "Saved" else "Save preferences", {
                    runCatching { app.ocmobile.data.Memory.saveUserRules(rules) }.onSuccess { saved = true }
                }, enabled = !saved, modifier = Modifier.fillMaxWidth())
            }
        }
    }
}

// ---------- About ----------

/** The project's own places on the web. */
object Links {
    const val ALMOST = "https://almost-apps.vercel.app/en"
    const val SITE = "$ALMOST/download/WideCode"
    const val TELEGRAM = "https://t.me/almost_offi"
    const val SPONSOR = "https://t.me/AIWorldXD"
}

@Composable
fun AboutScreen(nav: Nav) {
    val c = Oc.c
    val ctx = LocalContext.current
    fun open(u: String) = ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(u)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    Column(Modifier.fillMaxSize().screenBackdrop("MoreScreens5")) {
        TopBar("About", left = { IconBtn(Ic.Back, { nav.pop() }) })
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).navigationBarsPadding().padding(bottom = 32.dp)) {
            // who made it and where to follow it; a row without a link yet stays hidden
            SettingsGroup {
                SettingsRow("WideCode on the web", subtitle = "almost-apps.vercel.app", icon = Ic.Globe, onClick = { open(Links.SITE) })
                SettingsRow("Made by almost", subtitle = "Other apps from the same hands", icon = Ic.Cloud, onClick = { open(Links.ALMOST) })
                if (Links.TELEGRAM.isNotBlank()) SettingsRow("Telegram channel", subtitle = "almost_offi: news and test builds", icon = Ic.Chat, onClick = { open(Links.TELEGRAM) })
                if (Links.SPONSOR.isNotBlank()) SettingsRow("Sponsor", subtitle = "AIWorldXD on Telegram", icon = Ic.Sparkle, onClick = { open(Links.SPONSOR) })
            }
            Spacer(Modifier.height(16.dp))
            SettingsGroup {
                SettingsRow("WideCode", subtitle = "v${BuildConfig.VERSION_NAME}", icon = Ic.Info)
                SettingsRow("Source on GitHub", subtitle = "Nazatric/WideCode", icon = Ic.GitHub, onClick = { open("https://github.com/Nazatric/WideCode") })
                SettingsRow("OpenCode (in container)", subtitle = Graph.prefs.opencodeVersion.ifBlank { "not installed" }, icon = Ic.Terminal)
                SettingsRow("OpenCode documentation", icon = Ic.External, onClick = { open("https://opencode.ai/docs") })
                SettingsRow("OpenCode Go console", icon = Ic.External, onClick = { open("https://opencode.ai/console") })
            }
            // Updates from GitHub releases
            val upd by app.ocmobile.data.Updater.state.collectAsState()
            Spacer(Modifier.height(16.dp))
            SettingsGroup {
                SettingsRow(
                    "Check for updates", icon = Ic.Download, chevron = true,
                    subtitle = when (val u = upd) {
                        is app.ocmobile.data.Updater.State.Checking -> "Checking GitHub…"
                        is app.ocmobile.data.Updater.State.UpToDate -> "You're on the newest version"
                        is app.ocmobile.data.Updater.State.Available -> "${u.r.name} is out — tap to install"
                        is app.ocmobile.data.Updater.State.Downloading -> "Downloading ${(u.progress * 100).toInt()}%"
                        is app.ocmobile.data.Updater.State.Installing -> "Installing…"
                        is app.ocmobile.data.Updater.State.Failed -> u.message
                        else -> "From releases of ${app.ocmobile.data.Updater.REPO}"
                    },
                    onClick = {
                        if (upd !is app.ocmobile.data.Updater.State.Available) app.ocmobile.data.Updater.check()
                        app.ocmobile.ui.components.UpdateUi.open.value = true
                    },
                )
                SettingsRow("Check automatically", subtitle = "Looks for a new version when the app starts", icon = Ic.Refresh,
                    trailing = { OcSwitch(Graph.prefs.updateAuto) { Graph.prefs.updateAuto = it } })
            }
            Txt(
                "Unofficial client. Bundles proot and libtalloc from the Termux packages (GPL-2.0 / LGPL-3.0) and downloads Ubuntu Base 24.04 and OpenCode (MIT) on first run.",
                size = 13.sp, color = c.textDim, modifier = Modifier.padding(20.dp), lineHeight = 19.sp,
            )
        }
    }
}

/** "310 MB", "1.2 GB". */
private fun mbs(n: Long) = if (n >= 1_000_000_000) String.format(java.util.Locale.getDefault(), "%.1f GB", n / 1e9) else "${n / 1_000_000} MB"

/** Whether Android has exempted this app from battery optimisation right now. */
private fun unrestricted(ctx: android.content.Context): Boolean = runCatching {
    (ctx.getSystemService(android.content.Context.POWER_SERVICE) as android.os.PowerManager)
        .isIgnoringBatteryOptimizations(ctx.packageName)
}.getOrDefault(false)
