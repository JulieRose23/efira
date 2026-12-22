package com.efira.app.ui.modem

import com.efira.app.modem.CellRole
import com.efira.app.modem.NetworkMode
import com.efira.app.modem.RadioCell
import com.efira.app.modem.Rat
import com.efira.app.modem.ResolvedCell
import com.efira.app.modem.ResolvedSim
import com.efira.app.modem.SimRadio
import com.efira.app.modem.qc.DiagStats
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

/** SA carriers: which one is the PCell, whether or not the modem names it. */
class NrCarriersTest {
    private fun carriers(pcells: List<Boolean?>): List<Pair<String, Int>> {
        val nr = pcells.mapIndexed { index, pcell -> """{"cc":$index,"pcell":$pcell,"pci":${700 + index},"arfcn":${641760 - index}}""" }
        val diag = DiagStats.parse(JSONObject("""{"ok":true,"ms":1000,"carriers":[],"nr":[${nr.joinToString(",")}]}"""))
        val cell = RadioCell(rat = Rat.NR, role = CellRole.PRIMARY, pci = 999, arfcn = 1, band = 78)
        val sim = SimRadio(3, 0, "Telekom.de", NetworkMode.NR_SA, listOf(cell), diag = diag)
        return nrCarriers(ResolvedSim(sim, null, ResolvedCell(cell, null), emptyList(), emptyList())).mapIndexed { index, c -> nrTitle(c, index) to c.pci }
    }

    @Test
    fun nrDcsPscellHasItsTitleAndTheScellsCountOn() {
        val nr = listOf(
            """{"cc":0,"pcell":true,"pci":522,"arfcn":647328}""", """{"cc":1,"pcell":false,"pci":955,"arfcn":2070933,"scg":true}""",
            """{"cc":2,"pcell":false,"pci":955,"arfcn":2074267,"scg":true}""", """{"cc":3,"pcell":false,"pci":955,"arfcn":2075934,"scg":true}""",
        )
        val carriers = DiagStats.parse(JSONObject("""{"ok":true,"ms":1000,"carriers":[],"nr":[${nr.joinToString(",")}]}""")).nr
        assertEquals(listOf("PCell", "SCell 1", "SCell 2", "SCell 3"), nrTitles(carriers))
        // An NR leg beside LTE.
        assertEquals(listOf("PSCell", "SCell 1", "SCell 2", "SCell 3"), nrTitles(carriers, leg = true))
        val marked = carriers.map { if (it.arfcn == 2_074_267L) it.copy(pscell = true) else it }
        assertEquals(listOf("PCell", "SCell 1", "PSCell", "SCell 2"), nrTitles(marked))
    }

    @Test
    fun aMatrixHasFiveCarriersInALineAndTheRestBelow() {
        assertEquals(listOf(1), carrierBlocks(1))
        assertEquals(listOf(5), carrierBlocks(5))
        assertEquals(listOf(5, 1), carrierBlocks(6))
        // NR-DC on Verizon: n77 and seven n261.
        assertEquals(listOf(5, 3), carrierBlocks(8))
        assertEquals(listOf(5, 5), carrierBlocks(10))
        assertEquals(listOf(5, 5, 5, 1), carrierBlocks(16))
        // A narrow page.
        assertEquals(listOf(4), carrierBlocks(4, line = 4))
        assertEquals(listOf(4, 1), carrierBlocks(5, line = 4))
        assertEquals(listOf(4, 4), carrierBlocks(8, line = 4))
    }

    @Test
    fun theFirstCarrierNotNamedAnScellIsThePcellWhereNoneIsNamed() {
        // QMI's serving cell (PCI 999) matches none: the first carrier is taken as the PCell, as on other pages.
        assertEquals(listOf("PCell" to 700, "SCell 1" to 701, "SCell 2" to 702), carriers(listOf(null, null, null)))
        // Named by the modem: its PCell comes first, wherever it was.
        assertEquals(listOf("PCell" to 702, "SCell 1" to 700, "SCell 2" to 701), carriers(listOf(false, false, true)))
    }
}
