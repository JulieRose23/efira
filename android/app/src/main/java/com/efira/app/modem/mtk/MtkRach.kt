package com.efira.app.modem.mtk

import com.efira.app.modem.qc.ModemLog
import com.efira.app.modem.qc.QcLogRaw
import com.efira.app.modem.qc.NrRachTrigger
import com.efira.app.modem.qc.NrRachTry
import com.efira.app.modem.qc.RachAttemptEnd
import com.efira.app.modem.qc.RachConfig
import com.efira.app.modem.qc.RachDelay
import com.efira.app.modem.qc.RachLogs
import com.efira.app.modem.qc.RachMsg1
import com.efira.app.modem.qc.RachMsg2
import com.efira.app.modem.qc.RachMsg3
import com.efira.app.modem.qc.RachMsg4
import com.efira.app.modem.qc.RachTrigger
import com.efira.app.modem.qc.RadioTick
import org.json.JSONObject

/**
 * MediaTek random access from the MAC's engineering messages (md_monitor sends each as it happens): the trigger with
 * the cell's RACH settings, Msg2 (timing advance, temporary C-RNTI), contention resolution (Msg4), the end (preamble,
 * RA-RNTI, RAR grant, cell) and the outcome. A Helio A22 sends one burst per access (trigger, Msg2, end, success,
 * Msg4); [Builder] reorders them into procedure order.
 *
 * Stored in the log as small JSON under own codes (0x9120–0x9123), so reading a log back needs no md1_mdmlayout, and
 * mapped to the same RACH logs as Qualcomm's. The trigger reason is known only for leaving idle (0, seen on every
 * access of an attach and a service request); others stay blank.
 */
object MtkRach {
    const val TRIGGER = "MSG_ID_EM_EMAC_RACH_TRIGGER_IND"
    const val MSG2 = "MSG_ID_EM_EMAC_MSG2_REPORT_IND"
    const val MSG4 = "MSG_ID_EM_EMAC_MSG4_REPORT_IND"
    const val FINISH = "MSG_ID_EM_EMAC_RACH_FINISH_IND"
    const val SUCCESS = "MSG_ID_EM_EMAC_RACH_SUCCESS_IND"
    const val FAILURE = "MSG_ID_EM_EMAC_RACH_FAILURE_IND"
    val NAMES = setOf(TRIGGER, MSG2, MSG4, FINISH, SUCCESS, FAILURE)

    const val CODE_TRIGGER = 0x9120
    const val CODE_MSG2 = 0x9121
    const val CODE_MSG4 = 0x9122
    const val CODE_END = 0x9123

    /** Dimensity only ([MtkAccess]): preamble and Msg3 as the L1 sent them, NR MAC start and attempts, the delay. */
    const val CODE_MSG1 = 0x9124
    const val CODE_MSG3 = 0x9125
    const val CODE_NR_TRIGGER = 0x9126
    const val CODE_NR_TRY = 0x9127
    const val CODE_DELAY = 0x9128

    fun isRach(code: Int): Boolean = code in CODE_TRIGGER..CODE_DELAY

    /** Tracks one SIM's access across its messages, keeping what the end log needs from earlier steps. */
    class Builder {
        private var finish: JSONObject? = null
        private var answered = false
        private var resolved: Boolean? = null
        private var config: JSONObject? = null

        /** The outcome, held until Msg4 (which follows it); and whether the access is over. */
        private var outcome: JSONObject? = null
        private var ended = true

