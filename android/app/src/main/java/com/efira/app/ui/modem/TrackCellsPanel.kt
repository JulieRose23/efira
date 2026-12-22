package com.efira.app.ui.modem

import androidx.compose.animation.core.tween
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.efira.app.R
import com.efira.app.core.Operator
import com.efira.app.core.PciFormat
import com.efira.app.map.ModemTrack
import com.efira.app.map.ServedCell
import com.efira.app.modem.ResolvedCell
import com.efira.app.modem.SearchWords
import com.efira.app.ui.components.GlassBox
import com.efira.app.ui.components.easedListHeight
import com.efira.app.ui.components.easedRow
import com.efira.app.ui.components.pressable
import com.efira.app.ui.theme.AppType
import com.efira.app.ui.theme.appColors

/** A station served during the test: the site from a cell file, else the cells' eNB or gNB. */
internal class ServedStation(
    val key: String,
    val title: String,
    val operator: Operator?,
    val lat: Double?,
    val lon: Double?,
    val cells: List<ServedCell>,
) {
    val servedMs: Long = cells.sumOf { it.servedMs }
    val lastAt: Long = cells.maxOf { it.lastAt }
}

/**
 * Groups the track's [served] cells by station, latest first; [cells] resolves each as it was when it first served. A
 * 2G or 3G cell no file names has no eNB or gNB, so it forms its own station ("UMTS 345 / 12345", "GSM 23456").
 */
internal fun servedStations(served: List<ServedCell>, cells: Map<Long, ResolvedCell>, nci: NciShow, ids: IdFormats): List<ServedStation> {
    val groups = LinkedHashMap<String, MutableList<ServedCell>>()
    for (cell in served) groups.getOrPut(stationKey(cell.id, cells[cell.id], nci)) { ArrayList() }.add(cell)
    return groups.map { (key, list) ->
        val file = list.firstNotNullOfOrNull { cells[it.id]?.file }
        val any = list.firstNotNullOfOrNull { cells[it.id] }
        ServedStation(
            key = key,
            title = when {
                file != null -> file.site.name
                else -> any?.cell?.let { radio ->
                    radio.enb?.let { "eNB $it" }
                        ?: gnbOf(radio, nci)?.let { "gNB ${nci.number(it)}" }
                        ?: radio.cellId?.takeIf { radio.rat == com.efira.app.modem.Rat.GSM || radio.rat == com.efira.app.modem.Rat.WCDMA }
                            ?.let { "${radio.rat.label} ${ids.cell(radio.rat, it)}" }
                } ?: cellIdentity(list.first().id, null, nci, ids)
            },
            operator = file?.site?.operator,
            lat = file?.site?.lat,
            lon = file?.site?.lon,
            cells = list.sortedByDescending { it.lastAt },
        )
    }.sortedByDescending { it.lastAt }
}

/** Station key: the file's site, else the eNB or gNB, else the cell itself. */
private fun stationKey(id: Long, cell: ResolvedCell?, nci: NciShow): String {
    cell?.file?.let { return "file:${it.fileId}:${it.siteIndex}" }
    val radio = cell?.cell
    radio?.enb?.let { return "enb:$it" }
    if (radio != null) gnbOf(radio, nci)?.let { return "gnb:${radio.mcc}-${radio.mnc}:$it" }
    return "cell:$id"
}

/** An NR cell's gNB: the NCI split at the network's gNB ID length (the learned one, as in the serving panel). */
private fun gnbOf(radio: com.efira.app.modem.RadioCell, nci: NciShow): Long? {
    if (radio.rat != com.efira.app.modem.Rat.NR) return null
    val id = radio.cellId ?: return null
    return com.efira.app.modem.NciSplit.gnb(id, nci.bits(radio.mcc, radio.mnc))
}

/**
 * Stations and cells served during the whole test (the recording session or the opened log). [onCell] holds the page
 * at the cell's first serving moment; [onStation] moves the map to the station; [onExport] shares the track as CSV,
 * a spinner in its place while [exporting].
 */
