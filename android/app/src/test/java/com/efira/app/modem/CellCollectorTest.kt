package com.efira.app.modem

import com.efira.app.modem.asn1.FactKind
import com.efira.app.modem.asn1.MessageFact
import com.efira.app.modem.asn1.NamedCell
import com.efira.app.modem.log.Timed
import com.efira.app.modem.qc.L3Layer
import com.efira.app.modem.qc.L3Message
import org.junit.Assert.assertEquals
import org.junit.Test

class CellCollectorTest {
    private val served = ArrayList<Timed<RadioCell>>()
    private val messages = ArrayList<L3Message>()
    private val collector = CellCollector(0, { slot, at -> if (slot == 0) served.filter { it.at <= at } else emptyList() }, { slot, at -> if (slot == 0) messages.filter { it.at <= at } else emptyList() })

    private fun lte(cell: Int?, pci: Int, channel: Int = 1300, tac: Int? = 10, mnc: String? = "02") =
        RadioCell(Rat.LTE, CellRole.PRIMARY, mnc?.let { "262" }, mnc, tac = tac, cellId = cell?.let { 1000L * 256 + it }, pci = pci, arfcn = channel)

    private fun on(at: Long, cell: RadioCell) {
        served += Timed(at, cell)
    }

    /** A SIB1 of the cell [cell]; [pci] null as in an Exynos log. */
    private fun sib1(at: Long, cell: Int, pci: Int? = null, channel: Int? = pci?.let { 1300 }, tac: Int = 10) {
        val fact = MessageFact(FactKind.CELL, "", cells = listOf(NamedCell(Rat.LTE, channel ?: -1, pci ?: -1, id = 1000L * 256 + cell, area = tac, network = 262_002)))
        messages += L3Message(1, at, 1, L3Layer.LTE_RRC, false, "BCCH-DL-SCH", "SIB1", null, pci, channel, ByteArray(0), facts = listOf(fact))
    }

    /** What becomes certain, asked every half a second: "cell number at second". */
    private fun until(seconds: Int): List<String> =
        (0..seconds * 2).flatMap { half -> collector.upTo(half * 500L).map { "${it.cellId!! and 0xFF}/${it.pci} at ${half / 2.0}" } }

    @Test
    fun aCellIsCertainOnceItsSib1CameOnItsPci() {
        on(0, lte(1, 101))
        sib1(19_800, 2, 102)
        on(20_000, lte(2, 102))
        sib1(39_500, 3)
        on(40_000, lte(3, 103))
        assertEquals("two seconds after, once, also where the log does not say the SIB1's PCI", listOf("2/102 at 22.0", "3/103 at 42.0"), until(90))
    }

    @Test
    fun aStayLastsWhileItsCellIsCertain() {
        on(0, lte(1, 101))
        sib1(19_800, 2, 102)
        on(20_000, lte(2, 102))
        on(30_000, lte(2, 109))
        fun at(second: Int) = collector.run { upTo(second * 1000L); on(0)?.let { "${it.cell.pci} since ${it.since / 1000}" } }
        assertEquals(listOf(null, "102 since 20", "102 since 20", null, null), listOf(21, 23, 29, 30, 100).map(::at))
        assertEquals(null, collector.on(1))
    }

    @Test
    fun anIdentityLeftBehindIsNotTheCells() {
        on(0, lte(1, 101))
        sib1(100, 1)
        // The PCI changes, the identity stays until the next reading of the new cell's SIB1.
        on(20_000, lte(null, 102))
        on(22_000, lte(1, 102))
        sib1(21_000, 2)
        on(60_000, lte(2, 102))
        assertEquals(listOf("1/101 at 10.0", "2/102 at 62.0"), until(120))
    }

    @Test
    fun withoutASib1TheIdentityAndThePciMustChangeTogether() {
        on(0, lte(1, 101))
        // Later only the PCI, then both.
        on(70_000, lte(null, 102))
        on(72_000, lte(1, 102))
        on(150_000, lte(3, 103))
        assertEquals("the first after a minute", listOf("1/101 at 60.0", "3/103 at 160.0"), until(300))
    }

    @Test
    fun aSearchForANetworkGivesNoCells() {
        on(0, lte(1, 101))
        on(20_000, lte(null, 101, mnc = null))
        // Identities of the cells looked at, with the PCI of the one left.
        sib1(21_900, 7)
        on(22_000, lte(7, 101, mnc = "01"))
        on(25_000, lte(null, 101, mnc = null))
        sib1(26_900, 8)
        on(27_000, lte(8, 101, mnc = "03"))
        on(30_500, lte(null, 101, mnc = null))
        sib1(33_000, 4)
        on(33_200, lte(4, 104))
        assertEquals("where it stays, ten seconds on", listOf("4/104 at 43.5"), until(100))
    }

    @Test
    fun aSib1OfAnotherPciIsNotItsOwn() {
        on(0, lte(1, 101))
        sib1(20_100, 2, 109)
        on(20_000, lte(2, 102))
        assertEquals("by both having changed, not by that SIB1", listOf("2/102 at 30.0"), until(100))
    }

    @Test
    fun theTacIsTheSib1s() {
        on(0, lte(1, 101))
        sib1(20_000, 2, 102, tac = 77)
        on(20_000, lte(2, 102, tac = 10))
        assertEquals(77, (0L..60_000L step 500).firstNotNullOf { at -> collector.upTo(at).firstOrNull { it.cellId == 1000L * 256 + 2 } }.tac)
    }

    @Test
    fun whatIsNotWholeIsLeft() {
        on(0, lte(1, 101))
        on(10_000, lte(2, 65_535, channel = 0))
        on(90_000, RadioCell(Rat.WCDMA, CellRole.PRIMARY, "262", "02", tac = 1, cellId = 70_000, pci = 5, arfcn = 10_700))
        on(200_000, lte(null, 102))
        assertEquals(emptyList<String>(), until(400))
    }

    @Test
    fun onlyFromTheGivenTime() {
        on(0, lte(1, 101))
        sib1(100, 1, 101)
        sib1(20_000, 2, 102)
        on(20_000, lte(2, 102))
        val late = CellCollector(40_000, { slot, at -> if (slot == 0) served.filter { it.at <= at } else emptyList() }, { _, at -> messages.filter { it.at <= at } })
        assertEquals("the one it is still on", listOf(1000L * 256 + 2), late.upTo(45_000).map { it.cellId })
    }
}
