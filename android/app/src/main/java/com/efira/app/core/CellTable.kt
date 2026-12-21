package com.efira.app.core

import com.efira.app.modem.Geo
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor

/**
 * The sites and cells of a parsed file, held by columns: a country's file has a million cells, and an object for each
 * would fill the heap. A site's cells are the rows from its [firstCell] to the next site's, ordered by technology, node
 * and cell. [FileSite] and [FileCell] are views of one row, made when asked for.
 */
class CellTable internal constructor(
    private val names: Array<String>,
    /** Null if the file has none. */
    private val addresses: Array<String?>?,
    /** Null if the file has none. */
    private val descriptions: Array<String?>?,
    /** Each site's index in [networks]. */
    private val networkIds: Numbers,
    val networks: List<SiteNetwork>,
    private val lats: DoubleArray,
    private val lons: DoubleArray,
    /** How far off each site's place may be, metres; 0 where it is the place. */
    private val accuracies: Numbers,
    private val masts: Masts,
    private val masks: ByteArray,
    /** One longer than there are sites: the last is the cell count. */
    private val firsts: IntArray,
    private val cells: CellColumns,
) {
    /** Another for every table: tells a file read anew from what it was. */
    internal val serial: Int = made.incrementAndGet()

    val siteCount: Int get() = names.size
    val cellCount: Int get() = firsts[siteCount]

    fun name(site: Int): String = names[site]
    fun address(site: Int): String? = addresses?.get(site)
    fun description(site: Int): String? = descriptions?.get(site)
    fun networkId(site: Int): Int = networkIds.int(site)
    fun network(site: Int): SiteNetwork = networks[networkIds.int(site)]
    fun mcc(site: Int): Int = network(site).mcc
    fun mnc(site: Int): Int = network(site).mnc

    /** The site that stands for all of its mast ([Masts]): the mast's first in the file. */
    fun mast(site: Int): Int = masts.of[site]

    /** The site after this one on their mast; −1 after the last. From [mast] on, all of them. */
    fun nextOnMast(site: Int): Int = masts.next[site]

    /** Technologies of all the sites of [site]'s mast. */
    fun mastTechs(site: Int): Int {
        var techs = 0
        var each = mast(site)
        while (each >= 0) {
            techs = techs or techs(each)
            each = nextOnMast(each)
        }
        return techs
    }

    fun lat(site: Int): Double = lats[site]
    fun lon(site: Int): Double = lons[site]
    fun accuracy(site: Int): Int = accuracies.int(site)

    /** Technologies of the site's cells, as a mask of [CellTech.bit]. */
    fun techs(site: Int): Int = masks[site].toInt()

    /** The site's first row; for the site after the last, the cell count. */
    fun firstCell(site: Int): Int = firsts[site]

    fun siteOf(row: Int): Int {
        var low = 0
        var high = siteCount - 1
        while (low < high) {
            val middle = (low + high + 1) ushr 1
            if (firsts[middle] <= row) low = middle else high = middle - 1
        }
        return low
    }

    fun tech(row: Int): CellTech = TECHS[cells.tech.int(row)]
    fun area(row: Int): Int = cells.area.int(row)
    fun node(row: Int): Long = cells.node[row]
    fun cell(row: Int): Long = cells.cell[row]
    fun code(row: Int): Int = cells.code.int(row)
    fun channel(row: Int): Int = cells.channel.int(row)
    fun band(row: Int): String? = cells.bands[cells.band.int(row)]
    fun azimuth(row: Int): Int = cells.azimuth.int(row)
    fun cellName(row: Int): String = cells.names?.get(row).orEmpty()
    fun gnbBits(row: Int): Int = cells.gnbBits.int(row)

    /** The full cell identity as a modem reports it: CI, RNC × 65536 + C-Id, ECI, NCI; −1 if unknown. */
    fun id(row: Int): Long {
        val cell = cell(row)
        if (cell < 0) return -1
        val tech = tech(row)
        if (tech == CellTech.GSM) return cell
        val node = node(row)
        return when {
            node < 0 -> if (tech == CellTech.UMTS) cell else -1
            tech == CellTech.UMTS -> node * 65_536 + cell
            tech == CellTech.LTE -> node * 256 + cell
            else -> (node shl (36 - gnbBits(row))) or cell
        }
    }

    /**
     * Whether [site] has cells of the eNB or gNB that the cell [id] (an ECI or NCI) is of; how much of an NCI the gNB is
     * differs by network, so the rows say ([gnbBits]).
     */
    internal fun hasNode(site: Int, tech: CellTech, id: Long): Boolean {
        if (techs(site) and tech.bit == 0) return false
        return (firstCell(site) until firstCell(site + 1)).any { row -> tech(row) == tech && node(row) == id shr if (tech == CellTech.NR) 36 - gnbBits(row) else 8 }
    }

    /** Cells by [idKey]: those with a full identity, so a UMTS cell only with its RNC. */
    internal val byId: RowsByKey by lazy {
        RowsByKey(cellCount) { row -> if (tech(row) == CellTech.UMTS && node(row) < 0) NO_KEY else idKey(tech(row), id(row)) }
    }

    /** GSM and UMTS cells by [areaKey]: CI and C-Id are unique only within their LAC. */
    internal val byArea: RowsByKey by lazy {
        RowsByKey(cellCount) { row ->
            val tech = tech(row)
            if ((tech != CellTech.GSM && tech != CellTech.UMTS) || area(row) < 0 || cell(row) < 0) NO_KEY else areaKey(tech, area(row), cell(row))
        }
    }

    /** Cells by [radioKey]: those with a channel and a code. */
    internal val byRadio: RowsByKey by lazy {
        RowsByKey(cellCount) { row -> if (code(row) < 0 || channel(row) < 0) NO_KEY else radioKey(tech(row), channel(row), code(row)) }
    }

    /** Whether any cell has an azimuth. */
    val hasAzimuths: Boolean by lazy { (0 until cellCount).any { azimuth(it) >= 0 } }

    /** Sites by [placeKey]. */
    internal val byPlace: RowsByKey by lazy { RowsByKey(siteCount) { site -> placeKey(squareOf(lat(site)), squareOf(lon(site))) } }

    companion object {
        private val TECHS = CellTech.entries.toTypedArray()
        private val made = java.util.concurrent.atomic.AtomicInteger()

        internal const val NO_KEY = -1L

        /** A side of the squares sites are looked up by ([byPlace]), degrees: 5.6 km from south to north. */
        internal const val SQUARE = 0.05
        internal fun squareOf(degrees: Double): Int = floor(degrees / SQUARE).toInt()
        internal fun placeKey(row: Int, column: Int): Long = ((row + 10_000L) shl 20) or (column + 10_000L)

        // The two low bits are the technology. No identity is over 36 bits: what is far over is junk.
        internal fun idKey(tech: CellTech, id: Long): Long = if (id ushr 60 != 0L) NO_KEY else (id shl 2) or tech.ordinal.toLong()
        internal fun areaKey(tech: CellTech, area: Int, id: Long): Long = (((area.toLong() shl 16) or (id and 0xFFFF)) shl 2) or tech.ordinal.toLong()
        internal fun radioKey(tech: CellTech, channel: Int, code: Int): Long = (channel.toLong() shl 33) or (code.toLong() shl 2) or tech.ordinal.toLong()
    }
}