        /** Logs produced by one message, in procedure order (the end waits for Msg4). */
        fun on(name: String, message: MtkLayout.Message, bytes: ByteArray): List<Pair<Int, JSONObject>> {
            fun int(field: String) = message.int(bytes, field)
            fun byte(field: String) = message.unsigned(bytes, field)?.toInt()
            return when (name) {
                TRIGGER -> {
                    val before = flush()
                    finish = null
                    answered = false
                    resolved = null
                    ended = false
                    val o = JSONObject()
                    byte("ra_reason")?.let { o.put("reason", it) }
                    byte("contention")?.let { o.put("contention", it) }
                    val c = JSONObject()
                    int("preamble_init_pow")?.let { c.put("target", it) }
                    byte("pow_ramping")?.let { c.put("ramp", it) }
                    byte("group_a_size")?.let { c.put("group_a", it) }
                    val groupB = byte("group_b_size") ?: 0
                    byte("group_a_size")?.let { c.put("preambles", it + groupB) }
                    byte("preamble_tx_max")?.let { c.put("max", it) }
                    byte("cr_timer")?.let { c.put("cr_ms", it) }
                    byte("msg_sz_group_a")?.let { c.put("group_a_bytes", it) }
                    int("pmax")?.takeIf { it != 0 }?.let { c.put("pmax", it) }
                    int("delta_preamble_msg3")?.let { c.put("msg3_offset", it) }
                    byte("msg3_tx_max")?.let { c.put("msg3_max", it) }
                    byte("rar_wnd_sz")?.let { c.put("window", it) }
                    config = c
                    before + (CODE_TRIGGER to o.put("config", c))
                }
                MSG2 -> {
                    if (ended) return emptyList()
                    answered = true
                    val o = tick(message, bytes)
                    int("rar_ta_value")?.takeIf { it in 0..2047 }?.let { o.put("ta", it) }
                    message.unsigned(bytes, "tc_rnti")?.takeIf { it in 1..0xFFFF }?.let { o.put("rnti", it) }
                    listOf(CODE_MSG2 to o)
                }
                MSG4 -> {
                    if (ended && outcome == null) return emptyList()
                    val passed = byte("cr_result") == 1
                    resolved = passed
                    listOf(CODE_MSG4 to tick(message, bytes).put("passed", passed)) + flush()
                }
                FINISH -> {
                    val o = JSONObject()
                    byte("preamble_cnt")?.takeIf { it in 1..255 }?.let { o.put("counter", it) }
                    byte("preamble_index")?.takeIf { it in 0..63 }?.let { o.put("preamble", it) }
                    byte("contention")?.let { o.put("contention", it) }
                    message.unsigned(bytes, "ra_rnti")?.takeIf { it in 1..0xFFFF }?.let { o.put("ra_rnti", it) }
                    message.unsigned(bytes, "rar_ul_grant")?.takeIf { it in 1..0xFFFFF }?.let { o.put("grant", it) }
                    message.unsigned(bytes, "earfcn")?.takeIf { it in 1..262143 }?.let { o.put("earfcn", it) }
                    int("phys_cell_id")?.takeIf { it in 0..503 }?.let { o.put("pci", it) }
                    config?.let { o.put("config", it) }
                    finish = o
                    emptyList()
                }
                SUCCESS, FAILURE -> {
                    if (ended) return emptyList()
                    val o = finish ?: JSONObject()
                    // Outcome in Qualcomm MAC codes (RachResult); MediaTek's failure only gives the attempt count.
                    val result = when {
                        name == SUCCESS -> 0
                        !answered -> 1
                        resolved == false -> 3
                        else -> 4
                    }
                    if (name == FAILURE) int("num_of_rach_try")?.takeIf { it in 1..255 }?.let { o.put("counter", it) }
                    finish = null
                    ended = true
                    outcome = o.put("result", result)
                    // Msg4 follows a success; after a failure (or once Msg4 is in) the end is emitted now.
                    if (name == SUCCESS && resolved == null) emptyList() else flush()
                }
                else -> emptyList()
            }
        }

        /** Emits a held outcome whose Msg4 did not arrive in this batch; the access ends without it. */
        fun flush(): List<Pair<Int, JSONObject>> {
            val o = outcome ?: return emptyList()
            outcome = null
            return listOf(CODE_END to o)
        }

        private fun tick(message: MtkLayout.Message, bytes: ByteArray): JSONObject {
            val o = JSONObject()
            val frame = message.unsigned(bytes, "rcv_time.frame_nb")?.toInt()?.takeIf { it in 0..1023 }
            val subframe = message.unsigned(bytes, "rcv_time.subframe_nb")?.toInt()?.takeIf { it in 0..9 }
            if (frame != null && subframe != null) o.put("frame", frame).put("subframe", subframe)
            return o
        }
    }

