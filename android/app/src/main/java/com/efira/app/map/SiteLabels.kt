package com.efira.app.map

/**
 * Site names as the map writes them: a line of at most [LINE] characters from afar ([short]), the whole name in up to
 * [LINES] lines close up ([whole]). Names break and are cut where their parts meet: at spaces and after the signs codes
 * are put together with. Several sites on one mast have a line each.
 */
internal object SiteLabels {
    private const val SHORT = 13
    private const val LINE = 18
    private const val LINES = 3
    private const val CUT = "…"
    private const val JOINTS = "_-/.,:;|\\)"

    /** [name] without its operator's in front («Vodafone 11134»): the mark's colour and shape say that. */
    fun plain(name: String, operator: String?): String {
        val text = name.trim().replace(SPACES, " ")
        if (operator.isNullOrEmpty() || !text.startsWith(operator, ignoreCase = true)) return text
        val rest = text.substring(operator.length)
        // «O2 54352», but not «O2World».
        if (rest.isEmpty() || rest[0].isLetterOrDigit()) return text
        return rest.trimStart { !it.isLetterOrDigit() }.ifEmpty { text }
    }

    fun short(names: List<String>): String = if (names.size == 1) line(names[0], SHORT) else lines(names, SHORT)

    fun whole(names: List<String>): String = if (names.size == 1) whole(names[0]) else lines(names, LINE)

    /** A line for each name; past [LINES] of them the last line counts the rest. */
    private fun lines(names: List<String>, room: Int): String {
        val shown = if (names.size <= LINES) names else names.take(LINES - 1)
        return (shown.map { line(it, room) } + listOfNotNull((names.size - shown.size).takeIf { it > 0 }?.let { "+$it" })).joinToString("\n")
    }

    /** [plain] in [most] characters: the beginning and the end, which tell names of one place or one numbering apart. */
    private fun line(plain: String, most: Int): String {
        // Cutting a letter or two off would save nothing.
        if (wide(plain) <= most + 3) return plain
        val parts = parts(plain)
        val room = most - wide(CUT)
        if (parts.size == 1) return first(plain, room - TAIL) + CUT + last(plain, TAIL)
        // Some of the beginning has to fit as well.
        val tail = ending(parts.drop(1), room - minOf(wide(parts[0].trimEnd()), HEAD))
        val left = room - wide(tail)
        var head = ""
        for (part in parts) if (wide((head + part).trimEnd()) <= left) head += part else break
        // Nothing after it: the next part's beginning as well, if it is more than a letter or two.
        val next = if (tail.isEmpty() || head.isEmpty()) first(plain.substring(head.length), left - wide(head)) else ""
        if (head.isEmpty() || next.length > 2) head += next
        return head.trimEnd { !it.isLetterOrDigit() } + CUT + tail
    }

    /** The whole name, its lines parted by "\n"; where they are not enough, the last has the name's end. */
    private fun whole(plain: String): String {
        if (wide(plain) <= LINE) return plain
        val lines = ArrayList<String>()
        for (part in parts(plain).flatMap(::pieces)) {
            if (lines.isNotEmpty() && wide((lines.last() + part).trimEnd()) <= LINE) lines[lines.lastIndex] += part else lines += part
        }
        if (lines.size <= LINES) return lines.joinToString("\n") { it.trim() }
        val end = ending(parts(plain), LINE - 1).ifEmpty { last(plain, LINE - 1) }
        return (lines.take(LINES - 1).map { it.trim() } + (CUT + end)).joinToString("\n")
    }

    /** As many of the last [parts] as fit. */
    private fun ending(parts: List<String>, room: Int): String {
        var end = ""
        for (part in parts.asReversed()) if (wide(part + end) <= room) end = part + end else break
        return end
    }

    /** A name's parts, each with the space or sign after it. */
    private fun parts(text: String): List<String> {
        val out = ArrayList<String>()
        var start = 0
        for (at in text.indices) {
            val ends = text[at] == ' ' || text[at] in JOINTS
            val more = at + 1 < text.length && (text[at + 1] == ' ' || text[at + 1] in JOINTS)
            if (ends && !more) {
                out += text.substring(start, at + 1)
                start = at + 1
            }
        }
        if (start < text.length) out += text.substring(start)
        return out
    }

    /** A part longer than a line, cut into lines; a little longer one is left whole. */
    private fun pieces(part: String): List<String> {
        if (wide(part.trimEnd()) <= LINE + TAIL) return listOf(part)
        val out = ArrayList<String>()
        var rest = part
        while (wide(rest.trimEnd()) > LINE) {
            val piece = first(rest, LINE)
            out += piece
            rest = rest.substring(piece.length)
        }
        return out + rest
    }

    private fun first(text: String, room: Int): String {
        var end = 0
        var used = 0
        while (end < text.length) {
            val size = Character.charCount(text.codePointAt(end))
            used += wide(text.substring(end, end + size))
            if (used > room) break
            end += size
        }
        return text.substring(0, end)
    }

    private fun last(text: String, room: Int): String {
        var start = text.length
        var used = 0
        while (start > 0) {
            val size = Character.charCount(text.codePointBefore(start))
            used += wide(text.substring(start - size, start))
            if (used > room) break
            start -= size
        }
        return text.substring(start)
    }

    /** Width in Latin letters: those of China, Japan and Korea take two. */
    private fun wide(text: String): Int = text.codePoints().map { if (it in 0x1100..0x115F || it in 0x2E80..0xD7A3 || it in 0xF900..0xFAFF || it in 0xFF00..0xFF60 || it >= 0x1F300) 2 else 1 }.sum()

    private val SPACES = Regex("\\s+")

    /** Of a shortened name: the most its first part is owed, and the end of a name without parts. */
    private const val HEAD = 6
    private const val TAIL = 4
}