/**
 * A network of a file: its code, −1 if the file gives none, and the name the file has for it. Its [title] and [ownLook]
 * are [NetworkLooks]', looked up once, so that has to be loaded first.
 */
class SiteNetwork(val mcc: Int, val mnc: Int, val operator: String?) {
    private val named by lazy { NetworkLooks.ready?.of(mcc, mnc, operator) ?: NetworkLooks.Named(operator, SiteLook.UNKNOWN) }

    /** Its name, else its code ("262 / 99", "001 / 02"); null if the file says neither. */
    val title: String? get() = named.title ?: if (mcc < 0) null else if (mnc < 0) mcc.toString().padStart(3, '0') else "${mcc.toString().padStart(3, '0')} / ${mnc.toString().padStart(2, '0')}"

    /** One for all networks of a name: an operator's several codes, or its part of another file. */
    val key: String by lazy { NetworkLooks.plain(title.orEmpty()) }

    /** How its sites are drawn unless another look is chosen. */
    val ownLook: SiteLook get() = named.look
    val look: SiteLook get() = NetworkLooks.chosen.value[key] ?: ownLook
}

/**
 * Which sites stand on one mast: files often have its 4G and its 5G node as a site each. [of] has each site's mast, by
 * the number of the mast's first site, and [next] the site after it on the mast, −1 for none.
 */
