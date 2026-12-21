package com.efira.app.modem.mtk

import org.json.JSONArray
import org.json.JSONObject

/**
 * A MediaTek modem's engineering messages (EM), read by the fields its own md1_mdmlayout names; meanings and units as
 * MediaTek's engineering mode has them (its "MDM components"):
 * - EM_EL1_STATUS_IND, L1's report per LTE carrier: band, PCI, EARFCN, bandwidth (100 kHz steps), CRS ports and
 *   transmission mode in cell_info[k]; levels per RX, CQI per codeword, rank, MCS, RBs, blocks, BLER (%), modulation
 *   (1 QPSK, 2 16QAM, 3 64QAM, 5 256QAM), PMI and rates in dl_info[k]; uplink powers (dBm), MCS, RBs, BLER,
 *   modulation and rate in ul_info[k]. About once a second, for the SIM whose radio is on.
 * - EM_ERRC_MOB_MEAS_INTRARAT_INFO_IND, RRC measurements: the serving cell and LTE neighbours on its own and other
 *   EARFCNs, RSRP / RSRQ / SNR in 0.25 dB. Every 5 s or so.
 * - EM_ERRC_SERVING_INFO_IND: cell identity (ECI), tracking area, uplink EARFCN; on change.
 * - EM_EMAC_OV_STATUS_500_IND: MAC bits each way over its last 500 ms, its blocks, CRC failures and HARQ answers.
 * - EM_UPCM_PS_TPUT_INFO_IND: the user data rate each way, bytes a second.
 * - EM_EMAC_DL_TBS_REPORT_IND: the MAC's last downlink transport blocks, sizes in bytes.
 * Checked on a Helio A22 (MT6761, LR12A) against Android's reading of the same cells (B3 1300 / 429 at −95 dBm, B7
 * 2850 / 494 on the second SIM). The modem writes −1, 255, 65535, −140 or −255 where it has nothing; those are dropped.
 * L1 rates are bytes a second (verified in a speed test against the blocks and the user data rate). md_monitor
 * delivered L1 status for one SIM only (the second, on a Helio A22); the other's comes through the RIL (+EINFO,
 * which the helper reads from rild's log): the same message, truncated after its downlink part.
 */
object MtkEm {
    const val EL1_STATUS = "MSG_ID_EM_EL1_STATUS_IND"
    const val MOB_MEAS = "MSG_ID_EM_ERRC_MOB_MEAS_INTRARAT_INFO_IND"
    const val SERVING = "MSG_ID_EM_ERRC_SERVING_INFO_IND"
    const val MAC_500 = "MSG_ID_EM_EMAC_OV_STATUS_500_IND"
    const val PS_RATE = "MSG_ID_EM_UPCM_PS_TPUT_INFO_IND"
    const val DL_TBS = "MSG_ID_EM_EMAC_DL_TBS_REPORT_IND"
    const val CIQ_PUSCH = "MSG_ID_EM_EL1_CIQ_PUSCH_IND"
    const val UL_TPUT = "MSG_ID_EM_EL1_STATUS_UL_TPUT_IND"
    const val PUSCH_RPT = "MSG_ID_EM_EL1_STATUS_PUSCH_RPT_IND"

    /** Messages describing the current state: the last of each is requested every round. */
    val STATE = setOf(EL1_STATUS, MOB_MEAS, SERVING, MAC_500, PS_RATE, DL_TBS, CIQ_PUSCH, UL_TPUT, PUSCH_RPT)

    /** Messages describing events (the random access): each one is read, in order. */
    val EVENTS = MtkRach.NAMES

    private val MODULATIONS = mapOf(1 to "QPSK", 2 to "16QAM", 3 to "64QAM", 4 to "128QAM", 5 to "256QAM")

