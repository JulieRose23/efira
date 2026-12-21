package com.efira.app.speedtest

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.SystemClock
import android.security.NetworkSecurityPolicy
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.telephony.SubscriptionManager
import com.efira.app.BuildConfig
import com.efira.app.modem.ModemMonitor
import com.efira.app.modem.ModemState
import com.efira.app.modem.Rat
import com.efira.app.modem.SimSlots
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import java.io.File
import java.io.IOException
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.net.SocketFactory
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

enum class Phase { IDLE, CONNECTING, PING, DOWNLOAD, UPLOAD, DONE, FAILED }

enum class Transport(val key: String) {
    CELLULAR("cellular"), WIFI("wifi"), OTHER("other");

    companion object {
        fun ofKey(key: String?): Transport = entries.firstOrNull { it.key == key } ?: OTHER
    }
}

/** Why a test did not finish. */
/**
 * Why a test failed. [DAILY_LIMIT]: the provider's tests a day are used up (the failure's detail is when the next one
 * may start, epoch ms); [CONSENT]: its terms were not agreed to on this phone.
 */
/** Why a test ended early. LOCAL_NETWORK: Android closed the server's address to the app ([LocalNetwork]). */
enum class Failure { STOPPED, NO_CELLULAR, NO_NETWORK, SERVER, VPN, LOCAL_NETWORK, RATE_LIMITED, DAILY_LIMIT, CONSENT }

enum class SpeedUnit(val key: String, val bitsPerUnit: Double) {
    MBIT("mbit", 1e6), MBYTE("mbyte", 8e6);

    companion object {
        fun ofKey(key: String?): SpeedUnit = entries.firstOrNull { it.key == key } ?: MBIT
    }
}

/** Speed test options, saved between runs. */
data class SpeedOptions(
    /** Test over mobile data even while Wi-Fi is on. */
    val cellularOnly: Boolean = true,
    /** Parallel connections, or [AUTO_STREAMS]: many at once, more while the speed still grows. */
    val streams: Int = AUTO_STREAMS,
    /** Download seconds: at least the lower bound, at most the upper; in between it ends once the speed settles. */
    val down: IntRange = DEFAULT_SECONDS,
    val up: IntRange = DEFAULT_SECONDS,
    val unit: SpeedUnit = SpeedUnit.MBIT,
    /** Speedometer maximum in [unit]; 0 = grows with the speed. */
    val scale: Int = 0,
    /** Tests one after another until stopped ([SpeedSeries]). */
    val repeat: Boolean = false,
    /** [repeat]: seconds between two tests. */
    val pause: Int = DEFAULT_PAUSE,
    /** [repeat]: the series ends once it has moved this many GB (decimal, as operators count); 0 = no limit. */
    val limitGb: Int = DEFAULT_LIMIT_GB,
) {
    fun overLimit(bytes: Long): Boolean = limitGb > 0 && bytes >= limitGb * 1_000_000_000L

    /** Switches the unit, keeping the scale's position among the choices (Mbps 1000 → MB/s 100). */
    fun withUnit(value: SpeedUnit): SpeedOptions {
        if (value == unit) return this
        val at = scales(unit).indexOf(scale).coerceAtLeast(0)
        return copy(unit = value, scale = scales(value)[at])
    }

    companion object {
        const val AUTO_STREAMS = 0

        /** Preset counts; any other in [STREAMS_TYPED] is allowed too. */
        val STREAMS = listOf(AUTO_STREAMS, 1, 4, 8, 16)
        val STREAMS_TYPED = 1..64

        /** Speedometer scales in [unit], 0 (auto) first; both units span similar speeds (500 MB/s = 4 Gbps). */
        fun scales(unit: SpeedUnit): List<Int> = when (unit) {
            SpeedUnit.MBIT -> listOf(0, 100, 500, 1000, 2000, 5000)
            SpeedUnit.MBYTE -> listOf(0, 10, 50, 100, 250, 500)
        }

        /** A stored scale, snapped down to one of [unit]'s choices. */
        fun scale(value: Int, unit: SpeedUnit): Int = scales(unit).lastOrNull { it <= value } ?: 0

        /** Slider range for durations, seconds; typed values may go up to [SECONDS_TYPED] (an hour, for scripts). */
        val SECONDS = 3..120
        val SECONDS_TYPED = 3..3600
        val DEFAULT_SECONDS = 5..15

        /** Preset pauses and data limits of a series, 0 (none) first; any other in the typed ranges is allowed too. */
        val PAUSES = listOf(0, 5, 15, 30, 60)
        val PAUSES_TYPED = 0..3600
        const val DEFAULT_PAUSE = 5
        val LIMITS_GB = listOf(0, 1, 5, 10, 50)
        val LIMITS_GB_TYPED = 0..1000
        const val DEFAULT_LIMIT_GB = 10

        fun seconds(min: Int, max: Int): IntRange {
            val low = min.coerceIn(SECONDS_TYPED)
            return low..max.coerceIn(low, SECONDS_TYPED.last)
        }

        fun streams(value: Int): Int = if (value == AUTO_STREAMS || value in STREAMS_TYPED) value else AUTO_STREAMS
    }
}

/** The data SIM's serving cell, as read from the modem during a test. */
class TestCell(
    val rat: Rat,
    /** "LTE-A", "5G NSA"… (NetworkMode.label). */
    val mode: String?,
    val slot: Int,
    val operator: String?,
    val band: String?,
    /** NR band alongside LTE in NSA, e.g. "n78". */
    val nrBand: String?,
    val arfcn: Int?,
    val pci: Int?,
    val enb: Int?,
    val localCell: Int?,
    val cellId: Long?,
    val rsrp: Double?,
    val sinr: Double?,
    /** Site name from imported cell files. */
    val station: String?,
    /** All carriers' bands ("B3", "n78"): PCell, LTE SCells, then NR; older results have only [band] and [nrBand]. */
    val bands: List<String> = emptyList(),
    /** The SIM's network name ("Telekom.de", "vodafone.de"); null in older results. */
    val network: String? = null,
    /** NR carriers in [bands] that belong to the NR-DC secondary group (B825's second list). */
    val scg: Int = 0,
) {
    val key: String get() = "$rat/$arfcn/$pci/$cellId"

    /** This reading with [other]'s carriers (mode, bands, SCG count). */
    fun withCarriersOf(other: TestCell) =
        TestCell(rat, other.mode, slot, operator, band, other.nrBand, arfcn, pci, enb, localCell, cellId, rsrp, sinr, station, other.bands, network ?: other.network, other.scg)

    fun toJson(): JsonObject = buildJsonObject {
        put("rat", rat.name)
        mode?.let { put("mode", it) }
        put("slot", slot)
        operator?.let { put("operator", it) }
        band?.let { put("band", it) }
        nrBand?.let { put("nrBand", it) }
        arfcn?.let { put("arfcn", it) }
        pci?.let { put("pci", it) }
        enb?.let { put("enb", it) }
        localCell?.let { put("localCell", it) }
        cellId?.let { put("cellId", it) }
        rsrp?.let { put("rsrp", it) }
        sinr?.let { put("sinr", it) }
        station?.let { put("station", it) }
        if (bands.isNotEmpty()) put("bands", buildJsonArray { bands.forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) } })
        network?.let { put("network", it) }
        if (scg > 0) put("scg", scg)
    }

    companion object {
        fun fromJson(json: JsonObject): TestCell? {
            val rat = runCatching { Rat.valueOf(json["rat"]!!.jsonPrimitive.content) }.getOrNull() ?: return null
            fun s(name: String) = json[name]?.jsonPrimitive?.content
            fun i(name: String) = json[name]?.jsonPrimitive?.intOrNull
            fun d(name: String) = json[name]?.jsonPrimitive?.doubleOrNull
            return TestCell(
                rat, s("mode"), i("slot") ?: 0, s("operator"), s("band"), s("nrBand"), i("arfcn"), i("pci"), i("enb"), i("localCell"),
                json["cellId"]?.jsonPrimitive?.longOrNull, d("rsrp"), d("sinr"), s("station"),
                (json["bands"] as? JsonArray)?.mapNotNull { runCatching { it.jsonPrimitive.content }.getOrNull() }.orEmpty(),
                s("network"), i("scg") ?: 0,
            )
        }

        /** The data SIM's serving cell in [state], or null if there is none. */
        fun of(state: ModemState, subscription: Int, slot: Int): TestCell? {
            val sim = state.sims.firstOrNull { subscription >= 0 && it.sim.subscriptionId == subscription }
                ?: state.sims.firstOrNull { slot >= 0 && it.sim.slot == slot }
                ?: state.sims.singleOrNull()
                ?: return null
            val primary = sim.primary ?: return null
            val cell = primary.cell
            val band = cell.bandName
            val secondary = sim.secondary.map { it.cell }.sortedBy { if (it.rat == Rat.NR) 1 else 0 }
            return TestCell(
                rat = cell.rat,
                mode = sim.sim.mode.label,
                slot = sim.sim.slot,
                operator = (sim.operator ?: cell.operator)?.key,
                band = band,
                nrBand = if (cell.rat == Rat.LTE) sim.secondary.firstOrNull { it.cell.rat == Rat.NR }?.cell?.bandName else null,
                arfcn = cell.arfcn,
                pci = cell.pci,
                enb = cell.enb,
                localCell = cell.localCell,
                cellId = cell.cellId,
                rsrp = cell.rsrp ?: cell.rssi,
                sinr = cell.sinr,
                station = primary.file?.site?.name?.ifBlank { null },
                bands = listOfNotNull(band) + secondary.mapNotNull { it.bandName },
                network = sim.operator?.title ?: sim.sim.carrier.ifBlank { null },
                scg = if (cell.rat == Rat.NR) sim.sim.diag?.nr.orEmpty().count { it.scg } else 0,
            )
        }
    }
}