internal class Masts private constructor(val of: IntArray, val next: IntArray) {
    companion object {
        /** How far from a mast's first site the others of its network may be, north or south and east or west. */
        private const val REACH_M = 30.0
        private const val STEP = REACH_M / 111_195

        fun of(lats: DoubleArray, lons: DoubleArray, networkOf: (Int) -> SiteNetwork): Masts {
            val of = IntArray(lats.size)
            val next = IntArray(lats.size) { -1 }
            val last = IntArray(lats.size)
            val kinds = HashMap<String, Int>()
            // A square of the ground is as wide as the reach, so it has one mast of a network at most.
            val squares = LongTable()
            for (site in of.indices) {
                val kind = kinds.getOrPut(networkOf(site).key) { kinds.size }.toLong()
                val lat = lats[site]
                val lon = lons[site]
                val row = floor(lat / STEP).toInt()
                var mast = -1
                var away = Double.MAX_VALUE
                for (atRow in row - 1..row + 1) {
                    val narrow = cos(Math.toRadians(atRow * STEP))
                    val column = floor(lon * narrow / STEP).toInt()
                    for (atColumn in column - 1..column + 1) {
                        val near = squares[square(kind, atRow, atColumn)]
                        if (near < 0) continue
                        val north = abs(lats[near] - lat)
                        val east = abs(lons[near] - lon) * narrow
                        if (north >= STEP || east >= STEP || north * north + east * east >= away) continue
                        mast = near
                        away = north * north + east * east
                    }
                }
                if (mast < 0) {
                    mast = site
                    squares[square(kind, row, floor(lon * cos(Math.toRadians(row * STEP)) / STEP).toInt())] = site
                } else next[last[mast]] = site
                of[site] = mast
                last[mast] = site
            }
            return Masts(of, next)
        }

        /** Rows are within ±2^19 of the equator, columns within ±2^20 of Greenwich. */
        private fun square(kind: Long, row: Int, column: Int): Long = (kind shl 41) or ((row + (1 shl 19)).toLong() shl 21) or (column + (1 shl 20)).toLong()
    }
}

/** The cells' columns of a [CellTable]: [bands] has null at 0, for no band; [names] is null if the file names no cell. */
internal class CellColumns(
    val tech: Numbers,
    val area: Numbers,
    val node: Numbers,
    val cell: Numbers,
    val code: Numbers,
    val channel: Numbers,
    val band: Numbers,
    val azimuth: Numbers,
    val gnbBits: Numbers,
    val bands: Array<String?>,
    val names: Array<String?>?,
)

/** The sites of a [CellTable] as views. */
internal class SiteList(private val table: CellTable) : AbstractList<FileSite>(), RandomAccess {
    override val size: Int get() = table.siteCount
    override fun get(index: Int): FileSite {
        if (index !in 0 until size) throw IndexOutOfBoundsException("$index of $size")
        return FileSite(table, index)
    }
}

/**
 * Collects a file's rows into a [CellTable]; [rows] is the most there can be. Cells make a site by the row's site name
 * within their network, else by position. A name reused over [SITE_SPREAD_M] away (two towns numbering sites alike)
 * makes a site per place. A site is at the centroid of its cells.
 */
internal class CellTableBuilder(private val rows: Int) {
    private val techs = Numbers(rows)
    private val areas = Numbers(rows)
    private val nodes = Numbers(rows)
    private val cells = Numbers(rows)
    private val codes = Numbers(rows)
    private val channels = Numbers(rows)
    private val bands = Numbers(rows)
    private val azimuths = Numbers(rows)
    private val gnbBits = Numbers(rows)
    private val accuracies = Numbers(rows)
    private var lats = DoubleArray(rows)
    private var lons = DoubleArray(rows)
    private var groupOf = IntArray(rows)
    private var cellNames: Array<String?>? = null

