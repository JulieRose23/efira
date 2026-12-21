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
import com.efira.app.modem.AHEAD_MS
import com.efira.app.modem.HISTORY_MS
import com.efira.app.modem.ResolvedSim
import com.efira.app.modem.Sample
import com.efira.app.modem.SimSessions
import com.efira.app.modem.UmtsCellInfo
import com.efira.app.modem.qc.DiagWcdma
import com.efira.app.ui.settings.Card
import com.efira.app.ui.settings.hideId
import java.util.Locale

/**
 * WCDMA pages. RRC fields come from [UmtsCellInfo] (any rooted modem); RACH, dedicated-mode power control and
 * HSPA+ / DC-HSDPA / HSUPA / RLC metrics from [DiagWcdma] (Qualcomm 0x4xxx logs, Shannon 3G items, MediaTek EM).
 */

@Composable
internal fun WcdmaRachPage(sim: ResolvedSim, info: UmtsCellInfo?) {
    PageHeading("WCDMA RACH Analysis")
    sim.primary?.cell ?: return
    val wcdma = sim.sim.diag?.wcdma
    Card {
        Spacer(Modifier.height(4.dp))
        Facts("Establish Cause", info?.cause?.let(::words), null, null)
        Facts("Preamble Count", wcdma?.rachPreambles?.toString(), "Max Preamble", wcdma?.rachMaxPreambles?.toString())
        Facts("Preamble Offset", wcdma?.rachPowerOffset?.let { "${trim(it.toDouble())} dB" }, "TxPower", wcdma?.rachTxPower?.let(::dbm))
        Facts("Message Length", wcdma?.rachMessageLength?.let { "$it ms" }, "Max TxPower", (info?.maxTxPower ?: wcdma?.rachMaxTxPower)?.let { dbm(it.toDouble()) })
        Facts("AICH Status", wcdma?.rachAichStatus?.let(::aichName), null, null)
        Spacer(Modifier.height(4.dp))
    }
    if (info?.cause == null && wcdma?.rachPreambles == null && wcdma?.rachTxPower == null) {
        Hint(stringResource(R.string.modem_wcdma_rach_wait))
    }
}

/** Speech quality is a call's commonest frame type (Shannon); MOS and delays are not the modem's measurements. */
@Composable
internal fun WcdmaDedicatedPage(sim: ResolvedSim, info: UmtsCellInfo?) {
    PageHeading("WCDMA Dedicated Mode")
    sim.primary?.cell ?: return
    val diag = sim.sim.diag
    val wcdma = diag?.wcdma
    val spoken = diag?.speech
    // The modem's own state where it reports one, else RRC signalling's.
    val rrc = wcdma?.rrcState ?: info?.rrcState
    val rxDiv = wcdma?.rssiRx?.takeIf { it.size >= 2 && it[0] != null && it[1] != null }
        ?.let { "${dbm(it[0]!!)} / ${dbm(it[1]!!)}" }
    // Power control as RRC signalling set it up where it was heard, else as the modem reports it.
    val algorithm = info?.powerControlAlgorithm ?: wcdma?.powerControlAlgorithm
    val tpcStep = if (info?.powerControlAlgorithm != null) info.tpcStepDb else wcdma?.tpcStepDb
    Card {
        Column(Modifier.animateContentSize(tween(200))) {
            Spacer(Modifier.height(4.dp))
            Facts("RRC State", rrc, "Rx Diversity", rxDiv)
            Facts("SIR", wcdma?.sir?.let { "${trim(it)} dB" }, "UE TxPower", wcdma?.txPower?.let(::dbm))
            Facts("Power Ctrl Alg.", algorithm?.let { "PCA $it" }, "TxPower Command UL", wcdma?.tpcUp?.let { "${trim(it)} %" })
            Facts("TPC Step Size", tpcStep?.let { "$it dB" }, "TxPower Command DL", wcdma?.tpcDown?.let { "${trim(it)} %" })
            Facts("Speech Codec DL", spoken?.down?.let(::kbpsNamed), "Speech Codec UL", spoken?.up?.let(::kbpsNamed))
            Facts("Speech Quality DL", wcdma?.speechFrameDown?.let { SPEECH_QUALITY.getOrNull(it) }, "Speech Quality UL", wcdma?.speechFrameUp?.let { SPEECH_QUALITY.getOrNull(it) })
            Spacer(Modifier.height(4.dp))
        }
    }
    if (rrc != "CELL_DCH") Hint(stringResource(R.string.modem_wcdma_dedicated_none))
}

