package com.efira.app.ui.modem

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.efira.app.R
import com.efira.app.modem.Rat
import com.efira.app.modem.ResolvedSim
import com.efira.app.modem.qc.DebugCarrier
import com.efira.app.modem.qc.DebugDrx
import com.efira.app.modem.qc.DebugIms
import com.efira.app.modem.qc.DiagNrCarrier
import com.efira.app.modem.qc.ModemDebug
import com.efira.app.ui.settings.Card
import java.util.Locale
import kotlin.math.roundToInt

/*
 * Extra rows for data beyond the usual ([ModemDebug]: MediaTek with the logging agent; Qualcomm's DCI and DRX logs), present
 * only when the modem reports it.
 */

internal fun ModemDebug.of(cc: Int): DebugCarrier? = carriers.firstOrNull { it.cc == cc }

/** A carrier's PDCCH aggregation level and DCI format shares ([DebugCarrier]'s counts), laid out like the modulation shares. */
@Composable
internal fun PdcchLines(levels: List<Int>?, formats: List<Int>?) {
    PartLine()
    MatrixTitles(listOf("AL 1", "AL 2", "AL 4"))
    MatrixLine("PDCCH", 3) { Share(portion(levels, it)) }
    MatrixTitles(listOf("AL 8", "AL 16"))
    MatrixLine("PDCCH", 2) { Share(portion(levels, it + 3)) }
    MatrixTitles(listOf("DCI x_0", "DCI x_1"))
    // Formats in counting order: 0_0, 0_1 (UL), 1_0, 1_1 (DL), then those without a grant.
    MatrixLine("Downlink", 2) { Share(portion(formats, it + 2)) }
    MatrixLine("Uplink", 2) { Share(portion(formats, it)) }
}

/** Each carrier's four receive antennas, one column each. */
@Composable
internal fun AntennasCard(sim: ResolvedSim, debug: ModemDebug) {
    val list = nrCarriers(sim)
    if (list.isEmpty()) return
    val leg = !sa(sim)
    Card {
        list.forEachIndexed { index, carrier ->
            if (index > 0) PartLine()
            val ink = carrierInk(index)
            val told = debug.of(carrier.cc)
            MatrixTitles((0..3).map { "RX$it" }, label = nrTitle(carrier, index, leg), labelColor = ink)
            MatrixLine("DMRS SNR", 4) { k -> told?.snr?.getOrNull(k).let { LevelBar(Level.SINR, it, it?.let { v -> "${trim(v)} dB" }, rat = Rat.NR) } }
            MatrixLine("Timing Error", 4) { k -> Plain(told?.timingError?.getOrNull(k)?.let { trim(it.toDouble()) }, ink) }
            MatrixLine("Timing Offset", 4) { k -> Plain(told?.timingOffset?.getOrNull(k)?.let { trim(it.toDouble()) }, ink) }
            MatrixLine("Freq. Error", 1) { Plain(told?.frequencyError?.let { trim(it.toDouble()) }, ink) }
        }
    }
    Hint(stringResource(R.string.modem_debug_units))
}

/**
 * Each carrier's SNR per receive antenna, measured on the SSB and on the tracking signal ([DiagNrCarrier.sinrRx],
 * [DiagNrCarrier.csiSinrRx]). Six antennas leave no room for the unit.
 */
@Composable
internal fun AntennaSnrCard(list: List<DiagNrCarrier>, leg: Boolean) {
    val antennas = if (list.any { antennasOf(it) > 4 }) 6 else 4
    Card {
        list.forEachIndexed { index, carrier ->
            if (index > 0) PartLine()
            MatrixTitles((0 until antennas).map { "RX$it" }, label = nrTitle(carrier, index, leg), labelColor = carrierInk(index))
            for ((name, values) in listOf("SS SINR" to carrier.sinrRx, "CSI SINR" to carrier.csiSinrRx)) {
                MatrixLine(name, antennas) { k ->
                    val value = values?.getOrNull(k)
                    LevelBar(Level.SINR, value, value?.let { if (antennas > 4) level(Math.round(it).toDouble()) else "${level(it)} dB" }, rat = Rat.NR)
                }
            }
        }
    }
}

