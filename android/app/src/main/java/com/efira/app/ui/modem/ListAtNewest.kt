package com.efira.app.ui.modem

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.PageInfo
import androidx.compose.foundation.pager.PagerLayoutInfo
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.efira.app.R
import com.efira.app.ui.components.AppIcon
import com.efira.app.ui.components.hiddenInLongScreenshot
import com.efira.app.ui.components.pressTint
import com.efira.app.ui.theme.appColors
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlinx.coroutines.launch

/**
 * A list page's scroll state. The list follows new rows only while it shows the newest; [away] is true once it has left
 * them, and [toNewest] brings it back, so it follows again.
 */
@Stable
internal class ListAt(val list: LazyListState, val newestLast: Boolean, val away: State<Boolean>, val toNewest: suspend () -> Unit)

/** Newest-at-bottom list state: opens at [lastIndex] and follows new rows while the last one is in view. */
@Composable
internal fun rememberListAtNewest(lastIndex: Int): ListAt {
    val list = remember { LazyListState(lastIndex.coerceAtLeast(0)) }
    // The previous last row: if it is still in view, follow to the new last row, laid out yet or not. A shorter list (a
    // log rewound) also jumps to its end.
    val shownLast = remember { mutableIntStateOf(-1) }
    LaunchedEffect(lastIndex) {
        val shown = shownLast.intValue
        if (lastIndex >= 0 && (shown < 0 || lastIndex < shown || inSight(list, shown))) list.scrollToItem(lastIndex)
        shownLast.intValue = lastIndex
    }
    val last = rememberUpdatedState(lastIndex)
    return remember {
        // By the previous last row, as the following above: a row just added below it is not "away" for the frame
        // before the list moves to it.
        val away = derivedStateOf { shownLast.intValue >= 0 && !inSight(list, shownLast.intValue) }
        ListAt(list, true, away) {
            val target = last.value.coerceAtLeast(0)
            list.animateScrollToItem(target)
            // Rows that came during the animation.
            if (last.value > target) list.scrollToItem(last.value)
        }
    }
}

/**
 * Newest-first list state: follows new rows while its first item is in view. That item must be a thin spacer of its
 * own: the list keeps its first visible item by key, so a row inserted above the first row would stay out of view.
 */
@Composable
internal fun rememberListAtTop(): ListAt {
    val list = rememberLazyListState()
    return remember { ListAt(list, false, derivedStateOf { list.firstVisibleItemIndex > 0 }) { list.animateScrollToItem(0) } }
}

/** Whether row [index] is in view: at least its upper half above the end padding (under the bars). */
private fun inSight(list: LazyListState, index: Int): Boolean {
    val info = list.layoutInfo
    val row = info.visibleItemsInfo.firstOrNull { it.index == index } ?: return false
    return row.offset + row.size <= info.viewportEndOffset - info.afterContentPadding + row.size / 2
}

/** Hands the page's [at] to [arrow] while the page is composed, and takes it back after. */
@Composable
internal fun ShareList(at: ListAt, arrow: (ListAt, Boolean) -> Unit) {
    DisposableEffect(at, arrow) {
        arrow(at, true)
        onDispose { arrow(at, false) }
    }
}

/** A list page's key in [NewestArrow]'s lists: its page, and whether it is in the column at the left (WideColumns). */
internal fun arrowKey(page: ModemPage, beside: Boolean): Int = if (beside) -1 - page.ordinal else page.ordinal

/**
 * Back to the newest rows once the list in view has left them, pointing where they are. It stands over the pages
 * beside their dots, for the page in view. [lists]: the list pages' scroll states by [arrowKey] (ShareList). With [span]
 * pages on screen (WideColumns) it serves the rightmost list among them, else the one in the column at their left
 * ([beside]), and stands at that page's end, [fromEnd] px in from the pager's end for a page that many columns left
 * of the last (the column at the left is [span] columns left); [rise] px higher there, for the dots.
 */
