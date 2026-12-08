package app.ocmobile.ui.theme

import androidx.compose.foundation.background
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import app.ocmobile.R

/**
 * Interface look ("edition"). Claude, Terminal and Desktop are the original three; the rest are built
 * on the Claude frame and differ in palette, fonts, corner radius and how messages look.
 */
class Look(
    val id: String,
    val title: String,
    val sub: String,
    val dark: OcColors,
    val light: OcColors,
    /** Screen frame: claude | terminal | desktop. */
    val frame: String = "claude",
    /** One-line input, model in the top bar (ChatGPT, Kimi). */
    val compact: Boolean = false,
    /** User message: bubble | tail (like a messenger) | plain (label and text) | card | line (1px border). */
    val user: String = "bubble",
    /** Reply: plain | bubble | card. */
    val reply: String = "plain",
    /** Corner radius multiplier and cap (null means no cap). */
    val radius: Float = 1f,
    val radiusMax: Float? = null,
    /** Pill radius; null means a circle. */
    val pill: Float? = null,
    /** Color of the round send/voice button; null means the text color. */
    val sendColor: ((OcColors) -> Color)? = null,
)

private fun v(res: Int, w: Int) = Font(res, FontWeight(w), variationSettings = FontVariation.Settings(FontVariation.weight(w)))

/** Red Hat Display Bold: the WideCode and almost wordmarks in the new design, Latin only (OFL). */
val MarkFamily = FontFamily(Font(R.font.red_hat_display_bold, FontWeight.Bold))
/** JetBrains Mono for code (OFL). */
val JetBrainsMono = FontFamily(v(R.font.jetbrains_mono, 400), v(R.font.jetbrains_mono, 500), v(R.font.jetbrains_mono, 600), v(R.font.jetbrains_mono, 700))

private fun pal(
    dark: Boolean, bg: Long, surface: Long, high: Long, text: Long, dim: Long, border: Long, accent: Long, link: Long,
    user: Long, code: Long, track: Long, danger: Long = if (dark) 0xFFE5645C else 0xFFC8433B,
) = OcColors(
    isDark = dark, bg = Color(bg), surface = Color(surface), surfaceHigh = Color(high), text = Color(text), textDim = Color(dim),
    border = Color(border), accent = Color(accent), link = Color(link), toggleOn = Color(link), progressTrack = Color(track), progressFill = Color(link),
    danger = Color(danger), ok = Color(if (dark) 0xFF5CB885 else 0xFF2E8B57), warn = Color(if (dark) 0xFFE0A030 else 0xFFB87A10),
    userBubble = Color(user), codeBg = Color(code), scrim = Color(if (dark) 0x99000000 else 0x66000000),
)

object Looks {
    // Alternative Claude: the new Claude app one to one (colors taken from its screenshots): a near-black
    // strip on top, the content on a #151515 sheet with rounded corners, #20201f cards, round #2f2f2f
    // buttons, a one-line input with a white voice button, serif greetings and replies
    val claude = Look(
        "claude", "Alternative Claude", "The new Claude app, one to one",
        pal(true, 0xFF151515, 0xFF20201F, 0xFF2F2F2F, 0xFFF0EFEC, 0xFF9B9A94, 0xFF2E2E2C, 0xFFD97757, 0xFF2A78D6, 0xFF20201F, 0xFF1B1B1A, 0xFF0B2547),
        pal(false, 0xFFFAF9F5, 0xFFFFFFFF, 0xFFEDEBE4, 0xFF1F1E1D, 0xFF73726C, 0xFFE3E0D6, 0xFFC6613F, 0xFF2A78D6, 0xFFF0EEE6, 0xFFF3F1EA, 0xFFD6E4F7),
        compact = true, radius = 0.6f,
    )
    val terminal = Look("terminal", "OpenCode · Terminal", "Monospace, square corners, like the TUI", TerminalDark, TerminalLight, frame = "terminal")
    val desktop = Look("desktop", "OpenCode · Desktop", "Flat panels and Inter, like the desktop app", DesktopDark, DesktopLight, frame = "desktop")

