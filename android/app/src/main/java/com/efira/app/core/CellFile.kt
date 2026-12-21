package com.efira.app.core

import com.efira.app.modem.gsmBand
import com.efira.app.modem.qc.lteBandForEarfcn
import com.efira.app.modem.qc.nrBandLabelForArfcn
import com.efira.app.modem.qc.wcdmaBandForUarfcn
import java.io.IOException
import java.io.InputStream

/** A cell's radio technology in an imported cell file (docs/cell-file.md); [bit] is its flag in a technology mask. */
enum class CellTech(val title: String, val generation: String, val bit: Int) {
    GSM("GSM", "2G", 1),
    UMTS("UMTS", "3G", 2),
    LTE("LTE", "4G", 4),
    NR("NR", "5G", 8);

    companion object {
        const val ALL = 15

        /** 2G and 3G; a site with only these is drawn hollow. */
        const val LEGACY = 3

        fun parse(text: String): CellTech? = when (text.trim().uppercase().filter { it.isLetterOrDigit() || it == '+' }) {
            "GSM", "2G", "GERAN", "GPRS", "EDGE", "DCS", "GSM900", "GSM1800", "DCS1800", "EGSM" -> GSM
            "UMTS", "3G", "WCDMA", "UTRAN", "HSPA", "HSPA+", "HSDPA", "UMTS900", "UMTS2100" -> UMTS
            "LTE", "4G", "EUTRAN", "LTEA", "LTE+", "LTEFDD", "LTETDD", "TDLTE", "FDDLTE", "4G+" -> LTE
            "NR", "5G", "NR5G", "5GNR", "NRSA", "NRNSA", "5GSA", "5GNSA" -> NR
            else -> null
        }

        fun of(mask: Int): List<CellTech> = entries.filter { mask and it.bit != 0 }
    }
}

/**
 * A cell from the file: its identities. Numbers the file lacks are −1. [node] and [cell] are also derived from a full
 * identity (a CLF CID, a `cid` column). A view of its [table]'s row, equal to any other view of it.
 */
class FileCell internal constructor(private val table: CellTable, internal val siteIndex: Int, private val row: Int) {
    val tech: CellTech get() = table.tech(row)
    val mcc: Int get() = table.mcc(siteIndex)
    val mnc: Int get() = table.mnc(siteIndex)

    /** LAC (GSM, UMTS) or TAC (LTE, NR). */
    val area: Int get() = table.area(row)

    /** RNC (UMTS), eNB (LTE), gNB (NR); −1 for GSM. */
    val node: Long get() = table.node(row)

    /** CI (GSM), C-Id (UMTS), the cell within the eNB or gNB. */
    val cell: Long get() = table.cell(row)

    /** BSIC, PSC, PCI. */
    val code: Int get() = table.code(row)

    /** ARFCN, UARFCN, EARFCN, NR-ARFCN of the downlink. */
    val channel: Int get() = table.channel(row)
    val band: String? get() = table.band(row)
    val azimuth: Int get() = table.azimuth(row)
    val name: String get() = table.cellName(row)

    /** The full cell identity as a modem reports it: CI, RNC × 65536 + C-Id, ECI, NCI; −1 if unknown. */
    val id: Long get() = table.id(row)

    override fun equals(other: Any?): Boolean = other is FileCell && other.table === table && other.row == row
    override fun hashCode(): Int = row

    companion object {
        /** NR: how many of the NCI's 36 bits are the gNB ID, if the file does not say. */
        const val DEFAULT_GNB_BITS = 24
    }
}

/** A site from the file: its cells, positioned at their centroid. A view of its [table], equal to any other view of it. */
class FileSite internal constructor(internal val table: CellTable, private val at: Int) {
    val name: String get() = table.name(at)
    val mcc: Int get() = table.mcc(at)
    val mnc: Int get() = table.mnc(at)
    val lat: Double get() = table.lat(at)
    val lon: Double get() = table.lon(at)

    /** How far off the place may be, metres; 0 where it is the place. */
    val accuracyM: Int get() = table.accuracy(at)

    /** The place is worked out or a guess: off by more than a site is wide. */
    val approximate: Boolean get() = accuracyM >= ROUGH_M

