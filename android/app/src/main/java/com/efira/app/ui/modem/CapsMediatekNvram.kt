package com.efira.app.ui.modem

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.efira.app.R
import com.efira.app.modem.ModemMonitor
import com.efira.app.modem.mtk.MtkDatabase
import com.efira.app.modem.mtk.MtkNvram
import com.efira.app.modem.mtk.NvramBits
import com.efira.app.modem.mtk.NvramField
import com.efira.app.modem.mtk.NvramGuard
import com.efira.app.modem.mtk.NvramKept
import com.efira.app.modem.mtk.NvramLid
import com.efira.app.modem.mtk.NvramRead
import com.efira.app.modem.qc.BackupKind
import com.efira.app.ui.components.AppButton
import com.efira.app.ui.components.AppIcon
import com.efira.app.ui.components.AppTextField
import com.efira.app.ui.components.ButtonKind
import com.efira.app.ui.components.easedListHeight
import com.efira.app.ui.components.easedRow
import com.efira.app.ui.components.pressable
import com.efira.app.ui.settings.Segment
import com.efira.app.ui.settings.Segmented
import com.efira.app.ui.statistics.Hairline
import com.efira.app.ui.theme.AppType
import com.efira.app.ui.theme.appColors
import kotlinx.coroutines.launch

private enum class NvramView { SWITCHES, RECORDS, CHANGED, BACKUP }

/** What the part shows: the known switches, the list, one LID's records, what the app changed, or the backups. */
private sealed interface NvramScreen {
    /** Its place from left to right, for the direction it slides in. */
    val place: Int

    data object Switches : NvramScreen { override val place = 0 }
    data object Records : NvramScreen { override val place = 1 }
    data class Record(val lid: NvramLid) : NvramScreen { override val place = 4 }
    data object Changed : NvramScreen { override val place = 2 }
    data object Backup : NvramScreen { override val place = 3 }
}

/** A record of more fields than this gets a search over them (the SBP configuration has 2612). */
private const val SEARCH_FROM = 8

/** Records offered to pick from at most (a few LIDs have hundreds). */
private const val RECORDS_OFFERED = 120

/** A field of up to this many bits offers every value; a wider one its named values and a number. */
private const val ALL_VALUES_BITS = 4

/**
 * MediaTek NVRAM (root): known switches among the modem's own settings (NvramSwitchesView); the records the modem's own
 * database lists, each read through the modem (MtkNvram); their described fields changed while [lock] is open; what the
 * app changed, with the old values; and the backups (the partitions whole, every record into a zip).
 */
