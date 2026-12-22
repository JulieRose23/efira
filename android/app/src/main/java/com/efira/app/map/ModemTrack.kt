package com.efira.app.map

import com.efira.app.core.TrackMetric
import com.efira.app.modem.Geo
import com.efira.app.modem.LatLon
import com.efira.app.modem.Rat
import com.efira.app.modem.Sample
import com.efira.app.modem.log.Timed

/** Track summary: distance between fixes, handovers, and the times of the first and last fixes. */
class TrackStats(val metres: Double, val handovers: Int, val fromAt: Long?, val toAt: Long?)

/**
 * The modem track as the map draws it (MapEngine.setModemTrack). [dots]: one dot per reading at the phone's last fix,
 * coloured by the measured value; a fix with no reading near it is a no-data dot. One MultiPoint per run of one colour
 * (`c`; `e` the moment of its last dot, MapEngine.setModemMoment). Dots rather than a line: a line smeared GPS wander
 * around a standing phone. [marks]: serving cell changes (`t` when). [cells]: every serving cell once, in order of
 * first service (the order [TrackMetric.CELL] colours by). [bounds]: west, south, east, north of the fixes; null
 * without any. [size]: dots sent to the map; [points]: each with its moment. [served]: each of [cells] with how it
 * served, in the same order.
 */
class ModemTrackView(
    val dots: String,
    val marks: String,
    val stats: TrackStats,
    val cells: List<Long>,
    val bounds: DoubleArray?,
    val size: Int,
    val points: TrackPoints = TrackPoints.NONE,
    val served: List<ServedCell> = emptyList(),
    /** Each stretch served by one cell, in order, with its midpoint for the cell's label. */
    val runs: List<CellRun> = emptyList(),
) {
    companion object {
        val NONE = ModemTrackView(MapEngine.EMPTY, MapEngine.EMPTY, TrackStats(0.0, 0, null, null), emptyList(), null, 0)
    }
}

/**
 * A serving cell of the whole test: [index] its position in first-served order (its colour in [TrackMetric.CELL]); the
 * first and last time it served; total time served ([servedMs]: each reading stands until the next, at most
 * [ModemTrack.SERVE_REACH_MS]); how many times it came in ([times]: the first plus each handover to it).
 */
class ServedCell(val id: Long, val index: Int, val firstAt: Long, val lastAt: Long, val servedMs: Long, val times: Int)

/**
 * Every track dot as sent to the map, in drawing order (later over earlier at the same place): position and moment
 * (the reading's, or the fix's for a no-data dot; used by MapEngine.onModemTrackClick). [cells]: the serving cell's
 * index among the track's cells ([ModemTrackView.cells]), −1 for none. [colors]: each dot's colour; [features]: the
 * first dot of each map feature ([ModemTrackView.dots]), in order.
 */