@Composable
internal fun TrackCellsPanel(
    track: com.efira.app.map.ModemTrackView,
    cells: Map<Long, ResolvedCell>,
    current: Long?,
    onCell: (ServedCell) -> Unit,
    onStation: (ServedStation) -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    onExport: (() -> Unit)? = null,
    exporting: Boolean = false,
) {
    val colors = appColors
    val served = track.served
    val nci = LocalNciShow.current
    val ids = LocalIdFormats.current
    val pci = LocalPciFormat.current
    val all = remember(served, cells, nci, ids) { servedStations(served, cells, nci, ids) }
    var searching by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
    var query by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf("") }
    val stations = remember(all, query, cells, pci) { findStations(all, query.trim(), cells, nci, ids, pci) }
    val focus = remember { androidx.compose.ui.focus.FocusRequester() }
    val focusManager = androidx.compose.ui.platform.LocalFocusManager.current
    val list = androidx.compose.foundation.lazy.rememberLazyListState()
    // Found rows are shown from the top: the list would otherwise keep its place by the first row's key.
    val find = { text: String ->
        if (text != query) list.requestScrollToItem(0)
        query = text
    }
    val search = { open: Boolean ->
        searching = open
        if (!open) {
            focusManager.clearFocus()
            find("")
        }
    }
    androidx.activity.compose.BackHandler { if (searching) search(false) else onClose() }
    GlassBox(colors.glassPanel, RoundedCornerShape(16.dp), modifier, shadow = 8.dp, cached = true) {
        Column(Modifier.fillMaxWidth()) {
            Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp, top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                val title = stringResource(R.string.modem_map_served_title)
                val handovers = track.stats.handovers
                val summary = trackLength(track) + " · " + pluralStringResource(R.plurals.modem_map_handover_count, handovers, handovers)
                val shownCells = stations.sumOf { it.cells.size }
                val allCells = all.sumOf { it.cells.size }
                val counted = if (served.isEmpty()) null else pluralStringResource(R.plurals.map_stations_count, stations.size, stations.size.toString()) +
                    " · " + pluralStringResource(R.plurals.station_cells_count, shownCells, shownCells)
                // Measured with all stations, so the place doesn't change while a search narrows them.
                val widest = if (served.isEmpty()) null else pluralStringResource(R.plurals.map_stations_count, all.size, all.size.toString()) +
                    " · " + pluralStringResource(R.plurals.station_cells_count, allCells, allCells)
                val measurer = androidx.compose.ui.text.rememberTextMeasurer()
                val gap = with(androidx.compose.ui.platform.LocalDensity.current) { COUNTS_GAP.roundToPx() }
                androidx.compose.foundation.layout.BoxWithConstraints(Modifier.weight(1f)) {
                    // The counts go beside the title while both fit on its line, else under the summary (narrow phones).
                    val beside = widest == null || remember(title, widest, constraints.maxWidth) {
                        measurer.measure(title, AppType.smSemibold, maxLines = 1).size.width +
                            measurer.measure(widest, AppType.xs, maxLines = 1).size.width + gap <= constraints.maxWidth
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(title, style = AppType.smSemibold, color = colors.foreground, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(summary, style = AppType.xs, color = colors.mutedForeground, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            if (counted != null && !beside) {
                                Counts(counted, Alignment.CenterStart)
                            }
                        }
                        if (counted != null && beside) {
                            Counts(counted, Alignment.CenterEnd, Modifier.padding(end = 6.dp))
                        }
                    }
                }
                if (served.isNotEmpty()) {
                    if (onExport != null) {
                        androidx.compose.animation.Crossfade(exporting, animationSpec = tween(200), label = "track-export") { busy ->
                            if (busy) {
                                Box(Modifier.size(40.dp), contentAlignment = Alignment.Center) {
                                    androidx.compose.material3.CircularProgressIndicator(Modifier.size(16.dp), color = colors.foreground, strokeWidth = 1.5.dp)
                                }
                            } else {
                                TitleBarButton(R.drawable.ic_share, stringResource(R.string.modem_map_export), onExport)
                            }
                        }
                    }
                    TitleBarButton(R.drawable.ic_search, stringResource(R.string.modem_map_find_open), { search(!searching) }, active = searching)
                }
                TitleBarButton(R.drawable.ic_close, stringResource(R.string.action_close), onClose)
            }
            com.efira.app.ui.filters.Reveal(searching) {
                LaunchedEffect(searching) { if (searching) focus.requestFocus() }
                com.efira.app.ui.components.AppTextField(
                    query, find, stringResource(R.string.modem_map_find),
                    Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 2.dp, bottom = 4.dp).focusRequester(focus),
                    icon = R.drawable.ic_search,
                    keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(imeAction = androidx.compose.ui.text.input.ImeAction.Search, autoCorrectEnabled = false),
                    keyboardActions = androidx.compose.foundation.text.KeyboardActions(onSearch = { focusManager.clearFocus() }),
                    textStyle = AppType.sm,
                )
            }
            if (all.isEmpty()) {
                Text(
                    stringResource(R.string.modem_map_served_none), style = AppType.xs, color = colors.mutedForeground, textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 24.dp),
                )
                return@Column
            }
            LazyColumn(Modifier.weight(1f, fill = false).padding(bottom = 6.dp).easedListHeight(list), state = list) {
                for (station in stations) {
                    item(key = station.key) { Box(easedRow()) { StationHead(station, onStation) } }
                    items(station.cells, key = { "${station.key}/${it.id}" }) { cell ->
                        Box(easedRow()) {
                            CellLine(cell, cells[cell.id], current == cell.id) {
                                focusManager.clearFocus()
                                onCell(cell)
                            }
                        }
                    }
                }
                if (stations.isEmpty()) item(key = "none") {
                    Text(
                        "—", style = AppType.sm, color = colors.mutedForeground, textAlign = TextAlign.Center,
                        modifier = easedRow().fillMaxWidth().padding(vertical = 16.dp),
                    )
                }
            }
        }
    }
}

