package com.efira.app.modem.mtk

import com.efira.app.modem.mtk.MtkIcdLayouts.LTE_CA
import com.efira.app.modem.mtk.MtkIcdLayouts.LTE_CONFIG
import com.efira.app.modem.mtk.MtkIcdLayouts.LTE_CSF
import com.efira.app.modem.mtk.MtkIcdLayouts.LTE_CSF_PUSCH
import com.efira.app.modem.mtk.MtkIcdLayouts.LTE_DCI
import com.efira.app.modem.mtk.MtkIcdLayouts.LTE_IP_DL
import com.efira.app.modem.mtk.MtkIcdLayouts.LTE_IP_UL
import com.efira.app.modem.mtk.MtkIcdLayouts.LTE_MAC_DL
import com.efira.app.modem.mtk.MtkIcdLayouts.LTE_MAC_UL
import com.efira.app.modem.mtk.MtkIcdLayouts.LTE_NEIGHBOUR
import com.efira.app.modem.mtk.MtkIcdLayouts.LTE_PBCH
import com.efira.app.modem.mtk.MtkIcdLayouts.LTE_PDCP_DL
import com.efira.app.modem.mtk.MtkIcdLayouts.LTE_PDSCH
import com.efira.app.modem.mtk.MtkIcdLayouts.LTE_PUCCH
import com.efira.app.modem.mtk.MtkIcdLayouts.LTE_PUSCH
import com.efira.app.modem.mtk.MtkIcdLayouts.LTE_RLC_DL
import com.efira.app.modem.mtk.MtkIcdLayouts.LTE_RLC_UL
import com.efira.app.modem.mtk.MtkIcdLayouts.LTE_RX
import com.efira.app.modem.mtk.MtkIcdLayouts.LTE_SERVING
import com.efira.app.modem.mtk.MtkIcdLayouts.LTE_SERVING_INFO
import com.efira.app.modem.mtk.MtkIcdLayouts.LTE_SIB_READ
import com.efira.app.modem.mtk.MtkIcdLayouts.LTE_TB0
import com.efira.app.modem.mtk.MtkIcdLayouts.LTE_TB1
import com.efira.app.modem.mtk.MtkIcdLayouts.LTE_UL
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.roundToInt

/**
 * LTE carriers of a MediaTek modem (Dimensity, beside [MtkNr]) from its physical-layer ICD records, as the Qualcomm
 * helper's JSON. Carriers are keyed by the index the records share (PCC 0, SCC1 1…). Sources:
 * - "EL1 Serving Cell Measurement": the cell and its levels;
 * - "EL1 MIMO PDSCH Throughput TB0 / TB1": rate and BLER per codeword; "EL1 UL Throughput": the uplink's;
 * - "EL1 PUCCH CSF", "EL1 PUSCH CSF": reported CQI and rank, the former's PMI; "EL1 Physical Configuration":
 *   transmission mode;
 * - "EL1 PDSCH Decoding Results": RBs, layers, MCS and modulation per block; "EL1 DCI Info": uplink grants;
 * - "EL1 PUSCH Report", "EL1 PUCCH Power Control": uplink transmissions and their power;
 * - "ERRC CA Config Info": SCells and which are active; "EL2 …": per-layer rates;
 * - "EL1 PBCH Decoding Results": the cell's transmit antennas;
 * - "EL1 Measurement MIMO Rx Avg Information": all four receive chains (the serving measurement has two).
 *
 * Units: levels and powers in whole dBm/dB, rates in bit/s, BLER in percent; bandwidth, carrier, rank and modulation
 * are enums. Out-of-range values are dropped. Checked on a Dimensity 8400 log (vodafone.de LTE), except DCI and PDSCH
 * blocks. Under load the L1 downlink rates miss blocks; the MAC's count then replaces them ([undercounted]), split by
 * decoded block sizes ([shared]).
 */
object MtkLte {
    val CODES = listOf(
        LTE_SERVING, LTE_NEIGHBOUR, LTE_UL, LTE_TB0, LTE_TB1, LTE_CSF, LTE_CSF_PUSCH, LTE_CONFIG, LTE_PDSCH, LTE_DCI, LTE_PUSCH, LTE_PUCCH, LTE_CA,
        LTE_MAC_DL, LTE_MAC_UL, LTE_RLC_DL, LTE_RLC_UL, LTE_PDCP_DL, LTE_IP_DL, LTE_IP_UL, LTE_PBCH, LTE_RX, LTE_SERVING_INFO, LTE_SIB_READ,
    )

    private val MODULATIONS = listOf("QPSK", "16QAM", "64QAM", "256QAM")

    private val BANDWIDTHS = listOf(1.4, 3.0, 5.0, 10.0, 15.0, 20.0)

    class Cell(
        val carrier: Int, val pci: Int, val earfcn: Long, val band: Int?, val bandwidthMhz: Double?, val rsrp: Double?, val rsrq: Double?,
        val sinr: Double?, val rsrpRx: List<Double>, val rsrqRx: List<Double>, val sinrRx: List<Double>, val rssi: Double? = null,
    )

    private fun level(record: Map<String, Long>?, name: String, range: IntRange): Double? = record?.get(name)?.toInt()?.takeIf { it in range }?.toDouble()

