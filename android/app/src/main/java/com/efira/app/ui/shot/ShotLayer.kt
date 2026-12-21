package com.efira.app.ui.shot

import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.annotation.DrawableRes
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.VectorConverter
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.rememberSplineBasedDecay
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import com.efira.app.ui.components.clearOfSides
import com.efira.app.ui.components.pressTint
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.efira.app.R
import com.efira.app.ui.components.GlassBox
import com.efira.app.ui.components.AppIcon
import com.efira.app.ui.components.pressable
import com.efira.app.ui.components.sideInsets
import com.efira.app.ui.main.ICON
import com.efira.app.ui.main.insetHighlight
import com.efira.app.ui.modem.iconPaths
import com.efira.app.ui.settings.Segment
import com.efira.app.ui.settings.Segmented
import com.efira.app.ui.theme.AppType
import com.efira.app.ui.theme.appColors
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/* Same spring as FloatingNav: overdamped, no overshoot. */
private fun <T> fluid(): FiniteAnimationSpec<T> = spring(dampingRatio = 1.08f, stiffness = 650f)

private val rectThreshold = Rect(0.5f, 0.5f, 0.5f, 0.5f)

/** Screen to thumbnail: slow, with the faintest settle on landing. */
private val landing = spring(dampingRatio = 0.9f, stiffness = 120f, visibilityThreshold = rectThreshold)

/** Thumbnail to preview and back, caption toggle, full page, cropping: unhurried, no bounce. */
private val opening = spring(dampingRatio = 0.94f, stiffness = 180f, visibilityThreshold = rectThreshold)

/** Corners, shadow, background. */
private fun <T> along(): FiniteAnimationSpec<T> = spring(dampingRatio = 1f, stiffness = 180f)

/** Preview bars, trailing the shot. */
private fun <T> bars(): FiniteAnimationSpec<T> = spring(dampingRatio = 0.92f, stiffness = 260f)

/** The screen under a landing shot settling back: EfiraSplash's exit (106 %, ExitEasing), but longer. */
private val settling = tween<Float>(600, easing = CubicBezierEasing(0.2f, 0f, 0f, 1f))

/** A shot this close to its place counts as landed ([Shot.landed]); at ~1 px a frame, a dropped frame is unseen. */
private val LANDED = 6.dp

/** A full page's thumbnail shows up to this many screens, starting at the visible rows. */
private const val LONG_THUMB = 1.3f

/** Blurred band height where a full page continues, as a card share: thumbnail, preview. */
private const val MORE_THUMB = 0.3f
private const val MORE_PREVIEW = 0.12f
private val MORE_BLUR = 6.dp

/** Blur steps in the band; the last reaches full strength at this fraction of the band. */
private const val MORE_STEPS = 4
private const val MORE_WHOLE = 0.8f

/** Page-colour scrim at the band's foot: with blur, and where the phone cannot blur. */
private const val MORE_SCRIM = 0.7f
private const val MORE_SCRIM_FLAT = 0.85f

/** Thumbnail timeout without a touch; the shot is kept. */
private const val THUMB_MS = 5_500L

/** Preview background blur; also slightly dimmed (more without blur support). */
private val GROUND_BLUR = 26.dp
private val CAN_BLUR = Build.VERSION.SDK_INT >= 31

/** Minimum rows a crop keeps, in page px. */
private const val CROP_LEAST = 240

/** The shutter button beside the floating bar; takes a screenshot with [Shutter.take]. */
@Composable
fun ShutterButton(shutter: Shutter) {
    val shown by shutter.settings.screenshotButton.state.collectAsStateWithLifecycle()
    AnimatedVisibility(
        shown,
        enter = expandHorizontally(fluid(), expandFrom = Alignment.Start) + fadeIn(fluid()),
        exit = shrinkHorizontally(fluid(), shrinkTowards = Alignment.Start) + fadeOut(tween(120)),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Spacer(Modifier.width(8.dp))
            ShutterCircle(shutter)
        }
    }
}

@Composable
private fun ShutterCircle(shutter: Shutter) {
    val colors = appColors
    val density = LocalDensity.current
    val activity = LocalActivity.current
    val haptics = LocalHapticFeedback.current
    val icon = iconPaths(R.drawable.ic_camera)
    // System bar insets are cut from the shot.
    val top = WindowInsets.statusBars.getTop(density)
    val bottom = WindowInsets.navigationBars.getBottom(density)
    val squeeze = remember { Animatable(1f) }
    LaunchedEffect(shutter.taken) {
        if (shutter.taken == 0) return@LaunchedEffect
        squeeze.snapTo(0.78f)
        squeeze.animateTo(1f, spring(dampingRatio = 0.5f, stiffness = 320f))
    }
    val tint by animateColorAsState(if (shutter.busy) colors.primary else colors.mutedForeground, tween(200), label = "shutter")
    val description = stringResource(R.string.shot_take)
    GlassBox(colors.glassPanel, CircleShape, Modifier.insetHighlight(colors.isDark, null), shadow = 12.dp) {
        Box(
            Modifier
                .padding(2.dp)
                .size(36.dp)
                .clip(CircleShape)
                .clickable(remember { MutableInteractionSource() }, pressTint(), role = Role.Button) {
                    haptics.performHapticFeedback(HapticFeedbackType.Confirm)
                    shutter.take(top, bottom, colors.isDark, activity)
                }
                .semantics { contentDescription = description }
                .drawBehind {
                    val side = ICON.toPx() * squeeze.value
                    icon.draw(this, center, Size(side, side), tint)
                },
        )
    }
}

/** Overlay with the shots and the shutter flash. [barTop]: the floating bar's top, from the bottom. */
@Composable
fun ShotLayer(shutter: Shutter, barTop: Dp) {
    var origin by remember { mutableStateOf(Offset.Zero) }
    Box(Modifier.fillMaxSize().onGloballyPositioned { origin = it.positionInWindow() }) {
        // During a capture under Shutter.still, block touches and Back (which would remove the page); the thumbnail
        // above stays touchable.
        if (shutter.still != null) {
            Box(Modifier.fillMaxSize().pointerInput(Unit) { awaitPointerEventScope { while (true) awaitPointerEvent().changes.forEach { it.consume() } } })
            BackHandler(shutter.shots.none { it.place == Place.PREVIEW }) {}
        }
        for (shot in shutter.shots) key(shot) { ShotView(shutter, shot, barTop, origin) }
        // Read in the draw phase, every frame.
        Box(
            Modifier.fillMaxSize().drawBehind {
                val white = shutter.flash.value
                if (white > 0f) drawRect(Color.White, alpha = white)
            },
        )
    }
}

