package com.efira.app.modem.sec

import com.efira.app.modem.BandFamily
import com.efira.app.modem.Rat
import com.efira.app.modem.CellLock
import com.efira.app.modem.PlmnLock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Test

/** The engineering menu's screens as a Shannon modem draws them (lines as read off an Exynos 5400). */
class ShannonMenuTest {
    @Test
    fun linesAreReadByTheirNamesAndMarks() {
        assertEquals("Multi Band Selection", EngLine(2, "1)Multi Band Selection").label)
        assertEquals("LTE Cell Forbid", EngLine(11, "10)LTE Cell Forbid").label)
        val ticked = EngLine(4, "4)LTE_3[*]")
        assertEquals("LTE_3", ticked.label)
        assertEquals(true, ticked.checked)
        assertEquals(false, EngLine(17, "17)LTE_23").checked)
        assertEquals(false, EngLine(6, "2)NR SA [ ]").checked)
        assertEquals("NR SA", EngLine(6, "2)NR SA [ ]").label)
        // The cell lock's band list has no keys, only marks.
        assertEquals("LTE 3", EngLine(4, "LTE 3 [*]").label)
        assertEquals(true, EngLine(4, "LTE 3 [*]").checked)
        // Not items: a notice, a rule, a title.
        assertNull(EngLine(0, "Notice! Manual Mode is SET").checked)
        assertNull(EngLine(2, "=========================").checked)
        assertNull(EngLine(1, "[SIM1] Network Setting").checked)

        val screen = EngScreen(listOf(EngLine(0, "Notice! Manual Mode is SET"), EngLine(2, "[SIM1] Network Setting"), EngLine(3, "1)Multi Band Selection")), 1, false)
        assertEquals("[SIM1] Network Setting", screen.title)
        assertEquals(3, screen.item("multi band selection")?.number)
        assertNull(screen.item("Band"))
    }

    /** The same menu over the modem's diagnostic port, keys in brackets (lines as read off an Exynos 5400). */
    @Test
    fun linesOverTheDiagnosticPortAreReadTheSameWay() {
        assertEquals("SIM 1", EngLine(3, "[1]SIM 1").label)
        assertEquals(false, EngLine(3, "[1]SIM 1").checked)
        assertEquals("LTE Cell Forbid", EngLine(11, "[A]LTE Cell Forbid").label)
        val ticked = EngLine(6, "[2]NR SA [*]")
        assertEquals("NR SA", ticked.label)
        assertEquals(true, ticked.checked)
        assertEquals(false, EngLine(11, "[7]NB LTE [ ]").checked)
        assertEquals("Reset(default NR NV)", EngLine(4, "[1]Reset(default NR NV)").label)
        // A title, a value, a lock form's band line (no key, only its mark).
        assertNull(EngLine(1, "[SIM1] Network Setting").checked)
        assertNull(EngLine(2, "NR: SA+NSA(0x11)").checked)
        assertEquals(false, EngLine(15, "LTE 20 [ ]").checked)
        assertEquals("LTE 20", EngLine(15, "LTE 20 [ ]").label)
        // Only a line with a key can be picked over the port.
        assertEquals(false, EngLine(15, "LTE 20 [ ]").keyed)
        assertEquals(true, EngLine(17, "[D]NR_28[*]").keyed)
        assertEquals("NR_28", EngLine(17, "[D]NR_28[*]").label)
        assertEquals(true, EngLine(3, "1)SIM 1").keyed)

        val sims = EngScreen(listOf(EngLine(1, "Select SIM"), EngLine(2, "============================="), EngLine(3, "[1]SIM 1"), EngLine(5, "[2]SIM 2")), -1, false)
        assertEquals(5, sims.lines.firstOrNull { it.label.equals("SIM 2", ignoreCase = true) }?.number)
        val modes = EngScreen(listOf(EngLine(1, "[SIM1] NR MODE SETTING"), EngLine(5, "[2]Disable"), EngLine(19, "[C]Disable")), -1, false)
        assertEquals(5, modes.item("Disable")?.number)

        val bands = listOf(
            "[SIM1] Multi Band Selection", "Manual Mode : OFF", "Default Setting:", "  SA :  1  2  3  5  7  8  12", "  14  20  25  26  28  29  30",
            "  NSA :  3  28  78", "  LTE :  1  3  7  8  20", "  WCDMA :  I_2100  VIII_900", "  GSM :  850  900  1800", "  1900",
        )
        val lists = ShannonForcing.parseLists(bands)
        assertEquals(setOf(1, 2, 3, 5, 7, 8, 12, 14, 20, 25, 26, 28, 29, 30), lists[BandFamily.NR_SA])
        assertEquals(setOf(3, 28, 78), lists[BandFamily.NR_NSA])
        assertEquals(setOf(1, 3, 7, 8, 20), lists[BandFamily.LTE])
        assertEquals(setOf(1, 8), lists[BandFamily.WCDMA])
        assertEquals(setOf(850, 900, 1800, 1900), lists[BandFamily.GSM])
    }

