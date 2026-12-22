package com.efira.app.ui.modem

import android.telephony.TelephonyManager
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.indication
import androidx.compose.ui.semantics.Role
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.ui.graphics.lerp
import com.efira.app.ui.filters.TickBox
import kotlinx.coroutines.flow.first
import androidx.compose.runtime.snapshotFlow
import androidx.compose.animation.core.tween
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.Crossfade
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.scaleIn
import androidx.compose.animation.togetherWith
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.pulltorefresh.PullToRefreshDefaults
import androidx.compose.material3.pulltorefresh.pullToRefresh
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.runtime.key
import androidx.compose.ui.platform.LocalWindowInfo
import kotlinx.coroutines.delay
import com.efira.app.ui.settings.Group
import com.efira.app.ui.settings.CardRows
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxHeight
import com.efira.app.ui.filters.FoldArrow
import com.efira.app.ui.filters.Reveal
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.efira.app.R
import com.efira.app.modem.BandFamily
import com.efira.app.modem.CellLock
import com.efira.app.modem.CellRole
import com.efira.app.modem.Forcing
import com.efira.app.modem.ForcingCommand
import com.efira.app.modem.BandGroups
import com.efira.app.modem.BandRegion
import com.efira.app.modem.ForcingPreset
import com.efira.app.modem.ForcingPresets
import com.efira.app.modem.GsmCellId
import com.efira.app.modem.ModemMonitor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.ime
import com.efira.app.modem.NetworkMode
import com.efira.app.modem.NrMode
import com.efira.app.modem.Rat
import com.efira.app.modem.ResolvedSim
import com.efira.app.modem.SimControl
import com.efira.app.modem.SourceKind
import com.efira.app.modem.UsageSetting
import com.efira.app.modem.shizuku.ShizukuForcing
import com.efira.app.ui.components.ButtonKind
import com.efira.app.ui.components.GlassModalSheet
import com.efira.app.ui.components.AppButton
import com.efira.app.ui.components.AppIcon
import com.efira.app.ui.components.AppTextField
import com.efira.app.ui.components.pressable
import com.efira.app.ui.filters.ToggleChip
import com.efira.app.ui.settings.Segment
import com.efira.app.ui.settings.hideId
import com.efira.app.ui.settings.Segmented
import com.efira.app.ui.settings.Spinner
import com.efira.app.ui.settings.RowTitleStyle
import com.efira.app.ui.statistics.Hairline
import com.efira.app.ui.theme.AppType
import com.efira.app.ui.theme.appColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** What the page is editing; null shows the list. */
private sealed class Editing {
    /** A band list in full; [start] is the choice it opens with, else the held lock. */
    data class Bands(val family: BandFamily, val start: Set<Int>? = null) : Editing()
    data object Cells : Editing()
    data object NrCells : Editing()

    /** A GSM or 3G cell lock. */
    data class OlderCells(val rat: Rat) : Editing()

    /** The GSM cells the modem is told to avoid. */
    data object GsmBlocked : Editing()

    /** The LTE channels the SIM must not camp on. */
    data object LteBlocked : Editing()
    data object Aggregation : Editing()

    data object Radio : Editing()
    data object Plmn : Editing()
    data object Restart : Editing()
    data object EnDc : Editing()

    /** A template; [id] null means a new one. */
    data class Preset(val id: String?) : Editing()
}

/**
 * Modem forcing for the selected SIM. With root: QMI on Qualcomm, the engineering menu on Shannon
 * (modem/sec/ShannonForcing); without root: Shizuku (modem/shizuku), as on a rooted Galaxy whose Shannon lacks that
 * menu (root in Shizuku's place). Everything is written to the modem and survives a reboot until
 * [ForcingCommand.ClearAll] (without root: while the radio keeps it).
 */