/** How many antennas [carrier] has an SNR for, counted up to the last one with a value. */
internal fun antennasOf(carrier: DiagNrCarrier): Int =
    maxOf(carrier.sinrRx.orEmpty().indexOfLast { it != null }, carrier.csiSinrRx.orEmpty().indexOfLast { it != null }) + 1

/**
 * [content] of [value], unfolding when a value first comes and folding up with the last one when it goes; there at once
 * when the page opens with it.
 */
@Composable
internal fun <T : Any> Unfold(value: T?, content: @Composable ColumnScope.(T) -> Unit) {
    // Kept without being state: reading it triggers nothing.
    val kept = remember { arrayOfNulls<Any>(1) }
    if (value != null) kept[0] = value
    AnimatedVisibility(
        value != null,
        enter = expandVertically(tween(UNFOLD_MS), expandFrom = Alignment.Top) + fadeIn(tween(UNFOLD_MS)),
        exit = shrinkVertically(tween(UNFOLD_MS), shrinkTowards = Alignment.Top) + fadeOut(tween(UNFOLD_MS)),
        label = "unfold",
    ) {
        @Suppress("UNCHECKED_CAST")
        val shown = (value ?: kept[0]) as T?
        if (shown != null) Column { content(shown) }
    }
}

private const val UNFOLD_MS = 220

@Composable
internal fun DrxCard(drx: DebugDrx) {
    fun ms(value: Int?): String? = value?.let { "$it ms" }
    fun slots(value: Int?): String? = value?.let { if (it == 1) "1 slot" else "$it slots" }
    Card {
        Section("DRX")
        Facts("State", drx.active?.let { if (it) "Active" else "Inactive" }, "Active Time", drx.awake?.let { "${it.roundToInt()} %" }, "Long Cycle", ms(drx.longCycleMs))
        Facts(
            "On Duration", drx.onDurationMs?.let { "${trim(it)} ms" }, "Inactivity", ms(drx.inactivityMs),
            "Short Cycle", drx.shortCycleMs?.let { if ((drx.shortCycles ?: 0) > 0) "$it ms × ${drx.shortCycles}" else "$it ms" },
        )
        Facts("Retx DL", slots(drx.retransmissionDown), "Retx UL", slots(drx.retransmissionUp), "", "")
        Spacer(Modifier.height(4.dp))
    }
}

/** IMS registration across its sessions. */
@Composable
internal fun ImsCard(ims: DebugIms) {
    Card {
        Section("IMS")
        Facts("Registration", ims.state, "Time Left", ims.leftSeconds?.let(::leftText))
        Facts("P-CSCF", ims.proxy, null, null)
        Spacer(Modifier.height(4.dp))
    }
    Spacer(Modifier.height(10.dp))
}

/** The PA mode as text. */
internal fun paMode(mode: Int?): String? = mode?.let { listOf("High", "Mid", "Low").getOrNull(it) }

/** The antennas a carrier is transmitted from. */
internal fun antennasText(told: DebugCarrier?): String? = told?.antennas?.takeIf { it.isNotEmpty() }?.joinToString(" + ")

/** The share of [kind] in [counts], %; null when nothing was counted. */
internal fun portion(counts: List<Int>?, kind: Int): Double? {
    val all = counts?.sum()?.takeIf { it > 0 } ?: return null
    return (counts.getOrElse(kind) { 0 } * 1000.0 / all).roundToInt() / 10.0
}

internal fun bytesText(bytes: Long): String = when {
    bytes < 1_000 -> "$bytes B"
    bytes < 1_000_000 -> String.format(Locale.US, "%.1f KB", bytes / 1e3)
    else -> String.format(Locale.US, "%.1f MB", bytes / 1e6)
}

internal fun leftText(seconds: Long): String = when {
    seconds < 60 -> "$seconds s"
    seconds < 3_600 -> "${seconds / 60} min"
    else -> "${seconds / 3_600} h ${seconds % 3_600 / 60} min"
}
