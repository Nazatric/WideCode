package app.ocmobile.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.ocmobile.data.Todo
import app.ocmobile.ui.theme.Ic
import app.ocmobile.ui.theme.Oc

/**
 * The agent's plan over the input while it works, like Claude Code's task list: "Progress 2/4" and the step
 * it is on, and under it every step with an empty ring, a half ring for the current one and a check for the
 * done ones. A tap on the header folds it to one line. It comes from OpenCode's todo list, so it follows the
 * agent live. When the agent stops it folds to one line and stays until the next message asks for something else.
 */
@Composable
fun ProgressCard(todos: List<Todo>, working: Boolean, sessionId: String, fresh: Boolean) {
    val c = Oc.c
    val steps = todos.filter { it.status != "cancelled" }
    val done = steps.count { it.status == "completed" }
    // a finished plan stays while it belongs to the last reply
    val show = steps.size >= 2 && (working || done < steps.size || fresh)
    // open while the agent works, folded to one line when it stops; a tap decides for good
    var userOpen by rememberSaveable(sessionId) { mutableStateOf<Boolean?>(null) }
    val open = userOpen ?: working
    AnimatedVisibility(show, enter = fadeIn(tween(140)) + expandVertically(tween(160)), exit = fadeOut(tween(100)) + shrinkVertically(tween(140))) {
        val current = steps.firstOrNull { it.status == "in_progress" } ?: steps.firstOrNull { it.status == "pending" }
        val turn by animateFloatAsState(if (open) 0f else -90f, tween(140), label = "progressChevron")
        Column(
            Modifier.padding(horizontal = 12.dp, vertical = 4.dp).fillMaxWidth().clip(Oc.round(20.dp))
                // solid: the reply under it must not show through the steps
                .background(c.bg.copy(alpha = 1f)).background(androidx.compose.ui.graphics.lerp(c.surface, c.surfaceHigh, 0.5f))
                .border(1.dp, c.border, Oc.round(20.dp)).animateContentSize(tween(140)),
        ) {
            Row(
                Modifier.fillMaxWidth().tap(scale = 1f) { userOpen = !open }.padding(start = 16.dp, end = 12.dp, top = 12.dp, bottom = if (open) 6.dp else 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                ProgressRing(done, steps.size)
                Spacer(Modifier.width(10.dp))
                Txt("Progress", size = 15.sp, weight = FontWeight.SemiBold)
                Txt(" $done/${steps.size}", size = 15.sp, weight = FontWeight.SemiBold, raw = true)
                if (current != null && !open) {
                    Spacer(Modifier.width(10.dp))
                    Txt(current.content, Modifier.weight(1f), size = 15.sp, color = c.textDim, maxLines = 1, raw = true)
                } else Spacer(Modifier.weight(1f))
                Ico(Ic.ChevronDown, tint = c.textDim, size = 18.dp, modifier = Modifier.rotate(turn))
            }
            if (open) Column(
                Modifier.padding(start = 16.dp, end = 16.dp, bottom = 12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                steps.forEach { t ->
                    Row(verticalAlignment = Alignment.Top) {
                        Box(Modifier.padding(top = 2.dp)) { StepMark(t.status) }
                        Spacer(Modifier.width(10.dp))
                        // the agent's own words, never translated; a done step is struck through
                        androidx.compose.material3.Text(
                            t.content, Modifier.weight(1f), fontSize = 15.sp, lineHeight = 20.sp, maxLines = 2, fontFamily = Oc.body,
                            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                            color = when (t.status) { "completed" -> c.textDim; "in_progress" -> c.text; else -> c.text.copy(alpha = 0.82f) },
                            fontWeight = if (t.status == "in_progress") FontWeight.Medium else null,
                            textDecoration = if (t.status == "completed") TextDecoration.LineThrough else null,
                        )
                    }
                }
            }
        }
    }
}

/** The header's mark: a thin ring that fills up as steps get done. */
@Composable
private fun ProgressRing(done: Int, total: Int) {
    val c = Oc.c
    val part by animateFloatAsState(if (total == 0) 0f else done.toFloat() / total, tween(220), label = "progressRing")
    Box(Modifier.size(18.dp).drawBehind {
        val sw = 2.dp.toPx(); val inset = sw / 2
        val tl = androidx.compose.ui.geometry.Offset(inset, inset)
        val sz = androidx.compose.ui.geometry.Size(size.width - sw, size.height - sw)
        drawArc(c.text.copy(alpha = 0.16f), 0f, 360f, false, tl, sz, style = Stroke(sw))
        if (part > 0f) drawArc(c.ok, -90f, 360f * part, false, tl, sz, style = Stroke(sw, cap = androidx.compose.ui.graphics.StrokeCap.Round))
    })
}

/** Empty ring to do, a half-filled ring for the step in hand, a check in a ring when it's done. */
@Composable
internal fun StepMark(status: String) {
    val c = Oc.c
    when (status) {
        "completed" -> Box(Modifier.size(18.dp).clip(CircleShape).border(1.5.dp, c.ok, CircleShape), contentAlignment = Alignment.Center) {
            Ico(Ic.Check, tint = c.ok, size = 12.dp)
        }
        "in_progress" -> Box(Modifier.size(18.dp).clip(CircleShape).border(1.5.dp, c.text, CircleShape).drawBehind {
            drawArc(c.text, -90f, 180f, true, androidx.compose.ui.geometry.Offset(4.dp.toPx(), 4.dp.toPx()),
                androidx.compose.ui.geometry.Size(size.width - 8.dp.toPx(), size.height - 8.dp.toPx()))
        })
        else -> Box(Modifier.size(18.dp).clip(CircleShape).border(1.5.dp, c.textDim.copy(alpha = 0.6f), CircleShape))
    }
}
