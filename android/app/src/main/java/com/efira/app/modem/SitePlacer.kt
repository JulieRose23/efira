package com.efira.app.modem

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Where the phone was on a cell of a site whose place is not known: the cell, what it heard and how far the timing
 * advance says the antenna is, metres; null where there was none. A mean of [count] readings about one spot.
 */
class Sight(val cell: Long, val lat: Double, val lon: Double, val rsrp: Double?, val distanceM: Double?, val count: Int = 1) {
    internal fun with(other: Sight): Sight {
        val all = count + other.count
        fun mean(a: Double?, b: Double?) = if (a == null) b else if (b == null) a else (a * count + b * other.count) / all
        return Sight(cell, (lat * count + other.lat * other.count) / all, (lon * count + other.lon * other.count) / all, mean(rsrp, other.rsrp), mean(distanceM, other.distanceM), all)
    }
}

/**
 * A site's place worked out from [Sight]s: it is within [radiusM] with a probability of 80 %. [measured]: by distances that
 * agree, not by levels alone.
 */
class WorkedOutPlace(val lat: Double, val lon: Double, val radiusM: Double, val measured: Boolean) {
    /** Good enough for the map. */
    val usable: Boolean get() = measured && radiusM <= SitePlacer.USABLE_M
}

/**
 * Works out where a site stands from where the phone was on its cells. Distances by the timing advance cross at one
 * point once the phone has moved; levels, which fall with distance by a law of its own for each cell, help where they do
 * not. The likeliest point is looked for on a grid, then on finer ones about it; where others are as likely, the place is
 * in their middle.
 *
 * Against known sites the error of a place within [USABLE_M] by the radius is a few hundred metres, and the radius
 * holds the site. On a straight road the mirror point is as likely: the radius then holds both. By levels alone the
 * place is 1 km off and more, and the radius says so.
 */
object SitePlacer {
    /** A site is put on the map from this radius on. */
    const val USABLE_M = 700.0

    /** Sights a site keeps. */
    const val MOST = 60

    /** Readings of a cell this near each other are one [Sight]. */
    private const val SPOT_M = 50.0

    /** [sights] with one more: joined to the one of its cell at that spot, or in place of the one that tells the least. */
    fun add(sights: List<Sight>, more: Sight): List<Sight> {
        val near = sights.indexOfFirst { it.cell == more.cell && away(it, more) <= SPOT_M }
        if (near >= 0) return sights.toMutableList().also { it[near] = it[near].with(more) }
        val all = sights + more
        if (all.size <= MOST) return all
        // The least telling: without a distance, then the nearest to another.
        val least = all.indices.minBy { index ->
            (if (all[index].distanceM != null) FAR else 0.0) + all.indices.minOf { if (it == index) FAR else away(all[index], all[it]) }
        }
        return all.filterIndexed { index, _ -> index != least }
    }

    private const val FAR = 1e9

    private fun away(a: Sight, b: Sight): Double = Geo.distance(a.lat, a.lon, b.lat, b.lon)

    /** Null without sights. */
    fun place(sights: List<Sight>): WorkedOutPlace? {
        if (sights.isEmpty()) return null
        val field = Field(sights)
        // Beyond this none of the distances lets it be.
        var half = field.span + (sights.mapNotNull { it.distanceM }.maxOrNull() ?: REACH_M) + MARGIN_M
        var x = 0.0
        var y = 0.0
        val grids = ArrayList<Grid>()
        while (true) {
            val grid = Grid(field, x, y, half)
            grids += grid
            x = grid.bestX
            y = grid.bestY
            if (grid.step < FINEST_M) break
            half = max(3 * grid.step, MARGIN_M / 8)
        }
        val cloud = Cloud(grids)
        val best = cloud.radius(x, y)
        // Where several places are as likely, as on a ring around the phone or on both sides of a road, their middle is
        // nearer to the site than one of them taken by chance.
        val middle = cloud.radius(cloud.middleX, cloud.middleY)
        val fits = field.measured && field.against(x, y) < MOST_AGAINST
        return if (middle < best * MIDDLE) WorkedOutPlace(field.lat(cloud.middleY), field.lon(cloud.middleX), middle, fits) else WorkedOutPlace(field.lat(y), field.lon(x), best, fits)
    }

    /** All that is likely: the points of the first grid and, near the best one, those of the second. */
    private class Cloud(grids: List<Grid>) {
        private val xs = ArrayList<Double>()
        private val ys = ArrayList<Double>()
        private val weights = ArrayList<Double>()

        init {
            val top = grids.last().best
            val fine = grids.getOrNull(1)
            fun take(grid: Grid, skip: (Double, Double) -> Boolean) = grid.forEach { px, py, likely ->
                if (!skip(px, py)) {
                    xs += px
                    ys += py
                    weights += exp(likely - top) * grid.step * grid.step
                }
            }
            if (fine != null) take(fine) { _, _ -> false }
            take(grids[0]) { px, py -> fine != null && fine.holds(px, py) }
        }

        private val all = weights.sum()
        val middleX = xs.indices.sumOf { xs[it] * weights[it] } / all
        val middleY = ys.indices.sumOf { ys[it] * weights[it] } / all

        /** The radius about a point that holds [HELD] of it. */
        fun radius(x: Double, y: Double): Double {
            val away = DoubleArray(xs.size) { hypot(xs[it] - x, ys[it] - y) }
            var held = 0.0
            for (at in away.indices.sortedBy { away[it] }) {
                held += weights[at]
                if (held >= HELD * all) return max(away[at], LEAST_M)
            }
            return away.max()
        }
    }