    /**
     * The serving cell measurement's filtered SINR reads 40 dB on every antenna when the modem doesn't compute it: for
     * a deactivated SCell or an idle PCell. Computed ones reached 28 dB in Dimensity 8400 logs. The record's raw
     * samples (version 8 and later) hold the real SINR; their mean is typically 2 dB off the filtered one.
     */
    const val NO_SINR = 40
    private val SINR_RANGE = -20 until NO_SINR
    private val SAMPLES = listOf("S1", "S2")

    fun serving(body: ByteArray): Cell? {
        val r = MtkNr.read(LTE_SERVING, body) ?: return null
        val pci = r.once["PCI"]?.toInt()?.takeIf { it in 0..503 } ?: return null
        val earfcn = r.once["EARFCN"]?.takeIf { it in 0..70_655 } ?: return null
        // Occasions are oldest first; take the last one with a level.
        val at = r.signedRecords.indices.lastOrNull { level(r.signedRecords[it], "RSRP", -150..-20) != null }
        val last = at?.let { r.signedRecords[it] }
        val raw = at?.let { r.records[it] }
        fun pair(name: String, level: (String) -> Double?) = listOf("$name RX0", "$name RX1").map(level).takeIf { l -> l.all { it != null } }?.filterNotNull().orEmpty()
        fun chains(name: String, range: IntRange) = pair(name) { level(last, it, range) }
        // A sample not taken is all ones: no RSRP in range.
        fun sinr(name: String): Double? = level(last, name, SINR_RANGE)
            ?: SAMPLES.filter { level(last, "$it RSRP", -150..-20) != null }.mapNotNull { level(last, "$it $name", SINR_RANGE) }
                .takeIf { it.isNotEmpty() }?.average()?.roundToInt()?.toDouble()
        return Cell(
            carrier = r.once["Carrier type"]?.toInt() ?: 0, pci = pci, earfcn = earfcn,
            band = raw?.get("BAND")?.toInt()?.takeIf { it in 1..255 }, bandwidthMhz = raw?.get("Dl Bandwidth")?.toInt()?.let(BANDWIDTHS::getOrNull),
            rsrp = level(last, "RSRP", -150..-20), rsrq = level(last, "RSRQ", -30..0), sinr = sinr("SINR"),
            rsrpRx = chains("RSRP", -150..-20), rsrqRx = chains("RSRQ", -30..0), sinrRx = pair("SINR", ::sinr),
            rssi = level(last, "RSSI", -140..-10),
        )
    }

    /** RSSI per carrier index (dBm) from the freshest serving cell measurement. */
    fun rssi(records: List<MtkNr.Record>): Map<Int, Double> {
        val out = HashMap<Int, Double>()
        for (r in records.filter { it.code == LTE_SERVING && it.ageMs <= FRESH_MS }.sortedByDescending { it.ageMs }) serving(r.body)?.let { c -> c.rssi?.let { out[c.carrier] = it } }
        return out
    }

    /**
     * Serving cell identity from "ERRC Serving Cell Info", sent by RRC on change: network, tracking area and cell ID
     * (the PCell's; an SCell's are all ones). [earfcn] is null when the modem reports no cell (all fields all ones):
     * camping ended. MCC and MNC are numbers (262 and 2 with two digits: "262", "02"); DL bandwidth is in 100 kHz
     * (100 = 10 MHz). Checked on a Dimensity 8400 (version 9, vodafone.de and Telekom.de).
     */
    class Identity(
        val index: Int, val earfcn: Long?, val pci: Int?, val mcc: String?, val mnc: String?, val tac: Int?, val cellId: Long?, val band: Int?,
        val bandwidthKhz: Int?,
    )

    fun identity(body: ByteArray): Identity? {
        val r = MtkNr.read(LTE_SERVING_INFO, body) ?: return null
        val index = r.once["ServIndex"]?.toInt() ?: return null
        val earfcn = r.once["Serv Earfcn"]?.takeIf { it in 0..262_143 }
        val digits = r.once["NUM of MNC Digits"]?.toInt()?.takeIf { it == 2 || it == 3 }
        return Identity(
            index = index, earfcn = earfcn, pci = r.once["PCI"]?.toInt()?.takeIf { it in 0..503 },
            mcc = r.once["MCC"]?.takeIf { it in 1..999 }?.let { "%03d".format(it) },
            mnc = r.once["MNC"]?.takeIf { digits != null && it in 0..999 }?.let { "%0${digits}d".format(it) },
            tac = r.once["Tracking Area Code"]?.toInt()?.takeIf { it in 0..0xFFFE },
            cellId = r.once["Cell ID"]?.takeIf { it in 0..0x0FFF_FFFF },
            band = r.once["Freq Band Indicator"]?.toInt()?.takeIf { it in 1..255 },
            bandwidthKhz = r.once["DL Bandwidth"]?.toInt()?.takeIf { it in 14..200 }?.let { it * 100 },
        )
    }

