package com.efira.app.ui.modem

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import com.efira.app.ui.settings.Text
import androidx.compose.ui.text.style.TextAlign
import com.efira.app.ui.theme.AppType
import com.efira.app.ui.theme.appColors
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.efira.app.R
import com.efira.app.modem.GprsLink
import com.efira.app.modem.GsmCellInfo
import com.efira.app.modem.GsmCellSelection
import com.efira.app.modem.PdpQos
import com.efira.app.modem.Rat
import com.efira.app.modem.ResolvedSim
import com.efira.app.modem.Sample
import com.efira.app.modem.SimSessions
import com.efira.app.modem.gsmBand
import com.efira.app.modem.gsmPowerDbm
import com.efira.app.modem.qc.DiagGprs
import com.efira.app.modem.qc.GsmFrequency
import com.efira.app.modem.qc.GsmSpeech
import com.efira.app.modem.qc.GsmTimeslotChannel
import com.efira.app.ui.settings.Card
import com.efira.app.ui.settings.hideId
import java.util.Locale

/**
 * GSM pages from the serving cell's broadcast (TS 44.018): SI 3 matched by the serving Cell Identity, SI 13 and
 * SI 2quater as last read. Root on Qualcomm (0x512F).
 */

/** The serving cell's SI 3 among those the modem read (it reads neighbours' too). */
private fun servingSelection(sim: ResolvedSim, info: GsmCellInfo?): GsmCellSelection? {
    val id = sim.primary?.cell?.cellId?.toInt() ?: return null
    return info?.cells?.get(id)
}

/** The serving cell's camping and reselection parameters, and the GPRS timers. */
@Composable
internal fun GsmConfigPage(sim: ResolvedSim, info: GsmCellInfo?) {
    PageHeading("GSM Cell Config")
    val cell = sim.primary?.cell ?: return
    val selection = servingSelection(sim, info)
    // Without its SI 3, the parameters the modem says it selected the cell by.
    val told = sim.sim.diag?.gsm?.selection
    Card {
        Spacer(Modifier.height(4.dp))
        Facts("Band Class", gsmBand(cell.arfcn, cell.mcc), null, null)
        Facts("QSearch_I", info?.qsearchI?.let(::qsearch), "QOffset", info?.fddQoffset?.let(::fddQoffset))
        Facts(
            "CRH", (selection?.hysteresisDb ?: told?.hysteresisDb)?.let { "$it dB" },
            "RxLev Access Min", (selection?.rxLevAccessMin ?: told?.rxLevAccessMin)?.let { dbm(-110 + it) },
        )
        Facts("Penalty Time", selection?.penaltyTime?.let { if (it == 31) "–" else "${(it + 1) * 20} s" }, "CRO", selection?.reselectOffsetDb?.let { "$it dB" })
        Facts("CBA", selection?.let { if (it.barred) "Barred" else "Allowed" }, "NECI", (selection?.neci ?: told?.neci)?.let { if (it) "1" else "0" })
        Facts(
            "T3212", selection?.let { if (it.t3212 == 0) "Off" else "${it.t3212 * 6} min" },
            "T3168", info?.gprs?.let { "${it.t3168Ms} ms" },
            "T3192", info?.gprs?.let { "${it.t3192Ms} ms" },
        )
        Spacer(Modifier.height(4.dp))
    }
    if (selection == null) Hint(stringResource(R.string.modem_gsm_broadcast_wait))
}

/** The last channel request's cause and the serving cell's access parameters. */
@Composable
internal fun GsmRachPage(sim: ResolvedSim, info: GsmCellInfo?) {
    PageHeading("GSM RACH Analysis")
    val cell = sim.primary?.cell ?: return
    val selection = servingSelection(sim, info)
    Card {
        Spacer(Modifier.height(4.dp))
        Facts("Establish Cause", info?.cause, null, null)
        Facts("Page Mode", info?.pageMode?.let { PAGE_MODES.getOrNull(it) }, null, null)
        Facts("Max TxPower", selection?.let { gsmPowerDbm(it.txPowerMaxCch, cell.arfcn, cell.mcc)?.let(::dbm) }, "Max Retransm", selection?.maxRetransmissions?.toString())
        Facts("Reestablish", selection?.let { if (it.reestablishment) "Allowed" else "Not Allowed" }, "Tx Integer", selection?.txInteger?.toString())
        Facts("CCCH Config", selection?.let { ccchConfig(it.ccchConf) }, null, null)
        Facts("CCH_BS_AG_BLKS_RES", selection?.agBlocksReserved?.toString(), "BS_PA_MFRMS", selection?.paMultiframes?.toString())
        Spacer(Modifier.height(4.dp))
    }
    if (selection == null) Hint(stringResource(R.string.modem_gsm_broadcast_wait))
}

