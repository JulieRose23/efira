package com.efira.app.modem.mtk

import com.efira.app.modem.mtk.MtkLayout.Field
import com.efira.app.modem.mtk.MtkLayout.Message

/**
 * Fallback layouts for MediaTek engineering messages (record type 0x13, or classic / md_monitor primitives) when
 * `md1_mdmlayout` is unavailable (offline MDLog `.muxz` / `.muxraw` files, or modems whose partition layout cannot be
 * read). Each message is identified by its `em_info` number (u32 at byte 56 of a 0x13 record, or byte 24 of a classic
 * primitive) rather than its build-dependent message ID, and guarded by minimum body length.
 *
 * When a device's own `md1_mdmlayout` is present, its layout takes precedence.
 */
object MtkEmFallback {
    private const val AGENT_RECORD = 0x13
    private const val AGENT_BASE = 60
    private const val CLASSIC_BASE = 28
    private const val EM_SIP = 107

    private const val EM_CELL_SELECT = 0

    /**
     * `em_info` numbers polled as latest-state records (registered cell, 2G GSM/GPRS, 3G WCDMA/HSPA, C2K/EV-DO, speech
     * codec).
     */
    val RECORD_EM_INFOS: List<Int> = listOf(
        251,
        4, 5, 6, 11, 12, 950, 951,
        70, 75, 76, 178, 191, 201, 202, 500, 503,
        630,
        772, 775, 777, 782, 816, 826, 880,
    )

    /**
     * The same for a log read without the phone. Number 0 is GSM's cell selection parameters and, on every modem seen,
     * a larger message once a second; live the parameters are asked for by the layout's own message number.
     */
    val OFFLINE_EM_INFOS: List<Int> = RECORD_EM_INFOS + EM_CELL_SELECT

    /** `em_info` numbers polled as streamed events (whole SIP messages). */
    val EVENT_EM_INFOS: List<Int> = listOf(EM_SIP)

    /** [exact]: the body has [minBody] bytes and no more, where the number has another message too. */
    private class Spec(val name: String, val minBody: Int, rel: Map<String, Field>, private val exact: Boolean = false) {
        fun fits(body: Int): Boolean = if (exact) body == minBody else body >= minBody
        val agent = Message(name, rel.mapValues { (_, f) -> Field(AGENT_BASE + f.offset, f.size) })
        val classic = Message(name, rel.mapValues { (_, f) -> Field(CLASSIC_BASE + f.offset, f.size) })
    }

    private fun f(offset: Int, size: Int) = Field(offset, size)

    private fun prefixed(prefix: String, vararg entries: Pair<String, Field>): Map<String, Field> =
        entries.associate { (k, v) -> "$prefix$k" to v }

