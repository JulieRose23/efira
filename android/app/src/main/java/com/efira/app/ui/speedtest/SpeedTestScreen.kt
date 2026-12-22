package com.efira.app.ui.speedtest

import android.os.SystemClock
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.togetherWith
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.exclude
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.windowInsetsBottomHeight
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import com.efira.app.modem.SearchWords
import com.efira.app.ui.settings.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MonotonicFrameClock
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.geometry.Rect
import androidx.compose.foundation.layout.widthIn
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.efira.app.R
import com.efira.app.EfiraApp
import com.efira.app.modem.NetworkMode
import com.efira.app.modem.Rat
import com.efira.app.speedtest.BothSims
import com.efira.app.speedtest.CellShare
import com.efira.app.speedtest.Failure
import com.efira.app.speedtest.Meter
import com.efira.app.speedtest.Phase
import com.efira.app.speedtest.ProbeFailure
import com.efira.app.speedtest.DailyTests
import com.efira.app.speedtest.DialFigures
import com.efira.app.speedtest.SeriesEnd
import com.efira.app.speedtest.ServerKind
import com.efira.app.speedtest.SpeedProvider
import com.efira.app.speedtest.SpeedProviders
import com.efira.app.speedtest.SpeedOptions
import com.efira.app.speedtest.SpeedResult
import com.efira.app.speedtest.SpeedSeries
import com.efira.app.speedtest.SpeedServer
import com.efira.app.speedtest.SpeedTestState
import com.efira.app.speedtest.SpeedTests
import com.efira.app.speedtest.SpeedUnit
import com.efira.app.speedtest.TestCell
import com.efira.app.speedtest.Transport
import com.efira.app.speedtest.repeats
import com.efira.app.ui.components.ButtonKind
import com.efira.app.ui.components.GlassModalSheet
import com.efira.app.ui.components.AppButton
import com.efira.app.ui.components.AppIcon
import com.efira.app.ui.components.AppTextField
import com.efira.app.ui.components.ProgressLine
import com.efira.app.ui.components.SparseFrames
import com.efira.app.ui.components.pressable
import com.efira.app.ui.filters.RangeSlider
import com.efira.app.ui.modem.bandLabel
import com.efira.app.ui.settings.Card
import com.efira.app.ui.settings.CardNote
import com.efira.app.ui.settings.SettingsRow
import com.efira.app.ui.settings.StackedRow
import com.efira.app.ui.settings.AppSwitch
import com.efira.app.ui.settings.plain
import com.efira.app.ui.statistics.Hairline
import com.efira.app.ui.settings.hideId
import com.efira.app.ui.theme.AppType
import com.efira.app.ui.theme.appColors
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import java.io.IOException
import java.text.NumberFormat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin

private val DOWN: Color
    @Composable get() = appColors.primary

private val UP = Color(0xFF8B5CF6)

internal val SpeedDownColor: Color
    @Composable get() = DOWN
internal val SpeedUpColor: Color get() = UP

private val DOWN_ARC: List<Color>
    @Composable get() {
        val accent = appColors.primary
        val dark = appColors.isDark
        return remember(accent, dark) { if (dark) listOf(lerp(accent, Color.Black, 0.08f), accent, MINT_DARK) else DOWN_ARC_LIGHT }
    }

private val MINT_DARK = Color(0xFF7FD3B4)

/** Not derived from the accent: the light theme's deep-teal accent turns the dial dark on white. */
private val DOWN_ARC_LIGHT = listOf(Color(0xFF1F7BA8), Color(0xFF2A98C4), Color(0xFF3FB892))
private val UP_ARC = listOf(Color(0xFFC452D4), Color(0xFF8B5CF6), Color(0xFFBBA4FF))

/** The test runs independently of this page and goes on while the page is collapsed. */
@Composable
internal fun SpeedTestScreen(
    services: EfiraApp.Services,
    onCollapse: () -> Unit,
    /** Starts the test on each SIM in turn; null when unavailable (one SIM, or no root or Shizuku). */
    onBoth: (() -> Unit)? = null,
    simSwitch: @Composable () -> Unit = {},
) {
    val colors = appColors
    val tests = services.speedTests
    val state by tests.state.collectAsStateWithLifecycle()
    val servers by tests.servers.collectAsStateWithLifecycle()
    val selectedId by tests.selected.collectAsStateWithLifecycle()
    val options by tests.options.collectAsStateWithLifecycle()
    val history by tests.history.collectAsStateWithLifecycle()
    LaunchedEffect(tests) { tests.historyReady() }
    val both by tests.both.collectAsStateWithLifecycle()
    val providerTests by tests.providerTests.collectAsStateWithLifecycle()
    val server = servers.firstOrNull { it.id == selectedId } ?: SpeedServer.CLOUDFLARE
    val unit = options.unit
    var serversOpen by remember { mutableStateOf(false) }
    var optionsOpen by remember { mutableStateOf(false) }
    var historyOpen by remember { mutableStateOf(false) }
    var shownResult by remember { mutableStateOf<SpeedResult?>(null) }
    val bottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding() + 16.dp

    // In a two-SIM run the live state belongs to the last tested SIM; the others' are kept as they ended.
    val run = both
    val over = run != null && run.current == null && !state.running
    var picked by remember(run?.started) { mutableStateOf<Int?>(null) }
    val shownSlot = when {
        run == null -> null
        !over -> run.current ?: run.last
        else -> picked?.takeIf { it in run.states || it == run.last } ?: run.last
    }
    val shown = if (run != null && over && shownSlot != run.last) shownSlot?.let { run.states[it] } ?: state else state
    val other = run?.let { r -> r.slots.firstOrNull { it != shownSlot && it in r.states }?.let { r.states[it] } }
    val pick: ((Int) -> Unit)? = if (over) { { slot -> picked = slot } } else null
    val flipSource = remember { MutableInteractionSource() }
    fun stateOf(slot: Int): SpeedTestState? = if (run == null) null else if (slot == run.last) state else run.states[slot]

    val series = state.series
    val recent = remember(history, series?.since) { if (series == null) emptyList() else history.takeWhile { it.at >= series.since } }
    // A test of a series is drawn over the one before it, so what the page shows keeps its place between tests.
    val repeated = series != null && series.tests > 0
    val previous = remember(recent, state.startedAt) {
        val started = System.currentTimeMillis() - SystemClock.elapsedRealtime() + state.startedAt
        recent.firstOrNull { it.at < started }
    }

    Column(Modifier.fillMaxSize()) {
        Box(Modifier.fillMaxWidth().padding(top = 6.dp), contentAlignment = Alignment.Center) {
            Box(Modifier.width(36.dp).height(4.dp).background(colors.mutedForeground.copy(alpha = 0.3f), RoundedCornerShape(2.dp)))
        }
        TopBar(shown, options, onCollapse, onHistory = { historyOpen = true }, onOptions = { optionsOpen = true }, simSwitch = simSwitch)
        Column(
            Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 12.dp).padding(top = 4.dp, bottom = bottom),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Card {
                val shown = if (state.running || state.phase == Phase.DONE) state.server ?: server else server
                Row(
                    Modifier.fillMaxWidth().pressable({ if (!state.running) serversOpen = true }, enabled = !state.running, shape = RoundedCornerShape(14.dp), pressedScale = 0.99f)
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Box(Modifier.size(32.dp).background(colors.muted, RoundedCornerShape(10.dp)), contentAlignment = Alignment.Center) {
                        AppIcon(if (shown.builtIn) R.drawable.ic_globe else R.drawable.ic_server_stack, tint = colors.mutedForeground, size = 16.dp)
                    }
                    Column(Modifier.weight(1f)) {
                        Text(stringResource(R.string.speed_server), style = AppType.xs, color = colors.mutedForeground)
                        Text(shown.name, style = AppType.smSemibold, color = colors.foreground, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        androidx.compose.animation.AnimatedContent(
                            serverLine(shown, state.where.takeIf { state.server?.id == shown.id }),
                            transitionSpec = { fadeIn(tween(220)) togetherWith fadeOut(tween(220)) },
                            label = "server line",
                        ) { line ->
                            Text(line, style = AppType.xs, color = colors.mutedForeground, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        // Providers with tests a day ([SpeedProvider.testsPerDay]).
                        val limited = shown.kind.provider?.takeIf { it.testsPerDay != null }
                        AnimatedVisibility(
                            limited != null,
                            enter = fadeIn(tween(220)) + expandVertically(tween(260, easing = FastOutSlowInEasing)),
                            exit = fadeOut(tween(160)) + shrinkVertically(tween(220, easing = FastOutSlowInEasing)),
                        ) {
                            if (limited != null) DailyTestsLine(limited.testsPerDay ?: 0, providerTests[limited.kind.key].orEmpty())
                        }
                    }
                    if (!state.running) AppIcon(R.drawable.ic_arrow_right, tint = colors.mutedForeground, size = 16.dp)
                }
            }

            Card {
                Dial(shown, options, Modifier.fillMaxWidth().height(292.dp).padding(top = 12.dp))
                val repeats = options.repeat && server.repeats && !state.running
                val foot by animateDpAsState(if (repeats) 8.dp else 20.dp, tween(260, easing = FastOutSlowInEasing), label = "start foot")
                Box(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 6.dp, bottom = foot), contentAlignment = Alignment.Center) {
                    if (state.running) {
                        AppButton(
                            stringResource(R.string.speed_stop), tests::stop, kind = ButtonKind.OUTLINE, icon = R.drawable.ic_stop_circle, enabled = !state.stopping,
                            modifier = Modifier.widthIn(min = 132.dp), height = 36.dp, iconGap = 8.dp, contentPadding = BUTTON_PADDING,
                        )
                    } else {
                        // Mirrors the two-SIM button so the start button stays centred.
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                            if (onBoth != null) Spacer(Modifier.size(36.dp))
                            AppButton(
                                stringResource(if (state.phase == Phase.IDLE) R.string.speed_start else R.string.speed_again),
                                tests::start,
                                icon = R.drawable.ic_play,
                                modifier = Modifier.widthIn(min = 132.dp),
                                height = 36.dp,
                                iconGap = 8.dp,
                                contentPadding = BUTTON_PADDING,
                            )
                            if (onBoth != null) BothSimsButton(onBoth)
                        }
                    }
                }
                AnimatedVisibility(
                    repeats,
                    enter = fadeIn(tween(220)) + expandVertically(tween(260, easing = FastOutSlowInEasing), expandFrom = Alignment.Top),
                    exit = fadeOut(tween(160)) + shrinkVertically(tween(260, easing = FastOutSlowInEasing), shrinkTowards = Alignment.Top),
                ) {
                    Box(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 12.dp), contentAlignment = Alignment.Center) {
                        RepeatLine(options, onClick = { optionsOpen = true })
                    }
                }
                // The last failure, kept while it fades out.
                val failure = failureText(state)
                val kept = remember { arrayOfNulls<Pair<String, Failure?>>(1) }
                if (failure != null) kept[0] = failure to state.failure
                val last = kept[0]
                AnimatedVisibility(
                    failure != null,
                    enter = fadeIn(tween(220)) + expandVertically(tween(260, easing = FastOutSlowInEasing), expandFrom = Alignment.Top),
                    exit = fadeOut(tween(160)) + shrinkVertically(tween(220, easing = FastOutSlowInEasing), shrinkTowards = Alignment.Top),
                ) {
                    if (last == null) return@AnimatedVisibility
                    val (text, why) = last
                    Column {
                        Hairline(colors.border.copy(alpha = colors.border.alpha * 0.6f))
                        Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text(text, style = AppType.sm, color = if (why == null || why == Failure.STOPPED) colors.mutedForeground else colors.destructive)
                            // A 429 limits this server only.
                            if (why == Failure.RATE_LIMITED) {
                                AppButton(
                                    stringResource(R.string.speed_pick_server), { serversOpen = true }, kind = ButtonKind.OUTLINE, icon = R.drawable.ic_server_stack,
                                    height = 32.dp, iconGap = 8.dp, contentPadding = BUTTON_PADDING,
                                )
                            }
                        }
                    }
                }
                // The series, kept while it folds away.
                val keptSeries = remember { arrayOfNulls<SpeedSeries>(1) }
                if (series != null) keptSeries[0] = series
                AnimatedVisibility(
                    series != null,
                    enter = fadeIn(tween(220)) + expandVertically(tween(260, easing = FastOutSlowInEasing), expandFrom = Alignment.Top),
                    exit = fadeOut(tween(160)) + shrinkVertically(tween(220, easing = FastOutSlowInEasing), shrinkTowards = Alignment.Top),
                ) {
                    val current = keptSeries[0] ?: return@AnimatedVisibility
                    SeriesBlock(current, state, options.limitGb, recent, unit, onOpen = { shownResult = it })
                }
            }

            run?.let { r -> Card { BothSimsBlock(r, unit, shownSlot, pick) } }

            Card {
                val measured = shown.phase != Phase.IDLE && shown.phase != Phase.CONNECTING && shown.phase != Phase.PING || shown.downPing != null || repeated
                Figures(
                    shown.ping?.ms ?: shown.pingLive.takeIf { shown.phase == Phase.PING }, shown.ping?.jitterMs, shown.downBps, shown.upBps,
                    uploads = (shown.server ?: server).kind.uploads, unit,
                    loaded = Loaded(
                        down = shown.downPing?.ms ?: shown.latencyLive.takeIf { shown.phase == Phase.DOWNLOAD },
                        up = shown.upPing?.ms ?: shown.latencyLive.takeIf { shown.phase == Phase.UPLOAD },
                        downLive = shown.downPing == null && shown.phase == Phase.DOWNLOAD,
                        upLive = shown.upPing == null && shown.phase == Phase.UPLOAD,
                        shown = measured,
                    ),
                    traffic = Traffic(shown.downBytes, shown.upBytes, shown.phase == Phase.DOWNLOAD, shown.phase == Phase.UPLOAD, shown = measured),
                )
            }

            val ghost = other?.takeIf { it.downCurve.isNotEmpty() || it.upCurve.isNotEmpty() }
            if (shown.downCurve.isNotEmpty() || shown.upCurve.isNotEmpty() || ghost != null || previous != null) {
                Card {
                    if (run != null && run.slots.size > 1) {
                        SimPeakAverages(
                            run.slots.map { slot ->
                                val of = stateOf(slot)
                                SimPeakAverage(
                                    slot, of?.downPeak, of?.downAverage, of?.upPeak, of?.upAverage,
                                    downLive = of?.phase == Phase.DOWNLOAD, upLive = of?.phase == Phase.UPLOAD,
                                    selected = slot == shownSlot,
                                    pickable = pick != null && (slot in run.states || slot == run.last),
                                )
                            },
                            unit,
                            uploads = (shown.server ?: server).kind.uploads,
                            onPick = pick,
                        )
                    } else {
                        PeakAverageLines(
                            listOfNotNull(
                                PeakAverage(false, shown.downPeak, shown.downAverage, live = shown.phase == Phase.DOWNLOAD)
                                    .takeIf { shown.downPeak != null || shown.downAverage != null || repeated },
                                PeakAverage(true, shown.upPeak, shown.upAverage, live = shown.phase == Phase.UPLOAD)
                                    .takeIf { shown.upPeak != null || shown.upAverage != null || repeated && (shown.server ?: server).kind.uploads },
                            ),
                            unit,
                        )
                    }
                    val otherSlot = run?.let { r -> r.slots.firstOrNull { it != shownSlot && (it in r.states || it == r.last) } }
                    val flip = if (pick != null && otherSlot != null) Modifier.clickable(flipSource, null) { pick(otherSlot) } else Modifier
                    Curves(
                        shown.downCurve, shown.upCurve, unit,
                        Modifier.fillMaxWidth().then(flip).height(130.dp).padding(start = 14.dp, end = 14.dp, top = 8.dp, bottom = 14.dp),
                        downSlots = slots(shown.downSeconds), upSlots = slots(shown.upSeconds) - (Meter.UPLOAD_SETTLE_MS / Meter.STEP_MS).toInt(),
                        live = shown.testing,
                        ghostDown = ghost?.downCurve ?: previous?.downCurve.orEmpty(), ghostUp = ghost?.upCurve ?: previous?.upCurve.orEmpty(),
                    )
                }
            }

            val cell = shown.cell
            if (cell != null && shown.transport == Transport.CELLULAR) {
                Card { CellBlock(cell, network = cell.network ?: run?.networks?.get(cell.slot)) }
            }
            val result = shown.result?.takeIf { shown.phase == Phase.DONE && it.cells.size > 1 }
            if (result != null) Card { CellShares(result.cells, result.cellCount, unit) }
        }
    }

    ServersSheet(serversOpen, { serversOpen = false }, servers, selectedId, services)
    OptionsSheet(optionsOpen, { optionsOpen = false }, options, server, tests::setOptions)
    HistorySheet(historyOpen, { historyOpen = false }, history, unit, onOpen = {
        historyOpen = false
        shownResult = it
    }, onClear = tests::clearHistory)
    ResultSheet(shownResult, { shownResult = null }, unit, onDelete = { result ->
        tests.deleteResult(result.at)
        shownResult = null
    })
}