/**
 * HSDPA / DC-HSDPA, HSUPA / EUL and RLC AM data metrics with a live throughput chart; [info] gives the RRC state from
 * signalling where the modem's diagnostics do not.
 */
@Composable
internal fun WcdmaDataPage(sim: ResolvedSim, history: List<Sample>, problem: String?, ahead: List<Sample> = emptyList(), info: UmtsCellInfo? = null) {
    PageHeading("WCDMA Data Metrics")
    val diag = sim.sim.diag
    if (diag == null) {
        Hint(if (problem == null) stringResource(R.string.modem_metrics_wait) else stringResource(R.string.modem_metrics_failed, problem), error = problem != null)
        return
    }
    val wcdma = diag.wcdma
    val hsdpa = wcdma?.hsdpa
    val hsupa = wcdma?.hsupa
    val hasRlc = wcdma?.rlcDownMbps != null || wcdma?.rlcUpMbps != null || wcdma?.rlcDownError != null || wcdma?.rlcUpRetx != null

    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Total("Thput DL", wcdmaDownMbps(wcdma), Modifier.weight(1f))
        Total("Thput UL", wcdmaUpMbps(wcdma), Modifier.weight(1f))
    }

    val enter = fadeIn(tween(200)) + expandVertically(tween(220))
    val exit = fadeOut(tween(150)) + shrinkVertically(tween(180))

    AnimatedVisibility(visible = wcdmaNothingMoves(wcdma, info?.rrcState), enter = enter, exit = exit) {
        Hint(stringResource(R.string.modem_gprs_idle))
    }

    // DC-HSDPA primary vs secondary carrier matrix when dual-carrier is active.
    val showDc = hsdpa != null && (hsdpa.dualCarrier || hsdpa.carriers.size >= 2)
    AnimatedVisibility(visible = showDc, enter = enter, exit = exit) {
        val h = hsdpa ?: return@AnimatedVisibility
        val c0 = h.carriers.firstOrNull { it.index == 0 }
        val c1 = h.carriers.firstOrNull { it.index == 1 }
        val cell0 = wcdma?.cells?.firstOrNull { it.set == 0 }
        val cell1 = wcdma?.cells?.firstOrNull { it.set == 1 }
        Column {
            Spacer(Modifier.height(8.dp))
            Card {
                TitleChip("DC-HSDPA Carriers", ModemInk.lte)
                MatrixTitles(listOf("Primary (C0)", "Secondary (C1)"))
                MatrixLine("UARFCN / PSC", 2) { col ->
                    val cell = if (col == 0) cell0 else cell1
                    Plain(cell?.let { "${it.uarfcn}/${hideId(it.psc)}" })
                }
                MatrixLine("RSCP / EcNo", 2) { col ->
                    val cell = if (col == 0) cell0 else cell1
                    Plain(cell?.rscp?.let { r -> "${trim(r)} / ${cell.ecio?.let(::trim) ?: "–"}" }?.replace('-', '−'))
                }
                MatrixLine("MAC Thput", 2) { col -> Plain((if (col == 0) c0 else c1)?.mbps?.let(::wcdmaRate)) }
                MatrixLine("L1 Sched", 2) { col -> Plain((if (col == 0) c0 else c1)?.mbpsScheduled?.let(::wcdmaRate)) }
                MatrixLine("BLER", 2) { col -> Plain((if (col == 0) c0 else c1)?.bler?.let(::pct)) }
                MatrixLine("CQI", 2) { col -> Plain((if (col == 0) c0 else c1)?.cqi?.let(::trim1)) }
                MatrixLine("Codes", 2) { col -> Plain((if (col == 0) c0 else c1)?.codes?.let(::trim1)) }
                MatrixLine("Modulation", 2) { col -> Plain((if (col == 0) c0 else c1)?.modulation) }
            }
        }
    }

    // HSDPA summary card, unless every row of it would be a dash.
    val hsdpaFacts = hsdpa != null && listOf(hsdpa.mbps, hsdpa.bler, hsdpa.initialBler, hsdpa.cqi, hsdpa.codes, hsdpa.modulation, hsdpa.mods, hsdpa.ack, hsdpa.nack, hsdpa.dtx).any { it != null }
    AnimatedVisibility(visible = hsdpaFacts, enter = enter, exit = exit) {
        val h = hsdpa ?: return@AnimatedVisibility
        val title = buildString {
            append(if (h.dualCarrier) "DC-HSDPA" else "HSDPA")
            h.category?.let { append(" · Cat $it") }
            if (h.qam64) append(" · 64QAM")
        }
        Column {
            Spacer(Modifier.height(10.dp))
            Card {
                Column(Modifier.animateContentSize(tween(200))) {
                    TitleChip(title, ModemInk.lte)
                    Facts("MAC Thput", h.mbps?.let(::wcdmaRate), "L1 Sched", h.mbpsScheduled?.let(::wcdmaRate))
                    Facts("BLER", h.bler?.let(::pct), "iBLER", h.initialBler?.let(::pct))
                    Facts("CQI", h.cqi?.let(::trim1), "Codes", h.codes?.let(::trim1))
                    Facts("Modulation", h.modulation, "Mod Share", modShare(h.mods))
                    if (h.ack != null || h.nack != null || h.dtx != null) {
                        Facts("ACK / NACK", pairPct(h.ack, h.nack), "DTX", h.dtx?.let(::pct))
                    }
                    Spacer(Modifier.height(4.dp))
                }
            }
        }
    }

    // HSUPA / EUL card.
    AnimatedVisibility(visible = hsupa != null, enter = enter, exit = exit) {
        val u = hsupa ?: return@AnimatedVisibility
        val title = buildString {
            append("HSUPA / EUL")
            u.ttiMs?.let { append(" · $it ms TTI") }
        }
        val edpdch = listOfNotNull(u.spreadingFactor, u.modulation).joinToString(" ").ifEmpty { null }
        Column {
            Spacer(Modifier.height(10.dp))
            Card {
                Column(Modifier.animateContentSize(tween(200))) {
                    TitleChip(title, ModemInk.up)
                    Facts("MAC Thput", u.mbps?.let(::wcdmaRate), "L1 PHY", u.mbpsPhy?.let(::wcdmaRate))
                    Facts("ReTX Rate", u.retx?.let(::pct), "DTX Rate", u.dtx?.let(::pct))
                    Facts("Mean E-TFCI", u.etfci?.let(::trim1), "Serving Grant", u.servingGrant?.let(::trim1))
                    Facts("Happy Bit", u.happy?.let(::pct), "DPCCH Power", u.dpcchPower?.let(::dbm))
                    if (u.ack != null || u.nack != null || edpdch != null) {
                        Facts("HICH ACK/NACK", pairPct(u.ack, u.nack), "E-DPDCH", edpdch)
                    }
                    Spacer(Modifier.height(4.dp))
                }
            }
        }
    }

    // RLC AM layer throughput card.
    AnimatedVisibility(visible = hasRlc, enter = enter, exit = exit) {
        Column {
            Spacer(Modifier.height(10.dp))
            Card {
                TitleChip("RLC AM Layer", ModemInk.second)
                MatrixTitles(listOf("Downlink", "Uplink"))
                MatrixLine("RLC Thput", 2) { col -> Plain((if (col == 0) wcdma?.rlcDownMbps else wcdma?.rlcUpMbps)?.let(::wcdmaRate)) }
                MatrixLine("RLC Errors", 2) { col -> Plain((if (col == 0) wcdma?.rlcDownError else wcdma?.rlcUpRetx)?.let(::pct)) }
            }
        }
    }

    Spacer(Modifier.height(10.dp))
    val own = ownSpan(history)
    val span = LocalChartSpan.current.span(own)
    val moment = history.lastOrNull()?.at ?: 0L
    val inSight = history.filter { it.at >= moment - span } + ahead.filter { it.at <= moment + AHEAD_MS * span / HISTORY_MS }
    val top = nice(inSight.maxOfOrNull { maxOf(it.down ?: 0.0, it.up ?: 0.0) } ?: 0.0)
    SeriesChart(
        history,
        listOf(
            Series("Thput DL", ChartColors.red, 0.0, top, fillable = true, digits = 2) { it.down },
            Series("Thput UL", ChartColors.blue, 0.0, top, fillable = true, digits = 2) { it.up },
        ),
        left = listOf(wcdmaScale(top), wcdmaScale(top / 2), "0"),
        ahead = ahead,
        spanMs = own,
    )
}

