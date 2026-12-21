package com.efira.app.ui.modem

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.PathOperation
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.addOutline
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.GraphicsLayerScope
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.offset
import androidx.compose.ui.util.lerp
import androidx.compose.ui.zIndex
import com.efira.app.ui.glass.GlassState
import com.efira.app.ui.glass.glass
import com.efira.app.ui.theme.appColors
import kotlin.math.roundToInt

/**
 * Shared header of the modem pages and the map: the title bar and the serving cell
 * panel. On a page the panel is its own card; on the map both form one glass card. Switching morphs margins, corners,
 * background and shadow over [HEAD_MORPH_MS] and cross-fades the two title bars. The map page fills in its fields.
 */
@Stable
internal class ModemHead {
    /** The map's title bar; null without a map page. */
    var mapTitle by mutableStateOf<(@Composable () -> Unit)?>(null)

    /** What the card blurs on the map: the floor plan's glass while it is up, else the map's. */
    var mapGlass by mutableStateOf<GlassState?>(null)

    /** Opacity of the map's card: it fades out with the panels on a map tap and comes back alone for a tapped dot or site. */
    var mapChrome by mutableStateOf<() -> Float>({ 1f })

    /** True while the map's card is shown or still fading, so it takes taps. */
    var mapDressed by mutableStateOf(true)

    /** Drawn under the head in place of the map: the indoor floor plan. */
    var under by mutableStateOf<(@Composable () -> Unit)?>(null)

    var rootTop by mutableIntStateOf(0)

    /** Heights in px of the page's title bar and panel; the page below reserves them. */
    var titleHeight by mutableIntStateOf(0)
    var panelHeight by mutableIntStateOf(0)

    /** On the map, px from the head's top: end of the title bar (menus drop from it) and end of the card. */
    var mapTitleEnd by mutableIntStateOf(0)
    var mapEnd by mutableIntStateOf(0)

    /** Px right of the map's card: 0 unless a wide window narrows it to the modem column (WideColumns). */
    var mapCardRoom by mutableIntStateOf(0)
}

/** Page ↔ map morph duration. */
internal const val HEAD_MORPH_MS = 220

/** The app's standard curve, cubic-bezier(.2, 0, 0, 1). */
internal val HEAD_EASE = CubicBezierEasing(0.2f, 0f, 0f, 1f)

/**
 * Draws [ModemHead]. [morph] runs 0 (page) to 1 (map); [shown] is the head's opacity. Both are read in layout and draw
 * only. [glass] is null without a map. [toMap] says which title bar takes taps. [panel] is the serving panel content,
 * null when there is none; [panelLook] applies the page's SIM fade and held-reading grey to it. In a wide window
 * (WideColumns) the head is narrower than the window, in px read at layout (0 or more than the width: the whole width):
 * on a page the title bar [pageWidth] and the panel [panelWidth], on the map the card [cardWidth].
 */
