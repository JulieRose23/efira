package com.efira.app.ui.modem

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.rememberScrollableState
import androidx.compose.foundation.gestures.scrollable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.efira.app.R
import com.efira.app.ui.components.AppIcon
import com.efira.app.ui.components.pressable
import com.efira.app.ui.theme.AppType
import com.efira.app.ui.theme.appColors
import kotlin.math.roundToInt

/** Text zoom range: from a whole structure on screen to a few fields per line. */
internal const val MESSAGE_ZOOM_MIN = 0.5f
internal const val MESSAGE_ZOOM_MAX = 3f

/** Matches beyond this aren't highlighted: searching "0" in UE capabilities would find tens of thousands. */
private const val MATCHES_MAX = 5000

/**
 * A line of message text: fields or bytes in monospace, or a section heading (the bytes). [flat]: a line without
 * nesting (SIP: one header per line), which wraps whenever it is wider than the window. [folds]: a heading that folds
 * every line below it.
 */
internal class DocLine(val text: String, val heading: Boolean = false, val flat: Boolean = false, val folds: Boolean = false)

/** A match of the query: the line and the character range within it. */
internal class TextMatch(val line: Int, val start: Int, val end: Int)

/** Case-insensitive matches of [query] in the lines (not headings), up to [MATCHES_MAX]. */
internal fun findMatches(lines: List<DocLine>, query: String): List<TextMatch> {
    if (query.isEmpty()) return emptyList()
    val found = ArrayList<TextMatch>()
    lines.forEachIndexed { index, line ->
        if (line.heading) return@forEachIndexed
        var from = line.text.indexOf(query, ignoreCase = true)
        while (from >= 0) {
            found += TextMatch(index, from, from + query.length)
            if (found.size >= MATCHES_MAX) return found
            from = line.text.indexOf(query, from + query.length, ignoreCase = true)
        }
    }
    return found
}

private val PAD = 10.dp
private val BASE_SIZE = 12.sp
private val BASE_LINE = 16.sp

/**
 * Row height at [zoom] in whole pixels. Every line is one row (a wrapped one several), so a text position is a row plus
 * a fraction.
 */
private fun Density.lineHeight(zoom: Float): Int = (BASE_LINE * zoom).roundToPx().coerceAtLeast(1)

/** Rows a folding heading takes: 48 dp at default zoom, a full touch target. */
private const val FOLD_ROWS = 3
/** Rows a non-folding heading takes: 32 dp at default zoom, for long-press hit area and press tint insets. */
private const val HEADING_ROWS = 2
private const val FOLD_MS = 240

/**
 * The lines below a folding heading. While they move, only the [span] px of them that fit the window are laid out,
 * uncovered from the top; the rest come and go out of view.
 */
@Stable
private class Fold(open: Boolean) {
    val shown = Animatable(if (open) 1f else 0f)
    var span by mutableIntStateOf(0)

    /** How many of the [all] lines are in the list. */
    fun count(all: Int, lineHeight: Int): Int = when {
        shown.value >= 1f -> all
        shown.value <= 0f -> 0
        else -> ((span + lineHeight - 1) / lineHeight).coerceIn(0, all)
    }

    /** Height of line [nth], px. */
    fun height(nth: Int, lineHeight: Int): Int =
        if (shown.value >= 1f) lineHeight else ((span * shown.value).roundToInt() - nth * lineHeight).coerceIn(0, lineHeight)
}

/** The monospace style for fields and bytes at [zoom]. */
private fun monoAt(zoom: Float): TextStyle = AppType.monoSm.copy(fontWeight = FontWeight(400), fontSize = BASE_SIZE * zoom, lineHeight = BASE_LINE * zoom)

/**
 * Values longer than this wrap (over two windows at default zoom: the hex of a NAS message or a warning's segment).
 * Lines long only through indentation (UE capabilities nest 60 spaces deep) keep scrolling sideways.
 */
private const val WRAP_FROM = 100

/**
 * Whether [line] wraps: a [DocLine.flat] one always (a fitting one stays one row; SIP text never scrolls sideways, so
 * its lines stay aligned with the wrapped long headers), others when the value (after " : ", or the whole line without
 * one) is longer than [WRAP_FROM].
 */
private fun wraps(line: DocLine): Boolean {
    if (line.heading) return false
    if (line.flat) return true
    if (line.text.length <= WRAP_FROM) return false
    val split = line.text.indexOf(" : ")
    val value = if (split < 0) line.text.trimStart().length else line.text.length - split - 3
    return value > WRAP_FROM
}

