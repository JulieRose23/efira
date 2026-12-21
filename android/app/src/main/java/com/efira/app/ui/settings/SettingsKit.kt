@file:OptIn(ExperimentalLayoutApi::class)

package com.efira.app.ui.settings

import android.os.Build
import android.view.WindowManager
import androidx.annotation.DrawableRes
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.unit.Density
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.layout.onPlaced
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import com.efira.app.R
import com.efira.app.ui.components.AppIcon
import com.efira.app.ui.components.pressable
import com.efira.app.ui.theme.NunitoSans
import com.efira.app.ui.theme.AppType
import com.efira.app.ui.theme.appColors
import kotlin.math.max
import kotlin.math.roundToInt

// Settings controls: rows, button, switch, badge, segmented control, select, slider, dialog, input.

internal val RowTitleStyle = TextStyle(fontFamily = NunitoSans, fontWeight = FontWeight(500), fontSize = 15.sp, lineHeight = 20.sp)

internal val DescriptionStyle = TextStyle(fontFamily = NunitoSans, fontWeight = FontWeight(400), fontSize = 12.5.sp, lineHeight = 17.sp)

internal val GroupTitleStyle = TextStyle(fontFamily = NunitoSans, fontWeight = FontWeight(700), fontSize = 13.sp, lineHeight = 18.sp)

@Composable
internal fun RowTitle(title: String) {
    Text(title, style = RowTitleStyle, color = appColors.foreground)
}

@Composable
internal fun RowHint(hint: AnnotatedString) {
    Text(hint, style = DescriptionStyle, color = appColors.mutedForeground, modifier = Modifier.padding(top = 1.dp))
}

/** A row's vertical padding, and the gap between its text and its control. */
internal val ROW_PADDING = 13.dp
internal val ROW_GAP = 18.dp

/** Dialog field label: 12 sp bold capitals, wide tracking. */
private val FieldLabelStyle = TextStyle(fontFamily = NunitoSans, fontWeight = FontWeight(700), fontSize = 12.sp, lineHeight = 16.sp, letterSpacing = 1.2.sp)

// ───────────────────────────── Sections and groups ─────────────────────────────

/** A titled card of rows; [action] moves under the title when both don't fit on one line. */
@Composable
internal fun SettingsGroup(title: String, action: (@Composable RowScope.() -> Unit)? = null, content: @Composable () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
        FlowRow(
            Modifier.fillMaxWidth().padding(horizontal = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(title, style = GroupTitleStyle, color = appColors.mutedForeground, modifier = Modifier.widthIn(min = 208.dp).weight(1f).align(Alignment.Bottom))
            if (action != null) Row(Modifier.align(Alignment.Bottom), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically, content = action)
        }
        CardRows(content)
    }
}

/** Stacks rows with hairlines between them, inset to the rows' text. */
@Composable
internal fun CardRows(content: @Composable () -> Unit) {
    val line = appColors.border
    val lines = remember { mutableStateOf(emptyList<Int>()) }
    Card(18.dp) {
        Layout(
            content,
            Modifier.fillMaxWidth().drawWithContent {
                drawContent()
                val stroke = 1.dp.toPx()
                val inset = 16.dp.toPx()
                for (y in lines.value) drawRect(line, Offset(inset, y.toFloat()), Size(size.width - 2 * inset, stroke))
            },
        ) { measurables, constraints ->
            val stroke = 1.dp.roundToPx()
            val placeables = measurables.map { it.measure(constraints.copy(minHeight = 0)) }
            val tops = IntArray(placeables.size)
            val ys = ArrayList<Int>()
            var y = 0
            var any = false
            placeables.forEachIndexed { index, placeable ->
                // Zero-height children (a popup's anchor, an empty slot) get no line. A row folding away takes its
                // line's room down with it, so the card does not jump by a stroke when the row leaves.
                if (placeable.height > 0) {
                    if (any) {
                        ys += y
                        y += minOf(stroke, placeable.height)
                    }
                    any = true
                }
                tops[index] = y
                y += placeable.height
            }
            layout(constraints.maxWidth, y) {
                if (lines.value != ys) lines.value = ys
                placeables.forEachIndexed { index, placeable -> placeable.place(0, tops[index]) }
            }
        }
    }
}

