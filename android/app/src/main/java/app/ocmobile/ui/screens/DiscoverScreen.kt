package app.ocmobile.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import app.ocmobile.Graph
import app.ocmobile.data.CatalogEntry
import app.ocmobile.data.Extension
import app.ocmobile.data.Extensions
import app.ocmobile.data.RegistryServer
import app.ocmobile.ui.Nav
import app.ocmobile.ui.components.IconBtn
import app.ocmobile.ui.components.Ico
import app.ocmobile.ui.components.OcSheet
import app.ocmobile.ui.components.OcTextField
import app.ocmobile.ui.components.Pill
import app.ocmobile.ui.components.SectionLabel
import app.ocmobile.ui.components.OcSwitch
import app.ocmobile.ui.components.SmallButton
import app.ocmobile.ui.components.Spinner
import app.ocmobile.ui.components.TopBar
import app.ocmobile.ui.components.Txt
import app.ocmobile.ui.components.tap
import app.ocmobile.ui.theme.Ic
import app.ocmobile.ui.theme.Oc
import app.ocmobile.ui.theme.screenBackdrop
import kotlinx.coroutines.launch

private val KINDS = listOf("all" to "All", "mcp" to "MCP", "skill" to "Skills", "plugin" to "Plugins")

private fun iconOf(kind: String): ImageVector = when (kind) {
    "mcp" -> Ic.Server
    "skill" -> Ic.Scroll
    else -> Ic.Puzzle
}

@Composable
private fun cardShape(): Shape = when (Oc.look.id) {
    "terminal" -> androidx.compose.ui.graphics.RectangleShape
    "hairline" -> androidx.compose.foundation.shape.RoundedCornerShape(2.dp)
    "kimi", "cloud" -> androidx.compose.foundation.shape.RoundedCornerShape(24.dp)
    else -> Oc.round(20.dp)
}

@Composable
private fun Modifier.discoverCard(): Modifier {
    val c = Oc.c
    val shape = cardShape()
    val lined = Oc.look.id == "hairline" || Oc.look.id == "terminal"
    return clip(shape).background(if (lined) c.bg else c.surface)
        .then(if (lined || Oc.look.id == "notebook") Modifier.border(1.dp, c.border, shape) else Modifier)
}

/** "1.2 MB" handled by the engine; here only the wording a card needs. */
private fun stateWords(e: Extension): String = when (e.state) {
    "pending" -> "Waiting for your Allow"
    "installing" -> e.progress ?: "Installing…"
    "installed" -> "Installed"
    "failed" -> "Failed"
    "denied" -> "Denied"
    else -> e.state
}

/**
 * The browser for everything that extends the agent: MCP servers, skills and plugins.
 *
 * Three lists, in the order a person needs them: what is waiting for a decision, what is installed, and what can be
 * added. Nothing on this screen installs on its own — every card that starts an install ends in the same Allow/Deny,
 * and the row stays visible until the decision is made so a half-finished install can never be forgotten.
 */