    /** A lock noted from one kind of record is not compared with another (the menu switched to the diagnostic port). */
    @Test
    fun lockSignaturesKnowTheirRecord() {
        assertEquals(1, ShannonForcing.recordKind("0/255/-1/-1|"))
        assertEquals(2, ShannonForcing.recordKind("nv 0/3/65535/6300|"))
        assertEquals(0, ShannonForcing.recordKind("-|156510"))
        assertEquals(0, ShannonForcing.recordKind("-|"))
    }

    /** A lock of a technology that is off needs no modem restart to be let go of, but for one with a PCI. */
    @Test
    fun aLockIsInTheWayOnlyOfItsTechnology() {
        val none = "0/255/-1/-1|"
        val lte = "1/3/65535/350|"
        val both = Rat.entries.toSet()
        assertTrue(ShannonForcing.lockInWay(lte, none, setOf(Rat.LTE)))
        assertFalse(ShannonForcing.lockInWay(lte, none, setOf(Rat.NR)))
        assertFalse(ShannonForcing.lockInWay(lte, lte, both))
        // The modem keeps one PCI for both SIMs: the other SIM's LTE is held to it as well.
        assertTrue(ShannonForcing.lockInWay("1/3/207/350|", none, setOf(Rat.NR)))
        assertTrue(ShannonForcing.lockInWay("0/255/-1/-1|156510", none, setOf(Rat.NR)))
        assertFalse(ShannonForcing.lockInWay("0/255/-1/-1|156510", none, setOf(Rat.LTE, Rat.GSM)))
        assertTrue(ShannonForcing.lockInWay("nv 1/3/65535/350||channels 350,3200", "nv 0/3/65535/350|", setOf(Rat.LTE)))
        assertFalse(ShannonForcing.lockInWay("nv 1/3/65535/350||channels 350,3200", "nv 0/3/65535/350|", setOf(Rat.NR)))
        assertTrue(ShannonForcing.lockInWay("0/255/-1/-1||3G 10588", none, setOf(Rat.WCDMA)))
        assertFalse(ShannonForcing.lockInWay("0/255/-1/-1||3G 10588", none, setOf(Rat.LTE, Rat.NR)))
    }

    /** The lock records as the vendor RIL gave them on the Pixel 9: a cell, a whole channel, and no lock. */
    @Test
    fun theLockIsReadFromTheModemsRecord() {
        assertEquals(CellLock(6300, 311), ShannonForcing.lteLock(intArrayOf(1, 3, 311, 6300, 65535, 65535, 0)))
        assertEquals(CellLock(2850, -1), ShannonForcing.lteLock(intArrayOf(1, 3, 65535, 2850, 65535, 65535, 0)))
        assertNull(ShannonForcing.lteLock(intArrayOf(0, 255, -1, -1, -1, -1, -1)))
        // Mode 1 with no channel (SIM 2, in service on its own cell): no lock either.
        assertNull(ShannonForcing.lteLock(intArrayOf(1, 3, 65535, -1, 65535, 65535, 0)))
        // SIM 2 while SIM 1 is locked to 100/477: the modem's one PCI, written with channel 65535 (in no band).
        assertNull(ShannonForcing.lteLock(intArrayOf(1, 3, 477, 65535, 65535, 65535, 0)))
        // The menu's "Freq Lock Reset" leaves the record unchanged: still a lock.
        assertEquals(CellLock(1300, 429), ShannonForcing.lteLock(intArrayOf(1, 3, 429, 1300, 65535, 65535, 0)))
        assertNull(ShannonForcing.lteLock(IntArray(0)))
    }

