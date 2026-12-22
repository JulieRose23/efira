package com.efira.app.modem

/**
 * A search in the text of a decoded message, its fields as "q-RxLevMin : -65". Found, case aside: the query as typed;
 * the field a short name stands for ("pci 245": "physCellId : 245"); and, where nothing in the whole message has it as
 * typed, the query with separators aside ("qrxlevmin", "q rx lev min -65").
 */
class FieldSearch(query: String) {
    private val asked = query.trim()
    private val fields: List<String>

    /** Digits alone are left as typed: apart they would join numbers. */
    private val loose = asked.count { it.isLetterOrDigit() } >= 3 && asked.any { it.isLetter() }

    init {
        val name = asked.takeWhile { !it.isWhitespace() }
        fields = FIELDS[name.lowercase()].orEmpty().map { it + asked.drop(name.length) }
    }

    /** The matches in [lines] by line, in order and apart, [max] at most; [found] takes the line, the start and the end. */
    fun find(lines: Int, line: (Int) -> String?, max: Int, found: (line: Int, start: Int, end: Int) -> Unit) {
        if (asked.isEmpty()) return
        val typed = (0 until lines).any { line(it)?.contains(asked, ignoreCase = true) == true }
        val names = if (typed || !loose) fields else fields + asked
        var count = 0
        for (index in 0 until lines) {
            val text = line(index) ?: continue
            var from = 0
            while (from < text.length) {
                var start = if (typed) text.indexOf(asked, from, ignoreCase = true) else -1
                var end = if (start < 0) -1 else start + asked.length
                for (name in names) {
                    // Only what starts before the best so far.
                    for (at in from until if (start < 0) text.length else start) {
                        val to = looseEnd(text, at, name)
                        if (to < 0) continue
                        start = at
                        end = to
                        break
                    }
                }
                if (start < 0) break
                found(index, start, end)
                if (++count >= max) return
                from = end
            }
        }
    }

    private companion object {
        /** Short names by the fields of TS 36.331, 38.331 and 25.331 that hold them. */
        val FIELDS = mapOf(
            "pci" to listOf("physCellId"),
            "psc" to listOf("primaryScramblingCode"),
            "tac" to listOf("trackingAreaCode"),
            "lac" to listOf("locationAreaCode"),
            "eci" to listOf("cellIdentity"),
            "nci" to listOf("cellIdentity"),
            "arfcn" to listOf("carrierFreq", "absoluteFrequencySSB", "absoluteFrequencyPointA", "ssbFrequency"),
            "earfcn" to listOf("carrierFreq"),
            "scs" to listOf("subcarrierSpacing"),
        )

        fun apart(char: Char) = char == ' ' || char == '\t' || char == ':' || char == '-' || char == '_'

        /**
         * The end of [name] in [text] from [at], −1 if it is not there: separators typed stand for any or none, a hyphen
         * not typed is passed over. The sign of a number typed after a space is kept.
         */
        fun looseEnd(text: String, at: Int, name: String): Int {
            var i = at
            var j = 0
            while (j < name.length) {
                if (apart(name[j]) && !signed(name, j)) {
                    if (i == at) return -1
                    while (j < name.length && apart(name[j]) && !signed(name, j)) j++
                    if (j == name.length) return i
                    while (i < text.length && apart(text[i]) && !(signed(name, j) && signed(text, i))) i++
                    continue
                }
                if (i >= text.length) return -1
                if (!text[i].equals(name[j], ignoreCase = true)) {
                    if (i == at || (text[i] != '-' && text[i] != '_')) return -1
                    i++
                    if (i >= text.length || !text[i].equals(name[j], ignoreCase = true)) return -1
                }
                i++
                j++
            }
            return i
        }

        /** A minus before a number and after a space. */
        fun signed(text: String, at: Int) = text[at] == '-' && at > 0 && text[at - 1] == ' ' && at + 1 < text.length && text[at + 1].isDigit()
    }
}
