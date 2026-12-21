package com.efira.app.modem.mtk

import com.efira.app.modem.CellRole
import com.efira.app.modem.RadioCell
import com.efira.app.modem.Rat
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * GSM / GPRS / EDGE from a MediaTek modem's engineering messages, laid out by the phone's md1_mdmlayout or
 * [MtkEmFallback]:
 * - RRM_MEASUREMENT_REPORT_INFO: RR state, serving and neighbour levels (0.25 dBm), C1/C2 while camped or in a
 *   transfer, dedicated RxLev/RxQual full and sub, timing advance, power control level and transmit power, C/I;
 * - RRM_RADIO_LINK_COUNTER_INFO: radio link timeout counter;
 * - RRM_LAI_INFO: MCC/MNC, LAC and CI on change;
 * - RRM_CELL_SELECT_PARA_INFO: the selected cell's reselection hysteresis (dB), RXLEV_ACCESS_MIN, NECI and radio link
 *   timeout, as its SI 3 has them;
 * - MAC_BLK_INFO: GPRS/EDGE DL/UL coding scheme (CS-1..4, MCS-1..9), RLC throughput (bps), blocks, UL retransmission
 *   rate, BLER, C-value and, in EDGE, mean BEP (0–31) and its variation (0–7) for GMSK and 8PSK;
 * - MAC_TBF_INFO: GPRS/EGPRS mode, DL/UL TBF status, TFI, timeslot bitmask/count and window size;
 * - GSM_RXD_INFO: L1 PRx/DRx levels (dBm) and TSC SNR (dB).
 */
object MtkGsm {
    const val MEASUREMENT = "MSG_ID_EM_RRM_MEASUREMENT_REPORT_INFO_IND"
    const val RADIO_LINK = "MSG_ID_EM_RRM_RADIO_LINK_COUNTER_INFO_IND"
    const val LAI = "MSG_ID_EM_RRM_LAI_INFO_IND"
    const val CELL_SELECT = "MSG_ID_EM_RRM_CELL_SELECT_PARA_INFO_IND"
    const val BLK_INFO = "MSG_ID_EM_MAC_BLK_INFO_IND"
    const val TBF_INFO = "MSG_ID_EM_MAC_TBF_INFO_IND"
    const val L1_RX = "MSG_ID_EM_GSM_RXD_INFO_IND"
    const val L1_TAS = "MSG_ID_EM_GSM_TAS_INFO_IND"
    val MESSAGES = setOf(MEASUREMENT, RADIO_LINK, LAI, CELL_SELECT, BLK_INFO, TBF_INFO, L1_RX, L1_TAS)

    private const val M = "rr_em_measurement_report_info."
    private const val R = "rr_em_radio_link_counter_info."
    private const val L = "rr_em_lai_info."
    private const val B = "rr_em_blk_info."
    private const val T = "rr_em_tbf_status."

    /**
     * The selected cell's parameters ([CELL_SELECT]) as the statistics' "select"; null when out of range. An older modem's
     * message has only the first two (Helio A22): the others are null then.
     */
    fun selection(select: Pair<MtkLayout.Message, ByteArray>): JSONArray? {
        val (m, r) = select
        fun u8(name: String, range: IntRange) = m.unsigned(r, name)?.toInt()?.takeIf { it in range }
        return JSONArray()
            .put(u8("rr_em_cell_select_para_info.crh", 0..14) ?: return null)
            .put(u8("rr_em_cell_select_para_info.rxlev_access_min", 0..63) ?: return null)
            .put(u8("rr_em_cell_select_para_info.neci", 0..1) ?: JSONObject.NULL)
            .put(u8("rr_em_bcch_cell_options_para_info.radioLinkTimeout", 4..64) ?: JSONObject.NULL)
    }

    /**
     * Whose the last [CELL_SELECT] is: it comes when a cell is selected and names no channel, so it stays with the
     * first channel measured after it. One per SIM.
     */
    class Selected {
        private var at = Long.MIN_VALUE
        private var channel: Int? = null

        /** Drops it from a SIM's messages [mine] on any other channel; [cameAt] is when it came, ms. */
        fun check(mine: MutableMap<String, Pair<MtkLayout.Message, ByteArray>>, cameAt: Long) {
            val on = mine[MEASUREMENT]?.let { (m, r) -> m.unsigned(r, M + "serving_arfcn")?.toInt() } ?: return
            if (at == Long.MIN_VALUE || abs(cameAt - at) > SAME_MS) {
                at = cameAt
                channel = on
            }
            if (channel != on) mine.remove(CELL_SELECT)
        }

