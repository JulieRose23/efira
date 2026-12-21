package com.efira.app.core

import com.efira.app.modem.Geo
import com.efira.app.modem.LatLon
import java.util.PriorityQueue

/** A site from the imported cell files that matched a search: its file, its index there, and the matching cells. */
class FileFound(
    val entry: CellFiles.Entry,
    val index: Int,
    val site: FileSite,
    /** The cells that match the query; empty when the site's own name matches. */
    val cells: List<FileCell>,
    /** True when every one of [cells] matched by its node number (eNB, gNB, RNC). */
    val byNode: Boolean,
    /** Distance from the search origin; null while the phone's position is unknown. */
    val distanceM: Double?,
)

/** A search result: the best matches and the total number of matching sites. */
class FileSearchResult(val found: List<FileFound>, val total: Int) {
    companion object {
        val NONE = FileSearchResult(emptyList(), 0)
    }
}

/**
 * Searches sites of the enabled cell files. The query is split into words and a site must match all of them: in its
 * name, its address or description (a number there only whole) or the beginning of its operator's name, or the remaining
 * words in one of its cells. A cell matches by name (substring), band or technology, node or
 * full identity (prefix: "113931", "201134/13"), PCI/PSC/BSIC, channel, LAC/TAC or CI (whole numbers). "PCI 51",
 * "eNB 113931", "TAC 26768" restrict the number to that field, in the technologies that use the term. Closer matches
 * rank first (exact, then prefix, then substring), then nearer ones. An empty query lists the nearest sites.
 */
object CellFileSearch {
    /** Most sites listed; the rest are only counted. */
    const val SHOWN = 60

    /**
     * Matches [query] against enabled files and sites with any of [techs], but for the networks [hidden] (by their keys);
     * distances are measured from [from]. Call off the main thread: a country has a million cells. Returns early once
     * [alive] turns false.
     */
    fun find(
        files: List<CellFiles.Entry>, techs: Int, query: String, from: LatLon?, hidden: Set<String> = emptySet(), shown: Int = SHOWN, alive: () -> Boolean = { true },
    ): FileSearchResult {
        val asked = Query(query)
        // The best so far, the worst of them first; the rest are only counted.
        val best = PriorityQueue(shown + 1, CLOSEST.reversed())
        var total = 0
        files.forEachIndexed { file, entry ->
            if (!entry.enabled) return@forEachIndexed
            val table = entry.data?.table ?: return@forEachIndexed
            val left = BooleanArray(table.networks.size) { table.networks[it].key in hidden }
            for (site in 0 until table.siteCount) {
                if (site and 1023 == 0 && !alive()) return FileSearchResult.NONE
                if (table.techs(site) and techs == 0 || left[table.networkId(site)]) continue
                val rank = match(table, site, asked)
                if (rank < 0) continue
                total++
                val away = if (from == null) 0.0 else Geo.distance(from.lat, from.lon, table.lat(site), table.lon(site))
                if (best.size == shown) {
                    val worst = best.peek() ?: continue
                    if (rank > worst.rank || rank == worst.rank && (away > worst.away || away == worst.away && table.name(site) >= worst.name)) continue
                    best.poll()
                }
                best += Hit(entry, file, table, site, rank, away)
            }
        }
        return FileSearchResult(best.sortedWith(CLOSEST).map { it.found(asked, from != null) }, total)
    }

    private class Hit(val entry: CellFiles.Entry, val file: Int, val table: CellTable, val site: Int, val rank: Int, val away: Double) {
        val name: String get() = table.name(site)

        fun found(asked: Query, measured: Boolean): FileFound {
            val rows = ArrayList<Int>()
            match(table, site, asked, rows)
            val byNode = rows.isNotEmpty() && rows.all { row -> (0 until asked.left).all { nodeRank(table, row, asked.left(it)) >= 0 } }
            return FileFound(entry, site, FileSite(table, site), rows.map { FileCell(table, site, it) }, byNode, away.takeIf { measured })
        }
    }