    /** Technologies of its cells, as a mask of [CellTech.bit]. */
    val techs: Int get() = table.techs(at)

    private var views: List<FileCell>? = null
    val cells: List<FileCell>
        get() = views ?: (table.firstCell(at) until table.firstCell(at + 1)).map { FileCell(table, at, it) }.also { views = it }

    val address: String? get() = table.address(at)

    /** Whatever the file says of the site besides its address. */
    val description: String? get() = table.description(at)
    val network: SiteNetwork get() = table.network(at)
    val operator: Operator? get() = CellFiles.operatorOf(mcc, mnc)

    /** Only 2G and 3G: drawn hollow. */
    val legacy: Boolean get() = techs and CellTech.LEGACY.inv() == 0

    /** The same of all its mast's sites: the map has them as one mark. */
    val hollow: Boolean get() = table.mastTechs(at) and CellTech.LEGACY.inv() == 0

    /** Its number in the file's sites. */
    val index: Int get() = at

    /** The map has its mast, which is at [mast]'s place, as an approximate one. */
    val pale: Boolean get() = mast.approximate

    /** The site that stands for all of this one's mast ([Masts]), maybe itself: the map has them all at its place. */
    val mast: FileSite get() = table.mast(at).let { if (it == at) this else FileSite(table, it) }

    /** All the sites of this one's mast, [mast] first. */
    val onMast: List<FileSite> get() = generateSequence(table.mast(at)) { site -> table.nextOnMast(site).takeIf { it >= 0 } }.map { FileSite(table, it) }.toList()

    override fun equals(other: Any?): Boolean = other is FileSite && other.table === table && other.at == at
    override fun hashCode(): Int = at

    companion object {
        const val ROUGH_M = 30
    }
}

enum class CellFileFormat { CSV, CLF }

/** What a file column is read as (docs/cell-file.md). */
enum class CellField { TECH, MCC, MNC, PLMN, OPERATOR, SITE, ADDRESS, DESCRIPTION, LAT, LON, AREA, NODE, CELL, CID, CODE, CHANNEL, BAND, AZIMUTH, NAME, GNB_BITS, ACCURACY }

/** A file column, the field it maps to, and its first row's value. */
class ColumnUse(val field: CellField, val header: String, val sample: String)

/** Why a row was skipped. */
enum class SkipReason { NO_PLACE, NO_TECH }

/** How many of a file's sites are a [network]'s. */
class NetworkShare(val network: SiteNetwork, val sites: Int) {
    companion object {
        /** [shares], largest first, those of one name and look as one: an operator has several codes, and several files. */
        fun merge(shares: List<NetworkShare>): List<NetworkShare> = shares.groupBy { it.network.key to it.network.look }.values
            .map { same -> NetworkShare(same.first().network, same.sumOf { it.sites }) }.sortedByDescending { it.sites }
    }
}

/** Why a file was not read: its rows would not fit this phone's memory. */
class TooManyRows(val rows: Int) : IOException("$rows rows do not fit the memory")

/**
 * A parsed file: its sites, column mapping, required fields it lacks ([missing]: position or technology), and skipped
 * rows by reason.
 */
