package com.efira.app.ui.modem

import com.efira.app.modem.qc.DiagWcdma
import com.efira.app.modem.qc.WcdmaHsdpa
import com.efira.app.modem.qc.WcdmaHsupa
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** WCDMA Data Metrics: the "no data transfer" hint only where nothing can move, and no made-up zero rate. */
class WcdmaDataTest {
    @Test
    fun noTransferOnlyWithoutAConnectionThatCarriesData() {
        for (state in listOf("IDLE", "CELL_PCH", "URA_PCH")) assertTrue(state, wcdmaNothingMoves(DiagWcdma(rrcState = state)))
        for (state in listOf("CELL_DCH", "CELL_FACH", "CONNECTING", null)) assertFalse("$state", wcdmaNothingMoves(DiagWcdma(rrcState = state)))
        // Any figure: something moves, or was measured.
        assertFalse(wcdmaNothingMoves(DiagWcdma(rrcState = "IDLE", hsdpa = WcdmaHsdpa(0.0, 0.0))))
        assertFalse(wcdmaNothingMoves(DiagWcdma(rrcState = "IDLE", hsupa = WcdmaHsupa())))
        assertFalse(wcdmaNothingMoves(DiagWcdma(rrcState = "CELL_PCH", rlcDownMbps = 0.0)))
        assertFalse(wcdmaNothingMoves(DiagWcdma(rrcState = "CELL_PCH", rlcDownError = 0.0)))
        assertFalse(wcdmaNothingMoves(DiagWcdma(rrcState = "URA_PCH", rlcUpMbps = 0.0)))
        assertFalse(wcdmaNothingMoves(DiagWcdma(rrcState = "URA_PCH", rlcUpRetx = 0.0)))
        // The modem's state first, signalling's where it gives none.
        assertTrue(wcdmaNothingMoves(DiagWcdma(), "IDLE"))
        assertTrue(wcdmaNothingMoves(null, "CELL_PCH"))
        assertFalse(wcdmaNothingMoves(DiagWcdma(rrcState = "CELL_DCH"), "IDLE"))
        assertFalse(wcdmaNothingMoves(null, null))
    }

    @Test
    fun aDirectionNothingMeasuredHasNoRate() {
        assertNull(wcdmaDownMbps(null))
        assertNull(wcdmaUpMbps(DiagWcdma(rrcState = "CELL_DCH")))
        assertEquals(1.5, wcdmaDownMbps(DiagWcdma(hsdpa = WcdmaHsdpa(1.5, 2.0), rlcDownMbps = 1.2))!!, 1e-9)
        assertEquals(1.2, wcdmaDownMbps(DiagWcdma(rlcDownMbps = 1.2))!!, 1e-9)
        assertEquals(0.3, wcdmaUpMbps(DiagWcdma(hsupa = WcdmaHsupa(mbps = 0.3), rlcUpMbps = 0.2))!!, 1e-9)
        // HSUPA without a MAC rate: RLC's.
        assertEquals(0.2, wcdmaUpMbps(DiagWcdma(hsupa = WcdmaHsupa(), rlcUpMbps = 0.2))!!, 1e-9)
        // HSDPA without a MAC rate (MediaTek DC): null without RLC, else RLC's.
        assertNull(wcdmaDownMbps(DiagWcdma(hsdpa = WcdmaHsdpa(null, null, dualCarrier = true))))
        assertEquals(1.2, wcdmaDownMbps(DiagWcdma(hsdpa = WcdmaHsdpa(null, null, dualCarrier = true), rlcDownMbps = 1.2))!!, 1e-9)
    }
}
