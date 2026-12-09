package app.ocmobile.ui.components

import app.ocmobile.ui.theme.kimiLike
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.ocmobile.Graph
import app.ocmobile.ui.theme.Ic
import app.ocmobile.ui.theme.Oc
import app.ocmobile.ui.theme.claudeTop

@Composable
fun Txt(
    text: String,
    modifier: Modifier = Modifier,
    size: TextUnit = 16.sp,
    color: Color = Oc.c.text,
    weight: FontWeight? = null,
    family: FontFamily? = null,
    maxLines: Int = Int.MAX_VALUE,
    align: TextAlign? = null,
    lineHeight: TextUnit = TextUnit.Unspecified,
    /** User or agent text: shown as it is, never translated. */
    raw: Boolean = false,
) {
    Text(
        if (raw) text else app.ocmobile.data.I18n.t(text), modifier = modifier, color = color, fontSize = size, fontWeight = weight,
        fontFamily = family ?: Oc.body, maxLines = maxLines,
        overflow = if (maxLines == Int.MAX_VALUE) TextOverflow.Clip else TextOverflow.Ellipsis,
        textAlign = align, lineHeight = lineHeight,
    )
}

/** Serif heading. */
@Composable
fun Heading(text: String, modifier: Modifier = Modifier, size: TextUnit = 26.sp, color: Color = Oc.c.text, align: TextAlign? = null) =
    Txt(text, modifier, size, color, FontWeight.Normal, Oc.heading, align = align, lineHeight = size * 1.22f)

@Composable
fun Ico(v: ImageVector, modifier: Modifier = Modifier, tint: Color = Oc.c.text, size: Dp = 24.dp, contentDescription: String? = null) {
    androidx.compose.foundation.Image(
        imageVector = if (Winter.icons) app.ocmobile.ui.theme.IcWinter.of(v) else v, contentDescription = contentDescription, modifier = modifier.size(size),
        colorFilter = ColorFilter.tint(tint),
    )
}

@Composable
fun rememberHaptic(): () -> Unit {
    val h = LocalHapticFeedback.current
    return { if (Graph.prefs.haptics) h.performHapticFeedback(HapticFeedbackType.LongPress) }
}

@Composable
fun IconBtn(
    icon: ImageVector,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    tint: Color = Oc.c.text,
    size: Dp = 44.dp,
    iconSize: Dp = 24.dp,
    bg: Color? = null,
    contentDescription: String? = app.ocmobile.ui.theme.iconLabel(icon),
) {
    // Kimi: top bar buttons are outlined circles
    if (LocalInTopBar.current && Oc.look.id == "claude") return ClaudeCircleBtn(icon, onClick, tint = if (tint == Oc.c.textDim) Oc.c.text else tint, contentDescription = contentDescription)
    if (LocalInTopBar.current && Oc.look.id.kimiLike) return KimiCircleBtn(icon, onClick, tint = if (tint == Oc.c.textDim) Oc.c.text else tint, contentDescription = contentDescription)
    Box(
        // a finger gets at least 48 dp even when the button looks smaller
        modifier.minimumInteractiveComponentSize().size(size).clip(Oc.pill).then(if (bg != null) Modifier.background(bg) else Modifier).tap(onClick = onClick)
            .semantics { role = androidx.compose.ui.semantics.Role.Button; if (contentDescription != null) this.contentDescription = contentDescription },
        contentAlignment = Alignment.Center,
    ) { TopBarIcon(icon, tint, iconSize) }
}

/** Menu, back and close in the bar turn in when a screen opens, instead of just swapping. */
@Composable
internal fun TopBarIcon(icon: ImageVector, tint: Color, size: Dp) {
    val turning = LocalInTopBar.current && icon.name in setOf("menu", "back", "close")
    if (!turning || !app.ocmobile.ui.theme.rememberMotionEnabled()) return Ico(icon, tint = tint, size = size)
    val a = remember(icon) { androidx.compose.animation.core.Animatable(0f) }
    LaunchedEffect(icon) { a.animateTo(1f, tween(200, easing = androidx.compose.animation.core.FastOutSlowInEasing)) }
    Ico(icon, Modifier.graphicsLayer { rotationZ = (1f - a.value) * (if (icon.name == "menu") 90f else -90f); alpha = 0.3f + 0.7f * a.value }, tint = tint, size = size)
}

