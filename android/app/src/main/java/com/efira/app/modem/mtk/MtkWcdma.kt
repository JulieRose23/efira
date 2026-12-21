package com.efira.app.modem.mtk

import com.efira.app.modem.CellRole
import com.efira.app.modem.RadioCell
import com.efira.app.modem.Rat
import org.json.JSONArray
import org.json.JSONObject

/**
 * 3G (WCDMA FDD / HSPA) from MediaTek engineering messages, laid out by the phone's md1_mdmlayout or [MtkEmFallback]
 * (Dimensity modems prefix FDD ones with MSG_ID_FDD_EM_…; older modems may omit "FDD_"):
 * - CSCE_SERV_CELL_S_STATUS: camped cell as cell selection measures it: UARFCN, PSC, RSCP and Ec/No (1/4096 dB),
 *   RSSI, band, 28-bit cell ID, PLMN and LAC;
 * - CSCE_NEIGH_CELL_S_STATUS: idle/reselection UMTS neighbour cells (up to 16 cells, stride 112 B);
 * - MEME_DCH_UMTS_CELL_INFO: in CELL_DCH, the pilot set with each cell's type (0 active, 1 intra-monitored, 2
 *   intra-detected, 3 inter-monitored) and RSCP / Ec/No in whole dB;
 * - MEME_DCH_H_SERVING_CELL_INFO: the HS-DSCH / E-DCH serving cell;
 * - URR_3G_GENERAL_STATUS: the RRC state;
 * - UL1_RFPD_AVG_INFO: mean transmit power, dBm;
 * - UL1_HSPA_INFO_GROUP: whether DC-HSDPA is on and its secondary carrier; per HS-DSCH carrier the CQI and the HS-PDSCH
 *   codes;
 * - URLC_LAYER_TPUT: the RLC rate each way.
 * Its HS-DSCH BLER figures count no received blocks to set the errors against, so no BLER is taken from them.
 */
object MtkWcdma {
    private fun names(base: String) = listOf("MSG_ID_FDD_EM_$base", "MSG_ID_EM_$base")

    val SERVING = names("CSCE_SERV_CELL_S_STATUS_IND")
    val NEIGHBOURS = names("CSCE_NEIGH_CELL_S_STATUS_IND")
    val DCH_CELLS = names("MEME_DCH_UMTS_CELL_INFO_IND")
    val HS_SERVING = names("MEME_DCH_H_SERVING_CELL_INFO_IND")
    val GENERAL = names("URR_3G_GENERAL_STATUS_IND")
    val TX_POWER = names("UL1_RFPD_AVG_INFO_IND")
    val TAS_V2 = names("UL1_TAS_INFO_V2_IND")
    val HSPA_STATS = names("UL1_HSPA_INFO_GROUP_IND")
    val RLC_TPUT = names("URLC_LAYER_TPUT_IND")
    val MESSAGES: Set<String> = (SERVING + NEIGHBOURS + DCH_CELLS + HS_SERVING + GENERAL + TX_POWER + TAS_V2 + HSPA_STATS + RLC_TPUT).toSet()

    /**
     * How long a message stays valid without a repeat, ms: cell selection measures once per paging cycle (up to 5.12
     * s), connected-mode cells, HSPA, RLC and power about every second; the RRC state is sent on change.
     */
    fun freshMs(name: String): Long = when (name) {
        in SERVING, in NEIGHBOURS -> 12_000L
        in GENERAL -> Long.MAX_VALUE
        else -> 5_000L
    }

    /** RRC state by this modem's number; 6 means none. */
    private val STATES = listOf("IDLE", "CELL_FACH", "CELL_PCH", "URA_PCH", "CELL_DCH", "IDLE", null, "CELL_FACH", "CELL_PCH", "CELL_PCH", "URA_PCH", "CELL_FACH", "CELL_PCH", "CELL_PCH")

    /** Pilot set type for active set cells (0 = active set; 1/3 monitored, 2/4 detected). */
    private val ACTIVE = setOf(0)

    /** A SIM's 3G state: its cell, connected-mode cells, idle neighbours, HS serving cell, and statistics' "wcdma". */
    class Told(
        val serving: RadioCell?,
        val connection: List<Pair<Int, RadioCell>>?,
        val hsServing: Pair<Int, Int>?,
        val wcdma: JSONObject,
        val neighbours: List<RadioCell> = emptyList(),
    )

    private class ServingInfo(val cell: RadioCell, val ulUarfcn: Int?)

