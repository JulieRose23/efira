package com.efira.app.modem.mtk

import com.efira.app.modem.mtk.MtkIcdLayouts.LTE_RRC_STATE
import com.efira.app.modem.mtk.MtkIcdLayouts.LTE_SERVING
import com.efira.app.modem.mtk.MtkIcdLayouts.NR_CONFIG
import com.efira.app.modem.mtk.MtkIcdLayouts.NR_CSIRS
import com.efira.app.modem.mtk.MtkIcdLayouts.NR_DCI
import com.efira.app.modem.mtk.MtkIcdLayouts.NR_DRX
import com.efira.app.modem.mtk.MtkIcdLayouts.NR_HEADROOM
import com.efira.app.modem.mtk.MtkIcdLayouts.NR_LTE_CELLS
import com.efira.app.modem.mtk.MtkIcdLayouts.NR_MAC_DL
import com.efira.app.modem.mtk.MtkIcdLayouts.NR_MAC_TA
import com.efira.app.modem.mtk.MtkIcdLayouts.NR_MAC_UL
import com.efira.app.modem.mtk.MtkIcdLayouts.NR_NEIGHBOUR
import com.efira.app.modem.mtk.MtkIcdLayouts.NR_PDCP_DL
import com.efira.app.modem.mtk.MtkIcdLayouts.NR_PDCP_UL
import com.efira.app.modem.mtk.MtkIcdLayouts.NR_PUCCH
import com.efira.app.modem.mtk.MtkIcdLayouts.NR_PUSCH
import com.efira.app.modem.mtk.MtkIcdLayouts.NR_PUSCH_STATS
import com.efira.app.modem.mtk.MtkIcdLayouts.NR_RLC_DL
import com.efira.app.modem.mtk.MtkIcdLayouts.NR_RLC_UL
import com.efira.app.modem.mtk.MtkIcdLayouts.NR_RRC_STATE
import com.efira.app.modem.mtk.MtkIcdLayouts.NR_RSSI
import com.efira.app.modem.mtk.MtkIcdLayouts.NR_SCG_FAILURE
import com.efira.app.modem.mtk.MtkIcdLayouts.NR_SERVING_EVENT
import com.efira.app.modem.mtk.MtkIcdLayouts.NR_SRS
import com.efira.app.modem.mtk.MtkIcdLayouts.NR_SSB_RX
import com.efira.app.modem.mtk.MtkIcdLayouts.NR_SYNC_BEAM
import com.efira.app.modem.mtk.MtkIcdLayouts.NR_TIMING
import com.efira.app.modem.mtk.MtkIcdLayouts.NR_TRS_RX
import com.efira.app.modem.mtk.MtkNrLayouts.CSI
import com.efira.app.modem.mtk.MtkNrLayouts.DCI
import com.efira.app.modem.mtk.MtkNrLayouts.Layout
import com.efira.app.modem.mtk.MtkNrLayouts.PDSCH
import com.efira.app.modem.mtk.MtkNrLayouts.SERVING
import com.efira.app.modem.mtk.MtkNrLayouts.UL
import com.efira.app.modem.nrArfcnMhz
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs

/**
 * NR carriers of a MediaTek modem (Dimensity, via the modem's logging agent) from its physical-layer ICD records, as
 * the Qualcomm helper's JSON so that DiagStats.parse reads them for the SA pages. The helper keeps the last 16 records
 * of each NR L1 logcode, 48 of the DCIs. Field positions: [MtkNrLayouts]. Carriers are keyed by the L1 carrier index,
 * which "NL1 DCI Stats" pairs with the cell's PCI and NR-ARFCN.
 *
 * Units: RSRP, RSRQ, SINR, RSSI and powers in whole dBm/dB as given; physical throughputs in kB/s, layer rates in
 * bit/s; BLER in percent; SCS, bandwidth, modulation and layers as enums (SCS 0 = 15 kHz …; DL modulation 0 = QPSK …
 * 4 = 1024QAM, UL 0 = BPSK; layers 0 = one); RI as reported (rank − 1); band as its number. Scheduling comes from
 * "NL1 DCI Info", with "NL1 DCI Stats" as the fallback.
 *
 * Checked on a Dimensity 8400 (vodafone.de NR SA, n3 + n78). Observed there: physical throughputs count passed blocks
 * only (over 5 s they sum to the MAC's, 1156 vs 1166 Mbit, and equal mean block bytes × blocks less the BLER share),
 * so the scheduled rate is mean block × blocks; each such record covers one second; a "Transmitted Power" of 0 in all
 * of them (PUSCH, PUCCH, PRACH) means the modem doesn't fill it in, and "Power" holds the power; "NL1 DCI Stats" RBs
 * are a per-grant mean, its "Avg" ones a per-slot mean (empty slots included). Out-of-range values are dropped.
 */
object MtkNr {
    /** The logcodes read, for the helper's {"cmd":"records","codes":[…]}. */
    val CODES = listOf(
        SERVING, UL, PDSCH, CSI, DCI, NR_NEIGHBOUR, NR_PUSCH, NR_PUSCH_STATS, NR_DCI, NR_CONFIG, NR_PUCCH, NR_SRS, NR_CSIRS, NR_RSSI, NR_SSB_RX, NR_TRS_RX, NR_SYNC_BEAM,
        NR_MAC_DL, NR_MAC_UL, NR_RLC_DL, NR_RLC_UL, NR_PDCP_DL, NR_PDCP_UL,
        NR_LTE_CELLS,
    ) + MtkDebug.CODES

    /**
     * An ICD record body ([body], from its version byte) and its age at the helper. [protocol] is the header's
     * "Protocol ID": the protocol stack, hence the SIM ([slotOf]). [timeMs] is the modem clock, if the header has one.
     */
    class Record(val code: Int, val ageMs: Long, val body: ByteArray, val protocol: Int = 0, val timeMs: Long? = null)

    /**
     * SIM slot (from 0) of a record's [protocol]. A Dimensity 8400 numbers stacks from 1 (0 for SIM-independent records
     * such as antenna tuner or SAR). [fromZero]: a modem that counts from 0 ([MtkStacks.recordsFromZero]).
     */
    fun slotOf(protocol: Int, fromZero: Boolean): Int = if (fromZero) protocol else protocol - 1

    /**
     * Parses a record as the helper stores it: type 0x11 has its body from byte 20, type 0x20 from byte 16; the logcode
     * is a u16 at byte 6. Null for other types or a record cut before its body.
     */
    fun record(ageMs: Long, raw: ByteArray): Record? {
        if (raw.size < 8) return null
        val from = when (raw[0].toInt() and 0xFF) { 0x11 -> 20; 0x20 -> 16; else -> return null }
        if (raw.size <= from) return null
        val code = (raw[6].toInt() and 0xFF) or ((raw[7].toInt() and 0xFF) shl 8)
        // Modem clock in ms: the u32 right before the body in an event, 8 bytes before it in a measurement.
        val clock = if (from == 20) 12 else 8
        val time = (0..3).fold(0L) { sum, i -> sum or ((raw[clock + i].toLong() and 0xFF) shl (8 * i)) }
        return Record(code, ageMs, raw.copyOfRange(from, raw.size), (raw[4].toInt() shr 4) and 0x0F, time)
    }

    /** [width] bits starting at [bit], LSB first within each byte; null if the body is too short. */
    internal fun bits(body: ByteArray, bit: Int, width: Int): Long? {
        if (width <= 0 || width > 64 || bit < 0 || (bit + width + 7) / 8 > body.size) return null
        var value = 0L
        for (i in 0 until width) {
            val at = bit + i
            if ((body[at / 8].toInt() shr (at % 8)) and 1 == 1) value = value or (1L shl i)
        }
        return value
    }

    private fun signed(value: Long, width: Int): Long = if (width < 64 && value and (1L shl (width - 1)) != 0L) value - (1L shl width) else value

    /** A record's fields by name: single fields, repeated records (empty if the layout is unknown) and their parts. */
    internal class Read(
        val once: Map<String, Long>, val signedOnce: Map<String, Long>, val records: List<Map<String, Long>>, val signedRecords: List<Map<String, Long>>,
        val parts: List<List<Map<String, Long>>> = emptyList(),
    )

