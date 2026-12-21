package com.efira.app.ui.shot

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.os.Build
import android.util.Log
import android.widget.Toast
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Stable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.GraphicsLayerScope
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.GlobalPositionAwareModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.invalidateDraw
import androidx.compose.ui.node.requireGraphicsContext
import androidx.compose.ui.node.requireLayoutCoordinates
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.core.app.ActivityCompat
import androidx.core.content.FileProvider
import com.efira.app.R
import com.efira.app.core.Settings
import com.efira.app.ui.glass.GlassState
import com.efira.app.ui.settings.HiddenIds
import com.efira.app.ui.settings.ScreenshotCover
import java.io.ByteArrayOutputStream
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.coroutines.resume
import kotlin.math.ceil
import kotlin.math.min
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The app's own screenshots ([ShutterButton]). The pages (modem page, map, Settings) are recorded ([shotSource]) in the
 * frame after the tap and rendered off screen, without the floating bar, the shutter and the system bar insets. Content
 * drawn otherwise in a shot ([shotHidden]) changes for one frame ([asShot]) under a [still] of the screen as it was, so
 * nothing on screen blinks or moves. Identities hidden only in screenshots ([HiddenIds.inScreenshots]) get the same
 * bars as in Android's ([ScreenshotCover]). Saved at once to Pictures › Efira ([ShotStore]); with full page by default,
 * a longer page is captured ([fullPage]) as soon as the shot lands, under the still.
 */
@Stable
class Shutter internal constructor(private val context: Context, private val scope: CoroutineScope, internal val settings: Settings) {
    internal var source: ShotSourceNode? = null

    /** Shots on screen, newest last. */
    internal val shots = mutableStateListOf<Shot>()

    /** True while a shot is being taken. */
    internal var busy by mutableStateOf(false)
        private set

    /** Shutter flash opacity, 0 for none. */
    internal val flash = Animatable(0f)

    /** Offset of the screen under a landing shot ([underShot]): 1 as the shot leaves, 0 settled. */
    internal val lift = Animatable(0f)

    /** True during full-page capture; floating content is left out ([ShotSource]). */
    internal var longTaking by mutableStateOf(false)
        private set

    /** Whether the pages look dark (a light map in a dark theme), for the caption; null: theme. */
    var pagesDark: (() -> Boolean)? = null

    /**
     * The pages as they were before the shot's frame, drawn over the live ones while they draw as in a shot and during
     * an automatic full-page capture ([ShotSourceNode]).
     */
    internal var still by mutableStateOf<ImageBitmap?>(null)
        private set

    /** Opacity of [still]. */
    internal val stillShown = Animatable(1f)

    /** True while the floating bar blurs [still] ([stillGlass]): only during a full-page capture. */
    internal var stillUnderBar by mutableStateOf(false)
        private set

    /** True in the frame a shot is taken of: [shotHidden] content is left out. Read in layout and draw only. */
    internal var asShot by mutableStateOf(false)
        private set

    /** With [asShot]: the pop-ups drawn as on screen, for the shot's version with them ([Shot.popups]). */
    internal var popupsAsShown by mutableStateOf(false)
        private set

    /** Attached nodes drawn otherwise in a shot ([shotHidden]); without any, a shot is a single frame. */
    internal var changing = 0

    /** Moments of the replay bars on the pages ([ShotMomentSource]), the latest last. */
    internal val moments = ArrayList<() -> ShotMoment?>()

    /** Kinds of the pop-ups on the pages ([shotPopup]), one per bar. */
    internal val popups = ArrayList<ShotPopup>()

    /** Bottom system bar inset left out of the shot being taken, px; set before [asShot]. */
    internal var cutBottom = 0

    /** The pop-up column ([popupColumn]); asked for its place when needed, as it moves in a shot ([shotDrop]). */
    internal var popupsAt: LayoutCoordinates? = null

    /** Number of shots taken; drives the shutter's squeeze. */
    internal var taken by mutableIntStateOf(0)
        private set