    // ChatGPT (taken from the phone): pure black, #303030 buttons, blue voice button, one-line input
    val chatgpt = Look(
        "chatgpt", "ChatGPT", "Pure black, one-line input, blue voice button",
        pal(true, 0xFF000000, 0xFF1F1F1F, 0xFF303030, 0xFFECECEC, 0xFFAFAFAF, 0xFF3A3A3A, 0xFF3B6FF5, 0xFF5E9BFF, 0xFF303030, 0xFF171717, 0xFF132447),
        pal(false, 0xFFFFFFFF, 0xFFF4F4F4, 0xFFE9E9E9, 0xFF0D0D0D, 0xFF6E6E6E, 0xFFE5E5E5, 0xFF3B6FF5, 0xFF2F64E8, 0xFFF4F4F4, 0xFFF4F4F4, 0xFFDDE7FE),
        compact = true, sendColor = { it.accent },
    )

    // Kimi (taken from the phone): graphite #111, round #292929 buttons, light blue mascot
    val kimi = Look(
        "kimi", "Kimi", "Graphite, round buttons, a little blue mascot",
        pal(true, 0xFF111111, 0xFF1C1C1C, 0xFF292929, 0xFFEDEDED, 0xFF9A9A9A, 0xFF2A2A2A, 0xFF3D8BFF, 0xFF5AA0FF, 0xFF292929, 0xFF181818, 0xFF102540),
        pal(false, 0xFFFFFFFF, 0xFFF5F5F5, 0xFFEBEBEB, 0xFF141414, 0xFF808080, 0xFFE6E6E6, 0xFF1677FF, 0xFF1677FF, 0xFFF2F3F5, 0xFFF5F5F5, 0xFFDDEBFF),
        compact = true,
    )

    // WideCode, the new design (almost): warm paper and near-black ink, flat sheets with 1px lines, no
    // accent color of its own. The pixel cloud mascot stays as it is; everything around it is plain.
    val cloud = Look(
        "cloud", "WideCode", "Paper and ink, flat, the little cloud",
        pal(true, 0xFF141413, 0xFF1D1C1A, 0xFF262522, 0xFFF0EEE6, 0xFFA3A199, 0xFF2D2C29, 0xFFF0EEE6, 0xFFD4D1C8, 0xFF262522, 0xFF1D1C1A, 0xFF2D2C29),
        pal(false, 0xFFF0EEE6, 0xFFFAF9F5, 0xFFE3DACC, 0xFF141413, 0xFF5E5D58, 0xFFD6D3C9, 0xFF141413, 0xFF3D3D3A, 0xFFE3DACC, 0xFFFAF9F5, 0xFFD6D3C9),
        compact = true,
    )

    // WideCode classic: the Kimi frame, a pixel cloud instead of the ball, a strip of pixel clouds on top.
    // The sky of a photo of dark clouds at night (cold blue-black) under neutral grey text, frames and
    // icons; the clouds' warm stone color is kept for the clouds alone. Same id as the new design: it's
    // the same look, picked with Graph.prefs.cloudStyle.
    val cloudClassic = Look(
        "cloud", "WideCode classic", "Night sky, pixel clouds, a little cloud mascot",
        pal(true, 0xFF04070C, 0xFF111317, 0xFF1B1C1F, 0xFFE6E8EB, 0xFF8B9199, 0xFF24272C, 0xFFC9CFD8, 0xFFC9CFD8, 0xFF1B1C20, 0xFF080B10, 0xFF1E2228),
        pal(false, 0xFFF7F8FA, 0xFFEEF0F3, 0xFFE4E7EB, 0xFF15171A, 0xFF5F656D, 0xFFDDE1E6, 0xFF3E4652, 0xFF3E4652, 0xFFE9ECF0, 0xFFEEF0F3, 0xFFDCE3EC),
        compact = true,
    )