/**
 * Each PDP context as its SM messages set it up (request, then accept), classes named as in TS 24.008 (§10.5.6.5,
 * §10.5.7.2).
 */
@Composable
internal fun GprsPdpPage(sessions: SimSessions?) {
    PageHeading("GPRS Data PDP Context")
    val contexts = sessions?.pdp.orEmpty()
    if (contexts.isEmpty()) {
        Hint(stringResource(R.string.modem_sessions_none))
        return
    }
    for ((index, context) in contexts.withIndex()) {
        if (index > 0) Spacer(Modifier.height(10.dp))
        Card {
            if (contexts.size > 1) TitleChip("PDP Context #${index + 1}", ModemInk.second)
            val qos = context.qos
            NamedValues(
                listOf(
                    "APN" to context.apn,
                    // A long IPv6 address breaks after a colon, not mid-group.
                    "IP Address" to hideId(context.address?.replace(":", ":\u200B")),
                    "SAPI" to context.nsapi?.toString(),
                    "LLC SAPI" to context.llcSapi?.toString(),
                    "Delay Class" to qos?.let { delayClass(it.delayClass) },
                    "Reliability Class" to qos?.let { RELIABILITY_CLASSES.getOrNull(it.reliabilityClass) },
                    "Precedence Class" to qos?.let { PRECEDENCE_CLASSES.getOrNull(it.precedenceClass) },
                    "Peak Throughput" to qos?.let(::peak),
                    "Mean Throughput" to qos?.let(::mean),
                    "Radio Priority" to context.radioPriority?.let(::radioPriority),
                    "Traffic Class" to qos?.trafficClass?.let { TRAFFIC_CLASSES.getOrNull(it) },
                    "Delivery Order" to qos?.deliveryOrder?.let { DELIVERY_ORDERS.getOrNull(it) },
                    "Transfer Delay" to qos?.transferDelayMs?.let { if (it == 0) "Subscribed" else "$it ms" },
                ),
            )
        }
    }
}

/** Named values, one per line: names in a fixed share of the width ([NAMES_SHARE]), long values wrapping. */
@Composable
internal fun NamedValues(lines: List<Pair<String, String?>>) {
    val colors = appColors
    Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp)) {
        for ((name, value) in lines) {
            Row(Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
                Text(name, style = AppType.xs, color = colors.mutedForeground, textAlign = TextAlign.End, maxLines = 1, modifier = Modifier.weight(NAMES_SHARE).alignByBaseline())
                Spacer(Modifier.width(10.dp))
                Text(
                    value ?: "–", style = TableNumber, color = if (value != null) ModemInk.value else colors.mutedForeground,
                    modifier = Modifier.weight(1f - NAMES_SHARE).alignByBaseline(),
                )
            }
        }
    }
}

/** The names' share of a [NamedValues] line. */
private const val NAMES_SHARE = 0.33f

/**
 * GPRS transfer per direction as the modem counts it (Qualcomm 0x5231, 0x5234, the TBFs; Shannon its per-second RLC
 * item) and as RLC/MAC acknowledgements report it (BEP, TFIs). DL RLC rate: RLC data of our blocks received intact,
 * with their coding scheme (0x524D–0x5253); UL: the octets the modem counted, or UL RLC data blocks per second times a
 * block's payload for its coding scheme. LLC rate is user data after SNDCP decompression; Shannon doesn't count it.
 */
