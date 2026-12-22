package com.efira.app.ui.modem

import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.findRootCoordinates
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.flowWithLifecycle
import com.efira.app.R
import com.efira.app.EfiraApp
import com.efira.app.core.CellFiles
import com.efira.app.core.FileSite
import com.efira.app.core.GpsSource
import com.efira.app.core.TrackMetric
import com.efira.app.map.FileSiteLayer
import com.efira.app.map.MapEngine
import com.efira.app.map.ModemTrack
import com.efira.app.map.ModemTrackView
import com.efira.app.modem.FileCellIndex
import com.efira.app.modem.ModemState
import com.efira.app.modem.Rat
import com.efira.app.modem.ResolvedSim
import com.efira.app.modem.taStepM
import com.efira.app.modem.log.Cursor
import com.efira.app.modem.log.ModemSession
import com.efira.app.ui.components.GlassBox
import com.efira.app.ui.components.AppIcon
import com.efira.app.ui.components.pressable
import com.efira.app.ui.files.FileSearchButton
import com.efira.app.ui.files.FileSearchPanel
import com.efira.app.ui.files.FileSiteCard
import com.efira.app.ui.files.FilesMenuSection
import com.efira.app.ui.files.OpenFileSite
import com.efira.app.ui.files.PlacingSite
import com.efira.app.ui.files.SitePin
import com.efira.app.ui.files.SitePlacingBar
import com.efira.app.ui.files.rememberFileActions
import com.efira.app.ui.glass.GlassState
import com.efira.app.ui.glass.LocalGlass
import com.efira.app.ui.theme.AppType
import com.efira.app.ui.theme.appColors
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.withContext
import androidx.compose.ui.unit.sp
import com.efira.app.core.MapStyleId
import com.efira.app.core.MapVariant
import androidx.compose.ui.draw.shadow
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.launch

/** The map engine and glass lent by the screen that hosts the map, plus state shared with this page. */
@Stable
class ModemMapHost(
    val engine: MapEngine,
    val glass: GlassState,
) {
    /** Slots whose tracks are drawn (two in Car mode); ModemLinks draws lines only for these. */
    var slots by mutableStateOf<List<Int>?>(null)

    /** One-shot: fit the camera to the track (or the phone) once there is one. */
    var fitWanted by mutableStateOf(false)

    /** The camera follows the phone; a map gesture clears it. */
    var following by mutableStateOf(true)

    /** One-shot request to open a file site; the map page clears it. */
    var fileWanted by mutableStateOf<com.efira.app.modem.FileMatch?>(null)

    /** One-shot request to show a collected cell's site, or the way to put it in its place; the map page clears it. */
    var collectedWanted by mutableStateOf<com.efira.app.core.CollectedCell?>(null)

    /** One-shot request to fit a whole file; the map page clears it. */
    var fileShown by mutableStateOf<CellFiles.Entry?>(null)

    /** The glass to blur instead of the map while something covers it (the floor plan), else null. */
    var glassOver by mutableStateOf<GlassState?>(null)
}