    internal fun read(code: Int, body: ByteArray): Read? {
        if (body.isEmpty()) return null
        val version = body[0].toInt() and 0xFF
        val layout: Layout = (MtkNrLayouts.LAYOUTS[code]?.get(version) ?: MtkIcdLayouts.layout(code, version)) ?: return null
        val once = HashMap<String, Long>(); val signedOnce = HashMap<String, Long>()
        for ((name, field) in layout.fields) {
            if (name in layout.records || name in layout.parts) continue
            val v = bits(body, field.bit, field.width) ?: continue
            once[name] = v; signedOnce[name] = signed(v, field.width)
        }
        val records = ArrayList<Map<String, Long>>(); val signedRecords = ArrayList<Map<String, Long>>()
        val parts = ArrayList<List<Map<String, Long>>>()
        // A neighbour measurement is "occasions" consecutive blocks, each a 32-bit count and that many cells; the
        // layout gives the first block only. A Dimensity 8400 puts one beam in each of its 16 blocks (Telekom.de n78).
        val blocks = if (OCCASIONS in layout.fields) (once[OCCASIONS]?.toInt() ?: 0) else 1
        var shift = 0
        blocks@ for (block in 0 until blocks) {
            val count = if (layout.endless) MAX_RECORDS else layout.count?.let { bits(body, it.bit + shift, it.width)?.toInt() } ?: if (layout.records.isNotEmpty()) 1 else 0
            var at = shift
            for (k in 0 until count.coerceAtMost(MAX_RECORDS)) {
                val one = HashMap<String, Long>(); val sone = HashMap<String, Long>()
                for (name in layout.records) {
                    val field = layout.fields[name] ?: continue
                    val v = bits(body, field.bit + at, field.width) ?: continue
                    one[name] = v; sone[name] = signed(v, field.width)
                }
                if (one.isEmpty()) break@blocks
                records += one; signedRecords += sone
                var step = layout.stride
                layout.partCount?.let { field ->
                    val n = bits(body, field.bit + at, field.width)?.toInt() ?: 0
                    parts += (0 until n).map { j ->
                        layout.parts.mapNotNull { name ->
                            val f = layout.fields.getValue(name)
                            bits(body, f.bit + at + j * layout.partStride, f.width)?.let { name to it }
                        }.toMap()
                    }
                    step += n * layout.partStride
                }
                // The layout covers only the first record.
                if (step == 0) break@blocks
                at += step
                if (records.size >= MAX_CELLS) break@blocks
            }
            shift = at + OCCASION_HEAD
        }
        return Read(once, signedOnce, records, signedRecords, parts)
    }

    private const val MAX_RECORDS = 32

    /** Field counting a neighbour measurement's blocks; bits of each block's count; max cells read over all blocks. */
    private const val OCCASIONS = "occasions"
    private const val OCCASION_HEAD = 32
    private const val MAX_CELLS = 64

    /**
     * A cell's beam measurement ("NL1 Serving Cell Measurement"): the serving beam, else the strongest. [others] are
     * the cell's other beams in the record, each at its last measurement (the record holds several, oldest first).
     */
    class Serving(
        val pci: Int, val arfcn: Long, val band: Int?, val carrier: Int?, val scsKhz: Int?, val ssb: Int?,
        val rsrp: Double?, val rsrq: Double?, val sinr: Double?, val rsrpRx: List<Double?>, val sinrRx: List<Double?>,
        val others: List<Neighbour> = emptyList(),
    )

    private val SCS = mapOf(0L to 15, 1L to 30, 2L to 60, 3L to 120, 4L to 240)
    private val MODULATIONS = listOf("QPSK", "16QAM", "64QAM", "256QAM", "1024QAM")

    fun serving(body: ByteArray): Serving? {
        val r = read(SERVING, body) ?: return null
        val pci = r.once["PCI"]?.toInt()?.takeIf { it in 0..1007 } ?: return null
        val arfcn = r.once["NARFCN"]?.takeIf { it in 1..3279165 } ?: return null
        fun level(map: Map<String, Long>, name: String, range: IntRange): Double? = map[name]?.toInt()?.takeIf { it in range }?.toDouble()
        // Measured beams (levels signed, flags and indices unsigned): the serving one, else the strongest.
        val beams = r.signedRecords.indices.filter { level(r.signedRecords[it], "RSRP", -150..-20) != null }
        val chosen = beams.firstOrNull { (r.records[it]["Serving Beam Flag"] ?: 0L) == 1L } ?: beams.maxByOrNull { r.signedRecords[it]["RSRP"] ?: Long.MIN_VALUE }
        val best = chosen?.let { r.signedRecords[it] }
        val raw = chosen?.let { r.records[it] }
        val ssb = raw?.get("SSB Index")?.toInt()?.takeIf { it < 64 }
        val others = LinkedHashMap<Int, Neighbour>()
        for (k in beams) {
            val beam = r.records[k]["SSB Index"]?.toInt()?.takeIf { it < 64 && it != ssb } ?: continue
            val rsrq = level(r.signedRecords[k], "RSRQ", -40..20) ?: continue
            others[beam] = Neighbour(arfcn, pci, beam, level(r.signedRecords[k], "RSRP", -150..-20) ?: continue, rsrq, level(r.signedRecords[k], "SINR", -20..40))
        }
        return Serving(
            pci = pci, arfcn = arfcn, band = r.once["Band"]?.toInt()?.takeIf { it in 1..512 },
            carrier = r.once["Carrier type"]?.toInt(), scsKhz = r.once["SSB_SCS"]?.let(SCS::get), ssb = ssb,
            rsrp = best?.let { level(it, "RSRP", -150..-20) }, rsrq = best?.let { level(it, "RSRQ", -30..20) }, sinr = best?.let { level(it, "SINR", -20..40) },
            rsrpRx = best?.let { b -> listOf(level(b, "RSRP RX0", -150..-20), level(b, "RSRP RX1", -150..-20)) }.orEmpty(),
            sinrRx = best?.let { b -> listOf(level(b, "SINR RX0", -20..40), level(b, "SINR RX1", -20..40)) }.orEmpty(),
            others = others.values.toList(),
        )
    }

    /**
     * "NL1 MIMO PDSCH Throughput" of a carrier: BLER (%), rate of passed and of all scheduled blocks (Mbit/s, both
     * codewords), block count, and mean RBs and MCS where the version has them.
     */
    class Pdsch(val carrier: Int, val bler: Double?, val mbps: Double?, val sentMbps: Double?, val blocks: Int?, val rbs: Double?, val mcs: Double?)

    fun pdsch(body: ByteArray): Pdsch? {
        val r = read(PDSCH, body) ?: return null
        // kB/s.
        val mbps = r.once["MIMO PDSCH Throughput0"]?.let { (it + (r.once["MIMO PDSCH Throughput1"] ?: 0L)) * 8 / 1000.0 }?.takeIf { it < 10_000 }
        val bler = r.once["DL BLER"]?.takeIf { it <= 100 }?.toDouble()
        val blocks = r.once["Total DL Assign Num"]?.toInt()
        val bytes = r.once["DL TB0 Size"]?.let { it + (r.once["DL TB1 Size"] ?: 0L) }
        return Pdsch(
            carrier = r.once["Carrier Index"]?.toInt() ?: 0, bler = bler, mbps = mbps, sentMbps = sent(mbps, bler, bytes, blocks), blocks = blocks,
            rbs = r.once["Avg DL Num Rb"]?.takeIf { it in 1..275 }?.toDouble(),
            mcs = r.once["Avg DL Mcs"]?.takeIf { it in 1..31 }?.toDouble(),
        )
    }

    /**
     * Rate of all blocks sent, Mbit/s: mean block [bytes] × [blocks] in the second, if not below the passed rate
     * ([mbps]) and not far above it; else [mbps] scaled back up by [bler].
     */
    private fun sent(mbps: Double?, bler: Double?, bytes: Long?, blocks: Int?): Double? {
        if (mbps == null) return null
        val counted = if (bytes != null && blocks != null && blocks > 0) bytes * blocks * 8 / 1e6 else null
        return counted?.takeIf { it >= mbps * 0.97 && it <= mbps * 3 + 1 }?.coerceAtLeast(mbps) ?: bler?.takeIf { it < 100 }?.let { mbps / (1 - it / 100) } ?: mbps
    }

    /** "NL1 CSI Report": carrier, wideband CQI and rank per report. */
    class Csi(val carrier: Int, val cqi: Int?, val rank: Int?)

    fun csi(body: ByteArray): List<Csi> {
        val r = read(CSI, body) ?: return emptyList()
        val list = r.records.ifEmpty { listOf(r.once) }
        return list.map { one ->
            Csi(
                carrier = (one["Carrier Index"] ?: r.once["Carrier Index"] ?: 0L).toInt(),
                cqi = one["WB CQI0 Value"]?.toInt()?.takeIf { (one["WB CQI0 Valid"] ?: 1L) == 1L && it in 1..15 },
                rank = one["RI Value"]?.toInt()?.takeIf { (one["RI Valid"] ?: 1L) == 1L && it in 0..7 }?.plus(1),
            )
        }
    }

