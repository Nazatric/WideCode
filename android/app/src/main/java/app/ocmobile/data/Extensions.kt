package app.ocmobile.data

import app.ocmobile.Graph
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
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
) {
    val pending get() = state == "pending"
    val installing get() = state == "installing"
    val installed get() = state == "installed"
    val failed get() = state == "failed"
    val denied get() = state == "denied"

    /** Whether the switch in the list applies to this row. */
    val toggleable get() = kind == "mcp" && installed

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

    suspend fun refresh() {
        // The directory is what lets the engine adopt the MCP servers this project's opencode.json already lists.
        runCatching { Graph.api.extensions(CHAT_DIR) }
            .onSuccess { _installed.value = it; _unavailable.value = false }
            .onFailure { _unavailable.value = (it as? app.ocmobile.api.ApiException)?.code == 404 }
    }

    suspend fun refreshCatalog(q: String? = null, kind: String? = null) {
        runCatching { Graph.api.extensionCatalog(q, kind) }.onSuccess { _catalog.value = it }
    }

    /** Ask for an install. Returns the parked record; the state stays `pending` until the person decides. */
    suspend fun request(source: String, kind: String?, name: String? = null, scope: String? = null, reason: String? = null): Extension {
        val record = Graph.api.extensionRequest(source, kind, name, scope, reason, CHAT_DIR)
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
        Graph.api.extensionToggle(id, enabled)
        refresh()
    }

    fun byName(name: String): Extension? = _installed.value.firstOrNull { it.name == name }

    /** The MCP server state as the Discover cards show it, falling back to "not installed". */
    fun stateOf(name: String): String = byName(name)?.state ?: "absent"
}
