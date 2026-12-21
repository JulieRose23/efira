package com.efira.app.modem.mtk

import com.efira.app.modem.mtk.MtkIcdLayouts.LTE_RACH
import com.efira.app.modem.mtk.MtkIcdLayouts.LTE_RACH_CONFIG
import com.efira.app.modem.mtk.MtkIcdLayouts.LTE_RACH_LATENCY
import com.efira.app.modem.mtk.MtkIcdLayouts.LTE_RACH_REASON
import com.efira.app.modem.mtk.MtkIcdLayouts.LTE_RACH_TRY
import com.efira.app.modem.mtk.MtkIcdLayouts.NR_RACH
import com.efira.app.modem.mtk.MtkIcdLayouts.NR_RACH_LATENCY
import com.efira.app.modem.mtk.MtkIcdLayouts.NR_RACH_START
import com.efira.app.modem.mtk.MtkIcdLayouts.NR_RACH_TRY
import org.json.JSONObject

/**
 * A Dimensity's random access from its ICD records as they arrive: LTE MAC ("EL2 MAC RACH Attempt Reason Event", "…
 * Configuration Event", "… Attempt Event") and PHY ("EL1 RACH Info": Msg1 … Msg4 in one record), NR MAC ("NL2 MAC RACH
 * Attempt Start Event", "… Complete Event") and PHY ("NL1 RACH Info"); how long an access took ("… MAC RACH Latency",
 * LTE's once a second with 0 where there was none, NR's right after each access). They become the logs [MtkRach]
 * already makes of a Helio's access, plus the two messages, the NR ones and the delay (0x9124–0x9128). One instance per
 * SIM: an end needs the records before it.
 *
 * Reasons and results are the modem's own, mapped to the Qualcomm MAC's numbers: LTE's are the same; NR's are access,
 * reconfiguration with sync, scheduling request, PDCCH order, beam failure, on-demand system information.
 */
class MtkAccess {
    private var config: JSONObject? = null
    private var nrSeen: JSONObject? = null

    /**
     * True once the LTE attempt's PHY record came; [ended] holds an attempt that ended before it (a contention-free
     * access ends with its answer).
     */
    private var lteSeen = false
    private var ended: JSONObject? = null

    /**
     * The logs a record produces (code, JSON), in procedure order; [code] is its logcode, [body] starts at the version.
     */
    fun on(code: Int, body: ByteArray): List<Pair<Int, JSONObject>> {
        val r = MtkNr.read(code, body) ?: return emptyList()
        val made = made(code, r)
        val late = ended ?: return if (code == LTE_RACH_TRY) endedOf(made) else made
        // The settings may be repeated at any time, as may a second without an access.
        if (code == LTE_RACH_CONFIG || code == LTE_RACH_LATENCY && made.isEmpty()) return made
        ended = null
        // The pending end goes after the messages the PHY just reported; another access means they won't come.
        val end = listOf(MtkRach.CODE_END to late)
        return when (code) {
            LTE_RACH -> made + end
            LTE_RACH_TRY -> end + endedOf(made)
            else -> end + made
        }
    }

    private fun endedOf(made: List<Pair<Int, JSONObject>>): List<Pair<Int, JSONObject>> {
        val end = made.singleOrNull()?.second ?: return made
        val waits = end.optInt("contention", 1) == 0 && !lteSeen
        lteSeen = false
        if (!waits) return made
        ended = end
        return emptyList()
    }

