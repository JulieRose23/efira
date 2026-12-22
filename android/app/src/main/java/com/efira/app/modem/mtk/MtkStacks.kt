package com.efira.app.modem.mtk

/**
 * Which SIM an engineering message (type 0x13) serves, by its protocol stack: the high nibble of byte 4. Modems number
 * the stacks here from 1, with 0 for messages of no SIM such as the speech codec's (Dimensity 1050, 8400), or from 2,
 * with 1 for those (Dimensity 800U). The physical layer's and RRC's records are numbered from 1 on all of them, 0 being
 * no SIM's ([recordsFromZero]).
 */
class MtkStacks {
    /** SIM 1's number; null until a message tells, then the modem's for good. */
    var first: Int? = null
        private set

    /**
     * True if the modem's records number the stacks from 0 ([MtkNr.slotOf]). A record of stack 0 alone does not say so:
     * modems that count from 1 give it to records of no SIM. A serving cell measured by stack 0 does, unless a stack 2
     * is there, which two SIMs counted from 0 never have.
     */
    var recordsFromZero = false
        private set
    private var second = false

    /** Learns the records' numbering from one of logcode [code]. */
    fun measured(stack: Int, code: Int) {
        if (stack == 2) second = true
        recordsFromZero = !second && (recordsFromZero || (stack == 0 && (code == MtkIcdLayouts.LTE_SERVING || code == MtkNrLayouts.SERVING)))
    }

    /**
     * Learns from a message the app knows. 3 is there only when counting from 2. The registered cell's message
     * ([registered]) always is a SIM's, so 1 is SIM 1; it also comes from a module of that SIM's own: [sim] is whose by
     * the modem's list, null without the list. True once it proves that messages taken for SIM 2's were SIM 1's.
     */
    fun heard(stack: Int, registered: Boolean = false, sim: Int? = null): Boolean {
        if (first != null) return false
        first = when {
            stack == 3 -> 2
            !registered -> null
            sim != null -> (stack - sim + 1).takeIf { it in 1..2 }
            stack == 1 -> 1
            else -> null
        }
        return first == 2
    }

    /**
     * The SIMs (1, 2) a message of [stack] serves: both where it is of none, since only one of them can be in a call.
     * Until the numbering is known it is taken as the records' ([fromZero]: [MtkNr.slotOf]).
     */
    fun sims(stack: Int, fromZero: Boolean): List<Int> {
        if (stack < (first ?: 1)) return listOf(1, 2)
        val slot = first?.let { stack - it } ?: MtkNr.slotOf(stack, fromZero)
        return listOf(if (slot == 1) 2 else 1)
    }

    companion object {
        /** An engineering message's or a record's protocol stack. */
        fun of(record: ByteArray): Int = (record[4].toInt() shr 4) and 0x0F

        /** An engineering message's source module. */
        fun moduleOf(record: ByteArray): Int = (record[8].toInt() and 0xFF) or ((record[9].toInt() and 0xFF) shl 8)
    }
}