        private companion object {
            /** One message's time, told as its age every round, moves by less than this. */
            const val SAME_MS = 500L
        }
    }

    /** The serving cell's network, location area and identity as RR names them ([identity]). */
    class Identity(val mcc: String?, val mnc: String?, val lac: Int?, val cellId: Int?)

    /** Element [k] of the array starting at [field] (the helper's layout names only an array's first element). */
    private fun element(message: MtkLayout.Message, bytes: ByteArray, field: String, k: Int): Int? {
        val f = message.fields[field] ?: return null
        val at = f.offset + k * f.size
        if (f.size !in 1..4 || at + f.size > bytes.size) return null
        var v = 0L
        for (i in f.size - 1 downTo 0) v = (v shl 8) or (bytes[at + i].toLong() and 0xFF)
        return v.toInt()
    }

    private fun MtkLayout.Message.intAny(bytes: ByteArray, vararg names: String): Int? {
        for (name in names) int(bytes, name)?.let { return it }
        return null
    }

    private fun MtkLayout.Message.unsignedAny(bytes: ByteArray, vararg names: String): Long? {
        for (name in names) unsigned(bytes, name)?.let { return it }
        return null
    }

    private fun MtkLayout.Message.float32(bytes: ByteArray, vararg names: String): Double? {
        val bits = unsignedAny(bytes, *names) ?: return null
        val value = java.lang.Float.intBitsToFloat(bits.toInt()).toDouble()
        return value.takeIf { it.isFinite() }
    }

    /**
     * The serving cell's identity as RR reports it on change ("GSM RR Location Area ID Info"): MCC and MNC a digit per
     * byte (a two-digit MNC ends in 0x0F), the LAC two bytes high first as the LAI carries it over the air, the CI a
     * number.
     */
    fun identity(lai: Pair<MtkLayout.Message, ByteArray>): Identity? {
        val (m, r) = lai
        fun digits(name: String) = (0..2).map { element(m, r, "$L$name[0]", it) }
        val mcc = digits("mcc").takeIf { d -> d.all { it != null && it in 0..9 } }?.joinToString("")
        val mnc = digits("mnc").let { d ->
            if (d[0] !in 0..9 || d[1] !in 0..9) null else "${d[0]}${d[1]}" + (d[2]?.takeIf { it in 0..9 }?.toString() ?: "")
        }
        val lac = element(m, r, "${L}lac[0]", 0)?.let { high -> element(m, r, "${L}lac[0]", 1)?.let { low -> (high shl 8) or low } }?.takeIf { it in 1..0xFFFD }
        val cellId = m.unsigned(r, "${L}cell_id")?.toInt()?.takeIf { it in 0..0xFFFE }
        if (mcc == null && lac == null && cellId == null) return null
        return Identity(mcc, mnc?.takeIf { mcc != null }, lac, cellId)
    }

    /** RR's states: a call's channel is held in [DEDICATED], a GPRS transfer is [TRANSFER]. */
    private const val IDLE = 3
    private const val ACCESS = 4
    private const val TRANSFER = 5
    private const val DEDICATED = 6
    private const val RESELECTION = 7

    /** What the modem reports about the serving and surrounding cells, beside the statistics ("gsm" and optional "gprs"). */
    class Told(
        val gsm: JSONObject,
        val arfcn: Int,
        val bsic: Int?,
        val rxDbm: Double?,
        val neighbours: List<RadioCell>,
        val gprs: JSONObject? = null,
    )

    /** A level in 0.25 dBm; the modem's "none" is −250 dBm. */
    private fun dbm(quarters: Int?): Double? = quarters?.takeIf { it > -800 && it < 0 }?.let { it / 4.0 }

    /** RxLev (0–63) of a level in dBm (TS 45.008 §8.1.4). */
    private fun rxLev(dbm: Double): Int = (dbm + 110).roundToInt().coerceIn(0, 63)

