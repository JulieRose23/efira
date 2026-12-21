package com.efira.app.modem

import com.efira.app.modem.log.ModemSession
import com.efira.app.modem.log.Timed
import com.efira.app.modem.qc.nrBandForArfcn

/**
 * Where the phone was on the cells [cells] is certain of, how strong they were and how far the timing advance says they
 * are, from the beginning of each stay: what [SitePlacer] works places out from.
 */
class SightCollector internal constructor(
    private val cells: CellCollector,
    private val samplesUpTo: (slot: Int, at: Long) -> List<Sample>,
    private val placesUpTo: (at: Long) -> List<Timed<LatLon>>,
    private val accessesAt: (slot: Int, at: Long) -> List<RachAccess>,
) {
    constructor(session: ModemSession, cells: CellCollector) : this(cells, session::samplesUpTo, session::placesUpTo, session::accessesAt)

    /** What was seen of a cell. */
    class Seen(val cell: RadioCell, val sights: List<Sight>)

    private val slots = List(CellCollector.SLOTS) { Slot(it) }

    /** The modem has told a timing advance other than 0: some never do, and their 0 is no distance. */
    private var advances = false

    /**
     * What is new by [at], after [CellCollector.upTo] for the same time. [stepM]: metres per unit of the readings' LTE timing
     * advance ([taStepM]).
     */
    fun upTo(at: Long, stepM: Double): List<Seen> = slots.mapNotNull { it.upTo(at, stepM) }

    private inner class Slot(private val slot: Int) {
        private var stay: CellCollector.Stay? = null
        private var read = 0
        private val accessesRead = HashSet<Long>()

        fun upTo(at: Long, stepM: Double): Seen? {
            val samples = samplesUpTo(slot, at)
            val now = cells.on(slot)
            if (now !== stay) {
                stay = now
                accessesRead.clear()
                read = samples.size
                while (now != null && read > 0 && samples[read - 1].at >= now.since) read--
            }
            val on = now?.cell ?: return null
            val id = on.cellId ?: return null
            val places = placesUpTo(at)
            val sights = ArrayList<Sight>()
            while (read < samples.size) {
                val sample = samples[read++]
                // An Exynos reading may still have the last cell's identity.
                if (sample.cellId != id || sample.rat != on.rat) continue
                val place = placeAt(places, sample.at) ?: continue
                if ((sample.ta ?: 0) > 0) advances = true
                val away = if (on.rat == Rat.LTE && advances) sample.ta?.let { metres(it, stepM) } else null
                if (sample.rsrp != null || away != null) sights += Sight(id, place.lat, place.lon, sample.rsrp, away)
            }
            for (access in accessesAt(slot, at)) {
                // It comes before the reading that names its cell, and before a move as well: then it is the next cell's.
                if (access.at < now.since - MOVE_MS || access.at > at - MOVE_MS || (access.nr != null) != (on.rat == Rat.NR)) continue
                val attempt = access.attempts.lastOrNull { it.timingAdvance != null } ?: continue
                if (attempt.pci != null && attempt.pci != on.pci || attempt.earfcn != null && attempt.earfcn != on.arfcn) continue
                if (!accessesRead.add(access.at)) continue
                val away = metres(attempt.timingAdvance!!, accessStepM(on) ?: continue) ?: continue
                val place = placeAt(places, access.at) ?: continue
                sights += Sight(id, place.lat, place.lon, null, away)
            }
            return if (sights.isEmpty()) null else Seen(on, sights)
        }
    }

    companion object {
        /** A random access is logged up to this long before the reading of the cell it was on. */
        private const val MOVE_MS = 1_500L

        /** A fix holds this long; between two this near in time the phone is on the line between them. */
        private const val FIX_MS = 2_000L
        private const val FIXES_MS = 12_000L

        /** Fixes less exact than this say too little. */
        private const val EXACT_M = 60f

        /** LTE cells reach 100 km by the preamble's guard time, in use 30; more is a modem's filler. */
        private const val FARTHEST_M = 35_000.0

        /** NR bands without a paired uplink carrier below 7 GHz: 30 kHz apart subcarriers, so half the step. */
        private val UNPAIRED = setOf(34, 38, 39, 40, 41, 46, 47, 48, 50, 51, 53, 54, 77, 78, 79, 90, 96, 101, 102, 104)

        private fun metres(ta: Int, stepM: Double): Double? = (ta * stepM).takeIf { it in 0.0..FARTHEST_M }

        /** Metres per unit of an access response's timing advance: 16 Ts for LTE, for NR by its subcarriers. */
        internal fun accessStepM(cell: RadioCell): Double? {
            if (cell.rat == Rat.LTE) return RadioCell.LTE_TA_STEP_M
            val band = nrBandForArfcn((cell.arfcn ?: return null).toLong(), mcc = cell.mcc?.toIntOrNull()) ?: return null
            return if (band > 256) null else if (band in UNPAIRED) RadioCell.LTE_TA_STEP_M / 2 else RadioCell.LTE_TA_STEP_M
        }

        /** Where the phone was at [at]; null without a good fix about then. */
        internal fun placeAt(places: List<Timed<LatLon>>, at: Long): LatLon? {
            var low = 0
            var high = places.size
            while (low < high) {
                val middle = (low + high) ushr 1
                if (places[middle].at <= at) low = middle + 1 else high = middle
            }
            val before = places.getOrNull(low - 1)?.takeIf { it.value.isExact() } ?: return null
            val after = places.getOrNull(low)?.takeIf { it.value.isExact() }
            if (after != null && after.at - before.at <= FIXES_MS) {
                val share = (at - before.at).toDouble() / (after.at - before.at)
                return LatLon(before.value.lat + (after.value.lat - before.value.lat) * share, before.value.lon + (after.value.lon - before.value.lon) * share)
            }
            return before.value.takeIf { at - before.at <= FIX_MS }
        }

        private fun LatLon.isExact(): Boolean = accuracyM == null || accuracyM <= EXACT_M
    }
}
