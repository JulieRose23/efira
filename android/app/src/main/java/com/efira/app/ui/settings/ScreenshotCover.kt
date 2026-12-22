package com.efira.app.ui.settings

import android.app.Activity
import android.graphics.HardwareRenderer
import android.graphics.PixelFormat
import android.graphics.RenderEffect
import android.graphics.RenderNode
import android.graphics.Shader
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Choreographer
import android.view.Gravity
import android.view.Surface
import android.view.SurfaceControl
import android.view.View
import android.view.ViewTreeObserver
import android.view.WindowManager
import androidx.annotation.RequiresApi
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.shape.CornerBasedShape
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.ClipOp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.addOutline
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.invalidateDraw
import androidx.compose.ui.node.requireDensity
import androidx.compose.ui.node.requireGraphicsContext
import androidx.compose.ui.node.requireLayoutCoordinates
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.efira.app.R
import com.efira.app.ui.glass.GlassNode
import com.efira.app.ui.glass.GlassState
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.lsposed.hiddenapibypass.HiddenApiBypass
import java.lang.ref.WeakReference
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * Identities stay visible on screen but are covered in screenshots.
 *
 * Android reports a screenshot only after it is taken, so the app is drawn twice: its window, and a copy in a window
 * underneath with bars over identities ([CoveredIds]). The main window gets Android's skip-screenshot flag (used for
 * the rounded screen corners), so screenshots, recordings and the recents thumbnail get the copy.
 *
 * The copy replays the app's recording ([screenshotCover]) after each window frame and skips frames while the window
 * moves. Copy and flag are active only while identities are on the pages; identities are drawn only once the flag is
 * set ([CoveredIds.covered]), and the flag stays (a hole in a screenshot, without the copy) until they are gone.
 *
 * Neither starts while Android animates the window in, as it then moves the app's window layers itself; starting
 * mid-animation is the suspected cause of the window blinking on Android 15 (SM8550). Identities stay blank meanwhile
 * ([here]).
 *
 * Android's rotation animation is a screenshot turning on the screen itself, so it would show the bars there. While
 * the window is left out it asks for a seamless rotation ([turnsItself]), which takes none, and the pages come in by
 * themselves ([ScreenshotCoverNode.turn]). Android may refuse it (a navigation bar that stays at the bottom, as on
 * MIUI 12; a window over the app): its screenshot then shows for the rotation, bars and all.
 */
@RequiresApi(31)
internal class ScreenshotCover(private val activity: Activity) {
    private val decor: View get() = activity.window.decorView

    /** The launch animation's background. */
    val background: Color get() = Color(activity.getColor(R.color.app_background))
    private val handler = Handler(Looper.getMainLooper())
    private var node: ScreenshotCoverNode? = null
    private var started = false

    /** True once the window is visible and its enter animation is done. */
    private var here = false

    /** The window under the app's, holding the copy's layer and its renderer. */
    private var panel: View? = null
    private var panelReady = false

    /** The panel surface the copy's layer was attached to. */
    private var panelSurface = 0
    private var layer: SurfaceControl? = null
    private var surface: Surface? = null
    private var renderer: HardwareRenderer? = null
    private val picture = RenderNode("Efira covered")

    /** The bars over blurred pages, with the pages' blur. */
    private val softBars = RenderNode("Efira covers blurred")
    private var size = IntSize.Zero

    /** True once the copy is on its layer, so the window may be left out of screenshots. */
    private var up = false

    /** Surface ID of the app window left out of screenshots; -1 if none. */
    private var leftOut = -1

    /** Sequence number of the latest skip-screenshot change. */
    private var mark = 0

    /** When identities were last seen; the copy lingers so it doesn't flicker between pages. */
    private var seenAt = 0L
    private var drawing = false
    private var drawnAt = 0L

    /** Time of the window's last frame, and how many frames came in a row. */
    private var frameAt = 0L
    private var frames = 0

    /**
     * True when the last copy left out covers under panels assumed whole. [waitsFrom]: when a newer frame began waiting to
     * see whether that still holds.
     */
    private var settled = false
    private var waitsFrom = 0L

