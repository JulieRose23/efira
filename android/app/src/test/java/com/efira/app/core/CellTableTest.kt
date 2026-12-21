package com.efira.app.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

class CellTableTest {
    @Test
    fun numbersAreTheSameInEveryWidth() {
        val values = listOf(-1L, -1L, 127L, -128L, 128L, 32_767L, -32_768L, 32_768L, Int.MAX_VALUE.toLong(), Int.MIN_VALUE.toLong(), Int.MAX_VALUE + 1L, Long.MIN_VALUE, Long.MAX_VALUE, 0L)
        for (count in 0..values.size) {
            val numbers = Numbers(values.size)
            for (at in 0 until count) numbers.add(values[at])
            assertEquals(values.take(count), List(count) { numbers[it] })
            val order = (0 until count).reversed().toList().toIntArray()
            val taken = numbers.take(order)
            assertEquals(values.take(count).reversed(), List(count) { taken[it] })
            assertEquals(0, numbers.size)
        }
    }

    @Test
    fun rowsAreFoundByTheirKeyInOrder() {
        val random = Random(3)
        val keys = LongArray(20_000) { if (random.nextInt(10) == 0) CellTable.NO_KEY else random.nextInt(4_000).toLong() * 0x1_0000_0001L }
        val rows = RowsByKey(keys.size) { keys[it] }
        for (key in keys.distinct() + listOf(5L, Long.MAX_VALUE)) {
            val found = ArrayList<Int>()
            rows.forEach(key) { found += it }
            assertEquals(if (key == CellTable.NO_KEY) emptyList<Int>() else keys.indices.filter { keys[it] == key }, found)
        }
    }

    @Test
    fun textsAndKeysKeepTheirNumbers() {
        val texts = TextTable()
        val keys = LongTable()
        for (round in 0 until 2) for (n in 0 until 5_000) {
            val text = "xSITE_$n;".toCharArray()
            assertEquals(n, texts.idOf(text, 1, text.size - 1))
            assertEquals(n, keys.idOf(n * 1_000_003L - 7))
        }
        assertEquals("SITE_4999", texts[4_999])
        assertEquals(5_000, texts.all().size)
        assertEquals(-1, keys[3L])
    }

    @Test
    fun viewsOfOneRowAreEqual() {
        val text = "tech;site;lat;lon;cell\nLTE;A;50.1;30.1;2\nLTE;A;50.1;30.1;1\nLTE;B;51;30;1"
        val data = CellFileParser.parse(text)
        assertEquals(data.sites[0], data.sites[0])
        assertNotEquals(data.sites[0], data.sites[1])
        assertEquals(data.sites[0].cells, data.sites[0].cells.toList())
        assertEquals(setOf(data.sites[0].cells[1]), setOf(data.sites[0].cells[1], data.table.let { FileSite(it, 0).cells[1] }))
        assertNotEquals(data.sites[0], CellFileParser.parse(text).sites[0])
        assertEquals(listOf(1L, 2L), data.sites[0].cells.map { it.cell })
        assertTrue(runCatching { data.sites[2] }.exceptionOrNull() is IndexOutOfBoundsException)
        for (row in 0 until data.cellCount) assertEquals(if (row < 2) 0 else 1, data.table.siteOf(row))
    }
}
