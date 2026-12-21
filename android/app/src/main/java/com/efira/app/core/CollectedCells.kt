package com.efira.app.core

import com.efira.app.modem.FileCellIndex
import com.efira.app.modem.Geo
import com.efira.app.modem.RadioCell
import com.efira.app.modem.SitePlacer
import com.efira.app.modem.WorkedOutPlace
import com.efira.app.modem.nrArfcnMhz
import com.efira.app.modem.qc.lteDownlinkMhz
import java.time.LocalDate
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil

/** Which cell of which network (MCC × 1000 + MNC). */
data class CellKey(val network: Int, val tech: CellTech, val id: Long)

/**
 * Which eNB or gNB of which network, one place all the same; [gnbBits], of the 36 of an NCI, is 0 for an eNB. [part] tells
 * the masts of a node apart where a network gives several the same number ([NodeParts]).
 */
data class NodeKey(val network: Int, val tech: CellTech, val node: Long, val gnbBits: Int, val part: Int = 0)

/**
 * Which of a node's cells stand together. A network may number up to four masts as one eNB: cells 1–6, 7–12, 13–18 and
 * 19–24.
 */
internal object NodeParts {
    private const val SIX = 6

    /** From 1; 0 for a node that is one mast. */
    fun of(network: Int, tech: CellTech, cell: Long): Int = if (network == 262_023 && tech == CellTech.LTE && cell in 1L..4L * SIX) ((cell - 1) / SIX).toInt() + 1 else 0

    /** The cells of a [part], «7–12». */
    fun cells(part: Int): String = "${(part - 1) * SIX + 1}–${part * SIX}"
}

/**
 * A cell the phone itself was on, kept for what the person's files lack of it: the cell, or its PCI, channel or TAC of now.
 * Its site, with its place, is the file's. No file may have the site: then the place is worked out from where the phone was
 * ([com.efira.app.modem.SitePlacer]), or the person has set it. [mcc] and [mnc] as the network writes them («02», «410»).
 */
class CollectedCell(
    val tech: CellTech, val mcc: String, val mnc: String,
    /** TAC. */
    val area: Int,
    /** The whole identity: ECI or NCI. */
    val id: Long,
    /** NR: how many of the NCI's 36 bits are the gNB's. */
    val gnbBits: Int,
    /** PCI. */
    val code: Int, val channel: Int, val azimuth: Int, val name: String,
    val site: String, val operator: String?, val address: String?,
    /** NaN while not known. */
    val lat: Double, val lon: Double,
    val first: LocalDate, val last: LocalDate,
    /** How far off the place may be, metres; 0 where it is a file's or the person's. */
    val accuracyM: Int = 0,
    /** The site's description in its file. */
    val description: String? = null,
) {
    val key = CellKey((mcc.toIntOrNull() ?: 0) * 1000 + (mnc.toIntOrNull() ?: 0), tech, id)

    private val cellBits: Int get() = if (tech == CellTech.NR) 36 - gnbBits else 8

    /** eNB or gNB, and the cell within it. */
    val node: Long get() = id shr cellBits
    val cell: Long get() = id and ((1L shl cellBits) - 1)
    val nodeKey: NodeKey get() = NodeKey(key.network, tech, node, if (tech == CellTech.NR) gnbBits else 0, NodeParts.of(key.network, tech, cell))

    val placed: Boolean get() = !lat.isNaN()

    /** It stands exactly there: the rest is still to be worked out. */
    val exact: Boolean get() = placed && accuracyM == 0

    fun at(first: LocalDate = this.first, last: LocalDate = this.last) =
        CollectedCell(tech, mcc, mnc, area, id, gnbBits, code, channel, azimuth, name, site, operator, address, lat, lon, first, last, accuracyM, description)

    fun placedAt(lat: Double, lon: Double, accuracyM: Int) =
        CollectedCell(tech, mcc, mnc, area, id, gnbBits, code, channel, azimuth, name, site, operator, address, lat, lon, first, last, accuracyM, description)

    /** This cell on the site of [other], of the same eNB or gNB; if [other] is this very cell, with its azimuth and name. */
    fun beside(other: CollectedCell): CollectedCell {
        val same = other.key == key
        return CollectedCell(
            tech, mcc, mnc, area, id, gnbBits, code, channel, if (same) other.azimuth else azimuth, if (same) other.name else name,
            other.site, other.operator, other.address, other.lat, other.lon, first, last, other.accuracyM, other.description,
        )
    }

    /** This cell on a file's [site]. */
    fun on(site: FileSite) =
        CollectedCell(
            tech, mcc, mnc, area, id, gnbBits, code, channel, azimuth, name, site.name, site.network.operator, site.address, site.lat, site.lon, first, last, site.accuracyM,
            site.description,
        )

    /**
     * This cell with its site's place by [found], if that tells something: a first place, good enough for the map, another
     * one, a surer one; or that the one there was is not to be trusted.
     */
    fun foundAt(found: WorkedOutPlace): CollectedCell? {
        val radius = ceil(found.radiusM).toInt()
        if (!placed) return if (found.usable) placedAt(found.lat, found.lon, radius) else null
        if (radius > 1.5 * SitePlacer.USABLE_M) return placedAt(Double.NaN, Double.NaN, 0)
        val moved = Geo.distance(lat, lon, found.lat, found.lon)
        return if (moved > maxOf(NOTICED_M, accuracyM / 4.0) || radius < accuracyM * 0.75 || radius > accuracyM * 1.5) placedAt(found.lat, found.lon, radius) else null
    }

    /** The same cell with the same of all a file has of it. */
    fun saysAs(other: CollectedCell): Boolean =
        key == other.key && area == other.area && code == other.code && channel == other.channel && gnbBits == other.gnbBits && azimuth == other.azimuth &&
            name == other.name && site == other.site && operator == other.operator && address == other.address && description == other.description &&
            accuracyM == other.accuracyM &&
            (placed == other.placed && (!placed || abs(lat - other.lat) < WRITTEN && abs(lon - other.lon) < WRITTEN))

    internal companion object {
        /** Positions are written to six digits after the point, 0.1 m. */
        private const val WRITTEN = 1e-6
        private const val NOTICED_M = 25.0
        fun degrees(value: Double): String = if (value.isNaN()) "" else String.format(Locale.ROOT, "%.6f", value)

        /** [met], an LTE or NR cell whose site no file has and that stands nobody knows where yet; null if it is not whole. */
        fun ofItsOwnSite(met: RadioCell, gnbBits: Int, day: LocalDate): CollectedCell? {
            val tech = FileCellIndex.techOf(met.rat) ?: return null
            val id = met.cellId ?: return null
            val network = FileCellIndex.networkOf(met.mcc, met.mnc)
            if (network == null || tech != CellTech.LTE && tech != CellTech.NR) return null
            val part = if (tech == CellTech.LTE) NodeParts.of(network, tech, id and 0xFF) else 0
            val site = if (tech == CellTech.NR) "gNB ${id ushr 36 - gnbBits}" else "eNB ${id ushr 8}" + if (part > 0) " (${NodeParts.cells(part)})" else ""
            return CollectedCell(
                tech, met.mcc!!.trim(), met.mnc!!.trim(), met.tac ?: -1, id, if (tech == CellTech.NR) gnbBits else FileCell.DEFAULT_GNB_BITS, met.pci ?: -1, met.arfcn ?: -1,
                azimuth = -1, name = "", site = site, operator = null, address = null, lat = Double.NaN, lon = Double.NaN, first = day, last = day,
            )
        }
    }
}