    /** [messages]: a SIM's latest of each message, by name (either spelling). */
    fun read(messages: Map<String, Pair<MtkLayout.Message, ByteArray>>): Told? {
        fun first(names: List<String>) = names.firstNotNullOfOrNull { messages[it] }
        val servingInfo = first(SERVING)?.let { (m, b) -> serving(m, b) }
        val tas = first(TAS_V2)
        val generalCell = first(GENERAL)?.let { (m, b) ->
            val dl = m.atAny(b, "uas_3g_general_status.uarfcn_dl", "uarfcn_dl")?.toInt()?.takeIf { it in 1..16383 }
            val psc = m.atAny(b, "uas_3g_general_status.psc", "psc")?.toInt()?.takeIf { it in 0..511 }
            if (dl != null && psc != null) {
                val tasRscp = tas?.let { (tm, tb) -> level(tm.at(tb, "rscp_max", signed = true), RSCP) }
                val tasEcno = tas?.let { (tm, tb) -> level(tm.at(tb, "ecno_max", signed = true), ECNO) }
                val tasRssi = tas?.let { (tm, tb) -> level(tm.at(tb, "rssi_max", signed = true), RSSI) }
                val tasBand = tas?.let { (tm, tb) -> tm.at(tb, "band")?.toInt()?.takeIf { it in 1..32 } }
                RadioCell(
                    rat = Rat.WCDMA, role = CellRole.PRIMARY, pci = psc, arfcn = dl, band = tasBand,
                    rsrp = tasRscp, rsrq = tasEcno, rssi = tasRssi,
                )
            } else null
        }
        val serving = servingInfo?.cell ?: generalCell
        val connection = first(DCH_CELLS)?.let { (m, b) -> dchCells(m, b) }
        val neighbours = first(NEIGHBOURS)?.let { (m, b) -> idleNeighbours(m, b) }.orEmpty()
        val hs = first(HS_SERVING)?.let { (m, b) ->
            val uarfcn = m.atAny(b, "HSDSCH_Serving_UARFCN", "hsdsch_serving_uarfcn")?.toInt()?.takeIf { it in 1..16383 }
            val psc = m.atAny(b, "HSDSCH_Serving_PSC", "hsdsch_serving_psc")?.toInt()?.takeIf { it in 0..511 }
            if (uarfcn != null && psc != null) uarfcn to psc else null
        }
        val wcdma = JSONObject()
        first(GENERAL)?.let { (m, b) ->
            m.atAny(b, "uas_3g_general_status.umts_rrc_state", "umts_rrc_state")?.toInt()?.let(STATES::getOrNull)?.let { wcdma.put("rrc", it) }
        }
        val txPower = first(TX_POWER)?.let { (m, b) -> m.atAny(b, "Avg_TX_power", "avg_tx_power", signed = true)?.toInt()?.takeIf { it in -50..33 } }
            ?: first(DCH_CELLS)?.let { (m, b) -> m.at(b, "tx_power", signed = true)?.toInt()?.takeIf { it in -50..33 && it != 0 } }
            ?: tas?.let { (tm, tb) -> tm.at(tb, "dpcch_tx_pwr", signed = true)?.toInt()?.takeIf { it in -50..33 } }
        txPower?.let { wcdma.put("tx", it.toDouble()) }
        val rssi = serving?.rssi ?: connection?.firstOrNull { it.first in ACTIVE }?.second?.rssi
            ?: tas?.let { (tm, tb) -> level(tm.at(tb, "rssi_max", signed = true), RSSI) }
        rssi?.let { wcdma.put("rssi", it) }
        val cellIdentity = servingInfo?.cell ?: generalCell
        cellIdentity?.let { c ->
            val dl = c.arfcn
            val psc = c.pci
            if (dl != null && psc != null) {
                val obj = JSONObject().put("dl", dl).put("psc", psc)
                servingInfo?.ulUarfcn?.let { obj.put("ul", it) }
                wcdma.put("cell", obj)
            }
        }
        rlc(first(RLC_TPUT), wcdma)
        val dcSecondary = hspa(first(HSPA_STATS), wcdma)
        val measuredCells = JSONArray()
        if (connection != null) {
            for ((type, c) in connection) {
                val uarfcn = c.arfcn ?: continue
                val psc = c.pci ?: continue
                val set = when {
                    dcSecondary != null && dcSecondary.first == uarfcn && dcSecondary.second == psc -> 1
                    type in ACTIVE -> 0
                    type == 2 || type == 4 -> 3
                    else -> 2
                }
                measuredCells.put(JSONArray().put(uarfcn).put(psc).put(c.rsrp ?: JSONObject.NULL).put(c.rsrq ?: JSONObject.NULL).put(set))
            }
        } else {
            serving?.takeIf { it.arfcn != null && it.pci != null }?.let { c ->
                measuredCells.put(JSONArray().put(c.arfcn).put(c.pci).put(c.rsrp ?: JSONObject.NULL).put(c.rsrq ?: JSONObject.NULL).put(0))
            }
            for (c in neighbours) {
                val uarfcn = c.arfcn ?: continue
                val psc = c.pci ?: continue
                measuredCells.put(JSONArray().put(uarfcn).put(psc).put(c.rsrp ?: JSONObject.NULL).put(c.rsrq ?: JSONObject.NULL).put(2))
            }
        }
        if (measuredCells.length() > 0) wcdma.put("cells", measuredCells)
        if (serving == null && connection == null && neighbours.isEmpty() && wcdma.length() == 0) return null
        return Told(serving, connection, hs, wcdma, neighbours)
    }

