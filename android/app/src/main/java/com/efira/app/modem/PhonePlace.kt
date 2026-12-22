package com.efira.app.modem

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.location.LocationRequest
import android.os.Build
import android.os.Looper
import android.os.SystemClock
import android.telephony.CellInfo
import android.telephony.CellInfoGsm
import android.telephony.CellInfoLte
import android.telephony.CellInfoNr
import android.telephony.CellInfoWcdma
import android.telephony.CellIdentityNr
import android.telephony.TelephonyManager
import androidx.core.content.ContextCompat
import androidx.core.location.LocationCompat
import androidx.core.location.LocationListenerCompat
import com.efira.app.BuildConfig
import com.efira.app.core.GpsSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The phone's location for the whole app: GNSS and network fixes, with GNSS checked for spoofing ([SpoofGuard]) while
 * [guarded] is true. While spoofed, the network location is used and the GNSS receiver is listened to directly until
 * its fixes are true again.
 */
class PhonePlace(private val context: Context, private val guarded: StateFlow<Boolean>) {
    private val prefs = context.getSharedPreferences("spoof_guard", Context.MODE_PRIVATE)
    private val guard = SpoofGuard(clockProven = prefs.getBoolean(CLOCK_PROVEN, false), say = { ModemJournal.add(it) })
    private val telephony: TelephonyManager? = context.getSystemService(TelephonyManager::class.java)

    /** Number of current GNSS listeners, and since when there has been none. */
    private val listening = MutableStateFlow(0)
    private var quietSince = 0L

    /** Non-null while GNSS is spoofed and the network location is used; null when trusted or nobody listens. */
    val spoofing: Flow<Spoofing?> = combine(guard.spoofing, listening) { found, count -> found.takeIf { count > 0 } }.distinctUntilChanged()

    /** When modem readings last reported the networks (Android isn't queried meanwhile). */
    @Volatile
    private var toldAt = 0L

    /** Current cells from the modem's readings: MCCs, identities ([SpoofGuard.cellKey]) and known station sites. */
    fun heard(mccs: Set<String>, cells: Set<String>, stations: List<Station>) {
        val now = SystemClock.elapsedRealtime()
        if (mccs.isNotEmpty()) toldAt = now
        guard.heard(mccs, cells, now)
        guard.served(stations, now)
    }

    /** Fixes from [source] every [everyMs] once permitted; first the last known fix, if younger than [freshMs]. */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun fixes(source: GpsSource, everyMs: Long, freshMs: Long = LAST_KNOWN_MS): Flow<Location> =
        guarded.flatMapLatest { on -> listen(source, everyMs, freshMs, on) }

    /** One fix: the last known one if younger than [freshMs], else the first new one within [timeoutMs]. */
    suspend fun locate(freshMs: Long, timeoutMs: Long): Location? {
        val manager = context.getSystemService(LocationManager::class.java) ?: return null
        if (guarded.value) {
            awaitCells()
            awaitWitness(manager)
        }
        return lastKnown(manager, GpsSource.ALL, freshMs) ?: withTimeoutOrNull(timeoutMs) { fixes(GpsSource.ALL, LOCATE_EVERY_MS, freshMs = 0).firstOrNull() }
    }

    /** True if the network location provider is enabled. Without it, a spoofed phone keeps its last true location. */
    val networkOn: Boolean
        get() = runCatching { context.getSystemService(LocationManager::class.java)?.isProviderEnabled(LocationManager.NETWORK_PROVIDER) }.getOrNull() == true

    /** True if any active provider exists; without one [locate] has nothing to wait for. */
    fun available(): Boolean = context.getSystemService(LocationManager::class.java)?.let { manager ->
        manager.getProviders(true).any { it != LocationManager.PASSIVE_PROVIDER }
    } == true

    private fun listen(source: GpsSource, everyMs: Long, freshMs: Long, guarded: Boolean): Flow<Location> = callbackFlow {
        val manager = context.getSystemService(LocationManager::class.java)
        var listener: Listening? = null
        if (!guarded) guard.forget(everything = true)
        val bySky = source != GpsSource.NETWORK
        if (bySky) begin()
        launch {
            while (!granted()) delay(1_000)
            manager ?: return@launch
            if (guarded) awaitCells()
            val own = Listening(manager, source, everyMs, guarded) { trySend(it) }
            listener = own
            if (!guarded) {
                lastKnown(manager, source, freshMs, guarded = false)?.let { trySend(it) }
                own.turn(spoofed = false)
                return@launch
            }
            launch {
                // Send the last known location once a witness exists, unless a new fix came first.
                awaitWitness(manager)
                if (!own.sent) lastKnown(manager, source, freshMs)?.let { trySend(it) }
            }
            launch {
                while (true) {
                    delay(HEAR_EVERY_MS)
                    if (SystemClock.elapsedRealtime() - toldAt > HEAR_EVERY_MS) hearCells()
                }
            }
            guard.spoofing.map { it != null }.distinctUntilChanged().collect { own.turn(it) }
        }
        awaitClose {
            listener?.stop()
            if (bySky) end()
        }
    }.flowOn(Dispatchers.Main)