    /**
     * The PCell identity last reported in [records] (by modem clock) with its modem time in ms, or [before] if newer.
     * "ERRC Serving Cell Info" comes once per change; the helper keeps the last 16, SCells' included. A "no cell"
     * report is skipped: a Dimensity 8400 sent one for half a second while its L1 kept measuring the same cell.
     */
    fun identityOf(records: List<MtkNr.Record>, before: Pair<Long, Identity>?): Pair<Long, Identity>? {
        var last = before
        for (r in records) {
            if (r.code != LTE_SERVING_INFO) continue
            val time = r.timeMs ?: continue
            val told = identity(r.body)?.takeIf { it.index == 0 && it.earfcn != null } ?: continue
            // A clock far behind the previous one means the modem restarted.
            if (last == null || time > last.first || last.first - time > CLOCK_BACK_MS) last = time to told
        }
        return last
    }

    private const val CLOCK_BACK_MS = 600_000L

    class Neighbour(val earfcn: Long, val pci: Int, val rsrp: Double, val rsrq: Double?, val sinr: Double?)

    fun neighbours(body: ByteArray): List<Neighbour> {
        val r = MtkNr.read(LTE_NEIGHBOUR, body) ?: return emptyList()
        val earfcn = r.once["EARFCN"]?.takeIf { it in 0..70_655 } ?: return emptyList()
        if ((r.once["occasions"] ?: 0L) == 0L) return emptyList()
        return r.records.indices.mapNotNull { k ->
            val pci = r.records[k]["PCI"]?.toInt()?.takeIf { it in 0..503 } ?: return@mapNotNull null
            val rsrp = level(r.signedRecords[k], "RSRP", -149..-20) ?: return@mapNotNull null
            Neighbour(earfcn, pci, rsrp, level(r.signedRecords[k], "RSRQ", -30..0), level(r.signedRecords[k], "SNR", SINR_RANGE))
        }
    }

    private class Rate(val mbps: Double?, val bler: Double?, val blocks: Int?)

    private fun rate(code: Int, body: ByteArray, word: Int): Pair<Int, Rate>? {
        val r = MtkNr.read(code, body) ?: return null
        return (r.once["Serving Cell Index"]?.toInt() ?: 0) to Rate(
            r.once["MIMO PDSCH Throughput$word"]?.let { it / 1e6 }?.takeIf { it < 10_000 },
            r.once["DL BLER$word"]?.takeIf { it <= 100 }?.toDouble(),
            r.once["DL TB Number$word"]?.toInt(),
        )
    }

    private class Csf(val cqi0: Int?, val cqi1: Int?, val rank: Int?, val pmi: Int?)

    /** Merges a record's reports per carrier. A PUCCH report carries either the rank or the CQI, as its type says. */
    private fun csf(code: Int, body: ByteArray, into: HashMap<Int, Csf>) {
        val r = MtkNr.read(code, body) ?: return
        for (one in r.records) {
            val carrier = one["Carrier Index"]?.toInt() ?: continue
            val before = into[carrier]
            val pucch = code == LTE_CSF
            val type = one["Reporting Type"]?.toInt()
            // Types 2, 4 (RI, RI & PMI) carry the rank; 0, 1, 3 the CQI; 1, 4, 5 the PMI (0 in the others).
            val hasRank = !pucch || type == 2 || type == 4
            val hasCqi = !pucch || type == 0 || type == 1 || type == 3
            val hasPmi = pucch && (type == 1 || type == 4 || type == 5)
            val word = if (pucch) "CQI Codeword" else "Wideband CQI Codeword"
            fun cqi(k: Int) = one["$word $k"]?.toInt()?.takeIf { hasCqi && it in 1..15 }
            into[carrier] = Csf(
                cqi(0) ?: before?.cqi0, if (hasCqi) cqi(1) else before?.cqi1,
                one["Rank Indicator"]?.toInt()?.takeIf { hasRank }?.plus(1) ?: before?.rank,
                one["Wideband PMI"]?.toInt()?.takeIf { hasPmi } ?: before?.pmi,
            )
        }
    }

    /**
     * A block from "EL1 PDSCH Decoding Results" addressed to the phone's RNTI: carrier, RBs, codeword MCS and
     * modulation, size in bits. The record gives bytes: 4 RBs at MCS 0 read 11, the 88 bits of TS 36.213, as the L1
     * rate counts them.
     */
    class Block(val carrier: Int, val rbs: Int, val word: Int, val mcs: Int, val modulation: Int?, val passed: Boolean, val bits: Long = 0)

    fun blocks(body: ByteArray): List<Block> = MtkNr.read(LTE_PDSCH, body)?.let(::blocks).orEmpty()

    /** Whether an allocation of that record is the phone's: C-RNTI and SPS C-RNTI only. */
    private fun mine(one: Map<String, Long>): Boolean = (one["RNTI Type"] ?: 0L) <= 1

    /**
     * Layers of each of the phone's allocations in that record (carrier → 1–4), from version 3; one goes with one
     * codeword, two to four with two.
     */
    private fun layered(r: MtkNr.Read): List<Pair<Int, Int>> = r.records.filter(::mine).mapNotNull { one ->
        one["DL Layer"]?.toInt()?.takeIf { it in 1..4 }?.let { (one["Carrier Index"]?.toInt() ?: 0) to it }
    }

