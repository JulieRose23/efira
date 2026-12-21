package com.efira.app.ui.modem

import android.content.ClipData
import android.content.Intent
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.animation.togetherWith
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.windowInsetsBottomHeight
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.exclude
import androidx.compose.ui.focus.focusRequester
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.layout
import androidx.compose.ui.Alignment
import androidx.compose.ui.BiasAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.efira.app.EfiraApp
import com.efira.app.R
import com.efira.app.core.TrackMetric
import com.efira.app.map.ModemTrack
import com.efira.app.modem.ResolvedSim
import com.efira.app.modem.Rat
import com.efira.app.modem.Sample
import com.efira.app.modem.log.Cursor
import com.efira.app.modem.log.IndoorDot
import com.efira.app.modem.log.IndoorStep
import com.efira.app.modem.log.IndoorWalk
import com.efira.app.modem.log.ModemPlayer
import com.efira.app.modem.log.ModemSession
import com.efira.app.ui.components.ButtonKind
import com.efira.app.ui.components.GlassBox
import com.efira.app.ui.components.GlassModalSheet
import com.efira.app.ui.components.AppButton
import com.efira.app.ui.components.AppIcon
import com.efira.app.ui.components.AppTextField
import com.efira.app.ui.components.pressable
import com.efira.app.ui.glass.GlassState
import com.efira.app.ui.glass.glassSource
import com.efira.app.ui.theme.AppType
import com.efira.app.ui.theme.appColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Indoor state the modem page keeps while the map isn't showing the plan: [on], the plan for the next pin, the route
 * being walked and its next point, and a route being drawn.
 */
@Stable
internal class IndoorState {
    var on by mutableStateOf(false)

    /** The live plan: the picked one, a route's, or the last walk's when the page reopens. */
    var plan by mutableStateOf<IndoorStep.Plan?>(null)

    /** The route being walked (its plan is [plan]) and its next point to commit. */
    var route by mutableStateOf<IndoorFiles.Route?>(null)
    var point by mutableIntStateOf(0)

    /** A route being drawn. */
    var draft by mutableStateOf<RouteDraft?>(null)

    /**
     * The decoded plan bitmap and each plan's screen position, kept while the map toggles so the plan returns at once
     * where it was, without decoding and fitting again.
     */
    internal var picture by mutableStateOf<Pair<Long, ImageBitmap>?>(null)
    internal val views = HashMap<Long, PlanView>()
}

/** A route being drawn on [plan]: [name] of the route being edited (null: new), and its points in order. */
internal class RouteDraft(val plan: IndoorStep.Plan, val name: String?, val points: SnapshotStateList<Pair<Float, Float>>)

/** The plan's screen position: its top-left corner ([offset], page px) and page px per plan px. */
@Stable
internal class PlanView {
    var scale by mutableFloatStateOf(1f)
    var offset by mutableStateOf(Offset.Zero)
    var fitted = false
    var fitScale = 1f

    /** Moved or zoomed by a gesture (or to a route point): stays put from then on instead of being refitted. */
    var touched = false

    fun toScreen(x: Float, y: Float) = Offset(offset.x + x * scale, offset.y + y * scale)
    fun toPlan(at: Offset) = Offset((at.x - offset.x) / scale, (at.y - offset.y) / scale)

    /** Fits the whole plan into [width] × [height] page px from [top] down, with a small margin. */
    fun fit(planWidth: Int, planHeight: Int, width: Float, top: Float, height: Float) {
        if (planWidth <= 0 || planHeight <= 0 || width <= 0f || height <= 0f) return
        fitScale = min(width / planWidth, height / planHeight) * 0.92f
        scale = fitScale
        offset = Offset((width - planWidth * scale) / 2f, top + (height - planHeight * scale) / 2f)
        fitted = true
    }
}

/**
 * Indoor walk testing on the modem map. There is no GPS fix indoors: the plan is moved so the cross marks the position
 * and pinned there (or a pre-drawn route is walked, committing each point); readings between two pins are placed along
 * the straight line between them by time ([IndoorWalk.dots]), coloured like the map track. Everything, the plan image
 * included, goes into the log, so a log opened later shows its walks and the replay moment on them. The map page places
 * the parts ([IndoorPlanLayer], [IndoorBar], [IndoorMenu], [IndoorZoom], [IndoorSheets]); [IndoorUi] is their shared
 * state.
 */
