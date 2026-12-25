package com.efira.app.ui.modem

import com.efira.app.core.Highlight
import com.efira.app.core.HighlightPlace

import androidx.compose.ui.semantics.contentDescription
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import com.efira.app.modem.log.Cursor
import com.efira.app.modem.log.ModemPlayer
import androidx.compose.animation.core.spring
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.Velocity
import androidx.compose.runtime.derivedStateOf
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.MeasureResult
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.node.LayoutModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.invalidateMeasurement
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.unit.Constraints
import com.efira.app.ui.glass.GlassStyle
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import com.efira.app.modem.ForcingCommand
import com.efira.app.modem.taStepM
import com.efira.app.modem.withAccessTa
import com.efira.app.modem.withHeld
import com.efira.app.modem.withLteBands
import com.efira.app.modem.withNrUplinks
import com.efira.app.modem.withNrWidths
import com.efira.app.modem.withNrBands
import com.efira.app.modem.withNrMaxPower
import com.efira.app.modem.withNrPowerLimit
import com.efira.app.modem.withPorts
import com.efira.app.modem.withPscell
import com.efira.app.modem.CellLock
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.foundation.ExperimentalFoundationApi
import android.widget.Toast
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.animation.togetherWith
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.runtime.produceState
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.clickable
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.offset
import androidx.compose.ui.unit.constrainHeight
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.pager.PageSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Size
import kotlinx.coroutines.flow.collectLatest
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import com.efira.app.ui.settings.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.FloatState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.efira.app.R
import com.efira.app.EfiraApp
import com.efira.app.core.Bands
import com.efira.app.core.CellsHead
import com.efira.app.core.ListOrder
import com.efira.app.modem.AndroidSource
import com.efira.app.modem.BandNames
import com.efira.app.modem.Blocked
import com.efira.app.modem.BroadcastTracker
import com.efira.app.modem.CellRole
import com.efira.app.modem.ModemService
import com.efira.app.modem.ModemState
import com.efira.app.modem.GsmCellInfo
import com.efira.app.modem.NetworkMode
import com.efira.app.modem.RadioCell
import com.efira.app.modem.Rat
import com.efira.app.modem.Azimuth
import com.efira.app.modem.ResolvedCell
import com.efira.app.modem.ResolvedSim
import com.efira.app.modem.Sample
import com.efira.app.modem.SourceKind
import com.efira.app.modem.nrArfcnMhz
import com.efira.app.modem.nrGscn
import com.efira.app.modem.qc.lteDownlinkMhz
import com.efira.app.ui.components.ButtonKind
import com.efira.app.ui.components.FingerOn
import com.efira.app.ui.components.GlassModalSheet
import com.efira.app.ui.components.AppButton
import com.efira.app.ui.components.AppIcon
import com.efira.app.ui.components.acrossSides
import com.efira.app.ui.components.clearOfSides
import com.efira.app.ui.components.pressable
import com.efira.app.ui.components.sideInsets
import com.efira.app.ui.components.watchFinger
import com.efira.app.ui.glass.GlassState
import com.efira.app.ui.glass.LocalGlass
import com.efira.app.ui.glass.glass
import com.efira.app.ui.glass.glassSource
import com.efira.app.ui.settings.Card
import com.efira.app.ui.settings.CardMessage
import com.efira.app.ui.settings.CardNote
import com.efira.app.ui.settings.SettingsRow
import com.efira.app.ui.settings.SliderField
import com.efira.app.ui.settings.Spinner
import com.efira.app.ui.settings.StackedRow
import com.efira.app.ui.settings.AppSwitch
import com.efira.app.ui.settings.coversFade
import com.efira.app.ui.settings.coversWhole
import com.efira.app.ui.settings.hideId
import com.efira.app.ui.settings.hideCaption
import com.efira.app.ui.settings.togglesHiddenIds // Efira
import com.efira.app.ui.settings.plain
import com.efira.app.ui.statistics.Hairline
import com.efira.app.ui.theme.LocalAppColors
import com.efira.app.ui.theme.AppType
import com.efira.app.ui.theme.forModem
import com.efira.app.ui.theme.appColors
import java.text.NumberFormat
import kotlin.math.roundToInt

@Composable
fun ModemScreen(
    services: EfiraApp.Services,
    /** The page's glass. The opaque page is itself what this glass blurs, including the caller's floating bar. */
    pageGlass: GlassState,
    nav: ModemNav = rememberModemNav(),
    /** Called with true while a full-screen view covers the page, so the caller can hide its floating bar. */
    onFullScreen: (Boolean) -> Unit = {},
    backLeavesApp: Boolean = false,
    /** The modem map; null until the caller creates it. */
    mapHost: ModemMapHost? = null,
    /** Opens a file-named cell's site on the map; null where there is no map. */
    onOpenFileSite: ((com.efira.app.modem.FileMatch) -> Unit)? = null,
    /**
     * The caller draws [mapHost]'s map under the page wherever it leaves room ([ModemNav.mapBeside]): a wide window
     * then keeps the map in a column at the right (WideColumns).
     */
    mapBeside: Boolean = false,
) {
    val site = appColors
    CompositionLocalProvider(
        LocalAppColors provides remember(site) { site.forModem() },
        LocalOpenFileSite provides onOpenFileSite,
        com.efira.app.ui.settings.LocalCardOutline provides true,
    ) {
        ModemPage(services, pageGlass, nav, onFullScreen, backLeavesApp, mapHost, mapBeside)
    }
}