/** Time and bytes a test spent on one serving cell, per direction; a handover splits a test across cells. */
class CellShare(val cell: TestCell, val downMs: Long, val downBytes: Long, val upMs: Long, val upBytes: Long) {
    val ms: Long get() = downMs + upMs

    /** Average speed per direction, bits/s (bytes over time); null under [SPEED_MS]. */
    val downBps: Double? get() = if (downMs >= SPEED_MS) downBytes * 8_000.0 / downMs else null
    val upBps: Double? get() = if (upMs >= SPEED_MS) upBytes * 8_000.0 / upMs else null

    fun toJson(): JsonObject = buildJsonObject {
        put("cell", cell.toJson())
        if (downMs > 0) {
            put("downMs", downMs)
            put("downBytes", downBytes)
        }
        if (upMs > 0) {
            put("upMs", upMs)
            put("upBytes", upBytes)
        }
    }

    companion object {
        /** Minimum time on a cell for it to get its own speed, ms; shorter stays are handover moments. */
        private const val SPEED_MS = 1000L

        fun fromJson(json: JsonObject): CellShare? {
            val cell = (json["cell"] as? JsonObject)?.let(TestCell::fromJson) ?: return null
            fun l(name: String) = json[name]?.jsonPrimitive?.longOrNull ?: 0L
            return CellShare(cell, l("downMs"), l("downBytes"), l("upMs"), l("upBytes"))
        }
    }
}

/**
 * Tallies a test's time and bytes per serving cell and direction: [on] with every modem reading, [measure] when a
 * direction starts or ends, [shares] for totals. [moved] counts the current direction's bytes, reset for the upload.
 */
internal class CellTimeline(private val moved: AtomicLong, private val clock: () -> Long = SystemClock::elapsedRealtime) {
    private class Tally(var downMs: Long = 0, var downBytes: Long = 0, var upMs: Long = 0, var upBytes: Long = 0) {
        fun add(other: Tally) {
            downMs += other.downMs
            downBytes += other.downBytes
            upMs += other.upMs
            upBytes += other.upBytes
        }
    }

    private val tallies = LinkedHashMap<String, Tally>()
    private var key: String? = null

    /** Direction being measured: upload (true), download (false), or none (null). */
    private var upload: Boolean? = null
    private var since = 0L
    private var bytesSince = 0L

    /** Sets the current serving cell by its [TestCell.key]. */
    @Synchronized
    fun on(cellKey: String) {
        if (cellKey == key) return
        close()
        key = cellKey
    }

    /** Starts a direction ([upload] true or false) or ends it (null). */
    @Synchronized
    fun measure(upload: Boolean?) {
        close()
        this.upload = upload
    }

    /** Credits the time and bytes since the last change to the cell and direction it was on. */
    private fun close() {
        val now = clock()
        val bytes = moved.get()
        val at = key
        val direction = upload
        if (at != null && direction != null) {
            val tally = tallies.getOrPut(at) { Tally() }
            if (direction) {
                tally.upMs += now - since
                tally.upBytes += bytes - bytesSince
            } else {
                tally.downMs += now - since
                tally.downBytes += bytes - bytesSince
            }
        }
        since = now
        bytesSince = bytes
    }

    /**
     * Per-cell shares of [cells] (readings by key), longest first. A reading without a cell ID merges into the only
     * cell with the same RAT, channel and PCI that has one. Without [withUpload] the upload is dropped.
     */
    @Synchronized
    fun shares(cells: Map<String, TestCell>, withUpload: Boolean): List<CellShare> {
        val merged = LinkedHashMap<String, Tally>()
        for ((key, tally) in tallies) {
            val cell = cells[key] ?: continue
            val into = if (cell.cellId != null) null else cells.entries.singleOrNull { (other, it) ->
                other != key && it.cellId != null && it.rat == cell.rat && it.arfcn == cell.arfcn && it.pci == cell.pci
            }?.key
            merged.getOrPut(into ?: key) { Tally() }.add(tally)
        }
        return merged.mapNotNull { (key, tally) ->
            val cell = cells[key] ?: return@mapNotNull null
            CellShare(cell, tally.downMs, tally.downBytes, if (withUpload) tally.upMs else 0, if (withUpload) tally.upBytes else 0)
        }.filter { it.ms > 0 }.sortedByDescending { it.ms }
    }
}