class TrackPoints(
    val lat: DoubleArray, val lon: DoubleArray, val at: LongArray, val cells: IntArray = IntArray(at.size) { -1 },
    private val colors: IntArray = IntArray(at.size), private val features: IntArray = IntArray(0),
) {
    val size: Int get() = at.size

    /** Number of leading dots the phone had passed by [moment]; the rest are still ahead. */
    fun upTo(moment: Long): Int {
        for (index in 0 until size) if (at[index] > moment) return index
        return size
    }

    /**
     * The feature the first [count] dots end within, cut there: its passed dots as a feature of their own (`c`), since
     * the whole feature counts as ahead by its last dot. EMPTY when they end on a feature boundary.
     */
    fun head(count: Int): String {
        if (count <= 0 || count >= size) return MapEngine.EMPTY
        val found = features.binarySearch(count)
        if (found >= 0) return MapEngine.EMPTY
        val first = features.getOrNull(-found - 2) ?: return MapEngine.EMPTY
        val out = StringBuilder("""{"type":"FeatureCollection","features":[{"type":"Feature","geometry":{"type":"MultiPoint","coordinates":[""")
        for (index in first until count) {
            if (index > first) out.append(',')
            out.append('[').append(lon[index]).append(',').append(lat[index]).append(']')
        }
        return out.append("""]},"properties":{"c":"""").append(ModemTrack.hex(colors[first])).append("\"}}]}").toString()
    }

    /**
     * Shifts the track [metres] to the left of the direction of travel (right if negative), dot by dot, so two SIMs'
     * tracks can run on both sides of the road. Each dot moves across the direction from the dots before it to those
     * after it ([ASIDE_REACH] each way, so fix wander doesn't turn it); a dot with no direction stays.
     */
    fun aside(metres: Double): TrackPoints {
        if (size == 0 || metres == 0.0) return this
        val lats = DoubleArray(size)
        val lons = DoubleArray(size)
        for (index in 0 until size) {
            var before = maxOf(index - ASIDE_REACH, 0)
            var after = minOf(index + ASIDE_REACH, size - 1)
            // A standing phone has many dots at one place: take the direction from the nearest dots elsewhere.
            var steps = 0
            while (lat[before] == lat[after] && lon[before] == lon[after] && steps++ < ASIDE_SEARCH && (before > 0 || after < size - 1)) {
                before = maxOf(before - 1, 0)
                after = minOf(after + 1, size - 1)
            }
            val shrink = kotlin.math.cos(Math.toRadians(lat[index]))
            val north = lat[after] - lat[before]
            val east = (lon[after] - lon[before]) * shrink
            val length = kotlin.math.hypot(north, east)
            if (length == 0.0 || shrink <= 0.0) {
                lats[index] = lat[index]
                lons[index] = lon[index]
                continue
            }
            // Left of the direction (east, north) is (−north, east).
            lats[index] = lat[index] + east / length * metres / METRES_PER_DEGREE
            lons[index] = lon[index] - north / length * metres / (METRES_PER_DEGREE * shrink)
        }
        return TrackPoints(lats, lons, at, cells, colors, features)
    }

    /**
     * The dots in map format, as [ModemTrack.build] writes them: a feature per run, `c` its colour, `e` the latest
     * moment up to its end.
     */
    fun dots(): String {
        if (size == 0) return MapEngine.EMPTY
        val out = StringBuilder("""{"type":"FeatureCollection","features":[""")
        var latest = Long.MIN_VALUE
        for (feature in features.indices) {
            val first = features[feature]
            val end = if (feature + 1 < features.size) features[feature + 1] else size
            if (feature > 0) out.append(',')
            out.append("""{"type":"Feature","geometry":{"type":"MultiPoint","coordinates":[""")
            for (index in first until end) {
                if (index > first) out.append(',')
                out.append('[').append(lon[index]).append(',').append(lat[index]).append(']')
                latest = maxOf(latest, at[index])
            }
            out.append("""]},"properties":{"c":"""").append(ModemTrack.hex(colors[first])).append("""","e":""").append(latest).append("}}")
        }
        return out.append("]}").toString()
    }

    /**
     * Places the handover [marks] ([ModemTrackView.marks]) on these dots: each on the dot of its moment (`t`), wherever
     * that dot is now ([aside]), or on the previous dot if its own was dropped.
     */
    fun marks(marks: String): String {
        if (size == 0) return marks
        val out = StringBuilder()
        var pointer = 0
        for (found in MARK_AT.findAll(marks)) {
            val moment = found.groupValues[1].toLongOrNull() ?: continue
            while (pointer < size - 1 && at[pointer] < moment) pointer++
            // Readings arrive slightly out of order: the dot for this exact moment may be a few positions away.
            var index = pointer
            for (near in maxOf(pointer - MARK_SEARCH, 0)..minOf(pointer + MARK_SEARCH, size - 1)) if (at[near] == moment) index = near
            if (at[index] > moment && index > 0) index--
            if (out.isNotEmpty()) out.append(',')
            out.append("""{"type":"Feature","geometry":{"type":"Point","coordinates":[""")
            out.append(lon[index]).append(',').append(lat[index]).append("""]},"properties":{"t":""").append(moment).append("}}")
        }
        return if (out.isEmpty()) MapEngine.EMPTY else """{"type":"FeatureCollection","features":[$out]}"""
    }

    /** Indices of cells with one of the first [count] dots inside [bounds] (west, south, east, north). */
    fun cellsWithin(bounds: DoubleArray, count: Int = size): Set<Int> {
        val found = HashSet<Int>()
        for (index in 0 until count) {
            val cell = cells[index]
            if (cell < 0 || cell in found) continue
            val lat = lat[index]
            val lon = lon[index]
            if (lon >= bounds[0] && lat >= bounds[1] && lon <= bounds[2] && lat <= bounds[3]) found.add(cell)
        }
        return found
    }

    companion object {
        val NONE = TrackPoints(DoubleArray(0), DoubleArray(0), LongArray(0), IntArray(0))

        /** Dots before and after a dot that give its direction in [aside]. */
        private const val ASIDE_REACH = 3
        private const val ASIDE_SEARCH = 64
        private const val MARK_SEARCH = 8
        private const val METRES_PER_DEGREE = 111_320.0
        private val MARK_AT = Regex(""""t":(\d+)""")
    }
}

