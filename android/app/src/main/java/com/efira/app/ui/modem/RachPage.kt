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
import androidx.compose.foundation.layout.width
import com.efira.app.ui.settings.Text
import com.efira.app.ui.settings.hideId
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.efira.app.R
import com.efira.app.modem.CallLink
import com.efira.app.modem.ImsVoice
import com.efira.app.modem.RachAccess
import com.efira.app.modem.RachResult
import com.efira.app.modem.RadioCell
import com.efira.app.modem.RtpStream
import com.efira.app.modem.SpeechCodecs
import com.efira.app.modem.VolteCall
import com.efira.app.modem.callTechnology
import com.efira.app.modem.payloadSize
import com.efira.app.modem.qc.RadioTick
import com.efira.app.modem.rohcRate
import com.efira.app.modem.speechBySize
import com.efira.app.modem.withEvsBand
import com.efira.app.ui.settings.Card
import com.efira.app.ui.theme.AppType
import com.efira.app.ui.theme.appColors
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

@Composable
internal fun RachPage(
    accesses: List<RachAccess>, call: VolteCall? = null, rtpDown: RtpStream? = null, rtpUp: RtpStream? = null, nr: Boolean = false, speech: SpeechCodecs? = null,
    link: CallLink? = null, registered: ImsVoice? = null, lteRrcState: String? = null,
) {
    val talking = call != null || rtpDown != null || rtpUp != null
    if (talking) VolteSection(call, rtpDown, rtpUp, speech, link, nr, registered)
    val access = accesses.lastOrNull()
    val last = access?.last
    val rachTitle = when {
        last?.nbiot == true -> "NB-IoT RACH Analysis"
        last?.catM1 == true -> "LTE-M RACH Analysis"
        else -> "LTE RACH Analysis"
    }
    PageHeading(rachTitle, under = talking)
    if (access == null) {
        if (lteRrcState != null) Card { Facts("RRC State", lteRrcState, null, null) }
        Hint(stringResource(R.string.modem_rach_none))
        return
    }
    val colors = appColors
    val hasCe = last?.ceLevel != null || last?.repetitions != null || last?.msg3Repetitions != null
    Card {
        Column(Modifier.animateContentSize(tween(200))) {
            Spacer(Modifier.height(4.dp))
            Facts("RRC State", lteRrcState ?: access.reason?.rrcState, null, null)
            Facts("Reason", access.reason?.label, null, null)
            // The temporary C-RNTI, which the UE keeps on success.
            Facts("C-RNTI", last?.temporaryRnti?.let { "H:%04X".format(it) }, "RA-RNTI", last?.raRnti?.let { "H:%X".format(it) })
            Facts("Initial Tx Power", access.attempts.firstOrNull()?.txPower?.let(::dbm), "Current Tx Power", last?.actualTxPower?.let(::dbm))
            AnimatedVisibility(
                visible = hasCe,
                enter = fadeIn(tween(200)) + expandVertically(tween(220)),
                exit = fadeOut(tween(150)) + shrinkVertically(tween(180)),
            ) {
                Column {
                    val ceLabel = if (last?.nbiot == true) "Coverage Level" else "CE Level"
                    val ceValue = last?.ceLevel?.let { if (last.nbiot) "ECL $it" else "CE $it" }
                    Facts(ceLabel, ceValue, "PRACH Repetitions", last?.repetitions?.let { "×$it" })
                    if (last?.msg3Repetitions != null) {
                        Facts("Msg3 Repetitions", "×${last.msg3Repetitions}", null, null)
                    }
                }
            }
            Facts("Max Preambles", access.config?.maxPreambles?.toString(), "Preamble Step", access.config?.rampingStep?.let { "$it dB" })
            Facts("Retry Counter", access.tries?.toString(), "Access Delay", last?.accessDelayMs?.let { "$it ms" })
            Facts("Type", access.contention?.let { if (it) "Contention Based" else "Contention Free" }, null, null)
            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 5.dp)) {
                val result = access.result
                Cell("Result", null, 1f) {
                    if (result == null) Dash() else Text(result.label, style = TableNumber, color = resultColor(result), maxLines = 1)
                }
            }
            Facts("Contention Resolution Timer", access.config?.contentionTimerMs?.let { "$it ms" }, null, null)
            Spacer(Modifier.height(4.dp))
        }
    }

    if (last != null) {
        Spacer(Modifier.height(10.dp))
        Card {
            CardTitle("Messages")
            for (earlier in access.attempts.dropLast(1)) {
                Text(
                    listOfNotNull(
                        "Try ${earlier.counter ?: "?"}", earlier.preamble?.let { if (earlier.nbiot) "SC $it" else "preamble $it" }, earlier.actualTxPower?.let(::dbm), earlier.result?.label,
                    ).joinToString(" · "),
                    style = AppType.xs, color = colors.mutedForeground, modifier = Modifier.padding(horizontal = 12.dp, vertical = 3.dp),
                )
            }
            val msg1Parts = listOfNotNull(
                last.preamble?.let { if (last.nbiot) "SC $it" else "Preamble $it" },
                last.ceLevel?.let { if (last.nbiot) "ECL $it" else "CE $it" },
                last.repetitions?.let { "Rep ×$it" },
                last.actualTxPower?.let(::dbm),
                last.raRnti?.let { "RA-RNTI $it" },
            )
            Message("Msg1", last.sent, null, msg1Parts)
            Message(
                "Msg2", last.answered, last.sent,
                listOfNotNull(
                    last.timingAdvance?.let { "TA $it (${(it * RadioCell.LTE_TA_STEP_M).roundToInt()} m)" },
                    last.temporaryRnti?.let { "T-CRNTI %04X".format(it) }, last.backoffMs?.takeIf { it > 0 }?.let { "backoff $it ms" },
                ),
            )
            val msg3 = listOfNotNull(
                last.rbCount?.let { count ->
                    if (last.nbiot) "$count tones" + (last.rbStart?.let { " @ SC $it" } ?: "")
                    else "$count RB" + (last.rbStart?.let { " @ $it" } ?: "")
                },
                last.mcs?.let { "MCS $it" },
                last.msg3Repetitions?.let { "Rep ×$it" },
                last.grantBytes?.let { "$it B" }, last.grant?.let { "TPC ${signed(it.tpcDb)}" },
            )
            val msg4 = listOfNotNull(last.contentionPassed?.let { if (it) "Contention resolved" else "Contention lost" })
            // Shannon has no times of the messages; Msg3 is what the response granted, Msg4 the contention's outcome.
            if (last.scheduled != null || msg3.isNotEmpty()) Message("Msg3", last.scheduled, last.answered, msg3)
            if (last.resolved != null || msg4.isNotEmpty()) Message("Msg4", last.resolved, last.scheduled, msg4)
            access.totalMs?.let {
                PartLine()
                Text("Msg1 → Msg4: $it ms", style = AppType.xs, color = colors.mutedForeground, textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth().padding(vertical = 7.dp))
            } ?: Spacer(Modifier.height(6.dp))
        }
    }

    access.config?.let { config ->
        Spacer(Modifier.height(10.dp))
        Card {
            CardTitle("PRACH Configuration")
            Facts("Target Power", dbm(config.targetPower), "Path Loss", access.pathLoss?.let { "$it dB" }, "P-Max", config.maxPower?.let(::dbm))
            Facts("Preambles", "${config.preambles} (A ${config.groupASize})", "Config Index", config.prachConfigIndex?.toString(), "Freq Offset", config.frequencyOffset?.toString())
            // Shannon logs only the MAC settings; these come from SIB2 there.
            if (config.rootSequence != null || config.zeroCorrelationZone != null || config.highSpeed != null) {
                Facts("Root Sequence", config.rootSequence?.toString(), "Zero Corr. Zone", config.zeroCorrelationZone?.toString(), "High Speed", config.highSpeed?.let { if (it) "Yes" else "No" })
            }
            Facts("Response Window", "${config.responseWindow} ms", "Msg3 HARQ Tx", config.maxMsg3Transmissions.toString(), "Msg3 Offset", config.msg3Offset?.let { "${signed(it)} dB" })
            Spacer(Modifier.height(4.dp))
        }
    }

    val before = accesses.dropLast(1)
    if (before.isNotEmpty()) {
        Spacer(Modifier.height(10.dp))
        Card {
            CardTitle("History")
            for ((index, earlier) in before.asReversed().withIndex()) {
                if (index > 0) PartLine()
                Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(clock(earlier.at), style = AppType.monoXs.copy(fontWeight = FontWeight(400)), color = colors.mutedForeground)
                    Text(earlier.reason?.label ?: "–", style = AppType.xs, color = ModemInk.value, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                    Text(
                        listOfNotNull(earlier.tries?.takeIf { it > 1 }?.let { "×$it" }, earlier.totalMs?.let { "$it ms" }).joinToString(" "),
                        style = AppType.xs.copy(fontFeatureSettings = "tnum"), color = colors.mutedForeground,
                    )
                    val result = earlier.result
                    Text(if (result == RachResult.SUCCESS) "OK" else result?.label ?: "–", style = AppType.xsSemibold, color = result?.let { resultColor(it) } ?: colors.mutedForeground, maxLines = 1)
                }
            }
            Spacer(Modifier.height(2.dp))
        }
    }
}