/** A finished test as stored in the history. */
class SpeedResult(
    val at: Long,
    val server: String,
    val serverKind: ServerKind,
    /** Where it answered from: Cloudflare's airport code, a provider server's location, or the host. */
    val where: String?,
    val transport: Transport,
    val pingMs: Double?,
    val jitterMs: Double?,
    val downBps: Double?,
    val upBps: Double?,
    /** Loaded latency (median and jitter) during the download and the upload. */
    val downPingMs: Double?,
    val downJitterMs: Double?,
    val upPingMs: Double?,
    val upJitterMs: Double?,
    /** Per direction: peak live figure (older results: best second) and average over the whole time, start included. */
    val downPeakBps: Double?,
    val upPeakBps: Double?,
    val downAverageBps: Double?,
    val upAverageBps: Double?,
    val bytes: Long,
    /** Connections in the download (the maximum in auto mode) and in the upload. */
    val streams: Int,
    val upStreams: Int?,
    val autoStreams: Boolean,
    val downMs: Long?,
    val upMs: Long?,
    /** The serving cell with the most time (older results: the one read most often). */
    val cell: TestCell?,
    /** Serving cells during the test (one handover makes 2). */
    val cellCount: Int,
    val downCurve: List<Float>,
    val upCurve: List<Float>,
    /** Bytes per direction (summing to [bytes]); null in older results. */
    val downBytes: Long? = null,
    val upBytes: Long? = null,
    /** Stopped manually; the upload is missing if it had not started. */
    val stopped: Boolean = false,
    /** Time and speed per serving cell, longest first ([cell] first); empty for one cell and in older results. */
    val cells: List<CellShare> = emptyList(),
    /** Lowest and highest ping: idle, during the download and during the upload; null in older results. */
    val pingLowMs: Double? = null,
    val pingHighMs: Double? = null,
    val downPingLowMs: Double? = null,
    val downPingHighMs: Double? = null,
    val upPingLowMs: Double? = null,
    val upPingHighMs: Double? = null,
    /** Packet loss, percent; only from provider servers that measure it. */
    val packetLoss: Double? = null,
) {
    fun toJson(): JsonObject = buildJsonObject {
        put("at", at)
        put("server", server)
        put("kind", serverKind.key)
        where?.let { put("where", it) }
        put("transport", transport.key)
        pingMs?.let { put("ping", it) }
        jitterMs?.let { put("jitter", it) }
        downBps?.let { put("down", it) }
        upBps?.let { put("up", it) }
        downPingMs?.let { put("downPing", it) }
        downJitterMs?.let { put("downJitter", it) }
        upPingMs?.let { put("upPing", it) }
        upJitterMs?.let { put("upJitter", it) }
        downPeakBps?.let { put("downPeak", it) }
        upPeakBps?.let { put("upPeak", it) }
        downAverageBps?.let { put("downAvg", it) }
        upAverageBps?.let { put("upAvg", it) }
        put("bytes", bytes)
        downBytes?.let { put("downBytes", it) }
        upBytes?.let { put("upBytes", it) }
        put("streams", streams)
        upStreams?.let { put("upStreams", it) }
        if (autoStreams) put("autoStreams", true)
        downMs?.let { put("downMs", it) }
        upMs?.let { put("upMs", it) }
        cell?.let { put("cell", it.toJson()) }
        put("cells", cellCount)
        put("downCurve", buildJsonArray { downCurve.forEach { add(kotlinx.serialization.json.JsonPrimitive(round1(it))) } })
        put("upCurve", buildJsonArray { upCurve.forEach { add(kotlinx.serialization.json.JsonPrimitive(round1(it))) } })
        if (stopped) put("stopped", true)
        if (cells.isNotEmpty()) put("cellShares", buildJsonArray { cells.forEach { add(it.toJson()) } })
        pingLowMs?.let { put("pingLow", it) }
        pingHighMs?.let { put("pingHigh", it) }
        downPingLowMs?.let { put("downPingLow", it) }
        downPingHighMs?.let { put("downPingHigh", it) }
        upPingLowMs?.let { put("upPingLow", it) }
        upPingHighMs?.let { put("upPingHigh", it) }
        packetLoss?.let { put("loss", it) }
    }

    companion object {
        private fun round1(value: Float) = Math.round(value * 10) / 10f

        /** Maximum points per stored curve. */
        private const val CURVE_POINTS = 150

        /**
         * Downsamples [curve] to at most [CURVE_POINTS] chunk means; a chunk with no known value stays unknown. A view
         * of a float array, as in [fromJson]: the history keeps thousands of curves, and a boxed float takes 20 bytes.
         */
        fun squeeze(curve: List<Float>): List<Float> {
            if (curve.size <= CURVE_POINTS) return curve.toFloatArray().asList()
            val step = (curve.size + CURVE_POINTS - 1) / CURVE_POINTS
            return curve.chunked(step) { part ->
                val known = part.filter { it >= 0f }
                if (known.isEmpty()) Meter.UNKNOWN else known.average().toFloat()
            }.toFloatArray().asList()
        }

        fun fromJson(json: JsonObject): SpeedResult? {
            val at = json["at"]?.jsonPrimitive?.longOrNull ?: return null
            fun d(name: String) = json[name]?.jsonPrimitive?.doubleOrNull
            fun curve(name: String) = (json[name] as? JsonArray)?.mapNotNull { it.jsonPrimitive.floatOrNull }.orEmpty().toFloatArray().asList()
            // Old results had one "seconds" value for both directions.
            val fixed = json["seconds"]?.jsonPrimitive?.intOrNull?.let { it * 1000L }
            val downBps = d("down")
            val upBps = d("up")
            return SpeedResult(
                at = at,
                server = json["server"]?.jsonPrimitive?.content.orEmpty(),
                serverKind = ServerKind.ofKey(json["kind"]?.jsonPrimitive?.content) ?: ServerKind.CLOUDFLARE,
                where = json["where"]?.jsonPrimitive?.content,
                transport = Transport.ofKey(json["transport"]?.jsonPrimitive?.content),
                pingMs = d("ping"),
                jitterMs = d("jitter"),
                downBps = downBps,
                upBps = upBps,
                downPingMs = d("downPing"),
                downJitterMs = d("downJitter"),
                upPingMs = d("upPing"),
                upJitterMs = d("upJitter"),
                downPeakBps = d("downPeak"),
                upPeakBps = d("upPeak"),
                downAverageBps = d("downAvg"),
                upAverageBps = d("upAvg"),
                bytes = json["bytes"]?.jsonPrimitive?.longOrNull ?: 0,
                streams = json["streams"]?.jsonPrimitive?.intOrNull ?: 1,
                upStreams = json["upStreams"]?.jsonPrimitive?.intOrNull,
                autoStreams = json["autoStreams"]?.jsonPrimitive?.booleanOrNull ?: false,
                downMs = json["downMs"]?.jsonPrimitive?.longOrNull ?: fixed?.takeIf { downBps != null },
                upMs = json["upMs"]?.jsonPrimitive?.longOrNull ?: fixed?.takeIf { upBps != null },
                cell = (json["cell"] as? JsonObject)?.let(TestCell::fromJson),
                cellCount = json["cells"]?.jsonPrimitive?.intOrNull ?: 0,
                downCurve = curve("downCurve"),
                upCurve = curve("upCurve"),
                downBytes = json["downBytes"]?.jsonPrimitive?.longOrNull,
                upBytes = json["upBytes"]?.jsonPrimitive?.longOrNull,
                stopped = json["stopped"]?.jsonPrimitive?.booleanOrNull ?: false,
                cells = (json["cellShares"] as? JsonArray)?.mapNotNull { (it as? JsonObject)?.let(CellShare::fromJson) }.orEmpty(),
                pingLowMs = d("pingLow"),
                pingHighMs = d("pingHigh"),
                downPingLowMs = d("downPingLow"),
                downPingHighMs = d("downPingHigh"),
                upPingLowMs = d("upPingLow"),
                upPingHighMs = d("upPingHigh"),
                packetLoss = d("loss"),
            )
        }
    }
}

/** A test on each SIM in turn ([SpeedTests.startBoth]). */
data class BothSims(
    /** SIM slots in test order. */
    val slots: List<Int>,
    /** Results so far, by slot. */
    val results: Map<Int, SpeedResult> = emptyMap(),
    /** Slot being tested (or getting mobile data); null when done. */
    val current: Int? = null,
    /** Mobile data is being switched to [current]. */
    val moving: Boolean = false,
    /** Network name by slot: the operator, else the network name, else the SIM's own name. */
    val networks: Map<Int, String> = emptyMap(),
    /** Each tested SIM's final state, by slot. */
    val states: Map<Int, SpeedTestState> = emptyMap(),
    /** Slot tested last (or now); null before the first. */
    val last: Int? = null,
    /** Start time; tells runs apart. */
    val started: Long = System.currentTimeMillis(),
)

