package com.efira.app.modem

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.Build
import android.telephony.CellInfo
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import androidx.core.content.ContextCompat
import cz.mroczis.netmonster.core.db.model.NetworkType
import cz.mroczis.netmonster.core.factory.NetMonsterFactory
import cz.mroczis.netmonster.core.model.cell.CellCdma
import cz.mroczis.netmonster.core.model.cell.CellGsm
import cz.mroczis.netmonster.core.model.cell.CellLte
import cz.mroczis.netmonster.core.model.cell.CellNr
import cz.mroczis.netmonster.core.model.cell.CellWcdma
import cz.mroczis.netmonster.core.model.cell.ICell
import cz.mroczis.netmonster.core.model.connection.PrimaryConnection
import cz.mroczis.netmonster.core.model.connection.SecondaryConnection
import cz.mroczis.netmonster.core.model.nr.NrNsaState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

/**
 * Reads the modem without root through Android's telephony API and NetMonster Core (Apache 2.0), which fixes known
 * vendor quirks in what the RIL returns: each SIM's serving cell with its levels, and the neighbours the modem measures
 * (PCI and channel only). [extras] adds registration, NR state, IMS, data connections and link (AndroidExtras). Needs
 * root: aggregated carriers on most phones (an Exynos 5400 lists LTE SCells but no NR ones beyond the first; only
 * their count while connected), layers 1 and 2, and signalling.
 */
class AndroidSource(private val context: Context) {
    private val netMonster by lazy { NetMonsterFactory.get(context) }
    private val telephony: TelephonyManager? = context.getSystemService(TelephonyManager::class.java)
    private val subscriptions: SubscriptionManager? = context.getSystemService(SubscriptionManager::class.java)
    private val location: LocationManager? = context.getSystemService(LocationManager::class.java)

    /** What Android reports beside the cells (registration, NR, IMS, connections, link), for the log. */
    internal val extras = AndroidExtras(context)

    /** Signalled on a service state or status bar icon change, to read again at once. */
    private val nudges = Channel<Unit>(Channel.CONFLATED)

    init {
        extras.onChange = { nudges.trySend(Unit) }
    }

    /**
     * A reading every [intervalMs] from the previous start, so downstream work (0.5 s or more for a root source on a
     * slow phone) doesn't stretch it; a change Android reports brings the next one forward.
     */
    fun readings(intervalMs: Long = 1_500): Flow<Reading> = readings { intervalMs }

    /** As [readings], with [intervalMs] asked each round: a root source's setting can change while it reads. */
    fun readings(intervalMs: () -> Long): Flow<Reading> = flow {
        try {
            while (true) {
                val started = android.os.SystemClock.elapsedRealtime()
                emit(read())
                val interval = intervalMs()
                val pause = (interval - (android.os.SystemClock.elapsedRealtime() - started)).coerceAtLeast(MIN_GAP_MS)
                // On a change, read again, but no sooner than [NUDGE_GAP_MS] after the previous reading started (nor
                // later than the interval).
                if (withTimeoutOrNull(pause) { nudges.receive() } != null) {
                    delay((minOf(NUDGE_GAP_MS, interval) - (android.os.SystemClock.elapsedRealtime() - started)).coerceAtLeast(0))
                }
            }
        } finally {
            extras.stop()
        }
    }.flowOn(Dispatchers.IO)

    /** Brings the next reading forward, as a change Android reports does. */
    fun nudge() {
        nudges.trySend(Unit)
    }

    val permitted: Boolean
        get() = PERMISSIONS.all { ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED }

    @SuppressLint("MissingPermission")
    private suspend fun read(): Reading {
        if (!permitted) return Reading.Stopped(Blocked.PERMISSION)
        val locationEnabled = location?.let { manager ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) manager.isLocationEnabled
            else runCatching {
                manager.isProviderEnabled(LocationManager.GPS_PROVIDER) || manager.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
            }.getOrDefault(true)
        } ?: true
        if (!locationEnabled) return Reading.Stopped(Blocked.LOCATION_OFF)
        val manager = telephony ?: return Reading.Stopped(Blocked.NO_SIM)
        val listed = SimSlots.active(subscriptions)
            // Named by the network each SIM is on now, not its provider (eSIM reseller, home network when roaming).
            .map { Sim(it.subscriptionId, it.simSlotIndex, network(manager, it.subscriptionId)) }
        // Some systems (MIUI) return an empty SIM list whatever the permissions: then ask slot by slot.
        val sims = listed.ifEmpty { slots(manager) }
        if (sims.isEmpty()) return Reading.Stopped(Blocked.NO_SIM)

