package com.efira.app.ui.modem

import com.efira.app.core.HighlightPlace
import com.efira.app.core.Highlights
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import com.efira.app.ui.settings.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.efira.app.R
import com.efira.app.ui.statistics.Hairline
import com.efira.app.core.CaLayout
import androidx.compose.foundation.layout.RowScope
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.floor
import com.efira.app.modem.AHEAD_MS
import com.efira.app.modem.CapabilityBands
import com.efira.app.modem.CellRole
import com.efira.app.modem.EnbVendor
import com.efira.app.modem.HISTORY_MS
import com.efira.app.modem.NetworkMode
import com.efira.app.modem.NrBwp
import com.efira.app.modem.NrQosFlow
import com.efira.app.modem.qc.nrWidthMhz
import com.efira.app.modem.Rat
import com.efira.app.modem.ResolvedSim
import com.efira.app.modem.Sample
import com.efira.app.modem.rssiOf
import com.efira.app.modem.rxDifference
import com.efira.app.modem.nrArfcnMhz
import com.efira.app.modem.nrGscn
import com.efira.app.modem.SimSessions
import com.efira.app.modem.ratNow
import com.efira.app.modem.qc.DiagCarrier
import com.efira.app.modem.qc.DiagNrCarrier
import com.efira.app.modem.qc.DiagStats
import com.efira.app.modem.qc.downMbps
import com.efira.app.modem.qc.downMbpsOf
import com.efira.app.modem.qc.lteDownMbps
import com.efira.app.modem.qc.lteDownlinkMhz
import com.efira.app.modem.qc.lteUpMbps
import com.efira.app.modem.qc.nrDownMbps
import com.efira.app.modem.qc.nrUpMbps
import com.efira.app.modem.qc.upMbps
import com.efira.app.modem.qc.upMbpsOf
import com.efira.app.modem.qc.nrDuplex
import com.efira.app.modem.qc.nrGrantRbs
import com.efira.app.ui.settings.Card
import com.efira.app.ui.settings.hideId
import com.efira.app.ui.theme.AppType
import com.efira.app.ui.theme.appColors
import kotlin.math.roundToInt

private fun technology(sim: ResolvedSim): String = sim.primary?.cell?.rat?.label ?: "LTE"

/** True on standalone NR (SA). */
internal fun sa(sim: ResolvedSim): Boolean = sim.sim.mode == NetworkMode.NR_SA || sim.primary?.cell?.rat == Rat.NR

/** True in EN-DC: NR beside an LTE anchor. */
internal fun nsa(sim: ResolvedSim): Boolean = !sa(sim) && (
    sim.sim.mode == NetworkMode.NR_NSA || !sim.sim.diag?.nr.isNullOrEmpty() ||
        (sim.primary?.cell?.rat == Rat.LTE && sim.secondary.any { it.cell.rat == Rat.NR && it.cell.role == CellRole.SECONDARY })
    )

/** True when NB-IoT diagnostics are active without regular LTE or NR carriers. */
internal fun nbiotActive(sim: ResolvedSim): Boolean =
    sim.sim.diag?.nbiot != null && carriers(sim).isEmpty() && sim.sim.diag.nr.isEmpty()

private fun prefix(sim: ResolvedSim): String = when {
    nbiotActive(sim) -> "NB-IoT"
    nsa(sim) -> "NSA"
    sa(sim) -> "SA"
    else -> technology(sim)
}

/**
 * The NR carriers of the aggregation, PCell first. If the modem marks none as primary (Qualcomm helpers before B823
 * when QMI's serving cell matched none), the first carrier not marked as an SCell is taken as the PCell.
 */
internal fun nrCarriers(sim: ResolvedSim): List<DiagNrCarrier> {
    val nr = sim.sim.diag?.nr.orEmpty()
    if (nr.any { it.pcell == true }) return nr.sortedBy { if (it.pcell == true) 0 else 1 }
    val first = nr.indexOfFirst { it.pcell != false }
    return nr.mapIndexed { index, carrier -> carrier.copy(pcell = index == first) }.sortedBy { if (it.pcell == true) 0 else 1 }
}

/** [leg]: the carriers are an NR leg beside LTE, whose first one is the PSCell. */
internal fun nrTitle(carrier: DiagNrCarrier, index: Int, leg: Boolean = false) = if (carrier.pcell != true) "SCell $index" else if (leg) "PSCell" else "PCell"

/** Like [nrTitle], but NR-DC's secondary-group SpCell ([DiagNrCarrier.pscell]) is "PSCell", not an SCell. */
internal fun nrTitles(list: List<DiagNrCarrier>, leg: Boolean = false): List<String> {
    val pscell = list.indexOfFirst { it.pscell }
    var scell = 0
    return list.mapIndexed { index, carrier ->
        when {
            carrier.pcell == true -> nrTitle(carrier, 0, leg)
            index == pscell -> "PSCell"
            else -> "SCell ${++scell}"
        }
    }
}

/** The LTE carriers from the modem's diagnostics: the PCell, then the active SCells. */
private fun carriers(sim: ResolvedSim): List<DiagCarrier> {
    val diag = sim.sim.diag ?: return emptyList()
    return diag.caCarriers.ifEmpty { diag.carriers.filter { it.slot == 0 } }
}

private fun title(carrier: DiagCarrier) = if (carrier.slot == 0) "PCell" else "SCell ${carrier.slot}"

/**
 * How many [rat] carriers the SIM uses now: its serving cells of that RAT, or the modem's own count (root diagnostics)
 * if higher. In NSA the NR count is the NR leg's: its PSCell and SCells.
 */
internal fun carrierCount(sim: ResolvedSim, rat: Rat): Int {
    val cells = (if (sim.primary?.cell?.rat == rat) 1 else 0) + sim.secondary.count { it.cell.rat == rat && it.cell.role == CellRole.SECONDARY }
    val modem = when (rat) {
        Rat.LTE -> carriers(sim).size
        Rat.NR -> nrCarriers(sim).size
        else -> 0
    }
    return maxOf(cells, modem)
}

private fun band(carrier: DiagCarrier, bare: Boolean = false, prefix: String = ""): String? =
    bandWidth(carrier.band?.let { "$prefix$it" }, carrier.bandwidthMhz?.let { if (bare) trim(it) else "${trim(it)} MHz" })

/** Band and width; a dash holds the place of a missing half, so a lone width is not read as a band. Null if both are. */
private fun bandWidth(band: String?, width: String?, separator: String = " / "): String? =
    if (band == null && width == null) null else "${band ?: "–"}$separator${width ?: "–"}"

/**
 * The carrier's downlink rate, Mbit/s: 0 in a quiet second of a carrier that got data before (its codewords are then
 * held at 0, see LinkHold), null for one that never got any.
 */
private fun downMbps(carrier: DiagCarrier): Double? =
    carrier.mbps.takeIf { carrier.transportBlocks > 0 || it > 0 || carrier.cwMbps != null }

/**
 * The uplink EARFCN: the modem's own where it reports one (Shannon); else the downlink's plus 18000 on FDD bands, or
 * the same channel on TDD bands.
 */
private fun uplinkEarfcn(carrier: DiagCarrier): Long? {
    carrier.ulEarfcn?.let { return it }
    val earfcn = carrier.earfcn ?: return null
    return if ((carrier.band ?: 0) in 33..53) earfcn else earfcn + 18_000
}

/** What stands in place of a page's figures while there are none; null: the usual line. */
internal val LocalDiagWait = androidx.compose.runtime.staticCompositionLocalOf<(@Composable () -> Unit)?> { null }

@Composable
private fun DiagWait(problem: String?) {
    LocalDiagWait.current?.let { wait ->
        wait()
        return
    }
    Hint(if (problem == null) stringResource(R.string.modem_metrics_wait) else stringResource(R.string.modem_metrics_failed, problem), error = problem != null)
}

// ── Cell Graphing ───────────────────────────────────────────────────────────

@Composable
internal fun GraphPage(sim: ResolvedSim, history: List<Sample>, ahead: List<Sample> = emptyList()) {
    PageHeading("${prefix(sim)} Cell Graphing")
    if (sim.primary?.cell?.rat == Rat.GSM) {
        GsmGraph(history, ahead)
        return
    }
    val own = ownSpan(history)
    val span = LocalChartSpan.current.span(own)
    val moment = history.lastOrNull()?.at ?: 0L
    val inSight = history.filter { it.at >= moment - span } + ahead.filter { it.at <= moment + AHEAD_MS * span / HISTORY_MS }
    val powerTop = graphTop(inSight.mapNotNull { it.pusch }.maxOrNull())
    val power = Series(if (sim.sim.diag?.totals == null) "PUSCH TxPower" else "TxPower", ChartColors.violet, GRAPH_LOW, powerTop) { it.pusch }
    val beside = inSight.mapNotNull { if (nsa(sim)) it.nrSinr else it.s1Sinr }
    val sinrTop = graphTop((inSight.mapNotNull { it.sinr } + beside).maxOrNull())
    val lines = if (sa(sim)) {
        listOf(
            Series("SS-RSRP", ChartColors.blue, -120.0, -30.0) { it.rsrp },
            Series("SS-RSRP S1", ChartColors.cyan, -120.0, -30.0) { it.s1Rsrp },
            Series("SS-SINR", ChartColors.amber, GRAPH_LOW, sinrTop, digits = 1) { it.sinr },
            Series("SS-SINR S1", ChartColors.orange, GRAPH_LOW, sinrTop, digits = 1) { it.s1Sinr },
            power,
        )
    } else if (nsa(sim)) {
        listOf(
            Series("SS-RSRP", ChartColors.cyan, -120.0, -30.0) { it.nrRsrp },
            Series("RSRP", ChartColors.blue, -120.0, -30.0) { it.rsrp },
            Series("SS-SINR", ChartColors.amber, GRAPH_LOW, sinrTop, digits = 1) { it.nrSinr },
            Series("SINR", ChartColors.orange, GRAPH_LOW, sinrTop, digits = 1) { it.sinr },
            power,
        )
    } else {
        listOf(
            Series("RSRP", ChartColors.blue, -120.0, -30.0) { it.rsrp },
            Series("RSRP S1", ChartColors.cyan, -120.0, -30.0) { it.s1Rsrp },
            Series("RSSI", ChartColors.red, -120.0, -30.0) { it.rssi },
            Series("RSSI S1", ChartColors.rose, -120.0, -30.0) { it.s1Rssi },
            Series("SINR", ChartColors.amber, GRAPH_LOW, sinrTop, digits = 1) { it.sinr },
            Series("SINR S1", ChartColors.orange, GRAPH_LOW, sinrTop, digits = 1) { it.s1Sinr },
            power,
        )
    }
    SeriesChart(
        history,
        lines,
        left = listOf("−30", "−75", "−120").zip(graphLabels(sinrTop)) { level, sinr -> "$level / $sinr" },
        right = if (history.any { it.pusch != null } || ahead.any { it.pusch != null }) graphLabels(powerTop) else null,
        height = 230.dp,
        ahead = ahead,
        spanMs = own,
    )
    Hint(stringResource(R.string.modem_graph_note))
}

/** Bottom and usual top of the SINR (dB) and transmit power (dBm) scales. */
private const val GRAPH_LOW = -20.0
private const val GRAPH_TOP = 25.0

/**
 * Top of the SINR or transmit power scale: [GRAPH_TOP], or the next multiple of 5 above the highest visible reading
 * (good SINR, HPUE, raised power limits) so the line runs below the edge. Capped at 40: no SINR is reported above
 * 40 dB and no phone sends 40 dBm.
 */
internal fun graphTop(highest: Double?): Double =
    if (highest == null || highest < GRAPH_TOP) GRAPH_TOP else minOf((floor(highest / 5) + 1) * 5, 40.0)

private fun graphLabels(top: Double): List<String> = listOf(top, (top + GRAPH_LOW) / 2, GRAPH_LOW).map(::trim)

// ── Data Metrics ────────────────────────────────────────────────────────────

@Composable
internal fun DataMetricsPage(sim: ResolvedSim, history: List<Sample>, problem: String?, ahead: List<Sample> = emptyList()) {
    PageHeading("${prefix(sim)} Data Metrics")
    val diag = sim.sim.diag
    if (diag == null) {
        DiagWait(problem)
        return
    }
    if (nbiotActive(sim)) {
        NbiotDataPage(sim, diag.nbiot!!, history, ahead)
        return
    }
    val nr = diag.nr
    val rows = LocalShownRows.current.of(sim)
    val measured = diag.ratesMeasured
    if (sa(sim) && measured) {
        LayerRates(diag)
    } else if (sa(sim) || nr.isEmpty()) {
        Shown(rows, "Rates", diag.downMbps != null || diag.upMbps != null) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Total("Thput DL", diag.downMbps, Modifier.weight(1f), whole = !measured)
                Total("Thput UL", diag.upMbps, Modifier.weight(1f), whole = !measured)
            }
        }
    } else {
        Shown(rows, "Rates", diag.downMbps != null || diag.upMbps != null) {
            DcRates(listOf(diag.lteDownMbps, diag.nrDownMbps, diag.downMbps), listOf(diag.lteUpMbps, diag.nrUpMbps, diag.upMbps), whole = !measured)
        }
    }
    // In SA the helper still holds the last LTE carrier it measured: skip it.
    val list = if (sa(sim)) emptyList() else carriers(sim)
    if (list.isNotEmpty() || nr.isNotEmpty()) {
        Spacer(Modifier.height(8.dp))
        // A source that counts no carrier knows a rate only for the one carrier of its technology, and no BLER.
        val aloneNr = nr.singleOrNull { it.pcell != false }.takeIf { nr.size == 1 }
        val nrDown = { carrier: DiagNrCarrier -> if (measured) carrier.mbps else diag.nrDownMbps.takeIf { carrier === aloneNr } }
        val nrUp = { carrier: DiagNrCarrier -> if (measured) carrier.ulMbps ?: 0.0 else diag.nrUpMbps.takeIf { carrier === aloneNr } }
        val rates = rows.shows("Cell rates", nr.any { nrDown(it) != null || nrUp(it) != null } || list.any { diag.downMbpsOf(it) != null || diag.upMbpsOf(it) != null })
        val errors = rows.shows("Cell BLER", nr.any { it.bler != null || it.ulBler != null } || list.any { it.bler != null || it.ulBler != null })
        Card {
            WayTitles("Downlink Cell", rates, errors)
            // No spaces around the slash: NR-ARFCNs have six digits.
            // A highlighted carrier's rows take its colour in place of downlink blue and uplink orange.
            val highlights = LocalHighlights.current.at(HighlightPlace.MATRIX)
            fun nrInk(carrier: DiagNrCarrier, base: Color) = highlights.tint(base, Highlights.nrBand(carrier.band), Highlights.nrArfcn(carrier.arfcn))
            fun lteInk(carrier: DiagCarrier, base: Color) = highlights.tint(base, Highlights.lteBand(carrier.band), Highlights.earfcn(carrier.earfcn))
            @Composable
            fun Way(mark: String, channel: String?, width: String?, mbps: Double?, bler: Double?, tint: Color, rat: Rat = Rat.LTE) =
                WayLine(mark, channel, width, mbps?.let { if (measured) rate(it) else trim(it) }, bler, tint, rat, rates, errors)
            for (carrier in nr) Way("N", "${carrier.arfcn}/${hideId(carrier.pci)}", nrWayBand(carrier), nrDown(carrier), carrier.bler, nrInk(carrier, ModemInk.nr), Rat.NR)
            for (carrier in list) Way("E", carrier.earfcn?.let { "$it/${hideId(carrier.pci)}" }, wayBand(carrier.band?.toString(), carrier.bandwidthMhz), diag.downMbpsOf(carrier), carrier.bler, lteInk(carrier, ModemInk.lte))
            PartLine()
            WayTitles("Uplink Cell", rates, errors)
            val up = ModemInk.up
            // Rows follow the reading at once, like the downlink ones: an animated height lags behind the values.
            for (carrier in nrCarriers(sim)) if (carrier.goesUp) {
                Way("N", carrier.uplinkArfcn?.toString() ?: "${carrier.arfcn}/${hideId(carrier.pci)}", nrWayBand(carrier), nrUp(carrier), carrier.ulBler, nrInk(carrier, up), Rat.NR)
            }
            for (carrier in list) if (carrier.goesUp) {
                Way("E", uplinkEarfcn(carrier)?.toString(), wayBand(carrier.band?.toString(), carrier.bandwidthMhz), diag.upMbpsOf(carrier), carrier.ulBler, lteInk(carrier, up))
            }
        }
    }
    CatM1Card(list.firstOrNull())
    if (!rows.shows("Rates", false)) return
    Spacer(Modifier.height(10.dp))
    // The scale fits what is in view.
    val own = ownSpan(history)
    val span = LocalChartSpan.current.span(own)
    val moment = history.lastOrNull()?.at ?: 0L
    val inSight = history.filter { it.at >= moment - span } + ahead.filter { it.at <= moment + AHEAD_MS * span / HISTORY_MS }
    val top = nice(inSight.maxOfOrNull { maxOf(it.down ?: 0.0, it.up ?: 0.0) } ?: 0.0)
    // Totals are LTE + NR in NSA, or with an NSA stretch in view; in SA they are NR's alone, so no separate NR lines.
    val alone = sa(sim)
    val both = if (!alone && (nsa(sim) || inSight.any { it.nrDown != null })) "DC " else ""
    SeriesChart(
        history,
        listOf(
            Series("${both}Thput DL", ChartColors.red, 0.0, top, fillable = true, digits = 2) { it.down },
            Series("${both}Thput UL", ChartColors.blue, 0.0, top, fillable = true, digits = 2) { it.up },
        ) + if (alone) emptyList() else listOf(
            Series("NR Thput DL", ChartColors.rose, 0.0, top, fillable = true, digits = 2) { it.nrDown },
            Series("NR Thput UL", ChartColors.cyan, 0.0, top, fillable = true, digits = 2) { it.nrUp },
        ),
        left = listOf(scaleLabel(top), scaleLabel(top / 2), "0"),
        ahead = ahead,
        spanMs = own,
    )
}

private val DC_LABEL_WIDTH = 64.dp
private val DC_COLUMN_WIDTH = 80.dp

/** LTE, NR and both together. [whole]: the source gives whole Mbit/s only. */
@Composable
private fun DcRates(down: List<Double?>, up: List<Double?>, whole: Boolean) {
    fun text(mbps: Double) = if (whole) trim(mbps) else rate(mbps)
    val colors = appColors
    val total = ModemInk.second
    @Composable
    fun Line(top: Dp, name: @Composable () -> Unit, cell: @Composable (Int) -> Unit) {
        Row(Modifier.fillMaxWidth().padding(top = top, bottom = 4.dp), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.width(DC_LABEL_WIDTH)) { name() }
            for (column in 0 until 3) Box(Modifier.width(DC_COLUMN_WIDTH), contentAlignment = Alignment.Center) { cell(column) }
        }
    }
    @Composable
    fun Name(text: String) = Text(text, style = AppType.xs, color = colors.mutedForeground, maxLines = 1)
    Card {
        Line(8.dp, { Chip("Mbps", colors.mutedForeground) }) {
            Text(listOf("LTE", "NR", "Total")[it], style = AppType.xs.copy(fontWeight = FontWeight(500)), color = colors.mutedForeground, maxLines = 1)
        }
        Line(0.dp, { Name("Downlink") }) { FitPlain(down[it]?.let(::text), if (it == 2) total else null) }
        Line(0.dp, { Name("Uplink") }) { FitPlain(up[it]?.let(::text), if (it == 2) total else null) }
        Spacer(Modifier.height(4.dp))
    }
}

