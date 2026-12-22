package com.efira.app.ui.modem

import com.efira.app.modem.SearchWords
import com.efira.app.ui.settings.Segmented
import com.efira.app.ui.settings.Segment
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.efira.app.R
import com.efira.app.modem.ModemMonitor
import com.efira.app.modem.sec.NvChange
import com.efira.app.modem.sec.NvValue
import com.efira.app.modem.sec.NvWrite
import com.efira.app.modem.sec.NvWriteResult
import com.efira.app.modem.sec.ShannonNv
import com.efira.app.modem.sec.ShannonTweak
import com.efira.app.modem.sec.ShannonTweaks
import com.efira.app.modem.sec.ShannonTxPower
import com.efira.app.modem.sec.TxBand
import com.efira.app.modem.sec.TxPowerTables
import com.efira.app.ui.components.ButtonKind
import com.efira.app.ui.filters.ToggleChip
import com.efira.app.ui.components.AppButton
import com.efira.app.ui.components.AppIcon
import com.efira.app.ui.components.AppTextField
import com.efira.app.ui.components.pressable
import com.efira.app.ui.settings.Spinner
import com.efira.app.ui.settings.AppSwitch
import com.efira.app.ui.statistics.Hairline
import com.efira.app.ui.theme.AppType
import com.efira.app.ui.theme.appColors
import kotlinx.coroutines.launch

private enum class NvView { SWITCHES, SEARCH, CHANGED, BACKUP }

/**
 * A write's outcome: [title] what was written, [result] the modem's response, [error] why nothing could be written;
 * [wanted] / [now] a switch's requested state and the state read back.
 */
private class NvReport(val title: String, val result: NvWriteResult?, val error: String?, val wanted: Boolean? = null, val now: Boolean? = null) {
    val good: Boolean get() = error == null && result?.ok == true && (wanted == null || now == null || wanted == now)
}

/**
 * Shannon NV (root), read and written by name (modem/sec/ShannonNv). Turning a switch off restores the value from
 * before the app's first write. The backup zips the efs, efs_backup, modem_userdata and persist partitions into the
 * logs folder. The modem reads most NVs only at start, so a write is followed by a restart offer.
 */
@Composable
internal fun ColumnScope.ShannonNvPart(modem: ModemMonitor, visible: Boolean) {
    val colors = appColors
    var view by rememberSaveable { mutableStateOf(NvView.SWITCHES) }
    var opened by rememberSaveable { mutableStateOf<String?>(null) }
    var changes by remember { mutableStateOf(modem.nvChanges()) }
    var report by remember { mutableStateOf<NvReport?>(null) }
    val onReport: (NvReport) -> Unit = { report = it }
    // Something was written: the modem must restart to read it.
    var wrote by rememberSaveable { mutableStateOf(false) }
    val restart by modem.restart.collectAsStateWithLifecycle()
    val written: () -> Unit = {
        changes = modem.nvChanges()
        wrote = true
    }

    Segmented(
        listOf(
            Segment(NvView.SWITCHES, stringResource(R.string.nv_switches)), Segment(NvView.SEARCH, stringResource(R.string.nv_search)),
            Segment(NvView.CHANGED, stringResource(R.string.nv_changed, changes.size)), Segment(NvView.BACKUP, stringResource(R.string.nv_backup)),
        ),
        if (opened != null) NvView.SEARCH else view,
        { picked ->
            opened = null
            if (picked == NvView.CHANGED) changes = modem.nvChanges()
            view = picked
        },
        Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
    )
    report?.let { NvReportCard(it) { report = null } }
    if (wrote || restart?.running == true) {
        Hairline(colors.border.copy(alpha = colors.border.alpha * 0.6f))
        Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 6.dp, bottom = 2.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.nv_restart_note), style = AppType.xs, color = colors.amber, modifier = Modifier.weight(1f))
            Spacer(Modifier.width(8.dp))
            AppButton(
                stringResource(if (restart?.running == true) R.string.modem_restart_waiting else R.string.modem_radio_restart),
                { modem.startRestart(0) }, kind = ButtonKind.OUTLINE, height = 34.dp,
                enabled = restart?.running != true, loading = restart?.running == true,
            )
        }
        RestartStatusLine(restart)
    }
    Hairline(colors.border.copy(alpha = colors.border.alpha * 0.6f))
    val open = opened
    when {
        open != null -> NvItemView(modem, open, visible, { opened = null }, written, onReport)
        view == NvView.SWITCHES -> NvSwitches(modem, visible, written, onReport)
        view == NvView.SEARCH -> NvSearch(modem, visible) { opened = it }
        view == NvView.BACKUP -> Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()).padding(bottom = LocalCapsBottom.current)) {
            PartitionBackupsSection(modem, com.efira.app.modem.qc.BackupKind.SHANNON)
            Spacer(Modifier.height(16.dp))
        }
        else -> NvChanged(modem, changes, { changes = modem.nvChanges() }, written, onReport) { opened = it }
    }
}