@Composable
internal fun ModemHeadView(
    head: ModemHead,
    morph: () -> Float,
    shown: () -> Float,
    glass: GlassState?,
    pageTitle: (@Composable () -> Unit)?,
    mapTitle: (@Composable () -> Unit)?,
    toMap: Boolean,
    panel: (@Composable () -> Unit)?,
    panelLook: Modifier,
    modifier: Modifier = Modifier,
    pageWidth: () -> Int = { 0 },
    panelWidth: () -> Int = { 0 },
    cardWidth: () -> Int = { 0 },
) {
    val colors = appColors
    val density = LocalDensity.current
    val statusTop = WindowInsets.statusBars.getTop(density)
    // A stable lambda for the remembered shapes, whatever lambda each composition passes.
    val morphNow by rememberUpdatedState(morph)
    @Suppress("NAME_SHADOWING")
    val morph = remember { { morphNow() } }
    // Glass only once the morph starts: on the page it would be computed for nothing on every map frame.
    val glassUp by remember { derivedStateOf { morph() > 0f } }
    val cardGlass = glass?.takeIf { glassUp }
    val style = colors.glassPanel
    // The hairline is drawn by cardEdge along the outer edge only; the panel draws the line between the parts.
    val plain = remember(style) { style.copy(border = Color.Transparent) }
    val hasPanel = panel != null
    val shadowColor = if (colors.isDark) Color.Black else Color(0x33101828)
    val titleShape = remember(hasPanel) {
        HeadShape({ CARD_RADIUS * morph() }, { if (hasPanel) 0f else CARD_RADIUS * morph() })
    }
    val panelShape = remember { HeadShape({ lerp(PANEL_RADIUS, 0f, morph()) }, { lerp(PANEL_RADIUS, CARD_RADIUS, morph()) }) }
    val heights = remember { IntArray(2) }
    val page = colors.background
    Layout(
        content = {
            Box(
                Modifier.graphicsLayer {
                    shadowElevation = CARD_SHADOW.toPx() * morph()
                    shape = CARD_SHAPE
                    clip = false
                    ambientShadowColor = shadowColor
                    spotShadowColor = shadowColor
                },
            )
            // On a page the title bar's background extends up under the status bar; on the map it is the card's top.
            Box(
                Modifier.drawBehind {
                    val m = morph()
                    if (m >= 1f) return@drawBehind
                    val r = CARD_RADIUS.dp.toPx() * m
                    val low = if (hasPanel) 0f else r
                    val box = RoundRect(0f, -statusTop * (1f - m), size.width, size.height, CornerRadius(r), CornerRadius(r), CornerRadius(low), CornerRadius(low))
                    drawPath(Path().apply { addRoundRect(box) }, page, alpha = 1f - m)
                },
            ) {
                if (cardGlass != null) {
                    Box(
                        Modifier
                            .matchParentSize()
                            .graphicsLayer {
                                alpha = morph()
                                compositingStrategy = CompositingStrategy.Offscreen
                            }
                            .glass(cardGlass, titleShape, plain)
                            .drawBehind { cardEdge(titleShape, style.border, top = true, bottom = !hasPanel) },
                    )
                }
                HeadTitles(head, pageTitle, mapTitle, toMap, morph, heights)
            }
            HeadPanel(panel, cardGlass, plain, style.border, panelShape, morph, panelLook)
        },
        modifier = modifier
            .graphicsLayer { alpha = shown() }
            .onGloballyPositioned { head.rootTop = it.positionInRoot().y.roundToInt() },
    ) { measurables, constraints ->
        val m = morph()
        val width = constraints.maxWidth
        val side = CARD_INSET.roundToPx()
        val inset = (side * m).roundToInt()
        val drop = (CARD_DROP.toPx() * m).roundToInt()
        fun part(px: Int) = (if (px in 1 until width) px else width).toFloat()
        val card = part(cardWidth())
        val outer = lerp(part(pageWidth()), card, m).roundToInt()
        val title = measurables[1].measure(Constraints.fixedWidth((outer - 2 * inset).coerceAtLeast(0)))
        // With no panel and none animating, AnimatedVisibility emits nothing, so there is no third child.
        val panelPlaced = measurables.getOrNull(2)?.measure(Constraints.fixedWidth(lerp(part(panelWidth()), card, m).roundToInt()))
        val panelHeight = panelPlaced?.height ?: 0
        val body = title.height + panelHeight
        val shadow = measurables[0].measure(Constraints.fixed((outer - 2 * side).coerceAtLeast(0), body))
        head.panelHeight = panelHeight
        // 0 until the map's title bar has been laid out.
        head.mapTitleEnd = if (heights[1] > 0) CARD_DROP.roundToPx() + heights[1] else 0
        head.mapEnd = if (heights[1] > 0) head.mapTitleEnd + panelHeight else 0
        head.mapCardRoom = width - card.roundToInt()
        layout(width, drop + body) {
            shadow.place(side, drop)
            title.place(inset, drop)
            panelPlaced?.place(0, drop + title.height)
        }
    }
}