@Composable
internal fun GprsDataPage(sim: ResolvedSim, info: GsmCellInfo?, problem: String?) {
    PageHeading("GPRS Data Metrics")
    val gprs = sim.sim.diag?.gprs
    val link = info?.link
    if (gprs == null && link == null) {
        // Diagnostics run (the SIM has them), but 0x5231 and RLC/MAC control come only while data flows.
        if (problem != null) Hint(stringResource(R.string.modem_metrics_failed, problem), error = true)
        else if (sim.sim.diag != null) Hint(stringResource(R.string.modem_gprs_idle))
        else Hint(stringResource(R.string.modem_metrics_wait))
        return
    }
    val ulCoding = gprs?.ulCodingScheme ?: link?.ulCommand
    Card {
        MatrixTitles(listOf("Downlink", "Uplink"))
        MatrixLine("RLC Thpt", 2) { Plain((if (it == 0) gprs?.dlRlcKbps else gprs?.ulRlcKbps ?: rlcKbps(gprs?.ulBlocks, ulCoding))?.let(::kbps)) }
        MatrixLine("RLC Errors", 2) { Plain(if (it == 1) gprs?.rlcRetx?.let(::percent) else null) }
        MatrixLine("LLC Thpt", 2) { Plain((if (it == 0) gprs?.dlKbps else gprs?.ulKbps)?.let(::kbps)) }
        MatrixLine("LLC Errors", 2) { Plain((if (it == 0) gprs?.llcBler else gprs?.llcRetx)?.let(::percent)) }
        MatrixLine("CS Used", 2) { Plain((if (it == 0) gprs?.dlCodingScheme else ulCoding)?.let(::codingName)) }
        MatrixLine("TS Used", 2) { Plain(timeslots(gprs, down = it == 0)) }
        MatrixLine("EDGE Wnd", 2) { Plain((if (it == 0) gprs?.dlTbf else gprs?.ulTbf)?.takeIf { t -> t.egprs }?.window?.toString()) }
        MatrixLine("TFI", 2) {
            val tbf = if (it == 0) gprs?.dlTbf else gprs?.ulTbf
            // The modem's own; when it names none, the signalling's, while the modem reports the TBF up.
            val heard = (if (it == 0) link?.dlTfi else link?.ulTfi).takeIf { gprs == null || tbf != null }
            Plain((tbf?.tfi ?: heard)?.toString())
        }
    }
    Spacer(Modifier.height(10.dp))
    val psk8 = psk8Bep(link, gprs)
    val gmsk = gmskBep(link, gprs)
    Card {
        MatrixTitles(listOf("Mean", "CV"))
        MatrixLine("8PSK_BEP", 2) { Plain((if (it == 0) psk8.first else psk8.second)?.toString()) }
        MatrixLine("GMSK_BEP", 2) { Plain((if (it == 0) gmsk.first else gmsk.second)?.toString()) }
    }
}

/** 8PSK (Mean, CV) BEP: signalling takes precedence over modem link-quality fallback. */
internal fun psk8Bep(link: GprsLink?, gprs: DiagGprs?): Pair<Int?, Int?> =
    (link?.pskMeanBep ?: gprs?.psk8MeanBep) to (link?.pskCvBep ?: gprs?.psk8CvBep)

/** GMSK (Mean, CV) BEP: signalling takes precedence over modem link-quality fallback. */
internal fun gmskBep(link: GprsLink?, gprs: DiagGprs?): Pair<Int?, Int?> =
    (link?.gmskMeanBep ?: gprs?.gmskMeanBep) to (link?.gmskCvBep ?: gprs?.gmskCvBep)

/** The TBF's timeslots per direction: its own list while active ("4 · 0–3"), else the modem's count. */
private fun timeslots(gprs: DiagGprs?, down: Boolean): String? {
    val tbf = if (down) gprs?.dlTbf else gprs?.ulTbf
    val count = if (down) gprs?.dlTimeslots else gprs?.ulTimeslots
    val list = tbf?.timeslotList?.takeIf { it.isNotEmpty() }
    if (list == null) return count?.toString()
    val names = if (list.size > 2 && list.last() - list.first() == list.size - 1) "${list.first()}–${list.last()}" else list.joinToString(",")
    return "${list.size} · $names"
}

/** A coding scheme by 0x5234's number: 1–4 CS-1–4, 5 and 6 the access bursts' (8 and 11 bits), 7–15 MCS-1–9. */
private fun codingName(code: Int): String? = when (code) {
    in 1..4 -> "CS-$code"
    5 -> "Access Coding"
    6 -> "Ext Access Coding"
    in 7..15 -> "MCS-${code - 6}"
    else -> null
}

