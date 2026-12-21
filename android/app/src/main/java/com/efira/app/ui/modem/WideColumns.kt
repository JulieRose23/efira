package com.efira.app.ui.modem

import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.pager.PageSize
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import kotlin.math.abs
import kotlin.math.roundToInt

/** Window width (dp) from which the map may stand beside the modem pages: Material's expanded width class. */
internal const val WIDE_FROM_DP = 840

/**
 * Least width of either half, in dp at page scale 1, in a window narrower than [WIDE_FROM_DP]: an unfolded foldable is
 * 670 to 830 dp wide, its fold in the middle. Larger pages get one column.
 */
private const val HALF_LEAST_DP = 340f

/** The modem column (serving panel and cell table) takes this share of the window, within the bounds below. */
private const val MODEM_SHARE = 0.36f

/** The modem column's bounds and a paged column's least width, in dp at page scale 1: about a phone's width. */
private const val MODEM_LEAST_DP = 380f
private const val MODEM_MOST_DP = 500f
private const val PAGE_LEAST_DP = 380f

/** Paged columns at most; wider windows widen them. */
private const val MOST_COLUMNS = 4

/** The map's column, as Efira Viewer's: a third of the window, within these bounds (dp; the map has no page scale). */
private const val MAP_SHARE = 0.34f
private const val MAP_LEAST_DP = 340f
private const val MAP_MOST_DP = 640f

/** A window that changes its width by more than this share at once has been rotated, unfolded or split, not dragged. */
private const val LEAP_SHARE = 0.25f

/** Switching between arrangements: the pages fade out, change, and fade in, in this time all. */
internal const val COLUMNS_SWITCH_MS = 220

/** How the modem page stands in a window; the narrow one is the phone's. */
internal data class Arrangement(
    /** In columns: at least [WIDE_FROM_DP] wide, or [halves]. */
    val wide: Boolean = false,
    /** The map in a column at the right. */
    val map: Boolean = false,
    /**
     * A column of its own at the left, under a serving panel of its width unless [halves], turning its pages apart
     * from the pager beside it.
     */
    val pinned: Boolean = false,
    /** Pages side by side in the pager. */
    val columns: Int = 1,
    /**
     * The left column and one page, each half of the window, so that a fold in the middle runs between them. Also where
     * the map would leave one page beside it (a phone on its side): the map has its own section there.
     */
    val halves: Boolean = false,
) {
    /** The arrangement apart from [columns], which change without the fade. */
    val form get() = copy(columns = 1)
}

/** Width in dp of the map's column in a window [width] dp wide. */
internal fun mapColumnDp(width: Float): Float = (width * MAP_SHARE).coerceIn(MAP_LEAST_DP, MAP_MOST_DP)

/**
 * Width in dp of the modem column in a window [width] dp wide whose pages have [content] dp, drawn at [scale]: room is
 * left for a page beside it.
 */
internal fun modemColumnDp(width: Float, content: Float, scale: Float): Float =
    (width * MODEM_SHARE).coerceIn(MODEM_LEAST_DP * scale, MODEM_MOST_DP * scale).coerceAtMost(content - PAGE_LEAST_DP * scale)

/**
 * The arrangement of a window [window] dp wide, [covered] of it under the system at its sides, pages at [scale];
 * [mapOffered]: the host can show the map beside them.
 */
internal fun arrangement(window: Float, scale: Float, mapOffered: Boolean, covered: Float = 0f): Arrangement {
    val width = window - covered
    val halves = Arrangement(wide = true, pinned = true, halves = true).takeIf { width / 2 >= HALF_LEAST_DP * scale }
    if (window < WIDE_FROM_DP) return halves ?: Arrangement()
    val content = if (mapOffered) width - mapColumnDp(width) else width
    val page = PAGE_LEAST_DP * scale
    val pinned = content >= MODEM_LEAST_DP * scale + page
    if (!pinned && halves != null) return halves
    val pager = if (pinned) content - modemColumnDp(width, content, scale) else content
    return Arrangement(wide = true, map = mapOffered, pinned = pinned, columns = if (pinned) (pager / page).toInt().coerceIn(1, MOST_COLUMNS) else 1)
}

/** Whether a window going from one size to another (dp) was rotated, unfolded or split rather than dragged. */
internal fun leaps(fromWidth: Int, fromHeight: Int, width: Int, height: Int): Boolean =
    (fromWidth > fromHeight) != (width > height) || abs(width - fromWidth) > fromWidth * LEAP_SHARE

/**
 * The modem page's arrangement on screen ([shown]), as Efira Viewer's in a wide window: the serving panel and a page
 * (first the cell table) in a column at the left, the other pages beside it, [columns] at a time, and the map at the
 * right. Widths are px, read at layout. [scale] is the pages' scale as drawn.
 */
@Stable
internal class WideColumns(start: Arrangement, private val scale: () -> Float) {
    /** Changed while the pages are faded out ([fade]) or with the window ([leap]), apart from its [Arrangement.columns]. */
    var shown by mutableStateOf(start)

    val wide get() = shown.wide
    val map get() = shown.map
    val pinned get() = shown.pinned

    /** Opacity of the pages and the serving panel; dips to 0 while [shown] changes. */
    val fade = Animatable(1f)

    /** The sections' width in px, set at layout before they are measured ([measuredFor]). */
    var width by mutableIntStateOf(0)

    /** Paged columns side by side; 1 in a narrow window. */
    var columns by mutableIntStateOf(start.columns)

    /** [columns] as laid out: it moves there in [COLUMNS_SWITCH_MS], so the pages widen or narrow rather than jump. */
    val columnsShown = mutableFloatStateOf(start.columns.toFloat())