private fun nrWayBand(carrier: DiagNrCarrier): String? = wayBand(carrier.band?.takeIf { it > 0 }?.let { "n$it" }, carrier.bandwidthMhz?.toDouble())

private fun nrBand(carrier: DiagNrCarrier, bare: Boolean = false): String? =
    bandWidth(carrier.band?.takeIf { it > 0 }?.let { "n$it" }, carrier.bandwidthMhz?.let { if (bare) "$it" else "$it MHz" })

@Composable
private fun WayTitles(first: String, rates: Boolean, errors: Boolean) {
    val colors = appColors
    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Spacer(Modifier.width(18.dp))
        for ((index, head) in listOf(first, "B/W", "Thput", "BLER").withIndex()) {
            if (index == 2 && !rates || index == 3 && !errors) continue
            Text(head, style = AppType.px11, color = colors.mutedForeground, textAlign = TextAlign.Center, maxLines = 1, modifier = Modifier.weight(WAY_WEIGHTS[index]))
        }
    }
}

/**
 * The chart's top: the highest reading rounded up to a multiple of half its power of ten (… 9.5, 10, 15, 20 … 950,
 * 1000, 1500, 2000 …), at least 1 Mbit/s.
 */
internal fun nice(value: Double): Double {
    if (value <= 1.0) return 1.0
    var decade = 1.0
    while (decade * 10 < value) decade *= 10
    val step = decade / 2
    return ceil(value / step - 1e-9) * step
}

private fun scaleLabel(value: Double): String = String.format(Locale.US, "%.2f", value).trimEnd('0').trimEnd('.')

/** A carrier's line; [rates] and [errors]: whether the columns are there. */
@Composable
private fun WayLine(mark: String, channel: String?, width: String?, rate: String?, bler: Double?, tint: Color, rat: Rat, rates: Boolean, errors: Boolean) {
    Row(Modifier.fillMaxWidth().rowAir(LocalRowAir.current).padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(mark, style = AppType.px11.copy(fontWeight = androidx.compose.ui.text.font.FontWeight(700)), color = tint, modifier = Modifier.width(18.dp))
        Column(Modifier.weight(WAY_WEIGHTS[0])) { Plain(channel, tint) }
        Column(Modifier.weight(WAY_WEIGHTS[1])) { Plain(width, tint) }
        // No "Mbps": in a column this narrow the unit fits only beside short numbers.
        if (rates) Column(Modifier.weight(WAY_WEIGHTS[2])) { FitPlain(rate, tint) }
        if (errors) Column(Modifier.weight(WAY_WEIGHTS[3])) { LevelBar(Level.BLER, bler, bler?.let { "${trim(it)} %" }, rat = rat) }
    }
}

/** The first column is the widest: it holds an NR-ARFCN with its PCI ("156510/424"). */
private val WAY_WEIGHTS = floatArrayOf(1.4f, 0.95f, 1.05f, 0.9f)

private fun wayBand(band: String?, mhz: Double?): String? = bandWidth(band, mhz?.let { "${trim(it)} M" }, "/")

// ── Dedicated Mode ──────────────────────────────────────────────────────────

/** With NR, the NR carrier is shown: it carries most of the traffic then. */
@Composable
internal fun DedicatedPage(sim: ResolvedSim, history: List<Sample>, problem: String?, uplinkExtended: Boolean?, ahead: List<Sample> = emptyList()) {
    val nr = sim.sim.diag?.nr?.let { legs -> legs.firstOrNull { it.pcell != false } ?: legs.firstOrNull() }
    val isNbiot = nbiotActive(sim)
    PageHeading(when {
        isNbiot -> "NB-IoT Dedicated Mode"
        nr != null -> "${if (sa(sim)) "SA" else "NSA"} Dedicated Mode"
        else -> "${technology(sim)} Dedicated Mode"
    })
    if (sim.sim.diag == null) {
        DiagWait(problem)
        return
    }
    if (isNbiot) {
        NbiotDedicatedPage(sim, sim.sim.diag.nbiot!!, history, ahead)
        return
    }
    val first = carriers(sim).firstOrNull()
    val debug = sim.sim.diag?.debug
    Card {
        if (nr != null) {
            MatrixTitles(listOf("DL", "UL"))
            if (nr.dlGrants != null || nr.ulGrants != null) {
                MatrixLine("Grants", 2) { column -> Plain((if (column == 0) nr.dlGrants else nr.ulGrants)?.let(::grants)) }
            }
            MatrixLine("RBs", 2) { column -> AmountBar(if (column == 0) nr.rbs else nr.ulRbs, 273.0) }
            // Each value under its direction: the CSI levels are downlink measurements, the transmit powers uplink.
            val csiRsrp = nrCsiRsrp(sim, nr)
            MatrixLine("CSI RSRP / PUSCH", 2, labelLines = 2) { column ->
                if (column == 0) LevelBar(Level.RSRP, csiRsrp, csiRsrp?.let { "${level(it)} dBm" }, rat = Rat.NR)
                else LevelBar(Level.TX_POWER, nr.ulPower, nr.ulPower?.let { "${trim(it)} dBm" }, rat = Rat.NR)
            }
            MatrixLine("CSI SINR / PUCCH", 2, labelLines = 2) { column ->
                if (column == 0) LevelBar(Level.SINR, nr.csiSinr, nr.csiSinr?.let { "${level(it)} dB" }, rat = Rat.NR)
                else LevelBar(Level.TX_POWER, nr.ulPucch, nr.ulPucch?.let { "${trim(it)} dBm" }, rat = Rat.NR)
            }
            PartLine()
            ModulationLines(nr.mods, nr.ulMods, uplink1024 = false)
            if (sa(sim)) {
                PartLine()
                BwpLines(nr.bwps.orEmpty(), if (nr.arfcn >= FR2_FIRST_ARFCN || (nr.band ?: 0) >= 257) 2 else 1)
            }
            if (debug != null) debug.of(nr.cc).let { PdcchLines(it?.levels, it?.formats) }
            else Unfold(nr.dciLevels) { PdcchLines(it, nr.dciFormats) }
        } else {
            // DL: the cyclic prefixes the modem's cell searches found. UL: as the modem configured it (Shannon), else
            // as the cell signalled it (SIB2, handover command).
            MatrixLine("Norm/Ext DL CP", 2) { Share(share(first?.prefixes, it)) }
            MatrixLine("Current UL CP", 1) {
                Plain((first?.ulExtendedPrefix ?: uplinkExtended)?.let { extended -> if (extended) "Extended CP" else "Normal CP" })
            }
            PartLine()
            MatrixLine("RS SINR", 1) { LevelBar(Level.SINR, first?.sinr, first?.sinr?.let { "${level(it)} dB" }) }
            MatrixLine("PUSCH / PUCCH", 2) { column ->
                val power = if (column == 0) first?.ulPower else first?.ulPucch
                LevelBar(Level.TX_POWER, power, power?.let { "${trim(it)} dBm" })
            }
            PartLine()
            // All carriers summed, as in the history, but a quiet window shows 0 % rather than a dash (withHeld). The
            // history stores nothing for it, so its averages ignore it.
            ModulationLines(summed(carriers(sim).map { it.mods }), summed(carriers(sim).map { it.ulMods }), uplink1024 = true)
        }
    }
    if (nr == null) CatM1Card(first)
    Spacer(Modifier.height(10.dp))
    SeriesChart(
        history,
        listOf(
            Series("64QAM DL (%)", ChartColors.blue, 0.0, 100.0) { share(it.mods, 2) },
            Series("256QAM DL (%)", ChartColors.red, 0.0, 100.0) { share(it.mods, 3) },
            Series("1024QAM DL (%)", ChartColors.rose, 0.0, 100.0) { share(it.mods, 4) },
            Series("64QAM UL (%)", ChartColors.amber, 0.0, 100.0) { share(it.ulMods, 3) },
            Series("256QAM UL (%)", ChartColors.orange, 0.0, 100.0) { share(it.ulMods, 4) },
            Series("Resource Blocks", ChartColors.green, 0.0, 100.0) { it.rbs },
        ),
        left = listOf("100", "50", "0"),
        ahead = ahead,
        summaries = listOf(
            ShareSummary("DL", DL_MODS.indices.reversed().map { index -> DL_MODS[index] to { sample: Sample -> share(sample.mods, index) } }),
            ShareSummary("UL", UL_MODS.indices.reversed().map { index -> UL_MODS[index] to { sample: Sample -> share(sample.ulMods, index) } }),
        ),
        summaryTitle = stringResource(R.string.modem_chart_summary),
    )
    if (debug != null && nr != null) {
        Spacer(Modifier.height(10.dp))
        AntennasCard(sim, debug)
        debug.drx?.let {
            Spacer(Modifier.height(10.dp))
            DrxCard(it)
        }
    } else if (nr != null) {
        // Qualcomm: with its DCI log, which tells such a modem from the others with an SNR per antenna.
        val heard = nrCarriers(sim).takeIf { list -> nr.dciLevels != null && list.any { antennasOf(it) > 0 } }
        Unfold(heard) {
            Spacer(Modifier.height(10.dp))
            AntennaSnrCard(it, leg = !sa(sim))
        }
        Unfold(sim.sim.diag?.drx) {
            Spacer(Modifier.height(10.dp))
            DrxCard(it)
        }
    }
}

/** Sums several carriers' counts per modulation; null if none has counts. */
private fun summed(lists: List<List<Long>?>): List<Long>? {
    val present = lists.filterNotNull().takeIf { it.isNotEmpty() } ?: return null
    return List(present.maxOf { it.size }) { index -> present.sumOf { it.getOrElse(index) { 0L } } }
}

/** [uplink1024] is false for NR: its uplink has no 1024QAM. */
@Composable
private fun ModulationLines(down: List<Long>?, up: List<Long>?, uplink1024: Boolean) {
    MatrixTitles(listOf("Downlink", "Uplink"))
    // Uplink counts start at BPSK.
    fun counted(column: Int, index: Int) = if (column == 0) shareNow(down, index) else shareNow(up, index + 1)
    for (index in 0..2) MatrixLine(DL_MODS[index], 2) { column -> Share(counted(column, index)) }
    MatrixLine("256/1024QAM", 2) { column ->
        if (column == 1 && !uplink1024) Share(counted(column, 3))
        else Row(Modifier.barLimit(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            for (index in 3..4) Box(Modifier.weight(1f)) { Share(counted(column, index)) }
        }
    }
}

/**
 * The PCell's dedicated BWPs as RRC configured them, with the UL part of the same ID; a line of dashes if none was
 * seen (the connection began before the app listened). [fr] is the cell's frequency range, whose tables give widths.
 */
@Composable
private fun BwpLines(parts: List<NrBwp>, fr: Int) {
    val weights = listOf(0.8f, 0.9f, 1f, 1.5f)
    MatrixTitles(listOf("BWP-ID", "SCS", "Location", "PRBs/DL/UL MHz"), named = false, weights = weights)
    for (part in parts.ifEmpty { listOf(null) }) {
        MatrixLine(null, 4, weights = weights) { column ->
            when (column) {
                0 -> Plain(part?.id?.toString())
                1 -> Plain(part?.scsKhz?.let { "$it kHz" })
                2 -> Plain(part?.location?.toString())
                else -> FitPlain(part?.let { bwpWidths(it, fr) })
            }
        }
    }
}

/** "52 / 10 / 10": PRBs, then the DL and UL widths in MHz; null if none is known. */
private fun bwpWidths(part: NrBwp, fr: Int): String? {
    val down = part.blocks
    val downMhz = down?.let { blocks -> part.scsKhz?.let { nrWidthMhz(fr, it, blocks) } }
    val upMhz = part.upBlocks?.let { blocks -> (part.upScsKhz ?: part.scsKhz)?.let { nrWidthMhz(fr, it, blocks) } }
    if (down == null && upMhz == null) return null
    return listOf(down, downMhz, upMhz).joinToString(" / ") { it?.toString() ?: "–" }
}

/** The first NR-ARFCN of FR2 (24250.08 MHz, TS 38.104 5.4.2.1). */
private const val FR2_FIRST_ARFCN = 2016667L

/** Modulations in the modem's count order: downlink from QPSK, uplink from BPSK. */
private val DL_MODS = listOf("QPSK", "16QAM", "64QAM", "256QAM", "1024QAM")
private val UL_MODS = listOf("BPSK") + DL_MODS

// ── CA Matrix ───────────────────────────────────────────────────────────────

/**
 * Throughput here is LTE's alone, also in NSA. Downlink values cover all carriers ([lteDown]); uplink values are the
 * PCell's. TxPower: the phone's, from a source that names no channel for it.
 */
@Composable
private fun CaHead(sim: ResolvedSim, list: List<DiagCarrier>, lead: @Composable () -> Unit) {
    val diag = sim.sim.diag ?: return
    val rows = LocalShownRows.current.of(sim)
    val first = list.firstOrNull()
    val all = carriers(sim)
    // A mean over carriers needs figures of each; a source without them has the PCell's.
    val down = if (diag.ratesMeasured) lteDown(all) else all.firstOrNull { it.slot == 0 }.let { LteDown(it?.rbs, it?.mcs, it?.modulation, it?.bler) }
    val power = diag.totals?.lteTxPower
    Card {
        MatrixTitles(listOf("Downlink", "Uplink"), lead = lead)
        Shown(rows, "Throughput", diag.lteDownMbps != null || diag.lteUpMbps != null) {
            MatrixLine("Throughput", 2) { Plain((if (it == 0) diag.lteDownMbps else diag.lteUpMbps)?.let { v -> mbpsText(v, diag) }) }
        }
        Shown(rows, "RB", down.rbs != null || first?.ulRbs != null) {
            MatrixLine("RB", 2) { column -> AmountBar(if (column == 0) down.rbs else first?.ulRbs, 100.0) }
        }
        Shown(rows, "MCS", down.mcs != null || first?.ulMcs != null) {
            MatrixLine("MCS", 2) { column -> AmountBar(if (column == 0) down.mcs else first?.ulMcs, 31.0) }
        }
        Shown(rows, "Modulation", down.modulation != null || first?.ulModulation != null) {
            MatrixLine("Modulation", 2) { Plain(if (it == 0) down.modulation else first?.ulModulation) }
        }
        Shown(rows, "Rx/Tx Error", down.bler != null || first?.ulBler != null) {
            MatrixLine("Rx/Tx Error", 2) { column ->
                val errors = if (column == 0) down.bler else first?.ulBler
                LevelBar(Level.BLER, errors, errors?.let { "${trim(it)} %" })
            }
        }
        if (!rows.all) {
            Shown(rows, "TxPower", power != null) {
                MatrixLine("TxPower", 2) { column -> if (column == 0) Plain(null) else LevelBar(Level.TX_POWER, power, power?.let { "${trim(it)} dBm" }) }
            }
        }
    }
}

/** A rate of [diag]'s: with two decimals where the modem counted it, as given where a text screen has whole Mbit/s. */
private fun mbpsText(value: Double, diag: DiagStats): String = "${if (diag.ratesMeasured) rate(value) else trim(value)} Mbps"

private class LteDown(val rbs: Double?, val mcs: Double?, val modulation: String?, val bler: Double?)

/**
 * LTE downlink across all carriers: RBs, MCS and BLER weighted by each carrier's transport blocks (an unscheduled
 * carrier counts for nothing), and the modulation most blocks used (from per-modulation counts; without them, the
 * first carrier's codeword 0).
 */
private fun lteDown(list: List<DiagCarrier>): LteDown {
    fun mean(value: (DiagCarrier) -> Double?): Double? {
        val known = list.mapNotNull { carrier -> value(carrier)?.let { it to carrier.transportBlocks.toLong() } }
        if (known.isEmpty()) return null
        val blocks = known.sumOf { it.second }
        return if (blocks > 0) known.sumOf { it.first * it.second } / blocks else known.map { it.first }.average()
    }
    val counts = list.mapNotNull { it.mods }.takeIf { it.isNotEmpty() }?.let { all -> List(MODULATIONS.size) { k -> all.sumOf { it.getOrElse(k) { 0L } } } }
    val modulation = counts?.takeIf { it.sum() > 0 }?.let { MODULATIONS[it.indices.maxBy { k -> it[k] }] }
        ?: list.firstNotNullOfOrNull { it.modulation }?.substringBefore(" / ")
    return LteDown(mean { it.rbs }, mean { it.mcs }, modulation, mean { it.bler })
}

/** Modulations in the carriers' count order. */
private val MODULATIONS = listOf("QPSK", "16QAM", "64QAM", "256QAM", "1024QAM")

private fun pairTitles(list: List<DiagCarrier>): List<String> {
    val alone = list.size % 2 == 1
    val groups = if (alone) listOf(list.take(1)) + list.drop(1).chunked(2) else list.chunked(2)
    return groups.map { pair ->
        val first = pair[0]
        val second = pair.getOrNull(1)
        if (first.slot == 0) "PCC" + (second?.let { "/SCC${it.slot}" } ?: "") else "SCC ${first.slot}" + (second?.let { "/${it.slot}" } ?: "")
    }
}

@Composable
internal fun CaDownPage(sim: ResolvedSim, problem: String?) {
    if (sa(sim)) {
        NrCaDownPage(sim, problem)
        return
    }
    PageHeading(if (nsa(sim)) "EUTRA CA Matrix" else "${technology(sim)} CA Matrix DL")
    val list = carriers(sim)
    if (list.isEmpty()) {
        DiagWait(problem)
        return
    }
    val carriersText = pluralStringResource(R.plurals.modem_carriers, list.size, list.size)
    val rows = LocalShownRows.current.of(sim)
    // On LTE alone Dedicated Mode has the shares; beside NR it has NR's.
    val shares = nsa(sim)
    CaHead(sim, list) { CountChip(carriersText, appColors.emerald) }
    Spacer(Modifier.height(10.dp))
    // Crossfade only for another layout. Readings, with carriers added or dropped, update in place at once: no size
    // transform, as the state is new with every reading.
    androidx.compose.animation.AnimatedContent(
        LocalCaLayout.current to list,
        transitionSpec = {
            androidx.compose.animation.fadeIn(tween(SHAPE_IN_MS, delayMillis = SHAPE_IN_DELAY_MS)) togetherWith
                androidx.compose.animation.fadeOut(tween(SHAPE_OUT_MS)) using null
        },
        contentKey = { (layout, _) -> layout },
        label = "ca-shape",
    ) { (layout, carriers) ->
        Column {
            when (layout) {
                CaLayout.ONE_BLOCK -> CarrierLines(carriers) { CaMatrix(it.carriers, rows, shares, columnEach = true, columns = maxOf(2, it.columns), tight = it.tight) }
                CaLayout.TWO_COLUMNS -> CaBlocks(carriers, rows, shares)
                CaLayout.TABLES -> CaTables(carriers, rows, shares)
                CaLayout.CARDS -> CaCards(carriers, rows)
            }
        }
    }
}

/** A block of a matrix with a column per carrier ([CarrierLines]): its carriers, in [columns] of them at most. */
private class CarrierBlock<T>(
    val carriers: List<T>, val first: Boolean, val columns: Int,
    /** Columns too narrow for units: "1016.10 Mbps", "−103.4 dBm" do not fit even at the smallest size. Names take them. */
    val tight: Boolean,
)

/**
 * A matrix with a column per carrier: [CARRIERS_PER_LINE] in a line, the rest in blocks below it ([carrierBlocks]) with
 * the first one's column count, so carriers line up.
 */
@Composable
private fun <T> CarrierLines(list: List<T>, content: @Composable (CarrierBlock<T>) -> Unit) {
    if (list.size < CARRIERS_PER_LINE - 1) {
        content(CarrierBlock(list, first = true, columns = list.size, tight = false))
        return
    }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val blocks = carrierBlocks(list.size, if (maxWidth >= FULL_LINE_FROM) CARRIERS_PER_LINE else CARRIERS_PER_LINE - 1)
        val tight = blocks[0] == CARRIERS_PER_LINE || maxWidth < UNITS_FROM
        Column {
            var from = 0
            blocks.forEachIndexed { index, size ->
                if (index > 0) Spacer(Modifier.height(10.dp))
                content(CarrierBlock(list.subList(from, from + size), first = index == 0, columns = blocks[0], tight))
                from += size
            }
        }
    }
}