@Composable
fun DiscoverScreen(nav: Nav) {
    val c = Oc.c
    val scope = rememberCoroutineScope()
    val installed by Extensions.installed.collectAsState()
    val unavailable by Extensions.unavailable.collectAsState()
    val catalogStatus by Extensions.catalogStatus.collectAsState()
    val catalogError by Extensions.catalogError.collectAsState()
    var kind by remember { mutableStateOf("all") }
    var query by remember { mutableStateOf("") }
    // The two remote indexes have their own boxes: what you search the catalog for and what you search skills.sh for
    // are different questions.
    var skillQuery by remember { mutableStateOf("") }
    var registryQuery by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf<String?>(null) }
    var addLink by remember { mutableStateOf(false) }
    var detail by remember { mutableStateOf<CatalogEntry?>(null) }
    var remove by remember { mutableStateOf<Extension?>(null) }
    var registry by remember { mutableStateOf<List<RegistryServer>?>(null) }
    var cursor by remember { mutableStateOf<String?>(null) }
    var registryBusy by remember { mutableStateOf(false) }
    var skillHits by remember { mutableStateOf<List<app.ocmobile.data.SkillSearch.Found>?>(null) }
    var skillBusy by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) { Extensions.refresh() }
    // An install is a long minute of apt and npm on a slow phone: while one is running, keep its step line live. The
    // engine writes each step into the record; this is what reads it again.
    val installing = installed.any { it.installing }
    LaunchedEffect(installing) {
        while (installing) {
            delay(1_200)
            runCatching { Extensions.refresh() }
        }
    }
    LaunchedEffect(kind, query) {
        Extensions.refreshCatalog(query.trim().ifBlank { null }, kind.takeIf { it != "all" })
    }

    fun act(label: String, body: suspend () -> Unit) {
        if (busy != null) return
        busy = label
        scope.launch {
            runCatching { body() }
                .onFailure { Graph.chats.toasts.tryEmit(it.message ?: "Could not reach the engine") }
            busy = null
        }
    }

    fun ask(source: String, k: String? = null, name: String? = null) = act("ask") {
        val record = Extensions.request(source, k, name)
        Graph.chats.toasts.tryEmit(
            if (record.pending) "${record.name} is waiting for your Allow" else "${record.name}: ${record.state}",
        )
    }

    /**
     * The same ask, for a sheet that stays open: the sheet wants to show the wait and the reason itself.
     *
     * `ask` above hands its failure to the global toast, which a sheet drawn over the screen can hide — and a button
     * that looks like it did nothing is exactly what "Add MCP does nothing" looked like.
     */
    fun askFrom(source: String, k: String?, name: String?, onDone: (String?) -> Unit) {
        scope.launch {
            val error = runCatching { Extensions.request(source, k, name) }
                .fold(
                    onSuccess = { record ->
                        Graph.chats.toasts.tryEmit(
                            if (record.pending) "${record.name} is waiting for your Allow" else "${record.name}: ${record.state}",
                        )
                        null
                    },
                    onFailure = { Extensions.describe(it) },
                )
            onDone(error)
        }
    }

    fun searchSkills(q: String) {
        if (skillBusy) return
        skillBusy = true
        scope.launch {
            runCatching { app.ocmobile.data.SkillSearch.find(q) }
                .onSuccess { skillHits = it }
                .onFailure { Graph.chats.toasts.tryEmit(it.message ?: "skills.sh did not answer") }
            skillBusy = false
        }
    }

    fun searchRegistry(q: String) {
        if (registryBusy) return
        registryBusy = true
        scope.launch {
            runCatching { Graph.api.extensionRegistry(q.trim().ifBlank { null }) }
                .onSuccess { registry = it.servers; cursor = it.next }
                .onFailure { Graph.chats.toasts.tryEmit(it.message ?: "The registry did not answer") }
            registryBusy = false
        }
    }

    val pending = installed.filter { it.pending || it.installing }
    val settled = installed.filter { !it.pending && !it.installing }
    // The live catalog when it answered, the copy inside the APK until then: the list is never empty just because the
    // phone is still starting its engine.
    val shown = Extensions.browse(query, kind)
    val fromShipped = catalogStatus != Extensions.Status.Loaded

    Column(Modifier.fillMaxSize().screenBackdrop("Discover1")) {
        TopBar(
            "Discover",
            left = { IconBtn(Ic.Back, { nav.pop() }) },
            right = { IconBtn(Ic.Plus, { addLink = true }) },
        )
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).navigationBarsPadding().padding(bottom = 32.dp)) {
            Txt(
                "MCP servers give the agent new tools; skills teach it how you like a job done. Installs run inside the phone's Ubuntu, and every one of them waits for your Allow.",
                Modifier.padding(horizontal = 20.dp).padding(bottom = 14.dp),
                size = 15.sp, color = c.textDim, lineHeight = 21.sp,
            )

            Row(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                KINDS.forEach { (key, label) ->
                    val on = kind == key
                    Box(
                        Modifier.clip(Oc.pill)
                            .then(if (on) Modifier.background(c.text) else Modifier.border(1.dp, c.border, Oc.pill))
                            .tap { kind = key }.padding(horizontal = 14.dp, vertical = 8.dp),
                    ) { Txt(label, size = 14.sp, color = if (on) c.bg else c.textDim, weight = FontWeight.Medium) }
                }
            }

            if (unavailable) {
                // Better than an empty catalog that looks like "nothing is installable": say what is missing.
                Row(
                    Modifier.padding(horizontal = 16.dp).fillMaxWidth()
                        .clip(Oc.round(18.dp)).background(c.surface).border(1.dp, c.border, Oc.round(18.dp)).padding(16.dp),
                    verticalAlignment = Alignment.Top,
                ) {
                    Ico(Ic.Warning, tint = c.danger, size = 18.dp)
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Txt("This engine build has no extension API", size = 16.sp, weight = FontWeight.Medium)
                        Spacer(Modifier.height(3.dp))
                        Txt(
                            "The server WideCode is talking to answers 404 for /api/extensions. MCP servers and skills can still be added by editing opencode.json; the browser appears once the app runs the WideCode engine build.",
                            size = 14.sp, color = c.textDim, lineHeight = 19.sp,
                        )
                    }
                }
            }

            if (pending.isNotEmpty()) {
                SectionLabel("Waiting for you")
                Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    pending.forEach { e ->
                        PendingCard(
                            e,
                            busy,
                            onAllow = { act("approve") { Extensions.approve(e.id) } },
                            onDeny = { act("deny") { Extensions.deny(e.id) } },
                        )
                    }
                }
            }

            if (settled.isNotEmpty()) {
                SectionLabel("Installed")
                Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    settled.forEach { e ->
                        if (e.failed) {
                            FailedCard(e, busy, onRetry = { act("retry") { Extensions.approve(e.id) } }) { remove = e }
                            return@forEach
                        }
                        ExtensionCard(
                            icon = iconOf(e.kind),
                            title = e.name,
                            // An MCP server's line is what the engine says about the connection, not just that a file
                            // lists it: "Installed" over a connection that was refused is the lie this screen avoids.
                            // A failed install keeps its reason in `message`, and the reason is the whole value of the
                            // card: "Failed · github:…" left the person with a dead entry and nothing to act on.
                            sub = listOfNotNull(
                                e.connection ?: stateWords(e),
                                e.source.takeIf { it.isNotBlank() && e.connection == null },
                            ).joinToString(" · "),
                            note = when {
                                e.failed -> e.message.takeIf { it.isNotBlank() && it != "Failed" }
                                e.status == "failed" || e.status == "needs_auth" -> e.message.takeIf { it.isNotBlank() && it != "Connected" }
                                else -> null
                            },
                            badge = null,
                            tone = when {
                                e.status == "failed" || e.status == "needs_auth" || e.failed -> c.danger
                                e.status == "disabled" -> c.textDim
                                else -> c.accent
                            },
                            trailing = {
                                if (e.toggleable)
                                    OcSwitch(e.status != "disabled" && e.status != null) { on ->
                                        act("toggle") { Extensions.toggle(e.id, on) }
                                    }
                            },
                        ) { remove = e }
                    }
                }
            }

            SectionLabel(
                if (query.isBlank()) "Catalog" else "Matching “$query”",
                trailing = if (fromShipped && shown.isNotEmpty()) "shipped copy" else null,
            )
            Column(Modifier.padding(horizontal = 16.dp)) {
                SearchPill(query, { query = it }, Modifier.fillMaxWidth())
            }
            Spacer(Modifier.height(10.dp))
            Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                // Three different silences, said differently: a search with no hit, an engine that refused, and a
                // catalog that has not answered yet all used to read "nothing matches", which was wrong twice.
                if (shown.isEmpty()) {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.padding(horizontal = 4.dp)) {
                        when {
                            query.isNotBlank() -> Txt(
                                "Nothing matches “$query”. Try the registry below, or add a link.",
                                size = 15.sp, color = c.textDim, lineHeight = 21.sp,
                            )
                            catalogStatus == Extensions.Status.Failed -> Txt(
                                "${catalogError ?: "The catalog did not load"}. The shipped copy is empty too.",
                                size = 15.sp, color = c.danger, lineHeight = 21.sp,
                            )
                            catalogStatus == Extensions.Status.Loading -> Row(verticalAlignment = Alignment.CenterVertically) {
                                Spinner(18.dp, stroke = 2.dp)
                                Spacer(Modifier.width(10.dp))
                                Txt("Loading the catalog…", size = 15.sp, color = c.textDim)
                            }
                            else -> Txt(
                                "The engine's catalog is empty. Try the registry below, or add a link.",
                                size = 15.sp, color = c.textDim, lineHeight = 21.sp,
                            )
                        }
                        if (catalogStatus == Extensions.Status.Failed) {
                            SmallButton(
                                "Try again",
                                onClick = { scope.launch { Extensions.refreshCatalog(query.trim().ifBlank { null }, kind.takeIf { it != "all" }) } },
                            )
                        }
                    }
                }
                shown.forEach { entry ->
                    val state = Extensions.stateOf(entry.name)
                    val mine = settled.firstOrNull { it.name == entry.name && it.kind == entry.kind }
                    EntryCard(
                        entry,
                        installed = mine != null || state == "installed",
                        onOpen = { detail = entry },
                        onAdd = { ask(entry.source, entry.kind, entry.name) },
                    )
                }
            }

            SectionLabel("skills.sh")
            Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Txt(
                    "Search the public skills index by keyword. What it returns is a name, a repository and an install " +
                        "count; installing goes through the same Allow card as everything else.",
                    size = 14.sp, color = c.textDim, lineHeight = 20.sp,
                )
                // Its own field: the search above this section filters the catalog, and typing there used to leave
                // these two remote indexes searching for whatever the catalog filter happened to contain.
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    SearchPill(skillQuery, { skillQuery = it }, Modifier.weight(1f))
                    SmallButton(
                        if (skillHits == null) "Search" else "Again",
                        onClick = { searchSkills(skillQuery) },
                    )
                }
                skillHits?.forEach { hit ->
                    ExtensionCard(
                        icon = Ic.Scroll,
                        title = hit.name,
                        sub = hit.source + " · " + app.ocmobile.data.SkillSearch.installs(hit.installs),
                        badge = null,
                        tone = c.accent,
                    ) { ask(hit.source, "skill", hit.name) }
                }
                if (skillHits != null && skillHits!!.isEmpty()) {
                    Txt(
                        if (skillQuery.trim().length < 2) "Type at least two letters to search the index."
                        else "The index answered with nothing for that search.",
                        size = 14.sp, color = c.textDim,
                    )
                }
            }

            SectionLabel("Official MCP Registry")
            Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Txt(
                    "Live search over registry.modelcontextprotocol.io. Servers that need a desktop are marked instead of offered: a link that cannot run here is worse than no link.",
                    size = 14.sp, color = c.textDim, lineHeight = 20.sp,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    SearchPill(registryQuery, { registryQuery = it }, Modifier.weight(1f))
                    SmallButton(if (registry == null) "Search" else "Again", onClick = { searchRegistry(registryQuery) })
                    if (registry != null && cursor != null) {
                        SmallButton("More", onClick = {
                            if (!registryBusy) {
                                registryBusy = true
                                scope.launch {
                                    runCatching { Graph.api.extensionRegistry(registryQuery.trim().ifBlank { null }, cursor) }
                                        .onSuccess { registry = (registry ?: emptyList()) + it.servers; cursor = it.next }
                                    registryBusy = false
                                }
                            }
                        })
                    }
                }
                registry?.forEach { server ->
                    val source = server.source
                    ExtensionCard(
                        icon = Ic.Globe,
                        title = server.title ?: server.name,
                        sub = server.unsupported ?: server.description,
                        badge = if (source == null) "Desktop only" else server.version.takeIf { it.isNotBlank() },
                        tone = if (source == null) c.textDim else c.accent,
                    ) { if (source != null) ask(source, "mcp") }
                }
                if (registry != null && registry!!.isEmpty()) {
                    Txt("The registry answered with nothing for that search.", size = 14.sp, color = c.textDim)
                }
            }
        }
    }

    if (addLink) AddSheet({ addLink = false }) { source, k ->
        addLink = false
        ask(source, k)
    }
    detail?.let { entry ->
        // One list decides "installed", and it is the engine's: matching on the install name alone said "Add" for a
        // catalog row whose install had been named something else.
        val here = Extensions.installed.collectAsState().value.any {
            it.kind == entry.kind && (it.name == entry.name || it.catalog == entry.name)
        }
        EntrySheet(entry, here, { detail = null }) { done ->
            askFrom(entry.source, entry.kind, entry.name) { error ->
                // Parked means the Allow card is now on the screen behind this sheet, so get out of its way.
                if (error == null) detail = null
                done(error)
            }
        }
    }
    remove?.let { e ->
        app.ocmobile.ui.components.OcDialog(
            "Remove ${e.name}?", { remove = null }, confirmText = "Remove", danger = true,
            onConfirm = { remove = null; act("remove") { Extensions.remove(e.id) } },
        ) {
            Txt(
                if (e.kind == "mcp") "The server entry is deleted. Files it downloaded stay in Ubuntu."
                else "The ${e.kind} folder is deleted from this phone.",
                size = 15.sp, color = Oc.c.textDim,
            )
        }
    }
}