    /** How long identities have been blank while the window was drawn. */
    private var blankMs = 0L

    init {
        // Set before the first composition; text in any other window writes dashes.
        CoveredIds.window = decor
        CoveredIds.covered = false
    }

    private val onDraw = ViewTreeObserver.OnDrawListener { drawSoon() }
    private val redraw = Runnable { node?.let { if (it.isAttached) it.invalidateDraw() } }
    private val onChange: () -> Unit = { redraw.run() }
    private val arrive = Runnable {
        here = true
        CoverLog.add("here")
        redraw.run()
    }

    /**
     * Runs once the window is still (panels whole), two frames later for slow phones. Skipped while the window is
     * dirty: the copy shares its drawing, and whichever draws first consumes the change, leaving the window stale.
     */
    private val still: Runnable = Runnable {
        val at = frameAt
        afterFrames(2) {
            handler.post { if (started && frameAt == at && !decor.isDirty) safely { copy(panelsWhole = true) } }
        }
    }

    fun attach(node: ScreenshotCoverNode) {
        this.node = node
        current = WeakReference(this)
        CoveredIds.window = decor
        CoveredIds.onChange = onChange
    }

    fun detach(node: ScreenshotCoverNode) {
        if (this.node !== node) return
        this.node = null
        // If the app reopened before this window went away, these belong to the new one.
        if (CoveredIds.onChange === onChange) CoveredIds.onChange = null
        if (CoveredIds.window === decor) CoveredIds.window = null
        release("the pages are gone")
    }

    /** Called when the window becomes visible or starts to. */
    fun start() {
        if (started) return
        started = true
        CoverLog.add("start")
        // Android may never call [entered].
        handler.postDelayed(arrive, ARRIVE_MS)
        decor.viewTreeObserver.addOnDrawListener(onDraw)
        redraw.run()
    }

    /** Called when Android's enter animation of the window ends. */
    fun entered() {
        CoverLog.add("entered")
        if (!started || here) return
        handler.removeCallbacks(arrive)
        handler.postDelayed(arrive, ENTERED_MS)
    }

    /** Called when the window is hidden: its surface goes, and the copy with it. */
    fun stop() {
        if (!started) return
        started = false
        here = false
        handler.removeCallbacks(arrive)
        decor.viewTreeObserver.removeOnDrawListener(onDraw)
        // The window returns with a new surface.
        mark++
        // If the app already reopened, the new window owns the flag.
        if (CoveredIds.window === decor) CoveredIds.covered = false
        release("stop")
    }

    /** The display's rotation (Surface.ROTATION_*). */
    val rotation: Int get() = decor.display?.rotation ?: -1

    /** True while the window rotates without Android's animation. */
    var turnsItself = false
        private set

    private fun turnItself(on: Boolean) {
        if (turnsItself == on) return
        turnsItself = on
        val window = activity.window
        window.attributes = window.attributes.apply {
            // Not a jump cut: that one holds the screenshot until the window has redrawn.
            rotationAnimation = if (on) WindowManager.LayoutParams.ROTATION_ANIMATION_SEAMLESS else WindowManager.LayoutParams.ROTATION_ANIMATION_ROTATE
        }
    }

    /** Whether to record the window's frame for the copy: [identities] are on the pages, or were within [LINGER_MS]. */
    fun wants(identities: Boolean): Boolean {
        val now = SystemClock.uptimeMillis()
        if (identities) seenAt = now
        val wanted = started && now - seenAt <= LINGER_MS
        if (!wanted) {
            if (started && leftOut != -1) handler.post { if (started && node?.recording == null) leaveOut(false) }
        } else if (!identities) {
            again(LINGER_MS + 100)
        }
        return wanted
    }

    /** Redraws the window in [ms]; the copy follows its frame. */
    private fun again(ms: Long) {
        handler.removeCallbacks(redraw)
        handler.postDelayed(redraw, ms)
    }