/** Asymmetric so the icon and label look centred: the icon's box has empty margins. */
private val BUTTON_PADDING = PaddingValues(start = 12.dp, end = 18.dp)

/** Curve slots while measuring: the minimum duration; beyond it the curve is compressed to keep it all. */
private fun slots(seconds: IntRange): Int = (seconds.first * 1000 / Meter.STEP_MS).toInt()

@Composable
private fun TopBar(state: SpeedTestState, options: SpeedOptions, onCollapse: () -> Unit, onHistory: () -> Unit, onOptions: () -> Unit, simSwitch: @Composable () -> Unit) {
    val colors = appColors
    Row(Modifier.fillMaxWidth().padding(start = 6.dp, end = 6.dp, top = 4.dp, bottom = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        RoundButton(R.drawable.ic_arrow_down, stringResource(R.string.speed_collapse), onCollapse)
        Column(Modifier.weight(1f).padding(start = 4.dp)) {
            Text(stringResource(R.string.speed_title), style = AppType.xxl, color = colors.foreground, maxLines = 1)
            val through = when (state.transport) {
                Transport.CELLULAR -> stringResource(R.string.speed_network_cellular_short)
                Transport.WIFI -> stringResource(R.string.speed_network_wifi)
                Transport.OTHER -> stringResource(R.string.speed_network_other)
                null -> stringResource(if (options.cellularOnly) R.string.speed_network_cellular_short else R.string.speed_network_any)
            }
            val result = state.result
            val streams = when {
                state.testing && state.autoStreams -> streamsText(auto = true, state.streamsLive)
                result != null && state.phase == Phase.DONE && result.autoStreams && options.streams == SpeedOptions.AUTO_STREAMS ->
                    streamsText(auto = true, result.streams, result.upStreams)
                options.streams == SpeedOptions.AUTO_STREAMS -> streamsText(auto = true, null)
                else -> streamsText(auto = false, options.streams)
            }
            Text(
                listOf(through, streams).joinToString(" · "),
                style = AppType.xs,
                color = colors.mutedForeground,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        simSwitch()
        RoundButton(R.drawable.ic_history, stringResource(R.string.speed_history), onHistory)
        RoundButton(R.drawable.ic_settings, stringResource(R.string.speed_options), onOptions)
    }
}

@Composable
private fun streamsText(auto: Boolean, count: Int?, up: Int? = null): String = when {
    !auto -> stringResource(R.string.speed_streams_value, count ?: 0)
    count == null -> stringResource(R.string.speed_streams_auto)
    up == null -> stringResource(R.string.speed_streams_auto_value, count.toString())
    else -> stringResource(R.string.speed_streams_auto_value, "↓$count · ↑$up")
}

@Composable
private fun RoundButton(icon: Int, description: String, onClick: () -> Unit) {
    Box(Modifier.size(40.dp).pressable(onClick, shape = CircleShape, pressedScale = 0.9f), contentAlignment = Alignment.Center) {
        AppIcon(icon, tint = appColors.foreground, size = 20.dp, description = description)
    }
}

@Composable
private fun serverLine(server: SpeedServer, where: String?): String = when {
    // A provider's server found at the start (the nearest, or one of a city).
    server.kind.provider != null && where != null -> "$where · ${kindLabel(server.kind)}"
    server.listed -> "${server.location ?: server.base.host} · ${kindLabel(server.kind)}"
    server.builtIn && where != null -> stringResource(R.string.speed_cloudflare_at, where)
    server.builtIn -> stringResource(R.string.speed_cloudflare_nearest)
    else -> "${server.address} · ${kindLabel(server.kind)}"
}

@Composable
private fun kindLabel(kind: ServerKind): String = stringResource(
    kind.provider?.label ?: when (kind) {
        ServerKind.CLOUDFLARE -> R.string.speed_kind_cloudflare
        ServerKind.LIBRESPEED -> R.string.speed_kind_librespeed
        ServerKind.OPENSPEEDTEST -> R.string.speed_kind_openspeedtest
        else -> R.string.speed_kind_file
    },
)

@Composable
private fun failureText(state: SpeedTestState): String? {
    if (state.series?.end == SeriesEnd.LIMIT) return stringResource(R.string.speed_limit_reached)
    // Stopped mid-measurement: DONE with a partial result, but the failure is still STOPPED.
    if (state.phase != Phase.FAILED && !(state.phase == Phase.DONE && state.failure == Failure.STOPPED)) return null
    return when (state.failure) {
        Failure.STOPPED -> stringResource(R.string.speed_stopped)
        Failure.NO_CELLULAR -> stringResource(R.string.speed_no_cellular)
        Failure.NO_NETWORK -> stringResource(R.string.speed_no_network)
        Failure.VPN -> stringResource(R.string.speed_vpn)
        Failure.LOCAL_NETWORK -> stringResource(R.string.speed_local_network)
        Failure.RATE_LIMITED -> stringResource(R.string.speed_rate_limited)
        Failure.DAILY_LIMIT -> {
            val provider = state.server?.kind?.provider
            val next = state.detail?.toLongOrNull()
            stringResource(R.string.speed_daily_limit, provider?.let { stringResource(it.label) } ?: "—", provider?.testsPerDay ?: 0, next?.let { timeText(it) } ?: "—")
        }
        Failure.CONSENT -> stringResource(R.string.speed_consent_needed)
        Failure.SERVER, null -> stringResource(R.string.speed_server_failed, state.detail ?: "—")
    }
}

/** A time of day in the phone's format (14:05, 2:05 PM). */
@Composable
internal fun timeText(epochMs: Long): String = android.text.format.DateFormat.getTimeFormat(LocalContext.current).format(java.util.Date(epochMs))

/** Tests of the last 24 hours ([times]) against [limit], or when the next may start; read again every minute, as tests leave the 24 hours. */
@Composable
private fun DailyTestsLine(limit: Int, times: List<Long>) {
    val colors = appColors
    val now by produceState(System.currentTimeMillis(), times) {
        while (true) {
            value = System.currentTimeMillis()
            kotlinx.coroutines.delay(60_000)
        }
    }
    val used = DailyTests.recent(times, now).size
    val next = DailyTests.nextAt(times, limit, now)
    val text = if (next != null) stringResource(R.string.speed_tests_none_left, timeText(next)) else stringResource(R.string.speed_tests_used, used, limit)
    val tint by animateColorAsState(
        when {
            next != null -> colors.destructive
            limit - used <= DAILY_TESTS_FEW -> colors.amber
            else -> colors.mutedForeground
        },
        tween(250),
        label = "tests a day",
    )
    androidx.compose.animation.AnimatedContent(text, transitionSpec = { fadeIn(tween(220)) togetherWith fadeOut(tween(220)) }, label = "tests a day text") { shown ->
        Text(shown, style = AppType.xs, color = tint, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** Tests left from which the count warns. */
private const val DAILY_TESTS_FEW = 5

/** Also drawn by the modem map's TrackLabels. */
@Composable
internal fun DirectionMark(up: Boolean, tint: Color, size: Dp) {
    Canvas(Modifier.size(size)) {
        val line = (this.size.minDimension / 12f).coerceAtLeast(1.dp.toPx())
        val side = this.size.minDimension
        drawCircle(tint, radius = side / 2 - line / 2, style = Stroke(line))
        val x = center.x
        val top = side * 0.27f
        val bottom = side * 0.73f
        val tip = if (up) top else bottom
        val head = side * 0.17f
        val back = if (up) head else -head
        drawLine(tint, Offset(x, top), Offset(x, bottom), line, cap = StrokeCap.Round)
        drawLine(tint, Offset(x, tip), Offset(x - head, tip + back), line, cap = StrokeCap.Round)
        drawLine(tint, Offset(x, tip), Offset(x + head, tip + back), line, cap = StrokeCap.Round)
    }
}

// ───────────────────────────── The dial ─────────────────────────────

/** Dial marks by scale maximum, in the shown unit: evenly spaced on the dial, each step a wider span. */
private val SCALES = mapOf(
    // MB/s only (SpeedOptions.scales): 10 and 50 are 100 and 500 scaled down tenfold; 250 has even steps above 100.
    10 to floatArrayOf(0f, 0.1f, 0.5f, 1f, 2f, 3f, 5f, 7.5f, 10f),
    50 to floatArrayOf(0f, 0.5f, 1f, 2.5f, 5f, 10f, 15f, 30f, 50f),
    250 to floatArrayOf(0f, 5f, 10f, 25f, 50f, 100f, 150f, 200f, 250f),
    100 to floatArrayOf(0f, 1f, 5f, 10f, 20f, 30f, 50f, 75f, 100f),
    500 to floatArrayOf(0f, 5f, 10f, 25f, 50f, 100f, 150f, 300f, 500f),
    1000 to floatArrayOf(0f, 5f, 10f, 50f, 100f, 250f, 500f, 750f, 1000f),
    2000 to floatArrayOf(0f, 10f, 50f, 100f, 250f, 500f, 1000f, 1500f, 2000f),
    5000 to floatArrayOf(0f, 10f, 100f, 250f, 500f, 1000f, 2000f, 3000f, 5000f),
)

/** Marks of the set scale or, for 0 (auto), of the smallest of [unit]'s scales that fits [peak]. */
private fun marksFor(scale: Int, unit: SpeedUnit, peak: Float): FloatArray {
    if (scale != 0) SCALES[scale]?.let { return it }
    val tops = SpeedOptions.scales(unit).filter { it != 0 }
    return SCALES.getValue(tops.firstOrNull { it >= peak } ?: tops.last())
}

private fun dialShare(value: Float, marks: FloatArray): Float {
    if (value <= 0f) return 0f
    val last = marks.size - 1
    for (i in 0 until last) {
        if (value <= marks[i + 1]) return (i + (value - marks[i]) / (marks[i + 1] - marks[i])) / last
    }
    return 1f
}

/** The dial spans 270°, from lower left to lower right. */
private const val DIAL_START = 135f
private const val DIAL_SWEEP = 270f

@Composable
private fun Dial(state: SpeedTestState, options: SpeedOptions, modifier: Modifier) {
    val colors = appColors
    val measurer = rememberTextMeasurer()
    val unit = options.unit
    val moving = state.phase == Phase.DOWNLOAD || state.phase == Phase.UPLOAD
    val upload = showsUpload(state)
    val value = if (moving) (state.liveBps / unit.bitsPerUnit).toFloat().coerceAtLeast(0f) else 0f
    val running = runningSpeed(state, unit)
    val peak = maxOf(
        value,
        ((state.downBps ?: 0.0) / unit.bitsPerUnit).toFloat(),
        ((state.upBps ?: 0.0) / unit.bitsPerUnit).toFloat(),
        ((state.downCurve.maxOrNull() ?: 0f) * 1e6 / unit.bitsPerUnit).toFloat(),
        ((state.upCurve.maxOrNull() ?: 0f) * 1e6 / unit.bitsPerUnit).toFloat(),
    )
    val marks = marksFor(options.scale, unit, peak)
    // Stiff spring so the needle doesn't lag behind the figure.
    val share by animateFloatAsState(dialShare(running, marks), spring(dampingRatio = 1f, stiffness = 2500f, visibilityThreshold = 0.0005f), label = "dial")
    val needleShown by animateFloatAsState(if (state.testing || running > 0.001f) 1f else 0f, tween(250), label = "needle")
    val seeking = seekLight(state.phase == Phase.CONNECTING)
    val tint = if (upload) UP else DOWN
    val arcColors = if (upload) UP_ARC else DOWN_ARC
    val track = colors.foreground.copy(alpha = if (colors.isDark) 0.09f else 0.07f)
    val needle = colors.foreground
    val passedStyle = AppType.xs.copy(fontWeight = FontWeight(700), fontFeatureSettings = "tnum", color = colors.foreground)
    val aheadStyle = passedStyle.copy(color = colors.mutedForeground)
    BoxWithConstraints(modifier) {
        // The arc's ends sit sin 45° × radius below the centre; size the dial so all of it fits the height.
        val fit = minOf(maxWidth / 2 - 4.dp, (maxHeight - 6.dp) / 1.78f)
        val stroke = (fit * 0.15f).coerceIn(14.dp, 24.dp)
        val radius = fit - stroke / 2
        val middle = 3.dp + stroke / 2 + radius
        Canvas(Modifier.fillMaxSize()) {
            val stroke = stroke.toPx()
            val radius = radius.toPx()
            val center = Offset(size.width / 2, middle.toPx())
            val topLeft = Offset(center.x - radius, center.y - radius)
            val arc = Size(radius * 2, radius * 2)
            val filled = DIAL_SWEEP * share
            // The gradient spans the whole arc, so a slow speed shows only the first colour.
            val gradient = Brush.sweepGradient(
                0f to arcColors[0], DIAL_SWEEP / 720f to arcColors[1], DIAL_SWEEP / 360f * 0.85f to arcColors[2], 1f to arcColors[2],
                center = center,
            )
            // Rotated by the arc's start so the gradient's 0 is where the arc begins.
            rotate(DIAL_START, center) { drawArc(track, 0f, DIAL_SWEEP, false, topLeft, arc, style = Stroke(stroke, cap = StrokeCap.Butt)) }
            if (seeking != null) {
                // Only the part of the light on the track is drawn; the rest of its round is in the gap.
                val from = maxOf(0f, seeking - SEEK_TAIL)
                val to = minOf(seeking, DIAL_SWEEP)
                if (to - from > 0.5f) {
                    val glow = arcColors[1]
                    fun at(angle: Float) = glow.copy(alpha = ((angle - seeking + SEEK_TAIL) / SEEK_TAIL).coerceIn(0f, 1f))
                    val light = Brush.sweepGradient(0f to at(from), from / 360f to at(from), to / 360f to at(to), 1f to at(to), center = center)
                    rotate(DIAL_START, center) { drawArc(light, from, to - from, false, topLeft, arc, style = Stroke(stroke, cap = StrokeCap.Butt)) }
                }
            }
            if (filled > 0.3f) {
                // Inward glow: the filled wedge in arc colours, masked to fade towards the centre (mask not rotated).
                val inner = radius - stroke / 2
                drawContext.canvas.saveLayer(Rect(Offset.Zero, size), Paint())
                rotate(DIAL_START, center) { drawArc(gradient, 0f, filled, true, topLeft, arc) }
                drawRect(
                    Brush.radialGradient(
                        0f to Color.Transparent, 0.62f to Color.Transparent, 0.86f to Color.Black.copy(alpha = 0.10f),
                        0.995f to Color.Black.copy(alpha = if (colors.isDark) 0.34f else 0.26f), 1f to Color.Transparent,
                        center = center, radius = inner,
                    ),
                    blendMode = BlendMode.DstIn,
                )
                drawContext.canvas.restore()
                rotate(DIAL_START, center) { drawArc(gradient, 0f, filled, false, topLeft, arc, style = Stroke(stroke, cap = StrokeCap.Butt)) }
            }
            val last = marks.size - 1
            val labels = radius - stroke / 2 - 16.dp.toPx()
            marks.forEachIndexed { index, mark ->
                val at = index.toFloat() / last
                val angle = Math.toRadians((DIAL_START + DIAL_SWEEP * at).toDouble())
                val layout = measurer.measure(markText(mark), if (moving && at <= share + 0.001f) passedStyle else aheadStyle)
                val x = center.x + cos(angle).toFloat() * labels
                val y = center.y + sin(angle).toFloat() * labels
                drawText(layout, topLeft = Offset(x - layout.size.width / 2f, y - layout.size.height / 2f))
            }
            if (needleShown <= 0f) return@Canvas
            val angle = Math.toRadians((DIAL_START + filled).toDouble())
            val along = Offset(cos(angle).toFloat(), sin(angle).toFloat())
            val across = Offset(-along.y, along.x)
            val tip = center + along * (labels - 10.dp.toPx())
            val root = radius * 0.062f
            val point = radius * 0.04f
            val bar = Path().apply {
                moveTo((center + across * root).x, (center + across * root).y)
                lineTo((tip + across * point).x, (tip + across * point).y)
                lineTo((tip - across * point).x, (tip - across * point).y)
                lineTo((center - across * root).x, (center - across * root).y)
                close()
            }
            drawPath(
                bar,
                Brush.linearGradient(
                    0f to needle.copy(alpha = 0.04f), 0.4f to needle.copy(alpha = 0.3f), 0.75f to needle.copy(alpha = 0.72f), 1f to needle,
                    start = center, end = tip,
                ),
                alpha = needleShown,
            )
        }
        // Low between the arc's ends: the needle never points below 45°, so it passes above the figure.
        Column(Modifier.align(Alignment.TopCenter).offset(y = middle + radius * 0.25f + 9.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            val done = state.phase == Phase.DONE || state.phase == Phase.FAILED
            val ping by animateFloatAsState((state.pingLive ?: 0.0).toFloat(), spring(dampingRatio = 1f, stiffness = 300f), label = "ping")
            val shows = when {
                state.phase == Phase.IDLE -> DialFigure.NONE
                state.phase == Phase.CONNECTING -> DialFigure.CONNECTING
                state.phase == Phase.PING -> DialFigure.PING
                done && running <= 0f -> DialFigure.RESULT
                else -> DialFigure.SPEED
            }
            // The figure must fit between the first and last marks, so 1000+ is drawn smaller. Digits are tabular,
            // so the size only changes when a digit is added.
            val density = LocalDensity.current
            val room = with(density) { ((radius - stroke / 2 - 16.dp) * 1.414f - 44.dp).toPx() }
            Crossfade(shows to state.downBps.takeIf { shows == DialFigure.RESULT }, animationSpec = tween(280), label = "figure") { (figure, result) ->
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    val text = when (figure) {
                        DialFigure.NONE -> "—"
                        DialFigure.CONNECTING -> "…"
                        DialFigure.PING -> if (state.pingLive == null) "…" else msText(ping.toDouble())
                        DialFigure.SPEED -> runningText(running)
                        DialFigure.RESULT -> result?.let { speedText(it, unit) } ?: "—"
                    }
                    val style = if (text == "—" || text == "…") DIAL_PLACEHOLDER_STYLE else FIGURE_STYLE
                    val wide = measurer.measure(text, style).size.width
                    val fit = if (wide > room && wide > 0) (room / wide).coerceIn(0.6f, 1f) else 1f
                    // The font sits digits high in the line; shift them down to the dial's centre.
                    Text(
                        text,
                        style = style.copy(fontSize = style.fontSize * fit, lineHeight = style.lineHeight * fit),
                        color = colors.foreground,
                        maxLines = 1,
                        modifier = Modifier.offset(y = 4.dp * fit),
                    )
                    // Pull the unit up under the figure: digits have no descenders.
                    Row(Modifier.offset(y = (-3).dp * fit), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                        when (figure) {
                            DialFigure.PING -> Text(stringResource(R.string.speed_ms), style = AppType.sm, color = colors.mutedForeground)
                            DialFigure.CONNECTING -> Text("", style = AppType.sm)
                            DialFigure.SPEED -> {
                                DirectionMark(upload, tint, 14.dp)
                                Text(unitText(unit), style = AppType.sm, color = colors.mutedForeground)
                            }
                            DialFigure.RESULT -> {
                                if (result != null) DirectionMark(false, DOWN, 14.dp)
                                Text(unitText(unit), style = AppType.sm, color = colors.mutedForeground)
                            }
                            DialFigure.NONE -> Text(unitText(unit), style = AppType.sm, color = colors.mutedForeground)
                        }
                    }
                }
            }
        }
    }
}

private val DIAL_PLACEHOLDER_STYLE = AppType.xxl.copy(
    fontFamily = FontFamily(Font(R.font.roboto_flex_figures)),
    fontWeight = FontWeight.Normal,
    fontSize = 42.8.sp,
    lineHeight = 45.sp,
    letterSpacing = 0.03.em,
)

/** Dial figure style in the dial face in use ([DialFigures.shown]). */
private val FIGURE_STYLE = DialFigures.shown.let { face ->
    DIAL_PLACEHOLDER_STYLE.copy(fontFamily = FontFamily(Font(face.font)), fontSize = face.sizeSp.sp, letterSpacing = face.trackingEm.em)
}

private enum class DialFigure { NONE, CONNECTING, PING, SPEED, RESULT }

/** Length of the light that runs along the track while connecting, degrees. */
private const val SEEK_TAIL = 70f

/** One round of the light, including the dial's gap. */
private const val SEEK_ROUND_MS = 1500f

/** Pace variation over a round: fastest over the arc's middle, slowest in the gap. */
private const val SEEK_SWAY = 0.3f

/** Head position at the start of a round (slowest point): in the gap, just before re-entering the arc. */
private const val SEEK_FROM = 350f

/**
 * Head position of the connecting light, degrees from the arc's start (0…360), or null. It circles through the gap as
 * if the track were a ring; when connecting ends it runs on until it has left the arc instead of vanishing mid-way.
 */
@Composable
private fun seekLight(connecting: Boolean): Float? {
    // Distance travelled in rounds; negative = no light.
    var rounds by remember { mutableFloatStateOf(-1f) }
    LaunchedEffect(connecting) {
        if (rounds < 0f) {
            if (!connecting) return@LaunchedEffect
            rounds = 0f
        }
        // Connecting over: run on until the tail has left the arc (stop at once if it already has).
        val out = DIAL_SWEEP + SEEK_TAIL
        val end = if (connecting) Float.MAX_VALUE else {
            val head = seekHead(rounds)
            val passed = kotlin.math.floor((head - out) / 360f) * 360f + out
            if (head - passed < 360f - out) {
                rounds = -1f
                return@LaunchedEffect
            }
            passed + 360f
        }
        var last = withFrameNanos { it }
        while (true) {
            val now = withFrameNanos { it }
            rounds += (now - last) / 1e6f / SEEK_ROUND_MS
            last = now
            // Wrap to keep the value small; a whole round is the same position.
            if (connecting && rounds >= 1f) rounds -= 1f
            if (seekHead(rounds) >= end) {
                rounds = -1f
                return@LaunchedEffect
            }
        }
    }
    return if (rounds < 0f) null else seekHead(rounds) % 360f
}

/** Head position after [rounds], degrees from the arc's start (not wrapped); slower in the gap, faster over the arc. */
private fun seekHead(rounds: Float): Float =
    SEEK_FROM + 360f * (rounds - SEEK_SWAY * sin(2 * Math.PI.toFloat() * rounds) / (2 * Math.PI.toFloat()))

/** True once the upload has a speed (before that the download sweeps back to 0), and after the test. */
private fun showsUpload(state: SpeedTestState): Boolean = when (state.phase) {
    Phase.UPLOAD -> state.upCurve.any { it >= 0f }
    Phase.DONE, Phase.FAILED -> state.upCurve.any { it >= 0f }
    else -> false
}

/** The speed the figure and the needle go to, in [unit]; null: none is measured, and they go back to 0. */
private fun measuredSpeed(state: SpeedTestState, unit: SpeedUnit): Float? {
    // A stop by hand lets the needle go back from the tap, as at a test's own end.
    val measuring = (state.phase == Phase.DOWNLOAD || state.phase == Phase.UPLOAD) && state.liveBps >= 0 && !state.stopping
    return if (measuring) (state.liveBps / unit.bitsPerUnit).toFloat() else null
}

/**
 * [runningSpeed] as the bar's text: its digits roll at [ROLL_MS] a frame, not at the display's rate, since the bar stays
 * on screen for a whole series of tests.
 */
@Composable
private fun rollingText(state: SpeedTestState, unit: SpeedUnit): String {
    val measured = measuredSpeed(state, unit)
    val value = remember { Animatable(measured ?: 0f) }
    LaunchedEffect(measured) {
        withContext(SparseFrames(coroutineContext[MonotonicFrameClock]!!, ROLL_MS)) {
            value.animateTo(measured ?: 0f, if (measured != null) spring(dampingRatio = 1f, stiffness = 110f) else tween(1100, easing = FastOutSlowInEasing))
        }
    }
    val text by remember { derivedStateOf { runningText(value.value) } }
    return text
}

/** A new figure this often is as fast as digits can be read, ms. */
private const val ROLL_MS = 50L

/**
 * Animated live speed in [unit]: readings arrive five times a second and the figure moves between them every frame.
 * When a direction ends (or has no speed yet), it sweeps back to 0 in about a second.
 */
@Composable
private fun runningSpeed(state: SpeedTestState, unit: SpeedUnit): Float {
    val measured = measuredSpeed(state, unit)
    val measuring = measured != null
    val target = measured ?: 0f
    val value by animateFloatAsState(
        target,
        if (measuring) spring(dampingRatio = 1f, stiffness = 110f) else tween(1100, easing = FastOutSlowInEasing),
        label = "running",
    )
    return value
}

/** Live speed with one decimal, so the last digit visibly moves. */
private fun runningText(value: Float): String = String.format(Locale.getDefault(), "%.1f", value.coerceAtLeast(0f))

private fun markText(mark: Float): String = if (mark == mark.toInt().toFloat()) mark.toInt().toString() else mark.toString()

// ───────────────────────────── Figures, curves, the cell ─────────────────────────────

/** Loaded latency per direction: the result, or the latest sample while [downLive]/[upLive]; [shown] once possible. */
private class Loaded(val down: Double?, val up: Double?, val downLive: Boolean = false, val upLive: Boolean = false, val shown: Boolean = true)

/** One ping column; [ms] is the interquartile mean. */
private class PingColumn(val ms: Double?, val low: Double?, val high: Double?, val jitter: Double?)

/** A past test's pings; [lossShown] for provider servers that may measure packet loss (percent). */
private class Pings(
    val idle: PingColumn,
    val down: PingColumn,
    val up: PingColumn,
    val loss: Double?,
    val lossShown: Boolean,
    val shown: Boolean = true,
)

/** Bytes per direction, counting while [downLive]/[upLive]; [shown] as for [Loaded]. */
private class Traffic(val down: Long?, val up: Long?, val downLive: Boolean = false, val upLive: Boolean = false, val shown: Boolean = true)

/** A direction's gauge maximum and average over its whole time, bit/s; [live] while still measured. */
private class PeakAverage(val up: Boolean, val peak: Double?, val average: Double?, val live: Boolean = false)

@Composable
private fun Figures(
    pingMs: Double?,
    jitterMs: Double?,
    downBps: Double?,
    upBps: Double?,
    uploads: Boolean,
    unit: SpeedUnit,
    loaded: Loaded? = null,
    pings: Pings? = null,
    traffic: Traffic? = null,
) {
    val colors = appColors
    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Figure(stringResource(R.string.speed_ping), pingMs?.let(::msText), stringResource(R.string.speed_ms), null, Modifier.weight(0.8f))
        Figure(stringResource(R.string.speed_jitter), jitterMs?.let(::msText), stringResource(R.string.speed_ms), null, Modifier.weight(0.8f))
        Figure(stringResource(R.string.speed_download), downBps?.let { speedText(it, unit) }, unitText(unit), false, Modifier.weight(1.1f))
        Figure(stringResource(R.string.speed_upload), if (uploads) upBps?.let { speedText(it, unit) } else null, unitText(unit), true, Modifier.weight(1.1f))
    }
    val opening = fadeIn(tween(220)) + expandVertically(tween(260))
    val closing = fadeOut(tween(160)) + shrinkVertically(tween(220))
    val lastPings = remember { mutableStateOf<Pings?>(null) }
    if (pings != null && pings.shown) lastPings.value = pings
    AnimatedVisibility(pings != null && pings.shown, enter = opening, exit = closing) {
        val table = lastPings.value ?: return@AnimatedVisibility
        Column {
            Hairline(colors.border.copy(alpha = colors.border.alpha * 0.6f))
            PingTable(table, uploads)
        }
    }
    val ms = stringResource(R.string.speed_ms)
    val rows = buildList {
        if (loaded != null && loaded.shown) {
            add(SideRow(stringResource(R.string.speed_loaded_ping), loaded.down?.let { "${msText(it)} $ms" }, loaded.up?.let { "${msText(it)} $ms" }, loaded.downLive, loaded.upLive))
        }
        if (traffic != null && traffic.shown) {
            add(SideRow(stringResource(R.string.speed_traffic), traffic.down?.let { megabytesText(it) }, traffic.up?.let { megabytesText(it) }, traffic.downLive, traffic.upLive))
        }
    }
    val lastRows = remember { mutableStateOf(rows) }
    if (rows.isNotEmpty()) lastRows.value = rows
    AnimatedVisibility(rows.isNotEmpty(), enter = opening, exit = closing) {
        Column {
            Hairline(colors.border.copy(alpha = colors.border.alpha * 0.6f))
            // Same columns as the figures; the zero-width spacer keeps the gap between ping and jitter.
            Column(Modifier.padding(vertical = 4.dp)) {
                for (row in lastRows.value) {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 5.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(row.label, style = AppType.px11, color = colors.mutedForeground, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1.6f))
                        Spacer(Modifier.width(0.dp))
                        SideValue(false, row.down, row.downLive, Modifier.weight(1.1f))
                        if (uploads) SideValue(true, row.up, row.upLive, Modifier.weight(1.1f)) else Spacer(Modifier.weight(1.1f))
                    }
                }
            }
        }
    }
}

/** Missing values (older results, servers that don't measure loss) show as a dash. */
@Composable
private fun PingTable(pings: Pings, uploads: Boolean) {
    val colors = appColors
    val head = AppType.px11
    @Composable
    fun Line(content: @Composable RowScope.() -> Unit) = Row(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 3.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
        content = content,
    )
    @Composable
    fun RowScope.Head(up: Boolean?, text: String, weight: Float) = Row(Modifier.weight(weight), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        if (up != null) DirectionMark(up, if (up) UP else DOWN, 12.dp)
        Text(text, style = head, color = colors.mutedForeground, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
    @Composable
    fun RowScope.Value(text: String?, strong: Boolean, weight: Float) {
        val style = (if (strong) AppType.xsSemibold else AppType.px11.copy(fontWeight = FontWeight(600))).copy(fontFeatureSettings = "tnum")
        Text(text ?: "—", style = style, color = if (text != null) colors.foreground else colors.mutedForeground, maxLines = 1, modifier = Modifier.weight(weight))
    }
    val loaded = stringResource(R.string.speed_ping_loaded)
    Column(Modifier.padding(top = 7.dp, bottom = 8.dp)) {
        Line {
            Head(null, stringResource(R.string.speed_ms), 0.8f)
            Head(null, stringResource(R.string.speed_ping_idle), 0.8f)
            Head(false, loaded, 1.1f)
            if (uploads) Head(true, loaded, 1.1f) else Spacer(Modifier.weight(1.1f))
        }
        val lines = listOf<Pair<Int, (PingColumn) -> Double?>>(
            R.string.speed_ping to { it.ms },
            R.string.speed_ping_low to { it.low },
            R.string.speed_ping_high to { it.high },
            R.string.speed_jitter to { it.jitter },
        )
        for ((index, line) in lines.withIndex()) {
            val (name, of) = line
            val strong = index == 0
            Line {
                Text(stringResource(name), style = head, color = colors.mutedForeground, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(0.8f))
                Value(of(pings.idle)?.let(::msText), strong, 0.8f)
                Value(of(pings.down)?.let(::msText), strong, 1.1f)
                if (uploads) Value(of(pings.up)?.let(::msText), strong, 1.1f) else Spacer(Modifier.weight(1.1f))
            }
        }
        if (pings.lossShown) {
            // Loss is per test, not per direction, so it goes in the idle column.
            Line {
                Text(stringResource(R.string.speed_packet_loss), style = head, color = colors.mutedForeground, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(0.8f))
                Value(pings.loss?.let { lossText(it) }, strong = true, 0.8f)
                Spacer(Modifier.weight(1.1f))
                Spacer(Modifier.weight(1.1f))
            }
        }
    }
}

@Composable
private fun lossText(percent: Double): String =
    stringResource(R.string.speed_percent, NumberFormat.getNumberInstance().apply {
        minimumFractionDigits = 1
        maximumFractionDigits = 1
    }.format(percent))

/** Uses a smaller type size to fit a phone; if it still doesn't fit, the unit is shown only after the averages. */
@Composable
private fun PeakAverageLines(lines: List<PeakAverage>, unit: SpeedUnit) {
    if (lines.isEmpty()) return
    val colors = appColors
    val unitName = unitText(unit)
    val peakWord = stringResource(R.string.speed_peak)
    val averageWord = stringResource(R.string.speed_average)
    val label = AppType.px11.copy(color = colors.mutedForeground)
    fun stat(word: String, figure: Double?, withUnit: Boolean, live: Boolean) = buildAnnotatedString {
        withStyle(label.toSpanStyle()) { append(word); append(" ") }
        val value = AppType.px11.copy(fontWeight = FontWeight(600), fontFeatureSettings = "tnum", color = if (live) colors.mutedForeground else colors.foreground)
        withStyle(value.toSpanStyle()) { append(figure?.let { speedText(it, unit) + if (withUnit) " $unitName" else "" } ?: "—") }
    }
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    BoxWithConstraints(Modifier.fillMaxWidth().padding(start = 14.dp, end = 14.dp, top = 12.dp)) {
        // Each direction's mark, peak and average, plus the minimum gap between directions.
        fun width(withUnits: Boolean): Dp = with(density) {
            lines.sumOf { line ->
                val peak = measurer.measure(stat(peakWord, line.peak, withUnits, line.live), AppType.px11, maxLines = 1).size.width
                val average = measurer.measure(stat(averageWord, line.average, true, line.live), AppType.px11, maxLines = 1).size.width
                (peak + average).toDouble()
            }.toFloat().toDp()
        } + (MARK_SIZE + MARK_GAP + STAT_GAP) * lines.size + DIRECTION_GAP * (lines.size - 1)
        val units = width(withUnits = true) <= maxWidth
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            for ((index, line) in lines.withIndex()) {
                if (index > 0) Spacer(Modifier.weight(1f).widthIn(min = DIRECTION_GAP))
                DirectionMark(line.up, if (line.up) UP else DOWN, MARK_SIZE)
                Spacer(Modifier.width(MARK_GAP))
                Text(stat(peakWord, line.peak, units, line.live), style = AppType.px11, maxLines = 1, softWrap = false)
                Spacer(Modifier.width(STAT_GAP))
                Text(stat(averageWord, line.average, true, line.live), style = AppType.px11, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

private class SimPeakAverage(
    val slot: Int,
    val downPeak: Double?,
    val downAverage: Double?,
    val upPeak: Double?,
    val upAverage: Double?,
    val downLive: Boolean,
    val upLive: Boolean,
    val selected: Boolean,
    val pickable: Boolean,
)

@Composable
private fun SimPeakAverages(rows: List<SimPeakAverage>, unit: SpeedUnit, uploads: Boolean, onPick: ((Int) -> Unit)?) {
    val colors = appColors
    val peakWord = stringResource(R.string.speed_peak)
    val averageWord = stringResource(R.string.speed_average)
    val label = AppType.px11
    val shape = RoundedCornerShape(8.dp)
    // Indent values past the direction mark so they line up with the labels.
    val pastMark = MARK_SIZE + MARK_GAP
    Column(Modifier.fillMaxWidth().padding(start = 8.dp, end = 8.dp, top = 8.dp)) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(unitText(unit), style = label, color = colors.mutedForeground, maxLines = 1, modifier = Modifier.width(SIM_COLUMN))
            Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                DirectionMark(false, DOWN, MARK_SIZE)
                Spacer(Modifier.width(MARK_GAP))
                Text(peakWord, style = label, color = colors.mutedForeground, maxLines = 1)
            }
            Text(averageWord, style = label, color = colors.mutedForeground, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            if (uploads) {
                Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                    DirectionMark(true, UP, MARK_SIZE)
                    Spacer(Modifier.width(MARK_GAP))
                    Text(peakWord, style = label, color = colors.mutedForeground, maxLines = 1)
                }
                Text(averageWord, style = label, color = colors.mutedForeground, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            }
        }
        for (row in rows) {
            val fill by animateColorAsState(if (row.selected) colors.foreground.copy(alpha = 0.06f) else colors.foreground.copy(alpha = 0f), tween(200), label = "simRow")
            Row(
                Modifier.fillMaxWidth()
                    .then(if (row.pickable && onPick != null) Modifier.pressable({ onPick(row.slot) }, shape = shape, pressedScale = 0.98f) else Modifier)
                    .background(fill, shape)
                    .padding(horizontal = 6.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("SIM ${row.slot + 1}", style = AppType.xsSemibold, color = if (row.selected) colors.foreground else colors.mutedForeground, maxLines = 1, modifier = Modifier.width(SIM_COLUMN))
                @Composable
                fun Value(bps: Double?, live: Boolean, modifier: Modifier) = Text(
                    bps?.let { speedText(it, unit) } ?: "—",
                    style = AppType.xsSemibold.copy(fontFeatureSettings = "tnum"),
                    color = if (row.selected && !live && bps != null) colors.foreground else colors.mutedForeground,
                    maxLines = 1,
                    modifier = modifier,
                )
                Value(row.downPeak, row.downLive, Modifier.weight(1f).padding(start = pastMark))
                Value(row.downAverage, row.downLive, Modifier.weight(1f))
                if (uploads) {
                    Value(row.upPeak, row.upLive, Modifier.weight(1f).padding(start = pastMark))
                    Value(row.upAverage, row.upLive, Modifier.weight(1f))
                }
            }
        }
    }
}

private val SIM_COLUMN = 48.dp

private val MARK_SIZE = 12.dp
private val MARK_GAP = 4.dp
private val STAT_GAP = 10.dp
private val DIRECTION_GAP = 16.dp

/** Whole decimal megabytes, never GB. */
@Composable
private fun megabytesText(bytes: Long): String =
    stringResource(R.string.speed_megabytes, NumberFormat.getIntegerInstance().format(Math.round(bytes / 1e6)))

private class SideRow(val label: String, val down: String?, val up: String?, val downLive: Boolean = false, val upLive: Boolean = false)

@Composable
private fun SideValue(up: Boolean, text: String?, live: Boolean, modifier: Modifier) {
    val colors = appColors
    Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        DirectionMark(up, if (up) UP else DOWN, 12.dp)
        Text(
            text ?: "—",
            style = AppType.xsSemibold.copy(fontFeatureSettings = "tnum"),
            color = if (text != null && !live) colors.foreground else colors.mutedForeground,
            maxLines = 1,
        )
    }
}

/** [up] null: no direction mark. */
@Composable
private fun Figure(label: String, value: String?, unit: String, up: Boolean?, modifier: Modifier) {
    val colors = appColors
    Column(modifier) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            if (up != null) DirectionMark(up, if (up) UP else DOWN, 12.dp)
            Text(label, style = AppType.px11, color = colors.mutedForeground, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Crossfade(value ?: "—", animationSpec = tween(300), label = "figure") { text ->
            Text(text, style = AppType.xl.copy(fontFeatureSettings = "tnum"), color = colors.foreground, maxLines = 1)
        }
        Text(unit, style = AppType.px10, color = colors.mutedForeground, maxLines = 1)
    }
}

/**
 * Both directions on one scale, each spanning the full width from its first known point (the upload's hidden first
 * second doesn't shift it; durations may differ). While measured, a curve fills [downSlots] / [upSlots] points.
 */
@Composable
private fun Curves(
    down: List<Float>,
    up: List<Float>,
    unit: SpeedUnit,
    modifier: Modifier,
    downSlots: Int = 0,
    upSlots: Int = 0,
    live: Boolean = false,
    /** Another test's curves (the other SIM's, or the one before in a series), drawn underneath on the same scale. */
    ghostDown: List<Float> = emptyList(),
    ghostUp: List<Float> = emptyList(),
) {
    val colors = appColors
    val measurer = rememberTextMeasurer()
    // Curves are stored in Mbit/s.
    val factor = (1e6 / unit.bitsPerUnit).toFloat()
    val nice = niceTop(listOf(down, up, ghostDown, ghostUp).maxOf { it.maxOrNull() ?: 0f } * factor)
    // While measuring, each curve grows towards its newest point over one step, and the scale eases up.
    val step = tween<Float>(Meter.STEP_MS.toInt(), easing = LinearEasing)
    val downHead by animateFloatAsState(down.size.toFloat(), if (live) step else snap(), label = "downHead")
    val upHead by animateFloatAsState(up.size.toFloat(), if (live) step else snap(), label = "upHead")
    val topShown by animateFloatAsState(nice, if (live) tween(500, easing = FastOutSlowInEasing) else snap(), label = "top")
    val top = if (live) topShown.coerceAtLeast(nice * 0.5f) else nice
    val grid = colors.foreground.copy(alpha = 0.07f)
    val labelStyle = AppType.px10.copy(color = colors.mutedForeground)
    val downColor = DOWN
    Canvas(modifier) {
        val label = measurer.measure(axisText(top), labelStyle)
        val left = label.size.width + 6.dp.toPx()
        val width = size.width - left
        for (step in 0..2) {
            val y = size.height * step / 2
            drawLine(grid, Offset(left, y), Offset(size.width, y), 1.dp.toPx())
        }
        drawText(label, topLeft = Offset(0f, 0f))
        val half = measurer.measure(axisText(top / 2), labelStyle)
        drawText(half, topLeft = Offset(0f, size.height / 2 - half.size.height / 2f))
        fun line(points: List<Float>, color: Color, slots: Int, head: Float, faint: Boolean = false) {
            val first = points.indexOfFirst { it >= 0f }
            // Drawn up to the newest point, or part of the way while measuring.
            val end = head.coerceIn(0f, points.size.toFloat()) - 1f
            if (first < 0 || end - first < 1f) return
            val count = max(end + 1f - first, slots.toFloat())
            fun x(index: Float) = left + width * (index - first) / (count - 1f).coerceAtLeast(1f)
            fun y(value: Float) = size.height - size.height * (value.coerceAtLeast(0f) * factor / top).coerceIn(0f, 1f)
            val path = Path()
            val whole = end.toInt()
            path.moveTo(x(first.toFloat()), y(points[first]))
            // Long tests have more points than pixels (an hour: 18 000), so each drawn point averages about a pixel's
            // worth, with runs counted from the first point so they stay put as the curve grows.
            val stride = ceil((whole - first + 1f) / width.coerceAtLeast(1f)).toInt().coerceAtLeast(1)
            var from = first + 1
            while (from <= whole) {
                val until = minOf(from + stride, whole + 1)
                var sum = 0f
                for (index in from until until) sum += points[index].coerceAtLeast(0f)
                path.lineTo(x((from + until - 1) / 2f), y(sum / (until - from)))
                from = until
            }
            val part = end - whole
            if (part > 0f && whole + 1 < points.size) {
                val value = points[whole] + (points[whole + 1].coerceAtLeast(0f) - points[whole]) * part
                path.lineTo(x(end), y(value))
            }
            val fill = Path().apply {
                addPath(path)
                lineTo(x(end), size.height)
                lineTo(x(first.toFloat()), size.height)
                close()
            }
            if (faint) {
                drawPath(path, color.copy(alpha = GHOST_ALPHA), style = Stroke(1.5.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
                return
            }
            drawPath(fill, color.copy(alpha = 0.14f))
            drawPath(path, color, style = Stroke(2.dp.toPx(), cap = StrokeCap.Round))
        }
        line(ghostDown, downColor, 0, ghostDown.size.toFloat(), faint = true)
        line(ghostUp, UP, 0, ghostUp.size.toFloat(), faint = true)
        line(down, downColor, downSlots, if (live) downHead else down.size.toFloat())
        line(up, UP, upSlots, if (live) upHead else up.size.toFloat())
    }
}

private const val GHOST_ALPHA = 0.32f

/** The mode (named as modeTitle does) and every carrier's band. */
internal fun cellTitle(cell: TestCell): String {
    val bands = cell.bands.ifEmpty { listOfNotNull(cell.band, cell.nrBand) }.map(::bandLabel)
    return listOfNotNull(cellMode(cell, bands), bands.joinToString(" + ").ifEmpty { null }).joinToString(" · ")
}

/**
 * The mode named as modeTitle does, from the most carriers seen in the test: NSA counts NR then LTE carriers, NR-DC
 * the master then the secondary group, both only where a side aggregates. "LTE CA" when Android reported aggregation
 * without the carriers (no root).
 */
private fun cellMode(cell: TestCell, bands: List<String>): String {
    val nr = bands.count { it.startsWith("n") }
    val lte = bands.size - nr
    return when (cell.rat) {
        Rat.NR -> if (cell.scg > 0) {
            val mcg = (nr - cell.scg).coerceAtLeast(1)
            "NR-DC" + if (mcg >= 2 || cell.scg >= 2) " $mcg+${cell.scg}CA" else ""
        } else "NR-SA" + if (nr >= 2) " ${nr}xCA" else ""
        Rat.LTE -> when {
            // NSA has an NR leg even when its cell wasn't read.
            nr > 0 || cell.mode == NetworkMode.NR_NSA.label -> {
                val nrCount = nr.coerceAtLeast(1)
                val lteCount = lte.coerceAtLeast(1)
                "NR-NSA" + if (nrCount >= 2 || lteCount >= 2) " $nrCount+${lteCount}CA" else ""
            }
            lte >= 2 -> "LTE ${lte}xCA"
            cell.mode == NetworkMode.LTE_CA.label -> "LTE CA"
            else -> "LTE"
        }
        Rat.WCDMA -> "WCDMA"
        Rat.GSM -> "GSM"
        Rat.CDMA -> "CDMA"
        Rat.EVDO -> "1xEV"
    }
}

internal fun cellIdentity(cell: TestCell): String {
    val channel = when (cell.rat) {
        Rat.LTE -> "EARFCN"
        Rat.NR -> "ARFCN"
        Rat.WCDMA -> "UARFCN"
        Rat.CDMA, Rat.EVDO -> "CH"
        else -> "ARFCN"
    }
    val id = when {
        cell.enb != null -> "eNB " + hideId("${cell.enb}/${cell.localCell}")
        cell.cellId != null -> "CID " + hideId(cell.cellId.toString())
        else -> null
    }
    return listOfNotNull(cell.arfcn?.let { "$channel $it" }, cell.pci?.let { "PCI ${hideId(it)}" }, id).joinToString(" · ")
}

private fun cellLevels(cell: TestCell): String? {
    val parts = listOfNotNull(
        cell.rsrp?.let { "${if (cell.rat == Rat.LTE || cell.rat == Rat.NR) "RSRP" else "RSCP"} ${signed(it)} dBm" },
        cell.sinr?.let { "SINR ${signed(it)} dB" },
    )
    return parts.joinToString(" · ").ifEmpty { null }
}

private fun signed(value: Double): String {
    val number = NumberFormat.getNumberInstance().apply { maximumFractionDigits = 1 }.format(value)
    return number.replace("-", "−")
}

/** [network] is the fallback when the cell has no network name of its own. */
@Composable
private fun CellBlock(cell: TestCell, network: String? = cell.network) {
    val colors = appColors
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                listOfNotNull("SIM ${cell.slot + 1}", network).joinToString(" · "),
                style = AppType.xs, color = colors.mutedForeground, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
        Text(cellTitle(cell), style = AppType.smSemibold, color = colors.foreground, maxLines = 2, overflow = TextOverflow.Ellipsis)
        Text(cellIdentity(cell), style = AppType.xs.copy(fontFeatureSettings = "tnum"), color = colors.mutedForeground, maxLines = 2)
        cellLevels(cell)?.let { Text(it, style = AppType.xs.copy(fontFeatureSettings = "tnum"), color = colors.mutedForeground) }
    }
    val station = cell.station
    if (station != null) {
        Hairline(colors.border.copy(alpha = colors.border.alpha * 0.6f))
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(hideId(station), style = AppType.smSemibold, color = colors.foreground, modifier = Modifier.weight(1f), maxLines = 1)
        }
    }
}

/** [count] includes cells dropped beyond the most a result keeps. */
@Composable
private fun CellShares(shares: List<CellShare>, count: Int, unit: SpeedUnit) {
    val colors = appColors
    Text(
        "${stringResource(R.string.speed_cells_title)} · $count",
        style = AppType.xs,
        color = colors.mutedForeground,
        modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 2.dp),
    )
    shares.forEachIndexed { index, share ->
        if (index > 0) Hairline(colors.border.copy(alpha = colors.border.alpha * 0.4f), Modifier.padding(start = 16.dp))
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            val cell = share.cell
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                Text(cellTitle(cell), style = AppType.sm, color = colors.foreground, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(cellIdentity(cell), style = AppType.xs.copy(fontFeatureSettings = "tnum"), color = colors.mutedForeground, maxLines = 1, overflow = TextOverflow.Ellipsis)
                cell.station?.let { Text(hideId(it), style = AppType.xs, color = colors.mutedForeground, maxLines = 1, overflow = TextOverflow.Ellipsis) }
            }
            Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(clock(share.ms), style = AppType.sm.copy(fontFeatureSettings = "tnum"), color = colors.foreground, maxLines = 1)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (share.downMs > 0) SmallRate(false, share.downBps, unit)
                    if (share.upMs > 0) SmallRate(true, share.upBps, unit)
                }
            }
        }
    }
    Spacer(Modifier.height(4.dp))
}

// ───────────────────────────── History ─────────────────────────────

@Composable
private fun HistorySheet(visible: Boolean, onDismiss: () -> Unit, history: List<SpeedResult>, unit: SpeedUnit, onOpen: (SpeedResult) -> Unit, onClear: () -> Unit) {
    val colors = appColors
    GlassModalSheet(visible, onDismiss, cornerRadius = 14.dp) {
        Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 2.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.speed_history), style = AppType.base.copy(fontWeight = FontWeight(500)), color = colors.foreground, modifier = Modifier.weight(1f))
            if (history.isNotEmpty()) {
                Text(
                    stringResource(R.string.speed_history_clear),
                    style = AppType.smMedium,
                    color = colors.mutedForeground,
                    modifier = Modifier.pressable(onClear, shape = RoundedCornerShape(8.dp)).padding(horizontal = 8.dp, vertical = 4.dp),
                )
            }
        }
        Hairline(colors.border)
        if (history.isEmpty()) {
            Text(stringResource(R.string.speed_history_empty), style = AppType.sm, color = colors.mutedForeground, modifier = Modifier.padding(horizontal = 16.dp, vertical = 18.dp))
        } else {
            LazyColumn(Modifier.fillMaxWidth().heightIn(max = 560.dp), contentPadding = PaddingValues(bottom = 8.dp)) {
                items(history, key = { it.at }) { result ->
                    HistoryRow(result, unit) { onOpen(result) }
                    Hairline(colors.border.copy(alpha = colors.border.alpha * 0.5f))
                }
            }
        }
    }
}