/** RLC data block payload per coding scheme, octets (TS 44.060 Table 10.2.1, 10.0a.1). */
private val RLC_OCTETS = mapOf(1 to 20, 2 to 30, 3 to 36, 4 to 50, 7 to 22, 8 to 28, 9 to 37, 10 to 44, 11 to 56, 12 to 74, 13 to 56, 14 to 68, 15 to 74)

private fun rlcKbps(blocks: Double?, coding: Int?): Double? {
    val octets = RLC_OCTETS[coding ?: return null] ?: return null
    return (blocks ?: return null) * octets * 8 / 1000.0
}

private fun kbps(value: Double): String = String.format(Locale.US, if (value < 10) "%.2f kbps" else "%.1f kbps", value)

private fun percent(value: Double): String = String.format(Locale.US, "%.1f %%", value)

private val TRAFFIC_CLASSES = listOf("Subscribed traffic class", "Conversational", "Streaming", "Interactive", "Background")
private val PRECEDENCE_CLASSES = listOf("Subscribed precedence", "High priority", "Normal priority", "Low priority")
private val DELIVERY_ORDERS = listOf("Subscribed order", "With delivery order (yes)", "Without delivery order (no)")

/** Per-layer handling of lost data, by reliability class (TS 24.008 Table 10.5.156). */
private val RELIABILITY_CLASSES = listOf(
    "Subscribed reliability class",
    "Ack. GTP, LLC and RLC; Protected data",
    "Unack. GTP; Acknowledged LLC and RLC; Protected data",
    "Unack. GTP and LLC; Acknowledged RLC; Protected data",
    "Unack. GTP, LLC and RLC; Protected data",
    "Unack. GTP, LLC and RLC; Unprotected data",
)

private fun delayClass(n: Int): String? = when (n) {
    0 -> "Subscribed delay class"
    in 1..3 -> "Delay class $n"
    4 -> "Delay class 4 (best effort)"
    else -> null
}

/** The radio priority of the context's uplink data: 1 the highest, 4 the lowest (TS 24.008 §10.5.7.2). */
private fun radioPriority(n: Int): String? = when (n) {
    1 -> "Highest"
    2, 3 -> "Radio Priority $n"
    4 -> "Lowest"
    else -> null
}

/** Peak throughput class n: 1000 × 2^(n − 1) octets per second (TS 24.008 §10.5.6.5). */
private fun peak(qos: PdpQos): String? = when (val n = qos.peakThroughput) {
    0 -> "Subscribed peak throughput"
    in 1..9 -> "Up to ${grouped(1000 shl (n - 1))} octet/s"
    else -> null
}

/** Mean throughput class: octets per hour, or best effort (31). */
private fun mean(qos: PdpQos): String? = when (val n = qos.meanThroughput) {
    0 -> "Subscribed mean throughput"
    31 -> "Best effort"
    in 1..18 -> "${grouped(MEAN_OCTETS_AN_HOUR[n - 1])} octet/h"
    else -> null
}

private val MEAN_OCTETS_AN_HOUR = listOf(
    100, 200, 500, 1_000, 2_000, 5_000, 10_000, 20_000, 50_000, 100_000, 200_000, 500_000, 1_000_000, 2_000_000, 5_000_000, 10_000_000,
    20_000_000, 50_000_000,
)

/** A count with thousands separators: "256,000". */
private fun grouped(n: Int): String = String.format(Locale.US, "%,d", n)

/**
 * The dedicated channel (call or SDCCH) as the modem reports it (Qualcomm 0x5135, 0x5076, 0x5139, 0x513A): type and
 * location, ciphering and coding, RX and TX. Speech quality (MOS, delays) is omitted: it isn't a modem measurement.
 */
