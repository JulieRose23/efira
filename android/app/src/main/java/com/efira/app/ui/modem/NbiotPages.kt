package com.efira.app.ui.modem

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.efira.app.modem.AHEAD_MS
import com.efira.app.modem.HISTORY_MS
import com.efira.app.modem.RadioCell
import com.efira.app.modem.ResolvedSim
import com.efira.app.modem.Sample
import com.efira.app.modem.qc.DiagCarrier
import com.efira.app.modem.qc.DiagNbiot
import com.efira.app.ui.settings.Card
import com.efira.app.ui.settings.Text
import com.efira.app.ui.theme.AppType
import com.efira.app.ui.theme.appColors
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * NB-IoT (Cat-NB1 / Cat-NB2) data and dedicated-mode pages, plus the Cat-M1 / eMTC coverage enhancement card shown
 * on LTE pages when the modem logs CE mode / PDSCH repetitions.
 */

private val nbEnter = fadeIn(tween(200)) + expandVertically(tween(220))
private val nbExit = fadeOut(tween(150)) + shrinkVertically(tween(180))

@Composable
internal fun NbiotDataPage(
    @Suppress("UNUSED_PARAMETER") sim: ResolvedSim,
    nbiot: DiagNbiot,
    history: List<Sample>,
    ahead: List<Sample> = emptyList(),
) {
    val dl = nbiot.downlink
    val ul = nbiot.uplink
    val dci = nbiot.dci

    Row(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        NbiotTotal("Thput DL", dl?.kbps ?: 0.0, Modifier.weight(1f))
        NbiotTotal("Thput UL", ul?.kbps ?: 0.0, Modifier.weight(1f))
    }

    // NPDSCH Downlink card.
    AnimatedVisibility(visible = dl != null || dci?.dlRepetitions != null, enter = nbEnter, exit = nbExit) {
        Column {
            Spacer(Modifier.height(8.dp))
            Card {
                Column(Modifier.animateContentSize(tween(200))) {
                    TitleChip("NPDSCH Downlink", ModemInk.lte)
                    Facts("MAC Thput", dl?.kbps?.let(::kbpsText), "L1 Sched", dl?.kbpsScheduled?.let(::kbpsText))
                    Facts("BLER", dl?.bler?.let(::nbPct), "iBLER", dl?.initialBler?.let(::nbPct))
                    Facts("Mean MCS", dl?.mcs?.let(::nbTrim1), "Repetitions", dci?.dlRepetitions?.let(::nbTrim1))
                    Facts("Transport Blocks", dl?.transportBlocks?.toString(), null, null)
                    Spacer(Modifier.height(4.dp))
                }
            }
        }
    }

    // NPUSCH Uplink card.
    AnimatedVisibility(visible = ul != null || dci?.ulRepetitions != null, enter = nbEnter, exit = nbExit) {
        val tonesText = ul?.tones?.let { count ->
            nbiot.scsKhz?.let { scs -> "$count × ${nbScs(scs)}" } ?: "$count tones"
        }
        val txPhr = if (ul?.txPower != null || ul?.phr != null) {
            "${ul.txPower?.let(::nbDbm) ?: "–"} / ${ul.phr?.let { "${nbTrim1(it)} dB" } ?: "–"}"
        } else null
        val ackNack = if (ul?.ack != null || ul?.nack != null) {
            "${ul.ack?.let { String.format(Locale.US, "%.0f%%", it) } ?: "–"} / ${ul.nack?.let { String.format(Locale.US, "%.0f%%", it) } ?: "–"}"
        } else null
        Column {
            Spacer(Modifier.height(10.dp))
            Card {
                Column(Modifier.animateContentSize(tween(200))) {
                    TitleChip("NPUSCH Uplink", ModemInk.up)
                    Facts("MAC Thput", ul?.kbps?.let(::kbpsText), "L1 PHY", ul?.kbpsPhy?.let(::kbpsText))
                    Facts("ReTX BLER", ul?.bler?.let(::nbPct), "Mean MCS", ul?.mcs?.let(::nbTrim1))
                    Facts("Resource Units", ul?.resourceUnits?.let(::nbTrim1), "Repetitions", (ul?.repetitions ?: dci?.ulRepetitions)?.let(::nbTrim1))
                    Facts("Subcarriers", tonesText, "TX / PHR", txPhr)
                    if (ackNack != null) {
                        Facts("Fmt 2 ACK / NACK", ackNack, "Transport Blocks", ul?.transportBlocks?.toString())
                    }
                    Spacer(Modifier.height(4.dp))
                }
            }
        }
    }

    // NPDCCH Scheduling (DCI N0 / N1) card.
    AnimatedVisibility(visible = dci != null, enter = nbEnter, exit = nbExit) {
        val d = dci ?: return@AnimatedVisibility
        Column {
            Spacer(Modifier.height(10.dp))
            Card {
                Column(Modifier.animateContentSize(tween(200))) {
                    TitleChip("NPDCCH Scheduling", ModemInk.second)
                    Facts("UL Grants (N0)", d.ulGrants.toString(), "DL Grants (N1)", d.dlGrants.toString())
                    Facts("DCI Rep N0", d.dciRepN0?.let(::nbTrim1), "DCI Rep N1", d.dciRepN1?.let(::nbTrim1))
                    Facts("DL Repetitions", d.dlRepetitions?.let(::nbTrim1), "UL Repetitions", d.ulRepetitions?.let(::nbTrim1))
                    Spacer(Modifier.height(4.dp))
                }
            }
        }
    }

    // Live throughput chart scaled in kbps.
    Spacer(Modifier.height(10.dp))
    val own = ownSpan(history)
    val span = LocalChartSpan.current.span(own)
    val moment = history.lastOrNull()?.at ?: 0L
    val inSight = history.filter { it.at >= moment - span } + ahead.filter { it.at <= moment + AHEAD_MS * span / HISTORY_MS }
    val peakKbps = inSight.maxOfOrNull { maxOf((it.down ?: 0.0) * 1000.0, (it.up ?: 0.0) * 1000.0) } ?: 0.0
    val top = niceKbps(peakKbps)
    SeriesChart(
        history,
        listOf(
            Series("NPDSCH DL (kbps)", ChartColors.red, 0.0, top, fillable = true, digits = 1) { it.down?.times(1000.0) },
            Series("NPUSCH UL (kbps)", ChartColors.blue, 0.0, top, fillable = true, digits = 1) { it.up?.times(1000.0) },
        ),
        left = listOf(nbScale(top), nbScale(top / 2), "0"),
        ahead = ahead,
        spanMs = own,
    )
}