@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
@Composable
internal fun ForcingPage(modem: ModemMonitor, sim: ResolvedSim?, sims: List<ResolvedSim>, picked: Int, onSim: (Int) -> Unit, rooted: Boolean, bottom: Dp) {
    val colors = appColors
    val scope = rememberCoroutineScope()
    val held by modem.forcing.collectAsStateWithLifecycle()
    val slot = sim?.sim?.slot
    val state = slot?.let { held[it] }
    var editing by remember { mutableStateOf<Editing?>(null) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    // After a change without root: what the radio accepted and what it did not.
    var note by remember { mutableStateOf<String?>(null) }
    val shizuku by modem.shizuku.status.collectAsStateWithLifecycle()
    val ready = rooted || shizuku.phase == ShizukuForcing.Phase.READY
    // Rooted, but no modem menu (a Galaxy's Shannon): forcing goes through Android's radio interface.
    val byAndroid by modem.forcingByAndroid.collectAsStateWithLifecycle()
    val family by modem.family.collectAsStateWithLifecycle()
    // Re-read without blocking the page (on window focus and on pull) to pick up locks set in another app. Changes
    // wait for it ([settled]); [pulled] means the pull's spinner is up.
    var rereading by remember { mutableStateOf(false) }
    var pulled by remember { mutableStateOf(false) }
    suspend fun settled() = snapshotFlow { rereading }.first { !it }

    fun run(command: ForcingCommand?) {
        if (slot == null || busy) return
        busy = true
        error = null
        if (command != null) note = null
        val tapped = System.currentTimeMillis()
        scope.launch {
            settled()
            val waited = System.currentTimeMillis() - tapped
            val result = modem.force(slot, command)
            busy = false
            error = result.error
            if (command != null) note = result.note
            if (result.error == null && command != null) editing = null
            // Log slow changes with a time breakdown, for debug archives.
            val took = System.currentTimeMillis() - tapped
            if (command != null && took >= SLOW_CHANGE_MS) {
                com.efira.app.modem.ModemJournal.add("Forcing page: ${command.describe()} held the page for ${took / 100 / 10.0} s (${waited / 100 / 10.0} s of it waiting for a read under way)", slot)
            }
        }
    }

    /** Re-reads what the modem holds ([rereading]); [pull] if from a pull, whose failure is then shown. */
    fun reread(pull: Boolean) {
        if (slot == null || !ready || busy) return
        if (rereading) {
            if (pull) pulled = true
            return
        }
        rereading = true
        pulled = pull
        scope.launch {
            val started = System.currentTimeMillis()
            val result = modem.force(slot, null)
            // A pull keeps its spinner up at least [PULL_MIN_MS] (a Qualcomm read is faster).
            if (pull) delay(PULL_MIN_MS - (System.currentTimeMillis() - started))
            rereading = false
            if (pulled) error = result.error
            pulled = false
        }
    }
    // Re-read when the window regains focus (after another app, a dialog or the notification shade); not on open.
    val focused = LocalWindowInfo.current.isWindowFocused
    var away by remember { mutableStateOf(false) }
    LaunchedEffect(focused) {
        if (!focused) away = true
        else if (away) {
            away = false
            reread(pull = false)
        }
    }
    // Templates, the one being applied, and its current step.
    val context = LocalContext.current
    val presetStore = remember { ForcingPresets.of(context) }
    val presets by presetStore.all.collectAsStateWithLifecycle()
    var applying by remember { mutableStateOf<String?>(null) }
    var step by remember { mutableStateOf<String?>(null) }
    // Calling over LTE, Wi-Fi and 5G: phone settings, not the modem's, so read separately (root or Shizuku).
    val simControl = remember { SimControl(context.applicationContext) }
    var calls by remember(slot) { mutableStateOf(emptyMap<SimControl.CallKind, Boolean>()) }
    var callsAsked by remember { mutableStateOf(0) }
    LaunchedEffect(slot, ready, callsAsked) {
        calls = if (slot == null || !ready) emptyMap() else withContext(Dispatchers.IO) {
            runCatching { simControl.read().firstOrNull { it.slot == slot && it.enabled }?.let { simControl.calling(it) } }.getOrNull().orEmpty()
        }
    }

    /**
     * Locks a GSM or 3G cell. A SIM on another technology would only move at its next cell search (minutes), so where
     * the lock doesn't take it there ([OlderLockRules.narrows]) it is re-registered, outside the page's scope: its
     * radio must not be left off if the page goes away.
     */
    fun lockOlder(rat: Rat, channel: Int, code: Int?, more: List<Int> = emptyList(), stay: Boolean = false) {
        val held = state ?: return
        if (slot == null || busy) return
        busy = true
        error = null
        note = null
        val elsewhere = !held.older.narrows && sim?.primary?.cell?.rat != rat
        scope.launch {
            settled()
            val result = modem.force(slot, ForcingCommand.LockCellOf(rat, channel, code, rat == Rat.GSM && pcs1900(held, sim, channel), more, stay))
            busy = false
            error = result.error
            note = result.note
            if (result.error != null) return@launch
            editing = null
            if (!elsewhere) return@launch
            val own = withContext(Dispatchers.IO) { runCatching { simControl.read().firstOrNull { it.slot == slot && it.enabled } }.getOrNull() } ?: return@launch
            android.widget.Toast.makeText(context, context.getString(R.string.modem_sim_reregistering, slot + 1), android.widget.Toast.LENGTH_SHORT).show()
            launch(kotlinx.coroutines.NonCancellable) {
                runCatching { simControl.reregister(own) }.onFailure { error = context.getString(R.string.modem_sim_failed, it.message ?: it.javaClass.simpleName) }
            }
        }
    }

    fun setCalling(kind: SimControl.CallKind, on: Boolean) {
        if (slot == null || busy) return
        busy = true
        error = null
        scope.launch {
            val failure = try {
                withContext(Dispatchers.IO) {
                    val own = simControl.read().firstOrNull { it.slot == slot && it.enabled } ?: throw java.io.IOException("SIM ${slot + 1} is not on")
                    simControl.setCalling(own, kind, on)
                }
                null
            } catch (stopped: kotlinx.coroutines.CancellationException) {
                throw stopped
            } catch (failed: Exception) {
                failed.message ?: failed.javaClass.simpleName
            }
            // Shown switched at once; the real state is read back after.
            if (failure == null) calls = calls + (kind to on)
            busy = false
            error = failure
            callsAsked++
        }
    }
    val choice = BandChoice(rememberBandRegion(sim), remember { com.efira.app.modem.SeenBands(context) })

    fun applyPreset(preset: ForcingPreset) {
        val before = state ?: return
        if (slot == null || busy) return
        busy = true
        error = null
        note = null
        applying = preset.id
        scope.launch {
            settled()
            // Start from the state after any read in progress, not the one before it.
            val start = modem.forcing.value[slot] ?: before
            // In place of a template that holds the SIM: what that one set and this one doesn't name is released.
            val result = preset.after(presetStore.all.value, start).applyFrom(start, { modem.force(slot, it, hold = true) }, { modem.settleForcing(slot) }) { step = it.describe() }
            busy = false
            applying = null
            step = null
            // On a partial failure the earlier changes are rolled back, and the message says so.
            error = result.error?.let { if (result.undone) it + "\n" + context.getString(R.string.modem_preset_undone) else it }
            note = result.note
        }
    }
    // The slot the restart page was opened for, kept while the SIM drops out during the restart.
    var restartSlot by remember { mutableStateOf<Int?>(null) }
    // What waits for a modem restart waits for the phone's here.
    val phoneRestart = restartBlock(modem) != null
    // On open or SIM change, read afresh after any read in progress; an open editor shows the new SIM's values.
    LaunchedEffect(ready, slot) {
        if (ready && slot != null) {
            snapshotFlow { busy }.first { !it }
            run(null)
        }
    }
    // Back to the list if the other SIM lacks this band family (NR split into SA and NSA, or not).
    LaunchedEffect(state) {
        val open = editing
        if (open is Editing.Bands && state != null && open.family !in state.families) editing = null
    }
    BackHandler(editing != null) {
        editing = null
        error = null
    }

    Column(Modifier.fillMaxSize()) {
        val now = editing
        // The spinner and clear button go before the SIM switch so it stays put. With no service the title line says
        // so: a lock may have taken the SIM off the air, and this page releases it.
        val line = simLine(sim).ifEmpty { if (sim?.sim?.mode == NetworkMode.NONE) stringResource(R.string.modem_no_service_title) else "" }
        ModemTitleBar(AnnotatedString(stringResource(R.string.nav_modem_forcing)), line, sims, picked, onSim, leading = {
            val enter = fadeIn(tween(VALUE_MS)) + expandHorizontally(tween(VALUE_MS), expandFrom = Alignment.Start)
            val exit = fadeOut(tween(VALUE_MS)) + shrinkHorizontally(tween(VALUE_MS), shrinkTowards = Alignment.Start)
            AnimatedVisibility(busy, enter = enter, exit = exit) {
                Box(Modifier.size(40.dp), contentAlignment = Alignment.Center) { Spinner(colors.mutedForeground) }
            }
            val clearable = now == null && state?.any == true
            AnimatedVisibility(clearable, enter = enter, exit = exit) {
                AppButton(
                    stringResource(R.string.modem_forcing_clear_all), { if (clearable) state?.let { run(ForcingCommand.ClearAll(it)) } },
                    kind = ButtonKind.OUTLINE, height = 32.dp, enabled = !busy,
                )
            }
        })
        Column(Modifier.weight(1f).then(LocalSimFade.current?.content ?: Modifier)) {
            AnimatedContent(
                now,
                transitionSpec = { com.efira.app.ui.components.screenChange(forward = targetState != null) },
                label = "forcing-editor",
            ) { shown ->
                Column(Modifier.fillMaxSize().background(colors.background)) {
                    if (shown != null) {
                        Row(Modifier.fillMaxWidth().padding(start = 6.dp, end = 16.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                            Box(Modifier.size(36.dp).pressable({ editing = null; error = null }, shape = CircleShape, pressedScale = 0.9f), contentAlignment = Alignment.Center) {
                                AppIcon(R.drawable.ic_arrow_left, tint = colors.foreground, size = 18.dp, description = stringResource(R.string.modem_forcing_back))
                            }
                            val heading = if (shown is Editing.Preset) stringResource(if (shown.id == null) R.string.modem_preset_new else R.string.modem_preset_edit) else title(shown, state?.nrLockSa != false)
                            Text(heading, style = AppType.base.copy(fontWeight = FontWeight(500)), color = colors.foreground, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        Hairline(colors.border)
                    }
                    // The error, else the radio's note on the last change (a failed pull shows until a read succeeds).
                    @Composable
                    fun Said() {
                        val said = error?.let { (if (it == com.efira.app.modem.sec.NO_MENU) it else stringResource(R.string.modem_forcing_failed, it)) to true }
                            ?: note?.let { it to false }
                        AnimatedContent(
                            said,
                            transitionSpec = { fadeIn(tween(VALUE_MS)) togetherWith fadeOut(tween(VALUE_MS)) using SizeTransform(clip = false) },
                            label = "forcing-said",
                        ) { line ->
                            if (line != null) Text(
                                line.first, style = AppType.xs, color = if (line.second) colors.destructive else colors.amber,
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                            )
                        }
                    }
                    // Above full-height editors it stays put; in the list it scrolls and moves with the pull.
                    val listed = !(ready && state != null && (shown is Editing.Bands || shown is Editing.Radio || shown is Editing.Preset))
                    if (shown == editing && !listed) Said()
                    when {
                        // Full-height editors with their own scrolling, buttons pinned above the floating bar.
                        ready && state != null && shown is Editing.Bands ->
                            BandsEditor(state, shown.family, shown.start, choice, busy, bottom) { run(ForcingCommand.Bands(shown.family, it)) }
                        ready && state != null && shown is Editing.Radio ->
                            // Pixel Shannon: combination-file rows; otherwise Qualcomm NV items.
                            if (com.efira.app.modem.sec.ShannonSource.likely()) ShannonPrefsEditor(modem, slot ?: 0, bottom) else RadioEditor(modem, slot ?: 0, bottom)
                        ready && state != null && shown is Editing.Preset -> PresetEditor(
                            state, sim, shown.id, presets.firstOrNull { it.id == shown.id }, choice, bottom,
                            onSave = { presetStore.save(it); editing = null },
                            onDelete = shown.id?.let { id -> { presetStore.delete(id); editing = null } },
                        )
                        // Focus changes re-read by themselves; pull to refresh is for a window that stays in
                        // front, as in split screen.
                        else -> {
                            val pullState = rememberPullToRefreshState()
                            // The list follows the finger and dims during the read. Offset and alpha are read in the
                            // graphics layer, so the pull causes no recomposition.
                            val dim by animateFloatAsState(if (pulled) PULL_DIM else 1f, tween(if (pulled) PULL_DIM_IN_MS else PULL_DIM_OUT_MS), label = "pull-dim")
                            Box(
                                Modifier.weight(1f).fillMaxWidth()
                                    .pullToRefresh(pulled, pullState, enabled = ready && slot != null && !busy) { reread(pull = true) },
                            ) {
                                Column(
                                    Modifier.fillMaxSize()
                                        .graphicsLayer {
                                            translationY = pullState.distanceFraction * PullToRefreshDefaults.PositionalThreshold.toPx()
                                            alpha = dim
                                        }
                                        .verticalScroll(rememberScrollState()).padding(bottom = bottom),
                                ) {
                                    if (shown == editing) Said()
                                    when {
                                        !ready -> ShizukuSetup(modem, shizuku)
                                        // First: the SIM drops out during a restart, and this editor must stay.
                                        shown is Editing.Restart -> RestartEditor(modem, restartSlot ?: slot ?: 0, rooted)
                                        // No engineering menu (Galaxy firmware) and nothing read via Android's radio
                                        // interface: still offer Samsung's own band menu.
                                        state == null && (error == com.efira.app.modem.sec.NO_MENU || byAndroid) -> {
                                            // Hidden while an error is shown, e.g. after a failed pull.
                                            AnimatedVisibility(
                                                error == null,
                                                enter = fadeIn(tween(VALUE_MS)) + expandVertically(tween(VALUE_MS)),
                                                exit = fadeOut(tween(VALUE_MS)) + shrinkVertically(tween(VALUE_MS)),
                                            ) {
                                                Text(
                                                    stringResource(if (busy || rereading) R.string.modem_forcing_reading else R.string.modem_forcing_unread),
                                                    style = AppType.sm, color = colors.mutedForeground, modifier = Modifier.padding(16.dp),
                                                )
                                            }
                                            var there by remember { mutableStateOf(false) }
                                            LaunchedEffect(Unit) { there = com.efira.app.modem.shizuku.SamsungBandMenu.available(context) }
                                            AnimatedVisibility(
                                                there,
                                                enter = fadeIn(tween(VALUE_MS)) + expandVertically(tween(VALUE_MS)),
                                                exit = fadeOut(tween(VALUE_MS)) + shrinkVertically(tween(VALUE_MS)),
                                            ) {
                                                Column {
                                                    Group("Modem")
                                                    CardRows { SamsungMenuRow(modem) }
                                                }
                                            }
                                        }
                                        state == null -> Text(
                                            stringResource(if (busy || rereading) R.string.modem_forcing_reading else R.string.modem_forcing_unread),
                                            style = AppType.sm, color = colors.mutedForeground, modifier = Modifier.padding(16.dp),
                                        )
                                        shown == null -> Overview(
                                            state, sim, radio = rooted && (family == SourceKind.QUALCOMM || family == SourceKind.SHANNON && com.efira.app.modem.sec.ShannonNv.pixel),
                                            samsung = {
                                                SamsungMenuRow(modem)
                                                if (state.androidBandMenu) AndroidMenuRow(modem)
                                            },
                                            choice = choice, busy = busy, onBands = { family, bands -> run(ForcingCommand.Bands(family, bands)) },
                                            onTechnologies = { run(ForcingCommand.Technologies(it)) },
                                            onMode = { run(ForcingCommand.Mode(it)) },
                                            onUsage = { run(ForcingCommand.Usage(it)) },
                                            presets = {
                                                Presets(state, presets, applying, step, busy, onApply = { applyPreset(it) }) { id ->
                                                    editing = Editing.Preset(id)
                                                    error = null
                                                    note = null
                                                }
                                            },
                                            calls = calls,
                                            onCalling = { kind, on -> setCalling(kind, on) },
                                            phoneRestart = phoneRestart,
                                        ) {
                                            editing = it
                                            error = null
                                            note = null
                                            if (it == Editing.Restart) restartSlot = slot
                                        }
                                        shown is Editing.Cells -> {
                                            // Qualcomm: the acquisition database's cells, beside the heard ones.
                                            val known by androidx.compose.runtime.produceState(emptyList<com.efira.app.modem.qc.KnownCell>(), slot, family) {
                                                if (slot != null && rooted && family == SourceKind.QUALCOMM) value = runCatching { modem.knownCells(slot) }.getOrDefault(emptyList())
                                            }
                                            CellsEditor(
                                                state, sim, busy, Rat.LTE, { earfcn, pcis -> run(ForcingCommand.LockCells(earfcn, pcis)) }, known = known,
                                                // Shannon's PCI lock is shared: with two SIMs it hits both.
                                                sharedPci = state.lockOnRestart && sims.size > 1, phoneRestart = phoneRestart,
                                                onChannels = { earfcns -> run(ForcingCommand.LockCells(earfcns.first(), emptyList(), earfcns.drop(1))) },
                                            ) { run(ForcingCommand.ReleaseCells) }
                                        }
                                        shown is Editing.NrCells -> CellsEditor(state, sim, busy, Rat.NR, { arfcn, pcis -> run(ForcingCommand.LockNrCell(arfcn, pcis.firstOrNull())) }) { run(ForcingCommand.ReleaseNrCell) }
                                        shown is Editing.OlderCells -> {
                                            // 3G kept on the cell it is on, locked together with the channel.
                                            var stay by remember(state.wcdmaStay) { mutableStateOf(state.wcdmaStay == true) }
                                            val stays = shown.rat == Rat.WCDMA && state.wcdmaStay != null
                                            CellsEditor(
                                                state, sim, busy, shown.rat, { channel, codes -> lockOlder(shown.rat, channel, codes.firstOrNull(), stay = stays && stay) },
                                                phoneRestart = phoneRestart,
                                                onChannels = { channels -> lockOlder(shown.rat, channels.first(), null, channels.drop(1), stays && stay) },
                                                extra = if (!stays) null else {
                                                    { StayRow(stay, busy) { stay = it } }
                                                },
                                                extraChanged = stays && stay != state.wcdmaStay,
                                            ) { run(ForcingCommand.ReleaseCellOf(shown.rat)) }
                                        }
                                        shown == Editing.LteBlocked -> LteBlockEditor(state, sim, busy, phoneRestart) { run(ForcingCommand.BlockLte(it)) }
                                        shown == Editing.GsmBlocked -> GsmBlockEditor(state, sim, busy) { run(ForcingCommand.BlockGsm(it)) }
                                        shown is Editing.Aggregation -> state.aggregation?.let { on -> SwitchEditor(on, busy, state) { run(ForcingCommand.Aggregation(it)) } }
                                        shown is Editing.Plmn -> PlmnEditor(state, sim, modem, busy, rooted, { mcc, mnc, digits -> run(ForcingCommand.LockPlmn(mcc, mnc, digits)) }) { run(ForcingCommand.ReleasePlmn) }
                                        shown is Editing.EnDc -> state.enDc?.let { current -> SwitchEditor(current, busy, state) { on ->
                                            if (slot != null && !busy) {
                                                busy = true
                                                error = null
                                                scope.launch {
                                                    settled()
                                                    val result = modem.setEnDc(slot, on)
                                                    busy = false
                                                    error = result.error
                                                    if (result.error == null) editing = null
                                                }
                                            }
                                        } }
                                        else -> Unit
                                    }
                                    Spacer(Modifier.height(10.dp))
                                }
                                com.efira.app.ui.splash.TildeRefreshIndicator(pullState, pulled, Modifier.align(Alignment.TopCenter), containerColor = colors.card, color = colors.foreground)
                            }
                        }
                    }
                }
            }
        }
    }
}


private fun title(editing: Editing, nrLockSa: Boolean): String = when (editing) {
    is Editing.Bands -> "Preferred ${editing.family.title} band"
    Editing.Cells -> "LTE cell lock"
    Editing.NrCells -> if (nrLockSa) "NR SA cell lock" else "NR cell lock"
    is Editing.OlderCells -> olderLockTitle(editing.rat)
    Editing.GsmBlocked -> "Blocked GSM cells"
    Editing.LteBlocked -> "Blocked LTE channels"
    Editing.Aggregation -> "Carrier aggregation"
    Editing.Radio -> "Data preferences"
    Editing.Plmn -> "PLMN lock"
    Editing.Restart -> "Restart modem"
    Editing.EnDc -> "EN-DC"
    is Editing.Preset -> ""
}

private val BAND_ORDER = listOf(BandFamily.NR, BandFamily.NR_SA, BandFamily.NR_NSA, BandFamily.LTE, BandFamily.WCDMA, BandFamily.CDMA, BandFamily.GSM)

private fun olderLockTitle(rat: Rat): String = (if (rat == Rat.GSM) BandFamily.GSM else BandFamily.WCDMA).title + " cell lock"

/**
 * Whether a GSM ARFCN in 512–810 (shared by 1800 and 1900 MHz) means PCS 1900: by a cell heard on it, else by the
 * allowed bands, else by the SIM's network region (North America has no 1800).
 */
internal fun pcs1900(state: Forcing, sim: ResolvedSim?, channel: Int): Boolean {
    if (channel !in 512..810) return false
    val heard = (listOfNotNull(sim?.primary) + sim?.neighbours.orEmpty()).firstOrNull { it.cell.rat == Rat.GSM && it.cell.arfcn == channel }?.cell?.band
    if (heard != null) return heard == 1900
    val allowed = state.allowed(BandFamily.GSM)
    if (1900 in allowed != 1800 in allowed) return 1900 in allowed
    return sim?.primary?.cell?.mcc?.toIntOrNull()?.let(BandRegion::of) == BandRegion.NORTH_AMERICA
}

private fun bandNames(family: BandFamily, bands: Collection<Int>): String = bands.sorted().joinToString(", ") { family.prefix + it }

/** A lock's bands; one keeping [BandGroups.most] of [open] is named by the bands it leaves out. */
private fun bandSummary(family: BandFamily, allowed: Set<Int>, open: Set<Int>): String {
    val left = open - allowed
    return if (left.isNotEmpty() && open.containsAll(allowed) && BandGroups.most(allowed, open)) "All except " + bandNames(family, left) else bandNames(family, allowed)
}

/**
 * What band lists show first: the [region]'s bands, the ones this phone has used there ([seenBands] since install;
 * without root also the modem's [Forcing.seen]) and the ones held now.
 */
private class BandChoice(val region: BandRegion, private val seenBands: com.efira.app.modem.SeenBands) {
    fun seen(state: Forcing, family: BandFamily): Set<Int> {
        val kept = if (family == BandFamily.NR_SA || family == BandFamily.NR_NSA) BandFamily.NR else family
        return state.seen[family].orEmpty() + seenBands.of(region, kept)
    }

    fun groups(
        state: Forcing,
        family: BandFamily,
        all: Set<Int> = state.hardware[family].orEmpty(),
        held: Set<Int> = if (state.forced(family)) state.allowed(family) else emptySet(),
    ): BandGroups = BandGroups.of(family, all, region, seen(state, family), held)
}

/** Region of the last network seen, used while a SIM has no service. */
@Volatile
private var lastRegion: BandRegion? = null

/**
 * The SIM's region: from the serving cell's MCC, else Android's current network, else the SIM's home network; else
 * the last known region, or Europe.
 */
@Composable
private fun rememberBandRegion(sim: ResolvedSim?): BandRegion {
    val context = LocalContext.current
    val serving = sim?.sim?.cells.orEmpty().firstNotNullOfOrNull { cell -> cell.mcc?.toIntOrNull()?.let(BandRegion::of) }
    val subscription = sim?.sim?.subscriptionId?.takeIf { it != android.telephony.SubscriptionManager.INVALID_SUBSCRIPTION_ID }
    val android = remember(subscription, serving == null) {
        subscription?.let { id ->
            runCatching {
                val telephony = context.getSystemService(TelephonyManager::class.java)?.createForSubscriptionId(id)
                listOfNotNull(telephony?.networkOperator, telephony?.simOperator).firstNotNullOfOrNull { it.take(3).toIntOrNull()?.let(BandRegion::of) }
            }.getOrNull()
        }
    }
    val region = serving ?: android
    if (region != null) lastRegion = region
    return region ?: lastRegion ?: BandRegion.EUROPE
}

@Composable
private fun regionTitle(region: BandRegion): String = stringResource(
    when (region) {
        BandRegion.EUROPE -> R.string.modem_bands_europe
        BandRegion.NORTH_AMERICA -> R.string.modem_bands_north_america
        BandRegion.LATIN_AMERICA -> R.string.modem_bands_latin_america
        BandRegion.MIDDLE_EAST -> R.string.modem_bands_middle_east
        BandRegion.ASIA -> R.string.modem_bands_asia
        BandRegion.OCEANIA -> R.string.modem_bands_oceania
        BandRegion.AFRICA -> R.string.modem_bands_africa
    },
)

/** [Forcing.legacyBandsNote] in a 2G or 3G band editor, before a lock is made. The last text stays while it folds. */
@Composable
private fun LegacyBandsNote(state: Forcing, family: BandFamily, modifier: Modifier) {
    // What is off already concerns GSM alone; the rest warns of a 2G or 3G lock.
    val note = state.legacyBandsNote?.takeIf { family == BandFamily.GSM || family == BandFamily.WCDMA && state.off.isEmpty() }
    val last = remember { arrayOfNulls<String>(1) }
    if (note != null) last[0] = note
    AnimatedVisibility(
        note != null,
        enter = fadeIn(tween(VALUE_MS)) + expandVertically(tween(VALUE_MS)),
        exit = fadeOut(tween(VALUE_MS)) + shrinkVertically(tween(VALUE_MS)),
    ) {
        Text(note ?: last[0].orEmpty(), style = AppType.xs, color = appColors.amber, modifier = modifier)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BandQuickRow(state: Forcing, family: BandFamily, choice: BandChoice, open: Boolean, busy: Boolean, onToggle: () -> Unit, onFull: (Set<Int>?) -> Unit, onApply: (Set<Int>) -> Unit) {
    val colors = appColors
    val forced = state.forced(family)
    val allowed = state.allowed(family)
    Column(Modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth().pressable(onToggle, shape = RectangleShape, pressedScale = 1f).padding(start = 16.dp, end = 14.dp, top = 11.dp, bottom = 11.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text("Preferred ${family.title} band", style = AppType.smMedium, color = colors.foreground)
                // An empty list means the technology is off (that is how Shannon turns one off).
                val off = state.off[family].orEmpty()
                RowValue(if (forced) bandSummary(family, allowed, state.open(family)).ifEmpty { "Off" } else if (off.isNotEmpty()) "All except " + bandNames(family, off) else "All", forced)
            }
            FoldArrow(open, colors.mutedForeground, 16.dp)
        }
        com.efira.app.ui.filters.Reveal(open) {
            // Starts from the held lock; with no lock, empty, so a tap picks the band to keep to.
            val start = if (forced) allowed else emptySet()
            var chosen by remember(state, family) { mutableStateOf(start) }
            var wave by remember(state, family) { mutableStateOf(false) }
            val all = state.hardware[family].orEmpty()
            val groups = remember(state, family, choice.region) { choice.groups(state, family) }
            val main = groups.main
            LegacyBandsNote(state, family, Modifier.padding(start = 16.dp, end = 16.dp, bottom = 8.dp))
            // All and Invert take every band of the modem, as in the full list: those folded away here too.
            Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 6.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                if (groups.rest.isNotEmpty()) Text(regionTitle(choice.region), style = AppType.xs, color = colors.mutedForeground, modifier = Modifier.weight(1f))
                else Spacer(Modifier.weight(1f))
                AllInvert(
                    { if (!busy) { wave = true; chosen = state.open(family) } },
                    { if (!busy) { wave = true; chosen = all - chosen } },
                )
            }
            val step = if (wave) waveStep(main.size) else 0
            FlowRow(
                Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 2.dp, bottom = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                main.forEachIndexed { i, band ->
                    BandChip(family, band, band in chosen, i * step) {
                        if (!busy) {
                            wave = false
                            chosen = if (band in chosen) chosen - band else chosen + band
                        }
                    }
                }
            }
            Row(Modifier.fillMaxWidth().padding(start = 4.dp, end = 12.dp, top = 4.dp, bottom = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                // The full list opens with the choice made here, if any.
                Row(
                    Modifier.height(40.dp).pressable({ onFull(chosen.takeIf { it != start }) }, shape = androidx.compose.foundation.shape.RoundedCornerShape(8.dp), pressedScale = 0.97f)
                        .padding(horizontal = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(stringResource(R.string.modem_bands_full_list), style = AppType.smMedium, color = colors.primary)
                    TickedBeyond(remember(chosen, main) { chosen.count { it !in main } })
                    AppIcon(R.drawable.ic_arrow_right, tint = colors.primary, size = 14.dp, modifier = Modifier.padding(start = 2.dp))
                }
                Spacer(Modifier.weight(1f))
                if (forced) {
                    AppButton(stringResource(R.string.modem_forcing_release), { onApply(state.open(family)) }, kind = ButtonKind.OUTLINE, height = 34.dp, enabled = !busy)
                    Spacer(Modifier.width(8.dp))
                }
                AppButton(stringResource(R.string.modem_forcing_lock), { onApply(chosen) }, height = 34.dp, enabled = !busy && chosen.isNotEmpty() && chosen != allowed)
            }
        }
    }
}

/** "+N": bands ticked that the chips above don't show. The last number stays while it folds. */
@Composable
private fun TickedBeyond(count: Int) {
    val last = remember { intArrayOf(0) }
    if (count > 0) last[0] = count
    AnimatedVisibility(
        count > 0,
        enter = fadeIn(tween(VALUE_MS)) + expandHorizontally(tween(VALUE_MS), expandFrom = Alignment.Start),
        exit = fadeOut(tween(VALUE_MS)) + shrinkHorizontally(tween(VALUE_MS), shrinkTowards = Alignment.Start),
    ) {
        AnimatedContent(
            if (count > 0) count else last[0],
            transitionSpec = { fadeIn(tween(VALUE_MS)) togetherWith fadeOut(tween(VALUE_MS)) using SizeTransform(clip = false) },
            label = "bands-beyond",
        ) { shown ->
            Text("+$shown", style = AppType.xs, color = appColors.mutedForeground, modifier = Modifier.padding(start = 6.dp))
        }
    }
}

/**
 * "All / Invert" beside a heading of bands: every band (what each place means by it), and the others than those ticked.
 * The links' own padding ends the row, so its text lines up with a heading's end.
 */
@Composable
private fun AllInvert(onAll: () -> Unit, onInvert: () -> Unit) {
    val colors = appColors
    val shape = androidx.compose.foundation.shape.RoundedCornerShape(8.dp)
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            stringResource(R.string.modem_forcing_all), style = AppType.smMedium, color = colors.primary,
            modifier = Modifier.pressable(onAll, shape = shape).padding(horizontal = 8.dp),
        )
        Text("/", style = AppType.smMedium, color = colors.mutedForeground)
        Text(
            stringResource(R.string.modem_forcing_invert), style = AppType.smMedium, color = colors.primary,
            modifier = Modifier.pressable(onInvert, shape = shape).padding(horizontal = 8.dp),
        )
    }
}

/** A tick chip; no outline (the app's chip rule). Ticking animates over [PICK_MS], [delay] ms late within a wave. */
@Composable
private fun PickChip(active: Boolean, label: String, detail: String? = null, delay: Int = 0, onClick: () -> Unit) {
    val colors = appColors
    val shape = androidx.compose.foundation.shape.RoundedCornerShape(8.dp)
    val on by animateFloatAsState(if (active) 1f else 0f, tween(PICK_MS, delayMillis = delay), label = "pick")
    Row(
        Modifier
            .background(lerp(colors.foreground.copy(alpha = if (colors.isDark) 0.07f else 0.045f), colors.primary.copy(alpha = 0.16f), on), shape)
            .pressable(onClick, shape = shape, pressedScale = 0.96f)
            .padding(start = 8.dp, end = 10.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        GlidingTickBox(on)
        Spacer(Modifier.width(7.dp))
        Text(label, style = AppType.smMedium, color = lerp(colors.mutedForeground, colors.foreground, on), maxLines = 1)
        if (detail != null) Text(" $detail", style = AppType.xs, color = colors.mutedForeground, maxLines = 1)
    }
}

/** [TickBox] animated between off and on ([on] 0…1); at either end it matches [TickBox]. */
@Composable
internal fun GlidingTickBox(on: Float) {
    val colors = appColors
    val box = androidx.compose.foundation.shape.RoundedCornerShape(4.dp)
    // Light theme: `empty` is transparent primary, not transparent black, so the fill never passes through grey.
    val empty = if (colors.isDark) colors.input.copy(alpha = colors.input.alpha * 0.3f) else colors.primary.copy(alpha = 0f)
    Box(
        Modifier.size(14.dp).background(lerp(empty, colors.primary, on), box).border(1.dp, lerp(colors.input, colors.primary, on), box),
        contentAlignment = Alignment.Center,
    ) {
        if (on > 0f) {
            AppIcon(
                R.drawable.ic_check, tint = colors.onPrimary, size = 12.dp,
                modifier = Modifier.graphicsLayer { alpha = on; scaleX = 0.6f + 0.4f * on; scaleY = 0.6f + 0.4f * on },
            )
        }
    }
}

/** Chip tick animation, ms. */
private const val PICK_MS = 200

/** Changes that block the page at least this long are logged with their timing. */
private const val SLOW_CHANGE_MS = 3_000L

/** Select-all wave: chips turn [WAVE_STEP_MS] apart, the last at most [WAVE_MS] after the first. */
private const val WAVE_STEP_MS = 16
private const val WAVE_MS = 220

/** Wave step in ms for a row of [count] chips. */
private fun waveStep(count: Int): Int = if (count > 1) minOf(WAVE_STEP_MS, WAVE_MS / (count - 1)) else 0

/** A band chip with its frequency, except GSM, whose band names are frequencies already. */
@Composable
private fun BandChip(family: BandFamily, band: Int, active: Boolean, delay: Int = 0, onClick: () -> Unit) {
    val name = family.prefix + band
    PickChip(active, name, if (family == BandFamily.GSM) null else bandFrequency(name), delay, onClick)
}

@Composable
private fun Overview(
    state: Forcing,
    sim: ResolvedSim?,
    radio: Boolean,
    samsung: @Composable () -> Unit,
    choice: BandChoice,
    busy: Boolean,
    onBands: (BandFamily, Set<Int>) -> Unit,
    onTechnologies: (Set<Rat>) -> Unit,
    onMode: (NrMode) -> Unit,
    onUsage: (UsageSetting) -> Unit,
    presets: @Composable () -> Unit,
    /** The SIM's calling switches the phone reported; empty if none. */
    calls: Map<SimControl.CallKind, Boolean>,
    onCalling: (SimControl.CallKind, Boolean) -> Unit,
    /** Pending locks wait for the phone's restart: the modem can't be restarted alone. */
    phoneRestart: Boolean,
    onEdit: (Editing) -> Unit,
) {
    val colors = appColors
    // The one unfolded row: technologies (null family) or a band list.
    var open by remember { mutableStateOf<Unfolded?>(null) }
    Column(Modifier.padding(horizontal = 12.dp)) {
        Spacer(Modifier.height(4.dp))
        presets()
        Spacer(Modifier.height(12.dp))
        // No technologies without band lists (a menu the app can't set them through): only the NR mode is left.
        AnimatedVisibility(
            state.bandsNote == null,
            enter = fadeIn(tween(VALUE_MS)) + expandVertically(tween(VALUE_MS)),
            exit = fadeOut(tween(VALUE_MS)) + shrinkVertically(tween(VALUE_MS)),
        ) {
            CardRows {
                val technologies = Unfolded(null)
                TechnologiesRow(state, open == technologies, busy, onToggle = { open = if (open == technologies) null else technologies }, onApply = onTechnologies)
            }
        }
        Group("Band")
        CardRows {
            // NR mode: a switch where settable (without root only via Samsung's control), else text when forced.
            if ((Rat.NR in state.available || state.bandsNote != null) && (state.nrModeSettable || state.modeForced)) {
                if (state.nrModeSettable) NrModeRow(state, busy, onMode) else ForcingRow("NR mode", state.modeLabel, state.modeForced, null)
            }
            state.enDc?.let { on -> ForcingRow("EN-DC", if (on) "On" else "Off", !on) { onEdit(Editing.EnDc) } }
            // MediaTek's switch. Off is not marked as forced: phones that aggregate nothing read off too.
            state.aggregation?.let { on -> ForcingRow("Carrier aggregation", if (on) "On" else "Off", false) { onEdit(Editing.Aggregation) } }
            // Every list in one order, each folding in or out as the modem's lists change (CDMA's follows its chips).
            for (family in BAND_ORDER) {
                AnimatedVisibility(
                    family in state.families,
                    enter = fadeIn(tween(VALUE_MS)) + expandVertically(tween(VALUE_MS)),
                    exit = fadeOut(tween(VALUE_MS)) + shrinkVertically(tween(VALUE_MS)),
                ) {
                    val key = Unfolded(family)
                    BandQuickRow(
                        state, family, choice, open == key, busy,
                        onToggle = { open = if (open == key) null else key },
                        onFull = { start -> onEdit(Editing.Bands(family, start)) },
                        onApply = { onBands(family, it) },
                    )
                }
            }
        }
        // Why there are no band lists, or what a change of them takes. The last text stays while the line folds away.
        val bandsNote = state.bandsNote ?: if (state.bandsRestart) stringResource(R.string.modem_forcing_bands_restart_hint) else null
        val lastBandsNote = remember { arrayOfNulls<String>(1) }
        if (bandsNote != null) lastBandsNote[0] = bandsNote
        AnimatedVisibility(
            bandsNote != null,
            enter = fadeIn(tween(VALUE_MS)) + expandVertically(tween(VALUE_MS)),
            exit = fadeOut(tween(VALUE_MS)) + shrinkVertically(tween(VALUE_MS)),
        ) {
            Text(bandsNote ?: lastBandsNote[0].orEmpty(), style = AppType.xs, color = colors.mutedForeground, modifier = Modifier.padding(start = 4.dp, end = 4.dp, top = 8.dp))
        }
        Group("Cell")
        CardRows {
            // An NR lock the modem only describes in text (set by another tool): shown, released with the rest.
            val nr = state.nrCells
            when {
                nr != null -> ForcingRow(
                    if (state.nrLockSa) "NR SA cell lock" else "NR cell lock",
                    if (nr.isEmpty()) state.nrCell ?: "Off" else nr.joinToString(", "), nr.isNotEmpty() || state.nrCell != null,
                ) { onEdit(Editing.NrCells) }
                state.nrCell != null -> ForcingRow("NR cell lock", state.nrCell, true, null)
            }
            val cells = state.lteCells
            when {
                cells == null -> ForcingRow("LTE cell lock", stringResource(R.string.modem_forcing_cells_unsupported), false, null)
                // A lock the modem only describes in text (set by another tool); clearing all releases it.
                cells.isEmpty() && state.lteCellText != null -> ForcingRow("LTE cell lock", state.lteCellText, true) { onEdit(Editing.Cells) }
                else -> ForcingRow("LTE cell lock", if (cells.isEmpty()) "Off" else cells.joinToString(", "), cells.isNotEmpty()) { onEdit(Editing.Cells) }
            }
            // 3G and GSM cell locks, where the modem has them.
            for (rat in listOf(Rat.WCDMA, Rat.GSM)) {
                val held = state.cells(rat) ?: continue
                val stays = rat == Rat.WCDMA && state.wcdmaStay == true
                val value = held.map { it.text(rat) } + listOfNotNull(stringResource(R.string.modem_forcing_stay_value).takeIf { stays })
                ForcingRow(olderLockTitle(rat), if (value.isEmpty()) "Off" else value.joinToString(", "), value.isNotEmpty()) { onEdit(Editing.OlderCells(rat)) }
            }
            state.lteBlocked?.let { blocked ->
                ForcingRow("Blocked LTE channels", if (blocked.isEmpty()) "None" else blocked.joinToString(", "), blocked.isNotEmpty()) { onEdit(Editing.LteBlocked) }
            }
            state.gsmBlocked?.let { blocked ->
                ForcingRow("Blocked GSM cells", if (blocked.isEmpty()) "None" else blocked.joinToString(", ") { CellLock(it.arfcn, it.bsic).text(Rat.GSM) }, blocked.isNotEmpty()) { onEdit(Editing.GsmBlocked) }
            }
        }
        for (rat in listOf(Rat.WCDMA, Rat.GSM)) OlderLockNote(state, rat, sim, Modifier.padding(start = 4.dp, end = 4.dp, top = 8.dp))
        // Where the modem works against the forcing (camped outside a band lock without root, a MediaTek cell lock
        // held in idle only). The last text stays while the line folds away.
        val note = state.note
        val lastNote = remember { arrayOfNulls<String>(1) }
        if (note != null) lastNote[0] = note
        AnimatedVisibility(
            note != null,
            enter = fadeIn(tween(VALUE_MS)) + expandVertically(tween(VALUE_MS)),
            exit = fadeOut(tween(VALUE_MS)) + shrinkVertically(tween(VALUE_MS)),
        ) {
            Text(note ?: lastNote[0].orEmpty(), style = AppType.xs, color = colors.amber, modifier = Modifier.padding(start = 4.dp, end = 4.dp, top = 8.dp))
        }
        // Shannon takes up and releases locks only at modem start: say so while one is pending.
        if (state.lockPending) {
            Text(stringResource(if (phoneRestart) R.string.modem_forcing_lock_pending_phone else R.string.modem_forcing_lock_pending), style = AppType.xs, color = colors.amber, modifier = Modifier.padding(start = 4.dp, end = 4.dp, top = 8.dp))
        }
        // Manual network selection and usage setting, where the modem reports them.
        if (state.usage != null || state.plmn != null) {
            Group("Network")
            CardRows {
                state.usage?.let { usage -> UsageRow(state, usage, busy, onUsage) }
                state.plmn?.let { plmn -> ForcingRow("PLMN lock", if (plmn.manual) plmn.toString() else "Automatic", plmn.manual) { onEdit(Editing.Plmn) } }
            }
        }
        // Calling over LTE, Wi-Fi and 5G is a phone setting, not forcing: not marked as forced or reset by ClearAll.
        if (calls.isNotEmpty()) {
            Group("Calls")
            CardRows {
                for ((kind, on) in calls) CallingRow(kind.label, on, busy) { onCalling(kind, it) }
            }
        }
        Group("Modem")
        CardRows {
            // Qualcomm NV items; a Pixel's Shannon has its combination file instead.
            // The family can change once while the page is open (UNISOC ruled out).
            Reveal(radio) { ForcingRow("Data preferences", null, false) { onEdit(Editing.Radio) } }
            samsung()
            ForcingRow("Restart modem", null, false) { onEdit(Editing.Restart) }
        }
        Text(stringResource(if (state.via != null && !state.viaModemMenu) R.string.shizuku_forcing_note else R.string.modem_forcing_note), style = AppType.xs, color = colors.mutedForeground, modifier = Modifier.padding(start = 4.dp, end = 4.dp, top = 10.dp))
        state.via?.let { Text(it, style = AppType.xs, color = colors.mutedForeground, modifier = Modifier.padding(start = 4.dp, end = 4.dp, top = 4.dp)) }
    }
}

@Composable
private fun Presets(state: Forcing, presets: List<ForcingPreset>, applying: String?, step: String?, busy: Boolean, onApply: (ForcingPreset) -> Unit, onEdit: (String?) -> Unit) {
    val colors = appColors
    Group(stringResource(R.string.modem_presets))
    CardRows {
        for (preset in presets) key(preset.id) {
            val missing = remember(preset, state) { preset.missing(state) }
            val held = remember(preset, state) { missing == null && preset.next(state) == null }
            val running = applying == preset.id
            Row(
                Modifier.fillMaxWidth()
                    .pressable({ onApply(preset) }, enabled = !busy && missing == null && !held, shape = RectangleShape, pressedScale = 1f)
                    .padding(start = 16.dp, end = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val dim by animateFloatAsState(if (missing != null) 0.5f else 1f, tween(VALUE_MS), label = "preset-dim")
                Column(Modifier.weight(1f).padding(vertical = 11.dp).animateContentSize(tween(VALUE_MS)).graphicsLayer { alpha = dim }) {
                    Text(preset.title.ifEmpty { stringResource(R.string.modem_preset_nothing) }, style = AppType.smMedium, color = colors.foreground)
                    val line = when {
                        running -> step
                        missing != null -> stringResource(R.string.modem_preset_missing, missing).trimEnd(':', ' ')
                        preset.name.isNotBlank() -> preset.summary().ifEmpty { stringResource(R.string.modem_preset_nothing) }
                        else -> null
                    }
                    if (line != null) Text(line, style = AppType.xs, color = colors.mutedForeground, modifier = Modifier.padding(top = 1.dp))
                }
                AnimatedContent(
                    when {
                        running -> PresetMark.RUNNING
                        held -> PresetMark.HELD
                        else -> PresetMark.NONE
                    },
                    Modifier.size(24.dp),
                    transitionSpec = { (fadeIn(tween(VALUE_MS)) + scaleIn(tween(VALUE_MS), initialScale = 0.6f)) togetherWith fadeOut(tween(VALUE_MS)) },
                    contentAlignment = Alignment.Center,
                    label = "preset-mark",
                ) { mark ->
                    Box(Modifier.size(24.dp), contentAlignment = Alignment.Center) {
                        when (mark) {
                            PresetMark.RUNNING -> Spinner(colors.mutedForeground)
                            PresetMark.HELD -> AppIcon(R.drawable.ic_check, tint = colors.primary, size = 18.dp)
                            PresetMark.NONE -> Unit
                        }
                    }
                }
                Box(Modifier.size(44.dp).pressable({ onEdit(preset.id) }, enabled = !busy, shape = CircleShape, pressedScale = 0.9f), contentAlignment = Alignment.Center) {
                    AppIcon(R.drawable.ic_edit, tint = colors.mutedForeground, size = 18.dp, description = stringResource(R.string.modem_preset_edit))
                }
            }
        }
        Row(
            Modifier.fillMaxWidth().pressable({ onEdit(null) }, enabled = !busy, shape = RectangleShape, pressedScale = 1f)
                .padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            AppIcon(R.drawable.ic_plus, tint = colors.mutedForeground, size = 18.dp)
            Text(stringResource(R.string.modem_preset_new), style = AppType.smMedium, color = colors.foreground)
        }
    }
}

private enum class PresetMark { NONE, RUNNING, HELD }

/**
 * Template editor. Empty cell or network fields, like a null usage setting, leave that lock as it is; a new template
 * starts from the current state.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PresetEditor(state: Forcing, sim: ResolvedSim?, key: String?, preset: ForcingPreset?, choice: BandChoice, bottom: Dp, onSave: (ForcingPreset) -> Unit, onDelete: (() -> Unit)?) {
    val colors = appColors
    // Keyed by the requested id, so a just-deleted template keeps its values while the page slides away.
    val start = remember(key) { preset ?: ForcingPreset.of(state) }
    var name by remember(key) { mutableStateOf(start.name) }
    var technologies by remember(key) { mutableStateOf(start.technologiesFor(state)) }
    var mode by remember(key) { mutableStateOf(start.nrMode ?: NrMode.BOTH) }
    var bands by remember(key) {
        mutableStateOf(state.families.associateWith { family -> start.bandsFor(family).orEmpty() })
    }
    var unfolded by remember(key) { mutableStateOf(emptySet<BandFamily>()) }
    // The family whose select-all was tapped last; its chips turn as a wave. Tapping one chip ends the wave so that
    // chip turns at once.
    var wave by remember(key) { mutableStateOf<BandFamily?>(null) }
    var mcc by remember(key) { mutableStateOf(start.plmn?.let { "%03d".format(it.mcc) }.orEmpty()) }
    var mnc by remember(key) { mutableStateOf(start.plmn?.let { it.mnc.toString().padStart(it.mncDigits, '0') }.orEmpty()) }
    val plmn = com.efira.app.modem.PlmnLock.parse("$mcc $mnc")?.takeIf { it.mcc in 200..999 }
    // A half-typed network blocks saving.
    val plmnWhole = mcc.isEmpty() && mnc.isEmpty() || plmn != null
    var earfcn by remember(key) { mutableStateOf(start.cells?.firstOrNull()?.earfcn?.toString().orEmpty()) }
    var pcis by remember(key) { mutableStateOf(start.cells.orEmpty().filter { it.pci >= 0 }.joinToString(", ") { "${it.pci}" }) }
    val cells = presetCells(state, earfcn, pcis)
    var usage by remember(key) { mutableStateOf(start.usage) }
    val cellsWhole = earfcn.isEmpty() && pcis.isEmpty() || cells != null
    var nrArfcn by remember(key) { mutableStateOf(start.nrCells?.firstOrNull()?.earfcn?.toString().orEmpty()) }
    var nrPci by remember(key) { mutableStateOf(start.nrCells?.firstOrNull()?.pci?.takeIf { it >= 0 }?.toString().orEmpty()) }
    val nrCell = presetNrCell(state, nrArfcn, nrPci)
    val nrWhole = nrArfcn.isEmpty() && nrPci.isEmpty() || nrCell != null
    val families = state.families.sortedBy { ForcingPreset.BAND_ORDER.indexOf(it) }.filter { ForcingPreset.relevant(it, technologies) }
    val draft = ForcingPreset(
        id = key ?: "",
        name = name.trim(),
        // All of this modem's technologies means no restriction, on any phone; likewise all of a list's bands.
        technologies = technologies.takeIf { it != state.available },
        nrMode = if (!state.nrModeSettable) start.nrMode else mode.takeIf { Rat.NR in technologies && it != NrMode.BOTH },
        bands = bands.filter { (family, set) -> family in families && set.isNotEmpty() && set != state.open(family) && !set.containsAll(state.hardware[family].orEmpty()) },
        plmn = plmn,
        cells = cells,
        usage = usage,
        nrCells = nrCell?.let(::listOf),
    )

    /** A heading with an optional note; with [onValue], [value] is a text button instead; with [onInvert], "All / Invert". */
    @Composable
    fun Label(text: String, value: String? = null, onValue: (() -> Unit)? = null, onInvert: (() -> Unit)? = null) {
        // The button's horizontal padding comes out of the row's so the right edge stays aligned; no vertical padding,
        // so the row keeps its height (Compose still makes the touch target 48 dp).
        val pad = if (onValue != null) 8.dp else 0.dp
        Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp - pad, top = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(text, style = AppType.smMedium, color = colors.foreground, modifier = Modifier.weight(1f))
            if (onValue != null && onInvert != null) {
                AllInvert(onValue, onInvert)
            } else if (value != null && onValue != null) {
                Text(
                    value, style = AppType.smMedium, color = colors.primary,
                    modifier = Modifier.pressable(onValue, shape = androidx.compose.foundation.shape.RoundedCornerShape(8.dp)).padding(horizontal = pad),
                )
            } else if (onValue == null) {
                // Keeps the last text while it fades out.
                val last = remember { arrayOfNulls<String>(1) }
                if (value != null) last[0] = value
                AnimatedVisibility(value != null, enter = fadeIn(tween(VALUE_MS)), exit = fadeOut(tween(VALUE_MS))) {
                    Text(value ?: last[0].orEmpty(), style = AppType.xs, color = colors.mutedForeground)
                }
            }
        }
    }

    Column(Modifier.fillMaxSize()) {
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(top = 10.dp, bottom = 6.dp)) {
            AppTextField(
                name, { name = it.take(40) }, draft.summary().ifEmpty { stringResource(R.string.modem_preset_name) },
                Modifier.fillMaxWidth().padding(horizontal = 16.dp),
            )
            Label("Preferred network type")
            Chips {
                for (rat in state.available.sortedBy { it.ordinal }) {
                    PickChip(rat in technologies, rat.label, onClick = {
                        val next = if (rat in technologies) technologies - rat else technologies + rat
                        if (next.isNotEmpty()) technologies = next
                    })
                }
            }
            if (Rat.NR in technologies && state.nrModeSettable) {
                Label("NR mode")
                Segmented(NrMode.entries.map { Segment(it, it.label) }, mode, { mode = it }, Modifier.padding(horizontal = 12.dp, vertical = 10.dp))
            }
            for (family in families) {
                val all = state.hardware[family].orEmpty()
                val ticked = bands[family].orEmpty()
                // Bands from a template made on another phone stay visible, to be dropped.
                val options = all + ticked
                // Grouped by the bands held when opened, so a band ticked now doesn't jump.
                val groups = choice.groups(state, family, options, held = start.bandsFor(family).orEmpty())
                val first = groups.main
                val rest = groups.rest
                // All ticks every band or, with all ticked, clears them (both mean no forcing); Invert ticks the others.
                Label("Preferred ${family.title} band", onValue = {
                    wave = family
                    bands = bands + (family to if (ticked.containsAll(all)) emptySet() else options)
                }, onInvert = {
                    wave = family
                    bands = bands + (family to (options - ticked))
                })
                val toggle = { band: Int ->
                    wave = null
                    bands = bands + (family to if (band in ticked) ticked - band else ticked + band)
                }
                val open = family in unfolded || first.isEmpty()
                // The wave covers only the chips in view.
                val step = if (wave == family) waveStep(first.size + if (open) rest.size else 0) else 0
                if (first.isNotEmpty()) Chips { first.forEachIndexed { i, band -> BandChip(family, band, band in ticked, i * step) { toggle(band) } } }
                if (rest.isNotEmpty()) {
                    if (first.isNotEmpty()) {
                        Row(
                            Modifier.fillMaxWidth().pressable({ unfolded = if (open) unfolded - family else unfolded + family }, shape = RectangleShape, pressedScale = 1f)
                                .padding(horizontal = 16.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(stringResource(R.string.shizuku_other_bands), style = AppType.xs, color = colors.mutedForeground)
                            Text("${rest.size}", style = AppType.xs, color = colors.mutedForeground)
                            FoldArrow(open, colors.mutedForeground, 14.dp)
                        }
                    }
                    AnimatedVisibility(
                        open,
                        enter = fadeIn(tween(200)) + expandVertically(tween(240), expandFrom = Alignment.Top),
                        exit = fadeOut(tween(150)) + shrinkVertically(tween(200), shrinkTowards = Alignment.Top),
                    ) {
                        Chips { rest.forEachIndexed { i, band -> BandChip(family, band, band in ticked, (first.size + i) * step) { toggle(band) } } }
                    }
                }
            }
            // LTE cells, where the modem locks them; applied after bands and technologies.
            if (state.lteCells != null) {
                Label("LTE cell lock", if (earfcn.isEmpty() && pcis.isEmpty()) "As it is" else null)
                // Heard cells; just their channels without a PCI lock.
                val heard = (listOfNotNull(sim?.primary) + sim?.secondary.orEmpty() + sim?.neighbours.orEmpty())
                    .filter { it.cell.rat == Rat.LTE && it.cell.arfcn != null && it.cell.pci != null }
                    .map { CellLock(it.cell.arfcn!!, if (state.pciLock) it.cell.pci!! else -1) to it.cell.role }
                    .distinctBy { it.first }
                    .take(HEARD_MAX)
                if (heard.isNotEmpty()) {
                    Chips {
                        for ((cell, role) in heard) {
                            val picked = cells?.let { cell.earfcn == it.first().earfcn && (cell.pci < 0 || it.any { held -> held.pci == cell.pci }) } == true
                            val mark = when (role) {
                                CellRole.PRIMARY -> "P"
                                CellRole.SECONDARY -> "S"
                                CellRole.NEIGHBOUR -> "N"
                            }
                            ToggleChip(picked, "$mark  $cell", {
                                earfcn = cell.earfcn.toString()
                                pcis = if (cell.pci < 0) "" else "${cell.pci}"
                            })
                        }
                    }
                }
                Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    val numbers = KeyboardOptions(keyboardType = KeyboardType.Number)
                    AppTextField(earfcn, { text -> earfcn = text.filter(Char::isDigit).take(6) }, "EARFCN", Modifier.weight(1f), keyboardOptions = numbers)
                    // Modems that lock several cells per channel take a list like "207, 208".
                    if (state.pciLock) {
                        AppTextField(
                            pcis, { text -> pcis = text.filter { it.isDigit() || state.maxCells > 1 && (it == ',' || it == ' ') }.take(4 * state.maxCells) },
                            "PCI", Modifier.weight(1f), keyboardOptions = numbers,
                        )
                    }
                }
            }
            // NR cell, where the modem locks one; applied after LTE cells. No PCI locks the whole channel.
            if (state.nrCells != null) {
                Label(if (state.nrLockSa) "NR SA cell lock" else "NR cell lock", if (nrArfcn.isEmpty() && nrPci.isEmpty()) "As it is" else null)
                val heard = (listOfNotNull(sim?.primary) + sim?.secondary.orEmpty() + sim?.neighbours.orEmpty())
                    .filter { it.cell.rat == Rat.NR && it.cell.arfcn != null && it.cell.pci != null }
                    .map { CellLock(it.cell.arfcn!!, if (state.pciLock) it.cell.pci!! else -1) to it.cell.role }
                    .distinctBy { it.first }
                    .take(HEARD_MAX)
                if (heard.isNotEmpty()) {
                    Chips {
                        for ((cell, role) in heard) {
                            val mark = when (role) {
                                CellRole.PRIMARY -> "P"
                                CellRole.SECONDARY -> "S"
                                CellRole.NEIGHBOUR -> "N"
                            }
                            ToggleChip(nrCell == cell, "$mark  $cell", {
                                nrArfcn = cell.earfcn.toString()
                                nrPci = if (cell.pci < 0) "" else "${cell.pci}"
                            })
                        }
                    }
                }
                Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    val numbers = KeyboardOptions(keyboardType = KeyboardType.Number)
                    AppTextField(nrArfcn, { text -> nrArfcn = text.filter(Char::isDigit).take(7) }, "NR-ARFCN", Modifier.weight(1f), keyboardOptions = numbers)
                    if (state.pciLock) {
                        AppTextField(nrPci, { text -> nrPci = text.filter(Char::isDigit).take(4) }, "PCI", Modifier.weight(1f), keyboardOptions = numbers)
                    }
                }
            }
            // Usage setting, where supported (or left in the template by another phone); applied before network type.
            if (state.usage != null || start.usage != null) {
                Label("Usage setting")
                Segmented(
                    listOf(
                        Segment<UsageSetting?>(null, "As it is"),
                        Segment(UsageSetting.VOICE, stringResource(R.string.modem_usage_voice)),
                        Segment(UsageSetting.DATA, stringResource(R.string.modem_usage_data)),
                    ),
                    usage, { usage = it }, Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                )
                // The last value stays while the line folds away.
                val lastUsage = remember(key) { arrayOf(start.usage ?: UsageSetting.DATA) }
                usage?.let { lastUsage[0] = it }
                AnimatedVisibility(
                    usage != null,
                    enter = fadeIn(tween(VALUE_MS)) + expandVertically(tween(VALUE_MS)),
                    exit = fadeOut(tween(VALUE_MS)) + shrinkVertically(tween(VALUE_MS)),
                ) {
                    AnimatedContent(
                        usage ?: lastUsage[0],
                        transitionSpec = { fadeIn(tween(VALUE_MS)) togetherWith fadeOut(tween(VALUE_MS)) },
                        label = "preset-usage-note",
                    ) { shown ->
                        Text(
                            stringResource(if (shown == UsageSetting.DATA) R.string.modem_usage_data_note else R.string.modem_usage_voice_note),
                            style = AppType.xs, color = colors.mutedForeground,
                            modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 4.dp),
                        )
                    }
                }
            }
            // Network lock, where supported; applied last.
            if (state.plmn != null) {
                Label("PLMN lock", if (mcc.isEmpty() && mnc.isEmpty()) "As it is" else null)
                Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    val numbers = KeyboardOptions(keyboardType = KeyboardType.Number)
                    AppTextField(mcc, { text -> mcc = text.filter(Char::isDigit).take(3) }, "MCC", Modifier.weight(1f), keyboardOptions = numbers)
                    AppTextField(mnc, { text -> mnc = text.filter(Char::isDigit).take(3) }, "MNC", Modifier.weight(1f), keyboardOptions = numbers)
                }
            }
        }
        val keyboard = androidx.compose.foundation.layout.WindowInsets.ime.asPaddingValues().calculateBottomPadding()
        Row(
            Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 4.dp, bottom = maxOf(bottom, keyboard + 8.dp)),
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (onDelete != null) AppButton(stringResource(R.string.modem_preset_delete), onDelete, kind = ButtonKind.GHOST, height = 36.dp)
            AppButton(
                stringResource(R.string.modem_preset_save),
                { onSave(draft.copy(id = key ?: ForcingPreset.newId())) },
                height = 36.dp, enabled = technologies.isNotEmpty() && plmnWhole && cellsWhole && nrWhole && (preset == null || draft != preset),
            )
        }
    }
}

