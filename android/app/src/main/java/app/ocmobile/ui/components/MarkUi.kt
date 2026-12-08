package app.ocmobile.ui.components

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.ocmobile.ui.theme.Oc
import app.ocmobile.ui.theme.rememberMotionEnabled
import kotlinx.coroutines.delay

/**
 * The WideCode mark: a bracket pair around a slash, the same geometry as `res/drawable/ic_widecode.xml` and the
 * launcher icon. Every surface that used to draw the cloud mascot draws this instead, so the app has one identity
 * and no character art.
 */
private const val L_TOP = 0.22f
private const val L_MID = 0.50f
private const val L_BOT = 0.78f
private const val L_IN = 0.10f
private const val L_OUT = 0.34f
private const val R_IN = 0.90f
private const val R_OUT = 0.66f
private const val SLASH_TOP_X = 0.57f
private const val SLASH_BOT_X = 0.43f
private const val SLASH_TOP_Y = 0.26f
private const val SLASH_BOT_Y = 0.74f

/**
 * Draws the mark in a square of [size] with its top left corner at [x], [y]. [ink] is the bracket colour and
 * [accent] the slash; [alpha] fades the whole thing (an ambient backdrop uses a small one).
 */
internal fun DrawScope.drawMark(
    x: Float,
    y: Float,
    size: Float,
    ink: Color,
    accent: Color,
    alpha: Float = 1f,
) {
    val stroke = (size * 0.085f).coerceAtLeast(1f)
    fun px(v: Float) = x + v * size
    fun py(v: Float) = y + v * size
    val line = Stroke(width = stroke, cap = StrokeCap.Square, join = StrokeJoin.Miter)
    // the bracket pair as two strokes, each opening toward the middle
    drawPath(
        Path().apply {
            moveTo(px(L_OUT), py(L_TOP)); lineTo(px(L_IN), py(L_MID)); lineTo(px(L_OUT), py(L_BOT))
        },
        ink.copy(alpha = ink.alpha * alpha),
        style = line,
    )
    drawPath(
        Path().apply {
            moveTo(px(R_OUT), py(L_TOP)); lineTo(px(R_IN), py(L_MID)); lineTo(px(R_OUT), py(L_BOT))
        },
        ink.copy(alpha = ink.alpha * alpha),
        style = line,
    )
    // the slash through it, leaning with the reading direction
    drawLine(
        accent.copy(alpha = accent.alpha * alpha),
        Offset(px(SLASH_TOP_X), py(SLASH_TOP_Y)),
        Offset(px(SLASH_BOT_X), py(SLASH_BOT_Y)),
        strokeWidth = stroke * 0.92f,
        cap = StrokeCap.Square,
    )
}

/** A frame counter that advances every [periodMs] and stops when the user asked for less motion. */
@Composable
private fun rememberSteps(periodMs: Long): State<Int> {
    val motion = rememberMotionEnabled()
    return produceState(0, motion) {
        while (motion) {
            delay(periodMs)
            value++
        }
    }
}

/**
 * The app's mark where the cloud used to sit: onboarding, the home greeting, voice mode.
 * [thinking] gives it a slow breath so a turn in progress still looks alive; [interactive], [watching], [onReact]
 * and [cue] are kept so call sites read the same, but there is no character left to pet or to watch back.
 */
@Composable
fun AmbientMark(
    modifier: Modifier,
    thinking: Boolean = false,
    interactive: Boolean = true,
    watching: Boolean = false,
    onReact: ((String) -> Unit)? = null,
    cue: Any? = null,
) {
    val c = Oc.c
    val motion = rememberMotionEnabled()
    val breath = if (motion && thinking) {
        val t = rememberInfiniteTransition(label = "mark")
        val v by t.animateFloat(
            0.55f, 1f,
            infiniteRepeatable(tween(1500, easing = FastOutSlowInEasing), RepeatMode.Reverse),
            label = "breath",
        )
        v
    } else 1f
    Canvas(modifier) {
        val side = minOf(size.width, size.height)
        drawMark(
            (size.width - side) / 2,
            (size.height - side) / 2,
            side,
            c.text,
            c.accent,
            alpha = breath,
        )
    }
}

/** The mark at [size], the icon that used to be a mini cloud. */
@Composable
fun MiniMark(size: Dp) {
    val c = Oc.c
    Canvas(Modifier.size(size)) { drawMark(0f, 0f, this.size.width, c.text, c.accent) }
}

/** The mark at [size] in a mood colour, with a spark that runs while work is in flight. */
@Composable
fun MarkWorkGlyph(work: Work, size: Dp) {
    val c = Oc.c
    val f = rememberSteps(if (work == Work.Wait) 260 else 150).value
    Canvas(Modifier.size(size)) {
        val side = this.size.width
        drawMark(0f, 0f, side, c.text, c.accent)
        // three cells walking along the top right: the only movement left, and it says "still working"
        val step = f % 6
        val cell = side * 0.09f
        for (i in 0..2) {
            val lit = i == step
            drawRect(
                if (lit) c.accent else c.textDim.copy(alpha = 0.35f),
                Offset(side * 0.62f + (i - 1) * cell, side * 0.02f),
                androidx.compose.ui.geometry.Size(cell, cell),
            )
        }
    }
}

