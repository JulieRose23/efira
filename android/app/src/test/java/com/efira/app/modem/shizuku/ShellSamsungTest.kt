package com.efira.app.modem.shizuku

import com.efira.app.modem.CellRole
import com.efira.app.modem.ModemJournal
import com.efira.app.modem.NetworkMode
import com.efira.app.modem.RadioCell
import com.efira.app.modem.RadioSnapshot
import com.efira.app.modem.Rat
import com.efira.app.modem.Reading
import com.efira.app.modem.SimRadio
import com.efira.app.modem.SourceKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** The `ModemServiceMode:I` reader: complete screens only, freshness, the journal, and the capture for the archive. */
class ShellSamsungTest {
    private val sec = 1_797_762_380L

    @Before
    fun clearTrace() = ServiceModeTrace.reset()

    private fun reading(now: Long, vararg sims: SimRadio) = Reading.Cells(RadioSnapshot(SourceKind.SHIZUKU, takenAt = now, sims = sims.toList()))

    private val s26Sim = SimRadio(
        2, 1, "Test", NetworkMode.NR_SA,
        listOf(RadioCell(Rat.NR, CellRole.PRIMARY, mcc = "262", mnc = "02", pci = 586, arfcn = 372_750, band = 3, rsrp = -86.0)),
    )

    @Test
    fun aScreenFedRowByRowGivesOneReportAndOneJournalLine() {
        var now = sec * 1_000L
        val reader = ShellSamsung(clock = { now })
        val journalBefore = ModemJournal.recent().count { it.text.startsWith("Samsung ServiceMode") }
        // Row by row: nothing is reported while the screen is incomplete.
        for (line in ServiceModeScreens.log(ServiceModeScreens.S_NR_SA_N41, sec)) {
            reader.onLine(line)
            assertNull(reader.fresh(now))
        }
        now += ServiceModeLog.QUIET_MS
        val report = reader.fresh(now)!!
        assertEquals(15.0, report.nr!!.sinr!!, 0.0)
        val lines = ModemJournal.recent().filter { it.text.startsWith("Samsung ServiceMode") }.drop(journalBefore)
        assertEquals(listOf("Samsung ServiceMode: NR SA"), lines.map { it.text })
        assertTrue(reader.status!!, reader.status!!.contains("n41+n41 · RSRP RSRQ SINR width SCS Tx CA"))

        // The next screen's first rows do not replace the complete report.
        val next = ServiceModeScreens.log(ServiceModeScreens.S26_NR_SA_EARLIER, sec + 1)
        now = (sec + 1) * 1_000L
        reader.onLine(next[0])
        reader.onLine(next[1])
        assertEquals(15.0, reader.fresh(now)!!.nr!!.sinr!!, 0.0)
        for (line in next.drop(2)) reader.onLine(line)
        now += ServiceModeLog.QUIET_MS
        assertEquals(26.0, reader.fresh(now)!!.nr!!.sinr!!, 0.0)
        // Another cell of the same technology is no news for the journal.
        assertEquals(1, ModemJournal.recent().filter { it.text.startsWith("Samsung ServiceMode") }.drop(journalBefore).size)
    }

    @Test
    fun aScreenWhoseRowsComeLateIsNotCutShort() {
        // The phone is busy: the rows, logged within milliseconds, reach the reader a second later and one by one.
        var now = sec * 1_000L + 1_000
        val reader = ShellSamsung(clock = { now })
        for (line in ServiceModeScreens.log(ServiceModeScreens.E_LTE_ENDC_LOADED, sec)) {
            reader.onLine(line)
            assertNull(reader.fresh(now))
            now += 10
        }
        now += ServiceModeLog.QUIET_MS
        assertEquals(setOf(1, 2), reader.fresh(now)!!.secondaries.keys)
    }