    data class Carrier(
        val band: Int?,
        val pci: Int,
        val earfcn: Int,
        val bandwidthKhz: Int?,
        val rsrp: Double?,
        val rsrq: Double?,
        val sinr: Double?,
        val cqi: Int?,
        val rank: Int?,
        val mcs: Int?,
        val rbs: Int?,
        val bler: Int?,
        /**
         * Bytes a second, as the modem counts them: a speed test on a Helio A22 read 5 959 742 at 1557 blocks of
         * MCS 22 on 75 RBs, rank 2, i.e. 47.7 Mbit/s (the engineering mode gives the raw number).
         */
        val downBytes: Long?,
        /** RSRP by receive antenna. */
        val rsrpRx: List<Double>,
        val rsrqRx: List<Double> = emptyList(),
        val sinrRx: List<Double> = emptyList(),
        val rssiRx: List<Double> = emptyList(),
        /** The second codeword's CQI (rank 2 and up), the PMI, the transmission mode, the cell's CRS ports. */
        val cqi1: Int? = null,
        val pmi: Int? = null,
        val transmissionMode: Int? = null,
        val txPorts: Int? = null,
        /** Transport blocks the L1 received over its window. */
        val blocks: Int? = null,
        /** The modulation of each codeword, the MCS of each, and each one's rate (kbit/s). */
        val modulation: String? = null,
        val modulations: List<String?> = emptyList(),
        val mcsCw: List<Int?> = emptyList(),
        val bytesCw: List<Long?> = emptyList(),
        /** The uplink, when the carrier has one (the PCell's always). */
        val up: Uplink? = null,
    )

    data class Uplink(
        /** Bytes a second, like the downlink. */
        val bytes: Long?, val mcs: Int?, val rbs: Int?, val bler: Int?, val modulation: String?,
        /** Mean PUSCH, PUCCH, SRS and PRACH transmit power, dBm. */
        val pusch: Int?, val pucch: Int?, val srs: Int?, val prach: Int?,
        val hopping: Int?, val powerHeadroom: Int?,
    )

    /** An LTE cell RRC measured beside the serving one; levels in dB(m). */
    data class Neighbour(val earfcn: Int, val pci: Int, val rsrp: Double, val rsrq: Double?)

    data class Measured(
        val earfcn: Int, val pci: Int, val band: Int?,
        val rsrp: Double?, val rsrq: Double?, val snr: Double?,
        val neighbours: List<Neighbour>,
        val bandwidthKhz: Int? = null,
    ) {
        /**
         * The serving cell as a carrier of its own, for a SIM the L1 sends no status for (on a Helio A22 only one SIM's
         * EL1 status comes, but RRC measures the other's): its levels, nothing scheduled.
         */
        fun asCarrier(serving: Serving?): Carrier {
            val same = serving?.takeIf { it.earfcn == earfcn && it.pci == pci }
            return Carrier(
                band = band ?: same?.band, pci = pci, earfcn = earfcn, bandwidthKhz = same?.bandwidthKhz ?: bandwidthKhz,
                rsrp = rsrp, rsrq = rsrq, sinr = snr, cqi = null, rank = null, mcs = null, rbs = null, bler = null, downBytes = null, rsrpRx = emptyList(),
            )
        }
    }

    data class Serving(val earfcn: Int, val pci: Int, val cellId: Long?, val tac: Int?, val ulEarfcn: Int?, val band: Int?, val bandwidthKhz: Int?)

