package com.efira.app.modem.log

import com.efira.app.modem.Rat
import com.efira.app.modem.mtk.MtkRach
import com.efira.app.modem.qc.DiagEvent
import com.efira.app.modem.qc.DiagEvents
import com.efira.app.modem.qc.NrConnectionRnti
import com.efira.app.modem.qc.NrPrachSent
import com.efira.app.modem.qc.NrRachRecord
import com.efira.app.modem.qc.NrRachTrigger
import com.efira.app.modem.qc.NrRachTry
import com.efira.app.modem.qc.QcLogRaw
import com.efira.app.modem.qc.RachAttemptEnd
import com.efira.app.modem.qc.RachConfig
import com.efira.app.modem.qc.RachDelay
import com.efira.app.modem.qc.RachGrant
import com.efira.app.modem.qc.RachLog
import com.efira.app.modem.qc.RachMsg1
import com.efira.app.modem.qc.RachMsg2
import com.efira.app.modem.qc.RachMsg3
import com.efira.app.modem.qc.RachMsg4
import com.efira.app.modem.qc.RachTrigger
import com.efira.app.modem.qc.RadioTick
import org.json.JSONObject

/**
 * Rebuilds random access logs and modem event reports from their decoded form. Every modem's random access goes under
 * the app's own codes ([MtkRach]): its fields as JSON, read back the same way. Root sequences are dropped (they follow
 * from the PCI plan); PCIs are replaced.
 */
internal object AccessMask {
    fun rach(raw: QcLogRaw, log: RachLog, mask: IdMask): QcLogRaw? {
        fun json(code: Int, fill: JSONObject.() -> Unit) = QcLogRaw(raw.number, raw.at, raw.sim, code, JSONObject().apply(fill).toString().toByteArray(Charsets.UTF_8))
        return when (log) {
            is RachTrigger -> json(MtkRach.CODE_TRIGGER) {
                set("reason", log.reason)
                put("known", true)
                set("contention", log.contention?.let { if (it) 1 else 0 })
                set("path_loss", log.pathLoss)
                set("config", log.config?.let(::config))
                if (log.retry) put("retry", true)
            }
            is RachMsg1 -> json(MtkRach.CODE_MSG1) {
                set("preamble", log.preamble)
                set("shift", log.cyclicShift)
                set("target", log.txPower)
                set("tx", log.actualTxPower)
                tick("", log.sent)
                tick("from", log.windowStart)
                tick("to", log.windowEnd)
                set("ra_rnti", log.raRnti)
            }
            is RachMsg2 -> json(MtkRach.CODE_MSG2) {
                tick("", log.received)
                set("ta", log.timingAdvance)
                set("rnti", log.temporaryRnti)
            }
            is RachMsg3 -> json(MtkRach.CODE_MSG3) {
                tick("", log.sent)
                set("rb", log.rbStart)
                set("rbs", log.rbCount)
                set("mcs", log.mcs)
                set("harq", log.harq)
            }
            is RachMsg4 -> json(MtkRach.CODE_MSG4) {
                tick("", log.received)
                set("passed", log.passed)
            }
            is RachAttemptEnd -> json(MtkRach.CODE_END) {
                set("counter", log.counter)
                set("result", log.result)
                set("contention", log.contention?.let { if (it) 1 else 0 })
                set("preamble", log.preamble)
                set("target", log.targetPower)
                set("backoff", log.backoffMs)
                set("rnti", log.temporaryRnti)
                set("ta", log.timingAdvance)
                set("grant", log.grant?.let(::grant))
                set("grant_bytes", log.grantBytes)
                set("ul_earfcn", log.uplinkEarfcn)
                set("asked", log.txPower)
                set("tx", log.actualTxPower)
                set("ra_rnti", log.raRnti)
                set("config", log.config?.let(::config))
                set("path_loss", log.pathLoss)
                set("earfcn", log.earfcn)
                set("pci", log.pci?.let { mask.code(Rat.LTE, it) })
                set("rb", log.rbStart)
                set("rbs", log.rbCount)
                if (log.early) put("early", true)
            }
            is NrRachTrigger -> json(MtkRach.CODE_NR_TRIGGER) {
                set("reason", log.reason)
                set("free", log.contentionFree)
                set("rnti", log.cRnti)
            }
            is NrRachTry -> json(MtkRach.CODE_NR_TRY) {
                set("counter", log.counter)
                set("ssb", log.ssb)
                set("result", log.result)
                set("free", log.contentionFree)
                put("answered", log.answered)
                put("resolved", log.resolved)
                set("prach", log.prachConfig)
                set("preamble", log.preamble)
                set("ra_rnti", log.raRnti)
                tick("", log.sentAt)
                tick("rar_", log.answeredAt)
                set("rnti", log.temporaryRnti)
                set("ta", log.timingAdvance)
            }
            is RachDelay -> json(MtkRach.CODE_DELAY) {
                put("ms", log.ms)
                if (log.nr) put("nr", true)
            }
            // Shannon NR records have no such code: kept under their own, limited to the bytes that are decoded.
            is NrRachRecord -> kept(raw, 0..3, 8..23, 28..36)
            is NrPrachSent -> kept(raw, 0..3, 8..9, 12..12, 30..31)
            is NrConnectionRnti -> kept(raw, 0..6)
        }
    }

