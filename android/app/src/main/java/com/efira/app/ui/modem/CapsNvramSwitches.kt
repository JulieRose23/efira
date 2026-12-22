package com.efira.app.ui.modem

import android.content.Context
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.efira.app.R
import com.efira.app.modem.mtk.MtkDatabase
import com.efira.app.modem.mtk.MtkNvram
import com.efira.app.modem.mtk.NvramKept
import com.efira.app.modem.mtk.NvramRead
import com.efira.app.modem.mtk.NvramSwitches
import com.efira.app.ui.components.AppButton
import com.efira.app.ui.components.AppIcon
import com.efira.app.ui.components.ButtonKind
import com.efira.app.ui.components.easedListHeight
import com.efira.app.ui.components.easedRow
import com.efira.app.ui.components.pressable
import com.efira.app.ui.theme.AppType
import com.efira.app.ui.theme.appColors
import kotlinx.coroutines.launch

/**
 * The known switches of the modem's own settings (NvramSwitches), read from the picked record of each LID that holds
 * them and written as Records writes: changes wait until written, under the same lock, and the old values go to
 * Changed. [onOpen] shows a switch's field in its record.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ColumnScope.NvramSwitchesView(nvram: MtkNvram, database: MtkDatabase, kept: List<NvramKept>, unlocked: Boolean, onOpen: (NvramSwitches.Found, Int) -> Unit) {
    val colors = appColors
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val found = remember(database) { NvramSwitches.found(database) }
    val lids = remember(found) { found.map { it.lid }.distinctBy { it.name } }
    val records = lids.maxOfOrNull { it.records } ?: 1
    var record by rememberSaveable { mutableIntStateOf(1) }
    // The records as last read, by LID; another record starts empty and reads anew.
    val reads = remember(record) { mutableStateMapOf<String, NvramRead>() }
    var reading by remember { mutableStateOf(false) }
    // Changes wait here, by field, until written.
    val edits = remember(record) { mutableStateMapOf<String, Long>() }
    var openRow by remember(record) { mutableStateOf<String?>(null) }
    var writing by remember { mutableStateOf(false) }
    var report by remember(record) { mutableStateOf<Pair<Boolean, String>?>(null) }
    // Read when the view opens or another record is picked.
    LaunchedEffect(record, lids) {
        reading = true
        try {
            for (lid in lids) reads[lid.name] = nvram.read(lid, record.coerceAtMost(lid.records))
        } finally {
            reading = false
        }
    }
    // Locking drops what was not written yet.
    LaunchedEffect(unlocked) {
        if (!unlocked) {
            edits.clear()
            openRow = null
        }
    }
    val writable = lids.any { nvram.writable(database, it) }
    val editable = unlocked && writable

    fun write() {
        if (!editable || writing || edits.isEmpty()) return
        writing = true
        report = null
        scope.launch {
            var failure: String? = null
            try {
                for (lid in lids) {
                    val mine = found.filter { it.lid.name == lid.name && it.switch.field in edits }
                    if (mine.isEmpty()) continue
                    val number = record.coerceAtMost(lid.records)
                    val before = reads[lid.name]?.bytes
                    if (before == null) {
                        failure = reads[lid.name]?.failure ?: "${lid.short} was not read"
                        break
                    }
                    var after: ByteArray = before
                    for (place in mine) after = place.set(after, edits.getValue(place.switch.field))
                    val outcome = nvram.write(lid, number, before, after)
                    outcome.bytes?.let { reads[lid.name] = NvramRead(lid, number, it, null) }
                    if (outcome.failure != null) {
                        failure = outcome.failure
                        break
                    }
                }
            } catch (problem: Exception) {
                if (problem is kotlinx.coroutines.CancellationException) throw problem
                failure = problem.message ?: problem.javaClass.simpleName
            } finally {
                writing = false
            }
            // What reads back as asked is done; the rest stays waiting.
            for (place in found) {
                val wanted = edits[place.switch.field] ?: continue
                if (reads[place.lid.name]?.bytes?.let(place::value) == wanted) edits.remove(place.switch.field)
            }
            if (edits.isEmpty()) openRow = null
            report = if (failure == null) true to context.getString(R.string.nvram_written) else false to context.getString(R.string.nvram_not_written, failure)
        }
    }

    // The changes waiting to be written stay in reach above the list.
    AnimatedVisibility(editable && edits.isNotEmpty(), enter = expandVertically(tween(220)) + fadeIn(tween(220)), exit = shrinkVertically(tween(200)) + fadeOut(tween(150))) {
        Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 6.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.nvram_edits, edits.size), style = AppType.xsMedium, color = colors.amber, modifier = Modifier.weight(1f))
            AppButton(stringResource(R.string.nvram_discard), { edits.clear(); openRow = null }, kind = ButtonKind.OUTLINE, height = 34.dp, enabled = !writing)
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
    val list = rememberLazyListState()
    LazyColumn(Modifier.weight(1f).easedListHeight(list).listScrollbar(list), state = list, contentPadding = PaddingValues(bottom = LocalCapsBottom.current)) {
        item(key = "note") { NvramNote(stringResource(if (found.isEmpty()) R.string.nvram_sw_none else if (records > 1) R.string.nvram_sw_note else R.string.nvram_sw_note_one)) }
        item(key = "hint") {
            AnimatedVisibility(found.isNotEmpty() && writable && !unlocked, enter = expandVertically(tween(220)) + fadeIn(tween(220)), exit = shrinkVertically(tween(200)) + fadeOut(tween(150))) {
                NvramNote(stringResource(R.string.nvram_sw_unlock_hint))
            }
        }
        if (found.isNotEmpty() && records > 1) {
            item(key = "pick") {
                FlowRow(easedRow().fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    for (k in 1..records) RecordChip("$k", k == record) { if (!writing) record = k }
                }
            }
        }
        item(key = "state") {
            val failure = reads.values.firstNotNullOfOrNull { it.failure }
            AnimatedVisibility(failure != null || (reading && reads.isEmpty()), enter = expandVertically(tween(220)) + fadeIn(tween(220)), exit = shrinkVertically(tween(200)) + fadeOut(tween(150))) {
                if (failure != null) Problem(failure) else NvramNote(stringResource(R.string.nvram_reading, record))
            }
        }
        for ((group, places) in found.groupBy { it.switch.group }) {
            item(key = "g-${group.name}") {
                Column(easedRow()) {
                    CapsHeading(stringResource(group.title))
                    if (group.note != 0) Text(stringResource(group.note), style = AppType.xs, color = colors.mutedForeground, modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 4.dp))
                }
            }
            items(places, key = { it.switch.field }) { place ->
                val number = record.coerceAtMost(place.lid.records)
                val value = reads[place.lid.name]?.bytes?.let(place::value)
                val change = kept.firstOrNull { it.key == "${place.lid.name}.$number" }?.takeIf(place::touched)
                SwitchRow(
                    place, value, change?.let { place.value(it.before) }, edits[place.switch.field],
                    changeable = editable && value != null && nvram.writable(database, place.lid),
                    open = openRow == place.switch.field,
                    onOpen = { openRow = if (openRow == place.switch.field) null else place.switch.field },
                    onPick = { picked -> if (picked == value) edits.remove(place.switch.field) else edits[place.switch.field] = picked },
                    onRecord = { onOpen(place, number) },
                    modifier = easedRow(),
                )
            }
        }
        item(key = "end") { Spacer(Modifier.height(16.dp)) }
    }
}

/** A switch's value as the list names it: on or off, a count, its own name or the database's. */
internal fun switchState(context: Context, place: NvramSwitches.Found, value: Long): String = when (val kind = place.switch.kind) {
    is NvramSwitches.Kind.Toggle -> when (value) {
        kind.on -> context.getString(R.string.nvram_sw_on)
        kind.off -> context.getString(R.string.nvram_sw_off)
        else -> "$value"
    }
    is NvramSwitches.Kind.Count -> "$value"
    is NvramSwitches.Kind.Choice -> kind.names[value]?.let(context::getString)
        ?: value.takeIf { !kind.numbers && it <= Int.MAX_VALUE }?.let { place.bits.labels[it.toInt()] }?.let(NvramSwitches::cleanLabel)?.ifEmpty { null }
        ?: "$value"
    is NvramSwitches.Kind.Flags -> {
        val known = kind.names.fold(0L) { all, (bit, _) -> all or bit }
        val set = kind.names.filter { (bit, _) -> value and bit != 0L }
        when {
            value and known.inv() != 0L -> "$value"
            set.isEmpty() -> context.getString(R.string.nvram_sw_flags_none)
            else -> set.joinToString(" · ") { context.getString(it.second) }
        }
    }
}