/** Port of `SettingsRow`: text on the left, control on the right; [onClick] makes the whole row clickable. */
@Composable
internal fun SettingsRow(
    title: String,
    description: AnnotatedString? = null,
    alignTop: Boolean = false,
    onClick: (() -> Unit)? = null,
    below: (@Composable () -> Unit)? = null,
    /** Optional icon before the title. */
    @DrawableRes icon: Int? = null,
    /** A switch on the right showing this; [onClick] toggles it, from the row or the knob. */
    switch: Boolean? = null,
    trailing: (@Composable RowScope.() -> Unit)? = null,
) {
    val colors = appColors
    Row(
        Modifier
            .fillMaxWidth()
            .then(if (onClick != null) Modifier.pressable(onClick, shape = androidx.compose.ui.graphics.RectangleShape, pressedScale = 1f) else Modifier)
            .padding(horizontal = 16.dp, vertical = ROW_PADDING),
        verticalAlignment = if (alignTop) Alignment.Top else Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(ROW_GAP),
    ) {
        Row(
            Modifier.weight(1f),
            verticalAlignment = if (alignTop) Alignment.Top else Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(ROW_ICON_GAP),
        ) {
            if (icon != null) AppIcon(icon, tint = colors.mutedForeground, size = ROW_ICON)
            Column(Modifier.weight(1f)) {
                RowTitle(title)
                if (description != null) RowHint(description)
                below?.invoke()
            }
        }
        if (switch != null) AppSwitch(switch, onToggle = onClick)
        else if (trailing != null) Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically, content = trailing)
    }
}

/** A `wrap` row: text first, then the control at full width. */
@Composable
internal fun StackedRow(title: String, description: AnnotatedString? = null, @DrawableRes icon: Int? = null, control: @Composable () -> Unit) {
    val colors = appColors
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = ROW_PADDING), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(ROW_ICON_GAP)) {
            if (icon != null) AppIcon(icon, tint = colors.mutedForeground, size = ROW_ICON)
            Column {
                RowTitle(title)
                if (description != null) RowHint(description)
            }
        }
        control()
    }
}

/** A row's icon size and the gap after it. */
private val ROW_ICON = 18.dp
private val ROW_ICON_GAP = 10.dp

internal fun plain(text: String) = AnnotatedString(text)

// ───────────────────────────── Card messages, notes, badges ─────────────────────────────

/** Replaces a card's rows: an empty state or a load error. */
@Composable
internal fun CardMessage(title: String, description: String, error: Boolean = false) {
    val colors = appColors
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp)) {
        Text(title, style = RowTitleStyle, color = if (error) colors.destructive else colors.foreground)
        RowHint(plain(description))
    }
}