/** Live state of the current test; [result] is set once it is done. */
data class SpeedTestState(
    val phase: Phase = Phase.IDLE,
    val server: SpeedServer? = null,
    val where: String? = null,
    val transport: Transport? = null,
    val ping: PingResult? = null,
    /** Latest sample during the ping phase. */
    val pingLive: Double? = null,
    val downBps: Double? = null,
    val upBps: Double? = null,
    /** Loaded latency per direction, set as each finishes. */
    val downPing: PingResult? = null,
    val upPing: PingResult? = null,
    /** Latest loaded-latency sample. */
    val latencyLive: Double? = null,
    /** Per direction: live figure's maximum and average over the whole time so far. */
    val downPeak: Double? = null,
    val upPeak: Double? = null,
    val downAverage: Double? = null,
    val upAverage: Double? = null,
    /** Bytes per direction: a running count, then the result's total. */
    val downBytes: Long? = null,
    val upBytes: Long? = null,
    /** Auto stream count; [streamsLive] is how many carry the current direction. */
    val autoStreams: Boolean = false,
    val streamsLive: Int? = null,
    /** The current direction's live speed, bits/s; negative until the first value. */
    val liveBps: Double = 0.0,
    /** Progress of the current direction, 0…1. */
    val progress: Float = 0f,
    val downCurve: List<Float> = emptyList(),
    val upCurve: List<Float> = emptyList(),
    /** Duration range per direction, seconds. */
    val downSeconds: IntRange = SpeedOptions.DEFAULT_SECONDS,
    val upSeconds: IntRange = SpeedOptions.DEFAULT_SECONDS,
    val cell: TestCell? = null,
    /** Why it failed; [Failure.STOPPED] with [Phase.DONE] means stopped manually, partial result kept. */
    val failure: Failure? = null,
    val detail: String? = null,
    val result: SpeedResult? = null,
    /** Start and end times ([SystemClock.elapsedRealtime]); [endedAt] is 0 while running. */
    val startedAt: Long = 0,
    val endedAt: Long = 0,
    /** Stop was asked: what is measured no longer counts, the test is ending. */
    val stopping: Boolean = false,
    /** The repeated tests this one belongs to; null for a single test. */
    val series: SpeedSeries? = null,
) {
    /** A test is under way. */
    val testing: Boolean get() = phase == Phase.CONNECTING || phase == Phase.PING || phase == Phase.DOWNLOAD || phase == Phase.UPLOAD

    /** [testing], or between two tests of a series. */
    val running: Boolean get() = testing || series?.going == true

    /** Bytes of both directions so far. */
    val moved: Long get() = (downBytes ?: 0) + (upBytes ?: 0)
}

internal class TestFailure(val failure: Failure, message: String? = null) : Exception(message)

/** A test server answered with an error status. */
internal class HttpStatus(val code: Int) : IOException(if (code == 429) "HTTP 429, rate limited" else "HTTP $code") {
    /** 429: too many requests from this IP address; a retry only prolongs the limit. */
    val rateLimited: Boolean get() = code == 429
}

/**
 * Speed tests: servers, options and history (stored on the phone), and the running test, independent of the UI. Over
 * mobile data the modem is read throughout, so the result records the cells it was measured on.
 */
class SpeedTests(private val context: Context, private val modem: ModemMonitor, private val scope: CoroutineScope) {
    private val prefs = context.getSharedPreferences("speedtest", Context.MODE_PRIVATE)

    /** Agreed terms and tests per provider: kept out of the settings file, which carries [prefs]. */
    private val agreed = context.getSharedPreferences("speedtest_agreed", Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true }

    private val _state = MutableStateFlow(SpeedTestState())
    val state: StateFlow<SpeedTestState> = _state

    private val _servers = MutableStateFlow(readServers())
    /** Cloudflare, the last pick from each provider's list and from librespeed.org, then the added servers. */
    val servers: StateFlow<List<SpeedServer>> = _servers

    private val _selected = MutableStateFlow(prefs.getString("selected", null) ?: SpeedServer.CLOUDFLARE_ID)
    val selected: StateFlow<String> = _selected

    private val _options = MutableStateFlow(
        SpeedOptions(
            cellularOnly = prefs.getBoolean("cellularOnly", true),
            streams = SpeedOptions.streams(prefs.getInt("streams", SpeedOptions.AUTO_STREAMS)),
            down = SpeedOptions.seconds(
                prefs.getInt("downMin", SpeedOptions.DEFAULT_SECONDS.first),
                prefs.getInt("downMax", SpeedOptions.DEFAULT_SECONDS.last),
            ),
            up = SpeedOptions.seconds(
                prefs.getInt("upMin", SpeedOptions.DEFAULT_SECONDS.first),
                prefs.getInt("upMax", SpeedOptions.DEFAULT_SECONDS.last),
            ),
            unit = SpeedUnit.ofKey(prefs.getString("unit", null)),
            scale = SpeedOptions.scale(prefs.getInt("scale", 0), SpeedUnit.ofKey(prefs.getString("unit", null))),
            repeat = prefs.getBoolean("repeat", false),
            pause = prefs.getInt("repeatPause", SpeedOptions.DEFAULT_PAUSE).coerceIn(SpeedOptions.PAUSES_TYPED),
            limitGb = prefs.getInt("repeatLimitGb", SpeedOptions.DEFAULT_LIMIT_GB).coerceIn(SpeedOptions.LIMITS_GB_TYPED),
        ),
    )
    val options: StateFlow<SpeedOptions> = _options

    private val results = SpeedHistory(
        File(context.filesDir, "speedtest/history.jsonl"), scope,
        before = ::readOldHistory, onMoved = { prefs.edit().remove("history").apply() },
    )
    /** Newest first; empty until it is read, seconds after the start or on [historyReady]. */
    val history: StateFlow<List<SpeedResult>> = results.list

    suspend fun historyReady() = results.settled()

    private val _providerTests = MutableStateFlow(readProviderTests())
    /** Start times (epoch ms) of the last day's tests on providers with a daily limit, by kind key. */
    val providerTests: StateFlow<Map<String, List<Long>>> = _providerTests

    private var job: Job? = null

    /** Meter of the running test; [stop] uses it to end the current direction early. */
    @Volatile
    private var measuring: Meter? = null

    /** Set when stopped mid-measurement: the test ends with what it has and saves it. */
    @Volatile
    private var stopping = false

    private val _both = MutableStateFlow<BothSims?>(null)
    /** Progress and results of [startBoth]; null for a single-SIM test. */
    val both: StateFlow<BothSims?> = _both

    /** Unbound client for probing addresses; tests use their own, bound to the tested network. */
    private val probeClient: OkHttpClient by lazy { baseClient().localChecked(null).build() }

    fun server(): SpeedServer = _servers.value.firstOrNull { it.id == _selected.value } ?: SpeedServer.CLOUDFLARE

    fun select(id: String) {
        _selected.value = id
        prefs.edit().putString("selected", id).apply()
    }

    internal suspend fun providerServers(provider: SpeedProvider, search: String): List<SpeedServer> = provider.servers(context, search)

    /** True once [provider]'s terms ([SpeedProvider.consent]) were agreed to on this phone, or it has none. */
    internal fun agreedTo(provider: SpeedProvider): Boolean = provider.consent == null || agreed.getLong(consentKey(provider), 0L) > 0

    internal fun agree(provider: SpeedProvider) {
        agreed.edit().putLong(consentKey(provider), System.currentTimeMillis()).apply()
    }

    private fun consentKey(provider: SpeedProvider) = "${provider.kind.key}Consent"

    /** When the next test on [provider]'s servers may start (epoch ms), or null if now. */
    internal fun nextTestAt(provider: SpeedProvider, now: Long = System.currentTimeMillis()): Long? {
        val limit = provider.testsPerDay ?: return null
        return DailyTests.nextAt(_providerTests.value[provider.kind.key].orEmpty(), limit, now)
    }

    private fun recordTest(provider: SpeedProvider) {
        val now = System.currentTimeMillis()
        _providerTests.update { all -> all + (provider.kind.key to DailyTests.recent(all[provider.kind.key].orEmpty(), now) + now) }
        val times = _providerTests.value[provider.kind.key].orEmpty()
        agreed.edit().putString(testsKey(provider), times.joinToString(",")).apply()
    }

    private fun testsKey(provider: SpeedProvider) = "${provider.kind.key}Tests"

    private fun readProviderTests(): Map<String, List<Long>> {
        val now = System.currentTimeMillis()
        return SpeedProviders.all.filter { it.testsPerDay != null }.associate { provider ->
            val saved = agreed.getString(testsKey(provider), null).orEmpty().split(',').mapNotNull { it.trim().toLongOrNull() }
            provider.kind.key to DailyTests.recent(saved, now)
        }
    }

    /** Selects [server] from [provider]'s list, replacing the previous pick from that provider. */
    internal fun selectFrom(provider: SpeedProvider, server: SpeedServer) {
        _servers.update { list -> list.filterNot { it.kind == provider.kind } + server }
        prefs.edit().putString(provider.savedKey, server.toJson().toString()).putString("selected", server.id).apply()
        _selected.value = server.id
    }

    private var libreSpeedList: Pair<Long, List<SpeedServer>>? = null
    private val listPings = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, Double?>>()
    private val listPinging = kotlinx.coroutines.sync.Semaphore(LIST_PINGS_AT_ONCE)