@Composable
internal fun ColumnScope.MediatekNvramPart(modem: ModemMonitor, visible: Boolean, lock: EfsLock) {
    val colors = appColors
    val nvram = modem.mtkNvram
    val index by nvram.index.collectAsStateWithLifecycle()
    val kept by nvram.kept.collectAsStateWithLifecycle()
    val wrote by nvram.wrote.collectAsStateWithLifecycle()
    LaunchedEffect(visible) { if (visible) nvram.load() }
    var view by rememberSaveable { mutableStateOf(NvramView.SWITCHES) }
    var opened by rememberSaveable { mutableStateOf<String?>(null) }
    var openedRecord by rememberSaveable { mutableIntStateOf(1) }
    // A record opened from a switch starts searched for the switch's field.
    var openedQuery by rememberSaveable { mutableStateOf("") }
    Segmented(
        listOf(
            Segment(NvramView.SWITCHES, stringResource(R.string.nvram_switches)), Segment(NvramView.RECORDS, stringResource(R.string.nvram_records)),
            Segment(NvramView.CHANGED, stringResource(R.string.efs_changed, kept.size)), Segment(NvramView.BACKUP, stringResource(R.string.nv_backup)),
        ),
        view, { picked ->
            view = picked
            opened = null
        },
        Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
    )
    // Read as the page opens, so the warning has the newest backup from its first frame; again with each warning.
    LaunchedEffect(lock.asking) { modem.partitionBackups.refresh() }
    if (lock.asking) {
        EfsUnlockDialog(
            modem.partitionBackups, { lock.open = true; lock.asking = false }, BackupKind.MEDIATEK, R.string.nvram_unlock_title, R.string.nvram_unlock_note,
            listOf(R.string.nvram_unlock_risk_signal, R.string.nvram_unlock_risk_apply, R.string.nvram_unlock_risk_undo), R.string.nvram_backup_first_note,
        ) { lock.asking = false }
    }
    AnimatedVisibility(wrote, enter = expandVertically(tween(220)) + fadeIn(tween(220)), exit = shrinkVertically(tween(200)) + fadeOut(tween(150))) {
        Text(stringResource(R.string.nvram_restart_note), style = AppType.xs, color = colors.amber, modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 6.dp))
    }
    Hairline(colors.border.copy(alpha = colors.border.alpha * 0.6f))
    val database = (index as? MtkNvram.Index.Ready)?.database
    val lid = opened?.let { name -> database?.lids?.firstOrNull { it.name == name } }
    val screen = when {
        view == NvramView.BACKUP -> NvramScreen.Backup
        view == NvramView.CHANGED -> NvramScreen.Changed
        view == NvramView.SWITCHES -> NvramScreen.Switches
        lid != null -> NvramScreen.Record(lid)
        else -> NvramScreen.Records
    }
    val shift = with(LocalDensity.current) { 28.dp.roundToPx() }
    AnimatedContent(
        screen, Modifier.weight(1f),
        transitionSpec = {
            // Into a record from the right, back out to the left; the views beside each other slide by a little.
            val side = if (targetState.place > initialState.place) 1 else -1
            (fadeIn(tween(220, delayMillis = 50)) + slideInHorizontally(tween(280, easing = FastOutSlowInEasing)) { side * shift }) togetherWith
                (fadeOut(tween(120)) + slideOutHorizontally(tween(200)) { -side * shift / 2 })
        },
        contentKey = { if (it is NvramScreen.Record) it.lid.name else it.javaClass.simpleName },
        label = "nvram-screen",
    ) { shown ->
        Column(Modifier.fillMaxSize()) {
            when (shown) {
                NvramScreen.Switches -> NvramIndexGate(nvram, index) { ready ->
                    NvramSwitchesView(nvram, ready, kept, lock.open) { place, record ->
                        openedRecord = record
                        openedQuery = place.switch.field
                        opened = place.lid.name
                        view = NvramView.RECORDS
                    }
                }
                NvramScreen.Records -> NvramList(nvram, index) {
                    openedRecord = 1
                    openedQuery = ""
                    opened = it.name
                }
                is NvramScreen.Record -> if (database != null) NvramRecordView(nvram, database, shown.lid, openedRecord, openedQuery, lock.open) { opened = null }
                NvramScreen.Changed -> NvramChanged(nvram, database, kept, lock.open) { place ->
                    openedRecord = place.record
                    openedQuery = ""
                    opened = place.lid
                    view = NvramView.RECORDS
                }
                NvramScreen.Backup -> NvramBackup(modem, nvram, database != null)
            }
        }
    }
}

@Composable
private fun ColumnScope.NvramList(nvram: MtkNvram, index: MtkNvram.Index?, onOpen: (NvramLid) -> Unit) {
    val colors = appColors
    var query by rememberSaveable { mutableStateOf("") }
    AnimatedContent(
        when (index) {
            is MtkNvram.Index.Ready -> 2
            is MtkNvram.Index.Failed -> 1
            else -> 0
        },
        Modifier.weight(1f),
        transitionSpec = { fadeIn(tween(220, delayMillis = 40)) togetherWith fadeOut(tween(150)) },
        label = "nvram-index",
    ) { state ->
        Column(Modifier.fillMaxSize()) {
            when (state) {
                0 -> NvramNote(stringResource(R.string.nvram_loading))
                1 -> {
                    Problem(stringResource(R.string.nvram_failed, (index as? MtkNvram.Index.Failed)?.why.orEmpty()))
                    AppButton(stringResource(R.string.nvram_try_again), { nvram.load(again = true) }, Modifier.padding(horizontal = 16.dp), kind = ButtonKind.OUTLINE, height = 34.dp)
                }
                else -> {
                    val lids = (index as? MtkNvram.Index.Ready)?.database?.lids.orEmpty()
                    AppTextField(
                        query, { query = it }, stringResource(R.string.nvram_search),
                        Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 4.dp), icon = R.drawable.ic_search,
                    )
                    val shown = remember(lids, query) { filter(lids, query) }
                    val list = rememberLazyListState()
                    LazyColumn(Modifier.weight(1f).easedListHeight(list).listScrollbar(list), state = list, contentPadding = PaddingValues(bottom = LocalCapsBottom.current)) {
                        item(key = "note") { NvramNote(stringResource(R.string.nvram_note, shown.size, lids.size)) }
                        items(shown, key = { it.name }) { lid ->
                            Row(
                                easedRow().fillMaxWidth().pressable({ onOpen(lid) }, shape = RectangleShape, pressedScale = 1f).padding(horizontal = 16.dp, vertical = 7.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(lid.short, style = AppType.sm, color = colors.foreground)
                                    Text(lidLine(lid), style = AppType.xs, color = colors.mutedForeground)
                                }
                                AppIcon(R.drawable.ic_arrow_right, tint = colors.mutedForeground, size = 16.dp)
                            }
                        }
                    }
                }
            }
        }
    }
}