class CellFileData(
    val format: CellFileFormat,
    val separator: Char,
    val columns: List<ColumnUse>,
    val missing: List<CellField>,
    /** No network column (MCC/MNC, PLMN or operator): the whole file belongs to the network chosen for it. */
    val noNetwork: Boolean,
    val rows: Int,
    /** The sites and their cells by columns, for what goes through all of them. */
    val table: CellTable,
    val skipped: Map<SkipReason, Int>,
) {
    /** The same as views, made one by one when read. */
    val sites: List<FileSite> = SiteList(table)

    val cellCount: Int get() = table.cellCount

    // Counted here, with the file still being read off the main thread: a country has a million cells.
    private val perTech = IntArray(CellTech.entries.size).also { for (row in 0 until table.cellCount) it[table.tech(row).ordinal]++ }

    /** Cells by technology. */
    fun cellsOf(tech: CellTech): Int = perTech[tech.ordinal]

    /** Sites with only 2G and 3G cells. */
    val legacySites: Int = (0 until table.siteCount).count { table.techs(it) and CellTech.LEGACY.inv() == 0 }

    /** Its networks, each code by itself ([NetworkShare.merge]), largest first. */
    val networks: List<NetworkShare> = IntArray(table.networks.size).also { counts -> for (site in 0 until table.siteCount) counts[table.networkId(site)]++ }
        .mapIndexed { id, sites -> NetworkShare(table.networks[id], sites) }.sortedByDescending { it.sites }

    /** Where the sites are, but for the few far from all the others (a mistyped position); null without sites. */
    val extent: Extent? = Extent.of(table)

    /** How many sites the [network] (MCC × 1000 + MNC) has in it. */
    fun sitesOf(network: Int): Int = networks.sumOf { if (it.network.mcc * 1000 + it.network.mnc == network) it.sites else 0 }

    /** The same site as [site], of this file as it was before or of another: the one with a cell of it; null if none has. */
    fun siteAs(site: FileSite): FileSite? {
        for (cell in site.cells) {
            var found = -1
            if (cell.id >= 0) table.byId.forEach(CellTable.idKey(cell.tech, cell.id)) { row ->
                table.siteOf(row).let { if (table.mcc(it) == site.mcc && table.mnc(it) == site.mnc) found = it }
            }
            if (found >= 0) return FileSite(table, found)
        }
        return null
    }
}

/** A rectangle on the map, in degrees. */
class Extent(val south: Double, val west: Double, val north: Double, val east: Double) {
    internal companion object {
        /** Left out: what is further from the middle 99 % of the sites than half their span. */
        fun of(table: CellTable): Extent? {
            if (table.siteCount == 0) return null
            val (south, north) = range(DoubleArray(table.siteCount) { table.lat(it) })
            val (west, east) = range(DoubleArray(table.siteCount) { table.lon(it) })
            return Extent(south, west, north, east)
        }

        private fun range(values: DoubleArray): Pair<Double, Double> {
            values.sort()
            val cut = values.size / 200
            val low = values[cut]
            val high = values[values.size - 1 - cut]
            val far = (high - low) / 2
            return values.first { it >= low - far } to values.last { it <= high + far }
        }
    }
}

/** Reads a cell file: the app's CSV (docs/cell-file.md) or a CLF. */
object CellFileParser {
    /** The network for rows that give none (no MCC/MNC, PLMN or operator column). */
    class Network(val mcc: Int, val mnc: Int)

    fun parse(bytes: ByteArray, network: Network? = null): CellFileData = parse({ bytes.inputStream() }, network)

    fun parse(text: String, network: Network? = null): CellFileData = parse(text.toByteArray(), network)

    /**
     * Reads a file of any size line by line. [open] is called twice: to learn the encoding and count the lines, then to
     * read them. [progress] gets the share read, 0–1, and may throw to stop. Throws [TooManyRows].
     */
    fun parse(open: () -> InputStream, network: Network? = null, progress: (Float) -> Unit = {}): CellFileData {
        val survey = open().use { CellFileSurvey(it) }
        return try {
            open().use { input ->
                val lines = CellFileLines(input, survey, progress)
                if (!lines.next()) return CellFileData(CellFileFormat.CSV, ';', emptyList(), listOf(CellField.LAT, CellField.LON), true, 0, CellTableBuilder(0).build(), emptyMap())
                val first = lines.text()
                if (isClf(first)) parseClf(lines, first, survey.lines, network) else parseCsv(lines, first, survey.lines, network)
            }
        } catch (_: OutOfMemoryError) {
            throw TooManyRows(survey.lines)
        }
    }

    /** A table for at most [rows]; throws [TooManyRows] if they would not leave the rest of the app [SPARE_HEAP]. */
    private fun tableFor(rows: Int): CellTableBuilder {
        if (rows > RowsByKey.MOST_ROWS || !fits(rows)) throw TooManyRows(rows)
        return CellTableBuilder(rows)
    }