@Stable
internal class IndoorUi(
    val indoor: IndoorState,
    private val context: android.content.Context,
    private val scope: kotlinx.coroutines.CoroutineScope,
) {
    /** The session shown (live, or the one the cursor is in) and the cursor; null: live. */
    var session by mutableStateOf<ModemSession?>(null)
    var cursor by mutableStateOf<Cursor?>(null)
    var walks by mutableStateOf<List<IndoorWalk>>(emptyList())
    var dots by mutableStateOf<List<IndoorDot>>(emptyList())

    /** The walk's serving cells in order of first service (for per-cell colours). */
    var walkCells by mutableStateOf<List<Long>>(emptyList())
    var image by mutableStateOf<ImageBitmap?>(null)

    /** The selected pin (or, while drawing a route, point). */
    var selected by mutableStateOf<Int?>(null)
    var routesOpen by mutableStateOf(false)
    var naming by mutableStateOf(false)
    var written by mutableIntStateOf(0)
    var now by mutableLongStateOf(System.currentTimeMillis())

    /**
     * The layer size and the map's free area (map page px): below the title card, above the bars. The layer extends
     * [inset] above the page, under the status bar, so its px are the page's plus [inset].
     */
    var area by mutableStateOf(IntSize.Zero)
    var freeTop by mutableFloatStateOf(0f)
    var freeBottom by mutableFloatStateOf(0f)
    var inset by mutableFloatStateOf(0f)
    internal var picking = PickFor.PLAN
    internal var pick: (PickFor) -> Unit = {}

    val held: Boolean get() = cursor != null
    val draft: RouteDraft? get() = indoor.draft
    val current: IndoorWalk? get() = if (held) null else walks.lastOrNull()?.takeIf { it.endAt == null }
    private val heldWalk: IndoorWalk?
        get() = cursor?.let { at -> walks.firstOrNull { it.covers(at.at) } ?: walks.lastOrNull { it.startAt <= at.at } ?: walks.firstOrNull() }
    val plan: IndoorStep.Plan?
        get() = draft?.plan ?: if (held) heldWalk?.plan else indoor.plan
    val walk: IndoorWalk?
        get() = when {
            draft != null -> null
            held -> heldWalk
            else -> current?.takeIf { it.plan.id == plan?.id } ?: walks.lastOrNull { it.plan.id == plan?.id }
        }
    val walking: Boolean get() = !held && draft == null && walk != null && walk === current
    val route: IndoorFiles.Route? get() = indoor.route?.takeIf { !held && draft == null && it.plan == plan?.id }
    val view: PlanView get() = indoor.views.getOrPut(plan?.id ?: 0L) { PlanView() }

    /** Whether the bar above the floating bar shows: live, with a plan. */
    val barShown: Boolean get() = !held && plan != null

    /** The position cross: a third of the way down the map's free area. */
    val cross: Offset get() = Offset(area.width / 2f, inset + freeTop + (freeBottom - freeTop).coerceAtLeast(0f) / 3f)

    fun fit() {
        val shown = plan ?: return
        view.fit(shown.width, shown.height, area.width.toFloat(), inset + freeTop, (freeBottom - freeTop).coerceAtLeast(1f))
    }

    /** Moves the plan so its point [x], [y] is under the cross. */
    fun moveTo(x: Float, y: Float) {
        val shown = view
        shown.touched = true
        val from = shown.offset
        val to = Offset(cross.x - x * shown.scale, cross.y - y * shown.scale)
        scope.launch {
            animate(0f, 1f, animationSpec = spring(dampingRatio = 1f, stiffness = 300f)) { value, _ -> shown.offset = from + (to - from) * value }
        }
    }

    // ── Actions ────────────────────────────────────────────────────────

    private fun write(step: IndoorStep) {
        val live = session?.takeIf { !held } ?: return
        live.addIndoor(System.currentTimeMillis(), step)
        written++
    }

    private fun ensurePlan(shown: IndoorStep.Plan, routeName: String?) {
        val live = session?.takeIf { !held } ?: return
        if (live.indoorUpTo().none { (it.value as? IndoorStep.Plan)?.id == shown.id }) {
            write(IndoorStep.Plan(shown.id, shown.name, shown.width, shown.height, shown.image, routeName))
        }
    }

    /**
     * Puts [shown] up for pinning (with route [walked] on it) as a new walk: the current one ends, even on the same
     * plan (a route walked after free pins on the same floor is a separate walk).
     */
    fun putUp(shown: IndoorStep.Plan, walked: IndoorFiles.Route?) {
        val going = current
        if (going != null && going.pins.isNotEmpty()) write(IndoorStep.End)
        indoor.draft = null
        indoor.plan = shown
        indoor.route = walked
        indoor.point = 0
        ensurePlan(shown, walked?.name)
    }

    fun pin() {
        val shown = plan ?: return
        val at = view.toPlan(cross)
        if (at.x < 0 || at.y < 0 || at.x > shown.width || at.y > shown.height) {
            Toast.makeText(context, R.string.indoor_off_plan, Toast.LENGTH_SHORT).show()
            return
        }
        ensurePlan(shown, null)
        write(IndoorStep.Pin(shown.id, at.x, at.y))
    }

    fun commit() {
        val shown = plan ?: return
        val walked = route ?: return
        val target = walked.points.getOrNull(indoor.point) ?: return
        ensurePlan(shown, walked.name)
        write(IndoorStep.Pin(shown.id, target.first, target.second, indoor.point))
        if (indoor.point < walked.points.lastIndex) indoor.point++
    }

    fun unpin(index: Int) {
        write(IndoorStep.Unpin(index))
        selected = null
    }

    fun endWalk() {
        if (current != null) write(IndoorStep.End)
        indoor.route = null
        indoor.point = 0
    }

    fun addPoint() {
        val drawing = draft ?: return
        val at = view.toPlan(cross)
        if (at.x < 0 || at.y < 0 || at.x > drawing.plan.width || at.y > drawing.plan.height) {
            Toast.makeText(context, R.string.indoor_off_plan, Toast.LENGTH_SHORT).show()
        } else {
            drawing.points.add(at.x to at.y)
        }
    }

    fun saveDraft(name: String? = draft?.name) {
        val drawing = draft ?: return
        if (name == null) {
            naming = true
            return
        }
        IndoorFiles.saveRoute(context, IndoorFiles.Route(name, drawing.plan.id, drawing.points.toList()))
        Toast.makeText(context, context.getString(R.string.indoor_route_saved, name), Toast.LENGTH_SHORT).show()
        naming = false
        indoor.draft = null
    }

    fun walkRoute(walked: IndoorFiles.Route) {
        routesOpen = false
        val routePlan = IndoorFiles.plan(context, walked.plan)
        if (routePlan == null) Toast.makeText(context, R.string.indoor_route_plan_gone, Toast.LENGTH_SHORT).show() else putUp(routePlan, walked)
    }

    fun editRoute(edited: IndoorFiles.Route) {
        routesOpen = false
        val routePlan = IndoorFiles.plan(context, edited.plan)
        if (routePlan == null) Toast.makeText(context, R.string.indoor_route_plan_gone, Toast.LENGTH_SHORT).show()
        else indoor.draft = RouteDraft(routePlan, edited.name, mutableStateListOf<Pair<Float, Float>>().apply { addAll(edited.points) })
    }

    fun newRoute(on: IndoorStep.Plan) {
        routesOpen = false
        IndoorFiles.save(context, on)
        indoor.draft = RouteDraft(on, null, mutableStateListOf())
    }

    /** Handles a picked file: a plan to pin on, or the plan of a route to draw. */
    fun picked(uri: android.net.Uri) {
        val purpose = picking
        scope.launch {
            runCatching { withContext(Dispatchers.IO) { IndoorFiles.import(context, uri) } }
                .onSuccess { loaded ->
                    when (purpose) {
                        PickFor.PLAN -> putUp(loaded, null)
                        PickFor.ROUTE -> indoor.draft = RouteDraft(loaded, null, mutableStateListOf())
                    }
                }
                .onFailure { Toast.makeText(context, context.getString(R.string.indoor_load_failed, it.message ?: it.javaClass.simpleName), Toast.LENGTH_LONG).show() }
        }
    }

    /** Shares the plan with the walk as an image through Android's share chooser. */
    fun export(title: String, legend: Legend?, cellNames: List<String>, numbers: Boolean) {
        val shown = plan ?: return
        val pins = walk?.pins.orEmpty()
        val shownDots = dots
        scope.launch {
            runCatching {
                val file = withContext(Dispatchers.IO) { IndoorExport.write(context, shown, pins, shownDots, numbers, title, legend, cellNames) }
                val uri = FileProvider.getUriForFile(context, context.packageName + ".files", file)
                val send = Intent(Intent.ACTION_SEND).setType("image/png")
                    .putExtra(Intent.EXTRA_STREAM, uri)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    .also { it.clipData = ClipData.newRawUri(file.name, uri) }
                context.startActivity(Intent.createChooser(send, context.getString(R.string.indoor_export)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }.onFailure { Toast.makeText(context, context.getString(R.string.indoor_export_failed, it.message ?: it.javaClass.simpleName), Toast.LENGTH_LONG).show() }
        }
    }
}

/**
 * Indoor's shared state for the map page, kept current: the walks of [session] (live, or the log's at [cursor]),
 * [slot]'s readings on the shown walk coloured by [metric] and [legends] like the map track, the plan bitmap and its
 * position.
 */
@Composable
internal fun rememberIndoorUi(
    services: EfiraApp.Services,
    indoor: IndoorState,
    session: ModemSession?,
    cursor: Cursor?,
    slot: Int,
    metric: TrackMetric,
    legends: Legends,
    nsaLeg: Boolean,
    nrOnly: Boolean = false,
): IndoorUi {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val ui = remember(indoor) { IndoorUi(indoor, context, scope) }
    ui.session = session
    ui.cursor = cursor
    val noData = appColors.mutedForeground.copy(alpha = 1f).toArgb()
    val revision by services.modem.revision.collectAsStateWithLifecycle()
    val live = cursor == null
    // Walks are recomputed as steps arrive (the live session's revision) and when one is written.
    val stepCount = session?.indoorCount ?: 0
    LaunchedEffect(session, stepCount, ui.written) {
        val source = session
        ui.walks = if (source == null) emptyList() else withContext(Dispatchers.Default) { IndoorWalk.of(source.indoorUpTo()) }
    }
    // On reopening, the current (or last) walk is shown.
    LaunchedEffect(live, ui.walks.size) {
        if (live && indoor.plan == null) (ui.current ?: ui.walks.lastOrNull())?.plan?.let { indoor.plan = it }
    }
    val walk = ui.walk
    LaunchedEffect(session, walk, slot, metric, legends, nsaLeg, nrOnly, noData, if (live) revision else 0L) {
        val source = session
        if (walk == null || source == null || walk.pins.size < 2) {
            ui.dots = emptyList()
            ui.walkCells = emptyList()
            return@LaunchedEffect
        }
        val (found, cells) = withContext(Dispatchers.Default) {
            val samples = source.samplesUpTo(slot)
            val order = LinkedHashMap<Long, Int>()
            val from = walk.pins.first().at
            val to = walk.pins.last().at
            for (sample in samples) {
                if (sample.at < from) continue
                if (sample.at >= to) break
                sample.cellId?.let { if (it !in order) order[it] = order.size }
            }
            fun colorOf(sample: Sample): Int {
                if (metric == TrackMetric.CELL) return sample.cellId?.let { order[it] }?.let(ModemTrack::cellColor) ?: noData
                val (value, rat) = ModemTrack.valueOf(sample, metric, nsaLeg) ?: return noData
                val key = LegendKey.of(levelOf(metric), rat)
                return legends.of(key).color(value, betterUp = !key.level.worseUp).toArgb()
            }
            // Cells are ordered over every reading, so their colours stay put when NR-only hides some dots.
            walk.dots(if (nrOnly) samples.filter(ModemTrack::hasNr) else samples, ::colorOf) to order.keys.toList()
        }
        ui.dots = found
        ui.walkCells = cells
    }
    val plan = ui.plan
    // A bitmap kept from before shows at once; another is decoded (and kept).
    val kept = indoor.picture?.takeIf { it.first == plan?.id }?.second
    if (kept != null && ui.image !== kept) ui.image = kept
    LaunchedEffect(plan?.id) {
        val shown = plan ?: run { ui.image = null; return@LaunchedEffect }
        if (indoor.picture?.first == shown.id) return@LaunchedEffect
        ui.image = null
        val decoded = withContext(Dispatchers.IO) { IndoorFiles.bitmap(shown)?.asImageBitmap() }
        ui.image = decoded
        if (decoded != null) indoor.picture = shown.id to decoded
    }
    // Fit the whole plan into the map's free area until a gesture moves it, refitting as the area changes (the bar
    // above the floating bar growing in, a panel appearing) so the plan follows smoothly. Runs after any composition
    // once everything is known: an effect keyed on them could run before the bitmap or the bars were in.
    val freeKnown = ui.freeBottom > ui.freeTop
    if (plan != null && ui.image != null && ui.area != IntSize.Zero && freeKnown && !ui.view.touched) {
        val free = ui.freeTop to ui.freeBottom
        SideEffect { if (free.first == ui.freeTop && free.second == ui.freeBottom) ui.fit() }
    }
    // Walking a route: its next point goes under the cross.
    val route = ui.route
    LaunchedEffect(route?.name, indoor.point, ui.image != null, ui.area, freeKnown) {
        val target = route?.points?.getOrNull(indoor.point) ?: return@LaunchedEffect
        if (ui.image == null || ui.area == IntSize.Zero || !freeKnown) return@LaunchedEffect
        ui.moveTo(target.first, target.second)
    }
    LaunchedEffect(plan?.id, ui.draft, walk?.pins?.size) { ui.selected = null }
    // Time since the last pin, ticking each second.
    val walking = ui.walking
    LaunchedEffect(walking) {
        while (walking) {
            ui.now = System.currentTimeMillis()
            delay(1_000)
        }
    }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri -> uri?.let(ui::picked) }
    ui.pick = { purpose ->
        ui.picking = purpose
        runCatching { pick.launch(arrayOf("image/*", "application/pdf")) }
    }
    return ui
}

/**
 * The floor plan in place of the map, under the map's panels (which blur it via [glass]), with the walk, the cross
 * (live) or the replay moment (log), and pin numbers unless [pinsShown] is off. Drag pans, pinch zooms, double tap
 * fits; a tap selects a pin, or on a log's reading holds the page at its moment ([onMoment]).
 */
@Composable
internal fun IndoorPlanLayer(ui: IndoorUi, glass: GlassState, pinsShown: Boolean, onMoment: (Long) -> Unit, modifier: Modifier = Modifier) {
    val colors = appColors
    val density = LocalDensity.current
    androidx.activity.compose.BackHandler(ui.selected != null || ui.draft != null) {
        if (ui.selected != null) ui.selected = null else ui.indoor.draft = null
    }
    val onTap by rememberUpdatedState { tap: Offset ->
        val reach = with(density) { 24.dp.toPx() }
        fun nearest(points: List<Offset>): Int? = points.withIndex()
            .map { (index, point) -> index to hypot(point.x - tap.x, point.y - tap.y) }
            .filter { it.second <= reach }.minByOrNull { it.second }?.first
        val drawing = ui.draft
        val walk = ui.walk
        when {
            drawing != null -> ui.selected = nearest(drawing.points.map { ui.view.toScreen(it.first, it.second) })
            ui.held -> {
                val dots = ui.dots
                val found = nearest(dots.map { ui.view.toScreen(it.x, it.y) })
                if (found != null) onMoment(dots[found].at)
            }
            ui.walking && walk != null -> ui.selected = nearest(walk.pins.map { ui.view.toScreen(it.x, it.y) })
        }
        Unit
    }
    // Every pin number in both colours, laid out once: the default cache (8) would re-lay a longer walk's every frame.
    val measurer = rememberTextMeasurer(cacheSize = 128)
    val plan = ui.plan
    // The selected pin's (or point's) ring fades in and out in place; after a delete, where it was.
    val picked = ui.selected?.let { index ->
        ui.draft?.points?.getOrNull(index)?.let { Offset(it.first, it.second) } ?: ui.walk?.pins?.getOrNull(index)?.let { Offset(it.x, it.y) }
    }
    val ringAt = remember { mutableStateOf<Offset?>(null) }
    if (picked != null) ringAt.value = picked
    val ring by androidx.compose.animation.core.animateFloatAsState(if (picked != null) 1f else 0f, tween(RING_MS), label = "indoor ring")
    // Under the status bar too, like the map: the page itself starts below it.
    val statusTop = WindowInsets.statusBars.getTop(density)
    // The plan's background, also under the status bar.
    val ground = colors.muted.copy(alpha = 0.5f).compositeOver(colors.background)
    SideEffect { ui.inset = statusTop.toFloat() }
    Box(
        modifier
            .layout { measurable, constraints ->
                val placeable = measurable.measure(constraints.copy(minHeight = constraints.minHeight + statusTop, maxHeight = constraints.maxHeight + statusTop))
                layout(constraints.maxWidth, constraints.maxHeight) { placeable.place(0, -statusTop) }
            }
            .onSizeChanged { ui.area = it },
    ) {
        Box(
            // What the panels over the plan blur ([glass]): its plain background (no map showing through before a plan
            // exists), then the plan.
            Modifier.fillMaxSize().glassSource(glass)
                .background(ground)
                .pointerInput(plan?.id) {
                    detectTransformGestures { centroid, pan, zoom, _ ->
                        val view = ui.view
                        view.touched = true
                        val scale = (view.scale * zoom).coerceIn(view.fitScale * 0.5f, max(view.fitScale * 16f, 4f))
                        view.offset = centroid - (centroid - view.offset) * (scale / view.scale) + pan
                        view.scale = scale
                    }
                }
                // A tap handler not restarted as readings arrive (a tap waits for a possible second one meanwhile).
                .pointerInput(Unit) { detectTapGestures(onDoubleTap = { ui.view.touched = false; ui.fit() }, onTap = { onTap(it) }) },
        ) {
            val bitmap = ui.image
            // A freshly decoded bitmap fades in (a kept one shows at once).
            val picture = remember(plan?.id) { Animatable(if (bitmap != null) 1f else 0f) }
            LaunchedEffect(plan?.id, bitmap != null) { if (bitmap != null) picture.animateTo(1f, tween(PICTURE_IN_MS)) }
            if (bitmap != null && plan != null) {
                Canvas(Modifier.fillMaxSize().graphicsLayer { alpha = picture.value }) {
                    val view = ui.view
                    withTransform({
                        translate(view.offset.x, view.offset.y)
                        scale(view.scale, view.scale, Offset.Zero)
                    }) { drawImage(bitmap, filterQuality = FilterQuality.Medium) }
                    val moment = ui.cursor?.at
                    val drawing = ui.draft
                    drawWalk(
                        view, ui.walk?.pins.orEmpty(), ui.dots, moment, pinsShown, ui.selected.takeIf { drawing == null },
                        ui.route?.points, ui.indoor.point, drawing?.points, ui.selected.takeIf { drawing != null }, measurer, colors.primary,
                    )
                    val ringPlace = ringAt.value
                    if (ring > 0f && ringPlace != null) drawCircle(RING_COLOR.copy(alpha = ring), 13.dp.toPx(), view.toScreen(ringPlace.x, ringPlace.y), style = Stroke(2.dp.toPx()))
                    if (!ui.held) drawCross(ui.cross)
                    if (moment != null) ui.walk?.placeAt(moment)?.let { (x, y) -> drawMoment(view.toScreen(x, y)) }
                }
            }
        }
        // The status bar area gets the plan's background (the page's own, darker, would stand out as a black band); a plan
        // moved under it would hide the icons.
        Box(Modifier.fillMaxWidth().height(with(density) { statusTop.toDp() }).background(ground))
        val top = with(density) { (ui.inset + ui.freeTop).toDp() }
        val bottom = with(density) { (ui.area.height - ui.inset - ui.freeBottom).coerceAtLeast(0f).toDp() }
        androidx.compose.animation.AnimatedVisibility(
            plan == null,
            Modifier.fillMaxSize().padding(top = top, bottom = bottom),
            enter = androidx.compose.animation.fadeIn(tween(EMPTY_IN_MS)) + androidx.compose.animation.scaleIn(tween(EMPTY_IN_MS), initialScale = 0.96f),
            exit = androidx.compose.animation.fadeOut(tween(EMPTY_OUT_MS)) + androidx.compose.animation.scaleOut(tween(EMPTY_OUT_MS), targetScale = 0.96f),
        ) {
            // Above centre: the free area ends at the floating bar, below the legend and zoom, so a centred card would sit
            // visually low.
            Box(Modifier.fillMaxSize(), contentAlignment = BiasAlignment(0f, -0.4f)) {
                if (!ui.held) {
                    NoPlan(Modifier, onPlan = { ui.pick(PickFor.PLAN) }, onRoutes = { ui.routesOpen = true }, onExit = { ui.indoor.on = false })
                } else {
                    GlassBox(colors.glassSheet, RoundedCornerShape(12.dp), Modifier.padding(24.dp), shadow = 4.dp) {
                        Text(stringResource(R.string.indoor_no_plan_in_log), style = AppType.sm, color = colors.mutedForeground, modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp))
                    }
                }
            }
        }
    }
}

