package com.efira.app.modem

import com.efira.app.modem.asn1.FactKind
import com.efira.app.modem.asn1.MessageFact
import com.efira.app.modem.asn1.NamedCell
import com.efira.app.modem.log.Timed
import com.efira.app.modem.qc.L3Layer
import com.efira.app.modem.qc.L3Message
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.roundToInt

class SightCollectorTest {
    private val served = ArrayList<Timed<RadioCell>>()
    private val messages = ArrayList<L3Message>()
    private val samples = ArrayList<Sample>()
    private val places = ArrayList<Timed<LatLon>>()
    private val accesses = ArrayList<RachAccess>()
    private val cells = CellCollector(0, { slot, at -> if (slot == 0) served.filter { it.at <= at } else emptyList() }, { slot, at -> if (slot == 0) messages.filter { it.at <= at } else emptyList() })
    private val sights = SightCollector(
        cells, { slot, at -> if (slot == 0) samples.filter { it.at <= at } else emptyList() }, { at -> places.filter { it.at <= at } },
        { slot, at -> if (slot == 0) accesses.filter { it.at <= at } else emptyList() },
    )

    private fun cell(number: Long, pci: Int, rat: Rat = Rat.LTE, channel: Int = 1300) =
        RadioCell(rat, CellRole.PRIMARY, "262", "02", tac = 10, cellId = 256_000 + number, pci = pci, arfcn = channel)

    /** Served from [at] on, with its SIB1. */
    private fun on(at: Long, cell: RadioCell) {
        served += Timed(at, cell)
        val fact = MessageFact(FactKind.CELL, "", cells = listOf(NamedCell(cell.rat, cell.arfcn!!, cell.pci!!, id = cell.cellId!!, area = 10, network = 262_002)))
        messages += L3Message(1, at + 100, 1, if (cell.rat == Rat.NR) L3Layer.NR_RRC else L3Layer.LTE_RRC, false, "BCCH-DL-SCH", "SIB1", null, cell.pci, cell.arfcn, ByteArray(0), facts = listOf(fact))
    }

    private fun sample(at: Long, number: Long, rsrp: Double, ta: Int? = null, rat: Rat = Rat.LTE) {
        samples += Sample(
            at = at, cellId = 256_000 + number, rsrp = rsrp, rsrq = null, sinr = null, rssi = null, s1Rsrp = null, s1Sinr = null, s1Rssi = null,
            pusch = null, down = null, up = null, rbs = null, mods = null, ulMods = null, ranks = null, rat = rat, ta = ta,
        )
    }

    private fun access(at: Long, ta: Int, nr: Boolean = false, pci: Int? = null, earfcn: Int? = null) {
        accesses += RachAccess(at, null, null, null, null, listOf(RachAttempt(timingAdvance = ta, pci = pci, earfcn = earfcn)), if (nr) NrAccess() else null)
    }

    /** A drive north, a ten thousandth of a degree (11 m) a second. */
    private fun drive(seconds: Int, accuracyM: Float? = null) {
        for (second in 0..seconds) places += Timed(second * 1000L, LatLon(51.0 + second / 10_000.0, 6.0, accuracyM))
    }

    /** "cell: tenths of millidegrees north/level/metres", asked every second. */
    private fun until(seconds: Int): List<String> = (0..seconds).flatMap { second ->
        cells.upTo(second * 1000L)
        sights.upTo(second * 1000L, 100.0).flatMap { seen ->
            seen.sights.map { "${seen.cell.cellId!! - 256_000}: ${((it.lat - 51) * 100_000).roundToInt()}/${it.rsrp?.roundToInt()}/${it.distanceM?.roundToInt()}" }
        }
    }

    @Test
    fun aStayIsTakenFromItsBeginningOnceItIsCertain() {
        drive(10)
        on(0, cell(1, 11))
        for (second in 0..5L) sample(second * 1000 + 500, 1, -90.0 - second, ta = second.toInt() % 4)
        assertEquals("a first 0 may be a modem's that has none", listOf("1: 5/-90/null", "1: 15/-91/100"), until(2))
        assertEquals("then each once", listOf("1: 25/-92/200", "1: 35/-93/300", "1: 45/-94/0", "1: 55/-95/100"), until(10))
    }

    @Test
    fun theLastCellsIdentityIsNotTaken() {
        drive(20)
        on(0, cell(1, 11))
        on(10_000, cell(2, 12))
        sample(9_000, 1, -100.0)
        // The reading lags behind the move.
        sample(10_500, 1, -70.0)
        sample(11_500, 2, -71.0)
        assertEquals(listOf("1: 90/-100/null", "2: 115/-71/null"), until(20))
    }

    @Test
    fun withoutAGoodFixNothingIsSeen() {
        places += Timed(0, LatLon(51.0, 6.0))
        on(0, cell(1, 11))
        sample(1_500, 1, -90.0)
        sample(4_000, 1, -90.0)
        assertEquals("a fix holds two seconds", listOf("1: 0/-90/null"), until(8))
        places.clear()
        drive(20, accuracyM = 300f)
        sample(9_000, 1, -90.0)
        assertTrue(until(20).isEmpty())
    }

    @Test
    fun aRandomAccessTellsTheDistance() {
        drive(40)
        on(0, cell(1, 11))
        on(20_000, cell(2, 12))
        access(3_000, 5)
        access(4_000, 6, pci = 11, earfcn = 1300)
        access(5_000, 7, pci = 99, earfcn = 1300)
        access(6_000, 8, nr = true)
        // To the next cell, before any reading of it.
        access(19_500, 9)
        assertEquals(listOf("1: 30/null/391", "1: 40/null/469", "2: 195/null/703"), until(40))
    }

    @Test
    fun anNrStepIsByTheCarriersSubcarriers() {
        fun step(channel: Int, rat: Rat = Rat.NR, mcc: String = "262") = SightCollector.accessStepM(RadioCell(rat, CellRole.PRIMARY, mcc, "02", arfcn = channel))?.roundToInt()
        assertEquals("n28", 78, step(156_510))
        assertEquals("n78", 39, step(628_800))
        assertEquals("n257", null, step(2_079_000, mcc = "440"))
        assertEquals(78, step(1300, Rat.LTE))
        drive(40)
        on(0, cell(1, 11, Rat.NR, 628_800))
        access(10_000, 20, nr = true)
        assertEquals(listOf("1: 100/null/781"), until(40))
    }

    @Test
    fun aModemsFillerIsNoDistance() {
        drive(40)
        on(0, cell(1, 11))
        sample(3_000, 1, -90.0, ta = 65_535)
        access(5_000, 1282)
        assertEquals(listOf("1: 30/-90/null"), until(40))
    }
}