/** [content] once the modem's database is read; till then that it is being read, or why it could not be. */
@Composable
private fun ColumnScope.NvramIndexGate(nvram: MtkNvram, index: MtkNvram.Index?, content: @Composable ColumnScope.(MtkDatabase) -> Unit) {
    AnimatedContent(
        index as? MtkNvram.Index.Ready ?: index as? MtkNvram.Index.Failed,
        Modifier.weight(1f),
        transitionSpec = { fadeIn(tween(220, delayMillis = 40)) togetherWith fadeOut(tween(150)) },
        contentKey = { it?.javaClass },
        label = "nvram-gate",
    ) { state ->
        Column(Modifier.fillMaxSize()) {
            when (state) {
                is MtkNvram.Index.Ready -> content(state.database)
                is MtkNvram.Index.Failed -> {
                    Problem(stringResource(R.string.nvram_failed, state.why))
                    AppButton(stringResource(R.string.nvram_try_again), { nvram.load(again = true) }, Modifier.padding(horizontal = 16.dp), kind = ButtonKind.OUTLINE, height = 34.dp)
                }
                else -> NvramNote(stringResource(R.string.nvram_loading))
            }
        }
    }
}

/** By name (without NVRAM_EF_ and _LID) or by number, decimal or 0x hex. */
private fun filter(lids: List<NvramLid>, query: String): List<NvramLid> {
    val q = query.trim()
    if (q.isEmpty()) return lids
    val number = if (q.startsWith("0x", ignoreCase = true)) q.drop(2).toIntOrNull(16) else q.toIntOrNull()
    return lids.filter { it.name.contains(q, ignoreCase = true) || (number != null && it.number == number) }
}