/**
 * Style for wrapped lines: [style] with each row exactly [lineHeight] px and glyphs centred as in a one-row line;
 * greedy breaks, so the key stays on its row and the value continues on the next.
 */
private fun Density.wrapStyle(style: TextStyle, lineHeight: Int): TextStyle = style.copy(
    // Just under the whole pixel: the platform rounds row height up.
    lineHeight = (lineHeight - 0.05f).toSp(),
    lineHeightStyle = LineHeightStyle(LineHeightStyle.Alignment.Center, LineHeightStyle.Trim.None),
    lineBreak = LineBreak.Simple,
)

/**
 * Each line's first row from the top: one row per line, more for wrapped ones and a folding heading ([before] null: one
 * each).
 */
private class Rows(private val before: IntArray?, private val count: Int) {
    fun start(index: Int): Int = before?.get(index.coerceIn(0, count)) ?: index.coerceIn(0, count)
    fun rows(index: Int): Int = start(index + 1) - start(index)
    val total: Int get() = start(count)

    /** The line containing [row]. */
    fun lineAt(row: Int): Int {
        if (count == 0) return 0
        val before = before ?: return row.coerceIn(0, count - 1)
        var low = 0
        var high = count - 1
        while (low < high) {
            val middle = (low + high + 1) ushr 1
            if (before[middle] <= row) low = middle else high = middle - 1
        }
        return low
    }
}

/**
 * Row counts of [lines] per zoom, wrapped lines measured at the window [width]. The last few zooms are cached, so a
 * pinch measures each step once (gesture and drawing ask for the same).
 */
private class RowCounter(private val lines: List<DocLine>, private val width: Int, private val measurer: TextMeasurer, private val density: Density) {
    private val wrapped = lines.indices.filter { wraps(lines[it]) }
    private val headings = lines.indices.filter { lines[it].heading }
    private val known = LinkedHashMap<Float, Rows>()

    fun wraps(index: Int): Boolean = wrapped.isNotEmpty() && wrapped.binarySearch(index) >= 0

    fun at(zoom: Float): Rows {
        if (wrapped.isEmpty() && headings.isEmpty()) return Rows(null, lines.size)
        known[zoom]?.let { return it }
        val wrapStyle = density.wrapStyle(monoAt(zoom), density.lineHeight(zoom))
        val counts = HashMap<Int, Int>()
        for (index in headings) counts[index] = if (lines[index].folds) FOLD_ROWS else HEADING_ROWS
        for (index in wrapped) counts[index] = measure(lines[index].text, wrapStyle).lineCount
        val before = IntArray(lines.size + 1)
        for (index in lines.indices) before[index + 1] = before[index] + (counts[index] ?: 1)
        return Rows(before, lines.size).also {
            if (known.size >= 4) known.remove(known.keys.first())
            known[zoom] = it
        }
    }

    fun measure(text: String, wrapStyle: TextStyle) =
        measurer.measure(text, wrapStyle, softWrap = true, constraints = Constraints(maxWidth = width.coerceAtLeast(1)))
}

/** The line and pixel offset into it at [target] px from the text top, for scrolling the list there. */
private fun Rows.place(target: Float, lineHeight: Int): Pair<Int, Int> {
    val index = lineAt((target / lineHeight).toInt().coerceAtLeast(0))
    return index to (target - start(index) * lineHeight).roundToInt().coerceAtLeast(0)
}

/**
 * A message's text, laid out lazily line by line (UE capabilities run to thousands), scrollable both ways with
 * draggable scrollbars, pinch-zoomed about the centroid, with matches highlighted ([current] brighter, scrolled into
 * view when it or [reveal] changes) and multi-line selection on long press.
 *
 * Lines with long values ([wraps]) wrap at the window width, the value continuing from the left edge, and stay put on
 * sideways scroll; copied, they come out without the breaks. SIP lines ([DocLine.flat]) all wrap where they don't fit,
 * so SIP text never scrolls sideways (its bytes may).
 *
 * The lines under a folding heading ([DocLine.folds]) are in the list only while [open]; a tap on it asks [onOpen].
 * Holding a heading ([DocLine.heading]) invokes [onHoldHeading]. [matches] must then be of the shown lines.
 */
