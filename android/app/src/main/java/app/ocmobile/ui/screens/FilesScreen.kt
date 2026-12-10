package app.ocmobile.ui.screens

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.ocmobile.Graph
import app.ocmobile.data.PhoneFiles
import app.ocmobile.ui.Nav
import app.ocmobile.ui.components.IconBtn
import app.ocmobile.ui.components.Ico
import app.ocmobile.ui.components.SectionLabel
import app.ocmobile.ui.components.SmallButton
import app.ocmobile.ui.components.TopBar
import app.ocmobile.ui.components.Txt
import app.ocmobile.ui.components.tap
import app.ocmobile.ui.theme.Ic
import app.ocmobile.ui.theme.Oc
import app.ocmobile.ui.theme.screenBackdrop

/**
 * Settings → Phone files: how much of the phone the agent may see.
 *
 * The default is workspace-only, and the two wider modes cannot be switched on by accident: choosing one without
 * Android's All-Files switch sends you straight to that switch, and the engine is told the mode at start, so a mode
 * the phone has not granted is a bind that does not exist and a policy that refuses every external path.
 */
@Composable
fun FilesScreen(nav: Nav) {
    val c = Oc.c
    val ctx = LocalContext.current
    var mode by remember { mutableStateOf(PhoneFiles.mode()) }
    var granted by remember { mutableStateOf(PhoneFiles.granted(ctx)) }
    var reload by remember { mutableIntStateOf(0) }
    // The mount is fixed when the engine starts, so a change here is a promise for the next start, not a live switch.
    var applyNext by remember { mutableStateOf(false) }

    // Coming back from Android's settings: re-read the switch, and re-read the mode in case it was changed there.
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        granted = PhoneFiles.granted(ctx)
        mode = PhoneFiles.mode()
        reload++
    }
    LaunchedEffect(reload) { granted = PhoneFiles.granted(ctx) }

    // Android's All-Files screen does not always come back through the launcher above: on some phones it is a system
    // dialog that simply closes, and on others the switch is flipped from a notification. Re-reading on every resume is
    // what makes the row say "granted" the moment it is true, instead of after a restart of the screen.
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current
    androidx.compose.runtime.DisposableEffect(lifecycle) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                val now = PhoneFiles.granted(ctx)
                if (now != granted) granted = now
                val saved = PhoneFiles.mode()
                if (saved != mode) mode = saved
            }
        }
        lifecycle.lifecycle.addObserver(observer)
        onDispose { lifecycle.lifecycle.removeObserver(observer) }
    }

    Column(Modifier.fillMaxSize().screenBackdrop("Files1")) {
        TopBar("Phone files", left = { IconBtn(Ic.Back, { nav.pop() }) })
        Column(
            Modifier.weight(1f).verticalScroll(rememberScrollState()).navigationBarsPadding().padding(bottom = 32.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Txt(
                "The agent runs inside Ubuntu on this phone. By default it can only see this project's folder and WideCode's own files — an agent that can read every photo you have ever taken is an agent that can leak them.",
                Modifier.padding(horizontal = 20.dp), size = 15.sp, color = c.textDim, lineHeight = 21.sp,
            )

            SectionLabel("What it may see")
            Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                PhoneFiles.Mode.values().forEach { m ->
                    ModeCard(m, chosen = m == mode) {
                        mode = m
                        PhoneFiles.set(m)
                        applyNext = true
                        if (m != PhoneFiles.Mode.WORKSPACE && !granted) {
                            runCatching { PhoneFiles.requestIntent(ctx)?.let { ask.launch(it) } }
                        }
                    }
                }
            }

            SectionLabel("Android permission")
            Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                    Modifier.fillMaxWidth().clip(Oc.round(18.dp)).background(c.surface).border(1.dp, c.border, Oc.round(18.dp)).padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(
                        Modifier.size(34.dp).clip(RoundedCornerShape(10.dp)).background(if (granted) c.accent.copy(alpha = 0.14f) else c.surface),
                        contentAlignment = Alignment.Center,
                    ) { Ico(if (granted) Ic.Check else Ic.Shield, tint = if (granted) c.accent else c.textDim, size = 18.dp) }
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Txt(if (granted) "All-Files Access granted" else "All-Files Access off", size = 16.sp, weight = FontWeight.Medium)
                        Spacer(Modifier.height(2.dp))
                        Txt(PhoneFiles.status(ctx), size = 13.sp, color = c.textDim, lineHeight = 18.sp)
                    }
                    if (!granted) SmallButton("Open", onClick = {
                        val intent = PhoneFiles.requestIntent(ctx)
                        if (intent != null) runCatching { ask.launch(intent) }
                        else (ctx as? android.app.Activity)?.let { PhoneFiles.openSettings(it) }
                    })
                }
                if (mode != PhoneFiles.Mode.WORKSPACE && granted) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        SmallButton("Reopen the switch", onClick = {
                            runCatching { PhoneFiles.requestIntent(ctx)?.let { ask.launch(it) } }
                        })
                    }
                }
                // The PRoot bind is built when the engine process is built, so a new mode takes effect on the next
                // start. Saying that once, with the button that does it, is the difference between "nothing happened"
                // and "this is when it happens".
                if (applyNext) {
                    Txt(
                        "${PhoneFiles.GUEST} is mounted when the engine starts: restart it once to apply this mode. Open chats are closed by the restart.",
                        size = 13.sp, color = Oc.c.textDim, lineHeight = 18.sp,
                    )
                    SmallButton("Restart engine now", onClick = {
                        applyNext = false
                        Graph.runtime.restartServer()
                        Graph.chats.toasts.tryEmit("Restarting: the phone's storage is remounted")
                    })
                }
            }

            SectionLabel("Where it appears")
            Column(Modifier.padding(horizontal = 20.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Txt(
                    "The phone's storage is mounted at ${PhoneFiles.GUEST} inside Ubuntu. Ask the agent to look at a file by that path — for example ${PhoneFiles.GUEST}/Download/report.csv — and it copies it into the workspace before working on it.",
                    size = 14.sp, color = c.textDim, lineHeight = 20.sp,
                )
                Txt(
                    "In \"Read & copy\" the agent's file tools ask before every write, and the answer is never remembered for a path on your phone: changing one of your files always goes through the Allow/Deny card. A shell command the agent runs is not covered by that card — the mode guards the agent, it does not lock the filesystem.",
                    size = 14.sp, color = c.textDim, lineHeight = 20.sp,
                )
            }
        }
    }
}

@Composable
private fun ModeCard(mode: PhoneFiles.Mode, chosen: Boolean, onClick: () -> Unit) {
    val c = Oc.c
    val shape = Oc.round(18.dp)
    Row(
        Modifier.fillMaxWidth().clip(shape)
            .background(if (chosen) c.accent.copy(alpha = 0.10f) else c.surface)
            .border(1.dp, if (chosen) c.accent else c.border, shape)
            .tap(scale = 0.98f, onClick = onClick).padding(16.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Box(Modifier.size(20.dp).clip(RoundedCornerShape(10.dp)).border(1.5.dp, if (chosen) c.accent else c.border, RoundedCornerShape(10.dp)), contentAlignment = Alignment.Center) {
            if (chosen) Box(Modifier.size(10.dp).clip(RoundedCornerShape(5.dp)).background(c.accent))
        }
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Txt(mode.title, size = 16.sp, weight = FontWeight.Medium)
            Spacer(Modifier.height(3.dp))
            Txt(mode.subtitle, size = 14.sp, color = c.textDim, lineHeight = 19.sp)
        }
    }
}