@Composable
private fun ModemPage(
    services: EfiraApp.Services,
    pageGlass: GlassState,
    nav: ModemNav,
    onFullScreen: (Boolean) -> Unit,
    backLeavesApp: Boolean,
    mapHost: ModemMapHost?,
    mapOffered: Boolean,
) {
    val colors = appColors
    val context = LocalContext.current
    // Always collected, even while held (it feeds the log); deferred during a bar swipe so redraws don't stall it.
    val speedStash = rememberSaveable(saver = PopupStash.Saver) { PopupStash() }
    val scriptStash = rememberSaveable(saver = PopupStash.Saver) { PopupStash() }
    val replayStash = rememberSaveable(saver = PopupStash.Saver) { PopupStash() }
    val updateStash = rememberSaveable(saver = PopupStash.Saver) { PopupStash() }
    val stashes = remember(speedStash, scriptStash, replayStash, updateStash) { listOf(speedStash, scriptStash, replayStash, updateStash) }
    val replayOnly = remember(replayStash) { listOf(replayStash) }
    val liveState by remember(services, stashes) { services.modem.state.between(stashes) }.collectAsStateWithLifecycle(services.modem.state.value)
    val player = services.modemPlayer
    val cursor by player.cursor.collectAsStateWithLifecycle()
    val heldFrame by remember(player, stashes) { player.frame.between(stashes) }.collectAsStateWithLifecycle(player.frame.value)
    val loading by player.loading.collectAsStateWithLifecycle()
    val liveSession by services.modem.session.collectAsStateWithLifecycle()
    val revisions = remember(services, stashes) { services.modem.revision.between(stashes) }.collectAsStateWithLifecycle(services.modem.revision.value)
    // Held: the old frame stays until the next is ready, and a pause starts on the live reading, so nothing blinks.
    val holding = cursor != null
    // The session changes several times per reading (2–3 with root). Each change is followed only where it shows
    // (Signaling, Events, the replay bar while held); elsewhere the per-reading recomposition is enough.
    var listsNear by remember { mutableStateOf(false) }
    val revision = if (holding || listsNear) revisions.value else 0L
    val frame = heldFrame?.takeIf { holding }
    val state = if (holding) frame?.state ?: (if (cursor?.log == null) liveState else ModemState()) else liveState
    val view = when {
        !holding -> remember(listsNear, if (listsNear) revision else liveState.takenAt, liveSession) { liveSession?.latest() }
        frame != null -> frame.view
        // Until the first held frame is built (off the main thread), the live lists stand in so nothing blinks empty.
        cursor?.log == null -> remember(liveSession) { liveSession?.latest() }
        else -> null
    }
    val scaleSet = services.settings.modemScale.state.collectAsStateWithLifecycle()
    val scale by scaleSet
    // The scale as drawn: follows the option frame by frame (a slider drag moves it a step at a time). Read only by
    // the serving panel and the page in view, so its frames don't recompose this screen. In percent for follow's
    // thresholds.
    val shownScale = remember { mutableFloatStateOf(scaleSet.value) }
    LaunchedEffect(Unit) {
        val spring = FrameSpring(SCALE_STIFFNESS, 1f).apply { value = shownScale.floatValue * 100 }
        follow(spring, { scaleSet.value * 100 }) { shownScale.floatValue = it / 100 }
    }
    // A wide window (a tablet, an unfolded foldable, a phone on its side) puts the pages in columns (WideColumns).
    val window = androidx.compose.ui.platform.LocalConfiguration.current
    val sides = sideInsets
    val covered = with(LocalDensity.current) {
        val direction = androidx.compose.ui.platform.LocalLayoutDirection.current
        (sides.getLeft(this, direction) + sides.getRight(this, direction)).toDp().value
    }
    val wanted = arrangement(window.screenWidthDp.toFloat(), scale, mapOffered, covered)
    val columns = remember { WideColumns(wanted) { shownScale.floatValue } }
    columns.leap(window.screenWidthDp, window.screenHeightDp, covered, wanted)
    // A new column count with the same arrangement only moves the columns' widths.
    SideEffect { if (columns.shown.form == wanted.form) columns.columns = wanted.columns }
    LaunchedEffect(wanted.form) {
        if (columns.shown.form != wanted.form) {
            columns.fade.animateTo(0f, tween(COLUMNS_SWITCH_MS / 2))
            // Out of sight, so the columns take their number at once.
            columns.take(wanted)
        }
        // Also when a fade was cut short by the window leaping or coming back.
        if (columns.fade.value < 1f) columns.fade.animateTo(1f, tween(COLUMNS_SWITCH_MS / 2))
    }
    SideEffect { nav.mapBeside = columns.map }
    LaunchedEffect(columns) {
        snapshotFlow { columns.columns }.collectLatest { count ->
            if (columns.columnsShown.floatValue == count.toFloat()) return@collectLatest
            animate(columns.columnsShown.floatValue, count.toFloat(), animationSpec = tween(COLUMNS_SWITCH_MS, easing = HEAD_EASE)) { value, _ -> columns.columnsShown.floatValue = value }
        }
    }
    val rate by services.settings.modemRate.state.collectAsStateWithLifecycle()
    val taStep by services.settings.modemTaStep.state.collectAsStateWithLifecycle()
    val taStepM = state.source.taStepM(taStep)
    val chartSpan = remember { ChartSpan(services.settings.modemChartSpan) }
    val pageOrderText by services.settings.modemPageOrder.state.collectAsStateWithLifecycle()
    val pageOrders = remember(pageOrderText) { PageOrders.parse(pageOrderText) }
    // By slot, not list position, so a SIM dropping out of the reading doesn't pass its place (and its Forcing state)
    // to the other SIM. The page follows the pick after SimFade and starts on the data SIM.
    var simSlot by rememberSaveable { mutableIntStateOf(com.efira.app.modem.SimControl.dataSlot(context) ?: 0) }
    var simPicked by rememberSaveable { mutableIntStateOf(simSlot) }
    LaunchedEffect(Unit) { if (simSlot != simPicked) simSlot = simPicked }
    // Kept here so the page survives holding, opening or closing a log, and mode changes; as what it shows (contentOf),
    // which another mode may have on another page.
    var onScreen by rememberSaveable { mutableStateOf(ModemPage.CELLS) }
    // In columns (WideColumns) the column at the left has a page of its own; onScreen is the pager's beside it.
    var leftOnScreen by rememberSaveable { mutableStateOf(ModemPage.CELLS) }
    // Once the pages have been shown, adjacent pages compose later on return (sidePages).
    val pagesShown = remember { booleanArrayOf(false) }
    var options by remember { mutableStateOf(false) }
    var engineering by remember { mutableStateOf(false) }
    var more by remember { mutableStateOf(false) }
    // Registered first, so later back handlers (speed test, sheets) take precedence.
    val recording by services.modem.recording.collectAsStateWithLifecycle()
    var leaving by remember { mutableStateOf(false) }
    androidx.activity.compose.BackHandler(backLeavesApp && recording && !leaving) { leaving = true }
    var logs by remember { mutableStateOf(false) }
    var customize by remember { mutableStateOf(false) }
    val car = remember { CarState() }
    // Hoisted here so the floor plan survives leaving the map.
    val indoor = remember { IndoorState() }
    var pageOrder by remember { mutableStateOf(false) }
    var speedBar by rememberSaveable { mutableStateOf(false) }
    var speedFull by rememberSaveable { mutableStateOf(false) }
    val speedRunning by remember(services) {
        services.speedTests.state.map { it.running }.distinctUntilChanged()
    }.collectAsStateWithLifecycle(false)
    val speedShown = speedBar || speedRunning
    val scriptPopup = rememberSaveable(saver = PopupFold.Saver) { PopupFold() }
    val scriptRunning by remember(services) {
        services.scripts.state.map { it.running }.distinctUntilChanged()
    }.collectAsStateWithLifecycle(false)
    val scriptShown = scriptPopup.bar || scriptRunning
    val updateShown = com.efira.app.ui.settings.updateBarShown(services)
    fun closeScripts() {
        scriptPopup.close()
        services.scripts.dismiss()
    }
    // Back doesn't close a bar stashed to the side (PopupStash).
    BackWhile({ !scriptPopup.full && scriptPopup.bar && !scriptRunning && scriptStash.side == 0 }) { closeScripts() }
    // 0 = speed test page fully open, 1 = folded into its bar.
    var speedFold by remember { mutableFloatStateOf(if (speedFull) 0f else 1f) }
    var speedFolding by remember { mutableStateOf<Job?>(null) }
    fun closeSpeed() {
        speedFolding?.cancel()
        speedFold = 1f
        speedBar = false
        speedFull = false
        services.speedTests.reset()
    }
    BackWhile({ !speedFull && speedBar && !speedRunning && speedStash.side == 0 }) { closeSpeed() }
    // The service starts after the one-time access page so it can include location. That page also asks to skip battery
    // optimisation; without it, battery savers stop reading with the screen off.
    var accessPage by rememberSaveable {
        mutableStateOf(!services.settings.modemAccessShown.value && ModemAccess.missing(context, services.settings.modemBatteryAsked.value))
    }
    LaunchedEffect(Unit) { if (!accessPage) com.efira.app.modem.ModemService.start(context) }
    val fullScreen by rememberUpdatedState(onFullScreen)
    val speedCovering by remember { derivedStateOf { speedFull || speedFold < 0.9f || scriptPopup.covering || accessPage || car.on } }
    LaunchedEffect(speedCovering) { fullScreen(speedCovering) }
    DisposableEffect(Unit) { onDispose { fullScreen(false) } }
    val held by services.modem.forcing.collectAsStateWithLifecycle()

    // The monitor picks up the grant on its next reading; the service takes location in for the background.
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (!accessPage) com.efira.app.modem.ModemService.start(context)
    }

    // The decoded session fills what the modem doesn't report: CSI-RS ports from RRC (Shannon),
    val configured = view?.csiPorts
    // LTE timing advance from the last random access,
    val accessed = view?.rach
    // bands for channels two bands share, LTE carrier widths (from RRC, a serving cell or the country), SCell uplinks and
    // the network's power limits from RRC,
    val framed = view?.frames
    // the phone's maximum power by NR band from its UE Capability, for the power headroom,
    val capable = view?.bands
    // and, in windows without a grant, zero amounts with the link state held as last seen.
    val linkHeld = view?.linkHeld
    val sims = remember(state.sims, configured, accessed, framed, linkHeld, capable) {
        state.sims.map { sim ->
            val frame = framed?.get(sim.sim.slot)
            sim.withHeld(linkHeld).withPorts(configured).withAccessTa(accessed).withNrBands(frame).withPscell(frame).withLteBands(frame).withNrWidths(frame)
                .withNrUplinks(frame).withNrMaxPower(capable?.get(sim.sim.slot)).withNrPowerLimit(frame)
        }
    }
    val lastFigures = remember { LastFigures() }
    // The picked SIM, or the other while it's missing from the reading (the pick is kept for its return).
    val sim = (sims.firstOrNull { it.sim.slot == simSlot } ?: sims.firstOrNull())?.let { if (state.source == SourceKind.SHIZUKU) lastFigures.fill(it, state.takenAt) else it }
    // Samsung's service mode reads one SIM: the one shown here, unless the user chose.
    val serviceMode by services.modem.samsungWindow.state.collectAsStateWithLifecycle()
    val serviceModeHere = remember { services.modem.samsungWindow.available() }
    LaunchedEffect(sim?.sim?.slot, holding) { if (!holding) sim?.sim?.slot?.let(services.modem.samsungWindow::follow) }
    // Another log has another source: rows seen in the one before would stay in it as dashes. By the frame on screen,
    // since the old log's stays until the new one's is ready.
    val shownRows = remember(if (holding) frame?.cursor?.log else null) { ShownRows() }
    // Per-SIM customization overrides the all-SIM choices.
    val custom = rememberModemCustom(services, sim?.sim?.slot)
    val newestLast = custom.listOrder == ListOrder.NEWEST_AT_BOTTOM
    // Last reading with a serving cell per SIM, kept for when service is lost (held or in a log, the player has it).
    val served = remember { HashMap<Int, Pair<ResolvedSim, Long>>() }
    if (!holding && sim?.primary != null) served[sim.sim.slot] = sim to System.currentTimeMillis()
    val stale = sim?.takeIf { it.primary == null && !state.waiting && state.blocked == null }?.let {
        if (holding) frame?.served?.get(it.sim.slot) else served[it.sim.slot]
    }
    // No serving cell and none kept (no service since the app started or the log began): the pages that need no cell
    // still show, for signalling over Wi-Fi in flight mode.
    val unserved = sim != null && sim.primary == null && stale == null && !state.waiting && state.blocked == null
    // 0 = live, 1 = the kept reading.
    val dimStale by services.settings.modemDimStale.state.collectAsStateWithLifecycle()
    val staleness = androidx.compose.animation.core.animateFloatAsState(
        if (dimStale && stale != null) 1f else 0f, androidx.compose.animation.core.tween(STALE_FADE_MS), label = "stale",
    )

    val history = sim?.sim?.slot?.let { view?.history?.get(it) }.orEmpty()
    // In a log, the samples after the moment, drawn right of the chart cursor.
    val ahead = sim?.sim?.slot?.let { view?.ahead?.get(it) }.orEmpty()
    // Whose samples the pages show. Both lists are views into its tracks, so what a page keeps holds them.
    val pagesFrom = if (holding) cursor?.session else liveSession
    val shizuku by services.modem.shizuku.status.collectAsStateWithLifecycle()
    val viaShizuku = liveState.source != null && !services.modem.forcibleWithRoot(liveState.source)
    val shizukuReady = viaShizuku && shizuku.phase == com.efira.app.modem.shizuku.ShizukuForcing.Phase.READY
    // Connects at once if Shizuku already allowed this app, since no prompt is needed.
    LaunchedEffect(viaShizuku, shizuku.phase) {
        if (viaShizuku && shizuku.phase == com.efira.app.modem.shizuku.ShizukuForcing.Phase.IDLE) services.modem.shizuku.connect()
    }
    // force(slot) without a command reads the SIM's current locks; possible once root or Shizuku is available.
    LaunchedEffect(liveState.source, sim?.sim?.slot, shizukuReady) {
        val slot = sim?.sim?.slot ?: return@LaunchedEffect
        if ((services.modem.forcibleWithRoot(liveState.source) || shizukuReady) && slot >= 0 && slot !in held) services.modem.force(slot)
    }
    // With root the app locks the modem itself (Qualcomm, Shannon, MediaTek); without root, through Shizuku.
    val rooted = services.modem.forcibleWithRoot(liveState.source)
    val canForce = rooted || shizukuReady
    // Recomputed only when the locks are re-read, not per reading: it compares each band list with the modem's.
    val heldAny = remember(held) { held.values.any { it.any } }
    val anyForced = canForce && heldAny
    LaunchedEffect(rooted, viaShizuku, anyForced) {
        nav.forcing = rooted || viaShizuku
        nav.forced = anyForced
    }
    // Includes locked SIMs missing from the reading, so a band lock that took one off the air can still be cleared.
    val forcingSims = remember(sims, held, canForce) {
        val lost = if (canForce) held.filter { (slot, state) -> sims.none { it.sim.slot == slot } && state.any }.keys else emptySet()
        if (lost.isEmpty()) sims else (sims + lost.map(::unreadSim)).sortedBy { it.sim.slot }
    }
    val forcingSim = forcingSims.firstOrNull { it.sim.slot == simSlot } ?: forcingSims.firstOrNull()
    androidx.activity.compose.BackHandler(nav.section != ModemSection.MODEM) { nav.section = ModemSection.MODEM }
    val barAway = nav.barAway(services.settings)
    androidx.activity.compose.BackHandler(barAway) { services.settings.modemBarHidden.set(false) }
    LaunchedEffect(nav.section) { if (nav.section != ModemSection.MODEM) services.settings.modemBarHidden.set(false) }
    androidx.activity.compose.BackHandler(nav.section == ModemSection.MAP && nav.mapBare) { nav.mapBare = false }
    LaunchedEffect(nav.section) { if (nav.section != ModemSection.MAP) nav.mapBare = false }
    val barHint = remember(services) { BarHint(services.settings) }
    val pageTap: () -> Unit = remember(nav, services) {
        {
            if (nav.section == ModemSection.MODEM) {
                val hide = !services.settings.modemBarHidden.value
                services.settings.modemBarHidden.set(hide)
                if (hide) barHint.barHidden()
            }
        }
    }
    val moment: (Long) -> Unit = { at -> if (holding) player.seek(at) else player.hold(at) }
    val density = LocalDensity.current
    var barHeight by remember { mutableStateOf(0.dp) }
    // The bars' room (with their 8 dp gaps), animated; read only at layout, as it changes every frame.
    val barsShown by rememberUpdatedState(holding || loading != null || speedShown || scriptShown || updateShown)
    val barRoom = remember { mutableStateOf(0.dp) }
    // Own screenshots (ui/shot), where bars may be left out; barNow: the bars' height there too, px.
    val inShot = com.efira.app.ui.shot.inShotFrame()
    var barNow by remember { mutableIntStateOf(0) }
    // Where the widest bar ends, px from the window's left; kept while they leave.
    var barsEnd by remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit) {
        follow(FrameSpring(stiffness = 1200f, damping = 1f), { if (barsShown) barHeight.value else 0f }) { barRoom.value = it.dp }
    }
    val scope = rememberCoroutineScope()
    val haptics = LocalHapticFeedback.current
    // Over the map, car mode switches the section at once under its background, which then thins out (CarMode).
    // Switching back keeps the map underneath, so nothing changes while the levels fade in.
    fun carFace(map: Boolean) {
        val over = map && nav.map
        car.map = over
        services.settings.carMap.set(over)
        if (over) nav.section = ModemSection.MAP
    }
    fun startCar() {
        car.start(nav.section, System.currentTimeMillis())
        carFace(services.settings.carMap.value)
    }
    fun closeCar() {
        // Leave the map bare so its panels don't flash on the way out.
        if (nav.section == ModemSection.MAP && car.from != ModemSection.MAP) nav.mapBare = true
        car.on = false
        car.summary = false
        nav.section = car.from
    }
    fun carMark() {
        if (!services.settings.carMark.value) return
        car.mark(liveState.location, System.currentTimeMillis())
        com.efira.app.modem.ModemJournal.event(com.efira.app.modem.ModemJournal.MARK, car.marks.size.toString())
        haptics.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.LongPress)
    }
    val simFade = remember(density) { SimFade(with(density) { SIM_SHIFT.toPx() }) }
    var simSwitch by remember { mutableStateOf<Job?>(null) }
    fun pickSim(slot: Int) {
        if (slot == simPicked) return
        simPicked = slot
        simSwitch?.cancel()
        simSwitch = scope.launch { simFade.swap { simSlot = slot } }
    }
    var lockMenu by remember { mutableStateOf<LockMenu?>(null) }
    var origin by remember { mutableStateOf(Offset.Zero) }
    // SIMs are re-read when Android reports a change and after each menu action.
    val phoneSims = remember { PhoneSims(com.efira.app.modem.SimControl(context.applicationContext)) }
    var simMenu by remember { mutableStateOf<SimMenu?>(null) }
    // The open menu, or the closed one while it fades out.
    var simMenuShown by remember { mutableStateOf<SimMenu?>(null) }
    val simHost = remember {
        SimMenuHost(phoneSims) { slot, bounds ->
            val route = phoneSims.control.route()
            simMenu = SimMenu(slot, bounds, route).also { simMenuShown = it }
            scope.launch {
                phoneSims.refresh()
                if (route != com.efira.app.modem.SimControl.Route.NONE) phoneSims.refreshCaps()
                // For an eSIM, also load the card's other profiles.
                if (route != com.efira.app.modem.SimControl.Route.NONE && phoneSims.list.any { it.slot == slot && it.embedded && it.enabled }) phoneSims.refreshEsims()
            }
        }
    }
    DisposableEffect(Unit) {
        val manager = context.getSystemService(android.telephony.SubscriptionManager::class.java)
        val listener = object : android.telephony.SubscriptionManager.OnSubscriptionsChangedListener() {
            override fun onSubscriptionsChanged() {
                scope.launch { phoneSims.refresh() }
            }
        }
        // Android calls back at once with the current SIMs.
        runCatching { manager?.addOnSubscriptionsChangedListener(listener) }
        onDispose { runCatching { manager?.removeOnSubscriptionsChangedListener(listener) } }
    }
    fun simChange(done: String?, onEnd: () -> Unit = {}, change: suspend () -> Unit) {
        simMenu = null
        scope.launch {
            val failed = try {
                change()
                null
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                e
            }
            (failed?.let { context.getString(R.string.modem_sim_failed, it.message ?: it.javaClass.simpleName) } ?: done)?.let { Toast.makeText(context, it, Toast.LENGTH_SHORT).show() }
            // Data and SIM state take a moment to change, so re-read as they settle.
            for (wait in longArrayOf(500, 1500, 3000)) {
                kotlinx.coroutines.delay(wait)
                phoneSims.refresh()
            }
            onEnd()
        }
    }
    // Fallback for changes the app can't make itself.
    fun openSimSettings(subId: Int?) {
        val intent = android.content.Intent(android.provider.Settings.ACTION_DATA_ROAMING_SETTINGS)
        subId?.let { intent.putExtra(android.provider.Settings.EXTRA_SUB_ID, it) }
        runCatching { context.startActivity(intent) }
    }
    // The target data SIM, shown on the switch until the phone follows or fails.
    var dataPicked by remember { mutableStateOf<Int?>(null) }
    fun pickDataSim(slot: Int) {
        if (speedRunning) return
        val target = phoneSims.list.firstOrNull { it.slot == slot } ?: return
        if (target.data && target.dataOn) return
        if (phoneSims.control.route() == com.efira.app.modem.SimControl.Route.NONE) return openSimSettings(target.subId)
        dataPicked = slot
        simChange(context.getString(R.string.modem_sim_data_to, slot + 1), onEnd = { dataPicked = null }) {
            if (target.data) phoneSims.control.setData(target, true) else phoneSims.control.useForData(target)
        }
    }
    fun force(slot: Int, command: ForcingCommand, done: String) {
        lockMenu = null
        scope.launch {
            val result = services.modem.force(slot, command)
            // A Shannon lock (or its removal) applies only after a phone restart.
            val later = result.error == null && result.state?.lockPending == true
            val text = when {
                result.error != null -> context.getString(R.string.modem_forcing_failed, result.error)
                later -> context.getString(R.string.modem_forcing_after_restart, done)
                // Without root: which parts the radio accepted.
                result.note != null -> result.note
                else -> done
            }
            Toast.makeText(context, text, if (later || result.note != null) Toast.LENGTH_LONG else Toast.LENGTH_SHORT).show()
        }
    }
    // Just above the floating bar (42 dp + 6 dp, same bottom offset as MainScreen), dropping to its place as it hides.
    val barGone by androidx.compose.animation.core.animateFloatAsState(if (barAway) 1f else 0f, spring(dampingRatio = 1f, stiffness = 380f), label = "bar gone")
    val overBar = maxOf(12.dp, WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding() + 4.dp) + 48.dp * (1f - barGone)
    var dots by remember { mutableStateOf<PageDots?>(null) }
    // The list pages' scroll states by page index, for the arrow to the newest beside the dots (NewestArrow).
    val listArrows = remember { mutableStateMapOf<Int, ListAt>() }
    var topBarBottom by remember { mutableFloatStateOf(0f) }

    var screenHeight by remember { mutableIntStateOf(0) }
    var speedBarRect by remember { mutableStateOf(Rect.Zero) }
    // Read while dragging, not in composition: the bar's position changes every frame it moves.
    fun foldTravel() = if (speedBarRect.height > 0f) speedBarRect.top.coerceAtLeast(1f) else with(density) { (screenHeight - (overBar + barHeight).toPx()).coerceAtLeast(1f) }
    fun foldTo(target: Float, velocity: Float = 0f) {
        speedFolding?.cancel()
        speedFolding = scope.launch {
            // The default threshold stops ~20 px short, then jumps; flings are clamped at the end.
            animate(speedFold, target, velocity, spring(dampingRatio = 1f, stiffness = 320f, visibilityThreshold = FOLD_THRESHOLD)) { value, _ ->
                speedFold = value.coerceIn(0f, 1f)
            }
            speedFold = target
        }
    }
    fun expandSpeed(velocity: Float = 0f) {
        speedBar = true
        speedFull = true
        foldTo(0f, velocity)
    }
    fun foldSpeed(velocity: Float = 0f) {
        speedBar = true
        speedFull = false
        foldTo(1f, velocity)
    }
    fun dragSpeed(deltaPx: Float) {
        speedFolding?.cancel()
        speedFold = (speedFold + deltaPx / foldTravel()).coerceIn(0f, 1f)
    }
    // A quarter of the way, or a fling, is enough.
    fun releaseSpeed(velocityPx: Float) {
        val velocity = velocityPx / foldTravel()
        val open = when {
            velocityPx < -SPEED_THROW -> true
            velocityPx > SPEED_THROW -> false
            speedFull -> speedFold < 0.25f
            else -> speedFold < 0.75f
        }
        if (open) expandSpeed(velocity) else foldSpeed(velocity)
    }
    androidx.activity.compose.BackHandler(speedFull) { foldSpeed() }
    fun scriptTravel() = scriptPopup.travel(with(density) { (screenHeight - (overBar + barHeight).toPx()).coerceAtLeast(1f) })
    androidx.activity.compose.BackHandler(scriptPopup.full) { scriptPopup.collapse(scope) }

    // Title bar and serving panel are one head (ModemHead) with a page form and a map form, morphed in HEAD_MORPH_MS.
    val head = remember { ModemHead() }
    val headOn = nav.section == ModemSection.MODEM || nav.section == ModemSection.MAP && mapHost != null
    val headSection = remember { arrayOf(nav.section) }
    if (headOn) headSection[0] = nav.section
    val mapForm = headSection[0] == ModemSection.MAP && mapHost != null
    val headShown = androidx.compose.animation.core.animateFloatAsState(if (headOn) 1f else 0f, androidx.compose.animation.core.tween(160), label = "modem-head")
    val headMorph = remember { androidx.compose.animation.core.Animatable(if (mapForm) 1f else 0f) }
    LaunchedEffect(mapForm) {
        val target = if (mapForm) 1f else 0f
        if (headShown.value == 0f) headMorph.snapTo(target) else headMorph.animateTo(target, androidx.compose.animation.core.tween(HEAD_MORPH_MS, easing = HEAD_EASE))
    }
    val headThere by remember { derivedStateOf { headShown.value > 0f } }
    val atMap by remember { derivedStateOf { headMorph.value >= 1f } }
    val morphRead = remember { { headMorph.value } }
    val headAlpha = remember(head) { { headShown.value * androidx.compose.ui.util.lerp(1f, head.mapChrome(), headMorph.value) } }
    // What the shown SIM's IMS voice is registered over, from the reading or log moment on screen.
    fun voiceOf(shown: ResolvedSim?): String? = shown?.takeIf { custom.titleVoice }?.let { view?.android?.get(it.sim.slot)?.ims?.labelOn(it.primary?.cell?.rat) }
    // Whether the shown SIM is served from a satellite, by its cell's network or Android's word.
    fun satelliteOf(shown: ResolvedSim?): Boolean =
        shown != null && com.efira.app.modem.Satellite.serves(shown.primary?.cell, view?.android?.get(shown.sim.slot)?.network)
    val pageTitle: @Composable () -> Unit = {
        TopBar(
            // With no service, the title uses the SIM's last mode.
            stale?.first ?: sim, state.source, (stale?.first ?: sim)?.let { view?.gsm?.get(it.sim.slot) }, sims, simPicked, ::pickSim,
            voice = voiceOf(stale?.first ?: sim),
            satellite = satelliteOf(stale?.first ?: sim),
            noServiceSince = stale?.second,
            noServiceAt = if (holding) frame?.cursor?.at else null,
            unserved = unserved,
            onOptions = { options = true },
            onMore = { more = true },
            modifier = Modifier.onGloballyPositioned { topBarBottom = it.boundsInRoot().bottom - origin.y },
            held = cursor?.let { shown ->
                if (shown.log == null) context.getString(R.string.modem_held)
                else shown.log.nameWithoutExtension.let { name ->
                    val mark = context.getString(R.string.modem_log_anonymous_mark)
                    if (shown.session.meta.anonymous && !name.contains(mark, ignoreCase = true)) "$name · $mark" else name
                }
            },
            lock = when {
                cursor?.log != null -> null
                holding -> LockButton(held = true) { player.release() }
                liveSession?.lastReadingAt != null -> LockButton(held = false) { player.hold(mark = services.settings.modemMarkOnHold.value) }
                else -> null
            },
        )
    }
    // The kept reading when there is no service; none while a card explains why (cases below).
    val pagePanel = (stale?.first ?: sim)?.takeIf {
        it.primary != null && sim != null && !state.waiting &&
            state.blocked != Blocked.PERMISSION && state.blocked != Blocked.LOCATION_OFF && state.blocked != Blocked.NO_SIM
    }
    val headPanel = if (mapForm) sim?.takeIf { it.primary != null } else pagePanel

    val tabBottom = { origin.y + screenHeight - with(density) { overBar.toPx() } }
    // The map's page: the whole window, or in a wide window ([embedded]) the column beside the pages, under no head card
    // and above the modem's own bars; its corner button opens it over the whole window and back.
    @Composable
    fun MapPage(host: ModemMapHost, embedded: Boolean) = ModemMapPage(
        host, services, state, sims, sim, simPicked, ::pickSim,
        voice = voiceOf(sim),
        satellite = satelliteOf(sim),
        session = cursor?.session ?: liveSession,
        cursor = cursor,
        overBar = overBar,
        onLive = { player.release() },
        onLogs = { logs = true },
        onHold = if (cursor == null && liveSession?.lastReadingAt != null) ({ player.hold(mark = services.settings.modemMarkOnHold.value) }) else null,
        bare = !embedded && (nav.mapBare || car.on),
        onBare = { bare ->
            if (!embedded) {
                if (car.on) carMark() else {
                    nav.mapBare = bare
                    if (bare) barHint.barHidden()
                }
            }
        },
        car = car.takeIf { it.on && !embedded },
        indoor = indoor.takeIf { !embedded },
        onMoment = moment,
        // The map's title has no room for the log's name, so its replay bar shows it. Beside the pages, the page's own.
        bars = { top, height ->
            if (!embedded) ReplayBars(loading, cursor, revision, player, services, replayStash, StashPlace(scope, listOf(replayStash), top, tabBottom, height), logName = true)
        },
        tabs = if (embedded) stashes else replayOnly,
        head = head,
        embedded = embedded,
        barEnd = { nav.barEnd },
        barsEnd = { barsEnd },
        lift = { if (!embedded) 0 else if (inShot()) barNow else with(density) { barRoom.value.roundToPx() } },
        onFullscreen = if (!columns.map) null else if (embedded) ({ nav.section = ModemSection.MAP }) else ({ nav.section = ModemSection.MODEM }),
        fullscreen = !embedded,
    )
    // The map beside the pages: shown in the modem section, opened over the whole window in the map section.
    val mapBeside = columns.map && mapHost != null
    val mapUp = mapBeside && (nav.section == ModemSection.MODEM || nav.section == ModemSection.MAP)
    val mapAlpha = androidx.compose.animation.core.animateFloatAsState(if (mapUp) 1f else 0f, androidx.compose.animation.core.tween(160), label = "map beside")
    val mapThere by remember { derivedStateOf { mapAlpha.value > 0f } }
    // The speed test and scripts pages are glass over the page, which the map is not part of: unblurred, it would show
    // through them. It goes as they unfold; read in draw only.
    val mapSeen = { mapAlpha.value * minOf(speedFold, scriptPopup.fold).coerceIn(0f, 1f) }
    val mapExpand = androidx.compose.animation.core.animateFloatAsState(
        if (nav.section == ModemSection.MAP) 1f else 0f, androidx.compose.animation.core.tween(HEAD_MORPH_MS, easing = HEAD_EASE), label = "map expand",
    )
    Box(Modifier.fillMaxSize().clearOfSides().measuredFor(columns).onGloballyPositioned { origin = it.positionInRoot() }.onSizeChanged { screenHeight = it.height }) {
        // The page is the glass source, so no glass may sit inside it (it would blur itself); transparent over the map.
        val opaque by androidx.compose.animation.core.animateFloatAsState(
            if (nav.section == ModemSection.MAP && mapHost != null) 0f else 1f, androidx.compose.animation.core.tween(160), label = "modem-page",
        )
        val page = colors.background
        Box(
            Modifier.fillMaxSize().acrossSides().glassSource(pageGlass).drawBehind {
                // Over the map's column, and the system's bar beyond it, the page thins out as the map comes, in the
                // modem section.
                val map = columns.mapPx(this).let { if (it > 0) it + sides.getRight(this, layoutDirection) else 0 }.toFloat()
                drawRect(page, size = Size(size.width - map, size.height), alpha = page.alpha * opaque)
                if (map > 0f) drawRect(page, Offset(size.width - map, 0f), Size(map, size.height), alpha = page.alpha * opaque * (1f - mapSeen()))
            }.clearOfSides().windowInsetsPadding(WindowInsets.statusBars),
        ) {
            // Held: mark the SIM that carried mobile data at that moment, not now.
            val loggedData = if (holding) LoggedDataSim(view?.android.orEmpty().entries.firstOrNull { it.value.carries }?.key ?: -1) else null
            CompositionLocalProvider(LocalSimFade provides simFade, LocalSimMenu provides simHost, LocalPageTap provides pageTap, LocalLoggedDataSim provides loggedData) {
            // The indoor floor plan (supplied by the map page) goes under the head and fades with the map.
            head.under?.let { under -> Box(Modifier.fillMaxSize().acrossSides().graphicsLayer { alpha = 1f - opaque }) { under() } }
            // Under the sections so the map's menus drop over it; laid out first, it sets the page's top room.
            if (headOn || headThere) {
                if (!(mapForm && atMap && !head.mapDressed)) ModemHeadView(
                    head,
                    morph = morphRead,
                    shown = headAlpha,
                    glass = head.mapGlass ?: mapHost?.glass,
                    pageTitle = pageTitle.takeIf { !(mapForm && atMap) },
                    mapTitle = head.mapTitle,
                    toMap = mapForm,
                    panel = headPanel?.let { shown ->
                        shown.primary?.let { primary -> { ModemSized(shownScale.floatValue, custom, taStepM) { ServingPanel(shown, primary, modifier = if (mapForm) Modifier else Modifier.emptyTap(pageTap), card = false, hidable = !mapForm) } } }
                    },
                    panelLook = if (mapForm) Modifier else simFade.content.staleLook { staleness.value }.graphicsLayer { alpha = columns.fade.value }.coversFade { columns.fade.value },
                    pageWidth = { columns.contentPx(density) },
                    panelWidth = { columns.panelPx(density) },
                    cardWidth = { columns.cardPx(density) },
                )
            }
            androidx.compose.animation.Crossfade(nav.section, animationSpec = androidx.compose.animation.core.tween(160), label = "modem-section") { section ->
                when (section) {
                    // Beside the pages, the map's page stands outside the sections (below), so it stays one page as it widens.
                    ModemSection.MAP -> if (mapHost != null) {
                        if (!mapBeside) MapPage(mapHost, embedded = false)
                    } else {
                        LaunchedEffect(Unit) { nav.section = ModemSection.MODEM }
                    }
                    ModemSection.FORCING -> ReadingColumn { ForcingPage(services.modem, forcingSim, forcingSims, simPicked, ::pickSim, rooted, overBar + 16.dp) }
                    // Info sits outside ModemSized; its combination lists show the highlighted bands too.
                    ModemSection.INFO -> CompositionLocalProvider(LocalHighlights provides rememberHighlightInks(custom.highlights, custom.highlightPlaces).at(HighlightPlace.CAPS)) {
                        ReadingColumn { CapsPage(services, sim, sims, simPicked, ::pickSim, liveState.source, overBar + 8.dp) }
                    }
                    ModemSection.MODEM -> Column(Modifier.fillMaxHeight().contentWidth(columns)) {
                        // Room for the head, which is drawn over the sections.
                        Spacer(Modifier.headRoom { head.titleHeight })
                        // The panel's room is outside the tap area: the panel lies below the sections and takes its own taps.
                        // Also above the notice cards, so they move as the panel comes and goes.
                        // CoversFade
                        Column(Modifier.fillMaxWidth().weight(1f).graphicsLayer { alpha = columns.fade.value }.coversFade { columns.fade.value }.then(simFade.content).staleLook { staleness.value }.roomAbove { if (columns.panelBeside) 0 else head.panelHeight }.emptyTap(pageTap)) {
                            when {
                                state.blocked == Blocked.PERMISSION -> Notice {
                                    CardMessage(stringResource(R.string.modem_permission_title), stringResource(R.string.modem_permission_text))
                                    Row(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 14.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        AppButton(stringResource(R.string.modem_permission_button), { permission.launch(AndroidSource.PERMISSIONS) }, height = 36.dp)
                                        // Android stops asking after a second refusal; app settings still work.
                                        AppButton(
                                            stringResource(R.string.modem_permission_settings),
                                            { context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) },
                                            kind = ButtonKind.OUTLINE, height = 36.dp,
                                        )
                                    }
                                }
                                state.blocked == Blocked.LOCATION_OFF -> Notice {
                                    CardMessage(stringResource(R.string.modem_location_off_title), stringResource(R.string.modem_location_off_text))
                                    Box(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 14.dp)) {
                                        AppButton(
                                            stringResource(R.string.modem_location_off_button),
                                            { context.startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) },
                                            height = 36.dp,
                                        )
                                    }
                                }
                                state.blocked == Blocked.NO_SIM -> Notice { CardMessage(stringResource(R.string.modem_no_sim_title), stringResource(R.string.modem_no_sim_text)) }
                                state.waiting || sim == null -> Notice {
                                    Row(Modifier.padding(horizontal = 16.dp, vertical = 14.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                        Spinner(colors.mutedForeground)
                                        Text(stringResource(R.string.modem_waiting), style = AppType.sm, color = colors.mutedForeground)
                                    }
                                }
                                else -> {
                                    // No service: the SIM's last reading with a serving cell, if there was one.
                                    val sim = stale?.first ?: sim
                                    val rooted = state.source?.rooted == true
                                    // Carrier figures may come without root; the SIM then gets the rooted pages, and
                                    // keeps them while Samsung's service mode is on for it, figures or not. On 2G and
                                    // 3G that has none.
                                    val serviceModeOn = !holding && serviceMode.covers(sim.sim.slot) && sim.primary?.cell?.rat.let { it == null || it == Rat.LTE || it == Rat.NR }
                                    val l1 = state.source == SourceKind.SHIZUKU && (services.modem.shellL1 || sim.sim.diag != null || serviceModeOn)
                                    val without = if (state.source == SourceKind.SHIZUKU) shownRows.missing(sim, awaited = serviceModeOn && !services.modem.shellL1) else emptySet()
                                    val pages = remember(state.source, sim.sim.mode, nsa(sim), sa(sim), sim.primary?.cell?.rat, l1, without, pageOrders, unserved) {
                                        pagesFor(state.source, sim, l1, pageOrders, without).let { all -> if (unserved) all.filter { it in UNSERVED_PAGES } else all }
                                    }
                                    val wait: (@Composable () -> Unit)? = if (serviceModeOn && !services.modem.shellL1) ({ ServiceModeWait(services.modem, sim.sim.slot) }) else null
                                    val slot = sim.sim.slot
                                    val sessions = view?.sessions.orEmpty()
                                    val accesses = view?.rach.orEmpty()
                                    val calls = view?.calls.orEmpty()
                                    val uplinkPrefixes = view?.prefixes.orEmpty()
                                    val siteCarriers = view?.carriers.orEmpty()
                                    val gsmCells = view?.gsm.orEmpty()
                                    val umtsCells = view?.umts.orEmpty()
                                    val shellStats = view?.shell.orEmpty()
                                    val androidSides = view?.android.orEmpty()
                                    val capabilityBands = view?.bands.orEmpty()
                                    val enbVendors = view?.vendors.orEmpty()
                                    val nrFrames = view?.frames.orEmpty()
                                    // In columns (WideColumns) the column at the left turns its own pages, the cell table
                                    // first, apart from the pager beside it; a page stands in one of them at a time.
                                    val pinned = columns.pinned && pages.size >= 2
                                    val set = pageSetOf(state.source, sim, l1)
                                    val leftPage = if (!pinned) null else pageShowing(leftOnScreen, pages, set) ?: ModemPage.CELLS.takeIf { it in pages } ?: pages.first()
                                    val paged = if (pinned) pages.filter { it != leftPage } else pages
                                    // Beside the left column, the pages around its page: from the one before it on.
                                    val besideLeft = (pages.indexOf(leftPage) - 1).coerceIn(0, (paged.size - columns.columns).coerceAtLeast(0))
                                    // The page the pager was put on beside the left column: settling there keeps the page
                                    // shown before, so a narrow window (a phone turned back) opens on it again.
                                    // Kept as a page: the pager follows its page by key when the set changes, so its
                                    // index moves without a swipe (a few pages until the first serving cell, then all;
                                    // the left column's page leaving the pager's and coming back).
                                    val placed = remember { arrayOfNulls<ModemPage>(1) }
                                    // The pager's page in this set for the one kept. While that is only its counterpart
                                    // (LTE's matrix with the NR leg gone), settling there keeps the page shown before.
                                    val home = pageShowing(onScreen, paged, set)
                                    val currentSet by rememberUpdatedState(set)
                                    fun counterpart(page: ModemPage, of: ModemPage, pages: List<ModemPage>): Boolean =
                                        contentOf(page, currentSet) != of && page == pageShowing(of, pages, currentSet)
                                    // Cell table at first, then the last page shown, kept across set changes.
                                    val pager = key(state.source) {
                                        rememberPagerState(
                                            initialPage = paged.indexOf(home).takeIf { it >= 0 }
                                                ?: if (pinned) besideLeft.also { placed[0] = paged.getOrNull(it) } else paged.indexOf(ModemPage.CELLS).coerceAtLeast(0),
                                        ) { paged.size }
                                    }
                                    val currentPages by rememberUpdatedState(paged)
                                    // A new set of pages is laid out on the page kept at once: put there afterwards, the
                                    // pager would first show a frame of the page in the old one's place.
                                    val laidOut = remember(pager) { arrayOfNulls<List<ModemPage>>(1) }
                                    SideEffect {
                                        val at = paged.indexOf(home)
                                        if (laidOut[0] != null && laidOut[0] != pages && at >= 0 && (!pinned || placed[0] == null) && !pager.isScrollInProgress) pager.requestScrollToPage(at)
                                        laidOut[0] = pages
                                    }
                                    val pageFade = rememberPageFade(pages) { (home ?: paged.getOrNull(pager.currentPage))?.let { contentOf(it, set) } }
                                    // The pager's first page in view, as a page; until it has settled, its first page.
                                    var pagerFirst by remember(pager) { mutableStateOf<ModemPage?>(null) }
                                    val pagerShown = if (!pinned) emptyList() else paged.indexOf(pagerFirst ?: paged.getOrNull(pager.currentPage)).let { at ->
                                        if (at < 0) emptyList() else paged.subList(at, minOf(at + columns.columns, paged.size))
                                    }
                                    // The left column's pages: its own and those not in the pager's view.
                                    val leftPaged = if (pinned) pages.filter { it == leftPage || it !in pagerShown } else emptyList()
                                    val currentLeft by rememberUpdatedState(leftPaged)
                                    val left = if (!pinned) null else key(state.source) {
                                        rememberPagerState(initialPage = leftPaged.indexOf(leftPage).coerceAtLeast(0)) { leftPaged.size }
                                    }
                                    val leftFade = rememberPageFade(pages) { leftPage?.let { contentOf(it, set) } }
                                    // On return from another section, adjacent pages compose only after the page
                                    // appears: composing them up front doubles its first frame (45–55 ms on a Tensor G4)
                                    // and stalls the crossfade.
                                    var sidePages by remember(pager) { mutableIntStateOf(if (pagesShown[0]) 0 else 1) }
                                    SideEffect { pagesShown[0] = true }
                                    LaunchedEffect(pager) {
                                        if (sidePages > 0) return@LaunchedEffect
                                        kotlinx.coroutines.delay(SIDE_PAGES_LATER_MS)
                                        sidePages = 1
                                    }
                                    LaunchedEffect(pager) {
                                        snapshotFlow { pager.settledPage }.collect { index ->
                                            val page = currentPages.getOrNull(index) ?: return@collect
                                            pagerFirst = page
                                            if (columns.pinned && page == placed[0] || counterpart(page, onScreen, currentPages)) return@collect
                                            placed[0] = null
                                            onScreen = contentOf(page, currentSet)
                                            com.efira.app.modem.CrashLog.page = page.name
                                        }
                                    }
                                    if (left != null) LaunchedEffect(left) {
                                        snapshotFlow { left.settledPage }.collect { index ->
                                            currentLeft.getOrNull(index)?.let { if (!counterpart(it, leftOnScreen, currentLeft)) leftOnScreen = contentOf(it, currentSet) }
                                        }
                                    }
                                    // Per-message updates only while Signaling or Events is near (listsNear).
                                    LaunchedEffect(pager, left) {
                                        fun near(pages: List<ModemPage>, at: Int, span: Int) = (at - 1..at + span).any { pages.getOrNull(it).let { page -> page == ModemPage.SIGNALLING || page == ModemPage.EVENTS } }
                                        snapshotFlow { near(currentPages, pager.currentPage, columns.columns) || left != null && near(currentLeft, left.currentPage, 1) }
                                            .collect { listsNear = it }
                                    }
                                    DisposableEffect(Unit) { onDispose { listsNear = false } }
                                    // A new set of pages, or columns coming or going: back on the pages shown. Not when the
                                    // left column turns: the pager keeps its page by key.
                                    LaunchedEffect(pages, pinned) {
                                        if (!pinned) placed[0] = null
                                        val wanted = placed[0]?.let(paged::indexOf)?.takeIf { it >= 0 } ?: paged.indexOf(home).takeIf { it >= 0 }
                                            ?: if (pinned) besideLeft.also { placed[0] = paged.getOrNull(it) } else -1
                                        if (wanted >= 0 && wanted != pager.currentPage) pager.scrollToPage(wanted)
                                    }
                                    if (left != null) LaunchedEffect(left, pages) {
                                        val wanted = leftPaged.indexOf(leftPage)
                                        if (wanted >= 0 && wanted != left.currentPage) left.scrollToPage(wanted)
                                    }
                                    // Under a panel over both columns the two clip as one: the panel has corners at its ends only.
                                    Row(Modifier.weight(1f).then(if (pinned && !columns.panelBeside) Modifier.underPanel(head) else Modifier)) {
                                        val screenDensity = LocalDensity.current
                                        // Fixed on screen at any page scale, hence divided by it.
                                        val bottomAt = remember { { at: Float -> (150.dp - 48.dp * barGone + barRoom.value) / at } }
                                        // One page: the pager's at [index], or with [inLeft] the left column's.
                                        @Composable
                                        fun PageFrame(index: Int, page: ModemPage, inLeft: Boolean = false) {
                                                val own = if (inLeft) left!! else pager
                                                // While the size moves, only the pages in view follow it frame by frame;
                                                // those beside them, out of sight, take the new size at once: laying out
                                                // three on every frame costs ~2.5× and drops frames.
                                                val inView by remember(index, own) { derivedStateOf { index - own.currentPage in 0 until if (inLeft) 1 else columns.columns } }
                                                val drawn = if (inView) shownScale.floatValue else scale
                                                val pageDensity = remember(screenDensity, drawn) { Density(screenDensity.density * drawn, screenDensity.fontScale) }
                                                val side = 12.dp / drawn
                                                // The same gap above every heading, so it doesn't jump in a swipe; the cell
                                                // table starts with rows, so it gets more. Both below the room the pages
                                                // reach up under the panel (underPanel); a pager beside the panel has none over it.
                                                val under = if (pinned && columns.panelBeside && !inLeft) 0.dp else UNDER_PANEL / drawn
                                                val pageTop = 8.dp + under
                                                val cellsTop = 14.dp + under
                                                val pageBottom = remember(inView) { if (inView) ({ bottomAt(shownScale.floatValue) }) else ({ bottomAt(scaleSet.value) }) }
                                                val listPadding = remember(side, pageTop, pageBottom) { RoomPadding(side, pageTop, pageBottom) }
                                                val listKey = arrowKey(page, inLeft)
                                                val arrow = remember(listKey) { { at: ListAt, on: Boolean -> if (on) listArrows[listKey] = at else if (listArrows[listKey] === at) listArrows.remove(listKey) } }
                                                CompositionLocalProvider(
                                                    LocalDensity provides pageDensity, LocalPageResizing provides (kotlin.math.abs(drawn - scale) > 0.0005f),
                                                    LocalShownRows provides shownRows, LocalDiagWait provides wait,
                                                ) { MatrixNamesPage {
                                                when (page) {
                                                    // These two lists scroll themselves.
                                                    ModemPage.SIGNALLING -> SignallingPage(view?.messages?.get(slot).orEmpty(), services.modem.decoder::decode, moment, services.settings.modemMessageZoom, services.settings.modemMessageBytes, services.settings.modemSignallingHidden, services.settings.modemSignallingTemplates, listPadding, newestLast, custom.signallingHints, custom.signallingHeaders, follow = custom.signallingFollow && holding, firstPane = custom.messagePane, logs = services.modem.logs, originOf = { message -> (cursor?.session ?: liveSession)?.let { capabilityOrigin(it, slot, message.at) } }, wholeList = { (cursor?.session ?: liveSession)?.messagesUpTo(slot) }, containersOf = services.modem.decoder::capabilityContainers, arrow = arrow, stations = rememberMessageStations(services, cursor?.session ?: liveSession, slot))
                                                    ModemPage.EVENTS -> EventsPage(view?.events?.get(slot).orEmpty(), moment, listPadding, newestLast, arrow)
                                                    else -> Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState().also { scroll ->
                                                        // A page left for another starts at its top when swiped back to; the
                                                        // jump is made once the swipe has settled elsewhere, out of sight.
                                                        LaunchedEffect(own.settledPage) { if (index - own.settledPage !in 0 until (if (inLeft) 1 else columns.columns) && scroll.value != 0) scroll.scrollTo(0) }
                                                    }).padding(horizontal = side).padding(top = if (page == ModemPage.CELLS) cellsTop else pageTop).bottomRoom(pageBottom)) {
                                                        // Why diagnostics are missing is only known for the live modem.
                                                        val problem = if (holding) null else services.modem.diagProblem
                                                        // Adjacent pages keep their reading until a swipe starts
                                                        // instead of redrawing four times a second (root), and drop
                                                        // it with its session (a closed log's tracks).
                                                        val live = inView || own.isScrollInProgress
                                                        val kept = remember(pagesFrom) { arrayOfNulls<Any>(3) }
                                                        if (live || kept[0] == null) {
                                                            kept[0] = sim
                                                            kept[1] = history
                                                            kept[2] = ahead
                                                        }
                                                        val shown = kept[0] as ResolvedSim
                                                        @Suppress("UNCHECKED_CAST")
                                                        val past = kept[1] as List<Sample>
                                                        @Suppress("UNCHECKED_CAST")
                                                        val next = kept[2] as List<Sample>
                                                        val agreed = sessions[shown.sim.slot]
                                                        when (page) {
                                                            ModemPage.GRAPH -> GraphPage(shown, past, next)
                                                            ModemPage.RACH -> if (state.source == SourceKind.SHIZUKU) {
                                                                CallPage(shown.sim.diag?.speech, shown.sim.diag?.callLink, sa(shown), androidSides[shown.sim.slot]?.ims)
                                                            } else {
                                                                // Call RTP has no SIM; it is the active call's.
                                                                val call = calls[shown.sim.slot]
                                                                val diag = shown.sim.diag
                                                                val ours = call?.live(if (holding) frame?.cursor?.at ?: System.currentTimeMillis() else System.currentTimeMillis()) == true
                                                                val mine = accesses[shown.sim.slot].orEmpty()
                                                                val standalone = sa(shown)
                                                                val registered = androidSides[shown.sim.slot]?.ims
                                                                if (shown.primary?.cell?.rat == Rat.GSM) {
                                                                    GsmRachPage(shown, gsmCells[shown.sim.slot])
                                                                } else if (shown.primary?.cell?.rat == Rat.WCDMA) {
                                                                    WcdmaRachPage(shown, umtsCells[shown.sim.slot])
                                                                } else if (standalone || nsa(shown)) {
                                                                    // Only NR accesses here (in NSA, the NR leg's).
                                                                    val pcell = diag?.nr?.firstOrNull { it.pcell != false }
                                                                    val band = if (standalone) shown.primary?.cell?.band
                                                                        else shown.secondary.firstOrNull { it.cell.rat == Rat.NR }?.cell?.let { it.band ?: it.bandName?.drop(1)?.toIntOrNull() }
                                                                    val accessed = mine.filter { it.nr != null }
                                                                    // TA steps and PRACH follow the accessed cell's SCS
                                                                    // and band, which for an SCell may differ from the
                                                                    // PCell's (and are unknown once it is gone).
                                                                    val to = accessed.lastOrNull()?.last?.pci
                                                                    val other = to != null && pcell != null && to != pcell.pci
                                                                    val cell = if (other) diag?.nr?.firstOrNull { it.pci == to } else pcell
                                                                    SaAccessPage(
                                                                        accessed, diag?.nrRrcState, cell?.band ?: band.takeIf { !other }, cell?.scsKhz,
                                                                        call, diag?.rtpDown?.takeIf { ours }, diag?.rtpUp?.takeIf { ours },
                                                                        standalone = standalone, speech = diag?.speech?.takeIf { ours }, prachPower = diag?.nrPrachPower,
                                                                        link = diag?.callLink?.takeIf { ours }, registered = registered,
                                                                    )
                                                                } else {
                                                                    RachPage(mine.filter { it.nr == null }, call, diag?.rtpDown?.takeIf { ours }, diag?.rtpUp?.takeIf { ours }, false, diag?.speech?.takeIf { ours }, diag?.callLink?.takeIf { ours }, registered, diag?.lteRrcState)
                                                                }
                                                            }
                                                            ModemPage.SESSIONS -> when {
                                                                // Without root: Android's data connections, any RAT.
                                                                state.source == SourceKind.SHIZUKU || state.source == SourceKind.ANDROID ->
                                                                    DataLinksPage(agreed, androidSides[shown.sim.slot]?.network?.data?.takeIf { it.registered }?.rat)
                                                                shown.primary?.cell?.rat == Rat.GSM -> GprsPdpPage(agreed)
                                                                shown.primary?.cell?.rat == Rat.WCDMA -> WcdmaSessionsPage(agreed)
                                                                else -> SessionsPage(agreed, standalone = sa(shown), ims = shown.sim.diag?.debug?.ims)
                                                            }
                                                            ModemPage.MIMO -> MimoPage(shown, past, problem, next)
                                                            ModemPage.CA_UP -> CaUpPage(shown, problem)
                                                            ModemPage.SPATIAL -> SpatialPage(shown, past, problem, next)
                                                            ModemPage.CA_DOWN -> CaDownPage(shown, problem)
                                                            ModemPage.LTE_UP -> LteCaUpPage(shown, problem)
                                                            ModemPage.NR_DOWN -> NrCaDownPage(shown, problem)
                                                            ModemPage.CONFIG ->
                                                                if (shown.primary?.cell?.rat == Rat.GSM) GsmConfigPage(shown, gsmCells[shown.sim.slot])
                                                                else ConfigPage(
                                                                    shown, agreed, androidSides[shown.sim.slot]?.network, capabilityBands[shown.sim.slot],
                                                                    signalled = state.source?.rooted == true,
                                                                    vendor = shown.primary?.cell?.let(com.efira.app.modem.VendorTracker::keyOf)?.let(enbVendors::get),
                                                                    frame = nrFrames[shown.sim.slot],
                                                                )
                                                            ModemPage.DATA -> when {
                                                                // Shell telephony data, after the modem's own where it is read.
                                                                state.source == SourceKind.SHIZUKU -> {
                                                                    val diag = shown.sim.diag
                                                                    val own = l1 && (diag == null || diag.ratesMeasured || diag.carriers.isNotEmpty() || diag.nr.isNotEmpty())
                                                                    if (own) DataMetricsPage(shown, past, problem, next)
                                                                    ShellDataPage(shellStats[shown.sim.slot], heading = !own, rates = androidSides[shown.sim.slot]?.rates)
                                                                    if (serviceModeHere && !l1 && !holding && state.sims.isNotEmpty()) ServiceModeOffer(services.modem)
                                                                }
                                                                // Mobile traffic and Android's link estimate.
                                                                state.source == SourceKind.ANDROID -> ShellDataPage(null, rates = androidSides[shown.sim.slot]?.rates)
                                                                shown.primary?.cell?.rat == Rat.GSM -> GprsDataPage(shown, gsmCells[shown.sim.slot], problem)
                                                                shown.primary?.cell?.rat == Rat.WCDMA -> WcdmaDataPage(shown, past, problem, next, umtsCells[shown.sim.slot])
                                                                shown.primary?.cell?.rat == Rat.CDMA -> CdmaDataPage(shown, problem)
                                                                shown.primary?.cell?.rat == Rat.EVDO -> EvdoDataPage(shown, problem)
                                                                else -> DataMetricsPage(shown, past, problem, next)
                                                            }
                                                            // The GNSS receiver runs only while its page is on screen.
                                                            ModemPage.GNSS -> GnssPage(shown, active = inView && !holding)
                                                            ModemPage.CARRIERS -> {
                                                                val serving = shown.primary?.cell?.takeIf { it.rat == Rat.LTE && it.arfcn != null && it.pci != null }
                                                                SiteCarriersPage(serving?.let { siteCarriers[BroadcastTracker.key(shown.sim.slot, it.arfcn!!, it.pci!!)] }.orEmpty(), serving?.arfcn)
                                                            }
                                                            ModemPage.DEDICATED -> when (shown.primary?.cell?.rat) {
                                                                Rat.GSM -> GsmDedicatedPage(shown, gsmCells[shown.sim.slot])
                                                                Rat.WCDMA -> WcdmaDedicatedPage(shown, umtsCells[shown.sim.slot])
                                                                Rat.CDMA -> CdmaDedicatedPage(shown)
                                                                Rat.EVDO -> EvdoDedicatedPage(shown)
                                                                else -> {
                                                                    val serving = shown.primary?.cell
                                                                    val known = if (serving?.arfcn != null && serving.pci != null) uplinkPrefixes[BroadcastTracker.key(shown.sim.slot, serving.arfcn, serving.pci)] else null
                                                                    DedicatedPage(shown, past, problem, known, next)
                                                                }
                                                            }
                                                            // Without a serving cell: the reason, and the cells heard while searching.
                                                            // Keyed by having a cell, so the side fading out keeps its own reading.
                                                            else -> androidx.compose.animation.AnimatedContent(
                                                                shown, contentKey = { it.primary == null }, label = "no-service-cells",
                                                                // No size transform: the state is new with every reading, and
                                                                // each change of height would be animated and clipped.
                                                                transitionSpec = { fadeIn(tween(160)) togetherWith fadeOut(tween(160)) using null },
                                                            ) { shown -> Column {
                                                            if (shown.primary == null) Card { CardMessage(stringResource(R.string.modem_no_service_title), stringResource(R.string.modem_no_service_text)) }
                                                            if (shown.primary != null || shown.neighbours.isNotEmpty()) CellsPage(
                                                                shown, gsm = gsmCells[shown.sim.slot], umts = umtsCells[shown.sim.slot],
                                                                locked = held[shown.sim.slot]?.lteCells.orEmpty(),
                                                                nrLocked = held[shown.sim.slot]?.nrCells.orEmpty(),
                                                                // Whether the live modem can lock NR cells.
                                                                nrLockable = held[shown.sim.slot].let { if (it == null) liveState.source == SourceKind.SHANNON else it.nrCells != null },
                                                                // A modem that can't report its LTE lock gets none.
                                                                lteLockable = held[shown.sim.slot].let { it == null || it.lteCells != null },
                                                                older = held[shown.sim.slot],
                                                                onLock = { rat, cell, bounds, lockable ->
                                                                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                                                    // Locks only from the live or held page: a log may come
                                                                    // from another phone or SIM. Highlights work anywhere.
                                                                    // A GSM neighbour may be heard without its BSIC.
                                                                    val older = rat == Rat.GSM || rat == Rat.WCDMA
                                                                    val lock = if (cell.arfcn != null && (cell.pci != null || older)) CellLock(cell.arfcn, cell.pci ?: -1) else null
                                                                    val locks = lockable && canForce && cursor?.log == null && lock != null
                                                                    // Cells heard on the channel, used by a channel
                                                                    // lock where the modem can't lock a whole channel.
                                                                    val heard = (listOfNotNull(shown.primary) + shown.secondary + shown.neighbours)
                                                                        .map { it.cell }.filter { it.rat == rat && it.arfcn == cell.arfcn }.mapNotNull { it.pci }.distinct()
                                                                    // Nothing to offer for a GSM or 3G cell that can't be locked now.
                                                                    if (locks || !older) lockMenu = LockMenu(
                                                                        shown.sim.slot, lock ?: CellLock(cell.arfcn ?: 0, cell.pci ?: 0), bounds, heard, rat = rat, then = holding,
                                                                        locks = locks, band = bandKey(cell), channel = channelKey(cell),
                                                                        gsm = if (rat == Rat.GSM) gsmIdentity(cell, shown.primary?.cell) else null,
                                                                    )
                                                                },
                                                            )
                                                            } }
                                                        }
                                                    }
                                                }
                                            } } }
                                        if (left != null) {
                                            val line = colors.border
                                            Box(
                                                Modifier.modemColumn(columns).fillMaxHeight().then(if (columns.panelBeside) Modifier.roomAbove { head.panelHeight }.underPanel(head) else Modifier).clipToBounds().drawBehind {
                                                    // The border to the pages, as Efira Viewer's; from under the panel's corners down.
                                                    val stroke = 1.dp.toPx()
                                                    drawRect(line, Offset(size.width - stroke, UNDER_PANEL.toPx()), Size(stroke, size.height))
                                                },
                                            ) {
                                                ModemSized(scale, custom, taStepM, chartSpan) {
                                                    HorizontalPager(
                                                        left, Modifier.fillMaxSize().graphicsLayer { alpha = leftFade.floatValue }, beyondViewportPageCount = sidePages,
                                                        key = { contentOf(leftPaged.getOrElse(it) { ModemPage.CELLS }, set) }, overscrollEffect = androidx.compose.foundation.rememberOverscrollEffect(),
                                                    ) { index -> PageFrame(index, leftPaged.getOrElse(index) { ModemPage.CELLS }, inLeft = true) }
                                                }
                                            }
                                        }
                                        Box(Modifier.weight(1f).fillMaxHeight().then(if (pinned) Modifier.clipToBounds() else Modifier.underPanel(head))) {
                                            ModemSized(scale, custom, taStepM, chartSpan) {
                                                HorizontalPager(
                                                    pager, Modifier.fillMaxSize().graphicsLayer { alpha = pageFade.floatValue }, pageSize = if (pinned) columns.pageSize else PageSize.Fill,
                                                    beyondViewportPageCount = sidePages, key = { contentOf(paged.getOrElse(it) { ModemPage.CELLS }, set) }, overscrollEffect = androidx.compose.foundation.rememberOverscrollEffect(),
                                                ) { index -> PageFrame(index, paged.getOrElse(index) { ModemPage.CELLS }) }
                                            }
                                        }
                                    }
                                    val pageDots = PageDots(pages, pager, paged, set, state.source, l1, span = columns.columns, beside = left, without = without)
                                    SideEffect { dots = pageDots }
                                    DisposableEffect(Unit) { onDispose { dots = null } }
                                }
                            }
                        }
                    }
                }
            }
            // Beside the pages (WideColumns): one map page in the map's column, widening over the window as the map section
            // opens and back; it fades with the page's map column when another section comes.
            if (mapHost != null && mapBeside && (mapThere || nav.section == ModemSection.MAP)) {
                Box(Modifier.fillMaxSize().mapRegion(columns) { mapExpand.value }.graphicsLayer { alpha = if (nav.section == ModemSection.MAP) 1f else mapSeen() }) {
                    MapPage(mapHost, embedded = nav.section != ModemSection.MAP)
                }
            }
            }
        }
        CompositionLocalProvider(LocalGlass provides pageGlass, LocalSimMenu provides simHost) {
            if (nav.section == ModemSection.MODEM) {
            dots?.takeIf { speedFold >= 1f && scriptPopup.fold >= 1f }?.let {
                // Over the floating bar in columns too; they fade as the pages do when the layout switches.
                PageDotsRow(it, Modifier.align(Alignment.BottomCenter).padding(bottom = overBar - DOTS_TOUCH).offset { IntOffset(0, -barRoom.value.roundToPx()) }.graphicsLayer { alpha = columns.fade.value }) {
                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                    pageOrder = true
                }
                NewestArrow(
                    listArrows, it.pager, Modifier.align(Alignment.BottomEnd).padding(end = ARROW_END, bottom = overBar + ARROW_RISE).offset { IntOffset(0, -barRoom.value.roundToPx()) },
                    span = it.span, beside = it.beside, rise = { end -> clearOfDots(end, columns.width, it.pages.size) },
                ) { left -> columns.mapPx(this) + (columns.pagerPx(this) / columns.columnsShown.floatValue * left).roundToInt() }
            }
            val barModifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(horizontal = 12.dp)
                .padding(bottom = overBar)
                .onGloballyPositioned { if (it.size.width > 0) barsEnd = (it.positionInRoot().x + it.size.width).toInt() }
                // Not the shot's own layout (ui/shot)
                .onSizeChanged {
                    barNow = it.height
                    if (!inShot()) barHeight = with(density) { it.height.toDp() }
                }
                .then(com.efira.app.ui.shot.popupColumn(overBar))
            Column(barModifier, horizontalAlignment = Alignment.CenterHorizontally) {
                // Each bar's room opens and closes with it, so bars above don't jump; a stashed bar leaves a tab.
                val place = StashPlace(
                    scope, stashes,
                    top = { topBarBottom + origin.y + with(density) { 8.dp.toPx() } },
                    bottom = tabBottom,
                    bars = { with(density) { barHeight.toPx() } },
                    several = listOf(scriptShown, speedShown, holding && loading == null, updateShown).count { it } > 1,
                )
                com.efira.app.ui.settings.UpdateBar(services, updateStash, updateShown, place, compact = scriptShown || speedShown || holding || loading != null)
                AnimatedVisibility(scriptShown, com.efira.app.ui.shot.shotPopup(com.efira.app.ui.shot.ShotPopup.SCRIPT), enter = POPUP_ENTER, exit = POPUP_EXIT) {
                    StashedPopup(
                        scriptStash, scriptShown, place, stringResource(R.string.popup_back, stringResource(R.string.script_title)), R.drawable.ic_task_daily,
                        pulls = true,
                        hidden = { scriptPopup.fold < 1f },
                        inPlace = com.efira.app.ui.shot.keptInShot(com.efira.app.ui.shot.ShotPopup.SCRIPT),
                        tint = { com.efira.app.ui.speedtest.scriptTint(services) },
                        barModifier = Modifier
                            .onGloballyPositioned { coordinates ->
                                scriptPopup.barRect = coordinates.boundsInRoot().translate(-origin.x, -origin.y)
                            }
                            .draggable(
                                rememberDraggableState { scriptPopup.drag(it, scriptTravel()) },
                                Orientation.Vertical,
                                onDragStopped = { scriptPopup.release(scope, it, scriptTravel()) },
                            ),
                    ) {
                        com.efira.app.ui.speedtest.ScriptBar(services, onExpand = { scriptPopup.expand(scope) }, onClose = ::closeScripts)
                    }
                }
                AnimatedVisibility(speedShown, com.efira.app.ui.shot.shotPopup(com.efira.app.ui.shot.ShotPopup.SPEED_TEST), enter = POPUP_ENTER, exit = POPUP_EXIT) {
                    StashedPopup(
                        speedStash, speedShown, place, stringResource(R.string.popup_back, stringResource(R.string.speed_title)), R.drawable.ic_speed,
                        pulls = true,
                        hidden = { speedFold < 1f },
                        inPlace = com.efira.app.ui.shot.keptInShot(com.efira.app.ui.shot.ShotPopup.SPEED_TEST),
                        tint = { com.efira.app.ui.speedtest.speedTint(services) },
                        // While expanding or open, the page replaces this bar, which keeps only its room and the drag.
                        barModifier = Modifier
                            .onGloballyPositioned { coordinates ->
                                val bounds = coordinates.boundsInRoot()
                                speedBarRect = bounds.translate(-origin.x, -origin.y)
                            }
                            .draggable(
                                rememberDraggableState { dragSpeed(it) },
                                Orientation.Vertical,
                                onDragStopped = { releaseSpeed(it) },
                            ),
                    ) {
                        com.efira.app.ui.speedtest.SpeedTestBar(services, onExpand = { expandSpeed() }, onClose = ::closeSpeed)
                    }
                }
                ReplayBars(loading, cursor, revision, player, services, replayStash, place)
            }
            lockMenu?.takeIf { !speedFull && !scriptPopup.full }?.let { menu ->
                val forcing = held[menu.slot]
                // Shannon and Qualcomm lock whole channels (Qualcomm SIM 2 via a modem restart); cell-only modems get
                // the channel's heard cells. NR channels lock as channels everywhere.
                val wholeChannel = menu.nr || menu.older || (forcing?.pciOptional ?: (liveState.source == SourceKind.SHANNON))
                val most = forcing?.maxCells ?: 6
                LockMenuOverlay(
                    menu, origin,
                    // Keeps the menu above the bottom bars too.
                    barRoom = barRoom.value,
                    locked = forcing?.cells(menu.rat).orEmpty(),
                    wholeChannel = wholeChannel,
                    standalone = forcing?.nrLockSa ?: true,
                    restarts = if (menu.older) forcing != null && menu.rat in forcing.older.restart else forcing?.channelRestart == true,
                    onChannel = {
                        val pcis = if (wholeChannel) emptyList() else menu.heard.take(most)
                        val command = when {
                            menu.nr -> ForcingCommand.LockNrCell(menu.cell.earfcn, null)
                            menu.older -> olderLock(menu, forcing, sim, code = null)
                            else -> ForcingCommand.LockCells(menu.cell.earfcn, pcis)
                        }
                        force(menu.slot, command, context.getString(R.string.modem_forcing_locked, "${if (menu.nr) "NR-ARFCN" else channelLabel(menu.rat)} ${menu.cell.earfcn}"))
                    },
                    onCell = if (if (menu.older) forcing != null && menu.rat !in forcing.older.codes else forcing?.pciLock == false) null else {
                        {
                            val command = when {
                                menu.nr -> ForcingCommand.LockNrCell(menu.cell.earfcn, menu.cell.pci)
                                menu.older -> olderLock(menu, forcing, sim, menu.cell.pci)
                                else -> ForcingCommand.LockCells(menu.cell.earfcn, listOf(menu.cell.pci))
                            }
                            force(menu.slot, command, context.getString(R.string.modem_forcing_locked, menu.cell.text(menu.rat)))
                        }
                    },
                    onRelease = {
                        val command = if (menu.nr) ForcingCommand.ReleaseNrCell else if (menu.older) ForcingCommand.ReleaseCellOf(menu.rat) else ForcingCommand.ReleaseCells
                        force(menu.slot, command, context.getString(R.string.modem_forcing_released))
                    },
                    blocked = if (menu.rat == Rat.LTE) forcing?.lteBlocked?.contains(menu.cell.earfcn) else menu.gsm?.let { cell -> forcing?.gsmBlocked?.contains(cell) },
                    onBlock = {
                        val channels = forcing?.lteBlocked
                        if (menu.rat == Rat.LTE && channels != null) {
                            val channel = menu.cell.earfcn
                            if (channel in channels) force(menu.slot, ForcingCommand.BlockLte(channels - channel), context.getString(R.string.modem_block_ended, "EARFCN $channel"))
                            else force(menu.slot, ForcingCommand.BlockLte(channels + channel), context.getString(R.string.modem_blocked, "EARFCN $channel"))
                        }
                        val cell = menu.gsm
                        val now = forcing?.gsmBlocked
                        if (cell != null && now != null) {
                            val name = menu.cell.text(menu.rat)
                            if (cell in now) force(menu.slot, ForcingCommand.BlockGsm(now - cell), context.getString(R.string.modem_block_ended, name))
                            else force(menu.slot, ForcingCommand.BlockGsm(now + cell), context.getString(R.string.modem_blocked, name))
                        }
                    },
                    highlights = custom.highlights,
                    onHighlight = { key ->
                        lockMenu = null
                        // The SIM's own highlights where it has them, else the ones for all SIMs.
                        val stored = services.settings.modemHighlights
                        val own = stored.own(menu.slot).state.value
                        val now = own ?: stored.all.state.value
                        val next = if (now.all.any { it.key == key }) now.without(key) else now.with(Highlight(key, now.nextHue()))
                        stored.set(if (own != null) menu.slot else null, next)
                    },
                    onDismiss = { lockMenu = null },
                )
            }
            if (speedShown && (speedFull || speedFold < 1f)) {
                SpeedPage(
                    pageGlass, speedFold, speedBarRect,
                    onDrag = ::dragSpeed,
                    onRelease = ::releaseSpeed,
                    barContent = {
                        com.efira.app.ui.speedtest.SpeedTestBar(services, onExpand = { expandSpeed() }, onClose = ::closeSpeed)
                    },
                ) {
                    // Testing both SIMs needs the app to move data between them.
                    val canBoth = phoneSims.list.count { it.enabled } >= 2 && remember(phoneSims.list) { phoneSims.control.route() } != com.efira.app.modem.SimControl.Route.NONE
                    com.efira.app.ui.speedtest.SpeedTestScreen(
                        services, onCollapse = { foldSpeed() },
                        onBoth = if (canBoth) services.speedTests::startBoth else null,
                    ) {
                        val dataSlot = dataPicked ?: phoneSims.list.firstOrNull { it.data }?.slot ?: sim?.sim?.slot ?: -1
                        SimSwitch(sims, dataSlot, ::pickDataSim, Modifier.padding(end = 4.dp))
                    }
                }
            }
            if (scriptShown && scriptPopup.opening) {
                SpeedPage(
                    pageGlass, scriptPopup.fold, scriptPopup.barRect,
                    onDrag = { scriptPopup.drag(it, scriptTravel()) },
                    onRelease = { scriptPopup.release(scope, it, scriptTravel()) },
                    barContent = {
                        com.efira.app.ui.speedtest.ScriptBar(services, onExpand = { scriptPopup.expand(scope) }, onClose = ::closeScripts)
                    },
                ) {
                    com.efira.app.ui.speedtest.ScriptsPage(services, onCollapse = { scriptPopup.collapse(scope) })
                }
            }
            // Drawn after the speed test page, whose title bar has the switch too.
            simMenuShown?.let { menu ->
                val phone = phoneSims.list.firstOrNull { it.slot == menu.slot }
                val control = phoneSims.control
                val number = menu.slot + 1
                SimMenuOverlay(
                    menu, origin, phone,
                    network = sims.firstOrNull { it.sim.slot == menu.slot }?.let(::simLine)?.ifEmpty { null } ?: phone?.name.orEmpty(),
                    esims = if (phone?.embedded == true) phoneSims.esimsOf(menu.slot) else emptyList(),
                    canTurnOff = phone?.embedded == true || phoneSims.physicalOff != false,
                    onData = {
                        val sim = phone ?: return@SimMenuOverlay
                        when {
                            !sim.data -> simChange(context.getString(R.string.modem_sim_data_to, number)) { control.useForData(sim) }
                            sim.dataOn -> simChange(context.getString(R.string.modem_sim_data_off)) { control.setData(sim, false) }
                            else -> simChange(context.getString(R.string.modem_sim_data_to, number)) { control.setData(sim, true) }
                        }
                    },
                    onReregister = {
                        val sim = phone ?: return@SimMenuOverlay
                        // Takes seconds to half a minute (data and IMS detach first), hence the toast first.
                        Toast.makeText(context, context.getString(R.string.modem_sim_reregistering, number), Toast.LENGTH_SHORT).show()
                        simChange(null) { control.reregister(sim) }
                    },
                    onEsim = { profile ->
                        val sim = phone ?: return@SimMenuOverlay
                        val port = phoneSims.esimsOf(menu.slot).firstOrNull { it.slot == menu.slot }?.port?.takeIf { it >= 0 } ?: 0
                        // The eUICC takes a few seconds.
                        Toast.makeText(context, context.getString(R.string.modem_sim_esim_switching, profile.name), Toast.LENGTH_SHORT).show()
                        simChange(context.getString(R.string.modem_sim_esim_switched, profile.name), onEnd = { scope.launch { phoneSims.refreshEsims() } }) {
                            control.switchEsim(sim, profile, port)
                        }
                    },
                    onEnabled = { on ->
                        val sim = phone ?: return@SimMenuOverlay
                        // Enabling an eSIM profile takes the eUICC a few seconds.
                        if (on && sim.embedded) Toast.makeText(context, context.getString(R.string.modem_sim_esim_switching, sim.name.ifEmpty { "SIM $number" }), Toast.LENGTH_SHORT).show()
                        simChange(context.getString(if (on) R.string.modem_sim_turned_on else R.string.modem_sim_turned_off, number)) { control.setEnabled(sim, on) }
                    },
                    onSettings = {
                        simMenu = null
                        openSimSettings(phone?.subId)
                    },
                    onDismiss = { simMenu = null },
                    visible = simMenu === menu,
                    onGone = { if (simMenuShown === menu) simMenuShown = null },
                )
            }
            }
            // Over the page dots and the bars on the modem pages; a bare map has neither.
            val onMap = nav.section == ModemSection.MAP
            CompositionLocalProvider(LocalGlass provides (if (onMap) head.mapGlass ?: mapHost?.glass ?: pageGlass else pageGlass)) {
                BarHintView(
                    barHint, barAway && !car.on && speedFold >= 1f && scriptPopup.fold >= 1f,
                    Modifier.align(Alignment.BottomCenter).padding(bottom = overBar)
                        .offset { IntOffset(0, if (onMap) HINT_SINK.roundToPx() else -barRoom.value.roundToPx() - HINT_RISE.roundToPx()) },
                ) {
                    services.settings.modemBarHidden.set(false)
                    nav.mapBare = false
                }
            }
            AnimatedVisibility(car.on, Modifier.acrossSides(), enter = fadeIn(tween(180)), exit = fadeOut(tween(140))) {
                CarMode(
                    services, car, state, sims,
                    picked = simSlot,
                    session = cursor?.session ?: liveSession,
                    hasMap = nav.map,
                    mapGlass = mapHost?.glass,
                    onMap = ::carFace,
                    onMark = ::carMark,
                    onClose = ::closeCar,
                    onLogs = {
                        closeCar()
                        logs = true
                    },
                )
            }
            MoreMenu(more && nav.section == ModemSection.MODEM && !car.on, with(density) { topBarBottom.toDp() }, { more = false }) {
                MenuRow(R.drawable.ic_speed, stringResource(R.string.speed_title)) {
                    more = false
                    speedBar = true
                    speedStash.back(scope)
                }
                MenuRow(R.drawable.ic_car, stringResource(R.string.car_title)) {
                    more = false
                    startCar()
                }
                MenuRow(R.drawable.ic_task_daily, stringResource(R.string.script_title)) {
                    more = false
                    scriptPopup.bar = true
                    scriptStash.back(scope)
                }
                MenuRow(R.drawable.ic_folder, stringResource(R.string.modem_logs)) {
                    more = false
                    logs = true
                }
                // Shannon's service menu driven directly, for phones whose engineering menu shows nothing.
                if (liveState.source == SourceKind.SHANNON) {
                    MenuRow(R.drawable.ic_wrench, stringResource(R.string.eng_title)) {
                        more = false
                        engineering = true
                    }
                }
                MenuLine()
                MenuRow(R.drawable.ic_power_off, stringResource(R.string.modem_exit), tint = colors.destructive) {
                    more = false
                    ModemService.exit(context)
                }
            }
            AnimatedVisibility(accessPage, Modifier.acrossSides(), enter = fadeIn(), exit = fadeOut(tween(260)) + slideOutVertically(tween(320)) { it / 12 }) {
                ModemAccessPage(services) {
                    services.settings.modemAccessShown.set(true)
                    accessPage = false
                    ModemService.start(context)
                }
            }
        }
    }

    GlassModalSheet(options, { options = false }, cornerRadius = 14.dp) {
        Text(stringResource(R.string.modem_options), style = AppType.base.copy(fontWeight = FontWeight(500)), color = colors.foreground, modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 2.dp, bottom = 10.dp))
        Hairline(colors.border)
        Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) {
            StackedRow(stringResource(R.string.modem_size), icon = R.drawable.ic_zoom_in) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    SliderField(scale, MODEM_SCALES, 0.05f, services.settings.modemScale::set, Modifier.weight(1f))
                    Text(
                        "${(scale * 100).roundToInt()} %",
                        style = AppType.smMedium.copy(fontFeatureSettings = "tnum"),
                        color = colors.foreground,
                        textAlign = TextAlign.End,
                        maxLines = 1,
                        modifier = Modifier.width(48.dp),
                    )
                }
            }
            // Only with root; Android's own readings arrive when Android sends them.
            if (rooted) {
                Hairline(colors.border.copy(alpha = colors.border.alpha * 0.6f))
                StackedRow(stringResource(R.string.modem_rate), icon = R.drawable.ic_refresh) {
                    com.efira.app.ui.settings.Segmented(
                        listOf(
                            com.efira.app.ui.settings.Segment(com.efira.app.core.ModemRate.SECOND, stringResource(R.string.modem_rate_1)),
                            com.efira.app.ui.settings.Segment(com.efira.app.core.ModemRate.HALF, stringResource(R.string.modem_rate_2)),
                            com.efira.app.ui.settings.Segment(com.efira.app.core.ModemRate.QUARTER, stringResource(R.string.modem_rate_4)),
                        ),
                        rate, services.settings.modemRate::set,
                    )
                }
            }
            // Only where the timing advance comes from Android: the modem's own is always in 16 Ts.
            AnimatedVisibility(state.source?.rooted != true) {
                Column {
                    Hairline(colors.border.copy(alpha = colors.border.alpha * 0.6f))
                    StackedRow(stringResource(R.string.modem_ta_step), com.efira.app.ui.settings.plain(stringResource(R.string.modem_ta_step_hint)), R.drawable.ic_tower) {
                        com.efira.app.ui.settings.Segmented(
                            com.efira.app.core.TaStep.entries.map { com.efira.app.ui.settings.Segment(it, stringResource(R.string.modem_ta_step_m, it.metres.roundToInt())) },
                            taStep, services.settings.modemTaStep::set,
                        )
                    }
                }
            }
            Hairline(colors.border.copy(alpha = colors.border.alpha * 0.6f))
            SettingsRow(
                stringResource(R.string.modem_customize),
                onClick = {
                    options = false
                    customize = true
                },
                icon = R.drawable.ic_palette,
                trailing = { AppIcon(R.drawable.ic_arrow_right, tint = colors.mutedForeground, size = 16.dp) },
            )
            Spacer(Modifier.height(8.dp))
        }
    }

    LeaveSheet(leaving) { leaving = false }

    EngineeringSheet(engineering && liveState.source == SourceKind.SHANNON, { engineering = false }, services.modem)
    LogsSheet(logs, { logs = false }, services)
    // Only after the access page (or if it never showed).
    LogsHomeNotice(!accessPage, services)
    CustomizeSheet(customize, { customize = false }, services, keptWhileClosed(customize, sim), keptWhileClosed(customize, sims))
    PageOrderSheet(pageOrder, { pageOrder = false }, services, dots?.let { PageOrderShown(it.set, it.source, it.l1, it.without) }, dots?.let { pageShowing(onScreen, it.pages, it.set) } ?: onScreen)
}