@Composable
internal fun MessageText(
    lines: List<DocLine>,
    zoom: Float,
    onZoom: (Float) -> Unit,
    matches: List<TextMatch>,
    current: Int,
    reveal: Int,
    open: Boolean,
    onOpen: (Boolean) -> Unit,
    onHoldHeading: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val colors = appColors
    val density = LocalDensity.current
    val keep by rememberUpdatedState(onZoom)
    val measurer = rememberTextMeasurer()
    val list = rememberLazyListState()
    // Zoom while the fingers are down; [onZoom] persists it when they lift.
    var live by remember { mutableFloatStateOf(zoom) }
    var scrollX by remember { mutableFloatStateOf(0f) }
    // The scrollbar being dragged, if any.
    var dragging by remember { mutableStateOf<Orientation?>(null) }
    val style = monoAt(live)
    val headingStyle = AppType.xs.copy(fontSize = BASE_SIZE * live, lineHeight = BASE_LINE * live)
    val lineHeight = density.lineHeight(live)
    val wrapStyle = density.wrapStyle(style, lineHeight)
    val pad = with(density) { PAD.roundToPx() }
    val foldAt = remember(lines) { lines.indexOfFirst { it.folds } }
    val fold = remember { Fold(open) }
    // Text width from the longest lines, measured (monospace, but non-Latin glyphs may differ); wrapped lines take the
    // window width. Apart for the lines that always show and those that fold.
    val longest = remember(lines) {
        val kept = if (foldAt < 0) lines.size else foldAt
        listOf(lines.subList(0, kept), lines.subList(kept, lines.size)).map { part ->
            part.filter { !it.heading && !wraps(it) }.sortedByDescending { it.text.length }.take(3).map { it.text }
        }
    }
    val (keptWidth, foldWidth) = remember(longest, style) {
        longest.map { part -> part.maxOfOrNull { measurer.measure(it, style, softWrap = false, maxLines = 1).size.width } ?: 0 }
    }
    val byLine = remember(matches) { matches.indices.groupBy { matches[it].line } }
    val other = SpanStyle(background = colors.amber.copy(alpha = if (colors.isDark) 0.38f else 0.32f))
    val chosen = SpanStyle(background = colors.amber, color = Color.Black)

    BoxWithConstraints(modifier.fillMaxWidth().clipToBounds().background(colors.foreground.copy(alpha = 0.05f), RoundedCornerShape(10.dp))) {
        val viewport = constraints.maxWidth
        val tallest = if (constraints.hasBoundedHeight) constraints.maxHeight else Int.MAX_VALUE / 2
        val wrapWidth = (viewport - 2 * pad).coerceAtLeast(1)
        // Lines change once the fields are decoded (bytes come first), so gestures and drawing read them fresh.
        val rowCounter by rememberUpdatedState(remember(lines, wrapWidth, measurer, density) { RowCounter(lines, wrapWidth, measurer, density) })
        val rows = rowCounter.at(live)
        val fullWidth = maxOf(keptWidth, foldWidth)
        val foldedMaxX by rememberUpdatedState((keptWidth + 2 * pad - viewport).coerceAtLeast(0).toFloat())
        val openMaxX by rememberUpdatedState((fullWidth + 2 * pad - viewport).coerceAtLeast(0).toFloat())
        // Moves with the fold, so text scrolled sideways for the long folding lines slides back instead of jumping.
        fun maxX(): Float = foldedMaxX + (openMaxX - foldedMaxX) * fold.shown.value
        val widthAtOne by rememberUpdatedState(if (live > 0f) (if (open) fullWidth else keptWidth) / live else 0f)
        LaunchedEffect(foldedMaxX, openMaxX) { if (scrollX > maxX()) scrollX = maxX() }
        val foldLine by rememberUpdatedState(foldAt)
        // Rows shown, folding lines by how far they are open, so the scrollbar's thumb changes length smoothly.
        fun shownRows(of: Rows): Float {
            if (foldLine < 0) return of.total.toFloat()
            val kept = of.start(foldLine + 1)
            return kept + (of.total - kept) * fold.shown.value
        }
        val horizontal = rememberScrollableState { delta ->
            val before = scrollX
            scrollX = (before - delta).coerceIn(0f, maxX())
            before - scrollX
        }

        // Pinch: the text scales about the centroid. Vertically by the whole-pixel row height (in a wrapped line, the
        // same share of it, as its row count changes); horizontally by the zoom (widths scale with font size).
        fun zoomBy(factor: Float, centroid: Offset) {
            val old = live
            val new = (old * factor).coerceIn(MESSAGE_ZOOM_MIN, MESSAGE_ZOOM_MAX)
            if (new == old) return
            val oldLine = density.lineHeight(old)
            val newLine = density.lineHeight(new)
            val oldRows = rowCounter.at(old)
            val newRows = rowCounter.at(new)
            val scrolled = oldRows.start(list.firstVisibleItemIndex) * oldLine + list.firstVisibleItemScrollOffset
            val at = (scrolled + centroid.y - pad) / oldLine
            val inside = at.coerceIn(0f, shownRows(oldRows))
            val line = oldRows.lineAt(inside.toInt())
            val into = ((inside - oldRows.start(line)) / oldRows.rows(line).coerceAtLeast(1)).coerceIn(0f, 1f)
            val newAt = newRows.start(line) + into * newRows.rows(line) + (at - inside)
            val target = (pad + newAt * newLine - centroid.y).coerceAtLeast(0f)
            val (index, offset) = newRows.place(target, newLine)
            list.requestScrollToItem(index, offset)
            val column = (scrollX + centroid.x - pad) / old
            val newMax = (widthAtOne * new + 2 * pad - viewport).coerceAtLeast(0f)
            scrollX = (pad + column * new - centroid.x).coerceIn(0f, newMax)
            live = new
        }

        // Scrollbars, read where drawn and dragged so scrolling doesn't recompose. Vertical: the window over all lines,
        // positioned by the first visible line; horizontal: over the longest line.
        val bar = with(density) { BAR.toPx() }
        val inset = with(density) { BAR_INSET.toPx() }
        val thumbMin = with(density) { THUMB_MIN.toPx() }
        val corner = inset + with(density) { BAR_DRAGGED.toPx() }
        fun thumb(view: Float, content: Float, scrolled: Float, trackEnd: Float): Thumb? {
            val max = content - view
            val track = trackEnd - inset
            if (max <= 0f || track <= 0f) return null
            val length = (track * view / content).coerceIn(thumbMin.coerceAtMost(track), track)
            return Thumb(inset + (track - length) * (scrolled / max).coerceIn(0f, 1f), length, inset, track, max)
        }
        fun downThumb(height: Float): Thumb? {
            val line = density.lineHeight(live)
            val across = maxX() > 0f
            val now = rowCounter.at(live)
            return thumb(height, shownRows(now) * line + 2f * pad, (now.start(list.firstVisibleItemIndex) * line + list.firstVisibleItemScrollOffset).toFloat(), height - inset - if (across) corner else 0f)
        }
        fun acrossThumb(width: Float, height: Float): Thumb? {
            val down = shownRows(rowCounter.at(live)) * density.lineHeight(live) + 2f * pad > height
            return thumb(width, maxX() + width, scrollX, width - inset - if (down) corner else 0f)
        }

        val gestures = Modifier
            // Grabbing a thumb (near it, not only on it) scrolls the text to the drag position.
            .pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                    val width = size.width.toFloat()
                    val height = size.height.toFloat()
                    val grab = BAR_GRAB.toPx()
                    val slack = 8.dp.toPx()
                    val at = down.position
                    val vertical = downThumb(height)?.takeIf { at.x >= width - grab && at.y in it.start - slack..it.start + it.length + slack }
                    val horizontal = if (vertical != null) null else acrossThumb(width, height)?.takeIf { at.y >= height - grab && at.x in it.start - slack..it.start + it.length + slack }
                    val taken = vertical ?: horizontal ?: return@awaitEachGesture
                    val axis = if (vertical != null) Orientation.Vertical else Orientation.Horizontal
                    down.consume()
                    dragging = axis
                    try {
                        while (true) {
                            val event = awaitPointerEvent(PointerEventPass.Initial)
                            val change = event.changes.firstOrNull { it.id == down.id } ?: break
                            event.changes.forEach { it.consume() }
                            if (!change.pressed) break
                            val now = (if (axis == Orientation.Vertical) downThumb(height) else acrossThumb(width, height)) ?: break
                            val moved = if (axis == Orientation.Vertical) change.position.y - at.y else change.position.x - at.x
                            val fraction = ((taken.start + moved - now.trackStart) / (now.track - now.length).coerceAtLeast(1f)).coerceIn(0f, 1f)
                            val target = fraction * now.max
                            if (axis == Orientation.Vertical) {
                                val (index, offset) = rowCounter.at(live).place(target, density.lineHeight(live))
                                list.requestScrollToItem(index, offset)
                            } else {
                                scrollX = target
                            }
                        }
                    } finally {
                        dragging = null
                    }
                }
            }
            .pointerInput(viewport) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                    var pinched = false
                    do {
                        // Observed before the lists scroll (Initial pass): with two fingers down they don't.
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        if (event.changes.count { it.pressed } >= 2) {
                            val factor = event.calculateZoom()
                            if (factor != 1f) zoomBy(factor, event.calculateCentroid(useCurrent = true))
                            pinched = true
                        }
                        // Up to the last lift: a drag node picks up the finger left after a pinch and jumps by the
                        // distance moved since the first down (as in chartZoom).
                        if (pinched) event.changes.forEach { it.consume() }
                    } while (event.changes.any { it.pressed })
                    if (pinched) keep(live)
                }
            }
            .scrollable(horizontal, Orientation.Horizontal)
            .drawWithContent {
                drawContent()
                val held = dragging
                fun color(axis: Orientation) = colors.foreground.copy(alpha = if (held == axis) 0.55f else 0.28f)
                downThumb(size.height)?.let {
                    val w = if (held == Orientation.Vertical) BAR_DRAGGED.toPx() else bar
                    drawRoundRect(color(Orientation.Vertical), Offset(size.width - inset - w, it.start), Size(w, it.length), CornerRadius(w / 2))
                }
                acrossThumb(size.width, size.height)?.let {
                    val h = if (held == Orientation.Horizontal) BAR_DRAGGED.toPx() else bar
                    drawRoundRect(color(Orientation.Horizontal), Offset(it.start, size.height - inset - h), Size(it.length, h), CornerRadius(h / 2))
                }
            }

        LaunchedEffect(open) {
            val goal = if (open) 1f else 0f
            if (foldAt < 0 || fold.shown.value == goal) {
                fold.shown.snapTo(goal)
                return@LaunchedEffect
            }
            val line = density.lineHeight(live)
            val at = rowCounter.at(live)
            val top = pad + at.start(foldAt) * line
            val end = pad + at.start(foldAt + 1) * line
            val all = (at.total - at.start(foldAt + 1)) * line
            fun scrolled(): Int = at.start(list.firstVisibleItemIndex) * line + list.firstVisibleItemScrollOffset
            // Opening near the window's bottom scrolls the lines into view as they are uncovered, with the heading going
            // no higher than the window's middle.
            fun follow(height: Int): Int = minOf(end + height + pad - tallest, top - tallest / 2)
            // Turned back halfway, it goes on with the same lines.
            if (fold.shown.value == 0f || fold.shown.value == 1f) {
                val room = if (open) tallest - (end - maxOf(scrolled(), follow(all))) else list.layoutInfo.viewportSize.height - (end - scrolled())
                fold.span = room.coerceIn(0, all)
            }
            fold.shown.animateTo(goal, tween(FOLD_MS, easing = FastOutSlowInEasing)) {
                if (!open) return@animateTo
                val target = follow((fold.span * value).roundToInt())
                if (target > scrolled()) {
                    val (index, offset) = at.place(target.toFloat(), line)
                    list.requestScrollToItem(index, offset)
                }
            }
            if (scrollX > maxX()) scrollX = maxX()
        }
        val count by remember(lines, foldAt, lineHeight) {
            derivedStateOf { if (foldAt < 0) lines.size else foldAt + 1 + fold.count(lines.size - foldAt - 1, lineHeight) }
        }

        // Long press selects (handles extend it across lines). Copied lines keep their breaks; a wrapped line is one
        // text, so it comes out without its visual breaks.
        SelectionContainer {
            LazyColumn(gestures.fillMaxWidth(), state = list, contentPadding = PaddingValues(vertical = PAD)) {
                items(count) { index ->
                    val line = lines[index]
                    if (line.heading) {
                        // Excluded from SelectionContainer so long-pressing runs onHoldHeading instead of text selection.
                        DisableSelection {
                            SectionHeading(
                                line.text,
                                folds = line.folds,
                                open = open,
                                zoom = live,
                                style = headingStyle,
                                height = with(density) { (rows.rows(index) * lineHeight).toDp() },
                                onClick = if (line.folds) ({ onOpen(!open) }) else null,
                                onLongClick = onHoldHeading,
                            )
                        }
                        return@items
                    }
                    val folding = foldAt in 0 until index
                    val wrapped = rowCounter.wraps(index)
                    val marks = byLine[index]
                    val text = if (marks == null) AnnotatedString(line.text) else buildAnnotatedString {
                        append(line.text)
                        for (k in marks) addStyle(if (k == current) chosen else other, matches[k].start, matches[k].end)
                    }
                    Text(
                        text,
                        style = if (wrapped) wrapStyle else style,
                        color = colors.foreground,
                        softWrap = wrapped,
                        maxLines = if (wrapped) Int.MAX_VALUE else 1,
                        modifier = (if (!folding) Modifier else Modifier.graphicsLayer {
                            alpha = fold.shown.value
                            clip = fold.shown.value < 1f
                        }).layout { measurable, constraints ->
                            if (wrapped) {
                                // Window-wide, one line height per row; doesn't move sideways.
                                val placeable = measurable.measure(Constraints(maxWidth = wrapWidth, maxHeight = constraints.maxHeight))
                                val height = rows.rows(index) * lineHeight
                                layout(constraints.maxWidth, height) { placeable.place(pad, (height - placeable.height) / 2) }
                            } else {
                                // Line-wide; drawn shifted by the horizontal scroll (read here: no recomposition).
                                val placeable = measurable.measure(Constraints(maxHeight = constraints.maxHeight))
                                layout(constraints.maxWidth, if (folding) fold.height(index - foldAt - 1, lineHeight) else lineHeight) {
                                    placeable.place(pad - scrollX.coerceIn(0f, maxX()).roundToInt(), (lineHeight - placeable.height) / 2)
                                }
                            }
                        },
                    )
                }
            }
        }

        // Bring the current match into view: its row near the middle if not fully visible, and sideways if off screen
        // (a wrapped line always fits across).
        val currentStyle by rememberUpdatedState(style)
        val currentWrap by rememberUpdatedState(wrapStyle)
        val currentLine by rememberUpdatedState(lineHeight)
        val match = matches.getOrNull(current)
        // Keyed by the match's place, not the list: folding lines change the list and must not scroll back to it.
        LaunchedEffect(match?.line, match?.start, match?.end, reveal) {
            if (match == null) return@LaunchedEffect
            val text = lines.getOrNull(match.line)?.text ?: return@LaunchedEffect
            val counter = rowCounter
            val wrapped = counter.wraps(match.line)
            val row = if (wrapped) counter.measure(text, currentWrap).getLineForOffset(match.start) else 0
            val info = list.layoutInfo
            val height = info.viewportSize.height
            val top = info.visibleItemsInfo.firstOrNull { it.index == match.line }?.let { it.offset + row * currentLine }
            if (top == null || top < 0 || top + currentLine > height) {
                val goal = (counter.at(live).start(match.line) + row) * currentLine - (height / 2 - currentLine / 2)
                val (index, offset) = counter.at(live).place(goal.coerceAtLeast(0).toFloat(), currentLine)
                list.animateScrollToItem(index, offset)
            }
            if (wrapped) return@LaunchedEffect
            val from = measurer.measure(text.substring(0, match.start), currentStyle, softWrap = false, maxLines = 1).size.width.toFloat()
            val to = measurer.measure(text.substring(0, match.end), currentStyle, softWrap = false, maxLines = 1).size.width.toFloat()
            if (from < scrollX || to > scrollX + viewport - 2 * pad) {
                val goal = (from - viewport / 4f).coerceIn(0f, maxX())
                animate(scrollX, goal) { value, _ -> scrollX = value }
            }
        }
    }
}

