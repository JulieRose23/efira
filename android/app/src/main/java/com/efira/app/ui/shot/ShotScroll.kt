package com.efira.app.ui.shot

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.node.requireLayoutCoordinates
import androidx.compose.ui.node.requireView
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/*
 * Full-page screenshots (Shutter.fullPage). Scrolls the page the way Android does for its long screenshots (the
 * ScrollByOffset semantics action, no animation), records a frame at each step and stacks each step's new rows under
 * the previous ones. The page returns to where it was whatever happens. Floating content stays out of the frames:
 * the pages know a long screenshot is in progress (ShotSource).
 */

/**
 * A scrollable on the pages: its semantics node, live viewport in the window, and how to scroll it. [at] and [most]:
 * current and maximum position, in px for a plain scroll, estimated from items for a lazy list (0 only at its top).
 * [toItem]: a lazy list's jump to an item, which lays out only that item's screen (null for a plain scroll).
 */
internal class PageScroll(
    val id: Int,
    val viewport: () -> Rect,
    val by: suspend (Offset) -> Offset,
    val at: () -> Float,
    val most: () -> Float,
    val reversed: Boolean,
    val toItem: ((Int) -> Boolean)?,
)

/** One captured frame together with the scrollable's viewport (in page px) and scroll position from that same frame. */
internal class ShotFrame(val bitmap: Bitmap, val view: Rect, val at: Float)

/**
 * The scrollable a full page follows: of those extending past the screen, the largest visible one; of two about the
 * same size, the later one, drawn on top (Settings over the modem page). [id]: that one, if still present.
 */
internal fun ShotSourceNode.pageScroll(id: Int? = null): PageScroll? {
    val owner = (requireView() as? ViewRootForTest)?.semanticsOwner ?: return null
    val pages = requireLayoutCoordinates().boundsInWindow()
    var best: PageScroll? = null
    var bestArea = 0f
    fun walk(node: SemanticsNode) {
        val range = node.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange)
        val by = node.config.getOrNull(SemanticsActions.ScrollByOffset)
        if (range != null && by != null && range.maxValue() > 0f && (id == null || node.id == id) && node.layoutInfo.isPlaced) {
            val seen = node.boundsInWindow.intersect(pages)
            val area = seen.width * seen.height
            if (seen.width > 0f && seen.height > 0f && area >= bestArea * 0.95f) {
                val viewport = {
                    val now = if (isAttached && node.layoutInfo.isPlaced) node.boundsInWindow.intersect(requireLayoutCoordinates().boundsInWindow()) else seen
                    if (now.width > 0f && now.height > 0f) now else seen
                }
                best = PageScroll(node.id, viewport, by, range.value, range.maxValue, range.reverseScrolling, node.config.getOrNull(SemanticsActions.ScrollToIndex)?.action)
                bestArea = max(area, bestArea)
            }
        }
        for (child in node.children) walk(child)
    }
    walk(owner.unmergedRootSemanticsNode)
    return best
}

/**
 * Whether the pages are a vertical scroll that fits the screen, over at least [FITS_SHARE] of them: its shot loses its
 * blank foot as a full page ([footless]). A map has no such scroll, so a plain stretch of water at its foot stays.
 */
internal fun ShotSourceNode.pageFits(): Boolean {
    val owner = (requireView() as? ViewRootForTest)?.semanticsOwner ?: return false
    val pages = requireLayoutCoordinates().boundsInWindow()
    val least = pages.width * pages.height * FITS_SHARE
    fun walk(node: SemanticsNode): Boolean {
        val range = node.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange)
        if (range != null && range.maxValue() <= 0f && node.layoutInfo.isPlaced) {
            val seen = node.boundsInWindow.intersect(pages)
            if (seen.width > 0f && seen.height > 0f && seen.width * seen.height >= least) return true
        }
        return node.children.any { walk(it) }
    }
    return walk(owner.unmergedRootSemanticsNode)
}

/** Share of the pages a fitting scroll covers to count as the page ([pageFits]); a pop-up list is smaller. */
private const val FITS_SHARE = 0.4f

/**
 * The full page of a page that fits the screen: [screen] without its blank foot ([blankFoot]) but [margin] px, the
 * screen itself as the tile (only [LongPage.height] rows of it are the page). Null when there is less than [margin] to
 * drop.
 */