/** Most heard cells a template offers to lock. */
private const val HEARD_MAX = 8

/**
 * The LTE lock typed into a template: the channel and up to [Forcing.maxCells] PCIs (none: the whole channel, where
 * the modem allows it); null if empty or not a valid lock.
 */
private fun presetCells(state: Forcing, earfcn: String, pcis: String): List<CellLock>? {
    val channel = earfcn.toIntOrNull()?.takeIf { it in 0..262_143 } ?: return null
    if (!state.pciLock) return listOf(CellLock(channel, -1))
    val words = pcis.split(',', ' ').filter { it.isNotEmpty() }
    val numbers = words.mapNotNull { it.toIntOrNull()?.takeIf { pci -> pci in 0..503 } }.distinct()
    if (numbers.size != words.size || numbers.size > state.maxCells) return null
    if (numbers.isEmpty()) return if (state.pciOptional) listOf(CellLock(channel, -1)) else null
    return numbers.map { CellLock(channel, it) }
}

/** The NR lock typed into a template: channel and PCI, or the whole channel; null if empty or invalid. */
private fun presetNrCell(state: Forcing, arfcn: String, pci: String): CellLock? {
    val channel = arfcn.toIntOrNull()?.takeIf { it in 0..3_279_165 } ?: return null
    if (!state.pciLock || pci.isEmpty()) return CellLock(channel, -1)
    return pci.toIntOrNull()?.takeIf { it in 0..1007 }?.let { CellLock(channel, it) }
}

