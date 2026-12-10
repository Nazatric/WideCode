package app.ocmobile.data

import app.ocmobile.Graph
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.Serializable

/**
 * The extension surface: MCP servers, skills and plugins, as the engine sees them.
 *
 * The phone never installs anything itself — it asks (`request`), and a tap on Allow is what runs the install. Keeping
 * that split here rather than in the screen means no screen can accidentally install something by rendering a list.
 */
@Serializable
data class Extension(
    val id: String,
    val kind: String,
    val name: String,
    val source: String = "",
    val catalog: String = "",
    val state: String,
    val permissions: List<String> = emptyList(),
    val downloadMb: Double = 0.0,
    val heavy: Boolean = false,
    val message: String = "",
    val updatedAt: Long = 0,
    /** The engine's live view of an MCP connection: connected, pending, disabled, failed or needs_auth. */
    val status: String? = null,
    /** Why a connection failed or wants a sign-in. */
    val error: String? = null,
    /** The provisioning commands this install runs, in order ("apt-get install nodejs"). */
    val steps: List<String> = emptyList(),
    /** Which of them is running: 1-based, 0 before the install starts. */
    val step: Int = 0,
) {
    val pending get() = state == "pending"
    val installing get() = state == "installing"
    val installed get() = state == "installed"
    val failed get() = state == "failed"
    val denied get() = state == "denied"

    /** Whether the switch in the list applies to this row. */
    val toggleable get() = kind == "mcp" && installed

    /**
     * What the install is doing right now, in one line: "2 of 4 · apt-get install nodejs".
     *
     * The first use of a language runtime is a long silent minute on a slow phone. The step count is what makes it a
     * wait with a shape rather than a spinner that might mean nothing.
     */
    val progress: String?
        get() {
            if (!installing) return null
            if (steps.isEmpty()) return message.takeIf { it.isNotBlank() && it != "Installing" }
            // A step before the first and a step past the last both mean "at the edge of the plan": show the step that
            // is there rather than a number the plan does not have.
            val at = step.coerceIn(1, steps.size)
            return "$at of ${steps.size} · ${steps[at - 1]}"
        }

    /** How far the install has got, for a bar: -1 when the plan has no steps to count. */
    val progressFraction: Float
        get() = if (steps.isEmpty() || !installing) -1f else (step.coerceIn(0, steps.size)).toFloat() / steps.size

    /** The connection, in words a person can act on. */
    val connection: String?
        get() = when (status) {
            "connected" -> "Connected"
            "pending" -> "Connecting…"
            "disabled" -> "Off"
            "failed" -> error?.takeIf { it.isNotBlank() } ?: "Could not start"
            "needs_auth" -> "Needs a sign-in"
            else -> null
        }

    /** One line under the name: what it costs and what it will be allowed to do. */
    val detail: String
        get() = listOfNotNull(
            downloadMb.takeIf { it > 0.0 }?.let { "~${it.toInt()} MB" },
            permissions.takeIf { it.isNotEmpty() }?.joinToString(", "),
            message.takeIf { it.isNotBlank() },
        ).joinToString(" · ")
}

/** A shipped catalog entry: known to run on an arm64 phone, with the badges that say what it needs. */
@Serializable
data class CatalogEntry(
    val id: String,
    val kind: String,
    val name: String,
    val description: String = "",
    val category: String = "",
    val source: String = "",
    val badges: List<String> = emptyList(),
    val homepage: String? = null,
    val requirements: List<String>? = null,
    val permissions: List<String>? = null,
)

/** A server from the Official MCP Registry, with either the source to install or the reason it cannot run here. */
@Serializable
data class RegistryServer(
    val name: String,
    val title: String? = null,
    val description: String = "",
    val version: String = "",
    val repository: String? = null,
    val source: String? = null,
    val unsupported: String? = null,
)

/** A SKILL.md read before installing: the instructions, the URL they came from, and whether they were cut. */
@Serializable
data class SkillPreview(val markdown: String, val url: String = "", val truncated: Boolean = false)

@Serializable
data class RegistryPage(val servers: List<RegistryServer> = emptyList(), val next: String? = null)

