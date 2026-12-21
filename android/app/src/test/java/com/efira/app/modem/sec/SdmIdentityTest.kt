package com.efira.app.modem.sec

import com.efira.app.modem.CellRole
import com.efira.app.modem.NetworkMode
import com.efira.app.modem.RadioCell
import com.efira.app.modem.RadioSnapshot
import com.efira.app.modem.Rat
import com.efira.app.modem.Reading
import com.efira.app.modem.SimRadio
import com.efira.app.modem.SourceKind
import com.efira.app.modem.asn1.FactKind
import com.efira.app.modem.asn1.MessageFact
import com.efira.app.modem.asn1.NamedCell
import com.efira.app.modem.qc.L3Layer
import com.efira.app.modem.qc.L3Message
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** SdmIdentity over the modem's records as they come around a change of cell. Made-up cells; times in ms. */
class SdmIdentityTest {
    private val ids = SdmIdentity()
    private val state = SdmState()

    /** The last record of the PCI (0x02) and of the identity (0x50): when it came, its bytes. */
    private var radio: Pair<Long, ByteArray>? = null
    private var record: Pair<Long, ByteArray>? = null

    private class Bytes(size: Int) {
        val all = ByteArray(size)
        fun put(at: Int, value: Int, bytes: Int = 4) = apply { for (k in 0 until bytes) all[at + k] = (value ushr (8 * k)).toByte() }
    }

    private fun eci(cell: Int) = 1000L * 256 + cell

    /** The modem has the phone on [pci] from [at]; [network] 0 while it looks for one. */
    private fun on(at: Long, pci: Int, channel: Int = 1300, network: Int = 26201) {
        radio = at to Bytes(29).put(0, network).put(8, channel).put(12, pci, 2).put(16, -6500, 2).put(20, 9500).put(24, 1000).all
    }

    private fun recorded(at: Long, cell: Int, tac: Int = 10, network: Int = 26201, band: Int = 3) {
        record = at to Bytes(20).put(0, eci(cell).toInt()).put(12, network).put(16, tac ushr 8, 1).put(17, tac, 1).put(18, band, 2).all
    }

    private fun message(at: Long, name: String, fact: MessageFact? = null, sim: Int = 1) = ids.on(
        L3Message(1, at, sim, L3Layer.LTE_RRC, false, null, name, null, null, null, ByteArray(0), facts = listOfNotNull(fact), log = SdmRaw.signalCode(0x02, 0x52)),
    )

    private fun sib1(at: Long, cell: Int, tac: Int = 10, networks: Set<Int> = setOf(262_001), band: Int = 3) = message(
        at, "System Information Block Type 1",
        MessageFact(FactKind.CELL, "", cells = listOf(NamedCell(Rat.LTE, id = eci(cell), area = tac, network = networks.first(), band = band, networks = networks))),
    )

    /** A handover command; [channel] −1 where it stays the same. */
    private fun command(at: Long, pci: Int, channel: Int = -1) = message(
        at, "RRC Connection Reconfiguration", MessageFact(FactKind.HANDOVER, "", cells = listOf(NamedCell(Rat.LTE, channel, pci))),
    )

    /** The reading at [at] as it is shown: "PCI: cell/TAC". */
    private fun shown(at: Long): String {
        val items = HashMap<Int, SdmItem>()
        items[SdmRaw.key(0x01, 0x00)] = SdmItem(50, byteArrayOf(0x17))
        radio?.let { (came, bytes) -> items[SdmRaw.key(0x02, 0x02)] = SdmItem((at - came).toInt(), bytes) }
        record?.let { (came, bytes) -> items[SdmRaw.key(0x02, 0x50)] = SdmItem((at - came).toInt(), bytes) }
        val given = SdmDecode.reading(SdmRaw(at, 900, listOf(SdmSimRaw(0, 1, "", true, items))), state) as Reading.Cells
        val cell = SdmIdentity.with(given, ids.of(given)).snapshot.sims.single().primary!!
        return "${cell.pci}: " + (cell.cellId?.let { "${it and 0xFF}/${cell.tac}" } ?: "none").also { if (cell.cellId == null) assertEquals(null, cell.tac) }
    }

    /** The phone stands on PCI 101, cell 1, from 0 to [until], read every second. */
    private fun standing(until: Long = 20_000) {
        recorded(0, 1)
        for (at in 0 until until step 1_000) {
            on(at, 101)
            assertEquals("101: 1/10", shown(at + 200))
        }
    }