    /** The NR SA lock is what its form holds (screens as drawn on the Pixel 9): a channel there is a lock. */
    @Test
    fun theNrLockIsReadOffItsForm() {
        val channel = ShannonForcing.fieldValue(listOf("Notice! Manual Mode is SET", "[SIM1] Freq Set Freq", "Input ARFCN to lock", ": 156510", "Delete"))
        assertEquals(156510L, channel)
        assertEquals(-1L, ShannonForcing.fieldValue(listOf("[SIM1] Freq Set PSCPCI", "Please input PCI to lock", ": -1", "Delete")))
        assertEquals(CellLock(156510, -1), ShannonForcing.nrLock(channel, -1))
        assertEquals(CellLock(431070, 85), ShannonForcing.nrLock(431070, 85))
        // 65535 is not a cell PCI: locks the channel, but the modem finds nothing on it.
        assertEquals(CellLock(636666, -1), ShannonForcing.nrLock(636666, 65535))
        // The form when never used, and after the lock is released.
        assertNull(ShannonForcing.nrLock(0, -1))
        assertNull(ShannonForcing.nrLock(null, null))
    }

    /** Android's network selection as a PLMN lock: the code is MCC and MNC together. */
    @Test
    fun theNetworkSelectionIsReadFromItsCode() {
        assertEquals(PlmnLock(true, 262, 1, 2), ShannonForcing.plmnLock(true, "26201"))
        assertEquals("262 01", ShannonForcing.plmnLock(true, "26201").toString())
        assertEquals("310 030", ShannonForcing.plmnLock(true, "310030").toString())
        assertEquals(false, ShannonForcing.plmnLock(false, "").manual)
        // The modem chooses: a code left from an earlier selection doesn't make it a lock.
        assertEquals(false, ShannonForcing.plmnLock(false, "26202").manual)
        // Manual, but Android doesn't say which network.
        assertEquals(true, ShannonForcing.plmnLock(true, "").manual)
    }

    @Test
    fun bandsAreReadAsTheMenuWritesThem() {
        assertEquals(3, ShannonForcing.bandNumber(BandFamily.LTE, "LTE_3"))
        assertEquals(78, ShannonForcing.bandNumber(BandFamily.NR_SA, "NR_78"))
        assertEquals(257, ShannonForcing.bandNumber(BandFamily.NR_NSA, "NSA_257"))
        assertEquals(8, ShannonForcing.bandNumber(BandFamily.WCDMA, "WCDMA_VIII_900"))
        assertEquals(1, ShannonForcing.bandNumber(BandFamily.WCDMA, "I_2100"))
        assertEquals(1800, ShannonForcing.bandNumber(BandFamily.GSM, "GSM_1800"))
        assertEquals(20, ShannonForcing.bandNumber(BandFamily.LTE, "20"))
        assertNull(ShannonForcing.bandNumber(BandFamily.LTE, "set ALL"))
        assertNull(ShannonForcing.bandNumber(BandFamily.LTE, "Reset"))
    }

    @Test
    fun theListsUnderTheSettingAreRead() {
        val lines = listOf(
            "[SIM1] Multi Band Selection", "8)Done", "Manual Mode : OFF", "Default Setting:",
            "  SA :  1  2  3  5  7  8  12", "  14  20  78  257", "  NSA :  1  28  78",
            "  LTE :  1  3  7", "  8  20", "  WCDMA :  I_2100  VIII_900", "  GSM :  900  1800", "  NB :  23  255",
        )
        val lists = ShannonForcing.parseLists(lines)
        assertEquals(setOf(1, 2, 3, 5, 7, 8, 12, 14, 20, 78, 257), lists[BandFamily.NR_SA])
        assertEquals(setOf(1, 28, 78), lists[BandFamily.NR_NSA])
        assertEquals(setOf(1, 3, 7, 8, 20), lists[BandFamily.LTE])
        assertEquals(setOf(1, 8), lists[BandFamily.WCDMA])
        assertEquals(setOf(900, 1800), lists[BandFamily.GSM])
        // NB-IoT is not one of the app's technologies.
        assertEquals(5, lists.size)

        // LTE off: its list is gone, and NR NSA's is empty with it (as the Pixel 9 shows it).
        val off = ShannonForcing.parseLists(listOf(
            "Manual Mode : ON", "Current Setting:", "SA :  1  2  3  5  7  8  12", "260  261", "NSA :",
            "WCDMA :  I_2100  VIII_900", "GSM :  850  900  1800", "1900",
        ))
        assertEquals(setOf(1, 2, 3, 5, 7, 8, 12, 260, 261), off[BandFamily.NR_SA])
        assertEquals(null, off[BandFamily.NR_NSA])
        assertEquals(null, off[BandFamily.LTE])
        assertEquals(setOf(850, 900, 1800, 1900), off[BandFamily.GSM])
    }