@Composable
internal fun GsmDedicatedPage(sim: ResolvedSim, info: GsmCellInfo?) {
    PageHeading("GSM Dedicated Mode")
    val cell = sim.primary?.cell ?: return
    val channel = sim.sim.diag?.gsm?.dedicated
    val known = channel?.type != null
    Card {
        Spacer(Modifier.height(4.dp))
        Facts("Channel Mode", channel?.mode?.let(::channelMode), "TCH ARFCN", channel?.arfcn?.takeIf { channel.type == 0 || channel.type == 1 }?.toString())
        val maximum = channel?.radioLinkMax ?: servingSelection(sim, info)?.radioLinkTimeout
        Facts("RLT", channel?.radioLinkCounter?.let { if (maximum != null) "$it / $maximum" else "$it" }, "RxQual", channel?.rxQualSub?.toString())
        Facts(
            "Timeslots", channel?.timeslot?.toString(), "Timing Advance", channel?.timingAdvance?.toString(),
            "MS TxPower", channel?.txLevel?.let { level -> gsmPowerDbm(level, channel.arfcn ?: cell.arfcn, cell.mcc)?.let(::dbm) },
        )
        Facts(
            "Channel Type", channel?.type?.let { CHANNEL_TYPES.getOrNull(it) }, "Sub Channel", channel?.subchannel?.toString(),
            "Ciphering", if (known) channel?.cipher?.let { "A5/${it + 1}" } ?: "Off" else null,
        )
        Facts(
            "Hopping", channel?.hopping?.let { if (it) "Yes" else "No" },
            "HSN", channel?.hsn?.takeIf { channel.hopping == true }?.toString(), "MAIO", channel?.maio?.takeIf { channel.hopping == true }?.toString(),
        )
        Facts(
            "RxLev Full/Sub", channel?.rxLevFull?.let { full -> "${-110 + full} / ${channel.rxLevSub?.let { -110 + it } ?: "–"}".replace('-', '−') },
            "RxQual Full/Sub", channel?.rxQualFull?.let { full -> "$full / ${channel.rxQualSub ?: "–"}" },
        )
        // Rates from the frames (0x5079); without them, the channel mode's codec.
        val speech = sim.sim.diag?.gsm?.speech
        val named = channel?.let { c -> c.mode?.let { codec(it, c.type) } }
        // Else the frames' codec as the modem names it (MediaTek).
        val spoken = sim.sim.diag?.speech
        Facts(
            "Speech Codec DL", speech?.let { speechRate(it, down = true) } ?: spoken?.down?.let(::kbpsNamed) ?: named,
            "Speech Codec UL", speech?.let { speechRate(it, down = false) } ?: spoken?.up?.let(::kbpsNamed) ?: named,
        )
        Facts("Speech Quality DL", speech?.quality?.let { SPEECH_QUALITY.getOrNull(it) }, "Speech Quality UL", null)
        Spacer(Modifier.height(4.dp))
    }
    if (channel == null) Hint(stringResource(R.string.modem_gsm_dedicated_none))
}

/** A codec as the modem names it ("AMR-WB 12.65") for display ("AMR-WB/12.65 kbps"); one without a rate stays as is. */
internal fun kbpsNamed(codec: String): String = codec.replace(CODEC_RATE, "/$1 kbps")

private val CODEC_RATE = Regex(""" (\d+(?:\.\d+)?)$""")

/** Speech frame quality names, by index. */
internal val SPEECH_QUALITY = listOf("Speech Good", "Speech Degraded", "Onset", "Speech Bad", "SID First", "SID Update", "SID Bad", "No Data")

private val AMR_NB_KBPS = listOf("4.75", "5.15", "5.90", "6.70", "7.40", "7.95", "10.20", "12.20")
private val AMR_WB_KBPS = listOf("6.60", "8.85", "12.65", "14.25", "15.85", "18.25", "19.85", "23.05", "23.85")

/**
 * The call's speech codec and rate in one direction ("AMR-WB/12.65 kbps"): DL from the frames' codec mode; UL from the
 * mode the uplink frames indicate, the [GsmSpeech.ulIndex]-th of the active codec set.
 */
private fun speechRate(speech: GsmSpeech, down: Boolean): String? {
    return when (speech.channel) {
        27 -> amrRate("AMR-WB", AMR_WB_KBPS, speech, down, wide = true)
        11, 12 -> amrRate("AMR", AMR_NB_KBPS, speech, down, wide = false)
        10 -> "HR/5.6 kbps"
        else -> null
    }
}

private fun amrRate(name: String, rates: List<String>, speech: GsmSpeech, down: Boolean, wide: Boolean): String {
    val mode = if (down) speech.dlMode?.let { if (wide) it - 8 else it }
    else speech.ulIndex?.let { index -> speech.acsUl?.let { set -> (0..8).filter { set shr it and 1 == 1 }.getOrNull(index) } }
    return mode?.let { rates.getOrNull(it) }?.let { "$name/$it kbps" } ?: name
}