/**
 * The SIM's last NR random access. [rrcState] is the current state, not the access's; the reason comes from the RRC
 * request before it. Shannon logs no RA-RNTI, access delay or contention type; Qualcomm's MAC log has them.
 */
@Composable
internal fun SaAccessPage(
    accesses: List<RachAccess>, rrcState: String?, band: Int?, scsKhz: Int?, call: VolteCall? = null, rtpDown: RtpStream? = null, rtpUp: RtpStream? = null,
    standalone: Boolean = true, speech: SpeechCodecs? = null, prachPower: Double? = null, link: CallLink? = null, registered: ImsVoice? = null,
) {
    val talking = call != null || rtpDown != null || rtpUp != null
    // With an LTE anchor (NSA) the call runs on LTE.
    if (talking) VolteSection(call, rtpDown, rtpUp, speech, link, nr = standalone, registered)
    PageHeading(if (standalone) "SA Access Channel" else "NSA Access Channel", under = talking)
    val access = accesses.lastOrNull()
    if (access == null) {
        if (rrcState != null) Card { Facts("RRC State", rrcState, null, null) }
        Hint(stringResource(R.string.modem_rach_none))
        return
    }
    val colors = appColors
    val last = access.last
    val nr = access.nr
    Card {
        Spacer(Modifier.height(4.dp))
        Facts("RRC State", rrcState, null, null)
        Facts("Reason", access.reason?.label, null, null)
        Facts("C-RNTI", nr?.cRnti?.let { "H:%04X".format(it) }, "RA-RNTI", last?.raRnti?.let { "H:%X".format(it) })
        // Without a logged attempt (the X105 enciphers it), the preamble power comes from uplink power control.
        Facts("RACH SSB ID", last?.ssb?.toString(), "PRACH Tx Power", last?.actualTxPower?.let(::dbm) ?: prachPower?.let { dbm(Math.round(it).toInt()) })
        Facts("PRACH Config", nr?.prachConfig?.toString(), "Preamble Format", nr?.prachConfig?.let { prachFormat(it, band) })
        Facts("Retry Counter", access.tries?.toString(), "Access Delay", last?.accessDelayMs?.let { "$it ms" })
        // From the trigger; for "mixed" or no trigger, from the attempt.
        Facts("Type", nr?.contentionKind?.let(::nrContention) ?: access.contention?.let { if (it) "Contention Based" else "Contention Free" }, null, null)
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 5.dp)) {
            val result = access.result
            Cell("Result", null, 1f) {
                if (result == null) Dash() else Text(result.label, style = TableNumber, color = resultColor(result), maxLines = 1)
            }
        }
        Spacer(Modifier.height(4.dp))
    }

    if (last != null) {
        Spacer(Modifier.height(10.dp))
        Card {
            CardTitle("Messages")
            // A failed access can retry dozens of times: show only the last few.
            val earlier = access.attempts.dropLast(1)
            if (earlier.size > EARLIER_SHOWN) {
                Text(
                    "${earlier.size - EARLIER_SHOWN} more", style = AppType.xs, color = colors.mutedForeground,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 3.dp),
                )
            }
            for (attempt in earlier.takeLast(EARLIER_SHOWN)) {
                Text(
                    listOfNotNull(
                        "Try ${attempt.counter ?: "?"}", attempt.preamble?.let { "preamble $it" }, attempt.powerTenths?.let(::dbmTenths), attempt.result?.label,
                    ).joinToString(" · "),
                    style = AppType.xs, color = colors.mutedForeground, modifier = Modifier.padding(horizontal = 12.dp, vertical = 3.dp),
                )
            }
            // Cell timing where the modem logs it (Qualcomm 0xB88A).
            Message(
                "Msg1", last.sent, null,
                listOfNotNull(
                    last.preamble?.let { "Preamble $it" },
                    last.ssb?.let { ssb -> "SSB $ssb" + (last.ssbRsrp?.let { " (${dbm(it)})" } ?: "") },
                    last.powerTenths?.let(::dbmTenths),
                    last.raRnti?.let { "RA-RNTI $it" },
                ),
            )
            val answer = when {
                last.timingAdvance != null -> listOf("TA ${last.timingAdvance}" + (nrTaMetres(last.timingAdvance, scsKhz)?.let { " ($it m)" } ?: ""))
                last.result == RachResult.NO_RESPONSE -> listOf("No response")
                else -> emptyList()
            }
            Message("Msg2", last.answered, last.sent, answer)
            // Msg3 is not logged on its own; Msg4 only as contention resolution.
            if (last.contentionPassed == true) Message("Msg4", null, null, listOf("Contention resolved"))
            Spacer(Modifier.height(6.dp))
        }
    }

    val before = accesses.dropLast(1)
    if (before.isNotEmpty()) {
        Spacer(Modifier.height(10.dp))
        Card {
            CardTitle("History")
            for ((index, earlier) in before.asReversed().withIndex()) {
                if (index > 0) PartLine()
                Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(clock(earlier.at), style = AppType.monoXs.copy(fontWeight = FontWeight(400)), color = colors.mutedForeground)
                    Text(earlier.reason?.label ?: "–", style = AppType.xs, color = ModemInk.value, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                    Text(
                        listOfNotNull(earlier.tries?.takeIf { it > 1 }?.let { "×$it" }, earlier.last?.actualTxPower?.let(::dbm)).joinToString(" "),
                        style = AppType.xs.copy(fontFeatureSettings = "tnum"), color = colors.mutedForeground,
                    )
                    val result = earlier.result
                    Text(if (result == RachResult.SUCCESS) "OK" else result?.label ?: "–", style = AppType.xsSemibold, color = result?.let { resultColor(it) } ?: colors.mutedForeground, maxLines = 1)
                }
            }
            Spacer(Modifier.height(2.dp))
        }
    }
}