    private fun begin() {
        if (listening.value == 0 && quietSince > 0 && SystemClock.elapsedRealtime() - quietSince > FORGET_MS) guard.forget()
        if (listening.value == 0) guard.begin(SystemClock.elapsedRealtime())
        listening.update { it + 1 }
    }

    private fun end() {
        listening.update { (it - 1).coerceAtLeast(0) }
        if (listening.value == 0) quietSince = SystemClock.elapsedRealtime()
    }

    private fun granted(): Boolean = listOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        .any { ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED }

    /**
     * Location listeners for [source]. GNSS: Android's fused provider where available (and GNSS-only wasn't requested),
     * else the GPS receiver; always the receiver while spoofed, since the fused location mixes true and false fixes.
     * Network: for its own location, or ([guarded]) as a witness against GNSS. Without the fused provider, network
     * fixes are dropped while GNSS gave one within [GPS_FRESH_MS] (interleaved network fixes, metres off, made the
     * track zigzag).
     */
    @SuppressLint("MissingPermission")
    private inner class Listening(
        private val manager: LocationManager,
        private val source: GpsSource,
        private val everyMs: Long,
        private val guarded: Boolean,
        private val send: (Location) -> Unit,
    ) {
        private val fused = source == GpsSource.ALL && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && LocationManager.FUSED_PROVIDER in manager.allProviders
        private var takenAt = 0L

        /** True once any fix was sent. */
        var sent = false
            private set
        private var sky: String? = null
        private var network = 0L
        private var witness: Location? = null

        /** The receiver's own fixes behind the fused ones, for their time: those the fused provider asks for anyway. */
        private val behind = LocationListenerCompat(::tellClock)
        private var hearsBehind = false

        // Compat listener: before Android 11 the platform's provider callbacks lack default bodies, breaking a lambda.
        private val fromSky = LocationListenerCompat { fix ->
            tellClock(fix)
            // A mock location is set on purpose: accepted unchecked.
            if (!guarded || mocked(fix) || guard.satellites(fix.weighed(SystemClock.elapsedRealtime()))) {
                takenAt = SystemClock.elapsedRealtime()
                sent = true
                send(fix)
            }
        }

        private val fromNetwork = LocationListenerCompat { fix ->
            if (guarded && !mocked(fix) && !guard.network(fix.weighed())) return@LocationListenerCompat
            witness = fix
            val wanted = when {
                source == GpsSource.NETWORK -> true
                guarded && guard.spoofing.value != null -> true
                source == GpsSource.ALL && !fused -> takenAt == 0L || SystemClock.elapsedRealtime() - takenAt >= GPS_FRESH_MS
                else -> false
            }
            if (wanted) {
                sent = true
                send(fix)
            }
        }

        fun turn(spoofed: Boolean) {
            // Use a recent network witness fix at once rather than waiting for the next one.
            if (spoofed) witness?.takeIf { SystemClock.elapsedRealtime() - it.elapsedRealtimeNanos / 1_000_000 < WITNESS_FRESH_MS }?.let(send)
            val nextSky = when {
                source == GpsSource.NETWORK -> null
                fused && !spoofed -> LocationManager.FUSED_PROVIDER
                else -> LocationManager.GPS_PROVIDER
            }
            if (nextSky != sky) {
                manager.removeUpdates(fromSky)
                sky = nextSky
                if (nextSky != null) ask(nextSky, everyMs, fromSky)
                hearBehind(guarded && nextSky == LocationManager.FUSED_PROVIDER)
            }
            val nextNetwork = when {
                source == GpsSource.NETWORK || spoofed || (source == GpsSource.ALL && !fused) -> everyMs
                guarded -> WITNESS_MS
                else -> 0L
            }
            if (nextNetwork != network) {
                manager.removeUpdates(fromNetwork)
                network = nextNetwork
                if (nextNetwork > 0) ask(LocationManager.NETWORK_PROVIDER, nextNetwork, fromNetwork)
            }
        }

        fun stop() {
            manager.removeUpdates(fromSky)
            manager.removeUpdates(fromNetwork)
            hearBehind(false)
        }

        private fun tellClock(fix: Location) {
            if (!guarded || fix.provider != LocationManager.GPS_PROVIDER || mocked(fix)) return
            guard.timed(SkyClock.gap(context, fix), SystemClock.elapsedRealtime())
            if (guard.clockProven && !prefs.getBoolean(CLOCK_PROVEN, false)) prefs.edit().putBoolean(CLOCK_PROVEN, true).apply()
        }

        /** Passive: costs no power, the receiver runs for others. */
        private fun hearBehind(on: Boolean) {
            if (on == hearsBehind || Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
            hearsBehind = on
            if (!on) return manager.removeUpdates(behind)
            runCatching {
                val request = LocationRequest.Builder(LocationRequest.PASSIVE_INTERVAL).setMinUpdateIntervalMillis(0).build()
                manager.requestLocationUpdates(LocationManager.GPS_PROVIDER, request, ContextCompat.getMainExecutor(context), behind)
            }
        }

        private fun ask(provider: String, everyMs: Long, listener: LocationListenerCompat) {
            runCatching {
                if (provider !in manager.allProviders) return
                // The fused provider defaults to balanced power (Wi-Fi and cells, GNSS rarely on). A track needs high
                // accuracy and a fix a second, even standing still: each reading is placed at the last fix
                // (ModemTrack).
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && provider == LocationManager.FUSED_PROVIDER) {
                    val request = LocationRequest.Builder(everyMs)
                        .setQuality(LocationRequest.QUALITY_HIGH_ACCURACY)
                        .build()
                    manager.requestLocationUpdates(provider, request, ContextCompat.getMainExecutor(context), listener)
                } else {
                    manager.requestLocationUpdates(provider, everyMs, 0f, listener, Looper.getMainLooper())
                }
            }
        }
    }