/**
 * The installed list, shared by the Discover screen and anything else that wants to show a badge.
 *
 * It is refreshed after every decision and on every extension event, so two screens never disagree about whether
 * something is waiting for a tap.
 */
object Extensions {
    /** What each badge means. The short label is what fits on a card; the long one is the sentence a person needs. */
    val badgeHint = mapOf(
        "ARM64 Ready" to "Runs on this phone as is",
        "PRoot Node/Python" to "Installed inside Ubuntu, with node or python",
        "Heavy · Needs JDK/Ghidra" to "Downloads several hundred MB and needs Java",
        "Heavy · Needs Chromium/Node" to "Downloads Chromium, about 170 MB, and needs Node",
        "Remote HTTP" to "Runs on a server, the phone only connects",
        "x86-Only Warning" to "Will not run here: built for desktops",
    )

    private val _installed = MutableStateFlow<List<Extension>>(emptyList())
    val installed: StateFlow<List<Extension>> = _installed

    /**
     * Whether the engine on the other end has these routes at all.
     *
     * The phone can be pointed at an OpenCode build that predates them (or at a remote machine running one). A 404 is
     * not a failure to hide behind a toast: it means the browser has nothing to browse, and saying which build would
     * be needed is more useful than retrying.
     */
    private val _unavailable = MutableStateFlow(false)
    val unavailable: StateFlow<Boolean> = _unavailable

    private val _catalog = MutableStateFlow<List<CatalogEntry>>(emptyList())
    val catalog: StateFlow<List<CatalogEntry>> = _catalog

    /**
     * Whether the catalog has ever answered.
     *
     * `Discover` has to tell three different silences apart: the engine is still starting, the engine refused, and the
     * search simply has no match. Saying "nothing matches" for all three is a lie in two of them.
     */
    private val _catalogStatus = MutableStateFlow(Status.Idle)
    val catalogStatus: StateFlow<Status> = _catalogStatus
    private val _catalogError = MutableStateFlow<String?>(null)
    val catalogError: StateFlow<String?> = _catalogError

    private val _installedStatus = MutableStateFlow(Status.Idle)
    val installedStatus: StateFlow<Status> = _installedStatus
    private val _installedError = MutableStateFlow<String?>(null)
    val installedError: StateFlow<String?> = _installedError

    enum class Status { Idle, Loading, Loaded, Failed }

    /** How long a catalog or status call may take before the screen shows the engine as unresponsive. */
    private const val TIMEOUT_MS = 8_000L

    /**
     * The catalog that ships inside the APK.
     *
     * Written from the engine's own catalog by `android-contract.test.ts`, so it cannot drift: same 12 MCP servers and
     * 8 skills, same badges. It is what `Discover` paints on the first frame, while the local server is still booting.
     */
    val shipped: List<CatalogEntry> by lazy { loadShipped() }

    private fun loadShipped(): List<CatalogEntry> = runCatching {
        Graph.app.resources.openRawResource(app.ocmobile.R.raw.catalog).use { stream ->
            app.ocmobile.api.OcJson.decodeFromString(
                kotlinx.serialization.builtins.ListSerializer(CatalogEntry.serializer()),
                stream.readBytes().toString(Charsets.UTF_8),
            )
        }
    }.getOrElse { emptyList() }

    /**
     * Re-reads what is installed, one call at a time.
     *
     * It used to return immediately whenever a read was already in flight. That is not a guard, it is a dropped call:
     * after an "Add", the refresh that was supposed to show the new "Waiting for you" card was the one dropped, and a
     * read that never finished left `Loading` set forever, so every later refresh — installs, approvals, toggles — did
     * nothing at all. Discover looked like a screen whose buttons did not work.
     */
    private val refreshLock = Mutex()

    /**
     * The directory every extension call names, created first.
     *
     * `/root/chats` is where the engine keeps chats, and the engine refuses a request whose directory does not exist
     * ("There is no directory at /root/chats"). On a phone where nothing had needed that folder yet, it did not exist —
     * so Add MCP, Add SKILL and the whole Discover catalog failed with an error the sheet then hid. Creating it here
     * makes the answer true whether or not a chat has ever been opened.
     */
    private fun chatDir(): String {
        runCatching { Graph.paths.host(CHAT_DIR).mkdirs() }
        return CHAT_DIR
    }