    /** The carriers of an EM_EL1_STATUS_IND, the first one the primary. */
    fun el1Status(layout: MtkLayout.Message, bytes: ByteArray): List<Carrier> {
        val count = (layout.int(bytes, "dl_cc_count") ?: 0).coerceIn(0, 8)
        return (0 until count).mapNotNull { k ->
            val cell = "cell_info[$k]"
            val dl = "dl_info[$k]"
            val pci = layout.int(bytes, "$cell.pci")?.takeIf { it in 0..503 } ?: return@mapNotNull null
            val earfcn = layout.unsigned(bytes, "$cell.earfcn")?.takeIf { it in 1..262143 }?.toInt() ?: return@mapNotNull null
            fun level(field: String, range: IntRange) = layout.int(bytes, field)?.takeIf { it in range }?.toDouble()
            fun byte(field: String, range: IntRange) = layout.unsigned(bytes, field)?.toInt()?.takeIf { it in range }
            fun short(field: String, range: IntRange) = layout.int(bytes, field)?.takeIf { it in range }
            fun rx(name: String, range: IntRange) = (0 until 4).mapNotNull { level("$dl.$name[$it]", range) }
            val sinrRx = rx("dl_sinr", -30..60)
            val mods = listOf(byte("$dl.DL_Mod0", 1..5), byte("$dl.DL_Mod1", 1..5)).map { it?.let(MODULATIONS::get) }
            Carrier(
                band = byte("$cell.band", 1..255),
                pci = pci,
                earfcn = earfcn,
                bandwidthKhz = byte("$cell.dl_bw", 14..200)?.let { it * 100 },
                rsrp = level("$dl.rsrp", -156..-30),
                rsrq = level("$dl.rsrq", -40..0),
                sinr = level("$dl.sinr", -30..60),
                cqi = short("$dl.cqi_cw0", 0..15),
                rank = short("$dl.ri", 1..8),
                mcs = short("$dl.DL_Imcs", 0..31),
                rbs = short("$dl.DL_rb", 1..110),
                // In idle the L1 writes 0 % over no blocks: no BLER then.
                bler = short("$dl.DL_bler", 0..100)?.takeIf { (short("$dl.DL_block", 0..32767) ?: 0) > 0 },
                downBytes = layout.unsigned(bytes, "$dl.DL_Tput")?.takeIf { it in 1..200_000_000 },
                rsrpRx = rx("dl_rsrp", -156..-30),
                rsrqRx = rx("dl_rsrq", -40..0),
                // In idle the L1 leaves the per-antenna SINR at zero.
                sinrRx = sinrRx.takeUnless { list -> list.all { it == 0.0 } }.orEmpty(),
                rssiRx = rx("dl_rssi", -130..-10),
                cqi1 = short("$dl.cqi_cw1", 0..15),
                pmi = byte("$dl.dl_pmi0", 0..15),
                transmissionMode = byte("$cell.tm", 1..10) ?: short("$dl.tm", 1..10),
                txPorts = byte("$cell.ant_port", 1..8),
                blocks = short("$dl.DL_block", 0..32767),
                modulation = mods[0],
                modulations = mods,
                mcsCw = listOf(byte("$dl.dl_mcs0", 0..31), byte("$dl.dl_mcs1", 0..31)),
                bytesCw = listOf(layout.unsigned(bytes, "$dl.DL_Tput_cw0")?.takeIf { it in 0..200_000_000 }, layout.unsigned(bytes, "$dl.DL_Tput_cw1")?.takeIf { it in 0..200_000_000 }),
                up = uplink(layout, bytes, if (k == 0) 0 else byte("$cell.ul_cc_idx", 0..7)),
            )
        }
    }

    private fun uplink(layout: MtkLayout.Message, bytes: ByteArray, index: Int?): Uplink? {
        if (index == null) return null
        val ul = "ul_info[$index]"
        if (!layout.has("$ul.UL_Tput")) return null
        fun short(field: String, range: IntRange) = layout.int(bytes, field)?.takeIf { it in range }
        fun power(field: String) = short(field, -45..33)
        return Uplink(
            bytes = layout.unsigned(bytes, "$ul.UL_Tput")?.takeIf { it in 1..200_000_000 },
            mcs = short("$ul.UL_Imcs", 0..31),
            rbs = short("$ul.UL_rb", 1..110),
            bler = short("$ul.UL_bler", 0..100)?.takeIf { (short("$ul.UL_block", 0..32767) ?: 0) > 0 },
            modulation = layout.unsigned(bytes, "$ul.UL_Mod")?.toInt()?.let(MODULATIONS::get),
            pusch = power("$ul.pusch_tx_power_ave"),
            pucch = power("$ul.pucch_tx_power_ave"),
            srs = power("$ul.srs_tx_power_ave"),
            prach = power("$ul.prach_tx_power_ave"),
            hopping = layout.unsigned(bytes, "$ul.hop_en")?.toInt()?.takeIf { it in 0..1 },
            powerHeadroom = short("$ul.phr", -23..40),
        )
    }