/**
 * The alpha of a pager's pages: they fade in where a new set of [pages] brings other content ([showing]) than was on screen.
 * The same content on another page stays as it is, and so does a page turned by hand.
 */
@Composable
private fun rememberPageFade(pages: List<ModemPage>, showing: () -> ModemPage?): FloatState {
    val alpha = remember { mutableFloatStateOf(1f) }
    val scope = rememberCoroutineScope()
    val last = remember { PageFade() }
    SideEffect {
        val now = showing()
        if (last.pages != null && last.pages != pages && last.content != null && now != last.content) {
            // Written before the frame is drawn, so the new page is never seen whole first.
            alpha.floatValue = 0f
            last.job?.cancel()
            last.job = scope.launch { animate(0f, 1f, animationSpec = tween(PAGE_FADE_MS)) { value, _ -> alpha.floatValue = value } }
        }
        last.pages = pages
        last.content = now
    }
    return alpha
}

private class PageFade {
    var pages: List<ModemPage>? = null
    var content: ModemPage? = null
    var job: kotlinx.coroutines.Job? = null
}

private const val PAGE_FADE_MS = 200

/** [value] while [open], else the last open value, so a closed sheet doesn't recompose per reading. */
@Composable
private fun <T> keptWhileClosed(open: Boolean, value: T): T {
    val kept = remember { arrayOfNulls<Any>(1) }
    if (open || kept[0] == null) kept[0] = value
    @Suppress("UNCHECKED_CAST")
    return kept[0] as T
}