    @Test
    fun theNewIdentityWaitsForItsPci() {
        standing()
        command(20_000, 102)
        sib1(20_100, 2, tac = 11)
        recorded(20_200, 2, tac = 11)
        assertEquals("the PCI is still the old one", "101: 1/10", shown(20_300))
        on(20_600, 102)
        assertEquals("102: 2/11", shown(20_700))
    }

    @Test
    fun aHandoverTheModemRecordsNoIdentityFor() {
        standing()
        command(20_000, 102, channel = 1300)
        on(20_300, 102)
        assertEquals("not the last cell's", "102: none", shown(20_400))
        sib1(20_500, 2, tac = 11)
        assertEquals("102: 2/11", shown(20_600))
        // The record is still the last cell's, 40 s on.
        for (at in 21_000L..60_000L step 1_000) {
            on(at, 102)
            assertEquals("102: 2/11", shown(at + 100))
        }
        // And back, again without a record.
        command(61_000, 101)
        sib1(61_100, 1)
        on(61_400, 101)
        assertEquals("101: 1/10", shown(61_500))
    }

    @Test
    fun withoutASib1OnlyARecordOfThisCell() {
        standing()
        for (at in 20_500L..40_000L step 1_000) {
            on(at, 102)
            assertEquals("102: none", shown(at + 100))
        }
        // It may be the next cell's: the PCI comes after it. Two seconds on it is this one's.
        recorded(41_000, 2)
        on(41_500, 102)
        assertEquals("102: none", shown(41_600))
        on(43_100, 102)
        assertEquals("102: 2/10", shown(43_200))
    }

    @Test
    fun aReselectionIsReadBeforeThePciChanges() {
        standing()
        sib1(20_400, 2)
        recorded(20_500, 2)
        assertEquals("101: 1/10", shown(20_600))
        on(21_500, 102)
        assertEquals("102: 2/10", shown(21_600))
    }

    @Test
    fun theSib1OfAnotherCellReadInTheBackground() {
        standing()
        on(20_500, 102)
        assertEquals("102: none", shown(20_600))
        // Another band, another network, and one of its own band: in idle the phone reads its neighbours.
        sib1(21_000, 5, band = 20)
        sib1(21_100, 6, networks = setOf(262_002))
        sib1(21_200, 7)
        for (at in 22_000L..50_000L step 1_000) {
            on(at, 102)
            assertEquals("102: none", shown(at + 100))
        }
        sib1(50_900, 9, band = 20)
        sib1(51_000, 8)
        sib1(51_100, 9, band = 20)
        on(51_300, 103)
        assertEquals("just before the PCI, of its band", "103: 8/10", shown(51_400))
    }

    @Test
    fun aSearchGivesNoCellAnothersIdentity() {
        standing()
        // No network, then one after another, with the PCI of the cell left.
        recorded(20_100, 7, network = 0)
        on(20_200, 101, network = 0)
        assertEquals("101: none", shown(20_300))
        sib1(21_000, 8, networks = setOf(262_003))
        recorded(21_100, 8, network = 26203)
        on(21_300, 101, network = 26203)
        assertEquals("101: none", shown(21_400))
        sib1(22_000, 1)
        recorded(22_100, 1)
        on(22_300, 101)
        assertEquals("101: 1/10", shown(22_400))
    }

    @Test
    fun aHandoverThatFailsLeavesTheSib1ToTheCellChosen() {
        standing()
        command(20_000, 102)
        sib1(21_100, 3)
        message(21_100, "RRC Connection Reestablishment Request")
        on(21_400, 103)
        assertEquals("103: 3/10", shown(21_500))
    }

    @Test
    fun aPciInPassingDoesNotTakeTheIdentity() {
        standing()
        sib1(20_100, 2)
        recorded(20_200, 2)
        on(20_300, 0)
        shown(20_400)
        on(20_900, 102)
        assertEquals("102: 2/10", shown(21_000))
    }

    @Test
    fun theOldPciOnTheNewChannelIsNotTheOldCell() {
        standing()
        command(20_000, 102, channel = 2850)
        sib1(20_100, 2, band = 7)
        // PCI and channel of two cells in one record.
        on(20_300, 102, channel = 1300)
        assertEquals("102: none", shown(20_400))
        on(20_800, 102, channel = 2850)
        assertEquals("102: 2/10", shown(20_900))
    }

    @Test
    fun backOnACellWithinAMinute() {
        standing()
        sib1(20_100, 2)
        recorded(20_200, 2)
        on(20_500, 102)
        assertEquals("102: 2/10", shown(20_600))
        on(40_500, 101)
        assertEquals("the same PCI and channel", "101: 1/10", shown(40_600))
        on(41_500, 103)
        assertEquals("103: none", shown(41_600))
        on(200_000, 101)
        assertEquals("another may have them by then", "101: none", shown(200_100))
    }