/** Carriers per block: [line] of them, the rest below (6: 5 + 1, 8: 5 + 3). */
internal fun carrierBlocks(count: Int, line: Int = CARRIERS_PER_LINE): List<Int> =
    if (count <= line) listOf(count) else List((count + line - 1) / line) { minOf(line, count - it * line) }

/** Most carriers on one line of a matrix; one less on a page narrower than [FULL_LINE_FROM]. */
private const val CARRIERS_PER_LINE = 5

/**
 * Page width from which [CARRIERS_PER_LINE] columns hold their values at the smallest size: 336 dp is a 360 dp phone's;
 * half of an unfolded screen and an enlarged page have less.
 */
private val FULL_LINE_FROM = 330.dp

/** Page width from which four columns hold values with their units. */
private val UNITS_FROM = 370.dp

/**
 * A chip over a matrix's name column. Its width is unbounded: over a narrow name column it overflows into the space the
 * centred first column title leaves free.
 */
@Composable
private fun CountChip(text: String, tint: Color) {
    Box(
        Modifier.wrapContentWidth(Alignment.Start, unbounded = true).height(22.dp).background(tint.copy(alpha = 0.14f), CircleShape).padding(horizontal = 9.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, style = AppType.px11.copy(fontWeight = FontWeight(600)), color = tint, maxLines = 1)
    }
}

/** Names the configured transmission mode, not what the cell does at the moment (the rank shows that). */
private fun transmissionModeName(mode: Int): String = when (mode) {
    1 -> "TM1-SISO P0"
    2 -> "TM2-TD"
    3 -> "TM3-OL SM"
    4 -> "TM4-CL SM"
    5 -> "TM5-MU MIMO"
    6 -> "TM6-CL Rank1"
    7 -> "TM7-1L P5"
    8 -> "TM8-2L (P7,8)"
    9 -> "TM9-8L"
    10 -> "TM10-8L CoMP"
    else -> "TM$mode"
}

/** Crossfade timing (ms) when the matrix changes layout or a list its items. */
private const val SHAPE_OUT_MS = 120
private const val SHAPE_IN_MS = 200
private const val SHAPE_IN_DELAY_MS = 70

/**
 * Carriers in pairs per column, or one per column with [columnEach] ([columns] more than the carriers stay blank;
 * [tight]: [CarrierBlock.tight]). MCS only per codeword: the carrier's MCS is in the CA head.
 */
@Composable
private fun CaMatrix(list: List<DiagCarrier>, rows: RowsOf, shares: Boolean, columnEach: Boolean = list.size <= 2, columns: Int = 2, tight: Boolean = false) {
    CompositionLocalProvider(LocalMatrixValueSize provides matrixValueSize(columns)) { CaMatrixLines(list, rows, shares, columns, columnEach, tight) }
}

@Composable
private fun CaMatrixLines(list: List<DiagCarrier>, rows: RowsOf, shares: Boolean, columns: Int, columnEach: Boolean, bare: Boolean) {
    // As on the SA matrix: no spaces around the slash from three columns on ("66986/503"); from four, the width drops
    // "MHz" and the PCI goes under the channel. [bare]: units go into the names.
    val slash = if (columns >= 3) "/" else " / "
    val narrow = columns >= 4
    val second = ModemInk.second
    @Composable
    fun Value(index: Int, text: String?) = Plain(text, carrierInk(list[index]))
    val single = list.size == 1 && list[0].slot == 0
    val lines = columnEach
    val firstAlone = list.size % 2 == 1
    /** [has]: a carrier's own value for the line; a source with only some lines gets it with the first one ([ShownRows]). */
    @Composable
    fun Pairs(label: String, empty: String = "–", has: (DiagCarrier) -> Any? = { it }, cell: @Composable (Int) -> Unit) = Shown(rows, label, list.any { has(it) != null }) {
        when {
            single -> MatrixLine(label, 2, labelLines = 2) { column -> if (column == 0) cell(0) else Plain(empty, second) }
            lines -> MatrixLine(label, columns, labelLines = 2) { column -> if (column < list.size) cell(column) }
            else -> MatrixPairs(label, list.size, columns = columns, firstAlone = firstAlone, cell = cell)
        }
    }
    @Composable
    fun TwoDashes() = Row(Modifier.barLimit(), horizontalArrangement = Arrangement.spacedBy(4.dp)) { repeat(2) { Box(Modifier.weight(1f)) { Plain("–", second) } } }
    @Composable
    fun CodewordPairs(label: String, has: (DiagCarrier) -> Any?, cell: @Composable (Int) -> Unit) = Shown(rows, label, list.any { has(it) != null }) {
        when {
            single -> MatrixLine(label, 2, labelLines = 2) { column -> if (column == 0) cell(0) else TwoDashes() }
            lines -> MatrixLine(label, columns, labelLines = 2) { column -> if (column < list.size) cell(column) }
            else -> MatrixPairs(label, list.size, columns = columns, firstAlone = firstAlone, cell = cell)
        }
    }
    Card {
        MatrixTitles(
            when {
                single -> listOf("PCell", "SCell")
                lines -> list.map(::title) + List(columns - list.size) { "" }
                else -> pairTitles(list)
            },
        )
        Pairs("EARFCN/PCI", empty = "– / –") { index ->
            val carrier = list[index]
            if (narrow) {
                Value(index, carrier.earfcn?.toString())
                Value(index, carrier.earfcn?.let { hideId(carrier.pci) })
            } else {
                Value(index, if (carrier.earfcn != null) "${carrier.earfcn}$slash${hideId(carrier.pci)}" else null)
            }
        }
        Pairs("Band/Width", empty = "– / –") { Value(it, band(list[it], bare = narrow)?.replace(" / ", slash)) }
        Pairs(dbmName("RSRP", bare)) { LevelBar(Level.RSRP, list[it].rsrp, dbm(list[it].rsrp, bare)) }
        Pairs("SINR") { LevelBar(Level.SINR, list[it].sinr, list[it].sinr?.let { v -> "${level(v)} dB" }) }
        Pairs("Ant. eNB Tx/Dev. Rx", empty = NO_ANTENNAS, has = ::antennaPair) { AntennaPair(list[it]) }
        Pairs("Trans. Mode", has = DiagCarrier::transmissionMode) { FitPlain(list[it].transmissionMode?.let(::transmissionModeName)?.let { name -> if (bare) name.substringBefore(' ') else name }, carrierInk(list[it])) }
        Pairs("BLER", has = DiagCarrier::bler) { LevelBar(Level.BLER, list[it].bler, list[it].bler?.let { v -> "${trim(v)} %" }) }
        // Without layers beside it a rank stands alone, and says what its usage lines would.
        val layered = rows.shows("Layers", list.any { it.layers != null })
        Pairs(if (layered) "Rank/Layers" else "Rank", has = { it.rank ?: it.layers }) {
            if (layered) RankLayers(list[it].rank, list[it].layers, carrierInk(list[it])) else Value(it, list[it].rank?.let { rank -> "Rank $rank" })
        }
        if (rows.all) {
            Pairs("Rank3 Usage") { Share(shareNow(list[it].ranks, 2)) }
            Pairs("Rank4 Usage") { Share(shareNow(list[it].ranks, 3)) }
        }
        for (word in 0..1) Pairs(if (bare) "Cwd$word Mbps" else "Thput Cwd$word", has = DiagCarrier::cwMbps) { FitPlain(list[it].cwMbps?.let { cw -> mbps(cw[word], bare) }, carrierInk(list[it])) }
        Pairs("RB", has = DiagCarrier::rbs) { AmountBar(list[it].rbs, 100.0) }
        // Wideband CQI per codeword; only one codeword at rank 1.
        CodewordPairs("CQI Cwd0/1", has = { it.cqi0 ?: it.cqi1 }) { index ->
            Row(Modifier.barLimit(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                AmountBar(list[index].cqi0, 31.0, modifier = Modifier.weight(1f), color = CqiAmber)
                AmountBar(list[index].cqi1, 31.0, modifier = Modifier.weight(1f), color = CqiAmber)
            }
        }
        CodewordPairs("MCS Cwd0/1", has = DiagCarrier::cwMcs) { index ->
            Row(Modifier.barLimit(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                for (word in 0..1) AmountBar(list[index].cwMcs?.get(word), 31.0, modifier = Modifier.weight(1f))
            }
        }
        Pairs("Mod. 0/1", has = { it.cwModulation ?: it.modulation }) { index ->
            val modulation = codewordModulation(list[index], slash, short = columns >= 3)
            for (word in if (bare) modulation?.split(slash) ?: listOf(null) else listOf(modulation)) FitPlain(word, carrierInk(list[index]))
        }
        if (shares) {
            Pairs("256Q Util.", has = DiagCarrier::mods) { Share(shareNow(list[it].mods, 3)) }
            Pairs("64Q Util.", has = DiagCarrier::mods) { Share(shareNow(list[it].mods, 2)) }
        }
        Pairs(if (bare) "Thput Mbps" else "Thput", has = ::downMbps) { FitPlain(downMbps(list[it])?.let { v -> mbps(v, bare) }, carrierInk(list[it])) }
    }
}

/**
 * Modulation per codeword, a dash for one without blocks (codeword 1 at rank 1); the carrier's single modulation if
 * the modem doesn't split codewords. [short] abbreviates ("256Q/64Q").
 */
private fun codewordModulation(carrier: DiagCarrier, slash: String = " / ", short: Boolean = false): String? {
    val words = carrier.cwModulation?.takeIf { list -> list.any { it != null } } ?: return carrier.modulation
    return words.joinToString(slash) { word -> word?.let { if (short) it.replace("QAM", "Q") else it } ?: "–" }
}

@Composable
private fun CaBlocks(list: List<DiagCarrier>, rows: RowsOf, shares: Boolean) {
    val groups = if (list.size % 2 == 1) listOf(list.take(1)) + list.drop(1).chunked(2) else list.chunked(2)
    groups.chunked(2).forEachIndexed { index, block ->
        if (index > 0) Spacer(Modifier.height(10.dp))
        CaMatrix(block.flatten(), rows, shares)
    }
}

@Composable
private fun inkOf(carrier: DiagCarrier): Color = carrierInk(carrier) ?: ModemInk.value

private fun rowName(carrier: DiagCarrier) = if (carrier.slot == 0) "P" else "S${carrier.slot}"

/** A column of the tables layout: [has] a carrier's own value for it, [cell] draws it at the weight given. */
private class TableColumn<T>(val name: String, val weight: Float, val has: (T) -> Any? = { it }, val cell: @Composable RowScope.(T, Float) -> Unit)

/**
 * A table with a row per carrier. A source with only some of the figures ([ShownRows]) gets the columns it has, and no
 * table without any.
 */
@Composable
private fun <T> CarrierTable(title: String, list: List<T>, rows: RowsOf, name: (T) -> String, ink: @Composable (T) -> Color, columns: List<TableColumn<T>>) {
    val colors = appColors
    val shown = columns.filter { column -> rows.shows("$title ${column.name}", list.any { column.has(it) != null }) }
    if (shown.isEmpty()) return
    Section(title)
    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Spacer(Modifier.width(ROW_NAME))
        for (column in shown) {
            Text(column.name, style = AppType.px11, color = colors.mutedForeground, textAlign = TextAlign.Center, maxLines = 1, modifier = Modifier.weight(column.weight))
        }
    }
    Card {
        list.forEachIndexed { index, item ->
            if (index > 0) Hairline(colors.border.copy(alpha = colors.border.alpha * 0.5f))
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(name(item), style = AppType.px11.copy(fontWeight = FontWeight(700)), color = ink(item), modifier = Modifier.width(ROW_NAME))
                for (column in shown) column.cell(this, item, column.weight)
            }
        }
    }
    Spacer(Modifier.height(6.dp))
}

@Composable
private fun RowScope.TableValue(text: String?, weight: Float, ink: Color, empty: String = "–") = Text(
    text ?: empty, style = TableNumber.copy(fontSize = 14.sp), color = if (text == null) appColors.mutedForeground else ink,
    textAlign = TextAlign.Center, maxLines = 1, modifier = Modifier.weight(weight),
)

@Composable
private fun CaTables(list: List<DiagCarrier>, rows: RowsOf, shares: Boolean) {
    val colors = appColors
    @Composable
    fun Table(title: String, vararg columns: TableColumn<DiagCarrier>) = CarrierTable(title, list, rows, ::rowName, { inkOf(it) }, columns.toList())
    fun text(name: String, weight: Float, empty: String = "–", value: (DiagCarrier) -> String?) =
        TableColumn<DiagCarrier>(name, weight, value) { carrier, width -> TableValue(value(carrier), width, inkOf(carrier), empty) }
    Table(
        "Radio",
        text("Band", 0.6f) { it.band?.let { band -> "%02d".format(band) } },
        text("BW", 0.55f) { it.bandwidthMhz?.let(::trim) },
        text("EARFCN", 1f) { it.earfcn?.toString() },
        text("PCI", 0.7f) { hideId(it.pci?.toString()) },
        TableColumn("RSRP", 1.1f) { carrier, width -> LevelBar(Level.RSRP, carrier.rsrp, carrier.rsrp?.let(::level), Modifier.weight(width)) },
        TableColumn("SINR", 1f) { carrier, width -> LevelBar(Level.SINR, carrier.sinr, carrier.sinr?.let(::level), Modifier.weight(width)) },
    )
    Table(
        "Scheduling",
        text("MIMO", 0.75f, NO_ANTENNAS.replace(" ", "")) { antennaPair(it)?.replace(" ", "") },
        text("TM", 0.45f) { it.transmissionMode?.toString() },
        text("Rank", 0.5f) { it.rank?.toString() },
        TableColumn("Mod", 1f, { it.cwModulation ?: it.modulation }) { carrier, width ->
            val modulation = codewordModulation(carrier, "/", short = true)
            FitText(
                modulation ?: "–", TableNumber.copy(fontSize = 14.sp), if (modulation == null) colors.mutedForeground else inkOf(carrier),
                Modifier.weight(width), TextAlign.Center,
            )
        },
        TableColumn("RB", 0.95f, DiagCarrier::rbs) { carrier, width -> AmountBar(carrier.rbs, 100.0, modifier = Modifier.weight(width)) },
        TableColumn("MCS", 0.9f, DiagCarrier::mcs) { carrier, width -> AmountBar(carrier.mcs, 31.0, modifier = Modifier.weight(width)) },
    )
    Table(
        "Codewords",
        TableColumn("BLER", 1f, DiagCarrier::bler) { carrier, width -> LevelBar(Level.BLER, carrier.bler, carrier.bler?.let { "${trim(it)} %" }, Modifier.weight(width)) },
        TableColumn("CQI 0/1", 1.15f, { it.cqi0 ?: it.cqi1 }) { carrier, width ->
            Row(Modifier.weight(width), horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                AmountBar(carrier.cqi0, 31.0, modifier = Modifier.weight(1f), color = CqiAmber)
                AmountBar(carrier.cqi1, 31.0, modifier = Modifier.weight(1f), color = CqiAmber)
            }
        },
        TableColumn("MCS 0/1", 1.15f, DiagCarrier::cwMcs) { carrier, width ->
            Row(Modifier.weight(width), horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                for (word in 0..1) AmountBar(carrier.cwMcs?.getOrNull(word), 31.0, modifier = Modifier.weight(1f))
            }
        },
        text("Thput", 1f) { downMbps(it)?.let(::rate) },
    )
    // A source with the rank alone says it under Scheduling.
    if (rows.all) {
        Table(
            "Ranks",
            text("Layers", 0.8f) { it.layers?.let(::trim) },
            TableColumn("Rank3", 1f) { carrier, width -> Box(Modifier.weight(width)) { Share(shareNow(carrier.ranks, 2)) } },
            TableColumn("Rank4", 1f) { carrier, width -> Box(Modifier.weight(width)) { Share(shareNow(carrier.ranks, 3)) } },
            text("Cwd0", 0.9f) { it.cwMbps?.getOrNull(0)?.let(::rate) },
            text("Cwd1", 0.9f) { it.cwMbps?.getOrNull(1)?.let(::rate) },
        )
    }
    if (shares) {
        Table(
            "Modulation",
            TableColumn("256Q", 1f, DiagCarrier::mods) { carrier, width -> Box(Modifier.weight(width)) { Share(shareNow(carrier.mods, 3)) } },
            TableColumn("64Q", 1f, DiagCarrier::mods) { carrier, width -> Box(Modifier.weight(width)) { Share(shareNow(carrier.mods, 2)) } },
        )
    }
}

private val ROW_NAME = 20.dp

internal const val NO_ANTENNAS = "– x –"

/**
 * An LTE carrier's transmit by receive antennas ("2 x 4", "– x 4"); null if both are unknown. Qualcomm reports them
 * only in readings with downlink data.
 */
internal fun antennaPair(carrier: DiagCarrier): String? =
    if (carrier.txAntennas == null && carrier.rxAntennas == null) null else "${carrier.txAntennas ?: "–"} x ${carrier.rxAntennas ?: "–"}"

@Composable
private fun AntennaPair(carrier: DiagCarrier) {
    val text = antennaPair(carrier)
    Plain(text ?: NO_ANTENNAS, if (text != null) carrierInk(carrier) else appColors.mutedForeground)
}

@Composable
private fun CaCards(list: List<DiagCarrier>, rows: RowsOf) {
    val colors = appColors
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        for (carrier in list) {
            val ink = inkOf(carrier)
            Card {
                Column(Modifier.padding(horizontal = 12.dp, vertical = 9.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(if (carrier.slot == 0) "PCC" else "SCC ${carrier.slot}", style = AppType.xs.copy(fontWeight = FontWeight(700)), color = ink, modifier = Modifier.width(48.dp))
                        Text(
                            listOfNotNull(carrier.band?.let { "B$it" }, carrier.earfcn?.let { "$it / ${hideId(carrier.pci) ?: "–"}" }, carrier.bandwidthMhz?.let { "${trim(it)} MHz" })
                                .joinToString("  ·  "),
                            style = TableNumber.copy(fontSize = 14.sp), color = ink, maxLines = 1, modifier = Modifier.weight(1f),
                        )
                        if (rows.shows("Thput", list.any { downMbps(it) != null })) Text(
                            downMbps(carrier)?.let { "${rate(it)} Mbps" } ?: "–",
                            style = TableNumber.copy(fontSize = 14.sp), color = ink, maxLines = 1,
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        LevelBar(Level.RSRP, carrier.rsrp, "RSRP ${carrier.rsrp?.let(::level) ?: "–"}", Modifier.weight(1f).barLimit(Alignment.Start))
                        LevelBar(Level.SINR, carrier.sinr, "SINR ${carrier.sinr?.let(::level) ?: "–"}", Modifier.weight(1f).barLimit())
                        if (rows.shows("BLER", list.any { it.bler != null })) {
                            LevelBar(Level.BLER, carrier.bler, "BLER ${carrier.bler?.let { "${trim(it)} %" } ?: "–"}", Modifier.weight(1f).barLimit(Alignment.End))
                        }
                    }
                    val blocks = rows.shows("RB", list.any { it.rbs != null })
                    val coding = rows.shows("MCS", list.any { it.mcs != null })
                    val quality = rows.shows("CQI", list.any { it.cqi0 != null })
                    if (blocks || coding || quality) Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (blocks) AmountBar(carrier.rbs, 100.0, "RB ${carrier.rbs?.let(::whole) ?: "–"}", Modifier.weight(1f).barLimit(Alignment.Start))
                        val mcs = carrier.cwMcs?.filterNotNull()?.ifEmpty { null }?.joinToString(" / ") { whole(it) } ?: carrier.mcs?.let(::whole)
                        if (coding) AmountBar(carrier.mcs, 31.0, "MCS ${mcs ?: "–"}", Modifier.weight(1f).barLimit())
                        val cqi = listOfNotNull(carrier.cqi0, carrier.cqi1).joinToString(" / ") { whole(it) }.ifEmpty { "–" }
                        if (quality) AmountBar(carrier.cqi0, 31.0, "CQI $cqi", Modifier.weight(1f).barLimit(Alignment.End), color = CqiAmber)
                    }
                    Text(
                        listOfNotNull(
                            antennaPair(carrier) ?: NO_ANTENNAS.takeIf { rows.all },
                            carrier.transmissionMode?.let { "TM$it" }, carrier.rank?.let { "Rank $it" }, codewordModulation(carrier),
                        ).joinToString("  ·  ").ifEmpty { "–" },
                        style = AppType.xs, color = colors.mutedForeground, maxLines = 1,
                    )
                }
            }
        }
    }
}