@Composable
fun TopBar(
    title: String? = null,
    left: @Composable (() -> Unit)? = null,
    right: @Composable RowScope.() -> Unit = {},
    serif: Boolean = false,
) {
    if (Oc.look.id == "claude") return ClaudeTopBar(title, left, right)
    Box(Modifier.fillMaxWidth().statusBarsPadding().height(64.dp).padding(horizontal = 8.dp)) {
        Box(Modifier.align(Alignment.CenterStart)) { androidx.compose.runtime.CompositionLocalProvider(LocalInTopBar provides true) { left?.invoke() } }
        if (title != null) when (Oc.look.id) {
            "kimi", "cloud" -> Txt(title, Modifier.align(Alignment.Center).padding(horizontal = 64.dp), size = 20.sp, weight = FontWeight.SemiBold, maxLines = 1)
            else -> if (serif) Heading(title, Modifier.align(Alignment.Center).padding(horizontal = 56.dp), size = 22.sp)
                else Txt(title, Modifier.align(Alignment.Center).padding(horizontal = 56.dp), size = 20.sp, weight = FontWeight.Medium, maxLines = 1)
        }
        androidx.compose.runtime.CompositionLocalProvider(LocalInTopBar provides true) {
            Row(Modifier.align(Alignment.CenterEnd), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(if (Oc.look.id.kimiLike) 8.dp else 0.dp), content = right)
        }
    }
}

/**
 * Alternative Claude, as in the new app: round buttons on a near-black strip, the screen's name large on
 * the left under them, and the page starting below as a sheet with rounded top corners and a thin edge.
 */
@Composable
private fun ClaudeTopBar(title: String?, left: @Composable (() -> Unit)?, right: @Composable RowScope.() -> Unit) {
    val c = Oc.c
    val top = c.claudeTop
    Column(Modifier.fillMaxWidth().background(top).statusBarsPadding()) {
        Row(Modifier.fillMaxWidth().height(64.dp).padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            androidx.compose.runtime.CompositionLocalProvider(LocalInTopBar provides true) {
                left?.invoke()
                Spacer(Modifier.weight(1f))
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp), content = right)
            }
        }
        if (title != null) Txt(title, Modifier.padding(start = 16.dp, end = 16.dp, bottom = 14.dp), size = 30.sp, weight = FontWeight.SemiBold, maxLines = 1)
        // the sheet's rounded top: drawn here so every screen under this bar gets it; only its top edge shows
        Box(Modifier.fillMaxWidth().height(16.dp).clipToBounds().drawBehind {
            val r = androidx.compose.ui.geometry.CornerRadius(24.dp.toPx())
            val sheet = androidx.compose.ui.geometry.Size(size.width, size.height * 4)
            drawRoundRect(c.bg, size = sheet, cornerRadius = r)
            drawRoundRect(c.border, size = sheet, cornerRadius = r, style = androidx.compose.ui.graphics.drawscope.Stroke(1.dp.toPx()))
        })
    }
}

/** Alternative Claude's header buttons: filled #2f2f2f circles. */
@Composable
internal fun ClaudeCircleBtn(icon: ImageVector, onClick: () -> Unit, tint: Color, contentDescription: String?) {
    Box(
        Modifier.size(44.dp).clip(CircleShape).background(Oc.c.surfaceHigh).tap(onClick = onClick)
            .semantics { role = androidx.compose.ui.semantics.Role.Button; if (contentDescription != null) this.contentDescription = contentDescription },
        contentAlignment = Alignment.Center,
    ) { TopBarIcon(icon, tint, 22.dp) }
}