@Composable
private fun PendingCard(e: Extension, busy: String?, onAllow: () -> Unit, onDeny: () -> Unit) {
    val c = Oc.c
    Column(Modifier.fillMaxWidth().discoverCard().padding(16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(36.dp).clip(cardShape()).background(c.accent.copy(alpha = 0.12f)), contentAlignment = Alignment.Center) {
                Ico(iconOf(e.kind), tint = c.accent, size = 18.dp)
            }
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Txt(e.name, size = 16.sp, weight = FontWeight.Medium, maxLines = 1)
                Txt(stateWords(e), size = 13.sp, color = c.textDim, maxLines = 1)
            }
        }
        if (e.installing) {
            // "2 of 4 · apt-get install nodejs": the shape of the wait, not just the fact of it.
            e.progress?.let { line ->
                Txt(line, Modifier.padding(top = 10.dp), size = 13.sp, color = c.accent, lineHeight = 18.sp)
            }
            if (e.progressFraction >= 0f) {
                Box(Modifier.padding(top = 8.dp).fillMaxWidth().height(3.dp).clip(CircleShape).background(c.border)) {
                    Box(
                        Modifier.fillMaxWidth(e.progressFraction.coerceIn(0.04f, 1f)).height(3.dp)
                            .clip(CircleShape).background(c.accent),
                    )
                }
            }
        }
        if (e.detail.isNotBlank()) Txt(e.detail, Modifier.padding(top = 10.dp), size = 13.sp, color = c.textDim, lineHeight = 18.sp)
        if (e.kind == "mcp" && e.permissions.isNotEmpty()) {
            Txt(
                "This server will be able to use: ${e.permissions.joinToString(", ")}.",
                Modifier.padding(top = 6.dp), size = 13.sp, color = c.textDim, lineHeight = 18.sp,
            )
        }
        Row(Modifier.padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Pill(if (e.installing) "Installing…" else "Allow", onAllow, enabled = busy == null && !e.installing)
            SmallButton("Deny", onDeny)
        }
    }
}