    /** By rank, then distance, then name; equal ones in the files' order. */
    private val CLOSEST: Comparator<Hit> =
        compareBy<Hit> { it.rank }.thenBy { it.away }.thenBy { it.name }.thenBy { it.file }.thenBy { it.site }

    /** A parsed query. [match] keeps its state here, so that a site that does not match costs no allocation. */
    private class Query(text: String) {
        private val lower = text.trim().lowercase()
        val phrase = folded(lower)
        val words: List<Word> = words(lower)

        /** The only word is the phrase itself. */
        val single = words.size == 1 && words[0].text == lower

        private val rest = arrayOfNulls<Word>(words.size)

        private var table: CellTable? = null
        private var operators = emptyArray<BooleanArray>()

        /** True if the operator of [site] begins with the word [at]; a single character or a number names no operator. */
        fun namesOperator(of: CellTable, site: Int, at: Int): Boolean {
            if (of !== table) {
                table = of
                operators = Array(words.size) { word ->
                    val text = words[word].folded
                    val telling = text.size > 1 && !text.all { it in '0'..'9' }
                    BooleanArray(of.networks.size) { network -> telling && of.networks[network].title?.let { rankIn(it, text) in EXACT..BEGINS } == true }
                }
            }
            return operators[at][of.networkId(site)]
        }

        /** How many words are not the site's own; one of its cells must match them all. */
        var left = 0
            private set

        fun left(at: Int): Word = rest[at]!!

        fun clear() {
            left = 0
        }

        fun leave(word: Word) {
            rest[left++] = word
        }
    }

    /** The field a labelled number ("PCI 51") is matched against. */
    private enum class Kind { NODE, CELL, CODE, CHANNEL, AREA }

    /** A lower-cased query word; numbers are parsed too, "201134/13" into node and local cell. */
    private class Word(val text: String, val label: Label?, val number: Long?, val digits: Int, val node: Long? = null, val local: String? = null) {
        val kind: Kind? get() = label?.kind
        val folded = folded(text)
    }

    /** A label before a number: the field it names and the technologies that use the term. */
    private class Label(val kind: Kind, val techs: Int)

    private val LABELS: Map<String, Label> = buildMap {
        fun add(kind: Kind, techs: Int, vararg names: String) = names.forEach { put(it, Label(kind, techs)) }
        val (gsm, umts, lte, nr) = CellTech.entries.map { it.bit }
        add(Kind.NODE, lte, "enb", "enodeb")
        add(Kind.NODE, nr, "gnb", "gnodeb")
        add(Kind.NODE, umts, "rnc")
        add(Kind.NODE, CellTech.ALL, "node")
        add(Kind.CELL, CellTech.ALL, "ci", "cid", "cell")
        add(Kind.CELL, lte, "eci")
        add(Kind.CELL, nr, "nci")
        add(Kind.CODE, lte or nr, "pci")
        add(Kind.CODE, umts, "psc")
        add(Kind.CODE, gsm, "bsic")
        add(Kind.CHANNEL, lte, "earfcn")
        add(Kind.CHANNEL, umts, "uarfcn")
        add(Kind.CHANNEL, nr, "nrarfcn", "nr-arfcn")
        add(Kind.CHANNEL, CellTech.ALL, "arfcn", "channel")
        add(Kind.AREA, lte or nr, "tac")
        add(Kind.AREA, gsm or umts, "lac")
    }

    private val LABELLED = Regex("""(${LABELS.keys.sortedByDescending { it.length }.joinToString("|")})[:=#]?(\d+)""")
    private val PAIR = Regex("""(\d+)[/\-:](\d*)""")
    private val SPACED_SLASH = Regex("""\s*/\s*""")
    private val SPACES = Regex("""[\s,;]+""")