internal fun footless(screen: ImageBitmap, margin: Int): LongPage? {
    val page = screen.asAndroidBitmap()
    val blank = blankFoot(page.width, page.height) { y, out -> page.getPixels(out, 0, page.width, 0, y, page.width, 1) }
    val drop = blank - margin
    if (drop < margin) return null
    return LongPage(listOf(screen), page.height - drop, above = false, below = false, at = 0)
}

/** Zero animation scale, so the scroll jumps straight to its target (as in Compose's long screenshots). */
private object NoMotion : MotionDurationScale {
    override val scaleFactor: Float get() = 0f
}

/** Height of the pieces a full page is kept in: as tall as any phone can draw at once. */
private const val TILE_PX = 2048

/**
 * The whole page along [scroll], or as much as [most] px hold around the visible part: what is above the viewport, the
 * viewport, each step's new rows, and what is below at the last step, without the screen's [top] and [bottom] strips
 * (as in a shot). With a [margin], a page taken to its end loses the bare background under its last content
 * ([blankFoot]) but that many px: the list's bottom padding is there for the floating bar, which a full page leaves
 * out. [covered] px at the viewport's top are taken only from the first frame: whatever is drawn over them would repeat
 * at every seam. [origin]: the pages' position in the window, [height] their height; [grab]: the pages as the next frame
 * draws them (the bitmap stays the grabber's).
 *
 * A longer page is not taken from its top (a long signalling page would show its first messages, not the ones on
 * screen): the kept part reaches as far above the viewport as below it, less where the page's top or end is nearer,
 * and is captured downward from there. A plain scroll gives the distances in px; a lazy list at its top has nothing
 * above; otherwise the scroll first probes as far as a shot can reach below and above, without frames. Each such jump
 * lays out every row on the way in one frame (40–50 ms on a Tensor G4 for a long signalling page), so a lazy list
 * that started at its top returns there by its own jump to the first item, which lays out only that screen.
 */
