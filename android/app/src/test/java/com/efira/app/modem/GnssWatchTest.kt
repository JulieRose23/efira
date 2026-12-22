package com.efira.app.modem

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GnssWatchTest {
    @Test
    fun bandsByCarrier() {
        assertEquals("L1", GnssWatch.band(1_575.42e6))
        assertEquals("L1", GnssWatch.band(1_602.0e6))   // GLONASS G1
        assertEquals("L1", GnssWatch.band(null))
        assertEquals("L5", GnssWatch.band(1_176.45e6))  // GPS L5 / Galileo E5a
        assertEquals("L2", GnssWatch.band(1_246.0e6))   // GLONASS G2
        assertEquals("L2", GnssWatch.band(1_207.14e6))  // Galileo E5b / BeiDou B2I
    }

    @Test
    fun distance() {
        // Kyiv – Lviv, about 470 km.
        val metres = GnssWatch.distance(50.4501, 30.5234, 49.8397, 24.0297)
        assertTrue(metres in 465_000.0..475_000.0)
    }
}