@Composable
private fun lidLine(lid: NvramLid): String = listOfNotNull(
    "0x%04X".format(lid.number),
    if (lid.records > 1) stringResource(R.string.nvram_lid_records, lid.records) else null,
    if (lid.bits.isNotEmpty()) stringResource(R.string.nvram_lid_described) else null,
).joinToString(" · ")

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ColumnScope.NvramRecordView(nvram: MtkNvram, database: MtkDatabase, lid: NvramLid, startRecord: Int, startQuery: String, unlocked: Boolean, onBack: () -> Unit) {
    val colors = appColors
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var record by rememberSaveable(lid.name) { mutableIntStateOf(startRecord.coerceIn(1, maxOf(1, lid.records))) }
    var read by remember(lid.name) { mutableStateOf<NvramRead?>(null) }
    var asked by remember { mutableIntStateOf(0) }
    var reading by remember { mutableStateOf(false) }
    // Read when the record opens or another is picked; leaving cancels the wait.
    LaunchedEffect(lid.name, record, asked) {
        reading = true
        read = try { nvram.read(lid, record) } finally { reading = false }
    }
    val bytes = read?.takeIf { it.record == record }?.bytes
    val fields = remember(bytes) { bytes?.let { database.fields(lid, it) } }
    var bytesOpen by rememberSaveable(lid.name) { mutableStateOf(false) }
    // The search stays while another record of the same LID is picked: the same field across records.
    var query by rememberSaveable(lid.name) { mutableStateOf(startQuery) }
    val searchable = (fields?.size ?: 0) > SEARCH_FROM
    val searching = searchable && query.isNotBlank()
    val found = remember(fields, query, searching) { fields.orEmpty().withIndex().filter { (_, field) -> !searching || field.matches(query.trim()) } }

    // Changes wait here, by the field's place in the record, until written; a new reading of the record drops them.
    val writable = nvram.writable(database, lid)
    val editable = unlocked && writable && bytes != null
    val edits = remember(lid.name, record, bytes) { mutableStateMapOf<Int, Long>() }
    var openField by remember(lid.name, record, bytes) { mutableStateOf<Int?>(null) }
    var writing by remember { mutableStateOf(false) }
    var report by remember(lid.name, record) { mutableStateOf<Pair<Boolean, String>?>(null) }
    // Locking drops what was not written yet.
    LaunchedEffect(unlocked) {
        if (!unlocked) {
            edits.clear()
            openField = null
        }
    }

    fun write() {
        val before = bytes ?: return
        val shown = fields ?: return
        if (!editable || writing || edits.isEmpty()) return
        var after = before
        for ((place, value) in edits) after = shown[place].set(after, value)
        writing = true
        report = null
        scope.launch {
            val outcome = try {
                nvram.write(lid, record, before, after)
            } catch (failure: Exception) {
                if (failure is kotlinx.coroutines.CancellationException) throw failure
                MtkNvram.Written(null, failure.message ?: failure.javaClass.simpleName)
            } finally {
                writing = false
            }
            outcome.bytes?.let { read = NvramRead(lid, record, it, null) }
            report = if (outcome.failure == null) true to context.getString(R.string.nvram_written) else false to context.getString(R.string.nvram_not_written, outcome.failure)
        }
    }

    Row(Modifier.fillMaxWidth().padding(start = 4.dp, end = 8.dp, top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(40.dp).pressable(onBack, shape = CircleShape, pressedScale = 0.9f), contentAlignment = Alignment.Center) {
            AppIcon(R.drawable.ic_arrow_left, tint = colors.foreground, size = 20.dp, description = stringResource(R.string.nvram_back))
        }
        Text(lid.short, style = AppType.smMedium, color = colors.foreground, modifier = Modifier.weight(1f))
        Box(Modifier.size(40.dp).pressable({ if (!reading && !writing) asked++ }, shape = CircleShape, pressedScale = 0.9f), contentAlignment = Alignment.Center) {
            AppIcon(R.drawable.ic_refresh, tint = if (reading) colors.mutedForeground else colors.foreground, size = 18.dp, description = stringResource(R.string.nvram_read_again))
        }
    }
    // The changes waiting to be written, above the fields so they stay in reach.
    AnimatedVisibility(editable && edits.isNotEmpty(), enter = expandVertically(tween(220)) + fadeIn(tween(220)), exit = shrinkVertically(tween(200)) + fadeOut(tween(150))) {
        Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.nvram_edits, edits.size), style = AppType.xsMedium, color = colors.amber, modifier = Modifier.weight(1f))
            AppButton(stringResource(R.string.nvram_discard), { edits.clear(); openField = null }, kind = ButtonKind.OUTLINE, height = 34.dp, enabled = !writing)
            AppButton(stringResource(R.string.nvram_write), { write() }, height = 34.dp, enabled = !writing, loading = writing)
        }
    }
    AnimatedVisibility(report != null, enter = expandVertically(tween(220)) + fadeIn(tween(220)), exit = shrinkVertically(tween(200)) + fadeOut(tween(150))) {
        // Kept while it fades out; a plain holder, so keeping it recomposes nothing.
        val last = remember { arrayOfNulls<Pair<Boolean, String>>(1) }
        report?.let { last[0] = it }
        val (good, text) = last[0] ?: (true to "")
        Text(
            text, style = AppType.xs, color = if (good) colors.emerald else colors.destructive,
            modifier = Modifier.fillMaxWidth().pressable({ report = null }, shape = RectangleShape, pressedScale = 1f).padding(horizontal = 16.dp, vertical = 6.dp),
        )
    }
    AnimatedVisibility(searchable, enter = expandVertically(tween(220)) + fadeIn(tween(220)), exit = shrinkVertically(tween(200)) + fadeOut(tween(150))) {
        AppTextField(
            query, { query = it }, stringResource(R.string.nvram_field_search),
            Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 4.dp), icon = R.drawable.ic_search,
        )
    }
    val list = rememberLazyListState()
    LazyColumn(Modifier.weight(1f).easedListHeight(list).listScrollbar(list), state = list, contentPadding = PaddingValues(bottom = LocalCapsBottom.current)) {
        // While searching only the found fields and the record picker stay.
        if (!searching) {
            item(key = "about") {
                Column(easedRow()) {
                    CapsLine("LID", "0x%04X · %d".format(lid.number, lid.number))
                    if (lid.records > 1) CapsLine(stringResource(R.string.nvram_records), "${lid.records}")
                    bytes?.let { CapsLine(stringResource(R.string.nvram_size), "${it.size} B") }
                    lid.struct?.let { CapsLine("Struct", it) }
                    if (NvramGuard.lid(lid)) CapsLine(stringResource(R.string.nvram_guarded), stringResource(R.string.nvram_guarded_note))
                    // Only fields the database describes can change.
                    AnimatedVisibility(writable && !unlocked && !fields.isNullOrEmpty(), enter = expandVertically(tween(220)) + fadeIn(tween(220)), exit = shrinkVertically(tween(200)) + fadeOut(tween(150))) {
                        NvramNote(stringResource(R.string.nvram_unlock_hint))
                    }
                }
            }
        }
        if (lid.records > 1) {
            item(key = "pick") {
                FlowRow(easedRow().fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    for (k in 1..minOf(lid.records, RECORDS_OFFERED)) RecordChip("$k", k == record) { if (!writing) record = k }
                }
            }
        }
        item(key = "state") {
            val failure = read?.takeIf { it.record == record }?.failure
            AnimatedContent(
                when {
                    reading && bytes == null -> 0
                    failure != null -> 1
                    searching -> 3
                    else -> 2
                },
                easedRow(),
                transitionSpec = { fadeIn(tween(200, delayMillis = 40)) togetherWith fadeOut(tween(120)) },
                label = "nvram-read",
            ) { state ->
                when (state) {
                    0 -> NvramNote(stringResource(R.string.nvram_reading, record))
                    1 -> Problem(failure.orEmpty())
                    3 -> NvramNote(stringResource(R.string.nvram_fields_found, found.size, fields?.size ?: 0))
                    else -> if (bytes != null && fields.isNullOrEmpty()) NvramNote(stringResource(R.string.nvram_no_fields)) else Spacer(Modifier.height(4.dp))
                }
            }
        }
        // Keyed by the field's place in the whole record, so rows keep their identity as the search narrows.
        items(found, key = { "f${it.index}" }) { (place, field) ->
            val changeable = editable && nvram.changeable(field)
            FieldRow(
                field, easedRow(),
                FieldEditing(
                    changeable = changeable,
                    kept = editable && !changeable && field.bits != null,
                    pending = edits[place],
                    open = changeable && openField == place,
                    onOpen = { openField = if (openField == place) null else place },
                    onPick = { value -> if (value == field.number) edits.remove(place) else edits[place] = value },
                ),
            )
        }
        if (bytes != null && !searching) {
            item(key = "bytes") {
                Column(easedRow()) {
                    Row(
                        Modifier.fillMaxWidth().pressable({ bytesOpen = !bytesOpen }, shape = RectangleShape, pressedScale = 1f).padding(horizontal = 16.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(stringResource(R.string.nvram_bytes, bytes.size), style = AppType.smMedium, color = colors.foreground, modifier = Modifier.weight(1f))
                        val turn by animateFloatAsState(if (bytesOpen) 90f else 0f, tween(200), label = "nvram-bytes-turn")
                        AppIcon(R.drawable.ic_arrow_right, Modifier.rotate(turn), tint = colors.mutedForeground, size = 16.dp)
                    }
                    AnimatedVisibility(bytesOpen, enter = expandVertically(tween(220)) + fadeIn(tween(220)), exit = shrinkVertically(tween(200)) + fadeOut(tween(150))) {
                        SelectionContainer {
                            Text(hexLines(bytes).joinToString("\n"), style = AppType.monoXs, color = colors.foreground, modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 12.dp))
                        }
                    }
                }
            }
        }
    }
}

