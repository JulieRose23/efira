package com.efira.app.modem

/** The words of a search, shared by the lists that are searched. */
object SearchWords {
    private val CODES = setOf("pci", "psc")
    private val CHANNELS = setOf("arfcn", "earfcn", "uarfcn", "nr-arfcn", "nrarfcn")
    private val LABELLED = Regex("""(${(CODES + CHANNELS).joinToString("|")})[:=#]?(\d+)?""")
    private val SPACES = Regex("""\s+""")

    /**
     * Lower-case words of [query]. A cell's code or channel stays with its number, in one spelling: "PCI 245", "pci:245"
     * and "pci245" are "pci 245", any generation's channel is "arfcn 1300" (see [cell] and [holds]).
     */
    fun of(query: String): List<String> {
        val parts = query.trim().lowercase().split(SPACES).filter { it.isNotEmpty() }
        val words = ArrayList<String>(parts.size)
        var at = 0
        while (at < parts.size) {
            val part = parts[at++]
            val label = LABELLED.matchEntire(part)
            val number = label?.groupValues?.get(2).orEmpty().ifEmpty {
                parts.getOrNull(at)?.takeIf { label != null && it.all { digit -> digit in '0'..'9' } }?.also { at++ }
            }
            words += if (label == null) part else listOfNotNull(label.groupValues[1].takeIf { it in CODES } ?: "arfcn", number).joinToString(" ")
        }
        return words
    }

    /** A cell as [of] writes it, for the text searched: "pci 245 arfcn 1300", in UMTS its code also as "psc 245". */
    fun cell(pci: Int?, arfcn: Int?, umts: Boolean): String =
        listOfNotNull(pci?.let { "pci $it" }, pci?.takeIf { umts }?.let { "psc $it" }, arfcn?.let { "arfcn $it" }).joinToString(" ")

    /**
     * Whether [word] occurs in [text] (both lower case); with [start] only at the start of a word: after a space,
     * hyphen, bracket or the text's start. The number of a block, code or channel is taken whole: "sib1" is not SIB13,
     * "pci 24" not PCI 245.
     */
    fun holds(text: String, word: String, start: Boolean = false): Boolean {
        val whole = word.isNotEmpty() && word.last().isDigit() && (word.startsWith("si") || ' ' in word)
        var at = text.indexOf(word)
        while (at >= 0) {
            if ((!whole || text.getOrNull(at + word.length)?.isDigit() != true) && (!start || at == 0 || !text[at - 1].isLetterOrDigit())) return true
            at = text.indexOf(word, at + 1)
        }
        return false
    }

    /** Whether every word of [query] occurs in one of [texts], case aside, in any order: "band list" finds "LIST_OF_BANDS". */
    fun inAny(query: String, vararg texts: String?): Boolean =
        query.split(SPACES).all { word -> word.isEmpty() || texts.any { it?.contains(word, ignoreCase = true) == true } }
}