/** The modem map page for the modem page's session: the recording one or an opened log. */
@Composable
internal fun ModemMapPage(
    host: ModemMapHost,
    services: EfiraApp.Services,
    state: ModemState,
    sims: List<ResolvedSim>,
    sim: ResolvedSim?,
    simPicked: Int,
    onSim: (Int) -> Unit,
    /** What IMS voice is registered over (VoLTE…), after the network in the title; null leaves it out. */
    voice: String?,
    /** Served from a satellite: a satellite before the network type in the title. */
    satellite: Boolean,
    session: ModemSession?,
    cursor: Cursor?,
    /** The floating bar's top, measured from the bottom of the screen. */
    overBar: Dp,
    onLive: () -> Unit,
    /** Opens the logs sheet. */
    onLogs: () -> Unit,
    /** Holds the live reading; null when there is nothing to hold or it is already held. */
    onHold: (() -> Unit)?,
    /** Map only, panels hidden; [onBare] changes it. */
    bare: Boolean,
    onBare: (Boolean) -> Unit,
    /** A track dot tapped, with its time. */
    onMoment: (Long) -> Unit,
    /** Bars above the floating bar; given the free area's top (screen px) and the bars' total height. */
    bars: @Composable androidx.compose.foundation.layout.ColumnScope.(top: () -> Float, height: () -> Float) -> Unit,
    /** The bars whose tabs, swiped aside, stand over this map; its legend and buttons make way. */
    tabs: List<PopupStash>,
    /** Car mode, if on: the map is [bare] under it and every tap goes to [onBare]. */
    car: CarState? = null,
    /** The floor plan replaces the map while [IndoorState.on]. */
    indoor: IndoorState? = null,
    /** The modem head card: this page gives it the title bar, glass, plan and fade; the head reports where it ends. */
    head: ModemHead,
    /** Beside the modem pages in a wide window (WideColumns): no head card over it, the modem's own bars under it. */
    embedded: Boolean = false,
    /** Px the modem's bars take over the page's bottom while [embedded], as far as [barsEnd]; read at layout. */
    lift: () -> Int = { 0 },
    /** Where those bars end, px from the window's left: what stands further right stays down. */
    barsEnd: () -> Int = { 0 },
    /** Where the floating bar ends, px from the window's left, for a column beginning under it ([embedded]). */
    barEnd: () -> Int = { 0 },
    /** The map controls' corner button: opens the map over the window, or with [fullscreen] puts it back beside the pages. */
    onFullscreen: (() -> Unit)? = null,
    fullscreen: Boolean = false,
) {
    val colors = appColors
    val density = LocalDensity.current
    val engine = host.engine
    val settings = services.settings
    val handovers by settings.modemMapHandovers.state.collectAsStateWithLifecycle()
    LaunchedEffect(handovers) { engine.setModemHandovers(handovers) }
    val metric by settings.modemMapMetric.state.collectAsStateWithLifecycle()
    val nsaChoice by settings.modemMapNsaLeg.state.collectAsStateWithLifecycle()
    val nrOnly by settings.modemMapNrOnly.state.collectAsStateWithLifecycle()
    // NR-only colours NSA by its leg: the anchor's value at a dot shown for its NR would mislead.
    val nsaLeg = nsaChoice || nrOnly
    // Track labels are built (with the track) only while one of them is on.
    val values by settings.modemMapValues.state.collectAsStateWithLifecycle()
    val speedDown by settings.modemMapSpeedDown.state.collectAsStateWithLifecycle()
    val speedUp by settings.modemMapSpeedUp.state.collectAsStateWithLifecycle()
    // A track coloured by a rate labels it as that direction's speed.
    val rated = metric == TrackMetric.DOWN || metric == TrackMetric.UP
    val labelParts = com.efira.app.map.TrackLabelLayers.Parts(
        unit = if (values && metric != TrackMetric.CELL && !rated) metricUnit(metric, Rat.LTE).orEmpty() else null,
        down = speedDown || (values && metric == TrackMetric.DOWN), up = speedUp || (values && metric == TrackMetric.UP),
        cells = values && metric == TrackMetric.CELL,
    )
    LaunchedEffect(labelParts) { engine.setModemLabelParts(labelParts) }
    val labelled = labelParts.any
    val valued = labelParts.unit != null
    val labelDown = labelParts.down
    val labelUp = labelParts.up
    // Car mode's SIM order wins: its first SIM's track is the main one, the second goes beside it.
    val carSlots = car?.slots.orEmpty()
    val slot = carSlots.firstOrNull() ?: sim?.sim?.slot ?: simPicked
    val slot2 = carSlots.getOrNull(1)
    val trackSlots = listOfNotNull(slot, slot2)
    LaunchedEffect(trackSlots) { host.slots = trackSlots }
    // Per-SIM legends (a SIM's own over those for all SIMs).
    val legends = rememberLegends(services, slot)
    val legends2 = rememberLegends(services, slot2)
    // In NSA with the NR-leg option on, the legend is the NR leg's.
    val rat = if (nsaLeg && sim?.sim?.mode == com.efira.app.modem.NetworkMode.NR_NSA) Rat.NR else sim?.primary?.cell?.rat ?: Rat.LTE
    val noData = colors.mutedForeground.copy(alpha = 1f).toArgb()

    // Built off the main thread: again as a recording grows (at most every 1.5 s), once for a log.
    var track by remember { mutableStateOf(ModemTrackView.NONE) }
    // Track cells that a file names, resolved where each first served.
    var names by remember { mutableStateOf<Map<Long, com.efira.app.modem.ResolvedCell>>(emptyMap()) }
    // Every track cell as resolved where it first served.
    var seen by remember { mutableStateOf<Map<Long, com.efira.app.modem.ResolvedCell>>(emptyMap()) }
    val live = cursor?.log == null
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    // SIM switch: the old track fades out (150 ms) while the next is built, then the next fades in (250 ms). Only the
    // opacity changes, a plain number, so the map lays nothing out again.
    val trackFade = remember { Animatable(1f) }
    LaunchedEffect(engine) { snapshotFlow { trackFade.value }.collect(engine::setModemTrackOpacity) }
    DisposableEffect(engine) { onDispose { engine.setModemTrackOpacity(1f) } }
    // A past moment mutes the track after it, except at the first reading (a log just opened).
    val passed = cursor?.let { it.at.takeIf { at -> at > (it.session.firstReadingAt ?: it.session.firstAt) } }
    LaunchedEffect(engine, passed) { engine.setModemMoment(passed) }
    var trackSlot by remember { mutableStateOf<Int?>(null) }
    var trackNrOnly by remember { mutableStateOf<Boolean?>(null) }
    // Cell names per SIM, kept for the session so switching SIMs back doesn't unpack the log again.
    val namings = remember(session) { HashMap<Int, CellNaming>() }
    LaunchedEffect(engine, live) { engine.setModemLabelFade(!live) }
    LaunchedEffect(session, slot, slot2, metric, legends, legends2, nsaLeg, nrOnly, noData, live, labelled, valued, labelDown, labelUp) {
        val shown = session
        if (shown == null) {
            track = ModemTrackView.NONE
            engine.setModemTrack2(MapEngine.EMPTY, MapEngine.EMPTY)
            engine.setModemLabels(MapEngine.EMPTY)
            names = emptyMap()
            seen = emptyMap()
            trackFade.snapTo(1f)
            return@LaunchedEffect
        }
        // NR-only changes dots along the whole track: swapped in with the SIM switch's fade.
        val swap = track.size > 0 && ((trackSlot != null && trackSlot != slot) || (trackNrOnly != null && trackNrOnly != nrOnly))
        val fadeOut = if (swap) launch { trackFade.animateTo(0f, tween(TRACK_OUT_MS, easing = TRACK_EASE)) } else null
        val naming = namings.getOrPut(slot) { CellNaming() }
        // Updates during a build collapse into the newest; none while the app is off screen.
        val updates: Flow<Long> = if (live) services.modem.revision.flowWithLifecycle(lifecycle).conflate() else flowOf(0L)
        updates.collect {
            val (view, samples, labelJson) = withContext(Dispatchers.Default) {
                val places = shown.placesUpTo()
                val samples = shown.samplesUpTo(slot)
                // Each dot by its technology's legend (the NR leg's in NSA, unless turned off).
                val built = ModemTrack.build(places, samples, metric, { value, measured ->
                    val key = LegendKey.of(levelOf(metric), measured)
                    legends.of(key).color(value, betterUp = !key.level.worseUp).toArgb()
                }, noData, nsaLeg, nrOnly)
                val number: ((com.efira.app.modem.Sample) -> Double?)? = if (valued) { sample -> ModemTrack.valueOf(sample, metric, nsaLeg)?.first } else null
                val labelledSamples = if (nrOnly) samples.filter(ModemTrack::hasNr) else samples
                Triple(built, samples, if (labelled) com.efira.app.map.TrackLabels.geoJson(places, labelledSamples, number, labelDown, labelUp) else MapEngine.EMPTY)
            }
            // Two SIMs in Car mode: offset each track to its side of the road, enough to part the dots at this zoom.
            val zoom = engine.zoom
            val latitude = state.location?.lat ?: view.bounds?.get(1) ?: 0.0
            val beside = if (slot2 == null) null else withContext(Dispatchers.Default) {
                val other = ModemTrack.build(shown.placesUpTo(), shown.samplesUpTo(slot2), metric, { value, measured ->
                    val key = LegendKey.of(levelOf(metric), measured)
                    legends2.of(key).color(value, betterUp = !key.level.worseUp).toArgb()
                }, noData, nsaLeg, nrOnly)
                val metres = CAR_TRACK_ASIDE_DP * EQUATOR_METRES * kotlin.math.cos(Math.toRadians(latitude)) / (512.0 * Math.pow(2.0, zoom))
                val left = view.points.aside(metres)
                val right = other.points.aside(-metres)
                listOf(left.dots(), left.marks(view.marks), right.dots(), right.marks(other.marks))
            }
            // Swap the track in once the old one has faded out, then fade it in; cell naming comes after, not before.
            fadeOut?.join()
            track = view
            trackSlot = slot
            trackNrOnly = nrOnly
            if (beside != null) {
                engine.setModemTrack(beside[0], beside[1], view.points)
                engine.setModemTrack2(beside[2], beside[3])
            } else {
                engine.setModemTrack(view.dots, view.marks, view.points)
                engine.setModemTrack2(MapEngine.EMPTY, MapEngine.EMPTY)
            }
            engine.setModemLabels(labelJson)
            if (trackFade.value < 1f && !trackFade.isRunning) launch { trackFade.animateTo(1f, tween(TRACK_IN_MS, easing = TRACK_EASE)) }
            // Known names first, the rest as they are found.
            naming.known().let { (found, all) -> names = found; seen = all }
            val (found, all) = withContext(Dispatchers.Default) { naming.name(view.cells, samples, shown, slot, services.modem) }
            names = found
            seen = all
            // Rebuild a long track less often: each update re-sends all its dots to the map.
            if (live) delay(UPDATE_MS * (1 + view.size / LONG_TRACK_DOTS))
        }
    }
    val fileIndex by services.cellFiles.index.collectAsStateWithLifecycle()
    LaunchedEffect(session, slot, fileIndex) {
        val naming = namings[slot] ?: return@LaunchedEffect
        withContext(Dispatchers.Default) { naming.match(if (session?.meta?.anonymous == true) FileCellIndex.EMPTY else fileIndex) }
        naming.known().let { (found, all) -> names = found; seen = all }
    }
    val servingKey = sim?.primary?.file?.let(::mastKey)
    val looks by com.efira.app.core.NetworkLooks.chosen.collectAsStateWithLifecycle()
    LaunchedEffect(names, servingKey, looks) {
        val files = names.values.mapNotNull { it.file }.distinctBy(::mastKey)
        val glows = files.map { file -> file.site.mast.let { Glow(it.lon, it.lat, it.network.look.hex, mastKey(file)) } }
        engine.setModemServed(servedJson(glows, servingKey))
    }
    LaunchedEffect(looks) { engine.redrawFileMarks() }

    val phone = state.location
    LaunchedEffect(host.fitWanted, track.bounds, phone != null) {
        if (!host.fitWanted) return@LaunchedEffect
        // A camera move before the map is up is lost.
        while (engine.cameraPosition() == null) delay(100)
        val bounds = track.bounds
        val wide = bounds != null && com.efira.app.modem.Geo.distance(bounds[1], bounds[0], bounds[3], bounds[2]) > FIT_METRES
        when {
            wide && bounds != null -> {
                host.following = false
                engine.fitTo(listOf(bounds[1] to bounds[0], bounds[3] to bounds[2]) + listOfNotNull(phone?.let { it.lat to it.lon }), maxZoom = 16.5)
            }
            phone != null -> {
                host.following = true
                engine.flyTo(phone.lat, phone.lon, zoom = FOLLOW_ZOOM, animate = false)
            }
            else -> return@LaunchedEffect
        }
        host.fitWanted = false
    }
    val courseUp by settings.carCourseUp.state.collectAsStateWithLifecycle()
    val carCourse = car?.course?.takeIf { courseUp }
    // A held moment's camera goes with the dot, once it has come to it (until comes[0], uptime ms; 0: not following).
    // Live places and a course to turn to take a move of their own.
    val comes = remember { longArrayOf(0L) }
    LaunchedEffect(phone?.lat, phone?.lon, host.following, carCourse) {
        if (!host.following || host.fitWanted || phone == null) {
            comes[0] = 0L
            engine.untie()
            return@LaunchedEffect
        }
        val now = android.os.SystemClock.uptimeMillis()
        if (comes[0] == 0L) comes[0] = now + MapEngine.MOVE_MS
        val left = (comes[0] - now).toInt()
        if (left <= 0 && cursor != null && carCourse == null) engine.tie()
        else engine.follow(phone.lat, phone.lon, durationMs = if (left > 0 && cursor != null) left else MapEngine.MOVE_MS, bearing = carCourse)
    }
    DisposableEffect(engine) { onDispose(engine::untie) }
    // Widened over the window or put back beside the pages: once there, the followed phone is centred in the new room.
    val phoneNow by androidx.compose.runtime.rememberUpdatedState(phone)
    val regionSeen = remember { booleanArrayOf(false) }
    LaunchedEffect(embedded) {
        if (!regionSeen[0]) {
            regionSeen[0] = true
            return@LaunchedEffect
        }
        delay(HEAD_MORPH_MS.toLong())
        val place = phoneNow ?: return@LaunchedEffect
        if (host.following && !host.fitWanted) engine.follow(place.lat, place.lon, durationMs = MapEngine.MOVE_MS, bearing = carCourse)
    }
    // Car mode has no locate button, so the camera returns to the phone after CAR_FOLLOW_AGAIN_MS. Leaving restores
    // north up and a single track.
    val inCar = car != null
    LaunchedEffect(inCar, phone != null) {
        if (!inCar || phone == null) return@LaunchedEffect
        while (engine.cameraPosition() == null) delay(100)
        host.fitWanted = false
        host.following = true
        engine.flyTo(phone.lat, phone.lon, zoom = FOLLOW_ZOOM, animate = false, bearing = carCourse)
    }
    LaunchedEffect(inCar, host.following) {
        if (!inCar || host.following) return@LaunchedEffect
        delay(CAR_FOLLOW_AGAIN_MS)
        host.following = true
    }
    DisposableEffect(engine, inCar) {
        onDispose {
            if (!inCar) return@onDispose
            engine.resetNorth()
            engine.setModemTrack2(MapEngine.EMPTY, MapEngine.EMPTY)
            engine.setCarMarks(MapEngine.EMPTY)
        }
    }
    val carMarks = car?.marks
    LaunchedEffect(engine, carMarks) {
        val places = carMarks?.filterNotNull().orEmpty()
        engine.setCarMarks(
            if (places.isEmpty()) MapEngine.EMPTY
            else places.joinToString(",", """{"type":"FeatureCollection","features":[""", "]}") { """{"type":"Feature","geometry":{"type":"Point","coordinates":[${it.lon},${it.lat}]},"properties":{}}""" },
        )
    }
    // Bare, a tapped dot, flag or site brings back only what tells of it: the head card, the replay bars, the site's card.
    // A map tap or Back takes them away again; a panel opened from them brings the rest back ([dress]).
    var told by remember { mutableStateOf(false) }
    // The dot [told] is of, to be kept clear of what came back over the map; with the tap's time, so each tap is looked at.
    var toldDot by remember { mutableStateOf<Pair<com.efira.app.modem.LatLon, Long>?>(null) }
    val bareThen by androidx.compose.runtime.rememberUpdatedState(bare)
    // A log's marks, live too, not under Car mode's own marks. A tapped flag leaves the camera; live, it holds there.
    MapMarkFlags(engine, session.takeIf { car == null }, services.modem.revision) { at ->
        host.following = false
        if (bareThen) told = true
        if (services.modemPlayer.cursor.value == null) services.modemPlayer.hold(at) else services.modemPlayer.seek(at)
    }
    // A tapped track dot stops following, so the camera stays put.
    val moment by androidx.compose.runtime.rememberUpdatedState(onMoment)
    val carNow by androidx.compose.runtime.rememberUpdatedState(car)
    val carTap by androidx.compose.runtime.rememberUpdatedState(onBare)
    val dress = remember { { if (bareThen && carNow == null) carTap(false) } }
    DisposableEffect(engine) {
        engine.onModemTrackClick = { at ->
            // In Car mode a track tap is a plain map tap.
            if (carNow != null) {
                carTap(true)
            } else {
                host.following = false
                if (bareThen) {
                    told = true
                    toldDot = engine.trackDotTapped?.let { it to android.os.SystemClock.uptimeMillis() }
                }
                moment(at)
            }
        }
        onDispose { engine.onModemTrackClick = null }
    }
    DisposableEffect(engine) {
        val stop = { host.following = false }
        engine.addGestureListener(stop)
        onDispose { engine.removeGestureListener(stop) }
    }
    var bearing by remember { mutableDoubleStateOf(engine.bearing) }
    var pitch by remember { mutableDoubleStateOf(engine.pitch) }
    DisposableEffect(engine) {
        val frame = {
            bearing = engine.bearing
            pitch = engine.pitch
        }
        engine.addFrameListener(frame)
        onDispose { engine.removeFrameListener(frame) }
    }

    // The floating bar is 40 dp tall, 8 dp under [overBar]; the credits button is centred on it. top: 12 dp under the
    // head card, 0 until the card is laid out.
    val cardless by androidx.compose.runtime.rememberUpdatedState(embedded)
    val top by remember(head, density) {
        derivedStateOf {
            val gap = with(density) { 12.dp.roundToPx() }
            if (cardless) head.rootTop + gap else if (head.mapEnd > 0) head.rootTop + head.mapEnd + gap else 0
        }
    }
    val barEndNow by androidx.compose.runtime.rememberUpdatedState(barEnd)
    var bottom by remember { mutableIntStateOf(0) }
    var rootHeight by remember { mutableIntStateOf(0) }
    // Px from the window's left: beside the modem pages (embedded) the camera centres in the map's column.
    var pageLeft by remember { mutableIntStateOf(0) }
    // Px from its right: under the system's bar there.
    var pageRight by remember { mutableIntStateOf(0) }
    var pageEnd by remember { mutableIntStateOf(0) }
    val barsEndNow by androidx.compose.runtime.rememberUpdatedState(barsEnd)
    // 1 over the modem's bars, 0 clear of them; moved there, as the widest of them comes or goes.
    val legendOver = overBarsBy { pageLeft + with(density) { 12.dp.toPx() } < barsEndNow() }
    val buttonsOver = overBarsBy { pageEnd - with(density) { BUTTONS_ROOM.toPx() } < barsEndNow() }
    // overBar from before going bare keeps the credits button in place. A plain holder, not state: set in composition.
    val dressedOverBar = remember { arrayOf(overBar) }
    if (!bare) dressedOverBar[0] = overBar
    val creditsBottom = with(density) { (dressedOverBar[0] - 8.dp - 20.dp - ATTRIBUTION_HALF).roundToPx() }
    // Observed, not keys: the legend moves on every frame of a bar's animation.
    LaunchedEffect(engine, creditsBottom) {
        snapshotFlow { carNow?.room to listOf(top, bottom, rootHeight, pageLeft, pageRight) + barEndNow() }.collect { (room, own) ->
            val (top, bottom, rootHeight, left, right) = own
            // Beside the pages the column may begin left of the floating bar's end; the credits button stands after it.
            val credits = if (cardless) maxOf(left, barEndNow()) else left
            // In Car mode its own card and bar set the padding.
            if (room != null) engine.setPadding(room.top, room.bottom, attributionLeft = true, left = room.left, right = room.right)
            else if (rootHeight > 0) engine.setPadding(top, (rootHeight - bottom).coerceAtLeast(0), attributionLeft = true, attributionBottom = creditsBottom, left = left, right = right, iconSide = credits)
        }
    }

    val gps by settings.modemGps.state.collectAsStateWithLifecycle()
    val gpsGuard by settings.gpsGuard.state.collectAsStateWithLifecycle()
    // Spoofing applies to the live place only, not a log's.
    val spoofing by services.modem.phonePlace.spoofing.collectAsStateWithLifecycle(initialValue = null)
    val spoofed = spoofing?.takeIf { gps != GpsSource.NETWORK && cursor == null }
    var layersOpen by remember { mutableStateOf(false) }
    var gpsOpen by remember { mutableStateOf(false) }
    var marksOpen by remember { mutableStateOf(false) }
    var gpsTest by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
    var cellsOpen by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
    // ID formats of the map's SIM; NR split at the gNB ID length learned for the network.
    val pciFormat = settings.pciFormat.collect(slot)
    val nciShow = rememberNciShow(services, slot)
    val idFormats = rememberIdFormats(services, slot)
    // The track's SIM as CSV: written off the main thread from the session as it is now, then shared.
    val exportContext = androidx.compose.ui.platform.LocalContext.current
    val exportScope = androidx.compose.runtime.rememberCoroutineScope()
    var exporting by remember { mutableStateOf(false) }
    val exportTrack: () -> Unit = export@{
        val shown = session ?: return@export
        if (exporting) return@export
        val exportSlot = trackSlot ?: slot
        val naming = namings.getOrPut(exportSlot) { CellNaming() }
        val log = cursor?.log?.name
        val simCount = sims.size
        exporting = true
        exportScope.launch {
            val zone = java.time.ZoneId.systemDefault()
            val saved = withContext(Dispatchers.IO) {
                runCatching {
                    val places = shown.placesUpTo()
                    val samples = shown.samplesUpTo(exportSlot)
                    // Cells the map has not resolved yet (a log just opened) are read now, so no row lacks its PCI or channel.
                    val cells = naming.all(samples.mapNotNull { it.cellId }.distinct(), samples, shown, exportSlot, services.modem)
                    TrackCsv.save(exportContext, TrackCsv.fileName(log, shown.firstAt, exportSlot, simCount, zone)) { out ->
                        TrackCsv.write(out, exportSlot, places, samples, cells, nciShow, idFormats, zone)
                    }
                }
            }
            exporting = false
            saved.onSuccess { TrackCsv.share(exportContext, it) }.onFailure {
                android.widget.Toast.makeText(
                    exportContext, exportContext.getString(R.string.modem_map_export_failed, it.message.orEmpty()), android.widget.Toast.LENGTH_LONG,
                ).show()
            }
        }
    }
    // A file's site name, else the cell ID (NR split at the learned gNB ID length).
    val cellTitle: (Long) -> String = remember(names, seen, nciShow, idFormats) {
        { cell -> names[cell]?.file?.site?.name ?: cellIdentity(cell, seen[cell]?.cell, nciShow, idFormats) }
    }
    LaunchedEffect(track, cellTitle, labelParts.cells) {
        val runs = track.runs
        val json = if (labelParts.cells) withContext(Dispatchers.Default) { com.efira.app.map.TrackLabels.cellsJson(runs, cellTitle) } else MapEngine.EMPTY
        engine.setModemCellLabels(json)
    }
    // Only cells with a dot on screen, refreshed when the map rests, the track grows or the moment moves. Null: all (a
    // track not coloured by cell, or the map not up yet).
    var inView by remember { mutableStateOf<Set<Int>?>(null) }
    var rested by remember { mutableIntStateOf(0) }
    DisposableEffect(engine) {
        val idle: () -> Unit = { rested++ }
        engine.addIdleListener(idle)
        onDispose { engine.removeIdleListener(idle) }
    }
    LaunchedEffect(track, metric, rested, passed) {
        if (metric != TrackMetric.CELL) {
            inView = null
            return@LaunchedEffect
        }
        val bounds = engine.visibleBounds() ?: return@LaunchedEffect
        val points = track.points
        inView = withContext(Dispatchers.Default) { points.cellsWithin(bounds, if (passed == null) points.size else points.upTo(passed)) }
    }
    // From the track's fixes, so logs have it too.
    val motionShown by settings.modemMapMotion.state.collectAsStateWithLifecycle()
    var motion by remember { mutableStateOf<Double?>(null) }
    val heldAt = cursor?.at
    LaunchedEffect(session, heldAt, motionShown) {
        val shown = session
        if (!motionShown || shown == null) {
            motion = null
            return@LaunchedEffect
        }
        val updates: Flow<Long> = if (heldAt == null) services.modem.revision.flowWithLifecycle(lifecycle).conflate() else flowOf(0L)
        updates.collect {
            motion = withContext(Dispatchers.Default) {
                ModemTrack.speedAt(shown.placesUpTo(heldAt ?: Long.MAX_VALUE), heldAt ?: System.currentTimeMillis())
            }
        }
    }
    val titleBottom by remember(head) { derivedStateOf { if (head.mapTitleEnd > 0) head.rootTop + head.mapTitleEnd else 0 } }
    var pageTop by remember { mutableIntStateOf(0) }
    var barsHeight by remember { mutableIntStateOf(0) }
    // Own screenshots (ui/shot), where all that stands over the floating bar moves down into its place: the bars
    // by barsDrop, what is over them also by the room of those left out. barsNow: their height in the shot too.
    var barsNow by remember { mutableIntStateOf(0) }
    val inShot = com.efira.app.ui.shot.inShotFrame()
    val barsDrop = com.efira.app.ui.shot.shotDrop(overBar)
    val mapDrop = remember(barsDrop) { { barsDrop() + barsHeight - barsNow } }
    val dropped = com.efira.app.ui.shot.droppedInShot(mapDrop)
    androidx.compose.runtime.SideEffect { engine.shotDrop = mapDrop }
    // Changes on every frame of a bar's animation: read it at layout for what is always shown, not in composition.
    fun overBars() = overBar + with(density) { barsHeight.toDp() }
    // The legend and buttons follow the bars animated; the plan uses barsHeight directly, so it fits above Indoor's bar
    // from the start.
    val barsLift by androidx.compose.animation.core.animateIntAsState(
        barsHeight, tween(PLAN_IN_MS, easing = androidx.compose.animation.core.FastOutSlowInEasing), label = "bars lift",
    )

    val cellFiles = services.cellFiles
    // With the collected cells' own sites after the files.
    val keptFiles by cellFiles.layers.collectAsStateWithLifecycle()
    val fileTechs by cellFiles.techs.collectAsStateWithLifecycle()
    val fileHidden by cellFiles.hidden.collectAsStateWithLifecycle()
    // What the map's sites are numbered by: a collected one's place may have changed since.
    val drawnFiles = remember { arrayOf(keptFiles) }
    LaunchedEffect(keptFiles, fileTechs, fileHidden) {
        val last = engine.fileLayer
        val layer = withContext(Dispatchers.Default) { FileSiteLayer.of(keptFiles, fileTechs, fileHidden, last) }
        drawnFiles[0] = keptFiles
        engine.setFileSites(layer)
    }
    val fileAzimuths by cellFiles.azimuths.collectAsStateWithLifecycle()
    LaunchedEffect(engine, fileAzimuths) { engine.setFileAzimuths(fileAzimuths) }
    var fileOpen by remember { mutableStateOf<OpenFileSite?>(null) }
    val fileSearch = com.efira.app.ui.files.rememberFileSearch()
    var placing by remember { mutableStateOf<PlacingSite?>(null) }
    fun openGpsTest(open: Boolean) {
        placing = null
        gpsTest = open
        if (open) {
            cellsOpen = false
            fileSearch.close()
        }
    }
    val searchable = keptFiles.any { it.enabled && !it.data?.sites.isNullOrEmpty() }
    val searching = searchable && fileSearch.open
    val searchFrom by androidx.compose.runtime.rememberUpdatedState(phone)
    // Fly once the site's card is laid out, so the map padding includes it.
    var fileFly by remember { mutableStateOf<FileSite?>(null) }
    fun openFile(entry: CellFiles.Entry, index: Int, site: FileSite, found: List<com.efira.app.core.FileCell> = emptyList()) {
        fileOpen = OpenFileSite(entry, index, site, found)
        if (bareThen) told = true
        fileFly = site
        gpsTest = false
        host.following = false
    }
    LaunchedEffect(fileFly) {
        val site = fileFly ?: return@LaunchedEffect
        snapshotFlow { bottom }.collectLatest {
            delay(FILE_FLY_SETTLE_MS)
            while (engine.cameraPosition() == null) delay(100)
            site.mast.let { engine.flyTo(it.lat, it.lon, minZoom = FILE_ZOOM, speed = 0.9) }
            fileFly = null
        }
    }
    DisposableEffect(engine) {
        engine.onFileSiteClick = { fileIndex, siteIndex ->
            val entry = drawnFiles[0].getOrNull(fileIndex)
            val site = entry?.data?.sites?.getOrNull(siteIndex)
            // Car mode has no room for a site card; the tap goes to Car mode.
            if (carNow != null) carTap(true) else if (entry != null && site != null) openFile(entry, siteIndex, site)
        }
        onDispose { engine.onFileSiteClick = null }
    }
    // Opening a site cancels the first-view fit.
    LaunchedEffect(host.fileWanted) {
        val found = host.fileWanted ?: return@LaunchedEffect
        val entry = cellFiles.layers.value.firstOrNull { it.id == found.fileId }
        if (entry != null) {
            host.fitWanted = false
            openFile(entry, found.siteIndex, found.site, listOf(found.cell))
        }
        host.fileWanted = null
    }
    // The site whose card opens once the map has it.
    var awaited by remember { mutableStateOf<com.efira.app.core.NodeKey?>(null) }
    fun place(site: PlacingSite) {
        dress()
        placing = site
        fileOpen = null
        cellsOpen = false
        gpsTest = false
        layersOpen = false
        host.following = false
        host.fitWanted = false
    }
    fun placed(site: PlacingSite, there: Boolean) {
        placing = null
        if (!there) return
        cellFiles.setCollectedShown(true)
        awaited = site.nodes.first()
    }
    fun openCollected(cell: com.efira.app.core.CollectedCell) {
        val on = cellFiles.index.value.collected.firstOrNull { it.cell.key == cell.key }
        val entry = on?.let { cellFiles.layers.value.firstOrNull { it.id == on.fileId } }
        if (entry != null) {
            host.fitWanted = false
            openFile(entry, on.siteIndex, on.site)
        } else if (!cell.placed) place(PlacingSite(cell))
    }
    LaunchedEffect(host.collectedWanted) {
        openCollected(host.collectedWanted ?: return@LaunchedEffect)
        host.collectedWanted = null
    }
    LaunchedEffect(car != null) { if (car != null) placing = null }
    DisposableEffect(engine, placing) {
        val site = placing
        if (site != null) {
            // Off the map meanwhile: its mark would cover what the pin is to stand on.
            cellFiles.setAside(site.nodes)
            engine.onPlaceClick = { lat, lon -> engine.flyTo(lat, lon, durationMs = PLACE_TAP_MS) }
        }
        onDispose {
            if (site != null) cellFiles.setAside(emptySet())
            engine.onPlaceClick = null
            engine.showReach(null)
        }
    }
    LaunchedEffect(placing) {
        val site = placing ?: return@LaunchedEffect
        val cell = site.cell
        val from = if (cell.placed) com.efira.app.modem.WorkedOutPlace(cell.lat, cell.lon, cell.accuracyM.toDouble(), measured = true) else cellFiles.guess(cell.nodeKey)
        // Once the bar is laid out, so that the map's free part is what is left over it.
        @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
        snapshotFlow { bottom }.filter { it > 0 }.mapLatest { delay(FILE_FLY_SETTLE_MS) }.first()
        while (engine.cameraPosition() == null) delay(100)
        if (from == null) return@LaunchedEffect
        if (from.radiusM < com.efira.app.core.FileSite.ROUGH_M) {
            engine.flyTo(from.lat, from.lon, minZoom = PLACE_ZOOM, speed = 0.9)
            return@LaunchedEffect
        }
        engine.showReach(com.efira.app.map.SiteReach.Circle(from.lat, from.lon, from.radiusM, site.network.look.hex))
        val tall = from.radiusM / 111_195
        val wide = tall / kotlin.math.cos(Math.toRadians(from.lat))
        engine.fitTo(listOf(from.lat - tall to from.lon - wide, from.lat + tall to from.lon + wide), maxZoom = PLACE_ZOOM)
    }
    LaunchedEffect(awaited, keptFiles) {
        val node = awaited ?: return@LaunchedEffect
        val on = cellFiles.index.value.collected.firstOrNull { it.cell.nodeKey == node } ?: return@LaunchedEffect
        val entry = keptFiles.firstOrNull { it.id == on.fileId && it.data?.table === on.site.table } ?: return@LaunchedEffect
        awaited = null
        openFile(entry, on.siteIndex, on.site)
    }
    androidx.activity.compose.BackHandler(placing != null) { placing?.let { placed(it, there = it.cell.placed) } }
    // From one to another at once: a site may move as its place is worked out, with its card open.
    LaunchedEffect(engine, fileOpen) { engine.setFileSelected(fileOpen?.site) }
    DisposableEffect(engine) { onDispose { engine.setFileSelected(null) } }
    // Close the open site when its file is turned off or removed, or its network is taken off the map meanwhile: opened
    // from another page, a site of a network off the map is shown all the same.
    LaunchedEffect(keptFiles) {
        val open = fileOpen ?: return@LaunchedEffect
        val entry = keptFiles.firstOrNull { it.id == open.entry.id && it.enabled }
        if (entry?.data === open.entry.data || entry != null && entry.data == null) return@LaunchedEffect
        // The file has changed, or a file has a collected site by now: the card goes on with the same site there.
        fileOpen = (if (entry != null) listOf(entry) else if (open.entry.id == FileCellIndex.OWN) keptFiles.filter { it.enabled } else emptyList())
            .firstNotNullOfOrNull { now -> now.data?.siteAs(open.site)?.let { OpenFileSite(now, it.index, it) } }
    }
    val hiddenLast = remember { arrayOf(fileHidden) }
    LaunchedEffect(fileHidden) {
        val gone = fileHidden - hiddenLast[0]
        hiddenLast[0] = fileHidden
        if (fileOpen?.site?.network?.key in gone) fileOpen = null
    }
    androidx.activity.compose.BackHandler(fileOpen != null) { fileOpen = null }
    fun showFile(entry: CellFiles.Entry) {
        val extent = entry.data?.extent ?: return
        host.following = false
        host.fitWanted = false
        engine.fitTo(listOf(extent.south to extent.west, extent.north to extent.east), maxZoom = 15.0)
    }
    val fileActions = rememberFileActions(
        cellFiles, services.logSweep, onShow = ::showFile, onCollected = { openCollected(it) }, onLeave = { layersOpen = false },
    )
    // Waits until the map is up and its camera restored.
    LaunchedEffect(host.fileShown) {
        val entry = host.fileShown ?: return@LaunchedEffect
        while (engine.cameraPosition() == null) delay(100)
        delay(FILE_FLY_SETTLE_MS)
        showFile(entry)
        host.fileShown = null
    }

    // Bare: the panels fade out (CHROME_MS), then leave composition so nothing invisible takes taps.
    val chrome = remember { Animatable(if (bare) 0f else 1f) }
    LaunchedEffect(bare) {
        if (bare) {
            layersOpen = false
            gpsOpen = false
            marksOpen = false
        }
        chrome.animateTo(if (bare) 0f else 1f, tween(CHROME_MS))
    }
    val dressed = !bare || chrome.value > 0f
    // What tells of a tapped dot or site ([told]): out with the panels, back on its own.
    LaunchedEffect(bare) { if (!bare) told = false }
    val telling = remember { Animatable(if (bare) 0f else 1f) }
    LaunchedEffect(bare, told) { telling.animateTo(if (!bare || told) 1f else 0f, tween(CHROME_MS)) }
    val tells = !bare || told || telling.value > 0f
    val untell = {
        told = false
        fileOpen = null
    }
    androidx.activity.compose.BackHandler(bare && told, untell)
    LaunchedEffect(toldDot) {
        val dot = toldDot?.first ?: return@LaunchedEffect
        val y = engine.cameraSnapshot()?.toScreen(dot.lat, dot.lon)?.y ?: return@LaunchedEffect
        val clear = with(density) { DOT_CLEAR.toPx() }
        val end = if (bottom > top) bottom else rootHeight
        if (y < top + clear || y > end - clear) engine.flyTo(dot.lat, dot.lon, durationMs = DOT_INTO_VIEW_MS)
    }
    val bareNow by androidx.compose.runtime.rememberUpdatedState(bare)
    val toBare by androidx.compose.runtime.rememberUpdatedState(onBare)
    DisposableEffect(engine) {
        engine.onModemMapClick = { if (bareNow && told) untell() else toBare(!bareNow) }
        onDispose { engine.onModemMapClick = null }
    }

    // The floor plan (not under Car mode) stays composed until it has faded out.
    val planOn = indoor != null && indoor.on && car == null
    val planFade by androidx.compose.animation.core.animateFloatAsState(
        if (planOn) 1f else 0f, tween(if (planOn) PLAN_IN_MS else PLAN_OUT_MS, easing = androidx.compose.animation.core.FastOutSlowInEasing), label = "plan",
    )
    val indoorUi = if (indoor != null && (planOn || planFade > 0f)) rememberIndoorUi(services, indoor, session, cursor, slot, metric, legends, nsaLeg, nrOnly) else null
    // Kept so the bar can leave after the plan has gone.
    val lastIndoorUi = remember { arrayOfNulls<IndoorUi>(1) }
    if (indoorUi != null) lastIndoorUi[0] = indoorUi
    val pinsShown by settings.indoorPins.state.collectAsStateWithLifecycle()
    // A log with an indoor walk opens on its plan.
    LaunchedEffect(cursor?.log) {
        val opened = cursor ?: return@LaunchedEffect
        if (opened.log != null && indoor != null && opened.session.indoorCount > 0) indoor.on = true
    }
    val indoorContext = androidx.compose.ui.platform.LocalContext.current

    // While the plan is up the panels blur it, not the map beneath, whose streets would show through a loading plan.
    val planGlass = remember { com.efira.app.ui.glass.GlassState() }.also {
        it.enabled = host.glass.enabled
        it.base = host.glass
        it.shown = { planFade }
    }
    val planUp = indoorUi != null
    DisposableEffect(planUp) {
        host.glassOver = if (planUp) planGlass else null
        onDispose { host.glassOver = null }
    }
    // The head composes the title bar elsewhere in the tree, so the bar reads what it shows from this state. A composable
    // lambda handed over instead keeps one instance and swaps its body; its call to recompose the head is dropped while
    // the head's new group is not yet in the slot table (IGNORED), and the lambda then forgets the head for good. A state
    // read stays observed and is retried on the next change; equal values write nothing.
    val mode = sim?.let { modeTitle(it, state.source) }
    val title by androidx.compose.runtime.rememberUpdatedState(
        MapTitle(
            mode?.mode, mode?.aggregation, sim?.let(::networkName).orEmpty(), voice, satellite, sims.map { it.sim.slot }, simPicked, onSim,
            // No lambda here captures the cursor: it holds its session.
            lockTap = if (cursor != null) onLive.takeIf { cursor.log == null } else onHold,
            lockHeld = cursor != null,
            gps = if (spoofed != null) GpsSource.NETWORK else gps,
            spoofed = spoofed != null,
        ),
    )
    val planLayer: (@Composable () -> Unit)? = indoorUi?.let { ui ->
        {
            CompositionLocalProvider(LocalGlass provides planGlass) {
                IndoorPlanLayer(ui, planGlass, pinsShown, onMoment, Modifier.fillMaxSize().graphicsLayer { alpha = planFade })
            }
        }
    }
    val planNow by androidx.compose.runtime.rememberUpdatedState(planLayer)
    val chromeNow = remember { { telling.value } }
    val logsNow by androidx.compose.runtime.rememberUpdatedState(onLogs)
    // The head card sits above the floor plan and below this page's menus.
    val givenTitle = remember {
        @Composable {
            MapTitleBar(
                title,
                listOpen = cellsOpen,
                gpsOpen = gpsOpen,
                layersOpen = layersOpen,
                onTitle = {
                    dress()
                    cellsOpen = !cellsOpen
                    if (cellsOpen) {
                        gpsTest = false
                        fileOpen = null
                        placing = null
                        fileSearch.close()
                    }
                },
                onLogs = { logsNow() },
                onGps = {
                    dress()
                    gpsOpen = true
                },
                onLayers = {
                    dress()
                    layersOpen = true
                },
            )
        }
    }
    val givenPlan = remember {
        @Composable {
            val plan = planNow
            if (plan != null) plan()
        }
    }
    val planGiven = planLayer != null
    DisposableEffect(head) {
        head.mapTitle = givenTitle
        head.mapChrome = chromeNow
        onDispose {
            head.mapTitle = null
            head.mapGlass = null
            head.mapChrome = { 1f }
            head.mapDressed = true
            head.under = null
        }
    }
    androidx.compose.runtime.SideEffect {
        head.mapGlass = if (indoorUi != null) planGlass else host.glass
        head.mapDressed = tells
        head.under = if (planGiven) givenPlan else null
    }
    CompositionLocalProvider(LocalGlass provides if (indoorUi != null) planGlass else host.glass) {
        Box(
            Modifier.fillMaxSize().onGloballyPositioned { coordinates ->
                val bounds = coordinates.boundsInRoot()
                rootHeight = bounds.bottom.toInt()
                pageTop = bounds.top.toInt()
                pageLeft = bounds.left.toInt()
                pageEnd = bounds.right.toInt()
                pageRight = (coordinates.findRootCoordinates().size.width - bounds.right).toInt().coerceAtLeast(0)
            },
        ) {
            if (indoorUi != null) {
                // The free area between the title card and the bars, for fitting the plan and its crosshair.
                val overBarPx = with(density) { overBar.toPx() }
                androidx.compose.runtime.SideEffect {
                    indoorUi.freeTop = (top - pageTop).coerceAtLeast(0).toFloat()
                    indoorUi.freeBottom = (rootHeight - pageTop - overBarPx - barsHeight).coerceAtLeast(0f)
                }
            }
            val fileShown = fileOpen
            // Keeps the last site drawn while its card animates out.
            val lastFile = remember { arrayOf(fileShown) }
            if (fileShown != null) lastFile[0] = fileShown
            // Reads the bars' height (which changes every frame of a bar's animation) only while a panel sits on them.
            val barsRoom = if (fileShown != null || placing != null || cellsOpen || gpsTest || searching) overBars() else overBar
            val room = with(density) { (rootHeight - top).coerceAtLeast(0).toDp() } - barsRoom - 8.dp - GPS_TEST_MAP_STRIP
            val panelPlace = Modifier
                .align(Alignment.BottomCenter)
                .padding(start = 12.dp, end = 12.dp, bottom = barsRoom + 8.dp)
                .then(dropped)
            // What tells of a tapped dot or site: under the other panels, which open over it.
            if (tells) Box(Modifier.fillMaxSize().graphicsLayer { alpha = telling.value }) {
            PanelSlot(fileShown != null, panelPlace) {
                val shown = lastFile[0] ?: return@PanelSlot
                GlassBox(
                    colors.glassPanel, RoundedCornerShape(16.dp),
                    Modifier
                        .heightIn(max = room.coerceAtLeast(GPS_TEST_MIN))
                        .onGloballyPositioned { if (fileShown != null && !inShot()) bottom = it.boundsInRoot().top.toInt() },
                    shadow = 8.dp,
                    cached = true,
                ) {
                    val collected = remember(fileIndex, shown) { fileIndex.collected.filter { it.fileId == shown.entry.id && it.site in shown.mast } }
                    val own = collected.filter { it.fileId == FileCellIndex.OWN }
                    val onPlace = {
                        val first = own.first()
                        place(PlacingSite(own.mapTo(LinkedHashSet()) { it.cell.nodeKey }, own.map { it.site.name }.distinct().joinToString(" · "), first.cell))
                    }
                    FileSiteCard(shown, collected, cellFiles::setLook, onPlace.takeIf { own.isNotEmpty() }, onClose = { fileOpen = null })
                }
            }
            Column(
                Modifier
                    .align(Alignment.BottomCenter)
                    .padding(horizontal = 12.dp)
                    .padding(bottom = overBar)
                    // Not the shot's own layout (ui/shot)
                    .onSizeChanged {
                        barsNow = it.height
                        if (!inShot()) barsHeight = it.height
                    }
                    .then(com.efira.app.ui.shot.droppedInShot(barsDrop)),
            ) {
                // Indoor's bar takes its room at once, so the plan is fitted above it from the first frame.
                val barOf = indoorUi ?: lastIndoorUi[0]
                androidx.compose.animation.AnimatedVisibility(
                    planOn && indoorUi != null && indoorUi.barShown,
                    enter = androidx.compose.animation.fadeIn(tween(PLAN_IN_MS)) +
                        androidx.compose.animation.slideInVertically(tween(PLAN_IN_MS, easing = androidx.compose.animation.core.FastOutSlowInEasing)) { it / 4 },
                    exit = androidx.compose.animation.fadeOut(tween(PLAN_OUT_MS)) +
                        androidx.compose.animation.slideOutVertically(tween(PLAN_OUT_MS, easing = androidx.compose.animation.core.FastOutSlowInEasing)) { it / 4 },
                ) {
                    if (barOf != null) IndoorBar(barOf, Modifier.padding(top = 8.dp))
                }
                bars({ top.toFloat() }, { barsHeight.toFloat() })
            }
            }
            if (dressed) Box(Modifier.fillMaxSize().graphicsLayer { alpha = chrome.value }) {

            androidx.compose.animation.AnimatedVisibility(
                motionShown && top > 0 && !planOn,
                // Clamped: the title card isn't laid out on first view.
                // Under the card's end, also where a wide window narrows the card.
                Modifier.align(Alignment.TopEnd).padding(top = (with(density) { (top - pageTop).toDp() } - 12.dp + 6.dp).coerceAtLeast(0.dp), end = 12.dp)
                    .offset { IntOffset(if (embedded) 0 else -head.mapCardRoom, 0) },
                enter = androidx.compose.animation.fadeIn(tween(PLAN_IN_MS)),
                exit = androidx.compose.animation.fadeOut(tween(PLAN_OUT_MS)),
            ) {
                val kmh = motion?.let { it * 3.6 }
                val shownSpeed = kmh?.let { String.format(Locale.getDefault(), if (it < 10) "%.1f" else "%.0f", it) } ?: "—"
                GlassBox(colors.glassControl, RoundedCornerShape(10.dp), shadow = 2.dp, cached = true) {
                    Row(
                        Modifier.height(28.dp).padding(start = 8.dp, end = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        AppIcon(R.drawable.ic_speed, tint = colors.mutedForeground, size = 14.dp)
                        Text(
                            stringResource(R.string.gps_kmh, shownSpeed), style = AppType.xsSemibold.copy(fontFeatureSettings = "tnum"),
                            color = colors.foreground, maxLines = 1,
                        )
                    }
                }
            }

            if (spoofed != null && top > 0) {
                val chipTop = with(density) { (top - pageTop).toDp() } - 12.dp + 6.dp
                GlassBox(colors.glassControl, RoundedCornerShape(10.dp), Modifier.align(Alignment.TopStart).padding(top = chipTop, start = 12.dp), shadow = 2.dp, cached = true) {
                    Row(
                        Modifier
                            .pressable({ openGpsTest(true) }, shape = RoundedCornerShape(10.dp))
                            .height(28.dp)
                            .padding(start = 8.dp, end = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        AppIcon(R.drawable.ic_alert_circle, tint = colors.amber, size = 14.dp)
                        Text(stringResource(spoofedText(services.modem.phonePlace.networkOn)), style = AppType.xsSemibold, color = colors.foreground, maxLines = 1)
                    }
                }
            }

            val placingNow = placing
            val lastPlacing = remember { arrayOf(placingNow) }
            if (placingNow != null) lastPlacing[0] = placingNow
            // The pin's point is where the camera puts its target: the middle of what the panels leave free.
            val pin = { Offset((pageLeft + engine.view.width) / 2f, (top + bottom) / 2f) }
            androidx.compose.animation.AnimatedVisibility(
                placingNow != null && top > 0 && bottom > top,
                enter = androidx.compose.animation.fadeIn(tween(PANEL_IN_MS)) + androidx.compose.animation.slideInVertically(tween(PANEL_IN_MS)) { -it / 2 },
                exit = androidx.compose.animation.fadeOut(tween(PANEL_OUT_MS)),
            ) { lastPlacing[0]?.let { SitePin(engine, it.network, { pin() - Offset(pageLeft.toFloat(), pageTop.toFloat()) }) } }
            PanelSlot(placingNow != null, panelPlace) {
                val site = lastPlacing[0] ?: return@PanelSlot
                SitePlacingBar(
                    site, onCancel = { placed(site, there = site.cell.placed) },
                    onDone = {
                        val there = pin().let { engine.placeAt(android.graphics.PointF(it.x, it.y)) }
                        if (there != null) cellFiles.setPlace(site.nodes, there.lat, there.lon)
                        placed(site, there = there != null || site.cell.placed)
                    },
                    Modifier.onGloballyPositioned { if (placing != null && !inShot()) bottom = it.boundsInRoot().top.toInt() },
                )
            }
            // Above the keyboard while the list's search has it up.
            val keyboard = with(density) { WindowInsets.ime.getBottom(this).toDp() }
            val cellsLift = maxOf(barsRoom, keyboard)
            // As the keyboard rises the map strip closes first, then the list gets shorter.
            val cellsRoom = with(density) { (rootHeight - top).coerceAtLeast(0).toDp() } - cellsLift - 8.dp -
                (GPS_TEST_MAP_STRIP - (cellsLift - barsRoom)).coerceAtLeast(0.dp)
            val cellsPlace = Modifier
                .align(Alignment.BottomCenter)
                .padding(start = 12.dp, end = 12.dp, bottom = cellsLift + 8.dp)
                .then(dropped)
            PanelSlot(fileShown == null && cellsOpen, cellsPlace) {
                CompositionLocalProvider(LocalPciFormat provides pciFormat, LocalNciShow provides nciShow, LocalIdFormats provides idFormats) {
                    TrackCellsPanel(
                        track, seen,
                        current = sim?.primary?.cell?.cellId,
                        onCell = { cell ->
                            host.following = false
                            onMoment(cell.firstAt)
                        },
                        onStation = { station ->
                            val lat = station.lat
                            val lon = station.lon
                            if (lat != null && lon != null) {
                                host.following = false
                                engine.flyTo(lat, lon, minZoom = FOLLOW_ZOOM)
                            }
                        },
                        onClose = { cellsOpen = false },
                        onExport = exportTrack,
                        exporting = exporting,
                        modifier = Modifier
                            .heightIn(max = if (keyboard > barsRoom) cellsRoom.coerceAtLeast(120.dp) else cellsRoom.coerceAtLeast(GPS_TEST_MIN))
                            // Only the incoming panel, not one leaving, sets where the map's free part ends.
                            .onGloballyPositioned { if (fileShown == null && cellsOpen && !inShot()) bottom = it.boundsInRoot().top.toInt() },
                    )
                }
            }
            PanelSlot(fileShown == null && placing == null && !cellsOpen && searching, cellsPlace) {
                FileSearchPanel(
                    fileSearch, keptFiles, fileTechs, fileHidden,
                    from = { searchFrom },
                    onSite = { found -> openFile(found.entry, found.index, found.site, found.cells) },
                    room = if (keyboard > barsRoom) cellsRoom.coerceAtLeast(120.dp) else cellsRoom.coerceAtLeast(GPS_TEST_MIN),
                    modifier = Modifier.onGloballyPositioned { if (fileShown == null && placing == null && searching && !inShot()) bottom = it.boundsInRoot().top.toInt() },
                )
            }
            PanelSlot(fileShown == null && !cellsOpen && !searching && gpsTest, panelPlace) {
                val taStep by settings.modemTaStep.state.collectAsStateWithLifecycle()
                CompositionLocalProvider(LocalTaStepM provides state.source.taStepM(taStep)) {
                    GpsTestPanel(
                        sim, spoofing, { gpsTest = false },
                        Modifier
                            .heightIn(max = room.coerceAtLeast(GPS_TEST_MIN))
                            .onGloballyPositioned { if (fileShown == null && !cellsOpen && !searching && gpsTest && !inShot()) bottom = it.boundsInRoot().top.toInt() },
                    )
                }
            }
            val plain = fileShown == null && placing == null && !cellsOpen && !gpsTest && !searching
            var legendAt by remember { mutableStateOf(0f to 0f) }
            var buttonsAt by remember { mutableStateOf(0f to 0f) }
            // The credits line stands over the flag button, whose height animates; a panel in their place has none.
            var markRoom by remember { mutableIntStateOf(0) }
            LaunchedEffect(engine, plain) { snapshotFlow { if (plain) markRoom else 0 }.collect { engine.creditsLift = it } }
            DisposableEffect(engine) { onDispose { engine.creditsLift = 0 } }
            // Beside the pages, the window's left edge is theirs.
            val legendCovered by remember(tabs, embedded) { derivedStateOf { !embedded && tabs.any { it.covers(-1, legendAt.first, legendAt.second) } } }
            val buttonsCovered by remember(tabs) { derivedStateOf { tabs.any { it.covers(1, buttonsAt.first, buttonsAt.second) } } }
            val legendAside = animateDpAsState(if (legendCovered) TAB_WIDTH else 0.dp, TAB_ASIDE, label = "legend aside")
            val buttonsAside = animateDpAsState(if (buttonsCovered) TAB_WIDTH else 0.dp, TAB_ASIDE, label = "buttons aside")
            androidx.compose.animation.AnimatedVisibility(
                plain,
                Modifier.align(Alignment.BottomStart).padding(start = 12.dp, bottom = overBar + 8.dp)
                    .offset { IntOffset(legendAside.value.roundToPx(), -barsLift - (lift() * legendOver.value).roundToInt() - if (embedded && pageLeft < barEnd()) DOTS_ROOM.roundToPx() else 0) }
                    .then(dropped)
                    .onGloballyPositioned { coordinates -> if (!inShot()) legendAt = coordinates.boundsInRoot().let { it.top to it.bottom } },
                enter = androidx.compose.animation.fadeIn(tween(PANEL_IN_MS)),
                exit = androidx.compose.animation.fadeOut(tween(PANEL_OUT_MS)),
            ) {
                // Switches to the plan's cells halfway through the plan's fade.
                val planCells = indoorUi?.walkCells.takeIf { planFade > 0.5f }
                Column {
                    // Weighted, so measured after the legend: on a short screen the open metric list keeps its height.
                    Box(Modifier.weight(1f, fill = false).onSizeChanged { markRoom = it.height }) {
                        MapMarkButton(session != null && cursor?.log == null && car == null && !planOn, services, onMarks = { marksOpen = true })
                    }
                    TrackLegend(
                        metric, legends, rat, planCells ?: track.cells, cellTitle, inView.takeIf { planCells == null },
                        handovers && planCells == null, speedDown && planCells == null, speedUp && planCells == null,
                        onMetric = { settings.modemMapMetric.set(it) },
                        modifier = Modifier.onGloballyPositioned { if (plain && !inShot()) bottom = it.boundsInRoot().top.toInt() },
                        footer = { com.efira.app.ui.map.LegendCredit(engine, hidden = planFade > 0.5f) },
                    )
                }
            }

            androidx.compose.animation.AnimatedVisibility(
                plain,
                Modifier.align(Alignment.BottomEnd).padding(end = 8.dp, bottom = overBar + 8.dp)
                    .offset { IntOffset(-buttonsAside.value.roundToPx(), -barsLift - (lift() * buttonsOver.value).roundToInt()) }
                    .then(dropped)
                    .onGloballyPositioned { coordinates -> if (!inShot()) buttonsAt = coordinates.boundsInRoot().let { it.top to it.bottom } },
                enter = androidx.compose.animation.fadeIn(tween(PANEL_IN_MS)),
                exit = androidx.compose.animation.fadeOut(tween(PANEL_OUT_MS)),
            ) {
                val mapButtons by androidx.compose.animation.core.animateFloatAsState(if (planOn) 0f else 1f, tween(if (planOn) PLAN_IN_MS else PLAN_OUT_MS), label = "map buttons")
                Box(contentAlignment = Alignment.BottomEnd) {
                val zoomOf = indoorUi ?: lastIndoorUi[0]
                if (zoomOf != null && mapButtons < 1f) IndoorZoom(zoomOf, Modifier.graphicsLayer { alpha = 1f - mapButtons })
                if (mapButtons > 0f) Column(Modifier.graphicsLayer { alpha = mapButtons }, horizontalAlignment = Alignment.End) {
                    if (searchable) FileSearchButton(fileSearch::show, Modifier.padding(bottom = 6.dp))
                    com.efira.app.ui.main.MapControls(
                        bearing = { bearing },
                        pitch = { pitch },
                        onZoomIn = { engine.zoomBy(1.0) },
                        onZoomOut = { engine.zoomBy(-1.0) },
                        onNorth = engine::resetNorth,
                        onLocate = {
                            host.following = true
                            phone?.let { engine.flyTo(it.lat, it.lon, minZoom = FOLLOW_ZOOM) }
                        },
                        onFullscreen = onFullscreen,
                        fullscreenOn = fullscreen,
                        tracking = host.following,
                    )
                }
                }
            }

            // Clamped: the title may not be laid out yet when panels return to a map that came up bare (Car mode).
            val menuTop = (with(density) { (titleBottom - pageTop).toDp() } + 4.dp).coerceAtLeast(0.dp)
            MoreMenu(layersOpen, menuTop, { layersOpen = false }, endRoom = { head.mapCardRoom }) {
                androidx.compose.animation.AnimatedVisibility(
                    !planOn,
                    enter = androidx.compose.animation.expandVertically(tween(PLAN_IN_MS)) + androidx.compose.animation.fadeIn(tween(PLAN_IN_MS)),
                    exit = androidx.compose.animation.shrinkVertically(tween(PLAN_OUT_MS)) + androidx.compose.animation.fadeOut(tween(PLAN_OUT_MS)),
                ) {
                    Column {
                        BaseMapSection(settings)
                        MenuSeparator()
                        MenuToggle(stringResource(R.string.modem_map_handover_marks), handovers) { settings.modemMapHandovers.set(!handovers) }
                        MenuToggle(stringResource(R.string.modem_map_motion), motionShown) { settings.modemMapMotion.set(!motionShown) }
                        MenuToggle(stringResource(R.string.modem_map_nr_only), nrOnly) { settings.modemMapNrOnly.set(!nrOnly) }
                        MenuToggle(stringResource(R.string.modem_map_nsa_leg), nsaLeg, enabled = !nrOnly) { settings.modemMapNsaLeg.set(!nsaChoice) }
                        LabelsRow(values, speedDown, speedUp, settings)
                        MenuSeparator()
                        FilesMenuSection(cellFiles, fileActions)
                    }
                }
                if (indoor != null && car == null) {
                    androidx.compose.animation.AnimatedVisibility(
                        !planOn,
                        enter = androidx.compose.animation.expandVertically(tween(PLAN_IN_MS)) + androidx.compose.animation.fadeIn(tween(PLAN_IN_MS)),
                        exit = androidx.compose.animation.shrinkVertically(tween(PLAN_OUT_MS)) + androidx.compose.animation.fadeOut(tween(PLAN_OUT_MS)),
                    ) {
                        Column {
                            MenuSeparator()
                            LayersButton(R.drawable.ic_floor_plan, stringResource(R.string.indoor_title)) {
                                layersOpen = false
                                indoor.on = true
                            }
                        }
                    }
                    val menuUi = indoorUi ?: lastIndoorUi[0]
                    androidx.compose.animation.AnimatedVisibility(
                        planOn && menuUi != null,
                        enter = androidx.compose.animation.expandVertically(tween(PLAN_IN_MS)) + androidx.compose.animation.fadeIn(tween(PLAN_IN_MS)),
                        exit = androidx.compose.animation.shrinkVertically(tween(PLAN_OUT_MS)) + androidx.compose.animation.fadeOut(tween(PLAN_OUT_MS)),
                    ) {
                        if (menuUi != null) Column {
                            IndoorMenu(menuUi, settings, onExport = {
                                val title = if (metric == TrackMetric.CELL) indoorContext.getString(R.string.modem_map_cell) else LegendKey.of(levelOf(metric), rat).title
                                val legend = if (metric == TrackMetric.CELL) null else legends.of(LegendKey.of(levelOf(metric), rat))
                                menuUi.export(title, legend, menuUi.walkCells.map(cellTitle), pinsShown)
                            }) { layersOpen = false }
                            MenuSeparator()
                            LayersButton(R.drawable.ic_map, stringResource(R.string.indoor_exit)) {
                                layersOpen = false
                                indoor.on = false
                            }
                        }
                    }
                }
            }
            if (indoorUi != null) IndoorSheets(indoorUi)
            MoreMenu(gpsOpen, menuTop, { gpsOpen = false }, endRoom = { head.mapCardRoom }) {
                for (source in GpsSource.entries) {
                    MenuChoice(gpsIcon(source), stringResource(gpsName(source)), source == gps) {
                        settings.modemGps.set(source)
                        gpsOpen = false
                    }
                }
                MenuSeparator()
                MenuToggle(stringResource(R.string.gps_guard), gpsGuard) { settings.gpsGuard.set(!gpsGuard) }
                MenuChoice(R.drawable.ic_satellite_link, stringResource(R.string.gps_test), gpsTest) {
                    openGpsTest(!gpsTest)
                    gpsOpen = false
                }
            }
            }
            val lastMarksSession = remember { arrayOfNulls<ModemSession>(1) }
            if (session != null) lastMarksSession[0] = session
            LaunchedEffect(session == null) { if (session == null) marksOpen = false }
            val marksSession = session ?: lastMarksSession[0]
            if (marksSession != null) {
                MarksSheet(marksOpen && session != null, marksSession, cursor?.at, live = cursor?.log == null, services, onDismiss = { marksOpen = false })
            }
        }
    }
}

/** Floor plan fade in and out, ms. */
private const val PLAN_IN_MS = 280
private const val PLAN_OUT_MS = 220

/** Bare-mode fade, ms. */
private const val CHROME_MS = 180

/** The map's move to a place tapped while a site is put in its place, ms; and how near it starts. */
private const val PLACE_TAP_MS = 260
private const val PLACE_ZOOM = 17.0

/** Panel enter and exit, ms. */
private const val PANEL_IN_MS = 240
private const val PANEL_OUT_MS = 170

/** Spring for moving aside for the replay bar's tab. */
private val TAB_ASIDE = spring(dampingRatio = 1f, stiffness = 300f, visibilityThreshold = 0.1.dp)

@Composable
private fun PanelSlot(visible: Boolean, modifier: Modifier, content: @Composable () -> Unit) {
    androidx.compose.animation.AnimatedVisibility(
        visible, modifier,
        enter = androidx.compose.animation.fadeIn(tween(PANEL_IN_MS)) +
            androidx.compose.animation.slideInVertically(tween(PANEL_IN_MS, easing = androidx.compose.animation.core.FastOutSlowInEasing)) { it / 6 },
        exit = androidx.compose.animation.fadeOut(tween(PANEL_OUT_MS)) +
            androidx.compose.animation.slideOutVertically(tween(PANEL_OUT_MS, easing = androidx.compose.animation.core.FastOutLinearInEasing)) { it / 8 },
    ) { content() }
}

/**
 * What the map's title bar shows, as text and SIM slots, so a new reading that reads the same writes nothing. [mode]
 * null shows a dash; [lockTap] null leaves out the hold lock.
 */
private data class MapTitle(
    val mode: String?,
    val aggregation: String?,
    val network: String,
    val voice: String?,
    val satellite: Boolean,
    val slots: List<Int>,
    val picked: Int,
    val onSim: (Int) -> Unit,
    val lockTap: (() -> Unit)?,
    val lockHeld: Boolean,
    val gps: GpsSource,
    val spoofed: Boolean,
)

@Composable
private fun MapTitleBar(
    title: MapTitle,
    listOpen: Boolean,
    gpsOpen: Boolean,
    layersOpen: Boolean,
    onTitle: () -> Unit,
    onLogs: () -> Unit,
    onGps: () -> Unit,
    onLayers: () -> Unit,
) {
    val colors = appColors
    val fade = LocalSimFade.current
    val turn by androidx.compose.animation.core.animateFloatAsState(if (listOpen) 0f else 180f, androidx.compose.animation.core.tween(160), label = "title-chevron")
    // 6 dp sides plus 8 dp insets (the title's padding, the 36 dp button's own): both ends sit 14 dp in.
    Row(Modifier.fillMaxWidth().padding(start = 6.dp, end = 6.dp, top = 4.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(
            Modifier
                .weight(1f)
                .pressable(onTitle, shape = RoundedCornerShape(10.dp), pressedScale = 0.98f)
                .padding(start = 8.dp, end = 2.dp, top = 4.dp, bottom = 4.dp)
                .then(fade?.title ?: Modifier)
                // Grows to the page title's size while the head moves to or from the page.
                .titleGrowth(),
        ) {
            val text = androidx.compose.ui.text.buildAnnotatedString {
                append(title.mode ?: "—")
                title.aggregation?.let { aggregation ->
                    pushStyle(androidx.compose.ui.text.SpanStyle(fontSize = 13.sp, fontWeight = androidx.compose.ui.text.font.FontWeight(600), color = colors.mutedForeground))
                    append(" $aggregation")
                    pop()
                }
            }
            Row(Modifier.titleMode(), verticalAlignment = Alignment.CenterVertically) {
                SatelliteMark(title.satellite, 14.dp)
                Text(text, Modifier.weight(1f, fill = false), style = TITLE_MODE, color = colors.foreground, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
            }
            Row(Modifier.titleSide(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                SubtitleWithVoice(title.network, title.voice, TITLE_NETWORK, colors.mutedForeground, Modifier.weight(1f, fill = false))
                // 12 dp keeps the network line at its 12 sp height.
                AppIcon(R.drawable.ic_chevron_up, tint = colors.mutedForeground, size = 12.dp, modifier = Modifier.graphicsLayer { rotationZ = turn })
            }
        }
        // While the head moves to or from the page, its buttons leave before these come.
        Row(Modifier.titleSide(), verticalAlignment = Alignment.CenterVertically) {
            SimSlotSwitch(title.slots, title.picked, title.onSim, Modifier.padding(start = 4.dp, end = 2.dp), icon = false)
            TitleBarButton(R.drawable.ic_folder, stringResource(R.string.modem_logs), onLogs, size = MAP_BUTTON)
            // Width and opacity change in layout and draw; no content lambda, whose captures could miss an update here.
            val lockShown = androidx.compose.animation.core.animateFloatAsState(
                if (title.lockTap != null) 1f else 0f, tween(LOCK_MS, easing = HEAD_EASE), label = "map-lock",
            )
            val lockThere by remember { derivedStateOf { lockShown.value > 0f } }
            if (lockThere) {
                Box(
                    Modifier
                        .layout { measurable, constraints ->
                            val placeable = measurable.measure(constraints)
                            val width = kotlin.math.round(placeable.width * lockShown.value).toInt()
                            layout(width, placeable.height) { placeable.place((width - placeable.width) / 2, 0) }
                        }
                        .graphicsLayer {
                            alpha = lockShown.value
                            clip = true
                        },
                ) {
                    HoldLockButton(held = title.lockHeld, { title.lockTap?.invoke() }, MAP_BUTTON)
                }
            }
            TitleBarButton(
                gpsIcon(title.gps), stringResource(R.string.modem_map_gps), onGps,
                active = gpsOpen, tint = colors.amber.takeIf { title.spoofed && !gpsOpen }, size = MAP_BUTTON,
            )
            LayersButton(open = layersOpen, onLayers, MAP_BUTTON)
        }
    }
}

/**
 * 36 dp, not the modem pages' 40, and a SIM switch without its icon, so the mode with its aggregation ("NR-NSA 3+3CA")
 * fits on a 393 dp phone beside two SIMs, the lock and three buttons.
 */
private val MAP_BUTTON = 36.dp

/** How much higher the legend stands beside the modem pages where their dots, over the floating bar, reach under it. */
private val DOTS_ROOM = 18.dp

/** What the map's buttons take at the page's end, with the gap to a bar. */
private val BUTTONS_ROOM = 56.dp

/** [over] as a factor, 0 to 1, that moves. */
@Composable
private fun overBarsBy(over: () -> Boolean): androidx.compose.runtime.State<Float> {
    val now by androidx.compose.runtime.rememberUpdatedState(over)
    val reached by remember { derivedStateOf { now() } }
    return androidx.compose.animation.core.animateFloatAsState(if (reached) 1f else 0f, tween(PANEL_IN_MS), label = "over the bars")
}

/** The hold lock coming or going as a log opens or closes. */
private const val LOCK_MS = 200

private fun gpsIcon(source: GpsSource): Int = when (source) {
    GpsSource.ALL -> R.drawable.ic_gps
    GpsSource.SATELLITES -> R.drawable.ic_satellite
    GpsSource.NETWORK -> R.drawable.ic_tower
}

/** [network]: whether the network can stand in for the spoofed place. */
internal fun spoofedText(network: Boolean): Int = if (network) R.string.gps_spoofed else R.string.gps_spoofed_no_place

private fun gpsName(source: GpsSource): Int = when (source) {
    GpsSource.ALL -> R.string.modem_gps_all
    GpsSource.SATELLITES -> R.string.modem_gps_satellites
    GpsSource.NETWORK -> R.string.modem_gps_network
}

@Composable
internal fun trackLength(track: ModemTrackView): String {
    val stats = track.stats
    if (stats.fromAt == null) return stringResource(R.string.modem_map_no_fix)
    return if (stats.metres < 1_000) stringResource(R.string.modem_map_m, stats.metres.toInt())
    else stringResource(R.string.modem_map_km, String.format(Locale.getDefault(), "%.1f", stats.metres / 1_000))
}

/** 16 px bold over 10 px: 30 dp together, under the 36 dp buttons. */
private val TITLE_MODE = AppType.sm.copy(fontSize = 16.sp, lineHeight = 18.sp, fontWeight = androidx.compose.ui.text.font.FontWeight(700))
private val TITLE_NETWORK = AppType.px10.copy(lineHeight = 12.sp)

@Composable
internal fun TrackLegend(
    metric: TrackMetric,
    legends: Legends,
    rat: Rat,
    /** In first-served order, which sets their colours. */
    trackCells: List<Long>,
    cellTitle: (Long) -> String,
    /** Indexes into [trackCells] of cells with a dot on screen; only those are listed. Null lists all. */
    inView: Set<Int>?,
    handovers: Boolean,
    speedDown: Boolean,
    speedUp: Boolean,
    onMetric: (TrackMetric) -> Unit,
    modifier: Modifier = Modifier,
    /** The kept base map credit (LegendCredit). */
    footer: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit = {},
) {
    val colors = appColors
    var picking by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
    androidx.activity.compose.BackHandler(picking) { picking = false }
    val turn by androidx.compose.animation.core.animateFloatAsState(if (picking) 0f else 180f, androidx.compose.animation.core.tween(160), label = "legend-chevron")
    GlassBox(colors.glassControl, RoundedCornerShape(10.dp), modifier, shadow = 2.dp, cached = true) {
        Column(
            Modifier
                .animateContentSize(androidx.compose.animation.core.tween(160))
                .padding(4.dp)
                .width(androidx.compose.foundation.layout.IntrinsicSize.Max)
                .widthIn(min = 112.dp, max = 200.dp),
        ) {
            Row(
                Modifier.fillMaxWidth().height(28.dp)
                    .background(colors.foreground.copy(alpha = 0.07f), RoundedCornerShape(7.dp))
                    .pressable({ picking = !picking }, shape = RoundedCornerShape(7.dp), pressedScale = 0.98f)
                    .padding(start = 8.dp, end = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(metricTitle(metric, rat), style = AppType.xsSemibold, color = colors.foreground, maxLines = 1)
                metricUnit(metric, rat)?.let { Text(it, style = AppType.px10, color = colors.mutedForeground, maxLines = 1) }
                Box(Modifier.weight(1f))
                AppIcon(R.drawable.ic_chevron_up, tint = colors.mutedForeground, size = 12.dp, modifier = Modifier.graphicsLayer { rotationZ = turn })
            }
            if (picking) {
                Column(Modifier.padding(top = 4.dp)) {
                    for (choice in TrackMetric.entries) {
                        MetricChoice(choice, rat, legends, picked = choice == metric) {
                            onMetric(choice)
                            picking = false
                        }
                    }
                }
            } else {
                Column(Modifier.padding(start = 2.dp, end = 4.dp, top = 4.dp, bottom = 1.dp), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                    if (metric == TrackMetric.CELL) {
                        // Newest first.
                        val cells = trackCells.withIndex().reversed().filter { inView == null || it.index in inView }
                        for ((index, cell) in cells.take(MAX_CELLS)) LegendRow(Color(ModemTrack.cellColor(index)), cellTitle(cell))
                        if (cells.size > MAX_CELLS) Text(stringResource(R.string.modem_map_more_cells, cells.size - MAX_CELLS), style = LEGEND_TEXT, color = colors.mutedForeground)
                        if (cells.isEmpty() && trackCells.isNotEmpty()) Text(stringResource(R.string.modem_map_none_in_view), style = LEGEND_TEXT, color = colors.mutedForeground)
                    } else {
                        val legend = legends.of(LegendKey.of(levelOf(metric), rat))
                        for (index in legend.colors.indices) LegendRow(legend.colors[index], rangeText(legend, index))
                        // A rate's track is mostly grey between tests: say what grey means.
                        if (metric == TrackMetric.DOWN || metric == TrackMetric.UP) {
                            LegendRow(colors.mutedForeground.copy(alpha = 1f), stringResource(R.string.modem_map_idle))
                        }
                    }
                    if (handovers) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Box(Modifier.width(12.dp), contentAlignment = Alignment.Center) {
                            Box(Modifier.size(11.dp).border(1.dp, Color(0x8C0B0F12), CircleShape).padding(1.dp).border(2.dp, Color.White, CircleShape))
                        }
                        Text(stringResource(R.string.modem_map_handover), style = LEGEND_TEXT, color = colors.mutedForeground)
                    }
                    if (speedDown || speedUp) SpeedLegendRow(speedDown, speedUp)
                }
            }
            footer()
        }
    }
}

@Composable
private fun MetricChoice(metric: TrackMetric, rat: Rat, legends: Legends, picked: Boolean, onClick: () -> Unit) {
    val colors = appColors
    val strip = if (metric == TrackMetric.CELL) List(5) { Color(ModemTrack.cellColor(it)) }
    else legends.of(LegendKey.of(levelOf(metric), rat)).colors
    Row(
        Modifier.fillMaxWidth().height(34.dp).pressable(onClick, shape = RoundedCornerShape(7.dp), pressedScale = 0.98f).padding(start = 8.dp, end = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(
            metricTitle(metric, rat), style = if (picked) AppType.xsSemibold else AppType.xs,
            color = if (picked) colors.foreground else colors.foreground.copy(alpha = 0.85f), maxLines = 1, modifier = Modifier.weight(1f),
        )
        Row(Modifier.size(width = 44.dp, height = 6.dp).clip(RoundedCornerShape(3.dp))) {
            for (color in strip) Box(Modifier.weight(1f).fillMaxHeight().background(color))
        }
        Box(Modifier.size(14.dp), contentAlignment = Alignment.Center) {
            if (picked) AppIcon(R.drawable.ic_check, tint = colors.primary, size = 14.dp)
        }
    }
}

/** The level whose legend colours [metric] (CELL needs none; RSRP stands in). */
internal fun levelOf(metric: TrackMetric): Level = when (metric) {
    TrackMetric.RSRQ -> Level.RSRQ
    TrackMetric.SINR -> Level.SINR
    TrackMetric.RSSI -> Level.RSSI
    TrackMetric.TX_POWER -> Level.TX_POWER
    TrackMetric.DOWN -> Level.DOWN
    TrackMetric.UP -> Level.UP
    TrackMetric.RSRP, TrackMetric.CELL -> Level.RSRP
}

@Composable
private fun metricTitle(metric: TrackMetric, rat: Rat): String =
    if (metric == TrackMetric.CELL) stringResource(R.string.modem_map_cell) else LegendKey.of(levelOf(metric), rat).title

private fun metricUnit(metric: TrackMetric, rat: Rat): String? =
    if (metric == TrackMetric.CELL) null else LegendKey.of(levelOf(metric), rat).unit

@Composable
private fun LegendRow(color: Color, text: String) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Box(Modifier.width(12.dp), contentAlignment = Alignment.Center) {
            Box(Modifier.size(8.dp).background(color, CircleShape))
        }
        Text(text, style = LEGEND_TEXT, color = appColors.foreground, maxLines = 1)
    }
}

@Composable
private fun SpeedLegendRow(down: Boolean, up: Boolean) {
    val colors = appColors
    val ways = listOfNotNull(false.takeIf { down }, true.takeIf { up })
    Row(verticalAlignment = Alignment.CenterVertically) {
        ways.forEachIndexed { index, upward ->
            val color = if (upward) com.efira.app.ui.speedtest.SpeedUpColor else com.efira.app.ui.speedtest.SpeedDownColor
            Box(Modifier.width(12.dp), contentAlignment = Alignment.Center) {
                com.efira.app.ui.speedtest.DirectionMark(upward, color, 10.dp)
            }
            Text(
                if (upward) "UL" else "DL", style = LEGEND_TEXT, color = colors.foreground, maxLines = 1,
                modifier = Modifier.padding(start = if (index == 0) 6.dp else 4.dp, end = 10.dp),
            )
        }
        Text("Mbps", style = LEGEND_TEXT, color = colors.mutedForeground, maxLines = 1)
    }
}

private val LEGEND_TEXT = AppType.px11.copy(fontWeight = androidx.compose.ui.text.font.FontWeight(400), lineHeight = 14.sp)

/** The track's fade on a SIM switch (out, then in) and its ease-out. */
private const val TRACK_OUT_MS = 150
private const val TRACK_IN_MS = 250
private val TRACK_EASE = androidx.compose.animation.core.CubicBezierEasing(0.33f, 1f, 0.68f, 1f)

/** Half the 20 dp credits button, to centre it on the floating bar. */
private val ATTRIBUTION_HALF = 10.dp

/** A legend range as text: "≥ −85" at the top, "−85 … −95" between, "< −115" at the bottom. */
internal fun rangeText(legend: Legend, index: Int): String {
    val last = legend.colors.lastIndex
    return when {
        last == 0 -> ""
        index == 0 -> "≥ ${legendNumber(legend.bounds[1])}"
        index == last -> "< ${legendNumber(legend.bounds[last])}"
        else -> "${legendNumber(legend.bounds[index])} … ${legendNumber(legend.bounds[index + 1])}"
    }
}

private fun legendNumber(value: Double): String {
    val text = if (value == Math.floor(value)) value.toLong().toString() else value.toString()
    return text.replace('-', '−')
}

/** A file's mast, all its sites as one key. */
private fun mastKey(file: com.efira.app.modem.FileMatch): String = "${file.fileId}:${file.site.mast.index}"

private class Glow(val lon: Double, val lat: Double, val color: String, val key: String)

/** GeoJSON for the served sites' glow: `c` the colour, `n` 1 for the one serving now. */
private fun servedJson(glows: List<Glow>, serving: String?): String {
    if (glows.isEmpty()) return MapEngine.EMPTY
    val out = StringBuilder("""{"type":"FeatureCollection","features":[""")
    glows.forEachIndexed { index, glow ->
        if (index > 0) out.append(',')
        out.append("""{"type":"Feature","geometry":{"type":"Point","coordinates":[""").append(glow.lon).append(',').append(glow.lat)
        out.append("""]},"properties":{"c":"""").append(glow.color).append("""","n":""").append(if (glow.key == serving) 1 else 0).append("}}")
    }
    return out.append("]}").toString()
}

@Composable
private fun MenuToggle(title: String, checked: Boolean, enabled: Boolean = true, onClick: () -> Unit) {
    val shade by androidx.compose.animation.core.animateFloatAsState(if (enabled) 1f else 0.4f, tween(150), label = "menu-toggle")
    Row(
        Modifier.fillMaxWidth().height(44.dp).pressable(onClick, enabled = enabled, shape = RoundedCornerShape(6.dp), pressedScale = 0.99f)
            .graphicsLayer { alpha = shade }.padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(title, style = AppType.sm, color = appColors.foreground, maxLines = 1, modifier = Modifier.weight(1f))
        // The row fades as a whole (the switch's own disabled look would jump and dim it twice).
        com.efira.app.ui.settings.AppSwitch(checked, onToggle = onClick.takeIf { enabled })
    }
}

@Composable
private fun LabelsRow(values: Boolean, down: Boolean, up: Boolean, settings: com.efira.app.core.Settings) {
    Column(Modifier.fillMaxWidth().padding(start = 2.dp, end = 2.dp, top = 10.dp, bottom = 6.dp)) {
        Text(stringResource(R.string.modem_map_labels), style = AppType.sm, color = appColors.foreground, maxLines = 1, modifier = Modifier.padding(start = 6.dp, bottom = 2.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            LabelTick(values, stringResource(R.string.modem_map_label_values)) { settings.modemMapValues.set(!values) }
            LabelTick(down, stringResource(R.string.modem_map_label_down)) { settings.modemMapSpeedDown.set(!down) }
            LabelTick(up, stringResource(R.string.modem_map_label_up)) { settings.modemMapSpeedUp.set(!up) }
        }
    }
}

@Composable
private fun LabelTick(checked: Boolean, label: String, onClick: () -> Unit) {
    val ink by androidx.compose.animation.animateColorAsState(if (checked) appColors.foreground else appColors.mutedForeground, tween(150), label = "label-tick")
    Row(
        Modifier.height(32.dp).pressable(onClick, shape = RoundedCornerShape(6.dp), pressedScale = 0.96f).padding(horizontal = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        com.efira.app.ui.filters.TickBox(checked)
        Text(label, style = AppType.xsMedium, color = ink, maxLines = 1)
    }
}

@Composable
private fun BaseMapSection(settings: com.efira.app.core.Settings) {
    val colors = appColors
    val style by settings.mapStyle.collectAsStateWithLifecycle()
    val variant by settings.mapVariant.state.collectAsStateWithLifecycle()
    val labels by settings.mapSatelliteLabels.state.collectAsStateWithLifecycle()
    // The variant the map would use (the theme's, or the one picked).
    fun dark(choice: MapStyleId) = if (!choice.hasVariants || variant == MapVariant.AUTO) colors.isDark else variant == MapVariant.DARK
    Column(Modifier.widthIn(max = 300.dp)) {
        Text(
            stringResource(R.string.map_style).uppercase(), style = AppType.px10.copy(fontWeight = androidx.compose.ui.text.font.FontWeight(600), letterSpacing = 0.25.sp),
            color = colors.mutedForeground, modifier = Modifier.padding(start = 8.dp, top = 8.dp, bottom = 4.dp),
        )
        for (row in com.efira.app.map.MapStyles.offered().chunked(3)) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 2.dp)) {
                for (choice in row) {
                    val picked = choice == com.efira.app.map.MapStyles.shown(style)
                    Column(
                        Modifier.weight(1f).pressable({ settings.setMapStyle(choice) }, shape = RoundedCornerShape(8.dp), pressedScale = 0.96f).padding(horizontal = 2.dp, vertical = 4.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(3.dp),
                    ) {
                        com.efira.app.ui.main.StyleThumbnail(choice, dark(choice), picked, Modifier.size(52.dp))
                        Text(
                            com.efira.app.ui.main.styleShortName(choice), style = if (picked) AppType.px10.copy(fontWeight = androidx.compose.ui.text.font.FontWeight(600)) else AppType.px10,
                            color = if (picked) colors.foreground else colors.mutedForeground, maxLines = 1,
                        )
                    }
                }
            }
        }
        if (style.hasVariants) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 4.dp).height(30.dp)
                    .background(colors.muted, RoundedCornerShape(9.dp)).padding(3.dp),
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                for (option in MapVariant.entries) {
                    val on = option == variant
                    val shape = RoundedCornerShape(7.dp)
                    Box(
                        Modifier.weight(1f).fillMaxHeight()
                            .then(
                                when {
                                    !on -> Modifier
                                    colors.isDark -> Modifier.background(colors.input.copy(alpha = colors.input.alpha * 0.3f), shape).border(1.dp, colors.input, shape)
                                    else -> Modifier.shadow(1.dp, shape, ambientColor = Color.Black.copy(alpha = 0.1f), spotColor = Color.Black.copy(alpha = 0.1f)).background(colors.background, shape)
                                },
                            )
                            .pressable({ settings.mapVariant.set(option) }, shape = shape, pressedScale = 0.97f)
                            .padding(horizontal = 8.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            stringResource(
                                when (option) {
                                    MapVariant.AUTO -> R.string.map_variant_auto
                                    MapVariant.LIGHT -> R.string.map_variant_light
                                    MapVariant.DARK -> R.string.map_variant_dark
                                },
                            ),
                            style = AppType.xsMedium, color = if (on) colors.foreground else colors.mutedForeground, maxLines = 1,
                        )
                    }
                }
            }
        }
        if (style.isSatellite) MenuToggle(stringResource(R.string.map_satellite_labels), labels) { settings.mapSatelliteLabels.set(!labels) }
    }
}

@Composable
private fun MenuChoice(icon: Int, title: String, picked: Boolean, onClick: () -> Unit) {
    val colors = appColors
    Row(
        Modifier.fillMaxWidth().height(44.dp).pressable(onClick, shape = RoundedCornerShape(6.dp), pressedScale = 0.99f).padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        AppIcon(icon, tint = colors.foreground, size = 16.dp)
        Text(title, style = AppType.sm, color = colors.foreground, maxLines = 1, modifier = Modifier.weight(1f))
        Box(Modifier.size(16.dp)) { if (picked) AppIcon(R.drawable.ic_check, tint = colors.primary, size = 16.dp) }
    }
}

@Composable
private fun MenuSeparator() {
    val line = appColors.border
    Box(Modifier.padding(vertical = 4.dp).fillMaxWidth().height(1.dp).background(line))
}

/** Retry delay for a track cell that no file named. */
private const val RETRY_MS = 30_000L

/**
 * Names one SIM's track cells as the page does, at the reading where each first served. Unpacking those readings is the
 * slow part (minutes of log per cell), so each cell is read once, after the track is drawn, and matched again as the files
 * change ([match]); one whose reading named none is read again after [RETRY_MS]. [name] and [match] run off the main
 * thread; [known] is thread-safe.
 */
private class CellNaming {
    private val named = HashMap<Long, com.efira.app.modem.ResolvedCell>()
    private val read = HashMap<Long, com.efira.app.modem.ResolvedCell>()
    private val missed = HashMap<Long, Long>()

    /** Where the phone was when each first served. */
    private val places = HashMap<Long, com.efira.app.modem.LatLon>()

    /** Names the cells read so far by [files], which have changed: a site may be gone, or stand elsewhere by now. */
    fun match(files: FileCellIndex) = synchronized(this) {
        for ((id, was) in read.entries.map { it.key to it.value }) {
            val file = files.resolve(was.cell, FileCellIndex.networkOf(was.cell.mcc, was.cell.mnc), places[id])
            val now = com.efira.app.modem.ResolvedCell(was.cell, file?.cell?.azimuth?.takeIf { it >= 0 }?.let { com.efira.app.modem.Azimuth(it, estimated = false) }, file)
            read[id] = now
            if (file != null) named[id] = now else named -= id
        }
    }

    /** Cells resolved so far: those a file names, and all that were read. */
    fun known(): Pair<Map<Long, com.efira.app.modem.ResolvedCell>, Map<Long, com.efira.app.modem.ResolvedCell>> =
        synchronized(this) { HashMap(named) to HashMap(read) }

    /** Names [cells] not named yet; stops between cells when cancelled (another track shown). */
    suspend fun name(
        cells: List<Long>, samples: List<com.efira.app.modem.Sample>, session: ModemSession, slot: Int, modem: com.efira.app.modem.ModemMonitor,
    ): Pair<Map<Long, com.efira.app.modem.ResolvedCell>, Map<Long, com.efira.app.modem.ResolvedCell>> {
        val now = System.currentTimeMillis()
        val due = synchronized(this) { cells.filter { it !in named && missed[it]?.let { at -> now - at < RETRY_MS } != true } }
        resolve(due, samples, session, slot, modem, now)
        return known()
    }

    /** All of [cells] resolved, reading only those never read (a track export wants every one, named or not). */
    suspend fun all(
        cells: List<Long>, samples: List<com.efira.app.modem.Sample>, session: ModemSession, slot: Int, modem: com.efira.app.modem.ModemMonitor,
    ): Map<Long, com.efira.app.modem.ResolvedCell> {
        val due = synchronized(this) { cells.filter { it !in read } }
        resolve(due, samples, session, slot, modem, System.currentTimeMillis())
        return known().second
    }

    private suspend fun resolve(
        due: List<Long>, samples: List<com.efira.app.modem.Sample>, session: ModemSession, slot: Int, modem: com.efira.app.modem.ModemMonitor, now: Long,
    ) {
        if (due.isEmpty()) return
        // When each cell first served, in one pass over the readings.
        val wanted = due.toHashSet()
        val first = HashMap<Long, Long>()
        for (sample in samples) {
            val cell = sample.cellId ?: continue
            if (cell in wanted && cell !in first) first[cell] = sample.at
        }
        for (cell in due) {
            currentCoroutineContext().ensureActive()
            val at = first[cell] ?: continue
            val (reading, place) = session.readingAt(at)
            val serving = modem.named(reading, place, files = !session.meta.anonymous).sims.firstOrNull { it.sim.slot == slot }?.primary
            synchronized(this) {
                if (serving != null) read[cell] = serving
                if (place != null) places[cell] = place
                if (serving != null && serving.file != null) named[cell] = serving else missed[cell] = now
            }
        }
    }
}

/** A recording's track is rebuilt at most this often, plus this again per [LONG_TRACK_DOTS] dots. */
private const val UPDATE_MS = 1_500L
private const val LONG_TRACK_DOTS = 5_000

/** On first view a track wider than this is fitted whole; a smaller one centres on the phone. */
private const val FIT_METRES = 300.0

private const val FOLLOW_ZOOM = 16.0

/** Car mode, two SIMs: each track's offset from the road's middle; the equator converts it to metres at a zoom. */
private const val CAR_TRACK_ASIDE_DP = 6.5
private const val EQUATOR_METRES = 40_075_016.686

/** Car mode: the camera returns to the phone this long after a map gesture. */
private const val CAR_FOLLOW_AGAIN_MS = 10_000L

/** Lets an opened site's card lay out and enter the map padding before the camera moves. */
private const val FILE_FLY_SETTLE_MS = 120L

/** Minimum zoom when flying to an opened file site. */
private const val FILE_ZOOM = 15.0

/** The GPS panel leaves at least this much map under the head card, and is never shorter than the minimum. */
private val GPS_TEST_MAP_STRIP = 140.dp
private val GPS_TEST_MIN = 220.dp

/** The legend lists this many newest cells; the rest are counted. */
private const val MAX_CELLS = 6

/** A tapped dot nearer than this to the head card or the panels below is moved into the free part, in this time. */
private val DOT_CLEAR = 24.dp
private const val DOT_INTO_VIEW_MS = 320