/**
 * An unbroken stretch served by one [cell] ([index] among the track's cells): the midpoint of its dots, where the
 * label goes ([at]: when the phone was there), and its reading count (longer stretches win label placement).
 */
class CellRun(val cell: Long, val index: Int, val lat: Double, val lon: Double, val readings: Int, val at: Long = 0L)

/** Builds a modem session's track from its fixes and readings (ModemSession.placesUpTo / samplesUpTo). */
object ModemTrack {
    /**
     * A fix with a reading this close in time is drawn as the reading's dot, otherwise as a no-data dot. A reading
     * before the first fix uses the next fix if it is this close.
     */
    internal const val SAMPLE_REACH_MS = 5_000L

    /**
     * A reading counts for its cell until the next one, at most this long; a gap (no service, modem off) counts for no
     * cell.
     */
    const val SERVE_REACH_MS = 10_000L

    /**
     * A reading is placed at the last fix before it if that fix is at most this old; otherwise the location was lost
     * (no satellites, GPS off) and the reading gets no dot rather than piling up at the last place.
     */
    internal const val FIX_REACH_MS = 60_000L

    /**
     * Fixes further apart than this in time or distance don't count towards the length: the phone was off, or the fix
     * jumped. A step faster than [JUMP_MPS] is also a jump (a stale fix from elsewhere, or a wrong one): no train is
     * that fast.
     */
    internal const val GAP_MS = 60_000L
    internal const val GAP_METRES = 1_000.0
    private const val JUMP_MPS = 85.0

    /**
     * Maximum dots per feature. At a past moment the map shows whole features as passed or ahead and rebuilds only the
     * one containing the moment ([TrackPoints.head]), so moving the moment stays cheap.
     */
    internal const val FEATURE_DOTS = 64

    /** Cell colours for [TrackMetric.CELL], assigned in first-served order; adjacent colours differ. */
    val CELL_COLORS = intArrayOf(
        0xFF4E79A7.toInt(), 0xFFF28E2B.toInt(), 0xFFE15759.toInt(), 0xFF76B7B2.toInt(), 0xFF59A14F.toInt(),
        0xFFEDC948.toInt(), 0xFFB07AA1.toInt(), 0xFFFF9DA7.toInt(), 0xFF9C755F.toInt(), 0xFF8CD17D.toInt(),
    )

    fun cellColor(index: Int): Int = CELL_COLORS[index % CELL_COLORS.size]

    /**
     * How far the track ahead of the shown moment blends from its colours towards a grey matching the base map
     * ([ahead]): still readable, but less bright and saturated.
     */
    const val AHEAD_MIX = 0.55f

    /** [color] for the track ahead: [AHEAD_MIX] of the way to [grey] (the base map's label ink), opaque. */
    fun ahead(color: Int, grey: Int): Int {
        fun channel(shift: Int) =
            Math.round(((color shr shift) and 0xFF) * (1 - AHEAD_MIX) + ((grey shr shift) and 0xFF) * AHEAD_MIX)
        return (0xFF shl 24) or (channel(16) shl 16) or (channel(8) shl 8) or channel(0)
    }