    private fun fits(rows: Int): Boolean {
        val needed = rows * CellTableBuilder.ROW_BYTES + SPARE_HEAP
        val heap = Runtime.getRuntime()
        fun free() = heap.maxMemory() - heap.totalMemory() + heap.freeMemory()
        if (free() >= needed) return true
        // Garbage counts as taken until it is collected.
        heap.gc()
        return free() >= needed
    }

    private const val SPARE_HEAP = 32L shl 20

    /** Metres; what is over is junk. */
    private const val MOST_ACCURACY = 100_000.0

    // ── CSV ─────────────────────────────────────────────────────────────

    private val ALIASES: Map<String, CellField> = buildMap {
        fun add(field: CellField, vararg names: String) = names.forEach { put(it, field) }
        add(CellField.TECH, "tech", "rat", "technology", "system", "radio", "standard", "технологія", "технология", "стандарт")
        add(CellField.MCC, "mcc")
        add(CellField.MNC, "mnc")
        add(CellField.PLMN, "plmn", "mccmnc", "hni", "plmnid")
        add(CellField.OPERATOR, "operator", "carrier", "provider", "оператор")
        add(CellField.SITE, "site", "sitename", "siteid", "sitecode", "bts", "btsname", "nodeb", "nodebname", "station", "stationname", "сайт", "станція", "станция", "бс")
        add(CellField.ADDRESS, "address", "addr", "siteaddress", "street", "adresse", "адреса", "адрес")
        add(CellField.DESCRIPTION, "description", "desc", "comment", "comments", "note", "notes", "опис", "описание", "коментар", "комментарий", "примітка", "примечание")
        add(CellField.LAT, "lat", "latitude", "y", "широта")
        add(CellField.LON, "lon", "lng", "long", "longitude", "x", "довгота", "долгота")
        add(CellField.AREA, "area", "lac", "tac", "lactac", "taclac", "lacortac", "la", "ta")
        add(CellField.NODE, "node", "nodeid", "rnc", "rncid", "enb", "enbid", "enodeb", "enodebid", "gnb", "gnbid", "gnodeb", "gnodebid")
        add(CellField.CELL, "cell", "cellid", "ci", "lcid", "localcellid", "lci")
        add(CellField.CID, "cid", "eci", "nci", "ucid", "uccid", "longcid", "longcellid", "fullcellid", "ecgi", "ncgi")
        add(CellField.CODE, "code", "pci", "psc", "bsic", "sc", "scramblingcode", "pcipscbsic", "bsicpscpci", "pscpci", "pcipsc")
        add(CellField.CHANNEL, "channel", "arfcn", "uarfcn", "earfcn", "nrarfcn", "dlarfcn", "dlearfcn", "dluarfcn", "earfcndl", "uarfcndl", "bcch", "ssbarfcn", "nrarfcndl")
        add(CellField.BAND, "band", "freqband", "діапазон", "диапазон")
        add(CellField.AZIMUTH, "azimuth", "az", "azi", "dir", "direction", "bearing", "азимут")
        add(CellField.NAME, "name", "cellname", "label", "назва", "название")
        add(CellField.GNB_BITS, "gnbbits", "gnblength", "gnbidlength")
        add(CellField.ACCURACY, "accuracy", "accuracym")
    }

    /** Headers that say which technology a file without a `tech` column is. */
    private val TECH_HINTS: Map<String, CellTech> = buildMap {
        listOf("earfcn", "dlearfcn", "earfcndl", "enb", "enbid", "enodeb", "enodebid", "eci", "ecgi").forEach { put(it, CellTech.LTE) }
        listOf("uarfcn", "dluarfcn", "uarfcndl", "psc", "rnc", "rncid", "sc", "scramblingcode", "ucid").forEach { put(it, CellTech.UMTS) }
        listOf("bsic", "bcch").forEach { put(it, CellTech.GSM) }
        listOf("nrarfcn", "nrarfcndl", "ssbarfcn", "gnb", "gnbid", "gnodeb", "gnodebid", "nci", "ncgi").forEach { put(it, CellTech.NR) }
    }

    private fun normalize(header: String): String = header.trim().lowercase().filter { it.isLetterOrDigit() }