/** A read or write failure as text. */
private fun failureText(context: android.content.Context, failure: Throwable): String =
    context.getString(R.string.modem_caps_read_failed, failure.message ?: failure.javaClass.simpleName)

@Composable
private fun NvReportCard(report: NvReport, onClose: () -> Unit) {
    val colors = appColors
    val tint = if (report.good) colors.emerald else colors.destructive
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp)
            .background(tint.copy(alpha = if (colors.isDark) 0.14f else 0.1f), RoundedCornerShape(10.dp))
            .padding(start = 12.dp, top = 8.dp, bottom = 8.dp, end = 2.dp),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(report.title, style = AppType.smMedium, color = colors.foreground)
            report.error?.let { Text(it, style = AppType.xs, color = colors.destructive) }
            val result = report.result
            if (result != null) {
                val head = when {
                    report.wanted != null && report.now != null && report.wanted != report.now ->
                        stringResource(if (report.wanted) R.string.nv_report_not_on else R.string.nv_report_not_off)
                    result.confirmed == 0 && result.failed.isEmpty() -> stringResource(R.string.nv_report_same)
                    report.wanted == true -> stringResource(R.string.nv_report_on, result.confirmed)
                    report.wanted == false -> stringResource(R.string.nv_report_off, result.confirmed)
                    result.failed.isEmpty() -> stringResource(R.string.nv_report_written, result.confirmed)
                    else -> null
                }
                head?.let { Text(it, style = AppType.xs, color = colors.foreground) }
                if (result.failed.isNotEmpty()) Text(stringResource(R.string.nv_report_failed, result.failed.joinToString(", ")), style = AppType.xs, color = colors.destructive)
                if (result.absent.isNotEmpty()) Text(stringResource(R.string.nv_report_absent, result.absent.distinct().joinToString(", ")), style = AppType.xs, color = colors.mutedForeground)
                if (result.intercepted) Text(stringResource(R.string.nv_report_intercepted), style = AppType.xs, color = colors.amber)
            }
        }
        Box(Modifier.size(32.dp).pressable(onClose, shape = CircleShape, pressedScale = 0.9f), contentAlignment = Alignment.Center) {
            AppIcon(R.drawable.ic_close, tint = colors.mutedForeground, size = 16.dp, description = stringResource(R.string.nv_report_close))
        }
    }
}

