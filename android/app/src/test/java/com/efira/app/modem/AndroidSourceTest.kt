package com.efira.app.modem

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Cleanup and fill-ins applied to Android's readings (no root). */
class AndroidSourceTest {
    private fun nr(sinr: Double?, ta: Int?, role: CellRole = CellRole.SECONDARY) =
        RadioCell(rat = Rat.NR, role = role, pci = 748, arfcn = 641760, rsrp = -112.0, rsrq = -12.0, sinr = sinr, timingAdvanceUs = ta)

    private fun lte(role: CellRole, ta: Int? = null) = RadioCell(rat = Rat.LTE, role = role, pci = 429, arfcn = 1300, rsrp = -98.0, timingAdvance = ta)

    @Test
    fun aSamsungModemsUnreadNrSinrAndAdvanceGo() {
        // Pixel 9 on an LTE anchor: SS-SINR and timing advance both 0, levels from SignalStrength.
        val cleaned = nr(sinr = 0.0, ta = 0).withoutUnreadZeros()
        assertNull(cleaned.sinr)
        assertNull(cleaned.timingAdvanceUs)
        assertEquals(-112.0, cleaned.rsrp!!, 0.0)
    }

    @Test
    fun aCsiSinrOfZeroWithoutItsLevelsGoes() {
        val cell = nr(sinr = 0.0, ta = 0).copy(csiSinr = 0.0)
        assertNull(cell.withoutUnreadZeros().csiSinr)
        // With an RSRP, the zero is a real measurement.
        assertEquals(0.0, nr(sinr = null, ta = null).copy(csiSinr = 0.0, csiRsrp = -110.0).withoutUnreadZeros().csiSinr!!, 0.0)
    }

    @Test
    fun aRealZeroSinrStays() {
        assertEquals(0.0, nr(sinr = 0.0, ta = null).withoutUnreadZeros().sinr!!, 0.0)
        assertEquals(0.0, nr(sinr = 0.0, ta = 3).withoutUnreadZeros().sinr!!, 0.0)
        assertEquals(7.0, nr(sinr = 7.0, ta = 0).withoutUnreadZeros().sinr!!, 0.0)
        // LTE is left alone: NetMonster judges its zeros.
        val lte = RadioCell(rat = Rat.LTE, role = CellRole.PRIMARY, sinr = 0.0, timingAdvance = 0)
        assertEquals(lte, lte.withoutUnreadZeros())
    }

    @Test
    fun aConnectionIsAggregatedCarriersRecentDataOrACall() {
        val alone = listOf(lte(CellRole.PRIMARY, ta = 2), lte(CellRole.NEIGHBOUR))
        assertFalse(linkUp(alone, sinceDataMs = null, call = false))
        assertFalse(linkUp(alone, sinceDataMs = LINK_HOLD_MS, call = false))
        assertTrue(linkUp(alone, sinceDataMs = 1_500, call = false))
        assertTrue(linkUp(alone, sinceDataMs = null, call = true))
        assertTrue(linkUp(alone + lte(CellRole.SECONDARY), sinceDataMs = null, call = false))
    }

    @Test
    fun theServingCellTakesTheSignalStrengthsSinrWhereItHasNone() {
        val cells = listOf(lte(CellRole.PRIMARY), lte(CellRole.NEIGHBOUR))
        val filled = cells.withServingSignal(6.0, 11)
        assertEquals(6.0, filled[0].sinr!!, 0.0)
        assertEquals(11, filled[0].cqi)
        assertNull(filled[1].sinr)
        // The cell's own value wins.
        assertEquals(19.0, listOf(lte(CellRole.PRIMARY).copy(sinr = 19.0)).withServingSignal(6.0, null)[0].sinr!!, 0.0)
        // SINR from the report is marked; the cell's own is not.
        assertTrue(filled[0].sinrReported)
        assertFalse(listOf(lte(CellRole.PRIMARY).copy(sinr = 19.0)).withServingSignal(6.0, null)[0].sinrReported)
        assertFalse(listOf(lte(CellRole.PRIMARY)).withServingSignal(null, 11)[0].sinrReported)
    }

    @Test
    fun anNrLevelWithoutACellHasTheReportsSinr() {
        // Qualcomm on an LTE anchor: NetMonster's NR cell built from SignalStrength only.
        assertTrue(RadioCell(rat = Rat.NR, role = CellRole.SECONDARY, rsrp = -101.0, sinr = 8.0).withReportedNrSinr().sinrReported)
        // An NR cell the phone identifies is measured.
        assertFalse(nr(sinr = 8.0, ta = null).withReportedNrSinr().sinrReported)
        assertFalse(RadioCell(rat = Rat.NR, role = CellRole.SECONDARY, rsrp = -101.0).withReportedNrSinr().sinrReported)
    }

