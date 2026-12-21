package com.efira.app.ui.modem

import com.efira.app.core.CellFileParser
import com.efira.app.core.CellFiles
import com.efira.app.modem.CellRole
import com.efira.app.modem.FileCellIndex
import com.efira.app.modem.LatLon
import com.efira.app.modem.ModemProcessor
import com.efira.app.modem.NetworkMode
import com.efira.app.modem.RadioCell
import com.efira.app.modem.RadioSnapshot
import com.efira.app.modem.Rat
import com.efira.app.modem.Reading
import com.efira.app.modem.SimRadio
import com.efira.app.modem.SourceKind
import com.efira.app.modem.asn1.FactKind
import com.efira.app.modem.asn1.MessageDecoder
import com.efira.app.modem.asn1.MessageFact
import com.efira.app.modem.asn1.NamedCell
import com.efira.app.modem.log.LogMeta
import com.efira.app.modem.log.ModemSession
import com.efira.app.modem.qc.L3Layer
import com.efira.app.modem.qc.L3Message
import com.efira.app.modem.sec.SdmState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class MessageStationsTest {
    /** PCI 429 on B3 at two ends of a country, as everywhere; Telekom has another with the same channel and PCI. */
    private val files = FileCellIndex.build(
        listOf(
            CellFiles.Entry(
                "a", "a.csv", 0, 0, enabled = true, network = null,
                data = CellFileParser.parse(
                    """
                    tech;mcc;mnc;site;lat;lon;node;cell;code;channel;azimuth;name
                    LTE;262;02;Old mill;52.5000;13.4000;13321;1;302;1801;120;
                    LTE;262;02;Old mill;52.5000;13.4000;13321;2;429;1801;240;
                    LTE;262;02;Harbour;52.5300;13.4000;13444;1;429;6300;0;HAF-1
                    LTE;262;02;Munich;48.1400;11.5800;20001;1;429;1801;0;
                    LTE;262;01;Telekom one;52.5001;13.4001;700;1;429;1801;0;
                    NR;262;02;Old mill;52.5000;13.4000;5516;222;748;641760;120;
                    """.trimIndent(),
                ),
            ),
        ),
    )
    private val mill = LatLon(52.5, 13.4)

    private fun serving(node: Long, cell: Long, pci: Int, channel: Int, mnc: String = "02") =
        RadioCell(Rat.LTE, CellRole.PRIMARY, "262", mnc, tac = 1, cellId = node * 256 + cell, pci = pci, arfcn = channel, rsrp = -90.0)

    /** A session with [cells] served from their times on, and the phone at [places]. */
    private fun session(cells: List<Pair<Long, RadioCell>>, places: List<Pair<Long, LatLon>>): ModemSession {
        val file = Files.createTempFile("stations", ".mlog").toFile().apply { deleteOnExit() }
        val decoder = MessageDecoder { File("src/main/assets", it).inputStream() }
        val session = ModemSession.live(file, LogMeta(1_000, "test", "Maker Model", 31, "Europe/Berlin"), ModemProcessor(decoder), SdmState())
        for ((at, place) in places) session.addPlace(at, place)
        for ((at, cell) in cells) session.addReading(Reading.Cells(RadioSnapshot(SourceKind.ANDROID, at, listOf(SimRadio(1, 0, "v", NetworkMode.LTE, listOf(cell))))))
        session.close()
        return session
    }

    private fun lte(channel: Int, pci: Int) = NamedCell(Rat.LTE, channel, pci)

    @Test
    fun aCellIsTheNearestWithItsChannelAndCode() {
        val stations = MessageStations(session(listOf(2_000L to serving(13321, 1, 302, 1801)), listOf(2_000L to LatLon(52.501, 13.4))), 0, files)
        val target = stations.of(lte(1801, 429), 2_500)!!
        assertEquals("eNB 13321/2", stationLabel(target))
        assertFalse(target.ambiguous)
        assertEquals("from the phone", 111.0, target.distanceM!!, 2.0)
        assertEquals("eNB 13444/1", stationLabel(stations.of(lte(6300, 429), 2_500)!!))
        assertEquals("gNB 5516/222", stationLabel(stations.of(NamedCell(Rat.NR, 641760, 748), 2_500)!!))
        assertNull("no such cell", stations.of(lte(1801, 5), 2_500))
        assertNull("the carrier is not known", stations.of(lte(-1, 5), 2_500))
        // The serving cell by its identity, also where the message has only its PCI.
        assertTrue(stations.of(lte(-1, 302), 2_500)!!.exact)
        val message = L3Message(1, 2_500, 1, L3Layer.LTE_RRC, false, "DL-DCCH", "x", null, 302, 1801, ByteArray(0))
        assertEquals("eNB 13321/1", stationLabel(stations.of(message)!!))
        // A cell that broadcasts another network's code is looked up there.
        assertEquals("Telekom one", stations.of(NamedCell(Rat.LTE, 1801, 429, id = 700L * 256 + 1, network = 262_001), 2_500)?.site?.name)
    }

    @Test
    fun whereAndOnWhatThePhoneWasThen() {
        val far = session(
            listOf(2_000L to serving(13321, 1, 302, 1801), 100_000L to serving(20001, 1, 429, 1801), 200_000L to serving(700, 1, 429, 1801, mnc = "01")),
            listOf(100_000L to LatLon(48.14, 11.58), 200_000L to mill),
        )
        val stations = MessageStations(far, 0, files)
        // No fix yet: by the serving site, and nothing says how far the phone is.
        val first = stations.of(lte(1801, 429), 3_000)!!
        assertEquals("eNB 13321/2", stationLabel(first))
        assertNull(first.distanceM)
        assertEquals("Munich", stations.of(lte(1801, 429), 101_000)?.site?.name)
        assertEquals("the network it was then on", "Telekom one", stations.of(lte(1801, 429), 201_000)?.site?.name)
        // Neither a fix nor a serving cell in the files: a channel and a code are nothing to go by.
        val lost = MessageStations(session(listOf(2_000L to serving(99, 1, 1, 6300)), emptyList()), 0, files)
        assertNull(lost.of(lte(6300, 429), 3_000))
        assertEquals("but an identity is", "Harbour", lost.of(NamedCell(Rat.LTE, id = 13444L * 256 + 1), 3_000)?.site?.name)
    }

    /** Past a handover the reading has the target's PCI with the last cell's identity for a moment. */
    @Test
    fun aHandoversTargetIsNotTheCellLeft() {
        val moved = session(
            listOf(2_000L to serving(13321, 1, 302, 1801), 60_000L to serving(13321, 1, 429, 1801), 60_200L to serving(13321, 2, 429, 1801)),
            listOf(2_000L to mill),
        )
        val stations = MessageStations(moved, 0, files)
        for (at in listOf(59_980L, 60_000L, 60_100L, 60_300L)) assertEquals("$at", "eNB 13321/2", stationLabel(stations.of(lte(1801, 429), at)!!))
        assertNull("not known yet", moved.servedAt(0, 60_100)!!.cellId)
        // A cell that keeps its identity with another PCI has changed it.
        val changed = session(listOf(2_000L to serving(13321, 1, 302, 1801), 60_000L to serving(13321, 1, 5, 1801), 63_000L to serving(13321, 1, 5, 1801)), listOf(2_000L to mill))
        assertNull(changed.servedAt(0, 61_000)!!.cellId)
        assertEquals(13321L * 256 + 1, changed.servedAt(0, 63_000)!!.cellId)
    }

    /** The phone says which cell it was told to go to, once it is there: also where the files have another PCI for it. */
    @Test
    fun aCellThePhoneWasOnIsKnownByItsIdentity() {
        val session = session(
            listOf(100_000L to serving(13321, 1, 302, 1801), 130_000L to serving(13444, 1, 7, 6300), 140_000L to serving(13321, 1, 302, 1801)),
            listOf(100_000L to mill),
        )
        val stations = MessageStations(session, 0, files)
        for (at in listOf(125_000L, 135_000L, 190_000L)) assertEquals("$at", "eNB 13444/1", stations.of(lte(6300, 7), at)?.let(::stationLabel))
        assertNull("too long before", stations.of(lte(6300, 7), 60_000))
        assertNull("too long after", stations.of(lte(6300, 7), 210_000))
        assertNull("another channel", stations.of(lte(1801, 7), 130_000))
    }

    @Test
    fun theSearchFindsAMessageByItsStations() {
        val stations = MessageStations(session(listOf(2_000L to serving(13321, 1, 302, 1801)), listOf(2_000L to mill)), 0, files)
        fun message(vararg facts: MessageFact) = L3Message(1, 2_500, 1, L3Layer.LTE_RRC, true, "UL-DCCH", "Measurement Report", null, null, null, ByteArray(0), facts = facts.toList())
        assertEquals("eNB 13321/2 Old mill eNB 13444/1 Harbour", stations.wordsOf(message(MessageFact(FactKind.MEAS_A3, "", cells = listOf(lte(1801, 429), lte(1801, 5))), MessageFact(FactKind.CA, "", cells = listOf(lte(6300, 429))))))
        assertEquals("", stations.wordsOf(message(MessageFact(FactKind.DROP))))
    }

    @Test
    fun stationsGoAfterTheCellsNames() {
        val report = MessageFact(FactKind.MEAS_A3, "B3 · PCI 429 −95 dBm, PCI 42 −101 dBm +1", "−90 dBm", cells = listOf(lte(1801, 429), lte(1801, 42), lte(1801, 7)))
        val text = "A3 · neighbour: B3 · PCI 429 −95 dBm, PCI 42 −101 dBm +1 (serving −90 dBm)"
        assertEquals("A3 · neighbour: B3 · PCI 429 (one) −95 dBm, PCI 42 (two) −101 dBm +1 (serving −90 dBm)", withStations(text, report, listOf("one", "two", "three")))
        assertEquals("A3 · neighbour: B3 · PCI 429 −95 dBm, PCI 42 (two) −101 dBm +1 (serving −90 dBm)", withStations(text, report, listOf(null, "two", null)))
        assertEquals(text, withStations(text, report, emptyList()))
        // PCI 42 is not the beginning of PCI 429, whichever comes first, and the same PCI twice are two cells.
        val twice = MessageFact(FactKind.MEAS, "PCI 429, PCI 42, PCI 42", cells = listOf(lte(1, 42), lte(2, 42)))
        assertEquals("PCI 429, PCI 42 (a), PCI 42 (b)", withStations("PCI 429, PCI 42, PCI 42", twice, listOf("a", "b")))
        // An identity split by the file; one the text has split already stays as it is.
        val nr = MessageFact(FactKind.CELL, "262-02 · n78 · NCI 90374366", cells = listOf(NamedCell(Rat.NR, 641760, 748, id = 90374366)))
        assertEquals("262-02 · n78 · NCI 90374366 (gNB 5516/222)", withStations("262-02 · n78 · NCI 90374366", nr, listOf("gNB 5516/222")))
        val lte = MessageFact(FactKind.CELL, "B3 · eNB 13321/2", cells = listOf(NamedCell(Rat.LTE, 1801, 429, id = 13321L * 256 + 2)))
        assertEquals("B3 · eNB 13321/2", withStations("B3 · eNB 13321/2", lte, listOf("eNB 13321/2")))
    }

    @Test
    fun numbersStayWithTheirNamesAndUnits() {
        assertEquals("B20 · PCI\u00A055 (eNB\u00A0105046/4) −99\u00A0dBm, PCI\u00A050 +1", unbroken("B20 · PCI 55 (eNB 105046/4) −99 dBm, PCI 50 +1"))
        assertEquals("n78 · 90\u00A0MHz · −8.5\u00A0dB · ACI 5 dots", unbroken("n78 · 90 MHz · −8.5 dB · ACI 5 dots"))
    }

    @Test
    fun whatAStationIsKnownBy() {
        val stations = MessageStations(session(listOf(2_000L to serving(13321, 1, 302, 1801)), listOf(2_000L to mill)), 0, files)
        val harbour = lte(6300, 429)
        val match = stations.of(harbour, 2_500)
        assertEquals(listOf("PCI 429", "eNB 13444/1", "HAF-1", "0°"), stationDetails(MessageFact(FactKind.HANDOVER, ""), harbour, match))
        assertEquals("the carrier's band in CA", listOf("B20", "PCI 429", "eNB 13444/1", "HAF-1", "0°"), stationDetails(MessageFact(FactKind.CA, ""), harbour, match))
        assertEquals(listOf("PCI 5"), stationDetails(MessageFact(FactKind.MEAS_A3, ""), lte(6300, 5), null))
    }
}