        // Android serves cached cells until the modem is asked again: request per SIM first (up to 2 s). NetMonster's
        // own request gives up after 0.5 s; Android asks the modem at most every 2 s (10 s with the screen off) and
        // answers it from ours.
        for (sim in sims) refresh(manager.createForSubscriptionId(sim.subscriptionId))
        val cells = if (listed.isNotEmpty()) {
            runCatching { netMonster.getCells() }.onFailure { android.util.Log.w(TAG, "cells", it) }.getOrDefault(emptyList())
        } else {
            // NetMonster's merged list relies on the same SIM list; without one, read each SIM's cells.
            sims.flatMap { sim -> runCatching { NetMonsterFactory.getTelephony(context, sim.subscriptionId).getAllCellInfo() }.getOrDefault(emptyList()) }
        }
        val bySim = cells.groupBy { it.subscriptionId }
        val linked = HashMap<Int, Boolean>()
        val read = sims.map { sim ->
            val mode = runCatching { netMonster.getNetworkType(sim.subscriptionId) }.getOrNull()
            val phone = manager.createForSubscriptionId(sim.subscriptionId)
            val serving = servingLte(phone)
            val (listed, simMode) = servingOf(bySim[sim.subscriptionId].orEmpty().mapNotNull(::toRadioCell), mode.toMode())
            val seen = listed.withServingSignal(serving?.sinr, serving?.cqi, serving?.rssi)
            val connected = linkUp(phone, sim.subscriptionId, seen)
            linked[sim.subscriptionId] = connected
            val own = seen.withoutAdvanceUnless(connected)
            SimRadio(
                subscriptionId = sim.subscriptionId,
                slot = sim.slot,
                carrier = sim.carrier,
                mode = simMode,
                cells = own,
                // GSM: Android reports the packet bearer, GPRS or EDGE, as the network type; plain GSM without one.
                packet = (mode as? NetworkType.Gsm)?.technology?.let { it == TelephonyManager.NETWORK_TYPE_GPRS || it == TelephonyManager.NETWORK_TYPE_EDGE },
                egprs = (mode as? NetworkType.Gsm)?.technology?.let {
                    when (it) {
                        TelephonyManager.NETWORK_TYPE_EDGE -> true
                        TelephonyManager.NETWORK_TYPE_GPRS -> false
                        else -> null
                    }
                },
            )
        }
        // Everything else Android reports goes into the log; withNetwork applies what the SIM's reading needs.
        val networks = extras.read(read.map { AndroidExtras.Sim(it.subscriptionId, it.slot, it.primary) })
        val marked = read.map { sim ->
            val network = networks[sim.subscriptionId]
            if (network?.nrState == AndroidNetwork.NR_CONNECTED) tellsConnected += sim.subscriptionId
            sim.withNetwork(network, linked[sim.subscriptionId] == true, sim.subscriptionId in tellsConnected)
        }
        return Reading.Cells(RadioSnapshot(SourceKind.ANDROID, System.currentTimeMillis(), marked))
    }

    /** Subscriptions this phone has reported NR state "Connected" for: it uses that state for NR next to the anchor. */
    private val tellsConnected: MutableSet<Int> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    private class Sim(val subscriptionId: Int, val slot: Int, val carrier: String)

    /** Last data activity per subscription, in SystemClock.elapsedRealtime() ms. */
    private val movedAt = java.util.concurrent.ConcurrentHashMap<Int, Long>()

    /** Whether the SIM seems connected: aggregated carriers (only in a connection), recent data, or a call. */
    @SuppressLint("MissingPermission")
    private fun linkUp(manager: TelephonyManager, subscriptionId: Int, cells: List<RadioCell>): Boolean {
        val now = android.os.SystemClock.elapsedRealtime()
        val activity = runCatching { manager.dataActivity }.getOrDefault(TelephonyManager.DATA_ACTIVITY_NONE)
        if (activity in MOVING) movedAt[subscriptionId] = now
        val call = runCatching {
            @Suppress("DEPRECATION")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) manager.callStateForSubscription else manager.callState
        }.getOrDefault(TelephonyManager.CALL_STATE_IDLE)
        return linkUp(cells, movedAt[subscriptionId]?.let { now - it }, call != TelephonyManager.CALL_STATE_IDLE)
    }

    /** SINR, CQI and RSSI of the serving LTE cell from the SIM's SignalStrength; null without LTE there. */
    private fun servingLte(manager: TelephonyManager): ServingLte? {
        // getCellSignalStrengths needs Android 10.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        val lte = runCatching { manager.signalStrength?.getCellSignalStrengths(android.telephony.CellSignalStrengthLte::class.java)?.firstOrNull() }.getOrNull()
            ?: return null
        return ServingLte(
            sinr = lte.rssnr.takeIf { it in -20..30 }?.toDouble(),
            cqi = lte.cqi.takeIf { it in 0..15 },
            rssi = lte.rssi.takeIf { it in -113..-51 }?.toDouble(),
        )
    }

    /** dB, 0–15, dBm. */
    private class ServingLte(val sinr: Double?, val cqi: Int?, val rssi: Double?)

    private fun network(manager: TelephonyManager, id: Int): String =
        runCatching { manager.createForSubscriptionId(id).networkOperatorName }.getOrNull().orEmpty()

    /** SIMs found slot by slot, for an empty SIM list: each slot's subscription if its card is ready. */
    @Suppress("DEPRECATION")
    private fun slots(manager: TelephonyManager): List<Sim> {
        val count = if (android.os.Build.VERSION.SDK_INT >= 30) manager.activeModemCount else manager.phoneCount
        return (0 until count).mapNotNull { slot ->
            val id = SimSlots.subscription(subscriptions, slot) ?: return@mapNotNull null
            val own = manager.createForSubscriptionId(id)
            if (own.simState != TelephonyManager.SIM_STATE_READY) return@mapNotNull null
            Sim(id, slot, own.networkOperatorName.orEmpty())
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun refresh(manager: TelephonyManager) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        withTimeoutOrNull(REFRESH_TIMEOUT_MS) {
            suspendCancellableCoroutine { continuation ->
                val callback = object : TelephonyManager.CellInfoCallback() {
                    override fun onCellInfo(cellInfo: MutableList<CellInfo>) {
                        if (continuation.isActive) continuation.resume(Unit)
                    }

                    override fun onError(errorCode: Int, detail: Throwable?) {
                        if (continuation.isActive) continuation.resume(Unit)
                    }
                }
                runCatching { manager.requestCellInfoUpdate(Runnable::run, callback) }
                    .onFailure { if (continuation.isActive) continuation.resume(Unit) }
            }
        }
    }

    companion object {
        /** Android treats cells as location; the SIM list and network type need the phone state. */
        val PERMISSIONS = arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.READ_PHONE_STATE)
        private const val REFRESH_TIMEOUT_MS = 2_000L

        /** Minimum pause between two readings, however long one took. */
        private const val MIN_GAP_MS = 100L

        /** Minimum time from one reading to the next when a change brings it forward. */
        private const val NUDGE_GAP_MS = 400L
        private const val TAG = "Modem"

        private val MOVING = setOf(TelephonyManager.DATA_ACTIVITY_IN, TelephonyManager.DATA_ACTIVITY_OUT, TelephonyManager.DATA_ACTIVITY_INOUT)
    }
}