    /** The last known fix from [source]'s providers, if younger than [freshMs] and (when guarded) plausible. */
    @SuppressLint("MissingPermission")
    private fun lastKnown(manager: LocationManager, source: GpsSource, freshMs: Long, guarded: Boolean = this.guarded.value): Location? {
        val now = SystemClock.elapsedRealtime()
        fun of(provider: String): Location? = runCatching { manager.getLastKnownLocation(provider) }.getOrNull()
        fun fresh(fix: Location): Boolean = now - fix.elapsedRealtimeNanos / 1_000_000 < freshMs
        fun checked(fix: Location): Boolean = guarded && !mocked(fix)
        val network = of(LocationManager.NETWORK_PROVIDER)?.takeIf { !checked(it) || guard.network(it.weighed()) }
        val sky = when {
            source == GpsSource.NETWORK -> emptyList()
            source == GpsSource.ALL && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> listOf(LocationManager.FUSED_PROVIDER, LocationManager.GPS_PROVIDER)
            else -> listOf(LocationManager.GPS_PROVIDER)
        }.mapNotNull(::of).filter { fresh(it) && (!checked(it) || guard.plausible(it.weighed())) }
        val spoofed = guarded && guard.spoofing.value != null
        return sky.maxByOrNull { it.elapsedRealtimeNanos } ?: network?.takeIf { fresh(it) && (source != GpsSource.SATELLITES || spoofed) }
    }

    /** Debug builds check mock fixes like real ones: the emulator's network location is a mock. */
    private fun mocked(fix: Location): Boolean = LocationCompat.isMock(fix) && !BuildConfig.DEBUG

    /** A [Fix] timed by elapsed realtime, since [Location.getTime] is spoofed along with the position. */
    private fun Location.weighed(at: Long = elapsedRealtimeNanos / 1_000_000) =
        Fix(latitude, longitude, if (hasAccuracy()) accuracy.toDouble() else UNKNOWN_ACCURACY_M, at)

    /** Waits until the current network is known before the first fix: cached cells, or briefly for new ones. */
    private suspend fun awaitCells() {
        val now = SystemClock.elapsedRealtime()
        if (telephony == null || (now - toldAt <= HEAR_EVERY_MS && guard.hears(now))) return
        hearCells()
        withTimeoutOrNull(FIRST_CELLS_MS) { while (!guard.hears(SystemClock.elapsedRealtime())) delay(50) }
    }

    /** Waits briefly for a witness to check the first fix against: last or new network location, or a station. */
    @SuppressLint("MissingPermission")
    private suspend fun awaitWitness(manager: LocationManager) {
        runCatching { manager.getLastKnownLocation(LocationManager.NETWORK_PROVIDER) }.getOrNull()?.takeIf { !mocked(it) }?.let { guard.network(it.weighed()) }
        withTimeoutOrNull(FIRST_WITNESS_MS) { while (!guard.witnessed(SystemClock.elapsedRealtime())) delay(50) }
    }

