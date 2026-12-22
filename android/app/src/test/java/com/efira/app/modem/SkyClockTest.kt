package com.efira.app.modem

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SkyClockTest {
    private val day = 86_400_000L

    @Test
    fun datesOfTrueSignals() {
        // Lag, leap seconds unknown, a week, the rollover, a day, a time zone (Kathmandu too), each with leap seconds.
        for (gap in listOf(0L, -1_749, 18_000, -18_000, 7 * day, -7 * 1024 * day, -7 * 1024 * day + 18_000, day - 400, -3_600_000, 7_200_000 + 18_000, 20_700_000)) {
            assertFalse("$gap", SkyClock.off(gap))
            assertFalse("$gap", SkyClock.off(-gap))
        }
        assertFalse(SkyClock.off(30_000))
    }

    @Test
    fun falseTime() {
        for (gap in listOf(31_000L, -95_000, 4_123_000, -4_123_000, 7 * day + 60_000, -300 * day - 200_000)) assertTrue("$gap", SkyClock.off(gap))
        assertTrue(SkyClock.right(-1_749))
        assertFalse(SkyClock.right(-7 * 1024 * day))
    }

    @Test
    fun againstWhat() {
        // Network time first; the phone's clock may be set by hand.
        assertEquals(-400L, SkyClock.gap(phoneMs = 300_000, networkMs = -400, auto = false)!!.ms)
        assertTrue(SkyClock.gap(phoneMs = 95_000, networkMs = 95_000, auto = true)!!.exact)
        // The driver copies the phone's wrong clock.
        assertNull(SkyClock.gap(phoneMs = 5, networkMs = 300_000, auto = false))
        // No network time: the phone's clock only if it sets itself.
        assertFalse(SkyClock.gap(phoneMs = 95_000, networkMs = null, auto = true)!!.exact)
        assertNull(SkyClock.gap(phoneMs = 95_000, networkMs = null, auto = false))
    }
}