    /**
     * How a CSV's rows are read: its separator and columns, by its [header]. [read] puts a row's technology, place, network
     * and identity into the properties after it.
     */
    internal class CsvLayout(header: String, private val network: Network?) {
        val separator = listOf(';', '\t', ',').maxBy { sep -> splitRow(header, sep).size }
        val headers = splitRow(header, separator)

        /** The column of each field the file has. */
        val index = LinkedHashMap<CellField, Int>().also { index ->
            headers.forEachIndexed { at, name -> ALIASES[normalize(name)]?.let { field -> index.putIfAbsent(field, at) } }
        }
        private val fileTech = if (CellField.TECH !in index) headers.mapNotNull { TECH_HINTS[normalize(it)] }.distinct().singleOrNull() else null
        val noNetwork = listOf(CellField.MCC, CellField.PLMN, CellField.OPERATOR).none { it in index }
        val missing = buildList {
            if (CellField.LAT !in index) add(CellField.LAT)
            if (CellField.LON !in index) add(CellField.LON)
            if (CellField.TECH !in index && fileTech == null) add(CellField.TECH)
        }

        fun columnOf(field: CellField) = index[field] ?: -1
        private val techColumn = columnOf(CellField.TECH)
        private val latColumn = columnOf(CellField.LAT)
        private val lonColumn = columnOf(CellField.LON)
        private val mccColumn = columnOf(CellField.MCC)
        private val mncColumn = columnOf(CellField.MNC)
        private val plmnColumn = columnOf(CellField.PLMN)
        private val operatorColumn = columnOf(CellField.OPERATOR)
        private val bitsColumn = columnOf(CellField.GNB_BITS)
        private val nodeColumn = columnOf(CellField.NODE)
        private val cellColumn = columnOf(CellField.CELL)
        private val cidColumn = columnOf(CellField.CID)

        val decimalComma = separator != ','
        private val techs = Known(CellTech::parse)
        private val plmns = Known { text -> text.filter { it.isDigit() }.takeIf { it.length in 5..6 }?.let { Network(it.take(3).toInt(), it.drop(3).toInt()) } }
        private val ukrainian = Known { text -> CellFiles.operatorNamed(text)?.let(CellFiles::networkOf) }

        var tech: CellTech? = null
            private set
        var lat = 0.0
            private set
        var lon = 0.0
            private set
        var mcc = -1
            private set
        var mnc = -1
            private set
        var gnbBits = 0
            private set
        var node = -1L
            private set
        var cell = -1L
            private set

        /** For [fields] of a row just cut; why it is of no use, or null. */
        fun read(fields: CellFileFields): SkipReason? {
            val tech = (if (fields.find(techColumn)) techs.of(fields) else null) ?: fileTech
            this.tech = tech
            lat = fields.double(latColumn, decimalComma)
            lon = fields.double(lonColumn, decimalComma)
            if (tech == null) return SkipReason.NO_TECH
            if (!placeIsReal(lat, lon)) return SkipReason.NO_PLACE
            mcc = fields.long(mccColumn).toInt()
            mnc = fields.long(mncColumn).toInt()
            if (mcc < 0) {
                // A name alone is a code only in Ukraine: Vodafone and MTS are other networks elsewhere.
                val named = (if (fields.find(plmnColumn)) plmns.of(fields) else null) ?: (if (inUkraine(lat, lon) && fields.find(operatorColumn)) ukrainian.of(fields) else null) ?: network
                if (named != null) {
                    mcc = named.mcc
                    mnc = named.mnc
                }
            }
            gnbBits = fields.long(bitsColumn).toInt().let { if (it in 22..32) it else FileCell.DEFAULT_GNB_BITS }
            node = fields.long(nodeColumn)
            cell = fields.long(cellColumn)
            val whole = fields.long(cidColumn)
            if (whole >= 0 && (cell < 0 || (node < 0 && tech != CellTech.GSM))) {
                when (tech) {
                    CellTech.GSM -> cell = whole
                    CellTech.UMTS -> if (whole >= 65_536) {
                        node = whole / 65_536
                        cell = whole % 65_536
                    } else {
                        cell = whole
                    }
                    CellTech.LTE -> if (node >= 0 && whole < 256) cell = whole else {
                        node = whole / 256
                        cell = whole % 256
                    }
                    CellTech.NR -> {
                        node = whole shr (36 - gnbBits)
                        cell = whole and ((1L shl (36 - gnbBits)) - 1)
                    }
                }
            }
            return null
        }
    }