    /** Draws the copy right after the window's frame, ahead of other messages. */
    private fun drawSoon() {
        if (drawing || node?.recording == null) return
        drawing = true
        handler.postAtFrontOfQueue {
            drawing = false
            if (started) safely { draw() }
        }
    }

    private inline fun safely(draw: () -> Unit) {
        if (HiddenIds.uncoverable) return
        runCatching(draw).onFailure {
            Log.e(TAG, "no copy for screenshots", it)
            // The flag is cleared once the identities are gone (dashes from now on).
            HiddenIds.uncoverable = true
            release("failed: $it")
        }
    }

    private fun draw() {
        val node = node?.takeIf { it.isAttached } ?: return
        val recording = node.recording ?: return
        val now = SystemClock.uptimeMillis()
        CoverLog.frame(now)
        if (!here) {
            frameAt = now
            return
        }
        if (CoveredIds.covered) {
            blankMs = 0
        } else {
            blankMs += min(now - frameAt, BLANK_STEP_MS)
            check(blankMs < BLANK_MS) { "it never came up" }
            again(BLANK_STEP_MS)
        }
        frames = if (now - frameAt < FRAME_GAP_MS) frames + 1 else 1
        frameAt = now
        // Each reading brings two frames; more means something is moving.
        val moving = frames > 2
        handler.removeCallbacks(still)
        val drawn = recording.size
        // A new size or panel surface would leave the copy's layer orphaned.
        if (layer != null && (drawn != size || panel?.let(::surfaceId) != panelSurface)) release("the window is $drawn, the panel's surface ${panel?.let(::surfaceId)}")
        if (layer == null && !build(drawn)) return
        if (up && (leftOut == -1 || leftOut != surfaceId(decor))) leaveOut(true)
        if (up && moving && now - drawnAt < COPY_MS) {
            handler.postDelayed(still, STILL_MS)
            return
        }
        // A new reading, or a panel starting to leave hidden identities: keep the last copy until it is clear which.
        if (up && settled && !moving && node.covers().hidden) {
            if (waitsFrom == 0L) waitsFrom = now
            if (now - waitsFrom < WAIT_MS) {
                handler.postDelayed(still, STILL_MS)
                return
            }
        }
        copy(panelsWhole = false)
    }

    /**
     * Copies the window's last frame with covers. [panelsWhole]: the window has been still, so no panel over an identity
     * is coming or going. Panels that say it themselves ([coversWhole]) need no still window.
     */
    private fun copy(panelsWhole: Boolean) {
        val node = node?.takeIf { it.isAttached } ?: return
        val recording = node.recording ?: return
        val renderer = renderer ?: return
        if (recording.size != size) return
        val drawn = size
        val found = node.covers()
        val covers = if (panelsWhole) found.inSight else found.all
        settled = panelsWhole && found.hidden
        if (!panelsWhole && found.hidden) handler.postDelayed(still, STILL_MS)
        waitsFrom = 0L
        drawnAt = SystemClock.uptimeMillis()
        CoverLog.copy(drawnAt)
        val canvas = picture.beginRecording(drawn.width, drawn.height)
        CanvasDrawScope().draw(node.requireDensity(), LayoutDirection.Ltr, Canvas(canvas), Size(drawn.width.toFloat(), drawn.height.toFloat())) {
            drawRect(background)
            drawLayer(recording)
            // The recording carries its own scale; the bars take the same.
            scale(node.scale) {
                val (soft, sharp) = covers.partition { it.blur > 0f }
                if (soft.isNotEmpty()) clipPath(found.over, ClipOp.Difference) { drawSoft(soft) }
                for (cover in sharp) drawBar(cover)
            }
        }
        picture.endRecording()
        renderer.setContentRoot(picture)
        val request = renderer.createRenderRequest().setVsyncTime(System.nanoTime())
        if (!up) {
            request.setFrameCommitCallback({ handler.post(it) }) {
                // Shown on its layer a frame or two later; screenshots have a hole until then.
                afterFrames(2) {
                    if (this.renderer === renderer && !up) {
                        up = true
                        leaveOut(true)
                    }
                }
            }
        }
        request.syncAndDraw()
    }

