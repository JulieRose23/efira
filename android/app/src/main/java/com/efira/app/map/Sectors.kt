package com.efira.app.map

import com.efira.app.core.CellTable
import com.efira.app.core.CellTech
import com.efira.app.modem.ModemState
import com.efira.app.modem.ResolvedCell
import com.efira.app.modem.nrArfcnMhz
import com.efira.app.modem.qc.gsmBandForArfcn
import com.efira.app.modem.qc.lteDownlinkMhz
import com.efira.app.modem.qc.wcdmaDownlinkMhz
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * Where the antennas of a cell file's masts look: petals on the map, and those the phone is on now ([lit]). Lower bands
 * reach farther, so their petals are longer and wider.
 */
internal object Sectors {
    /** A petal's radius on the map, metres, and half of its opening, degrees. */
    enum class Reach(val metres: Double, val half: Double) {
        MHZ_700(145.0, 34.0), MHZ_900(127.0, 31.0), MHZ_1800(110.0, 28.0), MHZ_2100(97.0, 26.0), MHZ_2600(80.0, 23.0), MHZ_3500(55.0, 16.0), MMWAVE(40.0, 10.0);

        companion object {
            /** Of a cell whose frequency is not known. */
            private val DEFAULT = MHZ_2100

            fun of(tech: CellTech, channel: Int): Reach {
                val mhz = when {
                    channel < 0 -> null
                    tech == CellTech.GSM -> (gsmBandForArfcn(channel) ?: 1800).toDouble()
                    tech == CellTech.UMTS -> wcdmaDownlinkMhz(channel)
                    tech == CellTech.LTE -> lteDownlinkMhz(channel)
                    else -> nrArfcnMhz(channel)
                } ?: return DEFAULT
                return when {
                    mhz < 800 -> MHZ_700
                    mhz < 1000 -> MHZ_900
                    mhz < 2000 -> MHZ_1800
                    mhz < 2300 -> MHZ_2100
                    mhz < 3000 -> MHZ_2600
                    mhz < 7200 -> MHZ_3500
                    else -> MMWAVE
                }
            }
        }
    }

    /** A direction of a mast, and the reaches of its cells there, the longest first. */
    class Sector(val azimuth: Double, val reaches: List<Reach>)

    /**
     * The sectors of a mast whose cells look towards [azimuths] (degrees; −1 for one that is not known). Azimuths of one
     * antenna's bands differ, where they are worked out cell by cell by tens of degrees: those less than [JOINED] apart
     * are one direction, their mean.
     */
    fun of(azimuths: IntArray, reaches: List<Reach>): List<Sector> {
        class Group(var azimuth: Double, var cells: Int, val reaches: MutableSet<Reach>)
        val groups = azimuths.indices.filter { azimuths[it] >= 0 }.groupBy { azimuths[it] % 360 }.toSortedMap()
            .mapTo(ArrayList()) { (azimuth, cells) -> Group(azimuth.toDouble(), cells.size, cells.mapTo(HashSet()) { reaches[it] }) }
        // The closest two neighbours become one until none are close.
        while (groups.size > 1) {
            val at = groups.indices.minBy { turn(groups[it].azimuth, groups[(it + 1) % groups.size].azimuth) }
            if (turn(groups[at].azimuth, groups[(at + 1) % groups.size].azimuth) >= JOINED) break
            val first = groups[at]
            val second = groups[(at + 1) % groups.size]
            val cells = first.cells + second.cells
            first.azimuth = (first.azimuth + turn(first.azimuth, second.azimuth) * second.cells / cells) % 360
            first.cells = cells
            first.reaches += second.reaches
            groups.remove(second)
            groups.sortBy { it.azimuth }
        }
        return groups.map { Sector(it.azimuth, it.reaches.sortedBy { reach -> reach.ordinal }) }
    }

    /** Degrees from [from] clockwise to [to]. */
    private fun turn(from: Double, to: Double): Double = (to - from + 360) % 360

    private fun apart(a: Double, b: Double): Double = abs((a - b + 540) % 360 - 180)

    /** The sectors of a mast's cells of [techs]; see [of]. */
    fun ofMast(table: CellTable, mast: Int, techs: Int): List<Sector> {
        val azimuths = ArrayList<Int>()
        val reaches = ArrayList<Reach>()
        var site = mast
        while (site >= 0) {
            for (row in table.firstCell(site) until table.firstCell(site + 1)) {
                if (table.tech(row).bit and techs == 0 || table.azimuth(row) < 0) continue
                azimuths += table.azimuth(row)
                reaches += Reach.of(table.tech(row), table.channel(row))
            }
            site = table.nextOnMast(site)
        }
        return of(azimuths.toIntArray(), reaches)
    }

