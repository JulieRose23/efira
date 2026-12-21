package com.efira.app.core

import com.efira.app.modem.NciSplit
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.Charset

/**
 * Writes collected cells into a CSV cell file: a changed cell's PCI, channel and TAC into its row, a new cell as a row
 * after the first of its eNB or gNB, those of a site the file lacks at its end. Every other line stays as it is, byte for
 * byte, with the file's columns, their order, its separator, encoding and line ends.
 */
internal object CellFileMerge {
    /** Rows [changed] and [added]; [cells]: whose they are. */
    class Result(val changed: Int, val added: Int, val cells: Set<CellKey>)

    /**
     * [changes]: cells the file has, [news]: cells it lacks. [open] is called twice. [network]: the file's, if its rows name
     * none. [bandOf]: how the file writes the band of a channel. [progress] gets the share read, 0–1, and may throw to stop.
     */
    fun merge(
        open: () -> InputStream, out: OutputStream, network: CellFileParser.Network?, changes: Collection<CollectedCell>, news: Collection<CollectedCell>,
        bandOf: (CellTech, Int) -> String?, progress: (Float) -> Unit = {},
    ): Result {
        val survey = open().use { CellFileSurvey(it) }
        val charset = if (survey.utf8) Charsets.UTF_8 else Charset.forName("windows-1251")
        val byKey = changes.associateBy { it.key }
        val byNode = news.groupByTo(HashMap()) { it.nodeKey }
        val cells = changes + news
        val written = LinkedHashSet<CellKey>()
        var changed = 0
        var added = 0
        open().use { input ->
            var extra = emptyList<CellField>()
            val lines = RawLines(input)
            var layout: CellFileParser.CsvLayout? = null
            var row: Row? = null
            // A row of each network and technology that has news, for the rows of new sites to be like.
            val networks = news.mapTo(HashSet()) { it.key.network }
            val likes = HashMap<Pair<Int, CellTech>, Like>()
            var lastEnded = true
            var told = 0L
            while (lines.next()) {
                // Once a block, not a line.
                if (lines.read != told) {
                    told = lines.read
                    progress((told.toFloat() / survey.bytes).coerceAtMost(1f))
                }
                lastEnded = lines.ended
                if (!lines.isData()) {
                    lines.writeTo(out)
                    continue
                }
                if (layout == null) {
                    layout = CellFileParser.CsvLayout(lines.text(charset).removePrefix("﻿"), network)
                    row = Row(layout)
                    val named = layout.index
                    extra = listOfNotNull(
                        CellField.AREA.takeIf { it !in named && cells.any { cell -> cell.area >= 0 } },
                        CellField.CODE.takeIf { it !in named && cells.any { cell -> cell.code >= 0 } },
                        CellField.CHANNEL.takeIf { it !in named && cells.any { cell -> cell.channel >= 0 } },
                    )
                    if (extra.isEmpty()) lines.writeTo(out) else {
                        lines.writeText(out)
                        for (field in extra) out.write("${layout.separator}${field.name.lowercase()}".toByteArray(charset))
                        lines.writeEnd(out)
                    }
                    continue
                }
                row!!.read(lines, charset)
                row.key?.let { key -> if (key.network in networks) (key.network to key.tech).let { if (it !in likes) likes[it] = Like(lines.text(charset), row.cidIsCell) } }
                val here = byKey[row.key]
                val beside = row.node?.let(byNode::remove).orEmpty()
                if (here == null && beside.isEmpty() && extra.isEmpty()) {
                    lines.writeTo(out)
                    continue
                }
                val fields = rawFields(lines.text(charset), layout.separator)
                val line = Line(fields, layout, extra)
                if (here != null) {
                    line.change(here, row.channel, bandOf)
                    if (written.add(here.key)) changed++
                }
                out.write(line.text().toByteArray(charset))
                lines.writeEnd(out)
                for (cell in beside) {
                    // A last line without an end gets one before the next row.
                    if (!lines.ended) out.write(lines.usualEnd)
                    out.write(Line(rawFields(lines.text(charset), layout.separator), layout, extra).turnInto(cell, row, bandOf).toByteArray(charset))
                    lines.writeEnd(out)
                    if (written.add(cell.key)) added++
                }
            }
            val apart = byNode.values.flatten().sortedWith(compareBy({ it.key.network }, { it.site }, { it.tech }, { it.id }))
            for (cell in apart) {
                val named = layout ?: break
                // Of another technology it is like enough where the file says which each row is of.
                val like = likes[cell.key.network to cell.tech] ?: if (CellField.TECH in named.index) likes.entries.firstOrNull { it.key.first == cell.key.network }?.value else null
                if (!cell.exact || like == null) continue
                if (!lastEnded) out.write(lines.usualEnd)
                lastEnded = true
                out.write(Line(rawFields(like.text, named.separator), named, extra).turnIntoNew(cell, like.cidIsCell, bandOf).toByteArray(charset))
                out.write(lines.usualEnd)
                if (written.add(cell.key)) added++
            }
        }
        return Result(changed, added, written)
    }