/** The field's name, its value's name or the database's note holds [query] (case ignored). */
private fun NvramField.matches(query: String): Boolean =
    name.contains(query, ignoreCase = true) || label.contains(query, ignoreCase = true) || note.contains(query, ignoreCase = true)

/**
 * How a field row edits: [changeable] it may change now, [kept] it never changes here (in a record that can), [pending]
 * the value waiting to be written, [open] its values shown.
 */
private class FieldEditing(
    val changeable: Boolean,
    val kept: Boolean,
    val pending: Long?,
    val open: Boolean,
    val onOpen: () -> Unit,
    val onPick: (Long) -> Unit,
)

/** The name of [value] of a bit field as the database gives it, without the number it repeats. */
private fun NvramField.labelOf(value: Long): String =
    value.takeIf { it <= Int.MAX_VALUE }?.let { bits?.labels?.get(it.toInt()) }?.removePrefix("$value:")?.trim().orEmpty()

@Composable
private fun FieldRow(field: NvramField, modifier: Modifier = Modifier, editing: FieldEditing? = null) {
    val colors = appColors
    val pending = editing?.pending
    val valueTint by animateColorAsState(if (pending != null) colors.amber else colors.foreground, tween(180), label = "nvram-field-value")
    Column(
        modifier.fillMaxWidth()
            .then(if (editing?.changeable == true) Modifier.pressable(editing.onOpen, shape = RectangleShape, pressedScale = 1f) else Modifier)
            .padding(start = 16.dp + (field.depth * 12).dp, end = 16.dp, top = 4.dp, bottom = 4.dp),
    ) {
        Row(verticalAlignment = Alignment.Top) {
            Text(field.name, style = AppType.sm, color = if (field.value == null) colors.mutedForeground else colors.foreground, modifier = Modifier.weight(1f))
            field.value?.let { value ->
                Text(if (pending != null) "$value → $pending" else value, style = AppType.smMedium, color = valueTint, modifier = Modifier.padding(start = 12.dp))
            }
        }
        val label = if (pending != null) field.labelOf(pending) else field.label
        if (label.isNotEmpty()) Text(label, style = AppType.xs, color = valueTint)
        Text(listOf("@%d · %s".format(field.offset, field.type), field.note).filter { it.isNotEmpty() }.joinToString(" · "), style = AppType.xs, color = colors.mutedForeground)
        if (editing?.kept == true) Text(stringResource(R.string.nvram_field_kept), style = AppType.xs, color = colors.mutedForeground)
        AnimatedVisibility(editing?.open == true, enter = expandVertically(tween(220)) + fadeIn(tween(220)), exit = shrinkVertically(tween(200)) + fadeOut(tween(150))) {
            val bits = field.bits
            if (bits != null && editing != null) ValueChoices(field, bits.width, pending ?: field.number ?: 0L, editing.onPick)
        }
    }
}