    /** The serving cell and the neighbours of an EM_ERRC_MOB_MEAS_INTRARAT_INFO_IND. */
    fun mobMeas(layout: MtkLayout.Message, bytes: ByteArray): Measured? {
        val earfcn = layout.unsigned(bytes, "serving_info.earfcn")?.takeIf { it in 1..262143 }?.toInt() ?: return null
        val pci = layout.int(bytes, "serving_info.pci")?.takeIf { it in 0..503 } ?: return null
        fun quarter(field: String, range: IntRange) = layout.int(bytes, field)?.takeIf { it in range }?.let { it / 4.0 }
        val neighbours = ArrayList<Neighbour>()
        fun cell(prefix: String, channel: Int) {
            if (layout.unsigned(bytes, "$prefix.valid") != 1L) return
            val id = layout.int(bytes, "$prefix.pci")?.takeIf { it in 0..503 } ?: return
            val rsrp = quarter("$prefix.rsrp", -160 * 4..-30 * 4) ?: return
            if (channel == earfcn && id == pci) return
            neighbours += Neighbour(channel, id, rsrp, quarter("$prefix.rsrq", -40 * 4..0))
        }
        val intra = (layout.int(bytes, "intra_info.cell_num") ?: 0).coerceIn(0, 32)
        for (k in 0 until intra) cell("intra_info.intra_cell[$k]", earfcn)
        val frequencies = (layout.int(bytes, "inter_info.freq_num") ?: 0).coerceIn(0, 16)
        for (f in 0 until frequencies) {
            val frequency = "inter_info.inter_freq[$f]"
            if (layout.unsigned(bytes, "$frequency.valid") != 1L) continue
            val channel = layout.unsigned(bytes, "$frequency.earfcn")?.takeIf { it in 1..262143 }?.toInt() ?: continue
            val cells = (layout.int(bytes, "$frequency.cell_num") ?: 0).coerceIn(0, 32)
            for (k in 0 until cells) cell("$frequency.inter_cell[$k]", channel)
        }
        return Measured(
            earfcn, pci, layout.unsigned(bytes, "serving_info.serv_lte_band")?.toInt()?.takeIf { it in 1..255 },
            quarter("serving_info.rsrp", -160 * 4..-30 * 4), quarter("serving_info.rsrq", -40 * 4..0), quarter("serving_info.rs_snr_in_qdb", -30 * 4..60 * 4),
            neighbours.distinctBy { it.earfcn to it.pci },
            // RRC's bandwidth: 0–5 = 6, 15, 25, 50, 75, 100 RB (the engineering mode's table).
            layout.unsigned(bytes, "serving_info.DlBandwidth")?.toInt()?.let { listOf(1400, 3000, 5000, 10000, 15000, 20000).getOrNull(it) },
        )
    }

