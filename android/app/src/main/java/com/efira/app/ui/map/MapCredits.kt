package com.efira.app.ui.map

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import com.efira.app.ui.components.pressTint
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.fromHtml
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.efira.app.R
import com.efira.app.map.CreditsRoom
import com.efira.app.map.MapCredits
import com.efira.app.map.MapEngine
import com.efira.app.ui.components.GlassBox
import com.efira.app.ui.components.AppIcon
import com.efira.app.ui.components.pressable
import com.efira.app.ui.main.insetHighlight
import com.efira.app.ui.theme.AppType
import com.efira.app.ui.theme.appColors
import kotlin.math.roundToInt
import kotlinx.coroutines.delay

/*
 * Map credits in an app-styled glass popover opened from the info button in the map's corner. MapLibre's own dialog
 * (a bare white AlertDialog) lists only credits with a link, which leaves a satellite style (credits without links)
 * with just its title. This popover lists every source's credits with live links, then MapLibre. The info button is
 * the app's own; MapLibre's is disabled.
 */

// Popover motion: in over 120 ms from 97 % scale, out over 120 ms.
private val EnterEase = CubicBezierEasing(0.16f, 1f, 0.3f, 1f)
private val ExitEase = CubicBezierEasing(0.25f, 0.1f, 0.25f, 1f)

private const val MAPLIBRE_URL = "https://maplibre.org/"

// Credits line: shown for at most five seconds; in over 220 ms from 96 % scale, out over 200 ms.
private const val LINE_UP_MS = 5_000L
private const val LINE_IN_MS = 220
private const val LINE_OUT_MS = 200

// Info button: a 32 dp glass circle (the shutter's is 40, like the floating bar), centred on the spot of MapLibre's
// 20 dp icon (CreditsRoom.icon); 12 dp from the screen edge, like the legend.
private val BUTTON = 32.dp
private val OLD_ICON_HALF = 10.dp
private val EDGE = 12.dp

/**
 * Whether the credits line sits level with the info button on the opposite side instead of over the legend: when shown
 * permanently ([forGood]: no legend to hold a kept credit), or when the button sits over the panels ([CreditsRoom.icon]
 * null) where a line would cover it.
 */
private fun acrossIcon(room: CreditsRoom, forGood: Boolean): Boolean = forGood || room.icon == null

/** Info button position (left, top) in a [width] × [height] px box. */
private fun Density.buttonAt(room: CreditsRoom, width: Int, height: Int): IntOffset {
    val size = BUTTON.roundToPx()
    val x = if (room.left) room.iconSide + EDGE.roundToPx() else width - room.iconSide - EDGE.roundToPx() - size
    // Level with the floating bar when beside it, else just above the panels.
    val bottom = room.icon?.let { it + OLD_ICON_HALF.roundToPx() - size / 2 } ?: (room.bottom + 8.dp.roundToPx())
    return IntOffset(x, height - bottom - size)
}

/** Credits popover and line state; one per map engine. */
@Stable
class MapCreditsState {
    /** The last opened credits, kept while the popover fades out. */
    internal var shown by mutableStateOf<MapCredits?>(null)
        private set

    var open by mutableStateOf(false)
        private set

    /** The popover layer's window offset and the card bounds within it, for outside-press detection. */
    internal var layerInWindow = Offset.Zero
    internal var card = Rect.Zero

    /** Whether the credits text line is up ([MapCreditsLine]). */
    var lineUp by mutableStateOf(false)
        private set

    /** Incremented each time the line shows, restarting its five-second timer. */
    internal var lineTurn by mutableIntStateOf(0)
        private set

    fun showLine() {
        lineUp = true
        lineTurn++
    }

    fun hideLine() {
        lineUp = false
    }

    /** Info button tap: opens with [credits], or closes if open. */
    fun toggle(credits: MapCredits) {
        lineUp = false
        if (open) {
            open = false
            return
        }
        shown = credits
        open = true
    }

    fun close() {
        open = false
    }

    /**
     * Closes the credits on a press outside the card ([at] in root coordinates). Presses on the info button are
     * ignored: its click follows and toggles, which would otherwise reopen them.
     */
    fun outsidePress(at: Offset) {
        if (!open || card.contains(at)) return
        val anchor = shown?.anchor
        if (anchor != null && anchorRect(anchor).contains(at)) return
        open = false
    }

    internal fun anchorRect(anchor: android.graphics.Rect): Rect =
        Rect(anchor.left - layerInWindow.x, anchor.top - layerInWindow.y, anchor.right - layerInWindow.x, anchor.bottom - layerInWindow.y)
}