@Composable
internal fun IndoorBar(ui: IndoorUi, modifier: Modifier = Modifier) {
    if (ui.held || ui.plan == null) return
    val drawing = ui.draft
    val route = ui.route
    val chosen = ui.selected
    val kind = when {
        drawing != null -> if (chosen != null) BarKind.POINT else BarKind.DRAFT
        chosen != null && ui.walking -> BarKind.PIN_PICKED
        route != null -> BarKind.ROUTE
        else -> BarKind.PIN
    }
    // Switching bar modes crossfades (and the height animates); within a mode the text and buttons update at once
    // (the time since the last pin ticks each second).
    androidx.compose.animation.AnimatedContent(
        BarState(kind, drawing, route, chosen), modifier, contentKey = { it.kind },
        transitionSpec = {
            (androidx.compose.animation.fadeIn(tween(BAR_SWAP_IN_MS, delayMillis = BAR_SWAP_OUT_MS / 2)) togetherWith
                androidx.compose.animation.fadeOut(tween(BAR_SWAP_OUT_MS))).using(androidx.compose.animation.SizeTransform(clip = false))
        },
        label = "indoor bar",
    ) { shown ->
        val walk = ui.walk
        when (shown.kind) {
            BarKind.DRAFT, BarKind.POINT -> {
                val drawn = shown.drawing ?: return@AnimatedContent
                Panel(stringResource(R.string.indoor_hint_draft, drawn.points.size)) {
                    val point = shown.chosen
                    if (shown.kind == BarKind.POINT && point != null) {
                        AppButton(stringResource(R.string.indoor_cancel), { ui.selected = null }, Modifier.weight(1f), kind = ButtonKind.OUTLINE)
                        AppButton(stringResource(R.string.indoor_delete_point, point + 1), {
                            if (point in drawn.points.indices) drawn.points.removeAt(point)
                            ui.selected = null
                        }, Modifier.weight(1f), icon = R.drawable.ic_delete)
                    } else {
                        AppButton(stringResource(R.string.indoor_cancel), { ui.indoor.draft = null }, kind = ButtonKind.OUTLINE)
                        AppButton(stringResource(R.string.indoor_add_point), ui::addPoint, Modifier.weight(1f), icon = R.drawable.ic_add)
                        AppButton(stringResource(R.string.indoor_save), { ui.saveDraft() }, kind = ButtonKind.OUTLINE, enabled = drawn.points.size >= 2)
                    }
                }
            }
            BarKind.PIN_PICKED -> Panel(null) {
                val pin = shown.chosen ?: 0
                AppButton(stringResource(R.string.indoor_cancel), { ui.selected = null }, Modifier.weight(1f), kind = ButtonKind.OUTLINE)
                AppButton(stringResource(R.string.indoor_delete_pin, pin + 1), { ui.unpin(pin) }, Modifier.weight(1f), icon = R.drawable.ic_delete)
            }
            BarKind.ROUTE -> {
                val walked = shown.route ?: return@AnimatedContent
                val committed = walk?.pins?.count { it.point >= 0 } ?: 0
                // The last point is committed and the cross is still on it: another commit would pin it twice.
                val done = committed > 0 && walk?.pins?.lastOrNull()?.point == walked.points.lastIndex && ui.indoor.point == walked.points.lastIndex
                Panel(
                    if (done) stringResource(R.string.indoor_hint_route_done, walked.points.size)
                    else stringResource(R.string.indoor_hint_route, ui.indoor.point + 1, walked.points.size),
                ) {
                    val step = androidx.compose.foundation.layout.PaddingValues(horizontal = 14.dp)
                    AppButton("", { if (ui.indoor.point > 0) ui.indoor.point-- }, kind = ButtonKind.OUTLINE, icon = R.drawable.ic_previous, enabled = ui.indoor.point > 0, iconGap = 0.dp, contentPadding = step)
                    AppButton(stringResource(R.string.indoor_commit), ui::commit, Modifier.weight(1f), icon = R.drawable.ic_check, enabled = !done)
                    AppButton("", { if (ui.indoor.point < walked.points.lastIndex) ui.indoor.point++ }, kind = ButtonKind.OUTLINE, icon = R.drawable.ic_next, enabled = ui.indoor.point < walked.points.lastIndex, iconGap = 0.dp, contentPadding = step)
                }
            }
            BarKind.PIN -> {
                val pins = if (ui.walking) walk?.pins.orEmpty() else emptyList()
                Panel(
                    if (pins.isEmpty()) stringResource(R.string.indoor_hint_first)
                    else stringResource(R.string.indoor_hint_pins, pins.size, elapsed(ui.now - pins.last().at)),
                ) {
                    AppButton(stringResource(R.string.indoor_pin), ui::pin, Modifier.weight(1f), icon = R.drawable.ic_location)
                }
            }
        }
    }
}