    /** librespeed.org's server list, cached for an hour. */
    internal suspend fun libreSpeedServers(): List<SpeedServer> {
        val now = SystemClock.elapsedRealtime()
        libreSpeedList?.let { (at, list) -> if (now - at < LIBRESPEED_LIST_KEPT_MS) return list }
        // The first use builds [probeClient] with its TLS setup: off the main thread as well.
        return withContext(Dispatchers.IO) { LibreSpeedDirectory.servers(probeClient) }.also { libreSpeedList = now to it }
    }

    /** Cached ping of a listed server from the last minutes: null if none, a null value if it did not answer. */
    internal fun listPingKept(id: String): Result<Double?>? {
        val (at, ms) = listPings[id] ?: return null
        return if (SystemClock.elapsedRealtime() - at < LIST_PING_KEPT_MS) Result.success(ms) else null
    }

    /**
     * Ping of a listed server, to sort nearest first like LibreSpeed's own page: the fastest of a few pings after the
     * first exchange, which sets up DNS, TCP and TLS (a provider's server: its handshake), over the current network.
     * Null if no answer within seconds.
     */
    internal suspend fun listPing(server: SpeedServer): Double? {
        listPingKept(server.id)?.let { return it.getOrNull() }
        val provider = server.kind.provider
        val ms = listPinging.withPermit {
            withTimeoutOrNull(LIST_PING_WAIT_MS) {
                try {
                    if (provider != null) providerPing(provider, server) else httpPing(server)
                } catch (_: IOException) {
                    null
                }
            }
        }
        listPings[server.id] = SystemClock.elapsedRealtime() to ms
        return ms
    }

    private suspend fun httpPing(server: SpeedServer): Double = withContext(Dispatchers.IO) {
        var best = Double.MAX_VALUE
        repeat(LIST_PING_ROUNDS + 1) { round ->
            val start = System.nanoTime()
            probeClient.newCall(server.ping()).read { response ->
                if (!response.isSuccessful) throw IOException("HTTP ${response.code}")
                response.body.bytes()
            }
            if (round > 0) best = minOf(best, (System.nanoTime() - start) / 1e6)
        }
        best
    }

    /** The provider's own ping on one connection, opened by its handshake; blocking sockets, so off the main thread. */
    private suspend fun providerPing(provider: SpeedProvider, server: SpeedServer): Double = withContext(Dispatchers.IO) {
        provider.protocol(probeClient, server).use { protocol -> protocol.ping(LIST_PING_ROUNDS) {}.minMs }
    }

    internal fun selectLibreSpeed(server: SpeedServer) {
        _servers.update { list -> list.filterNot { it.id.startsWith(SpeedServer.LIBRESPEED_PREFIX) } + server }
        prefs.edit().putString("libreSpeedServer", server.toJson().toString()).putString("selected", server.id).apply()
        _selected.value = server.id
    }

    fun setOptions(value: SpeedOptions) {
        _options.value = value
        prefs.edit()
            .putBoolean("cellularOnly", value.cellularOnly)
            .putInt("streams", value.streams)
            .putInt("downMin", value.down.first)
            .putInt("downMax", value.down.last)
            .putInt("upMin", value.up.first)
            .putInt("upMax", value.up.last)
            .putString("unit", value.unit.key)
            .putInt("scale", value.scale)
            .putBoolean("repeat", value.repeat)
            .putInt("repeatPause", value.pause)
            .putInt("repeatLimitGb", value.limitGb)
            .remove("seconds")
            .apply()
    }

    /** Probes [address] and, if it is a usable server, adds and selects it. */
    suspend fun add(address: String, name: String): SpeedServer {
        val server = ServerProbe.probe(address, name, probeClient) { host -> NetworkSecurityPolicy.getInstance().isCleartextTrafficPermitted(host) }
        _servers.update { it + server }
        writeServers()
        select(server.id)
        return server
    }

    fun rename(id: String, name: String) {
        _servers.update { list -> list.map { if (it.id == id && !it.builtIn) SpeedServer(it.id, name.trim().ifEmpty { it.base.host }, it.kind, it.base) else it } }
        writeServers()
    }

    fun remove(id: String) {
        _servers.update { list -> list.filterNot { it.id == id && !it.builtIn } }
        writeServers()
        if (_selected.value == id) select(SpeedServer.CLOUDFLARE_ID)
    }

    fun deleteResult(at: Long) = results.delete(at)

    fun clearHistory() = results.clear()

    /**
     * Stops the test, and the series it belongs to. During the download or upload the current direction ends as if its
     * time were up, the rest is skipped and the partial result goes into the history. Earlier phases and the pause of a
     * series have nothing to keep and are cancelled.
     */
    fun stop() {
        _state.update { if (it.running) it.copy(stopping = true) else it }
        val meter = measuring
        val phase = _state.value.phase
        if (meter != null && (phase == Phase.DOWNLOAD || phase == Phase.UPLOAD)) {
            stopping = true
            meter.finish()
        } else {
            job?.cancel()
        }
    }

    /** Clears the state of the last finished or failed test. */
    fun reset() {
        if (job?.isActive == true) return
        _state.value = SpeedTestState()
        _both.value = null
    }

    /** One test, or with [SpeedOptions.repeat] a series of them where the server allows it. */
    fun start() {
        val server = server()
        if (!_options.value.repeat || !server.repeats) return startOnce()
        if (job?.isActive == true) return
        _both.value = null
        stopping = false
        begin(server, _options.value, SpeedSeries(since = System.currentTimeMillis(), startedAt = SystemClock.elapsedRealtime()))
        job = scope.launch(Dispatchers.Default) { awake(SERIES_WAKE_MS) { repeated(server) } }
    }

    /** One test whatever [SpeedOptions.repeat] says: starts from outside the app's page (widget, computer). */
    fun startOnce() {
        if (job?.isActive == true) return
        _both.value = null
        stopping = false
        val server = server()
        val options = _options.value
        begin(server, options)
        job = scope.launch(Dispatchers.Default) { awake { test(server, options) } }
    }

    /**
     * Runs the series from [begin] to its end. The options are read anew for every test; turning
     * [SpeedOptions.repeat] off lets the current test finish, or ends the pause.
     */
    private suspend fun repeated(server: SpeedServer) {
        try {
            while (true) {
                coroutineScope {
                    val limit = launch {
                        _state.first { state ->
                            (state.phase == Phase.DOWNLOAD || state.phase == Phase.UPLOAD) &&
                                _options.value.overLimit((state.series?.bytes ?: 0) + state.moved)
                        }
                        stop()
                    }
                    test(server, _options.value)
                    limit.cancel()
                }
                val series = _state.value.series ?: return
                if (stopping || !series.waiting) return
                val left = series.nextAt - SystemClock.elapsedRealtime()
                val changed = if (left <= 0) null else withTimeoutOrNull(left) { _options.first { !it.repeat || it.overLimit(series.bytes) } }
                if (changed != null) return endSeries(if (changed.repeat) SeriesEnd.LIMIT else SeriesEnd.DONE)
                begin(server, _options.value, series)
            }
        } finally {
            endSeries(SeriesEnd.STOPPED)
        }
    }

    /** Ends a series still going; one that has ended keeps its reason. */
    private fun endSeries(end: SeriesEnd) = _state.update { it.copy(series = it.series?.ended(end, SystemClock.elapsedRealtime())) }

