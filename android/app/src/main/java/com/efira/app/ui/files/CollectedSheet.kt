package com.efira.app.ui.files

import android.content.Context
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.efira.app.R
import com.efira.app.core.CellFileParser
import com.efira.app.core.CellFiles
import com.efira.app.core.CellKey
import com.efira.app.core.CellTech
import com.efira.app.core.CollectedCell
import com.efira.app.core.CollectedCells
import com.efira.app.core.FileSite
import com.efira.app.core.SiteNetwork
import com.efira.app.modem.CollectedOnSite
import com.efira.app.modem.FileCellIndex
import com.efira.app.modem.log.LogStore
import com.efira.app.modem.log.LogSweep
import com.efira.app.ui.components.AppIcon
import com.efira.app.ui.components.GlassModalSheet
import com.efira.app.ui.components.easedListHeight
import com.efira.app.ui.components.easedRow
import com.efira.app.ui.components.pressable
import com.efira.app.ui.modem.TrackCsv
import com.efira.app.ui.settings.BtnKind
import com.efira.app.ui.settings.SetButton
import com.efira.app.ui.theme.AppType
import com.efira.app.ui.theme.appColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * What the phone itself was on and the files lack ([CellFiles.collected]): the cells, a way to their sites, the list as a
 * file. [onOpen] opens a cell's site on the map, or the way to put it there; [sweep] goes through the saved logs.
 */
@Composable
internal fun CollectedSheet(open: Boolean, files: CellFiles, sweep: LogSweep, onOpen: (CollectedCell) -> Unit, onDismiss: () -> Unit) {
    val found by files.collected.collectAsStateWithLifecycle()
    val index by files.index.collectAsStateWithLifecycle()
    // Kept as it was while the sheet slides away.
    var shown by remember { mutableStateOf(found) }
    if (open) shown = found
    GlassModalSheet(open, onDismiss) {
        val onSites = remember(index) { index.collected.associateBy { it.cell.key } }
        val places = remember(shown, onSites) { CollectedPlace.of(shown.values, onSites) }
        Column(Modifier.padding(start = 16.dp, end = 16.dp, top = 6.dp, bottom = 8.dp)) {
            Text(stringResource(R.string.files_collected), style = AppType.lg, color = appColors.foreground)
            Text(collectedSummary(shown, onSites), style = AppType.sm, color = appColors.mutedForeground, modifier = Modifier.padding(top = 2.dp))
        }
        // The last rows fold away together once there are none: all merged.
        val last = remember { arrayOf(places) }
        if (places.isNotEmpty()) last[0] = places
        AnimatedVisibility(
            places.isNotEmpty(), Modifier.weight(1f, fill = false),
            enter = expandVertically(tween(FOLD_MS)) + fadeIn(tween(FOLD_MS)), exit = shrinkVertically(tween(FOLD_MS)) + fadeOut(tween(FOLD_MS)),
        ) {
            val list = rememberLazyListState()
            LazyColumn(Modifier.easedListHeight(list), state = list) {
                items(last[0], key = { it.key }) { place ->
                    Box(easedRow()) {
                        PlaceRow(place, onSites, { files.forget(place.cells.mapTo(HashSet()) { it.key }) }) {
                            if (place.on?.fileId == FileCellIndex.OWN) files.setCollectedShown(true)
                            onOpen(place.cells.first())
                        }
                    }
                }
            }
        }
        val merging = remember(index) { files.mergeable(index) }
        val logs by produceState(emptyList<LogStore.Entry>(), open) { if (open) value = sweep.saved() }
        val swept by sweep.state.collectAsStateWithLifecycle()
        val collecting by sweep.allowed.collectAsStateWithLifecycle()
        // What it was about last, for the way out.
        val lastSwept = remember { arrayOf(swept) }
        if (swept != null) lastSwept[0] = swept
        AnimatedContent(swept != null, transitionSpec = { fadeIn(tween(200)) togetherWith fadeOut(tween(120)) using SizeTransform(clip = false) }, label = "collected logs") { going ->
            if (going) lastSwept[0]?.let { SweepPart(it, sweep::stop) }
            else Column {
                CollectedButtons(files, shown.isNotEmpty(), merging, shown.values.count { !it.exact }, onDismiss)
                AnimatedVisibility(
                    collecting && logs.isNotEmpty(),
                    enter = expandVertically(tween(FOLD_MS)) + fadeIn(tween(FOLD_MS)), exit = shrinkVertically(tween(FOLD_MS)) + fadeOut(tween(FOLD_MS)),
                ) {
                    SetButton(
                        stringResource(R.string.files_from_logs, logs.size), { sweep.start(logs) }, Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 12.dp), icon = R.drawable.ic_folder,
                    )
                }
            }
        }
    }
}