/** Vertical shift of the SIM swap transition. */
private val SIM_SHIFT = 24.dp

/** Allowed range for the page size option. */
private val MODEM_SCALES = 0.6f..1.2f

/** The drawn page scale's spring, as the bars' gone spring (critically damped): about 0.25 s to a new size. */
private const val SCALE_STIFFNESS = 380f

/**
 * True while the page scale moves to a new size. A size animation inside a page (animateContentSize) restarts on every
 * frame of it and trails behind, clipping its content, so it stands aside meanwhile.
 */
internal val LocalPageResizing = compositionLocalOf { false }

/**
 * Scales the serving panel and pages by [scale] through density (the title bar, dots and floating bar keep theirs) and
 * provides the shown SIM's customization ([custom]) and the timing advance unit ([taStepM]).
 */
@Composable
internal fun ModemSized(scale: Float, custom: ModemCustom, taStepM: Double, span: ChartSpan? = null, content: @Composable () -> Unit) {
    val density = LocalDensity.current
    val sized = remember(density, scale) { Density(density.density * scale, density.fontScale) }
    val rowAir = animateDpAsState(if (custom.densePages) DENSE_ROW_AIR else ROW_AIR, tween(220, easing = FastOutSlowInEasing), label = "row air")
    CompositionLocalProvider(
        LocalDensity provides sized, LocalRowAir provides rowAir, LocalNciShow provides custom.nci, LocalPciFormat provides custom.pci, LocalIdFormats provides custom.ids,
        LocalTaStepM provides taStepM, LocalNamesSide provides custom.namesSide, LocalCellsHead provides custom.cellsHead, LocalCaLayout provides custom.caLayout, LocalSccInk provides custom.sccInk, LocalLegends provides custom.legends,
        LocalHighlights provides rememberHighlightInks(custom.highlights, custom.highlightPlaces),
        LocalChartLook provides custom.chart, LocalChartSpan provides (span ?: LocalChartSpan.current), LocalTableRows provides custom.rows,
        com.efira.app.ui.settings.LocalCardFoot provides remember(rowAir) { Modifier.cardFoot(rowAir) },
        content = content,
    )
}

/** [BarHintView], which has 16 dp of its own around it: above the page dots, or lower on the map, which has none. */
private val HINT_RISE = 14.dp
private val HINT_SINK = 8.dp

private val BAR_EASING = CubicBezierEasing(0f, 0f, 0.2f, 1f)

/** No fade here: stashable bars fade themselves (StashedPopup), as they know about their tab. */
private val POPUP_ENTER = androidx.compose.animation.expandVertically(tween(260, easing = BAR_EASING), expandFrom = Alignment.Top, clip = false) +
    slideInVertically(tween(260, easing = BAR_EASING)) { it / 3 }