/** Downlink throughput: HS-DSCH MAC, else RLC; null when neither was measured. */
internal fun wcdmaDownMbps(wcdma: DiagWcdma?): Double? = wcdma?.hsdpa?.mbps ?: wcdma?.rlcDownMbps

/** Uplink throughput: E-DCH MAC, else RLC; null when neither was measured. */
internal fun wcdmaUpMbps(wcdma: DiagWcdma?): Double? = wcdma?.hsupa?.mbps ?: wcdma?.rlcUpMbps

/**
 * No HSPA or RLC figure while the RRC state (the modem's, else [signalled] from RRC signalling) has no connection that
 * carries data: idle, CELL_PCH, URA_PCH. Without a known state nothing is claimed.
 */
internal fun wcdmaNothingMoves(wcdma: DiagWcdma?, signalled: String? = null): Boolean {
    val measured = wcdma != null && (wcdma.hsdpa != null || wcdma.hsupa != null || wcdma.rlcDownMbps != null ||
        wcdma.rlcDownError != null || wcdma.rlcUpMbps != null || wcdma.rlcUpRetx != null)
    return !measured && (wcdma?.rrcState ?: signalled) in NO_DATA_STATES
}

private val NO_DATA_STATES = setOf("IDLE", "CELL_PCH", "URA_PCH")