/** Earlier attempts shown for a long failed access. */
private const val EARLIER_SHOWN = 5

/**
 * Preamble format of a PRACH configuration index ("FORMAT_0"), from TS 38.211 tables 6.3.3.2-2 (FR1 paired) and
 * 6.3.3.2-3 (FR1 unpaired). Null for FR2 (its own table) and for an unknown band.
 */
internal fun prachFormat(index: Int, band: Int?): String? {
    if (band == null || band >= 257 || index !in 0..255) return null
    val table = if (band in NR_UNPAIRED_BANDS) PRACH_UNPAIRED else PRACH_PAIRED
    return "FORMAT_" + table.first { index <= it.first }.second
}

/** FR1 bands without a paired uplink (TS 38.101-1): TDD, and the unlicensed ones. */
private val NR_UNPAIRED_BANDS = setOf(34, 38, 39, 40, 41, 46, 47, 48, 50, 51, 53, 54, 77, 78, 79, 90, 96, 101, 102, 104)

/** The last index of each run of one format. */
private val PRACH_PAIRED = listOf(
    27 to "0", 52 to "1", 59 to "2", 86 to "3", 107 to "A1", 116 to "A1/B1", 136 to "A2", 146 to "A2/B2", 166 to "A3", 176 to "A3/B3",
    197 to "B1", 218 to "B4", 235 to "C0", 255 to "C2",
)
private val PRACH_UNPAIRED = listOf(
    27 to "0", 33 to "1", 39 to "2", 66 to "3", 86 to "A1", 109 to "A2", 132 to "A3", 144 to "B1", 168 to "B4", 188 to "C0", 210 to "C2",
    225 to "A1/B1", 240 to "A2/B2", 255 to "A3/B3",
)

