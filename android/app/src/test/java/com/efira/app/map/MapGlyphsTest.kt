package com.efira.app.map

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MapGlyphsTest {
    /** A field [size] px across with a square of ink from [from] to [to] in the middle of it, both axes. */
    private fun square(size: Int, from: Int, to: Int): (Int, Int) -> Int {
        val wide = size * 4
        val field = MapGlyphs.field(BooleanArray(wide * wide) { it % wide in from * 4 until to * 4 && it / wide in from * 4 until to * 4 }, wide, wide)
        assertEquals(size * size, field.size)
        return { x, y -> field[y * size + x].toInt() and 0xFF }
    }

    @Test
    fun aFieldFallsOffFromTheEdge() {
        val at = square(24, 8, 16)
        // 191 is the edge, a pixel an eighth of 255, and the middle of one beside the edge half a pixel away.
        assertEquals(207, at(8, 12))
        assertEquals(175, at(7, 12))
        assertEquals(143, at(6, 12))
        assertEquals("the same on every side", setOf(175), setOf(at(7, 12), at(16, 12), at(12, 7), at(12, 16)))
        assertTrue("round a corner farther", at(7, 7) < at(7, 12))
        assertEquals("past its reach", 0, at(0, 12))
        assertTrue(at(11, 11) > at(9, 11))
    }

    @Test
    fun nothingDrawnIsNowhereNear() {
        val at = square(8, 0, 0)
        assertEquals(setOf(0), (0 until 64).map { at(it % 8, it / 8) }.toSet())
    }
}