    /**
     * [levelColor] colours the value [metric] picks (RSRP, RSRQ, SINR, RSSI, PUSCH transmit power, or the DL or UL rate)
     * by the modem's legend for the technology it was measured on; [noData] colours stretches with no reading near them,
     * or without that value. With [nsaLeg], an LTE reading with an NR leg (EN-DC) uses the leg's value, coloured as NR, falling
     * back to the anchor's. Cells stay the LTE anchor's. With [nrOnly], only readings with NR ([hasNr]) get dots: the
     * rest, and fixes with no reading near, leave a gap. Cells, their order and the handover count still cover every
     * reading, so cell colours stay the same either way.
     */
    fun build(
        places: List<Timed<LatLon>>, samples: List<Sample>, metric: TrackMetric, levelColor: (Double, Rat) -> Int, noData: Int,
        nsaLeg: Boolean = true, nrOnly: Boolean = false,
    ): ModemTrackView {
        // Serving cells, handover count, and how each served (first, last, time, times).
        val order = LinkedHashMap<Long, Int>()
        val serving = HashMap<Long, LongArray>()
        var handovers = 0
        var last: Long? = null
        for ((index, sample) in samples.withIndex()) {
            val cell = sample.cellId ?: continue
            if (cell !in order) order[cell] = order.size
            val came = cell != last
            if (last != null && came) handovers++
            last = cell
            val next = samples.getOrNull(index + 1)
            val span = if (next == null) 0L else (next.at - sample.at).coerceIn(0L, SERVE_REACH_MS)
            val numbers = serving.getOrPut(cell) { longArrayOf(sample.at, sample.at, 0L, 0L) }
            numbers[1] = sample.at
            numbers[2] += span
            if (came) numbers[3]++
        }

        fun colorOf(sample: Sample): Int {
            if (metric == TrackMetric.CELL) return sample.cellId?.let { order[it] }?.let(::cellColor) ?: noData
            val (value, rat) = valueOf(sample, metric, nsaLeg) ?: return noData
            return levelColor(value, rat)
        }

        val features = StringBuilder()
        var run: StringBuilder? = null
        var runColor = 0
        var runLast: LatLon? = null
        var runDots = 0
        // Latest dot moment so far (readings arrive slightly out of order).
        var latest = Long.MIN_VALUE
        var starts = IntArray(64)
        var startCount = 0
        var size = 0
        var lats = DoubleArray(64)
        var lons = DoubleArray(64)
        var moments = LongArray(64)
        var dotCells = IntArray(64)
        var dotColors = IntArray(64)
        fun flush() {
            val coordinates = run ?: return
            if (features.isNotEmpty()) features.append(',')
            features.append("""{"type":"Feature","geometry":{"type":"MultiPoint","coordinates":[""").append(coordinates)
            features.append("""]},"properties":{"c":"""").append(hex(runColor)).append("""","e":""").append(latest).append("}}")
            run = null
        }
        fun dot(place: LatLon, color: Int, at: Long, cell: Int) {
            // Readings more frequent than fixes share a place: a dot identical to the one under it adds nothing.
            val under = runLast
            if (color == runColor && under != null && under.lat == place.lat && under.lon == place.lon) return
            if (run == null || color != runColor || runDots == FEATURE_DOTS) {
                flush()
                run = StringBuilder()
                runColor = color
                runDots = 0
                if (startCount == starts.size) starts = starts.copyOf(startCount * 2)
                starts[startCount++] = size
            }
            run?.let { coordinate(it, place) }
            runLast = place
            runDots++
            latest = maxOf(latest, at)
            if (size == moments.size) {
                lats = lats.copyOf(size * 2)
                lons = lons.copyOf(size * 2)
                moments = moments.copyOf(size * 2)
                dotCells = dotCells.copyOf(size * 2)
                dotColors = dotColors.copyOf(size * 2)
            }
            lats[size] = place.lat
            lons[size] = place.lon
            moments[size] = at
            dotCells[size] = cell
            dotColors[size] = color
            size++
        }

        // Each cell's unbroken stretches: positions of the current one, its midpoint kept when it ends.
        val runs = ArrayList<CellRun>()
        val runPlaces = ArrayList<Timed<LatLon>>()
        var runCell: Long? = null
        fun endRun() {
            val cell = runCell
            if (cell != null && runPlaces.isNotEmpty()) {
                val middle = runPlaces[runPlaces.size / 2]
                runs.add(CellRun(cell, order.getValue(cell), middle.value.lat, middle.value.lon, runPlaces.size, middle.at))
            }
            runPlaces.clear()
        }

        // Merge readings and fixes in time order (both lists are sorted).
        val marks = StringBuilder()
        var served: Long? = null
        var reading = 0
        var fix = 0
        while (reading < samples.size || fix < places.size) {
            val sample = samples.getOrNull(reading)
            val next = places.getOrNull(fix)
            if (next != null && (sample == null || next.at <= sample.at)) {
                // A fix: nearby readings become its dots; with none near, it is a no-data dot itself.
                val before = samples.getOrNull(reading - 1)
                val near = (before != null && next.at - before.at <= SAMPLE_REACH_MS) || (sample != null && sample.at - next.at <= SAMPLE_REACH_MS)
                if (!near && !nrOnly) dot(next.value, noData, next.at, -1)
                fix++
                continue
            }
            sample ?: break
            reading++
            val found = (places.getOrNull(fix - 1)?.takeIf { sample.at - it.at <= FIX_REACH_MS } ?: next?.takeIf { it.at - sample.at <= SAMPLE_REACH_MS })?.value
            // A hidden reading breaks its cell's stretch, so a cell label never lands on the gap.
            val place = found?.takeIf { !nrOnly || hasNr(sample) }
            if (found != null && place == null) {
                endRun()
                runCell = null
            }
            if (place != null) {
                dot(place, colorOf(sample), sample.at, sample.cellId?.let { order[it] } ?: -1)
                if (sample.cellId != runCell) {
                    endRun()
                    runCell = sample.cellId
                }
                if (runCell != null) runPlaces.add(Timed(sample.at, place))
            }
            // A handover is marked on the dot of the new cell's first reading.
            val cell = sample.cellId ?: continue
            if (served != null && cell != served && place != null) {
                if (marks.isNotEmpty()) marks.append(',')
                marks.append("""{"type":"Feature","geometry":{"type":"Point","coordinates":[""")
                marks.append(place.lon).append(',').append(place.lat).append("""]},"properties":{"t":""").append(sample.at).append("}}")
            }
            served = cell
        }
        flush()
        endRun()

        // Bounding box of the fixes.
        var west = Double.MAX_VALUE
        var south = Double.MAX_VALUE
        var east = -Double.MAX_VALUE
        var north = -Double.MAX_VALUE
        for (place in places) {
            val at = place.value
            west = minOf(west, at.lon)
            east = maxOf(east, at.lon)
            south = minOf(south, at.lat)
            north = maxOf(north, at.lat)
        }

        val stats = TrackStats(length(places), handovers, places.firstOrNull()?.at, places.lastOrNull()?.at)
        return ModemTrackView(
            dots = collection(features),
            marks = collection(marks),
            stats = stats,
            cells = order.keys.toList(),
            bounds = if (places.isEmpty()) null else doubleArrayOf(west, south, east, north),
            size = size,
            points = TrackPoints(
                lats.copyOf(size), lons.copyOf(size), moments.copyOf(size), dotCells.copyOf(size), dotColors.copyOf(size), starts.copyOf(startCount),
            ),
            served = order.map { (cell, index) ->
                val numbers = serving.getValue(cell)
                ServedCell(cell, index, numbers[0], numbers[1], numbers[2], numbers[3].toInt())
            },
            runs = runs,
        )
    }

