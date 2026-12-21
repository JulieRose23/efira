package com.efira.app.ui.modem

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import com.efira.app.ui.components.pressTint
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.efira.app.EfiraApp
import com.efira.app.R
import com.efira.app.map.CarTrip
import com.efira.app.modem.FileMatch
import com.efira.app.modem.Geo
import com.efira.app.modem.LatLon
import com.efira.app.modem.ModemState
import com.efira.app.modem.Rat
import com.efira.app.modem.ResolvedCell
import com.efira.app.modem.ResolvedSim
import com.efira.app.modem.SimControl
import com.efira.app.modem.log.ModemSession
import com.efira.app.ui.components.GlassBox
import com.efira.app.ui.components.AppIcon
import com.efira.app.ui.components.pressable
import com.efira.app.ui.glass.GlassState
import com.efira.app.ui.glass.LocalGlass
import com.efira.app.ui.settings.Text
import com.efira.app.ui.settings.hideId
import com.efira.app.ui.theme.NunitoSans
import com.efira.app.ui.theme.appColors
import com.efira.app.widget.SiteWidget
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

/*
 * Car mode: the modem's levels in large type for a phone in a car holder. Laid out for a 412 × 915 dp screen and
 * scaled to the phone's ([CarCanvas]).
 */

/** Car mode state held by the modem page: on or off, the current face, and the drive so far. */
@Stable
internal class CarState {
    var on by mutableStateOf(false)

    /** Levels over the modem map instead of alone. */
    var map by mutableStateOf(false)

    /** The drive summary is showing (over either face). */
    var summary by mutableStateOf(false)

    /** When the drive began; the summary covers readings since. */
    var startedAt by mutableLongStateOf(0L)

    /** Marked positions (taps), in order; null where the location was unknown. */
    var marks by mutableStateOf(emptyList<LatLon?>())
    var markedAt by mutableLongStateOf(0L)

    /** The phone's course, degrees from north; null until it has moved. */
    var course by mutableStateOf<Double?>(null)

    /** Shown SIM slots, in order; on the map the first one's track is on the left of the road. */
    var slots by mutableStateOf(emptyList<Int>())

    /** Map area covered by the card and the bar, px from each edge; the camera centres in the rest. */
    var room by mutableStateOf(CarRoom(0, 0, 0, 0))

    /** The modem page section to return to. */
    var from = ModemSection.MODEM

    fun start(from: ModemSection, now: Long) {
        this.from = from
        startedAt = now
        marks = emptyList()
        markedAt = 0L
        course = null
        summary = false
        on = true
    }

    fun mark(place: LatLon?, now: Long) {
        marks = marks + place
        markedAt = now
    }
}

internal data class CarRoom(val left: Int, val top: Int, val right: Int, val bottom: Int)

/** A serving cell change: the new band and PCI. */
internal class CarEvent(val at: Long, val band: String?, val rat: Rat, val pci: Int?)

/** What Car mode's voice announces. */
internal sealed class CarSaid {
    class Cell(val network: String, val band: String) : CarSaid()
    class Lost(val network: String) : CarSaid()
    class Back(val network: String) : CarSaid()
}

/**
 * Tracks each SIM across readings: its last reading with a serving cell (kept once service is lost), and changes: a
 * new cell, service lost and regained.
 */
internal class CarWatch {
    val served = mutableStateMapOf<Int, Pair<ResolvedSim, Long>>()
    val events = mutableStateMapOf<Int, CarEvent>()
    private val cells = HashMap<Int, String>()
    private val coming = HashMap<Int, Pair<String, Int>>()
    private val lostAt = HashMap<Int, Long>()
    private val saidLost = HashSet<Int>()

    fun take(sims: List<ResolvedSim>, waiting: Boolean, now: Long, say: (CarSaid) -> Unit) {
        if (waiting) return
        val present = HashSet<Int>()
        for (sim in sims) {
            val slot = sim.sim.slot
            present.add(slot)
            val name = networkName(sim) ?: "SIM ${slot + 1}"
            val primary = sim.primary
            if (primary == null) {
                lost(slot, name, now, say)
                continue
            }
            served[slot] = sim to now
            if (lostAt.remove(slot) != null && saidLost.remove(slot)) say(CarSaid.Back(name))
            val shown = shownCell(sim) ?: continue
            // The anchor and, beside it, the NR leg: a change in either counts.
            val leg = shown.takeIf { it !== primary.cell }
            val key = "${primary.cell.rat}:${primary.cell.cellId ?: "${primary.cell.arfcn}/${primary.cell.pci}"}|${leg?.arfcn}/${leg?.pci}"
            val before = cells[slot]
            if (before == null) {
                cells[slot] = key
                continue
            }
            if (before == key) {
                coming.remove(slot)
                continue
            }
            // A cell present for one reading only (a leg Android shows and drops) isn't a handover.
            val seen = coming[slot]?.takeIf { it.first == key }?.second ?: 0
            if (seen + 1 < SETTLED_READINGS) {
                coming[slot] = key to seen + 1
                continue
            }
            coming.remove(slot)
            cells[slot] = key
            val band = bandOf(shown)
            events[slot] = CarEvent(now, band, shown.rat, shown.pci)
            if (band != null) say(CarSaid.Cell(name, band))
        }
        for (slot in served.keys.toList()) if (slot !in present) lost(slot, served[slot]?.first?.let(::networkName) ?: "SIM ${slot + 1}", now, say)
    }

    private fun lost(slot: Int, name: String, now: Long, say: (CarSaid) -> Unit) {
        val since = lostAt.getOrPut(slot) { now }
        cells.remove(slot)
        coming.remove(slot)
        // Announced only once it lasts: a reading or two without a cell isn't lost service.
        if (slot in served && now - since >= LOST_SAID_MS && saidLost.add(slot)) say(CarSaid.Lost(name))
    }

    private companion object {
        const val SETTLED_READINGS = 2
        const val LOST_SAID_MS = 3_000L
    }
}

/** The cell whose levels the serving panel and Car mode show: the NR leg beside an LTE anchor, else the serving one. */
private fun shownCell(sim: ResolvedSim): com.efira.app.modem.RadioCell? {
    val anchor = sim.primary?.cell ?: return null
    return (if (anchor.rat == Rat.LTE) sim.secondary.firstOrNull { it.cell.rat == Rat.NR }?.cell else null) ?: anchor
}

private fun bandOf(cell: com.efira.app.modem.RadioCell): String? =
    if (cell.rat == Rat.GSM) gsmBandShort(cell.arfcn, cell.mcc) else cell.bandName?.let(::bandLabel)