    /** The cell an EM_ERRC_SERVING_INFO_IND names; null while it says it has none. */
    fun serving(layout: MtkLayout.Message, bytes: ByteArray): Serving? {
        if (layout.unsigned(bytes, "is_serving_inf_valid") != 1L) return null
        val earfcn = layout.unsigned(bytes, "serv_inf.dl_earfcn")?.takeIf { it in 1..262143 }?.toInt() ?: return null
        val pci = layout.int(bytes, "serv_inf.pci")?.takeIf { it in 0..503 } ?: return null
        return Serving(
            earfcn, pci,
            cellId = layout.unsigned(bytes, "serv_inf.cell_id")?.takeIf { it in 1..0xFFFFFFE },
            tac = layout.unsigned(bytes, "serv_inf.ta_code")?.toInt()?.takeIf { it in 1..0xFFFE },
            ulEarfcn = layout.unsigned(bytes, "serv_inf.ul_earfcn")?.takeIf { it in 1..262143 }?.toInt(),
            band = layout.unsigned(bytes, "serv_inf.band")?.toInt()?.takeIf { it in 1..255 },
            bandwidthKhz = layout.unsigned(bytes, "serv_inf.dl_bandwidth")?.toInt()?.takeIf { it in 14..200 }?.let { it * 100 },
        )
    }

    /**
     * The MAC over its last 500 ms (EM_EMAC_OV_STATUS_500_IND): rate each way (Mbit/s), the PCell's transport blocks a
     * second and the share that failed CRC (%), the share of uplink PHICH answers that were NACK (%). On a Helio A22
     * it comes for both SIMs while L1 status comes for one only, so the other SIM's rates and BLER come from here. Its
     * bit counters hold half of what moved in the 500 ms: in a speed test they read 15.9 Mbit down and 0.42 Mbit up
     * per message while user data ran at 60 and 1.65 Mbit/s (UPCM) and transport blocks summed to about 70 Mbit/s, so
     * the rate is four times a message's count. The block count (`rx_cnt`) covers the whole 500 ms.
     */
    data class Mac(val down: Double, val up: Double, val blocks: Int?, val bler: Double?, val ulBler: Double?)

    fun mac(layout: MtkLayout.Message, bytes: ByteArray): Mac? {
        val down = layout.unsigned(bytes, "emac_rx_bits") ?: return null
        val up = layout.unsigned(bytes, "emac_tx_bits") ?: return null
        val received = layout.unsigned(bytes, "rx_cnt_pcell")?.takeIf { it in 1..100_000 }
        val failed = layout.unsigned(bytes, "rx_crc_ng_cnt_pcell")
        val acks = layout.unsigned(bytes, "phich_ack_cnt") ?: 0
        val nacks = layout.unsigned(bytes, "phich_nack_cnt") ?: 0
        return Mac(
            down * 4 / 1e6, up * 4 / 1e6,
            received?.let { (it * 2).toInt() },
            if (received != null && failed != null && failed <= received) failed * 100.0 / received else null,
            if (acks + nacks in 1..100_000) nacks * 100.0 / (acks + nacks) else null,
        )
    }

    /**
     * The MAC's last downlink transport blocks (EM_EMAC_DL_TBS_REPORT_IND: up to 400, each with subframe, size in bytes
     * and padding): PHY rate over their time span, blocks a second, and the MAC's own rate (without padding). It also
     * comes for the SIM L1 status leaves out (Helio A22: about four a second in a speed test, 400 blocks over some
     * 240 ms at 60 Mbit/s).
     */
    data class Blocks(val count: Int, val spanMs: Int, val bytes: Long, val padding: Long) {
        val mbps: Double get() = bytes * 8.0 / spanMs / 1000
        val macMbps: Double get() = (bytes - padding) * 8.0 / spanMs / 1000
        val perSecond: Int get() = (count * 1000L / spanMs).toInt()
    }

