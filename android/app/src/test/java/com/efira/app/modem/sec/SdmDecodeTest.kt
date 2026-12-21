package com.efira.app.modem.sec

import com.efira.app.modem.CellRole
import com.efira.app.modem.NetworkMode
import com.efira.app.modem.Rat
import com.efira.app.modem.Reading
import com.efira.app.modem.SourceKind
import com.efira.app.modem.qc.L3Layer
import com.efira.app.modem.qc.L3Message
import com.efira.app.modem.qc.QcLogRaw
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

/** Synthetic items in the layouts of a Shannon modem with interface version 9 (Exynos 5400). */
class SdmDecodeTest {
    /** What the Shannon decoder keeps between readings and packets: each test its own. */
    private val sdm = SdmState()

    private class Out {
        val stream = ByteArrayOutputStream()
        fun u8(v: Int) = apply { stream.write(v and 0xFF) }
        fun u16(v: Int) = apply { u8(v); u8(v shr 8) }
        fun u32(v: Int) = apply { u16(v); u16(v shr 16) }
        fun bytes() = stream.toByteArray()
    }

    private fun item(bytes: ByteArray, age: Int = 100) = SdmItem(age, bytes)

    /** Common basic information: the technology first (0x17 LTE, 0x20 NR NSA). */
    private fun basic(rat: Int) = Out().u8(rat).u8(0).u8(2).u32(1_815_000_000).u32(1_720_000_000).bytes()

    /** LTE PHY cell info: PLMN 25501, EARFCN 1300, PCI 99, RSSI −70.5, RSRP −98.25, RSRQ −6, LTE and NR neighbours. */
    private fun cellInfo(): ByteArray = Out()
        .u32(25501).u32(0).u32(1300).u16(99).u16(0).u16(-7050).u16(0).u32(9825).u32(600).u8(2)
        .u8(0).u32(6400).u16(176).u16(0).u16(7600).u32(11000).u32(1700).u16(0)
        .u8(6).u32(641760).u16(748).u16(0).u16(8600).u32(11400).u32(1200).u16(0)
        .bytes()

    /** LTE RRC serving cell: ECI 0x0019A2D07 (eNB 105005, cell 7), PLMN 25501, TAC 1498 (big-endian), band 3. */
    private fun servingCell(): ByteArray = Out().u32(0x019A2D07).u32(0).u32(0).u32(25501).u8(0x05).u8(0xDA).u16(3).bytes()

    /** LTE CA info: the PCell on 1300 / 99 (20 MHz, band 3) and one activated SCell on 6400 / 55 (10 MHz, band 20). */
    private fun caInfo(): ByteArray {
        val o = Out().u8(0).u8(1).u32(1200).u32(300)
        // PCell: PCI, DL EARFCN, BW code, band, UL EARFCN, UL BW, UL band, TM, RSRP, RSRQ, RSSI, SINR, rank, CQI, kbps.
        o.u16(99).u32(1300).u8(5).u8(3).u32(19300).u8(5).u8(3).u8(4).u16(-98).u16(-6).u16(-70).u16(18).u8(2).u8(11).u32(1000).u32(300)
        // SCell: configured, activated, then the same.
        o.u8(1).u8(1).u16(55).u32(6400).u8(3).u8(20).u32(0).u8(0).u8(0).u8(0).u16(-104).u16(-10).u16(-78).u16(6).u8(2).u8(7).u32(200).u32(0).u8(0)
        return o.bytes()
    }

    private fun raw(rat: Int = 0x17, vararg extra: Pair<Int, SdmItem>) = SdmRaw(
        at = 1_000L, icd = 900,
        sims = listOf(
            SdmSimRaw(
                slot = 0, subscriptionId = 3, carrier = "Test", known = true,
                items = mapOf(
                    SdmRaw.key(0x01, 0x00) to item(basic(rat)),
                    SdmRaw.key(0x02, 0x02) to item(cellInfo()),
                    SdmRaw.key(0x02, 0x50) to item(servingCell(), age = 60_000),
                    SdmRaw.key(0x02, 0x19) to item(caInfo()),
                ) + extra,
            ),
        ),
    )

    @Test
    fun nrServingCellsTacIsBigEndianEvenOnInterface702() {
        // Real Exynos 5300 (g5300g-220908, ICD 7.02) n41 SA metric 43 + metric 31, NCI and TAC replaced: the TAC is
        // bytes 24..26 big-endian, as in the cell's over-the-air SIB1; that firmware's Android RIL byte-swapped it.
        fun hex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        val m43 = hex("2b0000000100000053020000ae0d080029000301000206001300100000000000123456530200004ed707002900ffffffffffffffffffffffffffffffffff")
        val m31 = hex("1f00000029000000ae0d080001000000530200009ee6ffffbefbffffa306000036f2ffff03b2e7ffffcbe7ffff18ddffff50b0ffff50b0ffffbefbffffbefbffff50b0ffff50b0ffff9e060000a806000050b0ffff50b0ffff36f2ffff83e7ffff50b0ffff50b0ffff50b0ffff50b0ffff50b0ffff50b0ffff50b0ffff50b0ffff50b0ffff50b0ffff50b0ffff50b0ffff50b0ffff50b0ffff50b0ffff50b0ffff50b0ffff50b0ffff50b0ffff50b0ffff")
        val parsed = SdmDecode.nrServing(SdmDecode.Bytes(m43)).single()
        assertEquals(595, parsed.pci)
        assertEquals(527790, parsed.arfcn)
        assertEquals(41, parsed.band)
        assertEquals("310", parsed.mcc)
        assertEquals("260", parsed.mnc)
        assertEquals(0x123456, parsed.tac)

        val raw702 = SdmRaw(
            at = 1_000L, icd = 702,
            sims = listOf(
                SdmSimRaw(
                    slot = 1, subscriptionId = 2, carrier = "T-Mobile", known = true,
                    items = mapOf(
                        SdmRaw.key(0x01, 0x00) to item(basic(0x21)),
                        SdmRaw.key(0x81, 31) to item(m31),
                        SdmRaw.key(0x81, 43) to item(m43),
                    ),
                ),
            ),
        )
        val sim = (SdmDecode.reading(raw702, SdmState()) as Reading.Cells).snapshot.sims.single()
        assertEquals(0x123456, sim.primary!!.tac)
    }

    @Test
    fun dualSimPeerScellsWithZeroMeasurementsAreDropped() {
        // Real Exynos 5300 DSDS round: SIM 0 (Verizon) has B13 PCell + 4 measured B48 SCells; SIM 1
        // (T-Mobile) has B2 PCell and the modem copied SIM 0's 4 B48 SCells into SIM 1's CA_INFO with activated=0 and
        // an all-zero measurement block.
        fun hex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        val ci0 = hex("b8c00400000000006e1400008c01000014ec2c016c2000007805000003006e14000098010000ec13c42200006c0700000000006e1400009a010000ec13282300006c0700000000006e140000df010000ec138c2300009808")
        val ca0 = hex("000400000000000000008c016e140000030dbe5a0000030d04adfff2ffcdff03000107000000000000000001008c0187da00000530000000000000007bfff0ff9fff0000000000000000000000000001008c014ddb00000530000000000000007afff0ff9fff0000000000000000000000000001008c0130d8000005300000000000000079ffefffa0ff0000000000000000000000000001008c01f6d800000530000000000000007afff0ff9fff")
        val ci1 = hex("f4bb0400000000006d03000000010000bce9840398210000200300000300fb040100d900000000193c28000008070000000006ae0d080053020000a81634210000e80300000000064ed70700530200007017fc210000e803")
        val ca1 = hex("0004000000000000000000016d0300000402bd490000040204aafff8ffc7ff0900010b000000000000000001008c0187da00000530000000000000000000000000000000000000000000000000000001008c014ddb00000530000000000000000000000000000000000000000000000000000001008c0130d800000530000000000000000000000000000000000000000000000000000001008c01f6d800000530")

        // All-zero measurement block on an unmeasured SCell never reports a 0 dB SINR.
        val rawSim1Carriers = SdmDecode.caInfo(SdmDecode.Bytes(ca1))!!
        assertEquals(5, rawSim1Carriers.size)
        assertTrue(rawSim1Carriers.drop(1).all { it.rsrp == null && it.rsrq == null && it.rssi == null && it.sinr == null })

        val sim0Raw = SdmSimRaw(0, 1, "Verizon", true, mapOf(SdmRaw.key(0x01, 0x00) to item(basic(0x17)), SdmRaw.key(0x02, 0x02) to item(ci0), SdmRaw.key(0x02, 0x19) to item(ca0)))
        val sim1Raw = SdmSimRaw(1, 2, "T-Mobile", true, mapOf(SdmRaw.key(0x01, 0x00) to item(basic(0x17)), SdmRaw.key(0x02, 0x02) to item(ci1), SdmRaw.key(0x02, 0x19) to item(ca1)))
        val dual = (SdmDecode.reading(SdmRaw(1_000L, 702, listOf(sim0Raw, sim1Raw)), SdmState()) as Reading.Cells).snapshot.sims
        assertEquals(listOf(55943, 56141, 55344, 55542), dual[0].secondary.map { it.arfcn })
        assertEquals(5, dual[0].diag!!.carriers.size)
        assertTrue(dual[1].secondary.isEmpty())
        assertEquals(1, dual[1].diag!!.carriers.size)

        // Single-SIM: without a peer measuring those SCells, an unmeasured configured SCell stays.
        val alone = (SdmDecode.reading(SdmRaw(1_000L, 702, listOf(sim1Raw)), SdmState()) as Reading.Cells).snapshot.sims.single()
        assertEquals(4, alone.secondary.size)
    }

    @Test
    fun servingCellAggregationAndNeighbours() {
        val reading = SdmDecode.reading(raw(), sdm) as Reading.Cells
        assertEquals(SourceKind.SHANNON, reading.snapshot.source)
        val sim = reading.snapshot.sims.single()
        assertEquals(NetworkMode.LTE_CA, sim.mode)

        val pcell = sim.primary!!
        assertEquals("255", pcell.mcc)
        assertEquals("01", pcell.mnc)
        assertEquals(1498, pcell.tac)
        assertEquals(105005, pcell.enb)
        assertEquals(7, pcell.localCell)
        assertEquals(99, pcell.pci)
        assertEquals(1300, pcell.arfcn)
        assertEquals(3, pcell.band)
        assertEquals(20_000, pcell.bandwidthKhz)
        assertEquals(-98.25, pcell.rsrp!!, 1e-9)
        assertEquals(-6.0, pcell.rsrq!!, 1e-9)
        assertEquals(-70.5, pcell.rssi!!, 1e-9)
        assertEquals(18.0, pcell.sinr!!, 1e-9)
        assertEquals(11, pcell.cqi)

        val scell = sim.secondary.single()
        assertEquals(55, scell.pci)
        assertEquals(6400, scell.arfcn)
        assertEquals(20, scell.band)
        assertEquals(10_000, scell.bandwidthKhz)
        assertEquals(-104.0, scell.rsrp!!, 1e-9)

        val neighbours = sim.neighbours
        assertEquals(listOf(Rat.LTE, Rat.NR), neighbours.map { it.rat })
        assertEquals(176, neighbours[0].pci)
        assertEquals(-110.0, neighbours[0].rsrp!!, 1e-9)
        assertEquals(641760, neighbours[1].arfcn)
        assertEquals(-114.0, neighbours[1].rsrp!!, 1e-9)

        val carriers = sim.diag!!.carriers
        assertEquals(2, carriers.size)
        assertEquals(1.0, carriers[0].mbps, 1e-9)
        assertEquals(2, carriers[1].state)
        assertEquals(2, carriers[0].rank)
        assertEquals(4, carriers[0].transmissionMode)
    }

    @Test
    fun theTechnologyByteAloneIsNotNsa() {
        // NR NSA is reported in idle too: without the secondary cell group it is LTE (here with an activated SCell).
        val sim = (SdmDecode.reading(raw(rat = 0x20), sdm) as Reading.Cells).snapshot.sims.single()
        assertEquals(NetworkMode.LTE_CA, sim.mode)
    }