@Composable
private fun EntryCard(entry: CatalogEntry, installed: Boolean, onOpen: () -> Unit, onAdd: () -> Unit) {
    val c = Oc.c
    Row(Modifier.fillMaxWidth().discoverCard().tap(scale = 0.98f, onClick = onOpen).padding(16.dp)) {
        Box(Modifier.size(36.dp).clip(cardShape()).background(c.accent.copy(alpha = 0.12f)), contentAlignment = Alignment.Center) {
            Ico(iconOf(entry.kind), tint = c.accent, size = 18.dp)
        }
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Txt(entry.name, Modifier.weight(1f, fill = false), size = 16.sp, weight = FontWeight.Medium, maxLines = 1)
                val warn = entry.badges.firstOrNull { it.startsWith("x86") }
                if (warn != null) {
                    Spacer(Modifier.width(8.dp))
                    Txt("desktop only", size = 12.sp, color = c.danger)
                }
            }
            if (entry.description.isNotBlank()) {
                Spacer(Modifier.height(3.dp))
                Txt(entry.description, size = 14.sp, color = c.textDim, maxLines = 2, lineHeight = 19.sp)
            }
            if (entry.badges.isNotEmpty()) {
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    entry.badges.take(2).forEach { b ->
                        Box(Modifier.clip(Oc.pill).background(c.surface).padding(horizontal = 8.dp, vertical = 3.dp)) {
                            Txt(b, size = 11.sp, color = c.textDim, maxLines = 1)
                        }
                    }
                }
            }
        }
        Spacer(Modifier.width(10.dp))
        if (installed) {
            Txt("Installed", size = 13.sp, color = c.textDim, modifier = Modifier.padding(top = 10.dp))
        } else {
            SmallButton("Add", onAdd)
        }
    }
}