    fun dlBlocks(layout: MtkLayout.Message, bytes: ByteArray): Blocks? {
        val count = layout.unsigned(bytes, "num_tbs")?.toInt()?.coerceIn(0, 400) ?: return null
        var total = 0L
        var padding = 0L
        var span = 0
        var previous = -1
        var read = 0
        for (k in 0 until count) {
            val size = layout.unsigned(bytes, "tbs[$k].tb") ?: break
            val frame = layout.unsigned(bytes, "tbs[$k].frame_nb")?.toInt()?.takeIf { it in 0..1023 } ?: break
            val subframe = layout.unsigned(bytes, "tbs[$k].subframe_nb")?.toInt()?.takeIf { it in 0..9 } ?: break
            val tick = frame * 10 + subframe
            // In order, across the clock's wrap every 10.24 s.
            if (previous >= 0) span += (tick - previous).mod(10_240)
            previous = tick
            total += size
            padding += (layout.unsigned(bytes, "tbs[$k].num_padding_bytes") ?: 0).coerceAtMost(size)
            read++
        }
        if (read == 0 || span > 5_000) return null
        return Blocks(read, span + 1, total, padding)
    }

    /**
     * EM_EL1_CIQ_PUSCH_IND, about once a second while transmitting: PUSCH power in dBm (the mean; 20 during an upload
     * on a Helio A22, 14 while only acknowledging a download), per RB, transmissions counted, and CSI reports by
     * requested rank (ri_dist[1…4]: 4 / 99 of rank 1 / 2 during a rank-2 download).
     */
    data class Ciq(val power: Int?, val powerPerRb: Int?, val transmissions: Int?, val ranks: List<Long>?)

    fun ciq(layout: MtkLayout.Message, bytes: ByteArray): Ciq? {
        if (!layout.has("total_pwr")) return null
        val ranks = (1..4).map { layout.unsigned(bytes, "csi_rpt.ri_dist[$it]") ?: 0 }
        return Ciq(
            layout.int(bytes, "total_pwr")?.takeIf { it in -45..33 },
            layout.int(bytes, "perRB_pwr")?.takeIf { it in -80..33 },
            layout.unsigned(bytes, "count_pwr")?.toInt()?.takeIf { it > 0 },
            ranks.takeIf { list -> list.any { it > 0 } },
        )
    }

    /**
     * EM_EL1_STATUS_PUSCH_RPT_IND, PUSCH transmissions one by one (about 15 reports a second while transmitting; the
     * RIL's log keeps the first 11 of each): RBs, modulation (ModOrd as EL1's: 1 QPSK, 2 16QAM, 3 64QAM; 24 RBs
     * carrying 1383 bytes can only be 16QAM), TB in bytes (75 RBs × 1908 bytes a millisecond made the 15 Mbit/s of the
     * upload test), transmit power (dBm), path loss, and whether it was a retransmission. No MCS.
     */
    data class Pusch(
        val transmissions: Int, val rbs: Double, val modulation: String?,
        /** By modulation as DiagCarrier.ulMods counts them: BPSK, QPSK, 16QAM, 64QAM, 256QAM. */
        val mods: List<Long>, val power: Double?, val pathloss: Double?,
        /** Share of retransmissions, %. */
        val retransmitted: Double, val hopping: Int?,
    )

    fun puschReport(layout: MtkLayout.Message, bytes: ByteArray): Pusch? {
        val mods = LongArray(5)
        var count = 0
        var rbs = 0L
        var retx = 0
        var hopping = 0
        val powers = ArrayList<Int>()
        val losses = ArrayList<Int>()
        for (k in 0 until 64) {
            val record = "PuschRpt[$k]"
            if (!layout.has("$record.rbNum")) break
            // Past the end of the data (the log truncated it): no more records.
            val rb = layout.unsigned(bytes, "$record.rbNum")?.toInt() ?: break
            val order = layout.unsigned(bytes, "$record.ModOrd")?.toInt() ?: break
            if (rb !in 1..110 || order !in 1..5) continue
            count++
            rbs += rb
            mods[if (order == 5) 4 else order]++
            if ((layout.unsigned(bytes, "$record.retxIndex") ?: 0) > 0) retx++
            if ((layout.unsigned(bytes, "$record.freqHop") ?: 0) > 0) hopping++
            layout.int(bytes, "$record.ActualTxPower")?.takeIf { it in -50..33 }?.let(powers::add)
            layout.unsigned(bytes, "$record.pathLoss")?.toInt()?.takeIf { it in 30..200 }?.let(losses::add)
        }
        if (count == 0) return null
        val majority = mods.indices.maxByOrNull { mods[it] }?.takeIf { mods[it] > 0 }
        return Pusch(
            count, rbs.toDouble() / count, majority?.let { listOf("BPSK", "QPSK", "16QAM", "64QAM", "256QAM")[it] },
            mods.toList(), powers.takeIf { it.isNotEmpty() }?.average(), losses.takeIf { it.isNotEmpty() }?.average(),
            retx * 100.0 / count, if (hopping > 0) 1 else 0,
        )
    }