/** A SIM in Car mode: the live reading, or the last one with a serving cell once service is lost. */
private class CarSim(val slot: Int, val sim: ResolvedSim, val lostSince: Long?, val event: CarEvent?) {
    val lost: Boolean get() = lostSince != null || sim.primary == null
}

/** One of a SIM's two numbers, named and coloured as in the serving panel. */
private class CarLevel(val label: String, val unit: String, val value: Double?, val level: Level, val rat: Rat)

private fun carLevels(sim: ResolvedSim): Pair<CarLevel, CarLevel>? {
    val cell = shownCell(sim) ?: return null
    val nr = cell.rat == Rat.NR
    // NR without SS levels (Android, some modems beside an LTE anchor): use the CSI ones, labelled so.
    val csiPower = nr && cell.rsrp == null && cell.csiRsrp != null
    val csiQuality = nr && cell.sinr == null && cell.csiSinr != null
    val power = CarLevel(
        if (csiPower) "CSI-RSRP" else if (nr) "SS-RSRP" else if (cell.rat == Rat.LTE) "RSRP" else if (cell.rat == Rat.GSM) "RxLev" else "RSCP", "dBm",
        if (csiPower) cell.csiRsrp else cell.rsrp ?: cell.rssi,
        when (cell.rat) {
            Rat.WCDMA -> Level.RSCP
            Rat.GSM -> Level.RXLEV
            else -> Level.RSRP
        },
        cell.rat,
    )
    val quality = when (cell.rat) {
        Rat.GSM -> CarLevel("C/I", "dB", sim.sim.diag?.gsm?.ci, Level.C2I, cell.rat)
        Rat.WCDMA -> CarLevel("Ec/No", "dB", cell.rsrq, Level.ECN0, cell.rat)
        // The signal report's SINR (no root) is marked, as on the modem page.
        else -> CarLevel((if (csiQuality) "CSI-SINR" else if (nr) "SS-SINR" else "SINR") + if (!csiQuality && cell.sinrReported) "*" else "", "dB", if (csiQuality) cell.csiSinr else cell.sinr, Level.SINR, cell.rat)
    }
    return power to quality
}

/** The SIM's bands: NR's, then the others, each once, serving first. */
private fun carBands(sim: ResolvedSim): Pair<List<String>, List<String>> {
    val cells = (listOfNotNull(sim.primary) + sim.secondary).map { it.cell }
    return cells.filter { it.rat == Rat.NR }.mapNotNull(::bandOf).distinct() to cells.filter { it.rat != Rat.NR }.mapNotNull(::bandOf).distinct()
}

/** The serving cell's site: name, distance and bearing. */
internal class CarSite(val name: String, val distanceM: Double?, val bearing: Int?, val file: FileMatch?)

/** The serving cell's site from the loaded cell files. */
internal fun carSite(cell: ResolvedCell, phone: LatLon?): CarSite? {
    val file = cell.file ?: return null
    val at = LatLon(file.site.lat, file.site.lon)
    return CarSite(
        file.site.name + if (file.ambiguous) " ?" else "",
        file.distanceM ?: phone?.let { Geo.distance(it, at) },
        phone?.let { SiteWidget.SiteView.bearing(it, at) },
        file,
    )
}

/** Context a block needs besides its SIM: the time, the latest mark, the phone's course and position. */
private class CarScene(
    val services: EfiraApp.Services,
    /** The modem source; Android alone doesn't report how many NR carriers there are. */
    val source: com.efira.app.modem.SourceKind?,
    val now: Long,
    val marked: String?,
    val course: Double?,
    val phone: LatLon?,
    val dataSlot: Int?,
    /** Car mode settings: bands and PCI under the levels, and the site below them. */
    val bands: Boolean,
    val station: Boolean,
)

/**
 * Car mode over the modem page. [sims] are the page's readings ([picked]: the slot the page shows, used when Car mode
 * is set to one SIM); [session] feeds the summary. [hasMap]: a map can go under the levels ([mapGlass] once it is up);
 * [onMap] toggles it. [onMark] gets taps on the levels (or, on the map, off the card). [onClose] exits; [onLogs] exits
 * to the logs.
 */
