package com.efira.app.ui.modem

import android.os.SystemClock
import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.EnterExitState
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitTouchSlopOrCancellation
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.systemGestureExclusion
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathOperation
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.changedToUpIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.positionChangeIgnoreConsumed
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.findRootCoordinates
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import com.efira.app.ui.components.sideInsets
import com.efira.app.ui.glass.GlassState
import com.efira.app.ui.glass.LocalGlass
import com.efira.app.ui.glass.glass
import com.efira.app.ui.theme.appColors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sign

/**
 * State of a pop-up bar that floats as a picture-in-picture window in a wide window ([free]): dragged anywhere, it
 * stays where it is let go, carried on by the throw and drawn to the sides and the middle near them; near its own place
 * it goes back into it. In a narrow window it only moves aside and otherwise goes back into its place. Past half over a
 * side edge it tucks there and leaves a tab at the release height; a tap on the tab or a pull on it brings the bar
 * back to where it stood.
 */
@Stable
internal class PopupStash(side: Int = 0, centre: Float = 0.8f, dock: Offset? = null) {
    /** Target side: 0 in place, 1 tucked over the right edge, -1 over the left. */
    var side by mutableIntStateOf(side)
        private set

    /** Current offset: 0 in place, ±1 fully over the right (left) edge. */
    var out by mutableFloatStateOf(side.toFloat())
        private set

    /**
     * Where it stands when it is neither in its place nor tucked: its centre as shares (0 to 1) of the room it may move
     * in ([area]); null in its place. Kept while it is tucked or closed, so it comes back there, and while the window is
     * narrow, so it is there again in a wide one.
     */
    private var kept by mutableStateOf(dock)

    /** The window is wide enough ([FREE_WIDTH]) for it to stand anywhere; set by [fit]. */
    var free by mutableStateOf(true)
        private set

    /** Where it stands ([kept]); null in its place, and always in a narrow window. */
    val dock: Offset? get() = if (free) kept else null

    /** Share of its slot in the bar column that it keeps. */
    var room by mutableFloatStateOf(if (side == 0 && dock == null) 1f else 0f)
        private set

    /**
     * Vertical position in screen heights. Tucked or standing elsewhere ([loose]) it is the bar's centre on screen, so
     * it ignores other bars; otherwise it is the offset from the bar's place, which may move.
     */
    var y by mutableFloatStateOf(if (side == 0) 0f else centre)
        private set
    var loose by mutableStateOf(side != 0 || dock != null)
        private set

    /** Held or still settling, and since when ([SystemClock.uptimeMillis]). */
    var flying by mutableStateOf(false)
        private set
    var flyingSince = 0L
        private set

    private fun fly() {
        flyingSince = SystemClock.uptimeMillis()
        flying = true
    }

    /** The [y] where the tab was released; it stays there unless other bars or tabs are in the way. */
    private var wanted = y

    /** Targets of [out], [y], [room] and [tab]; each has its own spring, all stepped in one frame loop. */
    private var outTo = out
    private var yTo by mutableFloatStateOf(y)
    private var tabTo = if (side == 0) 0f else 1f
    private val outSpring = FrameSpring(STIFFNESS, DAMPING)
    private val ySpring = FrameSpring(STIFFNESS, DAMPING)
    private val roomSpring = FrameSpring(STIFFNESS, 1f)
    private val tabSpring = FrameSpring(TAB_STIFFNESS, 1f)
    private var running: Job? = null
    private var held = false

    var tab by mutableFloatStateOf(if (side == 0) 0f else 1f)
        private set

    /** Side it returns from; overshoot past its place is damped as past the edge. */
    private var from = 0f

    /** Still visibly moving (the spring's slow tail excluded), so a touch catches it. */
    val moving: Boolean get() = running?.isActive == true && (side != 0 || abs(x) > CATCH * dp || abs(top) > CATCH * dp)

    // From the last layout, px on screen: travel to either side, screen height, place top, own height, tab limits.
    internal var travelRight = 1f
    internal var travelLeft = 1f
    internal var screenHeight = 1f
    internal var placeTop = 0f
    internal var height = 0f
    internal var pageTop = 0f
    internal var pageBottom = 0f
    internal var gap = 0f
    internal var tabHeight = 0f
    internal var dp = 1f
    internal var laid = false
    // Its place's left and its own width; the room's sides, clear of the system's bars, px on screen.
    internal var placeX = 0f
    internal var width = 0f
    internal var areaLeft = 0f
    internal var areaRight = 0f

    private fun travel(out: Float) = if (out < 0f) travelLeft else travelRight