    /** Takes the pages now. [top], [bottom]: system bar insets to leave out, px. [theme]: dark, for the caption. */
    fun take(top: Int, bottom: Int, theme: Boolean, activity: Activity?) {
        if (busy || longTaking || stillUnderBar) return
        val dark = pagesDark?.invoke() ?: theme
        val node = source?.takeIf { it.isAttached } ?: return
        busy = true
        cutBottom = bottom
        scope.launch {
            // If a full page follows, it removes the still when done.
            var long = false
            val frames = shotFrames(Density(context))
            try {
                // No frame comes if the app went out of sight: no shot.
                val shown = withTimeoutOrNull(RECORD_WAIT_MS) { node.record() } ?: return@launch
                taken++
                val density = context.resources.displayMetrics.density
                val page: Bitmap
                // The shot with the pop-ups as on screen, when the settings leave some out (Shot.popups).
                var popupPage: Bitmap? = null
                // The frame as shown, if the screen has no still yet.
                var plainFrame: Bitmap? = null
                if (changing > 0) {
                    // The screen keeps this frame while the pages draw as in a shot.
                    val first = withTimeoutOrNull(RECORD_WAIT_MS) { frames.read(shown) } ?: return@launch
                    val copy = withContext(Dispatchers.Default) { first.copy(Bitmap.Config.ARGB_8888, false).also { it.prepareToDraw() } }
                    showStill(copy.asImageBitmap())
                    asShot = true
                    page = takeFrame(node, frames, top, bottom, density) ?: return@launch
                    if (popups.any { settings.hidesInShot(it) }) {
                        popupsAsShown = true
                        popupPage = takeFrame(node, frames, top, bottom, density)
                        popupsAsShown = false
                    }
                } else {
                    val drawn = withTimeoutOrNull(RECORD_WAIT_MS) { frames.read(shown) } ?: return@launch
                    plainFrame = drawn
                    page = withContext(Dispatchers.Default) { cut(drawn, top, bottom, covers(node), density) }
                }
                asShot = false
                val origin = node.origin
                // A replay bar left out: the caption names its moment.
                val moment = if (settings.hidesInShot(ShotPopup.REPLAY)) moments.lastOrNull()?.invoke() else null
                // The scrollable, if the page extends past the screen (enables full page).
                val scroll = runCatching { node.pageScroll() }.onFailure { Log.w(TAG, "no page scroll", it) }.getOrNull()
                // Or one that fits: trimmed, its full page is the screen without the blank below the content.
                val fits = scroll == null && settings.screenshotTrim.value && runCatching { node.pageFits() }.onFailure { Log.w(TAG, "no page scroll", it) }.getOrDefault(false)
                val at = System.currentTimeMillis()
                val strip = withContext(Dispatchers.Default) { ShotCaption.draw(context, page.width, dark, at, moment).also { it.prepareToDraw() } }
                val frame = Rect(origin.x, origin.y + top, origin.x + page.width, origin.y + top + page.height)
                val shot = Shot(page.asImageBitmap(), frame, at, dark, top, bottom, scroll?.id)
                shot.caption = strip.asImageBitmap()
                shot.captioned = settings.screenshotCaption.value
                popupPage?.let { shot.popupScreen = it.asImageBitmap() }
                if (fits) shot.long = withContext(Dispatchers.Default) { footless(shot.screen, footMargin()) }
                if (fits) shot.popupLong = shot.popupScreen?.let { withContext(Dispatchers.Default) { footless(it, footMargin()) } }
                val wholePage = settings.screenshotFullPage.value && shot.scrollId != null
                // The full page captures under a still of the screen as it is.
                if (wholePage && plainFrame != null) showStill(withContext(Dispatchers.Default) { plainFrame.copy(Bitmap.Config.ARGB_8888, false).also { it.prepareToDraw() } }.asImageBitmap())
                for (older in shots) older.leave()
                shots += shot
                // The flash covers the swap to the shot; softer in the dark.
                launch {
                    flash.snapTo(if (dark) FLASH_DARK else FLASH)
                    flash.animateTo(0f, tween(FLASH_MS, delayMillis = FLASH_HOLD_MS, easing = FastOutSlowInEasing))
                }
                if (!ShotStore.canSave(context) && activity != null) {
                    ActivityCompat.requestPermissions(activity, arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE), 0)
                }
                // Full page at once, so the gallery never gets the screen-only version.
                if (wholePage) {
                    long = true
                    startLong(shot, auto = true)
                } else if (shot.long != null) fullOnLanding(shot)
                else write(shot)
            } catch (stopped: CancellationException) {
                throw stopped
            } catch (failure: Throwable) {
                Log.e(TAG, "no screenshot", failure)
                Toast.makeText(context, R.string.shot_failed, Toast.LENGTH_SHORT).show()
            } finally {
                frames.close()
                asShot = false
                popupsAsShown = false
                busy = false
                // Under the landing shot, whose screen shows the same pages.
                if (!long) scope.launch { dropStill() }
            }
        }
    }

    /**
     * The pages as the next frame draws them, without the system bar strips [top] and [bottom], with bars over the
     * identities in that frame's layout; null if no frame comes.
     */
    private suspend fun takeFrame(node: ShotSourceNode, frames: ShotFrames, top: Int, bottom: Int, density: Float): Bitmap? {
        // What stands over the pop-ups follows their height in the shot a frame later.
        if (popups.isNotEmpty()) repeat(2) { withFrameNanos {} }
        val layer = withTimeoutOrNull(RECORD_WAIT_MS) { node.record() } ?: return null
        // Read at once: nested layers may draw again in the next frames.
        val drawn = withTimeoutOrNull(RECORD_WAIT_MS) { frames.read(layer) } ?: return null
        val bars = covers(node)
        return withContext(Dispatchers.Default) { cut(drawn, top, bottom, bars, density) }
    }

    /** Bars over visible identities, including those under the floating bar, which is not in the shot. */
    private fun covers(node: ShotSourceNode): List<Bar> {
        if (Build.VERSION.SDK_INT < 31 || !ScreenshotCover.supported || !HiddenIds.inScreenshots || HiddenIds.uncoverable) return emptyList()
        val origin = node.origin
        return ScreenshotCover.barsInWindow { node.holds(it) }.map { Bar(it.place.translate(-origin.x, -origin.y), it.color.toArgb()) }
    }

    /** Shows the [shot] with or without the pop-ups the settings leave out, and rewrites it; only this shot. */
    internal fun popups(shot: Shot, on: Boolean) {
        shot.popups = on
        shot.rows = null
        write(shot)
    }

    /** Shows [picture] over the live pages, at once. */
    private suspend fun showStill(picture: ImageBitmap) {
        stillShown.snapTo(1f)
        still = picture
    }

    /** Fades the still out, once the pages draw as on screen again. */
    private suspend fun dropStill() {
        if (still == null) return
        withFrameNanos {}
        stillShown.animateTo(0f, tween(STILL_OUT_MS))
        still = null
        stillUnderBar = false
    }

    /** Toggles full page vs screen; the full page is captured the first time, under the preview ([wholePage]). */
    internal fun fullPage(shot: Shot, on: Boolean) {
        if (!on) {
            shot.longJob?.cancel()
            shot.full = false
            write(shot)
            return
        }
        if (shot.long != null) {
            shot.full = true
            write(shot)
            return
        }
        if (shot.taking || shot.scrollId == null || busy || longTaking) return
        startLong(shot, auto = false)
    }

    /** Switches a page that fits to its trimmed full page ([footless]) once the shot has landed, then saves. */
    private fun fullOnLanding(shot: Shot) {
        shot.longJob = scope.launch {
            try {
                withTimeoutOrNull(LAND_WAIT_MS) { snapshotFlow { shot.landed }.first { it } }
                shot.full = true
            } finally {
                if (!shot.deleted) write(shot)
            }
        }
    }

    /** Captures the full page, then saves the shot. [auto]: right after the shot, under the [still] it has set. */
    private fun startLong(shot: Shot, auto: Boolean) {
        shot.taking = true
        if (auto) stillUnderBar = true
        shot.longJob = scope.launch {
            try {
                if (auto) {
                    // Let the shot land first, so the capture doesn't make the landing stutter.
                    withTimeoutOrNull(LAND_WAIT_MS) { snapshotFlow { shot.landed }.first { it } }
                }
                shot.long = takeLong(shot)
                shot.full = true
            } catch (stopped: CancellationException) {
                throw stopped
            } catch (failure: Throwable) {
                Log.e(TAG, "no full page", failure)
                Toast.makeText(context, context.getString(R.string.shot_long_failed, failure.message ?: failure.javaClass.simpleName), Toast.LENGTH_SHORT).show()
            } finally {
                shot.taking = false
                if (!shot.deleted) write(shot)
                // Page back in place: fade the still out.
                if (auto) scope.launch { dropStill() }
            }
        }
    }

    /** Stops a full-page capture when the preview closes; the page returns to where it was. */
    internal fun stopLong(shot: Shot) {
        if (shot.taking) shot.longJob?.cancel()
    }

    private suspend fun takeLong(shot: Shot): LongPage {
        val node = source?.takeIf { it.isAttached } ?: error(context.getString(R.string.shot_long_gone))
        longTaking = true
        cutBottom = shot.bottom
        // Frames read without RenderThread readback (ShotFrames).
        val frames = shotFrames(Density(context))
        try {
            // Give the pages a frame or two to drop floating content.
            repeat(2) { withFrameNanos {} }
            val scroll = node.pageScroll(shot.scrollId) ?: error(context.getString(R.string.shot_long_gone))
            val margin = footMargin().takeIf { settings.screenshotTrim.value }
            val covered = with(Density(context)) { COVERED_TOP.roundToPx() }
            val record: suspend () -> Bitmap = {
                val layer = withTimeoutOrNull(RECORD_WAIT_MS) { node.record() } ?: error("no frame of the pages")
                withTimeoutOrNull(RECORD_WAIT_MS) { frames.read(layer) } ?: error("no frame of the pages read")
            }
            val grab: suspend () -> ShotFrame = {
                val layer = withTimeoutOrNull(RECORD_WAIT_MS) { node.record() } ?: error("no frame of the pages")
                // Sampled right after the frame records, before async readback, so bounds and scroll match the bitmap.
                val view = scroll.viewport().translate(-node.origin.x, -node.origin.y)
                val at = scroll.at()
                val bitmap = withTimeoutOrNull(RECORD_WAIT_MS) { frames.read(layer) } ?: error("no frame of the pages read")
                ShotFrame(bitmap, view, at)
            }
            // The page ends with the pop-ups the shot keeps, and, if the settings leave some out, a second time with
            // all of them (Shot.popups): the last frame again, drawn as in a shot.
            val kept = if (popups.none { !settings.hidesInShot(it) }) null else suspend { popupFrame(node, record, all = false) }
            val all = if (shot.popupScreen == null || popups.none { settings.hidesInShot(it) }) null else suspend { popupFrame(node, record, all = true) }
            val page = wholePage(scroll, node.origin, shot.top, shot.bottom, node.height, MOST_PX, margin, covered, kept, all, grab)
            // Without pop-ups on the pages now, both versions are the same page.
            if (shot.popupScreen != null) shot.popupLong = page.popups ?: page.plain
            return page.plain
        } finally {
            frames.close()
            longTaking = false
        }
    }

    private fun footMargin(): Int = with(Density(context)) { FOOT_MARGIN.roundToPx() }

    /** The pages' next frame drawn as in a shot, with the pop-ups kept or [all] of them, and where they are in it. */
    private suspend fun popupFrame(node: ShotSourceNode, grab: suspend () -> Bitmap, all: Boolean): PopupFrame {
        asShot = true
        popupsAsShown = all
        try {
            val frame = grab()
            val place = popupsAt?.takeIf { it.isAttached && it.size.height > 0 } ?: return PopupFrame(frame, frame.height, frame.height)
            val top = (place.positionInWindow().y - node.origin.y).roundToInt()
            return PopupFrame(frame, top, top + place.size.height + footMargin())
        } finally {
            asShot = false
            popupsAsShown = false
        }
    }

    /** Saves the shot as it is now to the gallery and the share file. */
    internal fun write(shot: Shot) {
        scope.launch { written(shot) }
    }

    /** Once this returns, the files match the shot (unless it was deleted). */
    private suspend fun written(shot: Shot) {
        // Changed again during the write: repeat.
        while (!shot.deleted && shot.written != shot.look) {
            shot.lock.withLock {
                val look = shot.look
                if (shot.deleted || shot.written == look) return@withLock
                try {
                    store(shot, look)
                } catch (stopped: CancellationException) {
                    throw stopped
                } catch (failure: Throwable) {
                    // Not even the share file: report, and don't retry until the shot changes.
                    Log.e(TAG, "not written", failure)
                    shot.saved = Saved.Not(failure.message ?: failure.javaClass.simpleName)
                }
                shot.written = look
            }
        }
    }

    private suspend fun store(shot: Shot, look: Look) {
        shot.saved = Saved.Saving
        val png = withContext(Dispatchers.Default) {
            val whole = shot.whole(look)
            // Recycle at once unless it is the screen or a tile: it may be large.
            png(whole).also { if (!shot.owns(whole)) whole.recycle() }
        }
        withContext(Dispatchers.IO) {
            val file = File(File(context.cacheDir, "share").apply { mkdirs() }, "${shot.name}.png")
            file.writeBytes(png)
            shot.file = file
            val item = shot.item
            val stored = runCatching {
                when {
                    item != null -> item.also { ShotStore.rewrite(context, it, png) }
                    ShotStore.canSave(context) -> ShotStore.insert(context, shot.name, png, shot.at)
                    else -> null
                }
            }
            shot.item = stored.getOrNull() ?: item
            val failure = stored.exceptionOrNull()
            if (failure != null) Log.e(TAG, "not saved", failure)
            shot.saved = when {
                failure != null -> Saved.Not(failure.message ?: failure.javaClass.simpleName)
                shot.item == null -> Saved.Not(context.getString(R.string.shot_no_permission))
                else -> Saved.Done
            }
        }
    }

    /** Crops the full page to [rows] (null: uncropped) and rewrites it. */
    internal fun crop(shot: Shot, rows: Rows?) {
        shot.rows = rows?.takeUnless { it.top <= 0 && it.bottom >= (shot.long?.height ?: 0) }
        shot.cropping = false
        write(shot)
    }

    /** Toggles the caption and rewrites the shot; later shots keep this choice. */
    internal fun caption(shot: Shot, on: Boolean) {
        shot.captioned = on
        settings.screenshotCaption.set(on)
        write(shot)
    }

    internal fun share(shot: Shot) = withFile(shot) { file ->
        val uri = FileProvider.getUriForFile(context, context.packageName + ".files", file)
        val send = Intent(Intent.ACTION_SEND).setType("image/png")
            .putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            .also { it.clipData = ClipData.newRawUri(file.name, uri) }
        context.startActivity(Intent.createChooser(send, context.getString(R.string.shot_share_title)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    /** Opens the shot in the phone's editor (the gallery picture where there is one). */
    internal fun edit(shot: Shot) = withFile(shot) { file ->
        val uri = shot.item?.takeIf { it.file == null }?.uri ?: FileProvider.getUriForFile(context, context.packageName + ".files", file)
        val edit = Intent(Intent.ACTION_EDIT).setDataAndType(uri, "image/png")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        runCatching { context.startActivity(Intent.createChooser(edit, context.getString(R.string.shot_edit_title)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            .onFailure { Toast.makeText(context, R.string.shot_no_editor, Toast.LENGTH_SHORT).show() }
    }

    internal fun delete(shot: Shot) {
        shot.deleted = true
        shot.longJob?.cancel()
        scope.launch {
            shot.lock.withLock {
                withContext(Dispatchers.IO) {
                    shot.item?.let { ShotStore.delete(context, it) }
                    shot.file?.delete()
                }
                shot.item = null
                shot.file = null
            }
        }
    }

    internal fun gone(shot: Shot) {
        shots.remove(shot)
    }

    /** Runs [then] with the shot's current file once it is written. */
    private fun withFile(shot: Shot, then: (File) -> Unit) {
        scope.launch {
            written(shot)
            if (!shot.deleted) shot.file?.let(then)
        }
    }

    private fun png(bitmap: Bitmap): ByteArray = ByteArrayOutputStream().use {
        bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
        it.toByteArray()
    }

    private companion object {
        const val TAG = "EfiraShot"
        const val FLASH = 0.55f
        const val FLASH_DARK = 0.38f
        const val FLASH_MS = 380
        /** The flash holds at full brightness while the shot starts down under it. */
        const val FLASH_HOLD_MS = 80
        /** The pages draw a requested frame within this while the app is visible. */
        const val RECORD_WAIT_MS = 1_000L
        /** Longest full page, px (about five screens); of a longer page, this much around the visible part. */
        const val MOST_PX = 12_000
        /**
         * Top of a scroll's viewport never taken as new rows: content may be drawn over it (the serving panel's
         * rounded foot reaches 14 dp over the modem pages, underPanel).
         */
        val COVERED_TOP = 24.dp
        /** Fade-out of the still. */
        const val STILL_OUT_MS = 240
        /** Longest an automatic full page waits for the shot to land ([Shot.landed]). */
        const val LAND_WAIT_MS = 1_200L
    }
}

/** Background kept under a shot's pop-ups and a full page's last content: the pages' side margin. */
internal val FOOT_MARGIN = 12.dp

@Composable
fun rememberShutter(settings: Settings): Shutter {
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    return remember(settings) { Shutter(context, scope, settings) }
}

/**
 * True during full-page capture ([Shutter.fullPage]), as LocalScrollCaptureInProgress (which apps cannot set): floating
 * content is left out (hiddenInLongScreenshot), covered identities become dashes (ui/settings/CoveredIds.kt).
 */
val LocalLongShot = compositionLocalOf { false }

/** The shutter of the pages below ([ShotSource]), for content kept out of its shots ([shotHidden]). */
internal val LocalShutter = staticCompositionLocalOf<Shutter?> { null }

/** Keeps content (the pager dots) out of the app's own shots: not drawn in the shot's frame ([Shutter.asShot]). */
@Composable
fun shotHidden(): Modifier {
    val shutter = LocalShutter.current ?: return Modifier
    return ShotHiddenElement(shutter)
}

private data class ShotHiddenElement(val shutter: Shutter) : ModifierNodeElement<ShotHiddenNode>() {
    override fun create() = ShotHiddenNode(shutter)

    override fun update(node: ShotHiddenNode) {
        node.swap(shutter)
    }

    override fun InspectorInfo.inspectableProperties() {
        name = "shotHidden"
    }
}

/** Counted in [Shutter.changing] while attached, so a shot takes the extra frame. */
private class ShotHiddenNode(var shutter: Shutter) : Modifier.Node(), DrawModifierNode {
    override fun onAttach() {
        shutter.changing++
    }

    override fun onDetach() {
        shutter.changing--
    }

    fun swap(to: Shutter) {
        if (to === shutter) return
        if (isAttached) {
            shutter.changing--
            to.changing++
        }
        shutter = to
        invalidateDraw()
    }

    override fun ContentDrawScope.draw() {
        if (!shutter.asShot) drawContent()
    }
}

/**
 * Glass for the floating bar during a capture under [Shutter.still]: blurs the still, not the scrolling page (which
 * would flicker through). Otherwise [glass]. One state throughout would save a 20 ms recomposition each time.
 */
@Composable
fun stillGlass(shutter: Shutter, glass: GlassState): GlassState {
    val layer = rememberGraphicsLayer()
    val density = LocalDensity.current
    val still = shutter.still?.takeIf { shutter.stillUnderBar } ?: return glass
    return remember(still, glass) {
        GlassState().also { state ->
            val size = IntSize(still.width, still.height)
            layer.record(density, LayoutDirection.Ltr, size) { drawImage(still) }
            state.layer = layer
            state.origin = shutter.source?.origin ?: Offset.Zero
            state.sourceSize = size
            state.enabled = glass.enabled
        }
    }
}

/** The pages shots are taken of ([shotSource]); provides [LocalLongShot] during a full-page capture. */
@Composable
fun ShotSource(shutter: Shutter, content: @Composable BoxScope.() -> Unit) {
    Box(Modifier.fillMaxSize().shotSource(shutter)) {
        val scope = this
        CompositionLocalProvider(LocalLongShot provides shutter.longTaking, LocalShutter provides shutter) { scope.content() }
    }
}

/** Applies [Shutter.lift]: sets the [layer]'s scale and returns the blur, px. */
fun underShot(layer: GraphicsLayerScope, shutter: Shutter): Float {
    val lift = shutter.lift.value
    if (lift <= 0f) return 0f
    val scale = 1f + LIFT_SCALE * lift
    layer.scaleX = scale
    layer.scaleY = scale
    return with(layer) { LIFT_BLUR.toPx() } * lift
}

/** The screen as a shot leaves it: 106 %, as under the launch screen's exit (SplashMotion), and blurred. */
private const val LIFT_SCALE = 0.06f
private val LIFT_BLUR = 10.dp

/** A bar over an identity, in shot pixels. */
private class Bar(val place: Rect, val color: Int)

/** The drawn pages without the [top] and [bottom] strips, with [bars]; mipmapped for the thumbnail. */
private fun cut(drawn: Bitmap, top: Int, bottom: Int, bars: List<Bar>, density: Float): Bitmap {
    val soft = if (drawn.config == Bitmap.Config.HARDWARE) drawn.copy(Bitmap.Config.ARGB_8888, true) else drawn
    val height = (soft.height - top - bottom).coerceAtLeast(1)
    val from = top.coerceIn(0, soft.height - height)
    val page = Bitmap.createBitmap(soft.width, height, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(page)
    canvas.drawBitmap(soft, 0f, -from.toFloat(), null)
    val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    for (bar in bars) {
        paint.color = bar.color
        val place = RectF(bar.place.left, bar.place.top - from, bar.place.right, bar.place.bottom - from)
        // Same rounding as ScreenshotCover.
        val radius = min(place.height() / 2, 5 * density)
        canvas.drawRoundRect(place, radius, radius, paint)
    }
    page.setHasMipMap(true)
    page.prepareToDraw()
    return page
}

/** Whether the gallery has the shot. */
internal sealed interface Saved {
    data object Saving : Saved
    data object Done : Saved
    data class Not(val why: String) : Saved
}

/** Where a shot is on screen. */
internal enum class Place {
    /** Just taken, moving from its screen position to the thumbnail. */
    TAKEN,
    THUMB,
    PREVIEW,
    /** Swiped away or timed out; kept. */
    AWAY,
    /** Preview closed; gone in place, kept. */
    CLOSED,
    DELETED,
}

/** How a shot is written: with or without caption, full page or screen, the full page's kept rows, and pop-ups. */
internal data class Look(val captioned: Boolean, val full: Boolean, val rows: Rows?, val popups: Boolean)

/** Rows of a full page kept by cropping: [top] inclusive to [bottom] exclusive, in its px. */
internal data class Rows(val top: Int, val bottom: Int) {
    val height: Int get() = bottom - top
}

/**
 * The whole page along its scroll ([wholePage]), in drawable pieces from top to bottom; whether the page continues
 * [above] or [below] the captured part (too long for a shot), and the row where the shot screen starts ([at]). The page
 * is the first [height] rows of the pieces: those of a page that fits the screen are the screen ([footless]).
 */
internal class LongPage(val tiles: List<ImageBitmap>, val height: Int, val above: Boolean, val below: Boolean, val at: Int) {
    val cut: Boolean get() = above || below
}

/**
 * A screenshot: the pages as shot ([screen]), their place in the window ([frame]), time, theme, the strips left out at
 * [top] and [bottom], and the page's scrollable ([scrollId]) if it extended past the screen.
 */
@Stable
internal class Shot(
    private val plain: ImageBitmap,
    val frame: Rect,
    val at: Long,
    val dark: Boolean,
    val top: Int,
    val bottom: Int,
    val scrollId: Int?,
) {
    val name: String = "Efira " + SimpleDateFormat("yyyy-MM-dd HH-mm-ss", Locale.US).format(Date(at))

    /** The caption strip at the page's width; null until drawn. */
    var caption by mutableStateOf<ImageBitmap?>(null)
    var captioned by mutableStateOf(false)

    /** The pages with the pop-ups as on screen, when the settings left some out; null otherwise. */
    var popupScreen: ImageBitmap? = null

    /** Its full page: the screen without its blank foot ([footless]), or the whole page ending with all the pop-ups. */
    var popupLong by mutableStateOf<LongPage?>(null)

    /** True while the pop-ups are shown ([popupScreen], [popupLong]). */
    var popups by mutableStateOf(false)

    /** The pages as shown and written: with the pop-ups or without. */
    val screen: ImageBitmap get() = if (popups) popupScreen ?: plain else plain

    private var plainLong by mutableStateOf<LongPage?>(null)

    /** The version not shown ([popups] the other way), fading out after a switch. */
    val otherScreen: ImageBitmap get() = if (popups) plain else popupScreen ?: plain
    val otherLong: LongPage? get() = if (popups || popupScreen == null) plainLong else popupLong

    /** The full page, once captured; shown and written while [full]. */
    var long: LongPage?
        get() = if (popups && popupScreen != null) popupLong else plainLong
        set(value) {
            plainLong = value
        }
    var full by mutableStateOf(false)

    var taking by mutableStateOf(false)

    /** True once the shot has all but landed ([ShotLayer]) or is gone; an automatic full page waits for it. */
    var landed by mutableStateOf(false)

    /** Full-page rows kept ([Shutter.crop]); null for all. */
    var rows by mutableStateOf<Rows?>(null)

    var cropping by mutableStateOf(false)
    var place by mutableStateOf(Place.TAKEN)
    var saved by mutableStateOf<Saved>(Saved.Saving)

    internal val lock = Mutex()
    internal var longJob: Job? = null
    /** How the files are currently written; null if not yet. */
    internal var written: Look? = null
    internal var file: File? = null
    internal var item: ShotStore.Item? = null
    @Volatile internal var deleted = false

    /** True when the full page is what is shown and written. */
    val showsFull: Boolean get() = full && long != null

    /**
     * Whether the pop-ups can be shown: some were left out, and a full page shown has a version with them (one that fits
     * the screen falls back to the screen).
     */
    val popupsOffered: Boolean get() = popupScreen != null && (!showsFull || popupLong != null || scrollId == null)

    val look: Look get() = Look(captioned, showsFull, rows?.takeIf { showsFull }, popups && popupsOffered)

    /** Whether [bitmap] is one of the shot's own pictures, kept while the shot is. */
    fun owns(bitmap: Bitmap): Boolean =
        (listOfNotNull(plain, popupScreen) + plainLong?.tiles.orEmpty() + popupLong?.tiles.orEmpty()).any { it.asAndroidBitmap() === bitmap }

    /** First shown row of the page, and the row count. */
    val from: Int get() = if (showsFull) rows?.top ?: 0 else 0
    val height: Int get() = long?.takeIf { full }?.let { page -> rows?.height ?: page.height } ?: screen.height
    val width: Int get() = screen.width

    /** A newer shot was taken: this one leaves, kept. */
    fun leave() {
        if (place == Place.TAKEN || place == Place.THUMB || place == Place.PREVIEW) place = Place.AWAY
    }

    /** The picture as written: the page (kept rows of a full one), with the caption under it if [Look.captioned]. */
    fun whole(look: Look): Bitmap {
        val page = long?.takeIf { look.full }
        val pieces = page?.tiles ?: listOf(screen)
        val strip = caption?.asAndroidBitmap()?.takeIf { look.captioned }
        val kept = look.rows ?: Rows(0, page?.height ?: screen.height)
        if (pieces.size == 1 && strip == null && kept.top == 0 && kept.bottom == pieces[0].height) return pieces[0].asAndroidBitmap()
        val out = Bitmap.createBitmap(width, kept.height + (strip?.height ?: 0), Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        var y = -kept.top.toFloat()
        canvas.save()
        canvas.clipRect(0, 0, width, kept.height)
        for (piece in pieces) {
            if (y + piece.height > 0f && y < kept.height) canvas.drawBitmap(piece.asAndroidBitmap(), 0f, y, null)
            y += piece.height
        }
        canvas.restore()
        if (strip != null) canvas.drawBitmap(strip, 0f, kept.height.toFloat(), null)
        return out
    }
}

/** Records what is drawn under this in the frame a shot is requested, for the [shutter] to render. */
internal fun Modifier.shotSource(shutter: Shutter): Modifier = this then ShotSourceElement(shutter)

private data class ShotSourceElement(val shutter: Shutter) : ModifierNodeElement<ShotSourceNode>() {
    override fun create() = ShotSourceNode(shutter)

    override fun update(node: ShotSourceNode) {
        if (node.shutter === shutter) return
        if (node.shutter.source === node) node.shutter.source = null
        node.shutter = shutter
        shutter.source = node
    }

    override fun InspectorInfo.inspectableProperties() {
        name = "shotSource"
    }
}

internal class ShotSourceNode(var shutter: Shutter) : Modifier.Node(), DrawModifierNode, GlobalPositionAwareModifierNode {
    private var layer: GraphicsLayer? = null
    private var waiting: CancellableContinuation<GraphicsLayer>? = null

    var origin: Offset = Offset.Zero
        private set

    /** Height of the pages, px. */
    var height: Int = 0
        private set

    override fun onAttach() {
        shutter.source = this
    }

    override fun onDetach() {
        if (shutter.source === this) shutter.source = null
        waiting?.cancel()
        waiting = null
        layer?.let { requireGraphicsContext().releaseGraphicsLayer(it) }
        layer = null
    }

    override fun onGloballyPositioned(coordinates: LayoutCoordinates) {
        origin = coordinates.positionInWindow()
        height = coordinates.size.height
    }

    /** The pages as the next frame draws them. */
    suspend fun record(): GraphicsLayer = suspendCancellableCoroutine { going ->
        waiting = going
        going.invokeOnCancellation { if (waiting === going) waiting = null }
        invalidateDraw()
    }

    /** Whether the node at [coordinates] is inside the pages, and so in a shot of them. */
    fun holds(coordinates: LayoutCoordinates): Boolean {
        if (!isAttached) return false
        val own = requireLayoutCoordinates()
        var at: LayoutCoordinates? = coordinates
        while (at != null) {
            if (at === own) return true
            at = at.parentCoordinates
        }
        return false
    }

    override fun ContentDrawScope.draw() {
        val going = waiting
        if (going == null) drawContent()
        else {
            waiting = null
            val layer = layer ?: requireGraphicsContext().createGraphicsLayer().also { layer = it }
            layer.record(IntSize(ceil(size.width).toInt(), ceil(size.height).toInt())) { this@draw.drawContent() }
            drawLayer(layer)
            going.resume(layer)
        }
        // The still over the scrolling live pages: drawn on screen, never into captured frames.
        val still = shutter.still ?: return
        drawImage(still, alpha = shutter.stillShown.value)
    }
}