    /**
     * The SIM's 3G cells ([primary] is Android's). Serving cell: when connected, the pilot set's HS-DSCH serving cell,
     * else its strongest active one; otherwise the camped cell. Its identity comes from cell selection if it is the
     * same cell, else from Android's. When connected, the rest of the pilot set replaces Android's neighbours; in idle,
     * modem neighbours replace Android's when present, otherwise Android's are kept.
     */
    fun cells(cells: List<RadioCell>, primary: RadioCell, told: Told): List<RadioCell> {
        val set = told.connection
        fun same(a: RadioCell?, uarfcn: Int?, psc: Int?) = a != null && a.arfcn == uarfcn && a.pci == psc
        val chosen = set?.let { list ->
            list.firstOrNull { (_, c) -> told.hsServing?.let { (u, p) -> c.arfcn == u && c.pci == p } == true }
                ?: list.filter { it.first in ACTIVE }.maxByOrNull { it.second.rsrp ?: -999.0 }
        }?.second
        val measured = chosen ?: told.serving ?: return cells
        val named = told.serving?.takeIf { same(it, measured.arfcn, measured.pci) }
        val android = primary.takeIf { same(it, measured.arfcn, measured.pci) }
        val made = measured.copy(
            role = CellRole.PRIMARY,
            mcc = named?.mcc ?: android?.mcc, mnc = named?.mnc ?: android?.mnc, tac = named?.tac ?: measured.tac ?: android?.tac,
            cellId = named?.cellId ?: measured.cellId ?: android?.cellId, band = measured.band ?: named?.band ?: android?.band,
            rssi = measured.rssi ?: named?.rssi ?: android?.rssi, rsrp = measured.rsrp ?: named?.rsrp, rsrq = measured.rsrq ?: named?.rsrq,
        )
        val others = (set?.map { it.second } ?: told.neighbours.takeIf { it.isNotEmpty() })
            ?.filter { !same(it, made.arfcn, made.pci) }
            ?.map { it.copy(role = CellRole.NEIGHBOUR, mcc = null, mnc = null) }
        val kept = cells.filter { cell ->
            when {
                cell === primary -> false
                others != null && cell.rat == Rat.WCDMA && cell.role == CellRole.NEIGHBOUR -> false
                else -> true
            }
        }
        return listOf(made) + kept + others.orEmpty()
    }

    /** A little-endian field of [bytes], [shift] bytes past its layout offset (for array elements). */
    private fun MtkLayout.Message.at(bytes: ByteArray, field: String, shift: Int = 0, signed: Boolean = false): Long? {
        val f = fields[field] ?: return null
        val o = f.offset + shift
        if (f.size !in 1..4 || o < 0 || o + f.size > bytes.size) return null
        var v = 0L
        for (k in f.size - 1 downTo 0) v = (v shl 8) or (bytes[o + k].toLong() and 0xFF)
        return if (signed && v >= 1L shl (f.size * 8 - 1)) v - (1L shl (f.size * 8)) else v
    }

    private fun MtkLayout.Message.atAny(bytes: ByteArray, vararg names: String, shift: Int = 0, signed: Boolean = false): Long? {
        for (name in names) at(bytes, name, shift, signed)?.let { return it }
        return null
    }

    /** A level in whole dB(m) if within [range], else in 1/4096 dB (as cell selection reports it). */
    private fun level(value: Long?, range: ClosedFloatingPointRange<Double>): Double? {
        value ?: return null
        if (value.toDouble() in range) return value.toDouble()
        return (value / 4096.0).takeIf { it in range }?.let { Math.round(it * 10) / 10.0 }
    }