@Composable
fun Pill(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, filled: Boolean = true, icon: ImageVector? = null, enabled: Boolean = true) {
    val c = Oc.c
    val bg = if (filled) c.text else Color.Transparent
    val fg = if (filled) c.bg else c.text
    Row(
        modifier.clip(Oc.pill)
            .then(if (filled) Modifier.background(bg) else Modifier.border(1.dp, c.border, Oc.pill))
            .tap(enabled = enabled, onClick = onClick)
            .height(48.dp).padding(horizontal = 24.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        if (icon != null) { Ico(icon, tint = fg, size = 22.dp); Spacer(Modifier.width(10.dp)) }
        Txt(text, size = 16.sp, color = fg.copy(alpha = if (enabled) 1f else 0.5f), weight = FontWeight.Medium)
    }
}

@Composable
fun SmallButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, filled: Boolean = false, danger: Boolean = false) {
    val c = Oc.c
    val shape = Oc.pill
    val fg = if (filled && danger) androidx.compose.ui.graphics.Color.White else if (filled) c.bg else if (danger) c.danger else c.text
    Box(
        modifier.clip(shape)
            .then(if (filled) Modifier.background(if (danger) c.danger else c.text) else Modifier.border(1.dp, if (danger) c.danger.copy(alpha = .5f) else c.border, shape))
            .tap(onClick = onClick).padding(horizontal = 16.dp, vertical = 9.dp),
        contentAlignment = Alignment.Center,
    ) { Txt(text, size = 14.sp, color = fg, weight = FontWeight.Medium) }
}

@Composable
fun OcSwitch(checked: Boolean, onChange: (Boolean) -> Unit) {
    val c = Oc.c
    val track by animateColorAsState(if (checked) c.toggleOn else c.surfaceHigh, tween(160), label = "track")
    val x by animateDpAsState(if (checked) 22.dp else 2.dp, tween(160), label = "thumb")
    // TalkBack reads it as a switch with its state
    val toggle = Modifier.toggleable(checked, role = androidx.compose.ui.semantics.Role.Switch, onValueChange = onChange)
    if (Oc.almost) {
        // WideCode: an ink track with a paper knob when on, an outlined empty track when off
        val fill by animateColorAsState(if (checked) c.text else Color.Transparent, tween(140), label = "fill")
        val knob by animateColorAsState(if (checked) c.bg else c.textDim, tween(140), label = "knob")
        val kx by animateDpAsState(if (checked) 24.dp else 4.dp, tween(140, easing = androidx.compose.animation.core.FastOutSlowInEasing), label = "kx")
        Box(
            Modifier.minimumInteractiveComponentSize().width(54.dp).height(32.dp).clip(CircleShape).background(fill)
                .border(1.dp, if (checked) c.text else c.border, CircleShape).then(toggle),
        ) { Box(Modifier.offset(kx, 5.dp).size(22.dp).clip(CircleShape).background(knob)) }
        return
    }
    Box(
        Modifier.minimumInteractiveComponentSize().width(52.dp).height(32.dp).clip(CircleShape).background(track).then(toggle),
    ) {
        Box(Modifier.offset(x, 2.dp).size(28.dp).clip(CircleShape).background(if (checked) Color.White else c.textDim.copy(alpha = if (c.isDark) 1f else .8f)))
    }
}

@Composable
fun SectionLabel(text: String, modifier: Modifier = Modifier, trailing: String? = null) {
    val c = Oc.c
    val m = modifier.padding(start = 20.dp, top = 22.dp, bottom = 10.dp)
    val inner = modifier.padding(start = 24.dp, top = 28.dp, bottom = 10.dp)
    val body: @Composable () -> Unit = {
        if (Oc.almost) Txt(text, inner, size = 15.sp, color = c.textDim, weight = FontWeight.Medium)
        else Txt(text, m, size = 15.sp, color = c.textDim)
    }
    // A quiet note at the end of a heading, e.g. which copy of a catalog the rows came from.
    if (trailing == null) body() else Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        Box(Modifier.weight(1f)) { body() }
        Txt(trailing, Modifier.padding(end = 22.dp, top = 22.dp), size = 13.sp, color = c.textDim)
    }
}

