package com.efira.app.modem

import android.annotation.SuppressLint
import android.content.Context
import android.location.GnssMeasurementsEvent
import android.location.GnssStatus
import android.location.Location
import android.location.LocationManager
import android.location.OnNmeaMessageListener
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.core.location.LocationListenerCompat
import com.efira.app.R
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import java.util.concurrent.Executors

/** One constellation on one band: satellites seen and used, mean C/N0 of the strongest few. */
data class GnssBand(val system: String, val band: String, val seen: Int, val used: Int, val cn0: Double?)

/** Receiver gain on a band (AGC, dB) and this phone's usual clear-sky gain there. */
data class GnssGain(val system: String, val band: String, val levelDb: Double, val usualDb: Double?)

/**
 * One satellite on one band, from GnssStatus: [svid] is its number in the constellation, [cn0] is at the antenna and
 * [basebandCn0] after the chip's processing (Android 11+). Elevation and azimuth in degrees.
 */
data class GnssSat(
    val system: String,
    val svid: Int,
    val band: String,
    val frequencyMhz: Double?,
    val cn0: Double,
    val basebandCn0: Double?,
    val elevation: Float,
    val azimuth: Float,
    val used: Boolean,
    val almanac: Boolean,
    val ephemeris: Boolean,
)

/**
 * Fix details from NMEA: dilutions of precision and fix type (1 none, 2 2D, 3 3D) from GSA; quality (0 none, 1 GNSS,
 * 2 DGNSS/SBAS, 4 RTK fixed, 5 RTK float, 6 dead reckoning) and geoid height above the ellipsoid (metres) from GGA.
 */
data class GnssNmea(val pdop: Double?, val hdop: Double?, val vdop: Double?, val fixType: Int?, val quality: Int?, val geoidM: Double?)

/** The receiver: Android's model name, hardware year and GnssCapabilities (string resources). */
data class GnssReceiver(val model: String?, val year: Int?, val capabilities: List<Int>)

/** Current GNSS state: signals, gains, last fix. */
data class GnssState(
    val bands: List<GnssBand>,
    val gains: List<GnssGain>,
    val fix: Location?,
    /** The fix's GNSS time ([Location.getTime]) minus the phone's clock at that moment, seconds. */
    val clockGapS: Long?,
    val sats: List<GnssSat> = emptyList(),
    /** Time to first fix since the receiver started, if it started while observed. */
    val ttffMs: Int? = null,
    val nmea: GnssNmea? = null,
    /** GPS leap seconds over UTC, from the measurement clock. */
    val leapSeconds: Int? = null,
    /** When the last fix arrived (phone clock). */
    val fixAt: Long? = null,
    /** The fix's GNSS time against network time; null when that is not known. */
    val clock: SkyClock.Gap? = null,
)

/**
 * The GNSS receiver through Android (any phone, no root): satellites by constellation and band with C/N0, per-band AGC
 * where the chip reports it, and the fix. Collecting keeps the receiver on. Each band's clear-sky gain (strong C/N0) is
 * learnt and kept ([prefs]), so a drop in gain, the receiver reacting to noise, points to jamming.
 */
class GnssWatch(private val context: Context) {
    private val prefs = context.getSharedPreferences("gnss_gain", Context.MODE_PRIVATE)