    /** "NL1 UL Throughput" of a carrier: BLER (%), rate of all blocks sent (Mbit/s) and their count. */
    class Ul(val carrier: Int, val bler: Double?, val sentMbps: Double?, val blocks: Int?)

    fun ul(body: ByteArray): Ul? {
        val r = read(UL, body) ?: return null
        val bler = r.once["UL BLER"]?.takeIf { it <= 100 }?.toDouble()
        val mbps = r.once["UL throughput"]?.let { it * 8 / 1000.0 }?.takeIf { it < 10_000 }
        val blocks = r.once["Total UL Assignment num"]?.toInt()
        return Ul(r.once["Carrier Index"]?.toInt() ?: 0, bler, sent(mbps, bler, r.once["UL TB Size"], blocks), blocks)
    }

    /**
     * "NL1 DCI Stats" of a cell: which cell the carrier index is (PCI, NR-ARFCN) and what the scheduler gave it over
     * the second, per direction: DCI count, mean RBs, MCS and layers per grant, modulation; null where there were none.
     */
    class Dci(
        val carrier: Int, val pci: Int?, val arfcn: Long?,
        val grants: Int?, val rbs: Double?, val mcs: Double?, val layers: Double?, val modulation: String?,
        val ulGrants: Int?, val ulRbs: Double?, val ulMcs: Double?, val ulLayers: Double?, val ulModulation: String?,
    )

    fun dci(body: ByteArray): Dci? {
        val r = read(DCI, body) ?: return null
        val o = r.once
        fun rb(v: Long?) = v?.takeIf { it in 1..275 }?.toDouble()
        // 28 and up are retransmissions (256QAM table): such a mean covers a second of nothing but retransmissions.
        fun mcs(v: Long?) = v?.takeIf { it < 28 }?.toDouble()
        fun layers(v: Long?) = v?.takeIf { it <= 7 }?.plus(1)?.toDouble()
        fun count(fallback: String, usual: String): Int? = listOfNotNull(o[fallback], o[usual]).takeIf { it.isNotEmpty() }?.sum()?.toInt()
        val down = count("Num of DCI 1_0", "Num of DCI 1_1")
        val up = count("Num of DCI 0_0", "Num of DCI 0_1")
        fun <T> some(count: Int?, value: T?): T? = value.takeIf { count != 0 }
        return Dci(
            carrier = o["Cell Index"]?.toInt() ?: return null,
            pci = o["Physical Cell ID"]?.toInt()?.takeIf { it in 0..1007 }, arfcn = o["NARFCN"]?.takeIf { it in 1..3279165 },
            grants = down, rbs = some(down, rb(o["DL Rb Num"])), mcs = some(down, mcs(o["Avg DL MCS Index"]) ?: mcs(o["DL MCS Index"])),
            layers = some(down, layers(o["Avg DL Layers"]) ?: layers(o["DL Layers"])), modulation = some(down, o["DL Modulation Order"]?.toInt()?.let(MODULATIONS::getOrNull)),
            ulGrants = up, ulRbs = some(up, rb(o["UL Rb Num"])), ulMcs = some(up, mcs(o["Avg UL MCS Index"]) ?: mcs(o["UL MCS Index"])),
            ulLayers = some(up, layers(o["Avg UL Layers"]) ?: layers(o["UL Layers"])), ulModulation = some(up, o["UL Modulation Order"]?.toInt()?.let(UP_MODULATIONS::getOrNull)),
        )
    }

    /** One DCI grant: RBs, MCS, modulation index ([MODULATIONS] for DL, [UP_MODULATIONS] for UL), layers. */
    class Grant(val rbs: Int, val mcs: Int, val modulation: Int, val layers: Int)

    /** A carrier's DCIs from one "NL1 DCI Info" record: which cell the carrier index is, and its DL and UL grants. */
    class Grants(val carrier: Int, val pci: Int?, val down: List<Grant>, val up: List<Grant>)

    private val UP_MODULATIONS = listOf("BPSK") + MODULATIONS

    fun grants(body: ByteArray): Grants? {
        val r = read(NR_DCI, body) ?: return null
        val carrier = r.once["Carrier Index"]?.toInt() ?: return null
        fun grant(d: Map<String, Long>, valid: String, way: String, mcs: String, modulation: String, layers: String): Grant? {
            if (d[valid] != 1L) return null
            val rbs = d["$way NUM RB"]?.toInt()?.takeIf { it in 1..275 } ?: return null
            // MCS 29+ are retransmissions and name no modulation; so is 28 in the 256QAM table (TS 38.214 table
            // 5.1.3.1-2). In the 64QAM table 28 is the last 64QAM entry.
            val scheme = d["$way $modulation"]?.toInt() ?: return null
            val index = d["$way $mcs"]?.toInt()?.takeIf { it < 28 || it == 28 && scheme == (if (way == "UL") 3 else 2) } ?: return null
            return Grant(rbs, index, scheme, (d["$way $layers"]?.toInt() ?: 0) + 1)
        }
        return Grants(
            carrier, r.once["Phys Cell ID"]?.toInt()?.takeIf { it in 0..1007 },
            r.records.mapNotNull { grant(it, "DL DL DCI valid", "DL", "MCS index 1", "MCS type 1", "Num of layers") },
            r.records.mapNotNull { grant(it, "UL UL Grant Valid", "UL", "MCS index", "Modulation type", "Number of layers") },
        )
    }

    /**
     * A carrier's settings ("NL1 Physical Configuration"): its cell, active DL bandwidth part (and its ID), max layers
     * per direction, and the carrier centre per direction as an NR-ARFCN (its "UL NARFCN" is point A, the grid start).
     */
    class Config(
        val carrier: Int, val pci: Int, val arfcn: Long, val band: Int?, val bandwidthMhz: Int?, val scsKhz: Int?, val maxLayers: Int?,
        val ulMaxLayers: Int? = null, val dlMiddle: Long? = null, val ulMiddle: Long? = null, val bwp: Int? = null,
    )

    private val BANDWIDTHS = listOf(5, 10, 15, 20, 25, 30, 40, 50, 60, 80, 90, 100, 70, 200, 400, 35, 45)

    /** NR-ARFCN of a frequency in kHz (TS 38.104 table 5.4.2.1-1); null past FR1. */
    internal fun arfcnOf(khz: Long): Long? = when (khz) {
        in 1 until 3_000_000 -> khz / 5
        in 3_000_000 until 24_250_000 -> 600_000 + (khz - 3_000_000) / 15
        else -> null
    }

    fun configs(body: ByteArray): List<Config> {
        val r = read(NR_CONFIG, body) ?: return emptyList()
        fun one(m: Map<String, Long>, carrier: Int, p: String, pci: String, arfcn: String, band: String, part: String): Config? {
            val cell = m[pci]?.toInt()?.takeIf { it in 0..1007 } ?: return null
            val channel = m[arfcn]?.takeIf { it in 1..3279165 } ?: return null
            // Carrier centre in 5 kHz steps; trusted only within 50 MHz (half a carrier) of the cell's SSB.
            fun middle(name: String): Long? = m[p + name]?.let { it * 5 }?.takeIf { it > 0 }
            val down = middle("DL Center Frequency")?.takeIf { abs(it / 1000.0 - nrArfcnMhz(channel.toInt())) <= 50 }
            // The carrier bandwidth where the version has it, else the active BWP's. A carrier is never narrower than its
            // BWP: a Dimensity 1050 leaves the carrier's 0 (5 MHz) beside a 100 MHz BWP of 273 RBs.
            val activePart = m["$part Bandwidth"]?.toInt()?.let(BANDWIDTHS::getOrNull)
            val whole = m["DL Carrier Bandwidth"]?.takeIf { carrier == 0 }?.toInt()?.let(BANDWIDTHS::getOrNull)
            return Config(
                carrier, cell, channel, m[band]?.toInt()?.takeIf { it in 1..512 },
                whole?.takeIf { activePart == null || it >= activePart } ?: activePart,
                m["$part SCS"]?.let(SCS::get), m[p + "Max Rank"]?.toInt()?.takeIf { it in 0..7 }?.plus(1),
                m[p + "UL Max Rank"]?.toInt()?.takeIf { it in 0..3 }?.plus(1), down?.let(::arfcnOf), down?.let { middle("UL Center Frequency") }?.let(::arfcnOf),
                m["$part Id"]?.toInt()?.takeIf { it in 0..4 },
            )
        }
        return listOfNotNull(one(r.once, 0, "", "Physical Cell ID", "DL NARFCN", "DL Frequency Band", "DL BWP")) +
            r.records.mapNotNull { m -> one(m, m["S Cell Index"]?.toInt()?.takeIf { it in 1..15 } ?: return@mapNotNull null, "S ", "S PCI", "S NARFCN", "S Band", "S BWP") }
    }