@Composable
private fun HistoryRow(result: SpeedResult, unit: SpeedUnit, onClick: () -> Unit) {
    val colors = appColors
    Column(
        Modifier.fillMaxWidth().pressable(onClick, shape = RoundedCornerShape(0.dp), pressedScale = 1f).padding(horizontal = 16.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(dateTime(result.at), style = AppType.xs.copy(fontFeatureSettings = "tnum"), color = colors.mutedForeground, modifier = Modifier.width(76.dp))
            Rate(false, result.downBps, unit, Modifier.weight(1f))
            Rate(true, result.upBps, unit, Modifier.weight(1f))
            Text(result.pingMs?.let { "${msText(it)} ${stringResource(R.string.speed_ms)}" } ?: "—", style = AppType.xs.copy(fontFeatureSettings = "tnum"), color = colors.mutedForeground, textAlign = TextAlign.End, modifier = Modifier.width(56.dp))
        }
        Text(historyLine(result), style = AppType.xs, color = colors.mutedForeground, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
internal fun Rate(up: Boolean, bps: Double?, unit: SpeedUnit, modifier: Modifier) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
        DirectionMark(up, if (up) UP else DOWN, 13.dp)
        Text(bps?.let { speedText(it, unit) } ?: "—", style = AppType.number, color = appColors.foreground, maxLines = 1)
    }
}

@Composable
private fun historyLine(result: SpeedResult): String {
    val parts = mutableListOf(listOfNotNull(result.server, result.where?.takeIf { it != result.server }).joinToString(" · "))
    when (result.transport) {
        Transport.CELLULAR -> result.cell?.let { cell ->
            parts += "SIM ${cell.slot + 1}"
            cell.network?.let { parts += it }
            parts += cellTitle(cell)
            (cell.station?.let { hideId(it) } ?: cell.enb?.let { "eNB ${hideId(it)}" })?.let { parts += it }
            if (result.cells.isNotEmpty()) parts[parts.lastIndex] = parts.last() + " +${result.cellCount - 1}"
        }
        Transport.WIFI -> parts += stringResource(R.string.speed_network_wifi)
        Transport.OTHER -> Unit
    }
    return parts.joinToString(" · ")
}

@Composable
private fun BothSimsButton(onClick: () -> Unit) {
    val colors = appColors
    val context = LocalContext.current
    val name = stringResource(R.string.speed_both)
    Box(
        Modifier.size(36.dp).background(colors.foreground.copy(alpha = 0.08f), CircleShape)
            .pressable(onClick, shape = CircleShape, pressedScale = 0.9f, onLongClick = { android.widget.Toast.makeText(context, name, android.widget.Toast.LENGTH_SHORT).show() }),
        contentAlignment = Alignment.Center,
    ) {
        AppIcon(R.drawable.ic_sim_dual, tint = colors.foreground, size = 20.dp, description = name)
    }
}

@Composable
private fun BothSimsBlock(run: BothSims, unit: SpeedUnit, shown: Int?, onPick: ((Int) -> Unit)?) {
    val colors = appColors
    val shape = RoundedCornerShape(10.dp)
    Column(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(stringResource(R.string.speed_both), style = AppType.xs, color = colors.mutedForeground, modifier = Modifier.padding(start = 8.dp, top = 4.dp, bottom = 4.dp))
        for (slot in run.slots) {
            val result = run.results[slot]
            val fill by animateColorAsState(if (slot == shown) colors.foreground.copy(alpha = 0.06f) else colors.foreground.copy(alpha = 0f), tween(200), label = "simRow")
            val pickable = onPick != null && (slot in run.states || slot == run.last)
            Row(
                Modifier.fillMaxWidth()
                    .then(if (pickable && onPick != null) Modifier.pressable({ onPick(slot) }, shape = shape, pressedScale = 0.98f) else Modifier)
                    .background(fill, shape)
                    .padding(horizontal = 8.dp, vertical = 7.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Column(Modifier.width(76.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text("SIM ${slot + 1}", style = AppType.smSemibold, color = colors.foreground, maxLines = 1)
                    run.networks[slot]?.let { Text(it, style = AppType.xs, color = colors.mutedForeground, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Rate(false, result?.downBps, unit, Modifier.weight(1f))
                        Rate(true, result?.upBps, unit, Modifier.weight(1f))
                        Text(
                            result?.pingMs?.let { "${msText(it)} ${stringResource(R.string.speed_ms)}" } ?: "—",
                            style = AppType.xs.copy(fontFeatureSettings = "tnum"), color = colors.mutedForeground, textAlign = TextAlign.End, modifier = Modifier.width(56.dp),
                        )
                    }
                    val line = when {
                        run.current == slot && run.moving -> stringResource(R.string.speed_both_moving)
                        run.current == slot -> stringResource(R.string.speed_both_testing)
                        else -> result?.cell?.let(::cellTitle)
                    }
                    if (line != null) Text(line, style = AppType.xs, color = colors.mutedForeground, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

@Composable
private fun ResultSheet(result: SpeedResult?, onDismiss: () -> Unit, unit: SpeedUnit, onDelete: (SpeedResult) -> Unit) {
    val colors = appColors
    val shown = remember { mutableStateOf<SpeedResult?>(null) }
    if (result != null) shown.value = result
    GlassModalSheet(result != null, onDismiss, cornerRadius = 14.dp) {
        val item = shown.value ?: return@GlassModalSheet
        SheetTitle("${stringResource(R.string.speed_result_title)} · ${dateTime(item.at)}")
        Hairline(colors.border)
        Column(Modifier.heightIn(max = 620.dp).verticalScroll(rememberScrollState())) {
            Figures(
                item.pingMs, item.jitterMs, item.downBps, item.upBps, uploads = item.serverKind.uploads, unit,
                pings = Pings(
                    idle = PingColumn(item.pingMs, item.pingLowMs, item.pingHighMs, item.jitterMs),
                    down = PingColumn(item.downPingMs, item.downPingLowMs, item.downPingHighMs, item.downJitterMs),
                    up = PingColumn(item.upPingMs, item.upPingLowMs, item.upPingHighMs, item.upJitterMs),
                    loss = item.packetLoss,
                    lossShown = item.serverKind.provider?.countsLoss == true,
                    shown = item.pingMs != null,
                ),
                traffic = Traffic(item.downBytes, item.upBytes, shown = item.downBytes != null),
            )
            if (item.downCurve.isNotEmpty() || item.upCurve.isNotEmpty()) {
                PeakAverageLines(
                    listOfNotNull(
                        PeakAverage(false, item.downPeakBps, item.downAverageBps).takeIf { item.downPeakBps != null || item.downAverageBps != null },
                        PeakAverage(true, item.upPeakBps, item.upAverageBps).takeIf { item.upPeakBps != null || item.upAverageBps != null },
                    ),
                    unit,
                )
                Curves(item.downCurve, item.upCurve, unit, Modifier.fillMaxWidth().height(120.dp).padding(horizontal = 14.dp, vertical = 6.dp))
            }
            Hairline(colors.border.copy(alpha = colors.border.alpha * 0.6f))
            InfoLine(stringResource(R.string.speed_server), listOfNotNull(item.server, item.where?.takeIf { it != item.server }).joinToString(" · "))
            InfoLine(
                stringResource(R.string.speed_through),
                listOf(
                    stringResource(
                        when (item.transport) {
                            Transport.CELLULAR -> R.string.speed_network_cellular
                            Transport.WIFI -> R.string.speed_network_wifi
                            Transport.OTHER -> R.string.speed_network_other
                        },
                    ),
                    streamsText(item.autoStreams, item.streams, item.upStreams),
                ).joinToString(" · "),
            )
            durationLine(item)?.let { InfoLine(stringResource(R.string.speed_option_duration), it) }
            InfoLine(stringResource(R.string.speed_traffic), stringResource(R.string.speed_megabytes, NumberFormat.getNumberInstance().apply { maximumFractionDigits = 1 }.format(item.bytes / 1e6)))
            item.cell?.let { cell ->
                Hairline(colors.border.copy(alpha = colors.border.alpha * 0.6f))
                CellBlock(cell)
            }
            if (item.cells.size > 1) {
                Hairline(colors.border.copy(alpha = colors.border.alpha * 0.6f))
                CellShares(item.cells, item.cellCount, unit)
            }
            Hairline(colors.border.copy(alpha = colors.border.alpha * 0.6f))
            Box(Modifier.padding(16.dp)) {
                AppButton(stringResource(R.string.speed_delete_result), { onDelete(item) }, kind = ButtonKind.OUTLINE, icon = R.drawable.ic_delete, height = 38.dp)
            }
        }
    }
}

@Composable
private fun durationLine(result: SpeedResult): String? {
    val format = NumberFormat.getNumberInstance().apply {
        minimumFractionDigits = 1
        maximumFractionDigits = 1
    }
    @Composable
    fun time(ms: Long): String = if (ms >= 60_000) clock(ms) else stringResource(R.string.speed_seconds_exact, format.format(ms / 1000.0))
    val parts = listOfNotNull(
        result.downMs?.let { "↓ " + time(it) },
        result.upMs?.let { "↑ " + time(it) },
        stringResource(R.string.speed_stopped_early).takeIf { result.stopped },
    )
    return parts.joinToString(" · ").ifEmpty { null }
}

@Composable
private fun InfoLine(label: String, value: String) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(label, style = AppType.sm, color = appColors.mutedForeground, modifier = Modifier.width(110.dp))
        Text(value, style = AppType.sm, color = appColors.foreground, modifier = Modifier.weight(1f))
    }
}

@Composable
private fun ColumnScope.SheetTitle(text: String) {
    Text(text, style = AppType.base.copy(fontWeight = FontWeight(500)), color = appColors.foreground, modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 2.dp, bottom = 10.dp))
}

// ───────────────────────────── Servers ─────────────────────────────

@Composable
private fun ServersSheet(visible: Boolean, onDismiss: () -> Unit, servers: List<SpeedServer>, selectedId: String, services: EfiraApp.Services) {
    val colors = appColors
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val tests = services.speedTests
    var adding by remember { mutableStateOf(false) }
    var browsing by remember { mutableStateOf<ServersPage?>(null) }
    // Kept after closing so the provider page can animate out.
    var listing by remember { mutableStateOf<SpeedProvider?>(null) }
    // A pick waiting for its provider's terms ([ServersPage.CONSENT]).
    var pending by remember { mutableStateOf<Pair<SpeedProvider, SpeedServer>?>(null) }
    var name by remember { mutableStateOf("") }
    var address by remember { mutableStateOf("") }
    var checking by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    fun close() {
        adding = false
        browsing = null
        error = null
        pending = null
        onDismiss()
    }
    GlassModalSheet(visible, ::close, cornerRadius = 14.dp) {
        val page = browsing ?: if (adding) ServersPage.ADD else ServersPage.LIST
        androidx.compose.animation.AnimatedContent(
            page,
            transitionSpec = { com.efira.app.ui.components.screenChange(forward = targetState.depth > initialState.depth) },
            label = "servers",
        ) { shown ->
        Column {
        if (shown == ServersPage.PROVIDER) {
            val provider = listing
            if (visible && provider != null) {
                ProviderChoices(tests, provider, selectedId, onBack = { browsing = null }) { server ->
                    if (tests.agreedTo(provider)) {
                        tests.selectFrom(provider, server)
                        tests.reset()
                        close()
                    } else {
                        pending = provider to server
                        browsing = ServersPage.CONSENT
                    }
                }
            }
            return@Column
        }
        if (shown == ServersPage.CONSENT) {
            val pick = pending
            if (visible && pick != null) {
                ConsentPage(pick.first, onBack = { browsing = ServersPage.PROVIDER }) {
                    tests.agree(pick.first)
                    tests.selectFrom(pick.first, pick.second)
                    tests.reset()
                    close()
                }
            }
            return@Column
        }
        if (shown == ServersPage.LIBRESPEED) {
            if (visible) {
                LibreSpeedChoices(tests, selectedId, onBack = { browsing = null }) { server ->
                    tests.selectLibreSpeed(server)
                    tests.reset()
                    close()
                }
            }
            return@Column
        }
        SheetTitle(stringResource(if (shown == ServersPage.ADD) R.string.speed_add_title else R.string.speed_server))
        Hairline(colors.border)
        if (shown == ServersPage.LIST) {
            Column(Modifier.heightIn(max = 520.dp).verticalScroll(rememberScrollState()).padding(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                fun choose(server: SpeedServer) {
                    tests.select(server.id)
                    tests.reset()
                    close()
                }
                val cloudflare = SpeedServer.CLOUDFLARE
                @Composable
                fun providerChoice(provider: SpeedProvider) {
                    val picked = servers.firstOrNull { it.kind == provider.kind && it.id == selectedId }
                    ServerChoice(
                        stringResource(provider.label),
                        picked?.let { listOfNotNull(it.name, it.location).joinToString(" · ") }
                            ?: stringResource(R.string.speed_directory_choose),
                        active = picked != null,
                        onClick = {
                            listing = provider
                            browsing = ServersPage.PROVIDER
                        },
                        opensList = true,
                    )
                }
                // The providers' lists first (but those listed after LibreSpeed), then LibreSpeed, then Cloudflare.
                for (provider in SpeedProviders.all.filterNot { it.afterLibreSpeed }) providerChoice(provider)
                val selectedLibreSpeed = servers.firstOrNull { it.id.startsWith(SpeedServer.LIBRESPEED_PREFIX) && it.id == selectedId }
                ServerChoice(
                    stringResource(R.string.speed_kind_librespeed),
                    selectedLibreSpeed?.let { listOfNotNull(it.name, it.location).joinToString(" · ") }
                        ?: stringResource(R.string.speed_directory_choose),
                    active = selectedLibreSpeed != null,
                    onClick = { browsing = ServersPage.LIBRESPEED },
                    opensList = true,
                )
                for (provider in SpeedProviders.all.filter { it.afterLibreSpeed }) providerChoice(provider)
                ServerChoice(cloudflare.name, serverLine(cloudflare, null), cloudflare.id == selectedId, onClick = { choose(cloudflare) })
                for (server in servers.filterNot { it.builtIn }) {
                    ServerChoice(
                        server.name, serverLine(server, null), server.id == selectedId,
                        onClick = { choose(server) }, onRemove = { tests.remove(server.id) },
                    )
                }
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 44.dp).pressable({
                        name = ""
                        address = ""
                        error = null
                        adding = true
                    }, shape = RoundedCornerShape(10.dp), pressedScale = 0.99f).padding(horizontal = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    AppIcon(R.drawable.ic_plus, tint = colors.primary, size = 16.dp)
                    Text(stringResource(R.string.speed_add_server), style = AppType.smMedium, color = colors.primary)
                }
            }
            Spacer(Modifier.height(8.dp))
        } else {
            fun submit() {
                if (checking) return
                checking = true
                error = null
                scope.launch {
                    try {
                        tests.add(address, name)
                        tests.reset()
                        checking = false
                        close()
                    } catch (e: ProbeFailure) {
                        checking = false
                        error = when (e.reason) {
                            ProbeFailure.Reason.BAD_ADDRESS -> context.getString(R.string.speed_add_bad_address)
                            ProbeFailure.Reason.CLEARTEXT -> context.getString(R.string.speed_add_cleartext)
                            ProbeFailure.Reason.UNREACHABLE -> e.detail?.let { context.getString(R.string.speed_add_unreachable, it) } ?: context.getString(R.string.speed_add_unreachable_plain)
                            ProbeFailure.Reason.LOCAL_NETWORK -> context.getString(R.string.speed_local_network)
                            ProbeFailure.Reason.UNKNOWN -> context.getString(R.string.speed_add_unknown)
                        }
                    }
                }
            }
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                AppTextField(
                    address, { address = it }, stringResource(R.string.speed_add_address),
                    icon = R.drawable.ic_link,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Next, autoCorrectEnabled = false),
                )
                AppTextField(
                    name, { name = it }, stringResource(R.string.speed_add_name),
                    icon = R.drawable.ic_label,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { submit() }),
                )
                error?.let { Text(it, style = AppType.sm, color = colors.destructive) }
                Text(stringResource(R.string.speed_add_hint), style = AppType.xs, color = colors.mutedForeground)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    AppButton(stringResource(R.string.action_back), {
                        adding = false
                        error = null
                    }, kind = ButtonKind.OUTLINE, height = 38.dp)
                    AppButton(stringResource(R.string.speed_add_button), ::submit, loading = checking, enabled = address.isNotBlank(), height = 38.dp)
                }
            }
            // Keeps the form above the keyboard.
            Spacer(Modifier.windowInsetsBottomHeight(WindowInsets.ime.exclude(WindowInsets.navigationBars)))
        }
        }
        }
    }
}

/** The server sheet's pages; going to a deeper one slides forward. */
private enum class ServersPage(val depth: Int) { LIST(0), PROVIDER(1), LIBRESPEED(1), ADD(1), CONSENT(2) }

/** A provider's terms ([SpeedProvider.consent]), agreed to before its servers are first picked. */
@Composable
private fun ConsentPage(provider: SpeedProvider, onBack: () -> Unit, onAgree: () -> Unit) {
    val colors = appColors
    val uri = androidx.compose.ui.platform.LocalUriHandler.current
    BackHandler(onBack = onBack)
    Column {
        Row(Modifier.padding(start = 6.dp, end = 12.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            RoundButton(R.drawable.ic_arrow_left, stringResource(R.string.action_back), onBack)
            Text(stringResource(provider.label), style = AppType.base, color = colors.foreground)
        }
        Column(Modifier.padding(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            provider.consent?.let { Text(stringResource(it), style = AppType.sm, color = colors.foreground) }
            provider.consentLink?.let { link ->
                Text(
                    stringResource(R.string.speed_consent_link),
                    style = AppType.smMedium,
                    color = colors.primary,
                    modifier = Modifier.pressable({ uri.openUri(link) }, shape = RoundedCornerShape(6.dp), pressedScale = 0.98f).padding(vertical = 4.dp),
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                AppButton(stringResource(R.string.action_back), onBack, kind = ButtonKind.OUTLINE, height = 38.dp)
                AppButton(stringResource(R.string.speed_consent_agree), onAgree, height = 38.dp)
            }
        }
    }
}

@Composable
private fun ServerChoice(
    name: String,
    detail: String,
    active: Boolean,
    onClick: () -> Unit,
    onRemove: (() -> Unit)? = null,
    opensList: Boolean = false,
    value: String? = null,
    modifier: Modifier = Modifier,
) {
    val colors = appColors
    val shape = RoundedCornerShape(10.dp)
    Row(
        modifier.fillMaxWidth().heightIn(min = 52.dp)
            .pressable(onClick, shape = shape, pressedScale = 0.99f)
            .then(if (active) Modifier.background(colors.primary.copy(alpha = 0.12f), shape) else Modifier)
            .padding(start = 12.dp, end = if (onRemove == null) 12.dp else 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        AppIcon(if (onRemove == null) R.drawable.ic_globe else R.drawable.ic_server_stack, tint = if (active) colors.primary else colors.mutedForeground, size = 16.dp)
        Column(Modifier.weight(1f).padding(vertical = 8.dp)) {
            Text(name, style = AppType.smMedium, color = colors.foreground, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(detail, style = AppType.xs, color = colors.mutedForeground, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (value != null) {
            androidx.compose.animation.AnimatedContent(
                value,
                transitionSpec = {
                    (fadeIn(tween(220)) togetherWith fadeOut(tween(220)))
                        .using(SizeTransform(clip = false) { _, _ -> tween(220, easing = FastOutSlowInEasing) })
                },
                contentAlignment = Alignment.CenterEnd,
                label = "server value",
            ) { text ->
                Text(text, style = AppType.xs, color = colors.mutedForeground, maxLines = 1)
            }
        }
        if (active) AppIcon(R.drawable.ic_check, tint = colors.primary, size = 16.dp)
        if (opensList) AppIcon(R.drawable.ic_arrow_right, tint = colors.mutedForeground, size = 16.dp)
        if (onRemove != null) {
            Box(Modifier.size(40.dp).pressable(onRemove, shape = CircleShape, pressedScale = 0.9f), contentAlignment = Alignment.Center) {
                AppIcon(R.drawable.ic_delete, tint = colors.mutedForeground, size = 16.dp, description = stringResource(R.string.speed_delete_server))
            }
        }
    }
}

/**
 * Searches [provider]'s servers on the provider's side and keeps the order it returns; with [SpeedProvider.pingsList]
 * each is pinged when its list comes (unless pinged minutes ago) and the rows reorder, nearest first, once all have
 * answered or timed out.
 */
@Composable
private fun ProviderChoices(tests: SpeedTests, provider: SpeedProvider, selectedId: String, onBack: () -> Unit, onSelect: (SpeedServer) -> Unit) {
    val keyboard = LocalSoftwareKeyboardController.current
    var search by remember { mutableStateOf("") }
    var retry by remember { mutableIntStateOf(0) }
    var servers by remember { mutableStateOf<List<SpeedServer>?>(null) }
    var failed by remember { mutableStateOf(false) }
    val pings = remember { ServerPings(tests) }
    val listState = rememberLazyListState()
    val query = search.trim()
    LaunchedEffect(provider, query, retry) {
        servers = null
        failed = false
        pings.sorted = false
        if (query.isNotEmpty()) delay(350)
        val list = try {
            tests.providerServers(provider, query)
        } catch (_: IOException) {
            failed = true
            return@LaunchedEffect
        }
        // A new list starts at its top: the scroll is kept for the reorder only.
        listState.requestScrollToItem(0)
        val asked = if (provider.pingsList) pings.kept(list) else emptyList()
        servers = list
        pings.ask(asked, listState)
    }
    val shown = servers?.let { if (provider.pingsList) pings.order(it) else it }
    val ms = stringResource(R.string.speed_ms)
    DirectoryPage(stringResource(provider.label), search, { search = it }, onBack, note = provider.note?.let { stringResource(it) }) {
        DirectoryBody(shown, failed, stringResource(provider.listError), onRetry = { retry++ }, listState = listState) { results ->
            items(results, key = { it.id }) { server ->
                ServerChoice(
                    server.name, server.location ?: server.address, server.id == selectedId,
                    onClick = {
                        keyboard?.hide()
                        onSelect(server)
                    },
                    value = if (provider.pingsList) pings.label(server, ms) else null,
                    modifier = Modifier.animateItem(),
                )
            }
        }
    }
}

/**
 * librespeed.org's public servers, filtered locally (the list is short) and sorted nearest first. Each is pinged when
 * the page opens (unless pinged minutes ago); the rows reorder once all have answered or timed out.
 */
@Composable
private fun LibreSpeedChoices(tests: SpeedTests, selectedId: String, onBack: () -> Unit, onSelect: (SpeedServer) -> Unit) {
    val keyboard = LocalSoftwareKeyboardController.current
    var search by remember { mutableStateOf("") }
    var retry by remember { mutableIntStateOf(0) }
    var servers by remember { mutableStateOf<List<SpeedServer>?>(null) }
    var failed by remember { mutableStateOf(false) }
    val pings = remember { ServerPings(tests) }
    val listState = rememberLazyListState()
    LaunchedEffect(retry) {
        servers = null
        failed = false
        val list = try {
            tests.libreSpeedServers()
        } catch (_: IOException) {
            failed = true
            return@LaunchedEffect
        }
        val asked = pings.kept(list)
        servers = list
        pings.ask(asked, listState)
    }
    val query = search.trim()
    val shown = servers?.let { all ->
        val found = if (query.isEmpty()) all else all.filter { server ->
            SearchWords.inAny(query, server.name, server.location, server.base.host)
        }
        pings.order(found)
    }
    val ms = stringResource(R.string.speed_ms)
    DirectoryPage(stringResource(R.string.speed_kind_librespeed), search, { search = it }, onBack, note = stringResource(R.string.speed_librespeed_note)) {
        DirectoryBody(shown, failed, stringResource(R.string.speed_librespeed_error), onRetry = { retry++ }, listState = listState) { results ->
            items(results, key = { it.id }) { server ->
                ServerChoice(
                    server.name, server.location ?: server.address, server.id == selectedId,
                    onClick = {
                        keyboard?.hide()
                        onSelect(server)
                    },
                    value = pings.label(server, ms),
                    modifier = Modifier.animateItem(),
                )
            }
        }
    }
}

/** Pings of a server list's rows ([SpeedTests.listPing]), and the list's order by them once all are in. */
@Stable
private class ServerPings(private val tests: SpeedTests) {
    /** Ping by server ID, ms: null if no answer, absent while pending. */
    private val ms = mutableStateMapOf<String, Double?>()

    /** True once every row's ping is in: the rows then go nearest first. */
    var sorted by mutableStateOf(false)

    /** Takes the pings of the last minutes for [list] and returns the servers still to ask; sorted at once when none. */
    fun kept(list: List<SpeedServer>): List<SpeedServer> {
        for (server in list) tests.listPingKept(server.id)?.let { ms[server.id] = it.getOrNull() }
        return list.filterNot { it.id in ms }.also { sorted = it.isEmpty() }
    }

    /** Pings [asked]; once all have answered or timed out, the rows move into order under [listState] as it stands. */
    suspend fun ask(asked: List<SpeedServer>, listState: LazyListState) {
        if (asked.isEmpty()) return
        coroutineScope { for (server in asked) launch { ms[server.id] = tests.listPing(server) } }
        // Pin the scroll position, or the list would follow the first row to wherever sorting moves it.
        listState.requestScrollToItem(listState.firstVisibleItemIndex, listState.firstVisibleItemScrollOffset)
        sorted = true
    }

    fun order(list: List<SpeedServer>): List<SpeedServer> =
        if (sorted) list.sortedWith(compareBy<SpeedServer, Double?>(nullsLast()) { ms[it.id] }) else list

    /** The row's ping: «…» while pending, a dash if no answer. */
    fun label(server: SpeedServer, unit: String): String = when {
        server.id !in ms -> "…"
        else -> ms[server.id]?.let { "${msText(it)} $unit" } ?: "—"
    }
}

@Composable
private fun DirectoryPage(
    title: String,
    search: String,
    onSearch: (String) -> Unit,
    onBack: () -> Unit,
    note: String? = null,
    content: @Composable () -> Unit,
) {
    val colors = appColors
    val keyboard = LocalSoftwareKeyboardController.current
    BackHandler(onBack = onBack)
    Column(Modifier.windowInsetsPadding(WindowInsets.ime.exclude(WindowInsets.navigationBars))) {
        Row(Modifier.padding(start = 6.dp, end = 12.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            RoundButton(R.drawable.ic_arrow_left, stringResource(R.string.action_back)) {
                keyboard?.hide()
                onBack()
            }
            Text(title, style = AppType.base, color = colors.foreground)
        }
        AppTextField(
            search, onSearch, stringResource(R.string.speed_directory_search),
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
            icon = R.drawable.ic_search,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search, autoCorrectEnabled = false),
            keyboardActions = KeyboardActions(onSearch = { keyboard?.hide() }),
        )
        if (note != null) {
            Text(note, style = AppType.xs, color = colors.mutedForeground, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
        }
        Box(Modifier.fillMaxWidth().height(360.dp)) { content() }
    }
}

private enum class DirectoryShows { LOADING, FAILED, EMPTY, SERVERS }

@Composable
private fun DirectoryBody(
    servers: List<SpeedServer>?,
    failed: Boolean,
    error: String,
    onRetry: () -> Unit,
    /** Scroll state if the caller controls it; otherwise each new list starts at the top. */
    listState: LazyListState? = null,
    rows: androidx.compose.foundation.lazy.LazyListScope.(List<SpeedServer>) -> Unit,
) {
    val colors = appColors
    val shows = when {
        failed -> DirectoryShows.FAILED
        servers == null -> DirectoryShows.LOADING
        servers.isEmpty() -> DirectoryShows.EMPTY
        else -> DirectoryShows.SERVERS
    }
    // Rows fading out (new search, no results) keep showing the last servers.
    val last = remember { arrayOf(emptyList<SpeedServer>()) }
    if (!servers.isNullOrEmpty()) last[0] = servers
    Crossfade(shows, animationSpec = tween(220), label = "directory") { now ->
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            when (now) {
                DirectoryShows.FAILED -> Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(error, style = AppType.sm, color = colors.destructive)
                    AppButton(stringResource(R.string.action_retry), onRetry, kind = ButtonKind.OUTLINE, height = 38.dp)
                }
                DirectoryShows.LOADING -> Text(stringResource(R.string.gallery_loading_more), style = AppType.sm, color = colors.mutedForeground)
                DirectoryShows.EMPTY -> Text(stringResource(R.string.speed_directory_empty), style = AppType.sm, color = colors.mutedForeground)
                DirectoryShows.SERVERS -> LazyColumn(
                    Modifier.fillMaxSize(),
                    state = listState ?: rememberLazyListState(),
                    contentPadding = PaddingValues(8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    rows(if (now == shows && !servers.isNullOrEmpty()) servers else last[0])
                }
            }
        }
    }
}

// ───────────────────────────── Options ─────────────────────────────

@Composable
private fun OptionsSheet(visible: Boolean, onDismiss: () -> Unit, options: SpeedOptions, server: SpeedServer, onChange: (SpeedOptions) -> Unit) {
    val colors = appColors
    GlassModalSheet(visible, onDismiss, cornerRadius = 14.dp) {
        SheetTitle(stringResource(R.string.speed_options))
        Hairline(colors.border)
        // Sized above the keyboard, so it shrinks when the keyboard opens and a focused field can scroll into view.
        Column(Modifier.weight(1f, fill = false).heightIn(max = 620.dp).verticalScroll(rememberScrollState())) {
            SettingsRow(
                stringResource(R.string.speed_option_cellular),
                onClick = { onChange(options.copy(cellularOnly = !options.cellularOnly)) },
                switch = options.cellularOnly,
            )
            Hairline(colors.border.copy(alpha = colors.border.alpha * 0.6f))
            RepeatOptions(options, server, onChange)
            Hairline(colors.border.copy(alpha = colors.border.alpha * 0.6f))
            StackedRow(stringResource(R.string.speed_option_streams)) {
                val typed = SpeedOptions.STREAMS_TYPED
                NumberChoice(
                    SpeedOptions.STREAMS, options.streams, stringResource(R.string.speed_option_streams_auto), typed, TYPED_STREAMS_START,
                    stringResource(R.string.speed_option_streams_range, typed.first, typed.last),
                ) { onChange(options.copy(streams = it)) }
            }
            Hairline(colors.border.copy(alpha = colors.border.alpha * 0.6f))
            StackedRow(stringResource(R.string.speed_option_units)) {
                val context = LocalContext.current
                Choice(SpeedUnit.entries.toList(), options.unit, { context.getString(unitRes(it)) }, fill = true) { onChange(options.withUnit(it)) }
            }
            Hairline(colors.border.copy(alpha = colors.border.alpha * 0.6f))
            StackedRow(stringResource(R.string.speed_option_scale) + ", " + stringResource(unitRes(options.unit))) {
                val context = LocalContext.current
                Choice(SpeedOptions.scales(options.unit), options.scale, { if (it == 0) context.getString(R.string.speed_option_scale_auto) else it.toString() }, fill = true) {
                    onChange(options.copy(scale = it))
                }
            }
            Hairline(colors.border.copy(alpha = colors.border.alpha * 0.6f))
            StackedRow(stringResource(R.string.speed_option_duration)) {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    DurationRange(stringResource(R.string.speed_option_down_time), up = false, options.down) { onChange(options.copy(down = it)) }
                    DurationRange(stringResource(R.string.speed_option_up_time), up = true, options.up) { onChange(options.copy(up = it)) }
                }
            }
            Spacer(Modifier.height(8.dp))
        }
        // Keeps typed fields above the keyboard.
        Spacer(Modifier.windowInsetsBottomHeight(WindowInsets.ime.exclude(WindowInsets.navigationBars)))
    }
}

/** Sentinel for the custom (typed) number. */
private const val TYPED_NUMBER = -1

/**
 * Presets and a field for any other number in [typed] ([range] names it), which starts at [start] after [zero]: the
 * preset 0, none or automatic.
 */
@Composable
internal fun NumberChoice(presets: List<Int>, value: Int, zero: String, typed: IntRange, start: Int, range: String, onChange: (Int) -> Unit) {
    val custom = stringResource(R.string.speed_option_streams_typed)
    var typing by remember { mutableStateOf(value !in presets) }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Choice(
            presets + TYPED_NUMBER,
            if (typing) TYPED_NUMBER else value,
            {
                when (it) {
                    0 -> zero
                    TYPED_NUMBER -> custom
                    else -> it.toString()
                }
            },
            fill = true,
        ) { item ->
            if (item == TYPED_NUMBER) {
                typing = true
                if (value == 0) onChange(start)
            } else {
                typing = false
                onChange(item)
            }
        }
        androidx.compose.animation.AnimatedVisibility(typing, enter = TypedIn, exit = TypedOut) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                val wrong = NumberField(value.takeIf { it != 0 } ?: start, { it in typed }, Modifier.width(110.dp), onCommit = onChange)
                Text(
                    range,
                    style = AppType.xs,
                    color = if (wrong) appColors.destructive else appColors.mutedForeground,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

private const val TYPED_STREAMS_START = 8

/**
 * Integer field that commits once [accept] passes; returns true while the input is invalid. A new [value] (from a
 * slider) replaces the text. While focused, the field (or [area]) is kept above the keyboard.
 */
@Composable
private fun NumberField(
    value: Int,
    accept: (Int) -> Boolean,
    modifier: Modifier = Modifier,
    placeholder: String = "",
    suffix: String? = null,
    area: BringIntoViewRequester? = null,
    onCommit: (Int) -> Unit,
): Boolean {
    val colors = appColors
    val keyboard = LocalSoftwareKeyboardController.current
    var text by remember(value) { mutableStateOf(value.toString()) }
    val wrong = text.toIntOrNull()?.let(accept) != true
    // The sheet shrinks after the field gains focus and the keyboard opens; scroll the field back into view.
    val own = remember { BringIntoViewRequester() }
    val requester = area ?: own
    var focused by remember { mutableStateOf(false) }
    val keyboardHeight = WindowInsets.ime.getBottom(LocalDensity.current)
    LaunchedEffect(focused, keyboardHeight) {
        if (!focused) return@LaunchedEffect
        // Wait for the frame that lays out the shorter sheet.
        withFrameNanos { }
        requester.bringIntoView()
    }
    AppTextField(
        text,
        { typed ->
            val digits = typed.filter(Char::isDigit).take(4)
            text = digits
            digits.toIntOrNull()?.takeIf(accept)?.let(onCommit)
        },
        placeholder,
        modifier.then(if (area == null) Modifier.bringIntoViewRequester(own) else Modifier).onFocusChanged { focused = it.isFocused },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
        keyboardActions = KeyboardActions(onDone = { keyboard?.hide() }),
        textStyle = AppType.base.copy(fontFeatureSettings = "tnum"),
        placeholderStyle = AppType.base,
        trailing = suffix?.let { { Text(it, style = AppType.sm, color = colors.mutedForeground) } },
    )
    return wrong
}

/** The slider is limited to [SpeedOptions.SECONDS]; typed values may go up to [SpeedOptions.SECONDS_TYPED]. */
@Composable
private fun DurationRange(label: String, up: Boolean, value: IntRange, onCommit: (IntRange) -> Unit) {
    val colors = appColors
    // Thumbs move freely; options are saved on release.
    var dragging by remember(value) { mutableStateOf(value) }
    var typing by remember { mutableStateOf(value.last > SpeedOptions.SECONDS.last) }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            DirectionMark(up, if (up) UP else DOWN, 14.dp)
            Text(label, style = AppType.sm, color = colors.foreground, modifier = Modifier.weight(1f))
            Text(
                if (dragging.first == dragging.last) {
                    stringResource(R.string.speed_seconds, dragging.first)
                } else {
                    stringResource(R.string.speed_seconds_range, dragging.first, dragging.last)
                },
                style = AppType.smSemibold.copy(fontFeatureSettings = "tnum"),
                color = colors.foreground,
            )
            Box(
                Modifier.size(28.dp).then(if (typing) Modifier.background(colors.primary.copy(alpha = 0.12f), CircleShape) else Modifier)
                    .pressable({ typing = !typing }, shape = CircleShape, pressedScale = 0.9f),
                contentAlignment = Alignment.Center,
            ) {
                AppIcon(R.drawable.ic_edit, tint = if (typing) colors.primary else colors.mutedForeground, size = 14.dp, description = stringResource(R.string.speed_option_type_seconds))
            }
        }
        // Typed values beyond the slider's range pin the thumb at the end.
        val bounds = SpeedOptions.SECONDS
        RangeSlider(
            dragging.first.coerceIn(bounds)..dragging.last.coerceIn(bounds),
            bounds,
            onChange = { dragging = it },
            onCommit = onCommit,
            modifier = Modifier.fillMaxWidth(),
        )
        androidx.compose.animation.AnimatedVisibility(typing, enter = TypedIn, exit = TypedOut) {
            val typed = SpeedOptions.SECONDS_TYPED
            val seconds = stringResource(R.string.speed_seconds_unit)
            val area = remember { BringIntoViewRequester() }
            var wrong = false
            Column(Modifier.bringIntoViewRequester(area).padding(top = 2.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    // Raising the minimum raises the maximum too; a maximum below the minimum is rejected.
                    val wrongMin = NumberField(value.first, { it in typed }, Modifier.weight(1f), stringResource(R.string.speed_option_min), seconds, area) {
                        onCommit(it..maxOf(it, value.last))
                    }
                    Text("–", style = AppType.sm, color = colors.mutedForeground)
                    val wrongMax = NumberField(
                        value.last, { it in maxOf(value.first, typed.first)..typed.last }, Modifier.weight(1f), stringResource(R.string.speed_option_max), seconds, area,
                    ) { onCommit(value.first..it) }
                    wrong = wrongMin || wrongMax
                }
                Text(
                    stringResource(R.string.speed_option_seconds_range, typed.first, typed.last, bounds.last),
                    style = AppType.xs,
                    color = if (wrong) colors.destructive else colors.mutedForeground,
                )
            }
        }
    }
}

/** With [fill], each item gets its label's width plus an equal share of the rest (equal widths cramp long labels). */
@Composable
private fun <T> Choice(values: List<T>, value: T, label: (T) -> String, fill: Boolean = false, onPick: (T) -> Unit) {
    val colors = appColors
    val track = Modifier.height(36.dp).then(if (fill) Modifier.fillMaxWidth() else Modifier).background(colors.foreground.copy(alpha = 0.05f), CircleShape).padding(2.dp)
    @Composable
    fun Item(item: T, modifier: Modifier) {
        val on = item == value
        Box(
            modifier.height(32.dp).then(if (on) Modifier.background(colors.primary, CircleShape) else Modifier)
                .pressable({ onPick(item) }, shape = CircleShape, pressedScale = 0.95f),
            contentAlignment = Alignment.Center,
        ) { Text(label(item), style = AppType.smMedium, color = if (on) colors.onPrimary else colors.foreground.copy(alpha = 0.8f), maxLines = 1) }
    }
    if (!fill) {
        Row(track, horizontalArrangement = Arrangement.spacedBy(2.dp)) { for (item in values) Item(item, Modifier.width(64.dp)) }
        return
    }
    androidx.compose.ui.layout.Layout(
        content = { for (item in values) Item(item, Modifier.padding(horizontal = 8.dp)) },
        modifier = track,
    ) { measurables, constraints ->
        val gap = 2.dp.roundToPx()
        val count = measurables.size.coerceAtLeast(1)
        val available = (constraints.maxWidth - gap * (count - 1)).coerceAtLeast(0)
        val natural = measurables.map { it.maxIntrinsicWidth(constraints.maxHeight) }
        val total = natural.sum().coerceAtLeast(1)
        val widths = IntArray(measurables.size) { index ->
            if (total <= available) natural[index] + (available - total) / count else natural[index] * available / total
        }
        // The rounding remainder goes to the last item so the track is filled exactly.
        if (widths.isNotEmpty()) widths[widths.lastIndex] += available - widths.sum()
        val placeables = measurables.mapIndexed { index, measurable -> measurable.measure(androidx.compose.ui.unit.Constraints.fixed(widths[index].coerceAtLeast(0), constraints.maxHeight)) }
        layout(constraints.maxWidth, constraints.maxHeight) {
            var x = 0
            for (placeable in placeables) {
                placeable.place(x, 0)
                x += placeable.width + gap
            }
        }
    }
}

internal val TypedIn = androidx.compose.animation.expandVertically(androidx.compose.animation.core.tween(240), expandFrom = Alignment.Top) +
    androidx.compose.animation.fadeIn(androidx.compose.animation.core.tween(240))
internal val TypedOut = androidx.compose.animation.shrinkVertically(androidx.compose.animation.core.tween(200), shrinkTowards = Alignment.Top) +
    androidx.compose.animation.fadeOut(androidx.compose.animation.core.tween(160))

// ───────────────────────────── The bar over the modem's pages ─────────────────────────────

/** Draws no glass of its own: it sits on StashedPopup's or on the surface the page grows from. */
@Composable
internal fun SpeedTestBar(
    services: EfiraApp.Services,
    onExpand: () -> Unit,
    onClose: () -> Unit,
) {
    val colors = appColors
    val tests = services.speedTests
    val state by tests.state.collectAsStateWithLifecycle()
    val servers by tests.servers.collectAsStateWithLifecycle()
    val selectedId by tests.selected.collectAsStateWithLifecycle()
    val options by tests.options.collectAsStateWithLifecycle()
    val unit = options.unit
    val server = (if (state.running || state.phase == Phase.DONE) state.server else null) ?: servers.firstOrNull { it.id == selectedId } ?: SpeedServer.CLOUDFLARE
    var serversOpen by remember { mutableStateOf(false) }
    val running = state.running
    val tint = if (state.phase == Phase.UPLOAD) UP else DOWN
    val right by services.settings.barButtonRight.state.collectAsStateWithLifecycle()
    Column(Modifier.fillMaxWidth().padding(start = if (right) 6.dp else 8.dp, end = if (right) 8.dp else 6.dp, top = 8.dp, bottom = 10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            val button = @Composable {
                Box(
                    Modifier
                        .size(44.dp)
                        .padding(2.dp)
                        .then(if (running) Modifier.border(1.dp, colors.border, CircleShape) else Modifier.background(colors.primary, CircleShape))
                        .pressable(if (running) tests::stop else tests::start, shape = CircleShape, pressedScale = 0.9f),
                    contentAlignment = Alignment.Center,
                ) {
                    AppIcon(
                        if (running) R.drawable.ic_stop_circle else R.drawable.ic_play,
                        tint = if (running) colors.foreground else colors.onPrimary,
                        size = 20.dp,
                        description = stringResource(if (running) R.string.speed_stop else R.string.speed_start),
                    )
                }
            }
            if (!right) button()
            Column(Modifier.weight(1f).padding(start = 10.dp)) {
                val series = state.series
                val head = if (series?.waiting == true) stringResource(R.string.speed_series_next_short, secondsTo(series.nextAt)) else when (state.phase) {
                    Phase.CONNECTING -> stringResource(R.string.speed_phase_connecting)
                    Phase.PING -> stringResource(R.string.speed_phase_ping)
                    Phase.DOWNLOAD -> stringResource(R.string.speed_phase_download)
                    Phase.UPLOAD -> stringResource(R.string.speed_phase_upload)
                    else -> null
                }
                Row(
                    Modifier.then(if (!running) Modifier.pressable({ serversOpen = true }, shape = RoundedCornerShape(6.dp), pressedScale = 0.98f) else Modifier),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    AnimatedVisibility(
                        if (running) series != null else options.repeat && server.repeats,
                        enter = fadeIn(tween(200)) + expandHorizontally(tween(200)), exit = fadeOut(tween(160)) + shrinkHorizontally(tween(200)),
                    ) {
                        AppIcon(
                            R.drawable.ic_repeat, tint = if (head != null) tint else colors.mutedForeground, size = 12.dp,
                            description = stringResource(R.string.speed_repeats), modifier = Modifier.padding(end = 4.dp),
                        )
                    }
                    if (head != null) Text(head, style = AppType.xsSemibold.copy(fontFeatureSettings = "tnum"), color = tint, maxLines = 1)
                    val where = server.location ?: state.where.takeIf { state.server?.id == server.id }
                    val name = listOfNotNull(server.name, where?.takeIf { it != server.name }).joinToString(" · ")
                    Text(
                        (if (head != null) "· " else "") + name,
                        style = AppType.xs,
                        color = colors.mutedForeground,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false).padding(start = if (head != null) 4.dp else 0.dp),
                    )
                    if (!running) AppIcon(R.drawable.ic_arrow_down, tint = colors.mutedForeground, size = 12.dp, modifier = Modifier.padding(start = 4.dp))
                }
                val rolling = rollingText(state, unit)
                val (figure, unit) = when (state.phase) {
                    Phase.CONNECTING -> "…" to ""
                    Phase.PING -> (state.pingLive?.let(::msText) ?: "…") to stringResource(R.string.speed_ms)
                    Phase.DOWNLOAD, Phase.UPLOAD -> rolling to unitText(unit)
                    Phase.DONE -> (state.downBps?.let { speedText(it, unit) } ?: "—") to unitText(unit)
                    Phase.IDLE, Phase.FAILED -> "—" to unitText(unit)
                }
                Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(figure, style = AppType.xl.copy(fontFeatureSettings = "tnum"), color = colors.foreground, maxLines = 1)
                    if (unit.isNotEmpty()) Text(unit, style = AppType.xs, color = colors.mutedForeground, modifier = Modifier.padding(bottom = 3.dp))
                }
            }
            BarIcon(R.drawable.ic_chevron_up, stringResource(R.string.speed_expand), onExpand)
            if (!running) BarIcon(R.drawable.ic_close, stringResource(R.string.action_close), onClose)
            if (right) button()
        }
        Row(
            Modifier.padding(start = if (right) 10.dp else 0.dp, end = if (right) 0.dp else 8.dp, top = 2.dp),
            horizontalArrangement = Arrangement.spacedBy(14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // A series' time runs on through its pauses.
            val clock = @Composable {
                UnderButton(right) {
                    val series = state.series
                    if (series != null) {
                        RunClock(series.going, series.startedAt, series.endedAt, SystemClock::elapsedRealtime)
                    } else if (state.startedAt > 0) {
                        RunClock(state.running, state.startedAt, state.endedAt, SystemClock::elapsedRealtime)
                    }
                }
            }
            if (!right) clock()
            val ping = state.ping?.ms
            Text(
                "${stringResource(R.string.speed_ping)} ${ping?.let { "${msText(it)} ${stringResource(R.string.speed_ms)}" } ?: "—"}",
                style = AppType.xs.copy(fontFeatureSettings = "tnum"),
                color = colors.mutedForeground,
                maxLines = 1,
            )
            SmallRate(false, state.downBps, unit)
            if (server.kind.uploads) SmallRate(true, state.upBps, unit)
            if (right) {
                Spacer(Modifier.weight(1f))
                clock()
            }
        }
        // Kept while it fades out, as on the page.
        val failure = failureText(state)
        val kept = remember { arrayOfNulls<Pair<String, Failure?>>(1) }
        if (failure != null) kept[0] = failure to state.failure
        AnimatedVisibility(
            failure != null,
            enter = fadeIn(tween(200)) + expandVertically(tween(200), expandFrom = Alignment.Top),
            exit = fadeOut(tween(160)) + shrinkVertically(tween(200), shrinkTowards = Alignment.Top),
        ) {
            val (text, why) = kept[0] ?: return@AnimatedVisibility
            Text(
                text,
                style = AppType.xs,
                color = if (why == null || why == Failure.STOPPED) colors.mutedForeground else colors.destructive,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = if (right) Modifier.padding(start = 10.dp, end = 54.dp, top = 4.dp) else Modifier.padding(start = 54.dp, end = 8.dp, top = 4.dp),
            )
        }
        // Progress over the whole test: a sliver for the ping, then half per direction (all of it for the download
        // without an upload). When done it runs on to 1, as a direction may end early.
        val uploads = server.kind.uploads
        val cut = state.failure == Failure.STOPPED
        val finished = state.phase == Phase.DONE && !cut
        val stood = remember { mutableFloatStateOf(0.02f) }
        val target = when (state.phase) {
            Phase.CONNECTING, Phase.PING -> 0.02f
            Phase.DOWNLOAD -> 0.04f + (if (uploads) 0.48f else 0.96f) * state.progress
            Phase.UPLOAD -> 0.52f + 0.48f * state.progress
            Phase.DONE -> if (cut) stood.floatValue else 1f
            Phase.IDLE, Phase.FAILED -> stood.floatValue
        }
        SideEffect { if (running) stood.floatValue = target }
        // A new test restarts the line instead of animating back from the last one's end.
        val glideMs = when (state.phase) {
            Phase.CONNECTING, Phase.PING -> 0
            Phase.DONE -> RUN_OUT_MS
            else -> 250
        }
        val lineTint = when (state.phase) {
            Phase.UPLOAD -> UP
            // Stopped before the upload (progress below 0.52) keeps the download's tint.
            Phase.DONE -> if (uploads && (!cut || stood.floatValue >= 0.52f)) UP else DOWN
            else -> DOWN
        }
        val fadeDelay = if (finished) RUN_OUT_MS else 0
        AnimatedVisibility(
            running,
            enter = fadeIn(tween(200)) + expandVertically(tween(200), expandFrom = Alignment.Top),
            exit = fadeOut(tween(300, delayMillis = fadeDelay)) + shrinkVertically(tween(300, delayMillis = fadeDelay), shrinkTowards = Alignment.Top),
        ) {
            ProgressLine(
                target, lineTint, colors.foreground.copy(alpha = 0.08f), Modifier.padding(start = if (right) 8.dp else 10.dp, end = if (right) 10.dp else 8.dp, top = 10.dp),
                glideMs, if (state.phase == Phase.DONE) FastOutSlowInEasing else LinearEasing,
            )
        }
    }
    ServersSheet(serversOpen, { serversOpen = false }, servers, selectedId, services)
}

@Composable
internal fun speedTint(services: EfiraApp.Services): Color {
    val phase by remember(services) { services.speedTests.state.map { it.phase }.distinctUntilChanged() }
        .collectAsStateWithLifecycle(services.speedTests.state.value.phase)
    return when (phase) {
        Phase.DOWNLOAD -> DOWN
        Phase.UPLOAD -> UP
        else -> Color.Transparent
    }
}

/** Time for the bar's line to run to its end once the test is done, ms; it fades afterwards. */
private const val RUN_OUT_MS = 450

@Composable
private fun BarIcon(icon: Int, description: String, onClick: () -> Unit) {
    Box(Modifier.size(40.dp).pressable(onClick, shape = CircleShape, pressedScale = 0.9f), contentAlignment = Alignment.Center) {
        AppIcon(icon, tint = appColors.foreground, size = 18.dp, description = description)
    }
}

/** As wide as a bar's start/stop button plus its gap; [right]: the button is at the right end. */
@Composable
internal fun UnderButton(right: Boolean = false, content: @Composable () -> Unit) {
    Box(
        Modifier.width(40.dp).padding(start = if (right) 0.dp else 4.dp, end = if (right) 4.dp else 0.dp).wrapContentWidth(unbounded = true),
        contentAlignment = Alignment.Center,
    ) { content() }
}

/** Elapsed time of a test or script, by the [now] clock. */
@Composable
internal fun RunClock(running: Boolean, startedAt: Long, endedAt: Long, now: () -> Long) {
    val ms = runMs(running, startedAt, endedAt, now)
    Text(clock(ms), style = AppType.xs.copy(fontSize = 11.sp, fontFeatureSettings = "tnum"), color = appColors.mutedForeground.copy(alpha = 0.55f), maxLines = 1, softWrap = false)
}

/** Time since [startedAt], updated every second, or the whole time once ended. */
@Composable
internal fun runMs(running: Boolean, startedAt: Long, endedAt: Long, now: () -> Long): Long {
    val ms by produceState((if (running) now() else endedAt) - startedAt, running, startedAt, endedAt) {
        if (!running) value = endedAt - startedAt
        while (running) {
            value = now() - startedAt
            // Wake at the next whole second so none is skipped.
            delay(1000 - value.mod(1000L))
        }
    }
    return ms
}

@Composable
private fun SmallRate(up: Boolean, bps: Double?, unit: SpeedUnit) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(3.dp)) {
        DirectionMark(up, if (up) UP else DOWN, 12.dp)
        Text(bps?.let { speedText(it, unit) } ?: "—", style = AppType.xsSemibold.copy(fontFeatureSettings = "tnum"), color = appColors.foreground, maxLines = 1)
    }
}

// ───────────────────────────── Numbers ─────────────────────────────

/** A speed in [unit]: two decimals under 10, one under 100, none above; "…" for a negative (unknown) value. */
internal fun speedText(bps: Double, unit: SpeedUnit): String {
    if (bps < 0) return "…"
    val value = bps / unit.bitsPerUnit
    val digits = when {
        value < 10 -> 2
        value < 100 -> 1
        else -> 0
    }
    return NumberFormat.getNumberInstance().apply {
        minimumFractionDigits = digits
        maximumFractionDigits = digits
        isGroupingUsed = false
    }.format(value)
}

private fun unitRes(unit: SpeedUnit): Int = when (unit) {
    SpeedUnit.MBIT -> R.string.speed_mbps
    SpeedUnit.MBYTE -> R.string.speed_mbyte_s
}

@Composable
internal fun unitText(unit: SpeedUnit): String = stringResource(unitRes(unit))

internal fun msText(ms: Double): String = NumberFormat.getNumberInstance().apply { maximumFractionDigits = if (ms < 10) 1 else 0 }.format(ms)

private fun axisText(value: Float): String = NumberFormat.getNumberInstance().apply {
    maximumFractionDigits = 1
    isGroupingUsed = false
}.format(value)

/** The graph's top: the next round figure at least 5 % above the fastest speed, so the curve runs close below it. */
private fun niceTop(value: Float): Float {
    val steps = floatArrayOf(
        1f, 2f, 3f, 5f, 8f, 10f, 15f, 20f, 25f, 30f, 40f, 50f, 60f, 75f, 100f, 125f, 150f, 200f, 250f, 300f, 400f, 500f, 600f, 750f,
        1000f, 1250f, 1500f, 2000f, 2500f, 3000f, 4000f, 5000f,
    )
    return steps.firstOrNull { it >= value * 1.05f } ?: value * 1.1f
}

private fun dateTime(at: Long): String = SimpleDateFormat("dd.MM HH:mm", Locale.US).format(Date(at))
