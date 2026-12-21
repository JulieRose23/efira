package com.efira.app.modem.mtk

import com.efira.app.modem.mtk.MtkIcdLayouts.NR_ANTENNA
import com.efira.app.modem.mtk.MtkIcdLayouts.NR_DMRS
import com.efira.app.modem.mtk.MtkIcdLayouts.NR_FREQUENCY
import com.efira.app.modem.mtk.MtkIcdLayouts.NR_MAC_UL_STATS
import com.efira.app.modem.mtk.MtkIcdLayouts.NR_PDCCH
import com.efira.app.modem.mtk.MtkIcdLayouts.NR_TIMING_ERROR
import com.efira.app.modem.mtk.MtkIcdLayouts.NR_TPC
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.roundToLong

/**
 * What a Dimensity's records add beyond the MediaTek fields, for the app's own debug rows
 * ([com.efira.app.modem.qc.ModemDebug], ui/modem/ModemDebugRows.kt): the "dbg" object of the statistics JSON.
 *
 * Seen in a Dimensity 8400's own mdlog (SA n3 + n78, and NSA): PA mode is the power class (0 at 11 to 26 dBm, 1 at 2
 * to 10, 2 below 1); "CC Mask" is 0 whatever the carriers, so the transmitter figures are the SIM's; RF temperature
 * follows the load, 44 to 59 °C; an antenna a carrier doesn't listen on has a DMRS SNR of −128. Timing and frequency
 * errors are the modem's own numbers; their units are documented nowhere.
 */
internal object MtkDebug {
    /** The logcodes read here beside [MtkNr.CODES]. */
    val CODES = listOf(NR_PDCCH, NR_ANTENNA, NR_DMRS, NR_TPC, NR_TIMING_ERROR, NR_FREQUENCY, NR_MAC_UL_STATS)

    /** The records' figures for [nr], carriers as [MtkNr.statistics] names them; null without any. */
    fun nr(records: List<MtkNr.Record>, nr: JSONArray?): JSONObject? {
        val fresh = records.filter { it.ageMs <= FRESH_MS }.sortedByDescending { it.ageMs }
        val carriers = HashMap<Int, JSONObject>()
        fun carrier(index: Int?): JSONObject? = index?.takeIf { it in 0..15 }?.let { carriers.getOrPut(it) { JSONObject().put("cc", it) } }
        val levels = HashMap<Int, IntArray>()
        val formats = HashMap<Int, IntArray>()
        // A PCI names a carrier only if no other carrier has it (a PCell and an SCell may share one).
        val ofCell = (0 until (nr?.length() ?: 0)).map { nr!!.getJSONObject(it) }.groupBy { it.optInt("pci") }
            .mapNotNull { (pci, list) -> list.singleOrNull()?.let { pci to it.optInt("cc") } }.toMap()
        // Freshest per kind and carrier: records come oldest first, later ones replace.
        for (r in fresh) when (r.code) {
            NR_PDCCH -> {
                val read = MtkNr.read(r.code, r.body) ?: continue
                val index = read.once["Carrier Index"]?.toInt() ?: continue
                for (one in read.records) {
                    if (one["Decoding result"] != 1L) continue
                    one["Aggregation Level"]?.toInt()?.takeIf { it < LEVELS }?.let { levels.getOrPut(index) { IntArray(LEVELS) }[it]++ }
                    one["DCI Format"]?.toInt()?.takeIf { it < FORMATS }?.let { formats.getOrPut(index) { IntArray(FORMATS) }[it]++ }
                }
            }
            NR_ANTENNA -> {
                val o = MtkNr.read(r.code, r.body)?.once ?: continue
                val first = o["Tx Index 0"]?.toInt() ?: continue
                // The second antenna counts where the carrier may transmit from two.
                val second = o["Tx Index 1"]?.toInt()?.takeIf { (o["Tx1 Valid Ant Bmp"] ?: 0L) != 0L }
                carrier(o["Carrier Index"]?.toInt())?.put("ant", array(listOfNotNull(first, second)))
            }
            NR_DMRS -> {
                val read = MtkNr.read(r.code, r.body) ?: continue
                // The first version names the cell alone.
                val index = read.records.firstOrNull()?.get("Carrier Index")?.toInt() ?: read.once["PCI"]?.toInt()?.let(ofCell::get)
                val snr = (0..3).map { k -> read.signedRecords.mapNotNull { it["SNR RX$k"]?.toInt()?.takeIf { dB -> dB in -40..60 } }.takeIf { it.isNotEmpty() }?.average()?.let(::tenths) }
                if (snr.any { it != null }) carrier(index)?.put("snr", array(snr))
            }
            NR_TIMING_ERROR -> {
                val read = MtkNr.read(r.code, r.body) ?: continue
                val last = read.signedRecords.lastOrNull() ?: continue
                carrier(read.once["Carrier Index"]?.toInt())?.put("to", array((0..3).map { last["RX$it Timing Offset"] }))?.put("te", array((0..3).map { last["RX$it Timing Error"] }))
            }
            NR_FREQUENCY -> {
                val read = MtkNr.read(r.code, r.body) ?: continue
                val last = read.signedRecords.lastOrNull()?.get("Freq Error") ?: continue
                carrier(read.once["Carrier Index"]?.toInt())?.put("fe", last)
            }
        }
        for ((index, counts) in levels) carrier(index)?.put("al", array(counts.toList()))
        for ((index, counts) in formats) carrier(index)?.put("dci", array(counts.toList()))
        val out = JSONObject()
        if (carriers.isNotEmpty()) out.put("cc", JSONArray(carriers.toSortedMap().values))
        fresh.lastOrNull { it.code == NR_MAC_UL_STATS }?.let { MtkNr.read(NR_MAC_UL_STATS, it.body) }?.once?.get("Uplink pending data")?.let { out.put("buf", it) }
        // It comes with transmissions and stays valid a while after.
        records.filter { it.code == NR_TPC && it.ageMs <= TPC_FRESH_MS }.minByOrNull { it.ageMs }?.let { MtkNr.read(NR_TPC, it.body) }?.let { read ->
            read.once["PA Mode"]?.takeIf { it <= 2 }?.let { out.put("pa", it) }
            read.signedOnce["RF Temperature"]?.takeIf { it in -40..150 }?.let { out.put("rf", it) }
        }
        return out.takeIf { it.length() > 0 }
    }