@Composable
internal fun NewestArrow(
    lists: Map<Int, ListAt>, pager: PagerState, modifier: Modifier, span: Int = 1, beside: PagerState? = null,
    rise: Density.(fromEnd: Int) -> Int = { 0 }, fromEnd: Density.(columns: Int) -> Int = { 0 },
) {
    val colors = appColors
    val scope = rememberCoroutineScope()
    val served by remember(lists, pager, span, beside) { derivedStateOf { servedList(lists, pager, span, beside) } }
    val at = served?.first
    // The last list in view, for the arrow's way out once its page has gone.
    val kept = remember { arrayOfNulls<ListAt>(1) }
    if (at != null) kept[0] = at
    val shown = kept[0]
    // Columns from the end: it moves to another page's end rather than leaping there; out of sight it is put there.
    val place = remember { Animatable(0f) }
    val visible = at?.away?.value == true
    served?.second?.let { column ->
        LaunchedEffect(column) {
            if (visible) place.animateTo(column.toFloat(), tween(ARROW_MS, easing = ArrowEase)) else place.snapTo(column.toFloat())
        }
    }
    AnimatedVisibility(
        visible,
        // Hidden at draw time rather than AnimatedVisibility exit so it vanishes before the first captured frame.
        modifier.hiddenInLongScreenshot().offset {
            val column = place.value
            val low = floor(column).toInt()
            val part = column - low
            val near = fromEnd(low)
            val far = if (part > 0f) fromEnd(low + 1) else near
            val lift = rise(near)
            IntOffset(-near - ((far - near) * part).roundToInt(), -lift - ((rise(far) - lift) * part).roundToInt())
        },
        enter = fadeIn(tween(ARROW_MS, easing = ArrowEase)) + slideInHorizontally(tween(ARROW_MS, easing = ArrowEase)) { it / 2 },
        exit = fadeOut(tween(150, easing = ArrowEase)) + slideOutHorizontally(tween(150, easing = ArrowEase)) { it / 2 },
    ) {
        val up = shown?.newestLast == false
        // In the page's own colour (forModem), not glass: under it are the rows' mostly empty ends, nothing for a blur.
        val style = colors.glassControl
        val shadow = if (colors.isDark) Color.Black else Color(0x33101828)
        Box(
            Modifier
                .then(com.efira.app.ui.shot.shotHidden())
                .shadow(2.dp, CircleShape, clip = false, ambientColor = shadow, spotColor = shadow)
                .background(colors.background, CircleShape)
                .border(style.borderWidth, style.border, CircleShape)
                .size(ARROW)
                .clip(CircleShape)
                .clickable(remember { MutableInteractionSource() }, pressTint(), role = Role.Button) { shown?.let { scope.launch { it.toNewest() } } },
            contentAlignment = Alignment.Center,
        ) {
            AppIcon(R.drawable.ic_arrow_up, if (up) Modifier else Modifier.rotate(180f), tint = colors.mutedForeground, size = 20.dp, description = stringResource(R.string.modem_list_to_newest))
        }
    }
}

private val ARROW = 40.dp

/**
 * The list [NewestArrow] serves and its columns from the pager's end: the rightmost mostly in view. Read off the pages
 * as laid out, by key: a page's index moves when the set changes, before the composition here knows.
 */
private fun servedList(lists: Map<Int, ListAt>, pager: PagerState, span: Int, beside: PagerState?): Pair<ListAt, Int>? {
    val info = pager.layoutInfo
    val step = info.pageSize + info.pageSpacing
    if (step > 0) for (page in info.visiblePagesInfo.sortedByDescending { it.offset }) {
        val list = (page.key as? ModemPage)?.takeIf { mostlyInView(page, info) }?.let { lists[arrowKey(it, false)] } ?: continue
        return list to ((info.viewportEndOffset - page.offset - info.pageSize) / step.toFloat()).roundToInt().coerceIn(0, span - 1)
    }
    val other = beside?.layoutInfo ?: return null
    val page = other.visiblePagesInfo.firstOrNull { mostlyInView(it, other) }?.key as? ModemPage ?: return null
    return lists[arrowKey(page, true)]?.let { it to span }
}

private fun mostlyInView(page: PageInfo, info: PagerLayoutInfo): Boolean =
    minOf(page.offset + info.pageSize, info.viewportEndOffset) - maxOf(page.offset, info.viewportStartOffset) > info.pageSize / 2

/** Px the arrow, [fromEnd] px in from the end of a row [width] px wide, rises to stand clear of the dots in its middle. */
internal fun Density.clearOfDots(fromEnd: Int, width: Int, dots: Int): Int {
    val end = width - ARROW_END.roundToPx() - fromEnd
    val half = dotsWidthPx(dots) / 2
    val over = end > width / 2 - half && end - ARROW.roundToPx() < width / 2 + half
    return if (over) (DOTS_HEIGHT + ARROW_CLEAR - ARROW_RISE).roundToPx() else 0
}

/** The arrow's place: in from the screen's end (the rows' end, 12 dp, and 8 dp more), and its bottom over the dots'. */
internal val ARROW_END = 20.dp
internal val ARROW_RISE = 12.dp

/** Room between the arrow and the dots under it, the capsule grown while scrubbing included. */
private val ARROW_CLEAR = 8.dp
private const val ARROW_MS = 200
private val ArrowEase = CubicBezierEasing(0f, 0f, 0.2f, 1f)
