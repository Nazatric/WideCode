package app.ocmobile.ui.components

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathMeasure
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.ocmobile.Graph
import app.ocmobile.ui.theme.Oc
import java.util.Calendar
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin

/**
 * The winter season, 1 December to 15 January (Settings → Appearance → Winter turns it or any part of it off):
 * winter icons, a layer of snow on the input, snow falling on the home screen, and frost running round the input while
 * the agent works. No countdown and no fireworks: the home screen greets you, it does not count the days.
 */
object Winter {
    val season: Boolean get() {
        val c = Calendar.getInstance()
        val m = c.get(Calendar.MONTH) + 1
        return m == 12 || (m == 1 && c.get(Calendar.DAY_OF_MONTH) <= 15)
    }
    val on: Boolean get() = Graph.prefs.winter && season
    // each part on its own (Settings → Appearance → Winter)
    val icons: Boolean get() = on && Graph.prefs.winterIcons
    val barSnow: Boolean get() = on && Graph.prefs.winterBarSnow
    val frost: Boolean get() = on && Graph.prefs.winterFrost
    val snowfall: Boolean get() = on && Graph.prefs.winterSnowfall
    val flake: Boolean get() = on && Graph.prefs.winterFlake

    /** Snow: white in the dark, an icy grey on a light screen where white would vanish. */
    fun snow(dark: Boolean) = if (dark) Color(0xFFF4F7FB) else Color(0xFF9AAABC)

}

// ---------- snow lying on the input ----------

/**
 * Snow lying on the input: a thin layer along its top with two or three soft drifts, running a little way over the
 * rounded corners and thinning to nothing there, never down the sides. One flat color, drawn outside the field's
 * own clip, over the hairline.
 */
internal fun Modifier.snowLid(radius: Dp): Modifier = composed {
    if (!Winter.barSnow) return@composed this
    val body = if (Oc.c.isDark) Color(0xFFECF1F7) else Color(0xFFFFFFFF)
    drawWithCache {
        val w = size.width
        val r = minOf(radius.toPx(), size.height / 2)
        val step = 1.dp.toPx()
        // points along the top of the field with their outward normals: left corner, the top, right corner
        val pts = ArrayList<FloatArray>()           // x, y, nx, ny
        val arcSteps = maxOf(8, (r * Math.PI / 2 / step).toInt())
        for (k in 0..arcSteps) { val t = Math.PI + k * (Math.PI / 2) / arcSteps; pts += floatArrayOf(r + (kotlin.math.cos(t) * r).toFloat(), r + (kotlin.math.sin(t) * r).toFloat(), kotlin.math.cos(t).toFloat(), kotlin.math.sin(t).toFloat()) }
        var x = r + step
        while (x < w - r) { pts += floatArrayOf(x, 0f, 0f, -1f); x += step }
        for (k in 0..arcSteps) { val t = Math.PI * 1.5 + k * (Math.PI / 2) / arcSteps; pts += floatArrayOf(w - r + (kotlin.math.cos(t) * r).toFloat(), r + (kotlin.math.sin(t) * r).toFloat(), kotlin.math.cos(t).toFloat(), kotlin.math.sin(t).toFloat()) }
        // how deep the snow is: a thin layer with soft drifts, gone by the time the corner has turned half way down
        val drifts = listOf(0.2f to 4.5f, 0.56f to 3.4f, 0.84f to 5f)
        val depth = FloatArray(pts.size) { i ->
            val up = (-pts[i][3]).coerceAtLeast(0f)
            val fade = ((up - 0.5f) / 0.45f).coerceIn(0f, 1f).let { it * it * (3 - 2 * it) }
            val at = pts[i][0] / w
            var dp = 1.8f + 0.4f * sin(pts[i][0] / density * 0.2f + 1f)
            drifts.forEach { (c, hgt) -> val z = (at - c) * w / density / 17f; dp += hgt * kotlin.math.exp(-z * z) }
            dp.dp.toPx() * fade
        }
        val keep = pts.indices.filter { depth[it] > 0.05f }
        val drift = Path().apply {
            keep.forEachIndexed { j, i -> val p = pts[i]; val ox = p[0] + p[2] * depth[i]; val oy = p[1] + p[3] * depth[i]; if (j == 0) moveTo(ox, oy) else lineTo(ox, oy) }
            // the underside hugs the field's edge, a hair inside it so no line shows between
            keep.reversed().forEach { i -> val p = pts[i]; val k = 0.6f * density * minOf(1f, depth[i] / density); lineTo(p[0] - p[2] * k, p[1] - p[3] * k) }
            close()
        }
        onDrawWithContent {
            drawContent()
            drawPath(drift, body)
        }
    }
}