/** Distance of an NR timing advance: 16·64 Tc per step at 15 kHz SCS, halved with each doubling of the SCS. */
private fun nrTaMetres(ta: Int, scsKhz: Int?): Int? {
    val scale = when (scsKhz) { 15 -> 1; 30 -> 2; 60 -> 4; 120 -> 8; else -> return null }
    return (ta * RadioCell.LTE_TA_STEP_M / scale).roundToInt()
}

private fun dbmTenths(tenths: Int): String = String.format(Locale.US, "%.1f dBm", tenths / 10.0).replace('-', '−')

@Composable
private fun CardTitle(text: String) = TitleChip(text, appColors.primary)

/** One RACH message; its time is frame.subframe on the cell's clock. */
@Composable
private fun Message(name: String, at: RadioTick?, after: RadioTick?, facts: List<String>) {
    val colors = appColors
    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 5.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(name, style = AppType.xsSemibold, color = if (at != null) colors.foreground else colors.mutedForeground, modifier = Modifier.width(36.dp))
        Text(at?.toString() ?: "–", style = AppType.monoXs.copy(fontWeight = FontWeight(400)), color = colors.mutedForeground, textAlign = TextAlign.End, modifier = Modifier.width(50.dp))
        Text(
            if (at != null && after != null) "+${at.since(after)} ms" else "", style = AppType.xs.copy(fontFeatureSettings = "tnum"), color = colors.mutedForeground,
            textAlign = TextAlign.End, modifier = Modifier.width(44.dp),
        )
        Text(facts.joinToString(" · ").ifEmpty { "–" }, style = AppType.xs, color = if (facts.isEmpty()) colors.mutedForeground else ModemInk.value, modifier = Modifier.weight(1f))
    }
}

