package com.efira.app.modem.mtk

import com.efira.app.modem.CellRole
import com.efira.app.modem.NetworkMode
import com.efira.app.modem.RadioCell
import com.efira.app.modem.RadioSnapshot
import com.efira.app.modem.Rat
import com.efira.app.modem.Reading
import com.efira.app.modem.SimRadio
import com.efira.app.modem.SourceKind
import com.efira.app.modem.asn1.AsnNode
import com.efira.app.modem.asn1.MessageDecoder
import com.efira.app.modem.qc.DiagStats
import com.efira.app.modem.qc.L3Message
import com.efira.app.modem.qc.QcLogRaw
import com.efira.app.modem.qc.hexToBytes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** MtkNr and MtkLte on records from a Dimensity 8400 modem log (resources mtk/dimensity8400_*.txt). */
class MtkDimensityTest {
    private fun lines(name: String): List<String> =
        javaClass.getResourceAsStream("/mtk/$name")!!.bufferedReader().readLines().filter { it.isNotBlank() && !it.startsWith("#") }

    private fun records(name: String): List<MtkNr.Record> = lines(name).map { line -> line.split(' ').let { (age, hex) -> MtkNr.record(age.toLong(), hexToBytes(hex))!! } }

    private val events: List<MtkNr.Record> = lines("dimensity8400_events.txt").map { MtkNr.record(0, hexToBytes(it))!! }

    /** RRC reporting no serving cell: "ERRC Serving Cell Info" v9 with every field all ones. */
    private val NO_CELL =
        "119c0000180a007129a60071faf80a0fa201c5ab0900ffffffffffffffffffffffffff000000ffffffffffffffffffffffffffffffff000000010000" +
        "ffffffffff000000ffffffffff000000ffffffffff000000ffffffffff000000ffffffffff000000ffffffffff000000ffffffffff000000ffffffff" +
        "ff000000ffffffffff000000ffffffffff000000ffffffffff000000ffffffffff000000"

    @Test
    fun twoNrCarriersUnderLoad() {
        val stats = DiagStats.parse(MtkNr.statistics(records("dimensity8400_nr.txt"))!!)
        val (p, s) = stats.nr.also { assertEquals(2, it.size) }
        // The cell and its configuration (v33): bandwidths and the carrier centres in both directions.
        assertEquals("372750 598 3 20 15", listOf(p.arfcn, p.pci, p.band, p.bandwidthMhz, p.scsKhz).joinToString(" "))
        assertEquals("628800 625 78 80 30", listOf(s.arfcn, s.pci, s.band, s.bandwidthMhz, s.scsKhz).joinToString(" "))
        assertEquals(listOf(373020L, 354020L, 630000L, 630000L), listOf(p.dlArfcn, p.uplinkArfcn, s.dlArfcn, s.uplinkArfcn))
        assertEquals(listOf(4, 4), listOf(p.maxLayers, s.maxLayers))
        // Active BWP: the single dedicated BWP vodafone.de configures on these carriers (per its RRC on a Pixel 9).
        assertEquals(listOf(1, 1), listOf(p.bwp, s.bwp))
        // Measured on each carrier's own TRS.
        assertEquals(listOf(-99.0, -117.0), listOf(p.csiRsrp, s.csiRsrp))
        // 10285 kB/s passed of 13479 bytes per block × 863 blocks; 24621 of 20568 × 1315.
        assertEquals(82.28, p.dlMacMbps!!, 1e-9)
        assertEquals(13479 * 863 * 8 / 1e6, p.dlPhyMbps!!, 0.01)
        assertEquals(196.968, s.dlMacMbps!!, 1e-9)
        assertEquals(20568 * 1315 * 8 / 1e6, s.dlPhyMbps!!, 0.01)
        assertEquals(862.0, p.dlGrants!!, 0.5)
        assertEquals(1313.7, s.dlGrants!!, 0.5)
        assertEquals(11.0, p.bler!!, 0.0)
        // UL: 1593 bytes × 254 grants; MAC is that minus retransmissions.
        assertEquals(1593 * 254 * 8 / 1e6, p.ulPhyMbps!!, 1e-9)
        assertEquals(p.ulPhyMbps!! * 0.91, p.ulMacMbps!!, 1e-9)
        assertEquals(253.7, p.ulGrants!!, 0.2)
        // No DCI Info in this log: DCI Stats' mean RBs per grant (not per slot).
        assertEquals(89.0, p.rbs!!, 0.0)
        assertEquals(20.0, p.ulRbs!!, 0.0)
        assertEquals("64QAM", p.ulModulation)
        assertEquals("SISO", p.ulTxMode)
        // PUCCH: "Transmitted Power" is 0 in every record, so the power control's value is used.
        assertEquals(6.0 / 40, p.ulPucch!!, 1e-9)
        // All four receive antennas, and the TRS SINR.
        assertEquals(listOf(4, 4), listOf(p.rxAntennas, s.rxAntennas))
        assertEquals(4, p.rsrpRx!!.count { it != null })
        assertEquals(14.0, p.csiSinr!!, 2.0)
        // Layer rates: PDCP occupies a whole word.
        val layers = stats.nrLayers!!
        assertEquals(270.48348, layers.macDown, 1e-6)
        assertEquals(269.904192, layers.rlcDown!!, 1e-6)
        assertEquals(290.482152, layers.pdcpDown!!, 1e-6)
        assertEquals(2.137096, layers.pdcpUp!!, 1e-6)
    }