private val POPUP_EXIT = androidx.compose.animation.shrinkVertically(tween(200, easing = BAR_EASING), shrinkTowards = Alignment.Top, clip = false) +
    slideOutVertically(tween(200, easing = BAR_EASING)) { it / 3 }
private val BAR_ENTER = POPUP_ENTER + fadeIn(tween(240, easing = BAR_EASING))
private val BAR_EXIT = POPUP_EXIT + fadeOut(tween(180, easing = BAR_EASING))

/**
 * The log loading bar or the replay bar. Each keeps its content while fading out (in arrays, not state, so it doesn't
 * recompose on its own); the replay bar's cursor is dropped once the bar is gone, as it holds the whole session.
 */
@Composable
internal fun ColumnScope.ReplayBars(
    opening: Float?, cursor: Cursor?, revision: Long, player: ModemPlayer, services: EfiraApp.Services,
    /** Shared by the page and the map. */
    stash: PopupStash, place: StashPlace,
    logName: Boolean = false,
) {
    val lastOpening = remember { FloatArray(1) }
    val lastRaw = remember { BooleanArray(1) }
    val lastShown = remember { arrayOfNulls<Cursor>(1) }
    val raw by player.loadingRaw.collectAsStateWithLifecycle()
    if (opening != null) {
        lastOpening[0] = opening
        lastRaw[0] = raw
    }
    if (cursor != null) lastShown[0] = cursor
    AnimatedVisibility(opening != null, com.efira.app.ui.shot.shotPopup(com.efira.app.ui.shot.ShotPopup.NEVER), enter = BAR_ENTER, exit = BAR_EXIT) { Gapped { LoadingBar(opening ?: lastOpening[0], raw = if (opening != null) raw else lastRaw[0], onStop = { player.stopLoading() }) } }
    val shown = opening == null && cursor != null
    AnimatedVisibility(shown, com.efira.app.ui.shot.shotPopup(com.efira.app.ui.shot.ShotPopup.REPLAY), enter = POPUP_ENTER, exit = POPUP_EXIT) {
        // The cursor holds its session (an 8-hour log is ~150 MB of heap): dropped once the bar has gone.
        DisposableEffect(Unit) { onDispose { lastShown[0] = null } }
        com.efira.app.ui.shot.ShotMomentSource { cursor?.let { com.efira.app.ui.shot.ShotMoment(it.at, it.log?.nameWithoutExtension) } }
        StashedPopup(
            stash, shown, place, stringResource(R.string.popup_back, stringResource(R.string.modem_replay_timeline)),
            if ((cursor ?: lastShown[0])?.log != null) R.drawable.ic_folder else R.drawable.ic_lock,
            tint = { if (cursor?.playing == true) appColors.primary else Color.Transparent },
            // The longer its timeline, the finer it is to scrub.
            most = Dp.Unspecified,
            inPlace = com.efira.app.ui.shot.keptInShot(com.efira.app.ui.shot.ShotPopup.REPLAY),
        ) {
            (cursor ?: lastShown[0])?.let { ReplayBar(it, revision, player, services, logName = logName) }
        }
    }
}

/** Back handler while [on]. Reading [on] here means its changes recompose only this, not the screen. */
@Composable
private fun BackWhile(on: () -> Boolean, back: () -> Unit) {
    androidx.activity.compose.BackHandler(on(), back)
}

/** Longest that readings wait for a swiped bar. */
private const val HELD_BACK_MS = 900L

/** Delay before composing adjacent pages, past a section's crossfade (160 ms). */
private const val SIDE_PAGES_LATER_MS = 250L

/** Delays the newest value while a bar is being swiped, at most [HELD_BACK_MS] (a finger may hold it). */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
private fun <T> kotlinx.coroutines.flow.Flow<T>.between(stashes: List<PopupStash>): kotlinx.coroutines.flow.Flow<T> = mapLatest { value ->
    val most = stashes.filter { it.flying }.maxOfOrNull { it.flyingSince }?.let { it + HELD_BACK_MS - android.os.SystemClock.uptimeMillis() }
    if (most != null && most > 0) kotlinx.coroutines.withTimeoutOrNull(most) { snapshotFlow { stashes.any { it.flying } }.first { !it } }
    value
}

/** List padding whose bottom is read at layout, since the bars' room changes on every frame of their motion. */
@Stable
internal class RoomPadding(private val side: Dp, private val top: Dp, private val bottom: () -> Dp) : PaddingValues {
    override fun calculateLeftPadding(layoutDirection: LayoutDirection) = side
    override fun calculateRightPadding(layoutDirection: LayoutDirection) = side
    override fun calculateTopPadding() = top
    override fun calculateBottomPadding() = bottom()
}

/**
 * Bottom padding read at layout (like [RoomPadding]). Its own node compares equal while [room] is the same; a fresh
 * lambda per call would change the modifier on every reading and re-measure the whole page.
 */
private fun Modifier.bottomRoom(room: () -> Dp): Modifier = this then BottomRoomElement(room)

private data class BottomRoomElement(val room: () -> Dp) : ModifierNodeElement<BottomRoomNode>() {
    override fun create() = BottomRoomNode(room)

    override fun update(node: BottomRoomNode) {
        if (node.room === room) return
        node.room = room
        node.invalidateMeasurement()
    }

    override fun InspectorInfo.inspectableProperties() {
        name = "bottomRoom"
    }
}

private class BottomRoomNode(var room: () -> Dp) : Modifier.Node(), LayoutModifierNode {
    override fun MeasureScope.measure(measurable: Measurable, constraints: Constraints): MeasureResult {
        val extra = room().roundToPx().coerceAtLeast(0)
        val placeable = measurable.measure(constraints.offset(vertical = -extra))
        return layout(placeable.width, constraints.constrainHeight(placeable.height + extra)) { placeable.place(0, 0) }
    }
}

/** Puts the 8 dp gap inside the bar's own room, so it opens and closes with the bar. */
@Composable
private fun Gapped(bar: @Composable () -> Unit) = Column {
    Spacer(Modifier.height(8.dp))
    bar()
}

@Composable
internal fun sourceTitle(source: SourceKind?): String = when (source) {
    SourceKind.QUALCOMM -> stringResource(R.string.modem_source_qualcomm)
    SourceKind.SHANNON -> stringResource(R.string.modem_source_shannon)
    SourceKind.MEDIATEK -> stringResource(R.string.modem_source_mediatek)
    SourceKind.UNISOC -> stringResource(R.string.modem_source_unisoc)
    SourceKind.RECORDED -> stringResource(R.string.modem_source_recorded)
    SourceKind.SCRIPT -> stringResource(R.string.modem_source_script)
    SourceKind.SHIZUKU -> stringResource(R.string.modem_source_shizuku)
    else -> stringResource(R.string.modem_source_android)
}

@Composable
private fun Notice(content: @Composable () -> Unit) {
    Box(Modifier.padding(horizontal = 12.dp).padding(top = 4.dp)) { Card(content) }
}

@Composable
private fun TopBar(
    sim: ResolvedSim?,
    /** Android alone doesn't report how many NR carriers there are. */
    source: SourceKind?,
    /** The GSM cell's broadcast info, which tells whether packet data is EDGE. */
    gsm: GsmCellInfo?,
    sims: List<ResolvedSim>,
    picked: Int,
    onSim: (Int) -> Unit,
    /** What IMS voice is registered over (VoLTE…), after the network; null leaves it out. */
    voice: String?,
    /** Served from a satellite: a satellite before the network type. */
    satellite: Boolean,
    /** With no service: when the SIM last had a serving cell. */
    noServiceSince: Long?,
    /** Held or in a log: the moment the age is measured to. Live (null), it counts up to now. */
    noServiceAt: Long?,
    /** No serving cell and none kept, so no age either. */
    unserved: Boolean,
    onOptions: () -> Unit,
    onMore: () -> Unit,
    held: String?,
    lock: LockButton?,
    modifier: Modifier = Modifier,
) {
    // Only what the bar shows is passed on; it rarely changes between readings, so the bar usually skips recomposition
    // (otherwise a tenth of the page's composition per reading).
    val title = sim?.let { modeTitle(it, source, gsm) }
    val read = sims.map { it.sim.slot }
    TitleBar(
        title?.mode, title?.aggregation, sim?.sim?.limited == true, sim?.let(::networkName), voice, satellite, remember(read) { read }, picked, onSim,
        noServiceSince, noServiceAt, unserved, onOptions, onMore, held, lock?.held, lock?.onClick, modifier,
    )
}

/** [TopBar] taking only what it shows, so it can skip recomposition. */
@Composable
private fun TitleBar(
    mode: String?,
    aggregation: String?,
    limited: Boolean,
    network: String?,
    voice: String?,
    satellite: Boolean,
    slots: List<Int>,
    picked: Int,
    onSim: (Int) -> Unit,
    noServiceSince: Long?,
    noServiceAt: Long?,
    unserved: Boolean,
    onOptions: () -> Unit,
    onMore: () -> Unit,
    held: String?,
    lockHeld: Boolean?,
    onLock: (() -> Unit)?,
    modifier: Modifier,
) {
    val colors = appColors
    Row(modifier.fillMaxWidth().padding(TitleBarPadding), verticalAlignment = Alignment.CenterVertically) {
        val plain = stringResource(R.string.modem_title)
        val text = buildAnnotatedString {
            append(mode ?: plain)
            aggregation?.let { aggregation ->
                withStyle(SpanStyle(fontSize = 18.sp, fontWeight = FontWeight(600), letterSpacing = 0.sp, color = colors.mutedForeground)) { append(" $aggregation") }
            }
        }
        val since = noServiceSince?.let { from ->
            val elapsed = if (noServiceAt != null) {
                noServiceAt - from
            } else {
                val now by produceState(System.currentTimeMillis(), from) {
                    while (true) {
                        value = System.currentTimeMillis()
                        kotlinx.coroutines.delay(1000)
                    }
                }
                now - from
            }
            stringResource(R.string.modem_last_data_ago, elapsedText(elapsed))
        }
        val line = listOfNotNull(
            held,
            since,
            // Limited service: camped on a cell without being registered on it.
            if (limited) stringResource(R.string.modem_limited_service) else null,
            network,
        )
        // Only the switch to and from no service animates; mode changes don't.
        val noService = since != null || unserved
        TitleLines(
            {
                androidx.compose.animation.AnimatedContent(
                    noService,
                    transitionSpec = {
                        val up = targetState
                        val time = androidx.compose.animation.core.tween<androidx.compose.ui.unit.IntOffset>(TITLE_TURN_MS, easing = androidx.compose.animation.core.FastOutSlowInEasing)
                        val fade = androidx.compose.animation.core.tween<Float>(TITLE_TURN_MS)
                        (androidx.compose.animation.slideInVertically(time) { if (up) it else -it } + androidx.compose.animation.fadeIn(fade)) togetherWith
                            (androidx.compose.animation.slideOutVertically(time) { if (up) -it else it } + androidx.compose.animation.fadeOut(fade))
                    },
                    // Full width, so the size doesn't follow the text and clip it mid-transition.
                    modifier = Modifier.fillMaxWidth().titleMode(),
                    contentAlignment = Alignment.CenterStart,
                    label = "no-service-title",
                ) { lost ->
                    if (lost) {
                        Text(stringResource(R.string.modem_no_service_title), style = AppType.xxl, color = colors.destructive, maxLines = 1)
                    } else {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            SatelliteMark(satellite, 21.dp)
                            Text(text, style = AppType.xxl, color = colors.foreground, maxLines = 1)
                        }
                    }
                }
            },
            { SubtitleWithVoice(line.joinToString(" · "), voice, AppType.xs, colors.mutedForeground, Modifier.titleSide()) },
            Modifier.weight(1f).then(LocalSimFade.current?.title ?: Modifier).titleGrowth(),
        )
        Row(Modifier.titleSide(), verticalAlignment = Alignment.CenterVertically) {
            SimSlotSwitch(slots, picked, onSim, Modifier.padding(end = 6.dp))
            if (lockHeld != null && onLock != null) HoldLockButton(lockHeld, onLock)
            // Sliders, since the gear is Settings in the floating bar.
            BarButton(R.drawable.ic_sliders, stringResource(R.string.modem_options), onOptions)
            BarButton(R.drawable.ic_more, stringResource(R.string.modem_more), onMore)
        }
    }
}

/** Duration of the title's switch to no service and back. */
private const val TITLE_TURN_MS = 280

/** Formats elapsed time like a stopwatch: "0:42", "12:05", "1:02:03". */
internal fun elapsedText(ms: Long): String {
    val seconds = (ms / 1000).coerceAtLeast(0)
    val h = seconds / 3600
    val m = seconds / 60 % 60
    val s = seconds % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
}

/** Greys and fades a kept reading by [amount] (0 live, 1 kept); read while drawing, so the change only redraws. */
internal fun Modifier.staleLook(amount: () -> Float): Modifier = this
    .graphicsLayer { alpha = 1f - STALE_FADE * amount() }
    .drawWithContent {
        val share = amount()
        if (share <= 0f) {
            drawContent()
            return@drawWithContent
        }
        val grey = androidx.compose.ui.graphics.Paint().apply {
            colorFilter = androidx.compose.ui.graphics.ColorFilter.colorMatrix(androidx.compose.ui.graphics.ColorMatrix().apply { setToSaturation(1f - share) })
        }
        drawIntoCanvas { canvas ->
            canvas.saveLayer(androidx.compose.ui.geometry.Rect(0f, 0f, size.width, size.height), grey)
            drawContent()
            canvas.restore()
        }
    }

/** Extra fade of a kept reading on top of the grey, and the transition's duration. */
private const val STALE_FADE = 0.28f
private const val STALE_FADE_MS = 600

internal class ModeTitle(val mode: String, val aggregation: String?)

/**
 * The known operator for the PLMN, else the carrier name, else the serving network's name by its PLMN (a log read from
 * the modem names no carrier; the table loads with the cell files, until then the digits), else "MCC / MNC".
 */
internal fun networkName(sim: ResolvedSim): String? = sim.operator?.title ?: sim.sim.carrier.ifEmpty { null }
    ?: sim.primary?.cell?.let { cell ->
        val mcc = cell.mcc
        val mnc = cell.mnc
        if (mcc == null || mnc == null) null else com.efira.app.modem.PlmnNames.ready?.network(mcc, mnc) ?: "$mcc / $mnc"
    }

/**
 * The mode and current aggregation, e.g. "LTE 3xCA". NSA counts its two cell groups separately, NR first:
 * "NR-NSA 1+3CA" is one NR and three LTE carriers. Null before the SIM is on a network.
 */
internal fun modeTitle(sim: ResolvedSim, source: SourceKind?, gsm: GsmCellInfo? = null): ModeTitle? {
    val mode = sim.sim.mode.takeIf { it != NetworkMode.NONE } ?: return null
    // Android's carrier count for the connection (LTE and NR together), used only without diagnostics.
    val told = sim.sim.carriers.takeIf { sim.sim.diag == null } ?: 0
    return when {
        sa(sim) -> {
            val nr = maxOf(carrierCount(sim, Rat.NR), told)
            // NR-DC counts its cell groups separately too: "NR-DC 1+7CA", not "NR-SA 8xCA" (e.g. Verizon: an n77 PCell
            // and seven n261 carriers in the secondary group). As NSA, no count while neither group aggregates: 1+1 is
            // dual connectivity alone.
            val scg = sim.sim.diag?.nr.orEmpty().count { it.scg }
            val mcg = (nr - scg).coerceAtLeast(1)
            if (scg > 0) ModeTitle("NR-DC", if (mcg >= 2 || scg >= 2) "$mcg+${scg}CA" else null)
            else ModeTitle("NR-SA", nr.takeIf { it >= 2 }?.let { "${it}xCA" })
        }
        nsa(sim) -> {
            val lte = carrierCount(sim, Rat.LTE).coerceAtLeast(1)
            // Splits Android's count between the sides when the LTE side is known: Android lists the LTE SCells, or
            // exactly one NR carrier remains.
            val listsLte = sim.secondary.any { it.cell.rat == Rat.LTE && it.cell.role == CellRole.SECONDARY }
            val split = (told - lte).takeIf { told > lte && (listsLte || told - lte == 1) }
            // NSA always has an NR leg, even when its cell isn't read.
            val nr = maxOf(carrierCount(sim, Rat.NR), split ?: 0).coerceAtLeast(1)
            // Android alone reports at most one NR cell beside the anchor whatever the modem aggregates (one even with
            // n78 + n28 + n1 aggregated), so "?" rather than a count it can't know.
            val nrText = if (source == SourceKind.ANDROID && nr < 2 && split == null) "?" else "$nr"
            ModeTitle("NR-NSA", if (lte >= 2 || nr >= 2) "$nrText+${lte}CA" else null)
        }
        sim.primary?.cell?.rat == Rat.LTE -> when {
            nbiotActive(sim) -> ModeTitle("NB-IoT", sim.sim.diag?.nbiot?.operationMode?.let(::shortNbiotOpMode))
            sim.sim.diag?.carriers?.any { it.ceMode != null || it.dlRepetitions != null } == true ->
                ModeTitle("LTE-M", sim.sim.diag.carriers.firstNotNullOfOrNull { it.ceMode }?.let { "CE $it" })
            else -> ModeTitle("LTE", maxOf(carrierCount(sim, Rat.LTE), told).takeIf { it >= 2 }?.let { "${it}xCA" })
        }
        mode == NetworkMode.GSM -> ModeTitle(gsmTitle(sim.sim, gsm), null)
        else -> ModeTitle(plainModeTitle(mode), null)
    }
}

private fun plainModeTitle(mode: NetworkMode): String = when (mode) {
    NetworkMode.NONE -> "—"
    NetworkMode.GSM -> "GSM"
    NetworkMode.WCDMA -> "WCDMA"
    NetworkMode.LTE, NetworkMode.LTE_CA -> "LTE"
    NetworkMode.NR_NSA -> "NR-NSA"
    NetworkMode.NR_SA -> "NR-SA"
    NetworkMode.CDMA -> "CDMA"
    NetworkMode.EVDO -> "1xEV"
}

/**
 * "EDGE" or "GPRS" while registered for packet data, else "GSM". EDGE support comes from the modem or phone, else the
 * cell's SI 13 ([broadcast]), else the current TBFs; unknown counts as EDGE, as every network still running GSM packet
 * data has it.
 */
internal fun gsmTitle(sim: com.efira.app.modem.SimRadio, broadcast: GsmCellInfo?): String {
    if (sim.packet != true) return "GSM"
    val tbfs = sim.diag?.gprs?.let { listOfNotNull(it.dlTbf, it.ulTbf) }.orEmpty()
    val egprs = sim.egprs ?: broadcast?.gprs?.egprs ?: tbfs.takeIf { it.isNotEmpty() }?.any { it.egprs }
    return if (egprs == false) "GPRS" else "EDGE"
}

private class LockButton(val held: Boolean, val onClick: () -> Unit)

@Composable
private fun BarButton(icon: Int, description: String, onClick: () -> Unit) = TitleBarButton(icon, description, onClick)

@Composable
internal fun MoreMenu(
    visible: Boolean, top: Dp, onDismiss: () -> Unit,
    /** Px left of the window's end where the menu's button row ends: the map's card in a wide window. */
    endRoom: () -> Int = { 0 },
    content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit,
) {
    val colors = appColors
    val density = LocalDensity.current
    androidx.activity.compose.BackHandler(visible, onDismiss)
    Box(Modifier.fillMaxSize()) {
        if (visible) {
            Box(Modifier.fillMaxSize().clickable(remember { androidx.compose.foundation.interaction.MutableInteractionSource() }, null, onClick = onDismiss))
        }
        androidx.compose.animation.AnimatedVisibility(
            visible,
            // Long menus (the map's layers with files) scroll above the floating bar instead of under it.
            Modifier.align(Alignment.TopEnd).offset { IntOffset(-endRoom(), 0) }.padding(top = top, end = 12.dp).windowInsetsPadding(WindowInsets.navigationBars.only(WindowInsetsSides.Bottom)).padding(bottom = 56.dp),
            enter = androidx.compose.animation.scaleIn(androidx.compose.animation.core.tween(100), initialScale = 0.95f, transformOrigin = androidx.compose.ui.graphics.TransformOrigin(1f, 0f)) +
                androidx.compose.animation.fadeIn(androidx.compose.animation.core.tween(100)) +
                androidx.compose.animation.slideInVertically(androidx.compose.animation.core.tween(100)) { with(density) { -8.dp.roundToPx() } },
            exit = androidx.compose.animation.scaleOut(androidx.compose.animation.core.tween(100), targetScale = 0.95f, transformOrigin = androidx.compose.ui.graphics.TransformOrigin(1f, 0f)) +
                androidx.compose.animation.fadeOut(androidx.compose.animation.core.tween(100)) +
                androidx.compose.animation.slideOutVertically(androidx.compose.animation.core.tween(100)) { with(density) { -8.dp.roundToPx() } },
        ) {
            com.efira.app.ui.components.GlassBox(colors.glassSheet, RoundedCornerShape(10.dp), coversWhole(), shadow = 8.dp) {
                Column(
                    Modifier.clipToBounds().menuSize().widthIn(min = 200.dp).verticalScroll(rememberScrollState()).padding(4.dp),
                    content = content,
                )
            }
        }
    }
}

@Composable
internal fun MenuRow(icon: Int, title: String, tint: Color = appColors.foreground, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().height(40.dp).pressable(onClick, shape = RoundedCornerShape(6.dp), pressedScale = 0.99f).padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        AppIcon(icon, tint = tint, size = 16.dp)
        Text(title, style = AppType.sm, color = tint, maxLines = 1)
    }
}

/** Drawn past the menu's 4 dp padding, edge to edge. */
@Composable
internal fun MenuLine() {
    val line = appColors.border
    Box(
        Modifier.padding(vertical = 4.dp).fillMaxWidth().height(1.dp).drawBehind {
            val bleed = 4.dp.toPx()
            drawLine(line, Offset(-bleed, size.height / 2), Offset(size.width + bleed, size.height / 2), size.height)
        },
    )
}

/** Without [card], just the rows (the map's glass card holds them). */
@Composable
private fun PanelCard(card: Boolean, content: @Composable () -> Unit) {
    if (!card) {
        Column(Modifier.fillMaxWidth()) { content() }
        return
    }
    val colors = appColors
    val shape = RoundedCornerShape(14.dp)
    Column(
        Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(colors.muted.copy(alpha = if (colors.isDark) PANEL_FILL_DARK else PANEL_FILL_LIGHT), shape)
            .border(1.dp, colors.border.copy(alpha = colors.border.alpha * (if (colors.isDark) 0.6f else 0.5f)), shape),
    ) { content() }
}