    /**
     * A petal's outline from its point: [visit] gets each corner's offset east and south of it, in the units of [length];
     * clockwise, the point itself first.
     */
    inline fun outline(azimuth: Double, half: Double, length: Double, visit: (east: Double, south: Double) -> Unit) {
        visit(0.0, 0.0)
        val steps = maxOf(2, (half * 2 / STEP).toInt())
        for (step in 0..steps) {
            val angle = Math.toRadians(azimuth - half + half * 2 * step / steps)
            visit(sin(angle) * length, -cos(angle) * length)
        }
    }

    /**
     * The sectors the phone is on, for the map (MapEngine.setModemSectors): the serving cells' and those of the carriers
     * they aggregate, a wedge over the petals of each direction, and the cell's azimuth at its end. `c` the network's
     * colour, `f` the same as see-through as the wedge is, `w` how wide its edge is, `t` the azimuth, `an` which side of the
     * text is at the wedge, `k` as in [ModemLinks].
     */
    fun lit(state: ModemState?, slots: List<Int>?): String {
        state ?: return MapEngine.EMPTY
        class Beam(val cell: ResolvedCell, val azimuth: Double, val kind: Int, var reach: Reach)
        val beams = LinkedHashMap<String, Beam>()
        fun add(cell: ResolvedCell?, kind: Int) {
            val file = cell?.file ?: return
            // A guessed site, other than the serving cell's, may be one the phone does not hear, as in ModemLinks.
            if (file.cell.azimuth < 0 || file.ambiguous && kind != ModemLinks.SERVING) return
            val mast = file.site.mast
            val own = file.cell.azimuth.toDouble()
            val direction = ofMast(mast.table, mast.index, ALL_TECHS).minByOrNull { apart(it.azimuth, own) }?.azimuth ?: own
            val reach = Reach.of(file.cell.tech, file.cell.channel)
            val beam = beams.getOrPut("${file.fileId}:${mast.index}:$direction") { Beam(cell, direction, kind, reach) }
            if (reach < beam.reach) beam.reach = reach
        }
        val sims = ModemLinks.shownSims(state, slots)
        for (sim in sims) add(sim.primary, ModemLinks.SERVING)
        for (sim in sims) for (cell in sim.secondary) add(cell, ModemLinks.CARRIER)
        if (beams.isEmpty()) return MapEngine.EMPTY
        val out = StringBuilder(beams.size * 900 + 64)
        out.append("""{"type":"FeatureCollection","features":[""")
        // The serving cell's last, over the carriers'.
        for (beam in beams.values.sortedByDescending { it.kind }) {
            val file = beam.cell.file!!
            val mast = file.site.mast
            val serving = beam.kind == ModemLinks.SERVING
            fun place(east: Double, south: Double) {
                out.append('[').append(mast.lon + east / (METRES_PER_DEGREE * cos(Math.toRadians(mast.lat)))).append(',')
                out.append(mast.lat - south / METRES_PER_DEGREE).append(']')
            }
            out.append("""{"type":"Feature","geometry":{"type":"Polygon","coordinates":[[""")
            outline(beam.azimuth, beam.reach.half, beam.reach.metres) { east, south ->
                place(east, south)
                out.append(',')
            }
            place(0.0, 0.0)
            out.append("""]]},"properties":{"c":"""").append(mast.network.look.hex)
            val rgb = mast.network.look.rgb
            out.append("""","f":"rgba(${rgb shr 16 and 255},${rgb shr 8 and 255},${rgb and 255},${if (serving) 0.5 else 0.28})","w":""").append(if (serving) 1.8 else 1.1)
            out.append("""}},{"type":"Feature","geometry":{"type":"Point","coordinates":""")
            val end = Math.toRadians(beam.azimuth)
            place(sin(end) * beam.reach.metres * LABEL_AT, -cos(end) * beam.reach.metres * LABEL_AT)
            out.append("""},"properties":{"t":"""").append(file.cell.azimuth).append("""°","an":"""").append(anchor(beam.azimuth))
            out.append("""","k":""").append(beam.kind).append("}},")
        }
        out.setLength(out.length - 1)
        return out.append("]}").toString()
    }

    /** The side of a text that is to be nearest a wedge towards [azimuth], at its end. */
    private fun anchor(azimuth: Double): String = when (((azimuth + 22.5) % 360 / 45).toInt()) {
        0 -> "bottom"
        1 -> "bottom-left"
        2 -> "left"
        3 -> "top-left"
        4 -> "top"
        5 -> "top-right"
        6 -> "right"
        else -> "bottom-right"
    }

    private val ALL_TECHS = CellTech.entries.fold(0) { mask, tech -> mask or tech.bit }
    private const val JOINED = 45.0
    const val STEP = 7.0
    private const val LABEL_AT = 1.05
    private const val METRES_PER_DEGREE = 111_195.0
}