/** The bar's modes; the outgoing one is kept while it fades out after its state has gone. */
private enum class BarKind { PIN, PIN_PICKED, ROUTE, DRAFT, POINT }

private class BarState(val kind: BarKind, val drawing: RouteDraft?, val route: IndoorFiles.Route?, val chosen: Int?)

private const val BAR_SWAP_IN_MS = 200
private const val BAR_SWAP_OUT_MS = 120

/** Plan zoom controls in place of the map buttons (compass and location mean nothing on a plan). */
@Composable
internal fun IndoorZoom(ui: IndoorUi, modifier: Modifier = Modifier) {
    val colors = appColors
    fun zoom(by: Float) {
        val view = ui.view
        view.touched = true
        val scale = (view.scale * by).coerceIn(view.fitScale * 0.5f, max(view.fitScale * 16f, 4f))
        val centre = ui.cross
        view.offset = centre - (centre - view.offset) * (scale / view.scale)
        view.scale = scale
    }
    GlassBox(colors.glassControl, RoundedCornerShape(8.dp), modifier, shadow = 2.dp) {
        Column {
            Box(Modifier.size(34.dp).pressable({ zoom(1.5f) }, shape = RoundedCornerShape(8.dp)), contentAlignment = Alignment.Center) {
                AppIcon(R.drawable.ic_plus, tint = colors.foreground, size = 16.dp, description = stringResource(R.string.map_zoom_in))
            }
            Box(Modifier.width(34.dp).height(1.dp).background(colors.border))
            Box(Modifier.size(34.dp).pressable({ zoom(1 / 1.5f) }, shape = RoundedCornerShape(8.dp)), contentAlignment = Alignment.Center) {
                AppIcon(R.drawable.ic_minus, tint = colors.foreground, size = 16.dp, description = stringResource(R.string.map_zoom_out))
            }
        }
    }
}