    /**
     * The modem's coding scheme in DiagGprs numbering (1–4 CS-1..4, 7–15 MCS-1..9). It counts from 1 within the TBF's own
     * family, MCS in [edge] and CS in GPRS; 0 is none. On a Helio A22 in EDGE, 5 went with the RLC rate of MCS-5 blocks
     * (448 bits) and with their count in coding_scheme_hist, 1 with MCS-1's (176 bits). Without a known family only 5–9
     * say which it is.
     */
    internal fun codingScheme(code: Int?, edge: Boolean?): Int? = when {
        code in 1..9 && edge == true || code in 5..9 && edge == null -> code!! + MCS_1 - 1
        code in 1..4 && edge == false -> code
        else -> null
    }

    /**
     * The [measurement] report (message and record) and optional [link], GPRS [blk], [tbf] and L1 [rx] messages, all
     * as last sent; null where the measurement report says nothing about a cell (RR not camped).
     */
    fun read(
        measurement: Pair<MtkLayout.Message, ByteArray>,
        link: Pair<MtkLayout.Message, ByteArray>?,
        blk: Pair<MtkLayout.Message, ByteArray>? = null,
        tbf: Pair<MtkLayout.Message, ByteArray>? = null,
        rx: Pair<MtkLayout.Message, ByteArray>? = null,
        tas: Pair<MtkLayout.Message, ByteArray>? = null,
    ): Told? {
        val (m, r) = measurement
        fun int(name: String) = m.int(r, M + name)
        fun unsigned(name: String) = m.unsigned(r, M + name)?.toInt()
        fun element(name: String, k: Int, signed: Boolean): Int? {
            val f = m.fields["$M$name[0]"] ?: return null
            val at = f.offset + k * f.size
            if (f.size !in 1..4 || at + f.size > r.size) return null
            var v = 0L
            for (i in f.size - 1 downTo 0) v = (v shl 8) or (r[at + i].toLong() and 0xFF)
            val bits = f.size * 8
            return (if (signed && v >= 1L shl (bits - 1)) v - (1L shl bits) else v).toInt()
        }
        val state = unsigned("rr_state") ?: return null
        if (state !in IDLE..RESELECTION) return null
        val arfcn = unsigned("serving_arfcn")?.takeIf { it in 0..1023 } ?: return null
        val bsic = unsigned("serving_bsic")?.takeIf { it < 64 }
        val rxPrx = rx?.let { (rm, rb) -> rm.intAny(rb, "rxlev_prx", "gsm_rxd_info.rxlev_prx")?.takeIf { it in -120..-10 }?.toDouble() }
            ?: tas?.let { (tm, tb) -> tm.intAny(tb, "gsm_tx_antenna_rxLevel", "gsm_tas_info.gsm_tx_antenna_rxLevel")?.takeIf { it in -120..-10 }?.toDouble() }
        val level = dbm(int("serv_rla_in_quarter_dbm")) ?: rxPrx
        val gsm = JSONObject()
        val neighbours = ArrayList<RadioCell>()
        val reselection = JSONArray()
        val dedicated = state == DEDICATED
        // Quarters of a dB, as the levels: −60.75 dBm over an RXLEV_ACCESS_MIN of −106 is 181. −1: not computed.
        fun c(value: Int?) = value?.takeIf { it != -1 && it in -500..500 }?.let { (it / 4.0).roundToInt() }
        if (!dedicated) {
            val c1 = c(int("c1_serv_cell"))
            val c2 = c(int("c2_serv_cell"))
            if (level != null && c1 != null && c2 != null) reselection.put(JSONArray().put(arfcn).put(rxLev(level)).put(c1).put(c2))
        }
        val count = unsigned("num_of_carriers")?.coerceAtMost(32) ?: 0
        for (k in 0 until count) {
            val channel = element("nc_arfcn", k, false)?.takeIf { it in 0..1023 } ?: continue
            val heard = dbm(element("rla_in_quarter_dbm", k, true)) ?: continue
            val code = element("nc_bsic", k, false)?.takeIf { it < 64 }
            neighbours += RadioCell(rat = Rat.GSM, role = CellRole.NEIGHBOUR, arfcn = channel, pci = code, rssi = heard)
            if (!dedicated) {
                val c1 = c(element("c1", k, true))
                val c2 = c(element("c2", k, true))
                if (c1 != null && c2 != null) reselection.put(JSONArray().put(channel).put(rxLev(heard)).put(c1).put(c2))
            }
        }
        if (reselection.length() > 0) gsm.put("resel", reselection)
        val advance = unsigned("timing_advance")?.takeIf { it <= 63 && (state == TRANSFER || dedicated) }
        // Transmit power: in a transfer the phone's own (not its full-power access bursts), in a call as ordered.
        val sent = int("using_tx_power_in_dbm")?.takeIf { it in -10..40 && (state == TRANSFER || dedicated) }
        advance?.let { gsm.put("ta", it) }
        sent?.let { gsm.put("tx", it) }
        if (dedicated) {
            val channel = JSONObject()
            unsigned("tx_power_level")?.takeIf { it <= 31 }?.let { channel.put("txlev", it) }
            advance?.let { channel.put("ta", it) }
            val full = dbm(int("serv_rla_full_value_in_quater_dbm"))
            if (full != null && level != null) channel.put("rxlev", JSONArray().put(rxLev(full)).put(rxLev(level)))
            val qualityFull = unsigned("rxqual_full")?.takeIf { it <= 7 }
            val qualitySub = unsigned("rxqual_sub")?.takeIf { it <= 7 }
            if (qualityFull != null && qualitySub != null) channel.put("rxqual", JSONArray().put(qualityFull).put(qualitySub))
            link?.let { (l, b) ->
                l.unsigned(b, R + "current_value")?.toInt()?.takeIf { it in 0..64 }?.let { channel.put("rlt", it) }
                l.unsigned(b, R + "max_value")?.toInt()?.takeIf { it in 1..64 }?.let { channel.put("rlt_max", it) }
            }
            gsm.put("ded", channel)
            // C/I from the bursts: 0 until the call's first measurements.
            unsigned("c_i")?.takeIf { it in 1..63 }?.let { gsm.put("ci", it) }
        }
        if (!gsm.has("ci")) {
            rx?.let { (rm, rb) ->
                rm.float32(rb, "tsc_snr", "gsm_rxd_info.tsc_snr")?.takeIf { it > -19.0 && it <= 50.0 }
                    ?.let { gsm.put("ci", Math.round(it * 10) / 10.0) }
            }
        }
        if (!gsm.has("ci")) {
            tas?.let { (tm, tb) ->
                // em=950: gsm_current_average_snr * 40.0 / 2560.0 (= / 64.0 dB).
                tm.intAny(tb, "gsm_current_average_snr", "gsm_tas_info.gsm_current_average_snr")
                    ?.takeIf { it != 0 }
                    ?.let { (it / 64.0).takeIf { db -> db > -19.0 && db <= 50.0 } }
                    ?.let { gsm.put("ci", Math.round(it * 10) / 10.0) }
            }
        }
        val gprs = if (!dedicated) gprs(blk, tbf, level, sent, advance) else null
        return Told(gsm, arfcn, bsic, level, neighbours, gprs)
    }