/**
 * Blurs the card's band between [edges] into [scrim] where the page continues, at [shown] strength, up to [blur] at the
 * foot; [rows] draws from a px offset. A single blurred layer over the sharp page would double the rows, so it
 * builds in [MORE_STEPS] steps.
 */
@Composable
private fun BoxScope.MoreBand(shown: Float, scrim: Color, blur: Float, edges: (Size) -> Pair<Float, Float>, rows: DrawScope.(from: Float) -> Unit) {
    Box(
        Modifier
            .matchParentSize()
            .graphicsLayer {
                compositingStrategy = CompositingStrategy.Offscreen
                alpha = shown
            }
            .drawWithContent {
                val (top, bottom) = edges(size)
                if (bottom <= top) return@drawWithContent
                // Clip to the band: the step layers extend past it for their blur edges.
                clipRect(0f, top, size.width, bottom) { this@drawWithContent.drawContent() }
                // Darker towards the foot, so a row cut at the band's bottom doesn't look cut.
                val most = if (CAN_BLUR) MORE_SCRIM else MORE_SCRIM_FLAT
                drawRect(
                    Brush.verticalGradient(
                        0f to Color.Transparent, 0.5f to scrim.copy(alpha = most * 0.3f), 1f to scrim.copy(alpha = most),
                        startY = top, endY = bottom,
                    ),
                    topLeft = Offset(0f, top),
                    size = Size(size.width, bottom - top),
                )
            },
    ) {
        if (CAN_BLUR) for (step in 1..MORE_STEPS) MoreStep(step, blur, edges, rows)
    }
}

/**
 * One [MoreBand] step, [step] / [MORE_STEPS] of [most]: ramps in over its stretch (the last full by [MORE_WHOLE]) and
 * holds to the foot; its layer overhangs so the blur has rows at its edges.
 */
@Composable
private fun MoreStep(step: Int, most: Float, edges: (Size) -> Pair<Float, Float>, rows: DrawScope.(from: Float) -> Unit) {
    val radius = most * step / MORE_STEPS
    // Set at layout, read at draw: the layer's start in the card and the ramp within it, px.
    var from by remember { mutableFloatStateOf(0f) }
    var rampTop by remember { mutableFloatStateOf(0f) }
    var rampBottom by remember { mutableFloatStateOf(1f) }
    Box(
        Modifier
            .layout { measurable, constraints ->
                val (top, bottom) = edges(Size(constraints.maxWidth.toFloat(), constraints.maxHeight.toFloat()))
                val reach = max(0f, bottom - top) * MORE_WHOLE
                val comes = top + reach * (step - 1) / MORE_STEPS
                val whole = top + reach * step / MORE_STEPS
                val start = max(0f, comes - 3 * radius).roundToInt()
                val end = min(constraints.maxHeight.toFloat(), bottom + 3 * radius)
                val placeable = measurable.measure(Constraints.fixed(constraints.maxWidth, max(1, (end - start).roundToInt())))
                layout(constraints.maxWidth, constraints.maxHeight) {
                    from = start.toFloat()
                    rampTop = comes - start
                    rampBottom = max(whole - start, rampTop + 1f)
                    placeable.place(0, start)
                }
            }
            .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
            .drawWithContent {
                drawContent()
                drawRect(Brush.verticalGradient(listOf(Color.Transparent, Color.Black), startY = rampTop, endY = rampBottom), blendMode = BlendMode.DstIn)
            }
            .graphicsLayer { renderEffect = BlurEffect(radius, radius, TileMode.Clamp) }
            .drawBehind { rows(from) },
    )
}

/** The crop edge being dragged. */
private enum class Edge { TOP, BOTTOM }