@Composable
internal fun androidx.compose.foundation.layout.ColumnScope.IndoorMenu(
    ui: IndoorUi, settings: com.efira.app.core.Settings, onExport: () -> Unit, onClose: () -> Unit,
) {
    val pinsShown by settings.indoorPins.state.collectAsStateWithLifecycle()
    if (!ui.held) {
        LayersButton(R.drawable.ic_floor_plan, stringResource(R.string.indoor_load_plan)) {
            onClose()
            ui.pick(PickFor.PLAN)
        }
        LayersButton(R.drawable.ic_navigation, stringResource(R.string.indoor_routes)) {
            onClose()
            ui.routesOpen = true
        }
        val going = ui.current
        if (going != null && (going.pins.isNotEmpty() || ui.indoor.route != null)) {
            LayersButton(R.drawable.ic_stop_circle, stringResource(R.string.indoor_end_walk)) {
                onClose()
                ui.endWalk()
            }
        }
        MenuLine()
    }
    LayersButton(if (pinsShown) R.drawable.ic_view else R.drawable.ic_view_off, stringResource(R.string.indoor_pin_numbers)) {
        settings.indoorPins.set(!pinsShown)
    }
    if (ui.plan != null && ui.draft == null) {
        LayersButton(R.drawable.ic_share, stringResource(R.string.indoor_export)) {
            onClose()
            onExport()
        }
    }
}

