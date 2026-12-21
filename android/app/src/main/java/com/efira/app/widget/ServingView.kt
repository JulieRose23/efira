package com.efira.app.widget

import com.efira.app.R
import com.efira.app.modem.Blocked
import com.efira.app.modem.ModemState
import com.efira.app.modem.NetworkMode
import com.efira.app.modem.RadioCell
import com.efira.app.modem.Rat
import com.efira.app.ui.modem.modeTitle
import com.efira.app.ui.modem.networkName
import org.json.JSONArray
import org.json.JSONObject

/** Why a widget has no cell to show, and the text shown instead. */
internal enum class NoCell(val text: Int) {
    READING(R.string.widget_reading),
    PERMISSION(R.string.widget_permission),
    LOCATION_OFF(R.string.widget_location_off),
    NO_SIM(R.string.widget_no_sim),
    NO_SERVICE(R.string.widget_no_service),
}

/** A carrier beside the serving cell: an LTE SCell, NR beside its LTE anchor, an NR SCell. */
internal class CarrierView(val rat: Rat, val band: String?, val mhz: Int?, val pci: Int?, val level: Double?, val sinr: Double?)

/**
 * A reading flattened for the serving-cell widgets: the SIM the modem page opens on (the mobile data SIM, else the
 * first with a serving cell) and its cells. Stored as JSON so a widget drawn while nothing reads shows the last one
 * ([ModemWidgets]). Identities are stored in full and hidden at draw time.
 */