/**
 * How long a SIM counts as connected after its last data. Networks release the connection some 10–15 s after traffic
 * stops (~14 s measured on Telekom.de), so within this time the timing advance is current, not left over.
 */
internal const val LINK_HOLD_MS = 10_000L

/** [linkUp] on read values: the cells, ms since the SIM last moved data (null: none seen), a call on it. */
internal fun linkUp(cells: List<RadioCell>, sinceDataMs: Long?, call: Boolean): Boolean =
    call || cells.any { it.role == CellRole.SECONDARY } || (sinceDataMs != null && sinceDataMs < LINK_HOLD_MS)

/**
 * Fills the serving LTE cell's missing SINR, CQI and RSSI from SignalStrength (CellInfo lacks SINR and CQI on an
 * X52, RSSI on an Exynos 5400); these lag, as SignalStrength updates only on threshold crossings.
 */
internal fun List<RadioCell>.withServingSignal(sinr: Double?, cqi: Int?, rssi: Double? = null): List<RadioCell> = map { cell ->
    if (cell.role != CellRole.PRIMARY || cell.rat != Rat.LTE) cell
    else if ((cell.sinr != null || sinr == null) && (cell.cqi != null || cqi == null) && (cell.rssi != null || rssi == null)) cell
    else cell.copy(sinr = cell.sinr ?: sinr, cqi = cell.cqi ?: cqi, rssi = cell.rssi ?: rssi, sinrReported = cell.sinrReported || (cell.sinr == null && sinr != null))
}