    @Test
    fun powersAndGrantsNearIdle() {
        val nr = MtkNr.statistics(events.filter { it.code == MtkIcdLayouts.NR_PUSCH || it.code == MtkIcdLayouts.NR_PUCCH || it.code == MtkIcdLayouts.NR_DCI } +
            records("dimensity8400_nr.txt").filter { it.code == MtkNrLayouts.SERVING })!!
        val p = DiagStats.parse(nr).nr.first()
        assertEquals(24.0, p.ulPower!!, 0.0)
        assertEquals(12.0, p.ulPucch!!, 1.5)
        assertEquals(2.0, p.ulRbs!!, 0.0)
        assertEquals("16QAM", p.ulModulation)
    }

    @Test
    fun eventsOfTheRrcStateTheTimingAndTheHeadroom() {
        val heard = MtkNr.Heard()
        val states = events.filter { it.code == MtkIcdLayouts.NR_RRC_STATE }.map { heard.on(it.code, it.body, 0); heard.rrc }
        assertEquals(listOf("IDLE", null, "IDLE", "CONNECTING", "CONNECTED"), states.take(5))
        for (e in events) if (e.code != MtkIcdLayouts.NR_RRC_STATE) heard.on(e.code, e.body, 1_000)
        // N_TA of 160 T_s (TA 10 from the RAR), then 176 from the MAC; the 168 belongs to the SCell's TAG.
        assertEquals(11, heard.advance(15))
        assertEquals(22, heard.advance(30))
        assertEquals(-7, heard.headroom(0, 2_000))
        assertNull(heard.headroom(0, 10_000))
    }

    @Test
    fun theStacksAreCountedFromOne() {
        val cell = RadioCell(rat = Rat.NR, role = CellRole.PRIMARY, pci = 598, arfcn = 372750)
        val other = cell.copy(pci = 12)
        fun sim(slot: Int, c: RadioCell) = SimRadio(slot + 1, slot, "SIM", NetworkMode.entries.first(), listOf(c))
        val reading = Reading.Cells(RadioSnapshot(SourceKind.MEDIATEK, 0, listOf(sim(0, cell), sim(1, other))))
        // All states but the last one (the next release).
        val heard = MtkNr.Heard().also { h -> for (e in events.filterIndexed { k, e -> k != 5 || e.code != MtkIcdLayouts.NR_RRC_STATE }) h.on(e.code, e.body, 1_000) }
        val told = MediatekSource.withRecords(reading, records("dimensity8400_nr.txt"), mapOf(1 to (625 to 21)), heard = mapOf(1 to heard), now = 2_000)
        val (first, second) = told.snapshot.sims
        assertNull(second.diag)
        assertEquals(2, first.diag!!.nr.size)
        // The n78 access gave a different TA (21); the PCell's comes from the modem's timing update.
        assertEquals(11, first.diag!!.nrTimingAdvance)
        assertEquals(-7.0, first.diag!!.nr.first().ulPowerHeadroom!!, 0.0)
        assertEquals("CONNECTED", first.diag!!.nrRrcState)
        assertEquals(-98.0, first.cells.first().csiRsrp!!, 3.0)
    }