    /** Site names, by the ids [add] takes. */
    val siteNames = TextTable()
    private val bandNames = TextTable()

    /** Operators' names and sites' addresses and descriptions, by the ids [network] and [add] take. */
    val operatorNames = TextTable()
    val addresses = TextTable()
    val descriptions = TextTable()

    private val networks = LongTable()
    private val mccs = Ints()
    private val mncs = Ints()

    /** The name of a network without a code; −1 for one with a code, whose name is its rows' [NameVotes]. */
    private val operators = Ints()
    private val votes = ArrayList<NameVotes?>()
    private val places = LongTable()

    // Groups of cells, each to be a site, in order of appearance; those of one name are chained by [next].
    private val heads = LongTable()
    private val groupName = Ints()
    private val groupNetwork = Ints()
    private val groupAddress = Ints()
    private val groupDescription = Ints()
    private val firstRow = Ints()
    private val next = Ints()
    private val last = Ints()
    private val isHead = Ints()

    private val size: Int get() = techs.size

    /** The number [add] takes for a band; 0 is none. */
    fun band(chars: CharArray, from: Int, to: Int): Int = bandNames.idOf(chars, from, to) + 1
    fun band(name: String): Int = band(name.toCharArray(), 0, name.length)

    /**
     * The number [add] takes for a network: one for each code, or for each name where the row has no code ([mcc] −1).
     * [operator] is an id of [operatorNames], −1 if the row has none. A network with a code takes the name at least half
     * of its rows with one give, none where they disagree more: each site's own name in that column would name the whole
     * network.
     */
    fun network(mcc: Int, mnc: Int, operator: Int): Int {
        val byName = mcc < 0 && operator >= 0
        val key = if (!byName) (mcc.toLong() shl 32) or (mnc.toLong() and 0xFFFFFFFFL) else BY_PLACE or operator.toLong()
        val network = networks.idOf(key)
        if (network == mccs.size) {
            mccs.add(mcc)
            mncs.add(mnc)
            operators.add(if (byName) operator else -1)
            votes.add(null)
        }
        if (!byName && operator >= 0) (votes[network] ?: NameVotes().also { votes[network] = it }).add(operator)
        return network
    }

    /**
     * [site] is an id of [siteNames], [address] of [addresses] and [description] of [descriptions], −1 if the row has
     * none; [network] and [band] as the functions of those names give them. A site takes the first [address] and
     * [description] its rows have. [accuracy]: how far off the place may be, metres; 0 if it is the place.
     */
    fun add(
        site: Int, network: Int, lat: Double, lon: Double, tech: CellTech, area: Int, node: Long, cell: Long, code: Int, channel: Int,
        band: Int, azimuth: Int, gnbBits: Int, name: String?, address: Int = -1, description: Int = -1, accuracy: Int = 0,
    ) {
        val row = size
        lats[row] = lat
        lons[row] = lon
        val group = groupFor(row, site, network)
        groupOf[row] = group
        if (groupAddress[group] < 0) groupAddress[group] = address
        if (groupDescription[group] < 0) groupDescription[group] = description
        techs.add(tech.ordinal.toLong())
        areas.add(area.toLong())
        nodes.add(node)
        cells.add(cell)
        codes.add(code.toLong())
        channels.add(channel.toLong())
        bands.add(band.toLong())
        azimuths.add(azimuth.toLong())
        this.gnbBits.add(gnbBits.toLong())
        accuracies.add(accuracy.toLong())
        if (!name.isNullOrEmpty()) (cellNames ?: arrayOfNulls<String>(rows).also { cellNames = it })[row] = name
    }