/** The collected cells as a file: the app's own CSV (docs/cell-file.md) with the days each was seen. */
object CollectedCells {
    private val COLUMNS = listOf(
        "tech", "mcc", "mnc", "operator", "site", "address", "description", "lat", "lon", "accuracy", "area", "node", "cell", "gnb_bits", "code", "channel", "band", "azimuth", "name",
        "status", "first_seen", "last_seen",
    )

    /** [status]: «new» or «changed» against the files; it is for who reads the file, [read] leaves it. */
    fun write(out: Appendable, cells: Collection<CollectedCell>, status: (CollectedCell) -> String) {
        out.append(COLUMNS.joinToString(";")).append('\n')
        for (cell in cells) {
            val fields = listOf(
                cell.tech.title, cell.mcc, cell.mnc, cell.operator.orEmpty(), cell.site, cell.address.orEmpty(), cell.description.orEmpty(),
                CollectedCell.degrees(cell.lat), CollectedCell.degrees(cell.lon),
                if (cell.accuracyM > 0) cell.accuracyM.toString() else "",
                shown(cell.area), cell.node.toString(), cell.cell.toString(), if (cell.tech == CellTech.NR) cell.gnbBits.toString() else "", shown(cell.code),
                shown(cell.channel), CellFileParser.bandOf(cell.tech, cell.channel).orEmpty(), shown(cell.azimuth), cell.name, status(cell), cell.first.toString(), cell.last.toString(),
            )
            out.append(fields.joinToString(";", transform = ::quoted)).append('\n')
        }
    }