    /** Distance along [places], metres, excluding gaps and jumps ([GAP_MS], [GAP_METRES], [JUMP_MPS]). */
    fun length(places: List<Timed<LatLon>>): Double {
        var metres = 0.0
        var previous: Timed<LatLon>? = null
        for (place in places) {
            val from = previous
            previous = place
            if (from == null) continue
            val step = Geo.distance(from.value.lat, from.value.lon, place.value.lat, place.value.lon)
            val seconds = maxOf(place.at - from.at, 1_000L) / 1_000.0
            if (place.at - from.at > GAP_MS || step > GAP_METRES || step / seconds > JUMP_MPS) continue
            metres += step
        }
        return metres
    }

    /** NR in use: an SA reading, or an LTE one with an NR leg (its SS-RSRP signals that the leg exists). */
    fun hasNr(sample: Sample): Boolean = sample.rat == Rat.NR || sample.nrRsrp != null

    /**
     * The value [metric] picks from a reading (RSRP, RSRQ, SINR, RSSI, PUSCH transmit power, or the DL or UL rate in
     * Mbps) and the technology whose legend colours it. With [nsaLeg], an LTE reading with an NR leg (EN-DC) gives the
     * leg's value as NR, falling back to the anchor's. Null without a value, for cells (no number), and for a rate below
     * TrackLabels.MOVING_MBPS: idle time between tests is no data, not a slow link.
     */
    fun valueOf(sample: Sample, metric: TrackMetric, nsaLeg: Boolean = true): Pair<Double, Rat>? {
        if (metric == TrackMetric.CELL) return null
        if (metric == TrackMetric.DOWN || metric == TrackMetric.UP) {
            val rate = if (metric == TrackMetric.DOWN) sample.down else sample.up
            return rate?.takeIf { it >= TrackLabels.MOVING_MBPS }?.let { it to (sample.rat ?: Rat.LTE) }
        }
        val own = when (metric) {
            TrackMetric.RSRQ -> sample.rsrq
            TrackMetric.SINR -> sample.sinr
            TrackMetric.RSSI -> sample.rssi
            TrackMetric.TX_POWER -> sample.pusch
            else -> sample.rsrp
        }
        val rat = sample.rat ?: Rat.LTE
        // NSA: the leg's value while there is a leg (its SS-RSRP signals that the leg exists).
        val leg = if (nsaLeg && rat == Rat.LTE && sample.nrRsrp != null) when (metric) {
            TrackMetric.RSRQ -> sample.nrRsrq
            TrackMetric.SINR -> sample.nrSinr
            TrackMetric.RSSI -> sample.nrRssi
            TrackMetric.TX_POWER -> sample.nrPusch
            else -> sample.nrRsrp
        } else null
        return when {
            leg != null -> leg to Rat.NR
            own != null -> own to rat
            else -> null
        }
    }