internal suspend fun wholePage(
    scroll: PageScroll,
    origin: Offset,
    top: Int,
    bottom: Int,
    height: Int,
    most: Int,
    margin: Int?,
    covered: Int,
    kept: (suspend () -> PopupFrame)?,
    all: (suspend () -> PopupFrame)?,
    grab: suspend () -> ShotFrame,
): WholePage {
    // Offset from the starting position, restored afterwards whatever happens.
    var away = 0f
    suspend fun by(dy: Float): Float = scroll.by(Offset(0f, dy)).y.also { away += it }
    // A lazy list at its very top returns there by its own jump.
    var home = false
    val parts = ArrayList<Bitmap>()
    // The stack ending with the pop-ups kept, and with all of them; null: as [parts].
    var keptParts: List<Bitmap>? = null
    var allParts: List<Bitmap>? = null
    var over = 0f
    var above = false
    var below = false
    try {
        withContext(NoMotion) {
            // Rows beyond one screen a shot has room for. Probes go 1 px further to tell "exactly that" from "more".
            val room = max(0, most - height).toFloat()
            val start = scroll.at()
            val exact = scroll.toItem == null && !scroll.reversed
            when {
                // Plain scroll: the distances above and below the viewport are known in px.
                exact -> {
                    val up = max(0f, start)
                    over = share(up, max(0f, scroll.most() - start), room).roundToInt().toFloat()
                    above = up > over + 0.5f
                    if (over > 0f) over = -by(-over)
                }
                // Lazy list at its top: nothing above, all the room below.
                scroll.toItem != null && !scroll.reversed && start <= 0f -> home = true
                else -> {
                    val under = by(room + 1f)
                    val up = (-by(-(under + room + 1f)) - under).coerceAtLeast(0f)
                    over = share(up, under, room).roundToInt().toFloat()
                    above = up > over + 0.5f
                    // Move to the top of the kept part.
                    over = up - by((up - over).roundToInt().toFloat())
                }
            }
            var captured = grab()
            var frame = captured.bitmap
            val (firstFrom, firstTo) = viewBounds(captured.view, frame.height)
            val track = StitchTrack(exact, firstFrom, firstTo, captured.at, topReached = !above)
            parts += cut(frame, 0, track.to)
            var tall = track.to
            // Cut short: viewport rows of the last frame past the stack's end.
            var past = 0
            while (true) {
                // Each step's new rows come from the viewport's bottom; scrolling less than the viewport keeps them
                // below its covered top.
                val (beforeFrom, beforeTo) = viewBounds(scroll.viewport().translate(-origin.x, -origin.y), frame.height)
                val span = beforeTo - beforeFrom
                val step = (span - covered).coerceAtLeast(max(1, span / 2))
                val moved = by(step.toFloat())
                if (moved < 0.5f) break
                captured = grab()
                frame = captured.bitmap
                val (nextFrom, nextTo) = viewBounds(captured.view, frame.height)
                val slice = track.next(moved, step, span, nextFrom, nextTo, captured.at) ?: continue
                val (seam, fresh) = slice
                val nextTail = frame.height - nextTo
                val taken = min(fresh, most - tall - nextTail)
                if (taken > 0) {
                    parts += cut(frame, seam, taken)
                    tall += taken
                    track.took(taken)
                }
                if (taken < fresh) {
                    below = true
                    past = fresh - max(taken, 0)
                    break
                }
            }
            // What is below the viewport, from the last frame; skipped when the page was cut short.
            val tail = frame.height - track.to
            if (!below && tail > 0) parts += cut(frame, track.to, tail)
            // The pop-ups end the page: a frame drawn as in a shot, where frame row r shows the stack's row
            // (stack end − (end − r)), replaces the stack's foot from their top down; once with those kept, once with
            // all of them (Shot.popups). A page cut short first scrolls back so that its viewport ends at the stack's end.
            if (kept != null || all != null) {
                val back = if (below && past > 0) -by(-past.toFloat()) else 0f
                val end = if (below) (track.to - past + back.roundToInt()).coerceIn(track.from, track.to) else frame.height
                // Each frame is the grabber's until the next grab: its rows are cut before that.
                if (kept != null) keptParts = withFoot(parts, kept(), track.from, end, below, margin)
                if (all != null) allParts = withFoot(parts, all(), track.from, end, below, margin)
            }
        }
    } finally {
        withContext(NonCancellable + NoMotion) {
            runCatching {
                if (away == 0f) return@runCatching
                if (home && scroll.toItem?.invoke(0) == true) {
                    // The list lays out its own jump within a frame or two.
                    for (frame in 0 until HOME_FRAMES) {
                        withFrameNanos {}
                        if (scroll.at() <= 0f) break
                    }
                } else scroll.by(Offset(0f, -away))
            }
        }
    }
    return withContext(Dispatchers.Default) {
        val plainParts = keptParts ?: parts
        val foot = if (below) 0 else bottom
        val plain = pieces(plainParts, top, foot, above, below, over.roundToInt(), margin)
        // Tiles above where the two stacks part are the same pictures.
        val popups = allParts?.let { pieces(it, top, foot, above, below, over.roundToInt(), margin, plain, sameRows(plainParts, it) - top) }
        for (part in (parts + keptParts.orEmpty() + allParts.orEmpty()).distinct()) part.recycle()
        WholePage(plain, popups)
    }
}

/** A full page ([plain]) and the same page ending with all its pop-ups ([popups]), if asked for. */
internal class WholePage(val plain: LongPage, val popups: LongPage?)

/**
 * Integer viewport bounds strictly inside [view], clamped to [frameHeight]: rounding inward avoids sampling a blended
 * boundary pixel outside the scrollable at every stitch seam.
 */
internal fun viewBounds(view: Rect, frameHeight: Int): Pair<Int, Int> {
    val from = ceil(view.top).toInt().coerceIn(0, frameHeight - 1)
    val to = floor(view.bottom).toInt().coerceIn(from + 1, frameHeight)
    return from to to
}

/**
 * Tracks the content coordinate already stitched into a full page across steps, so each frame contributes only the rows
 * past that point. Uses the scrollable's exact px position when [exact] is true (plain scroll), or summed step deltas
 * otherwise, and stays aligned if the viewport's top or bottom shifts between frames. [topReached]: frame 0 starts at
 * scroll offset 0, so a bottom-clamped viewport growth cannot pull the list past 0.
 */
