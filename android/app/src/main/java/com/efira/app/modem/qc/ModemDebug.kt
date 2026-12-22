package com.efira.app.modem.qc

import org.json.JSONArray
import org.json.JSONObject

/**
 * Modem details beyond the standard statistics, so far only from a MediaTek modem with the logging agent
 * ([com.efira.app.modem.mtk.MtkDebug]). Stored as "dbg" in the statistics JSON, present even when empty for modems
 * that report it.
 */
data class ModemDebug(
    val carriers: List<DebugCarrier> = emptyList(),
    /** Uplink data waiting to be sent, bytes. */
    val upBuffer: Long? = null,
    /** Power amplifier mode: 0 high, 1 middle, 2 low power. */
    val paMode: Int? = null,
    /** Transmitter temperature, °C. */
    val rfTemperature: Int? = null,
    val drx: DebugDrx? = null,
    val ims: DebugIms? = null,
) {
    /** Safe for anonymous logs: leaves out the network's address ([DebugIms.proxy]). */
    internal fun toJson(): JSONObject {
        val out = JSONObject()
        if (carriers.isNotEmpty()) out.put("cc", JSONArray().also { list -> for (c in carriers) list.put(json(c)) })
        upBuffer?.let { out.put("buf", it) }
        paMode?.let { out.put("pa", it) }
        rfTemperature?.let { out.put("rf", it) }
        drx?.let { out.put("drx", it.toJson()) }
        ims?.let { out.put("ims", JSONObject().apply { it.state?.let { s -> put("state", s) }; it.leftSeconds?.let { s -> put("left", s) } }) }
        return out
    }

    companion object {
        fun parse(o: JSONObject): ModemDebug = ModemDebug(
            carriers = o.optJSONArray("cc")?.let { list -> (0 until list.length()).mapNotNull { list.optJSONObject(it)?.let(::carrier) } }.orEmpty(),
            upBuffer = if (o.has("buf")) o.optLong("buf") else null,
            paMode = whole(o, "pa"), rfTemperature = whole(o, "rf"),
            drx = o.optJSONObject("drx")?.let(DebugDrx::parse),
            ims = o.optJSONObject("ims")?.let { i -> DebugIms(i.optString("state").ifEmpty { null }, if (i.has("left")) i.optLong("left") else null, i.optString("proxy").ifEmpty { null }) },
        )

        private fun carrier(o: JSONObject) = DebugCarrier(
            cc = o.optInt("cc"),
            levels = counts(o, "al"), formats = counts(o, "dci"), antennas = counts(o, "ant"),
            frequencyError = if (o.has("fe")) o.optLong("fe") else null,
            timingOffset = wholes(o, "to"), timingError = wholes(o, "te"),
            snr = o.optJSONArray("snr")?.let { list -> List(list.length()) { if (list.isNull(it)) null else list.optDouble(it) } },
        )

        private fun whole(o: JSONObject, key: String): Int? = if (o.isNull(key)) null else o.optInt(key)
        private fun whole(list: JSONArray, at: Int): Int? = if (list.isNull(at)) null else list.optInt(at)
        private fun counts(o: JSONObject, key: String): List<Int>? = o.optJSONArray(key)?.let { list -> List(list.length()) { list.optInt(it) } }
        private fun wholes(o: JSONObject, key: String): List<Int?>? = o.optJSONArray(key)?.let { list -> List(list.length()) { whole(list, it) } }

        private fun json(c: DebugCarrier): JSONObject = JSONObject().put("cc", c.cc).apply {
            fun list(key: String, values: List<Any?>?) { if (values != null && values.any { it != null }) put(key, JSONArray().also { a -> for (v in values) a.put(v ?: JSONObject.NULL) }) }
            list("al", c.levels)
            list("dci", c.formats)
            list("ant", c.antennas)
            c.frequencyError?.let { put("fe", it) }
            list("to", c.timingOffset)
            list("te", c.timingError)
            list("snr", c.snr)
        }
    }
}

/** Details of one NR carrier, by its index ([DiagNrCarrier.cc]). */
data class DebugCarrier(
    val cc: Int,
    /** Recent PDCCH counts by aggregation level (1, 2, 4, 8, 16) and by DCI format (0_0, 0_1, 1_0, 1_1, 2_0 … 2_3). */
    val levels: List<Int>? = null, val formats: List<Int>? = null,
    /** The antennas it is sent from, in the modem's numbering. */
    val antennas: List<Int>? = null,
    /** In the modem's own (unnamed) units: frequency error; timing offset and error per receive antenna. */
    val frequencyError: Long? = null, val timingOffset: List<Int?>? = null, val timingError: List<Int?>? = null,
    /** PDSCH SNR on DMRS per receive antenna, dB; null for an antenna not in use. */
    val snr: List<Double?>? = null,
)

/**
 * Connected-mode DRX: whether the UE listens now, the share of recent seconds it did (%), and the network's timers
 * (ms; retransmission timers in slots).
 */
data class DebugDrx(
    val active: Boolean? = null, val awake: Double? = null,
    val onDurationMs: Double? = null, val inactivityMs: Int? = null, val longCycleMs: Int? = null,
    /** The short cycle, and how many of them precede the long one. */
    val shortCycleMs: Int? = null, val shortCycles: Int? = null,
    val retransmissionDown: Int? = null, val retransmissionUp: Int? = null,
) {
    internal fun toJson(): JSONObject = JSONObject().apply {
        active?.let { put("active", it) }
        awake?.let { put("awake", it) }
        val t = JSONObject()
        onDurationMs?.let { t.put("on", it) }
        inactivityMs?.let { t.put("idle", it) }
        longCycleMs?.let { t.put("long", it) }
        shortCycleMs?.let { t.put("short", it) }
        shortCycles?.let { t.put("shorts", it) }
        retransmissionDown?.let { t.put("rtx_dl", it) }
        retransmissionUp?.let { t.put("rtx_ul", it) }
        if (t.length() > 0) put("t", t)
    }

    companion object {
        fun parse(o: JSONObject): DebugDrx {
            val t = o.optJSONObject("t") ?: JSONObject()
            fun number(from: JSONObject, key: String): Double? = if (from.isNull(key)) null else from.optDouble(key)
            fun whole(key: String): Int? = if (t.isNull(key)) null else t.optInt(key)
            return DebugDrx(
                active = if (o.has("active")) o.optBoolean("active") else null, awake = number(o, "awake"),
                onDurationMs = number(t, "on"), inactivityMs = whole("idle"), longCycleMs = whole("long"),
                shortCycleMs = whole("short"), shortCycles = whole("shorts"),
                retransmissionDown = whole("rtx_dl"), retransmissionUp = whole("rtx_ul"),
            )
        }
    }
}

/** IMS registration: state as text, time left (s), and the P-CSCF it goes through. */
data class DebugIms(val state: String? = null, val leftSeconds: Long? = null, val proxy: String? = null)