/**
 * Whose own radio tools (radio off and on, EFS sync, platform reload) a page offers: QUALCOMM or SHANNON with root and
 * forcing through the modem itself; null otherwise.
 */
internal fun restartTools(rooted: Boolean, family: SourceKind, viaAndroid: Boolean): SourceKind? =
    if (!rooted || viaAndroid) null else family.takeIf { it == SourceKind.QUALCOMM || it == SourceKind.SHANNON }

/** Restarts the modem only (Qualcomm: MPSS; Shannon: telephony's modem reboot); the phone stays up. */
@Composable
private fun RestartEditor(modem: ModemMonitor, slot: Int, rooted: Boolean) {
    val colors = appColors
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val status by modem.restart.collectAsStateWithLifecycle()
    val family by modem.family.collectAsStateWithLifecycle()
    val byAndroid by modem.forcingByAndroid.collectAsStateWithLifecycle()
    val viaAndroid = modem.forcingViaShizuku || byAndroid
    val tools = restartTools(rooted, family, viaAndroid)
    // Telephony's restart where forcing goes through Android's radio interface (no root, or no modem menu), and on
    // UNISOC, whose modem restarts through telephony too.
    val hint = when {
        viaAndroid || family == SourceKind.UNISOC -> R.string.shizuku_restart_hint
        family == SourceKind.SHANNON -> R.string.modem_restart_hint_shannon
        else -> R.string.modem_restart_hint
    }
    // The family can change once while the page is open (UNISOC ruled out).
    Crossfade(hint, animationSpec = tween(200), label = "restartHint") { shown ->
        Text(stringResource(shown), style = AppType.xs, color = colors.mutedForeground, modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 10.dp))
    }
    val qualcommRoot = tools == SourceKind.QUALCOMM
    val lastTools = remember { arrayOfNulls<SourceKind>(1) }
    if (tools != null) lastTools[0] = tools
    // While the block folds away, it keeps the rows it had.
    val shownTools = tools ?: lastTools[0]
    val qualcommRows = shownTools == SourceKind.QUALCOMM
    val shannonRows = shownTools == SourceKind.SHANNON
    val blocked = restartBlock(modem)
    val mode = restartMode(modem)
    val lastMode = remember { arrayOfNulls<String>(1) }
    if (mode != null) lastMode[0] = mode
    Reveal(qualcommRoot && mode != null && blocked == null, Modifier.padding(start = 16.dp, end = 16.dp, top = 6.dp)) {
        Text(stringResource(R.string.modem_restart_kernel_mode, mode ?: lastMode[0].orEmpty()), style = AppType.xs, color = colors.mutedForeground)
    }
    RestartBlockedLine(blocked, Modifier.padding(start = 16.dp, end = 16.dp, top = 6.dp))
    RestartStatusLine(status)
    val running = status?.running == true
    var cycling by remember { mutableStateOf(false) }
    var cycleText by remember { mutableStateOf<Pair<String, Boolean>?>(null) }
    var flushing by remember { mutableStateOf(false) }
    var flushText by remember { mutableStateOf<Pair<String, Int>?>(null) } // 0 ok, 1 amber, 2 error
    var reloading by remember { mutableStateOf(false) }
    var reloadText by remember { mutableStateOf<Pair<String, Boolean>?>(null) }
    val busy = running || cycling || flushing || reloading
    Actions {
        AppButton(
            stringResource(if (running) R.string.modem_restart_waiting else R.string.modem_radio_restart),
            { modem.startRestart(slot) },
            height = 36.dp, enabled = !busy && blocked == null, loading = running,
        )
    }
    Reveal(tools != null) {
        Column(Modifier.padding(horizontal = 12.dp)) {
            Group(stringResource(R.string.modem_tools_group))
            CardRows {
                Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 11.dp)) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Column(Modifier.weight(1f)) {
                            Text(stringResource(R.string.modem_radio_cycle), style = AppType.smMedium, color = colors.foreground)
                            Text(stringResource(if (shannonRows) R.string.modem_radio_cycle_hint_shannon else R.string.modem_radio_cycle_hint), style = AppType.xs, color = colors.mutedForeground, modifier = Modifier.padding(top = 1.dp))
                        }
                        AppButton(
                            stringResource(if (cycling) R.string.modem_radio_cycling else R.string.modem_radio_cycle_action),
                            {
                                cycling = true
                                cycleText = null
                                scope.launch {
                                    val started = System.currentTimeMillis()
                                    val failure = modem.cycleRadio(slot)
                                    val secs = ((System.currentTimeMillis() - started + 500L) / 1000L).toInt().coerceAtLeast(1)
                                    cycleText = if (failure != null) {
                                        context.getString(R.string.modem_forcing_failed, failure) to true
                                    } else {
                                        context.getString(R.string.modem_radio_cycle_done, secs) to false
                                    }
                                    cycling = false
                                }
                            },
                            kind = ButtonKind.OUTLINE, height = 34.dp, enabled = !busy, loading = cycling,
                        )
                    }
                    val lastCycle = remember { arrayOfNulls<Pair<String, Boolean>>(1) }
                    if (cycleText != null) lastCycle[0] = cycleText
                    Reveal(cycleText != null, Modifier.padding(top = 6.dp)) {
                        val shown = cycleText ?: lastCycle[0] ?: return@Reveal
                        Text(shown.first, style = AppType.xs, color = if (shown.second) colors.destructive else colors.foreground)
                    }
                }
                if (qualcommRows) {
                    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 11.dp)) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            Column(Modifier.weight(1f)) {
                                Text(stringResource(R.string.modem_efs_flush), style = AppType.smMedium, color = colors.foreground)
                                Text(stringResource(R.string.modem_efs_flush_hint), style = AppType.xs, color = colors.mutedForeground, modifier = Modifier.padding(top = 1.dp))
                            }
                            AppButton(
                                stringResource(if (flushing) R.string.modem_efs_flushing else R.string.modem_efs_flush_action),
                                {
                                    flushing = true
                                    flushText = null
                                    scope.launch {
                                        flushText = runCatching { modem.flushEfs() }.fold(
                                            onSuccess = { res ->
                                                when {
                                                    res.alreadyClean -> context.getString(R.string.modem_efs_flush_clean) to 0
                                                    res.synced == true -> context.getString(R.string.modem_efs_flush_done, res.elapsedMs / 1000.0) to 0
                                                    res.synced == false -> context.getString(R.string.modem_efs_flush_pending) to 1
                                                    else -> context.getString(R.string.modem_efs_flush_unknown) to 0
                                                }
                                            },
                                            onFailure = { err -> context.getString(R.string.modem_forcing_failed, err.message ?: err.javaClass.simpleName) to 2 },
                                        )
                                        flushing = false
                                    }
                                },
                                kind = ButtonKind.OUTLINE, height = 34.dp, enabled = !busy, loading = flushing,
                            )
                        }
                        val lastFlush = remember { arrayOfNulls<Pair<String, Int>>(1) }
                        if (flushText != null) lastFlush[0] = flushText
                        Reveal(flushText != null, Modifier.padding(top = 6.dp)) {
                            val shown = flushText ?: lastFlush[0] ?: return@Reveal
                            val tint = when (shown.second) {
                                1 -> colors.amber
                                2 -> colors.destructive
                                else -> colors.foreground
                            }
                            Text(shown.first, style = AppType.xs, color = tint)
                        }
                    }
                }
                if (shannonRows && com.efira.app.modem.sec.ShannonNv.pixel) {
                    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 11.dp)) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            Column(Modifier.weight(1f)) {
                                Text(stringResource(R.string.shannon_platform_reload), style = AppType.smMedium, color = colors.foreground)
                                Text(stringResource(R.string.shannon_platform_reload_hint), style = AppType.xs, color = colors.mutedForeground, modifier = Modifier.padding(top = 1.dp))
                            }
                            AppButton(
                                stringResource(if (reloading) R.string.shannon_platform_reloading else R.string.shannon_platform_reload_action),
                                {
                                    reloading = true
                                    reloadText = null
                                    scope.launch {
                                        val started = System.currentTimeMillis()
                                        val failure = modem.restartShannonPlatform()
                                        val secs = ((System.currentTimeMillis() - started + 500L) / 1000L).toInt().coerceAtLeast(1)
                                        reloadText = if (failure != null) {
                                            context.getString(R.string.modem_forcing_failed, failure) to true
                                        } else {
                                            context.getString(R.string.shannon_platform_reload_done, secs) to false
                                        }
                                        reloading = false
                                    }
                                },
                                kind = ButtonKind.OUTLINE, height = 34.dp, enabled = !busy, loading = reloading,
                            )
                        }
                        val lastReload = remember { arrayOfNulls<Pair<String, Boolean>>(1) }
                        if (reloadText != null) lastReload[0] = reloadText
                        Reveal(reloadText != null, Modifier.padding(top = 6.dp)) {
                            val shown = reloadText ?: lastReload[0] ?: return@Reveal
                            Text(shown.first, style = AppType.xs, color = if (shown.second) colors.destructive else colors.foreground)
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun RestartStatusLine(status: ModemMonitor.RestartStatus?) {
    val colors = appColors
    val last = remember { arrayOfNulls<ModemMonitor.RestartStatus>(1) }
    if (status != null) last[0] = status
    var elapsedSec by remember(status?.startedAt) {
        mutableStateOf(status?.let { ((System.currentTimeMillis() - it.startedAt) / 1000L).toInt().coerceAtLeast(0) } ?: 0)
    }
    LaunchedEffect(status?.running, status?.startedAt) {
        val current = status ?: return@LaunchedEffect
        while (current.running) {
            elapsedSec = ((System.currentTimeMillis() - current.startedAt) / 1000L).toInt().coerceAtLeast(0)
            delay(1_000L)
        }
    }
    Reveal(status != null) {
        val shown = status ?: last[0] ?: return@Reveal
        val phaseKey = if (shown.running) "run:${shown.stage}" else "end:${shown.error != null}:${shown.seconds}"
        AnimatedContent(
            targetState = phaseKey,
            transitionSpec = { fadeIn(tween(VALUE_MS)) togetherWith fadeOut(tween(VALUE_MS)) using SizeTransform(clip = false) },
            label = "restart-status",
        ) { _ ->
            val (text, tint) = if (shown.running) {
                val label = when (shown.stage) {
                    com.efira.app.modem.qc.QualcommSource.RestartStage.SYNCING_EFS -> stringResource(R.string.modem_restart_stage_sync)
                    com.efira.app.modem.qc.QualcommSource.RestartStage.RELOADING_UECAP -> stringResource(R.string.modem_restart_stage_uecap)
                    com.efira.app.modem.qc.QualcommSource.RestartStage.RESTARTING -> stringResource(R.string.modem_restart_stage_crash)
                    com.efira.app.modem.qc.QualcommSource.RestartStage.WAITING_MODEM -> stringResource(R.string.modem_restart_stage_wait)
                    com.efira.app.modem.qc.QualcommSource.RestartStage.REATTACHING -> stringResource(R.string.modem_restart_stage_reattach)
                    null -> stringResource(R.string.modem_restart_waiting)
                }
                "$label ($elapsedSec s)" to colors.mutedForeground
            } else {
                val msg = shown.error?.let { stringResource(R.string.modem_forcing_failed, it) } ?: stringResource(R.string.modem_restart_done, shown.seconds ?: 0)
                msg to if (shown.error != null) colors.destructive else colors.foreground
            }
            Text(text, style = AppType.sm, color = tint, modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
        }
    }
}

@Composable
private fun ForcingRow(title: String, value: String?, forced: Boolean, onClick: (() -> Unit)?) {
    val colors = appColors
    Row(
        Modifier.fillMaxWidth().then(if (onClick != null) Modifier.pressable(onClick, shape = RectangleShape, pressedScale = 1f) else Modifier)
            .padding(start = 16.dp, end = 12.dp, top = 11.dp, bottom = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = RowTitleStyle, color = colors.foreground)
            if (value != null) RowValue(value, forced)
        }
        if (onClick != null) AppIcon(R.drawable.ic_arrow_right, tint = colors.mutedForeground, size = 16.dp)
    }
}

@Composable
private fun RowValue(value: String, forced: Boolean) {
    val colors = appColors
    val color by animateColorAsState(if (forced) colors.amber else colors.mutedForeground, tween(VALUE_MS), label = "forcing-value-colour")
    AnimatedContent(
        value,
        Modifier.padding(top = 1.dp),
        transitionSpec = { fadeIn(tween(VALUE_MS)) togetherWith fadeOut(tween(VALUE_MS)) using SizeTransform(clip = false) },
        label = "forcing-value",
    ) { shown ->
        Text(shown, style = AppType.xs, color = color)
    }
}

/** Duration of in-place changes of values, marks and messages, ms. */
private const val VALUE_MS = 220

/** Minimum time a pull's spinner shows, ms; a Qualcomm read takes a fraction of it. */
private const val PULL_MIN_MS = 450L

/** List alpha while a pull's read runs, and the dim / restore durations in ms. */
private const val PULL_DIM = 0.55f
private const val PULL_DIM_IN_MS = 200
private const val PULL_DIM_OUT_MS = 320

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Chips(content: @Composable () -> Unit) {
    FlowRow(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(8.dp),
    ) { content() }
}

@Composable
private fun Actions(content: @Composable () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End), verticalAlignment = Alignment.CenterVertically) { content() }
}

