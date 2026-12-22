package com.efira.app.modem.mtk

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Whose an engineering message is, by the stack numbers seen on a Dimensity 1050, 8400 (0, 1, 2) and 800U (1, 2, 3). */
class MtkStacksTest {
    private fun MtkStacks.all() = (0..3).map { sims(it, fromZero = false) }
    private val both = listOf(1, 2)

    @Test
    fun countedFromOne() {
        val stacks = MtkStacks()
        // Not known yet: as the records' own numbers.
        assertEquals(listOf(both, listOf(1), listOf(2)), stacks.all().take(3))
        assertFalse(stacks.heard(1, registered = true))
        assertEquals(1, stacks.first)
        assertEquals(listOf(both, listOf(1), listOf(2)), stacks.all().take(3))
    }

    @Test
    fun countedFromTwo() {
        val stacks = MtkStacks()
        assertFalse(stacks.heard(2, registered = true))
        assertNull(stacks.first)
        assertTrue(stacks.heard(3))
        assertEquals(2, stacks.first)
        // 1 is the speech codec's there: of no SIM.
        assertEquals(listOf(both, both, listOf(1), listOf(2)), stacks.all())
        // Said once; nothing changes it.
        assertFalse(stacks.heard(3))
        assertFalse(stacks.heard(1, registered = true))
        assertEquals(2, stacks.first)
    }

    /** With the modem's list of SIM 2's modules one message of the registered cell is enough, the other SIM silent. */
    @Test
    fun toldByTheModule() {
        val layout = MtkLayout.parse(sequenceOf("#SIM2_INFO", "252", "297"))
        fun first(stack: Int, module: Int): Pair<Boolean, Int?> {
            val record = ByteArray(28).also { it[0] = 0x13; it[4] = (stack shl 4).toByte(); it[8] = module.toByte(); it[9] = (module shr 8).toByte() }
            assertEquals(stack, MtkStacks.of(record))
            assertEquals(module, MtkStacks.moduleOf(record))
            val stacks = MtkStacks()
            return stacks.heard(stack, registered = true, sim = layout.simOf(MtkStacks.moduleOf(record))) to stacks.first
        }
        // A Dimensity 800U's 251 and 252, an 8400's 296 and 297.
        assertEquals(true to 2, first(2, 251))
        assertEquals(true to 2, first(3, 252))
        assertEquals(false to 1, first(1, 296))
        assertEquals(false to 1, first(2, 297))
    }

    /** Modules both SIMs share and messages of no SIM tell nothing. */
    @Test
    fun otherMessagesTellNothing() {
        val stacks = MtkStacks()
        for (stack in 0..2) assertFalse(stacks.heard(stack))
        assertFalse(stacks.heard(2, sim = 1))
        assertNull(stacks.first)
        // Records numbered from 0: the messages are taken as they are.
        assertEquals(listOf(2), stacks.sims(1, fromZero = true))
    }

    /** Records of stack 0 are no SIM's on modems that count from 1: only a serving cell there means counting from 0. */
    @Test
    fun recordsOfNoSim() {
        val stacks = MtkStacks()
        stacks.measured(0, MtkIcdLayouts.NR_TPC)
        stacks.measured(1, MtkIcdLayouts.LTE_SERVING)
        assertFalse(stacks.recordsFromZero)
        stacks.measured(0, MtkIcdLayouts.LTE_SERVING)
        assertTrue(stacks.recordsFromZero)
        // Kept while nothing speaks against it.
        stacks.measured(1, MtkIcdLayouts.LTE_SERVING)
        assertTrue(stacks.recordsFromZero)
        // A stack 2 does, for good.
        stacks.measured(2, MtkIcdLayouts.LTE_SERVING)
        assertFalse(stacks.recordsFromZero)
        stacks.measured(0, MtkNrLayouts.SERVING)
        assertFalse(stacks.recordsFromZero)
    }
}