/**
 * For an NR leg known only by its levels (NetMonster's cell from SignalStrength's NR part on Qualcomm, no PCI or
 * channel), marks the SINR as the signal report's.
 */
internal fun RadioCell.withReportedNrSinr(): RadioCell =
    if (rat == Rat.NR && pci == null && arfcn == null && sinr != null && !sinrReported) copy(sinrReported = true) else this

/** Drops the timing advance unless connected: the modem has none then, but Android keeps the last one. */
internal fun List<RadioCell>.withoutAdvanceUnless(connected: Boolean): List<RadioCell> =
    if (connected) this else map { if (it.timingAdvance != null || it.timingAdvanceUs != null) it.copy(timingAdvance = null, timingAdvanceUs = null) else it }

/**
 * Clears the RSRP of an LTE cell given as −51 dBm with no RSRQ: a Galaxy's radio fills that in for a carrier it has not
 * measured yet (an SCell in its first seconds, Exynos 2400), as it does −51 for an unread RSSI. A measured cell has both.
 */
internal fun RadioCell.withoutFillerLevel(): RadioCell =
    if (rat == Rat.LTE && role != CellRole.PRIMARY && rsrp == FILLER_DBM && rsrq == null) copy(rsrp = null) else this

private const val FILLER_DBM = -51.0

/**
 * Clears NR zeros meaning "not measured": a Shannon modem (Exynos 5400) gives an unread SS-SINR and timing advance as 0
 * together, CSI-SINR as 0 without CSI levels. A real 0 dB has a non-zero (or no) timing advance, or CSI RSRP or RSRQ.
 */
internal fun RadioCell.withoutUnreadZeros(): RadioCell {
    if (rat != Rat.NR) return this
    val ss = sinr == 0.0 && timingAdvanceUs == 0
    val csi = csiSinr == 0.0 && csiRsrp == null && csiRsrq == null
    if (!ss && !csi) return this
    return copy(sinr = if (ss) null else sinr, timingAdvanceUs = if (ss) null else timingAdvanceUs, csiSinr = if (csi) null else csiSinr)
}

/**
 * Applies what Android reports beside the cells ([network]): emergency-only, NR next to the anchor ([withNrLeg]), GPRS
 * or EDGE ([withDataRat]), carriers while [linked]; [tellsConnected]: reported "Connected" before.
 */
internal fun SimRadio.withNetwork(network: AndroidNetwork?, linked: Boolean, tellsConnected: Boolean): SimRadio {
    if (network == null) return this
    var sim = if (network.emergencyOnly == true) copy(limited = true) else this
    sim = sim.withNrLeg(network.nrState, tellsConnected)
    sim = sim.withDataRat(network.data?.takeIf { it.registered }?.rat)
    // Android keeps an idle SIM's bandwidths from its last connection: count carriers only while connected.
    if (linked && network.bandwidthsKhz.size >= 2) sim = sim.copy(carriers = network.bandwidthsKhz.size)
    return sim
}

/**
 * Sets NR next to the LTE anchor from the data registration's NR state, not from the network type and cells: since
 * Android 12 ServiceState's text shows "nrState=****" where NetMonster parses it (AndroidExtras uses the getter), so
 * its guess rests on an NR level SignalStrength may keep after NR is gone. "Connected" is NSA. "None", "Restricted", or
 * "Not restricted" on a phone that reports "Connected" ([tellsConnected]) is LTE: a level-only NR cell is dropped, a
 * listed one becomes a neighbour. (Phones that never report "Connected" say "Not restricted" on NR too.)
 */
internal fun SimRadio.withNrLeg(state: String?, tellsConnected: Boolean): SimRadio {
    if (primary?.rat != Rat.LTE) return this
    val leg = when (state) {
        AndroidNetwork.NR_CONNECTED -> true
        AndroidNetwork.NR_NONE, AndroidNetwork.NR_RESTRICTED -> false
        AndroidNetwork.NR_NOT_RESTRICTED -> if (tellsConnected) false else null
        else -> null
    } ?: return this
    if (leg) return if (mode == NetworkMode.NR_NSA) this else copy(mode = NetworkMode.NR_NSA)
    if (mode != NetworkMode.NR_NSA && cells.none { it.rat == Rat.NR && it.role == CellRole.SECONDARY }) return this
    val kept = cells.mapNotNull { cell ->
        when {
            cell.rat != Rat.NR || cell.role != CellRole.SECONDARY -> cell
            cell.pci == null && cell.arfcn == null -> null
            else -> cell.copy(role = CellRole.NEIGHBOUR)
        }
    }
    return copy(mode = if (mode == NetworkMode.NR_NSA) NetworkMode.LTE else mode, cells = kept.ordered())
}