    private fun parseCsv(lines: CellFileLines, header: String, most: Int, network: Network?): CellFileData {
        val layout = CsvLayout(header, network)
        val separator = layout.separator
        val index = layout.index
        var more = lines.next()
        val sample = if (more) splitRow(lines.text(), separator) else emptyList()
        val columns = index.map { (field, at) -> ColumnUse(field, layout.headers[at].trim(), sample.getOrNull(at)?.trim().orEmpty()) }
        var rows = 0
        if (layout.missing.isNotEmpty()) {
            while (more) {
                rows++
                more = lines.next()
            }
            return CellFileData(CellFileFormat.CSV, separator, columns, layout.missing, layout.noNetwork, rows, CellTableBuilder(0).build(), emptyMap())
        }

        val operatorColumn = layout.columnOf(CellField.OPERATOR)
        val channelColumn = layout.columnOf(CellField.CHANNEL)
        val azimuthColumn = layout.columnOf(CellField.AZIMUTH)
        val areaColumn = layout.columnOf(CellField.AREA)
        val codeColumn = layout.columnOf(CellField.CODE)
        val bandColumn = layout.columnOf(CellField.BAND)
        val siteColumn = layout.columnOf(CellField.SITE)
        val nameColumn = layout.columnOf(CellField.NAME)
        val addressColumn = layout.columnOf(CellField.ADDRESS)
        val descriptionColumn = layout.columnOf(CellField.DESCRIPTION)
        val accuracyColumn = layout.columnOf(CellField.ACCURACY)

        val table = tableFor(most)
        val bands = ChannelBands(table)
        val skipped = HashMap<SkipReason, Int>()
        val fields = CellFileFields(index.values.max() + 1)
        while (more) {
            fields.cut(lines.chars, lines.length, separator, quotes = true)
            rows++
            val skip = layout.read(fields)
            if (skip != null) skipped.merge(skip, 1, Int::plus) else {
                val tech = layout.tech!!
                val channel = fields.long(channelColumn).toInt()
                table.add(
                    tech = tech, lat = layout.lat, lon = layout.lon,
                    network = table.network(layout.mcc, layout.mnc, if (fields.find(operatorColumn)) table.operatorNames.idOf(fields.chars, fields.from, fields.to) else -1),
                    area = fields.long(areaColumn).toInt(), node = layout.node, cell = layout.cell,
                    code = fields.long(codeColumn).toInt(), channel = channel,
                    band = if (fields.find(bandColumn)) table.band(fields.chars, fields.from, fields.to) else bands.of(tech, channel),
                    azimuth = azimuthOf(fields.double(azimuthColumn, layout.decimalComma)), gnbBits = layout.gnbBits,
                    name = fields.text(nameColumn),
                    address = if (fields.find(addressColumn)) table.addresses.idOf(fields.chars, fields.from, fields.to) else -1,
                    description = if (fields.find(descriptionColumn)) table.descriptions.idOf(fields.chars, fields.from, fields.to) else -1,
                    accuracy = fields.double(accuracyColumn, layout.decimalComma).let { if (it > 0) it.coerceAtMost(MOST_ACCURACY).toInt() else 0 },
                    site = if (fields.find(siteColumn)) table.siteNames.idOf(fields.chars, fields.from, fields.to) else -1,
                )
            }
            more = lines.next()
        }
        return CellFileData(CellFileFormat.CSV, separator, columns, emptyList(), layout.noNetwork, rows, table.build(), skipped)
    }

    /** A rectangle around the country. */
    private fun inUkraine(lat: Double, lon: Double): Boolean = lat in 44.0..52.6 && lon in 22.0..40.4

    /** Whole degrees from 0 to 359; −1 for none and for what is no direction (exports write 999 for an unknown one). */
    private fun azimuthOf(degrees: Double): Int = if (degrees in -360.0..360.0) ((degrees.toInt() % 360) + 360) % 360 else -1