    /** [SIDE] × [SIDE] points about a middle. */
    private class Grid(field: Field, private val x: Double, private val y: Double, private val half: Double) {
        val step = 2 * half / (SIDE - 1)
        private val likely = DoubleArray(SIDE * SIDE) { field.likely(atX(it), atY(it)) }
        private val top = likely.indices.maxBy { likely[it] }
        val best = likely[top]
        val bestX = atX(top)
        val bestY = atY(top)

        private fun atX(index: Int) = x - half + index % SIDE * step
        private fun atY(index: Int) = y - half + index / SIDE * step

        fun holds(px: Double, py: Double) = abs(px - x) <= half && abs(py - y) <= half

        fun forEach(visit: (Double, Double, Double) -> Unit) {
            for (index in likely.indices) visit(atX(index), atY(index), likely[index])
        }
    }

    /** How likely a point is, on a plane in metres about the sights' middle. */
    private class Field(sights: List<Sight>) {
        private val midLat = sights.sumOf { it.lat } / sights.size
        private val midLon = sights.sumOf { it.lon } / sights.size
        private val narrow = cos(Math.toRadians(midLat))
        private val xs = DoubleArray(sights.size) { (sights[it].lon - midLon) * METRES_PER_DEGREE * narrow }
        private val ys = DoubleArray(sights.size) { (sights[it].lat - midLat) * METRES_PER_DEGREE }
        val measured = sights.any { it.distanceM != null }
        private val distances = DoubleArray(sights.size) { sights[it].distanceM ?: Double.NaN }
        private val levels = DoubleArray(sights.size) { sights[it].rsrp ?: Double.NaN }
        private val cells = sights.map { it.cell }.distinct().let { all -> IntArray(sights.size) { all.indexOf(sights[it].cell) } }
        private val cellCount = cells.max() + 1
        val span = xs.indices.maxOf { hypot(xs[it], ys[it]) }

        /** Sights along one track err alike: more than a dozen weigh as a dozen. */
        private val calm = max(1.0, sights.size / INDEPENDENT)

        private val number = IntArray(cellCount)
        private val sum = DoubleArray(cellCount)
        private val squares = DoubleArray(cellCount)

        fun lat(y: Double) = midLat + y / METRES_PER_DEGREE
        fun lon(x: Double) = midLon + x / (METRES_PER_DEGREE * narrow)

        /** The share of the distances that do not fit the point: many of them, and the number is several masts'. */
        fun against(x: Double, y: Double): Double {
            val timed = xs.indices.filter { !distances[it].isNaN() }
            return timed.count { abs(hypot(xs[it] - x, ys[it] - y) - distances[it]) > AGAINST_M }.toDouble() / timed.size
        }

        /** The logarithm of the likelihood, but for a constant. */
        fun likely(x: Double, y: Double): Double {
            number.fill(0)
            sum.fill(0.0)
            squares.fill(0.0)
            var out = 0.0
            for (at in xs.indices) {
                val away = hypot(xs[at] - x, ys[at] - y)
                if (!distances[at].isNaN()) {
                    // Student's t of three degrees: one wrong distance does not pull the rest.
                    val off = (away - distances[at]) / DISTANCE_ERROR_M
                    out -= 2 * ln(1 + off * off / 3)
                }
                if (!levels[at].isNaN()) {
                    val near = levels[at] + 10 * FALL * log10(max(away, NEAREST_M) / 1000)
                    val cell = cells[at]
                    number[cell]++
                    sum[cell] += near
                    squares[cell] += near * near
                }
            }
            // Each cell's level at 1 km is not known: its likeliest value, weighed by how usual it is.
            for (cell in 0 until cellCount) {
                val count = number[cell]
                if (count == 0) continue
                val sure = count / LEVEL_VARIANCE + 1 / USUAL_VARIANCE
                val level = (sum[cell] / LEVEL_VARIANCE + USUAL_LEVEL / USUAL_VARIANCE) / sure
                out -= ((squares[cell] - 2 * level * sum[cell] + count * level * level) / LEVEL_VARIANCE + (level - USUAL_LEVEL) * (level - USUAL_LEVEL) / USUAL_VARIANCE) / 2 + ln(sqrt(sure))
            }
            return out / calm
        }
    }

    private const val SIDE = 41
    private const val FINEST_M = 25.0
    private const val MARGIN_M = 500.0

    /** How far a cell is looked for without a timing advance. */
    private const val REACH_M = 4_000.0
    private const val HELD = 0.8

    /** How much smaller the radius about the middle has to be. */
    private const val MIDDLE = 0.95

    /** The phone's own place and the timing advance's step are not better. */
    private const val LEAST_M = 40.0
    private const val METRES_PER_DEGREE = 111_195.0

    // Fitted to the known sites: the timing advance's error; the level falls by 30 dB a decade, 8 dB about it; at 1 km it
    // is −99 dBm, 14 dB about that by cell.
    private const val DISTANCE_ERROR_M = 100.0
    private const val INDEPENDENT = 12.0
    private const val AGAINST_M = 600.0
    private const val MOST_AGAINST = 0.3
    private const val FALL = 3.0
    private const val NEAREST_M = 30.0
    private const val LEVEL_VARIANCE = 8.0 * 8.0
    private const val USUAL_LEVEL = -99.0
    private const val USUAL_VARIANCE = 14.0 * 14.0
}