/** An unfolded list row: a band list ([family]) or the technologies (null). */
private data class Unfolded(val family: BandFamily?)

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TechnologiesRow(state: Forcing, open: Boolean, busy: Boolean, onToggle: () -> Unit, onApply: (Set<Rat>) -> Unit) {
    val colors = appColors
    val forced = state.technologiesForced
    Column(Modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth().pressable(onToggle, shape = RectangleShape, pressedScale = 1f).padding(start = 16.dp, end = 14.dp, top = 11.dp, bottom = 11.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text("Preferred network type", style = AppType.smMedium, color = colors.foreground)
                RowValue(state.shownTechnologies.sortedBy { it.ordinal }.joinToString(", ") { it.label }, forced)
            }
            FoldArrow(open, colors.mutedForeground, 16.dp)
        }
        // The system put its own technologies back over the app's. The last text stays while the line folds away.
        val note = state.technologiesNote
        val lastNote = remember { arrayOfNulls<String>(1) }
        if (note != null) lastNote[0] = note
        AnimatedVisibility(
            note != null,
            enter = fadeIn(tween(VALUE_MS)) + expandVertically(tween(VALUE_MS)),
            exit = fadeOut(tween(VALUE_MS)) + shrinkVertically(tween(VALUE_MS)),
        ) {
            Text(note ?: lastNote[0].orEmpty(), style = AppType.xs, color = colors.amber, modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 10.dp))
        }
        com.efira.app.ui.filters.Reveal(open) {
            val start = remember(state) { state.technologies intersect state.available }
            var chosen by remember(state) { mutableStateOf(start) }
            // The gap after each chip folds with it, so a chip leaving slides the rest over without a jump.
            FlowRow(
                Modifier.fillMaxWidth().padding(start = 12.dp, end = 6.dp, top = 2.dp, bottom = 4.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                for (rat in Rat.entries) {
                    AnimatedVisibility(
                        rat in state.available,
                        enter = fadeIn(tween(VALUE_MS)) + expandHorizontally(tween(VALUE_MS)),
                        exit = fadeOut(tween(VALUE_MS)) + shrinkHorizontally(tween(VALUE_MS)),
                    ) {
                        Box(Modifier.padding(end = 6.dp)) {
                            PickChip(rat in chosen, rat.label) { if (!busy) chosen = if (rat in chosen) chosen - rat else chosen + rat }
                        }
                    }
                }
            }
            // GSM disabled by Android's own 2G switch: noted, not shown as a lock.
            AnimatedVisibility(
                Rat.GSM in state.androidOff,
                enter = fadeIn(tween(VALUE_MS)) + expandVertically(tween(VALUE_MS)),
                exit = fadeOut(tween(VALUE_MS)) + shrinkVertically(tween(VALUE_MS)),
            ) {
                Text(stringResource(R.string.modem_forcing_android_2g), style = AppType.xs, color = colors.mutedForeground, modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 4.dp))
            }
            Row(
                Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 4.dp, bottom = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (forced) AppButton(stringResource(R.string.modem_forcing_release), { onApply(state.openTechnologies) }, kind = ButtonKind.OUTLINE, height = 34.dp, enabled = !busy)
                AppButton(stringResource(R.string.modem_forcing_apply), { onApply(chosen) }, height = 34.dp, enabled = !busy && chosen.isNotEmpty() && chosen != start)
            }
        }
    }
}