    @SuppressLint("MissingPermission")
    fun states(): Flow<GnssState> = callbackFlow {
        val manager = context.getSystemService(LocationManager::class.java) ?: run { close(); return@callbackFlow }
        val executor = Executors.newSingleThreadExecutor()
        var status: GnssStatus? = null
        var gains: List<GnssGain> = emptyList()
        var fix: Location? = null
        var fixAt: Long? = null
        var clockGapS: Long? = null
        var clock: SkyClock.Gap? = null
        var ttff: Int? = null
        var leap: Int? = null
        var nmea = NmeaReader()
        fun emit() {
            trySend(
                GnssState(
                    bands(status), gains, fix, clockGapS,
                    sats = sats(status), ttffMs = ttff, nmea = nmea.state(), leapSeconds = leap, fixAt = fixAt, clock = clock,
                ),
            )
        }
        val statusCallback = object : GnssStatus.Callback() {
            override fun onSatelliteStatusChanged(value: GnssStatus) {
                status = value
                emit()
            }

            override fun onFirstFix(ttffMillis: Int) {
                ttff = ttffMillis
            }

            override fun onStarted() {
                ttff = null
                nmea = NmeaReader()
            }
        }
        val measurementCallback = object : GnssMeasurementsEvent.Callback() {
            override fun onGnssMeasurementsReceived(event: GnssMeasurementsEvent) {
                gains = gainsOf(event)
                if (event.clock.hasLeapSecond()) leap = event.clock.leapSecond
                emit()
            }
        }
        val nmeaListener = OnNmeaMessageListener { message, _ -> nmea.read(message) }
        // Compat listener: before Android 11 the platform's provider callbacks have no default bodies.
        val listener = LocationListenerCompat { location ->
            fix = location
            fixAt = System.currentTimeMillis()
            // At the fix's own moment: without new ones it would seem to run away.
            clockGapS = (location.time - (System.currentTimeMillis() - (SystemClock.elapsedRealtimeNanos() - location.elapsedRealtimeNanos) / 1_000_000)) / 1000
            clock = SkyClock.gap(context, location)
            emit()
        }
        try {
            // Executor overloads are Android 11+; Android 10 has only the Handler ones (NoSuchMethodError otherwise).
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                manager.registerGnssStatusCallback(executor, statusCallback)
                manager.registerGnssMeasurementsCallback(executor, measurementCallback)
                manager.addNmeaListener(executor, nmeaListener)
            } else {
                val main = Handler(Looper.getMainLooper())
                manager.registerGnssStatusCallback(statusCallback, main)
                manager.registerGnssMeasurementsCallback(measurementCallback, main)
                manager.addNmeaListener(nmeaListener, main)
            }
            manager.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1_000L, 0f, listener, Looper.getMainLooper())
        } catch (_: SecurityException) {
            close()
        }
        awaitClose {
            runCatching { manager.unregisterGnssStatusCallback(statusCallback) }
            runCatching { manager.unregisterGnssMeasurementsCallback(measurementCallback) }
            runCatching { manager.removeNmeaListener(nmeaListener) }
            runCatching { manager.removeUpdates(listener) }
            executor.shutdown()
        }
    }

    /** The receiver's model, year and capabilities as Android reports them (null where it does not). */
    fun receiver(): GnssReceiver {
        val manager = context.getSystemService(LocationManager::class.java) ?: return GnssReceiver(null, null, emptyList())
        val model = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) manager.gnssHardwareModelName else null
        val year = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) manager.gnssYearOfHardware.takeIf { it > 0 } else null
        val abilities = ArrayList<Int>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val caps = manager.gnssCapabilities
            if (caps.hasMeasurements()) abilities += R.string.gps_cap_measurements
            if (caps.hasNavigationMessages()) abilities += R.string.gps_cap_navigation
            if (caps.hasAntennaInfo()) abilities += R.string.gps_cap_antenna
            if (caps.hasMeasurementCorrections()) abilities += R.string.gps_cap_corrections
            if (caps.hasSatelliteBlocklist()) abilities += R.string.gps_cap_blocklist
            if (caps.hasGeofencing()) abilities += R.string.gps_cap_geofencing
            if (caps.hasLowPowerMode()) abilities += R.string.gps_cap_low_power
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                if (caps.hasSatellitePvt()) abilities += R.string.gps_cap_pvt
                if (caps.hasMeasurementCorrelationVectors()) abilities += R.string.gps_cap_correlation
                if (caps.hasPowerTotal()) abilities += R.string.gps_cap_power
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && caps.hasAccumulatedDeltaRange() == android.location.GnssCapabilities.CAPABILITY_SUPPORTED) {
                abilities += R.string.gps_cap_adr
            }
        }
        return GnssReceiver(model?.takeIf { it.isNotBlank() }, year, abilities)
    }

    /** All satellites on all bands, ordered by constellation, then number. */
    private fun sats(status: GnssStatus?): List<GnssSat> {
        status ?: return emptyList()
        return (0 until status.satelliteCount).map { i ->
            val frequency = if (status.hasCarrierFrequencyHz(i)) status.getCarrierFrequencyHz(i).toDouble() else null
            GnssSat(
                system = system(status.getConstellationType(i)),
                svid = status.getSvid(i),
                band = band(frequency),
                frequencyMhz = frequency?.let { it / 1e6 },
                cn0 = status.getCn0DbHz(i).toDouble(),
                basebandCn0 = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && status.hasBasebandCn0DbHz(i)) status.getBasebandCn0DbHz(i).toDouble() else null,
                elevation = status.getElevationDegrees(i),
                azimuth = status.getAzimuthDegrees(i),
                used = status.usedInFix(i),
                almanac = status.hasAlmanacData(i),
                ephemeris = status.hasEphemerisData(i),
            )
        }.sortedWith(compareBy({ ORDER.indexOf(it.system).let { i -> if (i < 0) 99 else i } }, { it.svid }, { it.band }))
    }

    /** Satellites by constellation and band (from the carrier frequency), with the mean C/N0 of the four strongest. */
    private fun bands(status: GnssStatus?): List<GnssBand> {
        status ?: return emptyList()
        data class Sat(val system: String, val band: String, val cn0: Double, val used: Boolean)
        val sats = (0 until status.satelliteCount).map { i ->
            val frequency = if (status.hasCarrierFrequencyHz(i)) status.getCarrierFrequencyHz(i).toDouble() else null
            Sat(system(status.getConstellationType(i)), band(frequency), status.getCn0DbHz(i).toDouble(), status.usedInFix(i))
        }
        return sats.groupBy { it.system to it.band }.map { (key, list) ->
            val strong = list.map { it.cn0 }.filter { it > 0 }.sortedDescending().take(4)
            GnssBand(key.first, key.second, list.size, list.count { it.used }, strong.takeIf { it.isNotEmpty() }?.average())
        }.sortedWith(compareBy({ ORDER.indexOf(it.system).let { i -> if (i < 0) 99 else i } }, { it.band }))
    }

    /** AGC per constellation and band, from Android 13's list or else the measurements, with the usual level. */
    @Suppress("DEPRECATION")
    private fun gainsOf(event: GnssMeasurementsEvent): List<GnssGain> {
        val levels = HashMap<Pair<String, String>, MutableList<Double>>()
        val strength = HashMap<Pair<String, String>, MutableList<Double>>()
        if (Build.VERSION.SDK_INT >= 33) {
            for (gain in event.gnssAutomaticGainControls) {
                levels.getOrPut(system(gain.constellationType) to band(gain.carrierFrequencyHz.toDouble())) { ArrayList() } += gain.levelDb
            }
        }
        for (measurement in event.measurements) {
            val key = system(measurement.constellationType) to band(if (measurement.hasCarrierFrequencyHz()) measurement.carrierFrequencyHz.toDouble() else null)
            if (Build.VERSION.SDK_INT < 33 && measurement.hasAutomaticGainControlLevelDb()) levels.getOrPut(key) { ArrayList() } += measurement.automaticGainControlLevelDb
            strength.getOrPut(key) { ArrayList() } += measurement.cn0DbHz
        }
        return levels.map { (key, values) ->
            val level = values.average()
            val name = "${key.first}_${key.second}"
            // Clear sky (strongest signals at 35 dB-Hz or more): the current gain is this phone's usual one.
            val clear = strength[key].orEmpty().sortedDescending().take(4).let { it.size >= 3 && it.average() >= CLEAR_CN0 }
            val usual = if (prefs.contains(name)) prefs.getFloat(name, 0f).toDouble() else null
            if (clear) {
                val learnt = usual?.let { it + (level - it) * LEARN } ?: level
                prefs.edit().putFloat(name, learnt.toFloat()).apply()
            }
            GnssGain(key.first, key.second, level, usual)
        }.sortedWith(compareBy({ ORDER.indexOf(it.system).let { i -> if (i < 0) 99 else i } }, { it.band }))
    }

    companion object {
        private val ORDER = listOf("GPS", "Galileo", "GLONASS", "BeiDou", "QZSS", "NavIC", "SBAS")
        private const val CLEAR_CN0 = 35.0
        private const val LEARN = 0.05

        fun system(type: Int): String = when (type) {
            GnssStatus.CONSTELLATION_GPS -> "GPS"
            GnssStatus.CONSTELLATION_GALILEO -> "Galileo"
            GnssStatus.CONSTELLATION_GLONASS -> "GLONASS"
            GnssStatus.CONSTELLATION_BEIDOU -> "BeiDou"
            GnssStatus.CONSTELLATION_QZSS -> "QZSS"
            GnssStatus.CONSTELLATION_IRNSS -> "NavIC"
            GnssStatus.CONSTELLATION_SBAS -> "SBAS"
            else -> "?"
        }

        /**
         * Band by carrier frequency: "L5" around 1176 MHz (GPS L5, Galileo E5a, BeiDou B2a), "L2" for 1189–1300 MHz
         * (GLONASS G2, Galileo E5b, BeiDou B2I, GPS L2), else "L1" (L1/E1/B1/G1, 1559–1610 MHz).
         */
        fun band(frequencyHz: Double?): String = when {
            frequencyHz == null || frequencyHz >= 1_300e6 -> "L1"
            frequencyHz < 1_189e6 -> "L5"
            else -> "L2"
        }

        /** Metres between two points (haversine). */
        fun distance(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
            val r = 6_371_000.0
            val dLat = Math.toRadians(lat2 - lat1)
            val dLon = Math.toRadians(lon2 - lon1)
            val a = Math.sin(dLat / 2).let { it * it } + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2)) * Math.sin(dLon / 2).let { it * it }
            return 2 * r * Math.asin(Math.sqrt(a))
        }
    }
}