@Composable
private fun ColumnScope.NvSwitches(modem: ModemMonitor, visible: Boolean, onWritten: () -> Unit, onReport: (NvReport) -> Unit) {
    val colors = appColors
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var values by remember { mutableStateOf<Map<String, NvValue?>?>(null) }
    var busy by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(visible) {
        if (!visible || values != null) return@LaunchedEffect
        values = runCatching { modem.nvRead(ShannonTweaks.names + ShannonTxPower.names) }.getOrElse { error = failureText(context, it); null }
    }
    // TX power per band: raise [bands] (on) or restore them, under one title; read back to report the state.
    fun flipTx(row: TxRow, bands: List<TxBand>, on: Boolean, title: String) {
        if (busy != null || bands.isEmpty()) return
        busy = row.key
        error = null
        val tables = row.tables
        scope.launch {
            try {
                val writes = bands.flatMap { if (on) tables.raise(it) else tables.restore(it, modem::nvOriginal) }
                val result = modem.nvWrite(writes)
                if (result.confirmed > 0) onWritten()
                val now = values.orEmpty() + modem.nvRead(listOf(tables.tx0, tables.tx1))
                values = now
                onReport(NvReport(title, result, null, wanted = on, now = bands.all { tables.raised(now, it) }))
            } catch (failure: Exception) {
                onReport(NvReport(title, null, failureText(context, failure)))
            }
            busy = null
        }
    }
    fun flip(tweak: ShannonTweak, on: Boolean) {
        if (busy != null) return
        busy = tweak.key
        error = null
        val title = context.getString(tweakTitle(tweak.key))
        scope.launch {
            try {
                val writes = if (on) tweak.onWrites() else tweak.offWrites(modem::nvOriginal)
                val result = modem.nvWrite(writes, requireAll = tweak.requiresAllItems)
                if (result.confirmed > 0) onWritten()
                val now = values.orEmpty() + modem.nvRead(tweak.items.map { it.name }.distinct())
                values = now
                onReport(NvReport(title, result, null, wanted = on, now = tweak.state(now)))
            } catch (failure: Exception) {
                onReport(NvReport(title, null, failureText(context, failure)))
            }
            busy = null
        }
    }
    val read = values
    LazyColumn(Modifier.weight(1f, fill = false), contentPadding = PaddingValues(bottom = LocalCapsBottom.current)) {
        item { NvNote(stringResource(R.string.nv_switches_note)) }
        item {
            AnimatedVisibility(
                visible = read != null,
                enter = fadeIn(tween(220)) + expandVertically(tween(220)),
                exit = fadeOut(tween(150)) + shrinkVertically(tween(180)),
            ) {
                Text(
                    stringResource(R.string.nv_switches_warn),
                    style = AppType.xs,
                    color = colors.amber,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                )
            }
        }
        error?.let { item { Problem(it) } }
        if (read == null) {
            item { NvNote(stringResource(R.string.nv_reading_switches)) }
        } else {
            val shown = ShannonTweaks.all.filter { it.fits(android.os.Build.DEVICE) }.mapNotNull { tweak -> tweak.state(read)?.let { tweak to it } }
            // TX power rows go with their radio's switches (after the named one, or last when it is missing).
            val txRows = TxRow.entries.mapNotNull { row ->
                row.tables.bands(read)?.takeIf { it.isNotEmpty() }?.let { bands ->
                    Triple(row, bands, shown.indexOfFirst { it.first.key == row.after }.takeIf { it >= 0 } ?: shown.lastIndex)
                }
            }
            for ((row, bands, after) in txRows) if (after < 0) item(key = row.key) { TxPowerRow(row, read, bands, busy, ::flipTx) }
            shown.forEachIndexed { position, (tweak, on) ->
                item(key = tweak.key) {
                    Row(
                        Modifier.fillMaxWidth().pressable({ flip(tweak, !on) }, shape = RectangleShape, pressedScale = 1f).padding(horizontal = 16.dp, vertical = 9.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f).animateContentSize(tween(200))) {
                            val title = stringResource(tweakTitle(tweak.key))
                            Text(if (tweak.tested) title else "$title · ${stringResource(R.string.nv_not_tested)}", style = AppType.sm, color = colors.foreground)
                            Text(stringResource(tweakNote(tweak.key)), style = AppType.xs, color = colors.mutedForeground)
                            // SIM carrier configs set their own values: on for only one SIM reads as off.
                            val (first, second) = tweak.simStates(read)
                            if (first != null && second != null && first != second) {
                                Text(stringResource(if (first) R.string.nv_only_sim1 else R.string.nv_only_sim2), style = AppType.xs, color = colors.amber)
                            }
                        }
                        Spacer(Modifier.width(10.dp))
                        if (busy == tweak.key) Spinner(colors.mutedForeground) else AppSwitch(on, enabled = busy == null, onToggle = { flip(tweak, !on) })
                    }
                }
                for ((row, bands, after) in txRows) if (position == after) item(key = row.key) { TxPowerRow(row, read, bands, busy, ::flipTx) }
            }
        }
        item { Spacer(Modifier.height(16.dp)) }
    }
}