@Composable
private fun resultColor(result: RachResult): Color = if (result == RachResult.SUCCESS) appColors.emerald else appColors.destructive

private fun dbm(value: Int): String = "$value dBm".replace('-', '−')

/**
 * Contention kind of an NR access from its trigger: contention free, or how contention is resolved (DL MAC CE, UL
 * grant, PDCCH to the C-RNTI). Null for "mixed" (4), which leaves it to [RachAccess.contention].
 */
private fun nrContention(kind: Int): String? = when (kind) {
    0 -> "Contention Free"
    1 -> "DL MCE"
    2 -> "UL Grant"
    3 -> "PDCCH C-RNTI"
    else -> null
}

private fun signed(value: Int): String = (if (value > 0) "+$value" else value.toString()).replace('-', '−')

private fun clock(at: Long): String = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(at))

/**
 * An IMS call as a source without its SIP and RTP tells of it (no root): all [ModemPage.RACH] has there, and only during a
 * call.
 */
@Composable
internal fun CallPage(speech: SpeechCodecs?, link: CallLink?, nr: Boolean, registered: ImsVoice?) {
    val technology = callTechnology(link?.access, null, registered, nr)
    PageHeading(callHeading(technology))
    Card {
        Spacer(Modifier.height(4.dp))
        Facts("Technology", technology.label, "Direction".takeIf { link?.outgoing != null }, link?.outgoing?.let { if (it) "Outgoing" else "Incoming" })
        PartLine()
        MatrixTitles(listOf("Downlink", "Uplink"))
        MatrixLine("Codec", 2) { FitPlain((if (it == 0) speech?.down else speech?.up)?.let(::kbpsNamed)) }
        Spacer(Modifier.height(6.dp))
    }
}

