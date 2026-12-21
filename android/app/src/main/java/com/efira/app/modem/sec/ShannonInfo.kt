package com.efira.app.modem.sec

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.os.Process
import com.efira.app.modem.qc.RootShell
import java.io.File
import java.io.IOException

/** A carrier configuration from a Shannon modem's configuration pack (`cfg.db`), with its carrier and PLMNs. */
class ShannonCarrierConfig(val id: Int, val name: String, val carrier: String?, val plmns: List<String>)

/** One SIM's configuration: the carrier ID the modem runs and the one the SIM was matched to. */
class ShannonSimConfig(val slot: Int, val modemId: Int?, val simId: Int?)

/** A temperature sensor of the modem or its radio, °C. */
class ShannonTemperature(val sensor: String, val celsius: Double)

class ShannonModemInfo(
    val baseband: String,
    /** The vendor RIL's name and build (`gsm.version.ril-impl`). */
    val ril: String?,
    /** The telephony configuration pack's version (`cfgdb-…`). */
    val confpack: String?,
    val sims: List<ShannonSimConfig>,
    val temperatures: List<ShannonTemperature>,
    /** All carrier configurations in the pack, sorted by name, including the ones the SIMs run. */
    val configs: List<ShannonCarrierConfig>,
) {
    fun config(id: Int?): ShannonCarrierConfig? = id?.let { wanted -> configs.firstOrNull { it.id == wanted } }
}

/**
 * Reads what a Shannon modem reports beyond its NV (root, read-only): firmware, the carrier configuration the modem
 * runs per SIM (`vendor.ril.modem.cfg.carrier_id<N>`, the SIM's match `vendor.ril.sim.carrier_id<N>`) from the pack in
 * `/vendor/firmware/carrierconfig/cfg.db` (the Qualcomm MBN counterpart; a carrier without one runs
 * "wildcard"), and temperatures of the modem chip (cp_on_chip_*) and radio (rf1/rf2, power amplifier). The RIL picks
 * the configuration by SIM; nothing here changes it.
 */
object ShannonInfo {
    @Synchronized
    fun read(context: Context): ShannonModemInfo {
        val copy = File(context.cacheDir, "shannon_cfg.db")
        copy.delete()
        val uid = Process.myUid()
        val result = RootShell.run(
            """
            echo "baseband ${'$'}(getprop gsm.version.baseband)"
            echo "ril ${'$'}(getprop gsm.version.ril-impl)"
            for i in 0 1; do echo "sim ${'$'}i ${'$'}(getprop vendor.ril.modem.cfg.carrier_id${'$'}i) ${'$'}(getprop vendor.ril.sim.carrier_id${'$'}i)"; done
            for z in /sys/class/thermal/thermal_zone*; do t=${'$'}(cat ${'$'}z/type 2>/dev/null); case "${'$'}t" in cp_on_chip_*|rf*_therm|rfpa_therm) echo "temp ${'$'}t ${'$'}(cat ${'$'}z/temp)";; esac; done
            d=${'$'}(getprop persist.vendor.radio.config.carrier_config_dir); [ -z "${'$'}d" ] && d=/vendor/firmware/carrierconfig
            cp "${'$'}d/cfg.db" '${copy.absolutePath}' && chown $uid:$uid '${copy.absolutePath}' && echo "db ok"
            """.trimIndent(),
            30_000,
        ) ?: throw IOException("root did not answer")
        val lines = result.out.lines().map { it.trim() }
        val sims = lines.filter { it.startsWith("sim ") }.mapNotNull { line ->
            val parts = line.split(' ')
            val slot = parts.getOrNull(1)?.toIntOrNull() ?: return@mapNotNull null
            ShannonSimConfig(slot, parts.getOrNull(2)?.toIntOrNull()?.takeIf { it >= 0 }, parts.getOrNull(3)?.toIntOrNull()?.takeIf { it >= 0 })
        }.filter { it.modemId != null || it.simId != null }
        val temperatures = lines.filter { it.startsWith("temp ") }.mapNotNull { line ->
            val parts = line.split(' ')
            val milli = parts.getOrNull(2)?.toDoubleOrNull() ?: return@mapNotNull null
            ShannonTemperature(parts[1], milli / 1000.0)
        }.sortedBy { it.sensor }
        var confpack: String? = null
        val configs = ArrayList<ShannonCarrierConfig>()
        if ("db ok" in lines) {
            try {
                SQLiteDatabase.openDatabase(copy.absolutePath, null, SQLiteDatabase.OPEN_READONLY).use { db ->
                    db.rawQuery("SELECT version FROM versions WHERE name = 'confpack'", null).use { if (it.moveToFirst()) confpack = it.getString(0) }
                    val plmns = HashMap<Int, MutableSet<String>>()
                    db.rawQuery("SELECT carrier_id, mccmnc FROM carrier_info", null).use { c ->
                        while (c.moveToNext()) plmns.getOrPut(c.getInt(0)) { sortedSetOf() } += c.getString(1)
                    }
                    db.rawQuery("SELECT f.carrier_id, f.name, n.name FROM confnames f LEFT JOIN carrier_name n ON n.carrier_id = f.carrier_id ORDER BY f.name", null).use { c ->
                        while (c.moveToNext()) configs += ShannonCarrierConfig(c.getInt(0), c.getString(1), c.getString(2), plmns[c.getInt(0)].orEmpty().toList())
                    }
                }
            } finally {
                copy.delete()
            }
        }
        // One firmware name per SIM, the same for both.
        val baseband = lines.firstOrNull { it.startsWith("baseband ") }?.removePrefix("baseband ").orEmpty().split(',').map { it.trim() }.filter { it.isNotEmpty() }.distinct().joinToString(", ")
        val ril = lines.firstOrNull { it.startsWith("ril ") }?.removePrefix("ril ")?.trim()?.ifEmpty { null }
        return ShannonModemInfo(baseband, ril, confpack, sims, temperatures, configs)
    }
}