    private fun groupFor(row: Int, site: Int, network: Int): Int {
        val key = if (site >= 0) BY_NAME or (network.toLong() shl 31) or site.toLong() else BY_PLACE or (network.toLong() shl 31) or placeOf(row).toLong()
        val head = heads[key]
        if (head < 0) return newGroup(row, site, network, head = true).also { heads[key] = it }
        var group = head
        var looked = 0
        while (group >= 0 && looked < MOST_PLACES) {
            if (near(firstRow[group], row)) return group
            group = next[group]
            looked++
        }
        // A name at so many places names nothing («n/a»): its further cells go by position, not through the whole chain.
        val crowded = looked == MOST_PLACES
        val placeKey = if (crowded) BY_BOTH or (head.toLong() shl 31) or placeOf(row).toLong() else 0L
        if (crowded) heads[placeKey].let { if (it >= 0) return it }
        return newGroup(row, site, network, head = false).also {
            next[last[head]] = it
            last[head] = it
            if (crowded) heads[placeKey] = it
        }
    }

    /** An id of the row's position, to about 10 m. */
    private fun placeOf(row: Int): Int = places.idOf((Math.round(lats[row] * 10_000) shl 32) or (Math.round(lons[row] * 10_000) and 0xFFFFFFFFL))

    private fun near(first: Int, row: Int): Boolean =
        (lats[first] == lats[row] && lons[first] == lons[row]) || Geo.distance(lats[first], lons[first], lats[row], lons[row]) <= SITE_SPREAD_M

    private fun newGroup(row: Int, site: Int, network: Int, head: Boolean): Int {
        val group = firstRow.size
        groupName.add(site)
        groupNetwork.add(network)
        groupAddress.add(-1)
        groupDescription.add(-1)
        firstRow.add(row)
        next.add(-1)
        last.add(group)
        isHead.add(if (head) 1 else 0)
        return group
    }

    /** Frees what it has collected as it goes: can be called once. */
    fun build(): CellTable {
        val count = size
        val groups = firstRow.size
        // Sites in order of appearance, a name's further places right after its first.
        val groupAt = IntArray(groups)
        val siteOf = IntArray(groups)
        var sites = 0
        for (head in 0 until groups) {
            if (isHead[head] == 0) continue
            var group = head
            while (group >= 0) {
                groupAt[sites] = group
                siteOf[group] = sites++
                group = next[group]
            }
        }
        val firsts = IntArray(sites + 1)
        for (row in 0 until count) firsts[siteOf[groupOf[row]] + 1]++
        for (site in 0 until sites) firsts[site + 1] += firsts[site]
        val order = IntArray(count)
        val filled = firsts.copyOf()
        for (row in 0 until count) order[filled[siteOf[groupOf[row]]]++] = row
        groupOf = NO_INTS
        for (site in 0 until sites) sort(order, firsts[site], firsts[site + 1])

        val networkIds = Numbers(sites)
        val siteLats = DoubleArray(sites)
        val siteLons = DoubleArray(sites)
        val siteAccuracies = Numbers(sites)
        val masks = ByteArray(sites)
        for (site in 0 until sites) {
            networkIds.add(groupNetwork[groupAt[site]].toLong())
            val from = firsts[site]
            val to = firsts[site + 1]
            var lat = 0.0
            var lon = 0.0
            var accuracy = 0
            var mask = 0
            for (at in from until to) {
                val row = order[at]
                lat += lats[row]
                lon += lons[row]
                accuracy = maxOf(accuracy, accuracies.int(row))
                mask = mask or (1 shl techs.int(row))
            }
            siteLats[site] = lat / (to - from)
            siteLons[site] = lon / (to - from)
            siteAccuracies.add(accuracy.toLong())
            masks[site] = mask.toByte()
        }
        lats = NO_DOUBLES
        lons = NO_DOUBLES
        val names = cellNames
        cellNames = null
        val columns = CellColumns(
            tech = techs.take(order), area = areas.take(order), node = nodes.take(order), cell = cells.take(order),
            code = codes.take(order), channel = channels.take(order), band = bands.take(order),
            azimuth = azimuths.take(order), gnbBits = gnbBits.take(order),
            bands = arrayOfNulls<String>(1) + bandNames.all(), names = names?.let { all -> Array(count) { all[order[it]] } },
        )
        val siteNames = Array(sites) { site ->
            val name = groupName[groupAt[site]]
            if (name >= 0) siteNames[name] else nameOf(columns, firsts[site], firsts[site + 1])
        }
        val siteAddresses = if (addresses.size == 0) null else Array(sites) { site -> groupAddress[groupAt[site]].let { if (it >= 0) addresses[it] else null } }
        val siteDescriptions = if (descriptions.size == 0) null else Array(sites) { site -> groupDescription[groupAt[site]].let { if (it >= 0) descriptions[it] else null } }
        val siteNetworks = List(mccs.size) { network ->
            val name = votes[network]?.winner() ?: operators[network]
            SiteNetwork(mccs[network], mncs[network], if (name >= 0) operatorNames[name] else null)
        }
        val masts = Masts.of(siteLats, siteLons) { siteNetworks[networkIds.int(it)] }
        return CellTable(siteNames, siteAddresses, siteDescriptions, networkIds, siteNetworks, siteLats, siteLons, siteAccuracies, masts, masks, firsts, columns)
    }

