package com.efira.app.modem.mtk

import com.efira.app.modem.CellRole
import com.efira.app.modem.RadioCell
import com.efira.app.modem.Rat
import org.json.JSONArray
import org.json.JSONObject

/**
 * CDMA2000 1xRTT and 1xEV-DO from MediaTek C2K engineering messages ([MtkEmFallback] or `md1_mdmlayout`):
 * - em=772 XL1 Main RXAGC Info (25×16B ring): `rssi`, `band`, `channel`, `frc_cnt`;
 * - em=775 XL1 CRC Info (25×16B ring): `fchchnlqual` (FCH frame quality), `frc_cnt`;
 * - em=777 XL1 TX AGC Info (25×24B ring): `target_pwr`, `frc_cnt`;
 * - em=782 XL1 TAS Info V2 (20B): `Channel`, `BandClass`, `PilotPnOffset`, `TxPower`, `RxPower`, `DRxPower`;
 * - em=880 L4 RTT Radio Info: `channel`, `band_class`, `pilot_pn_offset`, where the TAS info has none;
 * - em=816 XL3 Set Info: active / candidate / neighbour pilot sets (`pn`, `last_meas_ecio`);
 * - em=826 EVL3 Serving Cell Info (8B): `BandClass`, `Channel`, `RefPilotPN`.
 */
object MtkCdma {
    const val XL1_RXAGC = "MSG_ID_EM_C2K_XL1_MAIN_RXAGC_INFO_IND"
    const val XL1_CRC = "MSG_ID_EM_C2K_XL1_CRC_INFO_IND"
    const val XL1_TX_AGC = "MSG_ID_EM_C2K_XL1_TX_AGC_INFO_IND"
    const val XL1_TAS_V2 = "MSG_ID_EM_C2K_XL1_TAS_INFO_V2_IND"
    const val L4_RTT = "MSG_ID_EM_C2K_L4_RTT_RADIO_INFO_IND"
    const val XL3_SET = "MSG_ID_EM_C2K_XL3_SET_INFO_IND"
    const val EVL3_SERVING = "MSG_ID_EM_C2K_EVL3_SERVING_CELL_INFO_IND"

    val MESSAGES = setOf(XL1_RXAGC, XL1_CRC, XL1_TX_AGC, XL1_TAS_V2, L4_RTT, XL3_SET, EVL3_SERVING)

    fun freshMs(name: String): Long = when (name) {
        EVL3_SERVING -> Long.MAX_VALUE
        else -> 10_000L
    }

    class Told(
        val cdma: JSONObject?,
        val evdo: JSONObject?,
        val serving: RadioCell?,
        val neighbours: List<RadioCell>,
    )

    private fun MtkLayout.Message.bodyBase(bytes: ByteArray, anchor: String): Int? =
        fields[anchor]?.offset?.takeIf { it >= 0 && it <= bytes.size }

    private fun u8(b: ByteArray, o: Int): Int = b[o].toInt() and 0xFF
    private fun u16(b: ByteArray, o: Int): Int = (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8)
    private fun s16(b: ByteArray, o: Int): Int = u16(b, o).let { if (it >= 0x8000) it - 0x10000 else it }
    private fun u32(b: ByteArray, o: Int): Long =
        (b[o].toLong() and 0xFF) or ((b[o + 1].toLong() and 0xFF) shl 8) or
            ((b[o + 2].toLong() and 0xFF) shl 16) or ((b[o + 3].toLong() and 0xFF) shl 24)

    private fun dbm(raw: Int, range: IntRange): Double? = when {
        raw in range -> raw.toDouble()
        else -> null
    }

    /** Latest non-zero entry in a fixed-size C2K XL1 ring buffer (by highest non-zero `frc_cnt` at [frcOffset]). */
    private fun latestSlot(bytes: ByteArray, base: Int, stride: Int, maxSlots: Int, frcOffset: Int): Int? {
        var bestOff: Int? = null
        var bestFrc = -1L
        for (i in 0 until maxSlots) {
            val o = base + i * stride
            if (o + stride > bytes.size) break
            var any = false
            for (k in 0 until stride) if (bytes[o + k].toInt() != 0) { any = true; break }
            if (!any) continue
            val frc = u32(bytes, o + frcOffset)
            if (bestOff == null || frc >= bestFrc) {
                bestFrc = frc
                bestOff = o
            }
        }
        return bestOff
    }