@Composable
internal fun LayersButton(icon: Int, text: String, onClick: () -> Unit) {
    val colors = appColors
    Row(
        Modifier.fillMaxWidth().height(44.dp).pressable(onClick, shape = RoundedCornerShape(6.dp), pressedScale = 0.99f).padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        AppIcon(icon, tint = colors.foreground, size = 16.dp)
        Text(text, style = AppType.sm, color = colors.foreground, maxLines = 1)
    }
}

@Composable
internal fun IndoorSheets(ui: IndoorUi) {
    RoutesSheet(
        ui.routesOpen, ui.plan.takeIf { !ui.held && ui.draft == null },
        onWalk = ui::walkRoute,
        onEdit = ui::editRoute,
        onNewHere = ui::newRoute,
        onNewFile = {
            ui.routesOpen = false
            ui.pick(PickFor.ROUTE)
        },
        onDismiss = { ui.routesOpen = false },
    )
    RouteNameSheet(ui.naming, onDismiss = { ui.naming = false }) { name -> ui.saveDraft(name) }
}

internal enum class PickFor { PLAN, ROUTE }

/** Fade-in of a freshly decoded plan bitmap, ms. */
private const val PICTURE_IN_MS = 220

/** Fade of the no-plan card, ms. */
private const val EMPTY_IN_MS = 220
private const val EMPTY_OUT_MS = 160

/** Fade of the selection ring, ms. */
private const val RING_MS = 160


/** "3 s", "1:05". */
private fun elapsed(ms: Long): String {
    val seconds = (ms / 1000).coerceAtLeast(0)
    return if (seconds < 60) "$seconds s" else "%d:%02d".format(seconds / 60, seconds % 60)
}

@Composable
private fun Panel(hint: String?, buttons: @Composable androidx.compose.foundation.layout.RowScope.() -> Unit) {
    val colors = appColors
    GlassBox(colors.glassSheet, RoundedCornerShape(16.dp), Modifier.fillMaxWidth(), shadow = 8.dp) {
        Column(Modifier.fillMaxWidth().padding(12.dp)) {
            if (hint != null) Text(hint, style = AppType.xs, color = colors.mutedForeground, modifier = Modifier.padding(start = 4.dp, end = 4.dp, bottom = 10.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically, content = buttons)
        }
    }
}

@Composable
private fun NoPlan(modifier: Modifier, onPlan: () -> Unit, onRoutes: () -> Unit, onExit: () -> Unit) {
    val colors = appColors
    Box(modifier.padding(horizontal = 42.dp).widthIn(max = 384.dp)) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            AppIcon(R.drawable.ic_floor_plan, tint = colors.primary, size = 32.dp)
            Text(stringResource(R.string.indoor_empty_title), style = AppType.base.copy(fontWeight = FontWeight(600)), color = colors.foreground, modifier = Modifier.padding(top = 10.dp))
            Text(stringResource(R.string.indoor_empty_text), style = AppType.sm, color = colors.mutedForeground, textAlign = TextAlign.Center, modifier = Modifier.padding(top = 6.dp, bottom = 16.dp))
            AppButton(stringResource(R.string.indoor_load_plan), onPlan, Modifier.fillMaxWidth(), icon = R.drawable.ic_floor_plan)
            Spacer(Modifier.height(8.dp))
            AppButton(stringResource(R.string.indoor_walk_route), onRoutes, Modifier.fillMaxWidth(), kind = ButtonKind.OUTLINE, icon = R.drawable.ic_navigation)
            Spacer(Modifier.height(4.dp))
            AppButton(stringResource(R.string.indoor_exit), onExit, Modifier.fillMaxWidth(), kind = ButtonKind.GHOST, icon = R.drawable.ic_map)
        }
    }
}