/** How a reply ended: the mark in the outcome's colour. */
@Composable
fun MarkOutcomeGlyph(ok: Boolean, size: Dp) {
    val c = Oc.c
    val tint = if (ok) c.ok else c.danger
    Canvas(Modifier.size(size)) { drawMark(0f, 0f, this.size.width, tint, tint.copy(alpha = 0.7f)) }
}

/** The work indicator: the mark and a label with running dots. */
@Composable
internal fun MarkThinking(work: Work, modifier: Modifier) {
    val c = Oc.c
    val dots = rememberSteps(420).value % 4
    Row(modifier.padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
        MarkWorkGlyph(work, 32.dp)
        Spacer(Modifier.width(10.dp))
        Txt(work.label + ".".repeat(dots), size = 15.sp, color = c.textDim)
    }
}

// ---------- anonymous chat ----------

/**
 * The anonymous-chat badge: the same mark as a dashed outline, so it reads as "this one is not written down"
 * without being a second character. [active] means anonymous mode is on and the outline is brighter.
 */
@Composable
fun BadgeMark(size: Dp, active: Boolean = true, eyesLook: Boolean = false, blinks: Boolean = true) {
    val c = Oc.c
    val line = if (active) c.text else c.textDim
    Canvas(Modifier.size(size)) {
        val side = this.size.width
        val sw = (side / 22f).coerceAtLeast(1.5f)
        val inset = sw / 2
        fun px(v: Float) = inset + v * (side - inset * 2)
        val stroke = Stroke(
            sw,
            cap = StrokeCap.Square,
            join = StrokeJoin.Miter,
            pathEffect = androidx.compose.ui.graphics.PathEffect.dashPathEffect(floatArrayOf(sw * 1.6f, sw * 1.3f)),
        )
        drawPath(
            Path().apply {
                moveTo(px(L_OUT), px(L_TOP)); lineTo(px(L_IN), px(L_MID)); lineTo(px(L_OUT), px(L_BOT))
            },
            line,
            style = stroke,
        )
        drawPath(
            Path().apply {
                moveTo(px(R_OUT), px(L_TOP)); lineTo(px(R_IN), px(L_MID)); lineTo(px(R_OUT), px(L_BOT))
            },
            line,
            style = stroke,
        )
        drawPath(
            Path().apply {
                moveTo(px(SLASH_TOP_X), px(SLASH_TOP_Y)); lineTo(px(SLASH_BOT_X), px(SLASH_BOT_Y))
            },
            c.accent,
            style = stroke,
        )
    }
}

/** Round header button with the badge: turns anonymous chat on and off. */
@Composable
fun BadgeButton(active: Boolean, onClick: () -> Unit) {
    val c = Oc.c
    Box(
        Modifier.size(48.dp).clip(CircleShape)
            .background(if (active) c.text.copy(alpha = 0.12f) else c.surfaceHigh.copy(alpha = 0.7f))
            .border(1.dp, if (active) c.textDim else c.border, CircleShape).tap(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) { BadgeMark(26.dp, active, blinks = false) }
}

/** The opening animation's mark: it drops in and settles, in place of the cloud landing. */
@Composable
internal fun MarkIntro(t: Float, exit: Float = 0f) {
    val c = Oc.c
    val drop = t.coerceIn(0f, 1f)
    val eased = 1f - (1f - drop) * (1f - drop)
    Canvas(
        Modifier.size(width = 124.dp, height = 84.dp).graphicsLayer {
            alpha = if (exit > 0f) 1f - exit.coerceIn(0f, 1f) else 1f
            translationY = -(1f - eased) * 28f * density
            scaleX = 0.86f + 0.14f * eased
            scaleY = 0.86f + 0.14f * eased
        },
    ) {
        val side = minOf(size.width, size.height)
        drawMark((size.width - side) / 2, (size.height - side) / 2, side, c.text, c.accent)
    }
}

/**
 * The ambient backdrop: a hairline grid of cells with the mark faintly in the corner, instead of the starry cloud
 * sky. [topOnly] keeps it out of the composer's way, [variant] separates home from chat without changing the idea.
 */
object MarkBackdrop {
    fun Modifier.backdrop(bg: Color, dark: Boolean, variant: String, topOnly: Boolean) = drawBehind {
        drawRect(bg)
        val line = (if (dark) Color.White else Color.Black).copy(alpha = 0.045f)
        val cell = size.width / 12f
        var x = 0f
        while (x <= size.width) {
            val h = if (topOnly) size.height * (if (variant == "home") 0.55f else 0.35f) else size.height
            drawLine(line, Offset(x, 0f), Offset(x, h), strokeWidth = 1f)
            x += cell
        }
        var y = 0f
        while (y <= size.height) {
            drawLine(line, Offset(0f, y), Offset(size.width, y), strokeWidth = 1f)
            y += cell
        }
        if (topOnly) return@drawBehind
        val side = minOf(size.width, size.height) * 0.5f
        val ink = (if (dark) Color.White else Color.Black).copy(alpha = 0.16f)
        drawMark(size.width - side - cell * 0.6f, cell * 0.6f, side, ink, ink)
    }
}