/**
 * The values a bit field can take: all of them when few; else its named ones and a number. Where every name is a
 * single bit (a mask of RATs or bands), each named bit is switched on its own.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ValueChoices(field: NvramField, width: Int, picked: Long, onPick: (Long) -> Unit) {
    val top = NvramBits.valueMask(width)
    val named = field.bits?.labels?.keys.orEmpty().map { it.toLong() }.filter { it in 0..top }.sorted()
    val flags = width > ALL_VALUES_BITS && named.size >= 2 && named.all { it > 0 && (it and (it - 1)) == 0L }
    val values = if (width <= ALL_VALUES_BITS) (0..top).toList() else (named + listOfNotNull(field.number, picked)).distinct().sorted()
    Column(Modifier.padding(top = 6.dp, bottom = 4.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (flags) {
                for (flag in named) RecordChip(field.labelOf(flag).ifEmpty { "$flag" }, (picked and flag) != 0L) { onPick(picked xor flag) }
            } else {
                for (value in values) {
                    val label = field.labelOf(value)
                    RecordChip(if (label.isEmpty()) "$value" else "$value · $label", value == picked) { onPick(value) }
                }
            }
        }
        if (width > ALL_VALUES_BITS) {
            var typed by remember(field.name) { mutableStateOf("") }
            val number = typed.trim().toLongOrNull()?.takeIf { it in 0..top }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                AppTextField(
                    typed, { typed = it.filter(Char::isDigit).take(top.toString().length) }, "0…$top", Modifier.weight(1f),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), textStyle = AppType.sm,
                )
                AppButton(stringResource(R.string.nvram_set), { number?.let(onPick) }, kind = ButtonKind.OUTLINE, height = 34.dp, enabled = number != null)
            }
        }
    }
}

@Composable
internal fun RecordChip(text: String, picked: Boolean, onClick: () -> Unit) {
    val colors = appColors
    val shape = RoundedCornerShape(8.dp)
    val fill by animateColorAsState(colors.primary.copy(alpha = if (picked) (if (colors.isDark) 0.18f else 0.1f) else 0f), tween(150), label = "record-fill")
    val edge by animateColorAsState(if (picked) colors.primary.copy(alpha = 0.5f) else colors.border, tween(150), label = "record-edge")
    val ink by animateColorAsState(if (picked) colors.foreground else colors.mutedForeground, tween(150), label = "record-ink")
    Box(
        Modifier.background(fill, shape).border(1.dp, edge, shape).pressable(onClick, shape = shape, pressedScale = 0.95f).padding(horizontal = 10.dp, vertical = 4.dp),
        contentAlignment = Alignment.Center,
    ) { Text(text, style = AppType.xsMedium, color = ink, maxLines = 2, overflow = TextOverflow.Ellipsis) }
}

/**
 * Records the app has written, newest first, each with the old values of the fields it changed. Putting back needs
 * the lock open; keeping a change only forgets the old values.
 */