/** Cross-fades the page's and the map's title bars; [heights] keeps each one's last height while it is absent. */
@Composable
private fun HeadTitles(
    head: ModemHead,
    pageTitle: (@Composable () -> Unit)?,
    mapTitle: (@Composable () -> Unit)?,
    toMap: Boolean,
    morph: () -> Float,
    heights: IntArray,
) {
    val hasPage = pageTitle != null
    val hasMap = mapTitle != null
    // Each title's mode is laid over the other's, scaling and moving between them so they read as one title.
    val container = remember { arrayOfNulls<LayoutCoordinates>(1) }
    val pageGrowth = remember { TitleGrowth({ morph() }, toMap = false, container) }
    val mapGrowth = remember { TitleGrowth({ morph() }, toMap = true, container) }
    SideEffect {
        pageGrowth.other = mapGrowth.takeIf { hasMap }
        mapGrowth.other = pageGrowth.takeIf { hasPage }
    }
    Layout(
        content = {
            Box(
                Modifier.zIndex(if (toMap) 0f else 1f).graphicsLayer {
                    alpha = 1f - morph()
                    compositingStrategy = CompositingStrategy.Offscreen
                },
            ) {
                if (pageTitle != null) {
                    CompositionLocalProvider(LocalTitleGrowth provides pageGrowth) { pageTitle() }
                }
            }
            Box(
                Modifier.zIndex(if (toMap) 1f else 0f).graphicsLayer {
                    alpha = morph()
                    compositingStrategy = CompositingStrategy.Offscreen
                },
            ) {
                if (mapTitle != null) {
                    CompositionLocalProvider(LocalTitleGrowth provides mapGrowth) { mapTitle() }
                }
            }
        },
        Modifier.onPlaced { container[0] = it },
    ) { measurables, constraints ->
        val loose = constraints.copy(minHeight = 0)
        val pagePlaced = measurables[0].measure(loose)
        val mapPlaced = measurables[1].measure(loose)
        if (hasPage) heights[0] = pagePlaced.height
        if (hasMap) heights[1] = mapPlaced.height
        val pageHeight = heights[0].takeIf { it > 0 } ?: heights[1]
        val mapHeight = heights[1].takeIf { it > 0 } ?: heights[0]
        head.titleHeight = pageHeight
        val height = lerp(pageHeight.toFloat(), mapHeight.toFloat(), morph()).roundToInt()
        layout(constraints.maxWidth, height) {
            pagePlaced.place(0, (height - pagePlaced.height) / 2)
            mapPlaced.place(0, (height - mapPlaced.height) / 2)
        }
    }
}

/** The serving panel: its own card on a page, the lower part of the glass card on the map. Unfolds from the top. */
@Composable
private fun HeadPanel(
    panel: (@Composable () -> Unit)?,
    glass: GlassState?,
    style: com.efira.app.ui.glass.GlassStyle,
    edge: Color,
    shape: HeadShape,
    morph: () -> Float,
    look: Modifier,
) {
    val colors = appColors
    // Last non-null panel, shown while it animates out.
    val last = remember { arrayOfNulls<@Composable () -> Unit>(1) }
    if (panel != null) last[0] = panel
    val fill = colors.muted.copy(alpha = if (colors.isDark) PANEL_FILL_DARK else PANEL_FILL_LIGHT)
    val border = colors.border.copy(alpha = colors.border.alpha * (if (colors.isDark) 0.6f else 0.5f))
    val line = partLineColor()
    AnimatedVisibility(
        panel != null,
        Modifier.fillMaxWidth(),
        enter = fadeIn(tween(HEAD_MORPH_MS)) + expandVertically(tween(HEAD_MORPH_MS, easing = HEAD_EASE), expandFrom = Alignment.Top),
        exit = fadeOut(tween(PANEL_OUT_MS)) + shrinkVertically(tween(HEAD_MORPH_MS, easing = HEAD_EASE), shrinkTowards = Alignment.Top),
    ) {
        val content = panel ?: last[0]
        Box(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = CARD_INSET)
                .then(look)
                .drawBehind {
                    val m = morph()
                    if (m >= 1f) return@drawBehind
                    val outline = shape.createOutline(size, layoutDirection, this)
                    val path = Path().apply { addOutline(outline) }
                    drawPath(path, fill, alpha = 1f - m)
                    insetEdge(outline, border, 1f - m)
                },
        ) {
            if (glass != null) {
                Box(
                    Modifier
                        .matchParentSize()
                        .graphicsLayer {
                            alpha = morph()
                            compositingStrategy = CompositingStrategy.Offscreen
                        }
                        .glass(glass, shape, style)
                        .drawBehind {
                            cardEdge(shape, edge, top = false, bottom = true)
                            drawRect(line, size = Size(size.width, 1.dp.toPx()))
                        },
                )
            }
            Box(Modifier.graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }) { content?.invoke() }
        }
    }
}