/**
 * Sets GPRS or EDGE from the data registration ([rat], while registered) where the network type said plain GSM: with
 * Wi-Fi calling holding the IMS, Android's data type is IWLAN and NetMonster falls back to the voice side's.
 */
internal fun SimRadio.withDataRat(rat: Int?): SimRadio {
    if (mode != NetworkMode.GSM || packet == true) return this
    return when (rat) {
        TelephonyManager.NETWORK_TYPE_EDGE -> copy(packet = true, egprs = true)
        TelephonyManager.NETWORK_TYPE_GPRS -> copy(packet = true, egprs = false)
        else -> this
    }
}

private fun NetworkType?.toMode(): NetworkMode = when (this) {
    is NetworkType.Nr.Sa -> NetworkMode.NR_SA
    is NetworkType.Nr.Nsa -> when {
        nrNsaState.connection == NrNsaState.Connection.Connected -> NetworkMode.NR_NSA
        technology == NetworkType.LTE_CA_NR -> NetworkMode.LTE_CA
        else -> NetworkMode.LTE
    }
    is NetworkType.Lte -> if (technology == NetworkType.LTE_CA) NetworkMode.LTE_CA else NetworkMode.LTE
    is NetworkType.Wcdma -> NetworkMode.WCDMA
    is NetworkType.Cdma -> when (technology) {
        NetworkType.EVDO_0, NetworkType.EVDO_A, NetworkType.EVDO_B, NetworkType.EHRPD -> NetworkMode.EVDO
        else -> NetworkMode.CDMA
    }
    is NetworkType.Gsm -> NetworkMode.GSM
    else -> NetworkMode.NONE
}

/**
 * A SIM's network mode: its network type ([told]), unless missing (some systems, e.g. MIUI) or at odds with a 2G or 3G
 * serving cell, which then decides (MIUI 10 gave a voice-only GSM SIM the data SIM's LTE).
 */
internal fun modeOf(told: NetworkMode, serving: RadioCell?): NetworkMode {
    val byCell = modeOf(serving)
    return when {
        told == NetworkMode.NONE -> byCell
        (byCell == NetworkMode.GSM || byCell == NetworkMode.WCDMA) && told != byCell -> byCell
        else -> told
    }
}

/**
 * A SIM's cells in order and its network mode, from Android's cells and network type ([told]): the serving cell is the
 * first PRIMARY one left after [withoutSideLegs].
 */
internal fun servingOf(cells: List<RadioCell>, told: NetworkMode): Pair<List<RadioCell>, NetworkMode> {
    val listed = cells.withoutSideLegs(told).ordered()
    return listed to modeOf(told, listed.firstOrNull { it.role == CellRole.PRIMARY })
}

/**
 * Leaves out a registered CDMA or 1xEV cell listed beside the technology Android registers the SIM on (a
 * 1x voice leg beside LTE data): it would outrank that cell by level, which is measured differently. Kept when Android
 * names its technology, or names none and no other cell is registered. Neighbours stay.
 */
internal fun List<RadioCell>.withoutSideLegs(told: NetworkMode): List<RadioCell> {
    fun side(cell: RadioCell) = cell.role == CellRole.PRIMARY && (cell.rat == Rat.CDMA || cell.rat == Rat.EVDO)
    if (none(::side)) return this
    val alone = told == NetworkMode.NONE && none { it.role == CellRole.PRIMARY && !side(it) }
    return filter { cell ->
        !side(cell) || alone || told == NetworkMode.CDMA || told == NetworkMode.EVDO
    }
}

/** A SIM's network mode from its serving cell alone, for when the network type is unknown. */
internal fun modeOf(serving: RadioCell?): NetworkMode = when (serving?.rat) {
    Rat.GSM -> NetworkMode.GSM
    Rat.WCDMA -> NetworkMode.WCDMA
    Rat.LTE -> NetworkMode.LTE
    Rat.NR -> NetworkMode.NR_SA
    Rat.CDMA -> NetworkMode.CDMA
    Rat.EVDO -> NetworkMode.EVDO
    null -> NetworkMode.NONE
}