    private fun words(phrase: String): List<Word> {
        val parts = phrase.replace(SPACED_SLASH, "/").split(SPACES).filter { it.isNotEmpty() }
        val out = ArrayList<Word>(parts.size)
        var at = 0
        while (at < parts.size) {
            val part = parts[at]
            val next = parts.getOrNull(at + 1)
            val label = LABELS[part.trimEnd(':', '=', '#')]
            if (label != null && next != null && (next[0].isDigit())) {
                out += word("$part $next", next, label)
                at += 2
                continue
            }
            val labelled = LABELLED.matchEntire(part)
            out += if (labelled != null) word(part, labelled.groupValues[2], LABELS[labelled.groupValues[1]]) else word(part, part, null)
            at++
        }
        return out
    }

    private fun word(text: String, number: String, label: Label?): Word {
        // Longer than any identity: treat it as a name.
        val whole = number.takeIf { it.length <= 12 && it.all { digit -> digit in '0'..'9' } }?.toLongOrNull()
        val pair = if (whole == null) PAIR.matchEntire(number) else null
        return Word(text, label, whole, number.length, pair?.groupValues?.get(1)?.takeIf { it.length <= 12 }?.toLongOrNull(), pair?.groupValues?.get(2))
    }

    /** A site's rank, −1 if it does not match; the cells that match go to [rows], none if the site's name does. */
    private fun match(table: CellTable, site: Int, asked: Query, rows: MutableList<Int>? = null): Int {
        asked.clear()
        val words = asked.words
        if (words.isEmpty()) return 0
        val name = table.name(site)
        val whole = rankIn(name, asked.phrase)
        if (whole >= 0) return whole
        val address = table.address(site)
        val description = table.description(site)
        if (address != null && hasIn(address, asked.phrase) || description != null && hasIn(description, asked.phrase)) return HOLDS
        // Words of the site itself; one cell must match all the others.
        var rank = 0
        for (at in words.indices) {
            val word = words[at]
            var found = if (asked.single || word.text.isEmpty()) -1 else rankIn(name, word.folded)
            if (found < 0 && address != null && !asked.single && hasIn(address, word.folded)) found = HOLDS
            if (found < 0 && description != null && !asked.single && hasIn(description, word.folded)) found = HOLDS
            if (found < 0 && asked.namesOperator(table, site, at)) found = KIND
            if (found >= 0) rank = maxOf(rank, found) else asked.leave(word)
        }
        if (asked.left == 0) return rank
        var best = Int.MAX_VALUE
        for (row in table.firstCell(site) until table.firstCell(site + 1)) {
            var worst = 0
            for (at in 0 until asked.left) {
                val here = rankOf(table, row, asked.left(at))
                worst = if (here < 0) -1 else maxOf(worst, here)
                if (here < 0) break
            }
            if (worst < 0) continue
            rows?.add(row)
            best = minOf(best, worst)
        }
        return if (best == Int.MAX_VALUE) -1 else maxOf(rank, best)
    }

    // Lower rank = closer match.
    private const val EXACT = 0
    private const val BEGINS = 1
    private const val HOLDS = 2
    private const val KIND = 3

    /** [text] is [folded]; the name's case is ignored. */
    private fun rankIn(name: String, text: CharArray): Int {
        val last = name.length - text.size
        for (start in 0..last) {
            var at = 0
            while (at < text.size && fold(name[start + at]) == text[at]) at++
            if (at == text.size) return if (start > 0) HOLDS else if (last == 0) EXACT else BEGINS
        }
        return -1
    }

    /** True if [text], [folded], is in a site's address or description; a number only as a whole one, or «1» would be in most. */
    private fun hasIn(address: String, text: CharArray): Boolean {
        if (text.isEmpty()) return false
        val number = text.all { it in '0'..'9' }
        for (start in 0..address.length - text.size) {
            var at = 0
            while (at < text.size && fold(address[start + at]) == text[at]) at++
            if (at < text.size) continue
            if (!number || (address.getOrNull(start - 1)?.isLetterOrDigit() != true && address.getOrNull(start + at)?.isLetterOrDigit() != true)) return true
        }
        return false
    }