@Composable
private fun BandsEditor(state: Forcing, family: BandFamily, start: Set<Int>?, choice: BandChoice, busy: Boolean, bottom: Dp, onApply: (Set<Int>) -> Unit) {
    val colors = appColors
    val all = state.hardware[family].orEmpty()
    var chosen by remember(state, family) { mutableStateOf(start ?: state.allowed(family)) }
    val groups = remember(state, family, choice.region) { choice.groups(state, family) }
    val first = groups.main
    val rest = groups.rest
    var unfolded by remember(state, family) { mutableStateOf(false) }

    @Composable
    fun BandRow(band: Int) {
        val on = band in chosen
        Row(
            Modifier.fillMaxWidth().height(44.dp)
                .pressable({ chosen = if (on) chosen - band else chosen + band }, shape = RectangleShape, pressedScale = 1f)
                .padding(horizontal = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            TickBox(on)
            Text(family.prefix + band, style = AppType.smMedium, color = colors.foreground)
            // Frequency, except for GSM, whose band names are frequencies already.
            if (family != BandFamily.GSM) bandFrequency(family.prefix + band)?.let { Text(it, style = AppType.sm, color = colors.mutedForeground) }
        }
    }

    Column(Modifier.fillMaxSize()) {
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(start = 12.dp, end = 12.dp, top = 10.dp, bottom = 6.dp)) {
            LegacyBandsNote(state, family, Modifier.padding(start = 4.dp, end = 4.dp, bottom = 8.dp))
            // All and Invert over the bands, as in a template, not down by Apply.
            Row(Modifier.fillMaxWidth().padding(start = 4.dp, top = 2.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                if (rest.isNotEmpty()) Text(regionTitle(choice.region), style = AppType.smMedium, color = colors.mutedForeground, modifier = Modifier.weight(1f))
                else Spacer(Modifier.weight(1f))
                AllInvert({ chosen = state.open(family) }, { chosen = all - chosen })
            }
            CardRows { for (band in first) BandRow(band) }
            if (rest.isNotEmpty()) {
                Spacer(Modifier.height(10.dp))
                CardRows {
                    val ticked = rest.count { it in chosen }
                    // Two tap targets (the box ticks the group, the rest folds it), one press tint over the whole row.
                    val press = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
                    Row(
                        Modifier.fillMaxWidth().height(44.dp).indication(press, com.efira.app.ui.components.rowPressTint()),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            Modifier.fillMaxHeight()
                                .clickable(press, null, role = Role.Checkbox) { chosen = if (ticked == rest.size) chosen - rest.toSet() else chosen + rest }
                                .padding(start = 16.dp, end = 12.dp),
                            contentAlignment = Alignment.Center,
                        ) { TickBox(ticked == rest.size, partly = ticked in 1 until rest.size) }
                        Row(
                            Modifier.weight(1f).fillMaxHeight()
                                .clickable(press, null, role = Role.Button) { unfolded = !unfolded }
                                .padding(end = 16.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(stringResource(R.string.shizuku_other_bands), style = AppType.smMedium, color = colors.foreground, modifier = Modifier.weight(1f))
                            Text("${rest.size}", style = AppType.sm, color = colors.mutedForeground)
                            FoldArrow(unfolded, colors.mutedForeground, 16.dp)
                        }
                    }
                    // One child of the card, so its hairlines are drawn here, as CardRows draws them.
                    AnimatedVisibility(
                        unfolded,
                        enter = fadeIn(tween(200)) + expandVertically(tween(240), expandFrom = Alignment.Top),
                        exit = fadeOut(tween(150)) + shrinkVertically(tween(200), shrinkTowards = Alignment.Top),
                    ) {
                        Column {
                            rest.forEachIndexed { i, band ->
                                if (i > 0) Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp).height(1.dp).background(colors.border))
                                BandRow(band)
                            }
                        }
                    }
                }
            }
            if (state.seen[family] != null) {
                Text(stringResource(R.string.shizuku_seen_bands), style = AppType.xs, color = colors.mutedForeground, modifier = Modifier.padding(start = 4.dp, end = 4.dp, top = 10.dp))
            }
        }
        Row(
            Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 4.dp, bottom = bottom),
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            AppButton(stringResource(R.string.modem_forcing_apply), { onApply(chosen) }, height = 36.dp, enabled = !busy && chosen.isNotEmpty() && chosen != state.allowed(family))
        }
    }
}

/**
 * NR mode, applied on tap; the selection reverts if the modem refuses. A mode outside the three (Shannon's "Disable"
 * while NR is off) is shown as text with nothing selected.
 */
@Composable
private fun NrModeRow(state: Forcing, busy: Boolean, onMode: (NrMode) -> Unit) {
    val colors = appColors
    val current = state.nrMode.takeIf { state.nrModeText == null }
    // The tapped mode, shown while the modem applies it; cleared when no longer busy.
    var pending by remember(state) { mutableStateOf<NrMode?>(null) }
    LaunchedEffect(busy) { if (!busy) pending = null }
    val shown = if (busy) pending ?: current else current
    Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 12.dp, top = 9.dp, bottom = 9.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(end = 10.dp)) {
            Text("NR mode", style = RowTitleStyle, color = colors.foreground)
            state.nrModeText?.let { Text(it, style = AppType.xs, color = colors.amber, modifier = Modifier.padding(top = 1.dp), maxLines = 1, overflow = TextOverflow.Ellipsis) }
        }
        val dot: @Composable (androidx.compose.ui.graphics.Color) -> Unit = { Box(Modifier.size(6.dp).background(colors.amber, CircleShape)) }
        Segmented(
            NrMode.entries.map { mode -> Segment<NrMode?>(mode, mode.label, mark = if (mode == current && state.modeForced) dot else null) },
            shown,
            { mode ->
                if (mode != null && !busy) {
                    pending = mode
                    onMode(mode)
                }
            },
            Modifier.width(214.dp),
            enabled = !busy,
        )
    }
}

/** Voice- or data-centric usage setting. */
@Composable
private fun UsageRow(state: Forcing, usage: UsageSetting, busy: Boolean, onUsage: (UsageSetting) -> Unit) {
    val colors = appColors
    // The tapped value, shown while the modem applies it; cleared when no longer busy.
    var pending by remember(state) { mutableStateOf<UsageSetting?>(null) }
    LaunchedEffect(busy) { if (!busy) pending = null }
    val shown = if (busy) pending ?: usage else usage
    Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 12.dp, top = 9.dp, bottom = 9.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(end = 10.dp)) {
            Text("Usage setting", style = RowTitleStyle, color = colors.foreground)
            Text(
                stringResource(if (shown == UsageSetting.DATA) R.string.modem_usage_data_note else R.string.modem_usage_voice_note),
                style = AppType.xs, color = colors.mutedForeground, modifier = Modifier.padding(top = 1.dp),
            )
        }
        val dot: @Composable (androidx.compose.ui.graphics.Color) -> Unit = { Box(Modifier.size(6.dp).background(colors.amber, CircleShape)) }
        Segmented(
            UsageSetting.entries.map { Segment(it, stringResource(if (it == UsageSetting.DATA) R.string.modem_usage_data else R.string.modem_usage_voice), mark = if (it == usage && state.usageForced) dot else null) },
            shown,
            { choice ->
                if (!busy && choice != usage) {
                    pending = choice
                    onUsage(choice)
                }
            },
            Modifier.width(150.dp),
            enabled = !busy,
        )
    }
}

@Composable
private fun CallingRow(title: String, on: Boolean, busy: Boolean, onSwitch: (Boolean) -> Unit) {
    val colors = appColors
    // The tapped value, shown while the phone applies it; cleared when no longer busy.
    var pending by remember(on) { mutableStateOf<Boolean?>(null) }
    LaunchedEffect(busy) { if (!busy) pending = null }
    val shown = if (busy) pending ?: on else on
    Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 12.dp, top = 9.dp, bottom = 9.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(title, style = RowTitleStyle, color = colors.foreground, modifier = Modifier.weight(1f).padding(end = 10.dp))
        Segmented(
            listOf(Segment(true, "On"), Segment(false, "Off")),
            shown,
            { choice ->
                if (!busy && choice != on) {
                    pending = choice
                    onSwitch(choice)
                }
            },
            Modifier.width(150.dp),
            enabled = !busy,
        )
    }
}

/** Most remembered cells the LTE lock offers. */
private const val KNOWN_MAX = 12

@Composable
private fun CellsEditor(
    state: Forcing,
    sim: ResolvedSim?,
    busy: Boolean,
    rat: Rat,
    onLock: (Int, List<Int>) -> Unit,
    known: List<com.efira.app.modem.qc.KnownCell> = emptyList(),
    sharedPci: Boolean = false,
    phoneRestart: Boolean = false,
    /** Locks several whole channels at once, where [Forcing.maxChannels] or [Forcing.older] allows it. */
    onChannels: ((List<Int>) -> Unit)? = null,
    /** More of the lock's choices, above its buttons; [extraChanged]: they differ from what is held. */
    extra: (@Composable () -> Unit)? = null,
    extraChanged: Boolean = false,
    onRelease: () -> Unit,
) {
    val colors = appColors
    val nr = rat == Rat.NR
    // GSM, 3G, and CDMA: the cell's code (BSIC, scrambling code, PN) takes the PCI's place.
    val older = rat == Rat.GSM || rat == Rat.WCDMA || rat == Rat.CDMA || rat == Rat.EVDO
    val locked = state.cells(rat).orEmpty()
    val maxCells = if (rat == Rat.LTE) state.maxCells else 1
    val maxChannels = if (onChannels == null) 1 else if (rat == Rat.LTE) state.maxChannels else state.older.channels[rat] ?: 1
    // Whether a lock may name a cell; without it a chip is a channel.
    val coded = if (older) rat in state.older.codes else state.pciLock
    val maxPci = when (rat) {
        Rat.NR -> 1007
        Rat.LTE -> 503
        Rat.WCDMA, Rat.CDMA, Rat.EVDO -> 511
        Rat.GSM -> 63
    }
    val maxChannel = when (rat) {
        Rat.NR -> 3_279_165
        Rat.LTE -> 262_143
        Rat.WCDMA -> 16_383
        Rat.CDMA, Rat.EVDO -> 2_047
        Rat.GSM -> 1_023
    }
    val channelLabel = when (rat) {
        Rat.NR -> "NR-ARFCN"
        Rat.LTE -> "EARFCN"
        Rat.WCDMA -> "UARFCN"
        Rat.CDMA, Rat.EVDO -> "Channel"
        Rat.GSM -> "ARFCN"
    }
    val codeLabel = when (rat) {
        Rat.WCDMA -> "PSC"
        Rat.CDMA, Rat.EVDO -> "PN"
        Rat.GSM -> "BSIC"
        else -> "PCI"
    }
    // NR, GSM and 3G locks may omit the PCI / code; LTE ones only on some modems.
    val pciOptional = rat != Rat.LTE || state.pciOptional
    var chosen by remember(state) { mutableStateOf(locked.toSet()) }
    // A lock covers one channel (a cell on another starts the choice over), or several whole ones where the modem takes
    // them.
    fun toggle(cell: CellLock) {
        chosen = when {
            cell in chosen -> chosen - cell
            maxChannels > 1 && cell.pci < 0 && chosen.isNotEmpty() && chosen.all { it.pci < 0 } -> if (chosen.size >= maxChannels) chosen else chosen + cell
            chosen.any { it.earfcn != cell.earfcn } -> setOf(cell)
            // A whole-channel lock (no PCI) and cell locks exclude each other.
            cell.pci < 0 || chosen.any { it.pci < 0 } -> setOf(cell)
            // One cell at a time (Shannon): the new one replaces the old.
            maxCells == 1 -> setOf(cell)
            chosen.size >= maxCells -> chosen
            else -> chosen + cell
        }
    }
    // Without a PCI lock (Android's radio HAL) a chip is a channel; so is a GSM neighbour heard without its BSIC.
    val seen = (listOfNotNull(sim?.primary) + sim?.secondary.orEmpty() + sim?.neighbours.orEmpty())
        .filter { it.cell.rat == rat && it.cell.arfcn != null && (it.cell.pci != null || older) }
        .distinctBy { if (coded) it.cell.arfcn to it.cell.pci else it.cell.arfcn to -1 }
    // Qualcomm acquisition database: recent cells of the current network, newest first, minus those heard now.
    val here = sim?.primary?.cell?.let { cell -> cell.mcc?.let { mcc -> cell.mnc?.let { mnc -> "%s %s".format(mcc, mnc) } } }
    val remembered = known
        .filter { cell -> here == null || here in cell.plmns }
        .filter { cell -> seen.none { it.cell.arfcn == cell.earfcn && it.cell.pci == cell.pci } }
        .take(KNOWN_MAX)
    // Where chips carry a cell code, whole channels get chips of their own: heard, then remembered, skipping a channel
    // already offered through a neighbour heard without its code.
    val channels = if (!coded) emptyList() else {
        (seen.map { it.cell.arfcn!! to it.cell.bandName } + remembered.map { it.earfcn to "B${it.band}" })
            .distinctBy { it.first }
            .filter { (channel, _) -> seen.none { it.cell.arfcn == channel && it.cell.pci == null } }
    }
    // Where the modem locks only cells, a whole channel means its cells: heard (serving, then strongest), then
    // remembered, up to the lock's limit, as a long press on a cell locks it.
    fun cellsOf(channel: Int): List<CellLock> = (
        seen.filter { it.cell.arfcn == channel && it.cell.pci != null }
            .sortedWith(compareBy({ it.cell.role != CellRole.PRIMARY }, { -(it.cell.rsrp ?: -999.0) }))
            .map { CellLock(channel, it.cell.pci!!) } +
            remembered.filter { it.earfcn == channel }.map { CellLock(channel, it.pci) }
        ).distinct().take(maxCells)
    val hint = when {
        older && !state.older.narrows -> R.string.modem_forcing_cells_hint_older
        older && coded -> R.string.modem_forcing_cells_hint_code
        older && maxChannels > 1 -> R.string.modem_forcing_cells_hint_no_codes
        older -> R.string.modem_forcing_cells_hint_no_code
        !state.pciLock -> if (state.channelAsBand) R.string.shizuku_cells_hint_qualcomm else R.string.shizuku_cells_hint
        pciOptional && maxCells > 1 -> R.string.modem_forcing_cells_hint_channel
        pciOptional && maxChannels > 1 -> R.string.modem_forcing_cells_hint_channels
        pciOptional -> R.string.modem_forcing_cells_hint_one
        else -> R.string.modem_forcing_cells_hint
    }
    val hintText = when (hint) {
        R.string.modem_forcing_cells_hint -> stringResource(hint, maxCells)
        R.string.modem_forcing_cells_hint_channels -> stringResource(hint, maxChannels)
        R.string.modem_forcing_cells_hint_code, R.string.modem_forcing_cells_hint_no_code -> stringResource(hint, codeLabel)
        R.string.modem_forcing_cells_hint_no_codes -> stringResource(hint, maxChannels, codeLabel)
        else -> stringResource(hint)
    }
    Text(hintText, style = AppType.xs, color = colors.mutedForeground, modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 10.dp))
    // Locks taken up only at modem start (any on Shannon, a whole channel on Qualcomm SIM 2): noted, and amber
    // while one is pending.
    if (older && state.older.narrows) {
        Text(stringResource(R.string.modem_forcing_older_narrows, if (rat == Rat.GSM) "2G" else "3G"), style = AppType.xs, color = colors.mutedForeground, modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 6.dp))
    }
    if (if (older) rat in state.older.restart else state.lockOnRestart || state.channelRestart) {
        val restartTone by animateColorAsState(if (state.lockPending) colors.amber else colors.mutedForeground, tween(VALUE_MS), label = "restart hint")
        val restartHint = when {
            state.lockPending -> if (phoneRestart) R.string.modem_forcing_lock_pending_phone else R.string.modem_forcing_lock_pending
            state.lockOnRestart -> R.string.modem_forcing_lock_restart_hint
            older -> if (phoneRestart) R.string.modem_forcing_older_phone_hint else R.string.modem_forcing_older_restart_hint
            phoneRestart -> R.string.modem_forcing_channel_phone_hint
            else -> R.string.modem_forcing_channel_restart_hint
        }
        AnimatedContent(
            restartHint,
            Modifier.padding(start = 16.dp, end = 16.dp, top = 6.dp),
            transitionSpec = { fadeIn(tween(VALUE_MS)) togetherWith fadeOut(tween(VALUE_MS)) using SizeTransform(clip = false) },
            label = "restart-hint",
        ) { hint ->
            Text(stringResource(hint), style = AppType.xs, color = restartTone)
        }
    }
    if (older) OlderLockNote(state, rat, sim, Modifier.padding(start = 16.dp, end = 16.dp, top = 6.dp))
    if (sharedPci) {
        Text(stringResource(R.string.modem_forcing_cells_shared_pci), style = AppType.xs, color = colors.mutedForeground, modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 6.dp))
    }
    if (seen.isNotEmpty()) {
        Chips {
            for (row in seen) {
                val cell = CellLock(row.cell.arfcn!!, if (coded) row.cell.pci ?: -1 else -1)
                val mark = when (row.cell.role) {
                    CellRole.PRIMARY -> "P"
                    CellRole.SECONDARY -> "S"
                    CellRole.NEIGHBOUR -> "N"
                }
                // A GSM cell's level is its RSSI.
                val level = (row.cell.rsrp ?: row.cell.rssi)?.let { "  ${level(it)}" }.orEmpty()
                ToggleChip(cell in chosen, "$mark  ${cell.text(rat)}$level", { toggle(cell) })
            }
        }
    }
    if (channels.isNotEmpty()) {
        Text(stringResource(R.string.modem_forcing_channels), style = AppType.xs, color = colors.mutedForeground, modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 6.dp))
        Chips {
            for ((channel, band) in channels) {
                val label = listOfNotNull(band, channel.toString()).joinToString("  ")
                if (pciOptional) {
                    val whole = CellLock(channel, -1)
                    ToggleChip(whole in chosen, label, { toggle(whole) })
                } else {
                    val cells = cellsOf(channel)
                    val all = chosen.isNotEmpty() && chosen.all { it.earfcn == channel } && chosen.containsAll(cells)
                    ToggleChip(all, label, { chosen = if (all) emptySet() else cells.toSet() })
                }
            }
        }
    }
    if (remembered.isNotEmpty()) {
        Text(stringResource(R.string.modem_forcing_known), style = AppType.xs, color = colors.mutedForeground, modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 6.dp))
        Chips {
            for (cell in remembered) {
                val lock = CellLock(cell.earfcn, cell.pci)
                ToggleChip(lock in chosen, "B${cell.band}  ${cell.earfcn} / ${cell.pci}", { toggle(lock) })
            }
        }
    }
    // Chosen cells not heard now (locked earlier, or typed) stay visible so a tap can drop them.
    val unseen = chosen.filter { cell ->
        seen.none { it.cell.arfcn == cell.earfcn && ((it.cell.pci ?: -1) == cell.pci || !coded) } && remembered.none { it.earfcn == cell.earfcn && it.pci == cell.pci } &&
            !(cell.pci < 0 && channels.any { it.first == cell.earfcn })
    }
    if (unseen.isNotEmpty()) Chips { for (cell in unseen) ToggleChip(true, cell.text(rat), { toggle(cell) }) }

    var earfcn by remember { mutableStateOf("") }
    var pci by remember { mutableStateOf("") }
    // Chips bring their own gap below the texts.
    val fieldTop by animateDpAsState(if (seen.isEmpty() && remembered.isEmpty() && unseen.isEmpty()) 12.dp else 4.dp, tween(VALUE_MS), label = "field-top")
    Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = fieldTop, bottom = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        val numbers = KeyboardOptions(keyboardType = KeyboardType.Number)
        AppTextField(earfcn, { text -> earfcn = text.filter(Char::isDigit).take(if (nr) 7 else 6) }, channelLabel, Modifier.weight(1f), keyboardOptions = numbers)
        if (coded) AppTextField(pci, { text -> pci = text.filter(Char::isDigit).take(4) }, codeLabel, Modifier.width(92.dp), keyboardOptions = numbers)
        // No PCI means the whole channel where allowed, else the channel's heard and remembered cells (none
        // known: nothing to add). A BSIC is typed as the pages show it, NCC then BCC.
        val code = if (rat == Rat.GSM) CellLock.bsicOf(pci) else pci.toIntOrNull()?.takeIf { it in 0..maxPci }
        val channel = earfcn.toIntOrNull()?.takeIf { it in 0..maxChannel }
        val typed = channel?.let { if ((pci.isEmpty() || !coded) && pciOptional) CellLock(it, -1) else code?.let { c -> CellLock(it, c) } }
        val typedCells = channel?.takeIf { typed == null && pci.isEmpty() && coded }?.let { cellsOf(it).toSet() }?.takeIf { it.isNotEmpty() }
        AppButton(
            stringResource(R.string.modem_forcing_add),
            {
                typed?.let { if (it !in chosen) toggle(it) }
                typedCells?.let { chosen = it }
                pci = ""
            },
            kind = ButtonKind.OUTLINE, height = 40.dp, enabled = typed != null || typedCells != null,
        )
    }
    extra?.invoke()
    Actions {
        if (locked.isNotEmpty() || nr && state.nrCell != null || rat == Rat.WCDMA && state.wcdmaStay == true) AppButton(stringResource(R.string.modem_forcing_release), onRelease, kind = ButtonKind.OUTLINE, height = 36.dp, enabled = !busy)
        AppButton(
            stringResource(R.string.modem_forcing_lock),
            {
                val earfcns = chosen.map { it.earfcn }.distinct().sorted()
                if (earfcns.size > 1) {
                    onChannels?.invoke(earfcns)
                } else {
                    chosen.firstOrNull()?.let { first -> onLock(first.earfcn, chosen.map { it.pci }.filter { it >= 0 }) }
                }
            },
            height = 36.dp, enabled = !busy && chosen.isNotEmpty() && (chosen != locked.toSet() || extraChanged),
        )
    }
}

