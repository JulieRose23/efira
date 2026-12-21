package com.efira.app.modem.log

import com.efira.app.modem.CellRole
import com.efira.app.modem.NetworkMode
import com.efira.app.modem.RadioCell
import com.efira.app.modem.RadioSnapshot
import com.efira.app.modem.Rat
import com.efira.app.modem.Reading
import com.efira.app.modem.SimRadio
import com.efira.app.modem.SourceKind
import com.efira.app.modem.qc.DiagStats
import org.json.JSONObject

/**
 * A reading from the values another recorder decoded on the phone, for a .trp without the modem's own packets. The raw log
 * converter (efira.raw.TrpValues) tells it as JSON: {"sims": [{"slot", "carrier", "mode", "cells":
 * [{"rat", "role", "mcc", "mnc", "tac", "id", "pci", "arfcn", "band", "khz", "rsrp", "rsrq", "rssi", "sinr", "cqi",
 * "beam"}…], "stats"}…]}; "stats" is a line of [DiagStats.toJson]'s form ("exact"), stored beside the cells as a MediaTek
 * reading's is.
 */
object RecordedReading {
    fun of(at: Long, told: String): Reading.Cells? {
        val list = JSONObject(told).optJSONArray("sims") ?: return null
        val sims = ArrayList<SimRadio>()
        val lines = LinkedHashMap<Int, String>()
        for (i in 0 until list.length()) {
            val o = list.getJSONObject(i)
            val slot = o.optInt("slot")
            val cells = o.optJSONArray("cells")?.let { cells -> (0 until cells.length()).mapNotNull { cell(cells.getJSONObject(it)) } }.orEmpty()
            val stats = o.optJSONObject("stats")
            sims += SimRadio(
                subscriptionId = slot + 1, slot = slot, carrier = o.optString("carrier"), mode = mode(o.optString("mode")), cells = cells,
                diag = stats?.let { line -> runCatching { DiagStats.parse(line) }.getOrNull() },
            )
            if (stats != null) lines[slot] = stats.toString()
        }
        if (sims.isEmpty()) return null
        return Reading.Cells(RadioSnapshot(SourceKind.RECORDED, at, sims), stats = lines)
    }

    private fun mode(name: String): NetworkMode = NetworkMode.entries.firstOrNull { it.name == name } ?: NetworkMode.NONE

    private fun cell(o: JSONObject): RadioCell? {
        val rat = Rat.entries.firstOrNull { it.name == o.optString("rat") } ?: return null
        val role = CellRole.entries.firstOrNull { it.name == o.optString("role") } ?: return null
        fun int(key: String): Int? = if (o.has(key)) o.optInt(key) else null
        fun level(key: String): Double? = if (o.has(key)) o.optDouble(key).takeIf { !it.isNaN() } else null
        fun text(key: String): String? = o.optString(key).ifEmpty { null }
        return RadioCell(
            rat = rat, role = role, mcc = text("mcc"), mnc = text("mnc"), tac = int("tac"), cellId = if (o.has("id")) o.optLong("id") else null,
            pci = int("pci"), arfcn = int("arfcn"), band = int("band"), bandwidthKhz = int("khz"),
            rsrp = level("rsrp"), rsrq = level("rsrq"), rssi = level("rssi"), sinr = level("sinr"),
            cqi = level("cqi")?.let { Math.round(it).toInt() }, beam = int("beam"),
        )
    }
}