    private fun folded(text: String): CharArray = CharArray(text.length) { fold(text[it]) }

    /** The same for a letter in either case, as [String.equals] ignoring case compares them. */
    private fun fold(char: Char): Char = when {
        char in 'A'..'Z' -> char + 32
        char < '\u0080' -> char
        else -> char.uppercaseChar().lowercaseChar()
    }

    /** Rank if [word] is the cell's node number or a prefix of it (at least two digits); else −1. */
    private fun nodeRank(table: CellTable, row: Int, word: Word): Int {
        val number = word.number ?: return -1
        if (word.kind != null && word.kind != Kind.NODE) return -1
        val node = table.node(row)
        return when {
            node < 0 -> -1
            node == number -> EXACT
            word.digits >= 2 && beginsWith(node, number, word.digits) -> BEGINS
            else -> -1
        }
    }

    private fun rankOf(table: CellTable, row: Int, word: Word): Int {
        val kind = word.kind
        val tech = table.tech(row)
        if (word.label != null && word.label.techs and tech.bit == 0) return -1
        val pairNode = word.node
        if (pairNode != null && table.node(row) == pairNode) {
            // "201134/13", and "201134/" while the rest is being typed.
            val local = word.local.orEmpty()
            val cell = table.cell(row)
            if (cell >= 0 && (local.isEmpty() || cell.toString().startsWith(local))) return if (local.isEmpty() || cell.toString() == local) EXACT else BEGINS
        }
        val number = word.number
        if (number != null) {
            var rank = nodeRank(table, row, word)
            if (kind == null || kind == Kind.CELL) {
                val id = table.id(row)
                if (id == number) rank = closer(rank, EXACT)
                else if (word.digits >= 4 && beginsWith(id, number, word.digits)) rank = closer(rank, HOLDS)
                // GSM CI and UMTS C-Id stand alone; an eNB or gNB local cell ID matches alone only when labelled.
                if ((kind != null || tech == CellTech.GSM || tech == CellTech.UMTS) && table.cell(row) == number) rank = closer(rank, BEGINS)
            }
            if ((kind == null || kind == Kind.CODE) && table.code(row).toLong() == number) rank = closer(rank, HOLDS)
            if ((kind == null || kind == Kind.CHANNEL) && table.channel(row).toLong() == number) rank = closer(rank, HOLDS)
            if ((kind == null || kind == Kind.AREA) && table.area(row).toLong() == number) rank = closer(rank, HOLDS)
            if (rank >= 0 || kind != null) return rank
        }
        if (kind != null) return -1
        val name = table.cellName(row)
        if (name.isNotEmpty()) rankIn(name, word.folded).let { if (it >= 0) return it }
        if (table.band(row)?.let { bandIs(it, word.text) } == true) return KIND
        if (word.text == tech.generation.lowercase() || word.text == tech.title.lowercase()) return KIND
        return -1
    }

    private fun closer(rank: Int, other: Int): Int = if (rank < 0) other else minOf(rank, other)

    /** "b3" matches B3, "gsm900" matches "GSM 900". */
    private fun bandIs(band: String, text: String): Boolean {
        var at = 0
        for (char in band) {
            if (char == ' ') continue
            if (at == text.length || char.lowercaseChar() != text[at]) return false
            at++
        }
        return at == text.length && at > 0
    }

    /** True if [number] in decimal starts with the [digits]-digit [prefix], compared as numbers. */
    private fun beginsWith(number: Long, prefix: Long, digits: Int): Boolean {
        if (number < 0 || digits == 0) return false
        var left = number
        while (left > prefix) left /= 10
        // "0012" is no prefix; 0 is a prefix only of 0.
        return left == prefix && (prefix > 0 || number == 0L) && prefix.toString().length == digits
    }
}