    private val SPECS: Map<Int, Spec> = mapOf(
        // ── The registered cell ──
        251 to Spec(
            MtkPlaces.MESSAGE, 33,
            mapOf(
                "active_rat_info" to f(4, 1),
                "plmn_id.mcc2" to f(11, 1), "plmn_id.mcc1" to f(12, 1), "plmn_id.mnc3" to f(13, 1),
                "plmn_id.mcc3" to f(14, 1), "plmn_id.mnc2" to f(15, 1), "plmn_id.mnc1" to f(16, 1),
                "la_code[0]" to f(17, 1), "ra_code" to f(19, 1), "ta_code[0]" to f(20, 1), "cell_id" to f(24, 8), "rat" to f(32, 1),
            ),
        ),

        // ── 2G GSM / GPRS / EDGE ──
        EM_CELL_SELECT to Spec(
            MtkGsm.CELL_SELECT, 8,
            mapOf(
                "rr_em_cell_select_para_info.crh" to f(0, 1), "rr_em_cell_select_para_info.rxlev_access_min" to f(2, 1),
                "rr_em_cell_select_para_info.neci" to f(4, 1), "rr_em_bcch_cell_options_para_info.radioLinkTimeout" to f(7, 1),
            ),
            exact = true,
        ),
        4 to Spec(
            MtkGsm.LAI, 10,
            prefixed(
                "rr_em_lai_info.",
                "mcc[0]" to f(0, 1), "mnc[0]" to f(3, 1), "lac[0]" to f(6, 1), "cell_id" to f(8, 2),
            ),
        ),
        5 to Spec(
            MtkGsm.RADIO_LINK, 4,
            prefixed(
                "rr_em_radio_link_counter_info.",
                "max_value" to f(0, 2), "current_value" to f(2, 2),
            ),
        ),
        6 to Spec(
            MtkGsm.MEASUREMENT, 716,
            prefixed(
                "rr_em_measurement_report_info.",
                "rr_state" to f(0, 1), "serving_arfcn" to f(2, 2), "serving_bsic" to f(4, 1),
                "serv_rla_in_quarter_dbm" to f(8, 2), "c1_serv_cell" to f(18, 2), "c2_serv_cell" to f(20, 2),
                "num_of_carriers" to f(24, 1), "nc_arfcn[0]" to f(26, 2), "rla_in_quarter_dbm[0]" to f(90, 2),
                "nc_bsic[0]" to f(218, 1), "c1[0]" to f(508, 2), "c2[0]" to f(572, 2),
                "timing_advance" to f(701, 1), "tx_power_level" to f(702, 2),
                "serv_rla_full_value_in_quater_dbm" to f(704, 2), "rxqual_sub" to f(707, 1), "rxqual_full" to f(708, 1),
                "using_tx_power_in_dbm" to f(710, 2), "c_i" to f(714, 1),
            ),
        ),
        11 to Spec(
            MtkGsm.BLK_INFO, 84,
            prefixed(
                "rr_em_blk_info.",
                "ul_coding_scheme" to f(0, 1), "dl_c_value_in_rx_level" to f(11, 1), "dl_rxqual" to f(12, 1),
                "dl_coding_scheme" to f(14, 1), "dl_gmsk_mean_bep_lev" to f(21, 1), "dl_8psk_mean_bep_lev" to f(22, 1),
                "dl_gmsk_cv_bep_lev" to f(23, 1), "dl_8psk_cv_bep_lev" to f(24, 1), "received_blocks_in_error" to f(44, 4),
                "total_number_of_received_blocks" to f(48, 4), "em_bit_error_rate" to f(52, 4),
                "em_block_error_rate" to f(56, 4), "rlc_dl_rx" to f(60, 4), "rlc_ul_tx" to f(64, 4),
                "rlc_ul_retx" to f(68, 4), "rlc_ul_retx_rate" to f(72, 4),
                "rlc_instant_ul_throughput" to f(76, 4), "rlc_instant_dl_throughput" to f(80, 4),
                "rlc_average_ul_throughput" to f(140, 4), "rlc_average_dl_throughput" to f(144, 4),
            ),
        ),
        12 to Spec(
            MtkGsm.TBF_INFO, 30,
            prefixed(
                "rr_em_tbf_status.",
                "tbf_mode" to f(0, 1), "ul_tbf_status" to f(1, 1), "ul_ts_allocation" to f(3, 1),
                "ul_tfi" to f(8, 1), "ul_window_size" to f(14, 2), "dl_tbf_status" to f(16, 1),
                "dl_ts_allocation" to f(18, 1), "dl_tfi" to f(21, 1), "dl_window_size" to f(24, 2),
                "num_dl_ts" to f(28, 1), "num_ul_ts" to f(29, 1),
            ),
        ),
        950 to Spec(
            MtkGsm.L1_TAS, 14,
            mapOf(
                "utas_info_valid" to f(0, 1), "tas_enable" to f(1, 1), "serving_band" to f(2, 1),
                "gsm_antenna_state" to f(3, 1), "gsm_tx_antenna_rxLevel" to f(4, 2),
                "gsm_drx_antenna_rxLevel" to f(6, 2), "gsm_current_average_snr" to f(8, 4),
                "gsm_tx_ant_index" to f(12, 1), "available_ant_num" to f(13, 1),
            ),
        ),
        951 to Spec(
            MtkGsm.L1_RX, 20,
            mapOf(
                "rxd_enable" to f(0, 1), "serving_arfcn" to f(2, 2), "serving_band" to f(4, 1),
                "rxd_mode" to f(5, 1), "rxlev_prx" to f(6, 2), "rxlev_drx" to f(8, 2),
                "tsc_snr" to f(12, 4), "pre_snr" to f(16, 4), "mod_type" to f(20, 1),
            ),
        ),

        // ── 3G WCDMA / HSPA ──
        70 to Spec(
            MtkWcdma.GENERAL[0], 2,
            mapOf(
                "uas_3g_general_status.service_status" to f(0, 1),
                "uas_3g_general_status.umts_rrc_state" to f(1, 1),
                "uas_3g_general_status.uarfcn_dl" to f(2, 2),
                "uas_3g_general_status.psc" to f(4, 2),
            ),
        ),
        75 to Spec(
            MtkWcdma.SERVING[0], 92,
            prefixed(
                "serv_cell.",
                "uarfcn_DL" to f(2, 2), "psc" to f(4, 2), "rscp" to f(20, 4), "ec_no" to f(24, 4),
                "band" to f(31, 1), "rssi" to f(32, 4), "cell_identity" to f(36, 4),
                "multi_plmn_count" to f(49, 1),
                "multi_plmn_id[0].mcc1" to f(50, 1), "multi_plmn_id[0].mcc2" to f(51, 1), "multi_plmn_id[0].mcc3" to f(52, 1),
                "multi_plmn_id[0].mnc1" to f(53, 1), "multi_plmn_id[0].mnc2" to f(54, 1), "multi_plmn_id[0].mnc3" to f(55, 1),
                "lac_valid" to f(86, 1), "lac" to f(88, 2),
                "uarfcn_UL" to f(126, 2),
            ),
        ),
        76 to Spec(
            MtkWcdma.NEIGHBOURS[0], 116,
            mapOf(
                "neigh_cell_count" to f(0, 1), "operation" to f(1, 1), "rat_type" to f(2, 1),
                "neigh_cells[0]" to f(4, 112),
                "neigh_cells[0].uarfcn_DL" to f(6, 2), "neigh_cells[0].psc" to f(8, 2),
                "neigh_cells[0].rscp" to f(24, 4), "neigh_cells[0].ec_no" to f(28, 4),
                "neigh_cells[0].cell_identity" to f(40, 4), "neigh_cells[0].lac_valid" to f(82, 1),
                "neigh_cells[0].lac" to f(84, 2),
            ),
        ),
        178 to Spec(
            MtkWcdma.HSPA_STATS[0], 46,
            mapOf(
                "secondary_hs_dsch_configuration_status.dc_on" to f(6, 1),
                "secondary_hs_dsch_configuration_status.dl_freq" to f(8, 2),
                "secondary_hs_dsch_configuration_status.psc" to f(10, 2),
                "primary_hs_dsch_bler.dsch_code_num" to f(22, 2),
                "primary_hs_dsch_bler.dsch_cqi_val" to f(24, 2),
                "secondary_hs_dsch_bler.dsch_code_num" to f(36, 2),
                "secondary_hs_dsch_bler.dsch_cqi_val" to f(38, 2),
            ),
        ),
        191 to Spec(
            MtkWcdma.RLC_TPUT[0], 12,
            prefixed("fdd_em_urlc_layer_tput.", "ul_rlc_rate" to f(0, 4), "dl_rlc_rate" to f(4, 4)),
        ),
        201 to Spec(
            MtkWcdma.TAS_V2[0], 32,
            mapOf(
                "utas_info_valid" to f(0, 1), "tas_enable" to f(1, 1), "band" to f(2, 2),
                "rscp_max" to f(4, 2), "ecno_max" to f(6, 2), "rssi_max" to f(8, 2),
                "dpcch_tx_pwr" to f(10, 2), "current_ant_state" to f(12, 1),
                "tx_index" to f(16, 1), "rx_index" to f(17, 1),
                "tx_index_txp" to f(18, 2), "rx_index_txp" to f(20, 2),
                "tx_index_rscp" to f(26, 2), "rx_index_rscp" to f(28, 2),
            ),
        ),
        202 to Spec(
            MtkWcdma.TX_POWER[0], 1,
            mapOf("Avg_TX_power" to f(0, 1)),
        ),
        500 to Spec(
            MtkWcdma.DCH_CELLS[0], 88,
            mapOf(
                "tx_power" to f(0, 1), "num_cells" to f(2, 1),
                "umts_cell_list[0]" to f(4, 84),
                "umts_cell_list[0].UARFCN" to f(4, 2), "umts_cell_list[0].PSC" to f(6, 2),
                "umts_cell_list[0].RSCP" to f(8, 4), "umts_cell_list[0].ECN0" to f(12, 4),
                "umts_cell_list[0].cell_type" to f(16, 1), "umts_cell_list[0].Band" to f(17, 1),
                "umts_cell_list[0].RSSI" to f(20, 4), "umts_cell_list[0].Cell_identity" to f(24, 4),
                "umts_cell_list[0].validity" to f(28, 1), "umts_cell_list[0].lac" to f(54, 2),
            ),
        ),
        503 to Spec(
            MtkWcdma.HS_SERVING[0], 4,
            mapOf("HSDSCH_Serving_UARFCN" to f(0, 2), "HSDSCH_Serving_PSC" to f(2, 2)),
        ),

        // ── Speech codec ──
        630 to Spec(
            MtkCall.SPEECH, 3,
            mapOf("ulSphCodec" to f(0, 1), "dlSphCodec" to f(1, 1), "sphNetwork" to f(2, 1)),
        ),

        // ── CDMA2000 1xRTT / 1xEV-DO ──
        772 to Spec(
            MtkCdma.XL1_RXAGC, 16,
            mapOf("xl1_rxagc_info[0].rssi" to f(0, 2)),
        ),
        775 to Spec(
            MtkCdma.XL1_CRC, 16,
            mapOf("crc_info[0].sync_EbNt" to f(0, 2)),
        ),
        777 to Spec(
            MtkCdma.XL1_TX_AGC, 24,
            mapOf("tx_agc_info[0].pcg_num" to f(0, 2)),
        ),
        782 to Spec(
            MtkCdma.XL1_TAS_V2, 20,
            mapOf(
                "Channel" to f(0, 2), "BandClass" to f(2, 2), "PilotPnOffset" to f(4, 2),
                "TxPower" to f(6, 2), "TasState" to f(8, 2), "TasVer" to f(10, 2),
                "TxAnt" to f(12, 2), "DRxAnt" to f(14, 2), "RxPower" to f(16, 2), "DRxPower" to f(18, 2),
            ),
        ),
        816 to Spec(
            MtkCdma.XL3_SET, 4,
            mapOf("srch_param.act_win_size" to f(0, 1)),
        ),
        826 to Spec(
            MtkCdma.EVL3_SERVING, 6,
            mapOf("BandClass" to f(0, 1), "Channel" to f(2, 2), "RefPilotPN" to f(4, 2)),
        ),
        880 to Spec(
            MtkCdma.L4_RTT, 6,
            mapOf("channel" to f(0, 2), "band_class" to f(2, 2), "pilot_pn_offset" to f(4, 2)),
        ),
    )