@Composable
private fun RoutesSheet(
    visible: Boolean,
    here: IndoorStep.Plan?,
    onWalk: (IndoorFiles.Route) -> Unit,
    onEdit: (IndoorFiles.Route) -> Unit,
    onNewHere: (IndoorStep.Plan) -> Unit,
    onNewFile: () -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = appColors
    val context = LocalContext.current
    var routes by remember { mutableStateOf<List<IndoorFiles.Route>>(emptyList()) }
    LaunchedEffect(visible) { if (visible) routes = withContext(Dispatchers.IO) { IndoorFiles.routes(context) } }
    GlassModalSheet(visible, onDismiss) {
        Column(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 16.dp)) {
            Text(stringResource(R.string.indoor_routes_title), style = AppType.base.copy(fontWeight = FontWeight(600)), color = colors.foreground, modifier = Modifier.padding(bottom = 10.dp))
            if (routes.isEmpty()) Text(stringResource(R.string.indoor_routes_none), style = AppType.sm, color = colors.mutedForeground, modifier = Modifier.padding(bottom = 12.dp))
            for (route in routes) {
                Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Column(Modifier.weight(1f)) {
                        Text(route.name, style = AppType.sm.copy(fontWeight = FontWeight(600)), color = colors.foreground, maxLines = 1)
                        Text(stringResource(R.string.indoor_route_points, route.points.size), style = AppType.xs, color = colors.mutedForeground)
                    }
                    AppButton(stringResource(R.string.indoor_route_walk), { onWalk(route) }, height = 34.dp, contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 12.dp))
                    AppButton(stringResource(R.string.indoor_route_edit), { onEdit(route) }, kind = ButtonKind.OUTLINE, height = 34.dp, contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 12.dp))
                    Box(
                        Modifier.size(34.dp).pressable({
                            IndoorFiles.deleteRoute(context, route.name)
                            routes = IndoorFiles.routes(context)
                        }, shape = RoundedCornerShape(8.dp)),
                        contentAlignment = Alignment.Center,
                    ) { AppIcon(R.drawable.ic_delete, tint = colors.destructive, size = 18.dp, description = stringResource(R.string.indoor_route_delete)) }
                }
            }
            Spacer(Modifier.height(8.dp))
            if (here != null) {
                AppButton(stringResource(R.string.indoor_route_new_here), { onNewHere(here) }, Modifier.fillMaxWidth(), kind = ButtonKind.OUTLINE, icon = R.drawable.ic_add)
                Spacer(Modifier.height(8.dp))
            }
            AppButton(stringResource(R.string.indoor_route_new_file), onNewFile, Modifier.fillMaxWidth(), kind = ButtonKind.OUTLINE, icon = R.drawable.ic_floor_plan)
        }
    }
}

@Composable
private fun RouteNameSheet(visible: Boolean, onDismiss: () -> Unit, onSave: (String) -> Unit) {
    val colors = appColors
    var name by remember(visible) { mutableStateOf("") }
    // Focus at once so the keyboard comes up with the sheet.
    val focus = remember { androidx.compose.ui.focus.FocusRequester() }
    LaunchedEffect(visible) {
        if (!visible) return@LaunchedEffect
        delay(250)
        runCatching { focus.requestFocus() }
    }
    GlassModalSheet(visible, onDismiss) {
        Column(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 16.dp)) {
            Text(stringResource(R.string.indoor_route_name), style = AppType.base.copy(fontWeight = FontWeight(600)), color = colors.foreground, modifier = Modifier.padding(bottom = 10.dp))
            AppTextField(name, { name = it }, stringResource(R.string.indoor_route_name), Modifier.fillMaxWidth().focusRequester(focus))
            AppButton(stringResource(R.string.indoor_save), { onSave(name.trim()) }, Modifier.fillMaxWidth().padding(top = 12.dp), enabled = name.isNotBlank())
            // Keeps the field above the keyboard.
            Spacer(Modifier.windowInsetsBottomHeight(WindowInsets.ime.exclude(WindowInsets.navigationBars)))
        }
    }
}

// ── Drawing ─────────────────────────────────────────────────────────────

/** The selection ring around a pin or point. */
private val RING_COLOR = Color(0xFFE5484D)

/** Pin number text, white on the accent. */
private val PIN_TEXT = TextStyle(fontSize = 10.sp, fontWeight = FontWeight(700), color = Color.White)

/**
 * The walk over the plan at screen sizes regardless of zoom: the path between pins, the readings on it (faint after
 * [moment]), numbered pins ([selected] ringed); a route's points ([routePoints], [target] next) or a route being drawn
 * ([draft], [draftSelected]).
 */
private fun DrawScope.drawWalk(
    view: PlanView,
    pins: List<com.efira.app.modem.log.IndoorPin>,
    dots: List<IndoorDot>,
    moment: Long?,
    numbers: Boolean,
    selected: Int?,
    routePoints: List<Pair<Float, Float>>?,
    target: Int,
    draft: List<Pair<Float, Float>>?,
    draftSelected: Int?,
    measurer: TextMeasurer,
    accent: Color,
) {
    val line = Color(0xCC1F1E1D)
    val halo = Color.White.copy(alpha = 0.85f)
    fun polyline(points: List<Offset>, color: Color, width: Float, dashed: Boolean) {
        val dashes = if (dashed) PathEffect.dashPathEffect(floatArrayOf(6.dp.toPx(), 5.dp.toPx())) else null
        for (index in 0 until points.size - 1) {
            drawLine(halo, points[index], points[index + 1], width + 2.dp.toPx(), StrokeCap.Round)
            drawLine(color, points[index], points[index + 1], width, StrokeCap.Round, dashes)
        }
    }
    fun label(text: String, at: Offset, color: Color) {
        val laid = measurer.measure(text, PIN_TEXT.copy(color = color))
        drawText(laid, topLeft = Offset(at.x - laid.size.width / 2f, at.y - laid.size.height / 2f))
    }
    // A route: dashed path, points as numbered rings (the next one filled).
    val routeShown = draft ?: routePoints
    if (routeShown != null) {
        val points = routeShown.map { view.toScreen(it.first, it.second) }
        polyline(points, accent.copy(alpha = 0.6f), 2.dp.toPx(), dashed = true)
        points.forEachIndexed { index, point ->
            val next = draft == null && index == target
            val chosen = draft != null && index == draftSelected
            drawCircle(Color.White, 10.dp.toPx(), point)
            if (next || chosen) drawCircle(accent, 10.dp.toPx(), point) else drawCircle(accent, 9.dp.toPx(), point, style = Stroke(2.dp.toPx()))
            label("${index + 1}", point, if (next || chosen) Color.White else accent)
        }
    }
    val pinPoints = pins.map { view.toScreen(it.x, it.y) }
    polyline(pinPoints, line, 1.5.dp.toPx(), dashed = false)
    val radius = 4.dp.toPx()
    val rim = Color(0x590B0F12)
    for (dot in dots) {
        val point = view.toScreen(dot.x, dot.y)
        // Visible ones only: a long walk zoomed in is thousands of dots.
        if (point.x < -radius || point.y < -radius || point.x > size.width + radius || point.y > size.height + radius) continue
        val past = moment == null || dot.at <= moment
        val alpha = if (past) 1f else 0.25f
        drawCircle(Color(dot.color).copy(alpha = alpha), radius, point)
        drawCircle(rim.copy(alpha = rim.alpha * alpha), radius, point, style = Stroke(1f))
    }
    if (numbers) {
        pinPoints.forEachIndexed { index, point ->
            drawCircle(Color.White, 10.dp.toPx(), point)
            drawCircle(accent, 8.5.dp.toPx(), point)
            label("${index + 1}", point, Color.White)
        }
    }
}