    /** MCS-1 in [codingScheme]'s numbers. */
    private const val MCS_1 = 7

    /** The TBF status of a direction without one. */
    private const val NO_TBF = 0xFF

    /** Statistics key, field and largest level of each bit error probability. */
    private val BEP = listOf(
        Triple("gmsk_bep", "dl_gmsk_mean_bep_lev", 31L), Triple("psk8_bep", "dl_8psk_mean_bep_lev", 31L),
        Triple("gmsk_cv_bep", "dl_gmsk_cv_bep_lev", 7L), Triple("psk8_cv_bep", "dl_8psk_cv_bep_lev", 7L),
    )

    /** GPRS / EDGE transfer statistics from MAC_BLK_INFO and MAC_TBF_INFO, matching DiagStats.gprs(). */
    private fun gprs(
        blk: Pair<MtkLayout.Message, ByteArray>?,
        tbf: Pair<MtkLayout.Message, ByteArray>?,
        rxDbm: Double?,
        txDbm: Int?,
        ta: Int?,
    ): JSONObject? {
        if (blk == null && tbf == null) return null
        val out = JSONObject()
        var active = false
        var dlTs = 0
        var ulTs = 0
        var edge: Boolean? = null
        tbf?.let { (m, r) ->
            fun u(name: String) = m.unsignedAny(r, T + name, name)?.toInt()
            edge = when (u("tbf_mode")) { 0 -> false; 1 -> true; else -> null }
            val egprs = edge == true
            // 1 while it is being set up or, downlink, transfers, 2 in an uplink transfer or a downlink's last block;
            // 0xFF without a TBF.
            val dlActive = u("dl_tbf_status").let { it != null && it != NO_TBF }
            val ulActive = u("ul_tbf_status").let { it != null && it != NO_TBF }
            val dlMask = u("dl_ts_allocation")?.takeIf { it in 0..0xFF } ?: 0
            val ulMask = u("ul_ts_allocation")?.takeIf { it in 0..0xFF } ?: 0
            if (dlActive) {
                dlTs = u("num_dl_ts")?.takeIf { it in 1..8 } ?: Integer.bitCount(dlMask)
                if (dlMask != 0) {
                    val tfi = u("dl_tfi")?.takeIf { it in 0..31 } ?: -1
                    val win = u("dl_window_size")?.takeIf { it in 64..1024 } ?: 0
                    out.put("dl_tbf", JSONArray().put(tfi).put(dlMask).put(if (egprs) 1 else 0).put(win))
                    active = true
                }
            }
            if (ulActive) {
                ulTs = u("num_ul_ts")?.takeIf { it in 1..8 } ?: Integer.bitCount(ulMask)
                if (ulMask != 0) {
                    val tfi = u("ul_tfi")?.takeIf { it in 0..31 } ?: -1
                    val win = u("ul_window_size")?.takeIf { it in 64..1024 } ?: 0
                    out.put("ul_tbf", JSONArray().put(tfi).put(ulMask).put(if (egprs) 1 else 0).put(win))
                    active = true
                }
            }
        }
        var cValDbm: Int? = null
        blk?.let { (m, r) ->
            fun u(name: String) = m.unsignedAny(r, B + name, name)
            val dlCs = codingScheme(u("dl_coding_scheme")?.toInt(), edge)
            val ulCs = codingScheme(u("ul_coding_scheme")?.toInt(), edge)
            dlCs?.let { out.put("dl_cs", it); active = true }
            ulCs?.let { out.put("ul_cs", it); active = true }
            val dlBps = u("rlc_instant_dl_throughput")?.takeIf { it in 1..1_000_000L }
                ?: u("rlc_average_dl_throughput")?.takeIf { it in 1..1_000_000L }
            val ulBps = u("rlc_instant_ul_throughput")?.takeIf { it in 1..1_000_000L }
                ?: u("rlc_average_ul_throughput")?.takeIf { it in 1..1_000_000L }
            dlBps?.let { kbps ->
                val v = Math.round(kbps / 100.0) / 10.0
                out.put("dl_rlc_kbps", v).put("dl_kbps", v)
                active = true
            }
            ulBps?.let { kbps ->
                val v = Math.round(kbps / 100.0) / 10.0
                out.put("ul_rlc_kbps", v).put("ul_kbps", v)
                active = true
            }
            // The block counters run over the whole packet session, past its TBFs: shares of them, but no blocks a second.
            val ulBlocks = u("rlc_ul_tx")?.takeIf { it in 1..10_000L }
            val retxRate = u("rlc_ul_retx_rate")?.takeIf { it in 0..100L }?.toDouble()
                ?: u("rlc_ul_retx")?.let { rx -> ulBlocks?.takeIf { it > 0 }?.let { tx -> ((rx * 100.0) / tx).coerceIn(0.0, 100.0) } }
            retxRate?.let { out.put("rlc_retx", Math.round(it * 10) / 10.0) }
            val bler = u("em_block_error_rate")?.takeIf { it in 0..100L }?.toDouble()
                ?: u("received_blocks_in_error")?.let { err ->
                    u("total_number_of_received_blocks")?.takeIf { it > 0 }?.let { tot -> ((err * 100.0) / tot).coerceIn(0.0, 100.0) }
                }
            bler?.let { out.put("llc_bler", Math.round(it * 10) / 10.0) }
            cValDbm = u("dl_c_value_in_rx_level")?.toInt()?.takeIf { it in 0..80 }?.let { it - 110 }
            // Bit error probability is measured on EDGE blocks only: a GPRS downlink reports its RXQUAL.
            if (dlCs != null && dlCs >= MCS_1) {
                for ((key, name, most) in BEP) u(name)?.takeIf { it <= most }?.let { out.put(key, it.toInt()) }
            }
        }
        if (!active && dlTs == 0 && ulTs == 0) return null
        out.put("dl_ts", dlTs).put("ul_ts", ulTs)
        (rxDbm?.roundToInt() ?: cValDbm)?.let { out.put("rx", it) }
        txDbm?.takeIf { it > 0 }?.let { out.put("tx", it) }
        ta?.let { out.put("ta", it) }
        return out
    }
}