/** 3G kept on the cell it is on: taken with the lock's button. */
@Composable
private fun StayRow(on: Boolean, busy: Boolean, onSwitch: (Boolean) -> Unit) {
    val colors = appColors
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(end = 10.dp)) {
            Text(stringResource(R.string.modem_forcing_stay), style = AppType.sm, color = colors.foreground)
            Text(stringResource(R.string.modem_forcing_stay_hint), style = AppType.xs, color = colors.mutedForeground)
        }
        Segmented(listOf(Segment(true, "On"), Segment(false, "Off")), on, { if (!busy) onSwitch(it) }, Modifier.width(120.dp), enabled = !busy)
    }
}

/** How long a SIM may be off its GSM or 3G lock before the page says so: it searches for some seconds after a lock. */
private const val OLDER_NOTE_AFTER_MS = 15_000L

/**
 * Where the SIM is in spite of its [rat] lock: on another channel (a Qualcomm modem camps elsewhere when it hears none
 * of the locked ones), without service, or on another technology. The last text stays while the line folds away.
 */
@Composable
private fun OlderLockNote(state: Forcing, rat: Rat, sim: ResolvedSim?, modifier: Modifier) {
    val locked = state.cells(rat).orEmpty()
    val serving = sim?.primary?.cell
    val name = if (rat == Rat.GSM) "2G" else "3G"
    val text = when {
        locked.isEmpty() || sim == null || state.lockPending -> null
        serving == null -> stringResource(R.string.modem_forcing_older_silent)
        serving.rat != rat -> stringResource(R.string.modem_forcing_older_away, serving.rat.label, name)
        serving.arfcn != null && locked.none { it.earfcn == serving.arfcn } -> stringResource(R.string.modem_forcing_older_elsewhere, serving.arfcn)
        else -> null
    }
    var shown by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(text) {
        if (text != null && shown == null) delay(OLDER_NOTE_AFTER_MS)
        shown = text
    }
    val last = remember { arrayOfNulls<String>(1) }
    shown?.let { last[0] = it }
    AnimatedVisibility(
        shown != null,
        enter = fadeIn(tween(VALUE_MS)) + expandVertically(tween(VALUE_MS)),
        exit = fadeOut(tween(VALUE_MS)) + shrinkVertically(tween(VALUE_MS)),
    ) {
        Text(shown ?: last[0].orEmpty(), style = AppType.xs, color = appColors.amber, modifier = modifier)
    }
}

/** LTE channels the SIM must not camp on, applied as a whole; the modem restarts. */
@Composable
private fun LteBlockEditor(state: Forcing, sim: ResolvedSim?, busy: Boolean, phoneRestart: Boolean, onBlock: (List<Int>) -> Unit) {
    val colors = appColors
    val held = state.lteBlocked.orEmpty()
    var chosen by remember(held) { mutableStateOf(held) }
    val most = com.efira.app.modem.qc.LteBlacklist.MAX
    fun toggle(channel: Int) {
        chosen = if (channel in chosen) chosen - channel else if (chosen.size < most) chosen + channel else chosen
    }
    val heard = (listOfNotNull(sim?.primary) + sim?.secondary.orEmpty() + sim?.neighbours.orEmpty()).map { it.cell }
        .filter { it.rat == Rat.LTE }.mapNotNull { it.arfcn }.distinct()
    val offered = heard + (chosen + held).filter { it !in heard }.distinct()
    val restart = when {
        state.lockPending -> if (phoneRestart) R.string.modem_forcing_lock_pending_phone else R.string.modem_forcing_lock_pending
        phoneRestart -> R.string.modem_forcing_older_phone_hint
        else -> R.string.modem_forcing_older_restart_hint
    }
    val tone by animateColorAsState(if (state.lockPending) colors.amber else colors.mutedForeground, tween(VALUE_MS), label = "restart hint")
    Text(stringResource(R.string.modem_forcing_block_lte_hint, most), style = AppType.xs, color = colors.mutedForeground, modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 10.dp))
    Text(stringResource(restart), style = AppType.xs, color = tone, modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 6.dp))
    Chips {
        for (channel in offered) key(channel) {
            val band = com.efira.app.modem.qc.lteBandForEarfcn(channel)?.let { "B$it  " }.orEmpty()
            ToggleChip(channel in chosen, band + channel, { toggle(channel) })
        }
    }
    var earfcn by remember { mutableStateOf("") }
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        AppTextField(earfcn, { text -> earfcn = text.filter(Char::isDigit).take(6) }, "EARFCN", Modifier.weight(1f), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
        val typed = earfcn.toIntOrNull()?.takeIf { com.efira.app.modem.qc.lteBandForEarfcn(it) != null }
        AppButton(
            stringResource(R.string.modem_forcing_add),
            {
                typed?.let { if (it !in chosen) toggle(it) }
                earfcn = ""
            },
            kind = ButtonKind.OUTLINE, height = 40.dp, enabled = typed != null && chosen.size < most,
        )
    }
    Actions {
        if (held.isNotEmpty()) AppButton(stringResource(R.string.modem_forcing_block_clear), { onBlock(emptyList()) }, kind = ButtonKind.OUTLINE, height = 36.dp, enabled = !busy)
        AppButton(stringResource(R.string.modem_forcing_apply), { onBlock(chosen) }, height = 36.dp, enabled = !busy && chosen.toSet() != held.toSet())
    }
}

/**
 * GSM cells the modem must avoid, applied as a whole. The modem matches a cell by everything it broadcasts of itself,
 * so a heard cell is offered once its LAC and CID are known, and a typed one needs all four numbers; its network is
 * the SIM's current one.
 */
@Composable
private fun GsmBlockEditor(state: Forcing, sim: ResolvedSim?, busy: Boolean, onBlock: (List<GsmCellId>) -> Unit) {
    val colors = appColors
    val held = state.gsmBlocked.orEmpty()
    var chosen by remember(held) { mutableStateOf(held) }
    val most = com.efira.app.modem.qc.GsmBlockMemory.MAX
    val gsm = (listOfNotNull(sim?.primary) + sim?.neighbours.orEmpty()).map { it.cell }.filter { it.rat == Rat.GSM }
    val network = (listOfNotNull(sim?.primary?.cell) + gsm).firstOrNull { it.mcc != null && it.mnc != null }
    val heard = gsm.mapNotNull { cell ->
        GsmCellId.of(cell.arfcn, cell.pci, cell.tac, cell.cellId, cell.mcc ?: network?.mcc, cell.mnc ?: network?.mnc)?.let { it to (cell.rssi ?: cell.rsrp) }
    }.distinctBy { it.first }
    val rows = heard + (chosen + held).distinct().filter { cell -> heard.none { it.first == cell } }.map { it to null }

    Text(stringResource(R.string.modem_forcing_block_hint, most), style = AppType.xs, color = colors.mutedForeground, modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 10.dp))
    Column(Modifier.fillMaxWidth().padding(top = 6.dp).animateContentSize(tween(VALUE_MS))) {
        for ((cell, level) in rows) key(cell) {
            val on = cell in chosen
            Row(
                Modifier.fillMaxWidth()
                    .pressable({ chosen = if (on) chosen - cell else if (chosen.size < most) chosen + cell else chosen }, enabled = !busy, shape = RectangleShape, pressedScale = 1f)
                    .padding(horizontal = 16.dp, vertical = 9.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(CellLock(cell.arfcn, cell.bsic).text(Rat.GSM) + level?.let { "  ${level(it)}" }.orEmpty(), style = AppType.smMedium, color = colors.foreground)
                    com.efira.app.ui.settings.Text(cell.plmn + " · LAC " + hideId(cell.lac) + " · CID " + hideId(cell.cid), style = AppType.xs, color = colors.mutedForeground)
                }
                AnimatedVisibility(on, enter = fadeIn(tween(VALUE_MS)) + scaleIn(tween(VALUE_MS), initialScale = 0.6f), exit = fadeOut(tween(VALUE_MS))) {
                    AppIcon(R.drawable.ic_check, tint = colors.primary, size = 18.dp)
                }
            }
        }
    }
    val unknown = gsm.count { cell -> heard.none { it.first.arfcn == cell.arfcn && it.first.bsic == cell.pci } }
    if (unknown > 0) Text(stringResource(R.string.modem_forcing_block_unknown, unknown), style = AppType.xs, color = colors.mutedForeground, modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 4.dp))

    var arfcn by remember { mutableStateOf("") }
    var bsic by remember { mutableStateOf("") }
    var lac by remember { mutableStateOf("") }
    var cid by remember { mutableStateOf("") }
    val typed = GsmCellId.of(arfcn.toIntOrNull(), CellLock.bsicOf(bsic), lac.toIntOrNull(), cid.toLongOrNull(), network?.mcc, network?.mnc)
    val numbers = KeyboardOptions(keyboardType = KeyboardType.Number)
    @Composable
    fun Field(value: String, label: String, most: Int, modifier: Modifier, onValue: (String) -> Unit) =
        AppTextField(value, { onValue(it.filter(Char::isDigit).take(most)) }, label, modifier, keyboardOptions = numbers)
    Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Field(arfcn, "ARFCN", 4, Modifier.weight(1f)) { arfcn = it }
        Field(bsic, "BSIC", 2, Modifier.weight(1f)) { bsic = it }
    }
    Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        Field(lac, "LAC", 5, Modifier.weight(1f)) { lac = it }
        Field(cid, "CID", 5, Modifier.weight(1f)) { cid = it }
        AppButton(
            stringResource(R.string.modem_forcing_add),
            {
                typed?.let { if (it !in chosen) chosen = chosen + it }
                arfcn = ""
                bsic = ""
                lac = ""
                cid = ""
            },
            kind = ButtonKind.OUTLINE, height = 40.dp, enabled = typed != null && chosen.size < most,
        )
    }
    Actions {
        if (held.isNotEmpty()) AppButton(stringResource(R.string.modem_forcing_block_clear), { onBlock(emptyList()) }, kind = ButtonKind.OUTLINE, height = 36.dp, enabled = !busy)
        AppButton(stringResource(R.string.modem_forcing_apply), { onBlock(chosen) }, height = 36.dp, enabled = !busy && chosen.toSet() != held.toSet())
    }
}