private const val FOLD_MS = 240

/** How far the pass over the saved logs is, and what has come of it. */
@Composable
private fun SweepPart(state: LogSweep.State, onStop: () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (state.running) ProgressPart(stringResource(R.string.files_from_logs_at, state.at + 1, state.logs.size), Modifier.padding(vertical = 8.dp)) { (state.at + state.share) / state.logs.size }
        else Text(
            listOfNotNull(
                stringResource(R.string.files_from_logs_done, state.logs.size), if (state.cells > 0) stringResource(R.string.modem_log_collected, state.cells) else stringResource(R.string.modem_log_collected_none),
                if (state.failed > 0) stringResource(R.string.files_from_logs_failed, state.failed) else null,
            ).joinToString(" "),
            style = AppType.sm, color = appColors.foreground,
        )
        SetButton(stringResource(if (state.running) R.string.files_from_logs_stop else R.string.files_merge_close), onStop, Modifier.fillMaxWidth())
    }
}

/** What the sheet's foot is for now. */
private sealed interface Foot {
    object Buttons : Foot
    object AskClear : Foot

    /** [files] as they were asked about. */
    class AskMerge(val files: Map<CellFiles.Entry, List<CollectedOnSite>>) : Foot
    class Merging : Foot {
        var share by mutableFloatStateOf(0f)
    }
    class Merged(val files: List<CellFiles.Merged>) : Foot
}

/** [merging]: the files the cells can be written into; [unsure]: how many cannot, as their sites' places are not certain. */
@Composable
private fun CollectedButtons(files: CellFiles, any: Boolean, merging: Map<CellFiles.Entry, List<CollectedOnSite>>, unsure: Int, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var foot by remember { mutableStateOf<Foot>(Foot.Buttons) }
    val saveCopy = rememberSaveCopy(files)
    fun merge() {
        val running = Foot.Merging()
        foot = running
        scope.launch {
            foot = try {
                Foot.Merged(files.merge { running.share = it })
            } catch (failure: IOException) {
                Toast.makeText(context, context.getString(R.string.files_merge_failed, failure.message.orEmpty()), Toast.LENGTH_LONG).show()
                Foot.Buttons
            }
        }
    }
    AnimatedContent(foot, transitionSpec = { fadeIn(tween(200)) togetherWith fadeOut(tween(120)) using SizeTransform(clip = false) }, label = "collected foot") { now ->
        Column(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            when (now) {
                Foot.Buttons -> if (any) {
                    if (merging.isNotEmpty()) SetButton(
                        merging.keys.singleOrNull()?.let { stringResource(R.string.files_merge, it.name) } ?: stringResource(R.string.files_merge_several, merging.size),
                        { foot = Foot.AskMerge(merging) }, Modifier.fillMaxWidth(), kind = BtnKind.PRIMARY,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        SetButton(stringResource(R.string.files_collected_share), { scope.launch { share(context, files) } }, Modifier.weight(1f), icon = R.drawable.ic_share)
                        SetButton(stringResource(R.string.files_collected_clear), { foot = Foot.AskClear }, Modifier.weight(1f), kind = BtnKind.DESTRUCTIVE_GHOST)
                    }
                }
                Foot.AskClear -> {
                    Text(stringResource(R.string.files_collected_clear_confirm), style = AppType.sm, color = appColors.foreground)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        SetButton(stringResource(R.string.file_cancel), { foot = Foot.Buttons }, Modifier.weight(1f))
                        SetButton(
                            stringResource(R.string.files_collected_clear),
                            {
                                onDismiss()
                                files.forget()
                            },
                            Modifier.weight(1f), kind = BtnKind.DESTRUCTIVE_GHOST,
                        )
                    }
                }
                is Foot.AskMerge -> {
                    for ((file, cells) in now.files) Text(
                        "${file.name}: " + rowsText(cells.count { it.was != null }, cells.count { it.was == null }, R.string.files_merge_changes, R.string.files_merge_adds),
                        style = AppType.sm, color = appColors.foreground,
                    )
                    if (unsure > 0) Text(stringResource(R.string.files_merge_unsure, unsure), style = AppType.sm, color = appColors.foreground)
                    Text(stringResource(R.string.files_merge_note), style = AppType.xs, color = appColors.mutedForeground)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        SetButton(stringResource(R.string.file_cancel), { foot = Foot.Buttons }, Modifier.weight(1f))
                        SetButton(stringResource(R.string.files_merge_do), ::merge, Modifier.weight(1f), kind = BtnKind.PRIMARY)
                    }
                }
                is Foot.Merging -> ProgressPart(stringResource(R.string.files_merging), Modifier.padding(vertical = 8.dp)) { now.share }
                is Foot.Merged -> {
                    for (done in now.files) Text(
                        "${done.file.name}: " + rowsText(done.changed, done.added, R.string.files_merge_changed, R.string.files_merge_added) + if (done.read) "" else " " + stringResource(R.string.files_merge_later),
                        style = AppType.sm, color = appColors.foreground,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        now.files.singleOrNull()?.let { done -> SetButton(stringResource(R.string.file_save_copy), { saveCopy(done.file) }, Modifier.weight(1f), icon = R.drawable.ic_download) }
                        SetButton(
                            stringResource(R.string.files_merge_close),
                            {
                                foot = Foot.Buttons
                                if (files.collected.value.isEmpty()) onDismiss()
                            },
                            Modifier.weight(1f),
                        )
                    }
                }
            }
        }
    }
}