@Composable
private fun ExtensionCard(
    icon: ImageVector,
    title: String,
    sub: String,
    badge: String?,
    tone: androidx.compose.ui.graphics.Color,
    trailing: (@Composable () -> Unit)? = null,
    note: String? = null,
    onClick: () -> Unit,
) {
    val c = Oc.c
    Row(Modifier.fillMaxWidth().discoverCard().tap(scale = 0.98f, onClick = onClick).padding(16.dp)) {
        Box(Modifier.size(36.dp).clip(cardShape()).background(tone.copy(alpha = 0.12f)), contentAlignment = Alignment.Center) {
            Ico(icon, tint = tone, size = 18.dp)
        }
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Txt(title, Modifier.weight(1f, fill = false), size = 16.sp, weight = FontWeight.Medium, maxLines = 1)
                if (badge != null) {
                    Spacer(Modifier.width(8.dp))
                    Txt(badge, size = 12.sp, color = c.textDim, maxLines = 1)
                }
            }
            if (sub.isNotBlank()) {
                Spacer(Modifier.height(3.dp))
                Txt(sub, size = 14.sp, color = c.textDim, maxLines = 2, lineHeight = 19.sp)
            }
            if (note != null) {
                Spacer(Modifier.height(5.dp))
                Txt(note, size = 13.sp, color = c.danger, lineHeight = 18.sp)
            }
        }
        if (trailing != null) {
            Spacer(Modifier.width(8.dp))
            Box(Modifier.padding(top = 6.dp)) { trailing() }
        }
    }
}