    private fun blocks(r: MtkNr.Read): List<Block> {
        return r.records.indices.flatMap { k ->
            val one = r.records[k]
            if (!mine(one)) return@flatMap emptyList()
            val rbs = one["Number of RBs"]?.toInt()?.takeIf { it in 1..110 } ?: return@flatMap emptyList()
            r.parts.getOrNull(k).orEmpty().mapNotNull { b ->
                Block(one["Carrier Index"]?.toInt() ?: 0, rbs, b["Codeword Index"]?.toInt() ?: 0, b["MCS"]?.toInt()?.takeIf { it <= 28 } ?: return@mapNotNull null,
                    b["Modulation Scheme"]?.toInt(), b["CRC Result"] == 1L, (b["TB Size"] ?: 0L) * 8)
            }
        }
    }

    /** One "EL1 PUSCH Report" transmission: RBs, MCS, modulation, power, hopping, path loss (sets the power). */
    private class Sent(val rbs: Int, val mcs: Int?, val modulation: Int?, val power: Int?, val hopping: Int?, val pathloss: Int?)

    private fun sent(body: ByteArray): Pair<Int, List<Sent>>? {
        val r = MtkNr.read(LTE_PUSCH, body) ?: return null
        return (r.once["Carrier Index"]?.toInt() ?: 0) to r.records.indices.mapNotNull { k ->
            val one = r.records[k]
            Sent(
                one["Number of RBs"]?.toInt()?.takeIf { it in 1..110 } ?: return@mapNotNull null, one["IMCS"]?.toInt()?.takeIf { it in 0..28 },
                one["Modulation Order"]?.toInt(), r.signedRecords[k]["Power"]?.toInt()?.takeIf { it in -60..33 }, one["Frequency Hopping"]?.toInt(),
                one["Path Loss"]?.toInt()?.takeIf { it in 30..200 },
            )
        }
    }

    /** Per-antenna levels of a carrier. An unused antenna has no level; trailing unused ones are dropped. */
    private class Antennas(val rsrp: List<Double?>, val rsrq: List<Double?>, val sinr: List<Double?>)

    private fun antennas(body: ByteArray): Pair<Int, Antennas>? {
        val r = MtkNr.read(LTE_RX, body) ?: return null
        fun chains(name: String, range: IntRange) = (0..3).map { level(r.signedOnce, "DL $name RX$it", range) }
        // An unused antenna reads −145 dBm.
        val rsrp = chains("RSRP", -144..-20)
        val count = rsrp.indexOfLast { it != null } + 1
        if (count == 0) return null
        fun heard(levels: List<Double?>) = levels.take(count).mapIndexed { k, v -> v.takeIf { rsrp[k] != null } }
        return (r.once["Carrier type"]?.toInt() ?: 0) to Antennas(rsrp.take(count), heard(chains("RSRQ", -30..-1)), heard(chains("SINR", SINR_RANGE)))
    }

    /** Transmit antenna count per cell from its PBCH (PCI → 1, 2 or 4). */
    private fun sending(body: ByteArray): List<Pair<Int, Int>> = MtkNr.read(LTE_PBCH, body)?.records.orEmpty().mapNotNull { one ->
        val pci = one["Serving Cell ID"]?.toInt()?.takeIf { it in 0..503 && one["CRC Result"] == 1L } ?: return@mapNotNull null
        one["Transmit Antenna Config"]?.toInt()?.let(listOf(1, 2, 4)::getOrNull)?.let { pci to it }
    }

    /** MIB/SIB read summary from "ERRC SIB Read Info" (0x7104 v1–v3): cell, TX antennas and DL bandwidth. */
    class SibRead(val pci: Int, val earfcn: Long, val txAntennas: Int?, val bandwidthMhz: Double?)

    /** Decodes 0x7104 ("ERRC SIB Read Info"); null on read failure or malformed body. */
    fun sibRead(body: ByteArray): SibRead? {
        val o = MtkNr.read(LTE_SIB_READ, body)?.once ?: return null
        if (o["MIBSIB Read Result"] != 0L) return null
        val pci = o["Physical Cell ID"]?.toInt()?.takeIf { it in 0..503 } ?: return null
        val earfcn = o["Freq"]?.takeIf { it in 0..262_143 } ?: return null
        val tx = o["Antennas"]?.toInt()?.takeIf { it in listOf(1, 2, 4) }
        // 0x7104 Bandwidth enum is 1-based (1 = 1.4 MHz .. 6 = 20 MHz).
        val bw = o["Bandwidth"]?.toInt()?.takeIf { it in 1..BANDWIDTHS.size }?.let { BANDWIDTHS[it - 1] }
        return SibRead(pci, earfcn, tx, bw)
    }

    /** An SCell configured by the network ("ERRC CA Config Info"). */
    class SCell(val earfcn: Long, val pci: Int, val band: Int?, val bandwidthMhz: Double?, val active: Boolean)