/** A TX power row: its radio's tables, title, chip band prefix, and the switch it follows. */
private enum class TxRow(val key: String, val tables: TxPowerTables, val title: Int, val prefix: String, val after: String) {
    LTE("tx_power_lte", ShannonTxPower.LTE, R.string.nv_tw_tx_power, "B", "all_lte_bands"),
    NR("tx_power_nr", ShannonTxPower.NR, R.string.nv_tw_tx_power_nr, "n", "hpue_pc1_5"),
}

/**
 * TX power above 23 dBm: the switch raises (or restores) every band at once and reads on only when all are raised;
 * the per-band chips do one each. The bands are this modem's own (ShannonTxPower reads its slot table).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TxPowerRow(row: TxRow, read: Map<String, NvValue?>, bands: List<TxBand>, busy: String?, onFlip: (TxRow, List<TxBand>, Boolean, String) -> Unit) {
    val colors = appColors
    val title = stringResource(row.title)
    val raised = bands.filter { row.tables.raised(read, it) }.map { it.band }.toSet()
    val all = raised.size == bands.size
    val flip = { onFlip(row, if (all) bands else bands.filter { it.band !in raised }, !all, title) }
    Column(Modifier.fillMaxWidth().padding(bottom = 9.dp)) {
        Row(
            Modifier.padding(top = 1.dp).fillMaxWidth().pressable(flip, shape = RectangleShape, pressedScale = 1f)
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(title, style = AppType.sm, color = colors.foreground)
                Text(stringResource(R.string.nv_tw_tx_power_note), style = AppType.xs, color = colors.mutedForeground)
            }
            Spacer(Modifier.width(10.dp))
            if (busy == row.key) Spinner(colors.mutedForeground) else AppSwitch(all, enabled = busy == null, onToggle = flip)
        }
        FlowRow(Modifier.fillMaxWidth().padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            for (band in bands) {
                val on = band.band in raised
                val label = row.prefix + band.band
                ToggleChip(on, label, { if (busy == null) onFlip(row, listOf(band), !on, "$title · $label") })
            }
        }
    }
}

@Composable
private fun ColumnScope.NvSearch(modem: ModemMonitor, visible: Boolean, onOpen: (String) -> Unit) {
    val colors = appColors
    val context = LocalContext.current
    var names by remember { mutableStateOf<List<String>?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var query by rememberSaveable { mutableStateOf("") }
    LaunchedEffect(visible) {
        if (!visible || names != null) return@LaunchedEffect
        names = runCatching { modem.nvNames() }.getOrElse { error = failureText(context, it); emptyList() }
    }
    AppTextField(
        query, { query = it }, stringResource(R.string.nv_search_hint),
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), icon = R.drawable.ic_search,
        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Characters, autoCorrectEnabled = false),
    )
    val all = names
    val wanted = query.trim()
    val found = remember(all, wanted) {
        all.orEmpty().let { list -> if (wanted.isEmpty()) list else list.filter { SearchWords.inAny(wanted, it) } }
    }
    LazyColumn(Modifier.weight(1f, fill = false), contentPadding = PaddingValues(bottom = LocalCapsBottom.current)) {
        error?.let { item { Problem(it) } }
        when {
            all == null -> item { NvNote(stringResource(R.string.nv_names_reading)) }
            all.isEmpty() -> item { NvNote(stringResource(R.string.nv_names_none)) }
            else -> item { NvNote(stringResource(R.string.nv_search_count, found.size, all.size)) }
        }
        // A full name missing from the list (or typed before it is read) can still be requested.
        if (ShannonNv.usable(wanted) && found.isEmpty()) {
            item { NameRow(stringResource(R.string.nv_open_typed, wanted), mono = false) { onOpen(wanted) } }
        }
        items(found.take(SHOWN), key = { it }) { name -> NameRow(name) { onOpen(name) } }
        if (found.size > SHOWN) item { NvNote(stringResource(R.string.nv_search_more, found.size - SHOWN)) }
        item { Spacer(Modifier.height(16.dp)) }
    }
}

@Composable
private fun NameRow(text: String, mono: Boolean = true, onClick: () -> Unit) {
    Text(
        text, style = if (mono) AppType.monoSm else AppType.sm, color = appColors.foreground, maxLines = 2, overflow = TextOverflow.Ellipsis,
        modifier = Modifier.fillMaxWidth().pressable(onClick, shape = RectangleShape, pressedScale = 1f).padding(horizontal = 16.dp, vertical = 9.dp),
    )
}

@Composable
private fun ColumnScope.NvItemView(modem: ModemMonitor, name: String, visible: Boolean, onBack: () -> Unit, onWritten: () -> Unit, onReport: (NvReport) -> Unit) {
    val colors = appColors
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var value by remember(name) { mutableStateOf<NvValue?>(null) }
    var read by remember(name) { mutableStateOf(false) }
    var error by remember(name) { mutableStateOf<String?>(null) }
    var editing by remember(name) { mutableStateOf<Int?>(null) }
    var input by remember(name) { mutableStateOf("") }
    var writing by remember(name) { mutableStateOf(false) }
    suspend fun load() {
        value = runCatching { modem.nvRead(listOf(name))[name] }.getOrElse { error = failureText(context, it); null }
        read = true
    }
    LaunchedEffect(name, visible) { if (visible) load() }

    Row(Modifier.fillMaxWidth().padding(start = 6.dp, end = 16.dp, top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(36.dp).pressable(onBack, shape = CircleShape, pressedScale = 0.9f), contentAlignment = Alignment.Center) {
            AppIcon(R.drawable.ic_arrow_left, tint = colors.foreground, size = 18.dp, description = stringResource(R.string.modem_forcing_back))
        }
        Text(name, style = AppType.monoSm, color = colors.foreground, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        if (!read || writing) Spinner(colors.mutedForeground)
    }
    Hairline(colors.border.copy(alpha = colors.border.alpha * 0.6f))
    val current = value
    LazyColumn(Modifier.weight(1f, fill = false), contentPadding = PaddingValues(bottom = LocalCapsBottom.current)) {
        error?.let { item { Problem(it) } }
        if (read && current == null && error == null) item { NvNote(stringResource(R.string.nv_absent)) }
        if (current != null) {
            val sims = (name.startsWith("UECAPA_") || name.startsWith("NB_UECAPA_")) && current.elements.size == 2
            asText(current)?.let { text -> item { NvNote(stringResource(R.string.nv_text, text)) } }
            items(current.elements.indices.toList(), key = { it }) { index ->
                val bytes = current.elements[index]
                val original = modem.nvOriginal(name, index)
                Column(Modifier.fillMaxWidth().pressable({ editing = index; input = ShannonNv.hex(bytes) }, shape = RectangleShape, pressedScale = 1f).padding(horizontal = 16.dp, vertical = 7.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(if (sims) stringResource(R.string.nv_element_sim, index + 1) else "[$index]", style = AppType.xs, color = colors.mutedForeground, modifier = Modifier.width(52.dp))
                        Text(ShannonNv.hex(bytes) + number(bytes), style = AppType.monoSm, color = colors.foreground, modifier = Modifier.weight(1f))
                    }
                    if (original != null && !original.contentEquals(bytes)) {
                        Text(stringResource(R.string.nv_was, ShannonNv.hex(original) + number(original)), style = AppType.xs, color = colors.amber, modifier = Modifier.padding(start = 52.dp))
                    }
                    if (editing == index) {
                        Row(Modifier.fillMaxWidth().padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                            AppTextField(
                                input, { input = it }, stringResource(R.string.nv_edit_hint, bytes.size), Modifier.weight(1f),
                                textStyle = AppType.monoSm,
                                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Characters, autoCorrectEnabled = false),
                            )
                            Spacer(Modifier.width(8.dp))
                            AppButton(stringResource(R.string.nv_write), {
                                val parsed = parse(input, bytes.size)
                                if (parsed == null) {
                                    error = context.getString(R.string.nv_bad_value, bytes.size)
                                } else {
                                    writing = true
                                    error = null
                                    scope.launch {
                                        try {
                                            val result = modem.nvWrite(listOf(NvWrite(name, index, parsed)))
                                            onReport(NvReport("$name [$index] = ${ShannonNv.hex(parsed)}", result, null))
                                            editing = null
                                            if (result.confirmed > 0) onWritten()
                                        } catch (failure: Exception) {
                                            onReport(NvReport("$name [$index]", null, failureText(context, failure)))
                                        }
                                        load()
                                        writing = false
                                    }
                                }
                            }, height = 40.dp, enabled = !writing)
                        }
                    }
                }
            }
            if (sims || current.elements.size > 1) item { NvNote(stringResource(R.string.nv_elements_note)) }
        }
        item { Spacer(Modifier.height(16.dp)) }
    }
}

@Composable
private fun ColumnScope.NvChanged(modem: ModemMonitor, changes: List<NvChange>, onChanged: () -> Unit, onWritten: () -> Unit, onReport: (NvReport) -> Unit, onOpen: (String) -> Unit) {
    val colors = appColors
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    fun restore(list: List<NvChange>) {
        if (busy) return
        busy = true
        error = null
        scope.launch {
            val title = context.getString(R.string.nv_report_restore, list.size)
            try {
                val result = modem.nvRestore(list)
                onReport(NvReport(title, result, null))
                if (result.confirmed > 0) onWritten()
            } catch (failure: Exception) {
                onReport(NvReport(title, null, failureText(context, failure)))
            }
            onChanged()
            busy = false
        }
    }
    LazyColumn(Modifier.weight(1f, fill = false), contentPadding = PaddingValues(bottom = LocalCapsBottom.current)) {
        item { NvNote(stringResource(if (changes.isEmpty()) R.string.nv_changed_none else R.string.nv_changed_note)) }
        error?.let { item { Problem(it) } }
        if (changes.size > 1) {
            item {
                Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp), horizontalArrangement = Arrangement.End) {
                    AppButton(stringResource(R.string.nv_restore_all), { restore(changes) }, kind = ButtonKind.OUTLINE, height = 34.dp, enabled = !busy, loading = busy)
                }
            }
        }
        items(changes, key = { it.name + "|" + it.index }) { change ->
            Row(Modifier.fillMaxWidth().pressable({ onOpen(change.name) }, shape = RectangleShape, pressedScale = 1f).padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("${change.name} [${change.index}]", style = AppType.monoSm, color = colors.foreground, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text("${ShannonNv.hex(change.original)} → ${ShannonNv.hex(change.current)}", style = AppType.monoXs, color = colors.mutedForeground)
                }
                Spacer(Modifier.width(8.dp))
                AppButton(stringResource(R.string.nv_restore), { restore(listOf(change)) }, kind = ButtonKind.OUTLINE, height = 32.dp, enabled = !busy)
            }
        }
        item { Spacer(Modifier.height(16.dp)) }
    }
}

@Composable
private fun NvNote(text: String) {
    Text(text, style = AppType.xs, color = appColors.mutedForeground, modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
}

/** Parses an element value: decimal (fitting [width] bytes) or exactly [width] hex bytes, comma- or space-separated. */
internal fun parse(text: String, width: Int): ByteArray? {
    val trimmed = text.trim()
    if (trimmed.isEmpty()) return null
    if (width in 1..4 && trimmed.all { it.isDigit() }) {
        val number = trimmed.toLongOrNull() ?: return null
        if (number >= (1L shl (8 * width))) return null
        return ShannonNv.bytesOf(number, width)
    }
    val bytes = ShannonNv.unhex(trimmed.replace(' ', ',').replace(Regex(",+"), ",")) ?: return null
    return bytes.takeIf { it.size == width }
}