@Composable
internal fun CaUpPage(sim: ResolvedSim, problem: String?) {
    if (sa(sim) || nsa(sim)) {
        NrCaUpPage(sim, problem)
        return
    }
    LteCaUpPage(sim, problem)
}

/**
 * Lists the PCell and the SCells with a configured uplink (or, where the modem doesn't say, that sent in this window).
 * LTE uses at most two uplink carriers in practice, hence the plain "SCell" title. CQI is the phone's report; antennas
 * and hopping are the PUSCH's (Qualcomm).
 */
@Composable
internal fun LteCaUpPage(sim: ResolvedSim, problem: String?) {
    PageHeading("LTE CA Matrix UL")
    val list = carriers(sim).filter { it.goesUp }
    if (list.isEmpty()) {
        DiagWait(problem)
        return
    }
    val ulCa = sim.sim.diag?.ulCa
    val rows = LocalShownRows.current.of(sim)
    CaHead(sim, list) { CountChip("UL CA: ${when (ulCa) { true -> "On"; false -> "Off"; null -> "–" }}", if (ulCa == true) appColors.emerald else appColors.mutedForeground) }
    Spacer(Modifier.height(10.dp))
    val second = ModemInk.second
    @Composable
    fun Value(index: Int, text: String?) = Plain(text, carrierInk(list[index]))
    // At least two columns, so a lone PCell's bars keep their width.
    val columns = maxOf(2, list.size)
    @Composable
    fun Up(label: String, empty: String? = null, has: (DiagCarrier) -> Any? = { it }, cell: @Composable (Int) -> Unit) = Shown(rows, "UL $label", list.any { has(it) != null }) {
        MatrixLine(label, columns) { if (it < list.size) cell(it) else Plain(empty, if (empty != null) second else null) }
    }
    Card {
        MatrixTitles(if (list.size <= 2) listOf("PCell", "SCell") else list.map(::title))
        Up("EARFCN", "–") { Value(it, uplinkEarfcn(list[it])?.toString()) }
        Up("Band/Width", "– / –") { Value(it, band(list[it])) }
        Up("TxPower", has = DiagCarrier::ulPower) { LevelBar(Level.TX_POWER, list[it].ulPower, list[it].ulPower?.let { v -> "${trim(v)} dBm" }) }
        Up("PUCCH TxPower", has = DiagCarrier::ulPucch) { LevelBar(Level.TX_POWER, list[it].ulPucch, list[it].ulPucch?.let { v -> "${trim(v)} dBm" }) }
        Up("ReTx Rate", has = DiagCarrier::ulBler) { LevelBar(Level.BLER, list[it].ulBler, list[it].ulBler?.let { v -> "${trim(v)} %" }) }
        // Path loss (RS power minus RSRP), which uplink power control uses; where the modem reports it.
        if (list.any { it.pathloss != null }) Up("Pathloss", "–") { Value(it, list[it].pathloss?.let { v -> "${trim(v)} dB" }) }
        Up("RB", has = DiagCarrier::ulRbs) { AmountBar(list[it].ulRbs, 100.0) }
        if (list.any { it.ulAntennas != null }) Up("Antennas", "–") { Value(it, list[it].ulAntennas?.toString()) }
        if (list.any { it.ulHopping != null }) Up("Hopping", "–") { Value(it, list[it].ulHopping?.let { hop -> if (hop == 0) "Off" else "On" }) }
        Up("Modulation", "–", has = DiagCarrier::ulModulation) { Value(it, list[it].ulModulation) }
        Up("MCS", has = DiagCarrier::ulMcs) { AmountBar(list[it].ulMcs, 31.0) }
        Up("CQI", has = DiagCarrier::cqi0) { AmountBar(list[it].cqi0, 31.0, color = CqiAmber) }
        Up("QPSK Usage", has = DiagCarrier::ulMods) { Share(shareNow(list[it].ulMods, 1)) }
        Up("16Q Usage", has = DiagCarrier::ulMods) { Share(shareNow(list[it].ulMods, 2)) }
        Up("64Q Usage", has = DiagCarrier::ulMods) { Share(shareNow(list[it].ulMods, 3)) }
        Up("256Q Usage", has = DiagCarrier::ulMods) { Share(shareNow(list[it].ulMods, 4)) }
        Up("Throughput", "–", has = DiagCarrier::ulMbps) { FitPlain(list[it].ulMbps?.let { v -> "${rate(v)} Mbps" }, carrierInk(list[it])) }
    }
}

// ── MIMO ────────────────────────────────────────────────────────────────────

@Composable
internal fun MimoPage(sim: ResolvedSim, history: List<Sample>, problem: String?, ahead: List<Sample> = emptyList()) {
    PageHeading("${technology(sim)} MIMO")
    val list = carriers(sim)
    if (list.isEmpty()) {
        DiagWait(problem)
        return
    }
    // Asked over all carriers, not per card: every card gets the same lines.
    val rows = LocalShownRows.current.of(sim)
    val antennas = rows.shows("MIMO antennas", list.any { antennaPair(it) != null })
    val levels = mimoLevels(list, rows)
    // Names right-aligned and only as wide as the longest: four bars per line need the room.
    val measured = rememberMatrixNames(listOf("eNB Tx/Dev. Rx") + MIMO_LEVELS.map { "${it.first} #0/1" })
    CompositionLocalProvider(LocalMatrixNames provides MatrixNames(measured.width, start = false, fit = LocalMatrixNames.current.fit)) {
        for ((index, pair) in list.chunked(2).withIndex()) {
            if (index > 0) Spacer(Modifier.height(10.dp))
            Card { MimoCarriers(pair, antennas, levels, numbered = list.size > 2, noScell = list.size == 1) }
        }
    }
    val differences = list.map(::rxDifference)
    if (differences.all { it == null } && (history + ahead).none { it.rxDifferences != null }) return
    PageHeading("eNB TX Antenna Differences", under = true)
    // RX 0/1 frame timing in Ts, where the modem reports it; a smaller size because it is long.
    val timed = list.any { it.frameTiming != null }
    CompositionLocalProvider(LocalMatrixValueSize provides if (timed) 13.sp else LocalMatrixValueSize.current) {
        Card {
            // "Frame Timing Rx1/Rx2" doesn't fit as a title, so the timing column takes room from the band column.
            // Without timing the columns are even: a narrow band column shifts the table left.
            val weights = if (timed) listOf(0.6f, 0.9f, 1.5f, 0.9f) else null
            MatrixTitles(if (timed) listOf("Band", "EARFCN", "Timing Rx1/Rx2", "Difference") else listOf("Band", "EARFCN", "Difference"), named = false, weights = weights)
            for ((index, carrier) in list.withIndex()) {
                val values = listOfNotNull(
                    carrier.band?.let { "B$it" } ?: "–",
                    carrier.earfcn?.toString() ?: "–",
                    if (timed) carrier.frameTiming?.joinToString(" / ") ?: "–" else null,
                    differences[index]?.let { "${trim(it)} dB" } ?: "–",
                )
                MatrixLine(null, values.size, weights = weights) { column -> FitPlain(values[column].takeIf { it != "–" }, carrierInk(carrier)) }
            }
            if (list.size == 1) {
                MatrixLine(null, if (timed) 4 else 3, weights = weights) { column -> if (timed && column == 2) Plain("– / –", appColors.mutedForeground) else Plain(null) }
            }
            Spacer(Modifier.height(4.dp))
        }
    }
    Spacer(Modifier.height(10.dp))
    val count = maxOf(list.size, (history + ahead).maxOfOrNull { it.rxDifferences?.size ?: 0 } ?: 0)
    SeriesChart(
        history,
        List(count) { index ->
            Series("Carrier ${index + 1}", CARRIER_LINES[index % CARRIER_LINES.size], -20.0, 20.0, digits = 1) { it.rxDifferences?.getOrNull(index) }
        },
        left = listOf("20", "0", "−20"),
        ahead = ahead,
    )
}

/** A MIMO line: its name, scale and a carrier's value on a receive chain. */
internal typealias MimoLevel = Triple<String, Level, (DiagCarrier, Int) -> Double?>

private val MIMO_LEVELS: List<MimoLevel> = listOf(
    Triple("RSSI", Level.RSSI) { carrier, chain -> rssiOf(carrier, carrier.rsrpRx?.getOrNull(chain), carrier.rsrqRx?.getOrNull(chain)) },
    Triple("SINR", Level.SINR) { carrier, chain -> carrier.sinrRx?.getOrNull(chain) },
    Triple("RSRP", Level.RSRP) { carrier, chain -> carrier.rsrpRx?.getOrNull(chain) },
    Triple("RSRQ", Level.RSRQ) { carrier, chain -> carrier.rsrqRx?.getOrNull(chain) },
)

private val CARRIER_LINES = listOf(ChartColors.violet, ChartColors.red, ChartColors.blue, ChartColors.amber, ChartColors.green, ChartColors.cyan, ChartColors.orange)

/** Receive chains [carrier] has a level for. */
private fun chainsOf(carrier: DiagCarrier): Int = maxOf(carrier.rsrpRx?.size ?: 0, carrier.sinrRx?.size ?: 0, carrier.rsrqRx?.size ?: 0)

/** The level lines the source has for any chain of [list]. */
internal fun mimoLevels(list: List<DiagCarrier>, rows: RowsOf): List<MimoLevel> = MIMO_LEVELS.filter { (name, _, value) ->
    rows.shows("MIMO $name", list.any { carrier -> (0 until chainsOf(carrier)).any { value(carrier, it) != null } })
}

/** [antennas], [levels]: the lines the source has ([ShownRows]). */
@Composable
private fun MimoCarriers(pair: List<DiagCarrier>, antennas: Boolean, levels: List<MimoLevel>, numbered: Boolean, noScell: Boolean = false) {
    MatrixTitles(List(2) { column -> pair.getOrNull(column)?.let { carrier -> if (carrier.slot == 0) "PCC" else if (numbered) "SCC ${carrier.slot}" else "SCC" } ?: if (noScell) "SCC" else "" })
    if (antennas) MatrixLine("eNB Tx/Dev. Rx", 2) { column ->
        val carrier = pair.getOrNull(column)
        if (carrier != null) {
            AntennaPair(carrier)
        } else if (noScell) {
            Plain(NO_ANTENNAS, appColors.mutedForeground)
        }
    }
    val chains = pair.maxOf(::chainsOf)
    if (chains == 0) {
        Hint(stringResource(R.string.modem_mimo_none))
        return
    }
    for ((name, kind, value) in levels) {
        for (group in 0 until (chains + 1) / 2) {
            MatrixLine("$name #${group * 2}/${group * 2 + 1}", 2) { column ->
                val carrier = pair.getOrNull(column)
                if (carrier != null || noScell) {
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        for (chain in group * 2..group * 2 + 1) {
                            if (carrier == null) {
                                Box(Modifier.weight(1f).height(22.dp), contentAlignment = Alignment.Center) { Dash() }
                            } else {
                                val number = value(carrier, chain)
                                // Whole numbers, no unit: four bars per line leave no room.
                                LevelBar(kind, number, number?.let { level(Math.round(it).toDouble()) }, Modifier.weight(1f))
                            }
                        }
                    }
                }
            }
        }
    }
    Spacer(Modifier.height(6.dp))
}

@Composable
internal fun SpatialPage(sim: ResolvedSim, history: List<Sample>, problem: String?, ahead: List<Sample> = emptyList()) {
    PageHeading("${technology(sim)} MIMO Spatial")
    val first = carriers(sim).firstOrNull()
    if (first == null) {
        DiagWait(problem)
        return
    }
    val cell = sim.primary?.cell
    val names = rememberMatrixNames(listOf("Usage"))
    val rows = LocalShownRows.current.of(sim)
    Card {
        // The rank the phone reports (RI), else the one the cell transmits with.
        val rank = first.reportedRank ?: first.rank
        val heads = listOfNotNull("Spatial Rank".takeIf { rows.shows("Spatial Rank", rank != null) }, "Band")
        MatrixTitles(heads, named = false)
        MatrixLine(null, heads.size) {
            when (heads[it]) {
                "Spatial Rank" -> Plain(rank?.let { value -> "Rank $value" })
                else -> Plain(
                    cell?.bandName?.let { name -> "$name | ${bandNote(name, cell, sim) ?: ""}".trimEnd(' ', '|') },
                    if (cell != null) LocalHighlights.current.at(HighlightPlace.MATRIX).marked(null, bandKey(cell)) else null,
                )
            }
        }
        val facts = listOfNotNull(
            "TM Mode DL".takeIf { rows.shows("TM Mode DL", first.transmissionMode != null) },
            "PMI".takeIf { rows.shows("PMI", first.pmi != null) },
            "Layers".takeIf { rows.shows("Layers", first.layers != null) },
        )
        if (facts.isNotEmpty()) {
            MatrixTitles(facts, named = false)
            MatrixLine(null, facts.size) {
                when (facts[it]) {
                    "TM Mode DL" -> FitPlain(first.transmissionMode?.let(::transmissionModeName))
                    "PMI" -> Plain(first.pmi?.toString())
                    else -> Plain(first.layers?.let(::trim))
                }
            }
        }
        Shown(rows, "Rank Usage", first.ranks != null) {
            PartLine()
            CompositionLocalProvider(LocalMatrixNames provides names) {
                MatrixTitles(listOf("Rank 1", "Rank 2", "Rank 3", "Rank 4"))
                MatrixLine("Usage", 4) { Share(shareNow(first.ranks, it)) }
            }
        }
    }
    if (!rows.shows("Rank Usage", first.ranks != null)) return
    Spacer(Modifier.height(10.dp))
    SeriesChart(
        history,
        listOf(
            Series("Rank1 Usage (%)", ChartColors.blue, 0.0, 100.0) { share(it.ranks, 0) },
            Series("Rank2 Usage (%)", ChartColors.red, 0.0, 100.0) { share(it.ranks, 1) },
            Series("Rank3 Usage (%)", ChartColors.amber, 0.0, 100.0) { share(it.ranks, 2) },
            Series("Rank4 Usage (%)", ChartColors.green, 0.0, 100.0) { share(it.ranks, 3) },
        ),
        left = listOf("100", "50", "0"),
        ahead = ahead,
        summaries = listOf(ShareSummary(null, (3 downTo 0).map { index -> "Rank ${index + 1}" to { sample: Sample -> share(sample.ranks, index) } })),
    )
}

// ── Cell Configurations and Sessions ────────────────────────────────────────

@Composable
internal fun Facts(
    first: String, firstValue: String?, second: String?, secondValue: String?, third: String? = null, thirdValue: String? = null,
    fourth: String? = null, fourthValue: String? = null,
    /** Colours of the values in turn, null for the page's: a highlighted band or channel. */
    inks: List<Color?> = emptyList(),
) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 5.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Cell(first, firstValue, 1f, ink = inks.getOrNull(0))
        if (second != null) Cell(second, secondValue, 1f, ink = inks.getOrNull(1))
        if (third != null) Cell(third, thirdValue, 1f, ink = inks.getOrNull(2))
        if (fourth != null) Cell(fourth, fourthValue, 1f, ink = inks.getOrNull(3))
    }
}

@Composable
private fun NamedLines(title: String, lines: List<Pair<String, String?>>, modifier: Modifier = Modifier.fillMaxWidth(), narrow: Boolean = false) {
    val colors = appColors
    val labelWidth = if (narrow) 24.dp else 28.dp
    val labelGap = if (narrow) 6.dp else 8.dp
    Column(modifier.padding(horizontal = if (narrow) 4.dp else 12.dp, vertical = 5.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Text(title, style = AppType.px11, color = colors.mutedForeground)
        Spacer(Modifier.height(2.dp))
        // Values that don't fit shrink together (no further than FitText would): IPv4 never larger than IPv6.
        val measurer = rememberTextMeasurer()
        val values = lines.map { it.second ?: "–" }
        val widest = remember(values, measurer) { values.maxOf { measurer.measure(it, TableNumber, maxLines = 1, softWrap = false).size.width } }
        BoxWithConstraints {
            val room = constraints.maxWidth - with(LocalDensity.current) { (labelWidth + labelGap).roundToPx() }
            val share = if (constraints.hasBoundedWidth && widest > room) (room / widest.toFloat() * 0.98f).coerceIn(FIT_LEAST, 1f) else 1f
            val style = if (share < 1f) TableNumber.copy(fontSize = TableNumber.fontSize * share) else TableNumber
            Column(Modifier.width(IntrinsicSize.Max)) {
                for ((label, value) in lines) {
                    Row(Modifier.fillMaxWidth().height(22.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(label, style = AppType.px11, color = colors.mutedForeground, textAlign = TextAlign.End, maxLines = 1, modifier = Modifier.width(labelWidth))
                        Spacer(Modifier.width(labelGap))
                        Text(
                            value ?: "–", style = style, color = if (value != null) ModemInk.value else colors.mutedForeground,
                            textAlign = TextAlign.Center, maxLines = 1, modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
        }
    }
}

/** The rank and mean layers. Layers average over scheduled blocks, so a window without traffic has none. */
@Composable
private fun RankLayers(rank: Int?, layers: Double?, color: Color?) {
    if (rank == null && layers == null) {
        Plain(null, color)
        return
    }
    val size = LocalMatrixValueSize.current
    val small = size * 0.75f
    val ink = color ?: ModemInk.value
    val rankStyle = TableNumber.copy(fontSize = size)
    val chipStyle = TableNumber.copy(fontSize = small, lineHeight = 14.sp)
    fun rankText(word: Boolean) = rank?.let { if (word) "Rank $it" else "$it" } ?: "–"
    fun chipText(unit: Boolean) = buildAnnotatedString {
        append(layers?.let(::trim) ?: "–")
        if (unit) withStyle(SpanStyle(fontSize = small * 0.85f)) { append(" L") }
    }
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    BoxWithConstraints(Modifier.fillMaxWidth().height(22.dp), contentAlignment = Alignment.Center) {
        // Forms as (word "Rank", unit "L", gap): the first that fits, else the last. Measured on "Rank 0 [0.0 L]"
        // (tabular digits) so all columns of a line take the same form.
        val forms = listOf(Triple(true, true, 6.dp), Triple(true, false, 4.dp), Triple(false, false, 4.dp))
        val (word, unit, gap) = forms.firstOrNull { (word, unit, gap) ->
            val text = measurer.measure(if (word) "Rank 0" else "0", rankStyle, maxLines = 1).size.width
            val chip = measurer.measure(
                buildAnnotatedString {
                    append("0.0")
                    if (unit) withStyle(SpanStyle(fontSize = small * 0.85f)) { append(" L") }
                },
                chipStyle, maxLines = 1,
            ).size.width
            with(density) { (text + chip).toDp() } + gap + CHIP_PADDING * 2 <= maxWidth
        } ?: forms.last()
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(rankText(word), style = rankStyle, color = if (rank != null) ink else appColors.mutedForeground, maxLines = 1, softWrap = false)
            Spacer(Modifier.width(gap))
            Box(Modifier.height(17.dp).background(ink.copy(alpha = 0.15f), CircleShape).padding(horizontal = CHIP_PADDING), contentAlignment = Alignment.Center) {
                Text(chipText(unit), style = chipStyle, color = ink, maxLines = 1, softWrap = false)
            }
        }
    }
}

private val CHIP_PADDING = 6.dp

@Composable
private fun HeadroomBar(value: Double?) = LevelBar(Level.HEADROOM, value, value?.let { "${trim(it)} dB" }, rat = Rat.NR)

@Composable
private fun AmbrLines(down: String?, up: String?) = NamedLines("AMBR", listOf("DL" to down, "UL" to up))

@Composable
private fun AmbrBesideAddresses(down: String?, up: String?, ipv4: String?, ipv6: String?) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp)) {
        NamedLines("AMBR", listOf("DL" to down, "UL" to up), Modifier.weight(1f), narrow = true)
        NamedLines(
            "IP Addresses",
            listOf("IPv4" to ipv4?.let { hideId(it) }, "IPv6" to ipv6?.let { hideId(interfaceId(it)) }),
            Modifier.weight(1.4f), narrow = true,
        )
    }
}

@Composable
private fun MiddlePair(first: String, firstValue: String?, second: String, secondValue: String?) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 5.dp), horizontalArrangement = Arrangement.spacedBy(32.dp, Alignment.CenterHorizontally)) {
        PairCell(first, firstValue, Modifier.weight(1f, fill = false))
        PairCell(second, secondValue, Modifier)
    }
}