    /** "NL1 PUSCH Stats" of a carrier (0x9037 v1–v7): power and cell identity fallback. */
    class PuschStats(val carrier: Int, val pci: Int?, val arfcn: Long?, val band: Int?, val power: Double?)

    fun puschStats(body: ByteArray): PuschStats? {
        val r = read(NR_PUSCH_STATS, body) ?: return null
        val o = r.once
        val s = r.signedOnce
        val carrier = o["Cell Index"]?.toInt() ?: return null
        return PuschStats(
            carrier = carrier,
            pci = o["Physical Cell ID"]?.toInt()?.takeIf { it in 0..1007 },
            arfcn = o["NARFCN"]?.takeIf { it in 1..3279165 },
            band = o["Band"]?.toInt()?.takeIf { it in 1..512 },
            power = s["Avg Configure Power"]?.toInt()?.takeIf { it in -70..33 && it != 0 }?.toDouble(),
        )
    }

    /**
     * Mean power per carrier over [code]'s records, dBm, from the first of [names] the modem fills in (a field that is
     * 0 in every record is not). Order: transmitted power first, then the power control's target.
     */
    private fun powers(records: List<Record>, code: Int, names: List<String>): Map<Int, Double> {
        val all = HashMap<Int, ArrayList<Map<String, Long>>>()
        for (r in records) if (r.code == code) read(code, r.body)?.let { all.getOrPut(it.once["Carrier Index"]?.toInt() ?: 0) { ArrayList() } += it.signedRecords }
        val name = names.firstOrNull { n -> all.values.any { list -> list.any { (it[n] ?: 0L) != 0L } } } ?: names.last()
        return all.mapNotNull { (carrier, list) ->
            val dbm = list.mapNotNull { one -> one[name]?.toInt()?.takeIf { it in -70..33 } }
            if (dbm.isEmpty()) null else carrier to dbm.average()
        }.toMap()
    }

    /** "NL1 Serving Cell CSIRS Measurement" (0x9016 v1–v5): PCell CSI-RS RSRP (dBm) and SINR (dB). */
    class CsiRs(val rsrp: Double?, val sinr: Double?)

    fun csiRs(body: ByteArray): CsiRs? {
        val s = read(NR_CSIRS, body)?.signedOnce ?: return null
        val rsrp = s["RSRP"]?.toInt()?.takeIf { it in -150..-20 }?.toDouble()
        val sinr = s["SINR"]?.toInt()?.takeIf { it in -20..40 }?.toDouble()
        return if (rsrp == null && sinr == null) null else CsiRs(rsrp, sinr)
    }

    /** "NL1 Sync Serving Beam Measurement" (0x9033 v1–v5): strongest measured beam RSRP (dBm) and SNR (dB) per carrier. */
    class SyncBeam(val carrier: Int, val rsrp: Double?, val snr: Double?)

    fun syncBeam(body: ByteArray): SyncBeam? {
        val r = read(NR_SYNC_BEAM, body) ?: return null
        val carrier = r.once["Carrier index"]?.toInt() ?: 0
        val rsrp = r.signedRecords.mapNotNull { it["RSRP average"]?.toInt()?.takeIf { v -> v in -150..-20 }?.toDouble() }.maxOrNull()
        val snr = r.signedRecords.mapNotNull { it["SNR average"]?.toInt()?.takeIf { v -> v in -20..40 }?.toDouble() }.maxOrNull()
        return if (rsrp == null && snr == null) null else SyncBeam(carrier, rsrp, snr)
    }

    /** Per-antenna levels of a carrier: its SSB ("NL1 Sync SSB Measurement") or tracking signal ("… TRS …"). */
    class Antennas(val carrier: Int, val pci: Int, val rsrp: List<Double?>, val sinr: List<Double?>, val rsrpMean: Double?, val sinrMean: Double?)

    fun antennas(code: Int, body: ByteArray): Antennas? {
        val kind = if (code == NR_SSB_RX) "Sync SSB" else "Sync TRS"
        val r = read(code, body) ?: return null
        val last = r.signedRecords.lastOrNull() ?: return null
        fun level(name: String, range: IntRange) = last["$kind $name"]?.toInt()?.takeIf { it in range }?.toDouble()
        val rsrp = (0..3).map { level("RSRP RX$it", -150..-20) }
        // No RSRP means the antenna is unused.
        val sinr = (0..3).map { k -> level("SNR RX$k", -20..40).takeIf { rsrp[k] != null } }
        return Antennas(
            r.once["Carrier index"]?.toInt() ?: 0, r.once["PCI"]?.toInt()?.takeIf { it in 0..1007 } ?: return null,
            rsrp, sinr, level("RSRP avarage", -150..-20), level("SNR avarage", -20..40),
        )
    }

    /** PCell RSSI ("NL1 Serving Cell RSSI"), dBm. */
    fun rssi(records: List<Record>): Double? = records.filter { it.code == NR_RSSI && it.ageMs <= FRESH_MS }.sortedByDescending { it.ageMs }
        .mapNotNull { read(NR_RSSI, it.body) }.lastOrNull { it.once["Carrier index"] == 0L }?.signedOnce?.get("RSSI")?.toInt()?.takeIf { it in -140..-10 }?.toDouble()

    /** A layer's rate from the freshest record of [code], bit/s converted to Mbit/s; null without one. */
    internal fun rate(records: List<Record>, code: Int, name: String): Double? =
        records.filter { it.code == code && it.ageMs <= FRESH_MS }.minByOrNull { it.ageMs }?.let { read(code, it.body) }?.once?.get(name)
            ?.let { it / 1e6 }?.takeIf { it in 0.0..20_000.0 }

    /** [MAC DL, MAC UL, RLC DL, RLC UL, PDCP DL, PDCP UL], null where not reported; null if none is. */
    private fun layers(records: List<Record>): JSONArray? {
        val rates = listOf(
            rate(records, NR_MAC_DL, "NMAC Throughput DL"), rate(records, NR_MAC_UL, "NMAC Throughput UL"),
            rate(records, NR_RLC_DL, "RLC Throughput DL"), rate(records, NR_RLC_UL, "RLC Throughput UL"),
            rate(records, NR_PDCP_DL, "PDCP Throughput DL"), rate(records, NR_PDCP_UL, "PDCP Throughput UL"),
        )
        return if (rates.all { it == null }) null else JSONArray(rates.map { it ?: JSONObject.NULL })
    }

    /** An LTE cell measured from NR ("NRRC IRAT EUTRAN Measurement Info" v1, v2): RRC levels in dBm and dB. */
    class LteCell(val earfcn: Long, val pci: Int, val rsrp: Double, val rsrq: Double?, val sinr: Double?)

    /** Up to 16 carriers of 80 bytes: cell count, EARFCN, then 12-byte cells (TS 36.133 steps; SINR from version 2). */
    fun lteCells(body: ByteArray): List<LteCell> {
        val version = body.firstOrNull()?.toInt() ?: return emptyList()
        if (version !in 1..2) return emptyList()
        val carriers = bits(body, 8, 8)?.toInt()?.coerceAtMost(16) ?: return emptyList()
        return (0 until carriers).flatMap { k ->
            val base = 32 + k * 640
            val earfcn = bits(body, base + 32, 32)?.takeIf { it in 0..262_143 } ?: return@flatMap emptyList()
            (0 until (bits(body, base, 8)?.toInt()?.coerceAtMost(6) ?: 0)).mapNotNull { c ->
                val at = base + 64 + c * 96
                val pci = bits(body, at, 16)?.toInt()?.takeIf { it in 0..503 } ?: return@mapNotNull null
                val rsrp = bits(body, at + 32, 32)?.takeIf { it in 1..97 } ?: return@mapNotNull null
                LteCell(
                    earfcn, pci, rsrp - 140.0, bits(body, at + 64, 32)?.takeIf { it in 1..34 }?.let { it / 2.0 - 19.5 },
                    bits(body, at + 24, 8)?.takeIf { version >= 2 && it in 1..127 }?.let { it / 2.0 - 23 },
                )
            }
        }
    }