    /** Horizontal offset of the bar's left edge, px. Spring overshoot past either end is capped at [PAST_MOST] dp. */
    val x: Float
        get() {
            val travel = travel(out)
            val way = abs(out) * travel
            val past = { over: Float -> pastEnd(over, PAST_FREE * dp, PAST_MOST * dp) }
            return when {
                way > travel -> travel + past(way - travel)
                out * from < 0f -> past(way)
                else -> way
            } * sign(out)
        }

    /** The bar's top, px: on screen when tucked, else relative to its place. */
    val top: Float get() = if (loose) y * screenHeight - height / 2 else y * screenHeight

    /** The tab comes out near the edge and goes in as the bar leaves it; a faster throw shows it earlier. */
    private fun tabFor() {
        val travel = travel(out)
        val speed = if (held) 0f else outSpring.speed * side * travel / dp
        val near = out != 0f && (1f - abs(out)) * travel < (TAB_AT + maxOf(0f, speed - TAB_SPEED) * TAB_AHEAD_S) * dp
        tabTo = if (near) 1f else 0f
    }

    /** True if its tab is at [side]'s edge within [top]..[bottom], px on screen; content there makes way. */
    fun covers(side: Int, top: Float, bottom: Float): Boolean =
        this.side == side && yTo * screenHeight + tabHeight / 2 + gap > top && yTo * screenHeight - tabHeight / 2 - gap < bottom

    /** Height it takes in the bar column, px. */
    val slot: Float get() = (height + gap) * room

    fun grab() {
        held = true
        fly()
        // Start from the drawn position, overshoot included.
        out = x / travel(out)
        from = 0f
        outSpring.speed = 0f
        ySpring.speed = 0f
    }

    fun drag(scope: CoroutineScope, by: Offset) {
        out = (out + by.x / travel(out)).coerceIn(-OUT_MOST, OUT_MOST)
        y += by.y / screenHeight
        tabFor()
        run(scope)
    }

    /** Its centre now, px on screen. */
    private fun centre(): Offset = Offset(placeX + x + width / 2, if (loose) y * screenHeight else placeTop + y * screenHeight + height / 2)

    /** Its centre in its place, px on screen. */
    private fun home(): Offset = Offset(placeX + width / 2, placeTop + height / 2)

    /**
     * Where its centre may go, px on screen: clear of the sides, the title bar, the placed bars, and the floating bar
     * with the page dots that stand over it once the bars are gone.
     */
    private fun area(): Rect = centreRoom(areaLeft, pageTop, areaRight, pageBottom - DOTS_CLEAR * dp, width, height)

    /** [out] and [y] that put its centre where [dock] is. */
    private fun docked(dock: Offset): Pair<Float, Float> {
        val room = area()
        val left = room.left + dock.x * room.width - width / 2 - placeX
        return left / travel(left) to (room.top + dock.y * room.height) / screenHeight
    }

    /**
     * Tucks to the side it was dragged or thrown over; else stays where it lands ([landing]), or goes back into its
     * place. [others] keep tabs apart.
     */
    fun release(scope: CoroutineScope, velocity: Velocity, others: List<PopupStash>) {
        held = false
        if (!laid) return toPlace(scope, velocity)
        val now = centre()
        val wide = width.coerceAtLeast(1f)
        val past = { edge: Float -> edge / wide }
        // In a narrow window it has nowhere else to land: a throw tucks it on whichever side of its place it is.
        val home = home().x
        val nearRight = if (free) NEAR else past(areaRight - home - width / 2)
        val nearLeft = if (free) NEAR else past(home - width / 2 - areaLeft)
        when (val to = tuckSide(past(now.x + width / 2 - areaRight), past(areaLeft - now.x + width / 2), velocity.x / wide, side, nearRight, nearLeft)) {
            0 -> {
                if (free) {
                    val room = area()
                    // Where a side leaves it no room, its middle: so it stands there in a wider window.
                    kept = landing(now, velocity, home(), room, dp)?.let { at ->
                        Offset(if (room.width > dp) (at.x - room.left) / room.width else 0.5f, if (room.height > dp) (at.y - room.top) / room.height else 0.5f)
                    }
                }
                back(scope, velocity)
            }
            else -> tuck(scope, to, velocity, others)
        }
    }

    /** From the edge, or let go: to where it stands ([dock]), or into its place. */
    fun back(scope: CoroutineScope, velocity: Velocity = Velocity.Zero) {
        val dock = dock
        if (dock == null || !laid) return toPlace(scope, velocity)
        if (!loose) {
            y = (placeTop + y * screenHeight + height / 2) / screenHeight
            loose = true
        }
        side = 0
        val (outTo, yTo) = docked(dock)
        settle(scope, outTo, yTo, velocity)
    }

    private fun toPlace(scope: CoroutineScope, velocity: Velocity) {
        if (side == 0 && out == 0f && y == 0f) return
        if (loose) {
            y = (y * screenHeight - height / 2 - placeTop) / screenHeight
            loose = false
        }
        side = 0
        settle(scope, 0f, 0f, velocity)
    }