@Composable
internal fun CarMode(
    services: EfiraApp.Services,
    car: CarState,
    state: ModemState,
    sims: List<ResolvedSim>,
    picked: Int,
    session: ModemSession?,
    hasMap: Boolean,
    mapGlass: GlassState?,
    onMap: (Boolean) -> Unit,
    onMark: () -> Unit,
    onClose: () -> Unit,
    onLogs: () -> Unit,
) {
    val colors = appColors
    val context = LocalContext.current
    // Keep the screen on while Car mode shows, regardless of the app's setting.
    val view = LocalView.current
    DisposableEffect(view) {
        val was = view.keepScreenOn
        view.keepScreenOn = true
        onDispose { view.keepScreenOn = was }
    }

    // The speech engine, alive only while the voice is on.
    val voiceOn by services.settings.carVoice.state.collectAsStateWithLifecycle()
    val bothSims by services.settings.carBothSims.state.collectAsStateWithLifecycle()
    val bandsOn by services.settings.carBands.state.collectAsStateWithLifecycle()
    val stationOn by services.settings.carStation.state.collectAsStateWithLifecycle()
    val markOn by services.settings.carMark.state.collectAsStateWithLifecycle()
    val summaryOn by services.settings.carSummary.state.collectAsStateWithLifecycle()
    val voice = remember { arrayOfNulls<CarVoice>(1) }
    val turnedOn = remember { booleanArrayOf(false) }
    DisposableEffect(voiceOn) {
        if (voiceOn) voice[0] = CarVoice(context).also { if (turnedOn[0]) it.say(context.getString(R.string.car_say_on)) }
        turnedOn[0] = false
        onDispose {
            voice[0]?.close()
            voice[0] = null
        }
    }

    val watch = remember { CarWatch() }
    LaunchedEffect(sims, state.waiting) {
        watch.take(sims, state.waiting, System.currentTimeMillis()) { said ->
            voice[0]?.say(
                when (said) {
                    is CarSaid.Cell -> context.getString(R.string.car_say_cell, said.network, said.band)
                    is CarSaid.Lost -> context.getString(R.string.car_say_lost, said.network)
                    is CarSaid.Back -> context.getString(R.string.car_say_back, said.network)
                },
            )
        }
    }

    // Course from one fix to the next far enough away (a standing phone's fixes wander).
    val phone = state.location
    val wayFrom = remember { arrayOfNulls<LatLon>(1) }
    LaunchedEffect(phone?.lat, phone?.lon) {
        val here = phone ?: return@LaunchedEffect
        val from = wayFrom[0]
        if (from == null) {
            wayFrom[0] = here
        } else if (Geo.distance(from, here) >= COURSE_STEP_M) {
            car.course = SiteWidget.SiteView.bearing(from, here).toDouble()
            wayFrom[0] = here
        }
    }

    // A per-second clock: a kept reading's age, and how long a line stays switched.
    val now by produceState(System.currentTimeMillis()) {
        while (true) {
            value = System.currentTimeMillis()
            delay(1_000)
        }
    }
    val read = (sims.map { it.sim.slot } + watch.served.keys).distinct().sorted().take(2)
    // One SIM by choice: the one the modem page shows (the first one read until that one is).
    val slots = if (bothSims) read else read.filter { it == picked }.ifEmpty { read.take(1) }
    val shown = slots.mapNotNull { slot ->
        val live = sims.firstOrNull { it.sim.slot == slot }
        val kept = watch.served[slot]
        when {
            live?.primary != null -> CarSim(slot, live, null, watch.events[slot])
            kept != null -> CarSim(slot, kept.first, kept.second, null)
            live != null -> CarSim(slot, live, null, null)
            else -> null
        }
    }
    SideEffect { if (car.slots != slots) car.slots = slots }
    val marked = if (car.marks.isNotEmpty() && now - car.markedAt < MARK_SHOWN_MS) {
        stringResource(R.string.car_mark, car.marks.size) + " · " + remember(car.markedAt) { android.text.format.DateFormat.getTimeFormat(context).format(java.util.Date(car.markedAt)) }
    } else null
    val dataSlot = remember(slots) { SimControl.dataSlot(context) }
    val scene = CarScene(services, state.source, now, marked, car.course, phone, dataSlot, bandsOn, stationOn)

    // Back toggles the exit summary (from it, back to driving); with the summary off, it exits at once.
    androidx.activity.compose.BackHandler { if (summaryOn || car.summary) car.summary = !car.summary else onClose() }

    var rootSize by remember { mutableStateOf(IntSize.Zero) }
    // Alone, the levels cover the modem page (and catch taps through); over the map only the card and the bar do. No
    // jumps between the two: the levels' background fades out once the map is up beneath it (the page turns to its map
    // in CAR_TURN_MS) and back in; the levels and the card crossfade; the bar stays put, its pill sliding and its
    // background turning to glass.
    val overMap = car.map && !car.summary && hasMap
    val ground = animateFloatAsState(
        if (overMap) 0f else 1f,
        if (overMap) tween(CAR_FADE_MS, delayMillis = CAR_TURN_MS, easing = FastOutSlowInEasing) else tween(CAR_TURN_MS, easing = FastOutSlowInEasing),
        label = "car-ground",
    )
    val grounded by remember { derivedStateOf { ground.value > 0f } }
    val dockGlass = remember(mapGlass != null) { if (mapGlass != null) ({ 1f - ground.value }) else null }
    val face = when {
        car.summary -> CarFace.SUMMARY
        overMap -> CarFace.MAP
        else -> CarFace.LEVELS
    }
    Box(Modifier.fillMaxSize().onSizeChanged { rootSize = it }) {
        if (grounded) Box(Modifier.fillMaxSize().graphicsLayer { alpha = ground.value }.background(colors.background))
        if (!overMap) Box(Modifier.fillMaxSize().pointerInput(Unit) {})
        BoxWithConstraints(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
            val land = maxWidth > maxHeight
            CarCanvas(land, maxWidth, maxHeight) {
                var dockAt by remember { mutableStateOf(androidx.compose.ui.geometry.Rect.Zero) }
                AnimatedContent(
                    face,
                    Modifier.fillMaxSize(),
                    transitionSpec = {
                        // Into the map face the card waits for the page to turn to its map; otherwise it shows at once.
                        if (targetState == CarFace.MAP) fadeIn(tween(CAR_FADE_MS, delayMillis = CAR_TURN_MS)) togetherWith fadeOut(tween(CAR_FADE_MS))
                        else fadeIn(tween(CAR_FADE_MS)) togetherWith fadeOut(tween(CAR_FADE_MS))
                    },
                    label = "car-face",
                ) { shownFace ->
                    when (shownFace) {
                        CarFace.SUMMARY -> CarSummary(services, car, session, shown, land, onDone = onClose, onLogs = onLogs)
                        CarFace.MAP -> CompositionLocalProvider(LocalGlass provides (mapGlass ?: LocalGlass.current)) {
                            CarOverMap(shown, scene, land, rootSize, mapGlass != null, dockAt) { car.room = it }
                        }
                        CarFace.LEVELS -> CarLevels(shown, scene, land, state, onMark.takeIf { markOn })
                    }
                }
                // One bar for both faces: at the bottom, or upright at the right edge in landscape.
                androidx.compose.animation.AnimatedVisibility(
                    face != CarFace.SUMMARY, Modifier.fillMaxSize(),
                    enter = fadeIn(tween(CAR_FADE_MS)), exit = fadeOut(tween(CAR_FADE_MS)),
                ) {
                    Box(Modifier.fillMaxSize()) {
                        Box(
                            (if (land) Modifier.align(Alignment.CenterEnd).padding(end = 14.dp) else Modifier.align(Alignment.BottomCenter).padding(bottom = 16.dp))
                                .onGloballyPositioned { dockAt = it.boundsInRoot() },
                        ) {
                            CompositionLocalProvider(LocalGlass provides (mapGlass ?: LocalGlass.current)) {
                                CarDock(
                                    map = car.map && hasMap, hasMap = hasMap, voice = voiceOn, vertical = land,
                                    glass = dockGlass,
                                    onLevels = { onMap(false) },
                                    onMap = { onMap(true) },
                                    onVoice = {
                                        turnedOn[0] = !voiceOn
                                        services.settings.carVoice.set(!voiceOn)
                                    },
                                    onClose = { if (summaryOn) car.summary = true else onClose() },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

/** Car mode faces: levels alone, levels over the map, the drive summary. */
private enum class CarFace { LEVELS, MAP, SUMMARY }

/** The modem page's switch between its pages and its map, ms (ModemScreen's sections crossfade as long). */
private const val CAR_TURN_MS = 160

/** Crossfade of the levels and the map card, and of the levels' background, ms. */
private const val CAR_FADE_MS = 260

/**
 * Lays out content for 412 × 915 dp (or landscape) and scales it to the phone. Text ignores the font scale: larger text
 * would push the already large numbers out of place.
 */
@Composable
private fun CarCanvas(land: Boolean, width: Dp, height: Dp, content: @Composable () -> Unit) {
    val density = LocalDensity.current
    val scale = (if (land) minOf(height / LAND_HEIGHT, width / LAND_LEAST_WIDTH) else minOf(width / PORT_WIDTH, height / PORT_LEAST_HEIGHT)).coerceIn(0.7f, 1.8f)
    CompositionLocalProvider(LocalDensity provides Density(density.density * scale, 1f), content = content)
}

/** The levels alone: one block per SIM, with room for the bar (drawn over them by [CarMode], as over the map). */
@Composable
private fun CarLevels(shown: List<CarSim>, scene: CarScene, land: Boolean, state: ModemState, onTap: (() -> Unit)?) {
    val colors = appColors
    val many = shown.size > 1
    val line = colors.foreground.copy(alpha = if (colors.isDark) 0.10f else 0.12f)
    val tap = if (onTap != null) Modifier.clickable(remember { MutableInteractionSource() }, indication = null, onClick = onTap) else Modifier
    val blocks: @Composable (Modifier, @Composable (Modifier) -> Unit) -> Unit = { each, between ->
        if (shown.isEmpty()) {
            Box(each, contentAlignment = Alignment.Center) {
                Text(
                    stringResource(if (state.blocked == com.efira.app.modem.Blocked.NO_SIM) R.string.modem_no_sim_title else R.string.modem_waiting),
                    style = CarType.label, color = colors.mutedForeground,
                )
            }
        }
        shown.forEachIndexed { index, sim ->
            if (index > 0) between(Modifier.background(line))
            CarBlock(sim, scene, many, land, each)
        }
    }
    if (land) {
        Row(Modifier.fillMaxSize().padding(start = 26.dp, end = 14.dp, top = 12.dp, bottom = 12.dp)) {
            Row(Modifier.weight(1f).fillMaxHeight().then(tap)) {
                blocks(Modifier.weight(1f).fillMaxHeight()) { Box(Modifier.padding(horizontal = 28.dp, vertical = 4.dp).width(1.dp).fillMaxHeight().then(it)) }
            }
            Spacer(Modifier.width(18.dp + DOCK_THICK))
        }
    } else {
        Column(Modifier.fillMaxSize().padding(start = 22.dp, end = 22.dp, top = 6.dp, bottom = 16.dp)) {
            Column(Modifier.weight(1f).fillMaxWidth().then(tap)) {
                blocks(Modifier.weight(1f).fillMaxWidth()) { Box(Modifier.fillMaxWidth().height(1.dp).then(it)) }
            }
            Spacer(Modifier.height(12.dp + DOCK_THICK))
        }
    }
}

@Composable
private fun CarBlock(sim: CarSim, scene: CarScene, many: Boolean, land: Boolean, modifier: Modifier) {
    val legends = rememberLegends(scene.services, sim.slot)
    val pciFormat = scene.services.settings.pciFormat.collect(sim.slot)
    val staleness = animateFloatAsState(if (sim.lost) 1f else 0f, tween(STALE_MS), label = "car-stale")
    // A single SIM gets the whole screen: numbers stacked (side by side in landscape) and larger.
    val stacked = !many && !land
    val size = if (many) 88 else if (land) 150 else 160
    CompositionLocalProvider(LocalLegends provides legends, LocalPciFormat provides pciFormat) {
        Column(modifier, verticalArrangement = Arrangement.Center) {
            CarHead(sim, scene, tagged = many)
            Column(Modifier.fillMaxWidth().staleLook { staleness.value }) {
                Spacer(Modifier.height(if (stacked) 26.dp else 14.dp))
                CarPair(sim, stacked, size, bar = if (many) 12.dp else 14.dp, gap = if (many) 20.dp else 56.dp, split = if (many) 1.6f else 1.25f, labels = true)
                val under = if (many) 12.dp else if (land) 16.dp else 24.dp
                if (scene.bands) CarFoot(sim, if (many) CarType.foot else CarType.footLarge, Modifier.padding(top = under))
                if (scene.station) CarSiteRow(sim, scene, Modifier.padding(top = if (!scene.bands) under else if (many) 4.dp else 8.dp))
            }
        }
    }
}

@Composable
private fun CarHead(sim: CarSim, scene: CarScene, tagged: Boolean) {
    val colors = appColors
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
        Column(Modifier.weight(1f)) {
            val title = modeTitle(sim.sim, scene.source)
            val text = buildAnnotatedString {
                append(title?.mode ?: stringResource(R.string.modem_title))
                title?.aggregation?.let { withStyle(SpanStyle(fontSize = 24.sp, fontWeight = FontWeight(600), letterSpacing = 0.sp, color = colors.mutedForeground)) { append(" $it") } }
            }
            CarTurn(sim.lost, { it }, Modifier.fillMaxWidth()) { lost ->
                if (lost) Text(stringResource(R.string.modem_no_service_title), style = CarType.title, color = colors.destructive, maxLines = 1)
                else Text(text, style = CarType.title, color = colors.foreground, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            val line = carLine(sim, scene, short = false)
            CarTurn(line, { it.kind }, Modifier.fillMaxWidth()) { shown ->
                Text(
                    shown.text, style = if (shown.kind == CarLineKind.QUIET) CarType.sub else CarType.subStrong,
                    color = if (shown.kind == CarLineKind.QUIET) colors.mutedForeground else colors.foreground, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (tagged) CarTag(sim.slot, data = sim.slot == scene.dataSlot, small = false, Modifier.padding(top = 5.dp))
    }
}

private enum class CarLineKind { QUIET, EVENT, MARK }

/**
 * Equal while the text is unchanged, so a reading that changes nothing doesn't restart its transition (CarTurn);
 * otherwise every reading would redraw the screen at full display rate for 280 ms.
 */
private data class CarLine(val kind: CarLineKind, val text: String)

/** The title line by priority: a fresh mark, a recent handover, else the network (with the reading's age once lost). */
@Composable
private fun carLine(sim: CarSim, scene: CarScene, short: Boolean): CarLine {
    val pci = LocalPciFormat.current
    val event = sim.event?.takeIf { !sim.lost && scene.now - it.at < EVENT_SHOWN_MS }
    val network = networkName(sim.sim).orEmpty()
    return when {
        scene.marked != null -> CarLine(CarLineKind.MARK, scene.marked)
        event != null -> CarLine(
            CarLineKind.EVENT,
            stringResource(
                R.string.car_handover,
                listOfNotNull(event.band, event.pci?.takeIf { !short }?.let { hideId(pci.id(event.rat, it)) }).joinToString(" · "),
            ),
        )
        sim.lostSince != null -> CarLine(CarLineKind.QUIET, stringResource(R.string.modem_last_data_ago, elapsedText(scene.now - sim.lostSince)))
        sim.sim.sim.limited -> CarLine(CarLineKind.QUIET, listOf(stringResource(R.string.modem_limited_service), network).filter { it.isNotEmpty() }.joinToString(" · "))
        else -> CarLine(CarLineKind.QUIET, network)
    }
}

/** Rolls the content over to the next value; [key] tells a roll from an in-place change. */
@Composable
private fun <T> CarTurn(state: T, key: (T) -> Any?, modifier: Modifier = Modifier, content: @Composable (T) -> Unit) {
    AnimatedContent(
        state,
        modifier,
        transitionSpec = {
            val time = tween<IntOffset>(TURN_MS, easing = FastOutSlowInEasing)
            val fade = tween<Float>(TURN_MS)
            (slideInVertically(time) { it } + fadeIn(fade)) togetherWith (slideOutVertically(time) { -it } + fadeOut(fade))
        },
        contentAlignment = Alignment.CenterStart,
        label = "car-turn",
        contentKey = key,
    ) { content(it) }
}

@Composable
private fun CarTag(slot: Int, data: Boolean, small: Boolean, modifier: Modifier = Modifier) {
    val colors = appColors
    Row(
        modifier.height(if (small) 26.dp else 32.dp).background(colors.foreground.copy(alpha = if (colors.isDark) 0.06f else 0.08f), CircleShape).padding(horizontal = if (small) 9.dp else 11.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text("${slot + 1}", style = if (small) CarType.tagSmall else CarType.tag, color = colors.mutedForeground)
        if (data) AppIcon(R.drawable.ic_mobile_data, tint = colors.mutedForeground, size = if (small) 15.dp else 18.dp)
    }
}

/**
 * The SIM's two numbers, each over a thin legend-coloured bar: side by side, the second at the right edge so "−103"
 * and "9" never read as one; or [stacked].
 */
@Composable
private fun CarPair(sim: CarSim, stacked: Boolean, size: Int, bar: Dp, gap: Dp, split: Float, labels: Boolean) {
    val (power, quality) = carLevels(sim.sim) ?: (CarLevel("RSRP", "dBm", null, Level.RSRP, Rat.LTE) to CarLevel("SINR", "dB", null, Level.SINR, Rat.LTE))
    if (stacked) {
        Column(Modifier.fillMaxWidth()) {
            CarNumber(power, size, bar, labels, TextAlign.Start, Modifier.fillMaxWidth())
            Spacer(Modifier.height(30.dp))
            CarNumber(quality, size, bar, labels, TextAlign.Start, Modifier.fillMaxWidth())
        }
    } else {
        Row(Modifier.fillMaxWidth()) {
            CarNumber(power, size, bar, labels, TextAlign.Start, Modifier.weight(split))
            Spacer(Modifier.width(gap))
            CarNumber(quality, size, bar, labels, TextAlign.End, Modifier.weight(1f))
        }
    }
}

@Composable
private fun CarNumber(level: CarLevel, size: Int, bar: Dp, label: Boolean, align: TextAlign, modifier: Modifier) {
    val colors = appColors
    val legend = LocalLegends.current.of(LegendKey.of(level.level, level.rat))
    Column(modifier) {
        if (label) Text("${level.label} · ${level.unit}", style = CarType.label, color = colors.mutedForeground, maxLines = 1, textAlign = align, modifier = Modifier.fillMaxWidth())
        // The digits' round bottoms dip slightly below the line: drawn, not clipped.
        FitText(level.value?.let(::carNumber) ?: "–", CarType.number(size), colors.foreground, Modifier.fillMaxWidth(), align, overflow = TextOverflow.Visible)
        // The digits sit low in their line, so the bar keeps slightly more clearance from them than from the label.
        Spacer(Modifier.height(if (size >= 150) 22.dp else if (size >= 80) 14.dp else 10.dp))
        CarBar(level.value?.let { legend.color(it, level.level.betterUp) }, legend.ratio(level.value, rootShaped = false), bar)
    }
}

@Composable
private fun CarBar(color: Color?, ratio: Float, height: Dp) {
    val colors = appColors
    val dark = colors.isDark
    Box(
        Modifier.fillMaxWidth().height(height).clip(RoundedCornerShape(5.dp)).background(colors.foreground.copy(alpha = if (dark) 0.06f else 0.08f)).drawBehind {
            if (color == null) return@drawBehind
            val end = size.width * ratio
            val fill = if (dark) Brush.horizontalGradient(listOf(color.copy(alpha = 0.95f), color.copy(alpha = 0.7f)), endX = end) else SolidColor(color.copy(alpha = 0.9f))
            drawRect(fill, size = Size(end, size.height))
        },
    )
}

@Composable
private fun CarFoot(sim: CarSim, style: TextStyle, modifier: Modifier = Modifier) {
    val colors = appColors
    val nrInk = ModemInk.nr
    val lteInk = ModemInk.lte
    val (nr, rest) = carBands(sim.sim)
    val cell = shownCell(sim.sim)
    val pci = LocalPciFormat.current
    Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        Text(
            buildAnnotatedString {
                if (nr.isNotEmpty()) {
                    withStyle(SpanStyle(color = nrInk)) { append(nr.joinToString(" ")) }
                    if (rest.isNotEmpty()) withStyle(SpanStyle(color = lteInk, fontSize = 0.82.em)) { append(" " + rest.joinToString(" ")) }
                } else if (rest.isNotEmpty()) {
                    withStyle(SpanStyle(color = lteInk)) { append(rest.first()) }
                    if (rest.size > 1) withStyle(SpanStyle(color = lteInk, fontSize = 0.82.em)) { append(" " + rest.drop(1).joinToString(" ")) }
                }
            },
            style = style, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
        )
        cell?.pci?.let { Text(hideId(pci.id(cell.rat, it)), style = style, color = colors.foreground, maxLines = 1) }
    }
}

@Composable
private fun CarSiteRow(sim: CarSim, scene: CarScene, modifier: Modifier = Modifier) {
    val colors = appColors
    val site = sim.sim.primary?.let { carSite(it, scene.phone) } ?: return
    Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        site.file?.let { file ->
            com.efira.app.ui.files.FileMark(file.site, size = 20.dp)
        }
        Text(hideId(site.name), style = CarType.site, color = colors.foreground, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        // The bearing is relative to the phone's course, so there is none until the phone has moved.
        if (!sim.lost && site.bearing != null && scene.course != null) {
            AppIcon(R.drawable.ic_arrow_up, Modifier.rotate((site.bearing - scene.course).toFloat()), tint = colors.foreground, size = 26.dp)
        }
        site.distanceM?.let { Text((if (site.file?.site?.approximate == true) "~" else "") + distanceText(it), style = CarType.site, color = colors.foreground, maxLines = 1) }
    }
}

/** Over the map: the blocks as rows of one glass card; the bar ([CarMode]'s, at [bar]) sits beside it. */
@Composable
private fun CarOverMap(shown: List<CarSim>, scene: CarScene, land: Boolean, root: IntSize, glass: Boolean, bar: androidx.compose.ui.geometry.Rect, onRoom: (CarRoom) -> Unit) {
    val colors = appColors
    val density = LocalDensity.current
    val many = shown.size > 1
    var card by remember { mutableStateOf(androidx.compose.ui.geometry.Rect.Zero) }
    // The camera centres in the space the card and bar leave, below its middle: more road ahead than behind.
    LaunchedEffect(card, bar, root, land) {
        if (root == IntSize.Zero || bar == androidx.compose.ui.geometry.Rect.Zero) return@LaunchedEffect
        val gap = with(density) { 12.dp.toPx() }
        onRoom(
            if (land) {
                val top = (root.height * AHEAD).toInt()
                CarRoom((card.right + gap).toInt(), top, (root.width - bar.left + gap).toInt().coerceAtLeast(0), 0)
            } else {
                val free = (bar.top - card.bottom).coerceAtLeast(0f)
                CarRoom(0, (card.bottom + free * AHEAD).toInt(), 0, (root.height - bar.top + gap).toInt().coerceAtLeast(0))
            },
        )
    }
    Box(Modifier.fillMaxSize()) {
        val cardPlace = (if (land) Modifier.align(Alignment.TopStart).padding(start = 14.dp, top = 12.dp).width(352.dp) else Modifier.align(Alignment.TopCenter).fillMaxWidth().padding(horizontal = 12.dp).padding(top = 6.dp))
            .onGloballyPositioned { card = it.boundsInRoot() }
        val rows: @Composable () -> Unit = {
            Column(Modifier.fillMaxWidth().padding(start = 18.dp, end = 18.dp, top = 12.dp, bottom = 16.dp)) {
                shown.forEachIndexed { index, sim ->
                    if (index > 0) Box(Modifier.padding(top = 12.dp, bottom = 10.dp).fillMaxWidth().height(1.dp).background(colors.foreground.copy(alpha = if (colors.isDark) 0.10f else 0.12f)))
                    CarRow(sim, scene, many)
                }
            }
        }
        val shape = RoundedCornerShape(24.dp)
        if (glass) GlassBox(colors.glassPanel, shape, cardPlace, shadow = 8.dp) { rows() }
        else Box(cardPlace.clip(shape).background(colors.background.copy(alpha = 0.92f)).pointerInput(Unit) {}) { rows() }
    }
}

@Composable
private fun CarRow(sim: CarSim, scene: CarScene, many: Boolean) {
    val colors = appColors
    val legends = rememberLegends(scene.services, sim.slot)
    val pciFormat = scene.services.settings.pciFormat.collect(sim.slot)
    val staleness = animateFloatAsState(if (sim.lost) 1f else 0f, tween(STALE_MS), label = "car-stale")
    val nrInk = ModemInk.nr
    val lteInk = ModemInk.lte
    CompositionLocalProvider(LocalLegends provides legends, LocalPciFormat provides pciFormat) {
        Column(Modifier.fillMaxWidth()) {
            Row(Modifier.fillMaxWidth().height(30.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                val line = carLine(sim, scene, short = true)
                val mode = modeTitle(sim.sim, scene.source)?.mode ?: stringResource(R.string.modem_title)
                // Lost service empties the line (the title shows it in red) unless a mark is showing.
                val said = if (sim.lost && line.kind != CarLineKind.MARK) CarLine(CarLineKind.QUIET, "") else line
                CarTurn(said to sim.lost, { (shown, lost) -> shown.kind to lost }, Modifier.weight(1f)) { (shown, lost) ->
                    when {
                        shown.kind != CarLineKind.QUIET -> Text(shown.text, style = CarType.rowEvent, color = colors.foreground, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        lost -> Text(stringResource(R.string.modem_no_service_title), style = CarType.rowEvent, color = colors.destructive, maxLines = 1)
                        else -> Text(
                            buildAnnotatedString {
                                withStyle(CarType.rowMode.toSpanStyle().copy(color = colors.foreground)) { append(mode) }
                                append("  ${shown.text}")
                            },
                            style = CarType.rowNetwork, color = colors.mutedForeground, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                shownCell(sim.sim)?.let { cell ->
                    bandOf(cell)?.let { Text(it, style = CarType.rowBand, color = if (cell.rat == Rat.NR) nrInk else lteInk, maxLines = 1, modifier = Modifier.staleLook { staleness.value }) }
                }
                if (many) CarTag(sim.slot, data = sim.slot == scene.dataSlot, small = true)
            }
            Box(Modifier.fillMaxWidth().staleLook { staleness.value }) {
                CarPair(sim, stacked = false, size = 60, bar = 8.dp, gap = 20.dp, split = 1.6f, labels = false)
            }
        }
    }
}

/**
 * A larger floating bar: the levels and map stops under a lens (GlassLens), then voice and exit (tap only).
 * [glass]: how much of its background is the map's glass (1 over the map, 0 alone); null without glass.
 */
@Composable
private fun CarDock(
    map: Boolean, hasMap: Boolean, voice: Boolean, vertical: Boolean, glass: (() -> Float)?,
    onLevels: () -> Unit, onMap: () -> Unit, onVoice: () -> Unit, onClose: () -> Unit,
) {
    val colors = appColors
    val levelsIcon = iconPaths(R.drawable.ic_on_air)
    val mapIcon = iconPaths(R.drawable.ic_map)
    val lens = rememberGlassLens(vertical)
    SideEffect {
        lens.take(if (map) CarStop.MAP else CarStop.LEVELS)
        lens.stops = listOfNotNull(CarStop.LEVELS, CarStop.MAP.takeIf { hasMap })
    }
    val gap: @Composable () -> Unit = { Spacer(Modifier.size(2.dp)) }
    val inside: @Composable () -> Unit = {
        val buttons: @Composable () -> Unit = {
            // The two stops under the lens: taps and swipes go to lensDrag; a click here comes from a keyboard or a
            // screen reader.
            Box(
                Modifier.lensRow(lens).lensDrag(lens) { key, _ -> if (key == CarStop.MAP) onMap() else onLevels() },
            ) {
                val pages: @Composable () -> Unit = {
                    CarDockStop(lens, CarStop.LEVELS, levelsIcon, stringResource(R.string.car_levels), onLevels)
                    if (hasMap) {
                        gap()
                        CarDockStop(lens, CarStop.MAP, mapIcon, stringResource(R.string.car_map), onMap)
                    }
                }
                if (vertical) Column(horizontalAlignment = Alignment.CenterHorizontally) { pages() }
                else Row(verticalAlignment = Alignment.CenterVertically) { pages() }
                GlassLensLayer(lens, DOCK_BUTTON, DOCK_ICON / 2, Modifier.matchParentSize()) { key, at, zoom ->
                    val icon = if (key == CarStop.MAP) mapIcon else levelsIcon
                    icon.draw(this, at, Size(DOCK_ICON.toPx(), DOCK_ICON.toPx()), colors.lensInk, zoom)
                }
            }
            Box((if (vertical) Modifier.padding(vertical = 5.dp).size(36.dp, 1.dp) else Modifier.padding(horizontal = 5.dp).size(1.dp, 36.dp)).background(colors.foreground.copy(alpha = 0.10f)))
            CarDockButton(if (voice) R.drawable.ic_volume_high else R.drawable.ic_volume_off, stringResource(R.string.car_voice), if (voice) colors.foreground else colors.mutedForeground, onVoice)
            gap()
            CarDockButton(R.drawable.ic_close, stringResource(R.string.car_close), colors.mutedForeground, onClose)
        }
        Box(Modifier.padding(4.dp)) {
            if (vertical) Column(horizontalAlignment = Alignment.CenterHorizontally) { buttons() }
            else Row(verticalAlignment = Alignment.CenterVertically) { buttons() }
        }
    }
    // The two backgrounds crossfade as the levels give way to the map and back; each is drawn only while visible.
    val glassy = glass?.let { share -> remember(share) { derivedStateOf { share() > 0f } } }
    val own = glass?.let { share -> remember(share) { derivedStateOf { share() < 1f } } }
    Box(Modifier.lensBar(lens)) {
        if (glass != null && glassy?.value == true) {
            GlassBox(colors.glassPanel, CircleShape, Modifier.matchParentSize().graphicsLayer { alpha = glass() }, shadow = 12.dp) {}
        }
        if (glass == null || own?.value == true) {
            Box(
                Modifier.matchParentSize().graphicsLayer { alpha = if (glass == null) 1f else 1f - glass() }
                    .clip(CircleShape).background(colors.muted.copy(alpha = if (colors.isDark) 0.42f else 0.6f))
                    .border(1.dp, colors.border.copy(alpha = colors.border.alpha * (if (colors.isDark) 0.6f else 0.5f)), CircleShape),
            )
        }
        inside()
    }
}

/** The bar's two stops under the lens. */
private enum class CarStop { LEVELS, MAP }

@Composable
private fun CarDockStop(lens: GlassLens, key: CarStop, icon: IconPaths, description: String, onClick: () -> Unit) {
    val colors = appColors
    Box(
        Modifier
            .lensStop(lens, key)
            .size(DOCK_BUTTON)
            .clip(CircleShape)
            .clickable(remember { MutableInteractionSource() }, pressTint(), role = Role.Button, onClick = onClick)
            .semantics { contentDescription = description }
            .drawBehind { icon.draw(this, center, Size(DOCK_ICON.toPx(), DOCK_ICON.toPx()), colors.mutedForeground) },
    )
}

@Composable
private fun CarDockButton(icon: Int, description: String, tint: Color, onClick: () -> Unit) {
    Box(
        Modifier.size(DOCK_BUTTON).pressable(onClick, shape = CircleShape, role = Role.Button, pressedScale = 0.94f).semantics { contentDescription = description },
        contentAlignment = Alignment.Center,
    ) { AppIcon(icon, tint = tint, size = DOCK_ICON) }
}

/** The drive summary on exit: duration, distance, and per SIM the time at each level, the means and the handovers. */
@Composable
private fun CarSummary(services: EfiraApp.Services, car: CarState, session: ModemSession?, shown: List<CarSim>, land: Boolean, onDone: () -> Unit, onLogs: () -> Unit) {
    val colors = appColors
    val slots = shown.map { it.slot }
    var trip by remember { mutableStateOf<CarTrip?>(null) }
    LaunchedEffect(session, car.startedAt, slots) {
        val from = session ?: return@LaunchedEffect
        val until = System.currentTimeMillis()
        trip = withContext(Dispatchers.Default) { CarTrip.of(from.placesUpTo(), slots.associateWith { from.samplesUpTo(it) }, car.startedAt, until) }
    }
    val drive = trip
    Column(Modifier.fillMaxSize().padding(start = 20.dp, end = 20.dp, top = if (land) 10.dp else 6.dp, bottom = if (land) 12.dp else 16.dp), verticalArrangement = Arrangement.spacedBy(if (land) 8.dp else 14.dp)) {
        Column(Modifier.padding(horizontal = 4.dp)) {
            Text(stringResource(R.string.car_trip), style = CarType.title, color = colors.foreground, maxLines = 1)
            val minutes = (((drive?.toAt ?: System.currentTimeMillis()) - car.startedAt) / 60_000.0).roundToInt()
            Text(
                listOfNotNull(stringResource(R.string.car_trip_minutes, minutes), drive?.metres?.let { distanceText(it) }).joinToString(" · "),
                style = CarType.sub, color = colors.mutedForeground, maxLines = 1,
            )
        }
        val cards: @Composable (Modifier) -> Unit = { each ->
            for (sim in shown) CarTripCard(services, sim, drive?.sims?.get(sim.slot), shown.size > 1, columns = if (land) 3 else 2, each)
        }
        if (land) Row(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(12.dp)) { cards(Modifier.weight(1f)) }
        else Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) { cards(Modifier.fillMaxWidth()) }
        Row((if (land) Modifier.align(Alignment.End).width(430.dp) else Modifier.fillMaxWidth()), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            CarButton(stringResource(R.string.car_done), primary = true, Modifier.weight(1f).height(if (land) 56.dp else 64.dp), onDone)
            CarButton(stringResource(R.string.car_save_log), primary = false, Modifier.weight(1f).height(if (land) 56.dp else 64.dp), onLogs)
        }
    }
}

@Composable
private fun CarTripCard(services: EfiraApp.Services, sim: CarSim, part: CarTrip.Sim?, tagged: Boolean, columns: Int, modifier: Modifier) {
    val colors = appColors
    val legends = rememberLegends(services, sim.slot)
    val shape = RoundedCornerShape(24.dp)
    Column(
        modifier.clip(shape).background(colors.muted.copy(alpha = if (colors.isDark) 0.42f else 0.6f), shape)
            .border(1.dp, colors.border.copy(alpha = colors.border.alpha * (if (colors.isDark) 0.6f else 0.5f)), shape)
            .padding(start = 18.dp, end = 18.dp, top = 14.dp, bottom = 16.dp),
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(networkName(sim.sim) ?: stringResource(R.string.car_sim, sim.slot + 1), style = CarType.tripName, color = colors.foreground, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            if (tagged) Text(stringResource(R.string.car_sim, sim.slot + 1), style = CarType.tripSide, color = colors.mutedForeground, maxLines = 1)
        }
        // Time at each level, best first, in the legend colours of the RAT it was measured on.
        val shares = remember(part, legends) {
            val time = LinkedHashMap<Color, Long>()
            if (part != null) for (dbm in CarTrip.LEVEL_HIGH downTo CarTrip.LEVEL_LOW) for (rat in Rat.entries) {
                val ms = part.levelMs[rat.ordinal][dbm - CarTrip.LEVEL_LOW]
                if (ms <= 0) continue
                val color = legends.of(LegendKey.of(Level.RSRP, rat)).color(dbm.toDouble(), betterUp = true)
                time[color] = (time[color] ?: 0L) + ms
            }
            time
        }
        val lost = part?.lostMs ?: 0L
        val track = colors.foreground.copy(alpha = if (colors.isDark) 0.06f else 0.08f)
        val gone = colors.foreground.copy(alpha = if (colors.isDark) 0.16f else 0.2f)
        Row(Modifier.padding(top = 12.dp, bottom = 14.dp).fillMaxWidth().height(14.dp).clip(RoundedCornerShape(5.dp)).background(track), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
            val all = (shares.values.sum() + lost).coerceAtLeast(1L).toFloat()
            for ((color, ms) in shares) if (ms / all > 0.004f) Box(Modifier.weight(ms / all).fillMaxHeight().background(color))
            // The second or so before the first reading, when the drive starts without one, isn't lost service.
            if (lost >= LOST_DRAWN_MS && lost / all > 0.004f) Box(Modifier.weight(lost / all).fillMaxHeight().background(gone))
        }
        val whole = ((part?.servedMs ?: 0L) + lost).coerceAtLeast(1L)
        val cells = listOf(
            Triple(stringResource(R.string.car_avg_rsrp), part?.level?.let(::carNumber), "dBm"),
            Triple(stringResource(R.string.car_avg_sinr), part?.quality?.let(::carNumber), "dB"),
            Triple(stringResource(R.string.car_worst_rsrp), part?.worst?.let(::carNumber), "dBm"),
            Triple(stringResource(R.string.car_handovers), part?.handovers?.toString(), null),
            Triple(stringResource(R.string.car_on_nr), part?.let { (it.nrMs * 100.0 / whole).roundToInt().toString() }, "%"),
            Triple(stringResource(R.string.car_no_service), part?.let { elapsedText(it.lostMs) }, null),
        )
        // Two per line in portrait, where "−103 dBm" needs the room; three in landscape.
        val lines = cells.chunked(columns)
        for ((row, line) in lines.withIndex()) Row(Modifier.fillMaxWidth().padding(bottom = if (row == lines.lastIndex) 0.dp else 12.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            for (cell in line) Column(Modifier.weight(1f)) {
                Text(cell.first, style = CarType.tripLabel, color = colors.mutedForeground, maxLines = 1)
                Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    Text(cell.second ?: "–", style = CarType.tripValue, color = colors.foreground, maxLines = 1)
                    if (cell.second != null && cell.third != null) Text(cell.third!!, style = CarType.tripLabel, color = colors.mutedForeground, maxLines = 1, modifier = Modifier.padding(bottom = 5.dp))
                }
            }
        }
    }
}

@Composable
private fun CarButton(text: String, primary: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val colors = appColors
    Box(
        modifier.pressable(onClick, shape = CircleShape).background(if (primary) colors.primary else colors.foreground.copy(alpha = if (colors.isDark) 0.06f else 0.08f), CircleShape),
        contentAlignment = Alignment.Center,
    ) { Text(text, style = CarType.button, color = if (primary) colors.onPrimary else colors.foreground, maxLines = 1) }
}

/** A level as Car mode writes it: rounded, with a true minus sign. */
private fun carNumber(value: Double): String = value.roundToInt().toString().replace('-', '−')

/** Car mode type: the app's typeface at sizes readable in a holder (in the canvas's dp: no font scaling). */
private object CarType {
    private fun style(size: Int, line: Int, weight: Int, spacing: Float = 0f) =
        TextStyle(fontFamily = NunitoSans, fontWeight = FontWeight(weight), fontSize = size.sp, lineHeight = line.sp, letterSpacing = spacing.sp)

    val title = style(34, 40, 700, -0.6f)
    val sub = style(22, 28, 400)
    val subStrong = style(22, 28, 600)
    val label = style(22, 27, 400)
    val foot = style(32, 40, 600, -0.6f)
    val footLarge = style(36, 44, 600, -0.7f)
    val site = style(26, 34, 600, -0.4f).copy(fontFeatureSettings = "tnum")
    val tag = style(19, 24, 700)
    val tagSmall = style(16, 20, 700)
    val rowMode = style(26, 30, 700, -0.4f)
    val rowNetwork = style(20, 30, 400)
    val rowEvent = style(22, 30, 600)
    val rowBand = style(26, 30, 600)
    val tripName = style(26, 32, 700, -0.4f)
    val tripSide = style(20, 32, 400)
    val tripLabel = style(17, 22, 400)
    val tripValue = style(30, 36, 600, -0.6f).copy(fontFeatureSettings = "tnum")
    val button = style(22, 28, 700)

    /** A number at [size]: tabular digits, tight tracking, line height equal to the digits. */
    fun number(size: Int) = TextStyle(
        fontFamily = NunitoSans, fontWeight = FontWeight(600), fontSize = size.sp, lineHeight = size.sp, letterSpacing = (-0.045f * size).sp, fontFeatureSettings = "tnum",
    )
}

/** The screen Car mode is laid out for, and the minimum other side on which it still fits whole. */
private val PORT_WIDTH = 412.dp
private val PORT_LEAST_HEIGHT = 780.dp
private val LAND_HEIGHT = 412.dp
private val LAND_LEAST_WIDTH = 800.dp
private val DOCK_BUTTON = 64.dp
private val DOCK_ICON = 30.dp

/** The bar's thickness: a button plus margin. */
private val DOCK_THICK = DOCK_BUTTON + 8.dp

/** How long the line shows a handover, and a mark. */
private const val EVENT_SHOWN_MS = 5_000L
private const val MARK_SHOWN_MS = 2_500L
private const val TURN_MS = 280

/** Minimum no-service time drawn in the summary bar. */
private const val LOST_DRAWN_MS = 3_000L
private const val STALE_MS = 600

/** Distance the phone must move before its course updates. */
private const val COURSE_STEP_M = 8.0

/** Camera offset as a share of the free map area: the phone sits about two thirds down, the road ahead above. */
private const val AHEAD = 0.32f