    private val RSCP = -125.0..-20.0
    private val ECNO = -25.0..0.0
    private val RSSI = -115.0..-20.0

    private fun serving(m: MtkLayout.Message, b: ByteArray): ServingInfo? {
        val p = "serv_cell."
        val uarfcn = m.at(b, "${p}uarfcn_DL")?.toInt()?.takeIf { it in 1..16383 } ?: return null
        val psc = m.at(b, "${p}psc")?.toInt()?.takeIf { it in 0..511 } ?: return null
        fun digit(name: String) = m.at(b, "${p}multi_plmn_id[0].$name")?.toInt()
        val plmns = m.at(b, "${p}multi_plmn_count")?.toInt() ?: 0
        val mcc = listOf(digit("mcc1"), digit("mcc2"), digit("mcc3")).takeIf { plmns > 0 && it.all { d -> d != null && d in 0..9 } }?.joinToString("")
        val mnc = listOf(digit("mnc1"), digit("mnc2"), digit("mnc3")).let { d ->
            if (mcc == null || d[0] !in 0..9 || d[1] !in 0..9) null else "${d[0]}${d[1]}" + (d[2]?.takeIf { it in 0..9 }?.toString() ?: "")
        }
        val cell = RadioCell(
            rat = Rat.WCDMA, role = CellRole.PRIMARY, mcc = mcc, mnc = mnc,
            tac = m.at(b, "${p}lac")?.toInt()?.takeIf { m.at(b, "${p}lac_valid") == 1L && it in 1..0xFFFD },
            cellId = m.at(b, "${p}cell_identity")?.takeIf { it in 1..0x0FFF_FFFF }, pci = psc, arfcn = uarfcn,
            band = m.at(b, "${p}band")?.toInt()?.takeIf { it in 1..32 },
            rsrp = level(m.at(b, "${p}rscp", signed = true), RSCP), rsrq = level(m.at(b, "${p}ec_no", signed = true), ECNO),
            rssi = level(m.at(b, "${p}rssi", signed = true), RSSI),
        )
        val ulUarfcn = m.atAny(b, "${p}uarfcn_UL", "${p}uarfcn_ul")?.toInt()?.takeIf { it in 1..16383 }
        return ServingInfo(cell, ulUarfcn)
    }

    /** Idle/reselection UMTS neighbours from CSCE_NEIGH_CELL_S_STATUS_IND (up to 16 cells, stride 112 B). */
    private fun idleNeighbours(m: MtkLayout.Message, b: ByteArray): List<RadioCell> {
        val rat = m.at(b, "rat_type")?.toInt() ?: 0
        if (rat != 0) return emptyList()
        if (m.at(b, "operation")?.toInt() == 0) return emptyList()
        val count = m.at(b, "neigh_cell_count")?.toInt()?.coerceIn(0, 16) ?: return emptyList()
        if (count == 0) return emptyList()
        val prefix = listOf("choice_value.neigh_cells[0]", "neigh_cells[0]", "choice_value.umts_neigh_cells[0]")
            .firstOrNull { p -> m.fields.keys.any { it.startsWith("$p.") } } ?: return emptyList()
        val stride = m.fields[prefix]?.size?.takeIf { it >= 32 } ?: 112
        return (0 until count).mapNotNull { k ->
            val s = k * stride
            fun field(name: String, signed: Boolean = false) = m.at(b, "$prefix.$name", s, signed)
            val uarfcn = (field("uarfcn_DL") ?: field("uarfcn_dl"))?.toInt()?.takeIf { it in 1..16383 } ?: return@mapNotNull null
            val psc = field("psc")?.toInt()?.takeIf { it in 0..511 } ?: return@mapNotNull null
            val rscp = level(field("rscp", true), RSCP)
            val ecno = level(field("ec_no", true), ECNO)
            if (rscp == null && ecno == null) return@mapNotNull null
            RadioCell(
                rat = Rat.WCDMA, role = CellRole.NEIGHBOUR, pci = psc, arfcn = uarfcn,
                tac = field("lac")?.toInt()?.takeIf { field("lac_valid") == 1L && it in 1..0xFFFD },
                cellId = field("cell_identity")?.takeIf { it in 1..0x0FFF_FFFF },
                rsrp = rscp, rsrq = ecno,
            )
        }
    }