    private fun tuck(scope: CoroutineScope, to: Int, velocity: Velocity, others: List<PopupStash>) {
        if (!loose) {
            y = (placeTop + y * screenHeight + height / 2) / screenHeight
            loose = true
        }
        side = to
        // Continue along the throw's vertical direction.
        wanted = y + velocity.y * RISE_S / screenHeight
        settle(scope, to.toFloat(), seat(others), velocity)
    }

    /** The tab's position: nearest to [wanted] that the page bounds, placed bars and other tabs allow. */
    private fun seat(others: List<PopupStash>): Float {
        val taken = others.filter { it !== this && it.side == side }.map { it.yTo * screenHeight to tabHeight + gap }
        return tabMiddle(wanted * screenHeight, taken, pageTop + tabHeight / 2, pageBottom - tabHeight / 2) / screenHeight
    }

    /** Repositions the tab, or the bar where it stands, when the placed bars change height. */
    fun reseat(scope: CoroutineScope, others: List<PopupStash>) {
        if (!laid || held) return
        if (side == 0) {
            val (outTo, yTo) = docked(dock ?: return)
            this.outTo = outTo
            this.yTo = yTo
        } else {
            yTo = seat(others)
        }
        run(scope)
    }

    /**
     * Takes the window's [free]: at rest in its place or where it stood, it moves to the other, [smooth]ly or at once
     * (before its first layout); a tucked one keeps its tab and comes back by [back].
     */
    internal fun fit(free: Boolean, scope: CoroutineScope, smooth: Boolean) {
        if (free == this.free) return
        this.free = free
        if (side != 0 || held || kept == null) return
        if (smooth) back(scope) else reset()
    }

    /** At rest where it stands, it keeps there at once as the window changes; called in layout. */
    internal fun keepDocked() {
        val dock = dock
        if (side != 0 || dock == null || held || running?.isActive == true || pageBottom <= pageTop) return
        val (outTo, yTo) = docked(dock)
        out = outTo
        this.outTo = outTo
        y = yTo
        this.yTo = yTo
        loose = true
    }

    private fun settle(scope: CoroutineScope, outTo: Float, yTo: Float, velocity: Velocity) {
        held = false
        fly()
        from = if (outTo == 0f) sign(out) else 0f
        this.outTo = outTo
        this.yTo = yTo
        outSpring.speed = velocity.x / travel(if (outTo != 0f) outTo else out)
        ySpring.speed = velocity.y / screenHeight
        run(scope)
    }

    private val roomTo: Float get() = if (side == 0 && dock == null) 1f else 0f

    private fun still(): Boolean {
        val px = THRESHOLD_PX
        return (held || outSpring.there(outTo, px / travel(out), 20 * px / travel(out)) && out == outSpring.value && ySpring.there(yTo, px / screenHeight, 20 * px / screenHeight) && y == ySpring.value) &&
            abs(room - roomTo) < 0.0005f && abs(tab - tabTo) < 0.0005f
    }

    /** Steps the springs each frame until settled; time counts from the call, not from the first frame. */
    private fun run(scope: CoroutineScope) {
        if (running?.isActive == true) return
        var last = System.nanoTime()
        running = scope.launch {
            do {
                withFrameNanos { now ->
                    step(FrameSpring.seconds(last, now))
                    last = maxOf(last, now)
                }
            } while (!still())
            arrive()
        }
    }

    private fun step(dt: Float) {
        if (!held) {
            outSpring.value = out
            outSpring.step(outTo, dt)
            out = outSpring.value
            ySpring.value = y
            ySpring.step(yTo, dt)
            y = ySpring.value
            tabFor()
            val travel = travel(out)
            if (abs(out - outTo) * travel < THERE * dp && abs(outSpring.speed) * travel < THERE_SPEED * dp) flying = false
        }
        roomSpring.value = room
        roomSpring.step(roomTo, dt)
        room = roomSpring.value.coerceIn(0f, 1f)
        tabSpring.value = tab
        tabSpring.step(tabTo, dt)
        tab = tabSpring.value.coerceIn(0f, 1f)
    }

    /** Snaps everything to its target. */
    private fun arrive() {
        room = roomTo
        tab = tabTo
        roomSpring.speed = 0f
        tabSpring.speed = 0f
        if (held) return
        out = outTo
        y = yTo
        outSpring.speed = 0f
        ySpring.speed = 0f
        from = 0f
        flying = false
    }

    /** Back in place at once, for when the pop-up closes; one standing elsewhere comes back there ([keepDocked]). */
    fun reset() {
        running?.cancel()
        held = false
        side = 0
        loose = dock != null
        outTo = 0f
        yTo = 0f
        tabTo = 0f
        arrive()
    }