    @Test
    fun anIdleSimShowsNoTimingAdvance() {
        val cells = listOf(lte(CellRole.PRIMARY, ta = 2), lte(CellRole.NEIGHBOUR))
        assertNull(cells.withoutAdvanceUnless(connected = false).first().timingAdvance)
        assertEquals(2, cells.withoutAdvanceUnless(connected = true).first().timingAdvance)
        // The same for NR's, in microseconds.
        val sa = listOf(nr(sinr = 9.0, ta = 31, role = CellRole.PRIMARY))
        assertNull(sa.withoutAdvanceUnless(connected = false).single().timingAdvanceUs)
        assertEquals(31, sa.withoutAdvanceUnless(connected = true).single().timingAdvanceUs)
    }

    @Test
    fun aCarrierNotMeasuredYetHasNoFillerLevel() {
        // A Galaxy, an SCell in its first seconds: RSRP −51 with no RSRQ.
        val scell = lte(CellRole.SECONDARY).copy(rsrp = -51.0, rsrq = null)
        assertNull(scell.withoutFillerLevel().rsrp)
        // With its RSRQ, on the serving cell, at another level or on NR it is a measurement.
        for (cell in listOf(scell.copy(rsrq = -9.0), scell.copy(role = CellRole.PRIMARY), scell.copy(rsrp = -52.0), nr(sinr = null, ta = null).copy(rsrp = -51.0, rsrq = null))) {
            assertEquals(cell, cell.withoutFillerLevel())
        }
    }

    @Test
    fun theServingCellTakesTheSignalStrengthsRssiWhereItHasNone() {
        // Pixel 9: the cell without RSSI, SignalStrength with −71 dBm.
        val filled = listOf(lte(CellRole.PRIMARY), lte(CellRole.NEIGHBOUR)).withServingSignal(null, null, -71.0)
        assertEquals(-71.0, filled[0].rssi!!, 0.0)
        assertNull(filled[1].rssi)
        assertEquals(-59.0, listOf(lte(CellRole.PRIMARY).copy(rssi = -59.0)).withServingSignal(null, null, -71.0)[0].rssi!!, 0.0)
    }

    private fun anchored(vararg cells: RadioCell, mode: NetworkMode = NetworkMode.LTE) = SimRadio(3, 0, "FONIC", mode, listOf(lte(CellRole.PRIMARY)) + cells)

    /** SignalStrength's NR level on an LTE anchor, as NetMonster turns it into a cell: no identity. */
    private val level = RadioCell(rat = Rat.NR, role = CellRole.SECONDARY, rsrp = -101.0, rsrq = -11.0, sinr = 8.0)

    @Test
    fun theRegistrationsConnectedMakesItNsa() {
        // NetMonster reads LTE (it sees "nrState=****" in the text); the getter says Connected.
        val sim = anchored(level).withNrLeg(AndroidNetwork.NR_CONNECTED, tellsConnected = true)
        assertEquals(NetworkMode.NR_NSA, sim.mode)
        assertEquals(2, sim.cells.size)
        // Already NSA: unchanged.
        val nsa = anchored(level, mode = NetworkMode.NR_NSA)
        assertEquals(nsa, nsa.withNrLeg(AndroidNetwork.NR_CONNECTED, tellsConnected = true))
    }

    @Test
    fun noNrToHaveMakesItLteAndTheLeftLevelGoes() {
        val heard = nr(sinr = 3.0, ta = null)
        for (state in listOf(AndroidNetwork.NR_NONE, AndroidNetwork.NR_RESTRICTED)) {
            val sim = anchored(level, heard, mode = NetworkMode.NR_NSA).withNrLeg(state, tellsConnected = false)
            assertEquals(NetworkMode.LTE, sim.mode)
            // The level without identity goes; the NR cell the phone named stays as a neighbour.
            assertEquals(listOf(CellRole.PRIMARY, CellRole.NEIGHBOUR), sim.cells.map { it.role })
            assertEquals(748, sim.cells.last().pci)
        }
    }