/** Rounded rectangle with animated top and bottom corner radii in dp. */
private class HeadShape(private val top: () -> Float, private val bottom: () -> Float) : Shape {
    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline {
        val high = with(density) { top().dp.toPx() }
        val low = with(density) { bottom().dp.toPx() }
        return Outline.Rounded(
            RoundRect(0f, 0f, size.width, size.height, CornerRadius(high), CornerRadius(high), CornerRadius(low), CornerRadius(low)),
        )
    }
}

/** A hairline inside [outline], like a CSS border. */
private fun DrawScope.insetEdge(outline: Outline, color: Color, alpha: Float) {
    if (alpha <= 0f || outline !is Outline.Rounded) return
    val half = 1.dp.toPx() / 2
    val box = outline.roundRect
    fun CornerRadius.less() = CornerRadius((x - half).coerceAtLeast(0f), (y - half).coerceAtLeast(0f))
    val inset = RoundRect(
        box.left + half, box.top + half, box.right - half, box.bottom - half,
        box.topLeftCornerRadius.less(), box.topRightCornerRadius.less(), box.bottomRightCornerRadius.less(), box.bottomLeftCornerRadius.less(),
    )
    drawPath(Path().apply { addRoundRect(inset) }, color, alpha = alpha, style = Stroke(half * 2))
}

/** A hairline along a part's sides and its [top] or [bottom], open where the two parts of the map card meet. */
private fun DrawScope.cardEdge(shape: Shape, color: Color, top: Boolean, bottom: Boolean) {
    if (color.alpha <= 0f) return
    val outline = shape.createOutline(size, layoutDirection, this) as? Outline.Rounded ?: return
    val box = outline.roundRect
    val stroke = 1.dp.toPx()
    val half = stroke / 2
    if (top && bottom) {
        insetEdge(outline, color, 1f)
        return
    }
    val left = half
    val right = size.width - half
    val path = Path()
    if (top) {
        val r = (box.topLeftCornerRadius.x - half).coerceAtLeast(0f)
        path.moveTo(left, size.height)
        path.lineTo(left, half + r)
        if (r > 0f) path.arcTo(Rect(left, half, left + 2 * r, half + 2 * r), 180f, 90f, false)
        path.lineTo(right - r, half)
        if (r > 0f) path.arcTo(Rect(right - 2 * r, half, right, half + 2 * r), 270f, 90f, false)
        path.lineTo(right, size.height)
    } else {
        val r = (box.bottomLeftCornerRadius.x - half).coerceAtLeast(0f)
        val low = size.height - half
        path.moveTo(left, 0f)
        path.lineTo(left, low - r)
        if (r > 0f) path.arcTo(Rect(left, low - 2 * r, left + 2 * r, low), 180f, -90f, false)
        path.lineTo(right - r, low)
        if (r > 0f) path.arcTo(Rect(right - 2 * r, low - 2 * r, right, low), 90f, -90f, false)
        path.lineTo(right, 0f)
    }
    drawPath(path, color, style = Stroke(stroke))
}