    /** Asks Android for the current cells' networks, since modem readings may be off. */
    @SuppressLint("MissingPermission")
    private fun hearCells() {
        val manager = telephony ?: return
        fun take(cells: List<CellInfo>?) {
            val now = SystemClock.elapsedRealtime()
            val on = cells.orEmpty().filter { it.isRegistered && now - heardAt(it) < HEARD_KEPT_MS }
            // Only recently heard cells count as identities: the phone may have left older ones.
            guard.heard(on.mapNotNull(::mccOf).toSet(), on.filter { now - heardAt(it) < CELL_KEPT_MS }.mapNotNull(::keyOf).toSet(), now)
        }
        runCatching { take(manager.allCellInfo) }
        // allCellInfo is cached; this requests a fresh list (it arrives later, via the callback).
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) runCatching {
            manager.requestCellInfoUpdate(ContextCompat.getMainExecutor(context), object : TelephonyManager.CellInfoCallback() {
                override fun onCellInfo(cellInfo: MutableList<CellInfo>) = take(cellInfo)
            })
        }
    }

    /** When the modem reported the cell, in elapsed realtime ms. */
    @Suppress("DEPRECATION")
    private fun heardAt(cell: CellInfo): Long =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) cell.timestampMillis else cell.timeStamp / 1_000_000

    private fun mccOf(cell: CellInfo): String? {
        fun own(number: Int): String? = number.takeIf { it in 1..999 }?.toString()?.padStart(3, '0')
        val new = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
        @Suppress("DEPRECATION")
        return when {
            cell is CellInfoLte -> if (new) cell.cellIdentity.mccString else own(cell.cellIdentity.mcc)
            cell is CellInfoWcdma -> if (new) cell.cellIdentity.mccString else own(cell.cellIdentity.mcc)
            cell is CellInfoGsm -> if (new) cell.cellIdentity.mccString else own(cell.cellIdentity.mcc)
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && cell is CellInfoNr -> (cell.cellIdentity as? CellIdentityNr)?.mccString
            else -> null
        }
    }

    private fun keyOf(cell: CellInfo): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return null
        return when {
            cell is CellInfoLte -> cell.cellIdentity.let { SpoofGuard.cellKey(it.mccString, it.mncString, null, known(it.ci.toLong()), wide = true) }
            cell is CellInfoWcdma -> cell.cellIdentity.let { SpoofGuard.cellKey(it.mccString, it.mncString, it.lac, known(it.cid.toLong()), wide = false) }
            cell is CellInfoGsm -> cell.cellIdentity.let { SpoofGuard.cellKey(it.mccString, it.mncString, it.lac, known(it.cid.toLong()), wide = false) }
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && cell is CellInfoNr ->
                (cell.cellIdentity as? CellIdentityNr)?.let { SpoofGuard.cellKey(it.mccString, it.mncString, null, known(it.nci), wide = true) }
            else -> null
        }
    }

    private fun known(id: Long): Long? = id.takeIf { it > 0 && it != CellInfo.UNAVAILABLE.toLong() && it != CellInfo.UNAVAILABLE_LONG }

    private companion object {
        /** Maximum age of a last known fix used at once; an hours-old one is likely wrong. */
        const val LAST_KNOWN_MS = 120_000L

        /** [GpsSource.ALL] without the fused provider: network fixes are dropped while GNSS had one this recently. */
        const val GPS_FRESH_MS = 10_000L

        /** Network witness fix interval while guarded. */
        const val WITNESS_MS = 20_000L
        const val WITNESS_FRESH_MS = 60_000L

        /** How often Android is asked for the current network while modem readings don't report it. */
        const val HEAR_EVERY_MS = 15_000L

        const val CELL_KEPT_MS = 10_000L

        /** How long the first fix waits for the current network and for a witness. */
        const val FIRST_CELLS_MS = 1_500L
        const val FIRST_WITNESS_MS = 3_000L

        /** Maximum age of Android's cached cells. */
        const val HEARD_KEPT_MS = 600_000L

        const val LOCATE_EVERY_MS = 1_000L

        /** Spoof state is forgotten after nobody listened for this long. */
        const val FORGET_MS = 300_000L

        const val UNKNOWN_ACCURACY_M = 1_000.0

        /** Whether this phone's receiver was ever seen telling the right time. */
        const val CLOCK_PROVEN = "clock_proven"
    }
}