    /** LTE cells of [records] from the last 30 s (they are measured only occasionally), strongest first. */
    fun lteCells(records: List<Record>): List<LteCell> {
        val heard = LinkedHashMap<Pair<Long, Int>, LteCell>()
        for (r in records.filter { it.code == NR_LTE_CELLS && it.ageMs <= LTE_CELLS_FRESH_MS }.sortedByDescending { it.ageMs }) for (c in lteCells(r.body)) heard[c.earfcn to c.pci] = c
        return heard.values.sortedByDescending { it.rsrp }
    }

    private const val LTE_CELLS_FRESH_MS = 30_000L

    /** Count of [grants] per modulation, for the modulation shares. */
    private fun counts(grants: List<Grant>, kinds: Int) = JSONArray((0 until kinds).map { k -> grants.count { it.modulation == k } })

    private fun most(grants: List<Grant>, names: List<String>): String? =
        grants.groupingBy { it.modulation }.eachCount().maxByOrNull { it.value }?.key?.let(names::getOrNull)

    /** A neighbour beam ("NL1 Neighbor Cell Measurement"); [ssb] is null when the modem gives none (255). */
    class Neighbour(val arfcn: Long, val pci: Int, val ssb: Int?, val rsrp: Double, val rsrq: Double, val sinr: Double? = null)

    fun neighbours(body: ByteArray): List<Neighbour> {
        val r = read(NR_NEIGHBOUR, body) ?: return emptyList()
        val arfcn = r.once["NARFCN"]?.takeIf { it in 1..3279165 } ?: return emptyList()
        if ((r.once["occasions"] ?: 0L) == 0L) return emptyList()
        return r.records.indices.mapNotNull { k ->
            val signed = r.signedRecords[k]
            val pci = r.records[k]["PCI"]?.toInt()?.takeIf { it in 0..1007 } ?: return@mapNotNull null
            val rsrp = signed["RSRP"]?.toInt()?.takeIf { it in -149..-20 }?.toDouble() ?: return@mapNotNull null
            val rsrq = signed["RSRQ"]?.toInt()?.takeIf { it in -40..20 }?.toDouble() ?: return@mapNotNull null
            Neighbour(arfcn, pci, r.records[k]["SSB Index"]?.toInt()?.takeIf { it < 64 }, rsrp, rsrq, signed["SINR"]?.toInt()?.takeIf { it in -20..40 }?.toDouble())
        }
    }

    private fun list(levels: List<Double?>) = JSONArray(levels.map { it ?: JSONObject.NULL })

    /** Stores the span of a record's counts since the previous one of its logcode and carrier (modem clock; ~1 s). */
    private fun period(record: Record, carrier: Int, last: HashMap<Pair<Int, Int>, Record>, seconds: HashMap<Pair<Int, Int>, Double>) {
        val key = record.code to carrier
        val before = last.put(key, record)?.timeMs
        val now = record.timeMs
        if (before != null && now != null && now - before in 200..5_000) seconds[key] = (now - before) / 1000.0
    }

    /**
     * A cell group's serving cell from "NRRC Serving Cell Event", sent by RRC on change: for the master group on SA,
     * with network, tracking area and NCI; for the secondary group (NSA's leg, NR-DC's), with channel, PCI and band
     * only; the group's SCells are not listed. [arfcn] is null when the group has no cell ("Information valid" 0). MCC
     * and MNC are hex digits (0x262, 0x02: "262", "02"), unlike ERRC's numbers; [arfcn] is the SSB channel, as in the
     * serving measurement. Checked on a Dimensity 8400 (version 12, vodafone.de n3 SA, Telekom.de SA).
     */
    class NrIdentity(
        val group: Int, val arfcn: Long?, val pci: Int?, val mcc: String?, val mnc: String?, val tac: Int?, val nci: Long?, val band: Int?,
        val bandwidthMhz: Int?,
    )

    fun nrIdentity(body: ByteArray): NrIdentity? {
        val r = read(NR_SERVING_EVENT, body) ?: return null
        val group = r.once["Cell group ID"]?.toInt()?.takeIf { it in 0..1 } ?: return null
        val arfcn = r.once["DL NRarfcn"]?.takeIf { it in 1..3279165 && r.once["Information valid"] != 0L }
            ?: return NrIdentity(group, null, null, null, null, null, null, null, null)
        val digits = r.once["NUM of MNC Digits"]?.toInt()?.takeIf { it == 2 || it == 3 }
        fun hex(value: Long?, width: Int) = value?.let { "%0${width}x".format(it) }?.takeIf { it.length == width && it.all(Char::isDigit) }
        val nci = r.once["Cell ID"]?.takeIf { it in 1 until (1L shl 36) }
        return NrIdentity(
            group = group, arfcn = arfcn, pci = r.once["Physical Cell ID"]?.toInt()?.takeIf { it in 0..1007 },
            mcc = hex(r.once["MCC"]?.takeIf { it != 0L }, 3), mnc = digits?.let { hex(r.once["MNC"], it) },
            tac = r.once["Tracking Area Code"]?.toInt()?.takeIf { nci != null && it in 0..0xFFFFFE }, nci = nci,
            band = r.once["DL Frequency band"]?.toInt()?.takeIf { it in 1..1024 }, bandwidthMhz = r.once["carrier bw mhz"]?.toInt()?.takeIf { it in 1..400 },
        )
    }

    /**
     * Marks the carriers of [cells] (statistics' "nr") in NR-DC's secondary group ("scg"), never the PCell: the one that
     * is its PSCell [pscell] ([Heard.nrdcCell]), by SSB channel and PCI, and, where the PSCell and the PCell are on
     * different sides of FR2's start, every carrier on the PSCell's side (NR-DC across FR1 and FR2 has the master group
     * in one, the secondary in the other). The modem's event leaves the group's SCells out; within one range they are
     * matched from RRC only ([com.efira.app.modem.withPscell]).
     */
    fun markNrdc(cells: JSONArray, pscell: NrIdentity) {
        val arfcn = pscell.arfcn ?: return
        fun fr2(channel: Long) = channel >= FR2_FIRST_ARFCN
        val all = (0 until cells.length()).mapNotNull { cells.optJSONObject(it) }
        val split = all.firstOrNull { it.optBoolean("pcell") }?.let { fr2(it.optLong("arfcn")) != fr2(arfcn) } ?: false
        for (c in all) {
            if (c.optBoolean("pcell")) continue
            val isPscell = c.optLong("arfcn") == arfcn && (pscell.pci == null || c.optInt("pci") == pscell.pci)
            if (isPscell || (split && fr2(c.optLong("arfcn")) == fr2(arfcn))) c.put("scg", true)
        }
    }

    /** First NR-ARFCN of FR2 (24 250.08 MHz, TS 38.104 5.4.2.1). */
    private const val FR2_FIRST_ARFCN = 2_016_667L

    /** The latest NR state from one SIM's modem events, kept between events. */
    class Heard {
        /** "IDLE", "CONNECTING", "CONNECTED" or "INACTIVE"; null before the first event. */
        var rrc: String? = null
            private set

        /** LTE's RRC state in words, as other modems' are; null before the first event and where LTE has none. */
        var lteRrc: String? = null
            private set

        /** Last SA serving cell from RRC ([NrIdentity], master group); null before one. */
        var nrCell: NrIdentity? = null
            private set

        /** The secondary group's SpCell (group 1) as RRC last named it; null once the group has no cell. */
        private var scgCell: NrIdentity? = null

        /** The RRC state says an NR-DC secondary group is added or suspended (11, 12; EN-DC's are 9, 10). */
        private var nrdc = false

        /** NR-DC's PSCell: the secondary group's SpCell while the RRC state says NR-DC; null otherwise. */
        val nrdcCell: NrIdentity? get() = scgCell?.takeIf { nrdc }

        /** When the modem last reported an SCG failure (0x960F), ms. */
        var scgFailedAt: Long = 0L
            private set

        /** Timing advance per TAG in 1/30.72 µs (N_TA in T_s); group 0 is the PCell's. */
        private val advance = HashMap<Int, Long>()

        /** Relative MAC CE TA steps (TS 38.213 §4.2: T_A - 31) on MCG TAG 0 when L1 timing updates (0x9506) are absent. */
        private var macTaDelta = 0

        /** Power headroom per UL carrier, dB, with its time. */
        private val headroom = HashMap<Int, Pair<Int, Long>>()

        private val drx = MtkDebug.Drx()