    val all = listOf(cloud, claude, terminal, desktop, chatgpt, kimi)
    fun of(id: String): Look = all.firstOrNull { it.id == id }?.let { if (it === cloud && classic) cloudClassic else it } ?: of("cloud")
    /** WideCode in its classic pixel design. */
    val classic: Boolean get() = app.ocmobile.Graph.prefs.cloudStyle == "classic"
}

/** The strip above the sheet in Alternative Claude: darker than the page in dark mode, a shade under it in light. */
val OcColors.claudeTop: Color get() = if (isDark) Color(0xFF0B0B0B) else Color(0xFFF0EEE6)

/** Looks on the Kimi frame: round buttons, model pill on top, mascot on the home screen. */
val String.kimiLike: Boolean get() = this == "kimi" || this == "cloud"

/**
 * Background of a regular screen (settings, menu, lists): dim clouds for WideCode, the background color for the rest.
 * [variant] is the screen name: each has its own cloud layout.
 */
@androidx.compose.runtime.Composable
fun androidx.compose.ui.Modifier.screenBackdrop(variant: String): androidx.compose.ui.Modifier {
    val c = Oc.c
    if (Oc.look.id == "cloud" && Looks.classic) return with(app.ocmobile.ui.components.CloudBackdrop) { backdrop(c.bg, c.isDark, variant, topOnly = false) }
    return this.background(c.bg)
}

/**
 * Background for the look: pixel clouds in WideCode classic, the plain background color everywhere else.
 */
@androidx.compose.runtime.Composable
fun androidx.compose.ui.Modifier.lookBackdrop(home: Boolean = false): androidx.compose.ui.Modifier {
    val c = Oc.c
    // your own picture behind the chat, covered by the background color so the text stays readable
    val pic = app.ocmobile.Graph.prefs.chatBackground
    if (!home && pic.isNotBlank()) {
        val img = androidx.compose.runtime.remember(pic) {
            runCatching {
                val o = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
                android.graphics.BitmapFactory.decodeFile(pic, o)
                // about screen size is enough: a full photo would take tens of MB
                var s = 1; while (o.outWidth / (s * 2) >= 1080 && o.outHeight / (s * 2) >= 1080) s *= 2
                android.graphics.BitmapFactory.decodeFile(pic, android.graphics.BitmapFactory.Options().apply { inSampleSize = s })?.asImageBitmap()
            }.getOrNull()
        }
        if (img != null) {
            val dim = (app.ocmobile.Graph.prefs.chatBgDim.toIntOrNull() ?: 70).coerceIn(0, 90) / 100f
            return this.background(c.bg).drawBehind { coverImage(img); drawRect(c.bg.copy(alpha = dim)) }
        }
    }
    // WideCode: on home and in chat the clouds are only at the top, the input area stays clean
    if (Oc.look.id == "cloud" && Looks.classic) return with(app.ocmobile.ui.components.CloudBackdrop) { backdrop(c.bg, c.isDark, if (home) "home" else "chat", topOnly = true) }
    return this.background(c.bg)
}

/** Draws [img] to fill the area, cut to its proportions (like ContentScale.Crop). */
fun androidx.compose.ui.graphics.drawscope.DrawScope.coverImage(img: androidx.compose.ui.graphics.ImageBitmap) {
    val k = maxOf(size.width / img.width, size.height / img.height)
    val sw = (size.width / k).toInt().coerceIn(1, img.width); val sh = (size.height / k).toInt().coerceIn(1, img.height)
    drawImage(
        img, androidx.compose.ui.unit.IntOffset((img.width - sw) / 2, (img.height - sh) / 2), androidx.compose.ui.unit.IntSize(sw, sh),
        dstSize = androidx.compose.ui.unit.IntSize(size.width.toInt(), size.height.toInt()),
    )
}