    /** Converts a log with one of the [isRach] codes into a RACH log. */
    fun log(raw: QcLogRaw): ModemLog? {
        val o = runCatching { JSONObject(String(raw.payload, Charsets.UTF_8)) }.getOrNull() ?: return null
        fun int(key: String) = if (o.has(key) && !o.isNull(key)) o.optInt(key) else null
        fun tick(of: String = "") = int("${of}frame")?.let { frame -> int("${of}subframe")?.let { RadioTick(frame, it) } }
        return when (raw.code) {
            // On Helio only reason 0 is known; a Dimensity's are Qualcomm MAC codes ("known").
            CODE_TRIGGER -> RachTrigger(raw.number, raw.at, raw.sim, int("reason")?.takeIf { it == 0 || o.optBoolean("known") }, int("contention")?.let { it != 0 }, int("path_loss"), config(o.optJSONObject("config")), o.optBoolean("retry"))
            CODE_MSG2 -> RachMsg2(raw.number, raw.at, raw.sim, tick(), int("ta"), int("rnti"))
            CODE_MSG4 -> RachMsg4(raw.number, raw.at, raw.sim, tick(), if (o.has("passed")) o.optBoolean("passed") else null)
            CODE_END -> RachAttemptEnd(
                raw.number, raw.at, raw.sim,
                counter = int("counter"), result = int("result"), contention = int("contention")?.let { it != 0 }, preamble = int("preamble"),
                targetPower = int("target"), backoffMs = int("backoff"), temporaryRnti = int("rnti"), timingAdvance = int("ta"),
                grant = int("grant")?.let { RachLogs.grant(it) }, grantBytes = int("grant_bytes"), uplinkEarfcn = int("ul_earfcn"),
                txPower = int("asked"), actualTxPower = int("tx"), raRnti = int("ra_rnti"), config = config(o.optJSONObject("config")), pathLoss = int("path_loss"),
                earfcn = int("earfcn"), pci = int("pci"), rbStart = int("rb"), rbCount = int("rbs"), early = o.optBoolean("early"),
            )
            CODE_MSG1 -> RachMsg1(
                raw.number, raw.at, raw.sim, preamble = int("preamble"), root = int("root"), cyclicShift = int("shift"), txPower = int("target"),
                actualTxPower = int("tx"), sent = tick(), windowStart = tick("from"), windowEnd = tick("to"), raRnti = int("ra_rnti"),
            )
            CODE_MSG3 -> RachMsg3(raw.number, raw.at, raw.sim, tick(), int("rb"), int("rbs"), int("mcs"), int("harq"))
            CODE_NR_TRIGGER -> NrRachTrigger(raw.number, raw.at, raw.sim, int("reason"), if (o.has("free")) o.optBoolean("free") else null, int("rnti"))
            CODE_NR_TRY -> NrRachTry(
                raw.number, raw.at, raw.sim, counter = int("counter"), ssb = int("ssb"), result = int("result"), contentionFree = if (o.has("free")) o.optBoolean("free") else null,
                answered = o.optBoolean("answered"), resolved = o.optBoolean("resolved"), prachConfig = int("prach"), preamble = int("preamble"), root = int("root"),
                raRnti = int("ra_rnti"), sentAt = tick(), answeredAt = int("rar_frame")?.let { frame -> int("rar_subframe")?.let { RadioTick(frame, it) } },
                temporaryRnti = int("rnti"), timingAdvance = int("ta"), txPower = int("tx"), pci = int("pci"),
            )
            CODE_DELAY -> int("ms")?.let { RachDelay(raw.number, raw.at, raw.sim, o.optBoolean("nr"), it) }
            else -> null
        }
    }

    private fun config(c: JSONObject?): RachConfig? {
        if (c == null) return null
        fun int(key: String) = if (c.has(key) && !c.isNull(key)) c.optInt(key) else null
        return RachConfig(
            targetPower = int("target") ?: return null,
            rampingStep = int("ramp") ?: return null,
            groupASize = int("group_a") ?: return null,
            preambles = int("preambles") ?: return null,
            maxPreambles = int("max") ?: return null,
            contentionTimerMs = int("cr_ms") ?: return null,
            groupAMessageBytes = int("group_a_bytes"),
            maxPower = int("pmax"),
            msg3Offset = int("msg3_offset"),
            prachConfigIndex = int("prach"), zeroCorrelationZone = int("zone"), rootSequence = null, frequencyOffset = int("freq"),
            highSpeed = if (c.has("high_speed")) c.optBoolean("high_speed") else null,
            maxMsg3Transmissions = int("msg3_max") ?: return null,
            responseWindow = int("window") ?: return null,
        )
    }
}