private fun callHeading(technology: ImsVoice): String = if (technology == ImsVoice.NR) "VoNR Analysis" else "VxLTE Analysis"

/**
 * The call's SIP dialog and its RTP each way over the last second. Latency is half the RTCP round trip ([link]); jitter
 * is RFC 3550, of the received stream; the codec is the modem's ([speech]), else the SDP's for the payload type, its
 * rate from the speech packets' size where the modem gives no rate ([speechBySize]). The technology is
 * [callTechnology]'s: [nr] (the serving cell is NR SA) and [registered] (Android's IMS registration) only where the
 * modem and SIP say nothing.
 */
@Composable
private fun VolteSection(call: VolteCall?, down: RtpStream?, up: RtpStream?, speech: SpeechCodecs?, link: CallLink?, nr: Boolean, registered: ImsVoice?) {
    val technology = callTechnology(link?.access, call?.access, registered, nr)
    PageHeading(callHeading(technology))
    val colors = appColors
    fun codec(stream: RtpStream?): String? {
        val type = stream?.payloadType?.takeIf { it >= 0 } ?: return null
        val sdp = call ?: return "PT $type"
        val encoding = sdp.codecs[type] ?: return "PT $type"
        val sized = stream.speechBytes?.let { speechBySize(encoding, it, type in sdp.headerFull) }
        return kbpsNamed(withEvsBand(sized ?: encoding.substringBefore('/'), stream.bandwidthHz))
    }
    Card {
        Spacer(Modifier.height(4.dp))
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 5.dp)) {
            Cell("SIP Call ID", null, 1f) {
                val id = call?.callId
                if (id == null) Dash() else Text(hideId(id), style = AppType.xs.copy(fontFeatureSettings = "tnum"), color = ModemInk.second, maxLines = 2, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center)
            }
        }
        Facts("SIP Request", call?.request, "SIP Response", call?.response)
        // The call state gets its own row: a third of the width cannot fit "487 Request Terminated".
        Facts(
            "Technology", technology.label, "Call Type", call?.let { if (it.video) "Video" else "Voice" },
            "Latency", link?.latencyMs?.let { "$it ms" }, "State", call?.state?.label,
        )
        Facts(
            "Jitter", down?.jitterMs?.let { "${trim(it)} ms" }, "Payload", payloadSize(down, call)?.toString(),
            "Loss Rate", down?.lossPercent?.let { "${trim(it)} %" },
        )
        PartLine()
        MatrixTitles(listOf("Downlink", "Uplink"))
        MatrixLine("SSRC", 2) { Plain((if (it == 0) down else up)?.ssrcText) }
        // The modem's codec with its rate ("EVS-SWB/13.2 kbps"), else the SDP's name for the payload type ("EVS"), with
        // the rate its packets' size gives ("AMR-WB/12.65 kbps").
        MatrixLine("Codec", 2) { FitPlain((if (it == 0) speech?.down else speech?.up)?.let(::kbpsNamed) ?: codec(if (it == 0) down else up)) }
        MatrixLine("Throughput", 2) { Plain((if (it == 0) down else up)?.kbps?.let { rate -> "${trim(rate)} kbps" }) }
        // Compressed vs original header size over the last second; "~": worked out from the bearer's bytes (rohcRate).
        MatrixLine("RoHC Rate", 2) {
            val own = if (it == 0) link?.rohcDown else link?.rohcUp
            val found = if (own == null) rohcRate((if (it == 0) down else up)?.headerBytes, call) else null
            Plain((own ?: found)?.let { rate -> (if (own == null) "~" else "") + "%.1f %%".format(Locale.US, rate) })
        }
        MatrixLine("Packets", 2) { Plain((if (it == 0) down else up)?.let { stream -> stream.total?.let { n -> "$n" + if (stream.totalLost > 0) " (−${stream.totalLost})" else "" } }) }
        // Shannon's own count of received packets dropped and late.
        if (down?.modemDropped != null) MatrixLine("Dropped / Late", 2) { Plain(if (it == 0) "${down.modemDropped} / ${down.modemLate ?: 0}" else null) }
        Spacer(Modifier.height(6.dp))
    }
}