    suspend fun refresh() {
        refreshLock.withLock {
            _installedStatus.value = Status.Loading
            // The directory is what lets the engine adopt the MCP servers this project's opencode.json already lists.
            runCatching { withTimeout(TIMEOUT_MS) { Graph.api.extensions(chatDir()) } }
                .onSuccess {
                    _installed.value = it
                    _unavailable.value = false
                    _installedError.value = null
                    _installedStatus.value = Status.Loaded
                }
                .onFailure { error ->
                    _unavailable.value = (error as? app.ocmobile.api.ApiException)?.code == 404
                    _installedError.value = describe(error)
                    _installedStatus.value = Status.Failed
                }
        }
    }

    suspend fun refreshCatalog(q: String? = null, kind: String? = null) {
        _catalogStatus.value = Status.Loading
        runCatching { withTimeout(TIMEOUT_MS) { Graph.api.extensionCatalog(q, kind) } }
            .onSuccess {
                _catalog.value = it
                _catalogError.value = null
                _catalogStatus.value = Status.Loaded
            }
            .onFailure { error ->
                _catalogError.value = describe(error)
                _catalogStatus.value = Status.Failed
            }
    }

    /** What a person can read as the reason a page did not load. */
    fun describe(error: Throwable): String = when {
        error is kotlinx.coroutines.TimeoutCancellationException -> "The engine did not answer in time"
        error is app.ocmobile.api.ApiException && error.code == 404 -> "This engine build has no extension API"
        error is java.io.IOException -> "The engine is not reachable yet"
        else -> error.message?.takeIf { it.isNotBlank() } ?: "Could not reach the engine"
    }

    /**
     * The rows `Discover` should show: the engine's catalog when it answered, the shipped copy until then, filtered the
     * same way either time so the switch is invisible.
     */
    fun browse(query: String, kind: String): List<CatalogEntry> {
        val source = _catalog.value.ifEmpty { shipped }
        val text = query.trim().lowercase()
        return source.filter { entry ->
            (kind == "all" || entry.kind == kind) &&
                (text.isEmpty() || listOf(entry.name, entry.description, entry.source, entry.category).any { it.lowercase().contains(text) })
        }
    }

    /** Ask for an install. Returns the parked record; the state stays `pending` until the person decides. */
    suspend fun request(source: String, kind: String?, name: String? = null, scope: String? = null, reason: String? = null): Extension {
        val record = Graph.api.extensionRequest(source, kind, name, scope, reason, chatDir())
        refresh()
        return record
    }

    suspend fun approve(id: String) { Graph.api.extensionApprove(id); refresh() }

    suspend fun deny(id: String) { Graph.api.extensionDeny(id); refresh() }

    suspend fun remove(id: String) { Graph.api.extensionRemove(id); refresh() }

    /** Reads a skill's SKILL.md so the person can see what they are being asked to trust. */
    suspend fun preview(source: String): SkillPreview = Graph.api.extensionSkill(source)

    /** Switches an MCP server on or off without uninstalling it: its entry and files stay, its tools come and go. */
    suspend fun toggle(id: String, enabled: Boolean) {
        val record = _installed.value.firstOrNull { it.id == id }
        // The phone is the one connector whose entry this app writes: it owns the loopback socket and the token that
        // locks it. Asking the engine to connect it before that entry exists is asking it to dial a closed port.
        if (record?.name == PhoneBridge.NAME) {
            Graph.prefs.phoneTools = enabled
            PhoneBridge.start()
            runCatching { PhoneBridge.register() }
        }
        Graph.api.extensionToggle(id, enabled)
        refresh()
    }

    fun byName(name: String): Extension? = _installed.value.firstOrNull { it.name == name }

    /** The MCP server state as the Discover cards show it, falling back to "not installed". */
    fun stateOf(name: String): String = byName(name)?.state ?: "absent"
}