/** The position cross: two lines with a gap, on a white halo so it shows on any plan. */
private fun DrawScope.drawCross(at: Offset) {
    val arm = 14.dp.toPx()
    val gap = 4.dp.toPx()
    val ink = Color(0xFF1F1E1D)
    for ((color, width) in listOf(Color.White to 4.dp.toPx(), ink to 1.5.dp.toPx())) {
        drawLine(color, Offset(at.x - arm, at.y), Offset(at.x - gap, at.y), width, StrokeCap.Round)
        drawLine(color, Offset(at.x + gap, at.y), Offset(at.x + arm, at.y), width, StrokeCap.Round)
        drawLine(color, Offset(at.x, at.y - arm), Offset(at.x, at.y - gap), width, StrokeCap.Round)
        drawLine(color, Offset(at.x, at.y + gap), Offset(at.x, at.y + arm), width, StrokeCap.Round)
    }
    drawCircle(ink, 1.5.dp.toPx(), at)
}

/** The replay moment's position on the path: the phone dot, as on the map. */
private fun DrawScope.drawMoment(at: Offset) {
    drawCircle(Color(0x330B0F12), 11.dp.toPx(), at)
    drawCircle(Color.White, 8.dp.toPx(), at)
    drawCircle(Color(0xFF4893C3), 6.dp.toPx(), at)
}

/** Renders the plan with the walk as an image at the plan's own size, with the legend in a corner. */
internal object IndoorExport {
    fun write(
        context: android.content.Context,
        plan: IndoorStep.Plan,
        pins: List<com.efira.app.modem.log.IndoorPin>,
        dots: List<IndoorDot>,
        numbers: Boolean,
        title: String,
        legend: Legend?,
        cells: List<String>,
    ): File {
        val source = IndoorFiles.bitmap(plan) ?: throw IllegalStateException("the plan's picture")
        val bitmap = source.copy(android.graphics.Bitmap.Config.ARGB_8888, true)
        source.recycle()
        val canvas = android.graphics.Canvas(bitmap)
        val unit = max(bitmap.width, bitmap.height) / 400f
        val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
        // The path.
        paint.style = android.graphics.Paint.Style.STROKE
        paint.strokeCap = android.graphics.Paint.Cap.ROUND
        for (index in 0 until pins.size - 1) {
            paint.color = 0xD9FFFFFF.toInt()
            paint.strokeWidth = unit * 1.4f
            canvas.drawLine(pins[index].x, pins[index].y, pins[index + 1].x, pins[index + 1].y, paint)
            paint.color = 0xCC1F1E1D.toInt()
            paint.strokeWidth = unit * 0.6f
            canvas.drawLine(pins[index].x, pins[index].y, pins[index + 1].x, pins[index + 1].y, paint)
        }
        // The readings.
        for (dot in dots) {
            paint.style = android.graphics.Paint.Style.FILL
            paint.color = dot.color
            canvas.drawCircle(dot.x, dot.y, unit * 1.6f, paint)
            paint.style = android.graphics.Paint.Style.STROKE
            paint.strokeWidth = unit * 0.25f
            paint.color = 0x590B0F12
            canvas.drawCircle(dot.x, dot.y, unit * 1.6f, paint)
        }
        // The pins.
        if (numbers) {
            val text = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                color = android.graphics.Color.WHITE
                textSize = unit * 3.4f
                textAlign = android.graphics.Paint.Align.CENTER
                typeface = android.graphics.Typeface.DEFAULT_BOLD
            }
            pins.forEachIndexed { index, pin ->
                paint.style = android.graphics.Paint.Style.FILL
                paint.color = android.graphics.Color.WHITE
                canvas.drawCircle(pin.x, pin.y, unit * 4f, paint)
                paint.color = 0xFF144E77.toInt()
                canvas.drawCircle(pin.x, pin.y, unit * 3.4f, paint)
                canvas.drawText("${index + 1}", pin.x, pin.y - (text.descent() + text.ascent()) / 2f, text)
            }
        }
        drawLegend(canvas, unit, title, legend, cells)
        val dir = File(context.cacheDir, "share").apply { mkdirs() }
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val file = File(dir, "indoor-${plan.name.replace(Regex("[^A-Za-z0-9._-]+"), "-").take(40)}-$stamp.png")
        file.outputStream().use { bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
        return file
    }

    /** The legend in the top-right corner on white: the metric's name, then its ranges (or the cells) with colours. */
    private fun drawLegend(canvas: android.graphics.Canvas, planUnit: Float, title: String, legend: Legend?, cells: List<String>) {
        val unit = planUnit * 1.5f
        val rows: List<Pair<Int, String>> = legend?.let { shown -> shown.colors.indices.map { shown.colors[it].toArgb() to rangeText(shown, it) } }
            ?: cells.take(12).mapIndexed { index, name -> ModemTrack.cellColor(index) to name }
        val text = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFF1F1E1D.toInt()
            textSize = unit * 3.2f
        }
        val bold = android.graphics.Paint(text).apply { typeface = android.graphics.Typeface.DEFAULT_BOLD }
        val line = unit * 4.6f
        val pad = unit * 2.5f
        val width = pad * 2 + max(bold.measureText(title), (rows.maxOfOrNull { text.measureText(it.second) } ?: 0f) + unit * 5f)
        val height = pad * 2 + line * (rows.size + 1)
        val right = canvas.width - unit * 3f
        val top = unit * 3f
        val box = android.graphics.RectF(right - width, top, right, top + height)
        val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { color = 0xF2FFFFFF.toInt() }
        canvas.drawRoundRect(box, unit * 2f, unit * 2f, paint)
        paint.style = android.graphics.Paint.Style.STROKE
        paint.strokeWidth = unit * 0.25f
        paint.color = 0x331F1E1D
        canvas.drawRoundRect(box, unit * 2f, unit * 2f, paint)
        paint.style = android.graphics.Paint.Style.FILL
        var baseline = top + pad + line * 0.75f
        canvas.drawText(title, box.left + pad, baseline, bold)
        for ((color, label) in rows) {
            baseline += line
            paint.color = color
            canvas.drawCircle(box.left + pad + unit * 1.6f, baseline - line * 0.25f, unit * 1.6f, paint)
            canvas.drawText(label, box.left + pad + unit * 5f, baseline, text)
        }
    }
}