    @Test
    fun aSharedCellIsOfEachOfItsNetworks() {
        recorded(0, 1, network = 26202)
        on(0, 101, network = 26202)
        assertEquals("101: 1/10", shown(100))
        command(20_000, 102)
        sib1(20_100, 2, networks = setOf(262_001, 262_002))
        on(20_400, 102, network = 26202)
        assertEquals("102: 2/10", shown(20_500))
    }

    @Test
    fun theFirstReadingHasTheRecordTheModemBeginsWith() {
        on(0, 101)
        assertEquals("101: none", shown(100))
        recorded(2_500, 1)
        assertEquals("101: 1/10", shown(2_600))
        // Readings stop for a minute; the modem begins anew on another cell.
        recorded(62_300, 2)
        on(62_000, 102)
        assertEquals("102: 2/10", shown(62_500))
    }

    @Test
    fun whatTheModemKeptFromBeforeTheLogGivesWayToItsRecord() {
        // SIB1s of the cells it was on, handed over at once; the last is of the one it is on.
        sib1(0, 5)
        sib1(0, 6)
        sib1(0, 1)
        on(500, 101)
        assertEquals("101: 1/10", shown(600))
        recorded(3_000, 6)
        for (at in 3_100L..9_000L step 500) {
            on(at, 101)
            assertEquals("101: 6/10", shown(at + 50))
        }
    }

    @Test
    fun theRecordWeighsMoreThanASib1Alone() {
        standing()
        sib1(20_100, 2)
        sib1(20_300, 7)
        on(20_500, 102)
        assertEquals("the last read", "102: 7/10", shown(20_600))
        on(21_500, 102)
        assertEquals("102: 7/10", shown(21_600))
        recorded(22_000, 2)
        for (at in 24_500L..30_000L step 500) {
            on(at, 102)
            assertEquals("102: 2/10", shown(at + 50))
        }
    }

    @Test
    fun eachSimHasItsOwn() {
        standing()
        command(20_000, 102)
        message(
            20_100, "System Information Block Type 1",
            MessageFact(FactKind.CELL, "", cells = listOf(NamedCell(Rat.LTE, id = eci(2), area = 10, network = 262_001, band = 3, networks = setOf(262_001)))), sim = 2,
        )
        on(20_400, 102)
        assertEquals("102: none", shown(20_500))
    }

    private fun nr(pci: Int, nci: Long?, rat: Rat = Rat.NR, shannon: Boolean = true, at: Long = 0) = Reading.Cells(
        RadioSnapshot(
            SourceKind.SHANNON, at,
            listOf(
                SimRadio(
                    2, 1, "Telekom.de", if (rat == Rat.NR) NetworkMode.NR_SA else NetworkMode.LTE,
                    listOf(RadioCell(rat = rat, role = CellRole.PRIMARY, mcc = "262", mnc = "01", tac = 31023, cellId = nci, pci = pci, arfcn = 641760, band = 78)),
                ),
            ),
        ),
        sdm = if (shannon) SdmRaw(at, 900, emptyList()) else null,
    )

    private fun nciOf(reading: Reading.Cells): Long? = SdmIdentity.with(reading, ids.of(reading)).snapshot.sims.single().primary!!.run {
        assertEquals("262", mcc)
        assertEquals(cellId == null, tac == null)
        cellId
    }

    @Test
    fun anNciWithAnotherCellIsTheOneBefores() {
        // An Exynos 5400 in NR SA, metric 43 as logged: PCI 395 with …742598; handover to 196, still …742598;
        // re-established on 196 after its SIB1: …736453; handover back to 395, still …736453.
        assertEquals(21_249_742_598, nciOf(nr(395, 21_249_742_598)))
        assertEquals(null, nciOf(nr(196, 21_249_742_598, at = 1_000)))
        assertEquals(21_249_736_453, nciOf(nr(196, 21_249_736_453, at = 3_000)))
        assertEquals("the one it had a moment ago", 21_249_742_598, nciOf(nr(395, 21_249_736_453, at = 5_000)))
        // A reading without an NCI (not yet known for the measured cell) changes nothing.
        assertEquals(null, nciOf(nr(77, null, at = 6_000)))
    }