    /** The window [leap] last saw, dp; 0 before the first. */
    private var lastWidth = 0
    private var lastHeight = 0
    private var lastCovered = 0f

    /**
     * Takes [wanted] at once when the window, or what the system covers at its sides, has changed at a stroke: Android animates that change itself, from the
     * first frame in the new size, where the old arrangement would stand stretched or squeezed. Called in composition,
     * before anything reads the arrangement.
     */
    fun leap(width: Int, height: Int, covered: Float, wanted: Arrangement) {
        val leapt = lastWidth > 0 && (covered != lastCovered || leaps(lastWidth, lastHeight, width, height))
        lastCovered = covered
        lastWidth = width
        lastHeight = height
        if (leapt) take(wanted)
    }

    /** Takes [wanted] with its number of columns, not moving there. */
    fun take(wanted: Arrangement) {
        columnsShown.floatValue = wanted.columns.toFloat()
        columns = wanted.columns
        shown = wanted
    }

    /** The map's column; 0 without one. */
    fun mapPx(density: Density): Int = if (!map || width <= 0) 0 else (mapColumnDp(width / density.density) * density.density).roundToInt().coerceAtMost(width)

    /** What the pages and the title bar have: the width left of the map. */
    fun contentPx(density: Density): Int = width - mapPx(density)

    /** The left column's width when [pinned], else the pages'. */
    fun modemPx(density: Density): Int {
        val content = contentPx(density)
        if (!pinned || width <= 0) return content
        if (shown.halves) return content / 2
        val scale = scale()
        return (modemColumnDp(width / density.density, content / density.density, scale) * density.density).roundToInt().coerceIn(0, content)
    }

    /** The serving panel is over the left column alone; else over all the pages, which start below it. */
    val panelBeside get() = pinned && !shown.halves

    /** The serving panel's width on a page. */
    fun panelPx(density: Density): Int = if (panelBeside) modemPx(density) else contentPx(density)

    /** The pager's width. */
    fun pagerPx(density: Density): Int = contentPx(density) - if (pinned) modemPx(density) else 0

    /** The map's card on the full map: in columns as wide as a modem column, at the left. */
    fun cardPx(density: Density): Int {
        if (!wide || width <= 0) return width
        if (shown.halves) return width / 2
        val dp = width / density.density
        return ((dp * MODEM_SHARE).coerceIn(MODEM_LEAST_DP * scale(), MODEM_MOST_DP * scale()) * density.density).roundToInt().coerceAtMost(width)
    }

    /** Pages [columnsShown] to the pager's width; read at layout, so a change re-measures only the pager. */
    val pageSize = object : PageSize {
        override fun Density.calculateMainAxisPageSize(availableSpace: Int, pageSpacing: Int): Int =
            (availableSpace / columnsShown.floatValue.coerceAtLeast(1f)).toInt()
    }
}

/**
 * Gives [columns] the window's width before the content is measured. Known only after the first layout, it would
 * leave the pager 0 px wide there, and a pager of that width moves to its last page.
 */
internal fun Modifier.measuredFor(columns: WideColumns): Modifier = layout { measurable, constraints ->
    if (constraints.hasBoundedWidth) columns.width = constraints.maxWidth
    val placeable = measurable.measure(constraints)
    layout(placeable.width, placeable.height) { placeable.place(0, 0) }
}

/** The left column: [WideColumns.modemPx] wide, read at layout. */
internal fun Modifier.modemColumn(columns: WideColumns): Modifier = widthPx(columns::modemPx)

/** The pages' part of the window, left of the map's column. */
internal fun Modifier.contentWidth(columns: WideColumns): Modifier = widthPx(columns::contentPx)

private fun Modifier.widthPx(px: (Density) -> Int): Modifier = layout { measurable, constraints ->
    val width = px(this).coerceIn(constraints.minWidth, constraints.maxWidth)
    val placeable = measurable.measure(constraints.copy(minWidth = width, maxWidth = width))
    layout(placeable.width, placeable.height) { placeable.place(0, 0) }
}

/**
 * Where the map page stands: the map's column, widening to the whole window as [expand] goes 0 to 1 (read at layout).
 */
internal fun Modifier.mapRegion(columns: WideColumns, expand: () -> Float): Modifier = layout { measurable, constraints ->
    val left = (columns.contentPx(this) * (1f - expand())).roundToInt().coerceIn(0, constraints.maxWidth)
    val width = constraints.maxWidth - left
    val placeable = measurable.measure(constraints.copy(minWidth = width, maxWidth = width))
    layout(constraints.maxWidth, placeable.height) { placeable.place(left, 0) }
}

/** Widest a page of rows and switches gets (Forcing, Info, Settings): further, a row's switch is far from its name. */
internal val READING_MOST = 720.dp

/** [content] in a column at most [READING_MOST] wide, centred in a wider window. */
@Composable
internal fun ReadingColumn(content: @Composable () -> Unit) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        Box(Modifier.widthIn(max = READING_MOST).fillMaxSize()) { content() }
    }
}

/**
 * Narrows the content to [READING_MOST], centred, in a wider window: for content inside a scroll that spans the window,
 * so the whole width still scrolls it.
 */
internal fun Modifier.readingWidth(): Modifier = layout { measurable, constraints ->
    val most = READING_MOST.roundToPx()
    val width = if (constraints.hasBoundedWidth) constraints.maxWidth else most
    val inner = minOf(width, most)
    val placeable = measurable.measure(constraints.copy(minWidth = minOf(constraints.minWidth, inner), maxWidth = inner))
    layout(width, placeable.height) { placeable.place((width - placeable.width) / 2, 0) }
}
