package com.efira.app.ui.modem

import androidx.compose.ui.unit.Density
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WideColumnsTest {
    private val phone = Arrangement()
    private val halves = Arrangement(wide = true, pinned = true, halves = true)

    @Test
    fun `a phone and a cover screen keep one column`() {
        for (width in listOf(320f, 360f, 412f, 480f, 600f)) assertEquals(phone, arrangement(width, 0.9f, mapOffered = true))
    }

    @Test
    fun `an unfolded foldable gets two halves either way up`() {
        for (width in listOf(673f, 690f, 750f, 832f)) {
            assertEquals(halves, arrangement(width, 0.9f, mapOffered = true))
            assertEquals(halves, arrangement(width, 0.9f, mapOffered = false))
        }
    }

    @Test
    fun `pages too large for a half stay in one column`() {
        assertEquals(phone, arrangement(690f, 1.2f, mapOffered = true))
        assertEquals(halves, arrangement(832f, 1.2f, mapOffered = true))
    }

    @Test
    fun `a tablet keeps the map and the columns`() {
        val wide = arrangement(1280f, 0.9f, mapOffered = true)
        assertTrue(wide.map && wide.pinned)
        assertFalse(wide.halves)
        assertTrue(arrangement(1040f, 0.9f, mapOffered = true).map)
    }

    /** Pixel 9 and Mi 10T Lite on their side, the camera's cutout at one side. */
    @Test
    fun `a phone on its side gets two pages rather than a page beside the map`() {
        assertEquals(halves, arrangement(923f, 1f, mapOffered = true, covered = 52f))
        assertEquals(halves, arrangement(872f, 1f, mapOffered = true, covered = 30f))
        assertEquals(halves, arrangement(1030f, 0.9f, mapOffered = true))
        // Pages too large for a half: one page and the map, as before.
        assertEquals(Arrangement(wide = true, map = true), arrangement(923f, 1.3f, mapOffered = true, covered = 52f))
    }

    /** A phone on its side with the navigation buttons at one side and the camera at the other. */
    @Test
    fun `what the system covers at the sides is not shared out`() {
        val free = arrangement(923f, 0.6f, mapOffered = true, covered = 98f)
        assertTrue(free.map && free.pinned)
        assertEquals(1, free.columns)
        // A page each side of what is left, the map apart.
        assertEquals(halves, arrangement(880f, 0.9f, mapOffered = true, covered = 98f))
        assertEquals(phone, arrangement(690f, 0.9f, mapOffered = true, covered = 98f))
    }

    @Test
    fun `the split is in the middle`() {
        val density = Density(2.625f)
        val columns = WideColumns(halves) { 0.9f }
        columns.width = 1968
        assertEquals(984, columns.modemPx(density))
        assertEquals(984, columns.pagerPx(density))
        assertEquals(984, columns.cardPx(density))
        assertEquals(0, columns.mapPx(density))
    }

    @Test
    fun `the panel is over both halves, on a tablet over the cell table alone`() {
        val density = Density(2f)
        val folded = WideColumns(halves) { 0.9f }
        folded.width = 1500
        assertFalse(folded.panelBeside)
        assertEquals(1500, folded.panelPx(density))
        val tablet = WideColumns(arrangement(1280f, 0.9f, mapOffered = true)) { 0.9f }
        tablet.width = 2560
        assertTrue(tablet.panelBeside)
        assertEquals(tablet.modemPx(density), tablet.panelPx(density))
    }

    @Test
    fun `the newest-rows arrow rises over the dots only where it would stand on them`() {
        with(Density(2.625f)) {
            // Halves: the left column ends in the middle of the row, where the dots are.
            assertTrue(clearOfDots(1144, 2288, 13) > 0)
            assertEquals(0, clearOfDots(0, 2288, 13))
        }
        // A tablet's left column ends well short of them.
        with(Density(2f)) { assertEquals(0, clearOfDots(1639, 2560, 13)) }
    }

    @Test
    fun `a rotated, unfolded or split window leaps, a dragged one does not`() {
        assertTrue(leaps(411, 914, 914, 411))
        assertTrue(leaps(914, 411, 411, 914))
        assertTrue(leaps(690, 750, 750, 690))
        assertTrue(leaps(411, 960, 690, 750))
        assertTrue(leaps(1280, 800, 640, 800))
        assertFalse(leaps(1280, 800, 1264, 800))
        assertFalse(leaps(845, 600, 836, 600))
        assertFalse(leaps(411, 914, 411, 860))
    }

    @Test
    fun `a leap takes the new arrangement at once`() {
        val columns = WideColumns(phone) { 0.9f }
        columns.leap(411, 914, 0f, phone)
        val turned = arrangement(914f, 0.9f, mapOffered = true)
        columns.leap(914, 411, 0f, turned)
        assertEquals(turned, columns.shown)
        assertEquals(turned.columns.toFloat(), columns.columnsShown.floatValue, 0f)
    }

    @Test
    fun `a dragged window keeps its arrangement for the fade`() {
        val wide = arrangement(1040f, 0.9f, mapOffered = true)
        val columns = WideColumns(wide) { 0.9f }
        columns.leap(1040, 600, 0f, wide)
        val narrower = arrangement(1030f, 0.9f, mapOffered = true)
        assertTrue(narrower.halves)
        columns.leap(1030, 600, 0f, narrower)
        assertEquals(wide, columns.shown)
    }
}