internal class ServingView(
    /** When it was read, System.currentTimeMillis(). */
    val at: Long,
    val none: NoCell?,
    /** The SIM's slot, from 0 (−1 not known), and how many SIMs the reading has. */
    val slot: Int,
    val sims: Int,
    /** The SIM's network and mode as the modem page titles it ("NR-NSA", "LTE"), with aggregation ("3+3CA"). */
    val network: String?,
    val mode: String?,
    val aggregation: String?,
    val rat: Rat?,
    val band: String?,
    val arfcn: Int?,
    val pci: Int?,
    val tac: Int?,
    /** Cell identity as written: "123456 / 3" (eNB and cell, as in the panel), the NCI, or the CID. */
    val identity: String?,
    /** RSRP (LTE, NR), RSCP (UMTS), RxLev (GSM). */
    val level: Double?,
    val sinr: Double?,
    val rsrq: Double?,
    /** The site from the loaded site files that names the cell, and the phone's distance to it. */
    val site: String?,
    val siteM: Double?,
    val carriers: List<CarrierView>,
    /** That site's place is approximate. */
    val siteAbout: Boolean = false,
) {
    /** Everything the widget draws, without the time: an equal value needs no redraw. */
    fun drawn(): String = toJson().apply { remove("at") }.toString()

    fun toJson(): JSONObject = JSONObject().apply {
        put("at", at)
        putOpt("none", none?.name)
        put("slot", slot)
        put("sims", sims)
        putOpt("network", network)
        putOpt("mode", mode)
        putOpt("aggregation", aggregation)
        putOpt("rat", rat?.name)
        putOpt("band", band)
        putOpt("arfcn", arfcn)
        putOpt("pci", pci)
        putOpt("tac", tac)
        putOpt("identity", identity)
        putOpt("level", level?.takeIf { it.isFinite() })
        putOpt("sinr", sinr?.takeIf { it.isFinite() })
        putOpt("rsrq", rsrq?.takeIf { it.isFinite() })
        putOpt("site", site)
        putOpt("siteM", siteM?.takeIf { it.isFinite() })
        if (siteAbout) put("siteAbout", true)
        put("carriers", JSONArray(carriers.map { carrier ->
            JSONObject().apply {
                put("rat", carrier.rat.name)
                putOpt("band", carrier.band)
                putOpt("mhz", carrier.mhz)
                putOpt("pci", carrier.pci)
                putOpt("level", carrier.level?.takeIf { it.isFinite() })
                putOpt("sinr", carrier.sinr?.takeIf { it.isFinite() })
            }
        }))
    }

    companion object {
        /** [dataSlot]: the mobile data SIM (SimControl.dataSlot), used if it has a serving cell. */
        fun of(state: ModemState, dataSlot: Int? = null): ServingView {
            val sim = state.sims.firstOrNull { it.sim.slot == dataSlot && it.primary != null }
                ?: state.sims.firstOrNull { it.primary != null } ?: state.sims.firstOrNull()
            val title = sim?.let { modeTitle(it, state.source) }
            val none = when {
                state.blocked == Blocked.PERMISSION -> NoCell.PERMISSION
                state.blocked == Blocked.LOCATION_OFF -> NoCell.LOCATION_OFF
                state.blocked == Blocked.NO_SIM -> NoCell.NO_SIM
                state.waiting -> NoCell.READING
                sim == null -> NoCell.NO_SIM
                sim.primary == null -> NoCell.NO_SERVICE
                else -> null
            }
            val primary = sim?.primary
            val cell = primary?.cell
            return ServingView(
                at = state.takenAt.takeIf { it > 0 } ?: System.currentTimeMillis(),
                none = none,
                slot = sim?.sim?.slot ?: -1,
                sims = state.sims.size,
                network = sim?.let(::networkName),
                mode = title?.mode ?: sim?.sim?.mode?.takeIf { it != NetworkMode.NONE }?.label,
                aggregation = title?.aggregation,
                rat = cell?.rat,
                band = cell?.bandName,
                arfcn = cell?.arfcn,
                pci = cell?.pci,
                tac = cell?.tac,
                identity = cell?.let(::identityOf),
                level = cell?.let(::levelOf),
                sinr = cell?.let(::sinrOf),
                rsrq = cell?.rsrq,
                site = primary?.file?.site?.name?.ifBlank { null },
                siteM = primary?.file?.distanceM,
                siteAbout = primary?.file?.site?.approximate == true,
                carriers = sim?.secondary.orEmpty().map { resolved ->
                    val carrier = resolved.cell
                    CarrierView(carrier.rat, carrier.bandName, carrier.bandwidthKhz?.let { it / 1000 }, carrier.pci, levelOf(carrier), sinrOf(carrier))
                },
            )
        }

        fun fromJson(json: JSONObject): ServingView {
            fun JSONObject.text(key: String) = if (has(key)) optString(key).ifEmpty { null } else null
            fun JSONObject.int(key: String) = if (has(key)) optInt(key) else null
            fun JSONObject.number(key: String) = if (has(key)) optDouble(key).takeIf { !it.isNaN() } else null
            fun rat(name: String?) = name?.let { runCatching { Rat.valueOf(it) }.getOrNull() }
            val carriers = json.optJSONArray("carriers")
            return ServingView(
                at = json.optLong("at"),
                none = json.text("none")?.let { runCatching { NoCell.valueOf(it) }.getOrNull() },
                slot = json.optInt("slot", -1),
                sims = json.optInt("sims"),
                network = json.text("network"),
                mode = json.text("mode"),
                aggregation = json.text("aggregation"),
                rat = rat(json.text("rat")),
                band = json.text("band"),
                arfcn = json.int("arfcn"),
                pci = json.int("pci"),
                tac = json.int("tac"),
                identity = json.text("identity"),
                level = json.number("level"),
                sinr = json.number("sinr"),
                rsrq = json.number("rsrq"),
                site = json.text("site"),
                siteM = json.number("siteM"),
                siteAbout = json.optBoolean("siteAbout"),
                carriers = (0 until (carriers?.length() ?: 0)).mapNotNull { index ->
                    val item = carriers?.optJSONObject(index) ?: return@mapNotNull null
                    CarrierView(rat(item.text("rat")) ?: return@mapNotNull null, item.text("band"), item.int("mhz"), item.int("pci"), item.number("level"), item.number("sinr"))
                },
            )
        }

        /** The level metric of a cell's technology: RSRP (NR: SS, else CSI), RSCP, RSSI, RxLev. */
        fun levelOf(cell: RadioCell): Double? = when (cell.rat) {
            Rat.LTE, Rat.WCDMA -> cell.rsrp
            Rat.NR -> cell.rsrp ?: cell.csiRsrp
            Rat.GSM, Rat.CDMA, Rat.EVDO -> cell.rssi ?: cell.rsrp
        }

        /** SINR where the technology has one (NR: SS, else CSI; 1xEV pilot SINR). */
        fun sinrOf(cell: RadioCell): Double? = when (cell.rat) {
            Rat.LTE, Rat.EVDO -> cell.sinr
            Rat.NR -> cell.sinr ?: cell.csiSinr
            else -> null
        }

        private fun identityOf(cell: RadioCell): String? = when (cell.rat) {
            Rat.LTE -> cell.enb?.let { enb -> cell.localCell?.let { "$enb / $it" } ?: "$enb" }
            else -> cell.cellId?.takeIf { it >= 0 }?.toString()
        }
    }
}