    @Test
    fun twoEmptySimsBothTakeTheirOwnStack() {
        // Raw MediaTek log (MediatekRaw): two empty SimRadios (slot 0 and slot 1) with real Dimensity 800U 0x7001 v3
        // records on protocol stacks 1 (EARFCN 1849) and 2 (EARFCN 523). Stack 1's LTE primary cell must not pull
        // stack 2 onto slot 0 and drop SIM 2.
        val p1 = MtkNr.record(50, hexToBytes("113c0000180a017029460170b6249c6e8201c01003ef0000390700082b482303b5ffb5ffa4fff3f3f300c0ffc0ffafff0d0b0d000000000000000000"))!!
        val p2 = MtkNr.record(50, hexToBytes("113c0000280a01703946017004df9b6e8201fe5203ef00000b02000844452203b2ffb2ffaefff4f4f400bdffbdffb8ff282828000000000000000000"))!!
        val empty = Reading.Cells(RadioSnapshot(SourceKind.MEDIATEK, 0, listOf(
            SimRadio(1, 0, "", NetworkMode.NONE, emptyList()),
            SimRadio(2, 1, "", NetworkMode.NONE, emptyList()),
        )))
        val told = MediatekSource.withRecords(empty, listOf(p1, p2))
        val (first, second) = told.snapshot.sims
        assertEquals(1849, first.primary!!.arfcn)
        assertEquals(239, first.primary!!.pci)
        assertEquals(523, second.primary!!.arfcn)
        assertEquals(239, second.primary!!.pci)
        assertNotNull(first.diag)
        assertNotNull(second.diag)
    }

    /**
     * Dimensity 8400 on Telekom.de NR NSA: neighbour records hold one beam in each of their 16 blocks, and the serving
     * cell's record lists its other beams. All must be read, not just the first block.
     */
    @Test
    fun everyBeamHeard() {
        val stats = DiagStats.parse(MtkNr.statistics(records("dimensity8400_beams.txt"))!!)
        assertEquals(4, stats.nr.single().ssb)
        val beams = stats.nrNeighbours!!
        assertEquals(
            ("708/0 708/1 708/2 708/6 709/1 709/2 709/3 709/4 709/5 709/6 935/5 651/6 687/2 438/2 " +
                "652/0 652/1 652/2 652/3 652/5 652/6").split(' ').toSet(),
            beams.map { "${it.pci}/${it.beam}" }.toSet(),
        )
        assertEquals(beams.size, beams.map { it.pci to it.beam }.toSet().size)
        // Strongest first; each beam at its last measurement (708 beam 0: last block of the last record).
        assertEquals(beams.map { it.rsrp }.sortedDescending(), beams.map { it.rsrp })
        assertEquals(listOf(641760L, 708L, -86.0, -10.0, 19.0), beams.first().let { listOf(it.arfcn, it.pci.toLong(), it.rsrp, it.rsrq, it.sinr) })
        // The serving cell's weakest beam, from its own record.
        assertEquals(listOf(-107.0, -26.0, -16.0), beams.single { it.pci == 652 && it.beam == 0 }.let { listOf(it.rsrp, it.rsrq, it.sinr) })

        // The modem's beams, one cell each, replace Android's NR neighbours (beamless, on any channel).
        val leg = RadioCell(rat = Rat.NR, role = CellRole.SECONDARY, pci = 652, arfcn = 641760)
        val android = listOf(708, 709, 935, 687, 651).map { RadioCell(rat = Rat.NR, role = CellRole.NEIGHBOUR, pci = it, arfcn = 641760, rsrp = -100.0) }
        val elsewhere = RadioCell(rat = Rat.NR, role = CellRole.NEIGHBOUR, pci = 100, arfcn = 627264, rsrp = -95.0)
        val sim = SimRadio(2, 1, "SIM", NetworkMode.NR_NSA, listOf(RadioCell(rat = Rat.LTE, role = CellRole.PRIMARY, pci = 364, arfcn = 1300), leg) + android + elsewhere)
        val told = MediatekSource.withRecords(Reading.Cells(RadioSnapshot(SourceKind.MEDIATEK, 0, listOf(sim))), records("dimensity8400_beams.txt")).snapshot.sims.single()
        val nr = told.cells.filter { it.rat == Rat.NR && it.role == CellRole.NEIGHBOUR }
        assertEquals(beams.size, nr.size)
        assertEquals(emptyList<RadioCell>(), nr.filter { it.beam == null })
        // These records have no LTE serving measurement, so this is SA with 652 as the PCell.
        assertEquals(4, told.cells.single { it.role != CellRole.NEIGHBOUR && it.rat == Rat.NR }.beam)
    }