    companion object {
        /**
         * Return spring: damping 0.82, response 0.48 s, fitted to recorded picture-in-picture returns (three,
         * within 2 px). The slight overshoot and long tail land it softly.
         */
        private const val DAMPING = 0.82f
        private const val STIFFNESS = 171f
        private const val THRESHOLD_PX = 0.1f

        /** A tucked tab continues vertically by the throw's speed × this, s (fitted to recordings). */
        private const val RISE_S = 0.1f

        /** Overshoot past an end: free, then at most, dp. */
        private const val PAST_FREE = 6f
        private const val PAST_MOST = 13f
        private const val OUT_MOST = 1.15f

        /** Within this distance, dp (and below this speed, dp/s), it counts as arrived: the spring's slow tail. */
        private const val CATCH = 8f
        private const val THERE = 8f
        private const val THERE_SPEED = 50f

        /**
         * The tab comes out this near the edge, dp; a throw faster than TAB_SPEED, dp/s, brings it TAB_AHEAD_S earlier.
         * Spring response 0.3 s. Values fitted to recordings.
         */
        private const val TAB_AT = 50f
        private const val TAB_SPEED = 550f
        private const val TAB_AHEAD_S = 0.05f
        private const val TAB_STIFFNESS = 439f

        val Saver: Saver<PopupStash, List<Float>> = Saver(
            save = { listOf(it.side.toFloat(), it.wanted, it.kept?.x ?: Float.NaN, it.kept?.y ?: Float.NaN) },
            restore = { PopupStash(it[0].toInt(), it[1], it.getOrNull(2)?.takeUnless(Float::isNaN)?.let { x -> Offset(x, it[3]) }) },
        )
    }
}

/**
 * Edge a released bar goes over: 1 the right, -1 the left, 0 none. [pastRight] and [pastLeft]: how far it is past that
 * edge of its room, in its own widths (negative: inside); [speed] in widths per second, to the right positive; [from]
 * the side before the drag. Past half, or thrown there from within [nearRight] ([nearLeft]) widths of that edge; a
 * short pull is enough to stay tucked.
 */
internal fun tuckSide(pastRight: Float, pastLeft: Float, speed: Float, from: Int, nearRight: Float = NEAR, nearLeft: Float = NEAR): Int {
    fun goes(side: Int, past: Float, near: Float) = past > -near && past + speed * side * THROW_S > (if (from == side) KEPT else TAKEN)
    return if (goes(1, pastRight, nearRight)) 1 else if (goes(-1, pastLeft, nearLeft)) -1 else 0
}

private const val THROW_S = 0.2f
private const val TAKEN = 0.45f
private const val KEPT = 0.85f

/** A throw tucks it only from this near the edge, in its widths: from further it lands at the edge. */
private const val NEAR = 0.5f

/**
 * Room for the centre of a bar [width] × [height] within [left]..[right] × [top]..[bottom], px; a side too short for
 * the bar leaves it the middle.
 */
internal fun centreRoom(left: Float, top: Float, right: Float, bottom: Float, width: Float, height: Float): Rect {
    val x = if (right - left >= width) left + width / 2 to right - width / 2 else ((left + right) / 2).let { it to it }
    val y = if (bottom - top >= height) top + height / 2 to bottom - height / 2 else ((top + bottom) / 2).let { it to it }
    return Rect(x.first, y.first, x.second, y.second)
}

/**
 * Where a bar let go with its centre at [at] and [velocity] (px, px/s) comes to rest: carried on by the throw as a
 * picture-in-picture window is, kept in [room], and drawn to its sides and middle near them. Null: back into its
 * place at [home], which draws it from further. [dp] is px per dp.
 */
internal fun landing(at: Offset, velocity: Velocity, home: Offset, room: Rect, dp: Float): Offset? {
    val carried = Offset(at.x + velocity.x * CARRY_S, at.y + velocity.y * CARRY_S)
    if ((carried - home).getDistance() < HOME_PULL * dp) return null
    fun drawn(at: Float, vararg lines: Float) = lines.filter { abs(it - at) < PULL * dp }.minByOrNull { abs(it - at) } ?: at
    return Offset(
        drawn(carried.x.coerceIn(room.left, room.right), room.left, room.center.x, room.right),
        drawn(carried.y.coerceIn(room.top, room.bottom), room.top, room.bottom),
    )
}

/** Room over the floating bar for the page dots, dp. */
private const val DOTS_CLEAR = 28f

/** How far a throw carries the bar on: its speed × this, s. */
private const val CARRY_S = 0.25f

/** Its place draws it from this far, its room's sides and middle from this, dp. */
private const val HOME_PULL = 64f
private const val PULL = 28f