/** "2 rows change, 3 are added", by the strings for each; of one that is none, the other alone. */
@Composable
private fun rowsText(changed: Int, added: Int, change: Int, add: Int): String =
    listOfNotNull(if (changed > 0) stringResource(change, changed) else null, if (added > 0) stringResource(add, added) else null).joinToString(", ") + "."

/** Saves the app's copy of a file where the person chooses. */
@Composable
internal fun rememberSaveCopy(files: CellFiles): (CellFiles.Entry) -> Unit {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var saving by remember { mutableStateOf<CellFiles.Entry?>(null) }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/csv")) { uri ->
        val entry = saving
        saving = null
        if (uri == null || entry == null) return@rememberLauncherForActivityResult
        scope.launch {
            val saved = runCatching { files.saveCopy(entry, uri) }
            val text = saved.exceptionOrNull()?.let { context.getString(R.string.modem_map_export_failed, it.message.orEmpty()) } ?: context.getString(R.string.file_saved)
            Toast.makeText(context, text, Toast.LENGTH_SHORT).show()
        }
    }
    return { entry ->
        saving = entry
        pick.launch(entry.name)
    }
}

private suspend fun share(context: Context, files: CellFiles) {
    val file = withContext(Dispatchers.IO) { runCatching { TrackCsv.save(context, "efira-collected-${LocalDate.now()}.csv") { files.writeCollected(it) } } }
    file.onSuccess { TrackCsv.share(context, it) }
        .onFailure { Toast.makeText(context, context.getString(R.string.modem_map_export_failed, it.message.orEmpty()), Toast.LENGTH_LONG).show() }
}

/** "8 new · 3 changed · sites without a place: 2". */
@Composable
internal fun collectedSummary(found: Map<CellKey, CollectedCell>, onSites: Map<CellKey, CollectedOnSite>): String {
    val changed = found.keys.count { onSites[it]?.was != null }
    val fresh = found.size - changed
    return listOfNotNull(
        if (fresh > 0) stringResource(R.string.files_collected_new, fresh) else null,
        if (changed > 0) stringResource(R.string.files_collected_changed, changed) else null,
        found.values.filter { !it.placed }.distinctBy { it.nodeKey }.size.takeIf { it > 0 }?.let { stringResource(R.string.files_collected_unplaced, it) },
    ).joinToString(" · ").ifEmpty { stringResource(R.string.files_collected_none) }
}

/** The collected [cells] of one site; [on] is where the first of them stands, null for nowhere yet. */
internal class CollectedPlace private constructor(val key: String, val cells: List<CollectedCell>, val on: CollectedOnSite?) {
    val last: LocalDate = cells.maxOf { it.last }