@Composable
private fun PairCell(label: String, value: String?, modifier: Modifier) {
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        FitText(label, AppType.px11, appColors.mutedForeground)
        Box(Modifier.height(22.dp), contentAlignment = Alignment.Center) {
            if (value != null) FitText(value, TableNumber, LocalValueInk.current ?: ModemInk.value) else Dash()
        }
    }
}

/** The interface ID the network assigns ("::270e:e4b1:14c9:43de"); the prefix comes later, by router advertisement. */
private fun interfaceId(raw: String): String {
    val groups = if (':' in raw) raw.split(':') else raw.filter { it.isLetterOrDigit() }.chunked(4)
    return "::" + groups.joinToString(":") { it.trimStart('0').ifEmpty { "0" } }
}

/**
 * IMS proxies: two side by side, as [Facts] halves; each on its own row where an address would have to shrink below
 * [FIT_LEAST] to fit half the row.
 */
@Composable
private fun ProxyFacts(addresses: List<String>) {
    val shown = addresses.take(2)
    if (shown.size < 2) {
        shown.firstOrNull()?.let { Facts("P-CSCF #1", it, null, null) }
        return
    }
    val measurer = rememberTextMeasurer()
    val widest = remember(shown, measurer) { shown.maxOf { measurer.measure(it, TableNumber, maxLines = 1, softWrap = false).size.width } }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        // A half of Facts' row: 12 dp padding each side, 8 dp between the cells.
        val half = with(LocalDensity.current) { ((maxWidth - 32.dp) / 2).toPx() }
        Column {
            if (widest * FIT_LEAST <= half) Facts("P-CSCF #1", shown[0], "P-CSCF #2", shown[1])
            else shown.forEachIndexed { index, address -> Facts("P-CSCF #${index + 1}", address, null, null) }
        }
    }
}

/**
 * [signalled]: the modem's signalling is read, so capability bands and the eNB [vendor] may arrive. In NSA the NR
 * leg's PSCell is shown with what EN-DC keeps on the anchor: registration (MME, TMSI), cell identity and area,
 * default bearer, IMS proxies.
 */
@Composable
internal fun ConfigPage(
    sim: ResolvedSim, sessions: SimSessions?, network: com.efira.app.modem.AndroidNetwork? = null,
    capability: CapabilityBands? = null, signalled: Boolean = false, vendor: EnbVendor? = null, frame: com.efira.app.modem.NrFrame? = null,
) {
    PageHeading("${prefix(sim)} Cell Configurations")
    val cell = sim.primary?.cell ?: return
    val name = cell.bandName
    val number = name?.filter(Char::isDigit)?.toIntOrNull()
    val lte = cell.rat == Rat.LTE
    if (cell.rat == Rat.NR) {
        NrConfigFacts(sim, cell, name, sessions, frame, vendor = madeBy(vendor), signalled = signalled) { BandLines(capability, nr = true, signalled) }
        NetworkFacts(network, sim)
        return
    }
    // The NR leg: the first NR SCell, else the modem's first NR carrier (MediaTek cells come from Android). A leg with
    // neither PCI nor ARFCN (levels only, no root) keeps the anchor's page.
    val leg = if (lte && nsa(sim)) {
        (sim.secondary.firstOrNull { it.cell.rat == Rat.NR }?.cell ?: nrCarriers(sim).firstOrNull()?.let(::legOf))?.takeIf { it.pci != null || it.arfcn != null }
    } else null
    if (leg != null) {
        // Whether NR may be added: from the anchor's SIB2, else Android's EN-DC availability (no SIB2 is read while
        // connected, so a log started in a connection has none).
        val upper = frame?.upperLayer ?: network?.endc
        NrConfigFacts(sim, leg, leg.bandName, sessions, frame?.secondary, anchor = cell, vendor = madeBy(vendor), signalled = signalled, upperLayer = upper) {
            BandLines(capability, nr = false, signalled)
        }
        NetworkFacts(network, sim)
        return
    }
    Card {
        Spacer(Modifier.height(4.dp))
        Facts(
            "Duplex Mode", number?.let { if (lte && it in 33..53) "TDD" else if (lte) "FDD" else null },
            "3GPP Band Number", name?.let { listOfNotNull(bandLabel(it), bandNote(it, cell, sim)).joinToString(" | ") },
            inks = listOf(null, LocalHighlights.current.at(HighlightPlace.CONFIG).marked(null, bandKey(cell))),
        )
        MmeFacts(sessions)
        if (lte) Facts("Phy Cell ID", hideId(cell.pci?.toString()), "PhyCellID Group", hideId(cell.pci?.let { (it / 3).toString() }), "PhyID", hideId(cell.pci?.let { (it % 3).toString() }))
        val frequency = if (lte) cell.arfcn?.let(::lteDownlinkMhz) else null
        Facts(
            if (lte) "EARFCN / Frequency DL" else "ARFCN", cell.arfcn?.let { channel -> if (frequency != null) "$channel / ${trim(frequency)} MHz" else channel.toString() },
            "BandWidth DL", cell.bandwidthKhz?.let { "${trim(it / 1000.0)} MHz" },
            inks = listOf(LocalHighlights.current.at(HighlightPlace.CONFIG).marked(null, null, channelKey(cell))),
        )
        CellIdFacts(cell, madeBy(vendor), vendorRow = signalled)
        // Rx1/Rx2 frame timing of the PCell and first SCell, where the modem reports it (Qualcomm).
        val timing = carriers(sim)
        for ((slot, prefix) in listOf(0 to "", 1 to "S1 ")) {
            val ts = timing.firstOrNull { it.slot == slot }?.frameTiming ?: continue
            Facts("${prefix}Frame Timing Rx1", "${ts[0]} Ts", "${prefix}Frame Timing Rx2", "${ts[1]} Ts")
        }
        // SIB2's deltaFList-PUCCH, formats 1 / 1b / 2 / 2a / 2b in dB. Kept per eNB: its cells broadcast the same list.
        AreaSessionFacts(cell, sessions, if (lte && signalled) "DeltaF PUCCH" to vendor?.clues?.deltaF?.joinToString("/") else null)
        BandLines(capability, nr = false, signalled)
        Spacer(Modifier.height(4.dp))
    }
    NetworkFacts(network, sim)
}

/** A modem NR carrier as a cell of the NR leg, for when no cell is listed for it. */
private fun legOf(carrier: DiagNrCarrier) = com.efira.app.modem.RadioCell(
    rat = Rat.NR, role = CellRole.SECONDARY, pci = carrier.pci, arfcn = carrier.arfcn.toInt(),
    band = carrier.band?.takeIf { it > 0 }, bandwidthKhz = carrier.bandwidthMhz?.let { it * 1000 },
    rsrp = carrier.rsrp, rsrq = carrier.rsrq, sinr = carrier.sinr, beam = carrier.ssb,
)

/**
 * The likely eNB (NR: gNB) vendor, "~" marking an estimate. Null until a SIB2 or SIB3 of the eNB is seen (NR: a SIB1
 * of the cell or a same-gNB neighbour); "Unknown" if they match none (NR: only Huawei and Samsung are known).
 */
private fun madeBy(vendor: EnbVendor?): String? = vendor?.let { known -> known.vendor?.let { "~" + it.title } ?: if (known.seen) "Unknown" else null }

@Composable
private fun MmeFacts(sessions: SimSessions?) {
    val guti = sessions?.guti ?: return
    Facts("MME Group", guti.mmeGroup, "MME Code", guti.mmeCode, "TMSI", hideId("H:" + guti.tmsi.uppercase()))
}

@Composable
private fun CellIdFacts(cell: com.efira.app.modem.RadioCell, made: String?, vendorRow: Boolean) {
    val lte = cell.rat == Rat.LTE
    val ids = LocalIdFormats.current
    // A Starlink satellite's cell: the satellite's catalogue name and the beam label in place of eNB and cell.
    val beam = com.efira.app.modem.Satellite.starlink(cell)
    Facts(
        "Cell ID", hideId(cell.cellId?.let { ids.whole(cell.rat, it) }),
        if (beam != null) "Satellite/Beam" else if (lte) "eNB/Cell" else null,
        hideId(beam?.let { "${it.name} / ${it.beam}" } ?: cell.cellId?.takeIf { lte }?.let(ids::lteSplit)),
        if (lte && vendorRow && beam == null) "Vendor" else null, made,
    )
}

/** [beside]: a third fact beside the PLMN and area, from the cell's SIB2, as label to value. */
@Composable
private fun AreaSessionFacts(cell: com.efira.app.modem.RadioCell, sessions: SimSessions?, beside: Pair<String, String?>? = null) {
    val ids = LocalIdFormats.current
    Facts(
        "PLMN", if (cell.mcc != null) "${cell.mcc} / ${cell.mnc}" else null, ids.areaLabel(cell.rat), hideId(cell.tac?.let { ids.area(cell.rat, it) }),
        beside?.first, beside?.second,
    )
    // A default bearer, else one known only from a modification that gave its connection's APN-AMBR.
    val main = sessions?.bearers?.let { list -> list.firstOrNull { it.default == true } ?: list.firstOrNull { it.default == null && (it.ambrDown != null || it.ambrUp != null) } }
    if (main != null) {
        Facts("APN", main.apn, null, null)
        AmbrLines(main.ambrDown, main.ambrUp)
    }
    ProxyFacts(sessions?.bearers.orEmpty().flatMap { it.pcscf }.distinct())
}

/**
 * The bands the network's last UE Capability Enquiry requested and those the phone's UE Capability Information
 * reported; dashes until they arrive (the enquiry comes at registration). The modem's own band list is left out: the
 * phone reports the same bands.
 */
@Composable
private fun BandLines(capability: CapabilityBands?, nr: Boolean, signalled: Boolean) {
    if (!signalled && capability == null) return
    val lines = listOf(
        "NW requested" to capability?.let { bandGroups(nr, it.requestedLte, it.requestedNr) },
        "UE reported" to capability?.let { bandGroups(nr, it.reportedLte?.ifEmpty { null }, it.reportedNr?.ifEmpty { null }) },
    )
    PartLine()
    val labelStyle = AppType.px11
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val labelWidth = with(density) { lines.maxOf { measurer.measure(it.first, labelStyle, maxLines = 1).size.width }.toDp() }
    // One width for the RAT tags of both lines, so every band list starts at the same edge.
    val ratWidth = with(density) { BAND_RATS.maxOf { measurer.measure(it, labelStyle, maxLines = 1).size.width }.toDp() }
    Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        for ((label, groups) in lines) {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(label, style = labelStyle, color = appColors.mutedForeground, maxLines = 1, modifier = Modifier.width(labelWidth).alignByBaseline())
                // The enquiry arrives once per registration: crossfade, the height following.
                androidx.compose.animation.AnimatedContent(
                    groups,
                    transitionSpec = {
                        androidx.compose.animation.fadeIn(tween(SHAPE_IN_MS, delayMillis = SHAPE_IN_DELAY_MS)) togetherWith
                            androidx.compose.animation.fadeOut(tween(SHAPE_OUT_MS)) using androidx.compose.animation.SizeTransform(clip = false)
                    },
                    modifier = Modifier.weight(1f).alignByBaseline(),
                    label = "capability-bands",
                ) { shown -> BandGroups(shown, ratWidth) }
            }
        }
    }
}

private val BAND_RATS = listOf("LTE", "NR")

/**
 * One line per RAT, its tag in a column of [ratWidth]; a group without a tag spans the whole line. Null bands: the RAT
 * was asked without a band filter, written in the dash's grey since it is no list.
 */
@Composable
private fun BandGroups(groups: List<Pair<String?, String?>>?, ratWidth: Dp) {
    val bandStyle = AppType.xs.copy(fontFeatureSettings = "tnum")
    if (groups == null) {
        Text("–", style = bandStyle, color = appColors.mutedForeground)
        return
    }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        for ((rat, bands) in groups) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (rat != null) {
                    Text(rat, style = AppType.px11, color = appColors.mutedForeground, maxLines = 1, modifier = Modifier.width(ratWidth).alignByBaseline())
                }
                Text(
                    bands ?: "No filter", style = bandStyle, color = if (bands != null) ModemInk.value else appColors.mutedForeground,
                    modifier = Modifier.weight(1f).alignByBaseline(),
                )
            }
        }
    }
}

/**
 * Both RATs' bands as (RAT, bands), the page's RAT first. Null bands for a RAT requested without a band filter, once
 * and untagged when no RAT has one; null if neither is known.
 */
private fun bandGroups(nr: Boolean, lte: List<Int>?, nrBands: List<Int>?): List<Pair<String?, String?>>? {
    val both = listOf(BAND_RATS[0] to lte?.map { "$it" }, BAND_RATS[1] to nrBands?.map { "n$it" })
    val groups = (if (nr) both.reversed() else both).mapNotNull { (rat, bands) -> bands?.let { rat to it } }
    if (groups.isEmpty()) return null
    if (groups.all { it.second.isEmpty() }) return listOf(null to null)
    return groups.map { (rat, bands) -> rat to bands.ifEmpty { null }?.joinToString(", ") }
}

/** Network state any app can read from Android (no root), then the operator's carrier config for the SIM. */
@Composable
private fun NetworkFacts(network: com.efira.app.modem.AndroidNetwork?, sim: ResolvedSim) {
    if (network == null || network.empty) return
    fun yes(value: Boolean?) = value?.let { if (it) "Yes" else "No" }
    val voice = network.voice
    val data = network.data
    Spacer(Modifier.height(10.dp))
    Card {
        TitleChip("Network", ModemInk.second)
        Facts(
            "CS (voice)", voice?.state, "PS (data)", data?.state,
            "Selection", network.manual?.let { if (it) "Manual" else "Auto" },
        )
        listOfNotNull(voice?.takeIf { it.reject != null }?.let { "CS" to it }, data?.takeIf { it.reject != null }?.let { "PS" to it }).forEach { (domain, registration) ->
            Facts("$domain reject", registration.text.substringAfter(", "), null, null)
        }
        Facts("NR State", network.nrState, "NR Range", network.nrRange, "EN-DC", network.endc?.let { if (it) "Available" else "No" }, "DCNR", network.dcnrRestricted?.let { if (it) "Restricted" else "Allowed" })
        Facts("VoPS", yes(network.vops), "Emergency Bearer", yes(network.emergencyBearer), "IMS", network.ims?.let { if (it) "Registered" else "No" }, "IMS Voice", yes(network.imsVoice))
        // The modem's last carrier count, NSA's NR included (Android shows that nowhere else). It's stale when idle, so
        // it shows only during a connection (AndroidSource; in older logs, while the cells list an SCell). The widths
        // from the same list lag the cells (20 MHz for a 10 MHz B20 SCell), so they're not shown.
        val carriers = sim.sim.carriers.takeIf { sim.sim.diag == null } ?: network.bandwidthsKhz.size.takeIf { it > 1 && sim.secondary.isNotEmpty() }
        // The registration's CA bands lag the cells too: shown only when the cells list no LTE SCell.
        val bands = network.caBands.takeIf { it.isNotEmpty() && sim.secondary.none { it.cell.rat == Rat.LTE } }
        Facts("LTE CA Bands", bands?.joinToString(" + ") { "B$it" }, "Carriers", carriers?.toString(), "Status Bar", network.icon)
        val service = listOfNotNull("Satellite".takeIf { network.satellite == true }, "Emergency calls only".takeIf { network.emergencyOnly == true })
        if (service.isNotEmpty()) Facts("Service", service.joinToString(" · "), null, null)
        Spacer(Modifier.height(4.dp))
    }
    val config = network.config ?: return
    Spacer(Modifier.height(10.dp))
    Card {
        TitleChip("Operator Config", ModemInk.second)
        Facts("5G NSA", yes(config.nsa), "5G SA", yes(config.sa), "VoWiFi", yes(config.vowifi))
        Facts("VoLTE", yes(config.volte), "VoNR", yes(config.vonr), null, null)
        Spacer(Modifier.height(4.dp))
    }
}

/** The GUTI and EPS bearers, as NAS signalling named them. */
@Composable
internal fun SessionsPage(sessions: SimSessions?, standalone: Boolean = false, ims: com.efira.app.modem.qc.DebugIms? = null) {
    if (standalone) {
        NrSessionsPage(sessions, ims)
        return
    }
    PageHeading("EUTRA Sessions")
    ims?.let { ImsCard(it) }
    val guti = sessions?.guti
    if (guti != null) {
        Card { Facts("GUTI", "${guti.plmn.replace('-', ' ')} ${guti.mmeGroup} ${guti.mmeCode} ${hideId("H:" + guti.tmsi.uppercase())}", null, null) }
        Spacer(Modifier.height(10.dp))
    }
    // A bearer set up or released: crossfade, the height following. New values of the same bearers update in place.
    SessionsShape(sessions?.bearers.orEmpty(), { it.identity }, "eutra-sessions") { bearers ->
        if (bearers.isEmpty()) Hint(stringResource(R.string.modem_sessions_none))
        for ((index, bearer) in bearers.withIndex()) {
            if (index > 0) Spacer(Modifier.height(10.dp))
            Card {
                TitleChip("Session #${index + 1}", ModemInk.second)
                // Known bearers are set up and not yet released, so always "Active". One known only from a modification
                // leaves its kind, APN and addresses as dashes.
                Facts("Context", bearer.default?.let { if (it) "Default" else "Dedicated" }, "QCI", bearer.qci, "BearerID", bearer.identity.toString(), "State", "Active")
                if (bearer.default != false) {
                    Facts("APN", bearer.apn, null, null)
                    AmbrBesideAddresses(bearer.ambrDown, bearer.ambrUp, bearer.ipv4, bearer.ipv6)
                } else {
                    Facts("Linked bearer", bearer.linked?.toString(), null, null)
                }
                Spacer(Modifier.height(4.dp))
            }
        }
    }
}