    private fun array(values: List<Any?>) = JSONArray(values.map { it ?: JSONObject.NULL })

    private fun tenths(value: Double): Double = (value * 10).roundToLong() / 10.0

    private const val LEVELS = 5
    private const val FORMATS = 8

    /** Maximum age at which a record still counts as current. */
    private const val FRESH_MS = 2_000L
    private const val TPC_FRESH_MS = 5_000L

    /**
     * Connected-mode DRX from the modem's events ("NL2 MAC DRX Status Event"): whether the phone listens, its timers,
     * and the share of the last seconds it listened. Events come in bursts with one clock value, so they are ordered by
     * the cell's frame (SFN and subframe, wrapping every 10.24 s); a jump the modem's clock disagrees with is another
     * cell's frame count.
     */
    class Drx {
        private var active: Boolean? = null
        private var timers: JSONObject? = null

        /** The last event's frame time (ms, unwrapped), and the modem's and the helper's clocks at it. */
        private var time = 0L
        private var frame = -1L
        private var clock = 0L
        private var heardAt = 0L

        /** When the phone started listening (true) or sleeping, oldest first. */
        private val changes = ArrayDeque<Pair<Long, Boolean>>()

        fun clear() {
            active = null
            timers = null
            frame = -1
            changes.clear()
        }

        /** Reads an event into [o] that came at [at] (the helper's clock); [clockMs] is the modem's own. */
        fun on(o: Map<String, Long>, at: Long, clockMs: Long?) {
            val position = (o["SFN"] ?: return) * 10 + (o["Subframe"] ?: return)
            val now = clockMs ?: at
            if (frame >= 0) {
                val passed = now - clock
                var step = position - frame
                step += ((passed - step) / FRAMES_MS.toDouble()).roundToLong() * FRAMES_MS
                time = maxOf(time, time + if (abs(step - passed) <= ASTRAY_MS) step else passed)
            }
            frame = position
            clock = now
            heardAt = at
            if (o["Status Valid"] == 1L) o["Status"]?.let { status ->
                active = status == 1L
                if (changes.lastOrNull()?.second != active) changes += time to (status == 1L)
            }
            // One change from before the window gives the starting state.
            while (changes.size > 1 && changes[1].first <= time - WINDOW_MS) changes.removeFirst()
            if (o["Configured"] == 1L) (o["Long Cycle"] ?: 0L).takeIf { it > 0 }?.let { cycle ->
                timers = JSONObject().put("long", cycle).apply {
                    // Its unit: 1/32 ms or ms.
                    o["On Duration"]?.takeIf { it > 0 }?.let { put("on", if (o["On Duration Unit"] == 0L) it / 32.0 else it) }
                    o["Inactivity"]?.let { put("idle", it) }
                    if (o["Short Cycle Valid"] == 1L) o["Short Cycle"]?.takeIf { it > 0 }?.let { put("short", it).put("shorts", o["Short Cycle Timer"] ?: 0L) }
                    o["Retransmission DL"]?.let { put("rtx_dl", it) }
                    o["Retransmission UL"]?.let { put("rtx_ul", it) }
                }
            }
        }