    /** With LTE off the modem ticks "NR NSA" itself and refuses "Done", so every choice goes through the NSA list. */
    @Test
    fun withLteOffEveryChoiceGoesThroughTheNsaList() {
        // Pixel 9 SIM 2 with LTE off and NSA empty, adding n3 to NR SA (previously refused).
        val saOnly = ShannonForcing.parseLists(listOf("Manual Mode : ON", "Current Setting:", "SA :  1  28  78", "NSA :"))
        val addN3 = ShannonForcing.bandChanges(mapOf(BandFamily.NR_SA to setOf(1, 3, 28, 78)), saOnly)
        assertEquals(setOf(1, 3, 28, 78), addN3[BandFamily.NR_SA])
        assertEquals(emptySet<Int>(), addN3[BandFamily.NR_NSA])
        assertEquals(BandFamily.NR_NSA, addN3.keys.last())
        // Turning LTE off now: NSA goes with it, after it.
        val withLte = mapOf(BandFamily.LTE to setOf(1, 3, 20), BandFamily.NR_SA to setOf(1, 28, 78), BandFamily.NR_NSA to setOf(1, 28, 78))
        val lteOff = ShannonForcing.bandChanges(mapOf(BandFamily.NR_NSA to setOf(78), BandFamily.LTE to emptySet()), withLte)
        assertEquals(listOf(BandFamily.LTE, BandFamily.NR_NSA), lteOff.keys.toList())
        assertEquals(emptySet<Int>(), lteOff[BandFamily.NR_NSA])
        // LTE on, or turned back on now: the NSA list as wanted, or untouched.
        assertNull(ShannonForcing.bandChanges(mapOf(BandFamily.NR_SA to setOf(1, 3)), withLte)[BandFamily.NR_NSA])
        val lteBack = mapOf(BandFamily.LTE to setOf(1, 3, 20), BandFamily.NR_NSA to setOf(1, 28, 78))
        assertEquals(lteBack, ShannonForcing.bandChanges(lteBack, saOnly))
    }

    /**
     * An Exynos 5300 on firmware g5300o of 2026-08 has no "Multi Band Selection": "Band Selection" and "Band Disable"
     * instead (screen as journaled). The forbid lists are not band pages; a page drawn only in part is no such menu.
     */
    @Test
    fun aMenuWithoutTheBandPageIsToldFromAPartialOne() {
        val texts = listOf(
            "[SIM1] Network Setting", "1)Band Selection", "2)Band Disable", "3)NR MODE SETTING", "4)NR T-PUT", "5)NR SILENCE MODE",
            "6)Frequency Lock", "7)LTE Band Forbid", "8)LTE TAC Forbid", "9)Frequency Forbid", "10)LTE Cell Forbid",
        )
        val other = EngScreen(texts.mapIndexed { index, text -> EngLine(index + 1, text) }, 1, false)
        assertEquals(true, ShannonForcing.noBandPage(other))
        assertEquals(listOf("Band Selection", "Band Disable"), ShannonForcing.bandPages(other))

        val known = EngScreen(listOf(EngLine(1, "[SIM1] Network Setting"), EngLine(2, "1)Multi Band Selection"), EngLine(3, "2)NR MODE SETTING"), EngLine(4, "3)Frequency Lock")), 1, false)
        assertEquals(false, ShannonForcing.noBandPage(known))
        val partial = EngScreen(listOf(EngLine(1, "[SIM1] Network Setting")), 1, false)
        assertEquals(false, ShannonForcing.noBandPage(partial))
    }
}