/** For the screen root: a press outside the open credits closes them and still reaches what is beneath. */
fun Modifier.dismissCreditsOnOutsidePress(state: MapCreditsState): Modifier = pointerInput(state) {
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
        state.outsidePress(down.position)
    }
}

/**
 * The map's info button; opens the credits ([MapCreditsState.toggle]) anchored on it. Place it directly over the map,
 * below its panels and menus.
 */
@Composable
fun MapCreditsButton(engine: MapEngine, state: MapCreditsState) {
    val colors = appColors
    var bounds by remember { mutableStateOf(Rect.Zero) }
    val description = stringResource(R.string.map_credits_title)
    Layout(
        // The panels take its place in the app's own shots (droppedInShot).
        modifier = Modifier.fillMaxSize().then(com.efira.app.ui.shot.shotHidden()),
        content = {
            GlassBox(colors.glassPanel, CircleShape, Modifier.insetHighlight(colors.isDark, null), shadow = 6.dp) {
                Box(
                    Modifier
                        .size(BUTTON)
                        .clip(CircleShape)
                        .onGloballyPositioned { bounds = it.boundsInWindow() }
                        .clickable(remember { MutableInteractionSource() }, pressTint(), role = Role.Button) {
                            val at = android.graphics.Rect(bounds.left.roundToInt(), bounds.top.roundToInt(), bounds.right.roundToInt(), bounds.bottom.roundToInt())
                            state.toggle(MapCredits(engine.credits(), at))
                        }
                        .semantics { contentDescription = description },
                    contentAlignment = Alignment.Center,
                ) {
                    val tint by animateColorAsState(if (state.open) colors.foreground else colors.mutedForeground, tween(160), label = "credits-i")
                    AppIcon(R.drawable.ic_info, tint = tint, size = 16.dp)
                }
            }
        },
    ) { measurables, constraints ->
        val child = measurables.single().measure(Constraints())
        // Read in layout, not composition: the room changes on every frame of a panel animation.
        val at = buttonAt(engine.creditsRoom, constraints.maxWidth, constraints.maxHeight)
        layout(constraints.maxWidth, constraints.maxHeight) { child.place(at) }
    }
}

/**
 * Credits popover anchored on the info button ([MapCreditsButton]) or the tapped credits line: 288 dp wide (less on
 * narrow screens), aligned to the anchor's side, above it (below if there is no room). Place it last on the screen
 * root, which must carry [dismissCreditsOnOutsidePress]. ✕, Back or the button close it too.
 */
@Composable
fun MapCreditsPopup(state: MapCreditsState) {
    val progress = remember { Animatable(0f) }
    LaunchedEffect(state.open) {
        progress.animateTo(if (state.open) 1f else 0f, tween(120, easing = if (state.open) EnterEase else ExitEase))
    }
    // Read as a boolean so fade frames only redraw the card, without recomposing.
    val present by remember { derivedStateOf { progress.value > 0f } }
    val credits = state.shown ?: return
    if (!state.open && !present) return
    BackHandler(state.open) { state.close() }

    val colors = appColors
    val density = LocalDensity.current
    val statusBar = WindowInsets.statusBars.getTop(density)
    val shape = RoundedCornerShape(12.dp)
    val ring = colors.foreground.copy(alpha = 0.05f)
    var above by remember { mutableStateOf(true) }
    var originX by remember { mutableFloatStateOf(0f) }
    Layout(
        modifier = Modifier.fillMaxSize().onGloballyPositioned { state.layerInWindow = it.positionInWindow() },
        content = {
            GlassBox(
                colors.glassPanel, shape,
                Modifier
                    .graphicsLayer {
                        val t = progress.value
                        alpha = t
                        scaleX = 0.97f + 0.03f * t
                        scaleY = 0.97f + 0.03f * t
                        transformOrigin = TransformOrigin(originX, if (above) 1f else 0f)
                    }
                    .drawBehind {
                        val width = 1.dp.toPx()
                        drawRoundRect(ring, Offset(-width / 2, -width / 2), Size(size.width + width, size.height + width), CornerRadius(12.dp.toPx() + width / 2), style = Stroke(width))
                    }
                    // Consume presses inside so they don't reach the map.
                    .clickable(remember { MutableInteractionSource() }, null) {},
            ) {
                CreditsBody(credits.lines, onClose = state::close)
            }
        },
    ) { measurables, constraints ->
        val margin = 8.dp.roundToPx()
        val gap = 8.dp.roundToPx()
        val anchor = state.anchorRect(credits.anchor)
        val width = 288.dp.roundToPx().coerceAtMost((constraints.maxWidth - 2 * margin).coerceAtLeast(0))
        val roomAbove = (anchor.top.roundToInt() - gap - statusBar - margin).coerceAtLeast(0)
        val roomBelow = (constraints.maxHeight - margin - anchor.bottom.roundToInt() - gap).coerceAtLeast(0)
        val child = measurables.single().measure(Constraints(minWidth = width, maxWidth = width, maxHeight = maxOf(roomAbove, roomBelow)))
        layout(constraints.maxWidth, constraints.maxHeight) {
            above = child.height <= roomAbove || roomAbove >= roomBelow
            // The card's edge slightly past the button's on that side, so the button sits under its corner.
            val reach = 6.dp.roundToPx()
            val wanted = if (anchor.center.x < constraints.maxWidth / 2f) anchor.left.roundToInt() - reach else anchor.right.roundToInt() + reach - child.width
            val x = wanted.coerceIn(margin, (constraints.maxWidth - child.width - margin).coerceAtLeast(margin))
            val y = if (above) anchor.top.roundToInt() - gap - child.height else anchor.bottom.roundToInt() + gap
            if (child.width > 0) originX = ((anchor.center.x - x) / child.width).coerceIn(0f, 1f)
            state.card = Rect(x.toFloat(), y.toFloat(), (x + child.width).toFloat(), (y + child.height).toFloat())
            child.place(x, y)
        }
    }
}