        /** DRX as [MtkDebug.Drx.json]; null if none. */
        fun drx(now: Long): JSONObject? = drx.json(now)

        /** Clears accumulated MAC CE timing advance steps (e.g. after a fresh RAR timing advance). */
        fun resetMacTaDelta() {
            macTaDelta = 0
        }

        /** Accumulated MAC CE timing advance delta on MCG TAG 0 (for RACH-seeded TA fallback). */
        fun macTaDelta(): Int = macTaDelta

        /** Takes an event [body] (from its version byte) received at [at], with modem clock [clock]. */
        fun on(code: Int, body: ByteArray, at: Long, clock: Long? = null) {
            val r = read(code, body) ?: return
            when (code) {
                NR_RRC_STATE -> r.once["RRC State"]?.toInt()?.let { state ->
                    rrc = RRC_STATES[state]
                    nrdc = state == NRDC_ADDED || state == NRDC_SUSPENDED
                    if (rrc != CONNECTED) {
                        headroom.clear()
                        drx.clear()
                    }
                    if (rrc == null || rrc == IDLE) {
                        advance.clear()
                        macTaDelta = 0
                    }
                }
                LTE_RRC_STATE -> r.once["RRC State"]?.toInt()?.let { if (it != LTE_LEAVING) lteRrc = LTE_RRC_STATES[it] }
                NR_TIMING -> r.once["TAG ID"]?.toInt()?.let { tag ->
                    r.once["NTA"]?.takeIf { it in 0..100_000 }?.let {
                        advance[tag] = it
                        if (tag == 0) macTaDelta = 0
                    }
                }
                NR_MAC_TA -> {
                    // Relative MAC TA Command CE (6-bit T_A in 0..63; delta = T_A - 31) for MCG TAG 0.
                    val cg = r.once["Cell group ID"]?.toInt() ?: 0
                    val tag = r.once["TAG ID"]?.toInt() ?: 0
                    val ta = r.once["Timing Advance"]?.toInt()?.takeIf { it in 0..63 }
                    if (cg == 0 && tag == 0 && ta != null) macTaDelta += ta - 31
                }
                NR_DRX -> drx.on(r.once, at, clock)
                NR_HEADROOM -> r.signedOnce["TX power headroom"]?.toInt()?.takeIf { it in -40..60 }?.let { headroom[r.once["UL Cc Index"]?.toInt() ?: 0] = it to at }
                // "No cell" reports are skipped for the master group, as for LTE (MtkLte.identityOf); for the secondary
                // one it is the group's release.
                NR_SERVING_EVENT -> nrIdentity(body)?.let { told ->
                    if (told.group == 1) scgCell = told.takeIf { it.arfcn != null }
                    else if (told.arfcn != null) nrCell = told
                }
                NR_SCG_FAILURE -> (r.once["SCG Failure Cause"] ?: r.once["SCG Failure Type"])?.let {
                    scgFailedAt = at
                    scgCell = null
                    nrdc = false
                }
            }
        }

        /** PCell timing advance in network units: steps of 16 T_s at 15 kHz, half that at 30 kHz … */
        fun advance(scsKhz: Int?): Int? = advance[0]?.let { (it * ((scsKhz ?: 15) / 15) / 16).toInt() }?.takeIf { it in 0..4095 }

        /** Headroom of a UL carrier reported within the last seconds before [now], dB. */
        fun headroom(carrier: Int, now: Long): Int? = headroom[carrier]?.takeIf { now - it.second <= HEADROOM_FRESH_MS }?.first

        companion object {
            /** Events handled by [on]. */
            val CODES = listOf(NR_RRC_STATE, NR_TIMING, NR_MAC_TA, NR_HEADROOM, NR_DRX, NR_SERVING_EVENT, NR_SCG_FAILURE, LTE_RRC_STATE)
            private const val HEADROOM_FRESH_MS = 5_000L
            private const val IDLE = "IDLE"
            private const val CONNECTED = "CONNECTED"

            /**
             * Modem RRC states 1–13: camped on any cell, camped, connecting, connected, releasing, moving out, moving
             * in, inactive, SCG added or suspended (9, 10 EN-DC's beside LTE; 11, 12 NR-DC's), connecting out of
             * inactive.
             */
            private val RRC_STATES = mapOf(
                1 to IDLE, 2 to IDLE, 3 to "CONNECTING", 4 to CONNECTED, 5 to IDLE, 6 to CONNECTED, 7 to CONNECTED, 8 to "INACTIVE",
                9 to CONNECTED, 10 to CONNECTED, 11 to CONNECTED, 12 to CONNECTED, 13 to "CONNECTING",
            )
            private const val NRDC_ADDED = 11
            private const val NRDC_SUSPENDED = 12

            /**
             * LTE's: 0 no state, 1 camped with limited service, 2 camped, 3–5 a connection set up, up, being released,
             * 6 leaving for another technology (the state before it stays), 7 coming from one.
             */
            private val LTE_RRC_STATES = mapOf(1 to "Idle Not Camped", 2 to "Idle Camped", 3 to "Connecting", 4 to "Connected", 5 to "Closing", 7 to "IRAT To LTE Started")
            private const val LTE_LEAVING = 6
        }
    }

    /** Max age of a record that still counts as current. */
    private const val FRESH_MS = 2_000L

    /** Neighbours are measured only occasionally (in idle, once per paging cycle or less often). */
    private const val NEIGHBOUR_FRESH_MS = 10_000L

    /** Beams of a channel (or serving cell) are taken from the last second before its latest measurement. */
    private const val BEAMS_MS = 1_000L

    /** The configuration is sent only on change. */
    private const val CONFIG_FRESH_MS = 600_000L

    /**
     * Minimum hold of an SCell after its last measurement ([measuring]). A deactivated SCell is measured every 0.8 s
     * instead of 0.1 s (LTE B3 on a Dimensity 8400); 1 s covers that gap without a flicker. LTE, whose CA records say
     * which SCells are deactivated, uses 0.5 s.
     */
    private const val HOLD_MIN_MS = 1_000L

    /** A cell's records closer together than this belong to one measurement. */
    private const val ONE_MEASURING_MS = 30L

    /** How far back a cell's measurements are used to find its rhythm. */
    private const val RHYTHM_MS = 10_000L

    /**
     * Whether a cell with record ages [ages] (ms, any order) is still measured: its newest is younger than twice the
     * gap between its last two (records within ONE_MEASURING_MS count as one), clamped to [least]..[most]; a cell
     * measured once must be younger than [most]. A connected Dimensity 8400 measures its carriers every 0.1–0.4 s, so a
     * released one drops within about a second; an idle cell, measured once per paging cycle (1.1–1.7 s seen), holds
     * from one measurement to the next.
     */
    internal fun measuring(ages: List<Long>, least: Long = HOLD_MIN_MS, most: Long = FRESH_MS): Boolean {
        val newest = ages.minOrNull() ?: return false
        val before = ages.filter { it - newest >= ONE_MEASURING_MS }.minOrNull()
        val hold = if (before == null) most else (2 * (before - newest)).coerceIn(least, most)
        return newest <= hold
    }

    /**
     * When each serving cell (every NR one, LTE SCells) was measured, kept across rounds ([on] with each round's
     * records and time). The helper keeps only the last 16 records per logcode, so beside a PCell measured every 0.1 s
     * an SCell's older records are pushed out within 1.5 s, and its rhythm with them: a released B1 SCell (Dimensity
     * 8400) then reappeared for a second as a cell measured once. [of] builds one from records alone (tests).
     */
    class Measurings {
        /** A serving cell: logcode (NR or LTE serving measurement), carrier index (-1 if unknown), channel, PCI. */
        data class Cell(val code: Int, val carrier: Int, val channel: Long, val pci: Int)

        private val times = HashMap<Cell, MutableList<Long>>()
        private var now = 0L

        /** Since when the LTE PCell is measured without a FRESH_MS gap, and when last (ms; Long.MIN_VALUE: never). */
        private var lteSince = Long.MIN_VALUE
        private var lteLast = Long.MIN_VALUE