/** A list of session cards that crossfades when an item comes or goes (by [id]) and updates in place otherwise. */
@Composable
private fun <T> SessionsShape(items: List<T>, id: (T) -> Any, label: String, content: @Composable (List<T>) -> Unit) {
    androidx.compose.animation.AnimatedContent(
        items,
        transitionSpec = {
            androidx.compose.animation.fadeIn(tween(SHAPE_IN_MS, delayMillis = SHAPE_IN_DELAY_MS)) togetherWith
                androidx.compose.animation.fadeOut(tween(SHAPE_OUT_MS)) using androidx.compose.animation.SizeTransform(clip = false)
        },
        contentKey = { list -> list.map(id) },
        label = label,
    ) { shown -> Column { content(shown) } }
}

/**
 * Data connections as Android telephony holds them, read as the shell user through Shizuku. Not the network's
 * bearers: their IDs and rates need signalling.
 */
@Composable
internal fun DataLinksPage(
    sessions: SimSessions?,
    /** The SIM's current data RAT (Android network type) while registered. */
    dataRat: Int? = null,
) {
    PageHeading("Sessions")
    val links = sessions?.links.orEmpty()
    if (links.isEmpty()) {
        Hint(stringResource(R.string.modem_links_none))
        return
    }
    for ((index, link) in links.withIndex()) {
        if (index > 0) Spacer(Modifier.height(10.dp))
        DataLinkCard(index, link, dataRat)
    }
}

/** One of Android's data connections; [standalone]: on the 5G SA page, where the APN is the DNN. */
@Composable
private fun DataLinkCard(index: Int, link: com.efira.app.modem.DataLink, dataRat: Int?, standalone: Boolean = false) {
    Card {
        TitleChip("Session #${index + 1}", ModemInk.second)
        val state = when (link.state) {
            "CONNECTED" -> "Active"
            "DISCONNECTED" -> "Failed"
            // Moving between LTE and Wi-Fi (Android's DATA_HANDOVER_IN_PROGRESS); its own name doesn't fit the column.
            "HANDOVERINPROGRESS", "HANDOVER_IN_PROGRESS" -> "Handover"
            else -> link.state.lowercase().replaceFirstChar(Char::uppercase)
        }
        val use = MAIN_USES.firstOrNull { it in link.types } ?: link.types.firstOrNull()
        // NrQos carries a 5QI, EpsQos a QCI; where the source doesn't say (older logs), the connection's RAT decides.
        val nr = link.nrQos ?: (standalone || link.network == "NR")
        fun qosClass(nrQos: Boolean) = if (nrQos) "5QI" else "QCI"
        // Logs of older builds keep the 0 a radio gives for no class.
        Facts("Type", use, qosClass(nr), link.qci?.takeIf { it != "0" }, "RAT", link.ratNow(dataRat)?.replace('_', ' '), "State", state)
        // Android hides a connection's APN from apps: shown only when read through Shizuku or root.
        if (link.apn != null) Facts(if (standalone) "DNN" else "APN", link.apn, null, null)
        // Dedicated bearers: the guaranteed bit rate, else the maximum.
        for (flow in link.flows) {
            fun rate(guaranteed: Int?, most: Int?) = (guaranteed ?: most)?.let { "$it kbps" }
            Facts("Dedicated", "#${flow.id}", qosClass(flow.nrQos ?: nr), flow.qci, "DL", rate(flow.guaranteedDownKbps, flow.maxDownKbps), "UL", rate(flow.guaranteedUpKbps, flow.maxUpKbps))
        }
        if (link.ipv4 != null || link.ipv6 != null) {
            NamedLines("IP Addresses", listOf("IPv4" to link.ipv4?.let { hideId(it) }, "IPv6" to link.ipv6?.let { hideId(it) }))
        }
        if (link.dns.isNotEmpty()) NamedLines("DNS", link.dns.take(2).mapIndexed { number, address -> "#${number + 1}" to address })
        ProxyFacts(link.pcscf)
        if (link.iface != null || link.mtu != null) Facts("Interface", link.iface, "MTU", link.mtu?.toString())
        link.failCause?.let { Facts("Fail cause", it.replace('_', ' ').lowercase().replaceFirstChar(Char::uppercase), null, null) }
        Spacer(Modifier.height(4.dp))
    }
}

private val MAIN_USES = listOf("default", "ims", "emergency", "mms", "supl", "dun", "xcap", "fota", "cbs", "ia")

/**
 * From Android telephony as the shell user (Shizuku): the modem's link capacity estimate and its activity at Android's
 * five TX power levels, RX, idle and sleep. Activity is modem-wide, the same for each SIM.
 */
@Composable
internal fun ShellDataPage(stats: com.efira.app.modem.ShellStats?, heading: Boolean = true, rates: com.efira.app.modem.AndroidRates? = null) {
    if (heading) PageHeading("Data Metrics")
    val span = stats?.spanMs ?: 0L
    fun capacity(kbps: Int) = if (kbps >= 1000) "${rate(kbps / 1000.0)} Mbps" else "$kbps kbps"
    // Mobile data rates and Android's link estimate, readable by any app.
    val moving = rates != null && (rates.downKbps != null || rates.estimateDownKbps != null || rates.estimateUpKbps != null)
    if (moving) {
        if (!heading) Spacer(Modifier.height(10.dp))
        Card {
            TitleChip("Throughput", ModemInk.second)
            Facts("Downlink", rates?.downKbps?.let(::capacity), "Uplink", rates?.upKbps?.let(::capacity))
            if (rates?.estimateDownKbps != null || rates?.estimateUpKbps != null) {
                Facts("Est. Downlink", rates?.estimateDownKbps?.let(::capacity), "Est. Uplink", rates?.estimateUpKbps?.let(::capacity))
            }
            Spacer(Modifier.height(4.dp))
        }
    }
    if (stats == null || (stats.downKbps == null && stats.upKbps == null && span == 0L)) {
        if (heading && !moving) Hint(stringResource(R.string.modem_shell_stats_none))
        return
    }
    if (!heading || moving) Spacer(Modifier.height(10.dp))
    if (stats.downKbps != null || stats.upKbps != null) {
        Card {
            TitleChip("Link capacity", ModemInk.second)
            Facts("Downlink", stats.downKbps?.let(::capacity), "Uplink", stats.upKbps?.let(::capacity))
            Spacer(Modifier.height(4.dp))
        }
        Spacer(Modifier.height(10.dp))
    }
    if (span > 0) {
        // Capped at 100 %: the modem's counters can slightly exceed the wall-clock span.
        fun share(ms: Long?) = ms?.let { (it * 100.0 / span).coerceAtMost(100.0) }
        fun percent(value: Double?) = value?.let { "${trim(it)} %" }
        Card {
            TitleChip("Modem activity", ModemInk.second)
            // Some modems (Qualcomm) account only for busy time: no idle or sleep share then.
            val rest = stats.restAccounted
            Facts(
                "Sending", percent(share(stats.txMs.sum())), "Receiving", percent(share(stats.rxMs)),
                "Idle", percent(share(stats.idleMs).takeIf { rest }), "Asleep", percent(share(stats.sleepMs).takeIf { rest }),
            )
            val sending = stats.txMs.sum()
            if (sending > 0) {
                MatrixTitles(listOf("TX time"))
                stats.txMs.forEachIndexed { level, ms ->
                    val part = ms * 100.0 / sending
                    MatrixLine(com.efira.app.modem.ShellStats.TX_LEVELS.getOrElse(level) { "Level $level" }, 1) { AmountBar(part, 100.0, percent(part)) }
                }
            }
            Spacer(Modifier.height(4.dp))
        }
    }
}

// ── Standalone NR (SA) ──────────────────────────────────────────────────────

/**
 * The cell group's throughput per layer. PHY is the transport block rate: summed over carriers where the modem counts
 * per carrier (Qualcomm, both ways), else the PCell's group-wide figure (Shannon; uplink from helper v22).
 */
@Composable
private fun LayerRates(diag: DiagStats) {
    // PHY shows 0 rather than a dash while no blocks arrive, as on the matrix.
    LayerRatesCard(diag.nrLayers, diag.nrPhyDown ?: 0.0, diag.nrPhyUp ?: 0.0)
}

/** NR's rate and transmit power as a whole, from a source that has them by no layer and no carrier. */
@Composable
private fun NrTotals(diag: DiagStats, rows: RowsOf) {
    val power = diag.totals?.nrTxPower
    val known = diag.nrDownMbps != null || diag.nrUpMbps != null || power != null
    Shown(rows, "SA totals", known) {
        Card {
            MatrixTitles(listOf("Downlink", "Uplink"))
            Shown(rows, "SA Throughput", diag.nrDownMbps != null || diag.nrUpMbps != null) {
                MatrixLine("Throughput", 2) { Plain((if (it == 0) diag.nrDownMbps else diag.nrUpMbps)?.let { v -> mbpsText(v, diag) }) }
            }
            Shown(rows, "SA TxPower", power != null) {
                MatrixLine("TxPower", 2) { column -> if (column == 0) Plain(null) else LevelBar(Level.TX_POWER, power, power?.let { "${trim(it)} dBm" }, rat = Rat.NR) }
            }
        }
        Spacer(Modifier.height(10.dp))
    }
}

/**
 * In NSA, the downlink of each technology by layer. LTE's needs per-layer LTE counts (Qualcomm; Shannon from helper v21,
 * whose MAC is the PHY counter), its PHY is every LTE carrier's. LTE PDCP is LTE-only traffic: the split bearer's PDCP,
 * carrying both legs, counts as NR's.
 */
@Composable
private fun LegRates(diag: DiagStats) {
    fun mbps(value: Double?) = value?.let { "${rate(it)} Mbps" }
    val lte = diag.lteLayers
    val nr = diag.nrLayers
    // 0 while nothing arrives; unknown where only the layers above counted something (Shannon without PHY records).
    val nrPhy = diag.nrPhyDown ?: 0.0.takeIf { (nr?.macDown ?: 0.0) == 0.0 }
    Card {
        MatrixTitles(listOf("LTE", "NR"))
        MatrixLine("PDCP Thput", 2) { Plain(mbps(if (it == 0) lte?.pdcpDown else nr?.pdcpDown)) }
        MatrixLine("RLC Thput", 2) { Plain(mbps(if (it == 0) lte?.rlcDown else nr?.rlcDown)) }
        MatrixLine("MAC Thput", 2) { Plain(mbps(if (it == 0) lte?.macDown else nr?.macDown)) }
        MatrixLine("Phy. Thput", 2) { Plain(mbps(if (it == 0) diag.lteDownMbps else nrPhy)) }
    }
}

/** [LegRates] of a source with one rate and one power for each technology ([NrTotals]). */
@Composable
private fun LegTotals(diag: DiagStats, rows: RowsOf) {
    val down = listOf(diag.lteDownMbps, diag.nrDownMbps)
    val up = listOf(diag.lteUpMbps, diag.nrUpMbps)
    val powers = listOf(diag.totals?.lteTxPower, diag.totals?.nrTxPower)
    fun known(values: List<Double?>) = values.any { it != null }
    Shown(rows, "DC totals", known(down) || known(up) || known(powers)) {
        Card {
            MatrixTitles(listOf("LTE", "NR"))
            Shown(rows, "DC Thput", known(down)) { MatrixLine("Thput DL", 2) { Plain(down[it]?.let { v -> mbpsText(v, diag) }) } }
            Shown(rows, "DC Thput UL", known(up)) { MatrixLine("Thput UL", 2) { Plain(up[it]?.let { v -> mbpsText(v, diag) }) } }
            Shown(rows, "DC TxPower", known(powers)) {
                MatrixLine("TxPower", 2) { LevelBar(Level.TX_POWER, powers[it], powers[it]?.let { v -> "${trim(v)} dBm" }, rat = if (it == 0) Rat.LTE else Rat.NR) }
            }
        }
        Spacer(Modifier.height(10.dp))
    }
}

@Composable
private fun LayerRatesCard(layers: com.efira.app.modem.qc.NrLayerRates?, phyDown: Double?, phyUp: Double?) {
    fun mbps(value: Double?) = value?.let { "${rate(it)} Mbps" }
    Card {
        MatrixTitles(listOf("Downlink", "Uplink"))
        MatrixLine("PDCP Thput", 2) { Plain(mbps(if (it == 0) layers?.pdcpDown else layers?.pdcpUp)) }
        MatrixLine("RLC Thput", 2) { Plain(mbps(if (it == 0) layers?.rlcDown else layers?.rlcUp)) }
        MatrixLine("MAC Thput", 2) { Plain(mbps(if (it == 0) layers?.macDown else layers?.macUp)) }
        MatrixLine("Phy. Thput", 2) { Plain(mbps(if (it == 0) phyDown else phyUp)) }
    }
}

/** NR's downlink carriers: the cell group's on SA, the NR leg's beside LTE. */
@Composable
internal fun NrCaDownPage(sim: ResolvedSim, problem: String?) {
    val leg = !sa(sim)
    PageHeading(if (leg) "NSA CA Matrix DL" else "SA CA Matrix DL")
    val list = nrCarriers(sim)
    if (list.isEmpty()) {
        // NSA without an NR carrier: the leg isn't added yet, or was dropped.
        if (leg && sim.sim.diag != null) Hint(stringResource(R.string.modem_dc_no_nr)) else DiagWait(problem)
        return
    }
    // Per-carrier rates, grants and PHY (Qualcomm; Shannon from helper v26).
    val byCarrier = sim.sim.diag?.let { it.nrRatesByCarrier || it.nrDownByCarrier } == true
    val names = MatrixNames(maxOf(LABEL_WIDTH, rememberMatrixNames(listOf("ARFCN/PCI/Beam")).width), start = false, fit = LocalMatrixNames.current.fit)
    CompositionLocalProvider(LocalMatrixNames provides names) { NrCaDown(sim, list, byCarrier, leg) }
    // Without per-carrier figures (Shannon) the modem counts the group as one: say so.
    if (!byCarrier && sim.sim.diag?.ratesMeasured != false) Hint(stringResource(if (leg) R.string.modem_nsa_group_note else R.string.modem_sa_group_note))
}

/** CSI-RSRP: Android's for the PCell, else the modem's per carrier ([DiagNrCarrier.csiRsrp]). */
private fun nrCsiRsrp(sim: ResolvedSim, carrier: DiagNrCarrier): Double? =
    sim.primary?.cell?.takeIf { it.rat == Rat.NR && carrier.pcell == true && (it.pci == null || it.pci == carrier.pci) }?.csiRsrp ?: carrier.csiRsrp

@Composable
private fun NrCaDown(sim: ResolvedSim, list: List<DiagNrCarrier>, byCarrier: Boolean, leg: Boolean) {
    val rows = LocalShownRows.current.of(sim)
    sim.sim.diag?.let { diag ->
        if (!diag.ratesMeasured) {
            if (leg) LegTotals(diag, rows) else NrTotals(diag, rows)
        } else {
            if (leg) LegRates(diag) else LayerRates(diag)
            Spacer(Modifier.height(10.dp))
        }
    }
    val titles = nrTitles(list, leg)
    val measured = sim.sim.diag?.ratesMeasured != false
    val carriers = list.mapIndexed { index, carrier -> NrShown(carrier, index, titles[index], nrCsiRsrp(sim, carrier), single = list.size == 1, measured = measured) }
    // Crossfade only for another layout, as on the LTE matrix; carriers added or dropped show at once.
    androidx.compose.animation.AnimatedContent(
        LocalCaLayout.current to carriers,
        transitionSpec = {
            androidx.compose.animation.fadeIn(tween(SHAPE_IN_MS, delayMillis = SHAPE_IN_DELAY_MS)) togetherWith
                androidx.compose.animation.fadeOut(tween(SHAPE_OUT_MS)) using null
        },
        contentKey = { (layout, _) -> layout },
        label = "nr-ca-shape",
    ) { (layout, shown) ->
        Column {
            when (layout) {
                CaLayout.ONE_BLOCK -> CarrierLines(shown) {
                    NrCaMatrix(it.carriers, byCarrier, rows, chip = it.first, total = shown.size, span = it.columns.takeIf { n -> n < shown.size }, bare = it.tight)
                }
                CaLayout.TWO_COLUMNS -> NrCaBlocks(shown, byCarrier, rows)
                CaLayout.TABLES -> NrCaTables(shown, byCarrier, rows)
                CaLayout.CARDS -> NrCaCards(shown, byCarrier, rows)
            }
        }
    }
}

private class NrShown(val carrier: DiagNrCarrier, val index: Int, val title: String, val csiRsrp: Double? = null, val single: Boolean = false, val measured: Boolean = true) {
    val primary: Boolean get() = carrier.pcell == true

    /** The carrier if its rates and grants are per carrier (Qualcomm), else only the PCell: it holds the group's. */
    fun own(byCarrier: Boolean): DiagNrCarrier? = carrier.takeIf { byCarrier || primary }

    /** [own] where the source counts rates at all ([DiagStats.ratesMeasured]). */
    fun rates(byCarrier: Boolean): DiagNrCarrier? = own(byCarrier)?.takeIf { measured }

    /**
     * TP/PRB: bits per resource block per grant (PHY rate ÷ grants per second ÷ mean RBs). Only when all three are the
     * carrier's own: the group's rate over one cell's RBs would describe no carrier.
     */
    fun tpPrb(byCarrier: Boolean): Double? = carrier.takeIf { byCarrier || single }?.dlTpPrb
}

/** [whole]: without the tenths, for the narrowest columns ([CarrierBlock.tight]). */
private fun bits(value: Double, whole: Boolean = false): String = String.format(Locale.US, if (whole) "%.0f bits" else "%.1f bits", value)

/**
 * An NR carrier's MIMO, in SA and NSA: CSI-RS ports from RRC × receive antennas, "-" for an unknown count ("- x 4").
 * Antennas: the count most blocks used on Qualcomm (can be six on n78), the chains with an RSRP on Shannon.
 */
private fun nrPortsMimo(carrier: DiagNrCarrier): String? =
    if (carrier.csiPorts == null && carrier.rxAntennas == null) null else "${carrier.csiPorts ?: "-"} x ${carrier.rxAntennas ?: "-"}"

private fun nrArfcnPciBeam(carrier: DiagNrCarrier, slash: String = " / "): String =
    "${carrier.arfcn}$slash${hideId(carrier.pci) ?: "–"}$slash${carrier.ssb ?: "–"}"

@Composable
private fun nrInk(shown: NrShown): Color? = carrierInk(shown.carrier, if (shown.primary) null else carrierInk(shown.index.coerceAtLeast(1)))

/** MAC rate per carrier where counted so (Qualcomm), else the group's on the PCell only. [bare]: without the unit. */
private fun nrRate(shown: NrShown, byCarrier: Boolean, bare: Boolean = false): String? = shown.rates(byCarrier)?.let { mbps(it.dlMacMbps ?: it.mbps, bare) }

/** PHY rate, likewise: every scheduled block, retransmissions and failures included. */
private fun nrPhyRate(shown: NrShown, byCarrier: Boolean, bare: Boolean = false): String? = shown.rates(byCarrier)?.dlPhyMbps?.let { mbps(it, bare) }

private fun mbps(value: Double, bare: Boolean): String = if (bare) rate(value) else "${rate(value)} Mbps"

/** A rate line's name where the unit leaves the values ([CarrierBlock.tight]). */
private fun rateName(layer: String, bare: Boolean): String = if (bare) "$layer Mbps" else "$layer Thput"