    /** The connected-mode pilot set, each cell with its modem type; empty if the modem gives none. */
    private fun dchCells(m: MtkLayout.Message, b: ByteArray): List<Pair<Int, RadioCell>> {
        val stride = m.fields["umts_cell_list[0]"]?.size ?: return emptyList()
        val count = m.at(b, "num_cells")?.toInt()?.coerceAtMost(32) ?: return emptyList()
        return (0 until count).mapNotNull { k ->
            val s = k * stride
            fun field(name: String, signed: Boolean = false) = m.at(b, "umts_cell_list[0].$name", s, signed)
            val uarfcn = (field("UARFCN") ?: field("uarfcn"))?.toInt()?.takeIf { it in 1..16383 } ?: return@mapNotNull null
            val psc = (field("PSC") ?: field("psc") ?: field("CELLPARAID"))?.toInt()?.takeIf { it in 0..511 } ?: return@mapNotNull null
            val type = field("cell_type")?.toInt()?.takeIf { it in 0..4 } ?: return@mapNotNull null
            type to RadioCell(
                rat = Rat.WCDMA, role = CellRole.NEIGHBOUR, pci = psc, arfcn = uarfcn,
                tac = field("lac")?.toInt()?.takeIf { (field("validity") ?: 0L) and 1L == 1L && it in 1..0xFFFD },
                cellId = (field("Cell_identity") ?: field("cell_identity"))?.takeIf { it in 1..0x0FFF_FFFF },
                band = (field("Band") ?: field("band"))?.toInt()?.takeIf { it in 1..32 },
                rsrp = level(field("RSCP", true) ?: field("rscp", true), RSCP),
                rsrq = level(field("ECN0", true) ?: field("ecn0", true), ECNO),
                rssi = level(field("RSSI", true) ?: field("rssi", true), RSSI),
            )
        }
    }

    /** RLC DL/UL rate from URLC_LAYER_TPUT_IND, bit/s, as Mbit/s. */
    private fun rlc(tput: Pair<MtkLayout.Message, ByteArray>?, wcdma: JSONObject) {
        val (m, b) = tput ?: return
        m.atAny(b, "fdd_em_urlc_layer_tput.dl_rlc_rate", "dl_rlc_rate")?.takeIf { it in 0..100_000_000L }?.let { wcdma.put("rlc_dl", it / 1e6) }
        m.atAny(b, "fdd_em_urlc_layer_tput.ul_rlc_rate", "ul_rlc_rate")?.takeIf { it in 0..50_000_000L }?.let { wcdma.put("rlc_ul", it / 1e6) }
    }

    /**
     * HSDPA from UL1_HSPA_INFO_GROUP_IND: "hsdpa" with "dc" while the secondary carrier is on, and the CQI and code
     * count of the primary carrier and, with DC, of the secondary ("cc", index 0 and 1). Returns the secondary carrier
     * (UARFCN, PSC) if DC is on and it is named.
     */
    private fun hspa(stats: Pair<MtkLayout.Message, ByteArray>?, wcdma: JSONObject): Pair<Int, Int>? {
        val (m, b) = stats ?: return null
        val dc = m.at(b, "secondary_hs_dsch_configuration_status.dc_on") == 1L
        fun carrier(prefix: String, index: Int): JSONObject? {
            val cqi = m.at(b, "$prefix.dsch_cqi_val")?.toInt()?.takeIf { it in 0..30 }
            val codes = m.at(b, "$prefix.dsch_code_num")?.toInt()?.takeIf { it in 1..15 }
            if (cqi == null && codes == null) return null
            return JSONObject().put("i", index).apply {
                cqi?.let { put("cqi", it.toDouble()) }
                codes?.let { put("codes", it.toDouble()) }
            }
        }
        val carriers = listOfNotNull(carrier("primary_hs_dsch_bler", 0), if (dc) carrier("secondary_hs_dsch_bler", 1) else null)
        if (!dc && carriers.isEmpty()) return null
        val hsdpa = JSONObject()
        if (dc) hsdpa.put("dc", true)
        carriers.firstOrNull { it.getInt("i") == 0 }?.let { p ->
            if (p.has("cqi")) hsdpa.put("cqi", p.getDouble("cqi"))
            if (p.has("codes")) hsdpa.put("codes", p.getDouble("codes"))
        }
        if (carriers.isNotEmpty()) hsdpa.put("cc", JSONArray(carriers))
        wcdma.put("hsdpa", hsdpa)
        if (!dc) return null
        val freq = m.at(b, "secondary_hs_dsch_configuration_status.dl_freq")?.toInt()?.takeIf { it in 1..16383 } ?: return null
        val psc = m.at(b, "secondary_hs_dsch_configuration_status.psc")?.toInt()?.takeIf { it in 0..511 } ?: return null
        return freq to psc
    }
}