    @Test
    fun notRestrictedIsNoNrOnlyOnAPhoneThatTellsConnected() {
        val nsa = anchored(level, mode = NetworkMode.NR_NSA)
        // A phone that never reports Connected says Not restricted even with NR up: NetMonster's guess stands.
        assertEquals(nsa, nsa.withNrLeg(AndroidNetwork.NR_NOT_RESTRICTED, tellsConnected = false))
        assertEquals(NetworkMode.LTE, nsa.withNrLeg(AndroidNetwork.NR_NOT_RESTRICTED, tellsConnected = true).mode)
        // No state: unchanged.
        assertEquals(nsa, nsa.withNrLeg(null, tellsConnected = true))
    }

    @Test
    fun nrAloneIsLeftToItself() {
        val sa = SimRadio(3, 0, "Vodafone", NetworkMode.NR_SA, listOf(nr(sinr = 9.0, ta = 31, role = CellRole.PRIMARY)))
        assertEquals(sa, sa.withNrLeg(AndroidNetwork.NR_NONE, tellsConnected = true))
    }

    @Test
    fun gsmIsEdgeOrGprsByTheDataRegistration() {
        // Snapdragon 750G on O2 with Wi-Fi calling: NetMonster says GSM (data on IWLAN), the registration EDGE.
        val gsm = SimRadio(3, 0, "FONIC", NetworkMode.GSM, listOf(RadioCell(rat = Rat.GSM, role = CellRole.PRIMARY, arfcn = 1020, pci = 31)), packet = false)
        val edge = gsm.withDataRat(android.telephony.TelephonyManager.NETWORK_TYPE_EDGE)
        assertEquals(true, edge.packet)
        assertEquals(true, edge.egprs)
        assertEquals(false, gsm.withDataRat(android.telephony.TelephonyManager.NETWORK_TYPE_GPRS).egprs)
        assertEquals(gsm, gsm.withDataRat(null))
        // Another technology, or packet state already known: unchanged.
        val lte = anchored()
        assertEquals(lte, lte.withDataRat(android.telephony.TelephonyManager.NETWORK_TYPE_EDGE))
        val gprs = gsm.copy(packet = true, egprs = false)
        assertEquals(gprs, gprs.withDataRat(android.telephony.TelephonyManager.NETWORK_TYPE_EDGE))
    }

    @Test
    fun a2gOr3gCellSaysWhatTheSimIsOnOverATypeOfAnotherTechnology() {
        val gsm = RadioCell(rat = Rat.GSM, role = CellRole.PRIMARY, arfcn = 71, pci = 6)
        val umts = RadioCell(rat = Rat.WCDMA, role = CellRole.PRIMARY, arfcn = 10713, pci = 100)
        val lte = RadioCell(rat = Rat.LTE, role = CellRole.PRIMARY, arfcn = 1300, pci = 429)
        // Helio A22: SIM 1 on a GSM cell, voice only, but Android reports the data SIM's LTE type for it.
        assertEquals(NetworkMode.GSM, modeOf(NetworkMode.LTE, gsm))
        assertEquals(NetworkMode.GSM, modeOf(NetworkMode.LTE_CA, gsm))
        assertEquals(NetworkMode.WCDMA, modeOf(NetworkMode.LTE, umts))
        assertEquals(NetworkMode.WCDMA, modeOf(NetworkMode.GSM, umts))
        // A matching type, or none at all (MIUI): unchanged.
        assertEquals(NetworkMode.GSM, modeOf(NetworkMode.GSM, gsm))
        assertEquals(NetworkMode.GSM, modeOf(NetworkMode.NONE, gsm))
        assertEquals(NetworkMode.NONE, modeOf(NetworkMode.NONE, null))
        // On LTE and NR the type says more than the cell (aggregation, NSA): it is kept.
        assertEquals(NetworkMode.LTE_CA, modeOf(NetworkMode.LTE_CA, lte))
        assertEquals(NetworkMode.NR_NSA, modeOf(NetworkMode.NR_NSA, lte))
        assertEquals(NetworkMode.NR_SA, modeOf(NetworkMode.NR_SA, lte))
        assertEquals(NetworkMode.LTE, modeOf(NetworkMode.LTE, null))
    }