    private fun made(code: Int, r: MtkNr.Read): List<Pair<Int, JSONObject>> {
        val o = r.once
        fun int(name: String): Int? = o[name]?.toInt()
        fun signed(name: String): Int? = r.signedOnce[name]?.toInt()
        fun JSONObject.some(key: String, value: Int?) = apply { value?.let { put(key, it) } }
        fun JSONObject.tick(frame: String, subframe: String) = apply {
            val f = int(frame)?.takeIf { it in 0..1023 }
            val s = int(subframe)?.takeIf { it in 0..9 }
            if (f != null && s != null) put("frame", f).put("subframe", s)
        }
        fun rnti(name: String) = int(name)?.takeIf { it in 1..0xFFFF }
        return when (code) {
            LTE_RACH_CONFIG -> {
                config = JSONObject().some("target", signed("Preamble Initial Power")).some("ramp", int("Step Power")).some("group_a", int("Group A Preamble Index"))
                    .some("preambles", (int("Group A Preamble Index") ?: 0) + (int("Group B Preamble Index") ?: 0)).some("max", int("Max Preamble Attempts"))
                    .some("cr_ms", int("Contention Resolution Timer Value")).some("pmax", signed("Pmax")).some("msg3_offset", signed("Delta Preamble Power Msg 3"))
                    .some("msg3_max", int("Max Retx Msg3")).some("window", int("Rar Window Size"))
                emptyList()
            }
            LTE_RACH_REASON -> {
                lteSeen = false
                val start = JSONObject().some("reason", int("Reason")?.takeIf { it in 0..4 }).put("known", true).some("contention", int("Contention"))
                config?.let { start.put("config", it) }
                listOf(MtkRach.CODE_TRIGGER to start)
            }
            LTE_RACH -> listOfNotNull(
                if (o["M1 Msg1 valid"] == 1L) MtkRach.CODE_MSG1 to JSONObject().tick("M1 Prach SFN", "M1 Prach subframe number").some("root", int("M1 ZadOff Sequence Number"))
                    .some("shift", int("M1 Cyclic Shift")).some("tx", signed("M1 PRACH TX power Actual")?.takeIf { it in -60..33 })
                    .some("target", signed("M1 PRACH TX power Target")?.takeIf { it in -60..60 }) else null,
                if (o["M2 Msg2 valid"] == 1L) MtkRach.CODE_MSG2 to JSONObject().tick("M2 msg2 SFN", "M2 msg2 subframe number")
                    .some("ta", int("M2 Timing Advance Value")?.takeIf { o["M2 Timing_Advance_valid"] == 1L && it in 0..2047 }) else null,
                if (o["M3 Msg3 valid"] == 1L) MtkRach.CODE_MSG3 to JSONObject().tick("M3 Msg3 SFN", "M3 Msg3 subframe number").some("rb", int("M3 Start RB"))
                    .some("rbs", int("M3 Number of RB")).some("mcs", int("M3 MCS")).some("harq", int("M3 HARQ ID")) else null,
                if (o["M4 Msg4 valid"] == 1L) MtkRach.CODE_MSG4 to JSONObject().tick("M4 msg4 SFN", "M4 msg4 subframe number").put("passed", o["M4 Contention decoding result"] == 1L) else null,
            ).also { lteSeen = true }
            LTE_RACH_TRY -> {
                val end = JSONObject().some("counter", int("Rach Attempt Counter")?.takeIf { it in 1..255 }).some("result", int("Rach Result")?.takeIf { it in 0..4 })
                    .some("contention", int("Contention Based")).some("preamble", int("Preamble Index")?.takeIf { it in 0..63 }).some("rnti", rnti("Temporary CRNTI"))
                    .some("ra_rnti", rnti("RA RNTI")).some("earfcn", int("Earfcn")?.takeIf { it in 1..262_143 }).some("pci", int("Physical Cell ID")?.takeIf { it in 0..503 })
                if (o["RAR Success"] == 1L) end.some("ta", int("TA Value")?.takeIf { it in 0..2047 }).some("grant", int("Msg3 Grant")?.takeIf { it in 1..0xFFFFF })
                config?.let { end.put("config", it) }
                listOf(MtkRach.CODE_END to end)
            }
            NR_RACH_START -> {
                // The attempt's PHY record comes before it (on a Dimensity 8400 all three at the access's end).
                val reason = int("Reason")?.let { NR_REASONS.getOrNull(it) }
                listOf(MtkRach.CODE_NR_TRIGGER to JSONObject().some("reason", reason).some("rnti", rnti("UE CRNTI")).apply { int("Contention")?.let { put("free", it == 0) } })
            }
            NR_RACH -> {
                // The attempt's end takes what the PHY saw of it; another preamble belongs to another attempt.
                val seen = nrSeen?.takeIf { o["M1 Msg1 valid"] != 1L } ?: JSONObject().also { nrSeen = it }
                seen.some("ssb", int("ssb index")?.takeIf { it < 64 })
                // "Real Power" is 0 with every preamble.
                if (o["M1 Msg1 valid"] == 1L) seen.some("tx", signed("M1 PRACH TX power")?.takeIf { it in -60..33 }).tick("M1 Preamble SFN", "M1 Preamble Subframe").some("root", int("M1 ZadOff Sequence Number")).some("prach", int("M1 Prach Config"))
                if (o["M2 Msg2 valid"] == 1L) {
                    val frame = int("M2 RAR SFN")?.takeIf { it in 0..1023 }
                    val subframe = int("M2 RAR Subframe")?.takeIf { it in 0..9 }
                    if (frame != null && subframe != null) seen.put("rar_frame", frame).put("rar_subframe", subframe)
                    if (o["M2 Timing_Advance_valid"] == 1L) seen.some("ta", int("M2 Timing Advance Value")?.takeIf { it in 0..4095 })
                }
                emptyList()
            }
            NR_RACH_TRY -> {
                val end = nrSeen ?: JSONObject()
                nrSeen = null
                val result = int("Rach Result")
                val contention = int("Contention Based")
                end.some("counter", int("Rach Attempt Counter")?.takeIf { it in 1..255 }).some("result", result?.let { NR_RESULTS.getOrNull(it) })
                    .some("preamble", int("Preamble Index")?.takeIf { it in 0..63 }).some("rnti", rnti("Temporary CRNTI")).some("ra_rnti", rnti("RA RNTI"))
                    .some("pci", int("Physical Cell ID")?.takeIf { it in 0..1007 })
                contention?.let { end.put("free", it == 0) }
                val answered = o["RAR Success"] == 1L || result == 0
                end.put("answered", answered).put("resolved", result == 0 && contention == 1)
                if (answered) int("TA Value")?.takeIf { it in 0..4095 && !end.has("ta") }?.let { end.put("ta", it) }
                listOf(MtkRach.CODE_NR_TRY to end)
            }
            LTE_RACH_LATENCY, NR_RACH_LATENCY -> listOfNotNull(
                int("Rach Delay")?.takeIf { it in 1..MAX_DELAY_MS }?.let { MtkRach.CODE_DELAY to JSONObject().put("ms", it).apply { if (code == NR_RACH_LATENCY) put("nr", true) } },
            )
            else -> emptyList()
        }
    }

    companion object {
        /** The logcodes [on] takes. */
        val CODES = listOf(LTE_RACH, LTE_RACH_REASON, LTE_RACH_CONFIG, LTE_RACH_TRY, LTE_RACH_LATENCY, NR_RACH, NR_RACH_START, NR_RACH_TRY, NR_RACH_LATENCY)

        /** Longer than any access: a larger number is not a delay. */
        private const val MAX_DELAY_MS = 60_000

        /** The modem's reasons in the Qualcomm NR MAC's numbers (NrRachTrigger). */
        private val NR_REASONS = listOf(0, 2, 3, 4, 6, 7)

        /** Success, no answer, the contention timer, contention lost, aborted, the timer of Msg B (NrRachTry). */
        private val NR_RESULTS = listOf(0, 1, 5, 6, 7, 5)
    }
}