    /**
     * Resolves a fallback layout for an agent 0x13 record; null if the record is not one of the known EM types or its
     * body is shorter than expected.
     */
    fun resolveAgent(record: ByteArray): Message? {
        if (record.size < AGENT_BASE || record[0].toInt() != AGENT_RECORD) return null
        val llen = MtkSignal.u32(record, 24)
        val plen = MtkSignal.u32(record, 28)
        val em = MtkSignal.u32(record, 56).toInt()
        if (em == EM_SIP) {
            if (llen < 164L || plen <= 8L || llen > 65_536L) return null
            // 52-byte 0x13 header + local_para (llen) + 8-byte peer_buff_struct header = start of SIP text.
            val peer = (52L + llen + 8L).toInt()
            if (peer <= AGENT_BASE + 156 || peer >= record.size) return null
            return Message(
                MtkSignal.SIP_MESSAGE,
                mapOf(
                    "direction" to f(AGENT_BASE + 138, 1),
                    "sim_slot_id" to f(AGENT_BASE + 156, 1),
                    "PEER_OFFSET" to f(peer, 0),
                ),
            )
        }
        val bodyLen = if (llen in 8L..65_536L && 52L + llen <= record.size) (llen - 8L).toInt() else record.size - AGENT_BASE
        val spec = SPECS[em] ?: return null
        return if (spec.fits(bodyLen)) spec.agent else null
    }

    /** Resolves a fallback layout for a classic trace or md_monitor primitive (body starts at byte 28). */
    fun resolveClassic(record: ByteArray): Message? {
        if (record.size < CLASSIC_BASE) return null
        val em = MtkSignal.u32(record, 24).toInt()
        val spec = SPECS[em] ?: return null
        return if (spec.fits(record.size - CLASSIC_BASE)) spec.classic else null
    }

    /** Resolves a fallback layout for either an agent 0x13 record (by its 24-bit length) or a classic primitive. */
    fun resolve(record: ByteArray): Message? {
        if (record.size >= AGENT_BASE && record[0].toInt() == AGENT_RECORD) {
            val recLen = (record[1].toInt() and 0xFF) or ((record[2].toInt() and 0xFF) shl 8) or ((record[3].toInt() and 0xFF) shl 16)
            if (recLen == record.size || (recLen > record.size && record.size == 4096)) return resolveAgent(record)
        }
        return resolveClassic(record)
    }
}