    /**
     * Tests each SIM in turn over mobile data (the current data SIM first), moving data to each and back afterwards.
     * Each result goes into the history. Needs two active SIMs and root or Shizuku.
     */
    fun startBoth() {
        if (job?.isActive == true) return
        val control = com.efira.app.modem.SimControl(context)
        val sims = control.read().filter { it.enabled }
        if (sims.size < 2) return
        val before = sims.firstOrNull { it.data }
        val order = sims.sortedBy { if (it.data && it.dataOn) 0 else 1 }
        val server = server()
        val options = _options.value.copy(cellularOnly = true)
        // Network names by slot; re-read before each SIM, as the modem may not have read it yet.
        fun networks(): Map<Int, String> {
            val reading = modem.state.value
            return order.mapNotNull { sim ->
                val read = reading.sims.firstOrNull { it.sim.subscriptionId == sim.subId } ?: reading.sims.firstOrNull { it.sim.slot == sim.slot }
                val name = read?.let { it.operator?.title ?: it.sim.carrier.ifBlank { null } } ?: sim.name.ifBlank { null }
                name?.let { sim.slot to it }
            }.toMap()
        }
        _both.value = BothSims(order.map { it.slot }, current = order.first().slot, networks = networks())
        stopping = false
        begin(server, options)
        job = scope.launch(Dispatchers.Default) { awake {
            try {
                for (sim in order) {
                    // The state is CONNECTING while mobile data moves.
                    begin(server, options)
                    _both.update { it?.copy(current = sim.slot, last = sim.slot, moving = true, networks = it.networks + networks()) }
                    // Re-read: data moved since the previous SIM's test.
                    val now = control.read().firstOrNull { it.subId == sim.subId } ?: throw TestFailure(Failure.NO_CELLULAR, "no SIM ${sim.slot + 1}")
                    if (!control.moveData(now)) throw TestFailure(Failure.NO_CELLULAR, "no mobile data on SIM ${sim.slot + 1}")
                    _both.update { it?.copy(moving = false) }
                    test(server, options)
                    // Cancelled (test() already recorded the end) or failed: skip the remaining SIMs.
                    ensureActive()
                    val ended = _state.value
                    val result = ended.result?.takeIf { ended.phase == Phase.DONE } ?: break
                    _both.update { it?.copy(results = it.results + (sim.slot to result), states = it.states + (sim.slot to ended)) }
                    // Stopped mid-measurement: keep this SIM's partial result, skip the rest.
                    if (stopping) break
                }
            } catch (e: TestFailure) {
                ended { it.copy(phase = Phase.FAILED, failure = e.failure, detail = e.message, liveBps = 0.0) }
            } catch (e: IOException) {
                ended { it.copy(phase = Phase.FAILED, failure = Failure.NO_CELLULAR, detail = e.message ?: e.javaClass.simpleName, liveBps = 0.0) }
            } finally {
                _both.update { it?.copy(current = null, moving = false) }
                withContext(NonCancellable) {
                    if (before != null) runCatching {
                        if (control.dataSubscription() != before.subId) control.useForData(before)
                        if (!before.dataOn) control.setData(before, false)
                    }
                }
            }
        } }
    }