@Composable
private fun ColumnScope.NvramChanged(nvram: MtkNvram, database: MtkDatabase?, kept: List<NvramKept>, unlocked: Boolean, onOpen: (NvramKept) -> Unit) {
    val colors = appColors
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var report by remember { mutableStateOf<Pair<Boolean, String>?>(null) }
    // Forgetting is for good, so it takes a second tap.
    var forgetting by remember { mutableStateOf<String?>(null) }

    fun putBack(list: List<NvramKept>) {
        if (busy || !unlocked) return
        busy = true
        report = null
        scope.launch {
            val failure = try {
                nvram.putBack(list)
            } catch (failure: Exception) {
                if (failure is kotlinx.coroutines.CancellationException) throw failure
                failure.message ?: failure.javaClass.simpleName
            } finally {
                busy = false
            }
            report = if (failure == null) true to context.getString(R.string.nvram_put_back_done) else false to context.getString(R.string.nvram_put_back_failed, failure)
        }
    }

    LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(bottom = LocalCapsBottom.current)) {
        item(key = "note") { NvramNote(stringResource(if (kept.isEmpty()) R.string.nvram_changed_none else R.string.nvram_changed_note)) }
        item(key = "report") {
            AnimatedVisibility(report != null, enter = expandVertically(tween(220)) + fadeIn(tween(220)), exit = shrinkVertically(tween(200)) + fadeOut(tween(150))) {
                val last = remember { arrayOfNulls<Pair<Boolean, String>>(1) }
                report?.let { last[0] = it }
                val (good, text) = last[0] ?: (true to "")
                Text(text, style = AppType.xs, color = if (good) colors.emerald else colors.destructive, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
            }
        }
        item(key = "locked") {
            AnimatedVisibility(kept.isNotEmpty() && !unlocked, enter = expandVertically(tween(220)) + fadeIn(tween(220)), exit = shrinkVertically(tween(200)) + fadeOut(tween(150))) {
                NvramNote(stringResource(R.string.nvram_put_back_locked))
            }
        }
        if (kept.size > 1) {
            item(key = "all") {
                Row(easedRow().fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp), horizontalArrangement = Arrangement.End) {
                    SmallButton(stringResource(R.string.efs_put_back_all), enabled = unlocked && !busy) { putBack(kept) }
                }
            }
        }
        items(kept, key = { it.key }) { place ->
            val asked = forgetting == place.key
            Column(
                easedRow().fillMaxWidth().pressable({ onOpen(place) }, shape = RectangleShape, pressedScale = 1f).padding(horizontal = 16.dp, vertical = 8.dp),
            ) {
                Text(place.short, style = AppType.monoSm, color = colors.foreground, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(stringResource(R.string.nvram_kept_line, place.record, efsDate(place.at / 1000)), style = AppType.xs, color = colors.mutedForeground)
                val was = remember(database, place.key, place.at) { database?.let { wasLine(it, place) }.orEmpty() }
                if (was.isNotEmpty()) Text(was, style = AppType.xs, color = colors.foreground, maxLines = 4, overflow = TextOverflow.Ellipsis)
                Row(Modifier.fillMaxWidth().padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
                    SmallButton(stringResource(if (asked) R.string.efs_forget_sure else R.string.efs_forget), enabled = !busy, danger = asked) {
                        if (!asked) {
                            forgetting = place.key
                        } else {
                            nvram.forget(listOf(place))
                            forgetting = null
                        }
                    }
                    SmallButton(stringResource(R.string.efs_put_back), enabled = unlocked && !busy) { putBack(listOf(place)) }
                }
            }
        }
        item(key = "end") { Spacer(Modifier.height(16.dp)) }
    }
}