        /** Takes a round's [records] at [now], ms. */
        fun on(records: List<Record>, now: Long) {
            this.now = now
            for (at in records.filter { it.code == LTE_SERVING && it.ageMs <= RHYTHM_MS && MtkLte.serving(it.body)?.carrier == 0 }.map { now - it.ageMs }.sorted()) {
                if (lteLast != Long.MIN_VALUE && at <= lteLast) continue
                if (lteLast == Long.MIN_VALUE || at - lteLast > FRESH_MS) lteSince = at
                lteLast = at
            }
            for (r in records) {
                if (r.ageMs > RHYTHM_MS) continue
                val cell = when (r.code) {
                    SERVING -> serving(r.body)?.let { s -> Cell(SERVING, s.carrier ?: -1, s.arfcn, s.pci) }
                    LTE_SERVING -> MtkLte.serving(r.body)?.takeIf { it.carrier > 0 }?.let { Cell(LTE_SERVING, it.carrier, it.earfcn, it.pci) }
                    else -> null
                } ?: continue
                val at = now - r.ageMs
                val list = times.getOrPut(cell) { ArrayList() }
                // A record seen again in a later round is the same measurement.
                if (list.none { abs(it - at) < ONE_MEASURING_MS }) list += at
            }
            for (list in times.values) {
                list.removeAll { now - it > RHYTHM_MS }
                list.sortDescending()
                while (list.size > KEPT) list.removeAt(list.lastIndex)
            }
            times.values.removeAll { it.isEmpty() }
        }

        /**
         * SCells of [code] measured recently but no longer ([measuring], at least [least]), except those [except]
         * matches. PCells are excluded: an idle one is measured once per paging cycle, and a whole RAT would come and
         * go with it.
         */
        fun stopped(code: Int, least: Long = HOLD_MIN_MS, except: (Cell) -> Boolean = { false }): Set<Cell> =
            times.filter { (cell, at) -> cell.code == code && cell.carrier > 0 && !except(cell) && !measuring(at.map { now - it }, least) }.keys

        /** Cells of [code] currently measured, by their rhythm ([measuring], at least [least]). */
        fun current(code: Int, least: Long = HOLD_MIN_MS): Set<Cell> =
            times.filter { (cell, at) -> cell.code == code && measuring(at.map { now - it }, least) }.keys

        /**
         * The NR leg beside LTE: NR serving cells measured now ([measuring], held at least 1 s: while the SCG is
         * reconfigured its PCell is measured every 0.8 s instead of 0.4 s), not before the LTE PCell's measuring began
         * (SA cells measured up to the move to LTE linger a second by their rhythm and are no leg), and after [ended],
         * when signalling last ended the leg (ms; null: never).
         */
        fun leg(ended: Long? = null): Set<Cell> {
            val active = times.filter { (cell, at) ->
                cell.code == SERVING && at.first() >= lteSince && (ended == null || at.first() > ended) && measuring(at.map { now - it })
            }
            // One cell per carrier index: right after a PSCell or SCell change, the old cell lingers in its hold window
            // beside the new one.
            return active.entries.groupBy { it.key.carrier }.flatMapTo(LinkedHashSet()) { (carrier, entries) ->
                if (carrier < 0) entries.map { it.key } else listOf(entries.maxBy { it.value.first() }.key)
            }
        }

        companion object {
            /** Measurements kept per cell to find its rhythm. */
            private const val KEPT = 4

            /** Measurings from [records] alone, at their ages before [now]. */
            fun of(records: List<Record>, now: Long = 0) = Measurings().apply { on(records, now) }
        }
    }

