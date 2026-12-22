package com.efira.app.ui.modem

import androidx.compose.animation.core.animate
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.SuspendingPointerInputModifierNode
import androidx.compose.ui.input.pointer.changedToUpIgnoreConsumed
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.layout.layout
import androidx.compose.ui.node.DelegatingNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.PointerInputModifierNode
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.efira.app.R
import com.efira.app.modem.SourceKind
import com.efira.app.ui.components.hiddenInLongScreenshot
import com.efira.app.ui.glass.LocalGlass
import com.efira.app.ui.glass.glass
import com.efira.app.ui.theme.appColors
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * The dots of [pages] and the page set they belong to (the one a long press reorders). [pager] has [paged] of them,
 * [span] on screen at once (WideColumns); in columns the column at the left turns the rest on its own pager, [beside].
 * The dots of the pages on screen are lit.
 */
internal data class PageDots(
    val pages: List<ModemPage>, val pager: PagerState, val paged: List<ModemPage>, val set: PageSet, val source: SourceKind?, val l1: Boolean,
    val span: Int = 1, val beside: PagerState? = null,
    /** Pages of the set the SIM's source can never fill. */
    val without: Set<ModemPage> = emptySet(),
) {
    /** The pager's pages; scrubbing the dots turns it alone. */
    val count get() = paged.size
}

/** Extra touch area round the small dots. */
internal val DOTS_TOUCH = 8.dp

private val DOT = 6.dp

private val DOT_STEP = 12.dp

/** The capsule of [count] dots, without its touch area: its width in px, and its height. */
internal fun Density.dotsWidthPx(count: Int): Int = (DOT_STEP * count - (DOT_STEP - DOT) + CAPSULE_X * 2).roundToPx()
internal val DOTS_HEIGHT get() = DOT + CAPSULE_Y * 2

/** Capsule padding round the dots, and how much it grows on each side while scrubbing. */
private val CAPSULE_X = 9.dp
private val CAPSULE_Y = 6.dp
private val GROWN_X = 3.dp
private val GROWN_Y = 2.5.dp
private const val GROW_MS = 160

/** Finger travel from the first page to the last, and the per-page step's bounds. */
private val SCRUB_WAY = 190.dp
private val SCRUB_LEAST = 13.dp
private val SCRUB_MOST = 20.dp

/** Hysteresis past the halfway point, so a finger held on the border doesn't flicker between pages. */
private const val SCRUB_HOLD = 0.06f

/** Fractional pager position while swiping. */
private val PagerState.at: Float get() = currentPage + currentPageOffsetFraction

/** Position of the highlight: under the scrubbing finger, then landing on the page, else the pager's. */
@Stable
internal class DotScrub {
    var held by mutableStateOf(false)
        private set

    /** Under the finger or landing: the highlight is the scrub's, not the pages on screen. */
    val moving get() = !own.isNaN()

    /** While scrubbing or landing; NaN when the pager decides. */
    private var own by mutableFloatStateOf(Float.NaN)

    private var page = 0

    fun at(pager: Float): Float = if (own.isNaN()) pager else own

    /** Starts scrubbing from [page], with the pager at [pager]. */
    fun begin(page: Int, pager: Float) {
        this.page = page
        own = at(pager)
        held = true
    }

    /**
     * Moves by [by] pages of [count]; returns the new page if it changed. Clamped at the ends, so reversing there
     * responds at once.
     */
    fun move(by: Float, count: Int): Int? {
        own = (own + by).coerceIn(0f, (count - 1).coerceAtLeast(0).toFloat())
        if (abs(own - page) <= 0.5f + SCRUB_HOLD) return null
        page = own.roundToInt()
        return page
    }

    fun end() {
        held = false
    }

    /** After release, animates the highlight to the page's dot. */
    suspend fun land() {
        if (own.isNaN()) return
        animate(own, page.toFloat(), animationSpec = spring(dampingRatio = 1f, stiffness = 900f)) { value, _ -> own = value }
        own = Float.NaN
    }
}

/**
 * The pager's dots. Scrubbing sideways jumps from page to page under the finger; a long press opens page order;
 * vertical drags still scroll the page underneath.
 */