    private class Like(val text: String, val cidIsCell: Boolean)

    /** What a row is of: [key] and [node] are null for a row that names no LTE or NR cell. */
    private class Row(private val layout: CellFileParser.CsvLayout) {
        private val fields = CellFileFields(layout.index.values.max() + 1)
        private val channelColumn = layout.columnOf(CellField.CHANNEL)
        private val cidColumn = layout.columnOf(CellField.CID)
        var key: CellKey? = null
            private set
        var node: NodeKey? = null
            private set
        private var cid = -1L
        var channel = -1
            private set

        /** Its `cid` is the cell within the eNB, not the whole identity. */
        val cidIsCell: Boolean get() = cid == layout.cell && CellField.NODE in layout.index

        fun read(lines: RawLines, charset: Charset) {
            key = null
            node = null
            val chars = lines.chars(charset)
            fields.cut(chars, lines.charCount, layout.separator, quotes = true)
            if (layout.read(fields) != null) return
            val tech = layout.tech!!
            if (tech != CellTech.LTE && tech != CellTech.NR || layout.node < 0 || layout.cell < 0 || layout.mcc < 0) return
            val network = layout.mcc * 1000 + layout.mnc
            val bits = if (tech == CellTech.NR) layout.gnbBits else 0
            node = NodeKey(network, tech, layout.node, bits, NodeParts.of(network, tech, layout.cell))
            key = CellKey(network, tech, (layout.node shl if (tech == CellTech.NR) 36 - bits else 8) or layout.cell)
            channel = fields.long(channelColumn).toInt()
            cid = fields.long(cidColumn)
        }
    }

    /** A row's fields as they are written, quotes and all; [extra] columns are added after the file's own. */
    private class Line(private val fields: MutableList<String>, private val layout: CellFileParser.CsvLayout, private val extra: List<CellField>) {
        init {
            if (extra.isNotEmpty()) while (fields.size < layout.headers.size + extra.size) fields += ""
        }

        private fun set(field: CellField, value: String) {
            val at = layout.index[field] ?: extra.indexOf(field).takeIf { it >= 0 }?.let { layout.headers.size + it } ?: return
            while (fields.size <= at) fields += ""
            fields[at] = if (fields[at].trimStart().startsWith('"')) "\"$value\"" else value
        }

        private fun radio(cell: CollectedCell, bandOf: (CellTech, Int) -> String?, carrier: Boolean) {
            if (cell.code >= 0) set(CellField.CODE, cell.code.toString())
            if (cell.area >= 0) set(CellField.AREA, cell.area.toString())
            if (!carrier) return
            set(CellField.CHANNEL, cell.channel.toString())
            set(CellField.BAND, (bandOf(cell.tech, cell.channel) ?: CellFileParser.bandOf(cell.tech, cell.channel)).orEmpty())
        }

        /** The same cell with its PCI and TAC of now, and its channel unless the file has another number of the same carrier. */
        fun change(cell: CollectedCell, channel: Int, bandOf: (CellTech, Int) -> String?) = radio(cell, bandOf, carrier = !CollectedCells.sameCarrier(cell.tech, channel, cell.channel))

        /** The row of another cell of the same eNB or gNB: what is the site's stays, what was the first cell's alone goes. */
        fun turnInto(cell: CollectedCell, row: Row, bandOf: (CellTech, Int) -> String?): String {
            val known = layout.index.values
            for (at in fields.indices) if (at < layout.headers.size && at !in known) fields[at] = ""
            set(CellField.AZIMUTH, "")
            set(CellField.NAME, "")
            set(CellField.CELL, cell.cell.toString())
            set(CellField.CID, (if (row.cidIsCell) cell.cell else cell.id).toString())
            radio(cell, bandOf, carrier = true)
            return text()
        }