    /** SCells of a record; empty when CA ended. */
    fun scells(body: ByteArray): List<SCell>? {
        val r = MtkNr.read(LTE_CA, body) ?: return null
        if (r.once["Enable"] == 0L) return emptyList()
        return r.records.mapNotNull { one ->
            SCell(
                one["Earfcn"]?.takeIf { it in 0..262_143 } ?: return@mapNotNull null, one["Physical Cell ID"]?.toInt()?.takeIf { it in 0..503 } ?: return@mapNotNull null,
                one["Freq Band Indicator"]?.toInt()?.takeIf { it in 1..255 }, one["DL Bandwidth"]?.toInt()?.let(BANDWIDTHS::getOrNull), one["DL State"] == 1L,
            )
        }
    }

    /** MAC, RLC and PDCP rates, DL and UL, where reported (IP stands in for PDCP: in UL always, in DL without EL2 PDCP). */
    private fun layers(records: List<MtkNr.Record>): JSONArray? {
        val rates = listOf(
            MtkNr.rate(records, LTE_MAC_DL, "EMAC Throughput DL"), MtkNr.rate(records, LTE_MAC_UL, "EMAC Throughput UL"),
            MtkNr.rate(records, LTE_RLC_DL, "DL RB Rcv Bits"), MtkNr.rate(records, LTE_RLC_UL, "UL RB Tx Bits"),
            MtkNr.rate(records, LTE_PDCP_DL, "PDCP Throughput DL") ?: MtkNr.rate(records, LTE_IP_DL, "IP Throughput DL"),
            MtkNr.rate(records, LTE_IP_UL, "IP Throughput UL"),
        )
        return if (rates.all { it == null }) null else JSONArray(rates.map { it ?: JSONObject.NULL })
    }

    private fun most(values: List<Int>): String? = values.groupingBy { it }.eachCount().maxByOrNull { it.value }?.key?.let(MODULATIONS::getOrNull)

    /** Window over which L1 downlink rates are compared with the MAC's ([undercounted]). */
    private const val WINDOW_MS = 5_000L

    /** MAC-to-L1 ratio over that window above which the L1 is taken to be missing blocks. */
    private const val UNDERCOUNT = 1.25

    /** Minimum MAC seconds in the window: a single one may be a second the L1 records don't cover. */
    private const val MIN_SECONDS = 3

    /**
     * Minimum block count: the L1 must count this many now for the MAC rate to replace it, and the decoding results
     * need this many passed blocks to split it by size.
     */
    private const val MIN_BLOCKS = 20

    /**
     * The MAC's current downlink rate when it should replace the carriers' current L1 rates ([now], their codeword
     * records); null when the L1 rates stand. Under load "EL1 MIMO PDSCH Throughput" counts only some blocks: on a
     * Dimensity 8400 (Telekom.de B3 + B3) a 239 Mbit/s speed test had "EMAC Throughput DL" at 200–270 Mbit/s
     * while the two carriers' records summed to 7–9. The MAC matched the speed test each time; the record after a burst
     * counts every block again. So if the MAC counted clearly more than the L1 over the last seconds, the carriers
     * share the MAC rate ([shared]), never below the L1's own (the larger right after a burst). When the L1 counts
     * right the two agree over a few seconds but not per second, as their seconds are offset. The IP rate is no
     * measure: with NSA it includes the NR leg. Uplink counts are correct.
     */
    private fun undercounted(records: List<MtkNr.Record>, now: List<Rate>): Double? {
        val mac = MtkNr.rate(records, LTE_MAC_DL, "EMAC Throughput DL") ?: return null
        val counted = now.sumOf { it.mbps ?: 0.0 }
        if (now.sumOf { it.blocks ?: 0 } < MIN_BLOCKS || counted <= 0 || mac <= counted) return null
        val window = records.filter { it.ageMs <= WINDOW_MS }
        // Average each carrier's codeword over its own seconds (a carrier may come or go meanwhile); the MAC likewise.
        val l1 = window.filter { it.code == LTE_TB0 || it.code == LTE_TB1 }.mapNotNull { r ->
            rate(r.code, r.body, if (r.code == LTE_TB0) 0 else 1)?.let { (carrier, rate) -> (r.code to carrier) to (rate.mbps ?: 0.0) }
        }.groupBy({ it.first }, { it.second }).values.sumOf { it.average() }
        val macs = window.filter { it.code == LTE_MAC_DL }
            .mapNotNull { r -> MtkNr.read(LTE_MAC_DL, r.body)?.once?.get("EMAC Throughput DL")?.let { it / 1e6 }?.takeIf { it in 0.0..20_000.0 } }
        if (macs.size < MIN_SECONDS) return null
        val told = macs.average()
        return if (told > 1 && told > l1 * UNDERCOUNT) mac else null
    }