    /** Splits a row at [separator]; a double-quoted field may contain it, and "" is an escaped quote. */
    internal fun splitRow(line: String, separator: Char): List<String> {
        if ('"' !in line) return line.split(separator)
        val out = ArrayList<String>()
        val field = StringBuilder()
        var quoted = false
        var at = 0
        while (at < line.length) {
            val char = line[at]
            when {
                quoted && char == '"' && line.getOrNull(at + 1) == '"' -> {
                    field.append('"')
                    at++
                }
                char == '"' -> quoted = !quoted
                !quoted && char == separator -> {
                    out += field.toString()
                    field.clear()
                }
                else -> field.append(char)
            }
            at++
        }
        out += field.toString()
        return out
    }

    /** False for NaN too. */
    private fun placeIsReal(lat: Double, lon: Double): Boolean = lat in -90.0..90.0 && lon in -180.0..180.0 && !(lat == 0.0 && lon == 0.0)

    // ── CLF ─────────────────────────────────────────────────────────────

    /** `25501;CID;LAC;RNC;lat;lon;…`: no header, PLMN first. */
    private fun isClf(line: String): Boolean {
        val parts = line.split(';')
        return parts.size >= 8 && parts[0].trim().length in 5..6 && parts[0].trim().all { it.isDigit() } && parts[1].trim().all { it.isDigit() }
    }

    private fun parseClf(lines: CellFileLines, first: String, most: Int, network: Network?): CellFileData {
        val table = tableFor(most)
        val plmns = Known { text -> Network(text.take(3).toIntOrNull() ?: network?.mcc ?: -1, text.drop(3).toIntOrNull() ?: network?.mnc ?: -1) }
        val labels = Known { text -> clfTech(text)?.let { (tech, band) -> tech to (band?.let(table::band) ?: 0) } }
        val skipped = HashMap<SkipReason, Int>()
        val fields = CellFileFields(8)
        var rows = 0
        do {
            rows++
            fields.cut(lines.chars, lines.length, ';', quotes = false)
            val lat = fields.double(4, comma = false)
            val lon = fields.double(5, comma = false)
            if (fields.count < 8 || !fields.find(1) || !placeIsReal(lat, lon)) {
                skipped.merge(SkipReason.NO_PLACE, 1, Int::plus)
                continue
            }
            val cid = fields.long(1)
            val area = fields.long(2).toInt()
            val rnc = fields.long(3)
            val plmn = if (fields.find(0)) plmns.of(fields) else network
            // «SITE_0001_L21, AZ: 120»: the site, the technology and band, the azimuth.
            fields.find(7)
            val azimuth = clfAzimuth(fields.chars, fields.from, fields.to)
            var comma = fields.from
            while (comma < fields.to && fields.chars[comma] != ',') comma++
            fields.narrow(fields.from, comma)
            val head = fields.from
            val headEnd = fields.to
            var mark = headEnd - 1
            while (mark >= head && fields.chars[mark] != '_') mark--
            val labelled = if (mark >= head && fields.narrow(mark + 1, headEnd)) labels.of(fields) else null
            val tech = labelled?.first ?: when {
                rnc > 0 -> CellTech.UMTS
                cid >= 65_536 -> CellTech.LTE
                else -> CellTech.GSM
            }
            val siteEnd = if (labelled != null) mark else headEnd
            val site = if (siteEnd > head) table.siteNames.idOf(fields.chars, head, siteEnd) else -1
            var node = -1L
            var cell = cid
            if (cid >= 0) when (tech) {
                CellTech.LTE -> {
                    node = cid / 256
                    cell = cid % 256
                }
                CellTech.NR -> {
                    node = cid shr (36 - FileCell.DEFAULT_GNB_BITS)
                    cell = cid and ((1L shl (36 - FileCell.DEFAULT_GNB_BITS)) - 1)
                }
                CellTech.UMTS -> if (rnc > 0) node = rnc
                CellTech.GSM -> Unit
            }
            table.add(
                tech = tech, network = table.network(plmn?.mcc ?: -1, plmn?.mnc ?: -1, operator = -1), lat = lat, lon = lon, area = area, node = node, cell = cell,
                code = -1, channel = -1, band = labelled?.second ?: 0, azimuth = azimuth, gnbBits = FileCell.DEFAULT_GNB_BITS,
                // The label is only site and band, both stored already; keeping a full plan's labels wastes memory.
                name = if (labelled != null || site < 0) null else table.siteNames[site], site = site,
            )
        } while (lines.next())
        val sample = first.split(';')
        val columns = listOf(
            CellField.PLMN to 0, CellField.CID to 1, CellField.AREA to 2, CellField.NODE to 3, CellField.LAT to 4, CellField.LON to 5, CellField.NAME to 7,
        ).map { (field, at) -> ColumnUse(field, "${at + 1}", sample.getOrNull(at).orEmpty()) }
        return CellFileData(CellFileFormat.CLF, ';', columns, emptyList(), false, rows, table.build(), skipped)
    }