    private fun DrawScope.drawBar(cover: Cover, wider: Float = 0f) {
        val place = cover.place.inflate(wider)
        drawRoundRect(cover.color, place.topLeft, place.size, CornerRadius(min(cover.place.height / 2, 5.dp.toPx()) + wider))
    }

    /**
     * Bars blurred as the pages under them. A blurred bar is thin at its edges and would let the identity through, so it
     * is drawn wider, with the plain bar on top: at 1.5 sigma that one's edge differs by 7 %, too little to see.
     */
    private fun DrawScope.drawSoft(bars: List<Cover>) {
        val radius = bars.maxOf { it.blur }
        // Android's sigma for a blur radius.
        val sigma = radius * 0.57735f + 0.5f
        val wider = sigma * 1.5f
        val room = wider + sigma * 3
        val left = floor(max(bars.minOf { it.place.left } - room, -room))
        val top = floor(max(bars.minOf { it.place.top } - room, -room))
        val right = ceil(min(bars.maxOf { it.place.right }, size.width) + room)
        val bottom = ceil(min(bars.maxOf { it.place.bottom }, size.height) + room)
        if (right <= left || bottom <= top) return
        val width = (right - left).toInt()
        val height = (bottom - top).toInt()
        softBars.setPosition(0, 0, width, height)
        softBars.setRenderEffect(RenderEffect.createBlurEffect(radius, radius, Shader.TileMode.DECAL))
        val canvas = softBars.beginRecording(width, height)
        CanvasDrawScope().draw(this, layoutDirection, Canvas(canvas), Size(width.toFloat(), height.toFloat())) {
            translate(-left, -top) { for (bar in bars) drawBar(bar, wider) }
        }
        softBars.endRecording()
        translate(left, top) { drawContext.canvas.nativeCanvas.drawRenderNode(softBars) }
        for (bar in bars) drawBar(bar)
    }

    private fun afterFrames(count: Int, then: () -> Unit) {
        Choreographer.getInstance().postFrameCallback { if (count <= 1) then() else afterFrames(count - 1, then) }
    }

    /** Creates the copy's window and layer. False if not ready yet; the window's next frame retries. */
    private fun build(drawn: IntSize): Boolean {
        val panel = panel ?: addPanel() ?: return false
        if (!panelReady) return false
        val control = SurfaceControl.Builder().setName("Efira covered").setBufferSize(drawn.width, drawn.height)
            .setFormat(PixelFormat.RGBA_8888).setOpaque(true).build()
        val transaction = panel.rootSurfaceControl?.buildReparentTransaction(control)
        if (transaction == null) {
            control.release()
            return false
        }
        // Aligned to the app's window, wherever Android placed the panel.
        val own = IntArray(2).also(decor::getLocationOnScreen)
        val at = IntArray(2).also(panel::getLocationOnScreen)
        transaction.setLayer(control, 1).setVisibility(control, true)
        if (Build.VERSION.SDK_INT >= 33) transaction.setPosition(control, (own[0] - at[0]).toFloat(), (own[1] - at[1]).toFloat())
        transaction.apply()
        val target = Surface(control)
        val density = activity.resources.displayMetrics.density
        renderer = HardwareRenderer().apply {
            setName("Efira covered")
            setSurface(target)
            setOpaque(true)
            // Same light source as the window's own shadows (Android defaults).
            setLightSourceGeometry(drawn.width / 2f, 0f, 500 * density, 800 * density)
            setLightSourceAlpha(0.039f, 0.19f)
            start()
        }
        picture.setPosition(0, 0, drawn.width, drawn.height)
        layer = control
        surface = target
        size = drawn
        panelSurface = surfaceId(panel)
        CoverLog.add("up, ${drawn.width} × ${drawn.height}, on the panel's surface $panelSurface")
        return true
    }