    /** What [write] has written; a row that is not whole is left out. */
    fun read(lines: Sequence<String>): List<CollectedCell> {
        val rows = lines.filter { it.isNotBlank() }.iterator()
        if (!rows.hasNext()) return emptyList()
        val at = CellFileParser.splitRow(rows.next(), ';').withIndex().associate { (index, name) -> name.trim() to index }
        return rows.asSequence().mapNotNull { row ->
            val fields = CellFileParser.splitRow(row, ';')
            fun text(column: String): String = at[column]?.let(fields::getOrNull).orEmpty()
            fun number(column: String): Int = text(column).toIntOrNull() ?: -1
            val tech = CellTech.parse(text("tech")) ?: return@mapNotNull null
            val bits = number("gnb_bits").let { if (it in 22..32) it else FileCell.DEFAULT_GNB_BITS }
            val node = text("node").toLongOrNull() ?: return@mapNotNull null
            val cell = text("cell").toLongOrNull() ?: return@mapNotNull null
            val lat = text("lat").toDoubleOrNull()
            val lon = text("lon").toDoubleOrNull()
            CollectedCell(
                tech, text("mcc"), text("mnc"), number("area"), (node shl if (tech == CellTech.NR) 36 - bits else 8) or cell, bits,
                number("code"), number("channel"), number("azimuth"), text("name"), text("site"), text("operator").ifEmpty { null }, text("address").ifEmpty { null },
                if (lon == null) Double.NaN else lat ?: Double.NaN, if (lat == null) Double.NaN else lon ?: Double.NaN,
                day(text("first_seen")) ?: return@mapNotNull null, day(text("last_seen")) ?: return@mapNotNull null,
                accuracyM = number("accuracy").coerceAtLeast(0), description = text("description").ifEmpty { null },
            )
        }.toList()
    }

    private fun day(text: String): LocalDate? = runCatching { LocalDate.parse(text) }.getOrNull()

    fun keyOf(cell: RadioCell): CellKey? = FileCellIndex.networkOf(cell.mcc, cell.mnc)?.let { network -> cell.cellId?.let { id -> FileCellIndex.techOf(cell.rat)?.let { CellKey(network, it, id) } } }

    /**
     * The [collected] cells after the phone was on [cell] for certain on [day], of which the files lack what [lacks] says.
     * [gnbBits] is for a cell of a site that no file has: how long its network's gNB ids are.
     */
    fun after(collected: Map<CellKey, CollectedCell>, cell: RadioCell, day: LocalDate, lacks: FileCellIndex.Lacking, gnbBits: Int): Map<CellKey, CollectedCell> = when (lacks) {
        is FileCellIndex.Lacking.Cell -> with(collected, lacks.cell, day)
        FileCellIndex.Lacking.Site -> CollectedCell.ofItsOwnSite(cell, gnbBits, day)?.let { here ->
            // Its site may be known by now, by this cell or by another; or the cell's place alone, from before the length
            // of its gNB was learned.
            val was = collected[here.key]
            val known = was?.takeIf { it.nodeKey == here.nodeKey } ?: collected.values.firstOrNull { it.nodeKey == here.nodeKey }
            with(collected, if (known != null) here.beside(known) else if (was != null) here.placedAt(was.lat, was.lon, was.accuracyM) else here, day)
        } ?: collected
        // The cell is as the file has it again.
        FileCellIndex.Lacking.Nothing -> keyOf(cell)?.let { key -> if (collected[key]?.let { it.last <= day } == true) collected - key else collected } ?: collected
        FileCellIndex.Lacking.Unclear -> collected
    }

    /** An older log does not undo what is known from a later day. */
    private fun with(collected: Map<CellKey, CollectedCell>, lacking: CollectedCell, day: LocalDate): Map<CellKey, CollectedCell> {
        val kept = collected[lacking.key] ?: return collected + (lacking.key to lacking)
        val first = minOf(kept.first, day)
        val last = maxOf(kept.last, day)
        return when {
            !kept.saysAs(lacking) && day >= kept.last -> collected + (kept.key to lacking.at(first, last))
            first != kept.first || last != kept.last -> collected + (kept.key to kept.at(first, last))
            else -> collected
        }
    }

    private fun shown(number: Int): String = if (number >= 0) number.toString() else ""

    internal fun quoted(text: String): String = if (text.none { it == ';' || it == '"' || it == '\n' || it == '\r' }) text else "\"" + text.replace("\"", "\"\"").replace('\n', ' ').replace('\r', ' ') + "\""

    /**
     * Whether a file's [channel] of a cell is the carrier the phone names [air]. LTE bands overlap, so one carrier has
     * several numbers; of NR a file may have another point than the SSB, up to a carrier's width away.
     */
    fun sameCarrier(tech: CellTech, channel: Int, air: Int): Boolean {
        if (channel == air) return true
        if (channel < 0 || air < 0) return false
        if (tech == CellTech.LTE) return lteDownlinkMhz(channel)?.let { mhz -> lteDownlinkMhz(air)?.let { abs(it - mhz) < 0.05 } } == true
        return abs(nrArfcnMhz(channel) - nrArfcnMhz(air)) <= if (nrArfcnMhz(air) > 7_125) 400 else 100
    }
}