/** PDP contexts as their SM messages set them up. */
@Composable
internal fun WcdmaSessionsPage(sessions: SimSessions?) {
    PageHeading("WCDMA UTRA Sessions")
    val contexts = sessions?.pdp.orEmpty()
    if (contexts.isEmpty()) {
        Hint(stringResource(R.string.modem_sessions_none))
        return
    }
    for ((index, context) in contexts.withIndex()) {
        if (index > 0) Spacer(Modifier.height(10.dp))
        Card {
            TitleChip("Session #${index + 1}", ModemInk.second)
            val qos = context.qos
            Facts("Context", "Primary", "NSAPI", context.nsapi?.toString())
            Facts("APN", context.apn, "State", if (context.active) "Active" else "Activating")
            Facts("MBR DL/UL", pair(qos?.maxDownKbps, qos?.maxUpKbps), "GBR DL/UL", pair(qos?.guaranteedDownKbps, qos?.guaranteedUpKbps))
            // Zero-width spaces let a long IPv6 address wrap after a colon, not inside a group.
            Facts("PDN IP", hideId(context.address?.replace(":", ":\u200B")), null, null)
            Spacer(Modifier.height(4.dp))
        }
    }
}

/** Down and up bit rates as "2048 / 512 kbps"; null when neither is known. */
private fun pair(down: Int?, up: Int?): String? =
    if (down == null && up == null) null else "${down ?: "–"} / ${up ?: "–"} kbps"

private fun aichName(code: Int): String = when (code) {
    0 -> "No ACK"
    1 -> "Positive ACK"
    2 -> "Negative ACK"
    else -> code.toString()
}

private fun wcdmaRate(mbps: Double): String = if (mbps < 1.0) {
    String.format(Locale.US, "%.0f kbps", mbps * 1000.0)
} else {
    String.format(Locale.US, "%.2f Mbps", mbps)
}

private fun pct(value: Double): String = String.format(Locale.US, "%.1f %%", value)
private fun trim1(value: Double): String = String.format(Locale.US, "%.1f", value)
private fun wcdmaScale(value: Double): String = String.format(Locale.US, "%.2f", value).trimEnd('0').trimEnd('.')

private fun pairPct(a: Double?, b: Double?): String? =
    if (a == null && b == null) null else "${a?.let { String.format(Locale.US, "%.0f%%", it) } ?: "–"} / ${b?.let { String.format(Locale.US, "%.0f%%", it) } ?: "–"}"

private fun modShare(mods: List<Long>?): String? {
    if (mods == null || mods.size < 3) return null
    val total = mods.sum()
    if (total <= 0) return null
    val labels = listOf("Q", "16Q", "64Q")
    return (2 downTo 0).mapNotNull { i ->
        if (mods[i] <= 0) null else "${labels[i]} ${mods[i] * 100 / total}%"
    }.joinToString(" · ").ifEmpty { null }
}

/** Splits a camelCase value into words: "originatingConversationalCall" to "Originating Conversational Call". */
private fun words(value: String): String =
    value.replace(Regex("([a-z0-9])([A-Z])"), "$1 $2").replace('-', ' ').replaceFirstChar { it.titlecase(Locale.US) }

private fun dbm(value: Double): String = (if (value % 1.0 == 0.0) "${value.toInt()} dBm" else String.format(Locale.US, "%.1f dBm", value)).replace('-', '−')