/** The fields the app changed in [kept], with their old values: "SBP_DISABLE_UL_256QAM was 0, …". */
private fun wasLine(database: MtkDatabase, kept: NvramKept): String {
    val lid = database.lids.firstOrNull { it.name == kept.lid } ?: return ""
    val changed = database.fields(lid, kept.before).filter { it.touches(kept.mask) }
    if (changed.isEmpty()) return "${kept.changedBits} bits"
    val shown = changed.take(4).joinToString(", ") { "${it.name} was ${it.value}" }
    return if (changed.size > 4) "$shown, +${changed.size - 4}" else shown
}

@Composable
private fun ColumnScope.NvramBackup(modem: ModemMonitor, nvram: MtkNvram, ready: Boolean) {
    val colors = appColors
    val export by nvram.export.collectAsStateWithLifecycle()
    Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(bottom = LocalCapsBottom.current)) {
        PartitionBackupsSection(modem, BackupKind.MEDIATEK)
        Hairline(colors.border.copy(alpha = colors.border.alpha * 0.6f))
        Text(stringResource(R.string.nvram_export_title), style = AppType.smMedium, color = colors.foreground, modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp))
        Text(stringResource(R.string.nvram_export_note), style = AppType.xs, color = colors.mutedForeground, modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 4.dp))
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(
                when {
                    export.running -> stringResource(R.string.nvram_export_progress, export.done, export.total)
                    export.file != null -> stringResource(R.string.nvram_export_done, export.file.orEmpty(), export.failed)
                    else -> ""
                },
                style = AppType.xs, color = colors.mutedForeground, modifier = Modifier.weight(1f),
            )
            if (export.running) {
                AppButton(stringResource(R.string.nvram_export_stop), { nvram.stopExport() }, kind = ButtonKind.OUTLINE, height = 34.dp)
            } else {
                AppButton(stringResource(R.string.nvram_export), { nvram.exportAll() }, height = 34.dp, enabled = ready)
            }
        }
        // The share read so far, eased so the bar does not jump record by record.
        val share by animateFloatAsState(if (export.total > 0) export.done.toFloat() / export.total else 0f, tween(250), label = "nvram-export")
        AnimatedVisibility(export.running, enter = expandVertically(tween(200)) + fadeIn(tween(200)), exit = shrinkVertically(tween(200)) + fadeOut(tween(150))) {
            Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp).height(3.dp).background(colors.border, RoundedCornerShape(2.dp))) {
                Box(Modifier.fillMaxWidth(share).height(3.dp).background(colors.primary, RoundedCornerShape(2.dp)))
            }
        }
        export.error?.let { Problem(stringResource(R.string.modem_forcing_failed, it)) }
        Spacer(Modifier.height(16.dp))
    }
}

@Composable
internal fun NvramNote(text: String) {
    Text(text, style = AppType.xs, color = appColors.mutedForeground, modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
}
