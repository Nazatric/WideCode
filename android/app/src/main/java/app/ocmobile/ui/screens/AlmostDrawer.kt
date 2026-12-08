package app.ocmobile.ui.screens

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.ocmobile.Graph
import app.ocmobile.api.Session
import app.ocmobile.data.ChatKind
import app.ocmobile.ui.Nav
import app.ocmobile.ui.Route
import app.ocmobile.ui.components.CloudMark
import app.ocmobile.ui.components.Ico
import app.ocmobile.ui.components.Txt
import app.ocmobile.ui.components.WorkDot
import app.ocmobile.ui.components.tap
import app.ocmobile.ui.theme.Ic
import app.ocmobile.ui.theme.Oc
import app.ocmobile.ui.theme.rememberMotionEnabled

/**
 * The side menu in WideCode's new design: the WideCode mark on top, sections as plain lines, a hairline,
 * then the chats; search and a new chat button sit at the bottom. When the menu opens, its rows rise
 * into place one after another (20 ms apart, 150 ms each).
 */
@Composable
fun AlmostDrawer(nav: Nav, shown: Boolean, close: () -> Unit) {
    val c = Oc.c
    val prefs = Graph.prefs
    val sessions = Graph.chats.chatsOnly(Graph.chats.sessions.collectAsState().value)
    val statuses by Graph.chats.statuses.collectAsState()
    val loaded = Graph.chats.loaded.collectAsState().value
    val pinnedIds = prefs.pinnedSet()
    val pinned = if (prefs.drawerPinned) sessions.filter { it.id in pinnedIds } else emptyList()
    val recent = sessions.filter { !prefs.drawerPinned || it.id !in pinnedIds }.let { l -> prefs.drawerRecent.toIntOrNull()?.let { l.take(it) } ?: l }
    fun go(r: Route) { close(); nav.root(r) }
    val navBar = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    // settings live in the header, so the list doesn't repeat them
    val sections = DrawerSections.shown().filter { it.key != "settings" }
    // the order rows rise in: header, sections, the line, then headings and chats
    val first = if (prefs.drawerHeader) 1 else 0
    val after = first + sections.size + 1

    Box(Modifier.fillMaxSize().background(c.bg)) {
        androidx.compose.runtime.key(prefs.group()) {
            LazyColumn(Modifier.fillMaxSize().statusBarsPadding(), contentPadding = PaddingValues(bottom = 116.dp + navBar)) {
                if (prefs.drawerHeader) item {
                    Row(Modifier.fillMaxWidth().padding(start = 24.dp, end = 16.dp, top = 16.dp, bottom = 14.dp).rise(0, shown), verticalAlignment = Alignment.CenterVertically) {
                        CloudMark(30.sp, Modifier.weight(1f))
                        LineButton(Ic.Sliders, "Settings") { go(Route.Settings) }
                        Spacer(Modifier.width(10.dp))
                        Box(Modifier.size(48.dp).clip(CircleShape).border(1.dp, c.border, CircleShape)) { Avatar(48.dp) { go(Route.Profile) } }
                    }
                }
                item {
                    Box(Modifier.padding(top = 4.dp)) {
                        androidx.compose.foundation.layout.Column {
                            sections.forEachIndexed { k, s -> Line(s.label, s.icon, Modifier.rise(first + k, shown)) { go(s.route) } }
                        }
                    }
                    if (sections.isNotEmpty()) Box(Modifier.padding(horizontal = 24.dp, vertical = 14.dp).fillMaxWidth().height(1.dp).background(c.border).rise(after - 1, shown))
                }
                if (pinned.isNotEmpty()) {
                    item { Label("Pinned", Modifier.rise(after, shown)) }
                    itemsIndexed(pinned, key = { _, it -> "p" + it.id }) { k, it -> ChatLine(it, statuses[it.id], nav, close, Modifier.rise(after + 1 + k, shown)) }
                }
                if (!loaded && recent.isEmpty() && pinned.isEmpty()) {
                    item { app.ocmobile.ui.components.Skeleton(Modifier.padding(horizontal = 24.dp, vertical = 14.dp), lines = 5, height = 16.dp) }
                } else if (prefs.group() != "none") {
                    val needIds = (Graph.chats.questions.value.map { it.sessionID } + Graph.chats.permissions.value.map { it.sessionID }).toSet()
                    listGroups(recent, prefs.group(), statuses.keys, needIds, Graph.chats.doneUnseen.value).forEach { (label, list) ->
                        item(key = "h$label") { Label(label, Modifier.rise(after, shown)) }
                        itemsIndexed(list, key = { _, it -> "r" + it.id }) { k, it -> ChatLine(it, statuses[it.id], nav, close, Modifier.rise(after + 1 + k, shown)) }
                    }
                } else {
                    item { Label("Recents", Modifier.rise(after, shown)) }
                    itemsIndexed(recent, key = { _, it -> "r" + it.id }) { k, it -> ChatLine(it, statuses[it.id], nav, close, Modifier.rise(after + 1 + k, shown)) }
                }
                if (loaded && recent.isEmpty() && pinned.isEmpty()) item { Txt("No chats yet", Modifier.padding(start = 24.dp, top = 6.dp), size = 15.sp, color = c.textDim) }
            }
        }

        // search and a new chat: the list fades out under them on a flat gradient of the page color
        Row(
            Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                .background(Brush.verticalGradient(0f to c.bg.copy(alpha = 0f), 0.42f to c.bg, 1f to c.bg))
                .navigationBarsPadding()
                .padding(start = 16.dp, end = 16.dp, top = 40.dp, bottom = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (prefs.drawerSearch) {
                Row(
                    Modifier.weight(1f).height(56.dp).clip(CircleShape).background(c.surface).border(1.dp, c.border, CircleShape)
                        .tap(scale = 0.98f) { SearchHandoff.pending = true; go(Route.Recents) }.padding(horizontal = 18.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) { Ico(Ic.Search, tint = c.textDim, size = 21.dp); Spacer(Modifier.width(12.dp)); Txt("Search", size = 17.sp, color = c.textDim) }
                Spacer(Modifier.width(10.dp))
            } else Spacer(Modifier.weight(1f))
            Row(
                Modifier.height(56.dp).clip(CircleShape).background(c.text).tap { go(Route.Home) }.padding(horizontal = 20.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Ico(Ic.Edit, tint = c.bg, size = 21.dp)
                if (!prefs.drawerSearch) { Spacer(Modifier.width(10.dp)); Txt("New chat", size = 17.sp, color = c.bg, weight = FontWeight.Medium) }
            }
        }
    }
}

/** A row rises 8 dp into place and fades in when the menu opens; the first eight go one after another. */
private fun Modifier.rise(index: Int, shown: Boolean): Modifier = composed {
    if (!rememberMotionEnabled()) return@composed this
    val p by animateFloatAsState(
        if (shown) 1f else 0f,
        if (shown) tween(150, delayMillis = 20 * index.coerceAtMost(8), easing = FastOutSlowInEasing) else tween(0),
        label = "rise",
    )
    val dy = with(LocalDensity.current) { 8.dp.toPx() }
    graphicsLayer { alpha = p; translationY = (1f - p) * dy }
}

@Composable
private fun Label(text: String, modifier: Modifier = Modifier) =
    Txt(text, modifier.padding(start = 24.dp, top = 18.dp, bottom = 8.dp), size = 14.sp, color = Oc.c.textDim, weight = FontWeight.Medium)

/** A round button outlined with a 1px line. */
@Composable
private fun LineButton(icon: ImageVector, description: String, onClick: () -> Unit) {
    val c = Oc.c
    Box(Modifier.size(48.dp).clip(CircleShape).border(1.dp, c.border, CircleShape).tap(onClick = onClick), contentAlignment = Alignment.Center) {
        Ico(icon, tint = c.text, size = 22.dp, contentDescription = description)
    }
}

/** A section of the menu: a line icon and the name. */
@Composable
private fun Line(label: String, icon: ImageVector, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val c = Oc.c
    Row(
        modifier.padding(horizontal = 12.dp).fillMaxWidth().clip(RoundedCornerShape(14.dp)).tap(scale = 0.98f, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = if (Graph.prefs.drawerCompact) 6.dp else 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // the icon sits in a ring with a 1px line: a big, easy target that still stays flat
        Box(Modifier.size(42.dp).clip(CircleShape).border(1.dp, c.border, CircleShape), contentAlignment = Alignment.Center) {
            Ico(icon, tint = c.text, size = 21.dp)
        }
        Spacer(Modifier.width(16.dp))
        Txt(label, Modifier.weight(1f), size = 18.sp, weight = FontWeight.Medium)
        Ico(Ic.ChevronRight, tint = c.textDim, size = 18.dp)
    }
}

@Composable
private fun ChatLine(s: Session, status: String?, nav: Nav, close: () -> Unit, modifier: Modifier = Modifier) {
    val c = Oc.c
    var actions by remember { mutableStateOf(false) }
    val current = (nav.current as? Route.Chat)?.id == s.id
    val needs = Graph.chats.questions.collectAsState().value.any { it.sessionID == s.id } || Graph.chats.permissions.collectAsState().value.any { it.sessionID == s.id }
    Row(
        modifier.padding(horizontal = 12.dp).fillMaxWidth().clip(RoundedCornerShape(12.dp))
            .background(if (current || actions) c.surfaceHigh else Color.Transparent)
            .tap(scale = 1f, onLongClick = { actions = true }) { close(); nav.openChat(s.id) }
            .padding(horizontal = 14.dp, vertical = if (Graph.prefs.drawerCompact) 11.dp else 15.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Start,
    ) {
        SessionActionsMenu(s, actions) { actions = false }
        if (Graph.prefs.drawerChatIcons) {
            Ico(
                when (ChatKind.of(s)) {
                    ChatKind.Code -> Ic.Code
                    ChatKind.Task -> Ic.ListCheck
                    ChatKind.Research -> Ic.Globe
                    ChatKind.Writing -> Ic.Edit
                    ChatKind.Talk -> Ic.Chat
                },
                tint = c.textDim, size = 20.dp,
            )
            Spacer(Modifier.width(14.dp))
        }
        Txt(s.displayTitle, Modifier.weight(1f), size = 17.sp, maxLines = 1, raw = true)
        val all = Graph.chats.allSessions.collectAsState().value
        val helpers = remember(all, s.id) { all.values.count { it.parentID == s.id } }
        if (helpers > 0 && Graph.prefs.drawerHelpers) {
            Spacer(Modifier.width(10.dp))
            Row(Modifier.clip(CircleShape).border(1.dp, c.border, CircleShape).padding(horizontal = 8.dp, vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                Ico(Ic.Users, tint = c.textDim, size = 12.dp); Spacer(Modifier.width(4.dp))
                Txt("$helpers", size = 12.sp, color = c.textDim)
            }
        }
        val done = s.id in Graph.chats.doneUnseen.collectAsState().value
        if (Graph.prefs.drawerStatus && (needs || status != null || done)) {
            Spacer(Modifier.width(12.dp))
            if (needs) Box(Modifier.size(9.dp).clip(CircleShape).background(c.text))
            else WorkDot(working = status != null && !done, size = 9.dp)
        }
    }
}