    /** Adds a window under the main one, same size, that takes no touches. */
    private fun addPanel(): View? {
        val token = decor.windowToken ?: return null
        val view = View(activity)
        view.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_MEDIA,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.OPAQUE,
        )
        params.token = token
        params.gravity = Gravity.TOP or Gravity.START
        params.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        params.fitInsetsTypes = 0
        params.title = "Efira covered"
        activity.windowManager.addView(view, params)
        panel = view
        view.viewTreeObserver.addOnPreDrawListener(object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                view.viewTreeObserver.removeOnPreDrawListener(this)
                // Surface ready; the window's next frame gets the copy.
                if (panel === view) {
                    panelReady = true
                    handler.post(redraw)
                }
                return true
            }
        })
        return view
    }

    /** Leaves the app's window out of screenshots, so they show the copy underneath; or undoes it. */
    private fun leaveOut(on: Boolean) {
        val turn = ++mark
        if (!on) {
            CoveredIds.covered = false
            settled = false
        }
        turnItself(on)
        val control = surfaceOf(decor)
        if (control == null || !control.isValid) {
            if (!on) leftOut = -1
            return
        }
        CoverLog.add("the window's surface ${surfaceId(decor)} ${if (on) "left out" else "as ever"}")
        val done = {
            if (turn == mark && !CoveredIds.covered) {
                CoverLog.add("identities shown")
                CoveredIds.covered = true
            }
        }
        SurfaceControl.Transaction().use {
            skip!!.invoke(it, control, on)
            // The listener is API 33; on 31–32 its lambda class does not even load, so only the fallback below runs there.
            if (on && Build.VERSION.SDK_INT >= 33) it.addTransactionCommittedListener(activity.mainExecutor) { done() }
            it.apply()
        }
        // Fallback if Android never reports the commit: 30 frames is well past it.
        if (on) afterFrames(30, done)
        leftOut = if (on) surfaceId(decor) else -1
    }

    /** Takes the copy down. The window stays flagged, as identities may still be on it. */
    private fun release(why: String) {
        if (layer != null || panel != null) CoverLog.add("down: $why")
        up = false
        settled = false
        handler.removeCallbacks(redraw)
        handler.removeCallbacks(still)
        // Emptied first: a destroyed renderer takes its content with it, and the window still draws that content.
        renderer?.let {
            it.setContentRoot(null)
            it.createRenderRequest().syncAndDraw()
            it.stop()
            it.destroy()
        }
        renderer = null
        layer?.let { control ->
            SurfaceControl.Transaction().use { it.reparent(control, null).apply() }
            surface?.release()
            control.release()
        }
        layer = null
        surface = null
        panel?.let { runCatching { activity.windowManager.removeViewImmediate(it) } }
        panel = null
        panelReady = false
        panelSurface = 0
    }

    /** The current surface of [view]'s window; it may change over time. */
    private fun surfaceOf(view: View): SurfaceControl? = viewRoot!!.invoke(view)?.let { rootSurface!!.invoke(it) as? SurfaceControl }

    private fun surfaceId(view: View): Int = surfaceOf(view)?.let { layerId?.invoke(it) as? Int } ?: 0

    private fun state(): String = buildString {
        append("Started: ").append(started).append(", here: ").append(here).append(", up: ").append(up).append('\n')
        append("Window's surface: ").append(runCatching { surfaceId(decor) }.getOrNull()).append(", left out: ").append(leftOut).append('\n')
        append("Panel's surface: ").append(panel?.let { runCatching { surfaceId(it) }.getOrNull() }).append(", the copy's put on: ").append(panelSurface).append(", size ").append(size).append('\n')
        append("Frames one after another: ").append(frames).append(", settled: ").append(settled).append(", blank: ").append(blankMs).append(" ms\n")
    }

    companion object {
        private const val TAG = "EfiraCover"

        /** The last app window with covers, for [report]. */
        private var current: WeakReference<ScreenshotCover>? = null

        /** Bars a screenshot would have now, for the app's own shutter (ui/shot); see [ScreenshotCoverNode.covers]. */
        internal fun barsInWindow(counts: (LayoutCoordinates) -> Boolean): List<Cover> {
            val node = current?.get()?.node?.takeIf { it.isAttached } ?: return emptyList()
            val origin = node.requireLayoutCoordinates().boundsInWindow(clipBounds = false).topLeft
            return node.covers(counts).inSight.map { it.copy(place = it.place.translate(origin)) }
        }

        /** State and history of the covers in this run, for the debug archive. */
        fun report(): String = buildString {
            append("In screenshots: ").append(HiddenIds.inScreenshots).append(", supported: ").append(supported).append(", failed: ").append(HiddenIds.uncoverable).append('\n')
            append("Identities on the pages: ").append(CoveredIds.spots.size).append(", shown: ").append(CoveredIds.covered).append('\n')
            append(current?.get()?.state() ?: "No window\n")
            append(CoverLog.text())
        }

        /** Longest wait for the enter animation, in case Android never reports its end. */
        private const val ARRIVE_MS = 1_500L

        /** Delay after [entered] while Android restores its windows' layers. */
        private const val ENTERED_MS = 50L

        /** How long the copy stays after the last identity left the pages. */
        private const val LINGER_MS = 3_000L

        /** Frames closer than this count as consecutive. */
        private const val FRAME_GAP_MS = 100L

        /** Copy frame interval while the window moves. */
        private const val COPY_MS = 30L

        /** Longest identities may stay blank (checked every [BLANK_STEP_MS]) before the copy counts as failed. */
        private const val BLANK_MS = 5_000L
        private const val BLANK_STEP_MS = 100L

        /** The window counts as still after this long without a frame. */
        private const val STILL_MS = 250L

        /** Longest the copy waits for the window to settle or move. */
        private const val WAIT_MS = 500L

        /** Hidden Android APIs (skip-screenshot flag, a window's layer); null on phones without them. */
        private val skip by lazy {
            if (Build.VERSION.SDK_INT < 31) return@lazy null
            runCatching {
                HiddenApiBypass.setHiddenApiExemptions("L")
                // If missing, the phone is not [supported].
                //noinspection BlockedPrivateApi
                SurfaceControl.Transaction::class.java.getDeclaredMethod("setSkipScreenshot", SurfaceControl::class.java, Boolean::class.javaPrimitiveType)
            }.getOrNull()
        }
        private val viewRoot by lazy { runCatching { View::class.java.getDeclaredMethod("getViewRootImpl") }.getOrNull() }
        // Reached through HiddenApiBypass, like [skip].
        //noinspection BlockedPrivateApi
        private val rootSurface by lazy { runCatching { Class.forName("android.view.ViewRootImpl").getDeclaredMethod("getSurfaceControl") }.getOrNull() }
        private val layerId by lazy { runCatching { SurfaceControl::class.java.getDeclaredMethod("getLayerId") }.getOrNull() }

        /** Android 12+ with the hidden APIs present. */
        val supported: Boolean by lazy { skip != null && viewRoot != null && rootSurface != null }
    }
}