    private fun sim(mode: NetworkMode, vararg cells: RadioCell) = Reading.Cells(RadioSnapshot(SourceKind.MEDIATEK, 0, listOf(SimRadio(1, 0, "SIM", mode, cells.toList()))))

    /**
     * Handover on a Dimensity 8400 (vodafone.de): RRC reports the new cell 0.46 s earlier and the L1 measures it,
     * while Android still reports the old one (it lags 1–2 s). Serving cell, identity and RAT come from the modem.
     */
    @Test
    fun theServingCellIsTheModems() {
        val records = records("dimensity8400_handover.txt")
        val left = RadioCell(rat = Rat.LTE, role = CellRole.PRIMARY, mcc = "262", mnc = "02", tac = 44375, cellId = 10335776, pci = 318, arfcn = 9460, rsrp = -101.0, rssi = -61.0)
        val told = MediatekSource.withRecords(sim(NetworkMode.NR_SA, left), records).snapshot.sims.single()
        val p = told.primary!!
        assertEquals("LTE 6300/129 262-02 44375 10335746 20 10000", "${p.rat} ${p.arfcn}/${p.pci} ${p.mcc}-${p.mnc} ${p.tac} ${p.cellId} ${p.band} ${p.bandwidthKhz}")
        // RSSI from the measurement (−61 was Android's), for the SCell too.
        assertEquals(-90.0, p.rssi!!, 6.0)
        assertNotNull(told.secondary.single { it.rat == Rat.LTE && it.pci == 108 }.rssi)
        // LTE-A: the SCell is measured, and no CA record here marks it as configured but inactive.
        assertEquals(NetworkMode.LTE_CA, told.mode)
        assertTrue(told.cells.none { it.pci == 318 && it.arfcn == 9460 && it.role != CellRole.NEIGHBOUR })
        // Before RRC reports it (app started later): identity from Android for the same cell, none from another cell.
        val measuredOnly = records.filter { it.code == MtkIcdLayouts.LTE_SERVING }
        val same = left.copy(pci = 129, arfcn = 6300, cellId = 10335746)
        assertEquals(10335746L, MediatekSource.withRecords(sim(NetworkMode.LTE, same), measuredOnly).snapshot.sims.single().primary!!.cellId)
        val unnamed = MediatekSource.withRecords(sim(NetworkMode.LTE, left), measuredOnly).snapshot.sims.single().primary!!
        assertEquals("6300/129 null null null", "${unnamed.arfcn}/${unnamed.pci} ${unnamed.mcc} ${unnamed.tac} ${unnamed.cellId}")
        // Kept across rounds: RRC reports a cell once, and the helper keeps only 16 of these records, SCells' included.
        val kept = HashMap<Int, Pair<Long, MtkLte.Identity>>()
        MediatekSource.withRecords(sim(NetworkMode.LTE, left), records, identities = kept)
        assertEquals(10335746L, MediatekSource.withRecords(sim(NetworkMode.LTE, left), measuredOnly, identities = kept).snapshot.sims.single().primary!!.cellId)
        // A later "no cell" report (all fields all ones; seen for 0.5 s while the same cell was measured) keeps it.
        val nothing = hexToBytes(NO_CELL)
        val named = records.last { it.code == MtkIcdLayouts.LTE_SERVING_INFO && MtkLte.identity(it.body)?.index == 0 }
        val later = MtkNr.record(10, nothing.copyOf().also { r -> java.nio.ByteBuffer.wrap(r).order(java.nio.ByteOrder.LITTLE_ENDIAN).putInt(12, (named.timeMs!! + 300).toInt()) })!!
        assertNull(MtkLte.identity(later.body)!!.earfcn)
        assertEquals(10335746L, MtkLte.identityOf(listOf(named, later), null)!!.second.cellId)
    }