    @Test
    fun staleReplayMenuAndOnDestroy() {
        var now = (sec + 30) * 1_000L
        val reader = ShellSamsung(clock = { now })
        // A screen replayed from the buffer, 30 s old, is not reported.
        for (line in ServiceModeScreens.log(ServiceModeScreens.S26_NR_SA, sec)) reader.onLine(line)
        now += ServiceModeLog.QUIET_MS
        assertNull(reader.fresh(now))
        assertTrue(ServiceModeTrace.text()!!.contains("no report because: stale"))

        // Fresh page, then the SIM menu: the menu ends the report.
        for (line in ServiceModeScreens.log(ServiceModeScreens.S26_NR_SA, sec + 30)) reader.onLine(line)
        now += ServiceModeLog.QUIET_MS
        assertTrue(reader.active)
        for (line in ServiceModeScreens.log(ServiceModeScreens.S26_MENU, sec + 31)) reader.onLine(line)
        now = (sec + 31) * 1_000L + ServiceModeLog.QUIET_MS
        assertNull(reader.fresh(now))
        assertEquals(ServiceModeKind.MENU, reader.reading(now).kind)
        assertTrue(ServiceModeTrace.text()!!.contains("no report because: menu"))

        // A page again, then onDestroy: gone at once.
        for (line in ServiceModeScreens.log(ServiceModeScreens.S26_NR_SA, sec + 32)) reader.onLine(line)
        now = (sec + 32) * 1_000L + ServiceModeLog.QUIET_MS
        assertTrue(reader.reading(now).fresh)
        reader.onLine(ServiceModeScreens.destroyed(sec + 33))
        now = (sec + 33) * 1_000L
        assertFalse(reader.reading(now).fresh)
        // The closed screen's kind is gone with it; when it was last heard is not.
        assertNull(reader.reading(now).kind)
        assertEquals((sec + 32) * 1_000L, reader.reading(now).rowAt)

        // Fresh reports expire after FRESH_MS.
        for (line in ServiceModeScreens.log(ServiceModeScreens.S26_NR_SA, sec + 34)) reader.onLine(line)
        now = (sec + 34) * 1_000L + ServiceModeLog.QUIET_MS
        assertTrue(reader.active)
        now += ShellSamsung.FRESH_MS
        assertFalse(reader.active)
    }

    @Test
    fun applyMergesIntoTheMatchingSimAndSaysWhichOne() {
        var now = sec * 1_000L
        val reader = ShellSamsung(clock = { now })
        for (line in ServiceModeScreens.log(ServiceModeScreens.S26_NR_SA, sec)) reader.onLine(line)
        now += 500
        val other = s26Sim.copy(subscriptionId = 1, slot = 0, cells = listOf(RadioCell(Rat.NR, CellRole.PRIMARY, mcc = "262", mnc = "02", pci = 12, arfcn = 372_750)))
        val merged = reader.apply(reading(now, other, s26Sim))
        assertEquals(19.0, merged.snapshot.sims[1].primary!!.sinr!!, 0.0)
        assertNull(merged.snapshot.sims[0].primary!!.sinr)
        assertEquals(ServiceModeReading(true, 1, ServiceModeKind.SNAPDRAGON_NR, merged = true, rowAt = sec * 1_000L), reader.reading(now))
        assertTrue(ServiceModeTrace.text()!!.contains("into SIM 2"))
    }

    @Test
    fun captureHoldsTheLastScreenMaskedAndCut() {
        var now = sec * 1_000L
        val reader = ShellSamsung(clock = { now })
        // Before any row: the archive says so.
        ServiceModeTrace.readerStarted(now)
        assertTrue(ServiceModeTrace.text()!!.contains("no report because: no rows"))

        val long = ServiceModeScreens.S_LTE_NSA + (1..200).map { "FILLER ROW $it " + "x".repeat(80) }
        for (line in ServiceModeScreens.log(long, sec)) reader.onLine(line)
        now += ServiceModeLog.QUIET_MS
        assertNotNull(reader.fresh(now))
        val text = ServiceModeTrace.text()!!
        assertTrue(text.contains("kind: SNAPDRAGON_LTE, rows: 160"))
        assertTrue(text.contains("| GUTI:420-4-180-a0-********"))
        assertFalse(text.contains("1234abc"))
        assertTrue(text.contains("  NR ARFCN=528996"))
        assertTrue(text.contains("  PUCCH Tx=23.0 dBm"))
        assertTrue(text.contains("  NR_BLER: 0.00"))
        assertTrue(text.lines().filter { it.startsWith("| ") }.all { it.length <= 2 + 64 })
        assertEquals(1, text.split("== last screen ==").size - 1)

        // Window events go to the same file and survive the reader.
        reader.stop()
        ServiceModeTrace.window("error", "no_sim_row: SIM 2 row not found [displays 0,7, ours 7: no text]")
        assertTrue(ServiceModeTrace.text()!!.contains("error: "))
        assertTrue(ServiceModeTrace.text()!!.contains("| GUTI:420-4-180-a0-********"))
        // A window error's detail joins a page's first rows: its GUTI is masked too.
        ServiceModeTrace.window("error", "other_sim: *#0011# shows SIM 1 [EMM(registered-0) TAC(4321) / GUTI:311-480-84fa-8a-1234abcd / LTE RRC:CONN]")
        val masked = ServiceModeTrace.text()!!
        assertTrue(masked.contains("GUTI:311-480-84fa-8a-******** / LTE RRC:CONN"))
        assertFalse(masked.contains("1234abcd"))
    }
}
