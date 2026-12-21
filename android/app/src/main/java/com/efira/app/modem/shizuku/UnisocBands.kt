package com.efira.app.modem.shizuku

import com.efira.app.R

/**
 * A Unisoc modem's band lock via its AT command `+SPLBAND` (sent through its radio tools, [OemAt]): the allowed LTE and
 * NR bands, each as a row of 16-bit words. No bit set means all bands. A mask takes effect only after a radio restart.
 *
 * [at] sends one command and returns the answer's lines, final result included.
 */
internal class UnisocBands(private val at: (String) -> String) {
    /**
     * The modem's state: enabled bands (empty: all), bands its words can name, the FDD LTE bands it has (null: not
     * told), and the NR bands it has.
     */
    class State(val lte: List<Int>, val lteNameable: List<Int>, val lteHas: List<Int>?, val nr: List<Int>?, val nrHas: List<Int>?, val nrProblem: String?)

    /**
     * One RAT's words: the read and write commands, and the bit-to-band map ([rows]: each word's bands from its lowest
     * bit up). A modem reports as many words as it has (older ones fewer) and is written the same number.
     */
    private class Words(val prefix: String, val read: String, val write: String, private val rows: List<List<Int>>) {
        /** Bands that [count] words can name. */
        fun nameable(count: Int): List<Int> = rows.take(count).flatten().sorted()

        /** Bands whose bits are set in [words]. */
        fun bands(words: List<Int>): List<Int> = rows.zip(words) { row, word -> row.filterIndexed { bit, _ -> word ushr bit and 1 != 0 } }.flatten().sorted()

        /** [count] words with the bits of [bands] set; a band none of them names goes to [otherwise]. */
        fun words(bands: List<Int>, count: Int, otherwise: (band: Int) -> Nothing): List<Int> {
            val words = IntArray(count)
            for (band in bands) {
                val word = rows.take(count).indexOfFirst { band in it }
                if (word < 0) otherwise(band)
                words[word] = words[word] or (1 shl rows[word].indexOf(band))
            }
            return words.asList()
        }
    }

    fun read(withNr: Boolean): State {
        val lte = held(LTE)
        val on = LTE.bands(lte)
        val nameable = LTE.nameable(lte.size)
        val has = lteFddHas()
        if (!withNr) return State(on, nameable, has, null, null, null)
        return try {
            val nr = held(NR)
            val within = NR.nameable(nr.size)
            State(on, nameable, has, NR.bands(nr), nrHas().filter { it in within }.sorted(), null)
        } catch (failure: Exception) {
            State(on, nameable, has, null, null, failure.message ?: failure.javaClass.simpleName)
        }
    }

    /**
     * Writes the LTE and/or NR bands (null: unchanged; empty: all). A band the words can't name is a [Refusal]; so is
     * an NR band the modem doesn't list, since locked to one it searches until it hangs.
     */
    fun hold(lte: List<Int>?, nr: List<Int>?) {
        if (lte != null) put(LTE, lte)
        if (nr != null) {
            if (nr.isNotEmpty()) {
                val has = nrHas()
                nr.firstOrNull { it !in has }?.let { unsettable(NR, it) }
            }
            put(NR, nr)
        }
    }

    private fun unsettable(words: Words, band: Int): Nothing = throw Refusal(Remark(R.string.shizuku_unisoc_unsettable, words.prefix + band))

    /** The answer to [command], line by line. */
    private fun answer(command: String): List<String> = at(command).lines().map(String::trim)

    /** A RAT's words as the modem holds them: the numbers of its `+SPLBAND:` line. */
    private fun held(words: Words): List<Int> {
        val lines = answer(words.read)
        val line = lines.firstOrNull { ANSWER in it }
        if (line == null) {
            // The modem's own error, as opposed to an answer this can't parse.
            val refused = lines.any { it != "OK" && isAtVerdict(it) }
            throw Refusal(Remark(if (refused) R.string.shizuku_at_refused else R.string.shizuku_unisoc_unreadable, words.read, lines.joinToString(" ")))
        }
        // Only numbers and commas; any non-number makes the rest meaningless.
        val list = line.substringAfter(ANSWER)
        if (!NUMBER_LIST.matches(list)) throw Refusal(Remark(R.string.shizuku_unisoc_unreadable, words.read, line))
        return numbersIn(list)
    }

    private fun put(words: Words, bands: List<Int>) {
        val command = words.write + "," + words.words(bands, held(words).size) { unsettable(words, it) }.joinToString(",")
        val lines = answer(command)
        if ("OK" !in lines) throw Refusal(Remark(R.string.shizuku_at_refused, command, lines.joinToString(" ")))
    }

    /**
     * FDD LTE bands the modem has: `+SPBANDCTRL: 5,<band>,…` to `AT+SPBANDCTRL=0,5`; TDD bands have no such query. Null
     * when the modem gives no such line: then nothing is known, which is no refusal.
     */
    private fun lteFddHas(): List<Int>? {
        val line = runCatching { answer(LTE_FDD_HAS) }.getOrNull()?.firstOrNull { it.startsWith(LTE_FDD_ANSWER) } ?: return null
        val list = line.substringAfter(LTE_FDD_ANSWER)
        if (!NUMBER_LIST.matches(list)) return null
        return numbersIn(list).takeIf { it.firstOrNull() == 5 }?.drop(1)
    }

    /** The NR bands the modem has: `+SP5GCMDS: get nr support_band,<how many>,<band>,…`. */
    private fun nrHas(): List<Int> {
        val lines = answer(NR_HAS)
        val numbers = numbersIn(lines.firstOrNull { NR_HAS_ANSWER in it }.orEmpty().substringAfter(NR_HAS_ANSWER))
        if (numbers.isEmpty()) throw Refusal(Remark(R.string.shizuku_unisoc_unreadable, NR_HAS, lines.joinToString(" ")))
        return numbers.drop(1)
    }

    companion object {
        private const val ANSWER = "+SPLBAND:"
        private const val NR_HAS = "AT+SP5GCMDS=\"get nr support_band\""
        private const val NR_HAS_ANSWER = "support_band"
        private const val LTE_FDD_HAS = "AT+SPBANDCTRL=0,5"
        private const val LTE_FDD_ANSWER = "+SPBANDCTRL:"

        private val NUMBER = Regex("""\d+""")
        private val NUMBER_LIST = Regex("""\s*\d+\s*(,\s*\d+\s*)*""")

        private fun numbersIn(text: String): List<Int> = NUMBER.findAll(text).mapNotNull { it.value.toIntOrNull() }.toList()

        /** LTE: 16 bands per word, the words starting at bands 49, 33, 17, 1 and (newer modems) 65. */
        private val LTE = Words("B", "AT+SPLBAND=0", "AT+SPLBAND=1", listOf(49, 33, 17, 1, 65).map { first -> List(16) { first + it } })

        /** NR: a word of paired bands, an empty word, one of unpaired, and (newer modems) one of supplementary. */
        private val NR = Words(
            "n", "AT+SPLBAND=3", "AT+SPLBAND=2",
            listOf("1 2 3 5 7 8 12 20 25 28 66 70 71 74", "", "34 38 39 40 41 50 51 77 78 79", "75 76 80 81 82 83 84 86").map { row -> row.split(' ').mapNotNull(String::toIntOrNull) },
        )

        fun lteBands(words: List<Int>): List<Int> = LTE.bands(words)

        fun nrBands(words: List<Int>): List<Int> = NR.bands(words)
    }
}