/**
 * Moves a title between the two title bars during the morph: the page's mode (24 sp) shrinks to the map's (16 sp) and
 * its position, the map's grows from the page's; [toMap] says which side this is. Positions come from [titleGrowth] and
 * [titleMode]; without an [other] it only scales from its mode's left edge. Computed at draw time.
 */
@Stable
internal class TitleGrowth(private val morph: () -> Float, private val toMap: Boolean, private val container: Array<LayoutCoordinates?>) {
    var other: TitleGrowth? = null
    internal var outer: LayoutCoordinates? = null
    internal var inner: LayoutCoordinates? = null
    internal var mode: LayoutCoordinates? = null

    /** The mode's left edge at mid-height: in the untransformed block, and in the titles' container. */
    private fun anchorInBlock(): Offset? {
        val block = inner?.takeIf { it.isAttached } ?: return null
        val line = mode?.takeIf { it.isAttached } ?: return null
        return block.localPositionOf(line, Offset(0f, line.size.height / 2f))
    }

    private fun anchor(): Offset? {
        val room = container[0]?.takeIf { it.isAttached } ?: return null
        val block = outer?.takeIf { it.isAttached } ?: return null
        val own = anchorInBlock() ?: return null
        return room.localPositionOf(block, Offset.Zero) + own
    }

    /** Alpha for [titleSide], relative to the bar's own fade (1 − m or m). */
    internal fun sideFade(): Float {
        val m = morph()
        val bar = if (toMap) m else 1f - m
        if (bar <= 0f) return 0f
        val wanted = if (toMap) (m - SIDE_SWAP) / (1f - SIDE_SWAP) else 1f - m / SIDE_SWAP
        return (wanted.coerceIn(0f, 1f) / bar).coerceIn(0f, 1f)
    }

    internal fun GraphicsLayerScope.apply() {
        val m = morph()
        val ratio = MAP_TITLE_SIZE / PAGE_TITLE_SIZE
        val scale = if (toMap) lerp(1f / ratio, 1f, m) else lerp(1f, ratio, m)
        scaleX = scale
        scaleY = scale
        val own = anchorInBlock()
        val size = inner?.takeIf { it.isAttached }?.size
        transformOrigin = if (own != null && size != null && size.width > 0 && size.height > 0) {
            TransformOrigin(own.x / size.width, own.y / size.height)
        } else {
            TransformOrigin(0f, 0.5f)
        }
        val here = anchor()
        val there = other?.anchor()
        if (here == null || there == null) {
            translationX = 0f
            translationY = 0f
            return
        }
        val at = if (toMap) androidx.compose.ui.geometry.lerp(there, here, m) else androidx.compose.ui.geometry.lerp(here, there, m)
        translationX = at.x - here.x
        translationY = at.y - here.y
    }
}

/** For a title bar's subtitle and buttons: not overlaid, so one bar's fade out by [SIDE_SWAP] before the other's in. */
@Composable
internal fun Modifier.titleSide(): Modifier {
    val growth = LocalTitleGrowth.current ?: return this
    return graphicsLayer { alpha = growth.sideFade() }
}

/** Morph point where the title bars' side elements hand over. */
private const val SIDE_SWAP = 0.5f

/** Null outside the head. */
internal val LocalTitleGrowth = staticCompositionLocalOf<TitleGrowth?> { null }

/** Marks a title block (mode and subtitle) to scale and move with [LocalTitleGrowth]. */
@Composable
internal fun Modifier.titleGrowth(): Modifier {
    val growth = LocalTitleGrowth.current ?: return this
    return onPlaced { growth.outer = it }
        .graphicsLayer { with(growth) { apply() } }
        .onPlaced { growth.inner = it }
}

/** Marks the mode line inside a title block; it is the anchor matched to the other bar's. */
@Composable
internal fun Modifier.titleMode(): Modifier {
    val growth = LocalTitleGrowth.current ?: return this
    return onPlaced { growth.mode = it }
}