internal class StitchTrack(
    private val exact: Boolean,
    initialFrom: Int,
    initialTo: Int,
    initialAt: Float,
    private val topReached: Boolean = true,
) {
    var from: Int = initialFrom
        private set
    var to: Int = initialTo
        private set

    private var pos: Float = if (exact) initialAt else 0f
    private var end: Float = pos + (initialTo - initialFrom)

    /**
     * Slice `(startY, count)` of the next frame to append after scrolling [moved] out of [requested] px, with viewport
     * height [beforeHeight] right before the scroll and `(nextFrom, nextTo, nextAt)` measured in that frame. Null when
     * the frame adds no rows past what is already stitched.
     */
    fun next(moved: Float, requested: Int, beforeHeight: Int, nextFrom: Int, nextTo: Int, nextAt: Float): Pair<Int, Int>? {
        if (exact) {
            pos = nextAt
        } else {
            pos += moved
            // Reached the end of a lazy list and the viewport grew after the scroll: the list stays pinned to its end.
            val growth = (nextTo - nextFrom) - beforeHeight
            if (moved < requested - 0.5f && growth > 0) {
                pos -= growth
                if (topReached) pos = pos.coerceAtLeast(0f)
            }
        }
        from = nextFrom
        to = nextTo
        val seam = (nextFrom + (end - pos)).roundToInt().coerceAtLeast(nextFrom)
        val fresh = nextTo - seam
        if (fresh <= 0) return null
        return seam to fresh
    }

    /** Records that [taken] rows from the last [next] slice were appended to the stack. */
    fun took(taken: Int) {
        end += taken
    }
}

/**
 * [parts] with their foot from the pop-ups' top down replaced by [popups]' frame there; the frame's row [end] is the
 * stack's end. [below]: the page was cut short, so it ends under the pop-ups. At the page's end, the room it leaves for
 * every pop-up is bare above those drawn: [margin] of it stays. [parts] are left as they were; a cut one is a new bitmap.
 */
private suspend fun withFoot(parts: List<Bitmap>, popups: PopupFrame, from: Int, end: Int, below: Boolean, margin: Int?): List<Bitmap> {
    val last = popups.frame
    val start = popups.top.coerceIn(from, end)
    if (end <= start) return parts
    val until = if (below) popups.bottom.coerceIn(start, end) else end
    val bare = if (below || margin == null || start <= from) 0 else withContext(Dispatchers.Default) {
        val blank = blankFoot(last.width, start - from) { y, out -> last.getPixels(out, 0, last.width, 0, from + y, last.width, 1) }
        (blank - margin).coerceAtLeast(0)
    }
    val kept = withoutFoot(parts, end - start + bare)
    return if (until > start) kept + cut(last, start, until - start) else kept
}

/** Rows of the pictures [a] and [b] share from their top. */
private fun sameRows(a: List<Bitmap>, b: List<Bitmap>): Int {
    var rows = 0
    for (i in 0 until min(a.size, b.size)) {
        if (a[i] !== b[i]) break
        rows += a[i].height
    }
    return rows
}

/** A frame with the pop-ups a shot keeps, from row [top] to [bottom] (with a margin under them); [top] = [bottom]: none. */
internal class PopupFrame(val frame: Bitmap, val top: Int, val bottom: Int)

/** [parts] stacked top to bottom without their last [rows] rows, as a new list; a part cut short is a new bitmap. */
private suspend fun withoutFoot(parts: List<Bitmap>, rows: Int): List<Bitmap> {
    val kept = ArrayList(parts)
    var left = rows
    while (left > 0 && kept.isNotEmpty()) {
        val last = kept.last()
        if (last.height <= left) {
            left -= last.height
            kept.removeAt(kept.size - 1)
        } else {
            kept[kept.size - 1] = cut(last, 0, last.height - left)
            left = 0
        }
    }
    return kept
}

/** How much of [room] goes above the viewport, with [up] px above and [under] below: half, more if below has less. */
private fun share(up: Float, under: Float, room: Float): Float {
    val half = min(up, room / 2f)
    return min(up, room - min(under, room - half))
}

/** Frames a lazy list's jump to its top may take to lay out. */
private const val HOME_FRAMES = 8

/** [height] rows of [frame] from [from], copied off the main thread; the frame is the grabber's until the next grab. */
private suspend fun cut(frame: Bitmap, from: Int, height: Int): Bitmap = withContext(Dispatchers.Default) { slice(frame, from, height) }