/**
 * Records everything the app draws, for the copy screenshots get while identities are on the pages
 * ([ScreenshotCover]). [behind]: how much of the pages the launch animation hides, 1 for all.
 */
internal fun Modifier.screenshotCover(cover: ScreenshotCover, behind: () -> Float): Modifier = this then ScreenshotCoverElement(cover, behind)

private data class ScreenshotCoverElement(val cover: ScreenshotCover, val behind: () -> Float) : ModifierNodeElement<ScreenshotCoverNode>() {
    override fun create() = ScreenshotCoverNode(cover, behind)

    override fun update(node: ScreenshotCoverNode) {
        node.behind = behind
        node.invalidateDraw()
    }

    override fun InspectorInfo.inspectableProperties() {
        name = "screenshotCover"
    }
}

/** A bar over an identity, in the app's drawing coordinates. [blur]: radius of the blur the identity is under, px. */
internal data class Cover(val place: Rect, val color: Color, val blur: Float = 0f)

/**
 * Covers for [all] identities but those under a surely opaque panel ([coversWhole]), and for the parts [inSight] (not
 * under any panel). [over]: the opaque panels above the blurred pages, whose bars must not blur onto them.
 */
internal class Covers(val all: List<Cover>, val inSight: List<Cover>, val over: Path = Path()) {
    /** True if some identity is under a panel that may still be coming or going. */
    val hidden: Boolean = all != inSight
}