    /**
     * The names the rows of a network with a code give it, the first [KEPT] different ones counted: its name is the one
     * at least half of them give, the first of two such; none where they disagree more.
     */
    private class NameVotes {
        private val names = IntArray(KEPT) { -1 }
        private val counts = IntArray(KEPT)
        private var all = 0

        fun add(name: Int) {
            all++
            for (at in 0 until KEPT) {
                if (names[at] == name) {
                    counts[at]++
                    return
                }
                if (names[at] < 0) {
                    names[at] = name
                    counts[at] = 1
                    return
                }
            }
        }

        /** An id of [operatorNames]; −1 for none. */
        fun winner(): Int {
            var best = 0
            for (at in 1 until KEPT) if (counts[at] > counts[best]) best = at
            return if (names[best] >= 0 && counts[best] * 2 >= all) names[best] else -1
        }

        private companion object {
            const val KEPT = 4
        }
    }

    /** Orders a site's rows by technology, node and cell; equal ones stay in the file's order. */
    private fun sort(order: IntArray, from: Int, to: Int) {
        if (to - from > FEW) {
            val sorted = order.copyOfRange(from, to).sortedWith { a, b -> compare(a, b) }
            for (at in from until to) order[at] = sorted[at - from]
            return
        }
        for (at in from + 1 until to) {
            val row = order[at]
            var hole = at
            while (hole > from && compare(order[hole - 1], row) > 0) {
                order[hole] = order[hole - 1]
                hole--
            }
            order[hole] = row
        }
    }

    private fun compare(a: Int, b: Int): Int {
        techs[a].compareTo(techs[b]).let { if (it != 0) return it }
        nodes[a].compareTo(nodes[b]).let { if (it != 0) return it }
        return cells[a].compareTo(cells[b])
    }

    /** Name for a site the file does not name: its cells' name, else its eNB or gNB, else its first cell. */
    private fun nameOf(cells: CellColumns, from: Int, to: Int): String {
        val names = cells.names
        if (names != null) for (row in from until to) names[row]?.let { return it }
        for ((tech, title) in listOf(CellTech.LTE to "eNB", CellTech.NR to "gNB")) {
            for (row in from until to) if (cells.tech.int(row) == tech.ordinal && cells.node[row] >= 0) return "$title ${cells.node[row]}"
        }
        val title = CellTech.entries[cells.tech.int(from)].title
        return if (cells.cell[from] >= 0) "$title ${cells.cell[from]}" else title
    }

    companion object {
        /** Heap taken per row while a file is read, with its share of the sites' tables. */
        const val ROW_BYTES = 64L

        private const val SITE_SPREAD_M = 1_500.0

        /** Places of one name looked through before its cells go by position. */
        private const val MOST_PLACES = 64

        /** Sites up to this many cells are sorted in place. */
        private const val FEW = 64

        // The kinds of a group's key, over 31 bits of a network or group and 31 of a name or place.
        private const val BY_NAME = 0L
        private const val BY_PLACE = 1L shl 62
        private const val BY_BOTH = 2L shl 62
    }
}

private val NO_BYTES = ByteArray(0)
private val NO_SHORTS = ShortArray(0)
private val NO_INTS = IntArray(0)
private val NO_LONGS = LongArray(0)
private val NO_DOUBLES = DoubleArray(0)