    /**
     * NR carriers of [records] (any order) as the Qualcomm helper's JSON {"carriers":[],"nr":[…]}: one per L1 carrier
     * index, PCell (index 0) first; null without any. An SCell no longer measured ([measured], [measuring]) is dropped
     * along with anything else of the last seconds under its index, as RRC released it.
     */
    fun statistics(records: List<Record>, measured: Measurings = Measurings.of(records)): JSONObject? {
        val fresh = records.filter { it.ageMs <= FRESH_MS }.sortedByDescending { it.ageMs }
        // SCells no longer measured, by index and cell.
        val stopped = measured.stopped(SERVING).map { it.carrier to (it.pci to it.channel) }.toSet()
        // Freshest of each kind per carrier: sorted oldest first, so later records replace earlier ones.
        val cells = HashMap<Int, Dci>()
        val pdsch = HashMap<Int, Pdsch>()
        val csi = HashMap<Int, Csi>()
        val ul = HashMap<Int, Ul>()
        val serving = LinkedHashMap<Pair<Int, Long>, Serving>()
        val puschPower = powers(fresh, NR_PUSCH, listOf("Transmitted Power", "Power Sum", "Power"))
        val puschStats = HashMap<Int, PuschStats>()
        val pucch = powers(fresh, NR_PUCCH, listOf("Transmitted Power", "Power"))
        val srs = powers(fresh, NR_SRS, listOf("SRS real power", "SRS TX pwer"))
        val ssb = HashMap<Int, Antennas>()
        val trs = HashMap<Int, Antennas>()
        var csiRs: CsiRs? = null
        val syncBeams = HashMap<Int, SyncBeam>()
        val periods = HashMap<Pair<Int, Int>, Record>()
        val seconds = HashMap<Pair<Int, Int>, Double>()
        val down = HashMap<Int, ArrayList<Grant>>()
        val up = HashMap<Int, ArrayList<Grant>>()
        val named = HashMap<Int, Int>()
        val settings = LinkedHashMap<Pair<Int, Long>, Config>()
        for (r in records.filter { it.code == NR_CONFIG && it.ageMs <= CONFIG_FRESH_MS }.sortedByDescending { it.ageMs }) {
            for (c in configs(r.body)) settings[c.pci to c.arfcn] = c
        }
        for (r in fresh) when (r.code) {
            NR_SSB_RX -> antennas(r.code, r.body)?.let { ssb[it.carrier] = it }
            NR_TRS_RX -> antennas(r.code, r.body)?.let { trs[it.carrier] = it }
            NR_CSIRS -> csiRs(r.body)?.let { csiRs = it }
            NR_SYNC_BEAM -> syncBeam(r.body)?.let { syncBeams[it.carrier] = it }
            NR_DCI -> grants(r.body)?.let { g ->
                g.pci?.let { named[g.carrier] = it }
                down.getOrPut(g.carrier) { ArrayList() } += g.down
                up.getOrPut(g.carrier) { ArrayList() } += g.up
            }
            DCI -> dci(r.body)?.let { cells[it.carrier] = it }
            PDSCH -> pdsch(r.body)?.let { pdsch[it.carrier] = it; period(r, it.carrier, periods, seconds) }
            CSI -> csi(r.body).forEach { one ->
                val prev = csi[one.carrier]
                csi[one.carrier] = Csi(one.carrier, one.cqi ?: prev?.cqi, one.rank ?: prev?.rank)
            }
            UL -> ul(r.body)?.let { ul[it.carrier] = it; period(r, it.carrier, periods, seconds) }
            NR_PUSCH_STATS -> puschStats(r.body)?.let { puschStats[it.carrier] = it }
            SERVING -> serving(r.body)?.takeIf { s -> s.carrier == null || (s.carrier to (s.pci to s.arfcn)) !in stopped }?.let { serving[it.pci to it.arfcn] = it }
        }
        // An index now measured on another cell stays (SCell replaced); recent DCIs and rates alone don't keep one.
        val gone = stopped.map { it.first }.toSet() - serving.values.mapNotNull { it.carrier }.toSet()
        val indexes = (cells.keys + named.keys + pdsch.keys + csi.keys + ul.keys + serving.values.mapNotNull { it.carrier }).toSortedSet().apply { removeAll(gone) }
        if (indexes.isEmpty() && serving.isEmpty()) return null
        if (indexes.isEmpty()) indexes += 0
        val nr = JSONArray()
        for (index in indexes) {
            val cell = cells[index]
            // The cell, in order: as the DCIs name it (DCI Info, else DCI Stats); the measurement for this carrier
            // index; the only cell measured.
            val ps = puschStats[index]
            val pciNamed = named[index] ?: cell?.pci ?: ps?.pci
            val measured = pciNamed?.let { p -> serving[p to (cell?.arfcn ?: ps?.arfcn ?: -1L)] ?: serving.values.firstOrNull { it.pci == p && it.carrier == index } ?: serving.values.firstOrNull { it.pci == p } }
                ?: serving.values.firstOrNull { it.carrier == index }?.takeIf { pciNamed == null }
                ?: serving.values.singleOrNull()?.takeIf { index == 0 && pciNamed == null }
            val set = settings.values.lastOrNull { c -> if (pciNamed != null) c.pci == pciNamed && (measured == null || c.arfcn == measured.arfcn) else measured?.let { c.pci == it.pci && c.arfcn == it.arfcn } ?: false }
            val pci = pciNamed ?: measured?.pci ?: continue
            val arfcn = measured?.arfcn ?: cell?.arfcn ?: set?.arfcn ?: ps?.arfcn ?: continue
            val o = JSONObject().put("cc", index).put("pcell", index == 0).put("pci", pci).put("arfcn", arfcn)
            (measured?.band ?: set?.band ?: ps?.band)?.let { o.put("band", it) }
            (set?.scsKhz ?: measured?.scsKhz)?.let { o.put("scs", it) }
            set?.bandwidthMhz?.let { o.put("bw", it) }
            set?.maxLayers?.let { o.put("max_layers", it) }
            set?.bwp?.let { o.put("bwp", it) }
            val sb = syncBeams[index]
            (measured?.rsrp ?: sb?.rsrp)?.let { o.put("rsrp", it) }
            measured?.rsrq?.let { o.put("rsrq", it) }
            (measured?.sinr ?: sb?.snr)?.let { o.put("sinr", it) }
            measured?.ssb?.let { o.put("ssb", it) }
            // The serving measurement has two receive chains; the SSB measurement has all four.
            val heardBy = ssb[index]?.takeIf { it.pci == pci && it.rsrp.any { v -> v != null } }
            (heardBy?.rsrp ?: measured?.rsrpRx)?.takeIf { l -> l.any { it != null } }?.let { l ->
                o.put("rsrp_rx", list(l))
                if (heardBy != null) o.put("rx", l.count { it != null })
            }
            (heardBy?.sinr ?: measured?.sinrRx)?.takeIf { l -> l.any { it != null } }?.let { o.put("sinr_rx", list(it)) }
            trs[index]?.takeIf { it.pci == pci }?.let { t ->
                t.sinr.filterNotNull().maxOrNull()?.let { o.put("csinr", it) }
                if (t.sinr.any { it != null }) o.put("csinr_rx", list(t.sinr))
                t.rsrpMean?.let { o.put("csi_rsrp", it) }
            }
            if (index == 0) csiRs?.let { c ->
                if (!o.has("csi_rsrp")) c.rsrp?.let { o.put("csi_rsrp", it) }
                if (!o.has("csinr")) c.sinr?.let { o.put("csinr", it) }
            }
            set?.dlMiddle?.let { o.put("dl_arfcn", it) }
            set?.ulMiddle?.let { o.put("ul_arfcn", it) }
            csi[index]?.cqi?.let { o.put("cqi", it) }
            csi[index]?.rank?.let { o.put("ri", it) }
            val phy = pdsch[index]
            // "mbps" counts passed blocks (as the MAC does), "mbps_sched" every scheduled block (as the PHY).
            phy?.mbps?.let { o.put("mbps", it).put("mbps_sched", phy.sentMbps ?: it).put("tb", phy.blocks ?: 1) }
            phy?.bler?.takeIf { phy.blocks != 0 }?.let { o.put("bler", it) }
            (phy?.blocks?.let { it / (seconds[PDSCH to index] ?: 1.0) } ?: cell?.grants?.toDouble())?.let { o.put("dl_gr", it) }
            val granted = down[index].orEmpty()
            if (granted.isNotEmpty()) {
                o.put("rbs", granted.map { it.rbs }.average()).put("mcs", granted.map { it.mcs }.average()).put("layers", granted.map { it.layers }.average())
                most(granted, MODULATIONS)?.let { o.put("mod", it) }
                o.put("mods", counts(granted, MODULATIONS.size))
            } else {
                (cell?.rbs ?: phy?.rbs)?.let { o.put("rbs", it) }
                (cell?.mcs ?: phy?.mcs)?.let { o.put("mcs", it) }
                cell?.layers?.let { o.put("layers", it) }
                cell?.modulation?.let { o.put("mod", it) }
            }
            val sentUp = ul[index]
            sentUp?.sentMbps?.let { o.put("ul_mbps", it) }
            sentUp?.bler?.takeIf { sentUp.blocks != 0 }?.let { o.put("ul_bler", it) }
            (sentUp?.blocks?.let { it / (seconds[UL to index] ?: 1.0) } ?: cell?.ulGrants?.toDouble())?.let { o.put("ul_gr", it) }
            val sent = up[index].orEmpty()
            if (sent.isNotEmpty()) {
                o.put("ul_rbs", sent.map { it.rbs }.average()).put("ul_mcs", sent.map { it.mcs }.average()).put("ul_layers", sent.map { it.layers }.average())
                most(sent, UP_MODULATIONS)?.let { o.put("ul_mod", it) }
                o.put("ul_mods", counts(sent, UP_MODULATIONS.size))
            } else {
                cell?.ulRbs?.let { o.put("ul_rbs", it) }
                cell?.ulMcs?.let { o.put("ul_mcs", it) }
                cell?.ulLayers?.let { o.put("ul_layers", it) }
                cell?.ulModulation?.let { o.put("ul_mod", it) }
            }
            pucch[index]?.let { o.put("ul_pucch", it) }
            srs[index]?.let { o.put("ul_srs", it) }
            (puschPower[index] ?: ps?.power)?.let { o.put("ul_pwr", it) }
            // UL mode: SISO if the network configured one layer, else SMSL or SMDL by the layers used.
            val layersUp = o.optDouble("ul_layers", 0.0)
            if (layersUp > 0) set?.ulMaxLayers?.let { most -> o.put("ul_tx_mode", if (most < 2) "SISO" else if (layersUp < 1.5) "SMSL" else "SMDL") }
            nr.put(o)
        }
        if (nr.length() == 0) return null
        val out = JSONObject().put("carriers", JSONArray()).put("nr", nr)
        layers(records)?.let { out.put("layers", JSONObject().put("nr", it)) }
        beams(records, stopped)?.let { out.put("nr_nb", it) }
        return out
    }

    /**
     * NR beams heard beside the serving ones, as the Qualcomm helper's "nr_nb" (a row per channel, PCI and SSB index,
     * strongest first); null without any. Like Qualcomm's (QcRaw.nrNeighbourCells): every beam in each channel's
     * neighbour measurements of its last [BEAMS_MS] and the serving cells' other beams of their own last [BEAMS_MS],
     * each at its last measurement, serving beams excluded; also beside an LTE cell when no NR cell serves. [stopped]
     * lists released SCells (index, cell), whose beams are no longer reported as their own.
     */
    fun beams(records: List<Record>, stopped: Set<Pair<Int, Pair<Int, Long>>> = emptySet()): JSONArray? {
        // A connected Dimensity 8400 logs neighbours every 50 ms: up to 16 beams, a few changing each time.
        val measurings = records.filter { it.code == NR_NEIGHBOUR && it.ageMs <= NEIGHBOUR_FRESH_MS }.sortedByDescending { it.ageMs }.map { it to neighbours(it.body) }
        val lastHeard = HashMap<Long, Long>()
        for ((r, cells) in measurings) for (n in cells) lastHeard.merge(n.arfcn, r.ageMs, ::minOf)
        val heard = LinkedHashMap<Triple<Long, Int, Int?>, Neighbour>()
        for ((r, cells) in measurings) for (n in cells) if (r.ageMs <= lastHeard.getValue(n.arfcn) + BEAMS_MS) heard[Triple(n.arfcn, n.pci, n.ssb)] = n
        val served = records.filter { it.code == SERVING && it.ageMs <= FRESH_MS }.sortedByDescending { it.ageMs }
            .mapNotNull { r -> serving(r.body)?.takeIf { s -> s.carrier == null || (s.carrier to (s.pci to s.arfcn)) !in stopped }?.let { r to it } }
        val servingBeam = HashSet<Triple<Long, Int, Int?>>()
        for ((r, cell) in served) {
            val newest = served.filter { it.second.pci == cell.pci && it.second.arfcn == cell.arfcn }.minOf { it.first.ageMs }
            if (r.ageMs <= newest + BEAMS_MS) for (n in cell.others) heard[Triple(n.arfcn, n.pci, n.ssb)] = n
            if (r.ageMs == newest) cell.ssb?.let { servingBeam += Triple(cell.arfcn, cell.pci, it) }
        }
        // A beamless entry (255, sometimes beside its own beam, same levels) only if no beam of that cell is heard.
        val beamed = heard.keys.filter { it.third != null }.mapTo(HashSet()) { it.first to it.second }
        val beside = heard.filterKeys { it !in servingBeam && (it.third != null || (it.first to it.second) !in beamed) }.values.sortedByDescending { it.rsrp }
        if (beside.isEmpty()) return null
        return JSONArray(beside.map { JSONArray(listOf(it.arfcn, it.pci, it.ssb ?: JSONObject.NULL, it.rsrp, it.rsrq) + listOfNotNull(it.sinr)) })
    }
}