    /**
     * Downlink rate per codeword of each of [carriers] (Mbit/s, null without a record): the L1's ([words]), or where it
     * missed blocks ([mac], from [undercounted]) a share of the MAC rate, never below the L1's own. Shares follow the
     * bits of passed blocks per codeword in the PDSCH decoding results ([blocks]), not the L1 rates: under load the L1
     * misses one carrier's blocks more than another's. On a Dimensity 8400 (Telekom.de B3 20 MHz + B3 10 MHz) the L1
     * gave the 10 MHz carrier 145 Mbit/s to the 20 MHz one's 102, while the decoding results had equally frequent
     * blocks, twice as large on the 20 MHz one. With too few blocks the L1 shares stand.
     */
    private fun shared(carriers: Set<Int>, words: List<Map<Int, Rate>>, blocks: Map<Int, List<Block>>, mac: Double?): Map<Int, List<Double?>> {
        val own = carriers.associateWith { c -> List(2) { w -> words[w][c]?.mbps } }
        if (mac == null) return own
        val passed = carriers.flatMap { c -> blocks[c].orEmpty() }.filter { it.passed && it.bits > 0 }
        val weights = if (passed.size >= MIN_BLOCKS) carriers.associateWith { c -> List(2) { w -> passed.filter { it.carrier == c && it.word == w }.sumOf { it.bits }.toDouble() } }
        else own.mapValues { (_, rates) -> rates.map { it ?: 0.0 } }
        val total = weights.values.sumOf { it.sum() }
        if (total <= 0) return own
        return carriers.associateWith { c ->
            List(2) { w ->
                val share = mac * weights.getValue(c)[w] / total
                val counted = own.getValue(c)[w]
                if (counted == null && share <= 0) null else maxOf(counted ?: 0.0, share)
            }
        }
    }

    private const val FRESH_MS = 2_000L

    /**
     * Minimum hold of an active SCell after its last measurement (MtkNr.measuring): it is measured every 0.1 s, so
     * 0.5 s is five missed.
     */
    private const val ACTIVE_HOLD_MIN_MS = 500L

    /** The configuration is sent only on change, neighbours only when measured. */
    private const val CONFIG_FRESH_MS = 600_000L
    private const val NEIGHBOUR_FRESH_MS = 10_000L

    /** Neighbours of a channel are taken from the last second before its latest measurement. */
    private const val CHANNEL_MS = 1_000L

