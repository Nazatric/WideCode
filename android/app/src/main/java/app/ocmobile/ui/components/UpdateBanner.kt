package app.ocmobile.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.ocmobile.Graph
import app.ocmobile.data.Updates
import app.ocmobile.ui.theme.Ic
import app.ocmobile.ui.theme.Oc

/**
 * "OpenCode 1.20.0 available · Update" — one line, dismissible, never in the way.
 *
 * A newer engine is not an emergency, so this is a row above the chat and not a dialog: the tap runs the existing
 * verified update flow (download, SHA-256, smoke test on a spare port, atomic swap, rollback), the X says "not this
 * one" for that exact version, and the next version asks again.
 */
@Composable
fun UpdateBanner() {
    val text = Updates.banner ?: return
    if (Graph.devices.isRemote) return
    val c = Oc.c
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    Row(
        Modifier.padding(horizontal = 16.dp, vertical = 4.dp).fillMaxWidth()
            .clip(CircleShape).background(c.surface).border(1.dp, c.border, CircleShape)
            .tap(scale = 0.98f) { Updates.update(ctx, scope) }
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Ico(Ic.Download, tint = c.accent, size = 18.dp)
        Spacer(Modifier.width(10.dp))
        Txt(text, Modifier.weight(1f), size = 14.sp, color = c.text, maxLines = 1)
        SmallButton("Later", onClick = { Updates.dismiss() })
    }
}