/** A group of rows in one "tile": a 2 dp gap between rows, rounded edges. */
@Composable
fun SettingsGroup(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    val c = Oc.c
    // gaps between rows are painted with the group background: that gives 1px lines without separate dividers
    val m = when {
        // WideCode: a paper sheet with a 1px edge, rows split by 1px lines
        Oc.almost -> modifier.padding(horizontal = 16.dp).fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(c.border).border(1.dp, c.border, RoundedCornerShape(20.dp))
        Oc.look.id == "chatgpt" -> modifier.padding(horizontal = 16.dp).fillMaxWidth().clip(Oc.round(18.dp)).background(c.border)
        // the gaps between rows show the page colour, not the pictures drawn behind the page
        else -> modifier.padding(horizontal = 16.dp).fillMaxWidth().clip(Oc.round(24.dp)).background(c.bg)
    }
    val gap = if (Oc.almost || Oc.look.id == "chatgpt") 1.dp else 2.dp
    Column(m, verticalArrangement = Arrangement.spacedBy(gap), content = content)
}

@Composable
fun SettingsRow(
    title: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    icon: ImageVector? = null,
    onClick: (() -> Unit)? = null,
    chevron: Boolean = false,
    titleColor: Color = Oc.c.text,
    circleIcon: Boolean = false,
    trailing: @Composable (() -> Unit)? = null,
    leading: @Composable (() -> Unit)? = null,
) {
    val c = Oc.c
    val look = Oc.look.id
    val almost = Oc.almost
    val bg = modifier.fillMaxWidth().background(c.surface)
    val pad = if (almost) Modifier.heightIn(min = 68.dp).padding(horizontal = 16.dp, vertical = 12.dp) else Modifier.padding(horizontal = 20.dp, vertical = 15.dp)
    Row(
        // the title, subtitle and a switch are read as one item
        bg.then(if (onClick != null) Modifier.tap(scale = if (almost) 0.985f else 1f, onClick = onClick) else Modifier).semantics(mergeDescendants = true) {}.then(pad),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (leading != null) { leading(); Spacer(Modifier.width(16.dp)) }
        else if (icon != null) when {
            // WideCode: the icon in a ring with a 1px line, a big flat target like the side menu
            almost -> {
                Box(Modifier.size(42.dp).clip(CircleShape).border(1.dp, c.border, CircleShape), contentAlignment = Alignment.Center) { Ico(icon, tint = titleColor, size = 21.dp) }
                Spacer(Modifier.width(16.dp))
            }
            circleIcon || look.kimiLike -> {
                Box(Modifier.size(40.dp).clip(CircleShape).background(c.surfaceHigh), contentAlignment = Alignment.Center) { Ico(icon, tint = titleColor, size = 21.dp) }
                Spacer(Modifier.width(16.dp))
            }
            else -> { Ico(icon, tint = titleColor, size = if (look == "chatgpt") 22.dp else 26.dp); Spacer(Modifier.width(18.dp)) }
        }
        Column(Modifier.weight(1f)) {
            Txt(title, size = 17.sp, color = titleColor, weight = if (almost) FontWeight.Medium else null)
            if (subtitle != null) Txt(subtitle, size = if (almost) 14.5.sp else 14.sp, color = c.textDim, modifier = Modifier.padding(top = 3.dp))
        }
        if (trailing != null) { Spacer(Modifier.width(12.dp)); trailing() }
        // in WideCode every row that opens something says so with a chevron
        if (chevron || (almost && onClick != null && trailing == null)) Ico(Ic.ChevronRight, tint = c.textDim, size = if (almost) 20.dp else 22.dp)
    }
}

@Composable
fun Card(modifier: Modifier = Modifier, shape: Shape = Oc.round(24.dp), content: @Composable ColumnScope.() -> Unit) {
    Column(modifier.clip(shape).background(Oc.c.surface), content = content)
}