    /** The degrees after the first «AZ:» with a number, −1 if there is none. */
    private fun clfAzimuth(chars: CharArray, from: Int, to: Int): Int {
        for (at in from until to - 3) {
            if (chars[at + 2] != ':' || (chars[at] != 'A' && chars[at] != 'a') || (chars[at + 1] != 'Z' && chars[at + 1] != 'z')) continue
            var digit = at + 3
            while (digit < to && chars[digit].isWhitespace()) digit++
            val start = digit
            var degrees = 0
            while (digit < to && digit - start < 9 && chars[digit] in '0'..'9') degrees = degrees * 10 + (chars[digit++] - '0')
            if (digit > start) return azimuthOf(degrees.toDouble())
        }
        return -1
    }

    /**
     * A CLF label's technology suffix and the band it implies: `G` GSM 900, `D` DCS 1800, `U` UMTS, `L18`, `L21`… LTE,
     * `N78`. `D` is GSM 1800, not UMTS 900 (31 059 such rows in Vodafone's plan).
     */
    private fun clfTech(token: String): Pair<CellTech, String?>? {
        val upper = token.uppercase()
        return when {
            upper == "G" || upper == "GSM" -> CellTech.GSM to "GSM 900"
            upper == "D" || upper == "DCS" -> CellTech.GSM to "DCS 1800"
            upper == "U" || upper == "UMTS" -> CellTech.UMTS to "B1"
            upper.length == 3 && upper[0] == 'L' && upper.drop(1).all { it.isDigit() } -> CellTech.LTE to LTE_LABELS[upper.drop(1)]
            upper.length in 2..4 && upper[0] == 'N' && upper.drop(1).all { it.isDigit() } -> CellTech.NR to "n${upper.drop(1).trimStart('0')}"
            else -> null
        }
    }

    /** CLF labels by frequency: L18 is 1800 MHz, B3. */
    private val LTE_LABELS = mapOf("08" to "B20", "09" to "B8", "18" to "B3", "21" to "B1", "23" to "B40", "26" to "B7", "38" to "B38", "07" to "B28")

    // ── Bands ───────────────────────────────────────────────────────────

    /** Band numbers for a table by technology and channel, each looked up once. */
    private class ChannelBands(private val table: CellTableBuilder) {
        private val known = LongTable()

        fun of(tech: CellTech, channel: Int): Int {
            if (channel < 0) return 0
            val key = (channel.toLong() shl 2) or tech.ordinal.toLong()
            val band = known[key]
            return if (band >= 0) band else (bandOf(tech, channel)?.let(table::band) ?: 0).also { known[key] = it }
        }
    }

    /** The band of a channel, named as in the modem code. */
    internal fun bandOf(tech: CellTech, channel: Int): String? {
        if (channel < 0) return null
        return when (tech) {
            CellTech.GSM -> gsmBand(channel, "255")
            CellTech.UMTS -> wcdmaBandForUarfcn(channel)?.let { "B$it" }
            CellTech.LTE -> lteBandForEarfcn(channel)?.let { "B$it" }
            CellTech.NR -> nrBandLabelForArfcn(channel.toLong())
        }
    }
}