        /** The row of a cell of a site the file lacks, in a row of the same network: of that the network alone stays. */
        fun turnIntoNew(cell: CollectedCell, cidIsCell: Boolean, bandOf: (CellTech, Int) -> String?): String {
            val kept = listOf(CellField.MCC, CellField.MNC, CellField.PLMN, CellField.OPERATOR).mapNotNull { layout.index[it] }
            val comma = layout.index[CellField.LAT]?.let(fields::getOrNull)?.contains(',') == true
            fun degrees(value: Double) = CollectedCell.degrees(value).let { if (comma) it.replace('.', ',') else it }
            for (at in fields.indices) if (at !in kept) fields[at] = if (fields[at].trimStart().startsWith('"')) "\"\"" else ""
            // Without the column for it a file's gNB is as long as usual.
            val bits = if (CellField.GNB_BITS in layout.index) cell.gnbBits else FileCell.DEFAULT_GNB_BITS
            val cellBits = if (cell.tech == CellTech.NR) NciSplit.NCI_BITS - bits else 8
            val number = cell.id and ((1L shl cellBits) - 1)
            set(CellField.TECH, cell.tech.title)
            set(CellField.SITE, cell.site)
            cell.address?.let { set(CellField.ADDRESS, it) }
            cell.description?.let { set(CellField.DESCRIPTION, it) }
            set(CellField.LAT, degrees(cell.lat))
            set(CellField.LON, degrees(cell.lon))
            set(CellField.NODE, (cell.id ushr cellBits).toString())
            set(CellField.CELL, number.toString())
            set(CellField.CID, (if (cidIsCell) number else cell.id).toString())
            if (cell.tech == CellTech.NR) set(CellField.GNB_BITS, bits.toString())
            radio(cell, bandOf, carrier = true)
            return text()
        }

        fun text(): String = fields.joinToString(layout.separator.toString())
    }

    /** [line] cut at its separators, the quotes left on. */
    private fun rawFields(line: String, separator: Char): MutableList<String> {
        val out = ArrayList<String>()
        var quoted = false
        var start = 0
        for (at in line.indices) {
            if (line[at] == '"') quoted = !quoted else if (line[at] == separator && !quoted) {
                out += line.substring(start, at)
                start = at + 1
            }
        }
        out += line.substring(start)
        return out
    }

    /** The lines of a file as they are, with their ends. */
    private class RawLines(private val input: InputStream) {
        private var bytes = ByteArray(512)
        private var length = 0

        /** The length with the end: LF, CR or both. */
        private var whole = 0
        private val block = ByteArray(1 shl 16)
        private var at = 0
        private var filled = 0
        private var decoded: String? = null
        var read = 0L
            private set

        /** The end of the first line that has one. */
        var usualEnd = byteArrayOf('\n'.code.toByte())
            private set
        private var endSeen = false
        val ended: Boolean get() = whole > length

        fun next(): Boolean {
            length = 0
            whole = 0
            decoded = null
            while (at < filled || fill()) {
                val from = at
                while (at < filled && block[at] != LF && block[at] != CR) at++
                put(from, at)
                if (at == filled) continue
                val first = block[at]
                put(at, ++at)
                if (first == CR && (at < filled || fill()) && block[at] == LF) {
                    put(at, ++at)
                    return end(2)
                }
                return end(1)
            }
            length = whole
            return whole > 0
        }

        private fun end(size: Int): Boolean {
            length = whole - size
            if (!endSeen) {
                endSeen = true
                usualEnd = bytes.copyOfRange(length, whole)
            }
            return true
        }

        private fun put(from: Int, to: Int) {
            val more = to - from
            if (whole + more > bytes.size) bytes = bytes.copyOf(maxOf(whole + more, bytes.size * 2))
            System.arraycopy(block, from, bytes, whole, more)
            whole += more
        }

        private fun fill(): Boolean {
            at = 0
            filled = input.read(block).coerceAtLeast(0)
            read += filled
            return filled > 0
        }

        /** Neither empty nor a comment. */
        fun isData(): Boolean {
            var from = if (length >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()) 3 else 0
            while (from < length && (bytes[from] == ' '.code.toByte() || bytes[from] == '\t'.code.toByte())) from++
            return from < length && bytes[from] != '#'.code.toByte()
        }

        fun text(charset: Charset): String = decoded ?: String(bytes, 0, length, charset).also { decoded = it }

        private var characters = CharArray(512)

        /** How many of [chars] are the line's. */
        var charCount = 0
            private set

        /** The line's characters, in one array for all lines: a file has a million, nearly all ASCII. */
        fun chars(charset: Charset): CharArray {
            if (characters.size < length) characters = CharArray(bytes.size)
            for (index in 0 until length) {
                if (bytes[index] < 0) return text(charset).toCharArray().also { charCount = it.size }
                characters[index] = bytes[index].toInt().toChar()
            }
            charCount = length
            return characters
        }

        fun writeTo(out: OutputStream) = out.write(bytes, 0, whole)
        fun writeText(out: OutputStream) = out.write(bytes, 0, length)
        fun writeEnd(out: OutputStream) = out.write(bytes, length, whole - length)

        private companion object {
            const val LF = '\n'.code.toByte()
            const val CR = '\r'.code.toByte()
        }
    }
}