    /** SA: the cell, its identity from the RRC event, and its SCell come from the modem. */
    @Test
    fun nrAloneNamesItsCell() {
        val all = records("dimensity8400_sa_cell.txt")
        val heard = MtkNr.Heard().also { h -> for (e in all.filter { it.code == MtkIcdLayouts.NR_SERVING_EVENT }) h.on(e.code, e.body, 0, e.timeMs) }
        val told = MtkNr.nrIdentity(all.single { it.code == MtkIcdLayouts.NR_SERVING_EVENT }.body)!!
        assertEquals("0 372750 598 262 02 44375 76480734 3 20", listOf(told.group, told.arfcn, told.pci, told.mcc, told.mnc, told.tac, told.nci, told.band, told.bandwidthMhz).joinToString(" "))
        // Android still reports the previous LTE cell.
        val sim = MediatekSource.withRecords(sim(NetworkMode.LTE, RadioCell(rat = Rat.LTE, role = CellRole.PRIMARY, pci = 129, arfcn = 6300)), all.filter { it.code == MtkNrLayouts.SERVING }, heard = mapOf(1 to heard))
            .snapshot.sims.single()
        assertEquals(NetworkMode.NR_SA, sim.mode)
        val p = sim.primary!!
        assertEquals("NR 372750/598 262-02 44375 76480734 3", "${p.rat} ${p.arfcn}/${p.pci} ${p.mcc}-${p.mnc} ${p.tac} ${p.cellId} ${p.band}")
        assertEquals(listOf(625), sim.secondary.map { it.pci })
        assertTrue(sim.cells.none { it.rat == Rat.LTE })
    }

    /**
     * NR-DC from the modem's own events: the secondary group's SpCell ("NRRC Serving Cell Event", Cell group ID 1)
     * counts while the RRC state is NR-DC's (11, 12), not EN-DC's (9, 10). No NR-DC record exists: the SA cell's event
     * and an RRC state event of this log with the group, validity and state bytes changed.
     */
    @Test
    fun nrDcsPscellFromTheModem() {
        val cell = records("dimensity8400_sa_cell.txt").single { it.code == MtkIcdLayouts.NR_SERVING_EVENT }.body
        val state = events.first { it.code == MtkIcdLayouts.NR_RRC_STATE }.body
        fun state(n: Int) = state.copyOf().also { it[1] = n.toByte() }
        val heard = MtkNr.Heard()
        heard.on(MtkIcdLayouts.NR_SERVING_EVENT, cell.copyOf().also { it[1] = 1 }, 0)
        assertNull(heard.nrdcCell)
        heard.on(MtkIcdLayouts.NR_RRC_STATE, state(11), 0)
        assertEquals(372_750L to 598, heard.nrdcCell?.let { it.arfcn to it.pci })
        // The master group's cell is a different event.
        assertNull(heard.nrCell)
        heard.on(MtkIcdLayouts.NR_RRC_STATE, state(12), 0)
        assertEquals(598, heard.nrdcCell?.pci)
        heard.on(MtkIcdLayouts.NR_RRC_STATE, state(9), 0)
        assertNull(heard.nrdcCell)
        heard.on(MtkIcdLayouts.NR_RRC_STATE, state(11), 0)
        // The group without a cell: released.
        heard.on(MtkIcdLayouts.NR_SERVING_EVENT, cell.copyOf().also { it[1] = 1; it[2] = 0 }, 0)
        assertNull(heard.nrdcCell)

        // The carrier that is that cell is marked, never the PCell.
        val cells = org.json.JSONArray(
            listOf("""{"cc":0,"pcell":true,"pci":598,"arfcn":372750}""", """{"cc":1,"pcell":false,"pci":625,"arfcn":628800}""").map { org.json.JSONObject(it) },
        )
        MtkNr.markNrdc(cells, MtkNr.NrIdentity(1, 628_800, 625, null, null, null, null, 78, null))
        MtkNr.markNrdc(cells, MtkNr.NrIdentity(1, 372_750, 598, null, null, null, null, 3, null))
        assertEquals(listOf(false, true), (0 until 2).map { cells.getJSONObject(it).optBoolean("scg") })

        // n77 PCell, n261 PSCell (Verizon): every n261 carrier is the secondary group's, the n77 SCell is not.
        val split = org.json.JSONArray(
            listOf(
                """{"cc":0,"pcell":true,"pci":522,"arfcn":647328}""", """{"cc":1,"pcell":false,"pci":17,"arfcn":653952}""",
                """{"cc":2,"pcell":false,"pci":955,"arfcn":2074267}""", """{"cc":3,"pcell":false,"pci":955,"arfcn":2075934}""",
            ).map { org.json.JSONObject(it) },
        )
        MtkNr.markNrdc(split, MtkNr.NrIdentity(1, 2_074_267, 955, null, null, null, null, 261, null))
        assertEquals(listOf(false, false, true, true), (0 until 4).map { split.getJSONObject(it).optBoolean("scg") })
    }