/**
 * Parses NMEA sentences (any talker: GP, GL, GA, GB, GN …) for what Location lacks: DOPs and fix type from GSA, fix
 * quality and geoid height from GGA.
 */
internal class NmeaReader {
    @Volatile private var pdop: Double? = null
    @Volatile private var hdop: Double? = null
    @Volatile private var vdop: Double? = null
    @Volatile private var fixType: Int? = null
    @Volatile private var quality: Int? = null
    @Volatile private var geoid: Double? = null

    fun read(sentence: String) {
        val body = sentence.trim().substringBefore('*')
        if (body.length < 7 || body[0] != '$') return
        val fields = body.split(',')
        when (fields[0].takeLast(3)) {
            "GSA" -> if (fields.size >= 18) {
                fixType = fields[2].toIntOrNull()
                pdop = fields[15].toDoubleOrNull()
                hdop = fields[16].toDoubleOrNull()
                vdop = fields[17].toDoubleOrNull()
            }
            "GGA" -> if (fields.size >= 12) {
                quality = fields[6].toIntOrNull()
                geoid = fields[11].toDoubleOrNull()
                fields[8].toDoubleOrNull()?.let { if (hdop == null) hdop = it }
            }
        }
    }

    fun state(): GnssNmea? =
        if (pdop == null && hdop == null && vdop == null && fixType == null && quality == null && geoid == null) null
        else GnssNmea(pdop, hdop, vdop, fixType, quality, geoid)
}