/**
 * One switch: its name, value and what it does, the field it is in, and the value before the app changed it ([was]).
 * Opened while [changeable], it offers its values; [pending] waits to be written.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SwitchRow(
    place: NvramSwitches.Found,
    value: Long?,
    was: Long?,
    pending: Long?,
    changeable: Boolean,
    open: Boolean,
    onOpen: () -> Unit,
    onPick: (Long) -> Unit,
    onRecord: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = appColors
    val context = LocalContext.current
    val switch = place.switch
    val tint by animateColorAsState(if (pending != null) colors.amber else colors.foreground, tween(180), label = "nvram-switch-value")
    Column(
        modifier.fillMaxWidth()
            .then(if (changeable) Modifier.pressable(onOpen, shape = RectangleShape, pressedScale = 1f) else Modifier)
            .padding(horizontal = 16.dp, vertical = 6.dp),
    ) {
        Row(verticalAlignment = Alignment.Top) {
            Text(switch.name ?: stringResource(switch.title), style = AppType.sm, color = colors.foreground, modifier = Modifier.weight(1f))
            val now = value?.let { switchState(context, place, it) } ?: "–"
            Text(
                if (pending != null && value != null) "$now → ${switchState(context, place, pending)}" else now,
                style = AppType.smMedium, color = if (value == null) colors.mutedForeground else tint, textAlign = TextAlign.End,
                maxLines = 3, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(start = 12.dp).widthIn(max = 200.dp),
            )
        }
        if (switch.about != 0) Text(stringResource(switch.about), style = AppType.xs, color = colors.mutedForeground)
        Text(
            listOfNotNull(switch.field, was?.let { stringResource(R.string.nvram_sw_was, switchState(context, place, it)) }).joinToString(" · "),
            style = AppType.monoXs, color = colors.mutedForeground,
        )
        AnimatedVisibility(open && changeable, enter = expandVertically(tween(220)) + fadeIn(tween(220)), exit = shrinkVertically(tween(200)) + fadeOut(tween(150))) {
            val picked = pending ?: value ?: 0L
            Column(Modifier.padding(top = 6.dp, bottom = 2.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    when (val kind = switch.kind) {
                        is NvramSwitches.Kind.Flags -> for ((bit, name) in kind.names) RecordChip(context.getString(name), picked and bit != 0L) { onPick(picked xor bit) }
                        else -> for (choice in place.choices(value)) RecordChip(switchState(context, place, choice), choice == picked) { onPick(choice) }
                    }
                }
                Row(
                    Modifier.pressable(onRecord, shape = RoundedCornerShape(8.dp), pressedScale = 0.96f).padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(stringResource(R.string.nvram_sw_in_record), style = AppType.xsMedium, color = colors.primary)
                    AppIcon(R.drawable.ic_arrow_right, tint = colors.primary, size = 14.dp)
                }
            }
        }
    }
}