/**
 * Each timeslot the phone receives on (a call's traffic channel, or a GPRS TBF's) with ARFCN, band, RX power and C/I
 * (Qualcomm).
 */
@Composable
internal fun GsmChannelsTable(channels: List<GsmTimeslotChannel>, mcc: String?) {
    PageHeading("GSM Dedicated Channels", under = true)
    val colors = appColors
    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        for ((title, weight) in listOf("ARFCN" to 1f, "Band" to 1f, "Timeslot" to 1f, "RxLev" to 1.3f, "C/I" to 1.3f)) {
            Text(title, style = AppType.px11, color = colors.mutedForeground, textAlign = TextAlign.Center, maxLines = 1, modifier = Modifier.weight(weight))
        }
    }
    Card {
        channels.forEachIndexed { index, channel ->
            if (index > 0) PartLine()
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 7.dp), horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // A zero-width space after each slash: line breaking keeps "118/975/1003" whole as one number otherwise.
                val arfcn = channel.hopping?.joinToString("/\u200B") ?: channel.arfcn.toString()
                for (value in listOf(arfcn, gsmBandShort(channel.arfcn, mcc), channel.timeslot.toString())) {
                    Text(
                        value ?: "–", style = TableNumber, color = if (value != null) colors.foreground else colors.mutedForeground, textAlign = TextAlign.Center,
                        maxLines = if (value == arfcn) 3 else 1, modifier = Modifier.weight(1f),
                    )
                }
                LevelBar(Level.RXLEV, channel.rxDbm, String.format(Locale.US, "%.0f", channel.rxDbm).replace('-', '−'), Modifier.weight(1.3f), Rat.GSM)
                LevelBar(Level.C2I, channel.ci, channel.ci?.let { String.format(Locale.US, "%.1f", it) }, Modifier.weight(1.3f), Rat.GSM)
            }
        }
    }
}

/**
 * A hopping channel's frequencies with their RX power and C/I over the helper's last 2 s, the worst C/I first: one
 * frequency of the set can carry interference that the timeslots' rows average away (Qualcomm).
 */
@Composable
internal fun GsmFrequencyTable(frequencies: List<GsmFrequency>, mcc: String?) {
    PageHeading("GSM C/I by Frequency", under = true)
    val colors = appColors
    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        for ((title, weight) in listOf("ARFCN" to 1f, "Band" to 1f, "Timeslot" to 1f, "RxLev" to 1.3f, "C/I" to 1.3f)) {
            Text(title, style = AppType.px11, color = colors.mutedForeground, textAlign = TextAlign.Center, maxLines = 1, modifier = Modifier.weight(weight))
        }
    }
    Card {
        frequencies.sortedWith(compareBy<GsmFrequency, Double?>(nullsLast<Double>()) { it.ci }.thenBy { it.arfcn }).forEachIndexed { index, frequency ->
            if (index > 0) PartLine()
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 7.dp), horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                for (value in listOf(frequency.arfcn.toString(), gsmBandShort(frequency.arfcn, mcc), timeslotsText(frequency.timeslots))) {
                    Text(
                        value ?: "–", style = TableNumber, color = if (value != null) colors.foreground else colors.mutedForeground, textAlign = TextAlign.Center,
                        maxLines = 2, modifier = Modifier.weight(1f),
                    )
                }
                LevelBar(Level.RXLEV, frequency.rxDbm, String.format(Locale.US, "%.0f", frequency.rxDbm).replace('-', '−'), Modifier.weight(1.3f), Rat.GSM)
                LevelBar(Level.C2I, frequency.ci, frequency.ci?.let { String.format(Locale.US, "%.1f", it) }, Modifier.weight(1.3f), Rat.GSM)
            }
        }
    }
}

/** Timeslot numbers of a mask (bit n = TN n): a run as "2–4", others "1,3"; null for none. */
private fun timeslotsText(mask: Int): String? {
    val slots = (0..7).filter { mask shr it and 1 == 1 }
    if (slots.isEmpty()) return null
    if (slots.size > 2 && slots.last() - slots.first() == slots.size - 1) return "${slots.first()}–${slots.last()}"
    return slots.joinToString(",\u200B")
}

/** Channel type names (0x5135). */
private val CHANNEL_TYPES = listOf("Full Rate Traffic", "Half Rate Traffic", "SDCCH/4", "SDCCH/8")