/** The serving cell panel. In NSA the NR leg's values come first, with the LTE anchor's TAC, cell ID and site. */
@Composable
internal fun ServingPanel(sim: ResolvedSim, primary: ResolvedCell, modifier: Modifier = Modifier, card: Boolean = true, hidable: Boolean = card) {
    val colors = appColors
    val anchor = primary.cell
    val leg = if (anchor.rat == Rat.LTE) sim.secondary.firstOrNull { it.cell.rat == Rat.NR }?.cell else null
    val cell = leg ?: anchor
    val nr = cell.rat == Rat.NR
    val nci = LocalNciShow.current
    val pci = LocalPciFormat.current
    val ids = LocalIdFormats.current
    // A double tap on the IDs hides them for screenshots (togglesHiddenIds)
    val hides = if (hidable) Modifier.togglesHiddenIds() else Modifier
    // Panel values use the foreground ink; other page values are grey (ModemInk.value).
    Box(modifier) {
        CompositionLocalProvider(LocalValueInk provides colors.foreground) {
            PanelCard(card) {
                Row(Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 10.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Cell(if (nr) "SSB-ARFCN" else channelLabel(cell.rat), cell.arfcn?.toString(), 1f, ink = LocalHighlights.current.at(HighlightPlace.PANEL).marked(null, null, channelKey(cell)))
                    Cell(idLabel(cell.rat), hideId(cell.pci?.let { pci.id(cell.rat, it) }), 0.7f, hides)
                    // NR without SS levels (Android, some modems in NSA) falls back to the CSI levels.
                    val csiPower = nr && cell.rsrp == null && cell.csiRsrp != null
                    val csiQuality = nr && cell.sinr == null && cell.csiSinr != null
                    val power = if (csiPower) cell.csiRsrp else cell.rsrp ?: cell.rssi
                    BarCell(if (csiPower) "CSI-RSRP" else if (nr) "SS-RSRP" else if (cell.rat == Rat.LTE) "RSRP" else if (cell.rat == Rat.GSM) "RxLev" else "RSCP", power, "dBm", levelOf(cell.rat), 1.3f, cell.rat)
                    // GSM C/I: the bursts' SNR, from a call's channel or else the serving cell's CCCH (Qualcomm).
                    if (cell.rat == Rat.GSM) BarCell("C/I", sim.sim.diag?.gsm?.ci, "dB", Level.C2I, 1.1f, cell.rat)
                    // WCDMA has no SINR; Ec/No instead.
                    else if (cell.rat == Rat.WCDMA) BarCell("Ec/No", cell.rsrq, "dB", Level.ECN0, 1.1f, cell.rat)
                    else BarCell(
                        if (csiQuality) "CSI-SINR" else if (nr) "SS-SINR" else "SINR", if (csiQuality) cell.csiSinr else cell.sinr, "dB", Level.SINR, 1.1f, cell.rat,
                        // "*" marks a SINR from the signal report rather than measured (no root).
                        mark = if (!csiQuality && cell.sinrReported) "*" else "",
                    )
                }
                Row(Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 8.dp, bottom = 10.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Cell("PLMN", if (anchor.mcc != null && anchor.mnc != null) "${anchor.mcc} / ${anchor.mnc}" else null, 1f)
                    Cell(
                        stringResource(R.string.modem_band),
                        if (anchor.rat == Rat.GSM) gsmBandShort(anchor.arfcn, anchor.mcc) else (leg ?: anchor).bandName?.let(::bandLabel),
                        0.7f,
                        ink = LocalHighlights.current.at(HighlightPlace.PANEL).marked(null, bandKey(leg ?: anchor)),
                    )
                    Cell(ids.areaLabel(anchor.rat), hideId(anchor.tac?.let { ids.area(anchor.rat, it) }), 1.3f, hides)
                    // A Starlink satellite's cell names the satellite and a beam of it (Satellite.starlink), in decimal.
                    val beam = com.efira.app.modem.Satellite.starlink(anchor)
                    val identity = if (beam != null) "${beam.satellite} / ${beam.beam}"
                    else anchor.cellId?.let { if (anchor.rat == Rat.NR) nci.write(it, anchor.mcc, anchor.mnc) else ids.cell(anchor.rat, it) }
                    Cell(
                        if (beam != null) "Sat / Beam" else if (anchor.rat == Rat.NR) nci.title else ids.cellLabel(anchor.rat),
                        hideId(identity),
                        1.1f,
                        hides, // Efira
                    )
                }
                primary.file?.let { file ->
                    PartLine()
                    FileStationRow(file, primary.azimuth)
                }
            }
        }
    }
}

@Composable
private fun FileStationRow(file: com.efira.app.modem.FileMatch, azimuth: Azimuth?) {
    val colors = appColors
    val open = LocalOpenFileSite.current
    Row(
        Modifier
            .fillMaxWidth()
            .then(if (open != null) Modifier.pressable({ open(file) }, shape = RectangleShape, pressedScale = 1f) else Modifier)
            .padding(horizontal = 12.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        com.efira.app.ui.files.FileMark(file.site, size = 16.dp)
        val parts = listOfNotNull(hideId(fileCellName(file)), azimuth?.let(::azimuthText))
        // One text, not two weighted ones, which would leave a gap at the row's end and push the distance inward.
        Text(
            buildAnnotatedString {
                append(hideId(file.site.name))
                if (file.ambiguous) append(" ?")
                if (parts.isNotEmpty()) withStyle(AppType.xs.toSpanStyle().copy(color = colors.mutedForeground)) { append("   " + parts.joinToString(" · ")) }
            },
            style = AppType.smSemibold, color = colors.foreground, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
        )
        distanceText(file)?.let { Text(it, style = AppType.number, color = colors.foreground) }
        if (open != null) AppIcon(R.drawable.ic_arrow_right, tint = colors.mutedForeground, size = 16.dp)
    }
}

/** The cell's own name in the file, without the site's in front of it («SITE_0001_L18» of SITE_0001 is «L18»); none if it is the site's. */
private fun fileCellName(file: com.efira.app.modem.FileMatch): String? {
    val name = file.cell.name
    val site = file.site.name
    val own = if (name.length > site.length && name.startsWith(site) && !name[site.length].isLetterOrDigit()) name.substring(site.length).trimStart { !it.isLetterOrDigit() } else name
    return own.takeIf { it.isNotEmpty() && it != site }
}

/** Opens a file-named cell's site on the modem map; provided by MainScreen. */
internal val LocalOpenFileSite = androidx.compose.runtime.staticCompositionLocalOf<((com.efira.app.modem.FileMatch) -> Unit)?> { null }

@Composable
private fun CellsPage(
    sim: ResolvedSim, locked: List<CellLock>, nrLocked: List<CellLock>, nrLockable: Boolean, lteLockable: Boolean,
    /** What the SIM is held to, for its GSM and 3G locks. */
    older: com.efira.app.modem.Forcing?,
    /** A long-pressed row: its cell, bounds and whether it can be locked here. */
    onLock: ((Rat, RadioCell, Rect, Boolean) -> Unit)?,
    /** The GSM cell's broadcast info (radio link timeout). */
    gsm: GsmCellInfo? = null,
    /** 3G RRC info (state, the cell's uplink interference). */
    umts: com.efira.app.modem.UmtsCellInfo? = null,
) {
    val colors = appColors
    val primary = sim.primary
    val cell = primary?.cell
    val leg = if (cell?.rat == Rat.LTE) sim.secondary.firstOrNull { it.cell.rat == Rat.NR }?.cell else null
    val headless = LocalCellsHead.current == CellsHead.OFF
    when {
        cell == null || headless -> Unit
        leg != null -> NrLegHead(sim, leg, cell)
        // SA: the same head, for the serving cell itself.
        cell.rat == Rat.NR -> NrLegHead(sim, cell, cell)
        cell.rat == Rat.LTE -> LteHead(sim, cell)
        cell.rat == Rat.GSM -> GsmHead(sim, cell, gsm)
        cell.rat == Rat.WCDMA -> WcdmaHead(sim, cell, umts)
        cell.rat == Rat.CDMA -> CdmaHead(sim, cell)
        cell.rat == Rat.EVDO -> EvdoHead(sim, cell)
        else -> Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            val band = cell.bandName
            val frequency = band?.let { bandFrequency(it) }
            Cell(stringResource(R.string.modem_frequency), frequency?.let { stringResource(R.string.modem_mhz, it) }, 1f)
            Cell(stringResource(R.string.modem_bandwidth), cell.bandwidthKhz?.let { stringResource(R.string.modem_mhz, mhz(it)) }, 0.7f)
            BarCell("RSRQ", cell.rsrq, "dB", if (cell.rat == Rat.WCDMA) Level.ECN0 else Level.RSRQ, 1.3f)
            Cell("RSSI", cell.rssi?.let { stringResource(R.string.modem_dbm, level(it)) }, 1.1f)
        }
    }

    val all = listOfNotNull(primary) + sim.secondary + sim.neighbours
    // Each table is capped by the options: serving cells first, then the strongest neighbours.
    val most = LocalTableRows.current
    // Whether something sits above a table's heading: the head for the first table, the previous table after.
    var under = cell != null && !headless
    for (rat in listOf(Rat.NR, Rat.LTE, Rat.WCDMA, Rat.EVDO, Rat.CDMA, Rat.GSM)) {
        val rows = fewest(all.filter { it.cell.rat == rat }, most.of(rat, standalone = cell?.rat == Rat.NR))
        if (rows.isEmpty()) continue
        PageHeading("${rat.label} Cell Table", under)
        under = true
        // LTE cells can be locked here, NR cells where the modem supports it. GSM: C1 and C2 by ARFCN as the modem
        // computed them (Qualcomm).
        val c1c2 = if (rat == Rat.GSM) sim.sim.diag?.gsm?.reselection.orEmpty().associate { it.arfcn to (it.c1 to it.c2) } else emptyMap()
        // GSM and 3G cells where the modem locks them; one whose lock doesn't take the SIM to that technology, only while
        // it is there.
        val lockable = when (rat) {
            Rat.LTE -> lteLockable
            Rat.NR -> nrLockable
            else -> older?.cells(rat) != null && (older.older.narrows || cell?.rat == rat)
        }
        val held = when (rat) {
            Rat.LTE -> locked
            Rat.NR -> nrLocked
            else -> older?.cells(rat).orEmpty()
        }
        // NR-DC's PSCell as named by RRC (withPscell).
        val pscell = if (rat == Rat.NR) sim.sim.diag?.nr?.firstOrNull { it.pscell }?.let { CellLock(it.arfcn.toInt(), it.pci) } else null
        val press = onLock?.takeIf { rat == Rat.LTE || rat == Rat.NR || lockable }?.let { menu -> { cell: RadioCell, bounds: Rect -> menu(rat, cell, bounds, lockable) } }
        CellTable(rat, rows, held, press, c1c2, pscell)
        if (rat == Rat.GSM) sim.sim.diag?.gsm?.channels?.takeIf { it.isNotEmpty() }?.let { GsmChannelsTable(it, cell?.mcc) }
        if (rat == Rat.GSM) sim.sim.diag?.gsm?.frequencies?.takeIf { it.size > 1 }?.let { GsmFrequencyTable(it, cell?.mcc) }
    }
    if (sim.neighbours.isEmpty()) {
        Text(stringResource(R.string.modem_no_neighbours_text), style = AppType.xs, color = colors.mutedForeground, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth().padding(top = 10.dp))
    } else if (sim.neighbours.any { it.file?.ambiguous == true }) {
        Text(stringResource(R.string.modem_ambiguous_note), style = AppType.xs, color = colors.mutedForeground, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth().padding(top = 10.dp))
    }
    if (all.any { it.cell.sinrReported && it.cell.sinr != null }) {
        Text(stringResource(R.string.modem_sinr_reported_note), style = AppType.xs, color = colors.mutedForeground, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth().padding(top = 6.dp))
    }
}

@Composable
private fun LteHead(sim: ResolvedSim, cell: RadioCell) {
    val primary = sim.primary
    val first = sim.sim.diag?.let { diag -> diag.caCarriers.ifEmpty { diag.carriers.filter { it.slot == 0 } } }?.firstOrNull()
    val name = cell.bandName
    // A highlighted band in its colour; its note stays quiet.
    val marked = SpanStyle(color = LocalHighlights.current.at(HighlightPlace.PANEL).marked(null, bandKey(cell)) ?: Color.Unspecified)
    val quiet = SpanStyle(fontSize = 13.sp, fontWeight = FontWeight(500), color = appColors.mutedForeground)
    val far = cell.timingAdvanceMetres(LocalTaStepM.current)?.let { "≈ " + distanceText(it) }
    val unknown = SpanStyle(color = appColors.mutedForeground)
    val head = LteHeadValues(
        cell = cell,
        // Diagnostics may cover a SIM without a carrier: an idle SIM next to the data SIM (Qualcomm DSDS).
        modem = sim.sim.diag?.ratesMeasured == true,
        first = first,
        power = sim.sim.diag?.totals?.lteTxPower,
        powered = LocalShownRows.current.of(sim).let { !it.all && it.shows("head TxPower", sim.sim.diag?.totals?.lteTxPower != null) },
        band = name?.let {
            buildAnnotatedString {
                withStyle(marked) { append(bandLabel(it)) }
                bandNote(it, cell, sim)?.let { note -> withStyle(quiet) { append(" $note") } }
            }
        },
        // Dashes hold the line while the modem reports none, so the lines below don't shift.
        antennas = if (sim.sim.diag == null) null else first?.let(::antennaPair)?.let(::AnnotatedString) ?: AnnotatedString(NO_ANTENNAS, unknown).takeIf { sim.sim.diag.ratesMeasured },
        frequency = cell.arfcn?.let(::lteDownlinkMhz)?.let { "${mhzTenths(it)} MHz" },
        width = cell.bandwidthKhz?.let { stringResource(R.string.modem_mhz, mhz(it)) },
        ta = cell.timingAdvance?.let { step ->
            buildAnnotatedString {
                append(step.toString())
                far?.let { withStyle(quiet) { append("  $it") } }
            }
        },
        toStation = primary?.file?.let { distanceText(it) },
    )
    when (LocalCellsHead.current) {
        CellsHead.CENTRED -> LteHeadLines(head, wide = false)
        CellsHead.WIDE -> LteHeadLines(head, wide = true)
        CellsHead.TILES -> LteHeadTiles(head)
        CellsHead.COMPACT -> LteHeadCompact(head)
        CellsHead.OFF -> Unit
    }
}

/** The LTE head's values, shared by all layouts. */
private class LteHeadValues(
    val cell: RadioCell,
    /** True with modem diagnostics; their lines then show, with dashes for missing values. */
    val modem: Boolean,
    val first: com.efira.app.modem.qc.DiagCarrier?,
    /** The phone's transmit power, dBm, from a source that names no channel for it; [powered]: its line shows. */
    val power: Double?,
    val powered: Boolean,
    val band: AnnotatedString?,
    /** Null without modem diagnostics, the only source for them. */
    val antennas: AnnotatedString?,
    val frequency: String?,
    val width: String?,
    val ta: AnnotatedString?,
    val toStation: String?,
)

/**
 * [wide]: full width, names in the left 45 %, values and bars to the card's edge. Otherwise a centred block: names as
 * wide as the widest, a gap, bars taking [HEAD_VALUES_SHARE] of the line. On long lines (page scaled down) neither
 * grows: bars stay within [BAR_LIMIT], the wide block within [WIDE_HEAD].
 */
@Composable
private fun LteHeadLines(head: LteHeadValues, wide: Boolean) {
    val cell = head.cell
    val first = head.first
    val lines = buildList {
        add(HeadRow("LTE Band") { HeadText(head.band) })
        head.antennas?.let { add(HeadRow("eNB Tx/Dev. Rx") { _ -> HeadText(it) }) }
        add(HeadRow("EARFCN/Freq DL") { HeadText(cell.arfcn?.let { channel -> AnnotatedString(listOfNotNull(channel.toString(), head.frequency).joinToString(" / ")) }) })
        add(HeadRow(stringResource(R.string.modem_bandwidth)) { HeadText(head.width?.let(::AnnotatedString)) })
        add(HeadRow("Carrier RSSI") { LevelBar(Level.RSSI, cell.rssi, cell.rssi?.let { "${level(it)} dBm" }, HeadBar) })
        add(HeadRow("RSRQ") { LevelBar(Level.RSRQ, cell.rsrq, cell.rsrq?.let { "${level(it)} dB" }, HeadBar) })
        if (head.modem) {
            add(HeadRow("PUSCH / PUCCH", 2) { column ->
                val power = if (column == 0) first?.ulPower else first?.ulPucch
                LevelBar(Level.TX_POWER, power, power?.let { "${trim(it)} dBm" }, HeadBar)
            })
            add(HeadRow("PDSCH BLER") { LevelBar(Level.BLER, first?.bler, first?.bler?.let { "${trim(it)} %" }, HeadBar) })
        }
        if (head.powered) add(HeadRow("TxPower") { LevelBar(Level.TX_POWER, head.power, head.power?.let { "${trim(it)} dBm" }, HeadBar) })
        add(HeadRow("Timing Advance") { HeadText(head.ta) })
        head.toStation?.let { add(HeadRow(stringResource(R.string.modem_to_station)) { _ -> HeadText(AnnotatedString(it)) }) }
    }
    HeadLines(lines, wide)
}

/** Lays out a head's lines, [wide] or as a centred block (see [LteHeadLines]). */
@Composable
private fun HeadLines(lines: List<HeadRow>, wide: Boolean) {
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val names = lines.map { it.label }
    val widest = remember(names, density) { with(density) { (names.maxOf { measurer.measure(it, AppType.xs).size.width } + 2).toDp() } }
    Card {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            // Minus the lines' own horizontal padding.
            val line = maxWidth - 24.dp
            val gap = if (wide) 6.dp else HEAD_GAP
            val block = minOf(line, WIDE_HEAD)
            val nameWidth = if (wide) (block - gap) * WIDE_NAMES_SHARE else widest
            val values = if (wide) block - gap - nameWidth else minOf(line * HEAD_VALUES_SHARE, line - widest - gap, BAR_LIMIT)
            val left = ((line - nameWidth - gap - values) / 2).coerceAtLeast(0.dp)
            Column(Modifier.padding(vertical = 4.dp)) {
                for (row in lines) {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        Spacer(Modifier.width(left))
                        Text(row.label, style = AppType.xs, color = appColors.mutedForeground, textAlign = TextAlign.End, maxLines = 1, modifier = Modifier.width(nameWidth))
                        Spacer(Modifier.width(gap))
                        Row(Modifier.width(values), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            for (column in 0 until row.columns) Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) { row.cell(column) }
                        }
                    }
                }
            }
        }
    }
}

/** The WCDMA head. UL interference comes from SIB 7; SIR and BLER from the modem, only in a connection. */
@Composable
private fun WcdmaHead(sim: ResolvedSim, cell: RadioCell, umts: com.efira.app.modem.UmtsCellInfo?) {
    val wcdma = sim.sim.diag?.wcdma
    val power = wcdma?.txPower
    val rssi = cell.rssi ?: wcdma?.rssi
    val uplink = wcdma?.cell?.ulUarfcn ?: cell.arfcn?.let { com.efira.app.modem.qc.wcdmaUplinkForDownlink(it) }
    val lines = listOf(
        HeadRow("3GPP Band") { HeadText(cell.bandName?.let { AnnotatedString(bandLabel(it)) }) },
        HeadRow("RRC State") { HeadText((wcdma?.rrcState ?: umts?.rrcState)?.let(::AnnotatedString)) },
        HeadRow("UARFCN DL/UL", 2) { column -> HeadText((if (column == 0) cell.arfcn else uplink)?.let { AnnotatedString(it.toString()) }) },
        HeadRow("Carrier RSSI") { LevelBar(Level.RSSI, rssi, rssi?.let { "${level(it)} dBm" }, HeadBar, Rat.WCDMA) },
        HeadRow("UE TxPower") { LevelBar(Level.TX_POWER, power, power?.let { "${level(it)} dBm" }, HeadBar, Rat.WCDMA) },
        HeadRow("UL Interference") { HeadText(umts?.ulInterference?.let { AnnotatedString("$it dBm".replace('-', '−')) }) },
        HeadRow("Uu SIR") { HeadText(wcdma?.sir?.let { AnnotatedString("${trim(it)} dB") }) },
        HeadRow("TrCH BLER") { LevelBar(Level.BLER, wcdma?.bler, wcdma?.bler?.let { "${trim(it)} %" }, HeadBar, Rat.WCDMA) },
    )
    HeadLines(lines, wide = LocalCellsHead.current == CellsHead.WIDE)
}

/**
 * The GSM head. Tx power is the network-ordered level in a call, the phone's own in GPRS. RxLev and RxQual Full/Sub
 * cover the whole multiframe and the always-sent frames; RLT is the counter against the cell's limit.
 */
@Composable
private fun GsmHead(sim: ResolvedSim, cell: RadioCell, broadcast: GsmCellInfo?) {
    val dedicated = sim.sim.diag?.gsm?.dedicated
    val gprs = sim.sim.diag?.gprs
    val gsm = sim.sim.diag?.gsm
    val power = dedicated?.txLevel?.let { com.efira.app.modem.gsmPowerDbm(it, dedicated.arfcn ?: cell.arfcn, cell.mcc) } ?: gprs?.txDbm ?: gsm?.txDbm
    // The modem's own, else the one the network gave when assigning the transfer's channel on this cell.
    val advance = dedicated?.timingAdvance ?: gprs?.timingAdvance ?: gsm?.timingAdvance
        ?: broadcast?.link?.takeIf { it.advanceArfcn == null || it.advanceArfcn == cell.arfcn }?.timingAdvance
    val limit = cell.cellId?.toInt()?.let { broadcast?.cells?.get(it) }?.radioLinkTimeout
    val frequency = gsmDownlinkMhz(cell.arfcn, cell.mcc)?.let { "${mhzTenths(it)} MHz" }
    fun number(value: Int?) = value?.let { AnnotatedString(it.toString()) }
    val lines = listOf(
        HeadRow("Band Class") { HeadText(com.efira.app.modem.gsmBand(cell.arfcn, cell.mcc)?.let(::AnnotatedString)) },
        HeadRow("ARFCN/Freq DL") { HeadText(cell.arfcn?.let { channel -> AnnotatedString(listOfNotNull(channel.toString(), frequency).joinToString(" / ")) }) },
        HeadRow("MS TxPower") { LevelBar(Level.GSM_TX_POWER, power?.toDouble(), power?.let { "$it dBm" }, HeadBar, Rat.GSM) },
        HeadRow("Timing Advance") { HeadText(number(advance)) },
        HeadRow("RxLev Full/Sub", 2) { column ->
            val dbm = (if (column == 0) dedicated?.rxLevFull else dedicated?.rxLevSub)?.let { it - 110.0 }
            LevelBar(levelOf(Rat.GSM), dbm, dbm?.let { "${level(it)} dBm" }, HeadBar, Rat.GSM)
        },
        HeadRow("RxQual Full/Sub", 2) { column ->
            val quality = if (column == 0) dedicated?.rxQualFull else dedicated?.rxQualSub
            LevelBar(Level.RXQUAL, quality?.toDouble(), quality?.toString(), HeadBar, Rat.GSM)
        },
        HeadRow("RLT Current/Max", 2) { column -> HeadText(number(if (column == 0) dedicated?.radioLinkCounter else limit)) },
    )
    HeadLines(lines, wide = LocalCellsHead.current == CellsHead.WIDE)
}