@Composable
private fun SearchPill(value: String, onChange: (String) -> Unit, modifier: Modifier = Modifier) {
    val c = Oc.c
    Row(
        modifier.clip(Oc.pill).background(c.surface).padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Ico(Ic.Search, tint = c.textDim, size = 18.dp)
        Spacer(Modifier.width(10.dp))
        Box(Modifier.weight(1f)) {
            if (value.isEmpty()) Txt("Search MCP servers and skills", size = 16.sp, color = c.textDim)
            BasicTextField(
                value,
                onChange,
                singleLine = true,
                textStyle = TextStyle(color = c.text, fontSize = 16.sp, fontFamily = Oc.body),
                cursorBrush = SolidColor(c.text),
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

/** One catalog entry in full: what it does, what it needs, and what it will be allowed to do. */
@Composable
private fun EntrySheet(entry: CatalogEntry, installed: Boolean, onDismiss: () -> Unit, onAdd: ((String?) -> Unit) -> Unit) {
    val c = Oc.c
    val scope = rememberCoroutineScope()
    var preview by remember { mutableStateOf<app.ocmobile.data.SkillPreview?>(null) }
    var previewBusy by remember { mutableStateOf(false) }
    var previewError by remember { mutableStateOf<String?>(null) }
    var adding by remember { mutableStateOf(false) }
    var addError by remember { mutableStateOf<String?>(null) }
    OcSheet(onDismiss, title = entry.name) {
        Column(
            Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Txt(entry.description.ifBlank { "No description." }, size = 15.sp, color = c.textDim, lineHeight = 21.sp)
            if (entry.badges.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    entry.badges.forEach { b ->
                        Txt("·  $b — ${Extensions.badgeHint[b] ?: "runs here"}", size = 13.sp, color = c.textDim, lineHeight = 18.sp)
                    }
                }
            }
            entry.requirements?.takeIf { it.isNotEmpty() }?.let { reqs ->
                Txt("Installs: ${reqs.joinToString(", ")}", size = 13.sp, color = c.textDim, lineHeight = 18.sp)
            }
            entry.permissions?.takeIf { it.isNotEmpty() }?.let { perms ->
                Txt("Android permissions: ${perms.joinToString(", ")}", size = 13.sp, color = c.textDim, lineHeight = 18.sp)
            }
            Txt(
                "Source: ${entry.source}",
                size = 13.sp, color = c.textDim, family = Oc.mono, lineHeight = 18.sp,
            )
            // A skill is instructions the agent will follow, so "add" without "read" is asking for trust. The text is
            // fetched from the raw GitHub host, capped, and shown here before anything is installed.
            if (entry.kind == "skill") {
                when {
                    preview != null -> Column {
                        Txt(
                            if (preview!!.truncated) "SKILL.md (first 200 KB)" else "SKILL.md",
                            size = 13.sp, color = c.textDim, weight = FontWeight.Medium,
                        )
                        Spacer(Modifier.height(6.dp))
                        if (preview!!.markdown.isBlank()) {
                            // An empty frame reads as a broken screen. Say what the file is instead.
                            Txt("Its SKILL.md is empty: installing it would add a skill with no instructions.", size = 13.sp, color = c.danger, lineHeight = 18.sp)
                        } else {
                            Box(
                                Modifier.fillMaxWidth().heightIn(max = 280.dp).clip(Oc.round(14.dp))
                                    .background(c.bg).border(1.dp, c.border, Oc.round(14.dp))
                                    .verticalScroll(rememberScrollState()).padding(12.dp),
                            ) {
                                Txt(preview!!.markdown, size = 12.sp, family = Oc.mono, lineHeight = 17.sp)
                            }
                        }
                    }
                    previewError != null -> Txt(previewError!!, size = 13.sp, color = c.danger, lineHeight = 18.sp)
                    else -> SmallButton(
                        if (previewBusy) "Reading…" else "Read SKILL.md",
                        onClick = {
                            if (previewBusy) return@SmallButton
                            previewBusy = true
                            previewError = null
                            scope.launch {
                                runCatching { Extensions.preview(entry.source) }
                                    .onSuccess { preview = it }
                                    .onFailure { previewError = it.message ?: "Could not read it" }
                                previewBusy = false
                            }
                        },
                    )
                }
            }
            addError?.let { Txt(it, size = 13.sp, color = c.danger, lineHeight = 18.sp) }
            Pill(
                text = when {
                    adding -> "Asking…"
                    installed -> "Installed"
                    else -> "Add ${entry.kind.uppercase()}"
                },
                onClick = {
                    adding = true
                    addError = null
                    onAdd { error ->
                        adding = false
                        addError = error
                    }
                },
                modifier = Modifier.fillMaxWidth(),
                enabled = !adding && !installed,
                icon = if (installed) Ic.Check else null,
            )
        }
    }
}

/** Add from a link: a GitHub repository, an npm or PyPI package, or a remote MCP endpoint. */
@Composable
private fun AddSheet(onDismiss: () -> Unit, onAdd: (String, String?) -> Unit) {
    val c = Oc.c
    var source by remember { mutableStateOf("") }
    var kind by remember { mutableStateOf("mcp") }
    OcSheet(onDismiss, title = "Add from a link") {
        Column(
            Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 20.dp).padding(bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Txt(
                "owner/repo, owner/repo@skill, a GitHub link, npm:package, pypi:package, uvx:package, or an https MCP endpoint.",
                size = 14.sp, color = c.textDim, lineHeight = 20.sp,
            )
            OcTextField(source, { source = it }, placeholder = "LaurieWired/GhidraMCP", mono = true)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf("mcp" to "MCP", "skill" to "Skill").forEach { (key, label) ->
                    val on = kind == key
                    Box(
                        Modifier.clip(Oc.pill)
                            .then(if (on) Modifier.background(c.text) else Modifier.border(1.dp, c.border, Oc.pill))
                            .tap { kind = key }.padding(horizontal = 14.dp, vertical = 8.dp),
                    ) { Txt(label, size = 14.sp, color = if (on) c.bg else c.textDim, weight = FontWeight.Medium) }
                }
            }
            Pill("Ask to install", { onAdd(source.trim(), kind) }, Modifier.fillMaxWidth(), enabled = source.isNotBlank())
        }
    }
}

/**
 * An install that failed, with the reason it failed and a way to run it again.
 *
 * The reason was already in the record — the engine keeps the failing command's last line in `message` — and the card
 * dropped it, which left "Failed · github:owner/repo": a state, no cause, and no button. Retry approves the same
 * record again, so it is the exact plan that failed rather than a fresh guess.
 */
@Composable
private fun FailedCard(e: Extension, busy: String?, onRetry: () -> Unit, onRemove: () -> Unit) {
    val c = Oc.c
    Column(Modifier.fillMaxWidth().discoverCard().padding(16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(36.dp).clip(cardShape()).background(c.danger.copy(alpha = 0.12f)), contentAlignment = Alignment.Center) {
                Ico(iconOf(e.kind), tint = c.danger, size = 18.dp)
            }
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Txt(e.name, size = 16.sp, weight = FontWeight.Medium, maxLines = 1)
                Txt(e.source.ifBlank { e.catalog }, size = 13.sp, color = c.textDim, maxLines = 1)
            }
        }
        Txt(
            e.message.takeIf { it.isNotBlank() && it != "Failed" } ?: "The install stopped without saying why. Run it again to see the failing step.",
            Modifier.padding(top = 10.dp),
            size = 13.sp, color = c.danger, lineHeight = 18.sp,
        )
        Row(Modifier.padding(top = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            val working = busy == "retry" || busy == e.id
            app.ocmobile.ui.components.SmallButton(if (working) "Retrying…" else "Retry", { if (!working) onRetry() }, filled = true)
            app.ocmobile.ui.components.SmallButton("Remove", onRemove, danger = true)
        }
    }
}