/** [height] rows of [frame] from [from], as a new bitmap. */
private fun slice(frame: Bitmap, from: Int, height: Int): Bitmap {
    val piece = Bitmap.createBitmap(frame.width, height, Bitmap.Config.ARGB_8888)
    Canvas(piece).drawBitmap(frame, 0f, -from.toFloat(), null)
    return piece
}

/**
 * Stacks [parts] without [top] px above and [bottom] below, in [TILE_PX] pieces; the page continues [above] or [below]
 * them, and the visible screen starts [screenAt] rows down. A page that ends here keeps [margin] px of its blank foot,
 * or all of it without one. Whole tiles of [reuse] above row [same] are taken as they are. The parts stay the caller's.
 */
private fun pieces(
    parts: List<Bitmap>,
    top: Int,
    bottom: Int,
    above: Boolean,
    below: Boolean,
    screenAt: Int,
    margin: Int?,
    reuse: LongPage? = null,
    same: Int = 0,
): LongPage {
    val width = parts.first().width
    val stacked = (parts.sumOf { it.height } - top - bottom).coerceAtLeast(1)
    val blank = if (below || margin == null) 0 else blankFoot(width, stacked) { y, out -> rowOf(parts, top + y, out) }
    val total = stacked - (blank - (margin ?: 0)).coerceAtLeast(0)
    val tiles = ArrayList<ImageBitmap>()
    var at = 0
    while (at < total) {
        val height = min(TILE_PX, total - at)
        val shared = reuse?.tiles?.getOrNull(at / TILE_PX)?.takeIf { height == TILE_PX && it.height == TILE_PX && at + TILE_PX <= same }
        if (shared != null) {
            tiles += shared
            at += height
            continue
        }
        val tile = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(tile)
        var y = -top - at
        for (part in parts) {
            if (y + part.height > 0 && y < height) canvas.drawBitmap(part, 0f, y.toFloat(), null)
            y += part.height
        }
        tile.setHasMipMap(true)
        tile.prepareToDraw()
        tiles += tile.asImageBitmap()
        at += height
    }
    return LongPage(tiles, total, above, below, screenAt.coerceIn(0, total))
}

/** Row [y] of [parts] stacked top to bottom into [out]. */
private fun rowOf(parts: List<Bitmap>, y: Int, out: IntArray) {
    var from = y
    for (part in parts) {
        if (from < part.height) {
            part.getPixels(out, 0, part.width, 0, from, part.width, 1)
            return
        }
        from -= part.height
    }
}

/**
 * Rows at the foot of a [width] × [height] picture that are bare background, plain or blurred (glass over a page):
 * no pixel steps more than [BLANK_STEP] per channel from its neighbour on the right or the one below, so gradients and
 * blur pass and any drawn edge stops it. [row] reads row y into its array. 0 when nothing above them has an edge: a
 * picture with no content is kept whole.
 */
internal fun blankFoot(width: Int, height: Int, row: (Int, IntArray) -> Unit): Int {
    if (width <= 0 || height <= 0) return 0
    var pixels = IntArray(width)
    var under = IntArray(width)
    var y = height - 1
    while (y >= 0) {
        row(y, pixels)
        if (!smooth(pixels, under.takeIf { y < height - 1 })) break
        pixels = under.also { under = pixels }
        y--
    }
    return if (y < 0) 0 else height - 1 - y
}

/** Whether [row] has no step over [BLANK_STEP] along it, nor to the row [under] it. */
private fun smooth(row: IntArray, under: IntArray?): Boolean {
    for (x in row.indices) {
        if (x > 0 && !near(row[x - 1], row[x])) return false
        if (under != null && !near(row[x], under[x])) return false
    }
    return true
}

/** Whether two ARGB colours differ by at most [BLANK_STEP] in each channel. */
private fun near(a: Int, b: Int): Boolean {
    var shift = 0
    while (shift < 32) {
        if (abs((a ushr shift and 0xFF) - (b ushr shift and 0xFF)) > BLANK_STEP) return false
        shift += 8
    }
    return true
}

/**
 * Largest step between neighbouring pixels still counted as background: blur and dithering step by 1–2, the faintest
 * card border on the dark theme by 11.
 */
private const val BLANK_STEP = 4