/** The counts, cross-fading as a search or the recording changes them; [align]: the edge they keep as their width changes. */
@Composable
private fun Counts(text: String, align: Alignment, modifier: Modifier = Modifier) {
    androidx.compose.animation.AnimatedContent(
        text, modifier,
        transitionSpec = {
            androidx.compose.animation.fadeIn(tween(160)) togetherWith androidx.compose.animation.fadeOut(tween(120)) using
                androidx.compose.animation.SizeTransform(clip = false) { _, _ -> tween(160) }
        },
        contentAlignment = align, label = "track-counts",
    ) { shown ->
        Text(shown, style = AppType.xs, color = appColors.mutedForeground, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** Least room between the title and the counts beside it, the counts' end padding included. */
private val COUNTS_GAP = 18.dp

private val SPACED_SLASH = Regex("""\s*/\s*""")

/**
 * Filters by the words of [query], ignoring case: a station whose name has them all (eNB or gNB number, site) stays
 * whole; otherwise only its cells that have them, with the name, in their identity ("201134 / 13"), channel or PCI, a
 * labelled number whole ("PCI 24"). An empty query keeps all.
 */
private fun findStations(
    stations: List<ServedStation>, query: String, cells: Map<Long, ResolvedCell>, nci: NciShow, ids: IdFormats, pci: PciFormat,
): List<ServedStation> {
    fun flat(text: String) = text.lowercase().replace(SPACED_SLASH, "/")
    val words = SearchWords.of(flat(query))
    if (words.isEmpty()) return stations
    return stations.mapNotNull { station ->
        val title = flat(station.title)
        if (words.all { SearchWords.holds(title, it) }) return@mapNotNull station
        val found = station.cells.filter { served ->
            val radio = cells[served.id]?.cell
            val text = listOfNotNull(
                title, flat(cellIdentity(served.id, radio, nci, ids)), radio?.cellId?.toString(), radio?.pci?.let { flat(pci.id(radio.rat, it)) },
                SearchWords.cell(radio?.pci, radio?.arfcn, umts = radio?.rat == com.efira.app.modem.Rat.WCDMA),
            ).joinToString(" ")
            words.all { SearchWords.holds(text, it) }
        }
        if (found.isEmpty()) null else ServedStation(station.key, station.title, station.operator, station.lat, station.lon, found)
    }
}

@Composable
private fun StationHead(station: ServedStation, onStation: (ServedStation) -> Unit) {
    val colors = appColors
    val known = station.lat != null && station.lon != null
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp)
            .then(if (known) Modifier.pressable({ onStation(station) }, shape = RoundedCornerShape(8.dp), pressedScale = 0.99f) else Modifier)
            .padding(start = 8.dp, end = 8.dp, top = 10.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(station.title, style = AppType.smSemibold, color = colors.foreground, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        Text(duration(station.servedMs), style = AppType.number, color = colors.mutedForeground)
    }
}

@Composable
private fun CellLine(served: ServedCell, cell: ResolvedCell?, now: Boolean, onClick: () -> Unit) {
    val colors = appColors
    val radio = cell?.cell
    val pci = LocalPciFormat.current
    val nci = LocalNciShow.current
    val ids = LocalIdFormats.current
    val top = listOfNotNull(
        radio?.bandName?.let(::bandLabel),
        radio?.arfcn?.toString(),
        radio?.pci?.let { "${codeLabel(radio.rat)} ${pci.id(radio.rat, it)}" },
    ).joinToString(" · ").ifEmpty { cellIdentity(served.id, radio, nci, ids) }
    val under = cellIdentity(served.id, radio, nci, ids).takeIf { top != it }.orEmpty()
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp)
            .pressable(onClick, shape = RoundedCornerShape(8.dp), pressedScale = 0.99f)
            .background(if (now) colors.foreground.copy(alpha = 0.08f) else Color.Transparent, RoundedCornerShape(8.dp))
            .padding(start = 8.dp, end = 8.dp, top = 5.dp, bottom = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        // Same colour as the track's per-cell colouring.
        Box(Modifier.width(16.dp), contentAlignment = Alignment.Center) {
            Box(Modifier.size(9.dp).background(Color(ModemTrack.cellColor(served.index)), CircleShape).border(1.dp, Color(0x990B0F12), CircleShape))
        }
        Column(Modifier.weight(1f)) {
            Text(top, style = AppType.sm, color = colors.foreground, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (under.isNotEmpty()) Text(under, style = AppType.xs, color = colors.mutedForeground, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Column(horizontalAlignment = Alignment.End) {
            Text(duration(served.servedMs), style = AppType.number, color = colors.foreground)
            Text(stringResource(R.string.modem_map_served_times, served.times), style = AppType.xs, color = colors.mutedForeground)
        }
    }
}

/** Name of the physical cell code per technology. */
private fun codeLabel(rat: com.efira.app.modem.Rat): String = when (rat) {
    com.efira.app.modem.Rat.LTE, com.efira.app.modem.Rat.NR -> "PCI"
    com.efira.app.modem.Rat.WCDMA -> "PSC"
    com.efira.app.modem.Rat.CDMA, com.efira.app.modem.Rat.EVDO -> "PN"
    com.efira.app.modem.Rat.GSM -> "BSIC"
}

/**
 * The cell identity in the configured ID formats ("gNB / cell", "eNB / cell", "RNC / cell"). A bare cell ID is
 * formatted as LTE when it fits in 28 bits.
 */
internal fun cellIdentity(id: Long, radio: com.efira.app.modem.RadioCell?, nci: NciShow, ids: IdFormats): String {
    if (radio != null && radio.rat == com.efira.app.modem.Rat.NR) return nci.write(radio.cellId ?: id, radio.mcc, radio.mnc)
    if (radio != null) return ids.cell(radio.rat, radio.cellId ?: id)
    return if (id < (1L shl 28)) ids.cell(com.efira.app.modem.Rat.LTE, id) else id.toString()
}