/**
 * Whole numbers by row, added in order, up to [capacity]: in the narrowest array that holds them, in none while they are
 * all the same.
 */
internal class Numbers(private val capacity: Int) {
    private var width = 0
    private var same = 0L
    private var bytes = NO_BYTES
    private var shorts = NO_SHORTS
    private var ints = NO_INTS
    private var longs = NO_LONGS
    var size = 0
        private set

    operator fun get(row: Int): Long = when (width) {
        0 -> same
        1 -> bytes[row].toLong()
        2 -> shorts[row].toLong()
        4 -> ints[row].toLong()
        else -> longs[row]
    }

    fun int(row: Int): Int = get(row).toInt()

    fun add(value: Long) {
        if (size == 0) same = value
        if (width != 0 || value != same) {
            val needed = maxOf(widthOf(value), if (width == 0) widthOf(same) else width)
            if (needed != width) widen(needed)
            when (width) {
                1 -> bytes[size] = value.toByte()
                2 -> shorts[size] = value.toShort()
                4 -> ints[size] = value.toInt()
                else -> longs[size] = value
            }
        }
        size++
    }

    private fun widen(to: Int) {
        val wider = Numbers(capacity)
        wider.width = to
        when (to) {
            1 -> wider.bytes = ByteArray(capacity).also { for (row in 0 until size) it[row] = get(row).toByte() }
            2 -> wider.shorts = ShortArray(capacity).also { for (row in 0 until size) it[row] = get(row).toShort() }
            4 -> wider.ints = IntArray(capacity).also { for (row in 0 until size) it[row] = get(row).toInt() }
            else -> wider.longs = LongArray(capacity).also { for (row in 0 until size) it[row] = get(row) }
        }
        become(wider)
    }

    /** These numbers in [order], in arrays of just that size; this one is left empty, so both never fill the heap. */
    fun take(order: IntArray): Numbers {
        val out = Numbers(order.size)
        out.size = order.size
        out.same = same
        out.width = width
        when (width) {
            1 -> out.bytes = ByteArray(order.size) { bytes[order[it]] }
            2 -> out.shorts = ShortArray(order.size) { shorts[order[it]] }
            4 -> out.ints = IntArray(order.size) { ints[order[it]] }
            8 -> out.longs = LongArray(order.size) { longs[order[it]] }
        }
        size = 0
        become(Numbers(0))
        return out
    }

    private fun become(other: Numbers) {
        width = other.width
        bytes = other.bytes
        shorts = other.shorts
        ints = other.ints
        longs = other.longs
    }

    private fun widthOf(value: Long): Int = when (value) {
        in Byte.MIN_VALUE..Byte.MAX_VALUE -> 1
        in Short.MIN_VALUE..Short.MAX_VALUE -> 2
        in Int.MIN_VALUE..Int.MAX_VALUE -> 4
        else -> 8
    }
}

/**
 * Rows found by a key: [keyOf] gives a row's, [CellTable.NO_KEY] for none. Only the sorted rows are kept (4 bytes each),
 * their keys are read back from the columns. The order is of the keys' [mix], equal keys in row order.
 */
internal class RowsByKey(count: Int, private val keyOf: (Int) -> Long) {
    private val rows: IntArray

    init {
        // The mix's upper bits over the row, sorted as plain longs.
        val packed = LongArray(count)
        var size = 0
        for (row in 0 until count) {
            val key = keyOf(row)
            if (key != CellTable.NO_KEY) packed[size++] = mix(key) or row.toLong()
        }
        packed.sort(0, size)
        rows = IntArray(size) { (packed[it] and ROW_MASK).toInt() }
    }

    /** Calls [visit] with every row of [key]. */
    fun forEach(key: Long, visit: (Int) -> Unit) {
        val wanted = mix(key)
        var low = 0
        var high = rows.size
        while (low < high) {
            val middle = (low + high) ushr 1
            if (mix(keyOf(rows[middle])) < wanted) low = middle + 1 else high = middle
        }
        while (low < rows.size) {
            val found = keyOf(rows[low])
            if (found == key) visit(rows[low]) else if (mix(found) != wanted) return
            low++
        }
    }