    @Test
    fun lteCellsHeardFromNr() {
        val cells = MtkNr.lteCells(events.filter { it.code == MtkIcdLayouts.NR_LTE_CELLS })
        assertEquals("100/174 -91.0 -9.5 15.5, 9460/318 -102.0 -12.0 7.5, 6300/129 -105.0 -11.5 9.5", cells.joinToString { "${it.earfcn}/${it.pci} ${it.rsrp} ${it.rsrq} ${it.sinr}" })
    }

    @Test
    fun lteUnderLoad() {
        val stats = DiagStats.parse(MtkLte.statistics(records("dimensity8400_lte.txt"))!!)
        val p = stats.carriers.first()
        assertEquals("100 174 20.0", listOf(p.earfcn, p.pci, p.bandwidthMhz).joinToString(" "))
        // 17.5 Mbit/s passed per codeword at 9 % and 10 % BLER.
        assertEquals(17.511192 / 0.91 + 17.46856 / 0.90, p.mbps, 1e-6)
        // Two of four receive antennas in use; the cell's transmit antennas from its PBCH.
        assertEquals("2 x 2", "${p.txAntennas} x ${p.rxAntennas}")
        assertEquals(2, p.rsrpRx!!.size)
        assertEquals(106.0, p.pathloss!!, 4.0)
        val layers = stats.lteLayers!!
        assertEquals(48.614568, layers.macDown, 1e-6)
        assertEquals(0x04ab3818 / 1e6, layers.pdcpDown!!, 1e-6)
        assertEquals(0x10dd60 / 1e6, layers.pdcpUp!!, 1e-6)
    }

    @Test
    fun lteSinrTheModemLeftUncomputedComesFromTheRawSamples() {
        // A Dimensity 8400's deactivated B20 SCell (vodafone.de): 40 dB on every antenna, samples of 12 and 11 dB.
        val body = hexToBytes(
            "082903009c1800082a026403fff8f8f7b1ffadffb1ffb8ffb3ffb8ff28282800ff7fff7fff7fff7f0000ffffa5ffa0ffa5ff0000" +
                "a4ffa0ffa4ffb1ffacffb1fff7f7f700b9ffb4ffb9ff0c0b0c00a5ffa0ffa5ffb0ffacffb0fff8f8f700b8ffb3ffb8ff0b0b0b00",
        )
        val scell = MtkLte.serving(body)!!
        assertEquals("1 6300 297 -79.0", "${scell.carrier} ${scell.earfcn} ${scell.pci} ${scell.rsrp}")
        assertEquals(12.0, scell.sinr!!, 0.0)
        assertEquals(listOf(11.0, 12.0), scell.sinrRx)
        // The second sample not taken, as the modem writes it: the first alone.
        val one = body.copyOf().also { b -> for (k in 78 until 104) b[k] = if (k % 2 == 0) -1 else 0 }
        assertEquals(12.0, MtkLte.serving(one)!!.sinr!!, 0.0)
        // Version 7 has no samples: no SINR rather than 40.
        val older = MtkLte.serving(body.copyOf().also { it[0] = 7 })!!
        assertNull(older.sinr)
        assertTrue(older.sinrRx.isEmpty())
        // A computed SINR stays as it is.
        assertEquals(9.0, MtkLte.serving(body.copyOf().also { it[28] = 9 })!!.sinr!!, 0.0)
    }