/** Sources last shown in the line, and whether the map was visible then. */
private class LineSeen {
    var lines: List<String>? = null
    var shown = false
}

/**
 * Map credits as text for a while, as the map data requires (OpenStreetMap attribution guideline: visible with the
 * map; may collapse after five seconds or on the first map touch, the info button keeping it). Shown when the map
 * becomes visible ([shown]) or its sources change (another style, not the same style reloaded for the theme); hidden
 * after [LINE_UP_MS], on the first touch of the map, when the credits open, or while something covers the map
 * ([inFront] false). Placed over the legend and the buttons on it ([MapEngine.creditsLift]) on the button's side when
 * the button is level with the floating bar, else level with the button on the opposite side, 12 dp from the edge
 * ([acrossIcon]). Animates in from 96 % and back toward its edge; a tap opens the credits. Place it directly over the
 * map, below its panels and menus, so it also appears in screenshots of the map.
 */
@Composable
fun MapCreditsLine(engine: MapEngine, state: MapCreditsState, shown: Boolean, inFront: Boolean) {
    val lines = engine.creditsLines
    val kept = engine.creditsKept != null
    val seen = remember { LineSeen() }
    LaunchedEffect(shown, inFront, lines, kept) {
        // The map became visible again: show the line again even if unchanged.
        if (shown && !seen.shown) seen.lines = null
        seen.shown = shown
        // Styles with always-visible credits skip the timed line; the legend keeps them ([LegendCredit]).
        if (!shown || !inFront || kept) {
            state.hideLine()
            return@LaunchedEffect
        }
        if (lines.isNotEmpty() && lines != seen.lines) {
            seen.lines = lines
            state.showLine()
        }
    }
    LaunchedEffect(state.lineTurn) {
        if (!state.lineUp) return@LaunchedEffect
        delay(LINE_UP_MS)
        state.hideLine()
    }
    DisposableEffect(engine, state) {
        val touched = { state.hideLine() }
        engine.addTouchListener(touched)
        onDispose { engine.removeTouchListener(touched) }
    }
    // Such a style without a legend to hold the credit: this line, permanently, level with the button on the opposite
    // side (the legend's position would leave it floating).
    val forGood = kept && !engine.creditsUnderLegend && shown && inFront
    val up = state.lineUp || forGood
    // Keep the position while fading out (a plain holder, not state: written during composition).
    val atIcon = remember { booleanArrayOf(false) }
    if (up) atIcon[0] = forGood
    val progress = remember { Animatable(0f) }
    LaunchedEffect(up) {
        progress.animateTo(if (up) 1f else 0f, tween(if (up) LINE_IN_MS else LINE_OUT_MS, easing = if (up) EnterEase else ExitEase))
    }
    // Read as a boolean so animation frames only redraw the line, without recomposing.
    val present by remember { derivedStateOf { progress.value > 0f } }
    if (!up && !present) return

    val text = remember(lines) { lines.joinToString(" · ") { AnnotatedString.fromHtml(it).text.trim() } }
    val colors = appColors
    val shape = RoundedCornerShape(8.dp)
    val ring = colors.foreground.copy(alpha = 0.05f)
    var bounds by remember { mutableStateOf(Rect.Zero) }
    val inShot = com.efira.app.ui.shot.inShotFrame()
    Layout(
        modifier = Modifier.fillMaxSize(),
        content = {
            GlassBox(
                colors.glassPanel, shape,
                Modifier
                    .graphicsLayer {
                        val t = progress.value
                        val room = engine.creditsRoom
                        alpha = t
                        scaleX = 0.96f + 0.04f * t
                        scaleY = 0.96f + 0.04f * t
                        // Move toward its edge: down over the legend, sideways on the opposite side.
                        if (acrossIcon(room, atIcon[0])) {
                            translationX = (1f - t) * 4.dp.toPx() * (if (room.left) 1f else -1f)
                            transformOrigin = TransformOrigin(if (room.left) 1f else 0f, 0.5f)
                        } else {
                            translationY = (1f - t) * 4.dp.toPx()
                            transformOrigin = TransformOrigin(if (room.left) 0f else 1f, 1f)
                        }
                    }
                    .drawBehind {
                        val width = 1.dp.toPx()
                        drawRoundRect(ring, Offset(-width / 2, -width / 2), Size(size.width + width, size.height + width), CornerRadius(8.dp.toPx() + width / 2), style = Stroke(width))
                    }
                    .onGloballyPositioned { bounds = it.boundsInWindow() }
                    .clickable(remember { MutableInteractionSource() }, null) {
                        val at = android.graphics.Rect(bounds.left.roundToInt(), bounds.top.roundToInt(), bounds.right.roundToInt(), bounds.bottom.roundToInt())
                        state.toggle(MapCredits(lines, at))
                    },
            ) {
                Text(
                    text,
                    style = AppType.px11.copy(fontWeight = FontWeight(400)),
                    color = colors.mutedForeground,
                    maxLines = 3,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                )
            }
        },
    ) { measurables, constraints ->
        // Read in layout, not composition: the room changes on every frame of a panel animation.
        val room = engine.creditsRoom
        val margin = 12.dp.roundToPx()
        val gap = 8.dp.roundToPx()
        // In the app's own shots the panels stand where the button is, so the line goes over them.
        val shot = inShot()
        val across = !shot && acrossIcon(room, atIcon[0])
        val icon = buttonAt(room, constraints.maxWidth, constraints.maxHeight)
        val size = BUTTON.roundToPx()
        // Across: from the opposite edge (minus what covers it) to 8 dp short of the button.
        val width = when {
            !across -> constraints.maxWidth - room.side - 2 * margin
            room.left -> constraints.maxWidth - room.far - EDGE.roundToPx() - (icon.x + size + gap)
            else -> icon.x - gap - room.far - EDGE.roundToPx()
        }
        val child = measurables.single().measure(Constraints(maxWidth = width.coerceIn(0, 320.dp.roundToPx())))
        layout(constraints.maxWidth, constraints.maxHeight) {
            if (across) {
                // At the opposite edge, 12 dp in like the button: level with the button's centre, or its bottom if the
                // line is taller.
                val x = if (room.left) constraints.maxWidth - room.far - EDGE.roundToPx() - child.width else room.far + EDGE.roundToPx()
                val y = if (child.height <= size) icon.y + (size - child.height) / 2 else icon.y + size - child.height
                child.place(x, y)
            } else {
                // Over the legend (or whatever takes its place) and the buttons on it.
                val x = if (room.left) room.side + margin else constraints.maxWidth - room.side - margin - child.width
                child.place(x, constraints.maxHeight - room.bottom - engine.creditsLift - gap - child.height + if (shot) engine.shotDrop() else 0)
            }
        }
    }
}