/** Tab centre nearest [wanted] within [top]..[bottom]; [taken] are other tabs' centres and the distance to keep. */
internal fun tabMiddle(wanted: Float, taken: List<Pair<Float, Float>>, top: Float, bottom: Float): Float {
    val low = maxOf(top, bottom)
    val at = wanted.coerceIn(top, low)
    fun free(y: Float) = y in top..low && taken.all { (middle, step) -> abs(middle - y) >= step - 0.5f }
    if (free(at)) return at
    return taken.flatMap { (middle, step) -> listOf(middle - step, middle + step) }.filter(::free).minByOrNull { abs(it - at) } ?: at
}

/** Drawn overshoot for a spring overshoot [over]: linear up to [free], then easing out towards [most]. */
internal fun pastEnd(over: Float, free: Float, most: Float): Float =
    if (over <= free) over else free + (most - free) * (1f - exp(-(over - free) / (most - free)))

/** Content fade into the glass by the share of the bar over the edge (fitted to recordings). */
internal fun veil(over: Float): Float = ((over - 0.18f) / 0.7f).coerceIn(0f, 1f)

/** Content blur by the same share; it starts before the fade. */
internal fun haze(over: Float): Float = ((over - 0.1f) / 0.8f).coerceIn(0f, 1f)

// ───────────────────────────── Drawing ─────────────────────────────

/** Tab width out of the edge, fixed height (as the speed test bar) and corner radius. */
internal val TAB_WIDTH = 28.dp
private val TAB_HEIGHT = 80.dp
private val TAB_CORNER = 16.dp

/** Gap between tabs on the same edge. */
private val TAB_GAP = 8.dp

/** Extra touch width beside the tab. */
private val TAB_TOUCH = 16.dp

private val CORNER = 18.dp

/** Tab icon size. */
private val MARK = 16.dp

/** Tab content is shifted towards the screen edge to clear the rounded side. */
private val MARK_IN = 1.5.dp

/**
 * Where tabs may go: [top]..[bottom], px on screen, above the placed bars ([bars] is their total height), apart from
 * each other ([stashes]). Animations run in [scope].
 */
internal class StashPlace(
    val scope: CoroutineScope,
    val stashes: List<PopupStash>,
    val top: () -> Float,
    val bottom: () -> Float,
    val bars: () -> Float,
    /** Several pop-ups are open: tabs show an icon instead of an arrow. */
    val several: Boolean = false,
)

/** Set [taken] while a child (e.g. a slider) handles a drag, so the bar is not swiped. */
internal class OwnDrags {
    var taken = false
}

internal val LocalOwnDrags = staticCompositionLocalOf { OwnDrags() }

/**
 * A pop-up bar that can be swiped aside ([PopupStash]); [content] has no glass of its own. In place it takes its height
 * plus [gap], tucked nothing, and up to [most] of the width (Unspecified: all of it). Children that drag sideways set [LocalOwnDrags]. It fades itself: a fade by the
 * enclosing AnimatedVisibility would clip the tab on the first frame, as a tucked bar has zero height.
 */