    @Test
    fun lteReceiveAntennasOnlyFromTheFourChainRecord() {
        val all = records("dimensity8400_lte.txt")
        val chains = all.single { it.code == MtkIcdLayouts.LTE_RX }
        fun pcell(list: List<MtkNr.Record>) = DiagStats.parse(MtkLte.statistics(list)!!).carriers.first()
        // Every chain at -145 dBm (not measured in that record, as for most of an SCell's): no count, so the cell's
        // last one is held, rather than the serving measurement's RX0 and RX1 counted as two.
        val empty = chains.body.copyOf().also { b -> for (k in 0..3) { b[4 + 2 * k] = 0x6F; b[5 + 2 * k] = 0xFF.toByte() } }
        val quiet = pcell(all - chains + MtkNr.Record(chains.code, chains.ageMs, empty))
        assertNull(quiet.rxAntennas)
        assertEquals(2, quiet.rsrpRx!!.size)
        // A modem without the four-chain record: the serving measurement's two.
        assertEquals(2, pcell(all - chains).rxAntennas)
        // A record from before a handover: PCell index 0 measured PCI 175 after it, so the chains are the old cell's.
        val serving = all.filter { it.code == MtkIcdLayouts.LTE_SERVING }.minBy { it.ageMs }
        val moved = serving.body.copyOf().also { it[1] = (it[1].toInt() or 1).toByte() }
        val after = pcell(all + MtkNr.Record(serving.code, chains.ageMs - 10, moved))
        assertEquals(175, after.pci)
        assertNull(after.rxAntennas)
    }

    /** The relevant lines of a Dimensity 8400's md1_mdmlayout, as the helper passes them on. */
    private val layout = MtkLayout.parse(
        """
        ###### VER 2.0 ######
        #OTA_INFO
        DHL_PEER_TEST(19923045), OTA_MSG_OFFSET, 52
        #GLOBAL_ID
        PROTOCOL_SECTION__NR_START(1300)
        PROTOCOL_SECTION__NR_RRC_BCCH_BCH(1300)
        PROTOCOL_SECTION__LTE_RRC_UE_EUTRA_CAP(708)
        PROTOCOL_SECTION__LTE_RRC_UE_CAPABILITY_ENQUIRY_FROM_NR(709)
        PROTOCOL_SECTION__NR_RRC_FREQ_BAND_LIST_IE(1316)
        PROTOCOL_SECTION__NR_RRC_UE_CAPABILITY_REQUEST_FILTER_NR_IE(1317)
        PROTOCOL_SECTION__NR_SIB1(1318)
        PROTOCOL_SECTION__NR_SystemInformation(1319)
        PROTOCOL_SECTION__NR_RRC_CAPABILITY_ENQUIRY_EXT_IE(1321)
        PROTOCOL_SECTION__NAS_SMS_RPDU(405)
        #MSG_INFO
        MSG_ID_EM_IMC_SIP_INFO_IND(17468), em_info, 56, 4
        MSG_ID_EM_IMC_SIP_INFO_IND(17468), direction, 198, 1
        MSG_ID_EM_IMC_SIP_INFO_IND(17468), sim_slot_id, 216, 1
        #SIM2_INFO
        753
        #PEER_INFO
        MSG_PEERSIZE_OFFSET, 28, 4
        MSG_ID_EM_IMC_SIP_INFO_IND(17468), PEER_OFFSET, 228
        #PEER_INFO_WITHOUT_HEADER
        MSG_ID_EM_IMC_SIP_INFO_IND(17468), PEER_OFFSET, 999
        """.trimIndent().lineSequence(),
    )

