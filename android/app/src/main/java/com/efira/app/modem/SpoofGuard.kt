package com.efira.app.modem

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlin.math.abs

/** A position fix for [SpoofGuard]; [at] is elapsed realtime, ms (a spoofed receiver's own clock is spoofed too). */
class Fix(val lat: Double, val lon: Double, val accuracyM: Double, val at: Long)

/**
 * A serving cell's station location and how far the cell reaches: [nearM] typically (from the timing advance when
 * known), [farM] the most its frequency (and, loosely, the advance) allows.
 */
class Station(val id: String, val lat: Double, val lon: Double, val nearM: Double, val farM: Double) {
    companion object {
        /**
         * [spreadM]: how far the cell may be from that point (a station with several sites); [taStepM]: metres per
         * timing advance unit.
         */
        fun of(id: String, lat: Double, lon: Double, cell: RadioCell, spreadM: Double = 0.0, taStepM: Double = RadioCell.LTE_TA_STEP_M): Station {
            val mhz = cell.arfcn?.let { channel ->
                when (cell.rat) {
                    Rat.LTE -> com.efira.app.modem.qc.lteDownlinkMhz(channel)
                    Rat.NR -> nrArfcnMhz(channel)
                    // UARFCN: five per MHz, except band VIII (900 MHz) with its offset (TS 25.101, table 5.1).
                    Rat.WCDMA -> if (channel in 2_937..3_088) 340 + channel / 5.0 else (channel / 5.0).takeIf { it > 1_800 }
                    Rat.CDMA, Rat.EVDO -> cell.band?.let { com.efira.app.modem.qc.cdmaDownlinkMhz(it, channel) }
                    Rat.GSM -> null
                }
            }
            val (near, far) = when {
                mhz == null -> 35_000.0 to 50_000.0
                mhz < 1_000 -> 25_000.0 to 50_000.0
                mhz < 3_000 -> 12_000.0 to 30_000.0
                mhz < 8_000 -> 6_000.0 to 15_000.0
                else -> 2_000.0 to 5_000.0
            }
            // The advance is at least the distance to the station; the margin covers site error and remote radio heads.
            val advance = cell.timingAdvanceMetres(taStepM)
            val reach = advance?.let { it + TA_MARGIN_M } ?: near
            val most = advance?.let { minOf(far, it + TA_FAR_MARGIN_M) } ?: far
            return Station(id, lat, lon, reach + spreadM, maxOf(most, reach) + spreadM)
        }

        private const val TA_MARGIN_M = 3_000.0

        /** Some phones report a stale advance. */
        private const val TA_FAR_MARGIN_M = 10_000.0
    }
}

/** GNSS is distrusted: since when (wall clock), and the position it reports ([lat], [lon]). */
data class Spoofing(val since: Long, val lat: Double, val lon: Double, val signs: Set<SpoofGuard.Sign>)

/**
 * Detects GNSS spoofing. GPS is spoofed around war zones, the Baltic, the Middle East and elsewhere (a phone in Europe
 * may be told it is in Lima). GNSS fixes are checked against non-satellite evidence: the
 * country of the network on air ([NetworkReach]), the serving cell's station, where that cell was heard before, the
 * network location (Wi-Fi and cells), plausible speed, and network time ([SkyClock]). Once spoofing is declared
 * ([spoofing]) the network location is used until GNSS fixes have agreed with the evidence for a while.
 *
 * Any single witness may be wrong (the network location is a train's Wi-Fi learnt in another town, a station in a file
 * is misplaced, the previous location was wrong), so apart from the country and the time it takes two signs, or one
 * against a location nothing supports. Without any witness (no network location, no cell file) only the time and a
 * sudden jump count: from a settled location, or while still on the cell the phone was on there.
 *
 * What only tells of interference is no sign: a jammed receiver's fix may be true. So neither the gain (AGC) nor the
 * number of satellites counts, nor QZSS over Europe (from eastern Europe one is always in the sky, three more for hours
 * a day).
 */
class SpoofGuard(private val clock: () -> Long = System::currentTimeMillis, clockProven: Boolean = false, private val say: (String) -> Unit = {}) {
    /** Evidence against a fix: network country, cell station, cell's earlier location, network location, speed, time. */
    enum class Sign { COUNTRY, STATION, CELL, NETWORK, JUMP, CLOCK }