@Composable
internal fun CardNote(text: String) {
    val colors = appColors
    Row(
        Modifier.fillMaxWidth().background(colors.muted.copy(alpha = 0.5f)).padding(horizontal = 16.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        AppIcon(R.drawable.ic_info, tint = colors.mutedForeground, size = 14.dp, modifier = Modifier.padding(top = 1.dp))
        Text(text, style = AppType.xs, color = colors.mutedForeground, modifier = Modifier.weight(1f))
    }
}

/** Port of `Badge`: primary, or [outline]. */
@Composable
internal fun SetBadge(text: String, outline: Boolean = false) {
    val colors = appColors
    Box(
        Modifier
            .height(20.dp)
            .then(if (outline) Modifier.border(1.dp, colors.border, CircleShape) else Modifier.background(colors.primary, CircleShape))
            .padding(horizontal = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, style = AppType.xsMedium, color = if (outline) colors.foreground else colors.onPrimary, maxLines = 1)
    }
}

// ───────────────────────────── Buttons ─────────────────────────────

internal enum class BtnKind { PRIMARY, OUTLINE, GHOST, DESTRUCTIVE_GHOST }

/** Button sizes: default (32 dp tall), small (28 dp), and square icon buttons of 28 and 24 dp. */
internal enum class BtnSize(val height: Dp, val radius: Dp, val padX: Dp, val gap: Dp, val icon: Dp, val font: TextUnit, val square: Boolean) {
    DEFAULT(32.dp, 10.dp, 10.dp, 6.dp, 16.dp, 14.sp, false),
    SM(28.dp, 8.dp, 10.dp, 4.dp, 14.dp, 12.8.sp, false),
    ICON_SM(28.dp, 8.dp, 0.dp, 0.dp, 16.dp, 14.sp, true),
    ICON_XS(24.dp, 8.dp, 0.dp, 0.dp, 14.dp, 12.sp, true),
}

/**
 * Port of the web `Button`. A destructive ghost turns red only while pressed; [selected] gives toggles the pressed
 * look.
 */
@Composable
internal fun SetButton(
    text: String?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    kind: BtnKind = BtnKind.OUTLINE,
    size: BtnSize = BtnSize.DEFAULT,
    @DrawableRes icon: Int? = null,
    iconTinted: Boolean = true,
    mark: (@Composable (Color) -> Unit)? = null,
    loading: Boolean = false,
    enabled: Boolean = true,
    selected: Boolean = false,
    description: String? = null,
) {
    val colors = appColors
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val shape = RoundedCornerShape(size.radius)
    val red = kind == BtnKind.DESTRUCTIVE_GHOST && pressed
    val shown by animateFloatAsState(if (enabled) 1f else 0.5f, tween(150), label = "set-button-enabled")
    val content = when {
        selected -> colors.primary
        kind == BtnKind.PRIMARY -> colors.onPrimary
        red -> colors.destructive
        else -> colors.foreground
    }
    val background = when {
        selected -> colors.primary.copy(alpha = 0.1f)
        kind == BtnKind.PRIMARY -> colors.primary
        kind == BtnKind.OUTLINE -> if (colors.isDark) colors.input.copy(alpha = colors.input.alpha * 0.3f) else colors.background
        red -> colors.destructive.copy(alpha = if (colors.isDark) 0.2f else 0.1f)
        else -> Color.Transparent
    }
    val border = when {
        selected -> colors.primary.copy(alpha = 0.3f)
        kind == BtnKind.OUTLINE -> if (colors.isDark) colors.input else colors.border
        else -> null
    }
    Row(
        modifier
            .height(size.height)
            .then(if (size.square) Modifier.width(size.height) else Modifier)
            .graphicsLayer { alpha = shown }
            .clip(shape)
            .background(background)
            .then(if (border != null) Modifier.border(1.dp, border, shape) else Modifier)
            .pressable(onClick, enabled && !loading, shape, pressedScale = 0.97f, interaction = interaction)
            .padding(horizontal = size.padX),
        horizontalArrangement = Arrangement.spacedBy(size.gap, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        when {
            loading -> Spinner(content)
            icon != null -> Icon(androidx.compose.ui.res.painterResource(icon), if (text == null) description else null, Modifier.size(size.icon), if (iconTinted) content else Color.Unspecified)
            mark != null -> mark(content)
        }
        if (text != null) {
            Text(
                text,
                style = TextStyle(fontFamily = NunitoSans, fontWeight = FontWeight(500), fontSize = size.font, lineHeight = 20.sp),
                color = content,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
internal fun Spinner(color: Color, size: Dp = 14.dp) {
    CircularProgressIndicator(Modifier.size(size), color = color, strokeWidth = 1.5.dp)
}

// ───────────────────────────── Segmented control ─────────────────────────────

internal class Segment<T>(val value: T, val label: String, @DrawableRes val icon: Int? = null, val mark: (@Composable (Color) -> Unit)? = null)

/**
 * Segmented control at full width: each segment gets its label's
 * width plus an equal share of the rest. The selection pill slides to the picked segment ([SEGMENT_SLIDE]).
 */
@Composable
internal fun <T> Segmented(options: List<Segment<T>>, value: T, onChange: (T) -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true) {
    val colors = appColors
    val shape = RoundedCornerShape(9.dp)
    // Segment positions (x, width). The pill isn't drawn before the first layout, snaps there, then slides on changes.
    val placed = remember { mutableStateMapOf<Int, Pair<Int, Int>>() }
    // A pick moves the pill at once and reaches [onChange] only after the slide: what it changes (the theme, the page
    // under the SIM scope) can block the main thread long enough to stall the slide. Released when the value comes
    // back, or after [SEGMENT_SETTLE_MS].
    var leading by remember { mutableStateOf<Pick<T>?>(null) }
    val change by rememberUpdatedState(onChange)
    val lead = leading
    LaunchedEffect(lead) {
        if (lead == null) return@LaunchedEffect
        delay(SEGMENT_MS.toLong())
        change(lead.value)
        delay(SEGMENT_SETTLE_MS)
        leading = null
    }
    LaunchedEffect(value) { if (leading?.value == value) leading = null }
    val shownValue = if (lead != null) lead.value else value
    val chosen = options.indexOfFirst { it.value == shownValue }
    val target = placed[chosen]
    val left = remember { Animatable(0f) }
    val span = remember { Animatable(0f) }
    var standing by remember { mutableStateOf(false) }
    LaunchedEffect(target) {
        val (x, width) = target ?: return@LaunchedEffect
        if (!standing) {
            left.snapTo(x.toFloat())
            span.snapTo(width.toFloat())
            standing = true
            return@LaunchedEffect
        }
        launch { left.animateTo(x.toFloat(), SEGMENT_SLIDE) }
        span.animateTo(width.toFloat(), SEGMENT_SLIDE)
    }
    Layout(
        content = {
            Box(
                when {
                    colors.isDark -> Modifier.background(colors.input.copy(alpha = colors.input.alpha * 0.3f), shape).border(1.dp, colors.input, shape)
                    else -> Modifier.shadow(1.dp, shape, ambientColor = Color.Black.copy(alpha = 0.1f), spotColor = Color.Black.copy(alpha = 0.1f)).background(colors.background, shape)
                },
            )
            for ((index, option) in options.withIndex()) {
                val selected = index == chosen
                val tint by animateColorAsState(if (selected) colors.foreground else colors.mutedForeground, tween(SEGMENT_MS), label = "segment")
                Box(
                    Modifier
                        .fillMaxHeight()
                        .onPlaced { placed[index] = it.positionInParent().x.roundToInt() to it.size.width }
                        .pressable({ if (!selected) leading = Pick(option.value) }, enabled, shape, pressedScale = 0.97f)
                        .padding(horizontal = 10.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (option.icon != null) AppIcon(option.icon, tint = tint, size = 14.dp) else option.mark?.invoke(tint)
                        Text(
                            option.label,
                            style = TextStyle(fontFamily = NunitoSans, fontWeight = FontWeight(500), fontSize = 13.sp, lineHeight = 18.sp),
                            color = tint,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                    }
                }
            }
        },
        modifier = modifier
            .fillMaxWidth()
            .height(36.dp)
            .graphicsLayer { alpha = if (enabled) 1f else 0.5f }
            .background(colors.muted, RoundedCornerShape(12.dp))
            .padding(3.dp),
    ) { measurables, constraints ->
        val pill = measurables.first()
        val segments = measurables.drop(1)
        val gap = 2.dp.roundToPx()
        val count = segments.size.coerceAtLeast(1)
        val available = (constraints.maxWidth - gap * (count - 1)).coerceAtLeast(0)
        val natural = segments.map { it.maxIntrinsicWidth(constraints.maxHeight) }
        val total = natural.sum().coerceAtLeast(1)
        val widths = IntArray(segments.size) { index ->
            if (total <= available) natural[index] + (available - total) / count else natural[index] * available / total
        }
        // The integer-division remainder goes to the last segment so the track is filled exactly.
        if (widths.isNotEmpty()) widths[widths.lastIndex] += available - widths.sum()
        val placeables = segments.mapIndexed { index, measurable -> measurable.measure(Constraints.fixed(widths[index].coerceAtLeast(0), constraints.maxHeight)) }
        val pillPlaceable = pill.measure(Constraints.fixed(span.value.roundToInt().coerceAtLeast(0), constraints.maxHeight))
        layout(constraints.maxWidth, constraints.maxHeight) {
            if (standing && chosen >= 0) pillPlaceable.place(left.value.roundToInt(), 0)
            var x = 0
            for (placeable in placeables) {
                placeable.place(x, 0)
                x += placeable.width + gap
            }
        }
    }
}

/** Duration of the pill slide and the label colour change. */
private const val SEGMENT_MS = 220
private val SEGMENT_SLIDE = tween<Float>(SEGMENT_MS, easing = FastOutSlowInEasing)

/** How long a pick waits for its value to come back before the pill follows the value again. */
private const val SEGMENT_SETTLE_MS = 600L

/** A pick not yet passed on; wrapped because the value itself may be null. */
private class Pick<T>(val value: T)

// ───────────────────────────── Select ─────────────────────────────

internal class SelectOption<T>(val value: T, val label: String, val hint: String? = null, val leading: (@Composable () -> Unit)? = null)

/** Select: a full-width trigger with its list in a popover. */
@Composable
internal fun <T> SelectField(value: T, options: List<SelectOption<T>>, onChange: (T) -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true) {
    val colors = appColors
    val density = LocalDensity.current
    var open by remember { mutableStateOf(false) }
    // Keeps the popover composed until its exit animation ends.
    val shown = remember { MutableTransitionState(false) }
    shown.targetState = open
    var anchorWidth by remember { mutableIntStateOf(0) }
    val current = options.firstOrNull { it.value == value }
    val shape = RoundedCornerShape(10.dp)
    Box(modifier.fillMaxWidth()) {
        Row(
            Modifier
                .fillMaxWidth()
                .height(32.dp)
                .onSizeChanged { anchorWidth = it.width }
                .graphicsLayer { alpha = if (enabled) 1f else 0.5f }
                .clip(shape)
                .background(if (colors.isDark) colors.input.copy(alpha = colors.input.alpha * 0.3f) else Color.Transparent)
                .border(1.dp, colors.input, shape)
                .pressable({ open = true }, enabled, shape, pressedScale = 0.99f)
                .padding(start = 10.dp, end = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            current?.leading?.invoke()
            Text(current?.label.orEmpty(), style = AppType.sm, color = colors.foreground, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            AppIcon(R.drawable.ic_unfold_more, tint = colors.mutedForeground, size = 16.dp)
        }
        if (shown.currentState || shown.targetState) {
            Popup(
                alignment = Alignment.TopStart,
                offset = IntOffset(0, with(density) { 36.dp.roundToPx() }),
                onDismissRequest = { open = false },
                properties = PopupProperties(focusable = true),
            ) {
                val popover = RoundedCornerShape(10.dp)
                AnimatedVisibility(shown, enter = popoverIn(density), exit = popoverOut(density)) {
                    Column(
                        Modifier
                            .widthIn(min = with(density) { anchorWidth.toDp() })
                            .width(IntrinsicSize.Max)
                            .shadow(12.dp, popover, ambientColor = Color.Black.copy(alpha = 0.2f), spotColor = Color.Black.copy(alpha = 0.2f))
                            .background(colors.card, popover)
                            .border(1.dp, colors.foreground.copy(alpha = 0.1f), popover)
                            .padding(4.dp),
                    ) {
                        for (option in options) {
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .height(36.dp)
                                    .pressable({
                                        open = false
                                        if (option.value != value) onChange(option.value)
                                    }, shape = RoundedCornerShape(6.dp), pressedScale = 0.99f)
                                    .padding(start = 8.dp, end = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                option.leading?.invoke()
                                Text(option.label, style = AppType.sm, color = colors.foreground, maxLines = 1, modifier = Modifier.weight(1f))
                                if (option.hint != null) Text(option.hint, style = AppType.monoSm.copy(fontWeight = FontWeight(400), fontFeatureSettings = "tnum"), color = colors.mutedForeground, maxLines = 1)
                                Box(Modifier.size(16.dp), contentAlignment = Alignment.Center) {
                                    if (option.value == value) AppIcon(R.drawable.ic_check, tint = colors.foreground, size = 16.dp)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/** Popover enter: fades in, grows from 95 % and slides down 8 dp, from the trigger's middle. */
private fun popoverIn(density: Density): EnterTransition =
    scaleIn(tween(POPOVER_MS), initialScale = 0.95f, transformOrigin = TransformOrigin(0.5f, 0f)) + fadeIn(tween(POPOVER_MS)) +
        slideInVertically(tween(POPOVER_MS)) { with(density) { -8.dp.roundToPx() } }

/** Popover exit: the enter reversed. */
private fun popoverOut(density: Density): ExitTransition =
    scaleOut(tween(POPOVER_MS), targetScale = 0.95f, transformOrigin = TransformOrigin(0.5f, 0f)) + fadeOut(tween(POPOVER_MS)) +
        slideOutVertically(tween(POPOVER_MS)) { with(density) { -8.dp.roundToPx() } }

private const val POPOVER_MS = 100

// ───────────────────────────── Slider ─────────────────────────────

/**
 * Port of the web `Slider`. A tap jumps, a horizontal drag slides (vertical drags still scroll the page); values
 * snap to [step].
 */
@Composable
internal fun SliderField(value: Float, range: ClosedFloatingPointRange<Float>, step: Float, onChange: (Float) -> Unit, modifier: Modifier = Modifier) {
    val colors = appColors
    val change by rememberUpdatedState(onChange)
    var widthPx by remember { mutableIntStateOf(0) }
    val thumbPx = with(LocalDensity.current) { 12.dp.toPx() }

    fun valueAt(x: Float): Float {
        val usable = (widthPx - thumbPx).coerceAtLeast(1f)
        val fraction = ((x - thumbPx / 2) / usable).coerceIn(0f, 1f)
        val raw = range.start + fraction * (range.endInclusive - range.start)
        val snapped = range.start + ((raw - range.start) / step).roundToInt() * step
        // Two decimals at most: 9 + 31 × 0.1 should read 12.1, not 12.100000000000001.
        return ((snapped * 100).roundToInt() / 100f).coerceIn(range.start, range.endInclusive)
    }

    val fraction = ((value - range.start) / (range.endInclusive - range.start)).coerceIn(0f, 1f)
    Box(
        modifier
            .fillMaxWidth()
            .height(28.dp)
            .onSizeChanged { widthPx = it.width }
            .pointerInput(range, step) { detectTapGestures { change(valueAt(it.x)) } }
            // The thumb tracks the finger position, not the drag deltas after touch slop.
            .pointerInput(range, step) {
                detectHorizontalDragGestures(onDragStart = { change(valueAt(it.x)) }) { event, _ ->
                    event.consume()
                    change(valueAt(event.position.x))
                }
            },
        contentAlignment = Alignment.CenterStart,
    ) {
        Canvas(Modifier.fillMaxWidth().height(14.dp)) {
            val radius = 2.dp.toPx()
            val half = thumbPx / 2
            val cy = size.height / 2
            val x = half + fraction * (size.width - thumbPx)
            drawRoundRect(colors.border, Offset(0f, cy - radius), Size(size.width, radius * 2), CornerRadius(radius))
            drawRoundRect(colors.primary, Offset(0f, cy - radius), Size(x, radius * 2), CornerRadius(radius))
            drawCircle(Color.White, half, Offset(x, cy))
            drawCircle(colors.primary, half - 0.5.dp.toPx(), Offset(x, cy), style = Stroke(1.dp.toPx()))
        }
    }
}

// ───────────────────────────── Dialog and fields ─────────────────────────────

/** Port of the web `Dialog` at phone width. */
@Composable
internal fun SetDialog(
    title: String,
    description: String?,
    onDismiss: () -> Unit,
    dismissible: Boolean = true,
    footer: @Composable ColumnScope.() -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    val colors = appColors
    Dialog(onDismissRequest = { if (dismissible) onDismiss() }, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        val window = (LocalView.current.parent as? DialogWindowProvider)?.window
        val density = LocalDensity.current
        LaunchedEffect(window) {
            window?.setDimAmount(0.1f)
            // Blur behind where supported, strong enough to make the page unreadable (4 px is not).
            if (window != null && Build.VERSION.SDK_INT >= 31) {
                window.addFlags(WindowManager.LayoutParams.FLAG_BLUR_BEHIND)
                window.attributes = window.attributes.apply { blurBehindRadius = with(density) { 12.dp.roundToPx() } }
            }
        }
        Box(
            Modifier
                .fillMaxSize()
                .clickable(remember { MutableInteractionSource() }, null) { if (dismissible) onDismiss() }
                .systemBarsPadding()
                .imePadding()
                .padding(16.dp),
            contentAlignment = Alignment.Center,
        ) {
            val shape = RoundedCornerShape(14.dp)
            Column(
                Modifier
                    .widthIn(max = 384.dp)
                    .fillMaxWidth()
                    .shadow(16.dp, shape, ambientColor = Color.Black.copy(alpha = 0.25f), spotColor = Color.Black.copy(alpha = 0.25f))
                    .clip(shape)
                    .background(colors.background)
                    .border(1.dp, colors.foreground.copy(alpha = 0.1f), shape)
                    .clickable(remember { MutableInteractionSource() }, null) {},
            ) {
                Box(Modifier.weight(1f, fill = false)) {
                    Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                        Column(Modifier.padding(end = 24.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(title, style = AppType.base.copy(fontWeight = FontWeight(500), lineHeight = 20.sp), color = colors.foreground)
                            if (description != null) Text(description, style = AppType.sm, color = colors.mutedForeground)
                        }
                        content()
                    }
                    SetButton(
                        null, onDismiss, Modifier.align(Alignment.TopEnd).padding(8.dp),
                        kind = BtnKind.GHOST, size = BtnSize.ICON_SM, icon = R.drawable.ic_close, enabled = dismissible,
                        description = stringResource(R.string.action_close),
                    )
                }
                Box(Modifier.fillMaxWidth().height(1.dp).background(colors.border))
                Column(Modifier.fillMaxWidth().background(colors.muted.copy(alpha = 0.5f)).padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp), content = footer)
            }
        }
    }
}

@Composable
internal fun FieldLabel(text: String) {
    Text(text.uppercase(), style = FieldLabelStyle, color = appColors.mutedForeground)
}

@Composable
internal fun FieldError(text: String) {
    Text(text, style = AppType.xs.copy(lineHeight = 19.sp), color = appColors.destructive)
}

/** Text input, 36 dp tall, 16 sp text; a password field gets a reveal toggle. */
@Composable
internal fun SetInput(
    value: String,
    onChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    password: Boolean = false,
    enabled: Boolean = true,
    autoFocus: Boolean = false,
    imeAction: ImeAction = ImeAction.Done,
    onAction: () -> Unit = {},
    placeholder: String? = null,
    /** Keyboard type; defaults to text, or password for a password field. */
    keyboardType: KeyboardType? = null,
) {
    val colors = appColors
    var visible by remember { mutableStateOf(false) }
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    val focus = remember { FocusRequester() }
    val shape = RoundedCornerShape(10.dp)
    if (autoFocus) LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
    BasicTextField(
        value = value,
        onValueChange = onChange,
        modifier = modifier.fillMaxWidth().focusRequester(focus),
        enabled = enabled,
        singleLine = true,
        textStyle = AppType.base.copy(color = colors.foreground),
        cursorBrush = SolidColor(colors.primary),
        keyboardOptions = KeyboardOptions(
            capitalization = KeyboardCapitalization.None,
            autoCorrectEnabled = false,
            keyboardType = keyboardType ?: if (password) KeyboardType.Password else KeyboardType.Text,
            imeAction = imeAction,
        ),
        keyboardActions = KeyboardActions(onDone = { onAction() }, onGo = { onAction() }, onNext = { onAction() }),
        visualTransformation = if (password && !visible) PasswordVisualTransformation() else VisualTransformation.None,
        interactionSource = interaction,
        decorationBox = { inner ->
            Row(
                Modifier
                    .fillMaxWidth()
                    .height(36.dp)
                    .graphicsLayer { alpha = if (enabled) 1f else 0.5f }
                    .background(if (colors.isDark) colors.input.copy(alpha = colors.input.alpha * 0.3f) else Color.Transparent, shape)
                    .border(1.dp, if (focused) colors.primary else colors.input, shape)
                    .padding(start = 10.dp, end = if (password) 4.dp else 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                    if (value.isEmpty() && placeholder != null) Text(placeholder, style = AppType.base, color = colors.mutedForeground, maxLines = 1)
                    inner()
                }
                if (password) {
                    SetButton(
                        null, { visible = !visible },
                        kind = BtnKind.GHOST, size = BtnSize.ICON_XS, icon = if (visible) R.drawable.ic_view_off else R.drawable.ic_view, enabled = enabled,
                        description = stringResource(if (visible) R.string.set_password_hide else R.string.set_password_show),
                    )
                }
            }
        },
    )
}