@Composable
internal fun PageDotsRow(dots: PageDots, modifier: Modifier, onLongPress: () -> Unit) {
    val colors = appColors
    val label = stringResource(R.string.page_order_title)
    val haptics = LocalHapticFeedback.current
    val shown by rememberUpdatedState(dots)
    val longPress by rememberUpdatedState(onLongPress)
    val scrub = remember { DotScrub() }
    LaunchedEffect(scrub.held) { if (!scrub.held) scrub.land() }
    val grown by animateFloatAsState(if (scrub.held) 1f else 0f, tween(GROW_MS), label = "dots")
    val touch = remember(haptics) {
        DotsTouchElement {
            dotsTouch(
                onLongPress = { longPress() },
                onBegin = { scrub.begin(shown.pager.currentPage, shown.pager.at) },
                onMove = { by ->
                    // The pager stops with its last page at the right edge, so with several on screen it has fewer places.
                    val places = (shown.count - shown.span + 1).coerceAtLeast(1)
                    val step = (SCRUB_WAY / (places - 1).coerceAtLeast(1)).coerceIn(SCRUB_LEAST, SCRUB_MOST).toPx()
                    scrub.move(by / step, places)?.let { page ->
                        haptics.performHapticFeedback(HapticFeedbackType.SegmentFrequentTick)
                        shown.pager.requestScrollToPage(page)
                    }
                },
                onEnd = { scrub.end() },
            )
        }
    }
    val on = colors.primary
    val off = colors.foreground.copy(alpha = 0.2f)
    val contents = remember(dots.pages, dots.set) { dots.pages.map { contentOf(it, dots.set) } }
    Spacer(
        modifier
            .then(touch)
            .semantics { onLongClick(label) { onLongPress(); true } }
            .padding(DOTS_TOUCH)
            .hiddenInLongScreenshot()
            .then(com.efira.app.ui.shot.shotHidden())
            // The capsule grows round its centre into the touch padding, so neighbours don't move.
            .layout { measurable, _ ->
                val width = dotsWidthPx(dots.pages.size)
                val height = DOTS_HEIGHT.roundToPx()
                val x = (GROWN_X * grown).roundToPx()
                val y = (GROWN_Y * grown).roundToPx()
                val placeable = measurable.measure(Constraints.fixed(width + x * 2, height + y * 2))
                layout(width, height) { placeable.place(-x, -y) }
            }
            .glass(LocalGlass.current, CircleShape, colors.glassControl)
            .drawBehind {
                val lit = FloatArray(dots.pages.size)
                if (scrub.moving || !lightShown(lit, dots.pager, contents)) {
                    // Under the finger: the span from it covers the pager's pages.
                    val at = scrub.at(dots.pager.at)
                    for (index in dots.paged.indices) light(lit, dots.pages.indexOf(dots.paged[index]), minOf(index + 1f, at + dots.span) - maxOf(index.toFloat(), at))
                }
                dots.beside?.let { lightShown(lit, it, contents) }
                val step = DOT_STEP.toPx()
                val left = size.width / 2 - step * (lit.size - 1) / 2
                for (index in lit.indices) drawCircle(lerp(off, on, lit[index]), DOT.toPx() / 2, Offset(left + step * index, size.height / 2))
            },
    )
}

/**
 * Lights in [lit] the dots of the pages with [contents] by how much of each is in [pager]'s view; false before its first
 * layout. Read off the pages as laid out, by key ([contentOf]): a page's index moves when the set changes, before these
 * dots know.
 */
private fun lightShown(lit: FloatArray, pager: PagerState, contents: List<ModemPage>): Boolean {
    val info = pager.layoutInfo
    if (info.pageSize <= 0 || info.visiblePagesInfo.isEmpty()) return false
    for (page in info.visiblePagesInfo) {
        val seen = minOf(page.offset + info.pageSize, info.viewportEndOffset) - maxOf(page.offset, info.viewportStartOffset)
        light(lit, contents.indexOf(page.key as? ModemPage ?: continue), seen / info.pageSize.toFloat())
    }
    return true
}

private fun light(lit: FloatArray, dot: Int, by: Float) {
    if (dot >= 0) lit[dot] = maxOf(lit[dot], by.coerceIn(0f, 1f))
}

/**
 * Dots gesture, in the Initial pass so it sees events before the pager: held still calls [onLongPress]; sideways it
 * consumes the drag ([onBegin], px to [onMove], [onEnd]) so the pager doesn't swipe; vertical is left to the page.
 */
private suspend fun PointerInputScope.dotsTouch(onLongPress: () -> Unit, onBegin: () -> Unit, onMove: (Float) -> Unit, onEnd: () -> Unit) = awaitEachGesture {
    val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
    // A tap on the dots does nothing.
    down.consume()
    // Below the pager's own slop, or it would swipe first.
    val slop = viewConfiguration.touchSlop * 0.75f
    val sideways = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
        var result: Boolean? = null
        while (result == null) {
            val change = awaitPointerEvent(PointerEventPass.Initial).changes.firstOrNull { it.id == down.id }
            if (change == null || change.isConsumed || change.changedToUpIgnoreConsumed()) {
                result = false
                continue
            }
            val gone = change.position - down.position
            if (gone.getDistance() > slop) {
                result = abs(gone.x) > abs(gone.y)
                if (result) change.consume()
            }
        }
        result
    }
    if (sideways == false) return@awaitEachGesture
    if (sideways == null) onLongPress() else onBegin()
    try {
        while (true) {
            val event = awaitPointerEvent(PointerEventPass.Initial)
            val change = event.changes.firstOrNull { it.id == down.id } ?: break
            val by = change.positionChange().x
            event.changes.forEach { it.consume() }
            if (change.changedToUpIgnoreConsumed()) break
            if (sideways != null && by != 0f) onMove(by)
        }
    } finally {
        if (sideways != null) onEnd()
    }
}

/** Runs [dotsTouch] while sharing input with siblings; a plain pointerInput would block those underneath. */
private data class DotsTouchElement(val block: suspend PointerInputScope.() -> Unit) : ModifierNodeElement<DotsTouchNode>() {
    override fun create() = DotsTouchNode(block)

    override fun update(node: DotsTouchNode) = node.put(block)
}

private class DotsTouchNode(private var block: suspend PointerInputScope.() -> Unit) : DelegatingNode(), PointerInputModifierNode {
    private val input = delegate(SuspendingPointerInputModifierNode { block() })

    fun put(next: suspend PointerInputScope.() -> Unit) {
        if (next === block) return
        block = next
        input.resetPointerInputHandler()
    }

    override fun onPointerEvent(pointerEvent: PointerEvent, pass: PointerEventPass, bounds: IntSize) = input.onPointerEvent(pointerEvent, pass, bounds)

    override fun onCancelPointerInput() = input.onCancelPointerInput()

    override fun sharePointerInputWithSiblings() = true
}
