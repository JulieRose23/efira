package com.efira.app.modem

import com.efira.app.modem.qc.RootFailure
import com.efira.app.modem.unisoc.UnisocSource
import org.junit.Assert.assertEquals
import org.junit.Test

/** The family the root path reads, and what it does when a helper fails. */
class ModemFamilyTest {
    @Test
    fun theFamiliesInTheirOrder() {
        assertEquals(SourceKind.SHANNON, familyOf({ true }, { true }, { true }))
        assertEquals(SourceKind.MEDIATEK, familyOf({ false }, { true }, { true }))
        assertEquals(SourceKind.UNISOC, familyOf({ false }, { false }, { true }))
        assertEquals(SourceKind.QUALCOMM, familyOf({ false }, { false }, { false }))
        // Later tests are not asked once one answers.
        assertEquals(SourceKind.SHANNON, familyOf({ true }, { error("asked") }, { error("asked") }))
    }

    @Test
    fun aRuledOutUnisocPhoneIsReadAsQualcomm() {
        // A T606 phone's platform, before and after its declaration ruled the modem out.
        assertEquals(SourceKind.UNISOC, familyOf({ false }, { false }, { UnisocSource.likely(false, null, "ums9230") }))
        assertEquals(SourceKind.QUALCOMM, familyOf({ false }, { false }, { UnisocSource.likely(true, null, "ums9230") }))
    }

    @Test
    fun onlyAUnisocRuleOutMovesOnToTheNextFamily() {
        assertEquals(AfterRootFailure.OTHER_FAMILY, afterRootFailure(SourceKind.UNISOC, true, RootFailure.Reason.NO_HELPER))
        // No helper on a phone whose family stands: Android's readings.
        assertEquals(AfterRootFailure.GIVE_UP, afterRootFailure(SourceKind.QUALCOMM, false, RootFailure.Reason.NO_HELPER))
        assertEquals(AfterRootFailure.GIVE_UP, afterRootFailure(SourceKind.UNISOC, false, RootFailure.Reason.NO_HELPER))
        assertEquals(AfterRootFailure.GIVE_UP, afterRootFailure(SourceKind.SHANNON, false, RootFailure.Reason.NO_HELPER))
        assertEquals(AfterRootFailure.GIVE_UP, afterRootFailure(SourceKind.UNISOC, false, RootFailure.Reason.NO_ROOT))
        // A rule-out earlier in the run does not make another family's failure a move.
        assertEquals(AfterRootFailure.GIVE_UP, afterRootFailure(SourceKind.QUALCOMM, true, RootFailure.Reason.NO_HELPER))
        assertEquals(AfterRootFailure.RETRY, afterRootFailure(SourceKind.QUALCOMM, false, RootFailure.Reason.LOST))
        assertEquals(AfterRootFailure.RETRY, afterRootFailure(SourceKind.UNISOC, false, RootFailure.Reason.BUSY))
    }

    @Test
    fun aRootedUnisocPhoneForcesThroughRootsShell() {
        assertEquals(true, rootShellForcing(false, false) { SourceKind.UNISOC })
        // Without root: Shizuku's shell.
        assertEquals(false, rootShellForcing(false, true) { SourceKind.UNISOC })
        // Other rooted families: their own root path.
        assertEquals(false, rootShellForcing(false, false) { SourceKind.QUALCOMM })
        assertEquals(false, rootShellForcing(false, false) { SourceKind.MEDIATEK })
        // A Shannon phone without the menu, whatever else holds; the family is not asked.
        assertEquals(true, rootShellForcing(true, true) { error("asked") })
        assertEquals(true, rootShellForcing(true, false) { error("asked") })
    }
}