/** " = 50" for an element of one, two or four bytes (little-endian). */
private fun number(bytes: ByteArray): String = if (bytes.size in listOf(1, 2, 4)) " = ${ShannonNv.numberOf(bytes)}" else ""

/** An NV of printable single bytes as text (identities, addresses, names), trailing zeros dropped. */
private fun asText(value: NvValue): String? {
    if (value.elements.size < 4 || value.elements.any { it.size != 1 }) return null
    val bytes = value.elements.map { it[0].toInt() and 0xFF }.dropLastWhile { it == 0 }
    if (bytes.size < 3 || bytes.any { it !in 0x20..0x7E }) return null
    return bytes.joinToString("") { it.toChar().toString() }
}

private const val SHOWN = 300

private fun tweakTitle(key: String): Int = when (key) {
    "requested_bands" -> R.string.nv_tw_requested_bands
    "max_ccs" -> R.string.nv_tw_max_ccs
    "skip_fallback" -> R.string.nv_tw_skip_fallback
    "reduced_format" -> R.string.nv_tw_reduced_format
    "ul_256qam" -> R.string.nv_tw_ul_256qam
    "tbs_33b" -> R.string.nv_tw_tbs_33b
    "ue_category" -> R.string.nv_tw_ue_category
    "lte_fgis" -> R.string.nv_tw_lte_fgis
    "tm9_refsig" -> R.string.nv_tw_tm9_refsig
    "tx_antenna_selection" -> R.string.nv_tw_tx_antenna_selection
    "volte_bitrate" -> R.string.nv_tw_volte_bitrate
    "lte_laa" -> R.string.nv_tw_lte_laa
    "tbs_r12" -> R.string.nv_tw_tbs_r12
    "lte_ul_64qam" -> R.string.nv_tw_lte_ul_64qam
    "lte_dl_256qam" -> R.string.nv_tw_lte_dl_256qam
    "lte_4layer_tm3_tm4" -> R.string.nv_tw_lte_4layer_tm3_tm4
    "lte_hpue" -> R.string.nv_tw_lte_hpue
    "overheating_ind" -> R.string.nv_tw_overheating_ind
    "evs_swb" -> R.string.nv_tw_evs_swb
    "all_lte_bands" -> R.string.nv_tw_all_lte_bands
    "nr_modes" -> R.string.nv_tw_nr_modes
    "nr_sa_bands" -> R.string.nv_tw_nr_sa_bands
    "nr_roaming" -> R.string.nv_tw_nr_roaming
    "nr_dc" -> R.string.nv_tw_nr_dc
    "nr_scg_block" -> R.string.nv_tw_nr_scg_block
    "sim_band_filter" -> R.string.nv_tw_sim_band_filter
    "omc_plmn_filter" -> R.string.nv_tw_omc_plmn_filter
    "vonr" -> R.string.nv_tw_vonr
    "nr_hpue_pc2" -> R.string.nv_tw_nr_hpue_pc2
    "hpue_pc1_5" -> R.string.nv_tw_hpue_pc1_5
    "rrc_inactive" -> R.string.nv_tw_rrc_inactive
    "ul_segmentation" -> R.string.nv_tw_ul_segmentation
    "srs_tx_switch" -> R.string.nv_tw_srs_tx_switch
    "bwp_numerology" -> R.string.nv_tw_bwp_numerology
    "nr_trs_50" -> R.string.nv_tw_nr_trs_50
    "nr_rel17" -> R.string.nv_tw_nr_rel17
    "nr_quick_rb" -> R.string.nv_tw_nr_quick_rb
    "nr_bcs5" -> R.string.nv_tw_nr_bcs5
    "nr_ext_n77" -> R.string.nv_tw_nr_ext_n77
    "opti_combo_off" -> R.string.nv_tw_opti_combo_off
    else -> R.string.nv_tw_logged_meas
}