/**
 * The short credit of a style that must keep it visible ([MapEngine.creditsKept]: "© OpenStreetMap" on OSM's own tile
 * servers) as the legend's last line, under a hairline. The full credit with links is behind the info button. Fades
 * with the style (220 / 200 ms), keeping its text while fading; the legend's height follows (its own
 * animateContentSize). Hidden under the floor plan ([hidden]); without a legend, [MapCreditsLine] shows the credits
 * instead.
 */
@Composable
fun LegendCredit(engine: MapEngine, hidden: Boolean) {
    val credit = engine.creditsKept?.takeIf { !hidden }
    DisposableEffect(engine, credit != null) {
        engine.creditsUnderLegend = credit != null
        onDispose { engine.creditsUnderLegend = false }
    }
    // (A plain holder, not state: written during composition.)
    val said = remember { arrayOf("") }
    if (credit != null) said[0] = credit
    val colors = appColors
    val line = colors.border.copy(alpha = colors.border.alpha * 0.5f)
    AnimatedVisibility(credit != null, enter = fadeIn(tween(LINE_IN_MS)), exit = fadeOut(tween(LINE_OUT_MS))) {
        Box(Modifier.fillMaxWidth().padding(top = 4.dp).topEdge(line)) {
            // Another base map's credit, or Google's copyright line once the camera stops, cross-fades.
            AnimatedContent(
                said[0],
                transitionSpec = { fadeIn(tween(LINE_IN_MS)) togetherWith fadeOut(tween(LINE_OUT_MS)) using SizeTransform(clip = false) },
                label = "legend-credit",
            ) { text ->
                Text(
                    text,
                    style = AppType.px10,
                    color = colors.mutedForeground,
                    maxLines = 3,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 4.dp, end = 4.dp, top = 4.dp, bottom = 1.dp),
                )
            }
        }
    }
}