/** Section heading scaled with the rest of the text; folds its lines when [folds] and runs [onLongClick] on hold. */
@Composable
private fun SectionHeading(
    text: String,
    folds: Boolean,
    open: Boolean,
    zoom: Float,
    style: TextStyle,
    height: Dp,
    onClick: (() -> Unit)?,
    onLongClick: (() -> Unit)?,
) {
    val colors = appColors
    val interactive = onClick != null || onLongClick != null
    Row(
        Modifier
            .fillMaxWidth()
            .height(height)
            .then(
                if (interactive) Modifier.pressable(onClick ?: {}, shape = RectangleShape, pressedScale = 1f, onLongClick = onLongClick)
                else Modifier,
            )
            .padding(horizontal = PAD),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp * zoom),
    ) {
        Text(text, style = style, color = colors.mutedForeground, maxLines = 1)
        if (folds) {
            val turn by animateFloatAsState(if (open) 180f else 90f, tween(FOLD_MS, easing = FastOutSlowInEasing), label = "fold")
            AppIcon(
                R.drawable.ic_chevron_up, Modifier.graphicsLayer { rotationZ = turn }, tint = colors.mutedForeground, size = 14.dp * zoom,
                description = stringResource(if (open) R.string.speed_collapse else R.string.speed_expand),
            )
        }
    }
}