    /**
     * Carriers of [records] as the Qualcomm helper's "carriers" and "lte_nb"; null without a measured PCell. An active
     * SCell no longer measured ([measured], [MtkNr.measuring]: every 0.1 s) is dropped, as RRC released it. One the
     * newest CA record lists as configured but inactive is measured about every 0.8 s and is held FRESH_MS after its
     * last one.
     */
    fun statistics(records: List<MtkNr.Record>, measured: MtkNr.Measurings = MtkNr.Measurings.of(records)): JSONObject? {
        val sorted = records.sortedByDescending { it.ageMs }
        val asleep = sorted.lastOrNull { it.code == LTE_CA && it.ageMs <= CONFIG_FRESH_MS }?.let { scells(it.body) }.orEmpty()
            .filter { !it.active }.map { it.earfcn to it.pci }.toSet()
        // SCells no longer measured ([measured]), by index and cell. The PCell is held FRESH_MS instead (idle measures
        // it every 0.6 s, and without it there are no carriers).
        val stopped = measured.stopped(LTE_SERVING, ACTIVE_HOLD_MIN_MS) { (it.channel to it.pci) in asleep }.map { it.carrier to (it.channel to it.pci) }.toSet()
        val cells = HashMap<Int, Cell>()
        val words = List(2) { HashMap<Int, Rate>() }
        val up = HashMap<Int, Pair<Double?, Double?>>()
        val reports = HashMap<Int, Csf>()
        val modes = HashMap<Pair<Int, Long>, Int>()
        val neighbours = LinkedHashMap<Pair<Long, Int>, Neighbour>()
        // Neighbours per channel from its last second of measuring (a Dimensity 8400 measures each every 0.2–1.5 s).
        val lastHeard = HashMap<Long, Long>()
        for (r in sorted) if (r.code == LTE_NEIGHBOUR && r.ageMs <= NEIGHBOUR_FRESH_MS) neighbours(r.body).firstOrNull()?.let { lastHeard.merge(it.earfcn, r.ageMs, ::minOf) }
        val blocks = HashMap<Int, ArrayList<Block>>()
        val allocated = HashMap<Int, ArrayList<Int>>()
        val pusch = HashMap<Int, ArrayList<Sent>>()
        val pucch = HashMap<Int, Int>()
        val granted = HashMap<Int, ArrayList<Int>>()
        // Chains per carrier index with the cell that index measured just before (channel, PCI): after a handover the
        // PCell keeps index 0, and a record from before it belongs to the old cell.
        val heardBy = HashMap<Int, Pair<Pair<Long, Int>?, Antennas>>()
        val measuring = HashMap<Int, Pair<Long, Int>>()
        val sentBy = HashMap<Int, Int>()
        val sibReads = HashMap<Pair<Int, Long>, SibRead>()
        var ca: List<SCell>? = null
        for (r in sorted) {
            val fresh = r.ageMs <= FRESH_MS
            when (r.code) {
                LTE_SERVING -> serving(r.body)?.let { c ->
                    measuring[c.carrier] = c.earfcn to c.pci
                    if (fresh && (c.carrier to (c.earfcn to c.pci)) !in stopped) cells[c.carrier] = c
                }
                LTE_TB0 -> if (fresh) rate(LTE_TB0, r.body, 0)?.let { words[0][it.first] = it.second }
                LTE_TB1 -> if (fresh) rate(LTE_TB1, r.body, 1)?.let { words[1][it.first] = it.second }
                LTE_UL -> if (fresh) MtkNr.read(LTE_UL, r.body)?.let { u ->
                    up[u.once["Serving Cell Index"]?.toInt() ?: 0] = u.once["UL throughput"]?.let { it / 1e6 }?.takeIf { it < 10_000 } to u.once["UL BLER"]?.takeIf { it <= 100 }?.toDouble()
                }
                LTE_CSF, LTE_CSF_PUSCH -> if (fresh) csf(r.code, r.body, reports)
                LTE_CONFIG -> if (r.ageMs <= CONFIG_FRESH_MS) MtkNr.read(LTE_CONFIG, r.body)?.let { c ->
                    val pci = c.once["Serving Cell ID"]?.toInt()
                    val earfcn = c.once["EARFCN"]
                    val mode = c.once["Transmission Mode"]?.toInt()?.takeIf { it in 1..10 }
                    if (pci != null && earfcn != null && mode != null) modes[pci to earfcn] = mode
                }
                LTE_PDSCH -> if (fresh) MtkNr.read(LTE_PDSCH, r.body)?.let { read ->
                    for (b in blocks(read)) blocks.getOrPut(b.carrier) { ArrayList() } += b
                    for ((carrier, count) in layered(read)) allocated.getOrPut(carrier) { ArrayList() } += count
                }
                LTE_PUSCH -> if (fresh) sent(r.body)?.let { (carrier, list) -> pusch.getOrPut(carrier) { ArrayList() } += list }
                LTE_PUCCH -> if (fresh) MtkNr.read(LTE_PUCCH, r.body)?.let { u ->
                    u.signedRecords.firstOrNull()?.get("Power")?.toInt()?.takeIf { it in -60..33 }?.let { pucch[u.once["Carrier Index"]?.toInt() ?: 0] = it }
                }
                LTE_DCI -> if (fresh) MtkNr.read(LTE_DCI, r.body)?.records?.forEach { d ->
                    if (d["UL UL Grant Valid"] == 1L) d["UL MCS IDX"]?.toInt()?.takeIf { it <= 28 }?.let { granted.getOrPut(d["Serving Cell Index"]?.toInt() ?: 0) { ArrayList() } += it }
                }
                LTE_CA -> if (r.ageMs <= CONFIG_FRESH_MS) scells(r.body)?.let { ca = it }
                LTE_RX -> if (fresh) antennas(r.body)?.let { (carrier, heard) -> heardBy[carrier] = measuring[carrier] to heard }
                LTE_PBCH -> if (r.ageMs <= CONFIG_FRESH_MS) sentBy += sending(r.body)
                LTE_SIB_READ -> if (r.ageMs <= CONFIG_FRESH_MS) sibRead(r.body)?.let { sibReads[it.pci to it.earfcn] = it }
                LTE_NEIGHBOUR -> if (r.ageMs <= NEIGHBOUR_FRESH_MS) for (n in neighbours(r.body)) {
                    if (r.ageMs <= (lastHeard[n.earfcn] ?: continue) + CHANNEL_MS) neighbours[n.earfcn to n.pci] = n
                }
            }
        }
        if (0 !in cells) return null
        val fourChains = sorted.any { it.code == LTE_RX }
        val counted = cells.keys.flatMap { listOfNotNull(words[0][it], words[1][it]) }
        val mac = undercounted(sorted, counted)
        val rates = shared(cells.keys, words, blocks, mac)
        val list = JSONArray()
        for (index in cells.keys.sorted()) {
            val cell = cells.getValue(index)
            // An SCell the modem only measures is not one of the carriers.
            val scell = ca?.firstOrNull { it.earfcn == cell.earfcn && it.pci == cell.pci }
            val o = JSONObject().put("slot", index).put("earfcn", cell.earfcn).put("pci", cell.pci).put("state", if (index > 0 && scell?.active == false) 1 else 2)
            // No record gives the PCell's band: derive it from the EARFCN.
            val sib = sibReads[cell.pci to cell.earfcn]
            (cell.band ?: scell?.band ?: com.efira.app.modem.qc.lteBandForEarfcn(cell.earfcn.toInt()))?.let { o.put("band", it) }
            (cell.bandwidthMhz ?: scell?.bandwidthMhz ?: sib?.bandwidthMhz)?.let { o.put("bw", it) }
            cell.rsrp?.let { o.put("rsrp", it) }
            cell.rsrq?.let { o.put("rsrq", it) }
            cell.sinr?.let { o.put("sinr", it) }
            (sentBy[cell.pci] ?: sib?.txAntennas)?.let { o.put("tx", it) }
            fun list(levels: List<Double?>) = JSONArray(levels.map { it ?: JSONObject.NULL })
            val heard = heardBy[index]?.takeIf { (of, _) -> of == null || of == (cell.earfcn to cell.pci) }?.second
            if (heard != null) {
                o.put("rx", heard.rsrp.count { it != null }).put("rsrp_rx", list(heard.rsrp))
                if (heard.rsrq.any { it != null }) o.put("rsrq_rx", list(heard.rsrq))
                if (heard.sinr.any { it != null }) o.put("sinr_rx", list(heard.sinr))
            } else {
                // The serving measurement has RX0 and RX1 only. A modem that sends the four-chain record leaves many of
                // them empty (an SCell's 250 of 407, Dimensity 8400): the count then stays the cell's last one, held as
                // link state, not 2.
                if (cell.rsrpRx.isNotEmpty() && !fourChains) o.put("rx", cell.rsrpRx.size)
                if (cell.rsrpRx.isNotEmpty()) o.put("rsrp_rx", JSONArray(cell.rsrpRx))
                if (cell.rsrqRx.isNotEmpty()) o.put("rsrq_rx", JSONArray(cell.rsrqRx))
                if (cell.sinrRx.isNotEmpty()) o.put("sinr_rx", JSONArray(cell.sinrRx))
            }
            val first = words[0][index]
            val second = words[1][index]
            val mine = rates.getValue(index)
            // Block count as the L1 counted; rates are MAC shares where the L1 missed blocks ([shared]).
            o.put("tb", listOfNotNull(first?.blocks, second?.blocks).sum()).put("mbps", mine.sumOf { it ?: 0.0 })
            // The modem's rate counts passed blocks only (on a Dimensity 8400 they summed to the MAC's, 254 vs 255 Mbit
            // over 7 s); the pages' scheduled rate counts every block.
            val sent = listOf(first, second).mapIndexed { w, word -> (mine[w] ?: 0.0) / (1 - (word?.bler ?: 0.0).coerceIn(0.0, 99.0) / 100) }
            if (mine.any { it != null }) o.put("mbps_sched", sent.sum()).put("mbps_cw", JSONArray(sent))
            (first?.bler ?: second?.bler)?.let { o.put("bler", it) }
            reports[index]?.let { c ->
                c.cqi0?.let { o.put("cqi0", it.toDouble()) }
                c.cqi1?.takeIf { (c.rank ?: 1) > 1 }?.let { o.put("cqi1", it.toDouble()) }
                c.rank?.let { o.put("rank", it).put("ri", it) }
                c.pmi?.let { o.put("pmi", it) }
            }
            allocated[index]?.let { list -> o.put("layers", list.average()).put("ranks", JSONArray((1..4).map { n -> list.count { it == n } })) }
            modes[cell.pci to cell.earfcn]?.let { o.put("tm", it) }
            blocks[index]?.takeIf { it.isNotEmpty() }?.let { list ->
                o.put("rbs", list.map { it.rbs }.average()).put("mcs", list.map { it.mcs }.average())
                val schemes = list.mapNotNull { it.modulation }
                most(schemes)?.let { o.put("mod", it) }
                if (schemes.isNotEmpty()) {
                    o.put("mods", JSONArray(MODULATIONS.indices.map { k -> schemes.count { it == k } } + 0))
                    // Per codeword (the second only where there were two).
                    o.put("mod_cw", JSONArray(List(2) { w -> most(list.filter { it.word == w }.mapNotNull { it.modulation }) ?: JSONObject.NULL }))
                    o.put("mcs_cw", JSONArray(List(2) { w -> list.filter { it.word == w }.takeIf { it.isNotEmpty() }?.map { it.mcs }?.average() ?: JSONObject.NULL }))
                }
            }
            pusch[index]?.takeIf { it.isNotEmpty() }?.let { list ->
                o.put("ul_rbs", list.map { it.rbs }.average())
                (granted[index]?.average() ?: list.mapNotNull { it.mcs }.takeIf { it.isNotEmpty() }?.average())?.let { o.put("ul_mcs", it) }
                val schemes = list.mapNotNull { it.modulation }
                most(schemes)?.let { o.put("ul_mod", it) }
                o.put("ul_mods", JSONArray(listOf(0) + MODULATIONS.indices.map { k -> schemes.count { it == k } }))
                list.lastOrNull { it.power != null }?.power?.let { o.put("ul_pwr", it.toDouble()) }
                list.lastOrNull()?.pathloss?.let { o.put("pathloss", it.toDouble()) }
                list.lastOrNull()?.hopping?.takeIf { it in 0..2 }?.let { o.put("ul_hop", if (it == 0) 0 else 1) }
            }
            pucch[index]?.let { o.put("ul_pucch", it.toDouble()) }
            up[index]?.let { (mbps, bler) ->
                mbps?.let { o.put("ul_mbps", it) }
                bler?.let { o.put("ul_bler", it) }
            }
            list.put(o)
        }
        val out = JSONObject().put("carriers", list)
        // Logged: carrier DL rates were raised to the MAC rate, by this factor over the L1 sum.
        if (mac != null) out.put("l1_raised", mac / counted.sumOf { it.mbps ?: 0.0 })
        layers(sorted)?.let { out.put("layers", JSONObject().put("lte", it)) }
        val served = cells.values.map { it.earfcn to it.pci }.toSet()
        val heard = neighbours.filterKeys { it !in served }.values.sortedByDescending { it.rsrp }
        if (heard.isNotEmpty()) {
            out.put("lte_nb", JSONArray(heard.map { JSONArray(listOf(it.earfcn, it.pci, it.rsrp, it.rsrq ?: JSONObject.NULL, it.sinr ?: JSONObject.NULL)) }))
        }
        return out
    }
}