@Composable
internal fun NbiotDedicatedPage(
    @Suppress("UNUSED_PARAMETER") sim: ResolvedSim,
    nbiot: DiagNbiot,
    history: List<Sample>,
    ahead: List<Sample> = emptyList(),
) {
    val taText = nbiot.timingAdvance?.let { ta ->
        val metres = (ta * RadioCell.LTE_TA_STEP_M).roundToInt()
        "$ta (≈ ${distanceText(metres.toDouble())})"
    }
    val hasDualRx = listOf(nbiot.rsrpRx, nbiot.rsrqRx, nbiot.rssiRx, nbiot.snrRx)
        .any { list -> list != null && list.count { it != null } >= 2 }

    Card {
        Column(Modifier.animateContentSize(tween(200))) {
            TitleChip("NB-IoT Radio", ModemInk.lte)
            Facts("Operation Mode", nbiot.operationMode, "Host BW", nbiot.bandwidthMhz?.let { "${trim(it)} MHz" })
            Facts("Subcarrier Spacing", nbiot.scsKhz?.let(::nbScs), "TX Antennas", nbiot.txAntennas?.toString())
            Facts("UL EARFCN", nbiot.ulEarfcn?.toString(), "Access Barring", nbiot.accessBarring?.let { if (it) "Enabled" else "Off" })
            Facts("Srxlev / Rank", nbPair(nbiot.srxlev, nbiot.rank), "Timing Advance", taText)
            PartLine()
            MatrixLine("RSRP / RSRQ", 2) { col ->
                if (col == 0) LevelBar(Level.RSRP, nbiot.rsrp, nbiot.rsrp?.let { "${level(it)} dBm" })
                else LevelBar(Level.RSRQ, nbiot.rsrq, nbiot.rsrq?.let { "${level(it)} dB" })
            }
            MatrixLine("RSSI / SNR", 2) { col ->
                if (col == 0) LevelBar(Level.RSRP, nbiot.rssi, nbiot.rssi?.let { "${level(it)} dBm" })
                else LevelBar(Level.SINR, nbiot.snr, nbiot.snr?.let { "${level(it)} dB" })
            }
            AnimatedVisibility(visible = hasDualRx, enter = nbEnter, exit = nbExit) {
                Column {
                    PartLine()
                    MatrixTitles(listOf("RX 0", "RX 1"))
                    if (nbiot.rsrpRx != null) {
                        MatrixLine("RSRP", 2) { col -> Plain(nbiot.rsrpRx.getOrNull(col)?.let(::nbDbm)) }
                    }
                    if (nbiot.snrRx != null) {
                        MatrixLine("SNR", 2) { col -> Plain(nbiot.snrRx.getOrNull(col)?.let { "${nbTrim1(it)} dB" }) }
                    }
                }
            }
            Spacer(Modifier.height(4.dp))
        }
    }

    // Last NPRACH summary card.
    AnimatedVisibility(visible = nbiot.rach != null, enter = nbEnter, exit = nbExit) {
        val r = nbiot.rach ?: return@AnimatedVisibility
        val txPair = if (r.txPower != null || r.actualTxPower != null) {
            "${r.txPower?.let(::nbDbm) ?: "–"} / ${r.actualTxPower?.let(::nbDbm) ?: "–"}"
        } else null
        Column {
            Spacer(Modifier.height(10.dp))
            Card {
                Column(Modifier.animateContentSize(tween(200))) {
                    TitleChip("Last NPRACH", ModemInk.up)
                    Facts("Coverage Level", r.ecl?.let { "ECL $it" }, "Cyclic Prefix", r.cpLength)
                    Facts("PRACH Repetitions", r.repetitions?.toString(), "RA-RNTI", r.raRnti?.let { "H:%X".format(it) })
                    Facts("Req / Actual TX", txPair, "Result", r.passed?.let { if (it) "Pass" else "Fail" })
                    if (r.msg3Mcs != null || r.msg3Tones != null || r.msg3Delay != null) {
                        Facts("Msg3 MCS / Tones", nbPair(r.msg3Mcs, r.msg3Tones), "Msg3 Delay", r.msg3Delay?.toString())
                    }
                    Spacer(Modifier.height(4.dp))
                }
            }
        }
    }

    Spacer(Modifier.height(10.dp))
    val own = ownSpan(history)
    val span = LocalChartSpan.current.span(own)
    val moment = history.lastOrNull()?.at ?: 0L
    val inSight = history.filter { it.at >= moment - span } + ahead.filter { it.at <= moment + AHEAD_MS * span / HISTORY_MS }
    val powerTop = graphTop(inSight.mapNotNull { it.pusch }.maxOrNull())
    val sinrTop = graphTop(inSight.mapNotNull { it.sinr }.maxOrNull())
    SeriesChart(
        history,
        listOf(
            Series("SNR (dB)", ChartColors.amber, -20.0, sinrTop, digits = 1) { it.sinr },
            Series("NPUSCH TX (dBm)", ChartColors.violet, -20.0, powerTop, digits = 1) { it.pusch },
        ),
        left = listOf(trim(sinrTop), trim((sinrTop - 20.0) / 2), "−20"),
        right = if (history.any { it.pusch != null } || ahead.any { it.pusch != null }) listOf(trim(powerTop), trim((powerTop - 20.0) / 2), "−20") else null,
        ahead = ahead,
        spanMs = own,
    )
}