@Composable
internal fun AnimatedVisibilityScope.StashedPopup(
    stash: PopupStash,
    shown: Boolean,
    place: StashPlace,
    label: String,
    icon: Int,
    hidden: () -> Boolean = { false },
    barModifier: Modifier = Modifier,
    /** Glass hue while over the edge, chosen by the caller for its content; transparent when idle. */
    tint: @Composable () -> Color = { Color.Transparent },
    gap: Dp = 8.dp,
    most: Dp = POPUP_MOST,
    /** A pull up the bar in its place is its own (the page opening), not a move. */
    pulls: Boolean = false,
    /** True while the bar is drawn in its place without a tab, whatever its stash; read in layout and draw. */
    inPlace: () -> Boolean = { false },
    content: @Composable () -> Unit,
) {
    val colors = appColors
    val scope = place.scope
    val own = remember { OwnDrags() }
    // Keep the last colour while the hue fades, so only its strength animates.
    val wanted = tint()
    val hued = remember { mutableStateOf(wanted) }
    if (wanted.alpha > 0f) hued.value = wanted
    val hue = animateColorAsState(hued.value.copy(alpha = if (wanted.alpha > 0f) (if (colors.isDark) HUE_DARK else HUE_LIGHT) else 0f), tween(HUE_MS), label = "popup hue")
    val over = { width: Float ->
        val margin = (stash.travelRight - width).coerceAtLeast(0f)
        if (inPlace()) 0f else (abs(stash.x) - margin) / width.coerceAtLeast(1f)
    }
    // Sub-pixel offset; layout places whole pixels, which would make the slow end step.
    val between = Modifier.graphicsLayer {
        val moved = !inPlace()
        translationX = if (moved) stash.x - stash.x.roundToInt() else 0f
        translationY = if (moved) stash.top - stash.top.roundToInt() else 0f
    }
    val there = transition.animateFloat(
        transitionSpec = {
            when {
                targetState == EnterExitState.Visible -> tween(SHOW_MS, easing = LinearOutSlowInEasing)
                // Read without observation, so swiping does not recompose.
                Snapshot.withoutReadObservation { stash.side } != 0 -> tween(TAB_GONE_MS, easing = FastOutSlowInEasing)
                else -> tween(HIDE_MS, easing = LinearOutSlowInEasing)
            }
        },
        label = "popup there",
    ) { if (it == EnterExitState.Visible) 1f else 0f }
    val stillShown by rememberUpdatedState(shown)
    DisposableEffect(stash) { onDispose { if (!stillShown) stash.reset() } }
    val shape = remember(stash, there, inPlace) { PopupShape(stash, there, inPlace) }
    val tabThere by remember(stash) { derivedStateOf { stash.side != 0 || stash.tab > 0f } }
    val at by rememberUpdatedState(place)
    // Keep the tab's icon while it leaves, though it no longer counts among the several.
    val several = remember { BooleanArray(1) }
    if (shown) several[0] = place.several
    val named = animateFloatAsState(if (several[0]) 1f else 0f, tween(HUE_MS / 2), label = "popup icon")
    val mark = painterResource(icon)
    val sides = sideInsets
    val window = LocalConfiguration.current
    val free = window.screenWidthDp >= FREE_WIDTH
    // Opened in a window of another size: it takes its place before the first frame; later changes move it in layout.
    val laidHere = remember { BooleanArray(1) }
    SideEffect { if (!laidHere[0]) stash.fit(free, scope, smooth = false) }
    LaunchedEffect(stash, scope) {
        snapshotFlow { at.top() to at.bottom() - (at.bars() - stash.slot).coerceAtLeast(0f) }.collect { (from, to) ->
            stash.pageTop = from
            stash.pageBottom = to
            stash.reseat(scope, at.stashes)
        }
    }
    Layout(
        content = {
            // Bar and tab glass as one shape, with room for the tab on either side.
            Box(
                between
                    .graphicsLayer { alpha = if (hidden()) 0f else 1f }
                    .fading(there)
                    .glass(LocalGlass.current, shape, colors.glassControl)
                    .drawBehind {
                        val color = hue.value
                        val strength = if (color.alpha > 0f) veil(over(size.width - 2 * TAB_WIDTH.roundToPx())) else 0f
                        if (strength > 0f) drawOutline(shape.createOutline(size, layoutDirection, this), color, alpha = strength)
                    },
            )
            Box(
                between
                    .graphicsLayer {
                        val over = over(size.width)
                        alpha = if (hidden()) 0f else (1f - veil(over)) * there.value
                        val haze = haze(over)
                        renderEffect = if (haze > 0f && alpha > 0f) GlassState.effect(CONTENT_BLUR.toPx() * haze, 1f) else null
                    }
                    .stashDrag(stash, scope, { at.stashes }, own, tab = false) { pulls && stash.side == 0 && stash.dock == null }
                    .then(barModifier),
            ) { CompositionLocalProvider(LocalOwnDrags provides own, content = content) }
            if (tabThere) {
                Box(
                    between
                        // Exclude the tab from Android's back gesture.
                        .systemGestureExclusion()
                        .stashDrag(stash, scope, { at.stashes }, own, tab = true)
                        .semantics {
                            role = Role.Button
                            contentDescription = label
                            onClick {
                                stash.back(scope)
                                true
                            }
                        }
                        .drawBehind {
                            val shown = stash.tab * there.value
                            if (shown <= 0f) return@drawBehind
                            val right = stash.out > 0f
                            val half = 4.dp.toPx()
                            val tall = 10.dp.toPx()
                            val out = TAB_WIDTH.toPx() * (shown - 0.5f) - MARK_IN.toPx()
                            val cx = if (right) size.width - out else out
                            val cy = size.height / 2
                            val share = named.value
                            if (share > 0f) {
                                val side = MARK.toPx()
                                translate(cx - side / 2, cy - side / 2) {
                                    with(mark) { draw(Size(side, side), alpha = shown * share, colorFilter = ColorFilter.tint(colors.foreground)) }
                                }
                            }
                            if (share >= 1f) return@drawBehind
                            val way = if (right) 1f else -1f
                            val path = Path().apply {
                                moveTo(cx + half * way, cy - tall)
                                lineTo(cx - half * way, cy)
                                lineTo(cx + half * way, cy + tall)
                            }
                            drawPath(path, colors.foreground, alpha = shown * (1f - share), style = Stroke(3.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
                        },
                )
            }
        },
        // Tucked beside the system's bar at that side, not under it: nothing of the bar shows beyond its edge.
        modifier = Modifier.widthIn(max = most).fillMaxWidth().drawWithContent {
            val left = sides.getLeft(this, layoutDirection)
            val right = sides.getRight(this, layoutDirection)
            if (inPlace() || left + right == 0) return@drawWithContent drawContent()
            val screen = stash.screenHeight
            clipRect(if (left > 0) size.width - stash.travelLeft else -size.width, -screen, if (right > 0) stash.travelRight else 2 * size.width, screen) {
                this@drawWithContent.drawContent()
            }
        },
    ) { measurables, constraints ->
        val bar = measurables[1].measure(constraints.copy(minHeight = 0, maxHeight = Constraints.Infinity))
        val lap = TAB_WIDTH.roundToPx()
        val surface = measurables[0].measure(Constraints.fixed(bar.width + 2 * lap, bar.height))
        val edge = measurables.getOrNull(2)?.measure(Constraints.fixed(lap + TAB_TOUCH.roundToPx(), TAB_HEIGHT.roundToPx()))
        val whole = inPlace()
        val height = if (whole) bar.height + gap.roundToPx() else ((bar.height + gap.roundToPx()) * stash.room).roundToInt()
        layout(bar.width, height) {
            // The stash keeps its own place: nothing is written for a frame in place.
            if (whole) {
                surface.place(-lap, height - bar.height)
                bar.place(0, height - bar.height)
                return@layout
            }
            // Re-measured on every placement, since the place moves when bars below open; the tab stays put.
            val here = coordinates
            val place = here?.positionInRoot() ?: Offset.Zero
            val screen = here?.findRootCoordinates()?.size
            if (screen != null) {
                stash.travelRight = (screen.width - sides.getRight(this@Layout, layoutDirection) - place.x).coerceAtLeast(1f)
                stash.travelLeft = (place.x + bar.width - sides.getLeft(this@Layout, layoutDirection)).coerceAtLeast(1f)
                stash.screenHeight = screen.height.toFloat().coerceAtLeast(1f)
                stash.placeTop = place.y + height - bar.height
                stash.height = bar.height.toFloat()
                stash.gap = TAB_GAP.toPx()
                stash.tabHeight = TAB_HEIGHT.toPx()
                stash.dp = density
                stash.placeX = place.x
                stash.width = bar.width.toFloat()
                stash.areaLeft = sides.getLeft(this@Layout, layoutDirection) + ROOM_EDGE.toPx()
                stash.areaRight = screen.width - sides.getRight(this@Layout, layoutDirection) - ROOM_EDGE.toPx()
                stash.fit(free, scope, smooth = true)
                laidHere[0] = true
                stash.laid = true
                stash.keepDocked()
            }
            val x = stash.x.roundToInt()
            val y = if (stash.loose) (stash.top.roundToInt() - place.y).roundToInt() else height - bar.height + stash.top.roundToInt()
            surface.place(x - lap, y)
            bar.place(x, y)
            edge?.place(if (stash.out < 0f) x + bar.width else x - edge.width, y + (bar.height - edge.height) / 2)
        }
    }
}

private val CONTENT_BLUR = 12.dp

/** The bars' room ends this far from the window's sides, as their column does. */
private val ROOM_EDGE = 12.dp

/**
 * Window width, dp, from which bars may stand anywhere: Android's tablet width (600 dp), so tablets, unfolded foldables
 * and phones in landscape; a phone in portrait is narrower, and a bar there covers most of its width.
 */
private const val FREE_WIDTH = 600

/** A bar's width in a wide window: about a phone's, as its few values and buttons drift apart in a wider one. */
internal val POPUP_MOST = 440.dp

/** Hue strength over the edge and its transition time. */
private const val HUE_DARK = 0.26f
private const val HUE_LIGHT = 0.2f
private const val HUE_MS = 450

/** Fade in, fade out in place, and tab exit when closed while tucked. */
private const val SHOW_MS = 240
private const val HIDE_MS = 180
private const val TAB_GONE_MS = 300

/** Fades through a save layer: a graphics layer's alpha would clip at its bounds, and the tab may be taller. */
private fun Modifier.fading(there: State<Float>): Modifier = drawWithContent {
    val share = there.value
    if (share >= 1f) {
        drawContent()
        return@drawWithContent
    }
    if (share <= 0f) return@drawWithContent
    val past = TAB_HEIGHT.toPx()
    val canvas = drawContext.canvas
    canvas.saveLayer(Rect(0f, -past, size.width, size.height + past), Paint().apply { alpha = share })
    drawContent()
    canvas.restore()
}

/**
 * The bar and its tab as one outline, the tab centred on the return edge. A tab on a shorter bar grows to
 * its full height as it comes out; it is scaled by [there] when closing.
 */
private class PopupShape(private val stash: PopupStash, private val there: State<Float>, private val inPlace: () -> Boolean) : Shape {
    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline = with(density) {
        // Whole pixels, as in layout.
        val lap = TAB_WIDTH.roundToPx().toFloat()
        val bar = RoundRect(lap, 0f, size.width - lap, size.height, CornerRadius(CORNER.toPx()))
        val share = if (inPlace()) 0f else stash.tab * there.value
        val out = lap * share
        if (out < 0.5f) return Outline.Rounded(bar)
        val full = TAB_HEIGHT.toPx()
        val first = min(full, size.height)
        val tall = first + (full - first) * share
        val top = (size.height - tall) / 2
        // The tab's inner corners are hidden inside the bar.
        val inside = 2 * CORNER.toPx()
        val right = stash.out > 0f
        val from = if (right) lap - out else size.width - lap - inside
        val to = if (right) lap + inside else size.width - lap + out
        val path = Path().apply {
            op(
                Path().apply { addRoundRect(bar) },
                Path().apply { addRoundRect(RoundRect(from, top, to, top + tall, CornerRadius(TAB_CORNER.toPx()))) },
                PathOperation.Union,
            )
        }
        Outline.Generic(path)
    }
}

/**
 * Drag handling: any direction in a wide window ([PopupStash.free]), only sideways in a narrow one; a pull up the bar
 * gives to its own gesture while [pull] (its page opens). Once dragging it follows the finger on both axes; a tap on
 * the tab brings it back.
 */
private fun Modifier.stashDrag(stash: PopupStash, scope: CoroutineScope, others: () -> List<PopupStash>, own: OwnDrags, tab: Boolean, pull: () -> Boolean = { false }): Modifier = pointerInput(stash, scope, own, tab) {
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        // Children saw the touch first.
        if (!tab && own.taken) return@awaitEachGesture
        val caught = stash.moving && !tab
        if (caught) stash.grab()
        var over = Offset.Zero
        val began = if (caught || tab) {
            awaitTouchSlopOrCancellation(down.id) { change, by ->
                change.consume()
                over = by
            } != null
        } else {
            awaitMove(down.id, pull) { !stash.free }?.let { over = it } != null
        }
        if (!began) {
            val up = currentEvent.changes.firstOrNull { it.id == down.id }
            when {
                tab -> if (up != null && up.changedToUpIgnoreConsumed() && !up.isConsumed) stash.back(scope)
                caught -> stash.release(scope, Velocity.Zero, others())
            }
            return@awaitEachGesture
        }
        stash.grab()
        stash.drag(scope, over)
        var velocity = Velocity.Zero
        try {
            velocity = follow(down.id) { stash.drag(scope, it) }
        } finally {
            stash.release(scope, velocity, others())
        }
    }
}

/**
 * Distance past the touch slop, or null if the finger goes mostly up or down while [sideways], or up while [pull]
 * gives that to the bar's pull-up. Runs in the Initial pass, before the pull-up gesture, since a fast diagonal throw
 * passes both slops at once.
 */
private suspend fun AwaitPointerEventScope.awaitMove(id: androidx.compose.ui.input.pointer.PointerId, pull: () -> Boolean, sideways: () -> Boolean): Offset? {
    var way = Offset.Zero
    while (true) {
        val change = awaitPointerEvent(PointerEventPass.Initial).changes.firstOrNull { it.id == id } ?: return null
        if (change.changedToUpIgnoreConsumed() || change.isConsumed) return null
        way += change.positionChange()
        val far = way.getDistance()
        if (far < viewConfiguration.touchSlop) continue
        if (abs(way.x) <= abs(way.y) && (sideways() || way.y < 0f && pull())) return null
        change.consume()
        return way * (1f - viewConfiguration.touchSlop / far)
    }
}

/** Consumes moves in the Initial pass until the pointer lifts; returns the release velocity. */
private suspend fun AwaitPointerEventScope.follow(id: androidx.compose.ui.input.pointer.PointerId, onMove: (Offset) -> Unit): Velocity {
    // Sum deltas, not positions: the dragged node moves with the finger.
    val tracker = VelocityTracker()
    var way = Offset.Zero
    var moved = 0L
    while (true) {
        val change = awaitPointerEvent(PointerEventPass.Initial).changes.firstOrNull { it.id == id } ?: return Velocity.Zero
        val up = change.changedToUpIgnoreConsumed()
        val by = change.positionChangeIgnoreConsumed()
        change.consume()
        // The lift event is not tracked (it would slow the throw); a pause before lifting means no throw.
        if (up) return if (change.uptimeMillis - moved > STILL_MS) Velocity.Zero else tracker.calculateVelocity()
        way += by
        for (earlier in change.historical) tracker.addPosition(earlier.uptimeMillis, way + (earlier.position - change.position))
        tracker.addPosition(change.uptimeMillis, way)
        moved = change.uptimeMillis
        onMove(by)
    }
}

/** A pause this long before lifting cancels the throw. */
private const val STILL_MS = 60L