    private fun mix(key: Long): Long {
        var bits = key * -0x61c8864680b583ebL
        bits = bits xor (bits ushr 32)
        return (bits * -0x4b47d0c5b8f1a6d7L) and ROW_MASK.inv()
    }

    companion object {
        private const val ROW_BITS = 24
        private const val ROW_MASK = (1L shl ROW_BITS) - 1

        /** Rows a file may have at most. */
        const val MOST_ROWS = 1 shl ROW_BITS
    }
}

/** Distinct texts by id, looked up by their characters: one already known is not made again. */
internal class TextTable {
    private var slots = IntArray(64)
    private var texts = arrayOfNulls<String>(32)
    var size = 0
        private set

    operator fun get(id: Int): String = texts[id]!!

    fun all(): Array<String?> = texts.copyOf(size)

    fun idOf(chars: CharArray, from: Int, to: Int): Int {
        // As String.hashCode, which the stored texts are compared by.
        var hash = 0
        for (at in from until to) hash = 31 * hash + chars[at].code
        var slot = slotOf(hash)
        while (slots[slot] != 0) {
            val text = texts[slots[slot] - 1]!!
            if (text.hashCode() == hash && isAt(text, chars, from, to)) return slots[slot] - 1
            slot = (slot + 1) and (slots.size - 1)
        }
        if (size == texts.size) {
            texts = texts.copyOf(size * 2)
            slots = IntArray(slots.size * 2)
            for (id in 0 until size) {
                var free = slotOf(texts[id].hashCode())
                while (slots[free] != 0) free = (free + 1) and (slots.size - 1)
                slots[free] = id + 1
            }
            slot = slotOf(hash)
            while (slots[slot] != 0) slot = (slot + 1) and (slots.size - 1)
        }
        texts[size] = String(chars, from, to - from)
        slots[slot] = size + 1
        return size++
    }

    private fun isAt(text: String, chars: CharArray, from: Int, to: Int): Boolean {
        if (text.length != to - from) return false
        for (at in text.indices) if (text[at] != chars[from + at]) return false
        return true
    }

    private fun slotOf(hash: Int): Int = (hash xor (hash ushr 15)) * -0x61c88647 ushr (32 - slots.size.countTrailingZeroBits())
}

/** Numbers from 0 up by long keys, without boxing. */
internal class LongTable {
    private var keys = LongArray(64)
    private var values = IntArray(64)
    private var size = 0

    /** The key's number, or −1. */
    operator fun get(key: Long): Int = values[slotOf(key)] - 1

    operator fun set(key: Long, value: Int) {
        if (size * 2 >= keys.size) grow()
        val slot = slotOf(key)
        if (values[slot] == 0) size++
        keys[slot] = key
        values[slot] = value + 1
    }

    /** The key's number, the next free one for a new key. For a table filled only this way. */
    fun idOf(key: Long): Int {
        val known = get(key)
        if (known >= 0) return known
        val id = size
        set(key, id)
        return id
    }

    private fun slotOf(key: Long): Int {
        val bits = key * -0x61c8864680b583ebL
        var slot = (bits ushr (64 - keys.size.countTrailingZeroBits())).toInt()
        while (values[slot] != 0 && keys[slot] != key) slot = (slot + 1) and (keys.size - 1)
        return slot
    }

    private fun grow() {
        val oldKeys = keys
        val oldValues = values
        keys = LongArray(oldKeys.size * 2)
        values = IntArray(oldValues.size * 2)
        for (at in oldKeys.indices) if (oldValues[at] != 0) {
            val slot = slotOf(oldKeys[at])
            keys[slot] = oldKeys[at]
            values[slot] = oldValues[at]
        }
    }
}

/** A growing list of ints. */
internal class Ints {
    private var values = IntArray(64)
    var size = 0
        private set

    operator fun get(at: Int): Int = values[at]

    operator fun set(at: Int, value: Int) {
        values[at] = value
    }

    fun add(value: Int) {
        if (size == values.size) values = values.copyOf(size * 2)
        values[size++] = value
    }
}