    @Test
    fun anNrCellTheModemNamesNoneForTakesItsSib1s() {
        assertEquals(21_249_742_598, nciOf(nr(395, 21_249_742_598)))
        ids.on(
            L3Message(
                1, 900, 2, L3Layer.NR_RRC, false, "DL-DCCH", "RRC Reconfiguration", null, null, null, ByteArray(0),
                facts = listOf(MessageFact(FactKind.HANDOVER, "", cells = listOf(NamedCell(Rat.NR, 641760, 196)))), log = SdmRaw.signalCode(0x01, 0x08),
            ),
        )
        ids.on(
            L3Message(
                2, 1_000, 2, L3Layer.NR_RRC, false, "BCCH-DL-SCH", "SIB1", null, null, null, ByteArray(0),
                facts = listOf(MessageFact(FactKind.CELL, "", cells = listOf(NamedCell(Rat.NR, id = 21_249_736_453, area = 31024, network = 262_001, band = 78, networks = setOf(262_001))))),
                log = SdmRaw.signalCode(0x01, 0x08),
            ),
        )
        assertEquals(21_249_736_453, nciOf(nr(196, 21_249_742_598, at = 1_200)))
        assertEquals(21_249_736_453, nciOf(nr(196, null, at = 1_500)))
    }

    private fun told(rule: SdmIdentity, at: Long, pci: Int, cell: Int, channel: Int = 1300, source: SourceKind = SourceKind.ANDROID): String {
        val given = Reading.Cells(
            RadioSnapshot(source, at, listOf(SimRadio(1, 0, "", NetworkMode.LTE, listOf(RadioCell(Rat.LTE, CellRole.PRIMARY, "262", "01", 10, eci(cell), pci, channel))))),
        )
        val cell = SdmIdentity.with(given, rule.of(given)).snapshot.sims.single().primary!!
        return "${cell.pci}: " + (cell.cellId?.let { "${it and 0xFF}" } ?: "none").also { if (cell.cellId == null) assertEquals(null, cell.tac) }
    }

    @Test
    fun androidsOwnReadingsOfAShannonModem() {
        // Without root: Android's readings every 1.5 s. A handover to PCI 102: Android keeps cell 1's identity 14 s.
        val rule = SdmIdentity(android = true)
        for (at in 0L..30_000L step 1_500) assertEquals("101: 1", told(rule, at, 101, 1))
        for (at in 31_500L..45_000L step 1_500) assertEquals("102: none", told(rule, at, 102, 1))
        assertEquals("102: 2", told(rule, 46_500, 102, 2))
        assertEquals("back on its cell", "101: 1", told(rule, 60_000, 101, 1))
        // The next cell's identity a reading before its PCI.
        assertEquals("101: 3", told(rule, 70_000, 101, 3))
        assertEquals("103: 3", told(rule, 71_500, 103, 3))
        assertEquals("103: 3", told(rule, 90_000, 103, 3))
        // The network gave the cell another PCI: its own after two minutes.
        assertEquals("104: none", told(rule, 91_500, 104, 3))
        assertEquals("104: none", told(rule, 210_000, 104, 3))
        assertEquals("104: 3", told(rule, 211_500, 104, 3))
        // With root the modem's own records go through the rest of the rule, other modems' readings as they are.
        assertEquals("105: 3", told(rule, 213_000, 105, 3, source = SourceKind.QUALCOMM))
        val other = SdmIdentity()
        told(other, 0, 101, 1)
        assertEquals("not a Shannon phone", "102: 1", told(other, 1_500, 102, 1))
    }

    @Test
    fun aShannonPhoneByWhatItsLogNames() {
        assertTrue(ShannonSource.likely("Google Tensor G4", "g5400c-260908-260923-B-16420331"))
        assertTrue(ShannonSource.likely("Google Tensor G5", null))
        assertTrue(ShannonSource.likely("Samsung s5e9925", "S901BXXU4CWA1"))
        assertTrue("before Android 12, the board", ShannonSource.likely("exynos9820", null))
        assertFalse("a Pixel 11's modem is MediaTek's", ShannonSource.likely("Google Tensor G6", "a900a-260101"))
        assertFalse(ShannonSource.likely("QTI SM8850", "MPSS.DE.2.0"))
        assertFalse(ShannonSource.likely("Mediatek MT6899", null))
        assertFalse(ShannonSource.likely("qcom", null))
        assertFalse(ShannonSource.likely(null, "g5400c-260908"))
    }

    @Test
    fun onlyAShannonReading() {
        nr(395, 7, shannon = false).let { assertSame(it, SdmIdentity.with(it, ids.of(it))) }
        assertTrue(ids.of(nr(196, 7, shannon = false)).isEmpty())
        // Nothing to change: the same reading; the same change in a row: one object.
        val alone = nr(395, 9)
        assertSame(alone, SdmIdentity.with(alone, ids.of(alone)))
        val first = ids.of(nr(196, 9, at = 500))
        assertNotNull(first[1])
        assertSame(first, ids.of(nr(196, 9, at = 1_000)))
    }
}
