package com.efira.app.ui.modem

import com.efira.app.modem.CellRole
import com.efira.app.modem.RadioCell
import com.efira.app.modem.Rat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** 1xRTT Data's "SID / NID": the SID only where the cell carries one, never a network's MNC. */
class CdmaPagesTest {
    @Test
    fun theSidIsNoMnc() {
        // With the network known (MCC and MNC), the SID is not in the cell.
        assertNull(sidOf(RadioCell(Rat.CDMA, CellRole.PRIMARY, mcc = "310", mnc = "004", tac = 64)))
        // Without it, the sources put the SID in the MNC's place.
        assertEquals("4132", sidOf(RadioCell(Rat.CDMA, CellRole.PRIMARY, mnc = "4132", tac = 64)))
        assertNull(sidOf(RadioCell(Rat.EVDO, CellRole.PRIMARY)))
    }
}