    /** Decodes a SIM's latest C2K / EV-DO engineering messages into `"cdma"` / `"evdo"` JSON and cells. */
    fun read(messages: Map<String, Pair<MtkLayout.Message, ByteArray>>): Told? {
        var band: Int? = null
        var channel: Int? = null
        var pn: Int? = null
        var rssi: Double? = null
        var drxRssi: Double? = null
        var txPower: Double? = null
        var fer: Double? = null
        val pilots = ArrayList<Triple<Int, Double?, Int>>() // (pn, ecio, set: 0 active, 1 candidate, 2 neighbour)

        messages[XL1_TAS_V2]?.let { (m, b) ->
            m.unsigned(b, "BandClass")?.toInt()?.takeIf { it in 0..21 }?.let { band = it }
            m.unsigned(b, "Channel")?.toInt()?.takeIf { it in 1..2047 }?.let { channel = it }
            m.unsigned(b, "PilotPnOffset")?.toInt()?.takeIf { it in 0..511 }?.let { pn = it }
            m.int(b, "TxPower")?.let { dbm(it, -50..35) }?.let { txPower = it }
            m.int(b, "RxPower")?.let { dbm(it, -130..-10) }?.let { rssi = it }
            m.int(b, "DRxPower")?.let { dbm(it, -130..-10) }?.let { drxRssi = it }
        }

        messages[L4_RTT]?.let { (m, b) ->
            if (band == null) m.unsigned(b, "band_class")?.toInt()?.takeIf { it in 0..21 }?.let { band = it }
            if (channel == null) m.unsigned(b, "channel")?.toInt()?.takeIf { it in 1..2047 }?.let { channel = it }
            if (pn == null) m.unsigned(b, "pilot_pn_offset")?.toInt()?.takeIf { it in 0..511 }?.let { pn = it }
        }

        messages[XL1_RXAGC]?.let { (m, b) ->
            m.bodyBase(b, "xl1_rxagc_info[0].rssi")?.let { base ->
                latestSlot(b, base, 16, 25, 12)?.let { o ->
                    if (rssi == null) dbm(s16(b, o), -130..-10)?.let { rssi = it }
                    if (band == null) u16(b, o + 6).takeIf { it in 0..21 }?.let { band = it }
                    if (channel == null) u16(b, o + 8).takeIf { it in 1..2047 }?.let { channel = it }
                }
            }
        }

        messages[XL1_TX_AGC]?.let { (m, b) ->
            if (txPower == null) {
                m.bodyBase(b, "tx_agc_info[0].pcg_num")?.let { base ->
                    latestSlot(b, base, 24, 25, 20)?.let { o ->
                        dbm(s16(b, o + 8), -50..35)?.let { txPower = it }
                    }
                }
            }
        }

        messages[XL1_CRC]?.let { (m, b) ->
            m.bodyBase(b, "crc_info[0].sync_EbNt")?.let { base ->
                var total = 0
                var bad = 0
                for (i in 0 until 25) {
                    val o = base + i * 16
                    if (o + 16 > b.size) break
                    val frc = u32(b, o + 12)
                    if (frc == 0L) continue
                    val rate = u8(b, o + 8)
                    val qual = u8(b, o + 9)
                    if (rate > 0) {
                        total++
                        if (qual == 0) bad++
                    }
                }
                if (total > 0) fer = Math.round((bad * 1000.0) / total) / 10.0
            }
        }

        messages[XL3_SET]?.let { (m, b) ->
            // XL3 Set Info: act_win(0), nghbr_win(1), remain_win(2), num_act(3), act_pilots[6]@4 (12B each = 72B),
            // num_cand(76), pad(77), cand_pilots[15]@78 (12B each = 180B), num_nghbr(258), ...
            m.bodyBase(b, "srch_param.act_win_size")?.let { base ->
                fun readPilots(countOff: Int, arrOff: Int, maxN: Int, set: Int) {
                    if (base + countOff >= b.size) return
                    val n = u8(b, base + countOff).coerceAtMost(maxN)
                    for (k in 0 until n) {
                        val o = base + arrOff + k * 12
                        if (o + 12 > b.size) break
                        val p = u16(b, o).takeIf { it in 0..511 } ?: continue
                        val rawEcio = u8(b, o + 4)
                        // Standard 3GPP2 Ec/Io encoding: -0.5 * raw dB (0..63 -> 0..-31.5 dB).
                        val ecio = rawEcio.takeIf { it in 1..63 }?.let { -it * 0.5 }
                        pilots += Triple(p, ecio, set)
                    }
                }
                readPilots(3, 4, 6, 0)
                readPilots(76, 78, 15, 1)
            }
        }

        // EV-DO serving cell (em=826)
        var evBand: Int? = null
        var evChan: Int? = null
        var evPn: Int? = null

        messages[EVL3_SERVING]?.let { (m, b) ->
            evBand = m.unsigned(b, "BandClass")?.toInt()?.takeIf { it in 0..21 }
            evChan = m.unsigned(b, "Channel")?.toInt()?.takeIf { it in 1..2047 }
            evPn = m.unsigned(b, "RefPilotPN")?.toInt()?.takeIf { it in 0..511 }
        }

        val activeEcio = pilots.firstOrNull { it.third == 0 && (pn == null || it.first == pn) }?.second
            ?: pilots.firstOrNull { it.third == 0 }?.second
        if (pn == null) pn = pilots.firstOrNull { it.third == 0 }?.first

        val hasCdma = band != null || channel != null || pn != null || rssi != null || txPower != null || fer != null || pilots.isNotEmpty()
        val cdmaJson = if (hasCdma) {
            JSONObject().apply {
                band?.let { put("band", it) }
                channel?.let { put("ch", it) }
                pn?.let { put("pn", it) }
                rssi?.let { put("rssi", it) }
                if (rssi != null || drxRssi != null) {
                    put("rssi_rx", JSONArray().put(rssi ?: JSONObject.NULL).put(drxRssi ?: JSONObject.NULL))
                }
                activeEcio?.let { put("ecio", it) }
                txPower?.let { put("tx", it) }
                fer?.let { put("fer", it) }
                if (pilots.isNotEmpty()) {
                    put(
                        "pilots",
                        JSONArray().also { arr ->
                            for ((p, e, s) in pilots) {
                                arr.put(JSONArray().put(p).put(e ?: JSONObject.NULL).put(s).put(band ?: -1).put(channel ?: -1))
                            }
                        },
                    )
                }
            }
        } else null

        val hasEvdo = evBand != null || evChan != null || evPn != null
        val evdoJson = if (hasEvdo) {
            JSONObject().apply {
                evBand?.let { put("band", it) }
                evChan?.let { put("ch", it) }
                evPn?.let { put("pn", it) }
            }
        } else null

        if (cdmaJson == null && evdoJson == null) return null

        val serving = when {
            evPn != null && evChan != null && !hasCdma -> RadioCell(
                rat = Rat.EVDO, role = CellRole.PRIMARY, pci = evPn, arfcn = evChan, band = evBand,
            )
            pn != null || channel != null -> RadioCell(
                rat = Rat.CDMA, role = CellRole.PRIMARY, pci = pn, arfcn = channel, band = band,
                rssi = rssi, rsrq = activeEcio,
            )
            evPn != null || evChan != null -> RadioCell(
                rat = Rat.EVDO, role = CellRole.PRIMARY, pci = evPn, arfcn = evChan, band = evBand,
            )
            else -> null
        }

        val neighbours = pilots.filter { it.first != serving?.pci }.map { (p, e, _) ->
            RadioCell(rat = Rat.CDMA, role = CellRole.NEIGHBOUR, pci = p, arfcn = channel, band = band, rsrq = e)
        }
        return Told(cdmaJson, evdoJson, serving, neighbours)
    }
}