    private fun JSONObject.set(key: String, value: Any?) {
        if (value != null) put(key, value)
    }

    private fun JSONObject.tick(of: String, tick: RadioTick?) {
        tick ?: return
        put("${of}frame", tick.frame).put("${of}subframe", tick.subframe)
    }

    private fun config(config: RachConfig) = JSONObject().apply {
        put("target", config.targetPower)
        put("ramp", config.rampingStep)
        put("group_a", config.groupASize)
        put("preambles", config.preambles)
        put("max", config.maxPreambles)
        put("cr_ms", config.contentionTimerMs)
        set("group_a_bytes", config.groupAMessageBytes)
        set("pmax", config.maxPower)
        set("msg3_offset", config.msg3Offset)
        set("prach", config.prachConfigIndex)
        set("zone", config.zeroCorrelationZone)
        set("freq", config.frequencyOffset)
        set("high_speed", config.highSpeed)
        put("msg3_max", config.maxMsg3Transmissions)
        put("window", config.responseWindow)
    }

    /** A grant's 20 bits (as in RachLogs.grant), without its resource blocks. */
    private fun grant(grant: RachGrant): Int =
        (if (grant.hopping) 0x80000 else 0) or (grant.mcs shl 5) or ((grant.tpcDb + 6) / 2 shl 2) or (if (grant.delayed) 2 else 0) or (if (grant.csiRequest) 1 else 0)

    private fun kept(raw: QcLogRaw, vararg bytes: IntRange): QcLogRaw {
        val out = ByteArray(raw.payload.size)
        for (range in bytes) for (at in range) if (at < out.size) out[at] = raw.payload[at]
        return QcLogRaw(raw.number, raw.at, raw.sim, raw.code, out)
    }

    // ── DIAG events ───────────────────────────────────────────────────────

    /** Rebuilds an event the app reads, field by field; null for any other. */
    fun event(raw: QcLogRaw, event: DiagEvent, mask: IdMask): QcLogRaw? {
        val p = event.payload
        val out: ByteArray = when (event.id) {
            DiagEvents.RAT_CHANGE, DiagEvents.LTE_ESM_TIMER_EXPIRY -> p.copyOf(minOf(p.size, 1))
            DiagEvents.LTE_NEW_CELL -> cell(p, 1 + 2 + 2, 3, mask)
            DiagEvents.LTE_NEW_CELL_EXT -> cell(p, 1 + 4 + 2, 5, mask)
            DiagEvents.LTE_RESELECTION_STARTED -> cell(p, 2 + 2, 2, mask)
            DiagEvents.LTE_RESELECTION_STARTED_EXT -> cell(p, 4 + 2, 4, mask)
            DiagEvents.LTE_RESELECTION_FAILURE -> cell(p, 2 + 2 + 1, 2, mask)
            DiagEvents.LTE_RESELECTION_FAILURE_EXT -> cell(p, 4 + 2 + 1, 4, mask)
            DiagEvents.WCDMA_CELL_SELECTED -> code(p.copyOf(minOf(p.size, 4)), 2, Rat.WCDMA, 512, mask)
            DiagEvents.HS_SERVING_CELL_CHANGE -> code(code(p.copyOf(minOf(p.size, 10)), 4, Rat.WCDMA, 512, mask), 6, Rat.WCDMA, 512, mask)
            // Zero the call's number in the first four bytes.
            DiagEvents.EVS_PARAMS -> p.copyOf(minOf(p.size, 11)).also { it.fill(0, 0, minOf(4, it.size)) }
            // Counts and cause only; not the cell (_V2's EARFCN, PCI and global ID), which the app doesn't read.
            DiagEvents.LTE_RLF_STAT, DiagEvents.LTE_RLF_STAT_V2 -> p.copyOf(minOf(p.size, 6))
            else -> return null
        }
        return QcLogRaw(raw.number, raw.at, raw.sim, raw.code, byteArrayOf(event.id.toByte(), (event.id shr 8).toByte()) + out)
    }

    private fun cell(p: ByteArray, size: Int, pciAt: Int, mask: IdMask) = code(p.copyOf(minOf(p.size, size)), pciAt, Rat.LTE, 504, mask)

    /** [p] with the 16-bit PCI/PSC at [at] replaced; an out-of-range value is zeroed. */
    private fun code(p: ByteArray, at: Int, rat: Rat, codes: Int, mask: IdMask): ByteArray {
        if (at + 2 > p.size) return p
        val value = (p[at].toInt() and 0xFF) or ((p[at + 1].toInt() and 0xFF) shl 8)
        val masked = if (value < codes) mask.code(rat, value) else 0
        p[at] = masked.toByte()
        p[at + 1] = (masked shr 8).toByte()
        return p
    }
}