@Composable
private fun CdmaHead(sim: ResolvedSim, cell: RadioCell) {
    val cdma = sim.sim.diag?.cdma
    val band = cdma?.band ?: cell.band
    val ch = cdma?.channel ?: cell.arfcn
    val freq = if (band != null && ch != null) com.efira.app.modem.qc.cdmaDownlinkMhz(band, ch)?.let { "${mhzTenths(it)} MHz" } else null
    val rssi = cdma?.rssi ?: cell.rssi
    val ecio = cdma?.ecio ?: cell.rsrq
    val lines = listOf(
        HeadRow("Band Class") { HeadText(band?.let { b -> AnnotatedString(listOfNotNull("BC$b", com.efira.app.modem.qc.cdmaBandFrequency(b)).joinToString(" · ")) }) },
        HeadRow("Ch / Freq DL") { HeadText(ch?.let { AnnotatedString(listOfNotNull(it.toString(), freq).joinToString(" / ")) }) },
        HeadRow("Searcher State") { HeadText(cdma?.state?.let(::AnnotatedString)) },
        HeadRow("Carrier RSSI") { LevelBar(Level.RSSI, rssi, rssi?.let { "${level(it)} dBm" }, HeadBar, Rat.CDMA) },
        HeadRow("Ec/Io") { LevelBar(Level.ECN0, ecio, ecio?.let { "${level(it)} dB" }, HeadBar, Rat.CDMA) },
        HeadRow("UE TxPower") { LevelBar(Level.TX_POWER, cdma?.txPower, cdma?.txPower?.let { "${level(it)} dBm" }, HeadBar, Rat.CDMA) },
        HeadRow("Forward FER") { LevelBar(Level.BLER, cdma?.fer, cdma?.fer?.let { "${trim(it)} %" }, HeadBar, Rat.CDMA) },
    )
    HeadLines(lines, wide = LocalCellsHead.current == CellsHead.WIDE)
}

@Composable
private fun EvdoHead(sim: ResolvedSim, cell: RadioCell) {
    val evdo = sim.sim.diag?.evdo
    val band = evdo?.band ?: cell.band
    val ch = evdo?.channel ?: cell.arfcn
    val freq = if (band != null && ch != null) com.efira.app.modem.qc.cdmaDownlinkMhz(band, ch)?.let { "${mhzTenths(it)} MHz" } else null
    val rssi = evdo?.rssi ?: cell.rssi
    val ecio = evdo?.ecio ?: cell.rsrq
    val sinr = evdo?.sinr ?: cell.sinr
    val lines = listOf(
        HeadRow("Band Class") { HeadText(band?.let { b -> AnnotatedString(listOfNotNull("BC$b", com.efira.app.modem.qc.cdmaBandFrequency(b)).joinToString(" · ")) }) },
        HeadRow("Ch / Freq DL") { HeadText(ch?.let { AnnotatedString(listOfNotNull(it.toString(), freq).joinToString(" / ")) }) },
        HeadRow("AT / Session") { HeadText(listOfNotNull(evdo?.state, evdo?.sessionState).takeIf { it.isNotEmpty() }?.joinToString(" · ")?.let(::AnnotatedString)) },
        HeadRow("Carrier RSSI") { LevelBar(Level.RSSI, rssi, rssi?.let { "${level(it)} dBm" }, HeadBar, Rat.EVDO) },
        HeadRow("Ec/Io") { LevelBar(Level.ECN0, ecio, ecio?.let { "${level(it)} dB" }, HeadBar, Rat.EVDO) },
        HeadRow("SINR") { LevelBar(Level.SINR, sinr, sinr?.let { "${level(it)} dB" }, HeadBar, Rat.EVDO) },
        HeadRow("DRC / PER", 2) { col ->
            if (col == 0) HeadText(evdo?.drc?.let { AnnotatedString("DRC $it") })
            else LevelBar(Level.BLER, evdo?.per, evdo?.per?.let { "${trim(it)} %" }, HeadBar, Rat.EVDO)
        },
        HeadRow("UE TxPower") { LevelBar(Level.TX_POWER, evdo?.txPower, evdo?.txPower?.let { "${level(it)} dBm" }, HeadBar, Rat.EVDO) },
    )
    HeadLines(lines, wide = LocalCellsHead.current == CellsHead.WIDE)
}

/** A head line: its name and its cells (two for paired values). */
private class HeadRow(val label: String, val columns: Int = 1, val cell: @Composable (Int) -> Unit)

@Composable
private fun HeadText(text: AnnotatedString?) {
    Text(
        text ?: AnnotatedString("–"), style = TableNumber, color = if (text != null) ModemInk.value else appColors.mutedForeground,
        textAlign = TextAlign.Center, maxLines = 1, modifier = Modifier.fillMaxWidth().height(22.dp),
    )
}

@Composable
private fun LteHeadTiles(head: LteHeadValues) {
    val cell = head.cell
    val first = head.first
    @Composable
    fun RowScope.Rich(label: String, text: AnnotatedString?, weight: Float) =
        Cell(label, text?.text, weight) { if (text != null) Text(text, style = TableNumber, color = ModemInk.value, maxLines = 1) else Dash() }
    @Composable
    fun Tiles(content: @Composable RowScope.() -> Unit) =
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), content = content)
    Card {
        Column(Modifier.padding(vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Tiles {
                Rich("LTE Band", head.band, 1f)
                Cell("EARFCN", cell.arfcn?.toString(), 0.8f, ink = LocalHighlights.current.at(HighlightPlace.PANEL).marked(null, null, channelKey(cell)))
                Cell("Freq DL", head.frequency, 1.2f)
                Cell(stringResource(R.string.modem_bandwidth), head.width, 0.9f)
            }
            Tiles {
                BarCell("Carrier RSSI", cell.rssi, "dBm", Level.RSSI, 1f)
                BarCell("RSRQ", cell.rsrq, "dB", Level.RSRQ, 1f)
                if (head.modem) BarCell("PDSCH BLER", first?.bler, "%", Level.BLER, 1f) else Rich("Timing Advance", head.ta, 1f)
            }
            if (head.modem) {
                Tiles {
                    BarCell("PUSCH Tx", first?.ulPower, "dBm", Level.TX_POWER, 1f)
                    BarCell("PUCCH Tx", first?.ulPucch, "dBm", Level.TX_POWER, 1f)
                    Rich("Timing Advance", head.ta, 1f)
                }
            }
            val rest = listOf(head.powered, head.antennas != null, head.toStation != null).count { it }
            if (rest > 0) {
                Tiles {
                    if (head.powered) BarCell("TxPower", head.power, "dBm", Level.TX_POWER, 1f)
                    head.antennas?.let { Rich("eNB Tx/Dev. Rx", it, 1f) }
                    head.toStation?.let { Cell(stringResource(R.string.modem_to_station), it, 1f) }
                    if (rest < 3) Spacer(Modifier.weight(3f - rest))
                }
            }
        }
    }
}

@Composable
private fun LteHeadCompact(head: LteHeadValues) {
    val cell = head.cell
    val first = head.first
    val colors = appColors
    val dot = SpanStyle(color = colors.mutedForeground)
    val summary = buildAnnotatedString {
        var any = false
        fun part(add: () -> Unit) {
            if (any) withStyle(dot) { append("  ·  ") }
            add()
            any = true
        }
        head.band?.let { part { append(it) } }
        (head.frequency ?: cell.arfcn?.toString())?.let { part { append(it) } }
        head.width?.let { part { append(it) } }
        head.antennas?.let { part { append(it) } }
    }
    @Composable
    fun RowScope.Named(name: String, level: Level, value: Double?, text: String?) =
        LevelBar(level, value, "$name ${text ?: "–"}", Modifier.weight(1f).barLimit(), Rat.LTE)
    @Composable
    fun RowScope.Ta() = Text(
        buildAnnotatedString {
            withStyle(SpanStyle(color = colors.mutedForeground, fontWeight = FontWeight(500))) { append("TA ") }
            append(head.ta ?: AnnotatedString("–"))
        },
        style = TableNumber.copy(fontSize = 14.sp), color = ModemInk.value, textAlign = TextAlign.Center, maxLines = 1, modifier = Modifier.weight(1f),
    )
    Card {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(summary, style = TableNumber.copy(fontSize = 14.sp), color = ModemInk.value, textAlign = TextAlign.Center, maxLines = 1, modifier = Modifier.fillMaxWidth())
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                Named("RSSI", Level.RSSI, cell.rssi, cell.rssi?.let(::level))
                Named("RSRQ", Level.RSRQ, cell.rsrq, cell.rsrq?.let(::level))
                when {
                    head.modem -> Named("BLER", Level.BLER, first?.bler, first?.bler?.let { "${trim(it)} %" })
                    head.powered -> Named("TxPower", Level.TX_POWER, head.power, head.power?.let(::trim))
                    else -> Ta()
                }
            }
            if (head.modem || head.powered) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (head.modem) {
                        Named("PUSCH", Level.TX_POWER, first?.ulPower, first?.ulPower?.let(::trim))
                        Named("PUCCH", Level.TX_POWER, first?.ulPucch, first?.ulPucch?.let(::trim))
                    }
                    Ta()
                }
            }
        }
    }
}

/** The NR head: the NR leg's in NSA, the serving cell's in SA. */
@Composable
private fun NrLegHead(sim: ResolvedSim, leg: RadioCell, anchor: RadioCell) {
    val carrier = sim.sim.diag?.nr?.let { legs -> legs.firstOrNull { it.pcell != false } ?: legs.firstOrNull() }
    // The BWP comes from the modem or its RRC; Android alone has none, so the row keeps four columns, or five matching
    // the weights below. The frequency ("3749,76 MHz", ~90 dp in ~80) overflows into the gaps at full size instead of
    // shrinking; its neighbours are short.
    val modem = sim.sim.diag?.ratesMeasured == true
    val frequency = leg.arfcn?.let(::nrArfcnMhz)?.let { String.format(java.util.Locale.US, "%.2f MHz", it).replace('.', ',') }
    // The note is in em (13 sp of the value's 15), so it shrinks with the band in a narrow column.
    val quiet = SpanStyle(fontSize = 0.87.em, fontWeight = FontWeight(500), color = appColors.mutedForeground)
    val band = leg.bandName?.let { name ->
        buildAnnotatedString {
            append(bandLabel(name))
            bandNote(name, leg, sim)?.let { note -> withStyle(quiet) { append(" $note") } }
        }
    }
    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Cell(stringResource(R.string.modem_band), null, if (modem) 1f else 0.8f, content = band?.let { text ->
            { FitText(text, TableNumber, LocalHighlights.current.at(HighlightPlace.PANEL).marked(LocalValueInk.current, bandKey(leg)) ?: ModemInk.value) }
        })
        if (modem) {
            Cell("Freq.", null, 1f, content = frequency?.let { text ->
                {
                    Text(
                        text, style = TableNumber, color = LocalValueInk.current ?: ModemInk.value, maxLines = 1, softWrap = false,
                        modifier = Modifier.wrapContentWidth(unbounded = true),
                    )
                }
            })
        } else {
            Cell("Freq.", frequency, 1.3f)
        }
        Cell("CBW", (carrier?.bandwidthMhz ?: leg.bandwidthKhz?.div(1000))?.let { "$it MHz" }, if (modem) 1f else 0.9f)
        Cell("GSCN", leg.arfcn?.let(::nrGscn)?.toString(), if (modem) 0.5f else 0.8f)
        if (modem) Cell("BWP-ID", carrier?.bwp?.toString(), 0.6f)
    }
    // The NR PCell's own TA (from its last random access), not the LTE anchor's. Without root it is Android's, in µs
    // rather than the modem's steps, and labelled so.
    val ta = (sim.sim.diag?.nrTimingAdvance ?: anchor.takeIf { it.rat == Rat.NR }?.timingAdvance)?.toString()
        ?: leg.timingAdvanceUs?.let { "$it µs" }
    // Android alone never gives transmit powers, BLER or ports, and a text screen only some of them: no empty boxes for
    // the rest; just the TA if there is one.
    val diag = sim.sim.diag
    val rows = LocalShownRows.current.of(sim)
    val power = diag?.totals?.nrTxPower
    val pucch = diag != null && rows.shows("leg PUCCH", carrier?.ulPucch != null)
    val pusch = diag != null && rows.shows("leg PUSCH", carrier?.ulPower != null)
    val powered = diag != null && !rows.all && rows.shows("leg TxPower", power != null)
    val errors = diag != null && rows.shows("leg BLER", carrier?.bler != null)
    if (!pucch && !pusch && !powered && !errors && ta == null) return
    Row(Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (pucch) BarCell("PUCCH Tx", carrier?.ulPucch, "dBm", Level.TX_POWER, 1f, Rat.NR)
        if (pusch) BarCell("PUSCH Tx", carrier?.ulPower, "dBm", Level.TX_POWER, 1f, Rat.NR)
        if (powered) BarCell("TxPower", power, "dBm", Level.TX_POWER, 1f, Rat.NR)
        if (errors) BarCell("BLER", carrier?.bler, "%", Level.BLER, 1f, Rat.NR)
        Cell("TA", ta, 0.5f)
        if (diag?.ratesMeasured == true) Cell("Ports", carrier?.csiPorts?.toString(), 0.6f)
    }
}

/** A centred page heading; [under] gives it the gap used below other content. */
@Composable
internal fun PageHeading(text: String, under: Boolean = false) {
    Text(text, style = AppType.lg, color = ModemInk.value, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth().padding(top = if (under) 12.dp else 6.dp, bottom = 6.dp))
}

@OptIn(ExperimentalFoundationApi::class)
/** The command that locks a long-pressed GSM or 3G cell, to [code] or (null) its whole channel. */
private fun olderLock(menu: LockMenu, forcing: com.efira.app.modem.Forcing?, sim: ResolvedSim?, code: Int?): ForcingCommand.LockCellOf =
    ForcingCommand.LockCellOf(menu.rat, menu.cell.earfcn, code, pcs1900 = menu.rat == Rat.GSM && forcing != null && pcs1900(forcing, sim, menu.cell.earfcn), stay = forcing?.wcdmaStay == true)

/** The whole identity of a GSM [cell]; its network, when the cell doesn't say, is the [serving] one's. Null while unknown. */
private fun gsmIdentity(cell: RadioCell, serving: RadioCell?): com.efira.app.modem.GsmCellId? =
    com.efira.app.modem.GsmCellId.of(cell.arfcn, cell.pci, cell.tac, cell.cellId, cell.mcc ?: serving?.mcc, cell.mnc ?: serving?.mnc)

@Composable
private fun CellTable(
    rat: Rat, rows: List<ResolvedCell>, locked: List<CellLock>, onLock: ((RadioCell, Rect) -> Unit)?,
    c1c2: Map<Int, Pair<Int, Int>> = emptyMap(),
    pscell: CellLock? = null,
) {
    val colors = appColors
    val openFile = LocalOpenFileSite.current
    // Rows with only a long press pass taps on to the page.
    val pageTap = LocalPageTap.current
    // LTE: RSRP and RSRQ, plus SINR where measured (always for the serving cell, sometimes a neighbour). NR: RSRP, RSRQ
    // where known, SINR. WCDMA: Ec/No beside RSCP where available.
    val withRsrq = rat == Rat.LTE || ((rat == Rat.NR || rat == Rat.WCDMA || rat == Rat.CDMA || rat == Rat.EVDO) && rows.any { it.cell.rsrq != null })
    val withSinr = (rat == Rat.LTE || rat == Rat.NR || rat == Rat.EVDO) && rows.any { it.cell.sinr != null }
    val bars = 1 + (if (withRsrq) 1 else 0) + (if (withSinr) 1 else 0)
    val nr = rat == Rat.NR
    val withBeam = nr && rows.any { it.cell.beam != null }
    // Only carriers in use have a width. LTE's two-digit band leaves room for the column; in NR the bars give some up.
    val withWidth = (rat == Rat.LTE || nr) && rows.any { it.cell.bandwidthKhz != null }
    val tight = nr && withWidth
    val levelWeight = if (bars == 3) (if (tight) TIGHT_LEVEL_WEIGHT else NARROW_LEVEL_WEIGHT) else (if (tight) NARROW_LEVEL_WEIGHT else LEVEL_WEIGHT)
    val sinrWeight = if (bars == 3) (if (tight) TIGHT_SINR_WEIGHT else SINR_WEIGHT) else levelWeight
    // "494 / 2" needs more room than "494"; an NR PCI may have four digits ("1007 / 2").
    val pci = LocalPciFormat.current
    val idWeight = if (pci.pair && (rat == Rat.LTE || nr)) (if (nr) NR_PAIR_ID_WEIGHT else PAIR_ID_WEIGHT) else ID_WEIGHT
    val bandWeight = if (nr) NR_BAND_WEIGHT else if (withWidth) TIGHT_BAND_WEIGHT else BAND_WEIGHT
    val widthWeight = if (nr) NR_WIDTH_WEIGHT else WIDTH_WEIGHT
    val dense = LocalTableRows.current.dense
    val highlights = LocalHighlights.current.at(HighlightPlace.CELLS)
    // Cells in use on the theme's grey (#EEF3F6 on the light card).
    val shade = if (LocalTableRows.current.shade) (if (colors.isDark) colors.foreground.copy(alpha = SHADE_DARK) else colors.muted) else null
    // The switch fades the tiles; which rows have one follows the readings at once, like their values.
    val beamsOn by androidx.compose.animation.core.animateFloatAsState(if (LocalTableRows.current.beams) 1f else 0f, tween(BEAMS_FADE_MS), label = "same cell")
    val linked = if (beamsOn > 0f) beamsInUse(rows) else emptySet()
    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Spacer(Modifier.width(ROLE_WIDTH))
        Head(if (nr && dense) channelLabel(rat) else stringResource(R.string.modem_band), bandWeight)
        if (withWidth) Head("BW", widthWeight)
        if (!nr) Head(channelLabel(rat), CHANNEL_WEIGHT)
        Head(idLabel(rat), idWeight)
        if (withBeam) Head("Beam", BEAM_WEIGHT)
        Head(
            when (rat) {
                Rat.WCDMA -> "RSCP"
                Rat.GSM -> "RxLev"
                Rat.CDMA, Rat.EVDO -> "RSSI"
                else -> "RSRP"
            },
            levelWeight,
        )
        if (withRsrq) Head(if (rat == Rat.WCDMA) "Ec/No" else if (rat == Rat.CDMA || rat == Rat.EVDO) "Ec/Io" else "RSRQ", levelWeight)
        if (withSinr) Head("SINR", sinrWeight)
        if (c1c2.isNotEmpty()) {
            Head("C1", C_WEIGHT)
            Head("C2", C_WEIGHT)
        }
    }
    // The town the phone is in, as near as the table can tell: the nearest file site's. The others say theirs.
    val town = rows.mapNotNull { it.file }.filter { it.distanceM != null && it.site.address?.let(::townOf) != null }.minByOrNull { it.distanceM!! }?.site?.address?.let(::townOf)
    // In NSA the NR table has no serving cell of its own, so its first carrier (the NR leg) is its P.
    var primaryShown = rows.any { it.cell.role == CellRole.PRIMARY }
    Card {
        var carrier = 0
        rows.forEachIndexed { index, resolved ->
            if (index > 0 && !dense) PartLine()
            val cell = resolved.cell
            val role = when (cell.role) {
                CellRole.PRIMARY -> "P"
                CellRole.SECONDARY -> when {
                    !primaryShown -> "P".also { primaryShown = true }
                    pscell != null && cell.arfcn == pscell.earfcn && cell.pci == pscell.pci -> "PS"
                    else -> "S${++carrier}"
                }
                CellRole.NEIGHBOUR -> "N"
            }
            val neighbour = cell.role == CellRole.NEIGHBOUR
            // Held when the phone is locked to this cell or its whole channel (PCI -1).
            val lock = if (cell.arfcn != null && (cell.pci != null || rat == Rat.GSM)) CellLock(cell.arfcn, cell.pci ?: -1) else null
            val held = lock != null && (lock in locked || CellLock(lock.earfcn, -1) in locked)
            val open = resolved.file?.let { found -> openFile?.let { opener -> { opener(found) } } }
            var bounds by remember { mutableStateOf(Rect.Zero) }
            val press = if (onLock != null && (lock != null || bandKey(cell) != null)) { { onLock(cell, bounds) } } else null
            val ink = if (neighbour) colors.foreground.copy(alpha = if (colors.isDark) 0.62f else 0.55f) else colors.foreground
            val number = if (neighbour) TableNumber.copy(fontWeight = FontWeight(400)) else TableNumber
            // Keyed by the cell, so a row that now shows another cell takes its state at once instead of animating.
            val heldMark = remember(lock) { androidx.compose.animation.core.Animatable(if (held) 1f else 0f) }
            LaunchedEffect(heldMark, held) { heldMark.animateTo(if (held) 1f else 0f, tween(LOCK_MARK_MS)) }
            val heldShown = heldMark.value
            Column(
                Modifier
                    .fillMaxWidth()
                    .onGloballyPositioned { bounds = it.boundsInRoot() }
                    .then(if (shade != null && !neighbour) Modifier.background(shade) else Modifier)
                    .then(if (heldShown > 0f) Modifier.background(colors.amber.copy(alpha = heldShown * if (colors.isDark) 0.12f else 0.1f)) else Modifier)
                    .then(
                        when {
                            press != null -> Modifier.pressable(open ?: pageTap, shape = RectangleShape, pressedScale = 1f, onLongClick = press, wholeTint = true)
                            open != null -> Modifier.pressable(open, shape = RectangleShape, pressedScale = 1f, wholeTint = true)
                            else -> Modifier
                        },
                    )
                    .padding(horizontal = 12.dp, vertical = if (dense) DENSE_ROW_PADDING else 7.dp),
                verticalArrangement = Arrangement.spacedBy(if (dense) 1.dp else 3.dp),
            ) {
                val roleInk = androidx.compose.ui.graphics.lerp(if (neighbour) colors.mutedForeground else colors.foreground, colors.amber, heldShown)
                val roleStyle = AppType.px11.copy(fontWeight = FontWeight(if (neighbour) 500 else 700))
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(role, style = roleStyle, color = roleInk, textAlign = TextAlign.Center, maxLines = 1, modifier = Modifier.width(ROLE_WIDTH))
                    val bandName = cell.bandName
                    // Highlighted bands and channels in their colours, a neighbour's a little quieter.
                    val bandKey = bandKey(cell)
                    val channelKey = channelKey(cell)
                    if (nr && dense) {
                        // The ARFCN stands in for the band here, so it takes the band's colour too.
                        Value(cell.arfcn?.toString(), NR_BAND_WEIGHT, highlights.tint(ink, bandKey, channelKey, neighbour), number)
                        if (withWidth) Value(cell.bandwidthKhz?.let(::mhz), widthWeight, ink, number)
                    } else if (nr) {
                        Column(Modifier.weight(NR_BAND_WEIGHT), horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(bandName?.let(::bandLabel) ?: "–", style = number.copy(lineHeight = 17.sp), color = highlights.tint(ink, bandKey, quiet = neighbour), maxLines = 1)
                            Text(
                                cell.arfcn?.toString() ?: "–", style = AppType.px11.copy(fontFeatureSettings = "tnum", lineHeight = 13.sp),
                                color = highlights.tint(colors.mutedForeground, null, channelKey, neighbour), maxLines = 1,
                            )
                        }
                        if (withWidth) Value(cell.bandwidthKhz?.let(::mhz), widthWeight, ink, number)
                    } else {
                        Value(if (rat == Rat.GSM) gsmBandShort(cell.arfcn, cell.mcc) else bandName?.let(::bandNumber), bandWeight, highlights.tint(ink, bandKey, quiet = neighbour), number)
                        if (withWidth) Value(cell.bandwidthKhz?.let(::mhz), widthWeight, ink, number)
                        Value(cell.arfcn?.toString(), CHANNEL_WEIGHT, highlights.tint(ink, null, channelKey, neighbour), number)
                    }
                    LinkedId(hideId(cell.pci?.let { pci.id(rat, it) }), idWeight, ink, number, if (lock != null && lock in linked) beamsOn else 0f)
                    if (withBeam) Value(cell.beam?.toString(), BEAM_WEIGHT, ink, number)
                    val power = cell.rsrp ?: cell.rssi
                    LevelBar(levelOf(rat), power, power?.let(::level), Modifier.weight(levelWeight), rat)
                    if (withRsrq) LevelBar(if (rat == Rat.WCDMA || rat == Rat.CDMA || rat == Rat.EVDO) Level.ECN0 else Level.RSRQ, cell.rsrq, cell.rsrq?.let(::level), Modifier.weight(levelWeight), rat)
                    if (withSinr) LevelBar(Level.SINR, cell.sinr, cell.sinr?.let { level(it) + if (cell.sinrReported) "*" else "" }, Modifier.weight(sinrWeight), rat)
                    if (c1c2.isNotEmpty()) {
                        val values = cell.arfcn?.let(c1c2::get)
                        Value(values?.first?.toString(), C_WEIGHT, ink, number)
                        Value(values?.second?.toString(), C_WEIGHT, ink, number)
                    }
                }
                resolved.file?.let { FileStationLine(resolved, it, if (neighbour) ink else null, town) }
            }
        }
    }
}