private fun ICell.role(): CellRole = when (connectionStatus) {
    is PrimaryConnection -> CellRole.PRIMARY
    is SecondaryConnection -> CellRole.SECONDARY
    else -> CellRole.NEIGHBOUR
}

internal fun toRadioCell(cell: ICell): RadioCell? = when (cell) {
    is CellLte -> RadioCell(
        rat = Rat.LTE, role = cell.role(), mcc = cell.network?.mcc, mnc = cell.network?.mnc, tac = cell.tac,
        cellId = cell.eci?.toLong(), pci = cell.pci, arfcn = cell.band?.downlinkEarfcn, band = cell.band?.number,
        bandwidthKhz = cell.bandwidth, rsrp = cell.signal.rsrp, rsrq = cell.signal.rsrq, rssi = cell.signal.rssi?.toDouble(),
        sinr = cell.signal.snr, cqi = cell.signal.cqi, timingAdvance = cell.signal.timingAdvance,
    ).withoutFillerLevel()
    is CellNr -> RadioCell(
        rat = Rat.NR, role = cell.role(), mcc = cell.network?.mcc, mnc = cell.network?.mnc, tac = cell.tac,
        cellId = cell.nci, pci = cell.pci, arfcn = cell.band?.downlinkArfcn, band = cell.band?.number,
        rsrp = cell.signal.ssRsrp?.toDouble(), rsrq = cell.signal.ssRsrq?.toDouble(), sinr = cell.signal.ssSinr?.toDouble(),
        // NetMonster passes Android's getTimingAdvanceMicros: microseconds, not TA steps.
        timingAdvanceUs = cell.signal.timingAdvance,
        csiRsrp = cell.signal.csiRsrp?.toDouble(), csiRsrq = cell.signal.csiRsrq?.toDouble(), csiSinr = cell.signal.csiSinr?.toDouble(),
    ).withoutUnreadZeros().withReportedNrSinr()
    is CellWcdma -> RadioCell(
        rat = Rat.WCDMA, role = cell.role(), mcc = cell.network?.mcc, mnc = cell.network?.mnc, tac = cell.lac,
        cellId = cell.ci?.toLong(), pci = cell.psc, arfcn = cell.band?.downlinkUarfcn, band = cell.band?.number,
        rsrp = cell.signal.rscp?.toDouble(), rsrq = cell.signal.ecno?.toDouble(), rssi = cell.signal.rssi?.toDouble(),
    )
    is CellGsm -> RadioCell(
        rat = Rat.GSM, role = cell.role(), mcc = cell.network?.mcc, mnc = cell.network?.mnc, tac = cell.lac,
        cellId = cell.cid?.toLong(), pci = cell.bsic, arfcn = cell.band?.arfcn, band = cell.band?.number,
        rssi = cell.signal.rssi?.toDouble(), timingAdvance = cell.signal.timingAdvance,
    )
    is CellCdma -> {
        val evdo = cell.signal.cdmaRssi == null && (cell.signal.evdoRssi != null || cell.signal.evdoEcio != null || cell.signal.evdoSnr != null)
        RadioCell(
            rat = if (evdo) Rat.EVDO else Rat.CDMA,
            role = cell.role(),
            mcc = cell.network?.mcc,
            mnc = cell.network?.mnc ?: cell.sid.toString(),
            tac = cell.nid,
            cellId = cell.bid?.toLong(),
            rssi = (if (evdo) cell.signal.evdoRssi else cell.signal.cdmaRssi)?.toDouble() ?: cell.signal.dbm?.toDouble(),
            rsrq = if (evdo) cell.signal.evdoEcio else cell.signal.cdmaEcio,
            // getEvdoSnr is a 0–8 level, not dB: no SINR.
        )
    }
    else -> null
}

/**
 * The serving cell first, then its aggregated carriers in the source's order, then the neighbours from the strongest.
 * Sources list carriers by SCell index (QMI, DIAG slots); the stable sort keeps that, so S1…Sn stay put as levels move.
 */
internal fun List<RadioCell>.ordered(): List<RadioCell> =
    sortedWith(compareBy<RadioCell> { it.role.ordinal }.thenByDescending { if (it.role == CellRole.SECONDARY) 0.0 else it.rsrp ?: it.rssi ?: -999.0 })