@RequiresApi(31)
internal class ScreenshotCoverNode(private val cover: ScreenshotCover, var behind: () -> Float) : Modifier.Node(), DrawModifierNode {
    /** The app's last drawing; null while no copy is wanted. */
    var recording: GraphicsLayer? = null
        private set

    /** The display's rotation at the last frame; -1 before the first. */
    private var rotation = -1

    /** The pages coming in after a rotation: how far, 1 when there. */
    private var come = 1f
    private var turning: Job? = null

    /** The pages' scale on the window while they come in. */
    val scale: Float get() = TURN_SCALE + (1f - TURN_SCALE) * come

    override fun onAttach() = cover.attach(this)

    override fun onDetach() {
        cover.detach(this)
        turning?.cancel()
        come = 1f
        rotation = -1
        drop()
    }

    /** Starts the pages' entrance when the display has turned without Android's animation. Their first frame is empty. */
    private fun turn() {
        val now = cover.rotation
        val turned = rotation != -1 && now != -1 && now != rotation
        if (now != -1) rotation = now
        if (!turned || !cover.turnsItself) return
        come = 0f
        turning?.cancel()
        turning = coroutineScope.launch {
            animate(0f, 1f, animationSpec = tween(TURN_MS, easing = LinearOutSlowInEasing)) { value, _ ->
                come = value
                invalidateDraw()
            }
        }
    }

    private fun drop() {
        recording?.let { requireGraphicsContext().releaseGraphicsLayer(it) }
        recording = null
    }

    override fun ContentDrawScope.draw() {
        turn()
        if (!cover.wants(CoveredIds.spots.isNotEmpty())) {
            drawContent()
            drop()
            return
        }
        val layer = recording ?: requireGraphicsContext().createGraphicsLayer().also { recording = it }
        layer.record(IntSize(ceil(size.width).toInt(), ceil(size.height).toInt())) { this@draw.drawContent() }
        layer.alpha = come
        layer.scaleX = scale
        layer.scaleY = scale
        if (come < 1f) drawRect(cover.background)
        drawLayer(layer)
    }

    /**
     * A bar over each identity. One under a whole blurring glass panel needs none; a fading panel or the fading launch
     * animation shows it through, so bars blend from the launch background. On fading pages ([coversFade], [turn]) they
     * blend into the pages' background, opaque all the way: a fading bar would let the text through. [counts]: panels
     * that hide content (all, except the floating bar for the app's own shutter).
     */
    fun covers(counts: (LayoutCoordinates) -> Boolean = { true }): Covers {
        val behind = behind()
        if (CoveredIds.spots.isEmpty() || behind >= 1f) return Covers(emptyList(), emptyList())
        val density = requireDensity()
        val side = with(density) { COVER_SIDE.toPx() }
        val origin = requireLayoutCoordinates().boundsInWindow(clipBounds = false).topLeft
        val sets = CoveredIds.glass.map { state -> state to state.nodes.filter { it.isAttached }.map { Panel(it, density) }.filter { counts(it.coordinates) } }
        val all = ArrayList<Cover>()
        val inSight = ArrayList<Cover>()
        for (spot in CoveredIds.spots) {
            if (!spot.isAttached) continue
            val standing = spot.standing()
            val own = Color.Black.copy(alpha = standing.shade).compositeOver(lerp(spot.background, spot.color, standing.opacity * come))
            val color = if (behind > 0f) lerp(own, cover.background, behind) else own
            val blur = if (standing.blur > BLUR_LEAST) standing.blur else 0f
            val above = above(spot, sets)
            spot.forEach { seen ->
                val whole = Rect(seen.left - side, seen.top, seen.right + side, seen.bottom)
                var sure: Rect? = whole
                var rest: Rect? = whole
                for (panel in above) {
                    // A bar partly under an opaque panel outside its blur keeps its size: [Covers.over] cuts it once blurred.
                    val cut = blur > 0f && panel.standing.whole && !panel.standing.blurs
                    if (panel.standing.whole) sure = sure?.let { if (cut && panel.over(it) != null) it else panel.over(it) }
                    rest = rest?.let { if (cut && panel.over(it) != null) it else panel.over(it) }
                }
                sure?.let { all += Cover(it.translate(-origin.x, -origin.y), color, blur) }
                rest?.let { inSight += Cover(it.translate(-origin.x, -origin.y), color, blur) }
            }
        }
        val over = Path()
        if (all.any { it.blur > 0f }) for ((_, panels) in sets) for (panel in panels) {
            if (panel.standing.whole && !panel.standing.blurs) over.addPath(panel.outline(), -origin)
        }
        return Covers(all, inSight, over)
    }