@Composable
fun Logo(size: Dp = 56.dp, color: Color = Oc.c.accent) {
    Canvas(Modifier.size(size)) {
        val s = this.size.minDimension
        val w = s * 0.095f
        val st = Stroke(width = w, cap = StrokeCap.Round, join = androidx.compose.ui.graphics.StrokeJoin.Round)
        val p = androidx.compose.ui.graphics.Path().apply {
            moveTo(s * .22f, s * .22f); lineTo(s * .58f, s * .5f); lineTo(s * .22f, s * .78f)
        }
        drawPath(p, color, style = st)
        drawLine(color, Offset(s * .62f, s * .8f), Offset(s * .84f, s * .8f), strokeWidth = w, cap = StrokeCap.Round)
    }
}

@Composable
fun Spinner(size: Dp = 22.dp, color: Color = Oc.c.accent, stroke: Dp = 2.5.dp) {
    // the angle is read only while drawing: turning it recomposes nothing; with motion off it stands still
    val a = if (app.ocmobile.ui.theme.rememberMotionEnabled()) rememberInfiniteTransition(label = "spin")
        .animateFloat(0f, 360f, infiniteRepeatable(tween(900, easing = LinearEasing)), label = "a") else null
    Canvas(Modifier.size(size).graphicsLayer { rotationZ = a?.value ?: 0f }) {
        val w = stroke.toPx()
        drawArc(color, 0f, 270f, false, topLeft = Offset(w / 2, w / 2), size = Size(this.size.width - w, this.size.height - w), style = Stroke(w, cap = StrokeCap.Round))
    }
}

/** Work indicator: ">" and a blinking cursor, like in a terminal. */
@Composable
fun PulsingLogo(size: Dp = 22.dp, color: Color = Oc.c.accent) {
    val blinkS = if (app.ocmobile.ui.theme.rememberMotionEnabled()) rememberInfiniteTransition(label = "cursor")
        .animateFloat(0.1f, 1f, infiniteRepeatable(tween(520), RepeatMode.Reverse), label = "blink") else null
    Canvas(Modifier.size(size)) {
        val blink = blinkS?.value ?: 1f
        val s = this.size.minDimension
        val w = s * 0.095f
        val p = androidx.compose.ui.graphics.Path().apply { moveTo(s * .22f, s * .22f); lineTo(s * .58f, s * .5f); lineTo(s * .22f, s * .78f) }
        drawPath(p, color, style = Stroke(w, cap = StrokeCap.Round, join = androidx.compose.ui.graphics.StrokeJoin.Round))
        drawLine(color.copy(alpha = blink), Offset(s * .62f, s * .8f), Offset(s * .84f, s * .8f), strokeWidth = w, cap = StrokeCap.Round)
    }
}

@Composable
fun UsageBar(fraction: Float, modifier: Modifier = Modifier, warn: Boolean = false) {
    val c = Oc.c
    val animated by androidx.compose.animation.core.animateFloatAsState(fraction, tween(380), label = "bar")
    val fill = if (warn) c.warn else c.progressFill
    Box(modifier.fillMaxWidth().height(14.dp).clip(CircleShape).background(c.progressTrack)) {
        Box(Modifier.fillMaxWidth(animated.coerceIn(0f, 1f).coerceAtLeast(0.04f)).height(14.dp).clip(CircleShape).background(fill))
    }
}

@Composable
fun Chip(text: String, modifier: Modifier = Modifier, color: Color = Oc.c.textDim, bg: Color = Oc.c.surfaceHigh) {
    Box(modifier.clip(Oc.pill).background(bg).padding(horizontal = 12.dp, vertical = 5.dp)) {
        Txt(text, size = 13.sp, color = color, weight = FontWeight.Medium)
    }
}