    companion object {
        /** The last seen first. */
        fun of(cells: Collection<CollectedCell>, onSites: Map<CellKey, CollectedOnSite>): List<CollectedPlace> = cells
            .groupBy { cell -> onSites[cell.key]?.takeIf { it.fileId != FileCellIndex.OWN }?.let { "${it.fileId}:${it.siteIndex}" } ?: cell.nodeKey.toString() }
            .map { (key, own) -> own.sortedWith(compareBy({ it.tech }, { it.node }, { it.cell })).let { CollectedPlace(key, it, it.firstNotNullOfOrNull { cell -> onSites[cell.key] }) } }
            .sortedWith(compareByDescending<CollectedPlace> { it.last }.thenBy { it.cells.first().site }.thenBy { it.key })
    }
}

@Composable
private fun PlaceRow(place: CollectedPlace, onSites: Map<CellKey, CollectedOnSite>, onForget: () -> Unit, onOpen: () -> Unit) {
    val colors = appColors
    val first = place.cells.first()
    val site = place.on?.site
    Row(
        Modifier.fillMaxWidth().padding(start = 8.dp, end = 6.dp)
            .pressable(onOpen, shape = RoundedCornerShape(8.dp), pressedScale = 0.99f)
            .padding(start = 8.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        val network = remember(first.key.network, first.operator) { SiteNetwork(first.key.network / 1000, first.key.network % 1000, first.operator) }
        Box(Modifier.align(Alignment.Top).padding(top = 3.dp)) { FileMark(site?.network ?: network, hollow = false, size = 15.dp, pale = site?.pale ?: true) }
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(site?.name ?: first.site, style = AppType.smSemibold, color = colors.foreground, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                val where = if (site == null) stringResource(R.string.files_collected_nowhere) else if (site.approximate) stringResource(R.string.files_collected_about, site.accuracyM) else null
                where?.let { Text(it, style = AppType.xs.copy(fontFeatureSettings = "tnum"), color = colors.mutedForeground, maxLines = 1) }
            }
            for (cell in place.cells) Text(
                cellText(cell, onSites[cell.key]), style = AppType.xs.copy(fontFeatureSettings = "tnum"), color = colors.mutedForeground, maxLines = 2, overflow = TextOverflow.Ellipsis,
            )
        }
        Text(dayText(place.last), style = AppType.xs.copy(fontFeatureSettings = "tnum"), color = colors.mutedForeground, maxLines = 1, modifier = Modifier.align(Alignment.Top).padding(top = 3.dp))
        Box(Modifier.align(Alignment.Top).size(width = 32.dp, height = 28.dp).pressable(onForget, shape = CircleShape, pressedScale = 0.9f), contentAlignment = Alignment.Center) {
            AppIcon(R.drawable.ic_close, tint = colors.mutedForeground, size = 15.dp, description = stringResource(R.string.files_collected_forget))
        }
    }
}

/** "5G · n28 · 5 · PCI 585 → 711": the cell within its gNB; of a new one, what it has. */
@Composable
private fun cellText(cell: CollectedCell, on: CollectedOnSite?): AnnotatedString {
    val fresh = stringResource(R.string.files_collected_fresh)
    val number = stringResource(R.string.files_collected_cell, cell.cell.toString())
    val ink = appColors.foreground
    return buildAnnotatedString {
        append(listOfNotNull(cell.tech.generation, CellFileParser.bandOf(cell.tech, cell.channel), number).joinToString(" · "))
        append(" · ")
        withStyle(SpanStyle(color = ink, fontWeight = FontWeight(500))) {
            append(if (on?.was == null) "$fresh, PCI ${cell.code}" else changes(on).joinToString(" · ") { (name, was, now) -> "$name $was → $now" })
        }
    }
}

/** What has changed of a cell the files have: the field, the files' value of it («–» for none) and the one of now. */
internal fun changes(on: CollectedOnSite): List<Triple<String, String, String>> {
    val was = on.was ?: return emptyList()
    val cell = on.cell
    fun Int.shown() = if (this >= 0) toString() else "–"
    return buildList {
        if (was.code != cell.code) add(Triple("PCI", was.code.shown(), cell.code.shown()))
        if (!CollectedCells.sameCarrier(cell.tech, was.channel, cell.channel)) add(Triple(if (cell.tech == CellTech.NR) "ARFCN" else "EARFCN", was.channel.shown(), cell.channel.shown()))
        if (cell.area >= 0 && was.area != cell.area) add(Triple("TAC", was.area.shown(), cell.area.shown()))
    }
}

/** "16 Dec". */
internal fun dayText(day: LocalDate): String = day.format(DateTimeFormatter.ofPattern("d MMM", Locale.getDefault()))