private fun dbm(value: Double?, bare: Boolean, text: (Double) -> String = ::level): String? = value?.let { if (bare) text(it) else "${text(it)} dBm" }

/** A power line's name, likewise. */
private fun dbmName(label: String, bare: Boolean): String = if (bare) "$label dBm" else label

/** Value size in a matrix of [columns]. */
private fun matrixValueSize(columns: Int) = when { columns <= 2 -> 15.sp; columns == 3 -> 14.sp; else -> 13.sp }

@Composable
private fun NrCaMatrix(
    list: List<NrShown>, byCarrier: Boolean, rows: RowsOf, pairs: Boolean = false, firstAlone: Boolean = false, chip: Boolean = true, total: Int = list.size,
    /** Column count of a block where the carriers take several ([CarrierLines]); a shorter last one leaves the rest empty. */
    span: Int? = null,
    /** Units go into the lines' names ([CarrierBlock.tight]). */
    bare: Boolean = false,
) {
    val second = ModemInk.second
    val single = !pairs && span == null && list.size == 1
    val columns = when {
        pairs -> 2
        single -> 2
        else -> span ?: list.size
    }
    // From four columns on, the width drops "MHz" ("n261 / 100") and the ARFCN goes above PCI and beam: FR2's seven
    // digits don't fit otherwise.
    val narrow = !pairs && columns >= 4
    @Composable
    fun Value(index: Int, text: String?) = FitPlain(text, nrInk(list[index]))
    @Composable
    fun Line(label: String, empty: String = "–", has: (NrShown) -> Any? = { it }, cell: @Composable (Int) -> Unit) = Shown(rows, label, list.any { has(it) != null }) {
        if (pairs) MatrixPairs(label, list.size, columns = columns, firstAlone = firstAlone, cell = cell)
        else MatrixLine(label, columns) { column ->
            when {
                column < list.size -> cell(column)
                span != null -> Spacer(Modifier.height(22.dp))
                else -> Plain(empty, second)
            }
        }
    }
    // From three columns on, no spaces around the slash: NR-ARFCNs have six digits ("156510/424").
    val slash = if (columns >= 3) "/" else " / "
    val titles = when {
        single -> listOf(list[0].title, "SCell")
        pairs -> {
            val groups = if (firstAlone) listOf(list.take(1)) + list.drop(1).chunked(2) else list.chunked(2)
            groups.map { group -> group.joinToString("/") { it.title }.replace("/SCell ", "/") } + List(columns - groups.size) { "" }
        }
        else -> list.map { it.title } + List(columns - list.size) { "" }
    }
    CompositionLocalProvider(LocalMatrixValueSize provides matrixValueSize(columns)) {
        Card {
            if (chip) MatrixTitles(titles) { CountChip(pluralStringResource(R.plurals.modem_carriers, total, total), appColors.emerald) } else MatrixTitles(titles)
            Line("Band/Width", empty = "– / –") { FitPlain(nrBand(list[it].carrier, bare = narrow)?.replace(" / ", slash), nrInk(list[it])) }
            Line("ARFCN/PCI/Beam", empty = "– / – / –") {
                val carrier = list[it].carrier
                if (narrow) {
                    FitPlain(carrier.arfcn.toString(), nrInk(list[it]))
                    FitPlain("${hideId(carrier.pci) ?: "–"}$slash${carrier.ssb ?: "–"}", nrInk(list[it]))
                } else {
                    FitPlain(nrArfcnPciBeam(carrier, slash), nrInk(list[it]))
                }
            }
            Line(dbmName("SS-RSRP", bare)) { LevelBar(Level.RSRP, list[it].carrier.rsrp, dbm(list[it].carrier.rsrp, bare), rat = Rat.NR) }
            Line(dbmName("CSI-RSRP", bare), has = { it.csiRsrp }) { LevelBar(Level.RSRP, list[it].csiRsrp, dbm(list[it].csiRsrp, bare), rat = Rat.NR) }
            Line("SCS", has = { it.carrier.scsKhz }) { Value(it, list[it].carrier.scsKhz?.let { scs -> "$scs kHz" }) }
            Line("MIMO", has = { nrPortsMimo(it.carrier) }) { Value(it, nrPortsMimo(list[it].carrier)) }
            Line("Rank/Layers", has = { it.carrier.ri ?: it.carrier.layers }) { RankLayers(list[it].carrier.ri, list[it].carrier.layers, nrInk(list[it])) }
            Line("BLER", has = { it.carrier.bler }) { LevelBar(Level.BLER, list[it].carrier.bler, list[it].carrier.bler?.let { v -> "${trim(v)} %" }, rat = Rat.NR) }
            Line("SS-SINR", has = { it.carrier.sinr }) { LevelBar(Level.SINR, list[it].carrier.sinr, list[it].carrier.sinr?.let { v -> "${level(v)} dB" }, rat = Rat.NR) }
            Line("CSI-SINR", has = { it.carrier.csiSinr }) { LevelBar(Level.SINR, list[it].carrier.csiSinr, list[it].carrier.csiSinr?.let { v -> "${level(v)} dB" }, rat = Rat.NR) }
            Line("RBs", has = { it.carrier.rbs }) { AmountBar(list[it].carrier.rbs, 273.0) }
            Line("TP/PRB", has = { it.tpPrb(byCarrier) }) { FitPlain(list[it].tpPrb(byCarrier)?.let { v -> bits(v, whole = bare) }, nrInk(list[it])) }
            Line("CQI", has = { it.carrier.cqi }) { AmountBar(list[it].carrier.cqi?.toDouble(), 31.0, color = CqiAmber) }
            Line("MCS", has = { it.carrier.mcs }) { AmountBar(list[it].carrier.mcs, 31.0) }
            Line("Modulation", has = { it.carrier.modulation }) { Value(it, list[it].carrier.modulation) }
            Line("Grants", has = { it.own(byCarrier)?.dlGrants }) { Value(it, list[it].own(byCarrier)?.dlGrants?.let(::grants)) }
            Line("1024Q Util.", has = { it.carrier.mods }) { Share(shareNow(list[it].carrier.mods, 4)) }
            Line("256Q Util.", has = { it.carrier.mods }) { Share(shareNow(list[it].carrier.mods, 3)) }
            Line("64Q Util.", has = { it.carrier.mods }) { Share(shareNow(list[it].carrier.mods, 2)) }
            Line("16Q Util.", has = { it.carrier.mods }) { Share(shareNow(list[it].carrier.mods, 1)) }
            Line("QPSK Util.", has = { it.carrier.mods }) { Share(shareNow(list[it].carrier.mods, 0)) }
            Line(rateName("Phy.", bare), has = { nrPhyRate(it, byCarrier) }) { FitPlain(nrPhyRate(list[it], byCarrier, bare), nrInk(list[it])) }
            Line(rateName("MAC", bare), has = { nrRate(it, byCarrier) }) { FitPlain(nrRate(list[it], byCarrier, bare), nrInk(list[it])) }
        }
    }
}

@Composable
private fun NrCaBlocks(list: List<NrShown>, byCarrier: Boolean, rows: RowsOf) {
    if (list.size <= 2) {
        NrCaMatrix(list, byCarrier, rows)
        return
    }
    val firstAlone = list.size % 2 == 1
    val groups = if (firstAlone) listOf(list.take(1)) + list.drop(1).chunked(2) else list.chunked(2)
    groups.chunked(2).forEachIndexed { index, block ->
        if (index > 0) Spacer(Modifier.height(10.dp))
        NrCaMatrix(block.flatten(), byCarrier, rows, pairs = true, firstAlone = firstAlone && index == 0, chip = index == 0, total = list.size)
    }
}

private fun nrRowName(shown: NrShown) = when {
    shown.title == "PSCell" -> "PS"
    shown.primary -> "P"
    else -> "S" + shown.title.removePrefix("SCell ")
}

@Composable
private fun NrCaTables(list: List<NrShown>, byCarrier: Boolean, rows: RowsOf) {
    val colors = appColors
    @Composable
    fun Table(title: String, vararg columns: TableColumn<NrShown>) = CarrierTable(title, list, rows, ::nrRowName, { nrInk(it) ?: ModemInk.value }, columns.toList())
    fun text(name: String, weight: Float, value: (NrShown) -> String?) =
        TableColumn<NrShown>(name, weight, value) { shown, width -> TableValue(value(shown), width, nrInk(shown) ?: ModemInk.value) }
    Table(
        "Radio",
        text("Band", 0.6f) { it.carrier.band?.let { band -> "n$band" } },
        text("BW", 0.55f) { it.carrier.bandwidthMhz?.toString() },
        text("ARFCN", 1.15f) { it.carrier.arfcn.toString() },
        text("PCI", 0.65f) { hideId(it.carrier.pci?.toString()) },
        text("Beam", 0.55f) { it.carrier.ssb?.toString() },
        text("SCS", 0.55f) { it.carrier.scsKhz?.toString() },
    )
    Table(
        "Levels",
        TableColumn("SS-RSRP", 1f) { shown, width -> LevelBar(Level.RSRP, shown.carrier.rsrp, shown.carrier.rsrp?.let(::level), Modifier.weight(width), rat = Rat.NR) },
        TableColumn("CSI-RSRP", 1f, { it.csiRsrp }) { shown, width -> LevelBar(Level.RSRP, shown.csiRsrp, shown.csiRsrp?.let(::level), Modifier.weight(width), rat = Rat.NR) },
        TableColumn("SS-SINR", 1f, { it.carrier.sinr }) { shown, width -> LevelBar(Level.SINR, shown.carrier.sinr, shown.carrier.sinr?.let(::level), Modifier.weight(width), rat = Rat.NR) },
        TableColumn("CSI-SINR", 1f, { it.carrier.csiSinr }) { shown, width -> LevelBar(Level.SINR, shown.carrier.csiSinr, shown.carrier.csiSinr?.let(::level), Modifier.weight(width), rat = Rat.NR) },
    )
    Table(
        "Scheduling",
        text("MIMO", 0.8f) { nrPortsMimo(it.carrier)?.replace(" ", "") },
        text("Rank", 0.5f) { it.carrier.ri?.toString() },
        text("Layers", 0.6f) { it.carrier.layers?.let(::trim) },
        TableColumn("Mod", 0.9f, { it.carrier.modulation }) { shown, width ->
            val modulation = shown.carrier.modulation?.replace("QAM", "Q")
            FitText(modulation ?: "–", TableNumber.copy(fontSize = 14.sp), if (modulation == null) colors.mutedForeground else nrInk(shown) ?: ModemInk.value, Modifier.weight(width), TextAlign.Center)
        },
        TableColumn("RBs", 1f, { it.carrier.rbs }) { shown, width -> AmountBar(shown.carrier.rbs, 273.0, modifier = Modifier.weight(width)) },
        TableColumn("MCS", 0.9f, { it.carrier.mcs }) { shown, width -> AmountBar(shown.carrier.mcs, 31.0, modifier = Modifier.weight(width)) },
    )
    Table(
        "Quality",
        TableColumn("BLER", 1f, { it.carrier.bler }) { shown, width -> LevelBar(Level.BLER, shown.carrier.bler, shown.carrier.bler?.let { "${trim(it)} %" }, Modifier.weight(width), rat = Rat.NR) },
        TableColumn("CQI", 0.9f, { it.carrier.cqi }) { shown, width -> AmountBar(shown.carrier.cqi?.toDouble(), 31.0, modifier = Modifier.weight(width), color = CqiAmber) },
        text("Grants", 0.7f) { it.own(byCarrier)?.dlGrants?.let(::grants) },
        text("TP/PRB", 0.9f) { it.tpPrb(byCarrier)?.let { bits -> String.format(Locale.US, "%.1f", bits) } },
    )
    Table(
        "Throughput",
        text("Phy. Thput", 1f) { nrPhyRate(it, byCarrier) },
        text("MAC Thput", 1f) { nrRate(it, byCarrier) },
    )
    Table(
        "Modulation",
        *listOf("1024Q" to 4, "256Q" to 3, "64Q" to 2, "16Q" to 1, "QPSK" to 0).map { (name, order) ->
            TableColumn<NrShown>(name, 1f, { it.carrier.mods }) { shown, width -> Box(Modifier.weight(width)) { Share(shareNow(shown.carrier.mods, order)) } }
        }.toTypedArray(),
    )
}

@Composable
private fun NrCaCards(list: List<NrShown>, byCarrier: Boolean, rows: RowsOf) {
    val colors = appColors
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        for (shown in list) {
            val carrier = shown.carrier
            val ink = nrInk(shown) ?: ModemInk.value
            Card {
                Column(Modifier.padding(horizontal = 12.dp, vertical = 9.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(shown.title, style = AppType.xs.copy(fontWeight = FontWeight(700)), color = ink, modifier = Modifier.width(56.dp))
                        // FitText rather than an ellipsis, so a width never loses its "MHz".
                        FitText(
                            listOfNotNull(carrier.band?.let { "n$it" }, nrArfcnPciBeam(carrier), carrier.bandwidthMhz?.let { "$it MHz" })
                                .joinToString("  ·  "),
                            TableNumber.copy(fontSize = 14.sp), ink, Modifier.weight(1f).padding(end = 6.dp), TextAlign.Start,
                        )
                        if (rows.shows("Thput", list.any { nrRate(it, byCarrier) != null })) Text(nrRate(shown, byCarrier) ?: "–", style = TableNumber.copy(fontSize = 14.sp), color = ink, maxLines = 1)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        LevelBar(Level.RSRP, carrier.rsrp, "RSRP ${carrier.rsrp?.let(::level) ?: "–"}", Modifier.weight(1f).barLimit(Alignment.Start), rat = Rat.NR)
                        LevelBar(Level.SINR, carrier.sinr, "SINR ${carrier.sinr?.let(::level) ?: "–"}", Modifier.weight(1f).barLimit(), rat = Rat.NR)
                        if (rows.shows("BLER", list.any { it.carrier.bler != null })) {
                            LevelBar(Level.BLER, carrier.bler, "BLER ${carrier.bler?.let { "${trim(it)} %" } ?: "–"}", Modifier.weight(1f).barLimit(Alignment.End), rat = Rat.NR)
                        }
                    }
                    val blocks = rows.shows("RBs", list.any { it.carrier.rbs != null })
                    val coding = rows.shows("MCS", list.any { it.carrier.mcs != null })
                    val quality = rows.shows("CQI", list.any { it.carrier.cqi != null })
                    if (blocks || coding || quality) Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (blocks) AmountBar(carrier.rbs, 273.0, "RB ${carrier.rbs?.let(::whole) ?: "–"}", Modifier.weight(1f).barLimit(Alignment.Start))
                        if (coding) AmountBar(carrier.mcs, 31.0, "MCS ${carrier.mcs?.let(::whole) ?: "–"}", Modifier.weight(1f).barLimit())
                        if (quality) AmountBar(carrier.cqi?.toDouble(), 31.0, "CQI ${carrier.cqi ?: "–"}", Modifier.weight(1f).barLimit(Alignment.End), color = CqiAmber)
                    }
                    val csiLevel = rows.shows("CSI-RSRP", list.any { it.csiRsrp != null })
                    val csiSinr = rows.shows("CSI-SINR", list.any { it.carrier.csiSinr != null })
                    if (csiLevel || csiSinr) Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (csiLevel) LevelBar(Level.RSRP, shown.csiRsrp, "CSI-RSRP ${shown.csiRsrp?.let(::level) ?: "–"}", Modifier.weight(1f).barLimit(Alignment.Start), rat = Rat.NR)
                        if (csiSinr) LevelBar(Level.SINR, carrier.csiSinr, "CSI-SINR ${carrier.csiSinr?.let(::level) ?: "–"}", Modifier.weight(1f).barLimit(Alignment.End), rat = Rat.NR)
                    }
                    Text(
                        listOfNotNull(
                            carrier.scsKhz?.let { "$it kHz" }, nrPortsMimo(carrier)?.let { "MIMO $it" }, carrier.ri?.let { "Rank $it" },
                            carrier.layers?.let { "${trim(it)} L" }, carrier.modulation,
                        ).joinToString("  ·  ").ifEmpty { "–" },
                        style = AppType.xs, color = colors.mutedForeground, maxLines = 1,
                    )
                    if (rows.all) Text(
                        listOfNotNull(
                            shown.own(byCarrier)?.dlGrants?.let { "${grants(it)} grants/s" }, shown.tpPrb(byCarrier)?.let(::bits)?.let { "TP/PRB $it" },
                            nrPhyRate(shown, byCarrier)?.let { "Phy $it" },
                        ).joinToString("  ·  ").ifEmpty { "–" },
                        style = AppType.xs, color = colors.mutedForeground, maxLines = 1,
                    )
                }
            }
        }
    }
}

@Composable
private fun NrCaUpPage(sim: ResolvedSim, problem: String?) {
    val standalone = sa(sim)
    PageHeading(if (standalone) "SA CA Matrix UL" else "NSA CA Matrix UL")
    val list = nrCarriers(sim)
    val pcell = list.firstOrNull()
    val diag = sim.sim.diag
    if (diag == null || pcell == null && standalone) {
        DiagWait(problem)
        return
    }
    // NSA without an NR carrier: the leg isn't added yet, or was dropped.
    if (pcell == null) {
        Hint(stringResource(R.string.modem_dc_no_nr))
        return
    }
    val debug = diag.debug
    // All carriers where each has its own figures (Qualcomm, MediaTek; Shannon DL from helper v26, UL from v31), else
    // the PCell's, which then stand for the group.
    fun carriers(uplink: Boolean) = if (if (uplink) diag.nrUpByCarrier else diag.nrDownByCarrier) list else listOf(pcell)
    val rows = LocalShownRows.current.of(sim)
    if (!diag.ratesMeasured) NrTotals(diag, rows) else Card {
        MatrixTitles(listOf("Downlink", "Uplink"))
        if (standalone) {
            // The whole group's PHY rate, as in the SA head: Shannon's PCell figure alone would miss the SCells. 0
            // rather than a dash when idle, so it doesn't blink.
            MatrixLine("Throughput", 2) { Plain("${rate((if (it == 0) diag.nrPhyDown else diag.nrPhyUp) ?: 0.0)} Mbps") }
        } else {
            MatrixLine("DC Thput", 2) { Plain("${rate(if (it == 0) diag.totalMbps else diag.totalUlMbps)} Mbps") }
        }
        // Mean RBs per grant across carriers, weighted by grant count.
        MatrixLine("RB", 2) { column -> AmountBar(nrGrantRbs(carriers(uplink = column == 1), uplink = column == 1), 273.0) }
        debug?.let { MatrixLine("UL Buffer", 2) { column -> Plain(it.upBuffer?.takeIf { column == 1 }?.let(::bytesText)) } }
    }
    if (diag.ratesMeasured) Spacer(Modifier.height(10.dp))
    val up = list.filter { it.goesUp }
    // In NR-DC the PSCell carries its group's uplink, and the SCells keep the downlink's numbers: two groups' SCells, some
    // without an uplink, would otherwise trade names between the pages.
    val titles = if (list.any { it.pscell }) nrTitles(list).filterIndexed { index, _ -> list[index].goesUp } else up.mapIndexed { index, carrier -> nrTitle(carrier, index, leg = !standalone) }
    // TP/PRB/TTI only when rate, grants and RBs are all per carrier (Shannon before helper v31 put the group's on the
    // PCell).
    val ownRates = diag.nrRatesByCarrier || diag.nrUpByCarrier || up.size == 1
    CarrierLines(up.zip(titles)) { NrCaUpMatrix(it.carriers.map { c -> c.first }, it.carriers.map { c -> c.second }, maxOf(2, it.columns), it.tight, debug, ownRates, rows) }
}

