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
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.efira.app.R
import com.efira.app.modem.RadioCell
import com.efira.app.modem.ResolvedSim
import com.efira.app.modem.qc.CdmaPilot
import com.efira.app.modem.qc.cdmaBandFrequency
import com.efira.app.modem.qc.cdmaDownlinkMhz
import com.efira.app.ui.settings.Card
import com.efira.app.ui.settings.hideId
import java.util.Locale

/**
 * CDMA (1xRTT) and 1xEV (HDR) data and dedicated-mode pages.
 */

private val legacyEnter = fadeIn(tween(200)) + expandVertically(tween(220))
private val legacyExit = fadeOut(tween(150)) + shrinkVertically(tween(180))

@Composable
internal fun CdmaDataPage(sim: ResolvedSim, problem: String?) {
    PageHeading("1xRTT Data")
    val cell = sim.primary?.cell
    val cdma = sim.sim.diag?.cdma
    if (cell == null && cdma == null) {
        Hint(problem?.let { stringResource(R.string.modem_metrics_failed, it) } ?: stringResource(R.string.modem_metrics_wait), error = problem != null)
        return
    }
    val band = cdma?.band ?: cell?.band
    val ch = cdma?.channel ?: cell?.arfcn
    val freq = if (band != null && ch != null) cdmaDownlinkMhz(band, ch) else null
    val rssi = cdma?.rssi ?: cell?.rssi
    val ecio = cdma?.ecio ?: cell?.rsrq
    val rxDiv = cdma?.rssiRx?.takeIf { it.size >= 2 && (it[0] != null || it[1] != null) }
        ?.let { "${it[0]?.let(::legacyDbm) ?: "–"} / ${it[1]?.let(::legacyDbm) ?: "–"}" }

    Card {
        Column(Modifier.animateContentSize(tween(200))) {
            TitleChip("CDMA Radio Link", ModemInk.lte)
            Facts("Band Class", band?.let { b -> listOfNotNull("BC$b", cdmaBandFrequency(b)).joinToString(" · ") }, "Channel / Freq", ch?.let { c -> freq?.let { "$c / ${legacyMhz(it)}" } ?: c.toString() })
            Facts("Serving PN", (cdma?.pn ?: cell?.pci)?.let { hideId(it) }, "Searcher State", cdma?.state)
            Facts("RSSI", rssi?.let(::legacyDbm), "Ec/Io", ecio?.let(::legacyDb))
            Facts("UE TxPower", cdma?.txPower?.let(::legacyDbm), "Forward FER", cdma?.fer?.let(::legacyPct))
            Facts("Rx Diversity", rxDiv, "Radio Config", cdma?.radioConfig?.let { "RC$it" })
            Facts("SID / NID", listOfNotNull(cell?.let(::sidOf), cell?.tac?.toString()).takeIf { it.isNotEmpty() }?.joinToString(" / "), "Base ID", cell?.cellId?.let { hideId(it) })
            Spacer(Modifier.height(4.dp))
        }
    }

    PilotSetsCard("CDMA Pilot Sets", cdma?.pilots.orEmpty())
}

@Composable
internal fun CdmaDedicatedPage(sim: ResolvedSim) {
    PageHeading("CDMA Dedicated Mode")
    val cdma = sim.sim.diag?.cdma
    val cell = sim.primary?.cell
    Card {
        Column(Modifier.animateContentSize(tween(200))) {
            Spacer(Modifier.height(4.dp))
            Facts("State", cdma?.state, "Radio Config", cdma?.radioConfig?.let { "RC$it" })
            Facts("UE TxPower", cdma?.txPower?.let(::legacyDbm), "Forward FER", cdma?.fer?.let(::legacyPct))
            Facts("RSSI", (cdma?.rssi ?: cell?.rssi)?.let(::legacyDbm), "Ec/Io", (cdma?.ecio ?: cell?.rsrq)?.let(::legacyDb))
            Spacer(Modifier.height(4.dp))
        }
    }
    if (cdma == null) Hint(stringResource(R.string.modem_cdma_wait))
}

