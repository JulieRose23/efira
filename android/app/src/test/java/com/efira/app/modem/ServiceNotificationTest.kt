package com.efira.app.modem

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ServiceNotificationTest {
    private val line = "LTE · FONIC|B3 1600 / 72 · −102 dBm · SINR 7|SIM 1 · 25 min|[]"

    private fun wavers(now: String) = ModemService.wavers(line, now)

    @Test
    fun levelsAStepOrTwoOffWaver() {
        assertTrue(wavers("LTE · FONIC|B3 1600 / 72 · −104 dBm · SINR 5|SIM 1 · 25 min|[]"))
        assertTrue(wavers("LTE · FONIC|B3 1600 / 72 · −100 dBm · SINR 9|SIM 1 · 26 min|[]"))
    }

    @Test
    fun anythingElseIsNews() {
        assertFalse(wavers("LTE · FONIC|B3 1600 / 72 · −105 dBm · SINR 7|SIM 1 · 25 min|[]"))
        // Another cell or channel, however near its number; a technology; a leg; a sign.
        assertFalse(wavers("LTE · FONIC|B3 1600 / 172 · −102 dBm · SINR 7|SIM 1 · 25 min|[]"))
        assertFalse(wavers("LTE · FONIC|B3 1601 / 72 · −102 dBm · SINR 7|SIM 1 · 25 min|[]"))
        assertFalse(wavers("5G · FONIC|B3 1600 / 72 · −102 dBm · SINR 7|SIM 1 · 25 min|[]"))
        assertFalse(wavers("LTE · FONIC|B3 1600 / 72 · −102 dBm · SINR 7 · n78 −101 dBm|SIM 1 · 25 min|[]"))
        assertFalse(wavers("LTE · FONIC|B3 1600 / 72 · −102 dBm · SINR −7|SIM 1 · 25 min|[]"))
        assertFalse(wavers("No service||SIM 1 · 25 min|[]"))
    }
}