/**
 * Returns the cells in use (P, S1…) that also appear as neighbour rows (same channel and PCI, another beam). Empty when
 * no cell in use is heard twice.
 */
internal fun beamsInUse(rows: List<ResolvedCell>): Set<CellLock> {
    fun ResolvedCell.id(): CellLock? = cell.arfcn?.let { arfcn -> cell.pci?.let { CellLock(arfcn, it) } }
    val used = rows.filter { it.cell.role != CellRole.NEIGHBOUR }.mapNotNullTo(HashSet()) { it.id() }
    if (used.isEmpty()) return emptySet()
    return rows.filter { it.cell.role == CellRole.NEIGHBOUR }.mapNotNullTo(HashSet()) { row -> row.id()?.takeIf { it in used } }
}

/** A row's PCI, on an accent tile when [tint] > 0 (a beam of a cell in use); same layout either way, so no shift. */
@Composable
private fun RowScope.LinkedId(text: String?, weight: Float, ink: Color, style: TextStyle, tint: Float) {
    val colors = appColors
    val fill = colors.primary.copy(alpha = (if (colors.isDark) BEAM_TILE_DARK else BEAM_TILE_LIGHT) * tint)
    Box(
        Modifier.weight(weight).height(LEVEL_BAR_HEIGHT).then(if (tint > 0f) Modifier.background(fill, RoundedCornerShape(4.dp)) else Modifier),
        contentAlignment = Alignment.Center,
    ) {
        val shown = if (text != null) androidx.compose.ui.graphics.lerp(ink, colors.primary, tint) else colors.mutedForeground
        FitText(text ?: "–", if (tint > 0f && text != null) style.copy(fontWeight = FontWeight(600)) else style, shown)
    }
}

/**
 * A cell named by the person's file, under its row: the file's mark (hollow for a site of 2G and 3G only), the site's
 * name and the cell's own, the site's address in the middle (its description where it has none), where the cell looks
 * by the file and how far it is. The address goes on under its own start, without its town where that is [town].
 */
@Composable
private fun FileStationLine(resolved: ResolvedCell, file: com.efira.app.modem.FileMatch, neighbourInk: Color?, town: String?) {
    val colors = appColors
    val ink = if (file.ambiguous) colors.mutedForeground else neighbourInk ?: colors.foreground.copy(alpha = 0.85f)
    val numbers = AppType.xs.copy(fontFeatureSettings = "tnum")
    val caption = hideCaption(siteCaption(file.site, town)?.let(::keepTogether))
    // The mark, the azimuth and the distance stay on the first line.
    val firstLine = with(LocalDensity.current) { AppType.xs.lineHeight.toDp() }
    Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Box(Modifier.width(ROLE_WIDTH).height(firstLine), contentAlignment = Alignment.Center) {
            Box(Modifier.alpha(if (neighbourInk != null) NEIGHBOUR_ICON_ALPHA else 1f)) {
                com.efira.app.ui.files.FileMark(file.site, size = 13.dp)
            }
        }
        NameAndCaption(Modifier.weight(1f)) {
            Text(
                buildAnnotatedString {
                    withStyle(SpanStyle(fontWeight = FontWeight(600))) { append(hideId(file.site.name)) }
                    if (file.ambiguous) append(" ?")
                    hideId(fileCellName(file))?.let { name -> withStyle(SpanStyle(color = colors.mutedForeground)) { append("  $name") } }
                },
                style = AppType.xs, color = ink, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis,
            )
            caption?.let { shown -> Text(shown, style = AppType.xs, color = colors.mutedForeground, maxLines = STATION_LINES, overflow = TextOverflow.Ellipsis) }
        }
        FitText(resolved.azimuth?.let(::azimuthText).orEmpty(), numbers, colors.mutedForeground, Modifier.width(AZIMUTH_WIDTH), TextAlign.End)
        FitText(distanceText(file).orEmpty(), numbers, colors.mutedForeground, Modifier.width(DISTANCE_WIDTH), TextAlign.End)
    }
}

/**
 * A name and, [ADDRESS_GAP] after it, a caption that goes on under its own start: the name takes what it needs up to
 * [NAME_SHARE] of the width, the caption the rest. Without a caption the name has all of it.
 */
@Composable
private fun NameAndCaption(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Layout(content, modifier) { parts, constraints ->
        val width = constraints.maxWidth
        val name = parts[0].measure(Constraints(maxWidth = if (parts.size > 1) (width * NAME_SHARE).roundToInt() else width))
        val gap = ADDRESS_GAP.roundToPx()
        val caption = parts.getOrNull(1)?.measure(Constraints(maxWidth = (width - name.width - gap).coerceAtLeast(0)))
        layout(width, maxOf(name.height, caption?.height ?: 0)) {
            name.place(0, 0)
            caption?.place(name.width + gap, 0)
        }
    }
}

/**
 * What the file says of a site under its cells: the address, without its town where that is [town], else the
 * description.
 */
private fun siteCaption(site: com.efira.app.core.FileSite, town: String?): String? {
    val address = site.address ?: return site.description
    return if (town != null && townOf(address) == town) address.substringBeforeLast(',').trimEnd().ifEmpty { address } else address
}

/** An address's town: what follows its last comma, as most addresses are written. */
private fun townOf(address: String): String? = address.substringAfterLast(',', "").trim().ifEmpty { null }

/**
 * An address that may go on under its own start: a house number stays with its street («Main Street, 11», «Hauptstraße
 * 36») and a short prefix with the name it heads («St. Mary Road»), so neither is left alone at a line's end or start.
 */
private fun keepTogether(address: String): String =
    address.replace(HOUSE_NUMBER, ",\u00A0").replace(NUMBER_AFTER, "\u00A0").replace(STREET_PREFIX, "$1\u00A0")

private val HOUSE_NUMBER = Regex(""",\s+(?=\d)""")
/** A number that ends its part of an address: «Hauptstraße 36», «Main Street 22a, …». */
private val NUMBER_AFTER = Regex("""\s+(?=\d+[\p{L}\d/-]*(?:,|$))""")
private val STREET_PREFIX = Regex("""(?<![\p{L}.])(\p{L}{1,6}\.)\s+""")

/** "~" marks an estimated azimuth, as on the map. */
private fun azimuthText(azimuth: Azimuth): String = (if (azimuth.estimated) "~" else "") + "${azimuth.degrees}°"

/** Role column ("P", "S1", "N"), as wide as "S1" so the band sits close. */
private val ROLE_WIDTH = 16.dp
/** Dense row padding. Bars stay as tall as the serving panel's, so a row is 26 dp. */
private val DENSE_ROW_PADDING = 2.dp
/** Dark theme shade for cells in use, as far from the card as the light theme's grey. */
private const val SHADE_DARK = 0.05f
/** Beam tiles of a cell in use: accent alpha on the light and dark card, and the fade duration. */
private const val BEAM_TILE_LIGHT = 0.15f
private const val BEAM_TILE_DARK = 0.2f
private const val BEAMS_FADE_MS = 220
/** Fade duration of a row's lock amber. */
private const val LOCK_MARK_MS = 200
/** A neighbour's operator icon, dimmed like its grey row. */
private const val NEIGHBOUR_ICON_ALPHA = 0.7f
/** The most lines a site's caption under its cell takes: a long street goes on under its own start, not cut. */
private const val STATION_LINES = 3
/** Between a site's name and its address: as two spaces. */
private val ADDRESS_GAP = 7.dp
/** The most of the line a site's name takes beside its address. */
private const val NAME_SHARE = 0.55f
/** Site line column widths for "~210°" and "28.9 km". */
private val AZIMUTH_WIDTH = 38.dp
private val DISTANCE_WIDTH = 54.dp
private const val BEAM_WEIGHT = 0.68f
private const val BAND_WEIGHT = 0.9f
/** The LTE band (two digits) next to the width column. */
private const val TIGHT_BAND_WEIGHT = 0.6f
/** The width column: "20", "1.4"; NR's "100". */
private const val WIDTH_WEIGHT = 0.6f
private const val NR_WIDTH_WEIGHT = 0.75f
private const val NR_BAND_WEIGHT = 1.15f
private const val CHANNEL_WEIGHT = 1.1f
private const val ID_WEIGHT = 0.8f
/** GSM's C1 and C2: two digits and a sign. */
private const val C_WEIGHT = 0.6f
/** Alpha of the serving panel's grey over the page. */
internal const val PANEL_FILL_DARK = 0.42f
internal const val PANEL_FILL_LIGHT = 0.6f
/** LTE head: the share of a line its values and bars take, and the gap to the names. */
private const val HEAD_VALUES_SHARE = 0.44f
private val HEAD_GAP = 10.dp
/** A head's bar fills the value column ([HeadLines]); two bars on one line together are as long as one. */
private val HeadBar = Modifier.fillMaxWidth()
/** Maximum width of the full-width head, about a phone's line at 100 %. */
private val WIDE_HEAD = 372.dp
/** Full-width head: the share of a line its names take. */
private const val WIDE_NAMES_SHARE = 0.45f

/** The LTE head layout from the options, provided by ModemSized. */
private val LocalCellsHead = staticCompositionLocalOf { CellsHead.CENTRED }
private const val PAIR_ID_WEIGHT = 1.15f
private const val NR_PAIR_ID_WEIGHT = 1.3f
private const val LEVEL_WEIGHT = 1.25f
private const val NARROW_LEVEL_WEIGHT = 1.12f
private const val SINR_WEIGHT = 0.95f
/** NR bars next to the width column. */
private const val TIGHT_LEVEL_WEIGHT = 1.04f
private const val TIGHT_SINR_WEIGHT = 0.9f

private fun levelOf(rat: Rat): Level = when (rat) {
    Rat.LTE, Rat.NR -> Level.RSRP
    Rat.WCDMA -> Level.RSCP
    Rat.GSM -> Level.RXLEV
    Rat.CDMA, Rat.EVDO -> Level.RSSI
}

@Composable
private fun RowScope.Head(text: String, weight: Float) {
    FitText(text, AppType.px11, appColors.mutedForeground, Modifier.weight(weight), TextAlign.Center)
}

@Composable
private fun RowScope.Value(text: String?, weight: Float, ink: Color = appColors.foreground, style: TextStyle = TableNumber) {
    FitText(text ?: "–", style, if (text != null) ink else appColors.mutedForeground, Modifier.weight(weight), TextAlign.Center)
}

internal val TableNumber = TextStyle(fontFamily = AppType.number.fontFamily, fontWeight = FontWeight(600), fontSize = 15.sp, lineHeight = 20.sp, fontFeatureSettings = "tnum")

@Composable
// [modifier] lets the serving panel's IDs take a double tap (togglesHiddenIds).
internal fun RowScope.Cell(label: String, value: String?, weight: Float, modifier: Modifier = Modifier, ink: Color? = null, content: (@Composable () -> Unit)? = null) {
    val colors = appColors
    Column(Modifier.weight(weight).then(modifier), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        FitText(label, AppType.px11, colors.mutedForeground)
        Box(Modifier.height(22.dp), contentAlignment = Alignment.Center) {
            when {
                content != null -> content()
                value != null -> FitText(value, TableNumber, ink ?: LocalValueInk.current ?: ModemInk.value)
                else -> Dash()
            }
        }
    }
}

@Composable
private fun RowScope.BarCell(label: String, value: Double?, unit: String, scale: Level, weight: Float, rat: Rat = Rat.LTE, mark: String = "") {
    Column(Modifier.weight(weight), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        FitText(label, AppType.px11, appColors.mutedForeground)
        LevelBar(scale, value, value?.let { "${level(it)}$mark $unit" }, rat = rat)
    }
}

@Composable
internal fun Dash() {
    Text("–", style = TableNumber, color = appColors.mutedForeground)
}

internal fun ratio(value: Double?, low: Double, high: Double): Float = if (value == null) 0f else ((value - low) / (high - low)).toFloat().coerceIn(0.06f, 1f)

/** Formats a level: "−95", or "−10.5" where the fraction matters. */
internal fun level(value: Double): String {
    val rounded = (value * 10).roundToInt() / 10.0
    val text = if (rounded == rounded.toLong().toDouble()) rounded.toLong().toString() else rounded.toString()
    return text.replace('-', '−')
}

private fun mhz(khz: Int): String = if (khz % 1000 == 0) (khz / 1000).toString() else (khz / 1000.0).toString()

@Composable
internal fun distanceText(metres: Double): String =
    if (metres < 1000) stringResource(R.string.modem_distance_m, metres.roundToInt())
    else stringResource(R.string.modem_distance_km, kilometres(metres))

/** The way to a file's site; «~» before it if the site's place is approximate. */
@Composable
internal fun distanceText(file: com.efira.app.modem.FileMatch): String? = file.distanceM?.let { (if (file.site.approximate) "~" else "") + distanceText(it) }

/** The same for a text made outside composition. */
internal fun distanceText(context: android.content.Context, file: com.efira.app.modem.FileMatch): String? =
    file.distanceM?.let { (if (file.site.approximate) "~" else "") + distanceText(context, it) }

internal fun distanceText(context: android.content.Context, metres: Double): String =
    if (metres < 1000) context.getString(R.string.modem_distance_m, metres.roundToInt())
    else context.getString(R.string.modem_distance_km, kilometres(metres))

private fun kilometres(metres: Double): String = NumberFormat.getNumberInstance().apply { maximumFractionDigits = 1 }.format(metres / 1000)

/** "03" from "B3", "78" from "n78". */
private fun bandNumber(band: String): String? = band.filter(Char::isDigit).toIntOrNull()?.let { "%02d".format(it) }

/**
 * A band's common frequency name: the map's names first, then that of the TS 36.101 / 38.101 band with the same number
 * (B20 and n20 are both 800).
 */
internal fun bandFrequency(band: String): String? {
    if (band.startsWith("BC", ignoreCase = true)) {
        return band.drop(2).toIntOrNull()?.let { com.efira.app.modem.qc.cdmaBandFrequency(it)?.removeSuffix(" MHz") }
    }
    return Bands.frequency(band) ?: band.filter(Char::isDigit).toIntOrNull()?.let(BAND_FREQUENCY::get)
}

private val BAND_FREQUENCY = mapOf(
    // LTE (3GPP TS 36.101), and NR where it shares the band number (TS 38.101-1); MHz, rounded as commonly named.
    1 to "2100", 2 to "1900", 3 to "1800", 4 to "1700", 5 to "850", 6 to "800", 7 to "2600", 8 to "900", 9 to "1800", 10 to "1700",
    11 to "1500", 12 to "700", 13 to "700", 14 to "700", 17 to "700", 18 to "800", 19 to "800", 20 to "800", 21 to "1500",
    22 to "3500", 23 to "2000", 24 to "1600", 25 to "1900", 26 to "850", 27 to "800", 28 to "700", 29 to "700", 30 to "2300",
    31 to "450", 32 to "1500", 33 to "1900", 34 to "2000", 35 to "1900", 36 to "1900", 37 to "1900", 38 to "2600", 39 to "1900",
    40 to "2300", 41 to "2500", 42 to "3500", 43 to "3700", 44 to "700", 45 to "1500", 46 to "5200", 47 to "5900", 48 to "3600",
    49 to "3600", 50 to "1500", 51 to "1500", 52 to "3300", 53 to "2500", 65 to "2100", 66 to "1700", 67 to "700", 68 to "700",
    69 to "2600", 70 to "2000", 71 to "600", 72 to "450", 73 to "450", 74 to "1500", 75 to "1500", 76 to "1500", 77 to "3700",
    78 to "3500", 79 to "4700", 85 to "700", 87 to "410", 88 to "410",
)

/**
 * The note after [band]: on a North American network the local spectrum name by carrier position ([BandNames], e.g.
 * "AWS-1", "C-band"), else its MHz ([bandFrequency]). The network comes from the [sim]'s serving cell (SCells and NR
 * legs carry none), else from [cell].
 */
internal fun bandNote(band: String, cell: RadioCell?, sim: ResolvedSim?): String? {
    val number = band.filter(Char::isDigit).toIntOrNull()
    val mcc = (sim?.primary?.cell?.mcc ?: cell?.mcc)?.toIntOrNull()
    val arfcn = cell?.arfcn
    val named = if (cell != null && number != null && mcc != null && arfcn != null) BandNames.of(cell.rat, number, arfcn, cell.bandwidthKhz, mcc) else null
    return named ?: bandFrequency(band)
}

/** Normalises a band name to the map's "B3" / "n78" form, whatever its case. */
internal fun bandLabel(band: String): String = Bands.normalize(band).let { if (it.startsWith("N")) "n" + it.drop(1) else it }

internal fun channelLabel(rat: Rat): String = when (rat) {
    Rat.LTE -> "EARFCN"
    Rat.NR -> "ARFCN"
    Rat.WCDMA -> "UARFCN"
    Rat.CDMA, Rat.EVDO -> "CH"
    Rat.GSM -> "ARFCN"
}

internal fun idLabel(rat: Rat): String = when (rat) {
    Rat.LTE, Rat.NR -> "PCI"
    Rat.WCDMA -> "PSC"
    Rat.CDMA, Rat.EVDO -> "PN"
    Rat.GSM -> "BSIC"
}

/** Spring visibility threshold for the fold: well under a pixel of screen height. */
private const val FOLD_THRESHOLD = 0.0002f

/** Fling speed above which the fling decides where the speed test page or bar goes, px/s. */
private const val SPEED_THROW = 900f

/**
 * The speed test bar grown into its page: one glass surface whose bounds go from the [bar]'s at [fold] 1 to full screen
 * at 0, under the system's bars at the sides too ([bar] is in the sections' px, clear of them). The page, laid out at screen size with its top at the surface's top, fades in as the bar's content fades out.
 * Only a real finger folds it: a long screenshot scrolls the content like a finger and would otherwise pull the page
 * into its bar.
 */
@Composable
private fun SpeedPage(
    glassState: GlassState,
    fold: Float,
    bar: Rect,
    onDrag: (Float) -> Unit,
    onRelease: (Float) -> Unit,
    barContent: @Composable () -> Unit,
    content: @Composable () -> Unit,
) {
    val colors = appColors
    val folded by rememberUpdatedState(fold)
    val drag by rememberUpdatedState(onDrag)
    val release by rememberUpdatedState(onRelease)
    val finger = remember { FingerOn() }
    val pull = remember {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (!finger.down || source != NestedScrollSource.UserInput || available.y >= 0f || folded <= 0f) return Offset.Zero
                drag(available.y)
                return Offset(0f, available.y)
            }

            override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
                if (!finger.down || source != NestedScrollSource.UserInput || available.y <= 0f) return Offset.Zero
                drag(available.y)
                return Offset(0f, available.y)
            }

            override suspend fun onPreFling(available: Velocity): Velocity {
                if (folded <= 0f) return Velocity.Zero
                release(available.y)
                return available
            }
        }
    }
    val open = 1f - fold
    val left = sideInsets.getLeft(LocalDensity.current, androidx.compose.ui.platform.LocalLayoutDirection.current).toFloat()
    BoxWithConstraints(Modifier.fillMaxSize().acrossSides()) {
        val full = Rect(0f, 0f, constraints.maxWidth.toFloat(), constraints.maxHeight.toFloat())
        // If the bar was never laid out (page restored open), start from the bottom of the screen.
        val half = minOf(full.width * 0.47f, with(LocalDensity.current) { POPUP_MOST.toPx() } / 2)
        val from = if (bar.height > 0f) bar.translate(left, 0f) else Rect(full.width / 2 - half, full.height * 0.8f, full.width / 2 + half, full.height * 0.88f)
        val rect = androidx.compose.ui.geometry.lerp(from, full, open)
        val shape = RoundedCornerShape(androidx.compose.ui.unit.lerp(18.dp, 0.dp, open))
        val style = glassBetween(colors.glassControl, colors.glassPage, open)
        val barAlpha = (1f - open / 0.25f).coerceIn(0f, 1f)
        val pageAlpha = ((open - 0.1f) / 0.4f).coerceIn(0f, 1f)
        Box(
            Modifier
                .layout { measurable, constraints ->
                    val placeable = measurable.measure(Constraints.fixed(rect.width.roundToInt().coerceAtLeast(1), rect.height.roundToInt().coerceAtLeast(1)))
                    layout(constraints.maxWidth, constraints.maxHeight) { placeable.place(rect.left.roundToInt(), rect.top.roundToInt()) }
                }
                .graphicsLayer {
                    this.shape = shape
                    clip = true
                }
                .coversWhole { true }
                .glass(glassState, shape, style)
                .watchFinger(finger)
                .nestedScroll(pull)
                .draggable(rememberDraggableState { drag(it) }, Orientation.Vertical, onDragStopped = { release(it) }),
        ) {
            // Kept while a finger is down: the content's own drag carries the fold, and removing the content near the
            // bar would lose that drag without a release, leaving the page stuck short of its bar.
            if (pageAlpha > 0f || finger.down) {
                // Laid out at full screen size with its top at the surface's top, clipped by the surface.
                Box(
                    Modifier
                        .layout { measurable, constraints ->
                            val placeable = measurable.measure(Constraints.fixed(full.width.roundToInt(), full.height.roundToInt()))
                            layout(constraints.maxWidth, constraints.maxHeight) { placeable.place(-rect.left.roundToInt(), 0) }
                        }
                        .graphicsLayer { alpha = pageAlpha },
                ) {
                    Column(Modifier.fillMaxSize().clearOfSides().windowInsetsPadding(WindowInsets.statusBars)) { content() }
                }
            }
            if (barAlpha > 0f) {
                Box(
                    Modifier
                        .align(Alignment.BottomCenter)
                        .layout { measurable, _ ->
                            val placeable = measurable.measure(Constraints.fixed(from.width.roundToInt(), from.height.roundToInt()))
                            layout(placeable.width, placeable.height) { placeable.place(0, 0) }
                        }
                        .graphicsLayer { alpha = barAlpha },
                ) { barContent() }
            }
        }
    }
}

/** Interpolates glass styles from [a] to [b] by [t]. */
private fun glassBetween(a: GlassStyle, b: GlassStyle, t: Float) = GlassStyle(
    blur = androidx.compose.ui.unit.lerp(a.blur, b.blur, t),
    saturation = a.saturation + (b.saturation - a.saturation) * t,
    tint = androidx.compose.ui.graphics.lerp(a.tint, b.tint, t),
    solid = androidx.compose.ui.graphics.lerp(a.solid, b.solid, t),
    border = androidx.compose.ui.graphics.lerp(a.border, b.border, t),
    borderWidth = androidx.compose.ui.unit.lerp(a.borderWidth, b.borderWidth, t),
)