@Composable
internal fun EvdoDataPage(sim: ResolvedSim, problem: String?) {
    PageHeading("1xEV Data")
    val cell = sim.primary?.cell
    val evdo = sim.sim.diag?.evdo
    if (cell == null && evdo == null) {
        Hint(problem?.let { stringResource(R.string.modem_metrics_failed, it) } ?: stringResource(R.string.modem_metrics_wait), error = problem != null)
        return
    }
    val band = evdo?.band ?: cell?.band
    val ch = evdo?.channel ?: cell?.arfcn
    val freq = if (band != null && ch != null) cdmaDownlinkMhz(band, ch) else null
    val rssi = evdo?.rssi ?: cell?.rssi
    val ecio = evdo?.ecio ?: cell?.rsrq
    val sinr = evdo?.sinr ?: cell?.sinr
    val rxDiv = evdo?.rssiRx?.takeIf { it.size >= 2 && (it[0] != null || it[1] != null) }
        ?.let { "${it[0]?.let(::legacyDbm) ?: "–"} / ${it[1]?.let(::legacyDbm) ?: "–"}" }

    AnimatedVisibility(visible = evdo?.dlKbps != null, enter = legacyEnter, exit = legacyExit) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Total("DRC Rate", evdo?.dlKbps?.div(1000.0), Modifier.weight(1f))
            Spacer(Modifier.weight(1f))
        }
    }

    Card {
        Column(Modifier.animateContentSize(tween(200))) {
            TitleChip("1xEV Air Link", ModemInk.nr)
            Facts("AT State", evdo?.state, "Session State", evdo?.sessionState)
            Facts("Band Class", band?.let { b -> listOfNotNull("BC$b", cdmaBandFrequency(b)).joinToString(" · ") }, "Channel / Freq", ch?.let { c -> freq?.let { "$c / ${legacyMhz(it)}" } ?: c.toString() })
            Facts("Serving PN", (evdo?.pn ?: cell?.pci)?.let { hideId(it) }, "Color Code", evdo?.colorCode?.toString())
            Facts("DRC Index", evdo?.drc?.let { d -> evdo.dlKbps?.let { "DRC $d (${legacyKbps(it)})" } ?: "DRC $d" }, "PER", evdo?.per?.let(::legacyPct))
            Facts("RSSI / Io", rssi?.let(::legacyDbm), "Ec/Io", ecio?.let(::legacyDb))
            Facts("SINR", sinr?.let(::legacyDb), "Rx Diversity", rxDiv)
            Spacer(Modifier.height(4.dp))
        }
    }

    AnimatedVisibility(
        visible = evdo?.txPower != null || evdo?.txPilotPower != null || evdo?.txOpenLoop != null,
        enter = legacyEnter, exit = legacyExit,
    ) {
        Column {
            Spacer(Modifier.height(10.dp))
            Card {
                Column(Modifier.animateContentSize(tween(200))) {
                    TitleChip("1xEV Power Control", ModemInk.up)
                    Facts("TX Total", evdo?.txPower?.let(::legacyDbm), "TX Pilot", evdo?.txPilotPower?.let(::legacyDbm))
                    Facts("TX Open Loop", evdo?.txOpenLoop?.let(::legacyDbm), "TX Closed Adj", evdo?.txClosedLoop?.let(::legacyDb))
                    Spacer(Modifier.height(4.dp))
                }
            }
        }
    }

    PilotSetsCard("1xEV Pilot Sets", evdo?.pilots.orEmpty())
}

@Composable
internal fun EvdoDedicatedPage(sim: ResolvedSim) {
    PageHeading("1xEV Dedicated Mode")
    val evdo = sim.sim.diag?.evdo
    Card {
        Column(Modifier.animateContentSize(tween(200))) {
            Spacer(Modifier.height(4.dp))
            Facts("AT State", evdo?.state, "Session State", evdo?.sessionState)
            Facts("Hybrid Mode", evdo?.hybrid?.let { if (it) "On" else "Off" }, "DRC", evdo?.drc?.toString())
            Facts("TX Total", evdo?.txPower?.let(::legacyDbm), "TX Pilot", evdo?.txPilotPower?.let(::legacyDbm))
            Facts("PER", evdo?.per?.let(::legacyPct), "SINR", evdo?.sinr?.let(::legacyDb))
            Spacer(Modifier.height(4.dp))
        }
    }
    if (evdo == null) Hint(stringResource(R.string.modem_cdma_wait))
}

@Composable
private fun PilotSetsCard(title: String, pilots: List<CdmaPilot>) {
    AnimatedVisibility(visible = pilots.isNotEmpty(), enter = legacyEnter, exit = legacyExit) {
        Column {
            Spacer(Modifier.height(10.dp))
            Card {
                Column(Modifier.animateContentSize(tween(200))) {
                    TitleChip(title, ModemInk.second)
                    for (p in pilots.sortedWith(compareBy<CdmaPilot> { it.set }.thenByDescending { it.ecio ?: -999.0 })) {
                        val tag = when (p.set) {
                            0 -> "Active"
                            1 -> "Cand"
                            else -> "Nbr"
                        }
                        val chan = listOfNotNull(p.band?.let { "BC$it" }, p.channel?.toString()).joinToString(" / ").ifEmpty { null }
                        Facts("$tag · PN ${hideId(p.pn)}", p.ecio?.let(::legacyDb), "Ch", chan)
                    }
                    Spacer(Modifier.height(4.dp))
                }
            }
        }
    }
}

/**
 * The cell's SID. Every source puts the SID in the MNC's place exactly when it has no network code (MCC); with one,
 * the MNC is the network's and the SID is not known.
 */
internal fun sidOf(cell: RadioCell): String? = cell.mnc.takeIf { cell.mcc == null }

private fun legacyDbm(v: Double): String = String.format(Locale.US, "%.1f dBm", v).replace('-', '−')
private fun legacyDb(v: Double): String = String.format(Locale.US, "%.1f dB", v).replace('-', '−')
private fun legacyPct(v: Double): String = String.format(Locale.US, "%.1f %%", v)
private fun legacyMhz(v: Double): String = String.format(Locale.US, "%.1f MHz", v)
private fun legacyKbps(v: Double): String = if (v >= 1000.0) String.format(Locale.US, "%.2f Mbps", v / 1000.0) else String.format(Locale.US, "%.1f kbps", v)