@Composable
private fun ShotView(shutter: Shutter, shot: Shot, barTop: Dp, origin: Offset) {
    val colors = appColors
    val density = LocalDensity.current
    val haptics = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val place = shot.place
    val cropping = shot.cropping && place == Place.PREVIEW
    // Closing removes the shot from the screen (it stays in the gallery).
    val close = {
        shutter.stopLong(shot)
        shot.cropping = false
        shot.place = Place.CLOSED
    }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val screen = Size(constraints.maxWidth.toFloat(), constraints.maxHeight.toFloat())
        val wholeWidth = constraints.maxWidth
        val wholeHeight = constraints.maxHeight
        val statusTop = WindowInsets.statusBars.getTop(density).toFloat()
        val sideLeft = sideInsets.getLeft(density, androidx.compose.ui.platform.LocalLayoutDirection.current).toFloat()
        val width = shot.width.toFloat()
        val screenHeight = shot.screen.height.toFloat()
        val longHeight = (shot.long?.height ?: shot.screen.height).toFloat()
        val captionHeight = (shot.caption?.height ?: 0).toFloat()
        val strip = if (shot.captioned && !cropping) captionHeight else 0f
        // Shown rows in page px (full page: kept rows, or all while cropping), plus the caption.
        val from = if (cropping) 0 else shot.from
        val rows = if (cropping) longHeight else shot.height.toFloat()
        val content = rows + strip
        val px = with(density) { { dp: Dp -> dp.toPx() } }

        // Rows of the shot screen within the full page (LongPage.at).
        val long = shot.long
        val longFrom = if (cropping) 0 else shot.rows?.top ?: 0
        val longRows = if (cropping) longHeight else (shot.rows?.height ?: long?.height ?: 0).toFloat()
        val home = if (shot.showsFull && long != null) (long.at - longFrom).toFloat().coerceIn(0f, max(0f, longRows - screenHeight)) else 0f

        // A full page's thumbnail: up to [LONG_THUMB] screens from the visible rows; longer pages get a blurred bottom.
        val thumb = run {
            val wide = (screen.width * 0.27f).coerceIn(px(88.dp), px(128.dp))
            val seen = if (shot.showsFull && long != null) min(longRows - home, screenHeight * LONG_THUMB) else min(rows, screenHeight)
            val tall = (seen + strip) * wide / width
            val bottom = screen.height - px(barTop) - px(16.dp)
            val left = sideLeft + px(16.dp)
            Rect(left, max(statusTop + px(8.dp), bottom - tall), left + wide, bottom)
        }
        // Fitted as the screen with its caption, so caption or full-page toggles move only the bottom edge.
        val roomTop = statusTop + px(64.dp)
        val roomBottom = screen.height - px(barTop) - px(40.dp)
        val preview = run {
            val side = px(24.dp)
            val most = screenHeight + captionHeight
            val scale = min((screen.width - 2 * side) / width, (roomBottom - roomTop) / most)
            val wide = width * scale
            val left = (screen.width - wide) / 2
            val y = roomTop + (roomBottom - roomTop - most * scale) / 2
            Rect(left, y, left + wide, min(roomBottom, y + content * scale))
        }
        // Cropping: the whole page fitted in the room, narrowed as needed.
        val overview = run {
            val scale = min(preview.width / width, (roomBottom - roomTop) / longHeight)
            val wide = width * scale
            val tall = longHeight * scale
            val left = (screen.width - wide) / 2
            val y = roomTop + (roomBottom - roomTop - tall) / 2
            Rect(left, y, left + wide, y + tall)
        }
        val taken = shot.frame.translate(-origin.x, -origin.y)

        val rect = remember { Animatable(taken, Rect.VectorConverter) }
        val target = when (place) {
            Place.TAKEN -> taken
            Place.THUMB, Place.AWAY -> thumb
            Place.PREVIEW -> if (cropping) overview else preview
            Place.CLOSED, Place.DELETED -> null
        }
        LaunchedEffect(target) {
            if (target == null) {
                shot.landed = true
                return@LaunchedEffect
            }
            // Near landing ([LANDED]): an automatic full page may start (Shutter.startLong).
            if (place != Place.TAKEN && !shot.landed) launch {
                val slack = px(LANDED)
                snapshotFlow { rect.value }.first { now ->
                    max(max(abs(now.left - target.left), abs(now.top - target.top)), max(abs(now.right - target.right), abs(now.bottom - target.bottom))) < slack
                }
                shot.landed = true
            }
            rect.animateTo(target, if (place == Place.THUMB && rect.value == taken) landing else opening)
            if (place != Place.TAKEN) shot.landed = true
        }
        // Hold under the flash, then land; the screen underneath settles back with it.
        LaunchedEffect(Unit) {
            shutter.lift.snapTo(1f)
            delay(60)
            if (shot.place == Place.TAKEN) shot.place = Place.THUMB
            shutter.lift.animateTo(0f, settling)
        }

        // Thumbnail drag: released far enough left, the shot is kept; otherwise it springs back. The offset is plain
        // state, not an animation per step: those would land after release and cancel the spring back.
        var holding by remember { mutableStateOf(false) }
        var drag by remember { mutableFloatStateOf(0f) }
        var flung by remember { mutableFloatStateOf(0f) }
        val settle = remember { arrayOfNulls<Job>(1) }
        val stretch = px(56.dp)
        val dragState = rememberDraggableState { delta ->
            // Rubber-band resistance to the right, never past [stretch].
            drag = if (delta > 0f && drag >= 0f) drag + delta * 0.35f * (1f - drag / stretch).coerceIn(0f, 1f) else drag + delta
        }
        LaunchedEffect(place, holding) {
            if (place == Place.THUMB && !holding) {
                delay(THUMB_MS)
                shot.place = Place.AWAY
            }
        }
        val away = remember { Animatable(0f) }
        val fade = remember { Animatable(1f) }
        LaunchedEffect(place) {
            when (place) {
                Place.AWAY -> {
                    val distance = -(rect.value.right + px(40.dp)) - drag
                    away.animateTo(distance, tween(420, easing = FastOutSlowInEasing), initialVelocity = flung)
                    shutter.gone(shot)
                }
                Place.CLOSED, Place.DELETED -> {
                    fade.animateTo(0f, tween(320, easing = FastOutSlowInEasing))
                    shutter.gone(shot)
                }
                else -> if (drag != 0f && !holding) animate(drag, 0f, animationSpec = fluid()) { now, _ -> drag = now }
            }
        }

        // Preview: a full page scrolls (page px); elsewhere it shows the shot screen's rows (LongPage.at).
        val scroll = remember { Animatable(0f) }
        val decay = rememberSplineBasedDecay<Float>()
        val scrollMost = if (place == Place.PREVIEW && !cropping) max(0f, content - preview.height * width / preview.width) else 0f
        val scrolls = scrollMost > 1f
        val bound = if (place == Place.PREVIEW) scrollMost else home
        // Switching to or from the full page crossfades ([fullness]) at the rows that were visible.
        var shownFull by remember { mutableStateOf(shot.showsFull) }
        var leftAt by remember { mutableFloatStateOf(0f) }
        LaunchedEffect(bound, shot.showsFull) {
            if (place == Place.CLOSED || place == Place.DELETED) return@LaunchedEffect
            if (shot.showsFull != shownFull) {
                if (!shot.showsFull) leftAt = scroll.value
                scroll.updateBounds(0f, max(bound, home))
                scroll.snapTo(if (shot.showsFull) home else 0f)
                shownFull = shot.showsFull
            }
            scroll.updateBounds(0f, bound)
            if (scroll.value > bound) scroll.animateTo(bound, along())
        }
        val fullness by animateFloatAsState(if (shownFull) 1f else 0f, tween(260), label = "shot-full")
        // Share of the shown version (with or without pop-ups) over the other one, which fades out under it.
        val popupFade by animateFloatAsState(if (shot.popups) 1f else 0f, tween(POPUPS_MS, easing = FastOutSlowInEasing), label = "shot-popups")
        // A full page pins the caption over its bottom (it cannot grow to fit it like a screen shot).
        val pinned by animateFloatAsState(if (shot.captioned && !cropping) 1f else 0f, spring(dampingRatio = 0.94f, stiffness = 180f), label = "shot-caption")
        // Blurred bottom while the full page continues; off at its end, while cropping and while landing.
        val goesOn by remember(cropping, place, longRows, captionHeight, width) {
            derivedStateOf {
                val now = rect.value
                val seen = now.height * width / max(1f, now.width) - (if (shot.captioned) captionHeight else 0f)
                shot.showsFull && !cropping && place != Place.TAKEN && scroll.value + seen < longRows - 1f
            }
        }
        val more by animateFloatAsState(if (goesOn) 1f else 0f, tween(260), label = "shot-more")
        val moreTall by animateFloatAsState(if (place == Place.PREVIEW) MORE_PREVIEW else MORE_THUMB, tween(300), label = "shot-more-tall")
        val scrollState = rememberDraggableState { delta ->
            val scale = rect.value.width / width
            scope.launch { scroll.snapTo((scroll.value - delta / scale).coerceIn(0f, scrollMost)) }
        }
        val bar by animateFloatAsState(if (scrolls) 1f else 0f, tween(260), label = "shot-scrollbar")

        // The crop in progress; reset from the shot each time cropping starts.
        var draft by remember { mutableStateOf(Rows(0, longHeight.toInt())) }
        // Drawn edges: follow the finger at once; a button moves them with the card's spring.
        val edgeTop = remember { Animatable(0f) }
        val edgeBottom = remember { Animatable(longHeight) }
        LaunchedEffect(cropping) {
            if (!cropping) return@LaunchedEffect
            draft = shot.rows ?: Rows(0, longHeight.toInt())
            edgeTop.snapTo(draft.top.toFloat())
            edgeBottom.snapTo(draft.bottom.toFloat())
        }
        val cropShown by animateFloatAsState(if (cropping) 1f else 0f, tween(280), label = "shot-crop")
        // The edge being held, and the last one held (the loupe shows it while fading).
        var gripped by remember { mutableStateOf<Edge?>(null) }
        var lastGripped by remember { mutableStateOf(Edge.TOP) }
        LaunchedEffect(draft, gripped != null) {
            if (gripped != null) {
                edgeTop.snapTo(draft.top.toFloat())
                edgeBottom.snapTo(draft.bottom.toFloat())
            } else {
                launch { edgeTop.animateTo(draft.top.toFloat(), along()) }
                edgeBottom.animateTo(draft.bottom.toFloat(), along())
            }
        }
        val loupe by animateFloatAsState(if (gripped != null && cropping) 1f else 0f, tween(if (gripped != null) 200 else 360), label = "shot-loupe")

        val radius by animateDpAsState(
            when (place) {
                Place.TAKEN -> 0.dp
                Place.PREVIEW -> if (cropping) 10.dp else 16.dp
                else -> 14.dp
            },
            along(),
            label = "shot-radius",
        )
        val lift by animateDpAsState(
            when (place) {
                Place.TAKEN -> 0.dp
                Place.PREVIEW -> 28.dp
                else -> 16.dp
            },
            along(),
            label = "shot-lift",
        )
        val edge by animateFloatAsState(if (place == Place.TAKEN) 0f else 1f, tween(300), label = "shot-edge")
        val press = remember { MutableInteractionSource() }
        val pressed by press.collectIsPressedAsState()
        val squeeze by animateFloatAsState(if (pressed && place == Place.THUMB) 0.95f else 1f, spring(dampingRatio = 0.6f, stiffness = 600f), label = "shot-press")
        val shrink = 0.86f + 0.14f * fade.value
        val border = if (colors.isDark) Color.White.copy(alpha = 0.14f) else Color.Black.copy(alpha = 0.12f)
        val shadow = if (colors.isDark) Color.Black else Color(0x55101828)

        // The blurred shot screen hides the live one, so the full page can be captured beneath.
        val ground = remember { Animatable(0f) }
        LaunchedEffect(place == Place.PREVIEW) {
            ground.animateTo(if (place == Place.PREVIEW) 1f else 0f, spring(dampingRatio = 1f, stiffness = if (place == Place.PREVIEW) 140f else 200f))
        }
        val grounded by remember { derivedStateOf { ground.value > 0.001f } }
        if (grounded) {
            val dim = if (colors.isDark) Color.Black else Color.White
            Box(
                Modifier
                    .fillMaxSize()
                    .clickable(remember { MutableInteractionSource() }, indication = null, enabled = place == Place.PREVIEW && !cropping) { close() }
                    .graphicsLayer { alpha = (ground.value * 4f).coerceAtMost(1f) }
                    .drawBehind { drawRect(colors.background) },
            ) {
                Box(
                    Modifier
                        .layout { measurable, _ ->
                            val placeable = measurable.measure(Constraints.fixed(max(1, taken.width.roundToInt()), max(1, taken.height.roundToInt())))
                            layout(wholeWidth, wholeHeight) { placeable.place(taken.left.roundToInt(), taken.top.roundToInt()) }
                        }
                        .graphicsLayer {
                            val blur = GROUND_BLUR.toPx() * ground.value
                            renderEffect = if (CAN_BLUR && blur > 0.5f) BlurEffect(blur, blur, TileMode.Clamp) else null
                        }
                        .drawBehind { drawImage(shot.screen, dstSize = IntSize(size.width.roundToInt(), size.height.roundToInt()), filterQuality = FilterQuality.Medium) },
                )
                Box(Modifier.fillMaxSize().drawBehind { drawRect(dim, alpha = (if (CAN_BLUR) 0.28f else 0.6f) * ground.value) })
            }
        }
        BackHandler(place == Place.PREVIEW) { if (cropping) shot.cropping = false else close() }

        val open = stringResource(R.string.shot_open)
        Box(
            Modifier
                .layout { measurable, _ ->
                    val now = rect.value
                    val placeable = measurable.measure(Constraints.fixed(max(1, now.width.roundToInt()), max(1, now.height.roundToInt())))
                    layout(wholeWidth, wholeHeight) { placeable.place(now.left.roundToInt(), now.top.roundToInt()) }
                }
                .graphicsLayer {
                    translationX = drag + away.value
                    scaleX = squeeze * shrink
                    scaleY = squeeze * shrink
                    alpha = fade.value
                    shadowElevation = lift.toPx()
                    ambientShadowColor = shadow
                    spotShadowColor = shadow
                    shape = RoundedCornerShape(radius)
                    clip = true
                }
                .drawBehind {
                    val at = scroll.value
                    val caption = shot.caption
                    fun card(screen: ImageBitmap, page: LongPage?, alpha: Float) {
                        // Full page underneath, the screen crossfading over it.
                        if (page != null && fullness > 0f) drawShot(page.tiles, width, if (shownFull) at else leftAt, longFrom, longRows, caption, captionHeight, pinned, alpha = alpha)
                        if (fullness < 1f || page == null) {
                            // The screen's own caption, clipped by the card when off; omitted under a full page's.
                            val own = caption?.takeIf { shot.captioned || fullness <= 0f }
                            drawShot(listOf(screen), width, if (shownFull) 0f else at, 0, screenHeight, own, captionHeight, 0f, alpha = (if (page != null) 1f - fullness else 1f) * alpha)
                        }
                    }
                    val toward = if (shot.popups) popupFade else 1f - popupFade
                    if (toward < 1f) card(shot.otherScreen, shot.otherLong, 1f)
                    card(shot.screen, long, toward)
                    if (bar > 0f) {
                        // Scroll position indicator.
                        val tall = max(px(24.dp), size.height * size.height / (content * size.width / width))
                        val at = (size.height - tall) * (scroll.value / max(1f, scrollMost))
                        drawRoundRect(
                            Color.Gray.copy(alpha = 0.55f * bar),
                            topLeft = Offset(size.width - px(6.dp), at),
                            size = Size(px(3.dp), tall),
                            cornerRadius = CornerRadius(px(1.5.dp)),
                        )
                    }
                    if (edge > 0f) {
                        val stroke = 1.dp.toPx()
                        drawRoundRect(
                            border.copy(alpha = border.alpha * edge),
                            topLeft = Offset(stroke / 2, stroke / 2),
                            size = Size(size.width - stroke, size.height - stroke),
                            cornerRadius = CornerRadius(radius.toPx() - stroke / 2),
                            style = Stroke(stroke),
                        )
                    }
                }
                .draggable(
                    dragState,
                    Orientation.Horizontal,
                    enabled = place == Place.THUMB,
                    onDragStarted = {
                        settle[0]?.cancel()
                        holding = true
                    },
                    onDragStopped = { velocity ->
                        holding = false
                        if (drag < -thumb.width * 0.35f || velocity < -900f) {
                            flung = velocity
                            shot.place = Place.AWAY
                        } else {
                            settle[0] = coroutineContext[Job]
                            animate(drag, 0f, initialVelocity = velocity.coerceAtMost(0f), animationSpec = spring(dampingRatio = 0.8f, stiffness = 420f)) { now, _ -> drag = now }
                        }
                    },
                )
                .draggable(
                    scrollState,
                    Orientation.Vertical,
                    enabled = scrolls,
                    onDragStopped = { velocity ->
                        val scale = rect.value.width / width
                        scroll.animateDecay(-velocity / scale, decay)
                    },
                )
                .clickable(press, indication = null, enabled = place == Place.THUMB, role = Role.Button) { shot.place = Place.PREVIEW }
                .semantics { if (place == Place.THUMB) contentDescription = open },
        ) {
            val stroke = px(1.dp)
            val blur = px(MORE_BLUR)
            if (more > 0f && long != null) {
                MoreBand(
                    more,
                    colors.background,
                    blur,
                    // Ends at the pinned caption (drawn under the band, so no sharp row shows between), else inside
                    // the hairline.
                    edges = { size ->
                        val bottom = size.height - max(captionHeight * (size.width / width) * pinned, stroke)
                        (bottom - bottom * moreTall) to bottom
                    },
                    rows = { from -> drawShot(long.tiles, width, scroll.value + from / (size.width / width), longFrom, longRows, null, 0f, 0f) },
                )
            } else if (shot.taking && shot.landed && CAN_BLUR) {
                // Invisible band drawn while the full page is captured, to compile its GPU shaders early (16 ms, which
                // would drop a frame while the thumbnail grows). Frames stutter under the still anyway.
                MoreBand(1f / 255f, colors.background, blur, edges = { size -> (size.height - 4f) to size.height }) {
                    drawShot(listOf(shot.screen), width, 0f, 0, screenHeight, null, 0f, 0f)
                }
            }
            // Sweep while the full page is captured, only once the shot has landed.
            AnimatedVisibility(shot.taking && shot.landed, Modifier.matchParentSize(), enter = fadeIn(tween(260)), exit = fadeOut(tween(320))) {
                val sweep = rememberInfiniteTransition(label = "shot-sweep")
                val at by sweep.animateFloat(-0.3f, 1.3f, infiniteRepeatable(tween(1300, easing = LinearEasing), RepeatMode.Restart), label = "shot-sweep-at")
                val light = if (colors.isDark) Color.White.copy(alpha = 0.10f) else Color.White.copy(alpha = 0.45f)
                Box(
                    Modifier.fillMaxSize().drawBehind {
                        val y = size.height * at
                        val band = size.height * 0.25f
                        drawRect(Brush.verticalGradient(listOf(Color.Transparent, light, Color.Transparent), startY = y - band, endY = y + band))
                    },
                )
            }
        }

        // A drag moves the nearer crop edge.
        if (cropShown > 0f) {
            val reach = px(28.dp)
            Box(
                Modifier
                    .layout { measurable, _ ->
                        val now = rect.value
                        val placeable = measurable.measure(Constraints.fixed(max(1, now.width.roundToInt()), max(1, (now.height + 2 * reach).roundToInt())))
                        layout(wholeWidth, wholeHeight) { placeable.place(now.left.roundToInt(), (now.top - reach).roundToInt()) }
                    }
                    .pointerInput(cropping) {
                        if (!cropping) return@pointerInput
                        var held = Edge.TOP
                        detectDragGestures(
                            onDragStart = { at ->
                                // Start from the drawn position, even mid-animation after a button.
                                draft = Rows(edgeTop.value.roundToInt(), edgeBottom.value.roundToInt())
                                val scale = rect.value.width / width
                                val top = reach + draft.top * scale
                                val bottom = reach + draft.bottom * scale
                                held = if (abs(at.y - top) <= abs(at.y - bottom)) Edge.TOP else Edge.BOTTOM
                                gripped = held
                                lastGripped = held
                                haptics.performHapticFeedback(HapticFeedbackType.GestureThresholdActivate)
                            },
                            onDrag = { change, amount ->
                                change.consume()
                                val rowsMoved = amount.y / (rect.value.width / width)
                                val most = longHeight.toInt()
                                draft = when (held) {
                                    Edge.TOP -> draft.copy(top = (draft.top + rowsMoved).roundToInt().coerceIn(0, draft.bottom - CROP_LEAST))
                                    Edge.BOTTOM -> draft.copy(bottom = (draft.bottom + rowsMoved).roundToInt().coerceIn(draft.top + CROP_LEAST, most))
                                }
                            },
                            onDragEnd = {
                                gripped = null
                                haptics.performHapticFeedback(HapticFeedbackType.GestureEnd)
                            },
                            onDragCancel = { gripped = null },
                        )
                    }
                    .drawBehind {
                        val scale = size.width / width
                        val card = Rect(0f, reach, size.width, size.height - reach)
                        val top = reach + edgeTop.value * scale
                        val bottom = reach + edgeBottom.value * scale
                        val corner = radius.toPx()
                        val shape = Path().apply { addRoundRect(RoundRect(card, CornerRadius(corner))) }
                        clipPath(shape) {
                            val shade = Color.Black.copy(alpha = 0.5f * cropShown)
                            drawRect(shade, topLeft = card.topLeft, size = Size(card.width, top - card.top))
                            drawRect(shade, topLeft = Offset(0f, bottom), size = Size(card.width, card.bottom - bottom))
                        }
                        val ink = colors.primary.copy(alpha = cropShown)
                        val line = px(2.dp)
                        drawRect(ink, topLeft = Offset(line / 2, top + line / 2), size = Size(size.width - line, bottom - top - line), style = Stroke(line))
                        val grip = Size(px(40.dp), px(6.dp))
                        for (y in listOf(top, bottom)) {
                            drawRoundRect(Color.White.copy(alpha = cropShown), topLeft = Offset((size.width - grip.width) / 2 - px(1.dp), y - grip.height / 2 - px(1.dp)), size = Size(grip.width + px(2.dp), grip.height + px(2.dp)), cornerRadius = CornerRadius(grip.height))
                            drawRoundRect(ink, topLeft = Offset((size.width - grip.width) / 2, y - grip.height / 2), size = grip, cornerRadius = CornerRadius(grip.height / 2))
                        }
                    },
            )
        }

        // Loupe for the held edge at screen width, in the half of the room away from it.
        val loupeHeight = px(188.dp)
        val loupeSide = px(20.dp)
        val held = if (lastGripped == Edge.TOP) draft.top else draft.bottom
        val heldY = overview.top + held * overview.width / width
        val loupeTop = if (heldY < (roomTop + roomBottom) / 2) roomBottom - loupeHeight else roomTop
        val loupeAt = remember { Animatable(loupeTop) }
        LaunchedEffect(loupeTop, loupe > 0f) { if (loupe > 0f) loupeAt.animateTo(loupeTop, along()) else loupeAt.snapTo(loupeTop) }
        if (loupe > 0f) {
            val loupeShape = RoundedCornerShape(16.dp)
            Box(
                Modifier
                    .layout { measurable, _ ->
                        val placeable = measurable.measure(Constraints.fixed((screen.width - 2 * loupeSide).roundToInt(), loupeHeight.roundToInt()))
                        layout(wholeWidth, wholeHeight) { placeable.place(loupeSide.roundToInt(), loupeAt.value.roundToInt()) }
                    }
                    .graphicsLayer {
                        alpha = loupe
                        scaleX = 0.94f + 0.06f * loupe
                        scaleY = 0.94f + 0.06f * loupe
                        shadowElevation = 24.dp.toPx()
                        ambientShadowColor = shadow
                        spotShadowColor = shadow
                        shape = loupeShape
                        clip = true
                    }
                    .drawBehind {
                        drawRect(colors.background)
                        val scale = size.width / width
                        val span = size.height / scale
                        val first = (held - span / 2).coerceIn(0f, max(0f, longHeight - span)).toInt()
                        drawShot(shot.long?.tiles ?: listOf(shot.screen), width, 0f, first, span, null, 0f, 0f)
                        val y = (held - first) * scale
                        val shade = Color.Black.copy(alpha = 0.5f)
                        if (lastGripped == Edge.TOP) drawRect(shade, size = Size(size.width, y))
                        else drawRect(shade, topLeft = Offset(0f, y), size = Size(size.width, size.height - y))
                        val line = px(2.dp)
                        drawRect(colors.primary, topLeft = Offset(0f, y - line / 2), size = Size(size.width, line))
                        val grip = Size(px(48.dp), px(6.dp))
                        drawRoundRect(Color.White, topLeft = Offset((size.width - grip.width) / 2 - px(1.dp), y - grip.height / 2 - px(1.dp)), size = Size(grip.width + px(2.dp), grip.height + px(2.dp)), cornerRadius = CornerRadius(grip.height))
                        drawRoundRect(colors.primary, topLeft = Offset((size.width - grip.width) / 2, y - grip.height / 2), size = grip, cornerRadius = CornerRadius(grip.height / 2))
                        val stroke = 1.dp.toPx()
                        drawRoundRect(
                            border,
                            topLeft = Offset(stroke / 2, stroke / 2),
                            size = Size(size.width - stroke, size.height - stroke),
                            cornerRadius = CornerRadius(16.dp.toPx() - stroke / 2),
                            style = Stroke(stroke),
                        )
                    },
            )
        }

        AnimatedVisibility(
            place == Place.THUMB,
            enter = fadeIn(tween(260, delayMillis = 260)) + scaleIn(spring(dampingRatio = 0.8f, stiffness = 300f), initialScale = 0.7f, transformOrigin = TransformOrigin(0f, 1f)),
            exit = fadeOut(tween(180)) + scaleOut(tween(200), targetScale = 0.8f, transformOrigin = TransformOrigin(0f, 1f)),
            modifier = Modifier
                .layout { measurable, outer ->
                    val placeable = measurable.measure(outer.copy(minWidth = 0, minHeight = 0))
                    val now = rect.value
                    layout(wholeWidth, wholeHeight) {
                        placeable.place((now.right + px(10.dp)).roundToInt(), (now.bottom - placeable.height).roundToInt())
                    }
                }
                .graphicsLayer { translationX = drag + away.value },
        ) {
            GlassBox(colors.glassPanel, CircleShape, Modifier.insetHighlight(colors.isDark, null), shadow = 12.dp) {
                Column(Modifier.padding(2.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    RoundButton(R.drawable.ic_share, stringResource(R.string.shot_share), colors.foreground) { shutter.share(shot) }
                    RoundButton(R.drawable.ic_delete, stringResource(R.string.shot_delete), colors.destructive) {
                        shutter.delete(shot)
                        shot.place = Place.DELETED
                    }
                }
            }
        }

        AnimatedVisibility(
            place == Place.PREVIEW && !cropping && (shot.scrollId != null || shot.long != null),
            enter = fadeIn(tween(260, delayMillis = 100)) + slideInVertically(bars()) { -it / 2 },
            exit = fadeOut(tween(180)) + slideOutVertically(tween(240)) { -it / 2 },
            modifier = Modifier.align(Alignment.TopCenter).windowInsetsPadding(WindowInsets.statusBars).padding(top = 14.dp),
        ) {
            Segmented(
                listOf(Segment(false, stringResource(R.string.shot_screen)), Segment(true, stringResource(R.string.shot_full_page))),
                shot.full || shot.taking,
                { shutter.fullPage(shot, it) },
                Modifier.width(232.dp),
            )
        }
        AnimatedVisibility(
            place == Place.PREVIEW && !cropping,
            enter = fadeIn(tween(240, delayMillis = 80)) + scaleIn(spring(dampingRatio = 0.85f, stiffness = 360f), initialScale = 0.6f),
            exit = fadeOut(tween(160)) + scaleOut(tween(200), targetScale = 0.6f),
            modifier = Modifier.align(Alignment.TopEnd).clearOfSides().windowInsetsPadding(WindowInsets.statusBars).padding(top = 12.dp, end = 16.dp),
        ) {
            GlassBox(colors.glassPanel, CircleShape, Modifier.insetHighlight(colors.isDark, null), shadow = 12.dp) {
                Box(Modifier.padding(2.dp)) { RoundButton(R.drawable.ic_close, stringResource(R.string.shot_close), colors.foreground) { close() } }
            }
        }
        AnimatedVisibility(
            place == Place.PREVIEW,
            enter = fadeIn(tween(260, delayMillis = 80)) + slideInVertically(bars()) { it / 2 },
            exit = fadeOut(tween(180)) + slideOutVertically(tween(240)) { it / 2 },
            modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = barTop - 42.dp),
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                SavedLine(
                    when {
                        cropping -> Line.CROP
                        shot.taking -> Line.TAKING
                        else -> null
                    },
                    shot.saved,
                    // An uncropped full page cut at the size limit: its length in screens.
                    part = long?.takeIf { shot.showsFull && shot.rows == null && it.cut }?.let { max(1, (it.height / screenHeight).roundToInt()) },
                )
                Spacer(Modifier.height(10.dp))
                GlassBox(colors.glassPanel, CircleShape, Modifier.insetHighlight(colors.isDark, null), shadow = 12.dp) {
                    AnimatedContent(
                        cropping,
                        transitionSpec = { (fadeIn(tween(220, delayMillis = 60)) togetherWith fadeOut(tween(160))).using(androidx.compose.animation.SizeTransform(clip = false) { _, _ -> along() }) },
                        label = "shot-toolbar",
                    ) { crop ->
                        if (crop) {
                            Row(Modifier.padding(2.dp), verticalAlignment = Alignment.CenterVertically) {
                                TextButton(stringResource(R.string.shot_crop_cancel), colors.foreground, null) { shot.cropping = false }
                                Spacer(Modifier.width(2.dp))
                                TextButton(stringResource(R.string.shot_crop_whole), colors.foreground, null, enabled = draft.top > 0 || draft.bottom < longHeight.toInt()) {
                                    draft = Rows(0, longHeight.toInt())
                                }
                                Spacer(Modifier.width(2.dp))
                                TextButton(stringResource(R.string.shot_crop_done), colors.onPrimary, colors.primary) { shutter.crop(shot, draft) }
                            }
                        } else {
                            Row(Modifier.padding(2.dp), verticalAlignment = Alignment.CenterVertically) {
                                ToggleChip(shot.captioned, R.drawable.ic_label, stringResource(R.string.shot_caption)) { shutter.caption(shot, it) }
                                AnimatedVisibility(
                                    shot.popupsOffered,
                                    enter = expandHorizontally(bars(), expandFrom = Alignment.Start) + fadeIn(tween(220)),
                                    exit = shrinkHorizontally(bars(), shrinkTowards = Alignment.Start) + fadeOut(tween(160)),
                                ) {
                                    ToggleChip(shot.popups, R.drawable.ic_layers, stringResource(R.string.shot_popups)) { shutter.popups(shot, it) }
                                }
                                Box(Modifier.padding(horizontal = 4.dp).width(1.dp).height(20.dp).background(colors.border))
                                AnimatedVisibility(
                                    shot.showsFull,
                                    enter = expandHorizontally(bars(), expandFrom = Alignment.Start) + fadeIn(tween(220)),
                                    exit = shrinkHorizontally(bars(), shrinkTowards = Alignment.Start) + fadeOut(tween(160)),
                                ) {
                                    Row {
                                        RoundButton(R.drawable.ic_crop, stringResource(R.string.shot_crop), colors.foreground) { shot.cropping = true }
                                        Spacer(Modifier.width(2.dp))
                                    }
                                }
                                RoundButton(R.drawable.ic_edit, stringResource(R.string.shot_edit), colors.foreground) { shutter.edit(shot) }
                                Spacer(Modifier.width(2.dp))
                                RoundButton(R.drawable.ic_share, stringResource(R.string.shot_share), colors.foreground) { shutter.share(shot) }
                                Spacer(Modifier.width(2.dp))
                                RoundButton(R.drawable.ic_delete, stringResource(R.string.shot_delete), colors.destructive) {
                                    shutter.delete(shot)
                                    shot.place = Place.DELETED
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * Draws the shot at the card's width: [rows] rows of [tiles] from row [from], scrolled by [scroll], then the [caption]
 * ([captionHeight] rows), clipped by the card when off, or pinned [pinned] of its height over the card's bottom on a
 * full page. Only what is inside the card is drawn.
 */
private fun DrawScope.drawShot(
    tiles: List<ImageBitmap>,
    width: Float,
    scroll: Float,
    from: Int,
    rows: Float,
    caption: ImageBitmap?,
    captionHeight: Float,
    pinned: Float,
    alpha: Float = 1f,
) {
    val scale = size.width / width
    val wide = size.width.roundToInt()
    val start = from + scroll
    val end = min(from + rows, start + size.height / scale)
    var row = 0f
    for (tile in tiles) {
        val next = row + tile.height
        val a = max(row, start)
        val b = min(next, end)
        if (b > a) {
            val src = (a - row).roundToInt().coerceIn(0, tile.height - 1)
            val srcEnd = (b - row).roundToInt().coerceIn(src + 1, tile.height)
            val top = ((a - start) * scale).roundToInt()
            val bottom = ((b - start) * scale).roundToInt()
            drawImage(
                tile,
                srcOffset = IntOffset(0, src),
                srcSize = IntSize(tile.width, srcEnd - src),
                dstOffset = IntOffset(0, top),
                dstSize = IntSize(wide, (bottom - top).coerceAtLeast(1)),
                alpha = alpha,
                filterQuality = FilterQuality.Medium,
            )
        }
        row = next
    }
    if (caption == null || captionHeight <= 0f) return
    val tall = captionHeight * scale
    val y = min((from + rows - start) * scale, size.height - tall * pinned)
    if (y < size.height && y + tall > 0f) {
        drawImage(
            caption,
            dstOffset = IntOffset(0, y.roundToInt()),
            dstSize = IntSize(wide, tall.roundToInt()),
            alpha = alpha,
            filterQuality = FilterQuality.Medium,
        )
    }
}

/** Status that overrides the save state: the cropping hint, or a full page capture in progress. */
private enum class Line { CROP, TAKING }

/** Save status; [part]: screens kept of a page too long for a shot. */
@Composable
private fun SavedLine(line: Line?, saved: Saved, part: Int?) {
    val colors = appColors
    AnimatedContent(Triple(line, saved, part), transitionSpec = { fadeIn(tween(240)) togetherWith fadeOut(tween(160)) }, label = "shot-saved") { (over, now, screens) ->
        val text = when {
            over == Line.CROP -> stringResource(R.string.shot_crop_hint)
            over == Line.TAKING -> stringResource(R.string.shot_long_taking)
            now == Saved.Saving -> stringResource(R.string.shot_saving)
            now == Saved.Done -> if (screens != null) pluralStringResource(R.plurals.shot_saved_part, screens, screens) else stringResource(R.string.shot_saved)
            now is Saved.Not -> stringResource(R.string.shot_not_saved, now.why)
            else -> ""
        }
        Text(
            text,
            style = AppType.xsMedium,
            color = if (over == null && now is Saved.Not) colors.destructive else colors.mutedForeground,
            textAlign = TextAlign.Center,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 32.dp),
        )
    }
}

@Composable
private fun ToggleChip(on: Boolean, @DrawableRes icon: Int, label: String, onChange: (Boolean) -> Unit) {
    val colors = appColors
    val ground by animateColorAsState(if (on) colors.primary.copy(alpha = if (colors.isDark) 0.22f else 0.12f) else Color.Transparent, tween(220), label = "chip-ground")
    val ink by animateColorAsState(if (on) colors.primary else colors.mutedForeground, tween(220), label = "chip-ink")
    val tick by animateFloatAsState(if (on) 1f else 0f, spring(dampingRatio = 0.65f, stiffness = 450f), label = "chip-tick")
    Row(
        Modifier
            .height(36.dp)
            .pressable({ onChange(!on) }, shape = CircleShape, pressedScale = 0.94f, role = Role.Switch)
            .background(ground, CircleShape)
            .padding(start = 10.dp, end = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(Modifier.size(18.dp), contentAlignment = Alignment.Center) {
            AppIcon(icon, tint = ink, size = 18.dp, modifier = Modifier.scale(1f - 0.25f * tick).graphicsLayer { alpha = 1f - tick })
            AppIcon(R.drawable.ic_check, tint = ink, size = 18.dp, modifier = Modifier.scale(0.6f + 0.4f * tick).graphicsLayer { alpha = tick })
        }
        Text(label, style = AppType.sm.copy(fontWeight = FontWeight(600)), color = ink)
    }
}

/** Crop toolbar text button, on [ground] or plain. */
@Composable
private fun TextButton(text: String, ink: Color, ground: Color?, enabled: Boolean = true, onClick: () -> Unit) {
    val alpha by animateFloatAsState(if (enabled) 1f else 0.4f, tween(200), label = "crop-button")
    Box(
        Modifier
            .height(36.dp)
            .graphicsLayer { this.alpha = alpha }
            .pressable(onClick, enabled = enabled, shape = CircleShape, pressedScale = 0.94f)
            .then(if (ground != null) Modifier.background(ground, CircleShape) else Modifier)
            .padding(horizontal = 16.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, style = AppType.sm.copy(fontWeight = FontWeight(600)), color = ink)
    }
}

/** Round 36 dp toolbar button with the icon in [tint]. */
@Composable
private fun RoundButton(@DrawableRes icon: Int, description: String, tint: Color, onClick: () -> Unit) {
    Box(
        Modifier
            .size(36.dp)
            .pressable(onClick, shape = CircleShape, pressedScale = 0.9f)
            .semantics { contentDescription = description },
        contentAlignment = Alignment.Center,
    ) {
        AppIcon(icon, tint = tint, size = 18.dp)
    }
}

/** Crossfade between a shot with and without its pop-ups. */
private const val POPUPS_MS = 220