/** The channel mode (TS 44.018 §10.5.2.6) as text: signalling, a speech version, or data. */
private fun channelMode(mode: Int): String = when (mode) {
    0x00 -> "Signalling Only"
    0x01 -> "Speech Version1"
    0x21 -> "Speech Version2"
    0x41 -> "Speech Version3"
    0x81 -> "Speech Version4"
    0x82 -> "Speech Version5"
    0x83 -> "Speech Version6"
    else -> "Data"
}

/** The speech codec of a speech version on a full (type 0) or half (1) rate channel (TS 26.103 names). */
private fun codec(mode: Int, type: Int?): String? {
    val half = type == 1
    return when (mode) {
        0x01 -> if (half) "HR" else "FR"
        0x21 -> "EFR"
        0x41 -> if (half) "HR AMR" else "FR AMR"
        0x81 -> if (half) "OHR AMR" else "OFR AMR-WB"
        0x82 -> "FR AMR-WB"
        0x83 -> "OHR AMR-WB"
        else -> null
    }
}

/**
 * Serving cell RxLev and C/I over time (burst SNR: a call's channel, else the CCCH; Qualcomm); in a call RxQual (sub)
 * and the network-ordered TX power; during GPRS uplink, its TX power.
 */
@Composable
internal fun GsmGraph(history: List<Sample>, ahead: List<Sample>) {
    SeriesChart(
        history,
        listOf(
            Series("RxLev", ChartColors.blue, -120.0, -30.0) { it.rssi },
            Series("C/I", ChartColors.amber, 0.0, 36.0, digits = 1) { it.sinr },
            Series("RxQual Sub", ChartColors.red, 0.0, 7.0) { it.rxQual },
            Series("MS TxPower", ChartColors.violet, 0.0, 36.0) { it.pusch },
        ),
        left = listOf("−30", "−75", "−120"),
        right = if ((history + ahead).any { it.pusch != null || it.sinr != null }) listOf("36", "18", "0") else null,
        height = 230.dp,
        ahead = ahead,
    )
    Hint(stringResource(R.string.modem_graph_note))
}

private val PAGE_MODES = listOf("Normal", "Extended", "Reorganization")

private fun dbm(value: Int): String = "$value dBm".replace('-', '−')

/** Qsearch_I: search the other systems below the level (0–6), always (7), above it (8–14), never (15). */
private fun qsearch(code: Int): String = when (code) {
    in 0..6 -> "< " + dbm(-98 + 4 * code)
    7 -> "Always"
    in 8..14 -> "> " + dbm(-78 + 4 * (code - 8))
    else -> "Never"
}

/** FDD_Qoffset: 0 is −∞ (any acceptable UTRAN cell), then −28 dB to +28 dB in steps of 4. */
private fun fddQoffset(code: Int): String = if (code == 0) "−∞" else "${-32 + 4 * code} dB".replace('-', '−')

/** CCCH_CONF in brief: how many basic channels carry CCCH, and whether SDCCHs share the first. */
private fun ccchConfig(code: Int): String = when (code) {
    0 -> "1 Non-Combined"
    1 -> "1 Combined"
    2 -> "2 Non-Combined"
    4 -> "3 Non-Combined"
    6 -> "4 Non-Combined"
    else -> code.toString()
}

/** The band as a bare number for narrow places: "900", "1800". */
internal fun gsmBandShort(arfcn: Int?, mcc: String?): String? = gsmBand(arfcn, mcc)?.substringAfter(' ')

/** A GSM channel's downlink frequency in MHz (TS 45.005 §2). */
internal fun gsmDownlinkMhz(arfcn: Int?, mcc: String?): Double? {
    val n = arfcn ?: return null
    return when (gsmBand(n, mcc)) {
        "GSM 900" -> 935.0 + 0.2 * n
        "E-GSM 900", "R-GSM 900" -> if (n == 0) 935.0 else 935.0 + 0.2 * (n - 1024)
        "GSM 850" -> 869.2 + 0.2 * (n - 128)
        "GSM 450" -> 460.6 + 0.2 * (n - 259)
        "GSM 480" -> 489.0 + 0.2 * (n - 306)
        "DCS 1800" -> 1805.2 + 0.2 * (n - 512)
        "PCS 1900" -> 1930.2 + 0.2 * (n - 512)
        else -> null
    }
}