    @Test
    fun channelsByTheirNames() {
        fun of(id: Int) = MtkSignal.channel(id, layout.channels[id])
        // This modem numbers NR SIB1 as 1318; 1317, the table's number for it, means something else here.
        assertEquals(listOf(1300, 708, 709, 1316, 1390, 1317, 1318, 1392), listOf(1300, 708, 709, 1316, 1317, 1318, 1319, 1321).map(::of))
        // Not decoded; without the phone's names, the table's numbers apply.
        assertNull(of(405))
        assertEquals(1317, MtkSignal.channel(1317, null))
        assertNull(MtkSignal.channel(1321, null))
    }

    @Test
    fun piecesOfTheCapabilityExchange() {
        val decoder = MessageDecoder { name -> java.io.FileInputStream(java.io.File("src/main/assets/$name")) }
        fun piece(id: Int, hex: String): Pair<L3Message, AsnNode> {
            val raw = QcLogRaw(1, 0, 1, MtkSignal.OTA, MtkSignal.otaPayload(MtkSignal.channel(id, layout.channels[id])!!, ByteArray(0), hexToBytes(hex)))
            val message = MtkSignal.log(raw) as L3Message
            return message to decoder.decode(message)!!
        }
        val (enquiry, tree) = piece(709, "0403300030303898d8f8")
        assertEquals("UE Capability Enquiry LTE_RRC false", "${enquiry.name} ${enquiry.layer} ${enquiry.uplink}")
        assertEquals("eutra", tree.find("ue-CapabilityRequest")!!.children.first().value)
        val (bands, list) = piece(1316, "00e04c0000200e06e001401b809a")
        assertEquals("Freq Band List NR_RRC", "${bands.name} ${bands.layer}")
        assertEquals("20", list.children.first().find("bandEUTRA")!!.value)
        assertEquals("true", piece(1321, "f80203c100").second.find("omitEN-DC")!!.value)
    }

    /** Only broadcast messages are reported twice; dedicated ones may legitimately repeat. */
    @Test
    fun whatMayComeTwice() {
        fun broadcast(id: Int, hex: String) = MtkSignal.broadcast(MtkSignal.otaPayload(id, ByteArray(0), hexToBytes(hex)))
        assertEquals(listOf(true, true, true), listOf(broadcast(701, "0040"), broadcast(1310, "0040"), broadcast(1318, "0040")))
        // RRC Reconfiguration Complete, Measurement Report, PDU Session Modification Complete.
        assertEquals(listOf(false, false, false, false), listOf(broadcast(1302, "0a00"), broadcast(706, "1200"), broadcast(803, "2e0101cc"), broadcast(804, "7e0043")))
    }

    @Test
    fun sipOutOfAnEngineeringMessage() {
        val message = layout.message(layout.idOf(MtkSignal.SIP_MESSAGE)!!)!!
        val text = "SIP/2.0 200 OK\r\nCSeq: 2 REGISTER\r\nCall-ID: a@b\r\n\r\n"
        val record = ByteArray(228) + text.toByteArray() + ByteArray(3)
        record[0] = 0x13
        record[198] = 1
        record[216] = 1
        val (sim, payload) = MtkSignal.sipMessage(message, record)!!
        assertEquals(2, sim)
        val shown = MtkSignal.log(QcLogRaw(1, 0, sim, MtkSignal.SIP, payload)) as L3Message
        assertEquals("200 OK REGISTER false", "${shown.name} ${shown.detail} ${shown.uplink}")
        assertEquals(text, String(shown.pdu))
        // Not the start of a message; and a record with only the message's first line.
        assertNull(MtkSignal.sipMessage(message, ByteArray(400)))
        assertNull(MtkSignal.sipPayload(hexToBytes("04000101010ac800") + "SIP/2.0 200 OK".toByteArray() + ByteArray(600)))
    }
}