    /** Keeps the CPU awake during [block] so long tests go on with the screen off; the modem service keeps the app. */
    private suspend fun awake(maxMs: Long = WAKE_MAX_MS, block: suspend () -> Unit) {
        val wake = context.getSystemService(PowerManager::class.java)
            ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "efira:speedtest")
            ?.apply { setReferenceCounted(false) }
        wake?.acquire(maxMs)
        try {
            block()
        } finally {
            runCatching { if (wake?.isHeld == true) wake.release() }
        }
    }

    private fun begin(server: SpeedServer, options: SpeedOptions, series: SpeedSeries? = null) {
        // A provider's servers may end a direction sooner ([SpeedProvider.longestSeconds]); the curves span what runs.
        val longest = server.kind.provider?.longestSeconds
        fun within(range: IntRange) = if (longest == null) range else minOf(range.first, longest)..minOf(range.last, longest)
        // Within a series, where and on which cell it measures stand until the new test reads them.
        val before = _state.value.takeIf { series != null && series.tests + series.failed > 0 }
        _state.value = SpeedTestState(
            Phase.CONNECTING, server = server, downSeconds = within(options.down), upSeconds = within(options.up), autoStreams = options.streams == SpeedOptions.AUTO_STREAMS,
            startedAt = SystemClock.elapsedRealtime(), series = series?.copy(nextAt = 0),
            where = before?.where, transport = before?.transport, cell = before?.cell,
        )
    }

    /**
     * Sets the final state (done, stopped or failed) and the end time; a series moves on in the same update, so its
     * state never stops counting as running between two tests.
     */
    private fun ended(change: (SpeedTestState) -> SpeedTestState) {
        val now = SystemClock.elapsedRealtime()
        _state.update {
            val test = change(it).copy(endedAt = now)
            test.copy(series = test.series?.after(test, _options.value, now))
        }
    }

    /** Runs one test, from [begin] to a result in the history or a failed state. */
    private suspend fun test(server: SpeedServer, options: SpeedOptions): Unit = coroutineScope {
        var binding: Binding? = null
        var client: OkHttpClient? = null
        var meter: Meter? = null
        val seen = LinkedHashMap<String, Pair<TestCell, Int>>()
        var watch: Job? = null
        // Bytes moved by the streams so far; reset to 0 for the upload.
        val moved = AtomicLong()
        val timeline = CellTimeline(moved)
        val provider = server.kind.provider
        try {
            if (provider != null && !agreedTo(provider)) throw TestFailure(Failure.CONSENT)
            provider?.let { nextTestAt(it) }?.let { throw TestFailure(Failure.DAILY_LIMIT, it.toString()) }
            binding = bind(options.cellularOnly)
            val bound = clientFor(binding.network)
            client = bound
            val cellular = binding.transport == Transport.CELLULAR
            if (cellular) {
                // Collect modem readings for the whole test, independent of the UI.
                val (subscription, slot) = dataSim()
                watch = launch {
                    modem.state.collect { reading ->
                        val cell = TestCell.of(reading, subscription, slot) ?: return@collect
                        val before = seen[cell.key]
                        // Keep the largest carrier set seen on the cell; carriers come and go with the load.
                        val kept = before?.first?.takeIf { it.bands.size > cell.bands.size }?.let(cell::withCarriersOf) ?: cell
                        seen[cell.key] = kept to (before?.second ?: 0) + 1
                        timeline.on(cell.key)
                        _state.update { it.copy(cell = cell) }
                    }
                }
            }
            var where = when {
                server.id == SpeedServer.CLOUDFLARE_ID -> cloudflareColo(bound)
                server.kind.provider != null -> server.location ?: server.base.host
                else -> server.base.host
            }
            _state.update { it.copy(phase = Phase.PING, where = where, transport = binding.transport) }

            val network = binding.network
            meter = Meter(bound, server, options.streams, moved, datagrams = { DatagramSocket().also(network::bindSocket) })
            measuring = meter
            val ping = meter.ping { sample -> _state.update { it.copy(pingLive = sample) } }
            // A provider that limits tests a day counts one once its server answered.
            if (provider?.testsPerDay != null) recordTest(provider)
            // The server found for the test, where the provider picks it at the start.
            meter.place?.let { where = it }
            // Negative = no speed yet.
            _state.update { it.copy(ping = ping, where = where, phase = Phase.DOWNLOAD, liveBps = -1.0, progress = 0f) }
            // Provider servers: packet-loss pings run alongside the transfers from the download on.
            val measuringMeter = meter
            val packetLoss = async { measuringMeter.startPacketLoss() }

            val latency = { ms: Double -> _state.update { it.copy(latencyLive = ms) } }
            val streams = { count: Int -> _state.update { it.copy(streamsLive = count) } }
            timeline.measure(upload = false)
            val down = try {
                meter.download(options.down.first * 1000L, options.down.last * 1000L, latency, streams) { bps, peak, average, progress ->
                    _state.update {
                        it.copy(
                            liveBps = bps, progress = progress, downCurve = it.downCurve + point(bps),
                            downPeak = peak.takeIf { p -> p > 0 }, downAverage = average.takeIf { a -> a > 0 }, downBytes = moved.get(),
                        )
                    }
                }
            } catch (e: IOException) {
                // Stopped before any data arrived: nothing to keep, and not a server failure.
                if (stopping) throw TestFailure(Failure.STOPPED) else throw e
            }
            timeline.measure(null)
            // Stopped before the download had a speed: nothing to keep.
            if (stopping && down.bitsPerSecond <= 0) throw TestFailure(Failure.STOPPED)
            _state.update {
                it.copy(
                    downBps = down.bitsPerSecond, downPing = down.latency, downPeak = down.peakBps, downAverage = down.averageBps,
                    downBytes = down.bytes, latencyLive = null, liveBps = -1.0, progress = 0f,
                )
            }

            var up: TransferResult? = null
            if (server.kind.uploads && !stopping) {
                moved.set(0)
                _state.update { it.copy(phase = Phase.UPLOAD, upBytes = 0) }
                timeline.measure(upload = true)
                val upload = try {
                    meter.upload(options.up.first * 1000L, options.up.last * 1000L, latency, streams) { bps, peak, average, progress ->
                        _state.update {
                            it.copy(
                                liveBps = bps, progress = progress, upCurve = it.upCurve + point(bps),
                                upPeak = peak.takeIf { p -> p > 0 }, upAverage = average.takeIf { a -> a > 0 }, upBytes = moved.get(),
                            )
                        }
                    }
                } catch (e: IOException) {
                    if (stopping) null else throw e
                }
                timeline.measure(null)
                // Stopped before the upload had a speed (its first second is not counted): keep only the download.
                up = upload?.takeUnless { stopping && it.bitsPerSecond <= 0 }
                val kept = up
                _state.update {
                    if (kept == null) {
                        it.copy(upCurve = emptyList(), upPeak = null, upAverage = null, upBytes = null, latencyLive = null, liveBps = 0.0, progress = 0f)
                    } else {
                        it.copy(
                            upBps = kept.bitsPerSecond, upPing = kept.latency, upPeak = kept.peakBps, upAverage = kept.averageBps,
                            upBytes = kept.bytes, latencyLive = null, liveBps = 0.0, progress = 0f,
                        )
                    }
                }
            }
            // Ends the loss pings and asks the server how many arrived; stopped by hand, quickly, and not at all if the
            // server has not yet agreed to count.
            val counting = if (stopping && !packetLoss.isCompleted) null.also { packetLoss.cancel() } else packetLoss.await()
            val loss = counting?.finish(quick = stopping)
            // Let the last modem readings land before using them.
            watch?.cancelAndJoin()
            // The result's cell has the most time; with no readings during measurement, the one read most often.
            val shares = timeline.shares(seen.mapValues { it.value.first }, withUpload = up != null)
            val main = shares.firstOrNull()?.cell ?: seen.values.maxByOrNull { it.second }?.first
            val result = SpeedResult(
                at = System.currentTimeMillis(),
                server = server.name,
                serverKind = server.kind,
                where = where,
                transport = binding.transport,
                pingMs = ping.ms,
                jitterMs = ping.jitterMs,
                downBps = down.bitsPerSecond,
                upBps = up?.bitsPerSecond,
                downPingMs = down.latency?.ms,
                downJitterMs = down.latency?.jitterMs,
                upPingMs = up?.latency?.ms,
                upJitterMs = up?.latency?.jitterMs,
                downPeakBps = down.peakBps,
                upPeakBps = up?.peakBps,
                downAverageBps = down.averageBps,
                upAverageBps = up?.averageBps,
                bytes = down.bytes + (up?.bytes ?: 0),
                streams = down.streams,
                upStreams = up?.streams,
                autoStreams = options.streams == SpeedOptions.AUTO_STREAMS,
                downMs = down.durationMs,
                upMs = up?.durationMs,
                cell = main,
                cellCount = if (shares.isNotEmpty()) shares.size else seen.size,
                downCurve = SpeedResult.squeeze(down.curve),
                upCurve = SpeedResult.squeeze(up?.curve.orEmpty()),
                downBytes = down.bytes,
                upBytes = up?.bytes,
                stopped = stopping,
                cells = shares.takeIf { it.size > 1 }?.take(MAX_CELLS).orEmpty(),
                pingLowMs = ping.minMs,
                pingHighMs = ping.maxMs,
                downPingLowMs = down.latency?.minMs,
                downPingHighMs = down.latency?.maxMs,
                upPingLowMs = up?.latency?.minMs,
                upPingHighMs = up?.latency?.maxMs,
                packetLoss = loss,
            )
            results.add(result)
            ended { it.copy(phase = Phase.DONE, cell = main ?: it.cell, result = result, failure = Failure.STOPPED.takeIf { result.stopped }) }
        } catch (e: CancellationException) {
            ended { it.copy(phase = Phase.FAILED, failure = Failure.STOPPED, liveBps = 0.0) }
        } catch (e: TestFailure) {
            // Without a network, the cell kept from a series' last test no longer stands.
            val unbound = binding == null
            ended { it.copy(phase = Phase.FAILED, failure = e.failure, detail = e.message, liveBps = 0.0, cell = it.cell.takeUnless { unbound }) }
        } catch (e: IOException) {
            val failure = when {
                (e as? HttpStatus)?.rateLimited == true -> Failure.RATE_LIMITED
                LocalNetwork.blocked(e) -> Failure.LOCAL_NETWORK
                else -> Failure.SERVER
            }
            ended { it.copy(phase = Phase.FAILED, failure = failure, detail = e.message ?: e.javaClass.simpleName, liveBps = 0.0) }
        } finally {
            if (measuring === meter) measuring = null
            watch?.cancel()
            binding?.release?.invoke()
            meter?.close()
            client?.let { c ->
                c.dispatcher.cancelAll()
                c.connectionPool.evictAll()
                c.dispatcher.executorService.shutdown()
            }
        }
    }

    private fun point(bps: Double): Float = if (bps < 0) Meter.UNKNOWN else (bps / 1e6).toFloat()

    // ───────────────────────────── The network ─────────────────────────────

    internal class Binding(val network: Network, val transport: Transport, val release: () -> Unit)

    /**
     * The network to test: mobile data requested from Android (it comes up alongside Wi-Fi and stays while the request
     * is held), or the current default network.
     *
     * Behind a VPN that allows no bypass (most don't), Android refuses sockets on the mobile network with EPERM. The
     * test then goes through the VPN if it runs over mobile data, and fails with [Failure.VPN] if it runs over Wi-Fi.
     */
    internal suspend fun bind(cellularOnly: Boolean): Binding {
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        if (!cellularOnly) {
            val network = connectivity.activeNetwork ?: throw TestFailure(Failure.NO_NETWORK)
            return Binding(network, transportOf(connectivity.getNetworkCapabilities(network)), {})
        }
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        val found = CompletableDeferred<Network>()
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                found.complete(network)
            }

            override fun onUnavailable() {
                found.completeExceptionally(TestFailure(Failure.NO_CELLULAR))
            }
        }
        val release = { runCatching { connectivity.unregisterNetworkCallback(callback) }; Unit }
        try {
            connectivity.requestNetwork(request, callback, CELLULAR_WAIT_MS)
            val cellular = found.await()
            if (!behindVpn(cellular)) return Binding(cellular, Transport.CELLULAR, release)
            val vpn = connectivity.activeNetwork?.takeIf { network ->
                val capabilities = connectivity.getNetworkCapabilities(network)
                capabilities != null && capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                    capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
            } ?: throw TestFailure(Failure.VPN)
            return Binding(vpn, Transport.CELLULAR, release)
        } catch (e: Throwable) {
            release()
            throw e
        }
    }

    /** True if binding to [network] fails with EPERM: a VPN blocks it (a lost network fails differently). */
    private fun behindVpn(network: Network): Boolean = try {
        DatagramSocket().use { network.bindSocket(it) }
        false
    } catch (e: IOException) {
        (e.cause as? ErrnoException)?.errno == OsConstants.EPERM || e.message?.contains("EPERM") == true
    }

    private fun transportOf(capabilities: NetworkCapabilities?): Transport = when {
        capabilities == null -> Transport.OTHER
        capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> Transport.CELLULAR
        capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> Transport.WIFI
        else -> Transport.OTHER
    }

    /** The subscription that carries mobile data and its SIM slot (-1 where unknown). */
    internal fun dataSim(): Pair<Int, Int> {
        val subscription = if (Build.VERSION.SDK_INT >= 30) SubscriptionManager.getActiveDataSubscriptionId() else SubscriptionManager.getDefaultDataSubscriptionId()
        val slot = if (subscription >= 0) SimSlots.slot(context, subscription) else -1
        return subscription to slot
    }

    /**
     * Requests `identity` encoding: by default OkHttp asks for gzip and returns unpacked bytes, so compressible files
     * (SVG, CSS) would count several times what came over the air.
     */
    private fun baseClient(): OkHttpClient.Builder = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .addInterceptor { chain ->
            chain.proceed(
                chain.request().newBuilder()
                    .header("User-Agent", USER_AGENT)
                    .header("Cache-Control", "no-cache")
                    .header("Accept-Encoding", "identity")
                    .build(),
            )
        }

    /**
     * A client bound to [network], with one HTTP/1.1 connection per stream (HTTP/2 would share one) and a pool big
     * enough for the most streams that can be typed in.
     */
    internal fun clientFor(network: Network): OkHttpClient = baseClient()
        .socketFactory(LowUnsentSockets(network.socketFactory))
        .localChecked(network)
        .protocols(listOf(Protocol.HTTP_1_1))
        .connectionPool(ConnectionPool(SpeedOptions.STREAMS_TYPED.last + 2, 1, TimeUnit.MINUTES))
        .retryOnConnectionFailure(false)
        .build()

    /**
     * Fails at once on addresses Android closes to the app on [network] (null: the default network) ([LocalNetwork]),
     * where a connection would time out. A literal address in a URL skips the lookup, so it is checked per request.
     */
    private fun OkHttpClient.Builder.localChecked(network: Network?): OkHttpClient.Builder = this
        .dns(object : Dns {
            override fun lookup(hostname: String): List<InetAddress> =
                LocalNetwork.open(context, network, network?.getAllByName(hostname)?.toList() ?: Dns.SYSTEM.lookup(hostname))
        })
        .addInterceptor { chain ->
            LocalNetwork.checkLiteral(context, network, chain.request().url.host)
            chain.proceed(chain.request())
        }

    /** The answering Cloudflare data centre's airport code ("KBP"). */
    private suspend fun cloudflareColo(client: OkHttpClient): String? = runCatching {
        client.newCall(Request.Builder().url("https://speed.cloudflare.com/cdn-cgi/trace").build()).await().use { response ->
            response.body.string().lineSequence().firstOrNull { it.startsWith("colo=") }?.substringAfter('=')?.trim()?.ifEmpty { null }
        }
    }.getOrNull()

    // ───────────────────────────── Storage ─────────────────────────────

    private fun readServers(): List<SpeedServer> {
        val own = runCatching {
            json.parseToJsonElement(prefs.getString("servers", null) ?: "[]").jsonArray.mapNotNull { SpeedServer.fromJson(it.jsonObject) }
        }.getOrDefault(emptyList())
        val picked = SpeedProviders.all.mapNotNull { provider ->
            runCatching {
                val saved = prefs.getString(provider.savedKey, null) ?: return@runCatching null
                SpeedServer.fromJson(json.parseToJsonElement(saved).jsonObject)?.takeIf { it.kind == provider.kind }
            }.getOrNull()
        }
        val libreSpeed = runCatching {
            val saved = prefs.getString("libreSpeedServer", null) ?: return@runCatching null
            SpeedServer.fromJson(json.parseToJsonElement(saved).jsonObject)
                ?.takeIf { it.kind == ServerKind.LIBRESPEED && it.id.startsWith(SpeedServer.LIBRESPEED_PREFIX) }
        }.getOrNull()
        return listOf(SpeedServer.CLOUDFLARE) + picked + listOfNotNull(libreSpeed) + own
    }

    private fun writeServers() {
        val array = buildJsonArray { _servers.value.filterNot { it.builtIn }.forEach { add(it.toJson()) } }
        prefs.edit().putString("servers", array.toString()).apply()
    }

    /** The history up to 1.5-beta, a JSON array in the preferences. */
    private fun readOldHistory(): List<SpeedResult> = runCatching {
        json.parseToJsonElement(prefs.getString("history", null) ?: "[]").jsonArray.mapNotNull { SpeedResult.fromJson(it.jsonObject) }
    }.getOrDefault(emptyList())

    companion object {
        private const val LIBRESPEED_LIST_KEPT_MS = 60 * 60_000L
        private const val LIST_PING_KEPT_MS = 5 * 60_000L
        private const val LIST_PING_ROUNDS = 3
        private const val LIST_PING_WAIT_MS = 4_000L
        private const val LIST_PINGS_AT_ONCE = 6

        /** Most cells a result keeps (the longest), so an hour's drive stays a few kilobytes. */
        private const val MAX_CELLS = 40
        private const val CELLULAR_WAIT_MS = 15_000
        internal val USER_AGENT = "efira-android/${BuildConfig.VERSION_NAME}"

        /** Longer than a two-SIM test with every direction at its maximum. */
        private val WAKE_MAX_MS = (SpeedOptions.SECONDS_TYPED.last * 4 + 3600) * 1000L
        private const val SERIES_WAKE_MS = 24 * 3600 * 1000L
    }
}