    private val state = MutableStateFlow<Spoofing?>(null)

    /** Non-null while GNSS is considered spoofed. */
    val spoofing: StateFlow<Spoofing?> = state

    private var networks: Set<String> = emptySet()
    private var networksAt = NEVER
    private var stations: List<Station> = emptyList()
    private var stationsAt = NEVER

    /** Recently served stations, with the time seen. */
    private val recent = HashMap<String, Pair<Station, Long>>()
    private var network: Fix? = null

    /** Current cell identities, and the trusted location where each was first heard in this app run. */
    private var cells: Set<String> = emptySet()
    private var cellsAt = NEVER
    private val learnt = object : LinkedHashMap<String, Fix>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Fix>?): Boolean = size > LEARNT_MAX
    }

    /** The last trusted fix, and the run of consecutive trusted fixes up to it: all, and those a witness confirmed. */
    private var trusted: Fix? = null
    private var run = Run()
    private var vouched = Run()

    /** Runs of rejected fixes by kind of evidence, and of fixes after a jump to one new location. */
    private var strong = Run()
    private var lonely = Run()
    private var doubted = Run()
    private var jumped = Run()
    private var jumpedTo: Fix? = null

    /** While spoofed: consecutive fixes that agreed with all evidence, and the required duration. */
    private var clean = Run()
    private var returnMs = RETURN_MS
    private var returnedAt = NEVER

    /** The latest spoofed position; fixes continuing smoothly from it belong to the same spoof. */
    private var lie: Fix? = null
    private var lieFrom = 0L

    /** The receiver's latest time against network time, and the run of false ones up to it. */
    private var gap: SkyClock.Gap? = null
    private var gapAt = NEVER
    private var wrong = Run()

    /** True once this phone's receiver told the right time: one that never does has a faulty driver, and is no evidence. */
    var clockProven: Boolean = clockProven
        private set

    /** When listening began: the first fixes wait briefly for a witness. */
    private var beganAt = NEVER

    private var last: Fix? = null
    private var lastTaken = false

    private class Run(var count: Int = 0, var from: Long = 0, var to: Long = 0) {
        val ms: Long get() = if (count == 0) 0 else to - from

        fun add(at: Long) {
            if (count == 0) from = at
            to = at
            count++
        }

        fun clear() {
            count = 0
        }
    }

    /** Updates the current cells' MCCs and identities ([cellKey]). */
    @Synchronized
    fun heard(mccs: Set<String>, keys: Set<String>, at: Long) {
        if (mccs.isNotEmpty()) {
            networks = mccs
            networksAt = at
        }
        if (keys.isNotEmpty()) {
            cells = keys
            cellsAt = at
        }
    }

    /** Updates the serving cells' station locations (looked up by cell identity, not guessed). */
    @Synchronized
    fun served(places: List<Station>, at: Long) {
        if (places.isEmpty()) return
        stations = places
        stationsAt = at
        recent.values.removeAll { at - it.second > RECENT_MS }
        for (place in places) recent[place.id] = place to at
    }

    /** The time of the receiver's own fix against network time; told before the fix itself ([satellites]). */
    @Synchronized
    fun timed(time: SkyClock.Gap?, at: Long) {
        gap = time
        gapAt = at
        if (time != null && SkyClock.right(time.ms)) clockProven = true
        if (time == null || !time.exact || !SkyClock.off(time.ms)) return wrong.clear()
        wrong.restartAfter(at)
        wrong.add(at)
    }

    /** Marks the start of listening. */
    @Synchronized
    fun begin(at: Long) {
        beganAt = at
    }

    /** True if evidence beyond the country is available: a network location or a station. */
    @Synchronized
    fun witnessed(at: Long): Boolean = at - (network?.at ?: NEVER) <= NETWORK_FRESH_MS || at - stationsAt <= STATION_FRESH_MS

    /** True if the networks on air were reported recently. */
    @Synchronized
    fun hears(at: Long): Boolean = at - networksAt <= HEARD_FRESH_MS

    /** Takes a network fix; false if implausible (it can be spoofed too: Wi-Fi APs learnt by spoofed phones). */
    @Synchronized
    fun network(fix: Fix): Boolean {
        if (abroad(fix)) return false
        if (fix.at >= (network?.at ?: NEVER)) network = fix
        if (state.value != null) trusted = fix
        return true
    }

    /** Whether an older GNSS fix (the last known one) may be used. */
    @Synchronized
    fun plausible(fix: Fix): Boolean {
        val signs = against(fix)
        return state.value == null && !told(fix, signs) && !alone(fix, signs)
    }

    /**
     * Takes a GNSS fix (or Android's fused one, which follows GNSS); true if it is the phone's location. A fix with
     * evidence against it is rejected from the first one; spoofing is declared once that persists ([CONFIRM_MS]).
     */
    @Synchronized
    fun satellites(fix: Fix): Boolean {
        // The same fix twice means two listeners in the app.
        last?.let { if (it.lat == fix.lat && it.lon == fix.lon && it.accuracyM == fix.accuracyM && fix.at - it.at < SAME_MS) return lastTaken }
        val taken = if (state.value == null) believed(fix) else back(fix)
        last = fix
        lastTaken = taken
        return taken
    }

    /** Resets GNSS state after nobody listened for long; with [everything], also learnt cells (guard turned off). */
    @Synchronized
    fun forget(everything: Boolean = false) {
        if (everything) learnt.clear()
        state.value = null
        for (r in listOf(run, vouched, strong, lonely, doubted, jumped, clean, wrong)) r.clear()
        gap = null
        jumpedTo = null
        lie = null
        last = null
        lastTaken = false
        returnMs = RETURN_MS
        returnedAt = NEVER
    }

    // ── Trusted ───────────────────────────────────────────────────────────

    private fun believed(fix: Fix): Boolean {
        val signs = against(fix)
        val jump = Sign.JUMP in signs
        if (told(fix, signs)) {
            strong.restartAfter(fix.at)
            strong.add(fix.at)
            if (strong.count >= CONFIRM_FIXES && strong.ms >= CONFIRM_MS) spoofed(fix, signs)
            return false
        }
        if (alone(fix, signs)) {
            lonely.restartAfter(fix.at)
            lonely.add(fix.at)
            if (lonely.count >= ALONE_FIXES && lonely.ms >= ALONE_MS) spoofed(fix, signs)
            return false
        }
        lonely.clear()
        if (first(fix) && fix.at - beganAt < FIRST_MS && !witnessed(fix.at)) return false
        // One witness against an unsettled location: give the others a moment (station data arrives a little later).
        if (signs.isNotEmpty() && !jump && !sure()) {
            doubted.restartAfter(fix.at)
            doubted.add(fix.at)
            if (doubted.ms < DOUBT_MS) return false
        } else doubted.clear()
        if (jump) {
            // Only the jump is against it and the old location wasn't settled: accept after a few fixes there.
            val from = jumpedTo
            if (from == null || leap(from, fix) != null) jumped.clear()
            jumpedTo = fix
            jumped.add(fix.at)
            if (jumped.count < SETTLE_FIXES || jumped.ms < SETTLE_MS) return false
            run.clear()
            vouched.clear()
            // Cells were learnt at a wrong location.
            learnt.clear()
        }
        jumped.clear()
        jumpedTo = null
        take(fix)
        return true
    }

    /** True if nothing was trusted recently (locating has just started). */
    private fun first(fix: Fix): Boolean = trusted.let { it == null || fix.at - it.at > RUN_PAUSE_MS }

    private fun take(fix: Fix) {
        // A gap in the fixes breaks the run: the phone's location in between is unknown.
        val before = trusted
        if (before != null && fix.at - before.at > RUN_PAUSE_MS) {
            run.clear()
            vouched.clear()
        }
        trusted = fix
        run.add(fix.at)
        if (stationAgrees(fix) || networkAgrees(fix)) vouched.add(fix.at)
        // Only after the first few fixes, which may still turn out wrong.
        if (run.count >= LEARN_AFTER && fix.accuracyM <= LEARN_ACCURACY_M && fix.at - cellsAt <= LEARN_FRESH_MS) learn(fix)
    }

    /** Keeps where each cell was first heard; otherwise a slow drift would drag the cells along. */
    private fun learn(fix: Fix) {
        for (key in cells) {
            val known = learnt[key]
            if (known == null || fix.at - known.at > LEARNT_MS) learnt[key] = fix
        }
    }

    private fun spoofed(fix: Fix, signs: Set<Sign>) {
        // Spoofed again soon after recovery: require a longer clean run next time.
        returnMs = if (fix.at - returnedAt < RELAPSE_MS) (returnMs * 2).coerceAtMost(RETURN_MAX_MS) else RETURN_MS
        for (r in listOf(run, vouched, strong, lonely, doubted, jumped, clean)) r.clear()
        jumpedTo = null
        network?.let { if (fix.at - it.at <= NETWORK_FRESH_MS) trusted = it }
        lie = fix
        lieFrom = fix.at
        state.value = Spoofing(clock(), fix.lat, fix.lon, signs)
        val time = gap?.takeIf { fix.at - gapAt <= CLOCK_FRESH_MS }?.let { ", its time ${it.ms / 1000} s off" }.orEmpty()
        say("GPS spoofed (${signs.joinToString(", ") { it.name.lowercase() }})$time: the place is the network's")
    }

    // ── Spoofed ───────────────────────────────────────────────────────────

    private fun back(fix: Fix): Boolean {
        val before = last
        val sameLie = goesOn(fix)
        if (sameLie) lie = fix
        val still = before != null && leap(before, fix, RETURN_SPEED, RETURN_STEP_M) == null && fix.at - before.at <= RUN_PAUSE_MS
        if (!agrees(fix, sameLie)) {
            clean.clear()
            return false
        }
        if (!still) clean.clear()
        clean.add(fix.at)
        if (clean.count < RETURN_FIXES || clean.ms < returnMs) return false
        state.value = null
        say("GPS back: the satellites are believed again")
        returnedAt = fix.at
        clean.clear()
        lie = null
        trusted = null
        if (learntOf(fix).any { !close(it, fix) }) learnt.clear()
        take(fix)
        return true
    }

    /** True if the fix continues from the spoofed position without a jump (a jump means real GNSS may be back). */
    private fun goesOn(fix: Fix): Boolean {
        val from = lie ?: return false
        val seconds = ((fix.at - from.at).coerceIn(1_000, LIE_PAUSE_MS)) / 1000.0
        return GnssWatch.distance(from.lat, from.lon, fix.lat, fix.lon) <= LIE_STEP_M + LIE_SPEED * seconds
    }

    /**
     * Nothing contradicts the fix and a witness supports it. A network location suffices; cells resolve locations only
     * to tens of kilometres, so with them alone the fix must also have left the spoofed position ([sameLie]). So must a
     * fix with only the country as witness, which must also be within reach of the last trusted location (or, without
     * one, far from the spoof). A spoof known by its false time is over once the time is right. A spoof that nothing
     * else contradicts for [LIE_MS] is accepted.
     */
    private fun agrees(fix: Fix, sameLie: Boolean): Boolean {
        val old = fix.at - lieFrom >= LIE_MS
        // The phone's clock, unlike network time, may itself be wrong: it must not hold true fixes back.
        val signs = against(fix) - Sign.JUMP - setOfNotNull(Sign.CLOCK.takeIf { gap?.exact != true })
        if (signs.any { it != Sign.CELL || !old }) return false
        if (networkAgrees(fix) || toldRightAgain()) return true
        if (sameLie) return old || placedByStations(fix)
        if (stationAgrees(fix) || cellAgrees(fix)) return true
        if (freshNetwork(fix) != null) return false
        val from = trusted ?: return state.value?.let { GnssWatch.distance(it.lat, it.lon, fix.lat, fix.lon) > ELSEWHERE_M } == true
        return leap(from, fix, RETURN_SPEED, REACH_STEP_M) == null
    }

    /** The spoof had a false time and the receiver tells the right one again: these are other signals, however near. */
    private fun toldRightAgain(): Boolean =
        state.value?.let { Sign.CLOCK in it.signs } == true && gap?.let { it.exact && SkyClock.right(it.ms) } == true

    /** Spoofing declared without a jump, yet every recent station is in reach: the contradicting one was misplaced. */
    private fun placedByStations(fix: Fix): Boolean {
        val lately = recent.values.filter { fix.at - it.second <= RECENT_MS }
        return state.value?.let { Sign.JUMP !in it.signs } == true && lately.isNotEmpty() && lately.all { (station, _) -> away(station, fix) <= station.nearM }
    }

    // ── Evidence ──────────────────────────────────────────────────────────

    private fun against(fix: Fix): Set<Sign> = buildSet {
        if (abroad(fix)) add(Sign.COUNTRY)
        val near = freshStations(fix)
        // A misplaced station, or a cell learnt at a wrong location, is overruled by better evidence.
        if (near.isNotEmpty() && !stationAgrees(fix) && !networkAgrees(fix)) add(Sign.STATION)
        val known = learntOf(fix)
        if (known.isNotEmpty() && known.none { close(it, fix) } && !networkAgrees(fix) && !stationAgrees(fix)) add(Sign.CELL)
        if (networkAgainst(fix)) add(Sign.NETWORK)
        if (trusted?.let { leap(it, fix) } != null) add(Sign.JUMP)
        if (clockAgainst(fix)) add(Sign.CLOCK)
    }

    /**
     * The satellites' time is false, on a receiver known to tell it right. Where an exact network location is right
     * there too, the fix does no harm whatever its time.
     */
    private fun clockAgainst(fix: Fix): Boolean {
        val time = gap?.takeIf { clockProven && abs(fix.at - gapAt) <= CLOCK_FRESH_MS } ?: return false
        if (!SkyClock.off(time.ms)) return false
        val exact = (freshNetwork(fix)?.accuracyM ?: Double.MAX_VALUE) <= EXACT_M
        return !(exact && (networkGap(fix) ?: 0.0) <= 0)
    }

    /**
     * Conclusive signs: the country, time that stays false, two other signs, two stations, or a jump away from a settled
     * location.
     */
    private fun told(fix: Fix, signs: Set<Sign>): Boolean =
        Sign.COUNTRY in signs || signs.size >= 2 || (Sign.CLOCK in signs && wrong.count >= CLOCK_FIXES && wrong.ms >= CLOCK_MS) || (Sign.STATION in signs && stationsApart(fix)) || (Sign.JUMP in signs && sure() && leaptOff(fix))

    /**
     * At least two recent stations (the other SIM's, the one before a handover), all out of the fix's reach but within
     * reach of each other: one may be misplaced, but not all in the same wrong direction.
     */
    private fun stationsApart(fix: Fix): Boolean {
        val lately = recent.values.filter { fix.at - it.second <= RECENT_MS }
        if (lately.size < 2) return false
        val off = lately.all { (station, at) ->
            away(station, fix) > station.farM + fix.accuracyM.coerceAtMost(MAX_ACCURACY_M) + WAY_SPEED * (fix.at - at).coerceAtLeast(0) / 1000.0
        }
        return off && lately.all { (a, _) -> lately.all { (b, _) -> GnssWatch.distance(a.lat, a.lon, b.lat, b.lon) <= a.farM + b.farM } }
    }

    /** The fix jumped far and nothing supports the new location (a station within reach of both doesn't count). */
    private fun leaptOff(fix: Fix): Boolean {
        val from = trusted ?: return false
        if ((leap(from, fix) ?: 0.0) <= JUMP_ALONE_M || networkAgrees(fix)) return false
        return !stationAgrees(fix) || freshStations(fix).any { away(it, from) <= it.nearM }
    }

    /**
     * Only the network location is against the fix, and far off (or, with no network location, only the station, out
     * of any reach), and nothing supports it: neither the other witness nor the fixes before.
     */
    private fun alone(fix: Fix, signs: Set<Sign>): Boolean = !sure() && !cellAgrees(fix) && !stationAgrees(fix) && when {
        Sign.NETWORK in signs -> (networkGap(fix) ?: 0.0) > ALONE_FAR_M
        Sign.STATION in signs -> freshNetwork(fix) == null && freshStations(fix).all { away(it, fix) > it.farM + fix.accuracyM.coerceAtMost(MAX_ACCURACY_M) }
        else -> false
    }

    /** The last trusted location is settled: seconds of witness-confirmed fixes, or a minute of uncontradicted ones. */
    private fun sure(): Boolean =
        (trusted?.accuracyM ?: Double.MAX_VALUE) <= SURE_ACCURACY_M &&
            ((vouched.count >= SURE_FIXES && vouched.ms >= SURE_MS) || (run.count >= SURE_RUN_FIXES && run.ms >= SURE_RUN_MS))

    private fun abroad(fix: Fix): Boolean =
        fix.at - networksAt <= HEARD_FRESH_MS && networks.isNotEmpty() && networks.all { NetworkReach.beyond(it, fix.lat, fix.lon) }

    private fun freshStations(fix: Fix): List<Station> = if (fix.at - stationsAt <= STATION_FRESH_MS) stations else emptyList()

    private fun away(station: Station, fix: Fix): Double = GnssWatch.distance(station.lat, station.lon, fix.lat, fix.lon)

    private fun stationAgrees(fix: Fix): Boolean = freshStations(fix).any { away(it, fix) <= it.nearM + fix.accuracyM.coerceAtMost(MAX_ACCURACY_M) }

    /** Where the current cells were first heard. */
    private fun learntOf(fix: Fix): List<Fix> =
        if (fix.at - cellsAt > CELL_FRESH_MS) emptyList() else cells.mapNotNull { learnt[it] }.filter { fix.at - it.at <= LEARNT_MS }

    private fun close(known: Fix, fix: Fix): Boolean = GnssWatch.distance(known.lat, known.lon, fix.lat, fix.lon) <= CELL_M

    private fun cellAgrees(fix: Fix): Boolean = learntOf(fix).any { close(it, fix) }

    /** The network location, unless stale or the cell's station agrees with GNSS but not with it. */
    private fun freshNetwork(fix: Fix): Fix? {
        val place = network?.takeIf { fix.at - it.at <= NETWORK_FRESH_MS } ?: return null
        val near = freshStations(fix)
        if (near.isEmpty() || !stationAgrees(fix)) return place
        val off = place.accuracyM.coerceAtMost(MAX_ACCURACY_M)
        return place.takeIf { near.any { away(it, place) <= it.nearM + off } }
    }

    /** Distance from the network location beyond the slack (accuracies, travel since); null without one. */
    private fun networkGap(fix: Fix): Double? {
        val place = freshNetwork(fix) ?: return null
        val slack = 2 * place.accuracyM.coerceAtMost(MAX_ACCURACY_M) + fix.accuracyM.coerceAtMost(MAX_ACCURACY_M) + WAY_SPEED * (fix.at - place.at).coerceAtLeast(0) / 1000.0
        return GnssWatch.distance(place.lat, place.lon, fix.lat, fix.lon) - slack
    }

    private fun networkAgainst(fix: Fix): Boolean {
        val exact = (freshNetwork(fix) ?: return false).accuracyM <= EXACT_M
        return (networkGap(fix) ?: 0.0) > if (exact) NETWORK_FAR_EXACT_M else NETWORK_FAR_M
    }

    private fun networkAgrees(fix: Fix): Boolean = networkGap(fix)?.let { it <= NETWORK_NEAR_M } == true

    /** Distance from [from] to [to] beyond their accuracies if no phone could move that fast; null if it could. */
    private fun leap(from: Fix, to: Fix, speed: Double = JUMP_SPEED, step: Double = JUMP_STEP_M): Double? {
        val metres = GnssWatch.distance(from.lat, from.lon, to.lat, to.lon) - from.accuracyM.coerceAtMost(MAX_ACCURACY_M) - to.accuracyM.coerceAtMost(MAX_ACCURACY_M)
        val seconds = ((to.at - from.at) / 1000.0).coerceAtLeast(1.0)
        return metres.takeIf { it > step + speed * seconds }
    }

    private fun Run.restartAfter(at: Long) {
        if (count > 0 && at - to > RUN_PAUSE_MS) clear()
    }

    companion object {
        /** Cell key for [heard]: LTE and NR IDs are unique per network ([wide]); 2G/3G IDs only within their area. */
        fun cellKey(mcc: String?, mnc: String?, area: Int?, id: Long?, wide: Boolean): String? =
            if (mcc == null || mnc == null || id == null) null else if (wide) "$mcc-$mnc-$id" else "$mcc-$mnc-$area-$id"

        private const val NEVER = Long.MIN_VALUE / 2

        /** How long each kind of evidence stays valid. */
        private const val HEARD_FRESH_MS = 120_000L
        private const val STATION_FRESH_MS = 30_000L
        private const val CELL_FRESH_MS = 30_000L
        private const val NETWORK_FRESH_MS = 90_000L

        /** The receiver's time is of the fix this close; by itself it counts after this many false ones over this long. */
        private const val CLOCK_FRESH_MS = 3_000L
        private const val CLOCK_FIXES = 5
        private const val CLOCK_MS = 4_000L

        private const val RECENT_MS = 180_000L

        /** Max distance between two places one cell is heard (LTE timing advance reaches 100 km, cells rarely 40). */
        private const val CELL_M = 40_000.0

        /**
         * Cells are learnt after this many consecutive fixes, at this accuracy, if heard this recently; kept this long,
         * up to this many.
         */
        private const val LEARN_AFTER = 5
        private const val LEARN_ACCURACY_M = 500.0
        private const val LEARN_FRESH_MS = 5_000L
        private const val LEARNT_MS = 24 * 3_600_000L
        private const val LEARNT_MAX = 500

        /**
         * The network location contradicts a fix this far off (nearer for an exact Wi-Fi one) and supports one this
         * near, beyond the accuracies.
         */
        private const val NETWORK_FAR_M = 10_000.0
        private const val NETWORK_FAR_EXACT_M = 5_000.0
        private const val EXACT_M = 300.0
        private const val NETWORK_NEAR_M = 3_000.0

        /** As the only sign, the network location counts from this far. */
        private const val ALONE_FAR_M = 100_000.0

        /** Max travel speed since the network fix, m/s. */
        private const val WAY_SPEED = 50.0

        /** Accuracy cap: a broken one claims hundreds of kilometres. */
        private const val MAX_ACCURACY_M = 5_000.0

        /**
         * A jump: farther than this and faster than this, m/s (an airliner does 290); as the only sign, from a settled
         * location, it must be longer.
         */
        private const val JUMP_STEP_M = 3_000.0
        private const val JUMP_SPEED = 400.0
        private const val JUMP_ALONE_M = 10_000.0

        /** Spoofing is declared after this many fixes over this long; with only the network location, after these. */
        private const val CONFIRM_FIXES = 2
        private const val CONFIRM_MS = 1_000L
        private const val ALONE_FIXES = 5
        private const val ALONE_MS = 15_000L

        /** The first fixes wait for a witness; a fix doubted by one witness waits for the others. */
        private const val FIRST_MS = 3_000L
        private const val DOUBT_MS = 10_000L

        /** A jump nothing else contradicts is accepted after this. */
        private const val SETTLE_FIXES = 5
        private const val SETTLE_MS = 5_000L

        /** A location is settled after witness-confirmed fixes, or after this many uncontradicted ones. */
        private const val SURE_FIXES = 5
        private const val SURE_MS = 10_000L
        private const val SURE_RUN_FIXES = 20
        private const val SURE_RUN_MS = 60_000L
        private const val SURE_ACCURACY_M = 100.0

        /** Fixes this far apart in time are not one run. */
        private const val RUN_PAUSE_MS = 30_000L

        /** Trusted again after this many fixes over this long, each within this speed and step of the previous. */
        private const val RETURN_FIXES = 8
        private const val RETURN_MS = 15_000L
        private const val RETURN_MAX_MS = 120_000L
        private const val RETURN_SPEED = 100.0
        private const val RETURN_STEP_M = 200.0
        private const val REACH_STEP_M = 5_000.0
        private const val ELSEWHERE_M = 50_000.0
        private const val RELAPSE_MS = 300_000L

        /** A spoof continues within this step and speed (pauses capped here); after [LIE_MS] it is accepted. */
        private const val LIE_STEP_M = 1_000.0
        private const val LIE_SPEED = 60.0
        private const val LIE_PAUSE_MS = 60_000L
        private const val LIE_MS = 1_800_000L

        /** Window for the same fix reported by two listeners. */
        private const val SAME_MS = 500L
    }
}