    @Test
    fun uplinkCaFromTheCaItem() {
        // Vodafone.de (Pixel 9): PCell 100 / 477 (band 1); RRC gave the SCell 2850 / 494 (band 7) an uplink
        // (ul-Configuration-r10 in its common part), so its byte reads 3 and the modem names UL 20850, while 6300 / 238
        // (band 20) is downlink only (byte 1, uplink fields zero). Both activated.
        fun packed(text: String) = ByteArray(text.length / 2) { text.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        val aggregated = packed(
            "03020c00000008000000dd01640000000501b44600000501049dfff8ffbaff0d00020a0c000000080000000301ee01220b0000050772" +
                "510000050700a1fff8ffbdff0e00020c0000000000000000000101ee009c180000031400000000000000a5fff4ffc3ff0b00020b",
        )
        val carriers = SdmDecode.caInfo(SdmDecode.Bytes(aggregated))!!
        assertEquals(listOf(100, 2850, 6300), carriers.map { it.earfcn })
        assertEquals(listOf(true, true, false), carriers.map { it.uplink })
        assertEquals(listOf(18100, 20850, null), carriers.map { it.ulEarfcn })

        val diag = (SdmDecode.reading(raw(0x17, SdmRaw.key(0x02, 0x19) to item(aggregated)), sdm) as Reading.Cells).snapshot.sims.single().diag!!
        assertEquals(true, diag.ulCa)
        assertEquals(listOf(true, true, false), diag.carriers.map { it.goesUp })
        assertEquals(20850L, diag.carriers[1].ulEarfcn)

        // Right after RRC removed the uplink (SCell re-added without it) the byte reads 1 while the modem still names
        // the old uplink channel: no uplink, no channel. Not activated either, so uplink CA is off.
        val after = packed(
            "00021400000000000000dd01640000000501b4460000050104a0fff7ffbeff0d00010614000000000000000100ee01220b0000050772" +
                "510000050700a1fff7ffbeff0d00020b0000000000000000000100ee009c180000031400000000000000a5fff7ffc1ff0d00020b",
        )
        val scell = SdmDecode.caInfo(SdmDecode.Bytes(after))!![1]
        assertEquals(false, scell.uplink)
        assertNull(scell.ulEarfcn)
        val off = (SdmDecode.reading(raw(0x17, SdmRaw.key(0x02, 0x19) to item(after)), sdm) as Reading.Cells).snapshot.sims.single().diag!!
        assertEquals(false, off.ulCa)
    }

    @Test
    fun channelQualityByAntennaAndCodeword() {
        // Vodafone.de (Pixel 9), three carriers: PCell 2850 / 494 and SCell 100 / 477 at rank 2 (a CQI per codeword),
        // SCell 6300 / 238 at rank 1 (second CQI 0). Two receive antennas each; the other two read −30 dB.
        val quality = unspaced("4c044c0448f448f40a0a020100020000007805840348f448f4080802010014054c0448f448f40b000102")
        val aggregated = unspaced(
            "0302ab9a000076160000ee01220b0000050772510000050704a0fff7ffbeff0b00020aae340000761600000101dd0164000000050100" +
                "0000000000009efff8ffbbff0e0002093f4c000000000000000101ee009c1800000314000000000000009dfff6ffbbff0e00010abe19",
        )
        val told = SdmDecode.channelQuality(SdmDecode.Bytes(quality))
        assertEquals(listOf(listOf(11.0, 11.0), listOf(14.0, 9.0), listOf(13.0, 11.0)), told.map { it.sinrRx })
        assertEquals(listOf(listOf(10, 10), listOf(8, 8), listOf(11)), told.map { it.cqi })
        assertEquals(listOf(2, 2, 1), told.map { it.rank })
        assertEquals(listOf(1, 1, 2), told.map { it.pmi })

        val carriers = (SdmDecode.reading(raw(0x17, SdmRaw.key(0x02, 0x19) to item(aggregated), SdmRaw.key(0x02, 0x05) to item(quality)), sdm) as Reading.Cells)
            .snapshot.sims.single().diag!!.carriers
        assertEquals(listOf(2850L, 100L, 6300L), carriers.map { it.earfcn })
        assertEquals(listOf(listOf(11.0, 11.0), listOf(14.0, 9.0), listOf(13.0, 11.0)), carriers.map { it.sinrRx })
        assertEquals(listOf(10.0, 8.0, 11.0), carriers.map { it.cqi0 })
        assertEquals(listOf(10.0, 8.0, null), carriers.map { it.cqi1 })
        assertEquals(listOf(2, 2, 1), carriers.map { it.reportedRank })
        assertEquals(2, carriers[2].pmi)
        // Rank usage counts only the reported rank.
        assertEquals(listOf(listOf(0L, 1L, 0L, 0L), listOf(0L, 1L, 0L, 0L), listOf(1L, 0L, 0L, 0L)), carriers.map { it.ranks })
    }

    @Test
    fun withoutAConnectionTheAntennasAreMeasuredAndNothingIsReported() {
        // The same phone between connections: SINR 26 and 23 dB per antenna, 0xFF for CQI, rank and precoding, while
        // the aggregation item still holds the last reported CQI (12).
        val quality = unspaced("280afc0848f448f4ffffffffff")
        val alone = unspaced("00000000000000000000dd01640000000501b4460000050102a1fffaffbbff1a00010c")
        assertEquals(12, SdmDecode.caInfo(SdmDecode.Bytes(alone))!!.single().cqi)
        val carrier = (SdmDecode.reading(raw(0x17, SdmRaw.key(0x02, 0x19) to item(alone), SdmRaw.key(0x02, 0x05) to item(quality)), sdm) as Reading.Cells)
            .snapshot.sims.single().diag!!.carriers.single()
        assertEquals(listOf(26.0, 23.0), carrier.sinrRx)
        assertNull(carrier.cqi0)
        assertNull(carrier.cqi1)
        assertNull(carrier.reportedRank)
        assertNull(carrier.pmi)
        assertNull(carrier.ranks)

        // The cell's CQI follows the report too; a carrier the item doesn't list keeps the aggregation's.
        val sim = (SdmDecode.reading(raw(0x17, SdmRaw.key(0x02, 0x05) to item(quality)), sdm) as Reading.Cells).snapshot.sims.single()
        assertNull(sim.primary!!.cqi)
        assertEquals(7, sim.secondary.single().cqi)
        // A log from before the item was read: the aggregation's CQI as before.
        assertEquals(11.0, (SdmDecode.reading(raw(), sdm) as Reading.Cells).snapshot.sims.single().diag!!.carriers[0].cqi0!!, 1e-9)
    }

    @Test
    fun staleMeasurementsAreNotShown() {
        val stale = SdmRaw(1_000L, 900, listOf(SdmSimRaw(0, 3, "Test", true, mapOf(SdmRaw.key(0x02, 0x02) to item(cellInfo(), age = 30_000)))))
        val sim = (SdmDecode.reading(stale, sdm) as Reading.Cells).snapshot.sims.single()
        assertNull(sim.primary)
        assertEquals(NetworkMode.NONE, sim.mode)
    }

    @Test
    fun anIdentityOfAnotherNetworkIsNotBorrowed() {
        // The serving cell item sent on a change belongs to another PLMN than the measured cell: no ECI.
        val other = Out().u32(0x019A2D07).u32(0).u32(0).u32(26201).u8(0x05).u8(0xDA).u16(3).bytes()
        val sim = (SdmDecode.reading(raw(0x17, SdmRaw.key(0x02, 0x50) to item(other, age = 60_000)), sdm) as Reading.Cells).snapshot.sims.single()
        assertNull(sim.primary!!.cellId)
        assertEquals("255", sim.primary!!.mcc)
    }

    /** Metric 35 (the SCG): two carriers, n28 154570 / 220 at −108.69 dBm and n1 431070 / 85. */
    private fun scg(): ByteArray {
        val o = Out().u32(35).u32(2)
        fun carrier(arfcn: Int, pci: Int, band: Int, rsrp: Int, sinr: Int) {
            o.u16(17).u32(arfcn).u32(0).u32(pci).u32(band).u8(0).u8(3).u32(rsrp).u32(-1751).u32(sinr).u32(-7722)
            repeat(4) { o.u32(-20400) }
            o.u32(rsrp - 250).u32(rsrp).u32(-20400).u32(-20400)
            repeat(4) { o.u32(-1700) }
            o.u32(sinr - 100).u32(sinr).u32(-20400).u32(-20400)
            repeat(4) { o.u32(-7800) }
            repeat(16) { o.u32(-20400) }
        }
        carrier(154570, 220, 28, -10869, -551)
        carrier(431070, 85, 1, -11084, 441)
        return o.bytes()
    }

    /** Metric 32: one NR cell measured, n78 641760 / 401. */
    private fun nrNeighbours(): ByteArray = Out().u32(32).u32(1)
        .u8(0).u32(641760).u32(1).u32(401).u32(-12466).u32(-1640).u32(-325).u32(-9342).u8(6)
        .u32(-12466).u32(-20400).u32(-20400).u32(-20400).u32(-20400).u32(78).bytes()

    /** Metric 32 of an Exynos 5300 (interface 7.03): records of 50 bytes, without the band at the end. */
    @Test
    fun nrNeighboursWithoutBand() {
        val measured = unspaced(
            "20000000030000000060b40900010000003b0100008dd4ffffb2f8ffff54fdffff25e2ffff048dd4ffff50b0ffff50b0ffff50b0ffff50b0ffff" +
                "0060b4090001000000890100005fd4ffff5ef9ffff37feffff3ee2ffff045fd4ffff50b0ffff50b0ffff50b0ffff50b0ffff" +
                "0060b40900010000007a01000089d0ffff7ff9ffff63feffff7cdeffff01b2cfffff50b0ffff50b0ffff50b0ffff50b0ffff",
        )
        val sim = (SdmDecode.reading(raw(0x20, SdmRaw.key(0x81, 35) to item(scg()), SdmRaw.key(0x81, 32) to item(measured)), sdm) as Reading.Cells).snapshot.sims.single()
        val nr = sim.neighbours.filter { it.rat == Rat.NR && it.arfcn == 636000 }
        assertEquals(listOf(315, 393, 378), nr.map { it.pci })
        assertEquals(listOf(-111.23, -111.69, -121.51), nr.map { it.rsrp })
        assertEquals(listOf(-18.7, -16.98, -16.65), nr.map { it.rsrq })
        assertEquals(listOf(-6.84, -4.57, -4.13), nr.map { it.sinr })
        assertEquals(listOf(4, 4, 1), nr.map { it.beam })
        assertEquals(listOf(null, null, null), nr.map { it.band })
        assertTrue(sim.neighbours.none { it.rat == Rat.NR && it.arfcn!! < 1000 })
    }

    /** 35 without 43 (helper started while the group was up): its carriers are the SCells, the PSCell unknown. */
    @Test
    fun scellsWithoutTheGroupsRrc() {
        val sim = (SdmDecode.reading(raw(0x20, SdmRaw.key(0x81, 35) to item(scg()), SdmRaw.key(0x81, 32) to item(nrNeighbours())), sdm) as Reading.Cells).snapshot.sims.single()
        assertEquals(NetworkMode.NR_NSA, sim.mode)
        val nr = sim.secondary.filter { it.rat == Rat.NR }
        assertEquals(listOf(220, 85), nr.map { it.pci })
        assertEquals(listOf(154570, 431070), nr.map { it.arfcn })
        assertEquals(28, nr[0].band)
        assertEquals(-108.69, nr[0].rsrp!!, 1e-9)
        assertEquals(-17.51, nr[0].rsrq!!, 1e-9)
        assertEquals(-5.51, nr[0].sinr!!, 1e-9)
        assertEquals(3, nr[0].beam)
        val measured = sim.neighbours.first { it.rat == Rat.NR }
        assertEquals(401, measured.pci)
        assertEquals(-124.66, measured.rsrp!!, 1e-9)
        assertEquals(-3.25, measured.sinr!!, 1e-9)
        assertEquals(78, measured.band)
        assertEquals(6, measured.beam)
        // The same cell listed by the LTE layer isn't listed twice; the LTE layer's other NR cell stays.
        assertEquals(1, sim.neighbours.count { it.rat == Rat.NR && it.pci == 748 })
        val carriers = sim.diag!!.nr
        assertEquals(2, carriers.size)
        assertEquals(listOf(false, false), carriers.map { it.pcell })
        assertEquals(listOf(-111.19, -108.69), carriers[0].rsrpRx!!.map { it!! })
        // The technology byte reads LTE while the group is up: the group still counts.
        val lteByte = (SdmDecode.reading(raw(0x17, SdmRaw.key(0x81, 35) to item(scg())), sdm) as Reading.Cells).snapshot.sims.single()
        assertEquals(NetworkMode.NR_NSA, lteByte.mode)
        assertEquals(2, lteByte.secondary.count { it.rat == Rat.NR })
        // A group item the modem stopped sending (released) is dropped.
        val released = (SdmDecode.reading(raw(0x17, SdmRaw.key(0x81, 35) to item(scg(), age = 10_000)), sdm) as Reading.Cells).snapshot.sims.single()
        assertTrue(released.secondary.none { it.rat == Rat.NR })
        assertEquals(NetworkMode.LTE_CA, released.mode)
    }

    // NR alone (SA): items as a Pixel 9 sent them on Vodafone.de n28 (156510 / 424) with an n3 SCell (372750 / 586).
    private val saRrc = "2b 00 00 00 02 00 00 00 a8 01 00 00 5e 63 02 00 1c 00 02 06 02 00 02 0f d3 40 81 06 00 00 00 00 00 c0 f9 " +
        "4a 02 00 00 0e b0 05 00 03 00 02 06 02 00 02 0f ff ff ff ff ff ff ff ff 00 c0 f9"
    private val saBest = "1f 00 00 00 1c 00 00 00 5e 63 02 00 00 00 00 00 a8 01 00 00 e4 d7 ff ff 74 fb ff ff b0 02 00 00 e7 e1 ff ff 03 " +
        "e4 d7 ff ff 98 d7 ff ff 26 d8 ff ff 50 b0 ff ff 50 b0 ff ff 7d fb ff ff 6c fb ff ff 50 b0 ff ff 50 b0 ff ff e0 02 00 00 7a 02 00 00 " +
        "50 b0 ff ff 50 b0 ff ff 46 e1 ff ff e7 e1 ff ff 50 b0 ff ff 50 b0 ff ff"
    private val saScells = "23 00 00 00 01 00 00 00 01 00 0e b0 05 00 00 00 00 00 4a 02 00 00 03 00 00 00 00 03 c2 d3 ff ff 96 fa ff ff " +
        "03 00 00 00 a5 de ff ff 50 b0 ff ff 50 b0 ff ff 50 b0 ff ff 50 b0 ff ff 04 d4 ff ff 75 d3 ff ff 50 b0 ff ff 50 b0 ff ff"
    private val saOther = "21 00 00 00 02 00 00 00 01 0e b0 05 00 00 00 00 00 4a 02 00 00 26 d4 ff ff a5 fa ff ff 23 00 00 00 d1 de ff ff 03 " +
        "26 d4 ff ff 50 b0 ff ff 50 b0 ff ff 50 b0 ff ff 50 b0 ff ff 03 00 00 00 01 0e b0 05 00 00 00 00 00 e1 02 00 00 00 d3 ff ff 88 f9 ff ff " +
        "7b fe ff ff c5 de ff ff 03 00 d3 ff ff 50 b0 ff ff 50 b0 ff ff 50 b0 ff ff 50 b0 ff ff 03"
    private val saConfig = "2c 00 00 00 0a 00 00 00 0a 00 00 00 01 00 00 00 0f 00 00 00 03 00 00 00 c0 38 02 00 b8 63 02 00 02 00 00 00 " +
        "0a 00 00 00 2c 01 00 00 10 00 00 00 10 00 00 00 a0 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 40 01"

    /** 0xF2 40, the MCG's SCells as set up: n3 / 586 (index 1) 25 MHz at NR-ARFCN 373500. */
    private val saScellConfig = "28 00 00 00 01 00 01 00 03 00 4a 02 19 00 00 00 01 00 0f 00 00 00 00 00 00 00 fc b2 05"

    private fun sa(rrc: String = saRrc, best: String = saBest) = SdmRaw(
        at = 1_000L, icd = 900,
        sims = listOf(
            SdmSimRaw(
                slot = 0, subscriptionId = 3, carrier = "Test", known = true,
                items = mapOf(
                    SdmRaw.key(0x01, 0x00) to item(basic(0x21)),
                    SdmRaw.key(0x81, 43) to item(hex(rrc), age = 30_000),
                    SdmRaw.key(0x81, 31) to item(hex(best)),
                    SdmRaw.key(0x81, 35) to item(hex(saScells)),
                    SdmRaw.key(0x81, 33) to item(hex(saOther)),
                    SdmRaw.key(0x81, 44) to item(hex(saConfig), age = 30_000),
                    SdmRaw.key(0x82, 40) to item(hex(saScellConfig), age = 30_000),
                ),
            ),
        ),
    )

    /**
     * The helper started while SA was connected with two SCells (Pixel 9, Vodafone.de): RRC's 43 comes only on a
     * change, so there is none and the SCells come from 35 (n78 / 386 index 1, n3 / 586 index 2). Bytes from the
     * restarted helper.
     */
    @Test
    fun saScellsWithoutRrc() {
        val best = "1f0000001c0000005e63020000000000a801000053d7ffff37fbffffa501000047e1ffff0353d7ffff65d7ffff41d7ffff50b0ffff50b0ff" +
            "ff51fbffff1efbffff50b0ffff50b0fffff60100004301000050b0ffff50b0ffff46e1ffff3ee1ffff50b0ffff50b0ffff50b0ffff50b0ff" +
            "ff50b0ffff50b0ffff50b0ffff50b0ffff50b0ffff50b0ffff50b0ffff50b0ffff50b0ffff50b0ffff50b0ffff50b0ffff50b0ffff50b0ff" +
            "ff50b0ffff50b0ffff50b0ffff50b0ffff"
        val scells = "23000000020000000100a0a4090001000000820100004e000000000469d4ffffaffbffff400500002bdeffff50b0ffff50b0ffff50b0ffff" +
            "50b0ffff31d4ffffb3d4ffff50b0ffff50b0ffffadfbffffb8fbffff50b0ffff50b0ffffe3040000ad05000050b0ffff50b0fffffeddffff" +
            "2bdeffff50b0ffff50b0ffff50b0ffff50b0ffff50b0ffff50b0ffff50b0ffff50b0ffff50b0ffff50b0ffff50b0ffff50b0ffff50b0ffff" +
            "50b0ffff50b0ffff50b0ffff50b0ffff50b0ffff02000eb00500000000004a02000003000000010315d4ffffaef9ffffacfeffff63e1ffff" +
            "50b0ffff50b0ffff50b0ffff50b0ffff6bd3ffffe6d3ffff14d3ffff26d5ffff1cf8ffff29faffffa7f9ffff1dfaffff8efcffff3affffff" +
            "9bfeffff33ffffff90e0ffffeedeffff02e1ffff51e1ffff50b0ffff50b0ffff50b0ffff50b0ffff50b0ffff50b0ffff50b0ffff50b0ffff" +
            "50b0ffff50b0ffff50b0ffff50b0ffff50b0ffff50b0ffff50b0ffff50b0ffff"
        val sim = (SdmDecode.reading(
            SdmRaw(
                1_000L, 900, listOf(
                    SdmSimRaw(
                        0, 3, "Test", true,
                        mapOf(
                            SdmRaw.key(0x01, 0x00) to item(basic(0x21)),
                            SdmRaw.key(0x81, 31) to item(unspaced(best)),
                            SdmRaw.key(0x81, 35) to item(unspaced(scells)),
                        ),
                    ),
                ),
            ),
            sdm,
        ) as Reading.Cells).snapshot.sims.single()
        assertEquals(NetworkMode.NR_SA, sim.mode)
        assertEquals(424, sim.primary!!.pci)
        assertEquals(listOf(631968 to 386, 372750 to 586), sim.secondary.map { it.arfcn to it.pci })
        assertEquals(listOf(78, 3), sim.secondary.map { it.band })
        assertEquals(listOf(-111.59, -112.43), sim.secondary.map { it.rsrp })
        assertEquals(3, sim.diag!!.nr.size)
        // With RRC's list the SCells are its alone: a 43 naming only the PCell (right after a new connection) keeps
        // them out, though 35 still measures one.
        val pcellOnly = "2b 00 00 00 01 00 00 00 a8 01 00 00 5e 63 02 00 1c 00 02 06 02 00 02 0f d3 40 81 06 00 00 00 00 00 c0 f9 4a 02 00 00 0e b0 05 00 03 " +
            "00 02 06 02 00 02 0f ff ff ff ff ff ff ff ff 00 c0 f9 82 01 00 00 a0 a4 09 00 4e 00 02 06 02 00 02 0f ff ff ff ff ff ff ff ff 00 c0 f9"
        val released = (SdmDecode.reading(sa(rrc = pcellOnly), sdm) as Reading.Cells).snapshot.sims.single()
        assertTrue(released.secondary.isEmpty())
    }

    @Test
    fun nrAloneIsReadAsSa() {
        val sim = (SdmDecode.reading(sa(), sdm) as Reading.Cells).snapshot.sims.single()
        assertEquals(NetworkMode.NR_SA, sim.mode)
        val pcell = sim.primary!!
        assertEquals(Rat.NR, pcell.rat)
        assertEquals(424, pcell.pci)
        assertEquals(156510, pcell.arfcn)
        assertEquals(28, pcell.band)
        assertEquals("262", pcell.mcc)
        assertEquals("02", pcell.mnc)
        assertEquals(49401, pcell.tac)
        assertEquals(109_134_035L, pcell.cellId)
        assertEquals(10_000, pcell.bandwidthKhz)
        assertEquals(-102.68, pcell.rsrp!!, 1e-9)
        assertEquals(-11.64, pcell.rsrq!!, 1e-9)
        assertEquals(6.88, pcell.sinr!!, 1e-9)
        assertEquals(-77.05, pcell.rssi!!, 1e-9)
        assertEquals(3, pcell.beam)
        // The SCell RRC set up, its levels from the secondary carriers' metric.
        val scell = sim.secondary.single()
        assertEquals(Rat.NR, scell.rat)
        assertEquals(586, scell.pci)
        assertEquals(372750, scell.arfcn)
        assertEquals(3, scell.band)
        assertEquals(-113.26, scell.rsrp!!, 1e-9)
        assertEquals(0.03, scell.sinr!!, 1e-9)
        assertEquals(3, scell.beam)
        assertEquals(25_000, scell.bandwidthKhz)
        // The other frequency's cells: the SCell isn't listed again.
        val neighbour = sim.neighbours.single()
        assertEquals(737, neighbour.pci)
        assertEquals(-115.2, neighbour.rsrp!!, 1e-9)
        assertEquals(-3.89, neighbour.sinr!!, 1e-9)
        assertEquals(3, neighbour.beam)
        assertEquals(3, neighbour.band)

        val diag = sim.diag!!
        assertTrue(diag.carriers.isEmpty())
        assertEquals(listOf(424, 586), diag.nr.map { it.pci })
        val first = diag.nr[0]
        assertEquals(true, first.pcell)
        assertEquals(10, first.bandwidthMhz)
        assertEquals(15, first.scsKhz)
        assertEquals(156600L, first.dlArfcn)
        assertEquals(145600L, first.ulArfcn)
        assertEquals(listOf(-103.44, -102.02), first.rsrpRx!!.map { it!! })
        assertEquals(listOf(7.36, 6.34), first.sinrRx!!.map { it!! })
        // CSI-RSRP on Shannon: the mean over the primary cell's antennas; an SCell has its own.
        assertEquals(-102.73, first.csiRsrp!!, 1e-9)
        assertEquals(diag.nr[1].rsrpRx!!.filterNotNull().filter { it > -140 }.average(), diag.nr[1].csiRsrp!!, 1e-9)
        assertEquals(false, diag.nr[1].pcell)
        // The SCell's own setup (0xF2 40): "3/25 M".
        assertEquals(25, diag.nr[1].bandwidthMhz)
        assertEquals(373500L, diag.nr[1].dlArfcn)
        assertNull(diag.nr[1].ulArfcn)
    }

    @Test
    fun saKeepsOnlyTheCellsRrcHasNow() {
        // One serving cell in RRC (idle): the SCell's leftover record and its still-measured carrier are not
        // aggregation; the cell is a neighbour again.
        val idle = saRrc.replaceFirst("2b 00 00 00 02", "2b 00 00 00 01")
        val sim = (SdmDecode.reading(sa(rrc = idle), sdm) as Reading.Cells).snapshot.sims.single()
        assertTrue(sim.secondary.isEmpty())
        assertEquals(listOf(586, 737), sim.neighbours.map { it.pci })
        assertEquals(1, sim.diag!!.nr.size)
        // RRC names another cell than the measured one (a reselection not yet reported): no identity is borrowed.
        val other = saRrc.replaceFirst("a8 01 00 00 5e 63", "a9 01 00 00 5e 63")
        val moved = (SdmDecode.reading(sa(rrc = other), sdm) as Reading.Cells).snapshot.sims.single()
        assertEquals(424, moved.primary!!.pci)
        assertNull(moved.primary!!.cellId)
        assertNull(moved.primary!!.tac)
        assertTrue(moved.secondary.isEmpty())
    }

    @Test
    fun nrGscnIsTheSyncRastersNumber() {
        assertEquals(1956, com.efira.app.modem.nrGscn(156510))
        // n78 641760 = 3626.4 MHz: 3000 + 435 × 1.44.
        assertEquals(7934, com.efira.app.modem.nrGscn(641760))
        assertEquals(4659, com.efira.app.modem.nrGscn(372750))
        // A channel off the raster (an SCell's SSB may be).
        assertNull(com.efira.app.modem.nrGscn(372751))
    }

    private fun log(group: Int, command: Int, vararg bytes: Int) =
        SdmDecode.log(QcLogRaw(5, 2_000L, 1, SdmRaw.signalCode(group, command), ByteArray(bytes.size) { bytes[it].toByte() }), sdm) as L3Message?

    @Test
    fun signallingIsNamed() {
        // LTE RRC: channel 4 down (DL-DCCH), RRC Connection Release.
        val release = log(0x02, 0x52, 4, 0, 2, 0, 0x28, 0x02)!!
        assertEquals(L3Layer.LTE_RRC, release.layer)
        assertEquals("DL-DCCH", release.channel)
        assertEquals("RRC Connection Release", release.name)
        assertEquals(false, release.uplink)
        // Up: channel 0 (UL-CCCH), RRC Connection Request.
        assertEquals("RRC Connection Request", log(0x02, 0x52, 0, 1, 2, 0, 0x40, 0x00)!!.name)
        // NAS EMM, direction 1 (up), a service request.
        val service = log(0x02, 0x5A, 1, 4, 0, 0, 0xC7, 0x12, 0x34, 0x56)!!
        assertEquals("Service Request", service.name)
        assertEquals(true, service.uplink)
        // NAS ESM, direction 2 (down): deactivate EPS bearer context request.
        val esm = log(0x02, 0x5F, 2, 4, 0, 0, 0x52, 0x03, 0xCD, 0x24)!!
        assertEquals(L3Layer.LTE_ESM, esm.layer)
        assertEquals("Deactivate EPS Bearer Context Request", esm.name)
        assertEquals(false, esm.uplink)
        // NR RRC (common 0x08), one fragment, channel 2 down: the MIB.
        val mib = log(0x01, 0x08, 1, 1, 0x85, 2, 0, 4, 0, 0x21, 0x25, 0x25, 0x80)!!
        assertEquals(L3Layer.NR_RRC, mib.layer)
        assertEquals("MIB", mib.name)
        // A length that doesn't fit is skipped.
        assertNull(log(0x02, 0x52, 4, 0, 9, 0, 0x28))
        assertTrue(SdmRaw.isSignal(SdmRaw.signalCode(0x02, 0x52)))
    }

    private fun hex(text: String): ByteArray = text.split(' ').map { it.toInt(16).toByte() }.toByteArray()

    /**
     * LTE RLC (0x4B) and PDCP (0x4C) as a Pixel 9 logged them in NSA (Vodafone.de), modem padding stripped as the
     * helper does: during a download (RLC 8.43 MB down and 471 kB up in the 0.96 s window; the split bearer's PDCP is
     * NR's, LTE's empty), and a moment when a bearer was on LTE alone (PDCP = RLC).
     */
    @Test
    fun lteLayerRates() {
        val rlc = hex(
            "02 02 02 02 01 ff 01 00 16 00 01 00 00 00 02 ff 00 00 00 00 00 00 00 00 01 ff 00 00 00 00 00 00 00 00 02 ff " +
                "00 00 00 00 00 00 00 00 01 06 03 02 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 " +
                "02 00 05 02 d9 18 00 00 a3 31 07 00 b5 00 00 00 00 00 00 00 a3 31 07 00 00 00 00 00 01 06 03 02 00 00 00 00 " +
                "00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 " +
                "02 00 05 02 97 1f 00 00 13 91 80 00 bd 09 00 00 00 00 00 00 13 91 80",
        )
        val pdcp = hex("c0 03 00 00 c0 03 00 00 01 01 00 00 01 02 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 01 01")
        val reading = SdmDecode.reading(raw(0x17, SdmRaw.key(0x02, 0x4B) to item(rlc), SdmRaw.key(0x02, 0x4C) to item(pdcp)), sdm) as Reading.Cells
        val layers = reading.snapshot.sims.single().diag!!.lteLayers!!
        // MAC: the carriers' own rates (1000 + 200 kbps down, 300 up), as the PHY's.
        assertEquals(1.2, layers.macDown, 1e-9)
        assertEquals(0.3, layers.macUp, 1e-9)
        assertEquals(70.215, layers.rlcDown!!, 0.001)
        assertEquals(3.929, layers.rlcUp!!, 0.001)
        assertEquals(0.0, layers.pdcpDown!!, 0.0)
        assertEquals(0.0, layers.pdcpUp!!, 0.0)

        val alone = SdmDecode.rlcBytes(
            SdmDecode.Bytes(
                hex(
                    "02 02 02 02 01 ff 02 00 2e 00 02 00 00 00 02 ff 00 00 00 00 00 00 00 00 01 ff 01 00 11 00 01 00 00 00 " +
                        "02 ff 00 00 00 00 00 00 00 00 02 06 03 02 1f 00 00 00 4e 0f 00 00 11 00 00 00 00 00 00 00 4e 0f 00 00 " +
                        "00 00 00 00 01 00 04 02 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 02 06 " +
                        "03 02 18 00 00 00 4e 38 00 00 0d 00 00 00 00 00 00 00 4e 38 00 00 00 00 00 00 00 00 00 00 00 00 00 00 " +
                        "00 00 00 00 01 00 04 02",
                ),
            ),
        )!!
        assertEquals(3918L, alone.up)
        assertEquals(14414L, alone.down)
        val alonePdcp = SdmDecode.pdcpBytes(
            SdmDecode.Bytes(hex("c0 03 00 00 c0 03 00 00 01 01 00 00 02 02 00 00 11 00 00 00 4e 0f 00 00 00 00 00 00 00 00 00 00 02 01 00 00 13 00 00 00 4e 38")),
        )!!
        assertEquals(3918L, alonePdcp.bytes.up)
        assertEquals(14414L, alonePdcp.bytes.down)
        assertEquals(960, alonePdcp.downMs)

        // Without the RLC item (helper before v21) LTE has no layers.
        assertNull((SdmDecode.reading(raw(), sdm) as Reading.Cells).snapshot.sims.single().diag!!.lteLayers)
    }

    /** As read off a Pixel 9 during a speed test (that second: MAC 128.32, RLC 128.19, PDCP 304.86). */
    @Test
    fun nrThroughputLayerByLayer() {
        val mac = Out().u32(13).u32(2045).u32(128_320).u32(2045).u32(128_320).bytes()
        val rlc = Out().u32(14).u32(666).u32(128_187).bytes()
        val pdcp = Out().u32(15).u32(593).u32(304_860).bytes()
        val rates = SdmDecode.layerRates(SdmDecode.Bytes(mac), SdmDecode.Bytes(rlc), SdmDecode.Bytes(pdcp))
        assertEquals(128.32, rates.macDown, 0.001)
        assertEquals(2.045, rates.macUp, 0.001)
        assertEquals(128.187, rates.rlcDown!!, 0.001)
        assertEquals(304.86, rates.pdcpDown!!, 0.001)

        // On the SCG's primary cell, with the downlink's statistics (metric 28 of 0xF2: 104 blocks, BLER 5 %, CQI 15).
        val downlink = hex("1c 00 00 00 00 01 00 00 00 05 00 00 00 00 00 00 00 68 00 00 00 03 00 00 00 5a 00 00 00 5b 00 00 00 0f 00 01 00")
        // The group's RRC: n28 154570 / 220 its PSCell, n1 431070 / 85 an SCell (no PLMN in an SCG's records).
        val group = Out().u32(43).u32(2)
        for ((pci, arfcn, band) in listOf(Triple(220, 154570, 28), Triple(85, 431070, 1))) {
            group.u32(pci).u32(arfcn).u16(band)
            repeat(17) { group.u8(0xFF) }
        }
        val sim = (SdmDecode.reading(raw(0x20, SdmRaw.key(0x81, 43) to item(group.bytes(), age = 20_000), SdmRaw.key(0x81, 35) to item(scg()),
            SdmRaw.key(0x81, 13) to item(mac), SdmRaw.key(0x81, 14) to item(rlc),
            SdmRaw.key(0x81, 15) to item(pdcp), SdmRaw.key(0x82, 28) to item(downlink)), sdm) as Reading.Cells).snapshot.sims.single()
        val nr = sim.diag!!.nr.first()
        assertEquals(128.32, nr.mbps, 0.001)
        assertEquals(104.0, nr.rbs!!, 0.0)
        assertEquals(5.0, nr.bler!!, 0.0)
        assertEquals(15, nr.cqi)
        assertEquals(304.86, sim.diag!!.nrLayers!!.pdcpDown!!, 0.001)

        // Nothing scheduled: no blocks, no error rate; the CQI stays.
        val idle = SdmDecode.nrDownlink(SdmDecode.Bytes(hex("1c 00 00 00 00 01 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 00 0b 00 02 00")))
        assertNull(idle.rbs)
        assertNull(idle.bler)
        assertEquals(11, idle.cqi)
    }

    /** Metric 35 empty (as in most modem states): the SCG from its RRC setup (43), levels from 31. */
    @Test
    fun scgFromItsRrcSetup() {
        val rrc = hex("2b 00 00 00 01 00 00 00 55 00 00 00 de 93 06 00 01 00 ff ff ff ff")
        val best = hex("1f 00 00 00 01 00 00 00 de 93 06 00 00 00 00 00 55 00 00 00 ea d4 ff ff 50 fb ff ff 60 02 00 00 e4 df ff ff 03")
        val sim = (SdmDecode.reading(raw(0x17, SdmRaw.key(0x81, 35) to item(Out().u32(35).bytes()), SdmRaw.key(0x81, 43) to item(rrc, age = 90_000),
            SdmRaw.key(0x81, 31) to item(best)), sdm) as Reading.Cells).snapshot.sims.single()
        assertEquals(NetworkMode.NR_NSA, sim.mode)
        val nr = sim.cells.single { it.rat == Rat.NR && it.role == CellRole.SECONDARY }
        assertEquals(85, nr.pci)
        assertEquals(431070, nr.arfcn)
        assertEquals(1, nr.band)
        assertEquals(-110.3, nr.rsrp!!, 0.001)
        assertEquals(6.08, nr.sinr!!, 0.001)
        assertEquals(85, sim.diag!!.nr.single().pci)

        // Released (0 cells), or nothing NR measured lately (idle): LTE alone.
        val released = hex("2b 00 00 00 00 00 00 00 55 00 00 00 de 93 06 00")
        assertNull(SdmDecode.scg(SdmDecode.Bytes(released), SdmDecode.Bytes(best), null))
        assertNull(SdmDecode.scg(SdmDecode.Bytes(rrc), null, null))
    }

    // NSA on Vodafone.de (Pixel 9): the LTE anchor with an SCG of n3 372750 / 991 (PSCell) and n28 156510 / 221. 35
    // holds n28 alone: the PSCell is 43's first cell, measured by 31.
    private val nsaRrc = "2b 00 00 00 02 00 00 00 df 03 00 00 0e b0 05 00 03 00 ff ff ff ff ff ff ff ff ff ff ff ff ff ff ff ff ff " +
        "dd 00 00 00 5e 63 02 00 1c 00 ff ff ff ff ff ff ff ff ff ff ff ff ff ff ff ff ff"
    private val nsaBest = "1f 00 00 00 03 00 00 00 0e b0 05 00 00 00 00 00 df 03 00 00 51 e3 ff ff b8 fb ff ff ca 06 00 00 af ed ff ff 03 " +
        "51 e3 ff ff 92 e2 ff ff 1c e3 ff ff 9a e3 ff ff b6 e3 ff ff b5 fb ff ff bd fb ff ff c1 fb ff ff ad fb ff ff 1e 07 00 00 77 06 00 00 " +
        "95 07 00 00 d7 04 00 00 46 ec ff ff 2d ed ff ff 86 ed ff ff 63 ed ff ff"
    private val nsaScells = "23 00 00 00 01 00 00 00 11 00 5e 63 02 00 00 00 00 00 dd 00 00 00 1c 00 00 00 01 03 0b eb ff ff c5 fb ff ff " +
        "16 09 00 00 81 f5 ff ff 50 b0 ff ff 50 b0 ff ff 50 b0 ff ff 50 b0 ff ff df e9 ff ff b8 eb ff ff 50 b0 ff ff 50 b0 ff ff c4 fb ff ff " +
        "c6 fb ff ff 50 b0 ff ff 50 b0 ff ff c8 08 00 00 56 09 00 00 50 b0 ff ff 50 b0 ff ff"

    /** Metric 13 of that second: 296.754 Mbit/s down in all, the PSCell's 229.583, n28 (index 17) 67.171. */
    private val nsaMac = hex(
        "0d 00 00 00 af 1b 00 00 32 87 04 00 af 1b 00 00 cf 80 03 00 " + List(144) { "00" }.joinToString(" ") +
            " 01 00 00 00 00 00 00 00 00 01 00 00 00 00 63 06 01",
    )

    /** 0xF2 28 of the PSCell (byte 7: index 0): BLER 47 %, 120 RBs, CQI 12; and of n28 (index 0x11): 48 RBs, CQI 15. */
    private val pscellDownlink = "1c 00 00 00 00 01 00 00 00 2f 00 00 00 10 00 00 00 78 00 00 00 1c 00 00 00 65 00 00 00 1f 00 00 00 0c 00 03"
    private val scellDownlink = "1c 00 00 00 02 01 00 11 00 00 00 00 00 00 00 00 00 30 00 00 00 00 00 00 00 65 00 00 00 00 00 00 00 0f 00 01"

    @Test
    fun nsaGroupIsRrcsListPscellFirst() {
        val sim = (SdmDecode.reading(raw(
            0x20, SdmRaw.key(0x81, 43) to item(hex(nsaRrc), age = 14_649), SdmRaw.key(0x81, 31) to item(hex(nsaBest)),
            SdmRaw.key(0x81, 35) to item(hex(nsaScells)), SdmRaw.key(0x81, 13) to item(nsaMac),
            SdmRaw.key(0x82, 28) to item(hex(pscellDownlink)), SdmRaw.key(0x84, 0x11) to item(hex(scellDownlink)),
        ), sdm) as Reading.Cells).snapshot.sims.single()
        assertEquals(NetworkMode.NR_NSA, sim.mode)
        val nr = sim.secondary.filter { it.rat == Rat.NR }
        assertEquals(listOf(372750 to 991, 156510 to 221), nr.map { it.arfcn to it.pci })
        assertEquals(listOf(3, 28), nr.map { it.band })
        // The PSCell measured by 31, n28 by 35.
        assertEquals(-73.43, nr[0].rsrp!!, 1e-9)
        assertEquals(17.38, nr[0].sinr!!, 1e-9)
        assertEquals(3, nr[0].beam)
        assertEquals(-53.65, nr[1].rsrp!!, 1e-9)
        assertEquals(23.26, nr[1].sinr!!, 1e-9)
        // The PSCell is not a neighbour as well.
        assertTrue(sim.neighbours.none { it.rat == Rat.NR && it.pci == 991 })

        val carriers = sim.diag!!.nr
        assertEquals(listOf(true, false), carriers.map { it.pcell })
        assertEquals(229.583, carriers[0].mbps, 0.001)
        assertEquals(67.171, carriers[1].mbps, 0.001)
        assertEquals(7.087, carriers[0].ulMbps!!, 0.001)
        assertNull(carriers[1].ulMbps)
        // Each cell's own downlink statistics.
        assertEquals(120.0, carriers[0].rbs!!, 0.0)
        assertEquals(47.0, carriers[0].bler!!, 0.0)
        assertEquals(12, carriers[0].cqi)
        assertEquals(48.0, carriers[1].rbs!!, 0.0)
        assertEquals(15, carriers[1].cqi)

        // A helper before v11 kept the cell whose 28 came last under the one key: n28's is n28's, not the PSCell's.
        val old = (SdmDecode.reading(raw(
            0x20, SdmRaw.key(0x81, 43) to item(hex(nsaRrc), age = 14_649), SdmRaw.key(0x81, 31) to item(hex(nsaBest)),
            SdmRaw.key(0x81, 35) to item(hex(nsaScells)), SdmRaw.key(0x81, 13) to item(nsaMac), SdmRaw.key(0x82, 28) to item(hex(scellDownlink)),
        ), sdm) as Reading.Cells).snapshot.sims.single().diag!!.nr
        assertNull(old[0].cqi)
        assertEquals(15, old[1].cqi)
    }

    /** NSA with three NR carriers (Vodafone.de): n78 631968 / 386 the PSCell, n28 and n3 its SCells. */
    @Test
    fun nsaWithThreeNrCarriers() {
        val rrc = "2b 00 00 00 03 00 00 00 82 01 00 00 a0 a4 09 00 4e 00 ff ff ff ff ff ff ff ff ff ff ff ff ff ff ff ff ff " +
            "a8 01 00 00 5e 63 02 00 1c 00 ff ff ff ff ff ff ff ff ff ff ff ff ff ff ff ff ff 4a 02 00 00 0e b0 05 00 03 00 ff ff ff ff ff ff ff ff ff ff ff ff ff ff ff ff ff"
        val best = "1f 00 00 00 4e 00 00 00 a0 a4 09 00 01 00 00 00 82 01 00 00 90 d3 ff ff 81 fb ff ff 1a 04 00 00 30 de ff ff 04"
        val scells = "23 00 00 00 02 00 00 00 11 00 5e 63 02 00 00 00 00 00 a8 01 00 00 1c 00 00 00 00 03 af d5 ff ff 36 fb ff ff " +
            "97 01 00 00 32 e0 ff ff" + " 50 b0 ff ff".repeat(36) + " 12 00 0e b0 05 00 00 00 00 00 4a 02 00 00 03 00 00 00 00 03 43 d3 ff ff d1 fa ff ff " +
            "86 00 00 00 02 de ff ff"
        val sim = (SdmDecode.reading(raw(
            0x20, SdmRaw.key(0x81, 43) to item(hex(rrc), age = 2_344), SdmRaw.key(0x81, 31) to item(hex(best)), SdmRaw.key(0x81, 35) to item(hex(scells)),
            // Cell setup (same group): 55 the PSCell's, 0xF2 42 the SCells'; 44 is a leftover SA n28.
            SdmRaw.key(0x81, 55) to item(Out().u32(55).u32(80).u32(80).u32(1).u32(30).u32(3).u32(630_000).u32(630_000).u32(2).bytes(), age = 9_000),
            SdmRaw.key(0x82, 42) to item(hex(scgScellConfig), age = 9_000),
            SdmRaw.key(0x81, 44) to item(hex(saConfig), age = 600_000),
        ), sdm) as Reading.Cells).snapshot.sims.single()
        val nr = sim.secondary.filter { it.rat == Rat.NR }
        assertEquals(listOf(631968 to 386, 156510 to 424, 372750 to 586), nr.map { it.arfcn to it.pci })
        assertEquals(listOf(78, 28, 3), nr.map { it.band })
        assertEquals(listOf(-113.76, -108.33, -114.53), nr.map { it.rsrp!! })
        val carriers = sim.diag!!.nr
        assertEquals(listOf(true, false, false), carriers.map { it.pcell })
        // "78/80 M", "28/10 M", "3/25 M".
        assertEquals(listOf(80_000, 10_000, 25_000), nr.map { it.bandwidthKhz })
        assertEquals(listOf(80, 10, 25), carriers.map { it.bandwidthMhz })
        assertEquals(listOf(630000L, 156600L, 373500L), carriers.map { it.dlArfcn })
        assertEquals(30, carriers[0].scsKhz)
        assertEquals(630000L, carriers[0].ulArfcn)
    }

    /** 0xF2 42, the SCG's SCells as set up: n28 / 424 (17) 10 MHz at 156600, n3 / 586 (18) 25 MHz at 373500. */
    private val scgScellConfig = "2a 00 00 00 02 00 11 00 1c 00 a8 01 0a 00 00 00 01 00 0f 00 00 00 00 00 00 00 b8 63 02 00 " +
        "12 00 03 00 4a 02 19 00 00 00 01 00 0f 00 0f 00 00 00 00 00 fc b2 05"

    /**
     * SA's cell group left in 43 after the phone moved to LTE: its cells carry a PLMN, an SCG's don't. With 31 still
     * measuring the old PCell it isn't NSA.
     */
    @Test
    fun saGroupLeftFromBeforeIsNotAnScg() {
        val rrc = "2b 00 00 00 01 00 00 00 a8 01 00 00 5e 63 02 00 1c 00 02 06 02 00 02 0f d3 40 81 06 00 00 00 00 00 c0 f9 " +
            "4a 02 00 00 0e b0 05 00 03 00 ff ff ff ff ff ff ff ff ff ff ff ff ff ff ff ff ff"
        val best = "1f 00 00 00 1c 00 00 00 5e 63 02 00 00 00 00 00 a8 01 00 00 ea d1 ff ff 9f f9 ff ff a1 fe ff ff b9 dd ff ff 03"
        val sim = (SdmDecode.reading(raw(0x17, SdmRaw.key(0x81, 43) to item(hex(rrc), age = 4_268), SdmRaw.key(0x81, 31) to item(hex(best))), sdm) as Reading.Cells)
            .snapshot.sims.single()
        assertEquals(NetworkMode.LTE_CA, sim.mode)
        assertTrue(sim.secondary.none { it.rat == Rat.NR })
    }

    private fun unspaced(text: String) = text.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    /**
     * Telekom.de (Pixel 9, during a speed test): the SCG n78 641760 / 47 with n28 154570 / 816 (17) and n1 431070 / 830
     * (18) set up but unmeasured for minutes, so 35 lists them with every level at −204 dB and beam byte 0. No level,
     * no beam: 0 would read as a beam the phone is on.
     */
    @Test
    fun unmeasuredScellHasNoBeam() {
        val rrc = "2b000000030000002f000000e0ca09004e00" + "ff".repeat(17) + "30030000ca5b02001c00" + "ff".repeat(17) +
            "3e030000de9306000100" + "ff".repeat(17)
        fun scell(head: String) = head + "50b0ffff".repeat(40)
        val scells = "2300000002000000" + scell("1100ca5b020000000000300300001c0000000100") +
            scell("1200de930600000000003e030000010000000100")
        val sim = (SdmDecode.reading(raw(
            0x17, SdmRaw.key(0x81, 43) to item(unspaced(rrc), age = 6_747), SdmRaw.key(0x81, 35) to item(unspaced(scells), age = 12),
        ), sdm) as Reading.Cells).snapshot.sims.single()
        val nr = sim.secondary.filter { it.rat == Rat.NR }
        assertEquals(listOf(47, 816, 830), nr.map { it.pci })
        for (scell in nr.drop(1)) {
            assertNull(scell.rsrp)
            assertNull(scell.sinr)
            assertNull(scell.beam)
        }
        assertEquals(listOf(null, null), SdmDecode.nrCarriers(SdmDecode.Bytes(unspaced(scells))).map { it.beam })
        // A measured SCell keeps its beam.
        assertEquals(3, SdmDecode.nrCarriers(SdmDecode.Bytes(unspaced(nsaScells.replace(" ", "")))).single().beam)
    }

    /**
     * Vodafone.de: n78 / 386 with n28 (index 17) and n3 (18) lost n28 two seconds before. n3 stays 18, as 35 names it,
     * while 13 still marks 17 set up and counts the 2.065 Mbit/s n28 had in its last second.
     */
    @Test
    fun scellKeepsItsIndexWhenAnotherGoes() {
        val rrc = "2b0000000200000082010000a0a409004e00ffffffffffffffffffffffffffffffffff4a0200000eb005000300ffffffffffffffffffffffffffffffffff" +
            "4a0200000eb005000300ffffffffffffffffffffffffffffffffff"
        val best = "1f0000004e000000a0a40900010000008201000095d3ffffa1fbffff7f040000ecddffff04"
        val scells = "230000000100000012000eb00500000000004a02000003000000000358d2ffff41f9fffffdfdffff20dfffff"
        val mac = "0d0000001e000000b29a03001e0000008d0c03" + "00".repeat(145) + "01000000000000000001000000001108000001000000001386"
        val sim = (SdmDecode.reading(raw(
            0x20, SdmRaw.key(0x81, 43) to item(unspaced(rrc), age = 1_268), SdmRaw.key(0x81, 31) to item(unspaced(best)),
            SdmRaw.key(0x81, 35) to item(unspaced(scells)), SdmRaw.key(0x81, 13) to item(unspaced(mac), age = 1_286),
            SdmRaw.key(0x82, 28) to item(unspaced("1c00000000010000000c0000001b000000c6000000040000005000000005000000080002")),
            SdmRaw.key(0x84, 17) to item(unspaced("1c00000002010011000b0000000000000029000000000000003e00000000000000030002"), age = 2_020),
            SdmRaw.key(0x84, 18) to item(unspaced("1c0000000401001200070000000000000074000000000000000d00000000000000070003"), age = 1_730),
        ), sdm) as Reading.Cells).snapshot.sims.single()
        val carriers = sim.diag!!.nr
        assertEquals(listOf(631968L to 386, 372750L to 586), carriers.map { it.arfcn to it.pci })
        // n3 is index 18: its 34.323 Mbit/s, 116 RBs, CQI 7, not n28's 2.065, 41, 3 under 17.
        assertEquals(34.323, carriers[1].mbps, 0.001)
        assertEquals(116.0, carriers[1].rbs!!, 0.0)
        assertEquals(7, carriers[1].cqi)
        // The PSCell's own 199.821, without n28's last second.
        assertEquals(199.821, carriers[0].mbps, 0.001)
        assertEquals(198.0, carriers[0].rbs!!, 0.0)
        assertEquals(listOf(18), SdmDecode.nrCarriers(SdmDecode.Bytes(unspaced(scells))).map { it.index })
    }

    /**
     * Two SIMs at once (Pixel 9): the first camped on Vodafone.de SA, the second on O2.de (LTE 1600 / 72) with an SCG
     * of n78 636768 / 408 carrying pings. The NR physical layer's items come under no SIM and reach both: 28 names its
     * SIM in byte 6, and the scheduler's sums go with it.
     */
    @Test
    fun nrPhysicalLayerIsOfTheSimItNames() {
        val second = mapOf(
            SdmRaw.key(0x01, 0x00) to item(unspaced("2004034077f86d80e14e680000000000ffffffffffffff")),
            SdmRaw.key(0x02, 0x02) to item(unspaced(
                "5b660000000000004006000048000000a8e4840374270000e8030000020660b70900980100008c237c2e0000b004000000000660b7090057030000f0239c310000dc05",
            )),
            SdmRaw.key(0x02, 0x19) to item(unspaced("000000000000000000004800400600000503904c00000503049bfff6ffbaff0900010c")),
            SdmRaw.key(0x02, 0x50) to item(unspaced("1ad04e0000000000000000005b66000055fb03"), age = 42_793),
            SdmRaw.key(0x81, 43) to item(unspaced("2b000000010000009801000060b709004e00ffffffffffffffffffffffffffffffffff"), age = 14_617),
            SdmRaw.key(0x81, 31) to item(unspaced("1f0000004e00000060b70900010000009801000073d1fffffafaffff0401000067dcffff00")),
            SdmRaw.key(0x81, 35) to item(unspaced("23")),
            SdmRaw.key(0x81, 55) to item(unspaced("370000004600000046000000010000001e000000030000007ebd09007ebd090002"), age = 1_743),
        )
        // The second SIM's: nothing down in this report, CQI 8; uplink: 3 grants of MCS 4 on 3 RBs, 25.3 dBm.
        val ofSecond = SdmRaw.key(0x82, 28) to item(unspaced("1c0000000001010000000000000000000000000000030000000000000000000000080001"))
        val up = SdmRaw.key(0x83, 2) to item(unspaced(
            "e903000003000000030000000c000000000000000300000009000000030000000300000000000000f8020000000000000000000003",
        ))
        val down = SdmRaw.key(0x83, 1) to item(unspaced("e80300007b01000026990000be1c000000000000000000004a01000031000000000000007b010000f60200002c0000002dbd0000"))
        fun read(vararg shared: Pair<Int, SdmItem>) = (SdmDecode.reading(SdmRaw(1_000L, 900, listOf(
            SdmSimRaw(0, 3, "First", true, sa().sims.single().items + shared),
            SdmSimRaw(1, 23, "Second", true, second + shared),
        )), sdm) as Reading.Cells).snapshot.sims

        val (first, other) = read(ofSecond, up, down)
        assertEquals(NetworkMode.NR_NSA, other.mode)
        val leg = other.diag!!.nr.single()
        assertEquals(636768L to 408, leg.arfcn to leg.pci)
        assertEquals(70, leg.bandwidthMhz)
        assertEquals(8, leg.cqi)
        assertEquals(3.0, leg.ulRbs!!, 0.0)
        assertEquals(4.0, leg.ulMcs!!, 0.0)
        assertEquals(25.33, leg.ulPower!!, 0.01)
        assertEquals(103.45, leg.rbs!!, 0.01)
        // The first SIM has NR cells of its own, and none of this is theirs.
        assertEquals(NetworkMode.NR_SA, first.mode)
        for (cell in first.diag!!.nr) {
            assertNull(cell.cqi)
            assertNull(cell.rbs)
            assertNull(cell.mcs)
            assertNull(cell.bler)
            assertNull(cell.ulRbs)
            assertNull(cell.ulMcs)
            assertNull(cell.ulPower)
            assertEquals(0, cell.transportBlocks)
        }

        // The other way round: 28 of the first SIM (120 RBs, CQI 12); the second keeps only its cells and levels.
        val (mine, idle) = read(SdmRaw.key(0x82, 28) to item(hex(pscellDownlink)), up, down)
        assertEquals(120.0, mine.diag!!.nr[0].rbs!!, 0.0)
        assertEquals(12, mine.diag!!.nr[0].cqi)
        assertEquals(19.41, mine.diag!!.nr[0].mcs!!, 0.01)
        assertEquals(3.0, mine.diag!!.nr[0].ulRbs!!, 0.0)
        assertEquals(NetworkMode.NR_NSA, idle.mode)
        val bare = idle.diag!!.nr.single()
        assertEquals(-119.17, bare.rsrp!!, 0.001)
        assertNull(bare.cqi)
        assertNull(bare.rbs)
        assertNull(bare.mcs)
        assertNull(bare.ulRbs)

        // The scheduler's sums alone name no SIM: without a 28 next to them no SIM takes them.
        assertTrue(read(up, down).all { sim -> sim.diag!!.nr.all { it.rbs == null && it.ulRbs == null && it.mcs == null } })
    }

    /** Metric 13 in SA with n28 + n3 (index 1) + n78 (index 2): the cells' downlinks add up to the total. */
    @Test
    fun macThroughputCellByCell() {
        val mac = SdmDecode.Bytes(hex("0d 00 00 00 5e 02 00 00 60 36 00 00 5e 02 00 00 29 04 00 00 00 00 00 00 00 00 00 00 00 01 00 00 00 00 81 06 00 00 01 00 00 00 00 b5 2b"))
        val scells = SdmDecode.macScells(mac, nsa = false)
        assertEquals(listOf(1, 2), scells.map { it.index })
        assertEquals(listOf(1.665, 11.189), scells.map { it.downMbps })
        assertEquals(13.92, 1.065 + scells.sumOf { it.downMbps }, 0.002)
        // Beside LTE the SCG's SCells are numbered from 17 (16 is the PSCell, whose numbers stand at 12).
        assertEquals(listOf(17), SdmDecode.macScells(SdmDecode.Bytes(nsaMac), nsa = true).map { it.index })
        // O2.de numbers its group from 8 (n78 the PSCell 8, n28 the SCell 9; no traffic on either).
        val o2 = SdmDecode.Bytes(unspaced("0d000000" + "00".repeat(88) + "01000000000000000001"))
        assertEquals(listOf(9), SdmDecode.macScells(o2, nsa = true).map { it.index })
    }

    /**
     * Metric 13 beside LTE as a Pixel 9 sends it: totals, the PSCell's numbers (12, 16), then cell records from index 0
     * (the PSCell's own 16 set up and empty, SCells 17 and 18). Kbps down.
     */
    private fun mac13(total: Int, primary: Int, scell17: Int, scell18: Int): ByteArray {
        val out = Out().u32(13).u32(9_000).u32(total).u32(9_000).u32(primary)
        for (index in 0..18) out.u8(if (index >= 16) 1 else 0).u32(0).u32(when (index) { 17 -> scell17; 18 -> scell18; else -> 0 })
        return out.bytes()
    }

    private fun rlc14(down: Int) = Out().u32(14).u32(8_000).u32(down).bytes()

    private fun pdcp15(down: Int) = Out().u32(15).u32(7_000).u32(down).bytes()

    /**
     * Downlink rates after [SdmDecode.nrCounted], Mbit/s: 13's total, 14's, the primary cell's, SCell 17's, SCell 18's
     * (15's last, when given). The previous reports came [since] ms earlier; 14 and 15 with 13 unless [rlcAge] says
     * otherwise.
     */
    private fun counted(
        mac: ByteArray, rlc: ByteArray?, lastMac: ByteArray? = null, lastRlc: ByteArray? = null, rlcAge: Int = 150,
        pdcp: ByteArray? = null, since: Int = 1_000,
    ): List<Double> {
        val counted = SdmDecode.nrCounted(
            SdmItem(150, mac), rlc?.let { SdmItem(rlcAge, it) }, pdcp?.let { SdmItem(150, it) },
            lastMac?.let { SdmItem(150 + since, it) }, lastRlc?.let { SdmItem(150 + since, it) }, nsa = true,
        )
        val layers = SdmDecode.layerRates(counted.mac, counted.rlc, counted.pdcp)
        val primary = (counted.mac.u32(16).toLong() and 0xFFFFFFFFL) / 1000.0
        return listOf(layers.macDown, layers.rlcDown!!, primary) + SdmDecode.macScells(counted.mac, nsa = true).map { it.downMbps } +
            listOfNotNull(layers.pdcpDown)
    }

    /**
     * Seconds the modem counted twice (Pixel 9, Vodafone.de NSA, n78 with two SCells): 13's total didn't restart in the
     * second second, neither it nor the primary cell's in the third (1.40 → 2.76 → 4.10 Gbit/s); 14 stayed right.
     */
    @Test
    fun aSecondTheModemCountedTwiceLosesTheReportBefore() {
        val mac23 = mac13(1_399_378, 1_147_058, 48_591, 203_729)
        val mac24 = mac13(2_764_629, 1_098_816, 44_986, 221_218)
        val mac25 = mac13(4_098_841, 2_160_191, 51_703, 221_133)
        assertEquals(listOf(1365.251, 1364.768, 1098.816, 44.986, 221.218), counted(mac24, rlc14(1_364_768), mac23, rlc14(1_399_378)))
        // 4098.841 − 2764.629 and 2160.191 − 1098.816: the totals agree again, and the cells add up to them.
        assertEquals(listOf(1334.212, 1334.62, 1061.375, 51.703, 221.133), counted(mac25, rlc14(1_334_620), mac24, rlc14(1_364_768)))
        // Without the previous reports (a log from before the app kept them): 14's total, excess off the largest cell.
        assertEquals(listOf(1334.62, 1334.62, 1061.784, 51.703, 221.133), counted(mac25, rlc14(1_334_620)))
    }

    /** 14 counted twice (same log); 13 is right. */
    @Test
    fun theRlcCountedTwiceLosesItsReportBefore() {
        val mac = mac13(1_459_950, 1_163_310, 44_311, 252_328)
        val before = mac13(1_463_439, 1_137_322, 59_382, 266_733)
        assertEquals(listOf(1459.95, 1462.399, 1163.31, 44.311, 252.328), counted(mac, rlc14(2_923_389), before, rlc14(1_460_990)))
    }

    /** An SCell's counter, not the primary cell's (Telekom.de): the cell whose last report is the excess loses it. */
    @Test
    fun anScellCountedTwiceIsToldByItsReportBefore() {
        val mac = mac13(2_197_860, 856_565, 59_309, 394_768)
        val before = mac13(1_113_716, 807_559, 79_567, 226_601)
        assertEquals(listOf(1084.144, 1084.827, 856.565, 59.309, 168.167), counted(mac, rlc14(1_084_827), before, rlc14(1_112_909)))
    }

    /** 14 left from the previous second (it came 0.9 s before 13) isn't compared: the speed was rising, not doubled. */
    @Test
    fun anRlcOfAnotherSecondIsNotCompared() {
        assertEquals(listOf(108.924, 21.653, 77.74, 9.235, 21.949), counted(mac13(108_924, 77_740, 9_235, 21_949), rlc14(21_653), rlcAge = 1_050))
    }

    /**
     * The modem skipped a second's report (Telekom.de, 2033 ms between reports; the scheduler's blocks gave
     * 0.86 Gbit/s): the next one counted both seconds, 13, 14 and 15 alike.
     */
    @Test
    fun aReportAfterASkippedOneIsTakenPerSecond() {
        val mac = mac13(1_788_055, 1_191_208, 134_803, 462_043)
        val before = mac13(1_192_188, 890_706, 73_186, 228_295)
        assertEquals(
            listOf(894.027, 893.805, 595.604, 67.401, 231.021, 1059.0),
            counted(mac, rlc14(1_787_610), before, rlc14(1_190_768), pdcp = pdcp15(2_118_000), since = 2_033),
        )
    }

    @Test
    fun theReportBeforeIsKeptBesideTheLast() {
        val reports = SdmLastReports()
        val mac = SdmRaw.key(0x81, 13)
        val last = SdmRaw.key(0x91, 13)
        fun round(bytes: ByteArray, age: Int, now: Long) = reports.add(0, mapOf(mac to SdmItem(age, bytes)), now)
        val first = byteArrayOf(13, 1)
        val second = byteArrayOf(13, 2)
        assertEquals(setOf(mac), round(first, 100, 10_000).keys)
        // The same report seen by the next round: still nothing before it.
        assertEquals(setOf(mac), round(first, 600, 10_500).keys)
        val next = round(second, 100, 11_000)
        assertEquals(1_100, next.getValue(last).ageMs)
        assertArrayEquals(first, next.getValue(last).bytes)
        round(second, 600, 11_500)
        // Without traffic the same bytes come a second later: still a report of its own.
        assertArrayEquals(second, round(second, 100, 12_000).getValue(last).bytes)
        // Only 13 and 14 are kept.
        assertEquals(setOf(SdmRaw.key(0x81, 31)), reports.add(0, mapOf(SdmRaw.key(0x81, 31) to SdmItem(0, first)), 12_100).keys)
        // Rounds a second apart (the default): the last round saw the previous report 0.9 s before the next came, but
        // the two came a second apart, too close for another between them.
        assertArrayEquals(second, round(first, 100, 13_000).getValue(last).bytes)
        // Two seconds apart with no round between: another may have come unseen, so none is given.
        assertEquals(setOf(mac), round(second, 100, 15_000).keys)
        // The modem's own gap: rounds every 0.5 s saw the previous report until 0.4 s before the next came.
        for (now in listOf(15_500L, 16_000L, 16_500L)) round(second, (now - 14_900).toInt(), now)
        assertEquals(2_100, round(first, 100, 17_000).getValue(last).ageMs)
    }

    private fun packed(text: String) = SdmDecode.Bytes(text.chunked(2).map { it.toInt(16).toByte() }.toByteArray())

    /** Scheduler figures from a Pixel 9 speed test, with the same seconds' figures alongside. */
    @Test
    fun resourceBlocksAndMcsAsScheduled() {
        // NR down, a second of download (RBs 103, MCS 20, 64QAM 89.6 %, 256QAM 10.4 %).
        val down = SdmDecode.nrScheduledDown(packed("e80300007b01000026990000be1c000000000000000000004a01000031000000000000007b010000f60200002c0000002dbd0000"))!!
        assertEquals(103.45, down.rbs!!, 0.01)
        assertEquals(19.41, down.mcs!!, 0.01)
        assertEquals("64QAM", down.modulation)
        assertEquals(listOf(0L, 0L, 330L, 49L, 0L), down.mods)
        assertEquals(2.0, down.layers!!, 0.0)
        assertEquals(11.61, down.bler!!, 0.01)
        assertEquals(48.429, down.mbps!!, 0.001)
        // DL "Grants": the primary cell's assignments, the word helper v14 adds (none in this older record).
        assertEquals(0.0, down.grants!!, 0.0)
        val withPrimary = SdmDecode.nrScheduledDown(packed("f40100007b01000026990000be1c000000000000000000004a01000031000000000000007b010000f60200002c0000002dbd0000b0000000"))!!
        assertEquals(352.0, withPrimary.grants!!, 0.0)
        assertNull(SdmDecode.nrScheduledDown(packed("e8030000")))

        // NR up, a second of upload (RB 95, MCS 6, 16QAM, 20–23 dBm): the block sizes imply the 256QAM table.
        val up = SdmDecode.nrScheduledUp(packed(
            "e8030000cb0100009e010000020b00002d000000cc0100002da80000cc010000000000009c0100000f8b0100" +
                "000000000000000000000000c100ae0012000a000a00070000000000000001000100000000000000000000000000000000000000000000000000290004000000",
        ), sdm)!!
        assertEquals(93.59, up.rbs!!, 0.01)
        assertEquals(6.81, up.mcs!!, 0.01)
        assertEquals("16QAM", up.modulation)
        assertEquals(listOf(0L, 0L, 405L, 9L, 0L), up.mods)
        assertEquals(21.99, up.power!!, 0.01)
        assertEquals(9.80, up.bler!!, 0.01)
        assertEquals(459.0, up.grants!!, 0.0)
        // A helper before v22 counts no bits sent; from v22 the second's kbit at offset 108 (35000: 35 Mbit/s, PHY up).
        assertNull(up.mbps)
        val withBits = SdmDecode.nrScheduledUp(packed(
            "e8030000cb0100009e010000020b00002d000000cc0100002da80000cc010000000000009c0100000f8b0100" +
                "000000000000000000000000c100ae0012000a000a00070000000000000001000100000000000000000000000000000000000000000000000000290004000000" +
                "b8880000",
        ), sdm)!!
        assertEquals(35.0, withBits.mbps!!, 1e-9)
        // Before v28 no layers: the uplink rank stays empty.
        assertNull(withBits.layers)
        // v28: the primary cell's max uplink layers at 112 (0xF1 11's "UL Layer", 1 on a Pixel 9: rank 1).
        val withLayers = SdmDecode.nrScheduledUp(packed(
            "e8030000cb0100009e010000020b00002d000000cc0100002da80000cc010000000000009c0100000f8b0100" +
                "000000000000000000000000c100ae0012000a000a00070000000000000001000100000000000000000000000000000000000000000000000000290004000000" +
                "b888000001", // as kept: the helper drops trailing zeros, the word's own too
        ), sdm)!!
        assertEquals(1.0, withLayers.layers!!, 0.0)
        assertEquals(35.0, withLayers.mbps!!, 1e-9)
        // A window the primary cell sent nothing in: the helper drops the trailing 0.
        assertNull(SdmDecode.nrScheduledUp(packed(
            "e8030000cb0100009e010000020b00002d000000cc0100002da80000cc010000000000009c0100000f8b0100" +
                "000000000000000000000000c100ae0012000a000a00070000000000000001000100000000000000000000000000000000000000000000000000290004000000" +
                "b8880000000000",
        ), sdm)!!.layers)

        // LTE down, four carriers: what each actually got (not the width's 100 for the first).
        val lte = SdmDecode.lteDownlink(packed(
            "90010000624a0000601819060600007d0113000000000000000000000000000000000000000000000000000300000000000000504a0000640c0e040400008f010100" +
                "0000000000000000000000000000000000000000000000004c040000132200002f14130606000061012f00000000000000000000000000000000000000000000" +
                "00000064000000631b0000290c0004000000bd0002000000000000000000",
        ))
        assertEquals(listOf(96.0, 100.0, 47.0, 41.0), lte.take(4).map { it!!.rbs })
        assertEquals(listOf(24.5, 13.0, 19.5, 12.0), lte.take(4).map { it!!.mcs })
        assertEquals(listOf("64QAM", "16QAM", "64QAM", "16QAM"), lte.take(4).map { it!!.modulation })
        assertEquals(4.75, lte[0]!!.bler!!, 0.001)
        assertEquals(11.75, lte[2]!!.bler!!, 0.001)
        assertNull(lte[4])
        // Uninitialized memory past SCell count 0 ("SKYWORKS_SKY53738_11_MSEL0") is ignored rather than read as SCell 0.
        val garbage = SdmDecode.lteDownlink(packed(
            "b00400001a0000000303000200000007000100000000000000000000000000000000000000000000000000" +
                "00000000" +
                "0002534b59574f524b535f534b5935333733385f31315f4d53454c30000000000000000000000000000000",
        ))
        assertEquals(3.0, garbage[0]!!.rbs!!, 0.0)
        assertNull(garbage[1])
        assertEquals(listOf(0 to 24, 1 to 25), lte[0]!!.codewords.map { it.index to it.mcs })
        // Its codewords by transport block size: the PCell's MCS 24/25 on the table to 64QAM (TBS index 22/23).
        val pcell = SdmDecode.codewordShares(lte[0]!!.codewords, rank = 2)!!
        assertEquals(55056.0 / (55056 + 57336), pcell[0], 1e-9)
        assertEquals(1.0, pcell.sum(), 1e-9)
        // Its layers from the codewords: two at rank 2; one codeword goes on one layer, two at rank 4 on four.
        assertEquals(2.0, SdmDecode.lteLayers(lte[0]!!, rank = 2)!!, 0.0)
        assertEquals(4.0, SdmDecode.lteLayers(lte[0]!!, rank = 4)!!, 0.0)
        val single = SdmDecode.Granted(rbs = 50.0, mcs = 10.0, modulation = "16QAM", bler = 0.0, blocks = 150,
            codewords = listOf(SdmDecode.Codeword(0, 10, 4)), records = 1)
        assertEquals(1.0, SdmDecode.lteLayers(single, rank = 1)!!, 0.0)
        assertNull(SdmDecode.lteLayers(SdmDecode.Granted(rbs = 50.0, mcs = null, modulation = null, bler = 0.0, blocks = 150, records = 1), rank = 2))

        // LTE up: 32 blocks, MCS 15, 16QAM, 10 % of the blocks again, 22 dBm.
        val lteUp = SdmDecode.lteUplink(packed("e803000070230000200f049808c80084030000182e400600"))!!
        assertEquals(32.0, lteUp.rbs!!, 0.0)
        assertEquals(15.0, lteUp.mcs!!, 0.0)
        assertEquals("16QAM", lteUp.modulation)
        assertEquals(10.0, lteUp.bler!!, 0.0)
        assertEquals(22.0, lteUp.power!!, 0.0)
        // Idle: no modulation, nothing sent.
        assertNull(SdmDecode.lteUplink(packed("00000000000000002800 00b004e8034c040000".replace(" ", ""))))
    }

    /**
     * The helper's sum of 0xF1 1 over a second of SA on Vodafone.de n28: nine records naming each channel, PUSCH
     * 21/23 dBm, PUCCH 21…24, SRS 24; expected "PUCCH TX" 22.0, "SRS TX" 24.0.
     */
    /**
     * Helper v26's item 8: the NR downlink per physical layer carrier. Carrier 0 (the primary cell): 900 assignments
     * over 46 800 RBs (52 a slot), MCS 14 400 (16), 64QAM 900, 880 blocks of 1 760 layers, 44 failed, 112 000 kbit,
     * rank 2; carrier 1: 300 assignments of 58 500 RBs (195), rank 4 (its word truncated, as the helper stores items);
     * carriers 2 and 3 none.
     */
    @Test
    fun nrDownlinkByCarrier() {
        fun word(v: Long) = (0 until 4).joinToString("") { String.format("%02x", (v shr (8 * it)) and 0xff) }
        val cc0 = listOf(900L, 46800, 14400, 0, 0, 900, 0, 0, 880, 1760, 44, 112000, 2).joinToString("") { word(it) }
        val cc1 = listOf(300L, 58500, 6000, 0, 0, 0, 300, 0, 290, 1160, 0, 90000).joinToString("") { word(it) } + "04"
        val list = SdmDecode.nrScheduledCarriers(packed(word(1000) + cc0 + cc1))
        assertEquals(4, list.size)
        val primary = list[0]!!
        assertEquals(52.0, primary.rbs!!, 1e-9)
        assertEquals(16.0, primary.mcs!!, 1e-9)
        assertEquals("64QAM", primary.modulation)
        assertEquals(900.0, primary.grants!!, 1e-9)
        assertEquals(112.0, primary.mbps!!, 1e-9)
        assertEquals(5.0, primary.bler!!, 1e-9)
        assertEquals(2.0, primary.layers!!, 1e-9)
        assertEquals(2, primary.rank)
        val second = list[1]!!
        assertEquals(195.0, second.rbs!!, 1e-9)
        assertEquals("256QAM", second.modulation)
        assertEquals(4, second.rank)
        assertNull(list[2])
        assertNull(list[3])
    }

    /** 0xF2 40 from a Pixel 9 on vodafone.de SA: n28 SCell 1 at 10 MHz, n78 SCell 2 at 80 MHz, spacing 15 / 30 kHz. */
    @Test
    fun scellConfigsGiveTheirSpacing() {
        val list = SdmDecode.scellConfigs(packed("28000000020001001c0036020a00000001000f00030000000000b863020002004e0077015000000001001e00030000000000f09c0900"))
        assertEquals(listOf(1, 2), list.map { it.index })
        assertEquals(listOf(566, 375), list.map { it.pci })
        assertEquals(listOf(10, 80), list.map { it.config.downMhz })
        assertEquals(listOf(15, 30), list.map { it.config.scsKhz })
        assertEquals(listOf(156600, 630000), list.map { it.config.downArfcn })
    }

    /**
     * SA n28 + n3 + n78 (Vodafone.de): RRC has n3 as SCell 1 and n78 as SCell 2, the slot records n78 as carrier 1 and
     * n3 as carrier 2. Paired by the RBs 0xF2 28 counted, else by widths (n3 at 25 MHz has 133 RBs: carrier 1's 195
     * can't be it).
     */
    @Test
    fun physicalCarriersPairWithTheirScells() {
        fun leg(primary: Boolean, index: Int?, mhz: Int, scs: Int, rbs: Double?, pci: Int = 1) = SdmDecode.NrLeg(
            SdmDecode.NrCarrier(1, pci, null, null, null, null, null, null, emptyList(), emptyList(), index, SdmDecode.NrConfig(mhz, mhz, scs, null, null)),
            primary, null, null, rbs?.let { SdmDecode.NrDownlink(null, it, null) },
        )
        fun carrier(rbs: Double) = SdmDecode.Granted(rbs = rbs, mcs = null, modulation = null, bler = null, blocks = 1)
        val carriers = listOf(carrier(46.0), carrier(195.0), carrier(126.0))
        val measured = listOf(leg(true, null, 10, 15, 46.0), leg(false, 1, 25, 15, 121.0), leg(false, 2, 80, 30, 190.0))
        assertEquals(mapOf(0 to 0, 1 to 2, 2 to 1), SdmDecode.pairCarriers(measured, carriers))
        val unmeasured = listOf(leg(true, null, 10, 15, null), leg(false, 1, 25, 15, null), leg(false, 2, 80, 30, null))
        assertEquals(mapOf(0 to 0, 1 to 2, 2 to 1), SdmDecode.pairCarriers(unmeasured, carriers))
        // Nothing to tell them apart: in order, as beside LTE.
        val alike = listOf(leg(true, null, 20, 15, null), leg(false, 17, 20, 15, null), leg(false, 18, 20, 15, null))
        assertEquals(mapOf(0 to 0, 1 to 1, 2 to 2), SdmDecode.pairCarriers(alike, listOf(carrier(50.0), carrier(40.0), carrier(30.0))))
        // Only one SCell scheduled: the other gets none.
        assertEquals(mapOf(0 to 0, 1 to 2), SdmDecode.pairCarriers(measured, listOf(carrier(46.0), null, carrier(126.0))))
    }

    /**
     * An idle SCell still has the rank its carrier reports ("Rank 1" of an idle SCell): the carrier its blocks last
     * paired it with, else the remaining carriers in order.
     */
    @Test
    fun idleScellsKeepTheirCarriersRank() {
        fun leg(primary: Boolean, pci: Int, rbs: Double?) = SdmDecode.NrLeg(
            SdmDecode.NrCarrier(700000 + pci, pci, null, null, null, null, null, null, emptyList(), emptyList(), if (primary) null else pci, null),
            primary, null, null, rbs?.let { SdmDecode.NrDownlink(null, it, null) },
        )
        // SCell 1 is carrier 2, SCell 2 carrier 1, as their blocks said.
        val busy = listOf(leg(true, 901, 50.0), leg(false, 902, 120.0), leg(false, 903, 190.0))
        SdmDecode.rankedCarriers(busy, mapOf(0 to 0, 1 to 2, 2 to 1), listOf(2, 4, 1, null), sdm)
        // Then idle: no blocks, no pairs; the remembered carriers give the ranks.
        val idle = listOf(leg(true, 901, null), leg(false, 902, null), leg(false, 903, null))
        assertEquals(mapOf(0 to 0, 1 to 2, 2 to 1), SdmDecode.rankedCarriers(idle, emptyMap(), listOf(2, 4, 1, null), sdm))
        // Never paired: in order.
        val fresh = listOf(leg(true, 911, null), leg(false, 912, null))
        assertEquals(mapOf(0 to 0, 1 to 1), SdmDecode.rankedCarriers(fresh, emptyMap(), listOf(1, 1, null, null), sdm))
    }

    /**
     * An upload on vodafone.de: n78 + n28 (SCell 1, 10 MHz, carrier 1) + n3 (SCell 2, 25 MHz, carrier 2). The downlink
     * idles: only carrier 2 has 8 blocks, and 28 counted neither SCell. The carriers their blocks were last paired with
     * decide, not the order; where 28 counted blocks, those still win.
     */
    @Test
    fun scellsWithoutBlocksKeepTheirRememberedCarriers() {
        fun leg(primary: Boolean, index: Int?, mhz: Int, scs: Int, rbs: Double?) = SdmDecode.NrLeg(
            SdmDecode.NrCarrier(1, 1, null, null, null, null, null, null, emptyList(), emptyList(), index, SdmDecode.NrConfig(mhz, mhz, scs, null, null)),
            primary, null, null, rbs?.let { SdmDecode.NrDownlink(null, it, null) },
        )
        fun carrier(rbs: Double) = SdmDecode.Granted(rbs = rbs, mcs = null, modulation = null, bler = null, blocks = 1)
        val legs = listOf(leg(true, null, 80, 30, null), leg(false, 1, 10, 15, null), leg(false, 2, 25, 15, null))
        val idle = listOf(carrier(16.0), null, carrier(8.0))
        // Nothing remembered: in order (8 blocks fit n28's 52).
        assertEquals(mapOf(0 to 0, 1 to 2), SdmDecode.pairCarriers(legs, idle))
        assertEquals(mapOf(0 to 0, 2 to 2), SdmDecode.pairCarriers(legs, idle, mapOf(1 to 1, 2 to 2)))
        // Only n3's remembered: n28 leaves it; only n28's: it takes no other.
        assertEquals(mapOf(0 to 0, 2 to 2), SdmDecode.pairCarriers(legs, idle, mapOf(2 to 2)))
        assertEquals(mapOf(0 to 0, 2 to 2), SdmDecode.pairCarriers(legs, idle, mapOf(1 to 1)))
        // 28's blocks beat the memory: n3 counted 118, nearest carrier 2, though a stale memory has it on 1.
        val alike = listOf(leg(true, null, 80, 30, null), leg(false, 1, 25, 15, null), leg(false, 2, 25, 15, 118.0))
        assertEquals(mapOf(0 to 0, 1 to 1, 2 to 2), SdmDecode.pairCarriers(alike, listOf(carrier(16.0), carrier(40.0), carrier(120.0)), mapOf(1 to 2, 2 to 1)))
        // An SCell 28 counted gets the only carrier before one it didn't count, remembered or not (Telekom.de NSA,
        // n78 + n1 SCell 17 with 104 blocks counted + n28 SCell 18; widths unknown).
        val counted = listOf(leg(true, null, 0, 0, null), leg(false, 17, 0, 0, 104.0), leg(false, 18, 0, 0, null))
        val one = listOf(carrier(237.0), null, carrier(103.8))
        assertEquals(mapOf(0 to 0, 1 to 2), SdmDecode.pairCarriers(counted, one))
        assertEquals(mapOf(0 to 0, 1 to 2), SdmDecode.pairCarriers(counted, one, mapOf(2 to 1)))
    }

    /**
     * Helper v31's item 10: the NR uplink per physical layer carrier (uplink CA). Carrier 0 (primary cell): 400 grants
     * (380 at MCS 10, 20 retransmissions at 30), 410 transmissions of 20 RBs, 380 with new data, 30 000 kbit, 21.5 dBm,
     * one layer, 16QAM but 10 at QPSK; its 0xF1 1 records PUSCH 22, PUCCH 21, SRS 24 dBm. Carrier 1 (an SCell): 200
     * grants at MCS 20, 200 transmissions of 50 RBs at 64QAM on two layers, 15 dBm; PUSCH alone in its 0xF1 1.
     * Carriers 2 and 3 none (the helper drops trailing zeros).
     */
    private fun upCarrier(
        grants: Int, sent: Int, fresh: Int, rbs: Int, kbit: Int, kbitFresh: Int, powers: Int, power: Int, layers: Int, mods: List<Int>,
        channels: List<Int>, byMcs: Map<Int, Int>,
    ): Out {
        val out = Out().u32(grants).u32(sent).u32(fresh).u32(rbs).u32(kbit).u32(kbitFresh).u32(powers).u32(power).u32(layers)
        mods.forEach { out.u32(it) }
        channels.forEach { out.u32(it) }
        for (mcs in 0 until 32) out.u16(byMcs[mcs] ?: 0)
        return out
    }

    private val upPrimary = upCarrier(400, 410, 380, 410 * 20, 30_000, 27_000, 410, 410 * 215, 1, listOf(0, 10, 400, 0, 0),
        listOf(9, 9 * 22, 9, 9 * 21, 9, 9 * 24), mapOf(10 to 380, 30 to 20))
    private val upScell = upCarrier(200, 200, 200, 200 * 50, 20_000, 20_000, 200, 200 * 150, 2, listOf(0, 0, 0, 200, 0),
        listOf(9, 9 * 15, 0, 0, 0, 0), mapOf(20 to 200))
    private fun upByCarrier(): ByteArray = Out().u32(1_000).bytes() + upPrimary.bytes() + upScell.bytes().dropLastWhile { it == 0.toByte() }

    @Test
    fun nrUplinkByCarrier() {
        val list = SdmDecode.nrScheduledUpCarriers(SdmDecode.Bytes(upByCarrier()), sdm)
        assertEquals(4, list.size)
        val primary = list[0]!!
        val pUp = primary.up!!
        assertEquals(20.0, pUp.rbs!!, 1e-9)
        assertEquals(10.0, pUp.mcs!!, 1e-9)
        assertEquals("16QAM", pUp.modulation)
        assertEquals(listOf(0L, 10L, 400L, 0L, 0L), pUp.mods)
        assertEquals(30.0 * 100 / 410, pUp.bler!!, 1e-9)
        assertEquals(400.0, pUp.grants!!, 1e-9)
        assertEquals(30.0, pUp.mbps!!, 1e-9)
        assertEquals(21.5, pUp.power!!, 1e-9)
        assertEquals(1.0, pUp.layers!!, 1e-9)
        assertEquals(22.0, primary.power!!.pusch!!, 1e-9)
        assertEquals(21.0, primary.power!!.pucch!!, 1e-9)
        assertEquals(24.0, primary.power!!.srs!!, 1e-9)
        val scell = list[1]!!
        val sUp = scell.up!!
        assertEquals(50.0, sUp.rbs!!, 1e-9)
        assertEquals(20.0, sUp.mcs!!, 1e-9)
        assertEquals("64QAM", sUp.modulation)
        assertEquals(0.0, sUp.bler!!, 1e-9)
        assertEquals(20.0, sUp.mbps!!, 1e-9)
        assertEquals(15.0, sUp.power!!, 1e-9)
        assertEquals(2.0, sUp.layers!!, 1e-9)
        assertEquals(15.0, scell.power!!.pusch!!, 1e-9)
        assertNull(scell.power!!.pucch)
        assertNull(scell.power!!.srs)
        assertNull(list[2])
        assertNull(list[3])
        // A second with no uplink: the span alone, four empty carriers, still per carrier.
        assertEquals(listOf(null, null, null, null), SdmDecode.nrScheduledUpCarriers(SdmDecode.Bytes(Out().u32(1_000).bytes()), sdm))
    }

    /**
     * v32: the exact bytes after the four carriers take precedence over the whole kbit. An SCell sending two 128-bit
     * blocks a second (vodafone.de n3 in UL CA: 4 RB, QPSK) had 0 kbit and read as 0 Mbps; a v31 item without the bytes
     * still does.
     */
    @Test
    fun nrUplinkExactBytes() {
        val tiny = upCarrier(2, 2, 2, 2 * 4, 0, 0, 2, 2 * 275, 1, listOf(0, 2, 0, 0, 0), listOf(0, 0, 0, 0, 0, 0), mapOf(0 to 2))
        val none = ByteArray(144)
        // PCell 3 750 000 bytes = 30 000 kbit (as its kbit word), 3 375 000 of new data; the SCell 32 bytes, all new.
        val bytes = Out().u32(3_750_000).u32(3_375_000).u32(32).u32(32).bytes()
        val v32 = SdmDecode.nrScheduledUpCarriers(SdmDecode.Bytes(Out().u32(1_000).bytes() + upPrimary.bytes() + tiny.bytes() + none + none + bytes), sdm)
        assertEquals(30.0, v32[0]!!.up!!.mbps!!, 1e-9)
        assertEquals(0.000256, v32[1]!!.up!!.mbps!!, 1e-12)
        assertEquals(4.0, v32[1]!!.up!!.rbs!!, 1e-9)
        val v31 = SdmDecode.nrScheduledUpCarriers(SdmDecode.Bytes(Out().u32(1_000).bytes() + upPrimary.bytes() + tiny.bytes()), sdm)
        assertEquals(30.0, v31[0]!!.up!!.mbps!!, 1e-9)
        assertEquals(0.0, v31[1]!!.up!!.mbps!!, 1e-12)
    }

    /**
     * Uplink CA in SA (the fixture's n28 PCell and n3 SCell, index 1): the SCell gets its own carrier's PUSCH (the
     * carrier its downlink pairs with) and the PCell keeps its own, not the group's. Without item 10 (helper before
     * v31) the SCell has none and the PCell the group's.
     */
    @Test
    fun saScellSendsOnItsOwnCarrier() {
        fun downCarrier(rbs: Int, kbit: Int) = Out().u32(100).u32(100 * rbs).u32(1_600).u32(0).u32(0).u32(100).u32(0).u32(0)
            .u32(100).u32(200).u32(0).u32(kbit).u32(2).bytes()
        val byCarrier = Out().u32(1_000).bytes() + downCarrier(46, 50_000) + downCarrier(100, 30_000)
        // Metric 13: 30 Mbit/s up in all, the PCell's 10, SCell 1's 20.
        val mac = Out().u32(13).u32(30_000).u32(150_000).u32(10_000).u32(100_000)
        repeat(9) { mac.u8(0) }
        mac.u8(1).u32(20_000).u32(50_000)
        // The group's sums (item 2, as v30 sent them): 600 grants, 610 transmissions of 18 200 RBs, 50 000 kbit.
        val group = Out().u32(1_000).u32(600).u32(580).u32(0).u32(20).u32(610).u32(18_200).u32(0).u32(0).u32(0).u32(0)
        repeat(32) { group.u16(0) }
        group.u32(50_000)
        fun read(vararg extra: Pair<Int, SdmItem>) = (SdmDecode.reading(SdmRaw(1_000L, 900, listOf(
            SdmSimRaw(0, 3, "Test", true, sa().sims.single().items + mapOf(
                SdmRaw.key(0x82, 28) to item(hex(pscellDownlink)), SdmRaw.key(0x81, 13) to item(mac.bytes()),
                SdmRaw.key(0x83, 8) to item(byCarrier), SdmRaw.key(0x83, 2) to item(group.bytes()),
            ) + extra),
        )), sdm) as Reading.Cells).snapshot.sims.single().diag!!

        val diag = read(SdmRaw.key(0x83, 10) to item(upByCarrier()))
        assertTrue(diag.nrUpByCarrier)
        val (pcell, scell) = diag.nr
        assertEquals(424 to 586, pcell.pci to scell.pci)
        assertEquals(20.0, pcell.ulRbs!!, 1e-9)
        assertEquals("16QAM", pcell.ulModulation)
        assertEquals(21.5, pcell.ulPower!!, 1e-9)
        assertEquals(21.0, pcell.ulPucch!!, 1e-9)
        assertEquals(24.0, pcell.ulSrs!!, 1e-9)
        assertEquals(30.0, pcell.ulPhyMbps!!, 1e-9)
        assertEquals(10.0, pcell.ulMbps!!, 1e-9)
        assertEquals(50.0, scell.ulRbs!!, 1e-9)
        assertEquals(20.0, scell.ulMcs!!, 1e-9)
        assertEquals("64QAM", scell.ulModulation)
        assertEquals(15.0, scell.ulPower!!, 1e-9)
        assertNull(scell.ulPucch)
        assertEquals(2.0, scell.ulLayers!!, 1e-9)
        assertEquals(200.0, scell.ulGrants!!, 1e-9)
        assertEquals(20.0, scell.ulPhyMbps!!, 1e-9)
        assertEquals(20.0, scell.ulMbps!!, 1e-9)
        assertTrue(scell.hasUplink)
        // Uplink throughput: both carriers' PHY.
        assertEquals(50.0, diag.nrPhyUp!!, 1e-9)

        val before = read()
        assertTrue(!before.nrUpByCarrier)
        assertEquals(18_200.0 / 610, before.nr[0].ulRbs!!, 1e-9)
        assertNull(before.nr[1].ulRbs)
        assertEquals(50.0, before.nrPhyUp!!, 1e-9)
    }

    /**
     * Interface 7.03 (Exynos 5300). Its 0xF2 28 is another record, so the slot records belong to the SIM whose MAC (13)
     * counts. Helpers before v43 took the third receiver's SINR (6 dB) for the rank (7) and before v44 misread the
     * CSI-RS SINR, so those are not read without the helper's marks (word 44 of the power item, word 36 of the SINR's).
     * Its RRC state is 0xF2 66; 52, a measurement there, must not name one. Interface 9.00 needs no marks.
     */
    @Test
    fun interface703() {
        val carriers = { rank: Int -> Out().u32(1_000).u32(100).u32(4_600).u32(1_600).u32(0).u32(0).u32(100).u32(0).u32(0)
            .u32(100).u32(200).u32(0).u32(50_000).u32(rank).bytes() }
        fun power(rank: Int, layout: Int, cqi: Int) = Out().u32(1_000).u32(1).u32(24).u32(24).u32(0).u32(0).u32(0).u32(0).u32(0).u32(0)
            .u32(rank).u32(layout).u32(cqi).bytes()
        fun csi(mark: Int) = Out().u32(1_000).u32(0).u32(0).u32(0).u32(0).u32(0).u32(0).u32(10).u32(90).u32(mark).bytes()
        val mac = Out().u32(13).u32(1_000).u32(50_000).u32(1_000).u32(50_000).bytes()
        val other28 = unspaced("1c0000000000000000000000040000000100000088ff0000010000000000fc000000")
        val other52 = unspaced("34000000010074d5f2d69ad816d72c0158022c0158020a000000")
        // The fixture's primary cell alone (43's cell count 1): the CSI-RS SINR is told only for a single carrier.
        val fixture = sa().sims.single().items
        val cells = fixture.getValue(SdmRaw.key(0x81, 43)).bytes.copyOf().also { it[4] = 1 }
        val base = fixture.filterKeys { it != SdmRaw.key(0x81, 35) && it != SdmRaw.key(0x82, 52) } + (SdmRaw.key(0x81, 43) to item(cells))
        fun diag(icd: Int, vararg extra: Pair<Int, SdmItem>) = (SdmDecode.reading(SdmRaw(1_000L, icd, listOf(
            SdmSimRaw(0, 3, "Test", true, base + extra),
        )), sdm) as Reading.Cells).snapshot.sims.single().diag!!

        // As helpers before v43 stored it: the rates and the scheduler's figures, but no rank, CSI-SINR or RRC state.
        val before = diag(
            703, SdmRaw.key(0x82, 28) to item(other28), SdmRaw.key(0x82, 52) to item(other52), SdmRaw.key(0x81, 13) to item(mac),
            SdmRaw.key(0x83, 8) to item(carriers(7)), SdmRaw.key(0x83, 6) to item(power(7, 0, 0)), SdmRaw.key(0x83, 9) to item(csi(0)),
        )
        val pcell = before.nr.single()
        assertNull(pcell.ri)
        assertNull(pcell.cqi)
        assertNull(pcell.csiSinr)
        assertNull(before.nrRrcState)
        assertEquals(46.0, pcell.rbs!!, 1e-9)
        assertEquals(2.0, pcell.layers!!, 1e-9)

        val now = diag(
            703, SdmRaw.key(0x82, 66) to item(unspaced("420000000401")), SdmRaw.key(0x81, 13) to item(mac),
            SdmRaw.key(0x83, 8) to item(carriers(2)), SdmRaw.key(0x83, 6) to item(power(2, 2, 14)), SdmRaw.key(0x83, 9) to item(csi(1)),
        )
        assertEquals("CONNECTED", now.nrRrcState)
        assertEquals(2, now.nr.single().ri)
        assertEquals(14, now.nr.single().cqi)
        assertEquals(9.0, now.nr.single().csiSinr!!, 1e-9)
        assertEquals(24.0, now.nr.single().ulPower!!, 1e-9)
        // The other SIM's MAC does not count: the records are not its.
        assertNull(diag(703, SdmRaw.key(0x83, 8) to item(carriers(2)), SdmRaw.key(0x83, 6) to item(power(2, 2, 14))).nr.single().rbs)

        val newer = diag(
            900, SdmRaw.key(0x82, 28) to item(hex(pscellDownlink)), SdmRaw.key(0x82, 52) to item(unspaced("340000000401")),
            SdmRaw.key(0x83, 8) to item(carriers(4)), SdmRaw.key(0x83, 9) to item(csi(0)),
        )
        assertEquals(4, newer.nr.single().ri)
        assertEquals(9.0, newer.nr.single().csiSinr!!, 1e-9)
        assertEquals("CONNECTED", newer.nrRrcState)
    }

    /**
     * A log recorded with a message mask that leaves 0xF2 out: no 28 names the SIM of the slot records, so they belong
     * to the SIM whose NR MAC (13) counts. The CQI is then the carrier's own from 0xF1 1 (helper v46), the SCell's too.
     * With any 28 in the log, the SIM it names decides as before.
     */
    @Test
    fun slotRecordsWithoutTheRecordThatNamesTheirSim() {
        fun carrier(rbs: Int, rank: Int) = Out().u32(100).u32(100 * rbs).u32(1_600).u32(0).u32(0).u32(100).u32(0).u32(0)
            .u32(100).u32(200).u32(10).u32(50_000).u32(rank).bytes()
        val byCarrier = Out().u32(1_000).bytes() + carrier(46, 2) + carrier(100, 1) + ByteArray(2 * 52) + Out().u32(9).u32(14).bytes()
        val mac = Out().u32(13).u32(1_000).u32(50_000).u32(1_000).u32(50_000).bytes()
        fun nr(vararg extra: Pair<Int, SdmItem>) = (SdmDecode.reading(SdmRaw(1_000L, 900, listOf(
            SdmSimRaw(0, 3, "Test", true, sa().sims.single().items - SdmRaw.key(0x82, 28) + (SdmRaw.key(0x83, 8) to item(byCarrier)) + extra),
        )), SdmState()) as Reading.Cells).snapshot.sims.single().diag!!.nr

        val (pcell, scell) = nr(SdmRaw.key(0x81, 13) to item(mac))
        assertEquals(46.0, pcell.rbs!!, 1e-9)
        assertEquals(16.0, pcell.mcs!!, 1e-9)
        assertEquals("64QAM", pcell.modulation)
        assertEquals(10.0, pcell.bler!!, 1e-9)
        assertEquals(2.0, pcell.layers!!, 1e-9)
        assertEquals(2 to 9, pcell.ri to pcell.cqi)
        assertEquals(100.0, scell.rbs!!, 1e-9)
        assertEquals(1 to 14, scell.ri to scell.cqi)

        // The other SIM: its MAC does not count.
        assertTrue(nr().all { it.rbs == null && it.ri == null && it.cqi == null })
        // A 28, however old, that names the other SIM (byte 6).
        val others = hex(pscellDownlink).also { it[6] = 1 }
        assertTrue(nr(SdmRaw.key(0x81, 13) to item(mac), SdmRaw.key(0x82, 28) to item(others, age = 60_000)).all { it.rbs == null })
        // 28's own CQI comes first: 12, the one it counts over its window.
        assertEquals(12, nr(SdmRaw.key(0x82, 28) to item(hex(pscellDownlink)))[0].cqi)
    }

    /**
     * Interface 9.00 (firmware g5400c-250605): 0xF2 28 is another record, 584 bytes, so it names no SIM and
     * the slot records belong to the SIM whose MAC (13) counts; the RRC state is 50 (helper v48).
     */
    @Test
    fun interface9OfMid2025() {
        val other28 = ByteArray(584).also { it[0] = 28; it[580] = 1 }
        val carriers = Out().u32(1_000).u32(100).u32(4_600).u32(1_600).u32(0).u32(0).u32(100).u32(0).u32(0).u32(100).u32(200).u32(0).u32(50_000).u32(2).bytes()
        val mac = Out().u32(13).u32(1_000).u32(50_000).u32(1_000).u32(50_000).bytes()
        val fixture = sa().sims.single().items
        val base = fixture.filterKeys { it != SdmRaw.key(0x81, 35) && it != SdmRaw.key(0x82, 52) && it != SdmRaw.key(0x82, 28) } +
            (SdmRaw.key(0x81, 43) to item(fixture.getValue(SdmRaw.key(0x81, 43)).bytes.copyOf().also { it[4] = 1 }))
        // On the second SIM: 28 read as statistics would name the first (byte 6 is 0).
        fun diag(vararg extra: Pair<Int, SdmItem>) = (SdmDecode.reading(
            SdmRaw(1_000L, 900, listOf(SdmSimRaw(1, 3, "Test", true, base + extra))), SdmState(),
        ) as Reading.Cells).snapshot.sims.single().diag!!
        val now = diag(
            SdmRaw.key(0x82, 28) to item(other28), SdmRaw.key(0x82, 50) to item(unspaced("320000000401")),
            SdmRaw.key(0x81, 13) to item(mac), SdmRaw.key(0x83, 8) to item(carriers),
        )
        assertEquals("CONNECTED", now.nrRrcState)
        assertEquals(46.0, now.nr.single().rbs!!, 1e-9)
    }

    /** Interface 7.03 (helper v45+) gives an SCell's width under 0xF2 183: n3 / 586, 25 MHz. Its 40 is another record. */
    @Test
    fun scellWidthOfInterface703() {
        val table = SdmRaw.key(0x82, 183) to item(Out().u32(183).u32(1).u32(0).u32(3).u32(586).u32(25).u32(0).u32(1).u32(15).u32(3).u32(0).u32(373500).bytes(), age = 30_000)
        fun width(icd: Int, vararg extra: Pair<Int, SdmItem>): Int? {
            val items = sa().sims.single().items - SdmRaw.key(0x82, 40) + extra
            val reading = SdmDecode.reading(SdmRaw(1_000L, icd, listOf(SdmSimRaw(0, 3, "Test", true, items))), SdmState()) as Reading.Cells
            return reading.snapshot.sims.single().cells.single { it.role == CellRole.SECONDARY }.bandwidthKhz
        }
        assertNull(width(703))
        assertEquals(25_000, width(703, table))
        assertNull(width(703, SdmRaw.key(0x82, 40) to item(hex(saScellConfig))))
        assertNull(width(900, table))
        assertEquals(25_000, width(900, SdmRaw.key(0x82, 40) to item(hex(saScellConfig))))
    }

    /** A leg's uplink carrier: PCell 0, an SCell its downlink's; one that sent without a carrier takes a free one. */
    @Test
    fun legsSendOnTheirDownlinksCarrier() {
        fun leg(primary: Boolean, up: Double?) = SdmDecode.NrLeg(
            SdmDecode.NrCarrier(1, 1, null, null, null, null, null, null, emptyList(), emptyList(), null, null), primary, up, null, null,
        )
        fun sent() = SdmDecode.UpCarrier(SdmDecode.Granted(rbs = 10.0, mcs = null, modulation = null, bler = null, blocks = 1), null)
        val carriers = listOf(sent(), null, sent(), null)
        assertEquals(mapOf(0 to 0, 1 to 2, 2 to 1), SdmDecode.upCarriers(listOf(leg(true, 5.0), leg(false, 3.0), leg(false, 0.0)), mapOf(1 to 2, 2 to 1), carriers))
        // An SCell that metric 13 counted uplink for, without a carrier of its own, takes the sending one nobody has.
        assertEquals(mapOf(0 to 0, 1 to 2), SdmDecode.upCarriers(listOf(leg(true, 5.0), leg(false, 3.0)), emptyMap(), carriers))
        // One that sent nothing gets none.
        assertEquals(mapOf(0 to 0), SdmDecode.upCarriers(listOf(leg(true, 5.0), leg(false, null)), emptyMap(), carriers))
        // The downlink pairing swapped them (vodafone.de, n28 idle up, n3 48.6 Mbit/s by metric 13): 13 swaps back.
        val swapped = mapOf(1 to 2, 2 to 1)
        assertEquals(mapOf(0 to 0, 1 to 1, 2 to 2), SdmDecode.upCarriers(listOf(leg(true, 85.4), leg(false, 0.0), leg(false, 48.6)), swapped, carriers))
        // Metric 13 not telling them apart leaves the pairing.
        assertEquals(mapOf(0 to 0, 1 to 2, 2 to 1), SdmDecode.upCarriers(listOf(leg(true, 85.4), leg(false, 0.0), leg(false, 0.0)), swapped, carriers))
        // One the pairing left without a carrier takes the one an SCell metric 13 counted nothing of had.
        assertEquals(mapOf(0 to 0, 2 to 2), SdmDecode.upCarriers(listOf(leg(true, 85.4), leg(false, 0.0), leg(false, 48.6)), mapOf(1 to 2), carriers))
    }

    /**
     * The eNB's transmit antennas: 0x06's count or code where it names one. The PCell's code 0 means one only in TM1
     * (vodafone.de B1 in TM1-SISO P0), not in TM2–4, where logs have it too.
     */
    @Test
    fun oneEnbAntennaInTm1() {
        assertEquals(1, SdmDecode.lteTxAntennas(null, 1))
        assertNull(SdmDecode.lteTxAntennas(null, 2))
        assertNull(SdmDecode.lteTxAntennas(null, null))
        assertEquals(4, SdmDecode.lteTxAntennas(4, 1))
        assertEquals(2, SdmDecode.lteTxAntennas(2, 3))
    }

    /** CSI-RS SINR (0xF1 10) names no carrier and its chains don't separate carriers: used only with one carrier. */
    @Test
    fun csiSinrGoesByChains() {
        fun leg(primary: Boolean, chains: Int) = SdmDecode.NrLeg(
            SdmDecode.NrCarrier(1, 1, null, null, null, null, null, null, List(chains) { -90.0 }, emptyList(), null, null), primary, null, null, null,
        )
        // Helper v27's item 9: 4 chains 10 measurements summing −60 dB (−6), 2 chains 5 summing 45 (9).
        fun word(v: Int) = (0 until 4).joinToString("") { String.format("%02x", (v shr (8 * it)) and 0xff) }
        val sums = SdmDecode.nrCsiSinr(packed(word(1000) + word(0) + word(0) + word(5) + word(45) + word(0) + word(0) + word(10) + word(-60)))!!
        assertEquals(-1.0, SdmDecode.csiSinr(listOf(leg(true, 4)), 0, sums)!!, 1e-9)
        assertEquals(-6.0, sums.mean(4)!!, 1e-9)
        // With an SCell it's unknown which is whose, even on different chains.
        assertNull(SdmDecode.csiSinr(listOf(leg(true, 4), leg(false, 2)), 0, sums))
        assertNull(SdmDecode.csiSinr(listOf(leg(true, 4), leg(false, 2)), 1, sums))
    }

    @Test
    fun nrUplinkPowerByChannel() {
        val power = SdmDecode.nrPower(packed("e803000009000000c30000001500000009000000d00000001800000009000000d800000018000000"))!!
        assertEquals(21.67, power.pusch!!, 0.01)
        assertEquals(23.11, power.pucch!!, 0.01)
        assertEquals(24.0, power.srs!!, 0.0)
        // A channel no record named (the modem's 0) is not a power of 0 dBm.
        val noSrs = SdmDecode.nrPower(packed("e803000009000000c30000001500000009000000d000000018000000"))!!
        assertNull(noSrs.srs)
        assertEquals(21.67, noSrs.pusch!!, 0.01)
        // Nothing sent the whole second.
        assertNull(SdmDecode.nrPower(packed("e8030000")))
        // v25 adds the primary cell's last rank: rank 2 (0xF1 1 byte 16 = 1); 0 when no record named it.
        val ranked = SdmDecode.nrPower(packed("e803000009000000c30000001500000009000000d00000001800000009000000d80000001800000002000000"))!!
        assertEquals(2, ranked.rank)
        assertNull(SdmDecode.nrPower(packed("e803000009000000c30000001500000009000000d00000001800000009000000d80000001800000000000000"))!!.rank)
        assertNull(power.rank)
        // As the helper stores it: trailing zeros stripped (41 bytes, Pixel 9 SA Telekom.de n1).
        assertEquals(1, SdmDecode.nrPower(packed("ed030000010000001b0000001b000000010000001500000015000000010000001d0000001d00000001"))!!.rank)
    }

    @Test
    fun lteRateByCodeword() {
        fun word(index: Int, mcs: Int, order: Int) = SdmDecode.Codeword(index, mcs, order)
        assertNull(SdmDecode.codewordShares(emptyList(), 1))
        // Rank 1: one codeword takes it all.
        assertEquals(listOf(1.0, 0.0), SdmDecode.codewordShares(listOf(word(0, 20, 6)), 1))
        // The same MCS: halves.
        assertEquals(listOf(0.5, 0.5), SdmDecode.codewordShares(listOf(word(0, 20, 6), word(1, 20, 6)), 2))
        // MCS 25 with 256QAM names the table to 256QAM (TBS index 31 vs 64QAM's 23 for MCS 25 with 64QAM).
        val to256 = SdmDecode.codewordShares(listOf(word(0, 25, 8), word(1, 19, 6)), 2)!!
        assertEquals(81176.0 / (81176 + 61664), to256[0], 1e-9)
        // Sent again (MCS 29): the block keeps the other codeword's size.
        assertEquals(listOf(0.5, 0.5), SdmDecode.codewordShares(listOf(word(0, 29, 4), word(1, 12, 4)), 2))
        // Rank 3: codeword 1 goes over two layers; rank 4: both do.
        val rank3 = SdmDecode.codewordShares(listOf(word(0, 20, 6), word(1, 20, 6)), 3)!!
        assertEquals(1.0 / 3, rank3[0], 1e-9)
        assertEquals(2.0 / 3, rank3[1], 1e-9)
        assertEquals(listOf(0.5, 0.5), SdmDecode.codewordShares(listOf(word(0, 20, 6), word(1, 20, 6)), 4))
    }

    @Test
    fun lteSecondCodewordShare() {
        // A second as the helper sums it: records the carrier was scheduled in, blocks over the ms they cover, and the
        // records whose single TTI had codeword 1.
        fun second(records: Int, blocks: Int, withSecond: Int, window: Int = records * 200) = SdmDecode.Granted(
            rbs = 50.0, mcs = 27.0, modulation = "256QAM", bler = 0.0, blocks = blocks, records = records, window = window,
            codewords = listOfNotNull(SdmDecode.Codeword(0, 27, 8, records = records), withSecond.takeIf { it > 0 }?.let { SdmDecode.Codeword(1, 27, 8, records = it) }),
        )
        // One codeword all second, a block a TTI: one layer although the phone asked for two.
        assertEquals(0.0, SdmDecode.secondShare(second(5, 990, 0))!!, 0.0)
        assertEquals(1.0, SdmDecode.lteLayers(second(5, 990, 0), rank = 2)!!, 0.0)
        // Codeword 1 in one of five records and no more blocks than TTIs: the sample's fifth.
        assertEquals(1.2, SdmDecode.lteLayers(second(5, 1000, 1), rank = 2)!!, 1e-9)
        // Busy B1 on 200 ms records: codeword 1 in three of five, yet 1830 blocks in 1000 TTIs came as 830 pairs.
        assertEquals(0.83, SdmDecode.secondShare(second(5, 1830, 3))!!, 1e-9)
        // Rank 3: codeword 1 on two layers.
        assertEquals(2.66, SdmDecode.lteLayers(second(5, 1830, 3), rank = 3)!!, 1e-9)
        // Both every TTI: two blocks a TTI.
        assertEquals(2.0, SdmDecode.lteLayers(second(5, 2000, 5), rank = 2)!!, 0.0)
        // A record a second: its one TTI had a single codeword, its 1919 blocks say pairs in nine TTIs of ten.
        assertEquals(1.919, SdmDecode.lteLayers(second(1, 1919, 0, window = 1000), rank = 2)!!, 1e-9)
        assertEquals(1.0, SdmDecode.lteLayers(second(1, 962, 0, window = 1000), rank = 1)!!, 0.0)
        // More than two blocks a TTI is no count (an SCell's counter as the CA list is reordered): the sample alone.
        assertEquals(1.0, SdmDecode.secondShare(second(1, 4521, 1, window = 1000))!!, 0.0)
        assertEquals(0.25, SdmDecode.secondShare(second(4, 56728, 1))!!, 0.0)
        // Without a known window only the sample counts.
        assertEquals(0.2, SdmDecode.secondShare(second(5, 1830, 1, window = 0))!!, 1e-9)
        assertNull(SdmDecode.secondShare(SdmDecode.Granted(rbs = 75.0, mcs = null, modulation = null, bler = 0.0, blocks = 56728, records = 4)))

        // Older helpers do not measure the window: n records a second apart fit in a 1000 ms second only up to
        // 1000 / (n − 1) ms apart; one record is taken to cover at most a second.
        assertEquals(1250L, SdmDecode.recordsWindow(5, 1_000))
        assertEquals(2000L, SdmDecode.recordsWindow(2, 1_000))
        assertEquals(1000L, SdmDecode.recordsWindow(1, 1_000))
        assertEquals(1336L, SdmDecode.recordsWindow(4, 1_002))

        // The rate follows: codeword 1 at the same MCS in a tenth of the TTIs takes a tenth of codeword 0's.
        val split = SdmDecode.codewordShares(listOf(SdmDecode.Codeword(0, 27, 8), SdmDecode.Codeword(1, 27, 8)), rank = 2, second = 0.1)!!
        assertEquals(1 / 1.1, split[0], 1e-9)
        assertEquals(0.1 / 1.1, split[1], 1e-9)
    }

    @Test
    fun nrRandomAccessTimingAdvance() {
        // Metric 20 as a Pixel 9 logged one access on Vodafone.de NSA n3 (TA 7): the preamble's record,
        // then the RAR's twice. 37 bytes: nine words and a byte.
        fun record(vararg words: Long) = SdmDecode.Bytes((words.flatMap { w -> (0 until 4).map { ((w shr (8 * it)) and 0xFF).toByte() } } + 0.toByte()).toByteArray())
        assertNull(SdmDecode.nrTimingAdvance(record(20, 2, 1, 20, 3, 0xFFFFFF88, 7157, 0, 0)))
        assertEquals(7, SdmDecode.nrTimingAdvance(record(20, 2, 1, 20, 3, 0xFFFFFF88, 7157, 7, 16)))
        // n78 another day (TA 17).
        assertEquals(17, SdmDecode.nrTimingAdvance(record(20, 2, 1, 5, 4, 0xFFFFFF90, 33015, 17, 16)))
    }

    /**
     * SIM 2 of a Pixel 9 on Telekom.de GSM 900, items as the modem sent them: ARFCN 74, LAC 14119, Cell ID 52397.
     */
    @Test
    fun gsmIsReadFromTheEdgeItems() {
        fun hex(text: String) = ByteArray(text.length / 2) { text.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        val items = mapOf(
            // GPRS (0x13) on 949.8 MHz.
            SdmRaw.key(0x01, 0x00) to item(hex("13040040cc9c380027ee350000000000ffffffffffffff")),
            // Left from LTE: not the phone's cell now.
            SdmRaw.key(0x02, 0x02) to item(cellInfo()),
            SdmRaw.key(0x03, 0x05) to item(hex("4a00111a00060062f210372701ccad000100010000000000000000001e0015f9ffffffffd601")),
            SdmRaw.key(0x03, 0x06) to item(
                hex(
                    "0647000611f9f9ffffffff00000000000000ff46001110f9f9ffffffff00000000000000ff40001a10f9f9ffffffff00000000000000ff" +
                        "3c00090ff9f9ffffffff00000000000000ff35000d0cf9f9ffffffff00000000000000ff4800ff0df9f9ffffffff00000000000000ff" +
                        "0a4700144000124600113c000e3e000c34000b35000b48000b4300097c0008",
                ),
            ),
            SdmRaw.key(0x03, 0x07) to item(hex("00")),
        )
        val reading = SdmDecode.reading(SdmRaw(1_000L, 900, listOf(SdmSimRaw(1, 24, "Telekom.de", true, items))), sdm) as Reading.Cells
        val sim = reading.snapshot.sims.single()
        assertEquals(NetworkMode.GSM, sim.mode)
        val serving = sim.primary!!
        assertEquals(Rat.GSM, serving.rat)
        assertEquals("262", serving.mcc)
        assertEquals("01", serving.mnc)
        assertEquals(14119, serving.tac)
        assertEquals(52397L, serving.cellId)
        assertEquals(74, serving.arfcn)
        assertEquals(17, serving.pci)
        assertEquals(900, serving.band)
        assertEquals(-84.0, serving.rssi!!, 1e-9)
        // The six identified first (BSIC 0xFF: not read yet), then the rest of the measured list; by level.
        assertEquals(listOf(71, 70, 64, 60, 72, 53, 62, 52, 67, 124), sim.neighbours.map { it.arfcn })
        assertEquals(listOf(6, 17, 26, 9, null, 13, null, null, null, null), sim.neighbours.map { it.pci })
        assertEquals(-93.0, sim.neighbours.first().rssi!!, 1e-9)
        assertTrue(sim.neighbours.all { it.rat == Rat.GSM })

        // On LTE the 2G item says no cell (ARFCN 65535): the LTE reading stands.
        val lte = SdmDecode.reading(raw(0x17, SdmRaw.key(0x03, 0x05) to item(hex("ffff" + "00".repeat(34) + "ffff"))), sdm) as Reading.Cells
        assertEquals(NetworkMode.LTE_CA, lte.snapshot.sims.single().mode)
        assertNull(SdmDecode.gsmServing(SdmDecode.Bytes(hex("ffff" + "00".repeat(34) + "ffff")), sdm))
    }

    /**
     * SIM 1 of a Shannon modem camping on 3G: basic information as the modem sent it (WCDMA on 2112.8 MHz,
     * uplink UARFCN 9614 × 100 000); the cell broadcast as the source passes it (255 06, LAC 13417, RNC 1241 / CID
     * 16831); a synthetic RF item (no 3G log has one yet).
     */
    @Test
    fun wcdmaIsReadFromTheBasicInformationAndTheBroadcast() {
        fun hex(text: String) = ByteArray(text.length / 2) { text.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        val basic = SdmRaw.key(0x01, 0x00) to item(hex("12020100c5ee7dc0cc4d390000000000ffffffffffffff"))
        val broadcast = UmtsBroadcast().apply {
            heard(1, 1_000, hex("ef0e00b4609540c5ae21400220448489c48b30454eea1b1039901800000000"))
            heard(1, 1_100, hex("f02e27100200062f9346942500244080430c1e1794b329e842400000000000"))
            heard(1, 1_200, hex("ef4e037a936506fdb6d20a0da040021129ea88800000000000000000000000"))
        }
        val heard = SdmDecode.umtsHeardKey to broadcast.item(1, "25506", 10564, 0, 2_000)!!
        // UARFCN 10564, PSC 261, RSSI 30 (−71 dBm), Ec/No 41 (−4 dB), RSCP 38 (−78 dBm), transmit power 0.
        val rf = SdmRaw.key(0x04, 0x10) to item(Out().u16(10564).u16(261).u8(30).u8(41).u8(38).bytes())
        fun read(vararg items: Pair<Int, SdmItem>) =
            (SdmDecode.reading(SdmRaw(2_000L, 900, listOf(SdmSimRaw(0, 1, "lifecell", true, mapOf(*items)))), sdm) as Reading.Cells).snapshot.sims.single()

        assertEquals(10564, SdmDecode.umtsCarrier(mapOf(basic)))
        // DC-HSDPA in a call (SIM 2): the middle of 10712 and 10737; the uplink's 9787 pairs with 10737.
        assertEquals(10737, SdmDecode.umtsCarrier(mapOf(SdmRaw.key(0x01, 0x00) to item(hex("120301a093d87fe0c6553a0000000000ffffffffffffff")))))
        // Not 3G, or stale: none.
        assertNull(SdmDecode.umtsCarrier(mapOf(SdmRaw.key(0x01, 0x00) to item(hex("170003a0c7827e209c2f73")))))
        assertNull(SdmDecode.umtsCarrier(mapOf(SdmRaw.key(0x01, 0x00) to item(hex("12020100c5ee7dc0cc4d39"), age = 10_000))))
        // The carrier alone (as in a helper v28 log) doesn't mean the SIM camps there: while searching the modem names
        // a new one every second. Leftover LTE items are ignored.
        val looking = read(basic, SdmRaw.key(0x02, 0x02) to item(cellInfo()))
        assertEquals(NetworkMode.NONE, looking.mode)
        assertTrue(looking.cells.isEmpty())
        // An RRC connection says so too (the state at 1: 3 or 4), in a DC-HSDPA call as well.
        val call = read(SdmRaw.key(0x01, 0x00) to item(hex("120401a093d87fe0c6553a")))
        assertEquals(NetworkMode.WCDMA, call.mode)
        assertEquals(10737, call.primary!!.arfcn)
        assertTrue(SdmDecode.umtsConnected(mapOf(SdmRaw.key(0x01, 0x00) to item(hex("120401a093d87fe0c6553a")))))
        assertTrue(!SdmDecode.umtsConnected(mapOf(basic)))
        // RRC's network item naming the carrier says it does (uplink 9614, downlink 10564).
        val network = SdmRaw.key(0x04, 0x22) to item(Out().u16(9614).u16(10564).bytes(), age = 60_000)
        val cell = read(basic, network).cells.single()
        assertEquals(Rat.WCDMA, cell.rat)
        assertEquals(CellRole.PRIMARY, cell.role)
        assertEquals(10564, cell.arfcn)
        assertEquals(1, cell.band)
        assertNull(cell.pci)
        assertNull(cell.rsrp)
        assertNull(cell.cellId)

        val full = read(basic, heard, rf).primary!!
        assertEquals("255", full.mcc)
        assertEquals("06", full.mnc)
        assertEquals(13417, full.tac)
        assertEquals((1241L shl 16) or 16831L, full.cellId)
        assertEquals(261, full.pci)
        assertEquals(-78.0, full.rsrp!!, 1e-9)
        assertEquals(-4.0, full.rsrq!!, 1e-9)
        assertEquals(-71.0, full.rssi!!, 1e-9)

        // An RF item of another carrier (the other SIM's, sent without a SIM) is not this cell's.
        val other = SdmRaw.key(0x04, 0x10) to item(Out().u16(10712).u16(300).u8(30).u8(41).u8(38).bytes())
        assertNull(read(basic, heard, other).primary!!.pci)
        // HSDPA (0x14) is 3G as well.
        assertEquals(NetworkMode.WCDMA, read(SdmRaw.key(0x01, 0x00) to item(hex("14020100c5ee7dc0cc4d39")), heard).mode)
    }

    /**
     * 3G as a Shannon modem measured it with helper v29 (SIM 1): items as logged (identities in
     * MM's item zeroed).
     */
    @Test
    fun wcdmaFromTheModemsHspaItems() {
        fun hex(text: String) = ByteArray(text.length / 2) { text.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        fun key(command: Int) = SdmRaw.key(0x04, command)
        val connected = SdmRaw.key(0x01, 0x00) to item(hex("12040100c5ee7dc0cc4d390000000000ffffffffffffff"))
        val idle = SdmRaw.key(0x01, 0x00) to item(hex("12020100c5ee7dc0cc4d390000000000ffffffffffffff"))
        val network = key(0x22) to item(hex("8e25442955026f"))
        // The modem hadn't answered the session start when the app asked: version unknown (0).
        fun read(vararg items: Pair<Int, SdmItem>) =
            (SdmDecode.reading(SdmRaw(2_000L, 0, listOf(SdmSimRaw(0, 1, "lifecell", true, mapOf(*items)))), sdm) as Reading.Cells).snapshot.sims.single()

        // RF: UARFCN 10564, PSC 439, RSSI −95 dBm, Ec/No −6.5 dB, RSCP −100 dBm, transmit power 5 dBm.
        val rf = key(0x10) to item(hex("4429b7010624104c"))
        val call = read(connected, network, rf)
        val serving = call.primary!!
        assertEquals(439, serving.pci)
        assertEquals(-100.0, serving.rsrp!!, 1e-9)
        assertEquals(-6.5, serving.rsrq!!, 1e-9)
        assertEquals(-95.0, serving.rssi!!, 1e-9)
        assertEquals(5.0, call.diag!!.wcdma!!.txPower!!, 1e-9)
        // No transmit power: 0xFF.
        assertNull(read(connected, network, key(0x10) to item(hex("4429b7010c1e13ff"))).diag?.wcdma?.txPower)

        // The one receiver measuring the other SIM's carrier (Vodafone's 10737): the serving cell's own item, PSC 439,
        // RSCP −98 dBm, Ec/No −7 dB, so RSSI −91 dBm.
        val other = key(0x10) to item(hex("f1292c0110261b3f"))
        val own = key(0x1B) to item(hex("b7019eff0000f9ff50"))
        val turn = read(idle, network, other, own).primary!!
        assertEquals(439, turn.pci)
        assertEquals(-98.0, turn.rsrp!!, 1e-9)
        assertEquals(-7.0, turn.rsrq!!, 1e-9)
        assertEquals(-91.0, turn.rssi!!, 1e-9)

        // Before the broadcast was heard: the network and the LAC MM registered in.
        val mm = key(0x3A) to item(hex("065f250000000000000201000000000002693400000000" + "3c3c4d00000100000004000001"))
        val registered = read(idle, network, own, mm).primary!!
        assertEquals("255", registered.mcc)
        assertEquals("06", registered.mnc)
        assertEquals(13417, registered.tac)
        // Out of service (5): no.
        assertNull(SdmDecode.umtsRegistered(SdmDecode.Bytes(hex("065f250000000000000701" + "00000000" + "05280080" + "00000000" + "3c3c4dff00ff01000004"))))

        // In a connection, the measured cells: two active (serving first), three identified, the last two unmeasured
        // (−116 dBm, −24 dB); the first five of the log's 32, counts cut to five.
        fun cellSets(vararg cells: IntArray) = Out().u16(2).u16(3).u16(0).u16(0).apply {
            for (c in cells) u16(c[0]).u16(c[1] and 0xFFFF).u16(c[2] and 0xFFFF).u16(158).u16(5).u16(0)
        }.bytes()
        val sets = key(0x17) to item(cellSets(intArrayOf(439, -99, -8), intArrayOf(261, -100, -9), intArrayOf(296, -105, -14), intArrayOf(230, -116, -24), intArrayOf(493, -116, -24)))
        val withSets = read(connected, network, rf, sets).cells
        assertEquals(listOf(439, 261, 296, 230, 493), withSets.map { it.pci })
        assertEquals(listOf(CellRole.PRIMARY, CellRole.NEIGHBOUR, CellRole.NEIGHBOUR, CellRole.NEIGHBOUR, CellRole.NEIGHBOUR), withSets.map { it.role })
        assertEquals(-9.0, withSets[1].rsrq!!, 1e-9)
        assertEquals(-100.0, withSets[1].rsrp!!, 1e-9)
        assertEquals(10564, withSets[1].arfcn)
        // Idle: cells measured for reselection, best Ec/No first: 261 (−6 dB) before 296 (−13 dB).
        val reselection = key(0x1C) to item(Out().u16(3).u16(296).u16(-103 and 0xFFFF).u16(-13 and 0xFFFF).u16(261).u16(-96 and 0xFFFF).u16(-6 and 0xFFFF).u16(439).u16(-91 and 0xFFFF).u16(-4 and 0xFFFF).bytes())
        assertEquals(listOf(439, 261, 296), read(idle, network, rf, reselection, sets).cells.map { it.pci })
        // At most 8 rows.
        val many = key(0x17) to item(Out().u16(1).u16(11).u16(0).u16(0).apply { for (k in 0 until 12) u16(100 + k).u16(-100 and 0xFFFF).u16(-10 and 0xFFFF).u16(158).u16(0).u16(0) }.bytes())
        assertEquals(8, read(connected, network, rf, many).cells.size)

        // SIR: 7.0 dB measured (6.4 the target).
        val olpc = key(0x14) to item(hex("460040"))
        // Transport channels in a call: 50 speech blocks, a channel's 25 all in error, 1: 33 %.
        val trch = key(0x0E) to item(hex("03ff0800320000001f0019001900200001"))
        // 15 of the 16 downlink TPC commands not 0: 93.75 %.
        val tpc = key(0x13) to item(hex("2c4b0100000001005d5ff735"))
        // The last random access: the PRACH may send 24 dBm, power offset −2 dB, up to 32 preambles; sent at 7.0 dBm.
        val rach = key(0x28) to item(hex("1800ffffff0f03000f03fe20002001010000000300000000000146"), age = 60_000)
        val stats = read(connected, network, rf, olpc, trch, tpc, rach).diag!!.wcdma!!
        assertEquals(7.0, stats.sir!!, 1e-9)
        assertEquals(25 * 100.0 / 76, stats.bler!!, 1e-9)
        assertEquals(93.75, stats.tpcDown!!, 1e-9)
        assertEquals(32, stats.rachMaxPreambles)
        assertEquals(-2, stats.rachPowerOffset)
        assertEquals(7.0, stats.rachTxPower!!, 1e-9)
        assertEquals(24, stats.rachMaxTxPower)
        // Transport channels while the RF item reports the other SIM's carrier: still this SIM's, the only one connected;
        // idle there are none.
        assertEquals(25 * 100.0 / 76, read(connected, network, other, own, trch).diag!!.wcdma!!.bler!!, 1e-9)
        assertNull(read(idle, network, rf, olpc, trch, tpc).diag?.wcdma?.sir)
        // A random access item of another layout (the modem sends one now and then) is not read.
        assertNull(read(connected, network, rf, key(0x28) to item(hex("0000800c00320200000000000000fd0100090000ff0100090000ff02"))).diag?.wcdma?.rachMaxPreambles)
    }

    /**
     * 3G statistics as a Tensor G5 logged them (two SIMs): RRC state (0x20), HSDPA (0x15, 200 ms), HSUPA (0x35,
     * 1 s) and the cells measured on another carrier in idle (0x1D).
     */
    @Test
    fun wcdmaRrcStateHspaStatisticsAndOtherCarriers() {
        fun hex(text: String) = ByteArray(text.length / 2) { text.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        fun key(command: Int) = SdmRaw.key(0x04, command)
        val connected = SdmRaw.key(0x01, 0x00) to item(hex("12040100c5ee7dc0cc4d390000000000ffffffffffffff"))
        val idle = SdmRaw.key(0x01, 0x00) to item(hex("12020100c5ee7dc0cc4d390000000000ffffffffffffff"))
        val network = key(0x22) to item(hex("8e25442955026f"))
        val rf = key(0x10) to item(hex("4429b7010624104c"))
        fun read(vararg items: Pair<Int, SdmItem>) =
            (SdmDecode.reading(SdmRaw(2_000L, 0, listOf(SdmSimRaw(0, 1, "lifecell", true, mapOf(*items)))), sdm) as Reading.Cells).snapshot.sims.single()

        // RRC state: DCH (PS, HS-DSCH and E-DCH), PCH; none yet while the basic info already says connected.
        assertEquals("CELL_DCH", read(connected, network, rf, key(0x20) to item(hex("0102010101"), age = 30_000)).diag!!.wcdma!!.rrcState)
        assertEquals("CELL_PCH", read(idle, network, rf, key(0x20) to item(hex("0302"))).diag!!.wcdma!!.rrcState)
        assertEquals("CONNECTING", read(connected, network, rf, key(0x20) to item(hex("000001"))).diag!!.wcdma!!.rrcState)
        assertNull(read(idle, network, rf, key(0x20) to item(hex("0102"))).diag?.wcdma?.rrcState)

        // HSDPA over 200 ms on one carrier: 1531 bytes in 8 blocks (6 QPSK, 2 16QAM) of 20536 bits, one NACKed; CQI 25
        // in 82 TTIs and 26 in 18; codes 1, 2, 7 and 9 (×2) where scheduled.
        val hsdpa = key(0x15) to item(hex(
            "fb05000001ffffff060002000000640008" + "00".repeat(153) + "070000004b000000010011" +
            "00".repeat(25) +
            "5c0004000100000000000000000001000000020000000000000000000000000000000800000078006802400978006802" +
            "780060206020"
        ))
        val down = read(connected, network, rf, hsdpa).diag!!.wcdma!!.hsdpa!!
        assertEquals(1531 * 8 / 200.0 / 1000, down.mbps!!, 1e-9)
        assertEquals(20536 / 200.0 / 1000, down.mbpsScheduled!!, 1e-9)
        assertEquals(12.5, down.bler!!, 1e-9)
        assertEquals(25.18, down.cqi!!, 1e-9)
        assertEquals(3.875, down.codes!!, 1e-9)
        assertEquals("QPSK", down.modulation)
        assertEquals(listOf(6L, 2L, 0L), down.mods)
        assertTrue(down.carriers.isEmpty())
        assertNull(read(idle, network, rf, hsdpa).diag?.wcdma?.hsdpa)

        // DC-HSDPA: two carriers, each with its block sizes after it; 84 bytes split by their bits (136 and 792).
        val dual = key(0x15) to item(hex(
            "5400000002ffffff010000000000640001" + "00".repeat(95) + "01001c000000000047" + "00".repeat(85) +
            "630001" + "00".repeat(31) + "010000008800040000000000640004" + "00".repeat(97) +
            "2000000000001000030001002e000000000002" + "00".repeat(73) + "600004" + "00".repeat(31) +
            "040000008800b00068017800"
        ))
        val two = read(connected, network, rf, dual).diag!!.wcdma!!.hsdpa!!
        assertTrue(two.dualCarrier)
        assertEquals(listOf(1, 4), two.carriers.map { it.transportBlocks })
        assertEquals(listOf(100.0, 25.0), two.carriers.map { it.bler })
        assertEquals(84 * 8 * 792.0 / 928 / 200 / 1000, two.carriers[1].mbps!!, 1e-9)
        assertEquals(792 / 200.0 / 1000, two.carriers[1].mbpsScheduled!!, 1e-9)

        // HSUPA over a second: 1686 bytes, 18 blocks ACKed and 9 NACKed, every one of 500 TTIs happy, E-TFCI per block.
        val hsupa = key(0x35) to item(hex("e803000096060000120009000000000000000000000000000000000001000000000000000000000000000000b701f40100001b001b0000000a0a0a0a0a0a0a0a0a0a0a1f0a0a3d3d3d1f3d3d3d1f3d3d3d1f1f"))
        val up = read(connected, network, rf, hsupa).diag!!.wcdma!!.hsupa!!
        assertEquals(1686 * 8 / 1000.0 / 1000, up.mbps!!, 1e-9)
        assertEquals(2, up.ttiMs)
        assertEquals(100.0 / 3, up.retx!!, 1e-9)
        assertEquals(100.0, up.happy!!, 1e-9)
        assertEquals(834.0 / 27, up.etfci!!, 1e-9)
        assertEquals("QPSK", up.modulation)
        // Receiver-wide: the only SIM with a 3G connection's, also while the RF item reports the other SIM's carrier;
        // with both connected (a moment while one sets up), only the one whose carrier the RF item names.
        val elsewhere = key(0x10) to item(hex("f1292c0110261b3f"))
        assertNotNull(read(connected, network, elsewhere, hsupa).diag?.wcdma?.hsupa)
        val both = SdmDecode.reading(
            SdmRaw(
                2_000L, 0,
                listOf(
                    SdmSimRaw(0, 1, "lifecell", true, mapOf(connected, network, elsewhere, hsupa)),
                    SdmSimRaw(1, 2, "Vodafone", true, mapOf(connected, network, elsewhere, hsupa)),
                ),
            ),
            sdm,
        ) as Reading.Cells
        assertNull(both.snapshot.sims.first().diag?.wcdma?.hsupa)

        // Idle: a cell on another carrier (10737, PSC 300) beside the reselection cells of the serving one.
        val reselection = key(0x1C) to item(Out().u16(1).u16(261).u16(-96 and 0xFFFF).u16(-6 and 0xFFFF).bytes())
        val other = read(idle, network, rf, reselection, key(0x1D) to item(hex("0100f1292c01a6fff7ff"))).cells
        assertEquals(listOf(439 to 10564, 261 to 10564, 300 to 10737), other.map { it.pci to it.arfcn })
        assertEquals(-9.0, other[2].rsrq!!, 1e-9)
        assertEquals(1, other[2].band)
    }

    @Test
    fun wcdmaRlcAndPowerControl() {
        fun hex(text: String) = ByteArray(text.length / 2) { text.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        fun key(command: Int) = SdmRaw.key(0x04, command)
        // Records of a Tensor G5 log on one network (UARFCN 10564, PSC 439) and of the same phone's log on another.
        val connected = SdmRaw.key(0x01, 0x00) to item(hex("12040100c5ee7dc0cc4d390000000000ffffffffffffff"))
        val idle = SdmRaw.key(0x01, 0x00) to item(hex("12020100c5ee7dc0cc4d390000000000ffffffffffffff"))
        val network = key(0x22) to item(hex("8e25442955026f"))
        val rf = key(0x10) to item(hex("4429b7010624104c"))
        var state = SdmState()
        fun read(at: Long, vararg items: Pair<Int, SdmItem>) =
            (SdmDecode.reading(SdmRaw(at, 0, listOf(SdmSimRaw(0, 1, "lifecell", true, mapOf(*items)))), state) as Reading.Cells)
                .snapshot.sims.single().diag?.wcdma

        // RLC bytes by bearer over a second (0x3B): the first record seen is not read, the next, 1003 ms on, is: data
        // bearer 9 sent 3005 bytes (91 blocks, 1 again) and got 1753.
        val first = key(0x3B) to item(hex("e8030000e80300000101ffff0902ffff4f01000000000000000000000902ffff000000000000000000000000"))
        val next = key(0x3B) to item(hex("e8030000e80300000101ffff0902ffffbd0b00005b000000010000000902ffffd90600001f00000000000000"), age = 97)
        assertNull(read(10_000, connected, network, rf, first)?.rlcUpMbps)
        val second = read(11_000, connected, network, rf, next)!!
        assertEquals(3005 * 8 / 1000.0 / 1000, second.rlcUpMbps!!, 1e-9)
        assertEquals(1753 * 8 / 1000.0 / 1000, second.rlcDownMbps!!, 1e-9)
        // 167 s after the record before: this one held 165 s of bearer 9 beside a call's AMR bearers, and is not read.
        val late = key(0x3B) to item(hex(
            "e8030000e80300000404ffff0503ffff0000000000000000000000000603ffff0000000000000000000000000703ffff00000000000000000000" +
                "00000902ffffd21d0000cd000000030000000503ffff0000000000000000000000000603ffff0000000000000000000000000703ffff00000000" +
                "00000000000000000902ffff880600002f00000000000000"
        ))
        assertNull(read(178_000, connected, network, rf, late)?.rlcUpMbps)

        // The SIM's acknowledged PDUs (0x31) a second apart: data bearer 9 sent 237, 62 of them again,
        // and got 88, none in error; signalling bearer 2 is left out. Without a 0x3B record then, no rates.
        fun am(vararg bearers: Pair<List<Int>, List<Int>>): ByteArray {
            val out = Out().u8(bearers.size)
            for ((up, _) in bearers) {
                out.u8(up[0])
                for (k in 1..7) out.u32(up[k])
                out.u16(up[8])
                for (k in 9..15) out.u32(up[k])
                for (k in 16..18) out.u16(up[k])
            }
            for ((_, down) in bearers) {
                out.u8(down[0])
                for (k in 1..6) out.u32(down[k])
                for (k in 7..10) out.u16(down[k])
            }
            return out.bytes()
        }
        val before = am(
            listOf(2, 0, 161, 123, 123, 8, 0, 58, 64, 0, 0, 0, 0, 0, 0, 0, 45, 45, 0) to listOf(2, 181, 85, 0, 181, 78, 0, 64, 64, 128, 0),
            listOf(9, 0, 0, 2125, 2125, 6, 0, 12, 2047, 0, 0, 0, 0, 0, 0, 0, 1925, 1860, 0) to listOf(9, 86, 173, 0, 86, 41, 0, 32, 41, 2079, 0),
        )
        val after = am(
            listOf(2, 0, 167, 126, 126, 8, 0, 60, 64, 0, 0, 0, 0, 0, 0, 0, 48, 48, 0) to listOf(2, 189, 89, 0, 189, 81, 0, 71, 71, 135, 0),
            listOf(9, 0, 0, 2362, 2362, 68, 0, 17, 1024, 0, 0, 0, 0, 0, 0, 0, 2100, 2100, 0) to listOf(9, 174, 211, 0, 174, 49, 0, 124, 124, 2171, 0),
        )
        state = SdmState()
        assertNull(read(20_000, connected, network, rf, key(0x31) to item(before, age = 128))?.rlcUpRetx)
        val retx = read(21_004, connected, network, rf, key(0x31) to item(after, age = 125))!!
        assertEquals(62 * 100.0 / 237, retx.rlcUpRetx!!, 1e-9)
        assertEquals(0.0, retx.rlcDownError!!, 1e-9)
        assertNull(retx.rlcUpMbps)
        // A second without PDUs had no RLC traffic: rates 0 once the modem sends RLC statistics (its last record, a zero
        // one, long ago), unknown from a helper that does not ask for them.
        val zero = key(0x3B) to item(hex("e8030000e80300000101ffff0902ffff0000000000000000000000000902ffff"), age = 9_000)
        val quiet = read(22_000, connected, network, rf, key(0x31) to item(after, age = 120), zero)!!
        assertEquals(0.0, quiet.rlcUpMbps!!, 1e-9)
        assertEquals(0.0, quiet.rlcUpRetx!!, 1e-9)
        assertNull(read(22_500, connected, network, rf, key(0x31) to item(after, age = 620))!!.rlcUpMbps)
        assertNull(read(23_000, idle, network, rf, key(0x31) to item(after, age = 120))?.rlcUpRetx)

        // DPCCH power beside HSUPA (0x2A: transmit power −7 dBm, DPCCH −10 dBm).
        val hsupa = key(0x35) to item(hex("e803000096060000120009000000000000000000000000000000000001000000000000000000000000000000b701f40100001b001b0000000a0a0a0a0a0a0a0a0a0a0a1f0a0a3d3d3d1f3d3d3d1f3d3d3d1f1f"))
        val power = key(0x2A) to item(hex("0f000000000000000f0f0c0f00000000000000000000000000000000000000f9fffffff6fffffff6fffffff8fffffff8fffffff8ffffff"))
        assertEquals(-10.0, read(30_000, connected, network, rf, hsupa, power)!!.hsupa!!.dpcchPower!!, 1e-9)
        // Its transmit power stands in while the RF item reports the other SIM's carrier.
        assertEquals(-7.0, read(30_500, connected, network, key(0x10) to item(hex("f1292c0110261b3f")), power)!!.txPower!!, 1e-9)

        // Power control on a dedicated channel (0x29), algorithm 1 with 1 dB steps as the SIM's RRC messages set it up;
        // not once the RRC state has left CELL_DCH.
        val dpch = key(0x29) to item(hex("18a6ff000000000f00018488390004f7ff"), age = 900)
        val dch = read(31_000, connected, network, rf, dpch, key(0x20) to item(hex("0102010101")))!!
        assertEquals(1, dch.powerControlAlgorithm)
        assertEquals(1, dch.tpcStepDb)
        assertNull(read(32_000, idle, network, rf, dpch, key(0x20) to item(hex("0302")))?.powerControlAlgorithm)
    }

    /** A 2G serving cell's item (made up): 001-01, RAC 1, RxLev 22. */
    private fun gsmItem(arfcn: Int, bsic: Int, lac: Int, cellId: Int) = SdmDecode.Bytes(
        Out().u16(arfcn).u8(bsic).u8(22).u8(0).u8(6).u8(0).u8(0x00).u8(0xF1).u8(0x10)
            .u8(lac shr 8).u8(lac and 0xFF).u8(1).u8(cellId shr 8).u8(cellId and 0xFF).u8(0).u8(1).bytes(),
    )

    /**
     * During a packet transfer the modem may take the cell's CID from an SI 4 with padding in its place: the cell keeps
     * the CID it was read with, and one read with no other has none. Synthetic.
     */
    @Test
    fun theGsmCellIdIsNeverThePadding() {
        fun cellId(arfcn: Int, bsic: Int, lac: Int, told: Int) = SdmDecode.gsmServing(gsmItem(arfcn, bsic, lac, told), sdm)!!.cellId
        assertEquals(4660L, cellId(101, 12, 4097, 4660))
        val padded = SdmDecode.gsmServing(gsmItem(101, 12, 4097, 0x2B2B), sdm)!!
        assertEquals(4660L, padded.cellId)
        // The rest of the item still belongs to the cell.
        assertEquals(listOf("001", "01", 4097, 101, 12), listOf(padded.mcc, padded.mnc, padded.tac, padded.arfcn, padded.pci))
        // The padding from any bit of its octets.
        for (told in listOf(0x9595, 0xCACA, 0x6565, 0xB2B2, 0x5959, 0xACAC, 0x5656)) assertEquals(4660L, cellId(101, 12, 4097, told))
        // Another cell (other channel, BSIC or area) isn't that one.
        assertNull(cellId(102, 12, 4097, 0x2B2B))
        assertNull(cellId(101, 13, 4097, 0x2B2B))
        assertNull(cellId(101, 12, 4098, 0x2B2B))
        assertEquals(4661L, cellId(102, 12, 4097, 4661))
        assertEquals(4660L, cellId(101, 12, 4097, 0x2B2B))
        // Equal octets that aren't the padding's are a CID.
        assertEquals(0x2A2AL, cellId(101, 12, 4099, 0x2A2A))
    }

    /** A cell may have 0x2B2B as its CID: its own SI 3 then says so. Synthetic. */
    @Test
    fun aGsmCellIdLikeThePaddingIsTakenWhenSi3NamesIt() {
        fun read() = SdmDecode.gsmServing(gsmItem(103, 20, 4100, 0x2B2B), sdm)!!.cellId
        fun si3(lac: Int) = log(
            0x01, 0x03, 0x20, 0, 2, 23, 0,
            0x49, 0x06, 0x1B, 0x2B, 0x2B, 0x00, 0xF1, 0x10, lac shr 8, lac and 0xFF, 0x40, 0, 0, 0, 0, 0, 0, 0, 0, 0x2B, 0x2B, 0x2B, 0x2B,
        )!!
        assertNull(read())
        // Of another area: not this cell.
        assertEquals("System Information Type 3", si3(4101).name)
        assertNull(read())
        si3(4100)
        assertEquals(11051L, read())
    }

    /**
     * The same SIM in an EDGE download, one second, items as the modem sent them. The network's Packet Timeslot
     * Reconfigure had set the windows to 512 down and 256 up; the interface counted 21 kB of IP that second, the RLC
     * item 19 645 octets.
     */
    @Test
    fun anEdgeTransferIsReadFromTheModemsItems() {
        fun hex(text: String) = ByteArray(text.length / 2) { text.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        val items = mapOf(
            SdmRaw.key(0x01, 0x00) to item(hex("13040040cc9c380027ee350000000000ffffffffffffff")),
            SdmRaw.key(0x03, 0x01) to item(hex("0109ff00010002eb180000630000000000"), age = 310),
            SdmRaw.key(0x03, 0x03) to item(hex("1f000000ffffffffffffffff1f00000007000000")),
            SdmRaw.key(0x03, 0x04) to item(hex("ffffffff4a000000ff"), age = 4_700),
            SdmRaw.key(0x03, 0x05) to item(hex("4a00111c00060062f210372701ccad0001000100000000000000000021001818ffffffffd601")),
            SdmRaw.key(0x03, 0x06) to item(
                hex(
                    "063e0014141005ffffffff000062f210372701470006141005ffffffff000062f21037270135000d151106ffffffff000062f210372701" +
                        "460011151106ffffffff000062f2103727014000ff0ef9f9ffffffff000062f21037270143000f110d04ffffffff000062f210372701" +
                        "0a4700144600143500133e001140000e43000e34000c48000b3600093c0009",
                ),
            ),
            SdmRaw.key(0x03, 0x0A) to item(hex("040004000f02")),
            SdmRaw.key(0x03, 0x0B) to item(hex("4a0011001c0000000000000000002100470006001400bbf92800")),
            SdmRaw.key(0x03, 0x12) to item(hex("f90100001a00000000000000bd4c00000a010000d20000000000050d")),
        )
        fun read(items: Map<Int, SdmItem>) = (SdmDecode.reading(SdmRaw(1_000L, 900, listOf(SdmSimRaw(1, 24, "Telekom.de", true, items))), sdm) as Reading.Cells).snapshot.sims.single()
        val sim = read(items)
        assertEquals(NetworkMode.GSM, sim.mode)
        assertEquals(true, sim.packet)
        val gprs = sim.diag!!.gprs!!
        assertEquals(4, gprs.dlTimeslots)
        assertEquals(1, gprs.ulTimeslots)
        assertEquals(33, gprs.txDbm)
        assertEquals(157.16, gprs.dlRlcKbps!!, 1e-9)
        assertEquals(4.04, gprs.ulRlcKbps!!, 1e-9)
        assertEquals(266.0, gprs.dlBlocks!!, 1e-9)
        assertEquals(26.0, gprs.ulBlocks!!, 1e-9)
        assertEquals(0.0, gprs.rlcRetx!!, 1e-9)
        // MCS-9 down, MCS-1 up.
        assertEquals(15, gprs.dlCodingScheme)
        assertEquals(7, gprs.ulCodingScheme)
        assertEquals(com.efira.app.modem.qc.GprsTbf(null, 0x0F, true, 512), gprs.dlTbf)
        assertEquals(listOf(4, 5, 6, 7), gprs.dlTbf!!.timeslotList)
        assertEquals(com.efira.app.modem.qc.GprsTbf(null, 0x02, true, 256), gprs.ulTbf)
        assertEquals(listOf(6), gprs.ulTbf!!.timeslotList)
        // The modem counts no LLC and has no timing advance.
        assertNull(gprs.dlKbps)
        assertNull(gprs.timingAdvance)

        val gsm = sim.diag!!.gsm!!
        // C1 and C2: the serving cell's, then the neighbours' the modem has identified (64 has no BSIC yet).
        assertEquals(listOf(74, 62, 71, 53, 70, 67), gsm.reselection.map { it.arfcn })
        assertEquals(listOf(24 to 24, 16 to 5, 16 to 5, 17 to 6, 17 to 6, 13 to 4), gsm.reselection.map { it.c1 to it.c2 })
        // The downlink's timeslots, on the serving channel at the level the transfer measures (C value 31).
        assertEquals(listOf(4, 5, 6, 7), gsm.channels.map { it.timeslot })
        assertTrue(gsm.channels.all { it.arfcn == 74 && it.rxDbm == -79.0 && it.ci == null })

        // Packet idle (the state item says 1): the reselection values stay, the transfer's are gone.
        val idle = read(items + (SdmRaw.key(0x03, 0x0A) to item(hex("01"))))
        assertNull(idle.diag!!.gprs)
        assertTrue(idle.diag!!.gsm!!.channels.isEmpty())
        assertEquals(24, idle.diag!!.gsm!!.reselection.first().c1)

        // Speech alone (technology byte GSM, 0x10): not a packet connection.
        assertEquals(false, read(items + (SdmRaw.key(0x01, 0x00) to item(hex("10040040cc9c3800")))).packet)
    }

    @Test
    fun uplinkOfTheScells() {
        // 0x13 from a Pixel 9 on Telekom.de with uplink CA: the PCell's block (57 bytes), one SCell, the SCell's block
        // from 61: 3 RBs, MCS 26, 64QAM, 15 % errors, PUSCH 6 dBm.
        fun bytes(text: String) = ByteArray(text.length / 2) { text.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        val uplink = bytes(
            "c8000000270a0000031c06000030f8ecfa0000b824b0040000000000000000000000000000000000000000000000000000000000" +
                "008c00000001000000dc050000ad100000031a065802000000000000b8241405000000000000000000000000000000000000" +
                "0000000000000000000000004e01",
        )
        val aggregated = bytes(
            "03020c00000008000000dd01640000000501b44600000501049dfff8ffbaff0d00020a0c000000080000000301ee01220b0000050772" +
                "510000050700a1fff8ffbdff0d00020c0000000000000000000101ee009c180000031400000000000000a5fff4ffc3ff0b00020b",
        )
        val diag = (SdmDecode.reading(raw(0x17, SdmRaw.key(0x02, 0x19) to item(aggregated), SdmRaw.key(0x02, 0x13) to item(uplink)), sdm) as Reading.Cells)
            .snapshot.sims.single().diag!!
        val scell = diag.carriers[1]
        assertEquals(3.0, scell.ulRbs!!, 1e-9)
        assertEquals(26.0, scell.ulMcs!!, 1e-9)
        assertEquals("64QAM", scell.ulModulation)
        assertEquals(15.0, scell.ulBler!!, 1e-9)
        assertEquals(6.0, scell.ulPower!!, 1e-9)
        // The SCell without an uplink has none; the PCell keeps its own block.
        assertNull(diag.carriers[2].ulRbs)
        assertEquals(3.0, diag.carriers[0].ulRbs!!, 1e-9)
        assertEquals(28.0, diag.carriers[0].ulMcs!!, 1e-9)
    }

    @Test
    fun lteDownlinkOverTheSecond() {
        // The helper's 0x83 7: the PCell scheduled in 4 records of the second, 92 RBs each, 380 blocks taken and 20
        // failed; codeword 0 at MCS 20 (64QAM thrice, 256QAM once), codeword 1 at MCS 15 (16QAM).
        val second = Out().u32(1_000)
            .u32(4).u32(368).u32(380).u32(20).u32(80).u32(4).u32(60).u32(4)
            .u32(0).u32(0).u32(3).u32(1).u32(0)
            .u32(0).u32(4).u32(0).u32(0).u32(0)
            .bytes()
        // The modem's last 200 ms (0x12) fell between the grants: nothing scheduled.
        val notScheduled = ByteArray(47) { 0xFF.toByte() }
        fun pcell(vararg items: Pair<Int, SdmItem>) = (SdmDecode.reading(raw(0x17, *items), sdm) as Reading.Cells).snapshot.sims.single().diag!!.carriers[0]

        val busy = pcell(SdmRaw.key(0x83, 7) to item(second), SdmRaw.key(0x02, 0x12) to item(notScheduled))
        assertEquals(92.0, busy.rbs!!, 1e-9)
        assertEquals(17.5, busy.mcs!!, 1e-9)
        assertEquals("64QAM / 16QAM", busy.modulation)
        assertEquals(5.0, busy.bler!!, 1e-9)
        assertEquals(listOf(20.0, 15.0), busy.cwMcs)
        assertEquals(listOf("64QAM", "16QAM"), busy.cwModulation)
        // Codeword 1 in all four records: two layers.
        assertEquals(2.0, busy.layers!!, 0.0)
        // In one of four, 1500 blocks: from an older helper they may cover 1334 ms, so the sample's quarter stands;
        // v37 says they covered 800 ms, so 700 of those TTIs had both codewords.
        fun rare(v37: Boolean) = Out().u32(1_000)
            .u32(4).u32(368).u32(1480).u32(20).u32(80).u32(4).u32(15).u32(1)
            .u32(0).u32(0).u32(3).u32(1).u32(0)
            .u32(0).u32(1).u32(0).u32(0).u32(0)
            .apply { if (v37) { repeat(7 * 18) { u32(0) }; u32(800) } }
            .bytes()
        assertEquals(1.25, pcell(SdmRaw.key(0x83, 7) to item(rare(false)), SdmRaw.key(0x02, 0x12) to item(notScheduled)).layers!!, 1e-9)
        assertEquals(1.875, pcell(SdmRaw.key(0x83, 7) to item(rare(true)), SdmRaw.key(0x02, 0x12) to item(notScheduled)).layers!!, 1e-9)

        // A second the carrier was never scheduled: the 200 ms record says nothing either, so no numbers.
        val idle = pcell(SdmRaw.key(0x83, 7) to item(Out().u32(1_000).bytes()), SdmRaw.key(0x02, 0x12) to item(notScheduled))
        assertNull(idle.rbs)
        assertNull(idle.bler)
        assertNull(idle.modulation)
    }

    @Test
    fun lteDownUnscheduledCountsU16NackBoundsAndTally() {
        fun hex(text: String) = ByteArray(text.length / 2) { text.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        // Real 43-byte PCell block (ICD 6.22): RB 0xFF, stale order0 2 (QPSK), ACK 25, NACK 0, RB counter 505.
        val realUnsched = hex("00000000f9010000ffffff0200000019000000000000000000000000000000000000000000000000000000")
        // Real 47-byte record (ICD 9.00, 0 SCells): RB 4, MCS 5/30, orders 2/4, ACK 75, NACK 321 (0x0141), BLER 8100.
        val realWideNack = hex("a41f00008c3e000004051e020400004b00410100000000000000000000000000000000000000000000340000000000")
        // Real 133-byte record (ICD 9.00, 2 SCells): PCell 422/45, SCell 1 stale 2571/666 (3237 > 2000), SCell 2 265/66.
        val realStaleScell = hex(
            "84030000df4f0000401e1e06060000a6012d00000000000000000000000000000000000000000000000200" +
                "02000000" +
                "84030000e8d4020064090d020400000b0a9a02000000000000000000000000000000000000000000003200" +
                "6c070000c0360000640e140406000009014200000000000000000000000000000000000000000000000a00",
        )
        // Real 133-byte record (ICD 7.03, 2 SCells, 4709 ms gap): PCell 1703/215, SCell 1 2816/277 (3093 <= 2*4709, rbc 139806).
        val realLongGap = hex(
            "e8030000e75f010058000002020000a706d700000000000000000000000000000000000000000000000000" +
                "02000000" +
                "200300001e220200640a0804020000000b1501000000000000000000000000000000000000000000000000" +
                "c409000000000000ffffffffff000000000000000000000000000000000000000000000000000000000000",
        )
        // Real 47-byte zero-block record (ICD 7.03, 0 SCells): RB 0xFF, ACK 0, NACK 0.
        val realZero = hex("0000000000000000ffffff020200000000000000000000000000000000000000000000000000000000000000000000")

        // Fault 1: real RB 0xFF record with stale order 2 counts ACK/NACK only, not RBs/MCS/modulation/layers.
        val unsched = SdmDecode.lteDownlink(SdmDecode.Bytes(realUnsched), icd = 622).first()!!
        assertEquals(25, unsched.blocks)
        assertEquals(0.0, unsched.bler!!, 1e-9)
        assertNull(unsched.rbs)
        assertNull(unsched.mcs)
        assertNull(unsched.modulation)
        assertEquals(0, unsched.records)
        assertNull(SdmDecode.lteLayers(unsched, 2))

        val sumUnsched = Out().u32(1_000).u32(0).u32(0).u32(25).u32(0).apply { repeat(14) { u32(0) } }.bytes()
        val sumParsed = SdmDecode.lteDownSecond(SdmDecode.Bytes(sumUnsched)).first()!!
        assertEquals(25, sumParsed.blocks)
        assertEquals(0.0, sumParsed.bler!!, 1e-9)
        assertNull(sumParsed.rbs)
        assertNull(sumParsed.mcs)
        assertNull(sumParsed.modulation)
        assertEquals(0, sumParsed.records)

        // Fault 2: real 16-bit NACK (ACK 75, NACK 321 = 0x0141, BLER 81.06%).
        val wideNack = SdmDecode.lteDownlink(SdmDecode.Bytes(realWideNack), icd = 900).first()!!
        assertEquals(396, wideNack.blocks)
        assertEquals(321 * 100.0 / 396, wideNack.bler!!, 1e-9)

        // Physical 2 blocks/ms bound: stale SCell 1 (3237 blocks at 1000 ms floor) dropped; PCell and SCell 2 kept.
        val stale = SdmDecode.lteDownlink(SdmDecode.Bytes(realStaleScell), icd = 900)
        assertEquals(467, stale[0]!!.blocks)
        assertNull(stale[1])
        assertEquals(331, stale[2]!!.blocks)

        // Raw-path gap bound: real 3093-block SCell 1 is dropped at 1000 ms floor, kept when the gap between raw 0x12
        // snapshots is 4709 ms (matching the helper's gap rule).
        assertNull(SdmDecode.lteDownlink(SdmDecode.Bytes(realLongGap), icd = 703)[1])
        val gapState = SdmState()
        val caTwoScells = unspaced(
            "03020c00000008000000dd01640000000501b44600000501049dfff8ffbaff0d00020a0c000000080000000301ee01220b0000050772" +
                "510000050700a1fff8ffbdff0e00020c0000000000000000000101ee009c180000031400000000000000a5fff4ffc3ff0b00020b",
        )
        SdmDecode.reading(
            SdmRaw(
                10_000L, 703,
                listOf(SdmSimRaw(0, 1, "Test", true, mapOf(
                    SdmRaw.key(0x01, 0x00) to item(Out().u8(0x17).bytes()),
                    SdmRaw.key(0x02, 0x02) to item(Out().u32(25501).u32(0).u32(100).u16(477).u16(0).u16(-8500).u16(0).u32(8500).u32(900).u8(0).bytes()),
                    SdmRaw.key(0x02, 0x19) to item(caTwoScells),
                    SdmRaw.key(0x02, 0x12) to item(realZero, age = 100),
                ))),
            ),
            gapState,
        )
        val afterGap = (SdmDecode.reading(
            SdmRaw(
                14_709L, 703,
                listOf(SdmSimRaw(0, 1, "Test", true, mapOf(
                    SdmRaw.key(0x01, 0x00) to item(Out().u8(0x17).bytes()),
                    SdmRaw.key(0x02, 0x02) to item(Out().u32(25501).u32(0).u32(100).u16(477).u16(0).u16(-8500).u16(0).u32(8500).u32(900).u8(0).bytes()),
                    SdmRaw.key(0x02, 0x19) to item(caTwoScells),
                    SdmRaw.key(0x02, 0x12) to item(realLongGap, age = 100),
                ))),
            ),
            gapState,
        ) as Reading.Cells).snapshot.sims.single().diag!!
        assertEquals(1918, afterGap.carriers[0].transportBlocks)
        assertEquals(3093, afterGap.carriers[1].transportBlocks)
        // Re-reading the same raw 0x12 snapshot 1 s later (within 50 ms jitter) keeps the measured gap.
        val repeated = (SdmDecode.reading(
            SdmRaw(
                15_709L, 703,
                listOf(SdmSimRaw(0, 1, "Test", true, mapOf(
                    SdmRaw.key(0x01, 0x00) to item(Out().u8(0x17).bytes()),
                    SdmRaw.key(0x02, 0x02) to item(Out().u32(25501).u32(0).u32(100).u16(477).u16(0).u16(-8500).u16(0).u32(8500).u32(900).u8(0).bytes()),
                    SdmRaw.key(0x02, 0x19) to item(caTwoScells),
                    SdmRaw.key(0x02, 0x12) to item(realLongGap, age = 1_100),
                ))),
            ),
            gapState,
        ) as Reading.Cells).snapshot.sims.single().diag!!
        assertEquals(3093, repeated.carriers[1].transportBlocks)

        // Fault 3: tally word at offset 612 distinguishes seconds with no 0x12 from seconds with zero-block 0x12,
        // and prevents stale raw 0x12 fallback when 0x83 7 is present.
        fun sumWithTally(tally: Long) = Out().u32(1_000).apply { repeat(8 * 18 + 8) { u32(0) }; u32(tally.toInt()) }.bytes()
        val modsZero = Out().u32(1_000).bytes()
        fun diagOf(vararg items: Pair<Int, SdmItem>) = (SdmDecode.reading(raw(0x17, *items), SdmState()) as Reading.Cells).snapshot.sims.single().diag!!

        val noRec = diagOf(
            SdmRaw.key(0x83, 7) to item(sumWithTally(1L), age = 100),
            SdmRaw.key(0x83, 5) to item(modsZero, age = 100),
            SdmRaw.key(0x02, 0x12) to item(realWideNack, age = 500),
        )
        assertFalse(noRec.lteDownCounted)
        assertFalse(noRec.lteDownModsCounted)
        assertEquals(0, noRec.carriers[0].transportBlocks)

        val zeroRec = diagOf(
            SdmRaw.key(0x83, 7) to item(sumWithTally(3L), age = 100),
            SdmRaw.key(0x83, 5) to item(modsZero, age = 100),
            SdmRaw.key(0x02, 0x12) to item(realWideNack, age = 500),
        )
        assertTrue(zeroRec.lteDownCounted)
        assertTrue(zeroRec.lteDownModsCounted)
        assertEquals(0, zeroRec.carriers[0].transportBlocks)

        // Pre-tally legacy sums (without tally bit 0): empty sum follows raw 0x12 age; non-empty sum counts alone.
        val emptyLegacy = Out().u32(1_000).bytes()
        assertFalse(diagOf(SdmRaw.key(0x83, 7) to item(emptyLegacy, age = 100), SdmRaw.key(0x02, 0x12) to item(realZero, age = 1_500)).lteDownCounted)
        assertTrue(diagOf(SdmRaw.key(0x83, 7) to item(emptyLegacy, age = 100), SdmRaw.key(0x02, 0x12) to item(realZero, age = 1_000)).lteDownCounted)
        assertTrue(diagOf(SdmRaw.key(0x83, 7) to item(sumUnsched, age = 100)).lteDownCounted)
    }

    @Test
    fun lteBandIsTheChannelsAndAnIdentityOfAnotherBandIsAnotherCells() {
        // Pixel 9: the serving cell item named the last cell whose SIB1 the modem read (a band 1 cell) while it stayed
        // on B7 2850 / 494, giving B1 with channel 2850 for 29 s and that other cell's identity.
        fun primary(identity: ByteArray) =
            (SdmDecode.reading(raw(0x17, SdmRaw.key(0x02, 0x50) to item(identity, age = 60_000)), sdm) as Reading.Cells).snapshot.sims.single().primary!!
        val ofBand1 = primary(Out().u32(0x2B7E14).u32(0).u32(0).u32(25501).u8(0xC0).u8(0xF9).u16(1).bytes())
        assertEquals(3, ofBand1.band)
        assertNull(ofBand1.cellId)
        assertNull(ofBand1.tac)
        assertEquals("255", ofBand1.mcc)
        assertEquals(99, ofBand1.pci)
        // Without a band (an older interface) the identity stands; the band is still the channel's.
        val noBand = primary(Out().u32(0x2B7E14).u32(0).u32(0).u32(25501).u8(0xC0).u8(0xF9).u16(0).bytes())
        assertEquals(0x2B7E14L, noBand.cellId)
        assertEquals(3, noBand.band)
    }

    @Test
    fun lteLevelsNotMeasuredYetAreNone() {
        // As the modem writes them right after taking a cell or a lock (Pixel 9): RSRP and RSSI −141.00, RSRQ −20.00 in
        // the serving cell item; −141, −20, −141 and SINR −30 in the aggregation item.
        val cellInfo = Out().u32(25501).u32(0).u32(1300).u16(99).u16(0).u16(-14100).u16(0).u32(14100).u32(2000).u8(0).bytes()
        fun ca(rsrp: Int, rsrq: Int, rssi: Int, sinr: Int) = Out().u8(0).u8(0).u32(0).u32(0)
            .u16(99).u32(1300).u8(5).u8(3).u32(19300).u8(5).u8(3).u8(4).u16(rsrp).u16(rsrq).u16(rssi).u16(sinr).u8(0).u8(0).u32(0).u32(0)
            .bytes()
        fun sim(vararg items: Pair<Int, SdmItem>) = (SdmDecode.reading(raw(0x17, *items), sdm) as Reading.Cells).snapshot.sims.single()

        val none = sim(SdmRaw.key(0x02, 0x02) to item(cellInfo), SdmRaw.key(0x02, 0x19) to item(ca(-141, -20, -141, -30)))
        val pcell = none.primary!!
        assertNull(pcell.rsrp)
        assertNull(pcell.rsrq)
        assertNull(pcell.rssi)
        assertNull(pcell.sinr)
        val carrier = none.diag!!.carriers.single()
        assertNull(carrier.rsrp)
        assertNull(carrier.rsrq)
        assertNull(carrier.sinr)

        // SINR −30 alone: the SINR is not measured yet, the rest is.
        val fresh = sim(SdmRaw.key(0x02, 0x19) to item(ca(-70, -6, -43, -30)))
        assertNull(fresh.primary!!.sinr)
        assertEquals(-98.25, fresh.primary!!.rsrp!!, 1e-9)
        assertEquals(-70.0, fresh.diag!!.carriers.single().rsrp!!, 1e-9)
        // The lowest SINR measured stays.
        assertEquals(-27.0, sim(SdmRaw.key(0x02, 0x19) to item(ca(-120, -19, -90, -27))).primary!!.sinr!!, 1e-9)

        // RSRP −141 alone: a weak cell at the modem's floor, measured (RSSI −96, RSRQ −25).
        val weakInfo = Out().u32(25501).u32(0).u32(1300).u16(99).u16(0).u16(-9600).u16(0).u32(14100).u32(2500).u8(0).bytes()
        val weak = sim(SdmRaw.key(0x02, 0x02) to item(weakInfo), SdmRaw.key(0x02, 0x19) to item(ca(-141, -25, -96, -24)))
        assertEquals(-141.0, weak.primary!!.rsrp!!, 1e-9)
        assertEquals(-25.0, weak.primary!!.rsrq!!, 1e-9)
        assertEquals(-96.0, weak.primary!!.rssi!!, 1e-9)
        assertEquals(-24.0, weak.primary!!.sinr!!, 1e-9)
        assertEquals(-141.0, weak.diag!!.carriers.single().rsrp!!, 1e-9)
    }
    @Test
    fun theNrAccessesTimingAdvanceOnlyOnItsCell() {
        // Slot 9: no other test's accesses. A = 631968/386 (vodafone.de n78), B = 636768/408 (O2.de n78),
        // C = 156510/424.
        fun ta(rachAt: Long, now: Long, cell: Pair<Int, Int>?) = SdmDecode.nrTaOfCell(9, rachAt, now, cell?.second, cell?.first, 7, sdm)
        val a = 631_968 to 386
        val b = 636_768 to 408
        val c = 156_510 to 424
        // An access on A: its TA applies at once, and from 1.5 s on it belongs to A.
        assertEquals(7, ta(1_000, 1_200, a))
        assertEquals(7, ta(1_000, 3_000, a))
        // The phone left A for B with no access (held to another network's channel): none; back on A, A's again.
        assertNull(ta(1_000, 60_000, b))
        assertEquals(7, ta(1_000, 61_000, a))
        // No primary cell: none.
        assertNull(ta(1_000, 62_000, null))
        // A handover's access: the next round may still name the source; from 1.5 s on, it belongs to the target.
        assertEquals(7, ta(70_000, 70_100, a))
        assertEquals(7, ta(70_000, 71_600, c))
        assertEquals(7, ta(70_050, 75_000, c))
        assertNull(ta(70_000, 80_000, a))
        // An access first seen long after it (a log opened later): the cell of that round.
        assertEquals(7, ta(100_000, 500_000, b))
        assertNull(ta(100_000, 501_000, c))
    }

    @Test
    fun idleScellsCarryNothingThoughTheModemKeepsTheirOldRates() {
        // Telekom.de on a Pixel 9: the PCell 1300 / 429 and three SCells configured, none activated; the modem kept
        // giving them the 2190 / 669, 972 and 319 kbps of their last load every second, for minutes.
        val ca = unspaced(
            "0003990d00009d020000ad01140500000503644b00000503049afffaffb5ff0f00010b000000000000000003008201a40500000303f44b000003030099fffaffb0ff" +
                "100002098e0800009d0200000001008c00a50e00000308000000000000009dfffaffb5ff09000109cc030000000000000001003700001900000314000000000000" +
                "009bfff6ffb7ff030001093f01",
        )
        val carriers = SdmDecode.caInfo(SdmDecode.Bytes(ca))!!
        assertEquals(listOf(1300, 1444, 3749, 6400), carriers.map { it.earfcn })
        assertEquals(listOf(true, false, false, false), carriers.map { it.activated })
        assertEquals(listOf(0L, 0L, 0L, 0L), carriers.map { it.dlKbps })
        assertEquals(listOf(0L, 0L, 0L, 0L), carriers.map { it.ulKbps })
        // The uplink's report of the same second without a grant: no PUCCH sent (−48 dBm), the path loss 119 dB.
        val up = unspaced("0000000000000000140000140540ed400600007c2e4006")
        val power = SdmDecode.uplinkPower(SdmDecode.Bytes(up))!!
        assertNull(power.pucch)
        assertEquals(119.0, power.pathloss!!, 0.0)
        val diag = (SdmDecode.reading(raw(0x17, SdmRaw.key(0x02, 0x19) to item(ca), SdmRaw.key(0x02, 0x13) to item(up)), sdm) as Reading.Cells)
            .snapshot.sims.single().diag!!
        assertEquals(0.0, diag.totalMbps, 0.0)
        assertEquals(0.0, diag.totalUlMbps, 0.0)
        assertNull(diag.carriers.first().ulPucch)
        // The uplink's scheduler was read (0x13), the downlink's not in this test: what LinkHold may call 0.
        assertTrue(diag.lteUpCounted)
        assertFalse(diag.lteDownCounted)
        assertFalse(diag.lteDownModsCounted)
        // A SIM the downlink's 0x12 comes for, quiet since the helper started: no modulation sum yet, still counted.
        val idle = Out().u32(0).u32(0).bytes()
        val quiet = (SdmDecode.reading(raw(0x17, SdmRaw.key(0x02, 0x19) to item(ca), SdmRaw.key(0x02, 0x12) to item(idle)), sdm) as Reading.Cells)
            .snapshot.sims.single().diag!!
        assertTrue(quiet.lteDownCounted)
        assertTrue(quiet.lteDownModsCounted)
    }

    @Test
    fun theLteUplinkOverASecondFromTheHelper() {
        // Helper v35 (0x83 11) on the uplinkCaFromTheCaItem aggregation: the PCell granted in 4 records of the second
        // (3 new blocks at MCS 17 on 64QAM and one retransmission, BLER 82 % in it, 20 RBs, 11 / 11 / 11 / 24 dBm); the
        // SCell 2850 given an uplink once: 10 RBs at MCS 24 on 256QAM, 6 dBm. 6300 is downlink only.
        val aggregated = unspaced(
            "03020c00000008000000dd01640000000501b44600000501049dfff8ffbaff0d00020a0c000000080000000301ee01220b0000050772" +
                "510000050700a1fff8ffbdff0e00020c0000000000000000000101ee009c180000031400000000000000a5fff4ffc3ff0b00020b",
        )
        val second = Out().u32(1001)
        for (words in listOf(intArrayOf(4, 20, 51, 3, 8200, 4, 0, 0, 3, 0, 5700, 4), intArrayOf(1, 10, 24, 1, 0, 1, 0, 0, 0, 1, 600, 1))) {
            for (w in words) second.u32(w)
        }
        val diag = (SdmDecode.reading(raw(0x17, SdmRaw.key(0x02, 0x19) to item(aggregated), SdmRaw.key(0x83, 11) to item(second.bytes())), sdm) as Reading.Cells)
            .snapshot.sims.single().diag!!
        val (pcell, scell, downOnly) = diag.carriers
        // The uplink's counts from BPSK: QPSK, 16QAM, 64QAM, 256QAM after it.
        assertEquals(listOf(0L, 0L, 0L, 3L, 0L), pcell.ulMods)
        assertEquals(5.0, pcell.ulRbs!!, 0.0)
        assertEquals(17.0, pcell.ulMcs!!, 0.0)
        assertEquals("64QAM", pcell.ulModulation)
        assertEquals(20.5, pcell.ulBler!!, 1e-9)
        assertEquals(14.25, pcell.ulPower!!, 1e-9)
        assertEquals(listOf(0L, 0L, 0L, 0L, 1L), scell.ulMods)
        assertEquals("256QAM", scell.ulModulation)
        assertEquals(6.0, scell.ulPower!!, 1e-9)
        assertNull(downOnly.ulMods)
        assertTrue(diag.lteUpModsCounted)
        // A second the PCell sent nothing in: no grant, and the counts are the helper's to say (LinkHold puts 0 there).
        val quiet = Out().u32(1000).bytes()
        val none = (SdmDecode.reading(raw(0x17, SdmRaw.key(0x02, 0x19) to item(aggregated), SdmRaw.key(0x83, 11) to item(quiet)), sdm) as Reading.Cells)
            .snapshot.sims.single().diag!!
        assertNull(none.carriers.first().ulMods)
        assertNull(none.carriers.first().ulRbs)
        assertTrue(none.lteUpModsCounted)
    }

    @Test
    fun rtpSizesLoseTheHeaderAndKeepTheSpeechOne() {
        // The helper's second of received RTP (v40): 50 packets of 45 bytes, the last a 19-byte SID, the speech ones
        // 45 (AMR-WB 12.65 bandwidth-efficient with the 12-byte RTP header).
        fun rtp(vararg words: Int) = Out().apply { words.forEach { u32(it) } }.bytes()
        val v40 = rtp(1_000, 50, 50 * 45, 0, 0x42c2a136, 19, 100, 4_500, 16_000, 448, 0, 45)
        val down = (SdmDecode.reading(raw(0x17, SdmRaw.key(0x83, 3) to item(v40)), sdm) as Reading.Cells).snapshot.sims.single().diag!!.rtpDown!!
        assertEquals(7, down.payloadBytes)
        assertEquals(50 * 33, down.bytes)
        assertEquals(13.2, down.kbps!!, 1e-9)
        assertEquals(33, down.speechBytes)
        assertEquals(100, down.payloadType)
        // An older helper: the last packet's size stands in.
        val v39 = rtp(1_000, 50, 50 * 45, 0, 0x42c2a136, 45, 100, 4_500, 16_000, 448, 0)
        val old = (SdmDecode.reading(raw(0x17, SdmRaw.key(0x83, 3) to item(v39)), sdm) as Reading.Cells).snapshot.sims.single().diag!!.rtpDown!!
        assertEquals(33, old.speechBytes)
        assertNull(old.headerBytes)
        // v41: the voice bearer's 48 PDUs of 38 bytes against packets of 45 (33 of speech): 5 bytes of headers.
        val v41 = rtp(1_000, 50, 50 * 45, 0, 0x42c2a136, 45, 100, 4_500, 16_000, 448, 0, 45, 48, 48 * 38, 48 * 45)
        val new = (SdmDecode.reading(raw(0x17, SdmRaw.key(0x83, 4) to item(v41)), sdm) as Reading.Cells).snapshot.sims.single().diag!!.rtpUp!!
        assertEquals(5.0, new.headerBytes!!, 1e-9)
        assertNull(new.bandwidthHz)
        // What the phone's IMS service said: super-wideband, 24.4 kbit/s, a round trip of 29 ms.
        val told = (SdmDecode.reading(raw(0x17, SdmRaw.key(0x83, 4) to item(v41), SdmDecode.imsCodecKey to item(rtp(32_000, 24_400, 29))), sdm) as Reading.Cells).snapshot.sims.single().diag!!
        assertEquals(32_000, told.rtpUp!!.bandwidthHz)
        assertEquals(14, told.callLink!!.latencyMs)
    }

    @Test
    fun impossibleCaInfoCarrierThroughputSpikeIsDropped() {
        // Real LTE 0x19 (CA_INFO) frame from a Shannon S5300 (ICD 7.03) just before SCell teardown /
        // handover: PCell B3 20 MHz PCI 301 at 464 / 138 kbps, activated SCell B1 15 MHz PCI 448 reporting a counter
        // spike of 12,341,859 kbps (12.34 Gbps, physically impossible on a single LTE carrier; 0x12 had 0 blocks).
        val spike = unspaced(
            "02013354bc008a0000002d010a07000005035a4d0000050304b5fff1ffdafffdff0309d00100008a000000" +
                "0101c00177010000040100000000000000adffedffd5fff9ff03076352bc",
        )
        val carriers = SdmDecode.caInfo(SdmDecode.Bytes(spike))!!
        assertEquals(listOf(464L, 0L), carriers.map { it.dlKbps })
        assertEquals(listOf(138L, 0L), carriers.map { it.ulKbps })

        // Layer rates sum the cleaned carrier rates rather than the bogus 12.34 Gbps spike.
        val rlc = ByteArray(4) // 0 bearers -> 0 bytes, forces lteLayerRates to build
        val diag = (SdmDecode.reading(raw(0x17, SdmRaw.key(0x02, 0x19) to item(spike), SdmRaw.key(0x02, 0x4B) to item(rlc)), sdm) as Reading.Cells)
            .snapshot.sims.single().diag!!
        assertEquals(listOf(0.464, 0.0), diag.carriers.map { it.mbps })
        assertEquals(0.464, diag.lteLayers!!.macDown, 1e-9)

        // Legitimate high LTE single-carrier rates (e.g. 450 Mbps DL / 150 Mbps UL) stay intact; impossible UL drops.
        val high = SdmDecode.Bytes(spike)
            .withU32(35, 450_000L) // PCell dlKbps
            .withU32(39, 150_000L) // PCell ulKbps
            .withU32(70, 500_000L) // SCell dlKbps
            .withU32(74, 1_000_000L) // SCell ulKbps (impossible on one LTE carrier)
        val checked = SdmDecode.caInfo(high)!!
        assertEquals(listOf(450_000L, 500_000L), checked.map { it.dlKbps })
        assertEquals(listOf(150_000L, 0L), checked.map { it.ulKbps })
    }

    /** Active DL BWP from 0xF1 44 / 0xF2 40 and live per-CC override from item 12's tail (helper v52). */
    @Test
    fun nrActiveBwpAndPerAntennaCsiSinrRx() {
        val best = Out().u32(31).u32(78).u32(630000).u32(1).u32(101)
            .u32(-8500).u32(-1000).u32(2000).u32(-6200).u8(3).u32(0)
            .u32(-8500).u32(-8600).u32(-8400).u32(-8700).bytes()
        // 0xF1 44: 100 MHz DL/UL, active BWP = 1, SCS = 30 kHz, DL/UL ARFCN 630000.
        val cfg44 = Out().u32(44).u32(100).u32(100).u32(1).u32(30).u32(3).u32(630000).u32(630000).bytes()
        // Item 12 (v52): 1 carrier (PHY 0) with live active BWP = 2 (encoded as 3 in tail).
        val cc12 = Out().u32(1_000).u32(1).u32(0)
            .u32(50).u32(5000).u32(1000).u32(0).u32(0).u32(10).u32(40).u32(0)
            .u32(50).u32(200).u32(2).u32(25000).u32(4).u32(13)
            .u32(3) // tail: BWP 2 + 1
            .bytes()
        // Item 9 (v52): 4 chains best sum 32 (2 samples -> 16.0), per-RX counts=2 sums=(28, 30, 26, 32) -> (14, 15, 13, 16).
        val csi9 = Out().u32(1_000)
            .u32(0).u32(0).u32(0).u32(0).u32(0).u32(0).u32(2).u32(32)
            .u32(1)
            .u32(2).u32(28).u32(2).u32(30).u32(2).u32(26).u32(2).u32(32).bytes()
        val mac = Out().u32(13).u32(1000).u32(25000).u32(1000).u32(25000).bytes()
        val sa = (SdmDecode.reading(
            raw(
                0x21,
                SdmRaw.key(0x81, 31) to item(best),
                SdmRaw.key(0x81, 44) to item(cfg44),
                SdmRaw.key(0x81, 13) to item(mac),
                SdmRaw.key(0x83, 12) to item(cc12),
                SdmRaw.key(0x83, 9) to item(csi9),
            ),
            sdm,
        ) as Reading.Cells).snapshot.sims.single().diag!!.nr.single()
        // Live DCI BWP (2) overrides static 0xF1 44 BWP (1); per-RX CSI-RS SINR is populated for single carrier.
        assertEquals(2, sa.bwp)
        assertEquals(16.0, sa.csiSinr!!, 1e-6)
        assertEquals(listOf(14.0, 15.0, 13.0, 16.0), sa.csiSinrRx)

        // Without item 12 (idle carrier), active BWP falls back to 0xF1 44 (1); old 40-byte item 9 keeps csiSinrRx null.
        val csi9Old = csi9.copyOf(40)
        val idle = (SdmDecode.reading(
            raw(
                0x21,
                SdmRaw.key(0x81, 31) to item(best),
                SdmRaw.key(0x81, 44) to item(cfg44),
                SdmRaw.key(0x81, 13) to item(mac),
                SdmRaw.key(0x83, 9) to item(csi9Old),
            ),
            sdm,
        ) as Reading.Cells).snapshot.sims.single().diag!!.nr.single()
        assertEquals(1, idle.bwp)
        assertEquals(16.0, idle.csiSinr!!, 1e-6)
        assertNull(idle.csiSinrRx)

        // 0xF2 40 SCell config exposes active BWP as well.
        val scells = SdmDecode.scellConfigs(packed("28000000020001001c0036020a00000001000f00030000000000b863020002004e0077015000000001001e00030000000000f09c0900"))
        assertEquals(listOf(1, 1), scells.map { it.config.bwp })
    }

    /** LTE 0x75 (RX RTP Stat Info): 1/8 ms jitter fallback alongside 0x83 3, standalone fallback, and VoNR SA support. */
    @Test
    fun rtpStatRxJitterUnitsAndFallback() {
        fun words(vararg v: Int) = Out().apply { v.forEach { u32(it) } }.bytes()
        // 0x75: duration 1000 ms, 50 packets, 2250 bytes, 2 lost, 1 dropped, 3 late, mean jitter 36 (36/8 = 4.5 ms), max jitter 80, max delta 160, avg size 45.
        val stat75 = words(1_000, 50, 2_250, 2, 1, 3, 36, 80, 160, 45)
        // 0x83 3 with jitter = 0 falls back to 0x75's 4.5 ms.
        val rtpZeroJitter = words(1_000, 50, 50 * 45, 0, 0x42c2a136, 45, 100, 0, 16_000, 448, 0, 45)
        val combined = (SdmDecode.reading(raw(0x17, SdmRaw.key(0x83, 3) to item(rtpZeroJitter), SdmRaw.key(0x02, 0x75) to item(stat75)), sdm) as Reading.Cells)
            .snapshot.sims.single().diag!!.rtpDown!!
        assertEquals(4.5, combined.jitterMs, 1e-9)
        assertEquals(1L, combined.modemDropped)
        assertEquals(3L, combined.modemLate)

        // 0x83 3 with non-zero RFC 3550 jitter (3.2 ms) keeps its own jitter.
        val rtpWithJitter = words(1_000, 50, 50 * 45, 0, 0x42c2a136, 45, 100, 3_200, 16_000, 448, 0, 45)
        val kept = (SdmDecode.reading(raw(0x17, SdmRaw.key(0x83, 3) to item(rtpWithJitter), SdmRaw.key(0x02, 0x75) to item(stat75)), sdm) as Reading.Cells)
            .snapshot.sims.single().diag!!.rtpDown!!
        assertEquals(3.2, kept.jitterMs, 1e-9)

        // 0x75 alone (without 0x71 / 0x83 3) still reports received RTP stats, including on NR SA (VoNR).
        val bestSa = Out().u32(31).u32(78).u32(630000).u32(1).u32(101).u32(-8500).u32(-1000).u32(2000).u32(-6200).u8(3).bytes()
        val vonr = (SdmDecode.reading(raw(0x21, SdmRaw.key(0x81, 31) to item(bestSa), SdmRaw.key(0x02, 0x75) to item(stat75)), sdm) as Reading.Cells)
            .snapshot.sims.single().diag!!.rtpDown!!
        assertEquals(50, vonr.packets)
        assertEquals(4.5, vonr.jitterMs, 1e-9)
        assertEquals(1L, vonr.modemDropped)
        assertEquals(3L, vonr.modemLate)
        assertEquals(45, vonr.payloadBytes)

        // Trimmed 0x75 (only duration and packets non-zero) still decodes; zero packets returns null.
        assertEquals(50, SdmDecode.rtpFromModemStats(SdmDecode.Bytes(words(1_000, 50)))!!.packets)
        assertNull(SdmDecode.rtpFromModemStats(SdmDecode.Bytes(words(1_000, 0))))
    }

    /** 2G GSM dedicated channel from EDGE 0x05 + 0x0B (guarded by channel type 1..5 so packet mode stays clean). */
    @Test
    fun gsmDedicatedChannelAndGuard() {
        // EDGE 0x05 (38 bytes): ARFCN 74, BSIC 20, RxLev 35, PLMN 262-01, LAC 0x1234, CID 0x5678,
        // DTX=1 (@18), mode=7 -> AMR Speech V3 0x41 (@25), chType=1 -> TCH/F (@26), cipher=1 (@27), txPower=29 dBm (@28), TA=7 (@29), C1=24, C2=24.
        val scellVoice = Out().u16(74).u8(20).u8(35).u8(0).u8(0).u8(0).u8(0x62).u8(0xF2).u8(0x10)
            .u8(0x12).u8(0x34).u8(1).u8(0x56).u8(0x78).u8(1).u8(1).u8(0)
            .u8(1) // DTX = 1
            .u8(0).u8(0).u8(0)
            .u8(0).u8(0).u8(0) // chDesc
            .u8(7) // mode enum 7 -> 0x41 (Speech V3 AMR)
            .u8(1) // chType 1 -> TCH/F (0)
            .u8(1) // cipher On (algorithm unspecified -> cipher stays null)
            .u8(29) // Tx power direct dBm
            .u8(7) // TA = 7
            .u8(24).u8(24).u16(0).u16(0).u16(0).bytes()
        // EDGE 0x0B: RxLevFull=40 (@6), RxQualFull=2 (@8), RxLevSub=42 (@10), RxQualSub=1 (@12), TxLev=28 dBm (@14).
        val meas = Out().u16(0).u16(0).u16(0).u16(40).u16(2).u16(42).u16(1).u16(28).bytes()
        val voice = (SdmDecode.reading(
            raw(0x10, SdmRaw.key(0x03, 0x05) to item(scellVoice), SdmRaw.key(0x03, 0x0B) to item(meas)),
            sdm,
        ) as Reading.Cells).snapshot.sims.single().diag!!.gsm!!
        val ded = voice.dedicated!!
        assertEquals(0, ded.type)
        assertEquals(0x41, ded.mode)
        assertEquals(true, ded.dtx)
        assertNull(ded.cipher)
        assertNull(ded.txLevel)
        assertEquals(7, ded.timingAdvance)
        assertEquals(40, ded.rxLevFull)
        assertEquals(42, ded.rxLevSub)
        assertEquals(2, ded.rxQualFull)
        assertEquals(1, ded.rxQualSub)
        assertEquals(28, voice.txDbm)
        assertEquals(7, voice.timingAdvance)

        // With chType = 0 (idle / GPRS packet mode), dedicated and timingAdvance must stay null even if byte 29 != 0.
        val scellIdle = scellVoice.copyOf().also { it[26] = 0 }
        val idle = (SdmDecode.reading(
            raw(0x13, SdmRaw.key(0x03, 0x05) to item(scellIdle), SdmRaw.key(0x03, 0x0B) to item(meas)),
            sdm,
        ) as Reading.Cells).snapshot.sims.single().diag!!.gsm!!
        assertNull(idle.dedicated)
        assertNull(idle.timingAdvance)
        assertNull(idle.txDbm)
    }

    @Test
    fun secgapWcdmaSirFallbackTpcUpAndGprsBep() {
        fun hex(text: String) = ByteArray(text.length / 2) { text.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        fun key(group: Int, cmd: Int) = SdmRaw.key(group, cmd)
        val connected = key(0x01, 0x00) to item(hex("12040100c5ee7dc0cc4d390000000000ffffffffffffff"))
        val idle = key(0x01, 0x00) to item(hex("12020100c5ee7dc0cc4d390000000000ffffffffffffff"))
        val network = key(0x04, 0x22) to item(hex("8e25442955026f"))
        val rf = key(0x04, 0x10) to item(hex("4429b7010624104c"))
        fun wcdma(vararg extra: Pair<Int, SdmItem>) =
            (SdmDecode.reading(SdmRaw(1_000L, 900, listOf(SdmSimRaw(0, 1, "Test", true, mapOf(*extra)))), SdmState()) as Reading.Cells)
                .snapshot.sims.single().diag?.wcdma

        // WCDMA 0x04:0x00 fallback SIR (positive and negative), overridden by 0x04:0x14, null when 0 or disconnected.
        assertEquals(5.1, wcdma(connected, network, rf, key(0x04, 0x00) to item(hex("a30100003401000033003000")))!!.sir!!, 1e-9)
        assertEquals(-0.2, wcdma(connected, network, rf, key(0x04, 0x00) to item(hex("17010000ed000000feff1800")))!!.sir!!, 1e-9)
        assertNull(wcdma(connected, network, rf, key(0x04, 0x00) to item(hex("a30100003401000000003000")))?.sir)
        assertEquals(5.3, wcdma(connected, network, rf, key(0x04, 0x00) to item(hex("a30100003401000033003000")), key(0x04, 0x14) to item(hex("350031000000")))!!.sir!!, 1e-9)
        assertNull(wcdma(idle, network, rf, key(0x04, 0x00) to item(hex("a30100003401000033003000")))?.sir)
        assertEquals(5.1, wcdma(connected, network, rf, key(0x04, 0x00) to item(hex("a30100003401000033")))!!.sir!!, 1e-9)

        // WCDMA 0x04:0x13 per-second helper sum 0x83 15 (span, records, ul_bits, dl_cmds), quiet flush, and legacy single-frame fallback.
        val tpcSum = Out().u32(1_000).u32(3).u32(19).u32(30).bytes()
        val perSec = wcdma(connected, network, rf, key(0x83, 15) to item(tpcSum), key(0x04, 0x13) to item(hex("ff7f01000000010075777737")))!!
        assertEquals(19 * 100.0 / (3 * 16), perSec.tpcUp!!, 1e-9)
        assertEquals(30 * 100.0 / (3 * 16), perSec.tpcDown!!, 1e-9)
        // Quiet 0x83 15 (records == 0, keep_item-trimmed to 2 bytes of span) clears to null without falling back to stale 0x13.
        val quietSum = Out().u16(1_000).bytes()
        val cleared = wcdma(connected, network, rf, key(0x83, 15) to item(quietSum), key(0x04, 0x13) to item(hex("ff7f01000000010075777737")))
        assertNull(cleared?.tpcUp)
        assertNull(cleared?.tpcDown)
        // Legacy single-frame 0x04:0x13 fallback (no 0x83 15), including trimmed <9-byte DL=0 record -> 0.0%.
        val singleHi = wcdma(connected, network, rf, key(0x04, 0x13) to item(hex("ff7f01000000010075777737")))!!
        assertEquals(93.75, singleHi.tpcUp!!, 1e-9)
        assertEquals(93.75, singleHi.tpcDown!!, 1e-9)
        val singleDl0 = wcdma(connected, network, rf, key(0x04, 0x13) to item(hex("10080100000001")))!!
        assertEquals(12.5, singleDl0.tpcUp!!, 1e-9)
        assertEquals(0.0, singleDl0.tpcDown!!, 1e-9)
        val singleZero = wcdma(connected, network, rf, key(0x04, 0x13) to item(hex("00")))!!
        assertEquals(0.0, singleZero.tpcUp!!, 1e-9)
        assertEquals(0.0, singleZero.tpcDown!!, 1e-9)

        // GSM 0x03:0x03 GMSK / 8PSK Mean & CV BEP (egprsCValue stays null on Shannon — no consumer reads it).
        fun gprsOf(qualityHex: String) = (SdmDecode.reading(
            SdmRaw(
                1_000L, 703,
                listOf(
                    SdmSimRaw(
                        0, 1, "Test", true,
                        mapOf(
                            key(0x01, 0x00) to item(hex("13040040cc9c380027ee350000000000ffffffffffffff")),
                            key(0x03, 0x05) to item(hex("4a00111c00060062f210372701ccad0001000100000000000000000021001818ffffffffd601")),
                            key(0x03, 0x0A) to item(hex("040000000c0c")),
                            key(0x03, 0x03) to item(hex(qualityHex)),
                        ),
                    ),
                ),
            ),
            SdmState(),
        ) as Reading.Cells).snapshot.sims.single().diag!!.gprs!!

        val gmsk = gprsOf("360000001f00000007000000ffffffffffffffff")
        assertNull(gmsk.egprsCValue)
        assertEquals(31, gmsk.gmskMeanBep)
        assertEquals(7, gmsk.gmskCvBep)
        assertNull(gmsk.psk8MeanBep)
        assertNull(gmsk.psk8CvBep)

        val psk = gprsOf("33000000ffffffffffffffff1f00000007000000")
        assertNull(psk.egprsCValue)
        assertNull(psk.gmskMeanBep)
        assertNull(psk.gmskCvBep)
        assertEquals(31, psk.psk8MeanBep)
        assertEquals(7, psk.psk8CvBep)

        // Real keep_item-trimmed 13-byte record (8PSK Mean BEP = 24, CV BEP = 0 trimmed off).
        val trimmedPsk = gprsOf("22000000ffffffffffffffff18")
        assertNull(trimmedPsk.egprsCValue)
        assertNull(trimmedPsk.gmskMeanBep)
        assertNull(trimmedPsk.gmskCvBep)
        assertEquals(24, trimmedPsk.psk8MeanBep)
        assertEquals(0, trimmedPsk.psk8CvBep)

        // LTE 0x02:0x51 RRC Status Variable (1-byte and 2-byte real payloads, item and legacy signalling fallback).
        assertEquals("Idle", SdmDecode.lteRrcState(SdmDecode.Bytes(hex("00"))))
        assertEquals("Connecting", SdmDecode.lteRrcState(SdmDecode.Bytes(hex("01"))))
        assertEquals("Connected", SdmDecode.lteRrcState(SdmDecode.Bytes(hex("02"))))
        assertEquals("Idle Not Camped", SdmDecode.lteRrcState(SdmDecode.Bytes(hex("0001"))))
        assertEquals("Idle Camped", SdmDecode.lteRrcState(SdmDecode.Bytes(hex("0002"))))
        assertEquals("Connecting", SdmDecode.lteRrcState(SdmDecode.Bytes(hex("0103"))))
        assertEquals("Connected", SdmDecode.lteRrcState(SdmDecode.Bytes(hex("0204"))))
        assertEquals("Suspended", SdmDecode.lteRrcState(SdmDecode.Bytes(hex("0005"))))
        val viaItem = (SdmDecode.reading(raw(0x17, key(0x02, 0x51) to item(hex("0204"))), SdmState()) as Reading.Cells)
            .snapshot.sims.single().diag!!
        assertEquals("Connected", viaItem.lteRrcState)
        val msgState = SdmState()
        assertNull(SdmDecode.log(com.efira.app.modem.qc.QcLogRaw(1L, 1_000L, 1, SdmRaw.signalCode(0x02, 0x51), hex("0002")), msgState))
        val viaMsg = (SdmDecode.reading(raw(0x17), msgState) as Reading.Cells).snapshot.sims.single().diag!!
        assertEquals("Idle Camped", viaMsg.lteRrcState)
    }
}