@Composable
fun OcTextField(
    value: String,
    onChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    placeholder: String = "",
    singleLine: Boolean = true,
    minLines: Int = 1,
    password: Boolean = false,
    mono: Boolean = false,
    keyboardType: KeyboardType = KeyboardType.Text,
) {
    val c = Oc.c
    Box(modifier.fillMaxWidth().clip(Oc.round(20.dp)).background(c.surface).border(1.dp, c.border, Oc.round(20.dp)).padding(horizontal = 20.dp, vertical = 16.dp)) {
        if (value.isEmpty()) Txt(placeholder, size = 17.sp, color = c.textDim)
        BasicTextField(
            value = value, onValueChange = onChange, singleLine = singleLine, minLines = minLines,
            textStyle = TextStyle(color = c.text, fontSize = 17.sp, fontFamily = if (mono) FontFamily.Monospace else Oc.body),
            cursorBrush = SolidColor(c.text),
            visualTransformation = if (password) PasswordVisualTransformation() else VisualTransformation.None,
            // text people write (a bug report, a note) starts with a capital, like any message; names and keys don't
            keyboardOptions = KeyboardOptions(
                keyboardType = if (password) KeyboardType.Password else keyboardType,
                capitalization = if (!singleLine && !mono && !password && keyboardType == KeyboardType.Text) androidx.compose.ui.text.input.KeyboardCapitalization.Sentences else androidx.compose.ui.text.input.KeyboardCapitalization.None,
            ),
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
fun OcSheet(
    onDismiss: () -> Unit,
    title: String? = null,
    onBack: (() -> Unit)? = null,
    skipHalf: Boolean = true,
    content: @Composable ColumnScope.() -> Unit,
) = MagnetSheet(onDismiss = onDismiss, title = title, onBack = onBack, half = !skipHalf, corner = 36.dp, content = content)

@Composable
fun OcDialog(
    title: String,
    onDismiss: () -> Unit,
    confirmText: String = "OK",
    onConfirm: (() -> Unit)? = null,
    dismissText: String = "Cancel",
    danger: Boolean = false,
    content: @Composable () -> Unit,
) {
    val c = Oc.c
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = c.surface,
        shape = Oc.round(28.dp),
        title = { Txt(title, size = 20.sp, weight = FontWeight.Medium) },
        text = content,
        confirmButton = {
            if (onConfirm != null) Box(Modifier.clip(Oc.pill).clickable(onClick = onConfirm).padding(horizontal = 14.dp, vertical = 10.dp)) {
                Txt(confirmText, size = 16.sp, color = if (danger) c.danger else c.link, weight = FontWeight.Medium)
            }
        },
        dismissButton = {
            Box(Modifier.clip(Oc.pill).clickable(onClick = onDismiss).padding(horizontal = 14.dp, vertical = 10.dp)) {
                Txt(if (onConfirm == null) "OK" else dismissText, size = 16.sp, color = c.textDim)
            }
        },
    )
}

/** Picker row in dialogs/sheets: blue highlight and a check on the selected one. */
@Composable
fun ChoiceRow(label: String, selected: Boolean, onClick: () -> Unit, icon: ImageVector? = null, subtitle: String? = null, badge: String? = null) {
    val c = Oc.c
    val col = if (selected) c.link else c.text
    Row(
        Modifier.fillMaxWidth().tap(scale = 1f, onClick = onClick).padding(horizontal = 24.dp, vertical = 15.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) { Ico(icon, tint = col, size = 26.dp); Spacer(Modifier.width(20.dp)) }
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Txt(label, size = 19.sp, color = col)
                if (badge != null) { Spacer(Modifier.width(10.dp)); Chip(badge) }
            }
            if (subtitle != null) Txt(subtitle, size = 14.sp, color = c.textDim, modifier = Modifier.padding(top = 2.dp))
        }
        if (selected) Ico(Ic.Check, tint = c.link, size = 24.dp)
    }
}

@Composable
fun Segmented(options: List<Pair<String, String>>, selected: String, onSelect: (String) -> Unit, modifier: Modifier = Modifier) {
    val c = Oc.c
    Row(modifier.clip(Oc.pill).background(c.surfaceHigh).padding(3.dp)) {
        options.forEach { (key, label) ->
            val sel = key == selected
            Box(
                Modifier.weight(1f).clip(Oc.pill).then(if (sel) Modifier.background(c.bg) else Modifier)
                    .clickable { onSelect(key) }.padding(vertical = 8.dp),
                contentAlignment = Alignment.Center,
            ) { Txt(label, size = 14.sp, color = if (sel) c.text else c.textDim, weight = if (sel) FontWeight.Medium else null) }
        }
    }
}