// ---------- falling snow ----------

private class Flake(val x: Float, val speed: Float, val size: Float, val alpha: Float, val phase: Float, val sway: Float)

/**
 * Snow falling over the home screen, melting away just above the input, where the drift lies on the bar
 * ([snowLid]). With motion off the snow stands still. No countdown and no fireworks: the home screen is not a calendar.
 */
@Composable
fun SnowField(modifier: Modifier = Modifier) {
    val falling = Winter.snowfall
    if (!falling) return
    val c = Oc.c
    val col = Winter.snow(c.isDark)
    val motion = app.ocmobile.ui.theme.rememberMotionEnabled()
    val flakes = remember {
        val r = java.util.Random(7)
        List(46) { Flake(r.nextFloat(), 0.018f + r.nextFloat() * 0.03f, if (r.nextInt(4) == 0) 2.4f else 1.6f, 0.25f + r.nextFloat() * 0.55f, r.nextFloat(), 6f + r.nextFloat() * 10f) }
    }
    var now by remember { mutableLongStateOf(0L) }
    LaunchedEffect(motion) { if (motion) while (true) androidx.compose.runtime.withFrameMillis { now = it } }
    Canvas(modifier) {
        val sec = now / 1000f
        val h = size.height
        if (falling) flakes.forEach { f ->
            val y = ((f.phase + sec * f.speed) % 1f) * h
            val x = f.x * size.width + sin((sec * 0.6f + f.phase * 6f).toDouble()).toFloat() * f.sway.dp.toPx()
            // they melt away low down, to settle on the input's drift instead of crossing it
            val fade = (1f - ((y - (h - 56.dp.toPx())) / 56.dp.toPx()).coerceIn(0f, 1f))
            val s = f.size.dp.toPx()
            drawRect(col.copy(alpha = f.alpha * fade), Offset(x, y), Size(s, s))
        }
    }
}

// ---------- frost round the input ----------

/**
 * While the agent works, a short line of frost runs round the input's edge, slowly, with a fainter tail.
 * A flat line like the hairline it rides on: no glow.
 */
internal fun Modifier.frostEdge(on: Boolean, radius: Dp): Modifier = composed {
    if (!on || !Winter.frost) return@composed this
    val dark = Oc.c.isDark
    val motion = app.ocmobile.ui.theme.rememberMotionEnabled()
    val t by rememberInfiniteTransition(label = "frost").animateFloat(0f, 1f, infiniteRepeatable(tween(3600, easing = LinearEasing), RepeatMode.Restart), label = "frostRun")
    val ice = if (dark) Color(0xFFCFE0F7) else Color(0xFF6E8FB8)
    drawWithCache {
        val sw = 1.5.dp.toPx()
        val path = Path().apply { addRoundRect(RoundRect(sw / 2, sw / 2, size.width - sw / 2, size.height - sw / 2, CornerRadius(radius.toPx()))) }
        val pm = PathMeasure().apply { setPath(path, false) }
        val len = pm.length
        onDrawWithContent {
            drawContent()
            val p = if (motion) t else 0.1f
            fun seg(from: Float, part: Float, a: Float) {
                val start = (from * len) % len
                val end = start + part * len
                val out = Path()
                if (end <= len) pm.getSegment(start, end, out, true)
                else { pm.getSegment(start, len, out, true); pm.getSegment(0f, end - len, out, true) }
                drawPath(out, ice.copy(alpha = a), style = Stroke(sw, cap = StrokeCap.Round))
            }
            seg(p, 0.16f, 0.9f)
            seg(p - 0.12f + 1f, 0.12f, 0.35f)
        }
    }
}