    /** Speed is the straight-line distance between fixes over this window, ending at the last fix. */
    private const val MOTION_MS = 5_000L

    /**
     * A fix older than this at the shown moment means the location is lost and the speed unknown. Between [MOTION_MS]
     * and this, the phone stood still: the session skips unmoved fixes for 20 s (ModemSession.addPlace), so a standing
     * phone's last fix is that old.
     */
    private const val MOTION_FRESH_MS = 25_000L

    /**
     * The phone's speed at [at], m/s: straight-line distance from the fix [MOTION_MS] before the last one (up to [at])
     * to that last one, so GPS wander around a standing phone adds little; 0 with no new fix for longer than
     * [MOTION_MS]. Null without a fix within [MOTION_FRESH_MS] before [at], without an earlier one, or for a jump
     * ([JUMP_MPS]).
     */
    fun speedAt(places: List<Timed<LatLon>>, at: Long): Double? {
        var low = 0
        var high = places.size - 1
        var lastIndex = -1
        while (low <= high) {
            val middle = (low + high) ushr 1
            if (places[middle].at <= at) {
                lastIndex = middle
                low = middle + 1
            } else {
                high = middle - 1
            }
        }
        if (lastIndex < 0) return null
        val last = places[lastIndex]
        if (at - last.at > MOTION_FRESH_MS) return null
        if (at - last.at > MOTION_MS) return 0.0
        var first = lastIndex
        while (first > 0 && last.at - places[first - 1].at <= MOTION_MS) first--
        if (first == lastIndex) return null
        val from = places[first]
        val seconds = (last.at - from.at) / 1_000.0
        if (seconds <= 0.0) return null
        val speed = Geo.distance(from.value.lat, from.value.lon, last.value.lat, last.value.lon) / seconds
        return speed.takeIf { it <= JUMP_MPS }
    }

    /**
     * Where [build] puts a reading at [at]: the last fix up to [FIX_REACH_MS] before it, else the next within
     * [SAMPLE_REACH_MS]; null for neither. [places] in time order, up to at least [at] + [SAMPLE_REACH_MS].
     */
    fun placeAt(places: List<Timed<LatLon>>, at: Long): LatLon? {
        var next = places.size
        while (next > 0 && places[next - 1].at > at) next--
        val before = places.getOrNull(next - 1)?.takeIf { at - it.at <= FIX_REACH_MS }
        return (before ?: places.getOrNull(next)?.takeIf { it.at - at <= SAMPLE_REACH_MS })?.value
    }

    private fun coordinate(out: StringBuilder, place: LatLon) {
        if (out.isNotEmpty()) out.append(',')
        out.append('[').append(place.lon).append(',').append(place.lat).append(']')
    }

    private fun collection(features: CharSequence): String =
        if (features.isEmpty()) MapEngine.EMPTY else """{"type":"FeatureCollection","features":[$features]}"""

    /** "#RRGGBB"; not by String.format, whose set-up on some Androids costs more than the track around it. */
    fun hex(color: Int): String {
        val out = CharArray(7)
        out[0] = '#'
        for (digit in 1..6) out[digit] = "0123456789ABCDEF"[(color ushr (24 - 4 * digit)) and 0xF]
        return String(out)
    }
}