@Composable
private fun CreditsBody(lines: List<String>, onClose: () -> Unit) {
    val colors = appColors
    val line = colors.border.copy(alpha = colors.border.alpha * 0.5f)
    val rowLine = colors.border.copy(alpha = colors.border.alpha * 0.3f)
    val linkColor = colors.foreground
    val texts = remember(lines, linkColor) {
        val links = TextLinkStyles(
            style = SpanStyle(color = linkColor, textDecoration = TextDecoration.Underline),
            pressedStyle = SpanStyle(color = linkColor, background = linkColor.copy(alpha = 0.1f), textDecoration = TextDecoration.Underline),
        )
        lines.map { AnnotatedString.fromHtml(it, linkStyles = links) }
    }
    val uri = LocalUriHandler.current
    val engineLabel = stringResource(R.string.map_credits_engine)
    Column {
        Row(
            Modifier.fillMaxWidth().bottomEdge(line).padding(start = 12.dp, end = 6.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            AppIcon(R.drawable.ic_info, tint = colors.mutedForeground, size = 14.dp)
            Text(stringResource(R.string.map_credits_title), style = AppType.smSemibold, color = colors.foreground, maxLines = 1, modifier = Modifier.weight(1f))
            Box(
                Modifier.size(32.dp).pressable(onClose, shape = RoundedCornerShape(8.dp)),
                contentAlignment = Alignment.Center,
            ) { AppIcon(R.drawable.ic_close, tint = colors.mutedForeground, size = 14.dp, description = stringResource(R.string.action_close)) }
        }
        Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) {
            texts.forEachIndexed { index, text ->
                Row(
                    Modifier
                        .fillMaxWidth()
                        .then(if (index < texts.lastIndex) Modifier.bottomEdge(rowLine) else Modifier)
                        .padding(horizontal = 12.dp, vertical = 9.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    AppIcon(R.drawable.ic_layers, Modifier.padding(top = 2.5.dp), tint = colors.mutedForeground, size = 12.dp)
                    Text(text, style = AppType.xs.copy(lineHeight = 17.sp), color = colors.mutedForeground, modifier = Modifier.weight(1f))
                }
            }
        }
        // The MapLibre row, 32 dp, under a hairline: opens its page.
        Row(
            Modifier
                .fillMaxWidth()
                .topEdge(line)
                .pressable({ uri.openUri(MAPLIBRE_URL) }, shape = RectangleShape, pressedScale = 1f)
                .height(32.dp)
                .padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                buildAnnotatedString {
                    append(engineLabel)
                    append(" ")
                    withStyle(SpanStyle(color = colors.foreground, fontWeight = FontWeight(600))) { append("MapLibre") }
                },
                style = AppType.px11.copy(fontWeight = FontWeight(400)),
                color = colors.mutedForeground,
                maxLines = 1,
                modifier = Modifier.weight(1f),
            )
            AppIcon(R.drawable.ic_external, tint = colors.mutedForeground, size = 12.dp)
        }
    }
}

private fun Modifier.bottomEdge(color: Color): Modifier = drawBehind {
    val width = 1.dp.toPx()
    drawRect(color, Offset(0f, size.height - width), Size(size.width, width))
}

private fun Modifier.topEdge(color: Color): Modifier = drawBehind {
    drawRect(color, Offset.Zero, Size(size.width, 1.dp.toPx()))
}