        /** The JSON of it at [now] (the helper's clock); null before the modem said anything. */
        fun json(now: Long): JSONObject? {
            if (active == null && timers == null) return null
            val out = JSONObject()
            active?.let { out.put("active", it) }
            timers?.let { out.put("t", it) }
            // The state since the last event continues to now.
            val end = time + (now - heardAt).coerceAtLeast(0)
            val start = changes.firstOrNull()?.first?.let { maxOf(it, end - WINDOW_MS) }
            if (start != null && end - start >= SHORTEST_MS) {
                var listened = 0L
                changes.forEachIndexed { k, (from, on) ->
                    val to = changes.getOrNull(k + 1)?.first ?: end
                    if (on) listened += (to - maxOf(from, start)).coerceAtLeast(0)
                }
                out.put("awake", tenths(listened * 100.0 / (end - start)))
            }
            return out
        }

        private companion object {
            const val FRAMES_MS = 10_240L
            const val ASTRAY_MS = 500L
            const val WINDOW_MS = 5_000L
            const val SHORTEST_MS = 400L
        }
    }

    /**
     * A SIM's IMS registration from the modem's engineering messages, by the phone's own layout: state, registration
     * expiry and the P-CSCF it goes through. The messages also hold subscriber identities; those are not read. State
     * numbers as matched against the SIP messages of the same log: 3 REGISTER sent, 6 after its 401, 1 after its 200,
     * 4 deregistration, 2, 5 and 8 around it.
     */
    class Ims {
        private var state: String? = null
        private var endsAt: Long? = null
        private var proxy: String? = null
        private var stateAt = 0L
        private var proxyAt = 0L

        fun on(message: MtkLayout.Message, record: ByteArray, at: Long) {
            fun valid(field: String) = message.int(record, "is_${field}_valid") == 1
            when (message.name) {
                REGISTRATION -> {
                    // An emergency registration is a separate one.
                    if (at < stateAt || !valid("reg_state") || valid("emergency_type") && (message.int(record, "emergency_type") ?: 0) != 0) return
                    stateAt = at
                    state = STATES[message.int(record, "reg_state") ?: return]
                    endsAt = message.unsigned(record, "reg_expires")?.takeIf { state == REGISTERED && valid("reg_expires") && it in 1..10_000_000 }?.let { at + it * 1000 }
                }
                PROXY -> {
                    if (at < proxyAt || !valid("pcscf_ip_addr")) return
                    proxyAt = at
                    val from = message.fields["pcscf_ip_addr[0]"]?.offset ?: return
                    val text = StringBuilder()
                    for (k in 0 until ADDRESS_MOST) {
                        val c = record.getOrNull(from + k)?.toInt()?.takeIf { it in 0x21..0x7E } ?: break
                        text.append(c.toChar())
                    }
                    proxy = text.toString().takeIf { it.isNotEmpty() }
                }
            }
        }

        /** The JSON of it at [now]; null before the modem said anything. */
        fun json(now: Long): JSONObject? {
            if (state == null && proxy == null) return null
            val out = JSONObject()
            state?.let { out.put("state", it) }
            endsAt?.let { out.put("left", ((it - now) / 1000).coerceAtLeast(0)) }
            proxy?.let { out.put("proxy", it) }
            return out
        }

        companion object {
            const val REGISTRATION = "MSG_ID_EM_IMC_REG_INFO_IND"
            const val PROXY = "MSG_ID_EM_IMC_PCSCF_INFO_IND"
            val MESSAGES = setOf(REGISTRATION, PROXY)
            private const val REGISTERED = "Registered"
            private const val ADDRESS_MOST = 64
            private val STATES = mapOf(
                1 to REGISTERED, 2 to "Not registered", 3 to "Registering", 4 to "Deregistering", 5 to "Not registered", 6 to "Authenticating", 8 to "Not registered",
            )
        }
    }
}