/**
 * The uplink carriers [up] in [columns] ([bare]: units go into the lines' names). A lone PCell has an empty SCell beside it, so its bars keep their width; a
 * shorter last block leaves the rest blank.
 */
@Composable
private fun NrCaUpMatrix(up: List<DiagNrCarrier>, titles: List<String>, columns: Int, bare: Boolean, debug: com.efira.app.modem.qc.ModemDebug?, ownRates: Boolean, rows: RowsOf) {
    val second = ModemInk.second
    val muted = appColors.mutedForeground
    // As on the downlink matrix: no spaces around the slash from three columns on, no "MHz" from four.
    val slash = if (columns >= 3) "/" else " / "
    val narrow = columns >= 4
    @Composable
    fun Value(index: Int, text: String?) = FitPlain(text, if (up[index].pcell != true) second else null)
    @Composable
    fun Up(label: String, empty: String? = null, has: (DiagNrCarrier) -> Any? = { it }, cell: @Composable (Int) -> Unit) = Shown(rows, "NR UL $label", up.any { has(it) != null }) {
        MatrixLine(label, columns) {
            when {
                it < up.size -> cell(it)
                columns > 2 -> Spacer(Modifier.height(22.dp))
                else -> Plain(empty, if (empty != null) second else null)
            }
        }
    }
    @Composable
    fun Power(label: String, power: (DiagNrCarrier) -> Double?) =
        Up(dbmName(label, bare), has = power) { LevelBar(Level.TX_POWER, power(up[it]), dbm(power(up[it]), bare, ::trim), rat = Rat.NR) }
    CompositionLocalProvider(LocalMatrixValueSize provides matrixValueSize(columns)) {
        Card {
            MatrixTitles(titles + List(columns - up.size) { if (columns > 2) "" else "SCell" })
            Up("ARFCN", "–", has = { it.uplinkArfcn }) { Value(it, up[it].uplinkArfcn?.toString()) }
            Up("Band/Width", "– / –") { Value(it, nrBand(up[it], bare = narrow)?.replace(" / ", slash)) }
            // The phone's own headroom report where the modem gives it (MediaTek, SCells too), else an estimate from the
            // carrier's PUSCH power ([DiagNrCarrier.ulPowerHeadroom]), for SCells too since Shannon helper v31.
            Up("Pwr Headr.", "–", has = { it.ulPowerHeadroom }) { HeadroomBar(up[it].ulPowerHeadroom) }
            Power("SRS TX") { it.ulSrs }
            Power("PUCCH TX") { it.ulPucch }
            Power("PUSCH TX") { it.ulPower }
            // PA mode belongs to the transmitter, so it shows on the PCell only.
            debug?.let { d ->
                Up("PA Mode", "–") { Value(it, paMode(d.paMode).takeIf { _ -> up[it].pcell == true }) }
                Up("TX Antenna", "–") { Value(it, antennasText(d.of(up[it].cc))) }
            }
            // BLER here is the share of PUSCH bytes retransmitted: 1 − MAC ÷ PHY.
            Up("BLER", has = { it.ulBler }) { LevelBar(Level.BLER, up[it].ulBler, up[it].ulBler?.let { v -> "${trim(v)} %" }, rat = Rat.NR) }
            Up("RB", has = { it.ulRbs }) { AmountBar(up[it].ulRbs, 273.0) }
            Up("TP/PRB/TTI", "–", has = { it.ulTpPrb }) { Value(it, up[it].takeIf { ownRates }?.ulTpPrb?.let { v -> bits(v, whole = bare) }) }
            // Tx Mode: single chain or spatial multiplexing of one or two layers (not on Shannon). Rank: the window's
            // layers, rounded (Shannon: its maximum).
            Up("Tx Mode", "–", has = { it.ulTxMode }) { Value(it, up[it].ulTxMode) }
            Up("Rank", "–", has = { it.ulLayers }) { Value(it, up[it].ulLayers?.let { layers -> "Rank ${layers.roundToInt()}" }) }
            Up("Grants", "–", has = { it.ulGrants }) { Value(it, up[it].ulGrants?.let(::grants)) }
            Up("Modulation", "–", has = { it.ulModulation }) { Value(it, up[it].ulModulation) }
            Up("MCS", has = { it.ulMcs }) { AmountBar(up[it].ulMcs, 31.0) }
            Up("QPSK Usage", has = { it.ulMods }) { Share(shareNow(up[it].ulMods, 1)) }
            Up("16Q Usage", has = { it.ulMods }) { Share(shareNow(up[it].ulMods, 2)) }
            Up("64Q Usage", has = { it.ulMods }) { Share(shareNow(up[it].ulMods, 3)) }
            Up("256Q Usage", has = { it.ulMods }) { Share(shareNow(up[it].ulMods, 4)) }
            // MAC counts new data only, PHY every block sent including retransmissions (MAC ≈ PHY × (1 − BLER)).
            Up(rateName("MAC", bare), "–", has = { it.ulMacMbps ?: it.ulMbps }) { Value(it, (up[it].ulMacMbps ?: up[it].ulMbps)?.let { v -> mbps(v, bare) }) }
            Up(rateName("Phy.", bare), "–", has = { it.ulPhyMbps }) { Value(it, up[it].ulPhyMbps?.let { v -> mbps(v, bare) }) }
            // Supplementary uplink: always dashes. Qualcomm's RRC config and serving cell logs (B825 up to 3.11, B823)
            // don't report SUL.
            Up("SUL ARFCN", "–", has = { null }) { Plain(null) }
            Up("SUL B/W", "– / –", has = { null }) { Plain("–$slash–", muted) }
            Up("SUL Thput", "–", has = { null }) { Plain(null) }
        }
    }
}

/** Grants (or DL assignments) per second, as a whole number. */
private fun grants(perSecond: Double): String = perSecond.roundToInt().toString()

/**
 * In NSA ([anchor]) [cell] is the leg's PSCell and [frame] the secondary group's, while registration, cell identity
 * and session come from the anchor ([vendor] when [signalled]). The leg's serving group and cell index come from its
 * CellGroupConfig, [upperLayer] from the anchor's SIB2.
 */
@Composable
private fun NrConfigFacts(
    sim: ResolvedSim, cell: com.efira.app.modem.RadioCell, name: String?, sessions: SimSessions?, frame: com.efira.app.modem.NrFrame?,
    anchor: com.efira.app.modem.RadioCell? = null, vendor: String? = null, signalled: Boolean = false, upperLayer: Boolean? = null,
    bands: @Composable () -> Unit,
) {
    // This cell's carrier among the modem's: in NSA the PSCell, not one of the leg's SCells.
    val carriers = nrCarriers(sim)
    val carrier = carriers.firstOrNull { it.pci == cell.pci && it.arfcn == cell.arfcn?.toLong() } ?: carriers.firstOrNull()
    fun channel(arfcn: Int) = "$arfcn / ${String.format(java.util.Locale.US, "%.2f", nrArfcnMhz(arfcn))} MHz"
    Card {
        Spacer(Modifier.height(4.dp))
        Facts(
            "NR Duplex Mode", cell.band?.let(::nrDuplex),
            "3GPP NR Band", name?.let { listOfNotNull(bandLabel(it), bandNote(it, cell, sim)).joinToString(" | ") },
            inks = listOf(null, LocalHighlights.current.at(HighlightPlace.CONFIG).marked(null, bandKey(cell))),
        )
        if (anchor != null) MmeFacts(sessions)
        Facts("Phy Cell ID", hideId(cell.pci?.toString()), "SCS", carrier?.scsKhz?.let { "$it kHz" }, "BandWidth", (carrier?.bandwidthMhz ?: cell.bandwidthKhz?.div(1000))?.let { "$it MHz" })
        Facts("SSB-ARFCN / Freq.", cell.arfcn?.let(::channel), "GSCN", cell.arfcn?.let(::nrGscn)?.toString(), inks = listOf(LocalHighlights.current.at(HighlightPlace.CONFIG).marked(null, null, channelKey(cell))))
        // The beam the modem measures; the SSB subcarrier offset from the cell's MIB/SIB1.
        val own = frame?.takeIf { it.pci == null || cell.pci == null || it.pci == cell.pci }
        val beam = cell.beam ?: carrier?.ssb
        if (anchor == null) {
            val offset = frame?.ssbOffsetOf(cell)
            if (beam != null || offset != null) Facts("SSB Index", beam?.toString(), "SC Offset", offset?.toString())
        } else if (beam != null || signalled) {
            val group = own?.group?.let { group -> own.servCellIndex?.let { "SCG$group-$it" } }
            Facts("SSB Index", beam?.toString(), "Serving Group", group, "ServCell Index", own?.servCellIndex?.toString())
        }
        Facts("NR-ARFCN / Freq.", carrier?.dlArfcn?.toInt()?.let(::channel), "UL NR-ARFCN", carrier?.uplinkArfcn?.toString())
        TddFacts(cell, frame)
        if (anchor != null) {
            CellIdFacts(anchor, vendor, signalled)
            // The anchor SIB2's upperLayerIndication: whether NR may be added.
            AreaSessionFacts(anchor, sessions, if (signalled) "UpperLayer Ind." to upperLayer?.let { if (it) "True" else "False" } else null)
        } else {
            val nci = cell.cellId
            val show = LocalNciShow.current
            Facts(
                "Cell ID", hideId(nci?.let(show::whole)), "gNB/Cell", hideId(nci?.let { show.split(it, cell.mcc ?: sim.primary?.cell?.mcc, cell.mnc ?: sim.primary?.cell?.mnc) }),
                if (signalled) "Vendor" else null, vendor,
            )
            Facts("PLMN", if (cell.mcc != null) "${cell.mcc} / ${cell.mnc}" else null, "TAC", hideId(cell.tac?.let { LocalIdFormats.current.area(cell.rat, it) }))
            val guti = sessions?.nrGuti
            if (guti != null) Facts("AMF (R/S/Pt)", guti.amf, "5G TMSI", hideId("${guti.tmsiHex} / ${guti.tmsi}"))
            val data = sessions?.pduSessions?.let { list -> list.firstOrNull { it.dnn?.startsWith("ims") != true } ?: list.firstOrNull() }
            if (data != null) {
                Facts("DNN", data.dnn, null, null)
                AmbrLines(data.ambrDown, data.ambrUp)
            }
            ProxyFacts(sessions?.pduSessions.orEmpty().flatMap { it.pcscf }.distinct())
        }
        bands()
        Spacer(Modifier.height(4.dp))
    }
}

/**
 * Each TDD pattern's period, DL / UL slots and the special slot's DL / UL symbols. From the PCell's active sync or own
 * SIB1 ([NrFrame.tddOf]), or with an FDD PCell from the first TDD SCell. Dashes on a TDD PCell until its SIB1 or a
 * handover to it.
 */
@Composable
private fun TddFacts(cell: com.efira.app.modem.RadioCell, frame: com.efira.app.modem.NrFrame?) {
    val pcell = frame?.tddOf(cell)
    val scell = if (pcell == null) frame?.scells?.toSortedMap()?.values?.firstOrNull { it.patterns.isNotEmpty() } else null
    val patterns = (pcell ?: scell)?.patterns.orEmpty()
    if (patterns.isEmpty() && cell.band?.let(::nrDuplex) != "TDD") return
    val whose = scell?.let { " (" + (it.band?.let { band -> "n$band" } ?: "SCell") + ")" }.orEmpty()
    for (index in 0 until maxOf(1, patterns.size)) {
        val pattern = patterns.getOrNull(index)
        val number = if (index == 0) "" else " ${index + 1}"
        Facts(
            "TD Config$number" + (if (index == 0) whose else ""), pattern?.let { "${trim(it.periodMs)} ms" },
            "TD Slots Cfg$number", pattern?.let { "${it.downSlots} / ${it.upSlots}" },
            "TD Sym. Cfg$number", pattern?.let { "${it.downSymbols} / ${it.upSymbols}" },
        )
    }
}

@Composable
private fun NrSessionsPage(sessions: SimSessions?, ims: com.efira.app.modem.qc.DebugIms?) {
    PageHeading("SA Sessions")
    ims?.let { ImsCard(it) }
    // The network may have assigned another since the phone sent this one, in a message the modem did not log.
    val sent = sessions?.sentGuti.takeIf { sessions?.nrGuti == null }
    val guti = sessions?.nrGuti ?: sent
    if (guti != null) {
        Card { Facts(if (sent != null) "Last sent 5G-GUTI" else "5G-GUTI", "${guti.mcc} ${guti.mnc} ${guti.amf} ${hideId(guti.tmsiHex)}", null, null) }
        Spacer(Modifier.height(10.dp))
    }
    SessionsShape(saSessionItems(sessions), { it.id }, "sa-sessions") { list ->
        for ((index, item) in list.withIndex()) {
            if (index > 0 && item !is SaSessionItem.Note) Spacer(Modifier.height(10.dp))
            val session = when (item) {
                is SaSessionItem.Agreed -> item.session
                is SaSessionItem.Link -> { DataLinkCard(index, item.link, android.telephony.TelephonyManager.NETWORK_TYPE_NR, standalone = true); continue }
                is SaSessionItem.Radio -> { RadioSessionsCard(item.sessions); continue }
                is SaSessionItem.Note -> { Hint(stringResource(item.text)); continue }
            }
            Card {
                TitleChip("Session #${index + 1}", ModemInk.second)
                // These values are the default QoS flow's. Known sessions are set up and not released, so always "Active".
                Facts("Context", "Default", "5QI", session.fiveQi?.toString(), "Sess. ID", session.identity.toString(), "Sess. State", "Active")
                MiddlePair("DNN", session.dnn, "Slice (SD/SST)", session.sst?.let { "${session.sd ?: "–"} / $it" })
                AmbrBesideAddresses(session.ambrDown, session.ambrUp, session.ipv4, session.ipv6)
                QosFlowsSection(session.qosFlows, session.fiveQi)
                Spacer(Modifier.height(4.dp))
            }
        }
    }
}

/** What the 5G SA sessions page lists, in order. */
internal sealed class SaSessionItem(val id: String) {
    /** A PDU session the network set up, from NAS. */
    class Agreed(val session: com.efira.app.modem.PduSession) : SaSessionItem("nas-${session.identity}")
    /** Without NAS: a connection as Android holds it. */
    class Link(val link: com.efira.app.modem.DataLink) : SaSessionItem("link-${link.iface ?: link.id}")
    /** Without NAS: the PDU sessions RRC has configured bearers for. */
    class Radio(val sessions: List<com.efira.app.modem.NrRadioSession>) : SaSessionItem("radio-" + sessions.joinToString(",") { "${it.identity}:${maxOf(1, it.bearers.size)}" })
    class Note(@androidx.annotation.StringRes val text: Int) : SaSessionItem("note-$text")
}

/**
 * The network's sessions from NAS; without any, Android's connections and RRC's sessions, side by side: neither names
 * the other, and pairing them by time or count can swap internet and IMS.
 */
internal fun saSessionItems(sessions: SimSessions?): List<SaSessionItem> {
    val agreed = sessions?.pduSessions.orEmpty()
    if (agreed.isNotEmpty()) return agreed.map { SaSessionItem.Agreed(it) }
    return buildList {
        sessions?.links?.forEach { add(SaSessionItem.Link(it)) }
        sessions?.radioSessions?.takeIf { it.isNotEmpty() }?.let { add(SaSessionItem.Radio(it)) }
        val note = when {
            sessions?.nasSilent == true -> R.string.modem_sessions_nas_silent
            isEmpty() -> R.string.modem_sessions_none
            else -> R.string.modem_sessions_partial
        }
        add(SaSessionItem.Note(note))
    }
}

/** PDU sessions with their data bearers and QoS flows as RRC maps them; dashes for a session without a bearer now. */
@Composable
private fun RadioSessionsCard(sessions: List<com.efira.app.modem.NrRadioSession>) {
    Card {
        TitleChip("Radio Bearers", ModemInk.second)
        MatrixTitles(listOf("DRB", "QFI"))
        for (session in sessions) {
            for ((index, bearer) in session.bearers.ifEmpty { listOf(null) }.withIndex()) {
                MatrixLine(if (index == 0) "PDU Session ${session.identity}" else "", 2) { column ->
                    Plain(if (column == 0) bearer?.drb?.toString() else bearer?.qfis?.joinToString(", ")?.ifEmpty { null })
                }
            }
        }
        Spacer(Modifier.height(4.dp))
    }
}

/**
 * A session's QoS flows (TS 24.501 9.11.4.12): 5QI and the guaranteed and maximum bit rates, downlink / uplink, when
 * they add to the session's own 5QI ([qosFlowsAddToSession]). Flows change only with 5GSM signalling; the last list is
 * held while the block leaves.
 */
@Composable
private fun QosFlowsSection(flows: List<NrQosFlow>, sessionFiveQi: Int?) {
    val shown = qosFlowsAddToSession(flows, sessionFiveQi)
    val held = remember { mutableStateOf(flows) }
    if (shown) held.value = flows
    AnimatedVisibility(
        shown,
        enter = fadeIn(tween(200)) + expandVertically(tween(200)),
        exit = fadeOut(tween(150)) + shrinkVertically(tween(150)),
    ) {
        Column(Modifier.animateContentSize(tween(200))) {
            PartLine()
            Section(stringResource(R.string.modem_qos_flows))
            val weights = listOf(0.6f, 1.2f, 1.2f)
            MatrixTitles(listOf("5QI", "GFBR DL/UL", "MFBR DL/UL"), weights = weights)
            for (flow in held.value) key(flow.qfi) {
                MatrixLine(qosFlowName(flow), 3, if (flow.default) ModemInk.nr else null, if (flow.default) 2 else 1, weights) { column ->
                    when (column) {
                        0 -> Plain(flow.fiveQi?.toString())
                        1 -> RatePair(bitRates(flow.gfbrDown, flow.gfbrUp))
                        else -> RatePair(bitRates(flow.mfbrDown, flow.mfbrUp))
                    }
                }
            }
        }
    }
}

/**
 * Whether the flows say more than the session's 5QI: not when the only flow is the default one with that 5QI and no
 * guaranteed or maximum bit rate (an ordinary internet or IMS session).
 */
internal fun qosFlowsAddToSession(flows: List<NrQosFlow>, sessionFiveQi: Int?): Boolean {
    val only = flows.singleOrNull() ?: return flows.isNotEmpty()
    return !only.default || only.fiveQi != sessionFiveQi ||
        listOf(only.gfbrDown, only.gfbrUp, only.mfbrDown, only.mfbrUp).any { it != null }
}

/** A flow's name: "QFI n", with a second line for the session's default flow. */
internal fun qosFlowName(flow: NrQosFlow): String = if (flow.default) "QFI ${flow.qfi}\nDefault" else "QFI ${flow.qfi}"

/**
 * A downlink / uplink pair of bit rates, "–" for a missing half; null when both are missing. Each rate keeps its unit
 * on its line (no-break spaces), so a pair too wide for its column wraps at the slash.
 */
internal fun bitRates(down: String?, up: String?): String? {
    if (down == null && up == null) return null
    fun whole(rate: String?) = rate?.replace(' ', '\u00A0') ?: "–"
    return "${whole(down)} / ${whole(up)}"
}

/** A bit-rate pair that wraps onto a second line rather than shrinking. */
@Composable
private fun RatePair(text: String?) {
    Box(Modifier.fillMaxWidth().heightIn(min = 22.dp), contentAlignment = Alignment.Center) {
        Text(
            text ?: "–", style = TableNumber.copy(fontSize = LocalMatrixValueSize.current), color = if (text != null) ModemInk.value else appColors.mutedForeground,
            textAlign = TextAlign.Center, maxLines = 2,
        )
    }
}