/**
 * Loading placeholder: rounded plates in the surface color with a soft light passing over them.
 * [lines] plates of falling width; with motion off the shimmer stands still.
 */
@Composable
fun Skeleton(modifier: Modifier = Modifier, lines: Int = 3, height: Dp = 16.dp) {
    val c = Oc.c
    val shimmer = if (app.ocmobile.ui.theme.rememberMotionEnabled()) rememberInfiniteTransition(label = "skeleton")
        .animateFloat(-1f, 2f, infiniteRepeatable(tween(1300, easing = LinearEasing)), label = "shine") else null
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        repeat(lines) { i ->
            Box(
                Modifier.fillMaxWidth(if (i == lines - 1 && lines > 1) 0.6f else 1f - i * 0.08f).height(height).clip(Oc.round(height / 2))
                    .background(c.surface)
                    .drawWithContent {
                        drawContent()
                        val p = shimmer?.value ?: return@drawWithContent
                        val w = size.width
                        drawRect(androidx.compose.ui.graphics.Brush.horizontalGradient(
                            listOf(Color.Transparent, c.surfaceHigh.copy(alpha = 0.9f), Color.Transparent),
                            startX = w * p - w * 0.4f, endX = w * p + w * 0.4f,
                        ))
                    },
            )
        }
    }
}

/** A provider's mark without downloading logos: its first letter on a quiet color picked by its id. */
@Composable
fun Monogram(id: String, name: String, size: Dp = 36.dp) {
    val c = Oc.c
    // a known provider shows its own mark, in the text color on a quiet circle
    ProviderIcons.of(id)?.let { mark ->
        Box(Modifier.size(size).clip(CircleShape).background(c.text.copy(alpha = 0.07f)), contentAlignment = Alignment.Center) {
            androidx.compose.foundation.Image(mark, name, Modifier.size(size * 0.56f), colorFilter = androidx.compose.ui.graphics.ColorFilter.tint(c.text))
        }
        return
    }
    val inks = listOf(c.accent, c.link, c.ok, c.warn, c.danger, c.textDim)
    val ink = inks[(id.hashCode() and 0x7fffffff) % inks.size]
    Box(Modifier.size(size).clip(CircleShape).background(ink.copy(alpha = if (c.isDark) 0.22f else 0.16f)), contentAlignment = Alignment.Center) {
        Txt(name.trim().take(1).uppercase().ifBlank { "?" }, size = (size.value * 0.44f).sp, color = ink, weight = FontWeight.SemiBold)
    }
}

@Composable
fun EmptyState(icon: ImageVector, title: String, text: String, modifier: Modifier = Modifier) {
    Column(modifier.fillMaxWidth().padding(32.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        // WideCode: the little cloud instead of a big icon
        if (Oc.look.id == "cloud") MiniMark(72.dp) else Ico(icon, tint = Oc.c.textDim, size = 72.dp)
        Spacer(Modifier.height(24.dp))
        Txt(title, size = 22.sp, color = Oc.c.textDim, align = TextAlign.Center)
        Spacer(Modifier.height(8.dp))
        Txt(text, size = 17.sp, color = Oc.c.textDim.copy(alpha = .85f), align = TextAlign.Center)
    }
}

/**
 * A scroll position that outlives the screen: going into a sub-screen and back (the screen leaves the
 * composition) brings you to the same place, not to the top. Kept for the app's lifetime, per [key].
 */
private val keptScroll = HashMap<String, androidx.compose.foundation.ScrollState>()

@Composable
fun rememberKeptScroll(key: String): androidx.compose.foundation.ScrollState = keptScroll.getOrPut(key) { androidx.compose.foundation.ScrollState(0) }