private fun tweakNote(key: String): Int = when (key) {
    "requested_bands" -> R.string.nv_tw_requested_bands_note
    "max_ccs" -> R.string.nv_tw_max_ccs_note
    "skip_fallback" -> R.string.nv_tw_skip_fallback_note
    "reduced_format" -> R.string.nv_tw_reduced_format_note
    "ul_256qam" -> R.string.nv_tw_ul_256qam_note
    "tbs_33b" -> R.string.nv_tw_tbs_33b_note
    "ue_category" -> R.string.nv_tw_ue_category_note
    "lte_fgis" -> R.string.nv_tw_lte_fgis_note
    "tm9_refsig" -> R.string.nv_tw_tm9_refsig_note
    "tx_antenna_selection" -> R.string.nv_tw_tx_antenna_selection_note
    "volte_bitrate" -> R.string.nv_tw_volte_bitrate_note
    "lte_laa" -> R.string.nv_tw_lte_laa_note
    "tbs_r12" -> R.string.nv_tw_tbs_r12_note
    "lte_ul_64qam" -> R.string.nv_tw_lte_ul_64qam_note
    "lte_dl_256qam" -> R.string.nv_tw_lte_dl_256qam_note
    "lte_4layer_tm3_tm4" -> R.string.nv_tw_lte_4layer_tm3_tm4_note
    "lte_hpue" -> R.string.nv_tw_lte_hpue_note
    "overheating_ind" -> R.string.nv_tw_overheating_ind_note
    "evs_swb" -> R.string.nv_tw_evs_swb_note
    "all_lte_bands" -> R.string.nv_tw_all_lte_bands_note
    "nr_modes" -> R.string.nv_tw_nr_modes_note
    "nr_sa_bands" -> R.string.nv_tw_nr_sa_bands_note
    "nr_roaming" -> R.string.nv_tw_nr_roaming_note
    "nr_dc" -> R.string.nv_tw_nr_dc_note
    "nr_scg_block" -> R.string.nv_tw_nr_scg_block_note
    "sim_band_filter" -> R.string.nv_tw_sim_band_filter_note
    "omc_plmn_filter" -> R.string.nv_tw_omc_plmn_filter_note
    "vonr" -> R.string.nv_tw_vonr_note
    "nr_hpue_pc2" -> R.string.nv_tw_nr_hpue_pc2_note
    "hpue_pc1_5" -> R.string.nv_tw_hpue_pc1_5_note
    "rrc_inactive" -> R.string.nv_tw_rrc_inactive_note
    "ul_segmentation" -> R.string.nv_tw_ul_segmentation_note
    "srs_tx_switch" -> R.string.nv_tw_srs_tx_switch_note
    "bwp_numerology" -> R.string.nv_tw_bwp_numerology_note
    "nr_trs_50" -> R.string.nv_tw_nr_trs_50_note
    "nr_rel17" -> R.string.nv_tw_nr_rel17_note
    "nr_quick_rb" -> R.string.nv_tw_nr_quick_rb_note
    "nr_bcs5" -> R.string.nv_tw_nr_bcs5_note
    "nr_ext_n77" -> R.string.nv_tw_nr_ext_n77_note
    "opti_combo_off" -> R.string.nv_tw_opti_combo_off_note
    else -> R.string.nv_tw_logged_meas_note
}