/**
 * PLMN lock (manual network selection). Offers the serving network, the SIM's home and equivalent networks, and
 * same-country networks from the card's OPLMN list.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PlmnEditor(state: Forcing, sim: ResolvedSim?, modem: ModemMonitor, busy: Boolean, rooted: Boolean, onLock: (Int, Int, Int) -> Unit, onRelease: () -> Unit) {
    val colors = appColors
    val current = state.plmn
    var mcc by remember(current) { mutableStateOf(current?.takeIf { it.manual }?.mcc?.let { "%03d".format(it) }.orEmpty()) }
    var mnc by remember(current) { mutableStateOf(current?.takeIf { it.manual }?.let { it.mnc.toString().padStart(it.mncDigits, '0') }.orEmpty()) }
    // The SIM's own network lists, read once from its files; not on a rooted Shannon (Android gives the home one).
    var card by remember { mutableStateOf<com.efira.app.modem.qc.SimFiles?>(null) }
    val slot = sim?.sim?.slot
    val shannon = com.efira.app.modem.sec.ShannonSource.likely()
    // Without root the card is read through Shizuku (nothing if it is not running).
    LaunchedEffect(slot) { if (slot != null && (!rooted || !shannon)) card = runCatching { modem.details(slot).sim }.getOrNull() }
    val context = LocalContext.current
    // A SIM the reading lost has no id: Android would answer for its default SIM instead.
    val subscription = sim?.sim?.subscriptionId?.takeIf { it != android.telephony.SubscriptionManager.INVALID_SUBSCRIPTION_ID }
    val own = remember(subscription) {
        val code = subscription?.let { id -> runCatching { context.getSystemService(TelephonyManager::class.java)?.createForSubscriptionId(id)?.simOperator }.getOrNull() }.orEmpty()
        plmnOf(code.take(3), code.drop(3))
    }

    Text(stringResource(R.string.modem_forcing_plmn_hint), style = AppType.xs, color = colors.mutedForeground, modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 10.dp))
    val serving = sim?.sim?.cells.orEmpty().mapNotNull { cell -> plmnOf(cell.mcc, cell.mnc) }.distinct()
    val here = serving.firstOrNull()?.first
    val sims = listOfNotNull(card?.home?.let { plmnOf(it.mcc, it.mnc) } ?: own) + card?.ehplmn.orEmpty().mapNotNull { plmnOf(it.mcc, it.mnc) }
    val preferred = card?.oplmn.orEmpty().filter { here == null || it.mcc.toIntOrNull() == here }.mapNotNull { plmnOf(it.mcc, it.mnc) }
    val options = (serving + sims + preferred).distinct()
    if (options.isNotEmpty()) {
        Chips {
            for ((c, n, digits) in options) {
                val text = "%03d %s".format(c, n.toString().padStart(digits, '0'))
                val mark = when {
                    serving.any { it.first == c && it.second == n } -> "▸ "
                    sims.any { it.first == c && it.second == n } -> "SIM "
                    else -> ""
                }
                val name = com.efira.app.modem.operatorOf("%03d".format(c), n.toString().padStart(2, '0'))?.let { "  ${it.title}" }.orEmpty()
                ChoicePill(mcc == "%03d".format(c) && mnc == n.toString().padStart(digits, '0'), mark + text + name, {
                    mcc = "%03d".format(c)
                    mnc = n.toString().padStart(digits, '0')
                })
            }
        }
    }
    // Network scan: the modem's own with root, Android's through Shizuku without.
    if (slot != null) NetworkSearch(modem, slot, mcc, mnc, shannon && rooted, cells = !rooted) { c, n ->
        mcc = c
        mnc = n
    }
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        val numbers = KeyboardOptions(keyboardType = KeyboardType.Number)
        AppTextField(mcc, { text -> mcc = text.filter(Char::isDigit).take(3) }, "MCC", Modifier.weight(1f), keyboardOptions = numbers)
        AppTextField(mnc, { text -> mnc = text.filter(Char::isDigit).take(3) }, "MNC", Modifier.weight(1f), keyboardOptions = numbers)
    }
    val wanted = mcc.toIntOrNull()?.takeIf { mcc.length == 3 && it in 200..999 }?.let { c -> mnc.toIntOrNull()?.takeIf { mnc.length in 2..3 }?.let { Triple(c, it, mnc.length) } }
    Actions {
        if (current?.manual == true) AppButton(stringResource(R.string.modem_forcing_release), onRelease, kind = ButtonKind.OUTLINE, height = 36.dp, enabled = !busy)
        AppButton(
            stringResource(R.string.modem_forcing_lock),
            { wanted?.let { (c, n, digits) -> onLock(c, n, digits) } },
            height = 36.dp,
            enabled = !busy && wanted != null && !(current?.manual == true && current.mcc == wanted.first && current.mnc == wanted.second),
        )
    }
}

/** The modem's network scan (Qualcomm: QMI NAS; Shannon: AT+COPS=?); results are kept while the sheet is open. */
@Composable
private fun NetworkSearch(modem: ModemMonitor, slot: Int, mcc: String, mnc: String, shannon: Boolean, cells: Boolean = false, onPick: (String, String) -> Unit) {
    val colors = appColors
    val scope = rememberCoroutineScope()
    var job by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    var seconds by remember { mutableStateOf(0) }
    var found by remember(slot) { mutableStateOf<com.efira.app.modem.qc.NetworkScanResult?>(null) }
    var failure by remember(slot) { mutableStateOf<String?>(null) }
    val running = job?.isActive == true
    Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 2.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        if (running) {
            Spinner(colors.mutedForeground)
            Text(stringResource(R.string.modem_scan_running, seconds), style = AppType.sm, color = colors.mutedForeground, modifier = Modifier.weight(1f))
            AppButton(stringResource(R.string.modem_scan_cancel), { job?.cancel(); job = null }, kind = ButtonKind.OUTLINE, height = 32.dp)
        } else {
            Text(
                stringResource(if (cells) R.string.modem_scan_hint_cells else if (shannon) R.string.modem_scan_hint_shannon else R.string.modem_scan_hint),
                style = AppType.xs, color = colors.mutedForeground, modifier = Modifier.weight(1f),
            )
            AppButton(stringResource(R.string.modem_scan_button), {
                failure = null
                seconds = 0
                job = scope.launch {
                    runCatching { modem.networkScan(slot) { seconds = it } }
                        .onSuccess { found = it }
                        .onFailure { if (it !is kotlinx.coroutines.CancellationException) failure = it.message ?: it.javaClass.simpleName }
                    job = null
                }
            }, kind = ButtonKind.OUTLINE, height = 32.dp)
        }
    }
    failure?.let { Text(stringResource(R.string.modem_scan_failed, it), style = AppType.xs, color = colors.destructive, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) }
    val networks = found?.networks ?: return
    if (networks.isEmpty()) {
        Text(stringResource(R.string.modem_scan_none), style = AppType.sm, color = colors.mutedForeground, modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp))
        return
    }
    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        for (network in networks) {
            val mccText = "%03d".format(network.mcc)
            val mncText = network.mnc.toString().padStart(network.mncDigits, '0')
            val picked = mcc == mccText && mnc == mncText
            Column(
                Modifier.fillMaxWidth().pressable({ onPick(mccText, mncText) }, shape = RectangleShape, pressedScale = 1f)
                    .padding(horizontal = 16.dp, vertical = 7.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    // Skip a name that is just the numbers (the modem knows none).
                    val name = network.name.takeUnless { it.isEmpty() || it.filter(Char::isDigit) == mccText + mncText }
                        ?: com.efira.app.modem.operatorOf(mccText, network.mnc.toString().padStart(2, '0'))?.title
                    Text((if (network.serving) "▸ " else "") + (name ?: network.plmn), style = AppType.smMedium, color = if (picked) colors.primary else colors.foreground, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                    if (name != null) Text("  " + network.plmn, style = AppType.sm, color = colors.mutedForeground, maxLines = 1)
                }
                val notes = buildList {
                    add(network.rats.sortedBy { it.ordinal }.joinToString(" · ") { it.label })
                    if (network.serving) add(stringResource(R.string.modem_scan_serving))
                    if (network.home) add(stringResource(R.string.modem_scan_home))
                    if (network.roaming && !network.home) add(stringResource(R.string.modem_scan_roaming))
                    if (network.preferred) add(stringResource(R.string.modem_scan_preferred))
                }.filter { it.isNotEmpty() }
                Row {
                    Text(notes.joinToString(" · "), style = AppType.xs, color = colors.mutedForeground)
                    if (network.forbidden) Text(" · " + stringResource(R.string.modem_scan_forbidden), style = AppType.xs, color = colors.destructive)
                }
                // Android's scan also lists the cells it heard.
                for (cell in network.cells.take(SCAN_CELLS_SHOWN)) {
                    val code = when (cell.rat) {
                        com.efira.app.modem.Rat.GSM -> "BSIC"
                        com.efira.app.modem.Rat.WCDMA -> "PSC"
                        else -> "PCI"
                    }
                    val line = listOfNotNull(
                        cell.rat.label, cell.bandName, cell.arfcn?.toString(), cell.pci?.let { "$code $it" },
                        (cell.rsrp ?: cell.rssi)?.let { "${Math.round(it)} dBm".replace('-', '−') },
                    ).joinToString(" · ")
                    Text(line, style = AppType.xs, color = colors.mutedForeground, maxLines = 1)
                }
                if (network.cells.size > SCAN_CELLS_SHOWN) Text("+${network.cells.size - SCAN_CELLS_SHOWN}", style = AppType.xs, color = colors.mutedForeground)
            }
        }
    }
}

/** Most cells listed under each network in a scan result. */
private const val SCAN_CELLS_SHOWN = 8

/** A PLMN as (MCC, MNC, MNC digits); null if it is not one. */
private fun plmnOf(mcc: String?, mnc: String?): Triple<Int, Int, Int>? {
    val c = mcc?.toIntOrNull() ?: return null
    val n = mnc?.toIntOrNull() ?: return null
    if (c !in 200..999 || mnc.length !in 2..3) return null
    return Triple(c, n, mnc.length)
}


/** Shizuku setup without root. Samsung's band menu is offered too, since it opens without Shizuku. */
@Composable
private fun ShizukuSetup(modem: ModemMonitor, status: ShizukuForcing.Status) {
    val colors = appColors
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val phase = status.phase
    Column(Modifier.padding(horizontal = 12.dp)) {
        Spacer(Modifier.height(4.dp))
        CardRows {
            Column(Modifier.fillMaxWidth().padding(start = 16.dp, end = 12.dp, top = 12.dp, bottom = 10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(stringResource(R.string.shizuku_title), style = AppType.smMedium, color = colors.foreground)
                val line = when (phase) {
                    ShizukuForcing.Phase.UNSUPPORTED -> stringResource(R.string.shizuku_unsupported)
                    ShizukuForcing.Phase.NOT_INSTALLED -> stringResource(R.string.shizuku_not_installed)
                    ShizukuForcing.Phase.NOT_RUNNING -> stringResource(R.string.shizuku_not_running)
                    ShizukuForcing.Phase.NOT_ALLOWED -> status.detail ?: stringResource(R.string.shizuku_not_allowed)
                    ShizukuForcing.Phase.IDLE, ShizukuForcing.Phase.CONNECTING, ShizukuForcing.Phase.READY -> stringResource(R.string.shizuku_connecting)
                    ShizukuForcing.Phase.FAILED -> status.detail ?: stringResource(R.string.modem_check_forcing_failed)
                }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (phase == ShizukuForcing.Phase.IDLE || phase == ShizukuForcing.Phase.CONNECTING) Spinner(colors.mutedForeground)
                    Text(line, style = AppType.xs, color = if (phase == ShizukuForcing.Phase.FAILED) colors.destructive else colors.mutedForeground)
                }
                // MIUI and HyperOS block adb grants until their own switch is on, so Shizuku can't allow the app.
                if (phase == ShizukuForcing.Phase.NOT_ALLOWED && android.os.Build.MANUFACTURER.equals("Xiaomi", ignoreCase = true)) {
                    Text(stringResource(R.string.shizuku_xiaomi), style = AppType.xs, color = colors.mutedForeground)
                }
                Row(Modifier.fillMaxWidth().padding(top = 2.dp), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
                    when (phase) {
                        ShizukuForcing.Phase.NOT_INSTALLED -> {
                            AppButton(stringResource(R.string.shizuku_check_again), { modem.shizuku.probe() }, kind = ButtonKind.GHOST, height = 32.dp)
                            AppButton(stringResource(R.string.shizuku_install), { openStore(context) }, height = 32.dp)
                        }
                        ShizukuForcing.Phase.NOT_RUNNING -> {
                            AppButton(stringResource(R.string.shizuku_check_again), { modem.shizuku.probe() }, kind = ButtonKind.GHOST, height = 32.dp)
                            AppButton(stringResource(R.string.shizuku_open), { openShizuku(context) }, height = 32.dp)
                        }
                        ShizukuForcing.Phase.NOT_ALLOWED, ShizukuForcing.Phase.FAILED ->
                            AppButton(stringResource(R.string.shizuku_connect), { scope.launch { modem.shizuku.connect() } }, height = 32.dp)
                        // Before Android 11 Shizuku can still read the modem as the shell user; allow that here.
                        ShizukuForcing.Phase.UNSUPPORTED -> {
                            var allowed by remember { mutableStateOf(com.efira.app.modem.shizuku.ShizukuAccess.allowed()) }
                            if (!allowed && com.efira.app.modem.shizuku.ShizukuAccess.running()) {
                                AppButton(stringResource(R.string.shizuku_allow_reading), { scope.launch { allowed = com.efira.app.modem.shizuku.ShizukuAccess.ask() } }, height = 32.dp)
                            }
                        }
                        else -> Unit
                    }
                }
            }
        }
        if (remember { com.efira.app.modem.shizuku.SamsungBandMenu.available(context) }) {
            Group("Modem")
            CardRows { SamsungMenuRow(modem) }
        }
    }
}

/** Opens Shizuku in the app store, or its website if there is no store app. */
private fun openStore(context: android.content.Context) {
    val id = com.efira.app.modem.shizuku.ShizukuAccess.PACKAGE
    val market = android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse("market://details?id=$id"))
    val web = android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse("https://shizuku.rikka.app/download/"))
    for (intent in listOf(market, web)) {
        if (runCatching { context.startActivity(intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess) return
    }
}

internal fun openShizuku(context: android.content.Context) {
    context.packageManager.getLaunchIntentForPackage(com.efira.app.modem.shizuku.ShizukuAccess.PACKAGE)
        ?.let { runCatching { context.startActivity(it.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)) } }
}

/** Samsung's band menu (*#2263#), where the phone has it. */
@Composable
private fun SamsungMenuRow(modem: ModemMonitor) {
    val context = LocalContext.current
    if (!remember { com.efira.app.modem.shizuku.SamsungBandMenu.available(context) }) return
    val scope = rememberCoroutineScope()
    var failure by remember { mutableStateOf<String?>(null) }
    ForcingRow("Samsung band menu", failure?.let { stringResource(R.string.modem_forcing_failed, it) } ?: "*#2263#", failure != null) {
        scope.launch { failure = modem.shizuku.openSamsungMenu() }
    }
}

/** Android's band mode page, where the forcing path found it helps ([Forcing.androidBandMenu]). */
@Composable
private fun AndroidMenuRow(modem: ModemMonitor) {
    val scope = rememberCoroutineScope()
    var failure by remember { mutableStateOf<String?>(null) }
    ForcingRow("Android band menu", failure?.let { stringResource(R.string.modem_forcing_failed, it) } ?: stringResource(R.string.shizuku_android_band_menu), failure != null) {
        scope.launch { failure = modem.shizuku.openBandMenu() }
    }
}

/** An on/off modem switch: EN-DC where Android allows it (without root, via Shizuku), or MediaTek's LTE CA. */
@Composable
private fun SwitchEditor(current: Boolean, busy: Boolean, state: Forcing, onApply: (Boolean) -> Unit) {
    var chosen by remember(state, current) { mutableStateOf(current) }
    Segmented(listOf(Segment(true, "On"), Segment(false, "Off")), chosen, { chosen = it }, Modifier.padding(12.dp), enabled = !busy)
    Actions { AppButton(stringResource(R.string.modem_forcing_apply), { onApply(chosen) }, height = 36.dp, enabled = !busy && chosen != current) }
}