    /** EM_EL1_STATUS_UL_TPUT_IND: the uplink's rate, bit/s → Mbit/s (18 Mbit/s in an upload test). */
    fun ulRate(layout: MtkLayout.Message, bytes: ByteArray): Double? =
        layout.unsigned(bytes, "ulTputVal")?.takeIf { it in 0..1_000_000_000 }?.let { it / 1e6 }

    /** The user data rate each way, Mbit/s (EM_UPCM_PS_TPUT_INFO_IND). */
    fun dataRates(layout: MtkLayout.Message, bytes: ByteArray): Pair<Double, Double>? {
        val down = layout.unsigned(bytes, "total_rx_byte_per_second") ?: return null
        val up = layout.unsigned(bytes, "total_tx_byte_per_second") ?: return null
        return down * 8 / 1e6 to up * 8 / 1e6
    }

    /**
     * The SIM's carriers and related figures in the diagnostics statistics format (DiagStats.parse's JSON, as the
     * Qualcomm helper writes it), so MediaTek is handled like any other modem.
     */
    fun statistics(
        carriers: List<Carrier>, measured: Measured?, mac: Mac?, data: Pair<Double, Double>?, timingAdvance: Int?,
        blocks: Blocks? = null,
        ciq: Ciq? = null,
        ulMbps: Double? = null,
        pusch: Pusch? = null,
    ): JSONObject {
        val list = JSONArray()
        carriers.forEachIndexed { k, c ->
            // A PCell the L1 reports nothing for (the other SIM's): blocks, rates and BLER as the MAC counted them.
            val byMac = mac?.takeIf { k == 0 && c.downBytes == null && c.up?.bytes == null }
            val o = JSONObject().put("slot", k).put("earfcn", c.earfcn).put("pci", c.pci).put("state", 2)
            c.band?.let { o.put("band", it) }
            c.bandwidthKhz?.let { o.put("bw", it / 1000.0) }
            c.rsrp?.let { o.put("rsrp", it) }
            c.rsrq?.let { o.put("rsrq", it) }
            c.sinr?.let { o.put("sinr", it) }
            // Blocks the MAC reported (by size), else its counters.
            val byBlocks = blocks?.takeIf { byMac != null }
            o.put("tb", c.blocks ?: byBlocks?.perSecond ?: byMac?.blocks ?: 0)
            o.put("mbps", c.downBytes?.let { it * 8 / 1e6 } ?: byBlocks?.mbps ?: byMac?.down ?: 0.0)
            (c.bler?.toDouble() ?: byMac?.bler)?.let { o.put("bler", it) }
            if (byMac != null) {
                if (byMac.up > 0) o.put("ul_mbps", byMac.up)
                byMac.ulBler?.let { o.put("ul_bler", it) }
            }
            c.mcs?.let { o.put("mcs", it.toDouble()) }
            c.rbs?.let { o.put("rbs", it.toDouble()) }
            c.modulation?.let { o.put("mod", it) }
            // Per codeword: the second has none at rank 1.
            if (c.modulations.any { it != null }) o.put("mod_cw", JSONArray(List(2) { c.modulations.getOrNull(it) ?: JSONObject.NULL }))
            c.rank?.let { o.put("rank", it).put("ri", it) }
            c.transmissionMode?.let { o.put("tm", it) }
            c.txPorts?.let { o.put("tx", it) }
            if (c.rsrpRx.isNotEmpty()) o.put("rx", c.rsrpRx.size).put("rsrp_rx", JSONArray(c.rsrpRx))
            if (c.rsrqRx.isNotEmpty()) o.put("rsrq_rx", JSONArray(c.rsrqRx))
            if (c.sinrRx.isNotEmpty()) o.put("sinr_rx", JSONArray(c.sinrRx))
            c.cqi?.let { o.put("cqi0", it.toDouble()) }
            c.cqi1?.takeIf { (c.rank ?: 1) > 1 }?.let { o.put("cqi1", it.toDouble()) }
            c.pmi?.let { o.put("pmi", it) }
            if (c.downBytes != null) {
                o.put("mbps_cw", JSONArray(listOf((c.bytesCw.getOrNull(0) ?: 0) * 8 / 1e6, (c.bytesCw.getOrNull(1) ?: 0) * 8 / 1e6)))
                o.put("mcs_cw", JSONArray(listOf(c.mcsCw.getOrNull(0) ?: JSONObject.NULL, c.mcsCw.getOrNull(1) ?: JSONObject.NULL)))
            }
            // The PCell's uplink where L1 status lacks it (truncated in the RIL's log): rate and PUSCH power from their
            // own messages, reported ranks from the CSI counts.
            if (k == 0) {
                if (c.up?.bytes == null) ulMbps?.let { o.put("ul_mbps", it) }
                if (c.up?.pusch == null) (pusch?.power ?: ciq?.power?.toDouble())?.let { o.put("ul_pwr", it) }
                ciq?.ranks?.let { o.put("ranks", JSONArray(it)) }
                // PUSCH transmissions where the status's uplink part is missing: RBs, modulation, retransmissions.
                if (pusch != null && c.up?.rbs == null) {
                    o.put("ul_rbs", pusch.rbs)
                    pusch.modulation?.let { o.put("ul_mod", it) }
                    o.put("ul_mods", JSONArray(pusch.mods))
                    if (byMac == null) o.put("ul_bler", pusch.retransmitted)
                    pusch.hopping?.let { o.put("ul_hop", it) }
                }
            }
            c.up?.let { up ->
                up.bytes?.let { o.put("ul_mbps", it * 8 / 1e6) }
                up.rbs?.let { o.put("ul_rbs", it.toDouble()) }
                up.mcs?.let { o.put("ul_mcs", it.toDouble()) }
                up.modulation?.let { o.put("ul_mod", it) }
                up.pusch?.let { o.put("ul_pwr", it.toDouble()) }
                up.pucch?.let { o.put("ul_pucch", it.toDouble()) }
                up.bler?.let { o.put("ul_bler", it.toDouble()) }
                up.hopping?.let { o.put("ul_hop", it) }
            }
            list.put(o)
        }
        val stats = JSONObject().put("ms", 1000).put("carriers", list)
        timingAdvance?.let { stats.put("lte_ta", it) }
        measured?.neighbours?.takeIf { it.isNotEmpty() }?.let { neighbours ->
            stats.put("lte_nb", JSONArray(neighbours.sortedByDescending { it.rsrp }.map { JSONArray(listOf(it.earfcn, it.pci, it.rsrp, it.rsrq ?: JSONObject.NULL, JSONObject.NULL)) }))
        }
        if (mac != null || data != null) {
            val macDown = blocks?.macMbps ?: mac?.down
            stats.put("layers", JSONObject().put("lte", JSONArray(listOf(macDown ?: JSONObject.NULL, mac?.up ?: JSONObject.NULL, JSONObject.NULL, JSONObject.NULL, data?.first ?: JSONObject.NULL, data?.second ?: JSONObject.NULL))))
        }
        return stats
    }
}