/** Mode font sizes, sp: the page's [AppType.xxl], the map's TITLE_MODE. */
private const val PAGE_TITLE_SIZE = 24f
private const val MAP_TITLE_SIZE = 16f

/** The map card's side margin, top offset, corner radius (dp) and shadow. */
private val CARD_INSET = 12.dp
private val CARD_DROP = 6.dp
private const val CARD_RADIUS = 16f
private val CARD_SHAPE = RoundedCornerShape(CARD_RADIUS.dp)
private val CARD_SHADOW = 8.dp

/** Corner radius (dp) of the panel's own card on a page. */
private const val PANEL_RADIUS = 14f

/** A leaving panel fades out faster than it folds. */
private const val PANEL_OUT_MS = 150

/**
 * Lets the page extend [UNDER_PANEL] up under the panel and clips it to the panel's rounded bottom corners, so
 * scrolling rows are not cut by a straight line beside the corners. No effect while [ModemHead.panelHeight] is 0.
 *
 * The clip is the layer's, not a drawn one: hit testing follows it, so the part under the panel takes no touches and
 * they reach the panel, which lies below the sections.
 */
internal fun Modifier.underPanel(head: ModemHead): Modifier = this
    .layout { measurable, constraints ->
        val reach = UNDER_PANEL.roundToPx()
        val tall = if (constraints.hasBoundedHeight) constraints.maxHeight + reach else Constraints.Infinity
        val placeable = measurable.measure(constraints.copy(minHeight = constraints.minHeight + reach, maxHeight = tall))
        layout(placeable.width, (placeable.height - reach).coerceAtLeast(0)) { placeable.place(0, -reach) }
    }
    .graphicsLayer {
        shape = if (head.panelHeight <= 0) BELOW_PANEL else BESIDE_PANEL
        clip = true
    }

/** The page below the panel's bottom edge, and with [pockets] also beside its rounded bottom corners. */
private class UnderPanelShape(private val pockets: Boolean) : Shape {
    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline = with(density) {
        val reach = UNDER_PANEL.toPx()
        val below = Rect(0f, reach, size.width, size.height)
        if (!pockets) return Outline.Rectangle(below)
        val inset = CARD_INSET.toPx()
        val corner = CornerRadius(PANEL_RADIUS.dp.toPx())
        val strip = Path().apply { addRect(Rect(inset, 0f, size.width - inset, reach)) }
        val panel = Path().apply {
            addRoundRect(RoundRect(inset, -reach, size.width - inset, reach, CornerRadius.Zero, CornerRadius.Zero, corner, corner))
        }
        // The strip minus the panel: the two pockets beside its bottom corners.
        val beside = Path().apply { op(strip, panel, PathOperation.Difference) }
        Outline.Generic(Path().apply { op(Path().apply { addRect(below) }, beside, PathOperation.Union) })
    }
}

private val BELOW_PANEL = UnderPanelShape(pockets = false)
private val BESIDE_PANEL = UnderPanelShape(pockets = true)

/** How far [underPanel] reaches up under the panel: its bottom corner radius. */
internal val UNDER_PANEL = PANEL_RADIUS.dp

/** Reserves the head's room over a page: [height] px, read during layout (the head is laid out first). */
internal fun Modifier.headRoom(height: () -> Int): Modifier = layout { measurable, constraints ->
    val placeable = measurable.measure(Constraints.fixed(constraints.maxWidth, height().coerceAtLeast(0)))
    layout(placeable.width, placeable.height) { placeable.place(0, 0) }
}

/**
 * Moves the content [height] px down, read during layout. Unlike a [headRoom] spacer inside it, what follows this
 * modifier (a tap area) does not cover the room.
 */
internal fun Modifier.roomAbove(height: () -> Int): Modifier = layout { measurable, constraints ->
    val room = height().coerceIn(0, if (constraints.hasBoundedHeight) constraints.maxHeight else Int.MAX_VALUE)
    val placeable = measurable.measure(constraints.offset(vertical = -room))
    layout(placeable.width, placeable.height + room) { placeable.place(0, room) }
}