    /**
     * The panels above the identity. Beneath it are the ones it sits on and those before them, and all that its own
     * panel blurs through (Settings under a sheet).
     */
    private fun above(spot: IdSpotsNode, sets: List<Pair<GlassState, List<Panel>>>): List<Panel> {
        val beneath = HashSet<GlassState>()
        val above = sets.map { (state, panels) ->
            val own = panels.indexOfLast { spot.isOn(it.coordinates) }
            if (own >= 0) generateSequence(state.base) { it.base }.forEach { beneath += it }
            state to panels.subList(own + 1, panels.size)
        }
        return above.flatMap { (state, panels) -> if (state in beneath) emptyList() else panels }
    }
}

/** Time and starting scale of the pages' entrance after a rotation ([ScreenshotCoverNode.turn]). */
private const val TURN_MS = 260
private const val TURN_SCALE = 0.95f

/** Blur radius, px, below which bars stay sharp, as the pages do. */
private const val BLUR_LEAST = 0.5f

/** Whether the text lies inside the node with these [coordinates]. */
private fun IdSpotsNode.isOn(coordinates: LayoutCoordinates): Boolean {
    var at: LayoutCoordinates? = this.coordinates
    while (at != null) {
        if (at === coordinates) return true
        at = at.parentCoordinates
    }
    return false
}

/** A glass panel: the area it surely covers, regardless of its corners. */
private class Panel(node: GlassNode, private val density: Density) {
    val coordinates: LayoutCoordinates = node.requireLayoutCoordinates()
    val standing: Standing = node.standing()
    private val shape = node.shape
    private val bounds = coordinates.boundsInWindow()
    private val corner = when (val shape = shape) {
        RectangleShape -> 0f
        is CornerBasedShape -> with(shape) { max(max(topStart.toPx(bounds.size, density), topEnd.toPx(bounds.size, density)), max(bottomStart.toPx(bounds.size, density), bottomEnd.toPx(bounds.size, density))) }
        else -> min(bounds.width, bounds.height) / 2
    }

    /** The panel's outline on the window. */
    fun outline(): Path = Path().apply {
        addOutline(shape.createOutline(bounds.size, LayoutDirection.Ltr, density))
        translate(bounds.topLeft)
    }

    /** The part of [spot] visible past the panel; null if none. */
    fun over(spot: Rect): Rect? {
        if (bounds.width <= 0f || bounds.height <= 0f || !bounds.overlaps(spot)) return spot
        val tall = Rect(bounds.left + corner, bounds.top, bounds.right - corner, bounds.bottom)
        val wide = Rect(bounds.left, bounds.top + corner, bounds.right, bounds.bottom - corner)
        return spot.without(tall)?.without(wide)
    }
}

/** This rectangle minus what [other] cuts off one of its sides; null if nothing is left. */
internal fun Rect.without(other: Rect): Rect? {
    if (other.width <= 0f || other.height <= 0f || !overlaps(other)) return this
    val across = other.left <= left && other.right >= right
    val down = other.top <= top && other.bottom >= bottom
    return when {
        across && down -> null
        across && other.top <= top -> copy(top = other.bottom)
        across && other.bottom >= bottom -> copy(bottom = other.top)
        down && other.left <= left -> copy(left = other.right)
        down && other.right >= right -> copy(right = other.left)
        else -> this
    }
}