/** Smooth Cat-M1 / eMTC card shown on LTE Data Metrics and Dedicated Mode pages when coverage enhancement is active. */
@Composable
internal fun CatM1Card(carrier: DiagCarrier?) {
    val active = carrier != null && (carrier.ceMode != null || carrier.dlRepetitions != null)
    AnimatedVisibility(visible = active, enter = nbEnter, exit = nbExit) {
        val c = carrier ?: return@AnimatedVisibility
        Column {
            Spacer(Modifier.height(10.dp))
            Card {
                Column(Modifier.animateContentSize(tween(200))) {
                    TitleChip("LTE-M / eMTC", ModemInk.second)
                    Facts(
                        "CE Mode", c.ceMode?.let { "Mode $it" },
                        "DL Repetitions", c.dlRepetitions?.let(::nbTrim1),
                    )
                    Facts(
                        "Narrowband", c.narrowband?.let { "NB #$it" },
                        "RBs / MCS", if (c.rbs != null || c.mcs != null) "${c.rbs?.let(::whole) ?: "–"} / ${c.mcs?.let(::whole) ?: "–"}" else null,
                    )
                    Spacer(Modifier.height(4.dp))
                }
            }
        }
    }
}

internal fun shortNbiotOpMode(opMode: String): String = when {
    opMode.startsWith("In-Band") -> "In-Band"
    else -> opMode
}

