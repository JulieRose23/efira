package com.efira.app.modem.log

import com.efira.app.modem.CellRole
import com.efira.app.modem.NetworkMode
import com.efira.app.modem.Rat
import com.efira.app.modem.SourceKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** A reading of another recorder's decoded values: what its JSON says, and nothing where it says nothing. */
class RecordedReadingTest {
    private val told = """{"sims": [{"slot": 1, "carrier": "Net", "mode": "NR_NSA", "cells": [
        {"rat": "LTE", "role": "PRIMARY", "mcc": "262", "mnc": "01", "tac": 1000, "id": 10597059, "pci": 51, "arfcn": 1300, "band": 3, "khz": 20000, "rsrp": -80.5, "cqi": 11.6},
        {"rat": "NR", "role": "SECONDARY", "pci": 700, "arfcn": 640000, "band": 78, "beam": 4},
        {"rat": "WLAN", "role": "SECONDARY", "pci": 1}, {"rat": "LTE", "role": "LISTED", "pci": 2}],
        "stats": {"exact": 1, "ms": 1000, "carriers": [{"slot": 0, "earfcn": 1300, "pci": 51, "state": 2, "tb": 0, "mbps_sched": 12.5}]}}]}"""

    @Test
    fun theCellsAndTheStatisticsAreTheOnesTold() {
        val reading = RecordedReading.of(5_000, told)!!
        assertEquals(SourceKind.RECORDED, reading.snapshot.source)
        assertEquals(5_000L, reading.snapshot.takenAt)
        val sim = reading.snapshot.sims.single()
        assertEquals(listOf<Any?>(1, "Net", NetworkMode.NR_NSA), listOf(sim.slot, sim.carrier, sim.mode))
        assertEquals("a cell of an unknown technology or role is left out", listOf(Rat.LTE to CellRole.PRIMARY, Rat.NR to CellRole.SECONDARY), sim.cells.map { it.rat to it.role })
        val cell = sim.primary!!
        assertEquals(listOf<Any?>("262", "01", 1000, 10_597_059L, 51, 1300, 3, 20_000, -80.5, 12), listOf(cell.mcc, cell.mnc, cell.tac, cell.cellId, cell.pci, cell.arfcn, cell.band, cell.bandwidthKhz, cell.rsrp, cell.cqi))
        assertNull("not told: not known", cell.rsrq)
        assertNull(cell.sinr)
        assertEquals(12.5, sim.diag!!.totalMbps, 0.0)
        assertTrue(reading.stats.getValue(1).contains("\"exact\":1"))
    }

    @Test
    fun withoutASimThereIsNoReading() {
        assertNull(RecordedReading.of(0, "{}"))
        assertNull(RecordedReading.of(0, """{"sims": []}"""))
    }

    @Test
    fun aRecordersLogHasSignallingButNothingToForce() {
        assertTrue(SourceKind.RECORDED.rooted)
        assertFalse(SourceKind.RECORDED.forcible)
    }
}