    @Test
    fun aCdmaVoiceLegBesideLteTakesNeitherTheModeNorTheServingPlace() {
        val cdma = RadioCell(rat = Rat.CDMA, role = CellRole.PRIMARY, rssi = -70.0)
        val lte = RadioCell(rat = Rat.LTE, role = CellRole.PRIMARY, pci = 429, arfcn = 66986, rsrp = -95.0)
        val cdmaNeighbour = RadioCell(rat = Rat.CDMA, role = CellRole.NEIGHBOUR, rssi = -80.0)
        // Android registers LTE: the 1x leg goes, by any level, and the SIM stays on LTE.
        val (onLte, lteMode) = servingOf(listOf(cdma, lte, cdmaNeighbour), NetworkMode.LTE)
        assertEquals(lte, onLte.first())
        assertEquals(NetworkMode.LTE, lteMode)
        assertEquals(listOf(lte, cdmaNeighbour), onLte)
        // No type from Android: the LTE cell still serves.
        val (untold, untoldMode) = servingOf(listOf(cdma, lte), NetworkMode.NONE)
        assertEquals(listOf(lte), untold)
        assertEquals(NetworkMode.LTE, untoldMode)
        // On CDMA, or with nothing else registered, the CDMA cell serves.
        assertEquals(NetworkMode.CDMA, servingOf(listOf(cdma), NetworkMode.CDMA).second)
        assertEquals(cdma, servingOf(listOf(cdma, lte), NetworkMode.CDMA).first.first())
        assertEquals(cdma to NetworkMode.CDMA, servingOf(listOf(cdma), NetworkMode.NONE).let { it.first.single() to it.second })
        // Registered on LTE with the CDMA cell alone listed: no serving cell rather than a wrong one.
        val (alone, aloneMode) = servingOf(listOf(cdma), NetworkMode.LTE)
        assertTrue(alone.isEmpty())
        assertEquals(NetworkMode.LTE, aloneMode)
        // A CDMA cell does not override the told type.
        assertEquals(NetworkMode.LTE, modeOf(NetworkMode.LTE, cdma))
    }

    @Test
    fun androidsEvdoSnrLevelIsNoSinr() {
        // getEvdoSnr is a level 0–8, not dB: the 1xEV cell keeps its RSSI and Ec/Io but no SINR.
        val signal = cz.mroczis.netmonster.core.model.signal.SignalCdma(null, null, -75, -4.5, 7)
        val cell = cz.mroczis.netmonster.core.model.cell.CellCdma(
            null, 4132, 64, 12345, null, null, signal, cz.mroczis.netmonster.core.model.connection.PrimaryConnection(), 1, null,
        )
        val read = toRadioCell(cell)!!
        assertEquals(Rat.EVDO, read.rat)
        assertEquals(-75.0, read.rssi!!, 1e-9)
        assertEquals(-4.5, read.rsrq!!, 1e-9)
        assertNull(read.sinr)
    }

    @Test
    fun aggregatedCarriersKeepTheSourcesOrder() {
        // QMI lists them by SCell index (B3, B20, B28 on vodafone.de); the strongest is a different one each round.
        fun carrier(arfcn: Int, rsrp: Double) = RadioCell(rat = Rat.LTE, role = CellRole.SECONDARY, pci = arfcn % 300, arfcn = arfcn, rsrp = rsrp)
        fun neighbour(pci: Int, rsrp: Double) = RadioCell(rat = Rat.LTE, role = CellRole.NEIGHBOUR, pci = pci, arfcn = 100, rsrp = rsrp)
        val listed = listOf(
            neighbour(232, -105.0), carrier(1801, -104.0), carrier(6300, -98.6), neighbour(264, -100.7),
            RadioCell(rat = Rat.LTE, role = CellRole.PRIMARY, pci = 223, arfcn = 100, rsrp = -99.1), carrier(9460, -101.1),
        )
        val ordered = listed.ordered()
        assertEquals(listOf(100, 1801, 6300, 9460, 100, 100), ordered.map { it.arfcn })
        assertEquals(listOf(223, 264, 232), ordered.filter { it.role != CellRole.SECONDARY }.map { it.pci })
    }

    @Test
    fun theCarriersAreCountedOnlyWhileAConnectionIsUp() {
        val network = AndroidNetwork(bandwidthsKhz = listOf(20_000, 10_000, 10_000, 10_000))
        assertEquals(4, anchored().withNetwork(network, linked = true, tellsConnected = false).carriers)
        // An idle SIM still reports its last connection's carriers (Pixel 9, Telekom): ignored.
        assertNull(anchored().withNetwork(network, linked = false, tellsConnected = false).carriers)
        assertNull(anchored().withNetwork(AndroidNetwork(bandwidthsKhz = listOf(20_000)), linked = true, tellsConnected = false).carriers)
        assertTrue(anchored().withNetwork(AndroidNetwork(emergencyOnly = true), linked = false, tellsConnected = false).limited)
    }
}