@Composable
private fun NbiotTotal(label: String, kbps: Double, modifier: Modifier = Modifier) {
    val colors = appColors
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        Text(label, style = AppType.px11, color = colors.mutedForeground)
        Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(nbKbpsValue(kbps), style = AppType.xl.copy(fontFeatureSettings = "tnum", fontWeight = FontWeight(600)), color = ModemInk.value)
            Text("kbps", style = AppType.px11, color = colors.mutedForeground, modifier = Modifier.padding(bottom = 4.dp))
        }
    }
}

private fun nbKbpsValue(kbps: Double): String = when {
    kbps >= 100.0 -> String.format(Locale.US, "%.0f", kbps)
    kbps >= 10.0 -> String.format(Locale.US, "%.1f", kbps)
    else -> String.format(Locale.US, "%.2f", kbps)
}

private fun kbpsText(kbps: Double): String = "${nbKbpsValue(kbps)} kbps"
private fun nbPct(value: Double): String = String.format(Locale.US, "%.1f %%", value)
private fun nbTrim1(value: Double): String = String.format(Locale.US, "%.1f", value).replace('-', '−')
private fun nbDbm(value: Double): String = (if (value % 1.0 == 0.0) "${value.toInt()} dBm" else String.format(Locale.US, "%.1f dBm", value)).replace('-', '−')
private fun nbScs(khz: Double): String = if (khz % 1.0 == 0.0) "${khz.toInt()} kHz" else String.format(Locale.US, "%.2f kHz", khz)
private fun nbPair(a: Int?, b: Int?): String? = if (a == null && b == null) null else "${a ?: "–"} / ${b ?: "–"}".replace('-', '−')
private fun nbScale(value: Double): String = if (value >= 10.0) value.roundToInt().toString() else String.format(Locale.US, "%.1f", value).trimEnd('0').trimEnd('.')

private fun niceKbps(peak: Double): Double {
    if (peak <= 10.0) return 10.0
    val exp = kotlin.math.floor(kotlin.math.log10(peak))
    val step = 10.0.pow(exp) / 2.0
    return ceil(peak / step) * step
}