/**
 * Sockets that keep at most [UNSENT_LOWAT] bytes queued unsent (TCP_NOTSENT_LOWAT, as Apple's networkQuality does).
 * Uploads are counted when handed to the socket; without the limit the kernel buffers megabytes ahead of the network
 * and the upload reads high. With it, the count leads what was sent by a roughly constant amount, which cancels out.
 */
private class LowUnsentSockets(private val base: SocketFactory) : SocketFactory() {
    override fun createSocket(): Socket = base.createSocket().limited()
    override fun createSocket(host: String, port: Int): Socket = base.createSocket(host, port).limited()
    override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket = base.createSocket(host, port, localHost, localPort).limited()
    override fun createSocket(host: InetAddress, port: Int): Socket = base.createSocket(host, port).limited()
    override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int): Socket =
        base.createSocket(address, port, localAddress, localPort).limited()

    private fun Socket.limited(): Socket = apply {
        // Set via a duplicate descriptor, closed at once; the option stays on the socket. Before Android 10 fromSocket
        // returns the socket's own descriptor and closing it closes the socket, so the option is skipped there.
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.Q) return@apply
        runCatching {
            ParcelFileDescriptor.fromSocket(this)?.use { copy -> Os.setsockoptInt(copy.fileDescriptor, OsConstants.IPPROTO_TCP, TCP_NOTSENT_LOWAT, UNSENT_LOWAT) }
        }
    }

    companion object {
        /** Linux's option number (not in OsConstants). */
        private const val TCP_NOTSENT_LOWAT = 25

        /** Enough to keep a gigabit stream fed between writes, small next to a second of upload. */
        private const val UNSENT_LOWAT = 256 * 1024
    }
}

/**
 * Runs the call and hands the response to [read] on the IO pool. OkHttp answers once the headers are in and streams
 * the body after, so a body read on the main thread waits there for the network up to the read timeout (over HTTP/2
 * without a NetworkOnMainThreadException). Cancelling the coroutine cancels the call, which also ends a read in progress.
 */
internal suspend fun <T> Call.read(read: (Response) -> T): T = withContext(Dispatchers.IO) {
    val call = this@read
    val done = AtomicBoolean(false)
    // A blocking read does not see the coroutine's cancellation; this child does and cancels the call.
    val guard = launch(start = CoroutineStart.UNDISPATCHED) {
        try {
            awaitCancellation()
        } finally {
            if (!done.get()) call.cancel()
        }
    }
    try {
        call.await().use(read)
    } catch (e: IOException) {
        // The closed socket of a cancelled call is the cancellation, not a network failure.
        ensureActive()
        throw e
    } finally {
        done.set(true)
        guard.cancel()
    }
}

/** Awaits the call; cancelling the coroutine cancels the call. The body is read on the caller's thread: see [read]. */
internal suspend fun Call.await(): Response = suspendCancellableCoroutine { continuation ->
    continuation.invokeOnCancellation { cancel() }
    enqueue(object : Callback {
        override fun onResponse(call: Call, response: Response) {
            continuation.resume(response) { _, _, _ -> response.close() }
        }

        override fun onFailure(call: Call, e: IOException) {
            if (continuation.isActive) continuation.resumeWithException(e)
        }
    })
}
