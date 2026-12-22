package com.efira.app.modem.sec

import com.efira.app.modem.CellRole
import com.efira.app.modem.NetworkMode
import com.efira.app.modem.Rat
import com.efira.app.modem.Reading
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

/**
 * A Shannon modem with an interface older than the Pixel 9's 9.00: an Exynos 2200 (Shannon 5133, ICD
 * 7.00) on Vodafone.de. NR metrics are from its own logs (levels and channels, no identities), LTE items synthetic as
 * in [SdmDecodeTest]. Each case is also read with the Pixel's version: nothing of the older reading may reach a 9.00
 * modem.
 */
class SdmOlderInterfaceTest {
    /** What the Shannon decoder keeps between readings and packets: each test its own. */
    private val sdm = SdmState()

    private class Out {
        val stream = ByteArrayOutputStream()
        fun u8(v: Int) = apply { stream.write(v and 0xFF) }
        fun u16(v: Int) = apply { u8(v); u8(v shr 8) }
        fun u32(v: Int) = apply { u16(v); u16(v shr 16) }
        fun bytes() = stream.toByteArray()
    }

    private fun hex(text: String) = ByteArray(text.length / 2) { text.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    private fun item(bytes: ByteArray, age: Int = 100) = SdmItem(age, bytes)
    private fun metric(number: Int) = SdmRaw.key(0x81, number)

    /** LTE PHY cell info: EARFCN 1300, PCI 99, then a neighbour of each type on its own channel. */
    private fun cellInfo(vararg types: Int): ByteArray {
        val o = Out().u32(26202).u32(0).u32(1300).u16(99).u16(0).u16(-7050).u16(0).u32(9825).u32(600).u8(types.size)
        for ((index, type) in types.withIndex()) o.u8(type).u32(6400 + index).u16(176 + index).u16(0).u16(7600).u32(11000).u32(1700).u16(0)
        return o.bytes()
    }

    /** LTE CA info: the PCell on 1300 / 99 (20 MHz, band 3) and one activated SCell on 6200 / 55 (10 MHz, band 20). */
    private fun caInfo(): ByteArray {
        val o = Out().u8(0).u8(1).u32(1200).u32(300)
        o.u16(99).u32(1300).u8(5).u8(3).u32(19300).u8(5).u8(3).u8(4).u16(-98).u16(-6).u16(-70).u16(18).u8(2).u8(11).u32(1000).u32(300)
        o.u8(1).u8(1).u16(55).u32(6200).u8(3).u8(20).u32(0).u8(0).u8(0).u8(0).u16(-104).u16(-10).u16(-78).u16(6).u8(2).u8(7).u32(200).u32(0).u8(0)
        return o.bytes()
    }

    // The phone's own NR metrics beside LTE during a speed test: the PSCell n3 (SSB 372750, PCI 342) …
    private val best = hex(
        "1f000000030000000eb00500000000005601000012d8ffffbafaffff51010000c0e3ffff0212d8ffff2fd9ffff73d6ffff5bd8ffffb5d6ffffd9faffff8ffaffff6ef8ffff" +
            "73f8ffff35010000fa0100008d000000eb000000bfe3ffff7ae0ffffe9e2ffff3be1ffff",
    )
    // … an SCell n78 (SSB 628800, PCI 83) of index 8 in 35 …
    private val scell = hex("230000000100000008004098090001000000530000004e00000001003fd0ffff99f9ffff34feffff20ddffff50b0ffff50b0ffff50b0ffff50b0ffff")
    // … the primary cell's configuration numbered 43: 20 / 20 MHz, 15 kHz, 354020 up, 373020 down …
    private val config = hex("2b0000001400000014000000010000000f00000003000000e46605001cb10500020000000a000000c8")
    // … and 13: 3138 kbps up, 227485 down, the primary cell's 3138 and 40008, the SCell's 187477 down at 148 + 4 × 8.
    private val mac = hex("0d000000420c00009d780300420c0000489c0000" + "00".repeat(160) + "55dc02")
    private val macBefore = hex("0d000000a00000009b040000a0000000ad030000" + "00".repeat(160) + "ed")

    private fun raw(icd: Int, rat: Int, items: Map<Int, SdmItem>) = SdmRaw(
        at = 1_000L, icd = icd,
        sims = listOf(
            SdmSimRaw(
                slot = 0, subscriptionId = 1, carrier = "Test", known = true,
                items = mapOf(SdmRaw.key(0x01, 0x00) to item(Out().u8(rat).u8(4).u8(5).u32(0).u32(0).bytes())) + items,
            ),
        ),
    )

    private fun sim(raw: SdmRaw) = (SdmDecode.reading(raw, sdm) as Reading.Cells).snapshot.sims.single()

    private fun besideLte(icd: Int) = raw(
        icd, 0x20,
        mapOf(
            SdmRaw.key(0x02, 0x02) to item(cellInfo()),
            SdmRaw.key(0x02, 0x19) to item(caInfo()),
            metric(31) to item(best, age = 4), metric(35) to item(scell, age = 4), metric(43) to item(config, age = 5),
            metric(13) to item(mac, age = 855), SdmRaw.key(0x91, 13) to item(macBefore, age = 1855),
        ),
    )

    @Test
    fun nrBesideLte() {
        val sim = sim(besideLte(icd = 700))
        assertEquals(NetworkMode.NR_NSA, sim.mode)
        val nr = sim.cells.filter { it.rat == Rat.NR }
        assertEquals(listOf(CellRole.SECONDARY, CellRole.SECONDARY), nr.map { it.role })
        // The PSCell: the cell measured on the carrier the modem says is set up, with that carrier's width.
        assertEquals(342, nr[0].pci)
        assertEquals(372750, nr[0].arfcn)
        assertEquals(3, nr[0].band)
        assertEquals(20_000, nr[0].bandwidthKhz)
        assertEquals(-102.22, nr[0].rsrp!!, 1e-6)
        // Its SCell, as 35 lists it.
        assertEquals(83, nr[1].pci)
        assertEquals(628800, nr[1].arfcn)
        assertEquals(78, nr[1].band)

        val carriers = sim.diag!!.nr
        assertEquals(2, carriers.size)
        assertEquals(true, carriers[0].pcell)
        assertEquals(20, carriers[0].bandwidthMhz)
        assertEquals(15, carriers[0].scsKhz)
        assertEquals(373020L, carriers[0].dlArfcn)
        assertEquals(354020L, carriers[0].ulArfcn)
        // Each cell's own rate down, the two adding up to the group's.
        assertEquals(40.008, carriers[0].mbps, 1e-6)
        assertEquals(187.477, carriers[1].mbps, 1e-6)
        assertEquals(227.485, sim.diag!!.nrLayers!!.macDown, 1e-6)
        assertEquals(3.138, carriers[0].ulMbps!!, 1e-6)
    }

    /** The group is up only while its MAC counts: a cell measured alone (a carrier set up earlier) is a neighbour. */
    @Test
    fun noGroupWithoutItsMac() {
        val items = besideLte(icd = 700).sims.single().items - metric(13) - SdmRaw.key(0x91, 13)
        val sim = sim(raw(700, 0x17, items))
        assertEquals(NetworkMode.LTE_CA, sim.mode)
        assertEquals(listOf(CellRole.NEIGHBOUR), sim.cells.filter { it.rat == Rat.NR }.map { it.role })
    }

    /** A 9.00 modem reads its 43 as the cell list and its 13 by the cell marker bytes. */
    @Test
    fun aPixelsVersionReadsAsBefore() {
        val sim = sim(besideLte(icd = 900))
        assertEquals(NetworkMode.LTE_CA, sim.mode)
        assertTrue(sim.diag!!.nr.isEmpty())
        assertFalse(SdmDecode.macCellsApart(900, SdmDecode.Bytes(mac)))
        assertFalse(SdmDecode.primaryConfigAt43(900, SdmDecode.Bytes(config)))
        // An unknown version (the modem hasn't answered yet) reads as the newest.
        assertFalse(SdmDecode.macCellsApart(0, SdmDecode.Bytes(mac)))
        assertFalse(SdmDecode.primaryConfigAt43(0, SdmDecode.Bytes(config)))
    }

    @Test
    fun standalone() {
        // In SA: the same n3 cell as PCell, the n78 cell its SCell of index 1; little traffic.
        val measured = hex(
            "1f000000030000000eb00500000000005601000042d6ffffbefaffff09010000e6e1ffff0242d6ffffebd5ffff21d5ffff0dd4ffffbbd7ffff69fbffff5bf8ffffd2faffff" +
                "08fbffff49020000bcfdffffbc000000e7000000cddfffff3be1ffff75deffffe6e1ffff",
        )
        val second = hex("230000000100000001004098090001000000530000004e000000000035d0fffff7f7ffffaffcffff4adeffff50b0ffff50b0ffff50b0ffff50b0ffff")
        val items = mapOf(
            metric(31) to item(measured, age = 5), metric(35) to item(second, age = 5), metric(43) to item(config, age = 355),
            metric(13) to item(hex("0d000000860000004a000000860000004a"), age = 355),
        )
        val sim = sim(raw(700, 0x21, items))
        assertEquals(NetworkMode.NR_SA, sim.mode)
        val primary = sim.cells.single { it.role == CellRole.PRIMARY }
        assertEquals(342, primary.pci)
        assertEquals(20_000, primary.bandwidthKhz)
        val secondary = sim.cells.single { it.role == CellRole.SECONDARY }
        assertEquals(83, secondary.pci)
        assertEquals(78, secondary.band)
        assertEquals(listOf(20, null), sim.diag!!.nr.map { it.bandwidthMhz })
        assertEquals(15, sim.diag!!.nr[0].scsKhz)

        // The SCell released: 35 lists none, so there is none.
        val alone = sim(raw(700, 0x21, items + (metric(35) to item(hex("23"), age = 5))))
        assertEquals(1, alone.diag!!.nr.size)
        assertNull(alone.cells.firstOrNull { it.role == CellRole.SECONDARY })
    }

    // ── Helper v33 and later: the older interface's metrics and slot records ──
    // The phone's raw stream through the helper (modemd/test/older_slot_test.c), one second of an SA speed test on n3
    // with an SCell n78; the cell identity in the list is synthetic.

    private fun metric2(number: Int) = SdmRaw.key(0x82, number)
    private fun summed(number: Int) = SdmRaw.key(0x83, number)

    private val measuredSa = hex(
        "1f000000030000000eb00500000000005601000042d6ffffbefaffff09010000e6e1ffff0242d6ffffebd5ffff21d5ffff0dd4ffffbbd7ffff69fbffff5bf8ffffd2faffff" +
            "08fbffff49020000bcfdffffbc000000e7000000cddfffff3be1ffff75deffffe6e1ffff",
    )
    private val scellSa = hex("230000000100000001004098090001000000530000004e000000000035d0fffff7f7ffffaffcffff4adeffff50b0ffff50b0ffff50b0ffff50b0ffff")

    /** 0xF1 42, the serving cells: n3 / 342 of 262-02 (NCI 0x12345678, TAC 4660), then n78 / 83 with no NCI. */
    private val cells = hex(
        "2a00000002000000" + "560100000eb00500030002060200020f7856341200000000001234" + "53000000409809004e0002060200020fffffffffffffffff001234",
    )
    /** 0xF2 173, the SCell's configuration: n78, PCI 83, 80 MHz, 30 kHz, 630000. */
    private val scellConfig = hex("ad00000001000000000000004e000000530000005000000000000000010000001e0000000300000000000000f09c09")
    /** 13 of that second: 2740 kbps up, 483726 down; primary cell 2740 and 40328; SCell index 1 443398 down at 152. */
    private val macSa = hex("0d000000b40a00008e610700b40a0000889d0000" + "00".repeat(132) + "06c406")
    /** The helper's sums: downlink total and per carrier, uplink, channel power (marked as from the older layout). */
    private val downSum = hex("e9030000ed0800006ca505006dcc00001800000062000000d80200009b05000000000000ee080000dc110000aa010000c0380700f702")
    private val downByCarrier = hex(
        "e9030000f7020000a4f200004c38000018000000620000007d0200000000000000000000f8020000f0050000f7000000bca2000000000000" +
            "f6050000c8b204002194000000000000000000005b0000009b05000000000000f6050000ec0b0000b3000000049606",
    )
    private val power = hex("e903000009000000ae000000140000000900000009000000010000000000000000000000000000000000000001")

    private fun standaloneItems(list: ByteArray = cells, powerItem: ByteArray = power) = mapOf(
        metric(31) to item(measuredSa, age = 5), metric(35) to item(scellSa, age = 5), metric(43) to item(config, age = 2001),
        metric(42) to item(list, age = 2001), metric2(173) to item(scellConfig, age = 2001), metric2(47) to item(hex("2f00000004"), age = 2001),
        metric(13) to item(macSa, age = 5), summed(1) to item(downSum, age = 0), summed(8) to item(downByCarrier, age = 0), summed(6) to item(powerItem, age = 0),
    )

    @Test
    fun standaloneWithTheOlderInterfacesOwnItems() {
        val sim = sim(raw(700, 0x21, standaloneItems()))
        assertEquals(NetworkMode.NR_SA, sim.mode)
        // The primary cell: the list's first cell, as long as it is the cell measured.
        val primary = sim.cells.single { it.role == CellRole.PRIMARY }
        assertEquals("262", primary.mcc)
        assertEquals("02", primary.mnc)
        assertEquals(4660, primary.tac)
        assertEquals(0x12345678L, primary.cellId)
        // The SCell with its own width.
        val secondary = sim.cells.single { it.role == CellRole.SECONDARY }
        assertEquals(83, secondary.pci)
        assertEquals(80_000, secondary.bandwidthKhz)

        val diag = sim.diag!!
        assertEquals("CONNECTED", diag.nrRrcState)
        val (pcell, scell) = diag.nr
        assertEquals(30, scell.scsKhz)
        assertEquals(630000L, scell.dlArfcn)
        // What the scheduler gave each carrier: 759 assignments of 81.8 RB on n3, 1526 of 201.8 on n78.
        assertEquals(81.8, pcell.rbs!!, 0.05)
        assertEquals(201.8, scell.rbs!!, 0.05)
        assertEquals(41.6, pcell.dlPhyMbps!!, 0.1)
        assertEquals(431.2, scell.dlPhyMbps!!, 0.1)
        assertEquals(32.5, pcell.bler!!, 0.1)
        assertEquals(11.7, scell.bler!!, 0.1)
        assertEquals("256QAM", scell.modulation)
        // And the modem's own count of each cell: 40.3 and 443.4 Mbit/s.
        assertEquals(40.328, pcell.mbps, 1e-6)
        assertEquals(443.398, scell.mbps, 1e-6)
        assertEquals(1.0, pcell.ulPucch!!, 1e-6)
    }

    /** A helper before v33 took the older slot records for a Pixel's: its sums stay unread. */
    @Test
    fun aHelperBeforeLeavesTheSumsAlone() {
        val unmarked = power.copyOf(40)
        val sim = sim(raw(700, 0x21, standaloneItems(powerItem = unmarked)))
        assertEquals(NetworkMode.NR_SA, sim.mode)
        assertNull(sim.diag!!.nr[0].rbs)
        assertNull(sim.diag!!.nr[0].ulPucch)
    }

    /** Right after a primary cell change the list names the new cell with the old one's band and identity: ignored. */
    @Test
    fun aListOfTheCellBeforeIsNotTaken() {
        val stale = hex("2a00000001000000" + "560100000eb005001c0002060200020f7856341200000000001234")
        val sim = sim(raw(700, 0x21, standaloneItems(list = stale)))
        val primary = sim.cells.single { it.role == CellRole.PRIMARY }
        assertNull(primary.cellId)
        assertEquals(3, primary.band)
        // The SCell then comes from 35, as without a list.
        assertEquals(83, sim.cells.single { it.role == CellRole.SECONDARY }.pci)
    }

    /** Beside LTE the list isn't used: it can say "no cells" while a group that replaced another is up. */
    @Test
    fun noCellsInTheListBesideLteIsNotTheGroupGone() {
        val none = hex("2a00000000000000")
        val items = besideLte(icd = 700).sims.single().items + (metric(42) to item(none, age = 3004))
        assertEquals(NetworkMode.NR_NSA, sim(raw(700, 0x20, items)).mode)
    }

    @Test
    fun olderScellConfiguration() {
        // n3 with the PCI's low byte alone: 86 of 342.
        val n3 = SdmDecode.olderScellConfigs(SdmDecode.Bytes(hex("ad000000010000000000000003000000560000001400000000000000010000000f00000003000000000000001cb105")), lowPci = true).single()
        assertTrue(n3.fits(8, 342))
        assertFalse(n3.fits(8, 343))
        assertEquals(20, n3.config.downMhz)
        assertEquals(15, n3.config.scsKhz)
        assertEquals(373020, n3.config.downArfcn)
        // None listed.
        assertTrue(SdmDecode.olderScellConfigs(SdmDecode.Bytes(hex("ad00000000000000")), lowPci = true).isEmpty())
        // A Pixel's configuration goes by the index and the whole PCI.
        val pixel = SdmDecode.ScellConfig(17, 342, n3.config)
        assertTrue(pixel.fits(17, 342))
        assertTrue(pixel.fits(null, 342))
        assertFalse(pixel.fits(18, 342))
        assertFalse(pixel.fits(17, 86))
    }

    /**
     * 7.03's 0xF2 183 has the same layout with whole PCIs: n71 at 15 MHz, then n41 at 100 and 40 MHz on one PCI, told
     * apart by the carrier their SSB is in.
     */
    @Test
    fun scellConfigurationsOf703() {
        val record = "b70000000300000000000000" +
            "470000002b0300000f00000000000000010000000f0000000300000000000000b4ef0100" +
            "29000000530200006400000000000000010000001e0000000300000000000000800e0800" +
            "29000000530200002800000000000000010000001e000000030000000000000008d80700"
        val list = SdmDecode.olderScellConfigs(SdmDecode.Bytes(hex(record)), lowPci = false)
        assertEquals(listOf(811, 595, 595), list.map { it.pci })
        assertEquals(listOf(15, 100, 40), list.map { it.config.downMhz })
        assertEquals(listOf(15, 30, 30), list.map { it.config.scsKhz })
        assertEquals(listOf(126900, 528000, 514056), list.map { it.config.downArfcn })
        assertTrue(list[0].fits(null, 811))
        assertFalse(list[0].fits(null, 811 and 0xFF))
        fun width(ssb: Int, pci: Int) = SdmDecode.NrCarrier(ssb, pci, null, null, null, null, null, null, emptyList(), emptyList(), index = 2)
            .asScell(list).config?.downMhz
        assertEquals(15, width(126270, 811))
        assertEquals(100, width(520110, 595))
        assertEquals(40, width(512190, 595))
        assertNull(width(396970, 121))
        // A record cut short gives the cells it holds.
        assertEquals(1, SdmDecode.olderScellConfigs(SdmDecode.Bytes(hex(record.take(2 * (12 + 36)))), lowPci = false).size)
    }

    @Test
    fun neighbourTypesByVersion() {
        fun rats(icd: Int) = sim(raw(icd, 0x17, mapOf(SdmRaw.key(0x02, 0x02) to item(cellInfo(0, 1, 2, 3, 6)), SdmRaw.key(0x02, 0x19) to item(caInfo()))))
            .cells.filter { it.role == CellRole.NEIGHBOUR }.map { it.rat }
        // Before 7.3 (the Exynos 2200's 7.00): 0 and 2 LTE, 1 WCDMA, 3 GSM.
        assertEquals(listOf(Rat.LTE, Rat.WCDMA, Rat.LTE, Rat.GSM, Rat.NR), rats(700))
        // 7.3 to 9.0: 0 GSM, 1 WCDMA, 2 LTE.
        assertEquals(listOf(Rat.GSM, Rat.WCDMA, Rat.LTE, Rat.NR), rats(703))
        assertEquals(listOf(Rat.GSM, Rat.WCDMA, Rat.LTE, Rat.NR), rats(800))
        // From 9.0 on (a Pixel 9): 0 LTE, 6 NR.
        assertEquals(listOf(Rat.LTE, Rat.NR), rats(900))
    }

    @Test
    fun toldByTheBytesToo() {
        // A 13 in the newer layout (a cell marked as set up, its rates after the mark) reads as is, whatever the
        // version.
        val newer = Out().u32(13).u32(100).u32(5000).u32(100).u32(2000)
        repeat(9) { newer.u8(0) }
        newer.u8(1).u32(0).u32(3000)
        assertFalse(SdmDecode.macCellsApart(700, SdmDecode.Bytes(newer.bytes())))
        assertTrue(SdmDecode.macCellsApart(700, SdmDecode.Bytes(mac)))
        // No cell with a rate: nothing to tell apart or convert.
        assertFalse(SdmDecode.macCellsApart(700, SdmDecode.Bytes(hex("0d000000860000004a000000860000004a"))))

        val flagged = SdmDecode.Bytes(SdmDecode.macAsFlagged(SdmDecode.Bytes(mac)))
        val cells = SdmDecode.macScells(flagged, nsa = true, primaryListed = false)
        assertEquals(listOf(8), cells.map { it.index })
        assertEquals(187.477, cells.single().downMbps, 1e-6)
        assertEquals(0.0, cells.single().upMbps, 1e-6)
        assertEquals(40008, flagged.u32(16))

        // A list of serving cells under 43 (one cell: PCI 342 on 372750, band 3, no PLMN) is no configuration.
        val list = Out().u32(43).u32(1).u32(342).u32(372750).u16(3)
        repeat(6) { list.u8(0x0F) }
        repeat(11) { list.u8(0xFF) }
        assertFalse(SdmDecode.primaryConfigAt43(700, SdmDecode.Bytes(list.bytes())))
        assertTrue(SdmDecode.primaryConfigAt43(700, SdmDecode.Bytes(config)))
    }

    // ── Interface 6.22 (Exynos 5123 / Pixel 6a): NR serving list 0xF2 126, config 0xF2 141, RRC state 0xF2 123,
    //    totals-only 12-byte MAC 0xF1 13, 40-byte F1 6 without layers. Real frames from an EN-DC n1 / n41 drive. ──

    private val best622 = hex(
        "1f000000010000004c76060000000000540200001cd9ffffaefaffff4400000052e4ffff031cd9ffffe8d5ffff27daffff50b0ffff50b0ffff" +
            "69faffffeafaffff50b0ffff50b0ffffafffffffb300000050b0ffff50b0ffff94e0ffff52e4ffff",
    )
    private val serving622 = hex("7e00000001000000540200004c7606000100ffffffffffffffffffffffffffffffffff")
    private val released622 = hex("7e00000001000000ffffffffffffffffffffffffffffffffffffffffffffffffffffff")
    private val config622 = hex("8d0000000f0000000f000000010000000f00000003000000dce105004c760600")
    // 12-byte totals-only MAC (up 4756 kbps, down 289054 kbps) and previous report 2 s earlier (skipped-second check).
    private val mac622 = hex("0d000000941200001e690400")
    private val mac622Before = hex("0d000000de04000004f00000")

    @Test
    fun nrBesideLteOn622() {
        // Summed downlink (item 12) with 0 in the layers word (40-byte F1 6 carries no layers) + rank 4, CQI 12,
        // power item (layout 3, PUSCH 18, PUCCH -1, SRS 21), CSI-RS SINR (2 chains, 2 samples summing to 8 dB).
        val ccDown = Out().u32(1_000).u32(1).u32(0)
            .u32(422).u32(51526).u32(9537).u32(8).u32(4).u32(30).u32(380).u32(0)
            .u32(422).u32(0).u32(37).u32(36810).u32(4).u32(12).bytes()
        val power622 = Out().u32(1_000)
            .u32(1).u32(18).u32(18).u32(1).u32(-1).u32(-1).u32(1).u32(21).u32(21)
            .u32(4).u32(3).u32(12).bytes()
        val csi622 = Out().u32(1_000).u32(0).u32(0).u32(2).u32(8).u32(0).u32(0).u32(0).u32(0).u32(1).bytes()
        val base = mapOf(
            SdmRaw.key(0x02, 0x02) to item(cellInfo()),
            SdmRaw.key(0x02, 0x19) to item(caInfo()),
            metric(31) to item(best622, age = 50),
            metric2(126) to item(serving622, age = 500),
            metric2(141) to item(config622, age = 500),
            metric(13) to item(mac622, age = 200),
            summed(12) to item(ccDown, age = 0),
            summed(6) to item(power622, age = 0),
            summed(9) to item(csi622, age = 0),
        )
        val sim = sim(raw(622, 0x20, base))
        assertEquals(NetworkMode.NR_NSA, sim.mode)
        val nr = sim.cells.single { it.rat == Rat.NR }
        assertEquals(CellRole.SECONDARY, nr.role)
        assertEquals(596, nr.pci)
        assertEquals(423500, nr.arfcn)
        assertEquals(1, nr.band)
        assertEquals(15_000, nr.bandwidthKhz)
        assertEquals(-99.56, nr.rsrp!!, 1e-6)

        val carrier = sim.diag!!.nr.single()
        assertEquals(true, carrier.pcell)
        assertEquals(15, carrier.bandwidthMhz)
        assertEquals(15, carrier.scsKhz)
        assertEquals(423500L, carrier.dlArfcn)
        assertEquals(385500L, carrier.ulArfcn)
        // Totals-only 12-byte F1 13 populates the single carrier's MAC rates.
        assertEquals(289.054, carrier.mbps, 1e-6)
        assertEquals(4.756, carrier.ulMbps!!, 1e-6)
        assertEquals(289.054, sim.diag!!.nrLayers!!.macDown, 1e-6)
        // 40-byte F1 6 has no layers field: layers stays null rather than 0.0.
        assertNull(carrier.layers)
        assertEquals(36.81, carrier.dlPhyMbps!!, 1e-6)
        assertEquals(4, carrier.ri)
        assertEquals(12, carrier.cqi)
        assertEquals(18.0, carrier.ulPower!!, 1e-6)
        assertEquals(-1.0, carrier.ulPucch!!, 1e-6)
        assertEquals(21.0, carrier.ulSrs!!, 1e-6)
        assertEquals(4.0, carrier.csiSinr!!, 1e-6)

        // Two-second gap since the previous 12-byte F1 13: nrCounted halves the total and the carrier still reads it.
        val skipped = sim(raw(622, 0x20, base + (SdmRaw.key(0x91, 13) to item(mac622Before, age = 2_200))))
        assertEquals(144.527, skipped.diag!!.nr.single().mbps, 1e-6)
        assertEquals(2.378, skipped.diag!!.nr.single().ulMbps!!, 1e-6)

        // Released SCG (PCI 0xFFFFFFFF in 0xF2 126): drops back to LTE_CA with NR measured as a neighbour.
        val released = sim(raw(622, 0x17, base + (metric2(126) to item(released622, age = 100))))
        assertEquals(NetworkMode.LTE_CA, released.mode)
        assertTrue(released.diag!!.nr.isEmpty())

        // On ICD 9.00, 0xF2 126 and 141 are ignored.
        val modern = sim(raw(900, 0x20, base))
        assertEquals(NetworkMode.LTE_CA, modern.mode)
        assertTrue(modern.diag!!.nr.isEmpty())
    }

    @Test
    fun standaloneOn622ReadsServingListConfigAndRrcState() {
        val saServing = hex("7e00000001000000540200004c760600010005010008090f7856341200000000001234")
        val items = mapOf(
            metric(31) to item(best622, age = 50),
            metric2(126) to item(saServing, age = 500),
            metric2(141) to item(config622, age = 500),
            metric2(123) to item(hex("7b00000004"), age = 500),
            metric(13) to item(mac622, age = 200),
        )
        val sim = sim(raw(622, 0x21, items))
        assertEquals(NetworkMode.NR_SA, sim.mode)
        val primary = sim.cells.single { it.role == CellRole.PRIMARY }
        assertEquals("510", primary.mcc)
        assertEquals("89", primary.mnc)
        assertEquals(4660, primary.tac)
        assertEquals(0x12345678L, primary.cellId)
        assertEquals(15_000, primary.bandwidthKhz)
        assertEquals("CONNECTED", sim.diag!!.nrRrcState)
        assertEquals(289.054, sim.diag!!.nr.single().mbps, 1e-6)
        assertEquals(1, sim.diag!!.nr.single().bwp)
    }

    /**
     * Interface 7.02 (Exynos 5300 launch firmware): 0xF1 35 uses 52-byte records (no per-antenna arrays),
     * SCS enum 4 = 120 kHz (FR2 mmWave), 0xF2 176 holds SCell configs (low-byte PCI, active BWP), and 0xF2 47 holds
     * NR RRC state (5 bytes). Real captured mmWave n261 records.
     */
    @Test
    fun interface702Mmwave52ByteScellsAndRrcState() {
        val scells35 = hex(
            "2300000003000000" +
                "09001ba21f00040000004600000005010000000050b0ffff50b0ffff50b0ffff50b0ffff50b0ffff50b0ffff50b0ffff50b0ffff" +
                "0a00dba81f00040000004600000005010000000050b0ffff50b0ffff50b0ffff50b0ffff50b0ffff50b0ffff50b0ffff50b0ffff" +
                "0b009baf1f00040000004600000005010000000050b0ffff50b0ffff50b0ffff50b0ffff50b0ffff50b0ffff50b0ffff50b0ffff",
        )
        val parsed = SdmDecode.nrCarriers(SdmDecode.Bytes(scells35), icd = 702)
        assertEquals(listOf(9, 10, 11), parsed.map { it.index })
        assertEquals(listOf(2073115, 2074843, 2076571), parsed.map { it.arfcn })
        assertEquals(listOf(261, 261, 261), parsed.map { it.band })
        assertEquals(listOf(70, 70, 70), parsed.map { it.pci })
        assertEquals(listOf(120, 120, 120), parsed.map { it.scsKhz })
        // Even with unknown ICD (0), multi-SCell 52-byte 0xF1 35 is detected by length and decoded cleanly.
        assertEquals(3, SdmDecode.nrCarriers(SdmDecode.Bytes(scells35), icd = 0).size)

        // Real 0xF2 176 (7.02 SCell configs) + 0xF2 47 (5-byte NR RRC state).
        val cfg176 = hex(
            "b00000000300000001000000" +
                "0501000046000000640000000000000001000000780000001f00000000000000f3a21f00" +
                "0501000046000000640000000000000001000000780000001f0000000000000073a91f00" +
                "0501000046000000640000000000000001000000780000001f00000000000000f3af1f00",
        )
        val configs = SdmDecode.olderScellConfigs(SdmDecode.Bytes(cfg176), lowPci = true)
        assertEquals(listOf(100, 100, 100), configs.map { it.config.downMhz })
        assertEquals(listOf(120, 120, 120), configs.map { it.config.scsKhz })
        assertEquals(listOf(1, 1, 1), configs.map { it.config.bwp })
        assertEquals(listOf(2073331, 2074995, 2076659), configs.map { it.config.downArfcn })

        // End-to-end SA reading on ICD 7.02 picks up 0xF2 47 RRC state and 0xF2 176 SCell configs (not 7.03's 66/183).
        val sa702 = sim(
            raw(
                702, 0x21,
                mapOf(
                    metric(31) to item(measuredSa, age = 5),
                    metric(35) to item(scells35, age = 5),
                    metric(44) to item(config, age = 500),
                    metric2(176) to item(cfg176, age = 500),
                    metric2(47) to item(hex("2f00000003"), age = 500),
                ),
            ),
        )
        assertEquals("CONNECTING", sa702.diag!!.nrRrcState)
        assertEquals(4, sa702.diag!!.nr.size)
        assertEquals(listOf(20, 100, 100, 100), sa702.diag!!.nr.map { it.bandwidthMhz })
        assertEquals(listOf(15, 120, 120, 120), sa702.diag!!.nr.map { it.scsKhz })
        assertEquals(listOf(1, 1, 1, 1), sa702.diag!!.nr.map { it.bwp })
    }

    /** Interface 7.03 alternate SCell config metric 0xF2 56 (real n40 60 MHz SCell capture). */
    @Test
    fun interface703AlternateScellConfig56() {
        val cfg56 = hex("38000000010000000000000028000000500000003c00000000000000000000001e0000000300000000000000c03307")
        val scell40 = Out().u32(35).u32(1).u16(1).u32(470000).u32(1).u32(80).u32(40).u8(1).u8(2)
            .u32(-9200).u32(-1100).u32(1500).u32(-6500).bytes().copyOf(8 + 180)
        val sa703 = sim(
            raw(
                703, 0x21,
                mapOf(
                    metric(31) to item(measuredSa, age = 5),
                    metric(35) to item(scell40, age = 5),
                    metric(44) to item(config, age = 500),
                    metric2(56) to item(cfg56, age = 500),
                ),
            ),
        )
        assertEquals(2, sa703.diag!!.nr.size)
        val scell = sa703.diag!!.nr[1]
        assertEquals(60, scell.bandwidthMhz)
        assertEquals(30, scell.scsKhz)
        assertEquals(0, scell.bwp)
        assertEquals(472000L, scell.dlArfcn)
    }

    /**
     * Older Exynos interfaces (ICD 5.00–6.21):
     * - LTE 0x02 (< 6.07): 16-bit EARFCN & 19-byte neighbours
     * - LTE 0x05 & 0x10 (< 5.13): 2-antenna 9-byte quality & offset-4 TX power
     * - LTE 0x12 (5.15–5.32): 41-byte blocks; 0x13 (5.14–5.32: 53-byte; 5.13: 51-byte u16 counter); 0x19 (5.01–5.15: 35-byte SCells)
     * - NR 0xF1 35 (< 6.22): 48-byte records without band; 0xF1 31 (<= 6.05): no beam, per-RX RSRP at offset 36.
     */
    @Test
    fun pre622LteAndNrLayouts() {
        // LTE 0x02 on ICD 5.40: u16 EARFCN 1300, PCI 99, RSSI -70.50, RSRP -98.25, RSRQ -6.00, 1 neighbour (19 B).
        val cell540 = Out().u32(26202).u32(0).u16(1300).u16(99).u16(0).u16(-7050).u16(0).u32(9825).u32(600)
            .u8(1).u8(0).u16(6400).u16(176).u16(0).u16(7600).u32(11000).u32(1700).u16(0).bytes()
        // LTE 0x05 on ICD 5.12 (2 antennas, 9 B/cell): PCell SINR 18.0/16.0, CQI 11/10, RI 2, PMI 1 + 1 SCell.
        val qual512 = Out().u16(1800).u16(1600).u8(11).u8(10).u8(2).u8(1).u8(0)
            .u32(1)
            .u16(950).u16(850).u8(8).u8(0).u8(1).u8(0).u8(0).bytes()
        val parsedQual = SdmDecode.channelQuality(SdmDecode.Bytes(qual512), icd = 512)
        assertEquals(2, parsedQual.size)
        assertEquals(listOf(18.0, 16.0), parsedQual[0].sinrRx)
        assertEquals(listOf(11, 10), parsedQual[0].cqi)
        assertEquals(2, parsedQual[0].rank)
        assertEquals(listOf(9.5, 8.5), parsedQual[1].sinrRx)
        assertEquals(listOf(8), parsedQual[1].cqi)

        // LTE 0x19 on ICD 5.12 (35-byte SCell stride, no trailing padding byte).
        val ca512 = Out().u8(0).u8(2).u32(1200).u32(300)
            .u16(99).u32(1300).u8(5).u8(3).u32(19300).u8(5).u8(3).u8(4).u16(-98).u16(-6).u16(-70).u16(18).u8(2).u8(11).u32(1000).u32(300)
            .u8(1).u8(1).u16(55).u32(6200).u8(3).u8(20).u32(0).u8(0).u8(0).u8(0).u16(-104).u16(-10).u16(-78).u16(6).u8(2).u8(7).u32(200).u32(0)
            .u8(1).u8(1).u16(77).u32(2850).u8(5).u8(7).u32(0).u8(0).u8(0).u8(0).u16(-101).u16(-9).u16(-75).u16(12).u8(2).u8(9).u32(400).u32(0)
            .bytes()
        val parsedCa = SdmDecode.caInfo(SdmDecode.Bytes(ca512), icd = 512)!!
        assertEquals(listOf(99, 55, 77), parsedCa.map { it.pci })
        assertEquals(listOf(3, 20, 7), parsedCa.map { it.band })

        // End-to-end LTE reading on ICD 5.12 checks 0x02 (16-bit EARFCN), 0x05 (2Rx), 0x10 (offset-4 TX power 17 dBm), 0x19 (35B SCells).
        val rf512 = Out().u16(-70).u16(-72).u16(17).bytes()
        val sim512 = sim(
            raw(
                512, 0x17,
                mapOf(
                    SdmRaw.key(0x02, 0x02) to item(cell540),
                    SdmRaw.key(0x02, 0x05) to item(qual512),
                    SdmRaw.key(0x02, 0x10) to item(rf512),
                    SdmRaw.key(0x02, 0x19) to item(ca512),
                ),
            ),
        )
        assertEquals(NetworkMode.LTE_CA, sim512.mode)
        assertEquals(1300, sim512.cells.first { it.role == CellRole.PRIMARY }.arfcn)
        assertEquals(6400, sim512.cells.first { it.role == CellRole.NEIGHBOUR }.arfcn)
        assertEquals(17.0, sim512.diag!!.carriers[0].ulPower!!, 1e-6)
        assertEquals(listOf(18.0, 16.0), sim512.diag!!.carriers[0].sinrRx)

        // LTE 0x12 (41-byte blocks on ICD 5.20) & LTE 0x13 (53-byte on 5.20, 51-byte u16 counter on 5.13).
        val dl520 = ByteArray(41 + 4 + 41)
        dl520[8] = 30; dl520[9] = 15; dl520[11] = 6; dl520[15] = 10; dl520[17] = 2
        dl520[41] = 1
        dl520[45 + 8] = 50; dl520[45 + 9] = 21; dl520[45 + 11] = 8; dl520[45 + 15] = 20; dl520[45 + 17] = 0
        val parsedDl = SdmDecode.lteDownlink(SdmDecode.Bytes(dl520), icd = 520)
        assertEquals(30.0, parsedDl[0]!!.rbs!!, 1e-6)
        assertEquals(50.0, parsedDl[1]!!.rbs!!, 1e-6)
        // The same bytes on 5.14: the PCell's block is 37 bytes there (RBs still at 8), without block counts.
        val as514 = SdmDecode.lteDownlink(SdmDecode.Bytes(dl520), icd = 514)
        assertEquals(30.0, as514[0]!!.rbs!!, 1e-6)
        assertEquals(0, as514[0]!!.blocks)
        assertEquals(null, as514.getOrNull(1))

        val ul520 = ByteArray(53 + 4 + 53)
        ul520[4] = 5; ul520[8] = 24; ul520[9] = 12; ul520[10] = 4; ul520[11] = 0x58; ul520[12] = 0x02
        ul520[53] = 1
        ul520[57 + 4] = 3; ul520[57 + 8] = 16; ul520[57 + 9] = 18; ul520[57 + 10] = 6; ul520[57 + 11] = 0x20; ul520[57 + 12] = 0x03
        assertEquals(24.0, SdmDecode.lteUplink(SdmDecode.Bytes(ul520), icd = 520)!!.rbs!!, 1e-6)
        assertEquals(16.0, SdmDecode.lteUplinkScells(SdmDecode.Bytes(ul520), icd = 520).single()!!.rbs!!, 1e-6)

        val ul513 = ByteArray(51 + 4 + 51)
        ul513[4] = 4; ul513[6] = 20; ul513[7] = 10; ul513[8] = 4; ul513[9] = 0x84.toByte(); ul513[10] = 0x03
        ul513[17] = 0x10; ul513[18] = 0x27 // pathloss 100.00 dB at 19-2 = 17
        ul513[51] = 1
        ul513[55 + 4] = 2; ul513[55 + 6] = 14; ul513[55 + 7] = 15; ul513[55 + 8] = 6; ul513[55 + 9] = 0xe8.toByte(); ul513[55 + 10] = 0x03
        assertEquals(20.0, SdmDecode.lteUplink(SdmDecode.Bytes(ul513), icd = 513)!!.rbs!!, 1e-6)
        assertEquals(14.0, SdmDecode.lteUplinkScells(SdmDecode.Bytes(ul513), icd = 513).single()!!.rbs!!, 1e-6)
        assertEquals(100.0, SdmDecode.uplinkPower(SdmDecode.Bytes(ul513), icd = 513)!!.pathloss!!, 1e-6)

        // NR 0xF1 35 on ICD 6.10 (48-byte stride, no band ID) + 0xF1 31 on ICD 6.05 (no beam, rsrpRx at offset 36).
        val scells48 = Out().u32(35).u32(2)
            .u16(1).u32(630000).u32(1).u32(101).u8(1).u8(5).u32(-9000).u32(-1100).u32(1400).u32(-6800).u32(-20400).u32(-20400).u32(-20400).u32(-20400)
            .u16(2).u32(635000).u32(1).u32(202).u8(1).u8(7).u32(-9500).u32(-1200).u32(1100).u32(-7200).u32(-20400).u32(-20400).u32(-20400).u32(-20400)
            .bytes()
        val parsed48 = SdmDecode.nrCarriers(SdmDecode.Bytes(scells48), icd = 610)
        assertEquals(listOf(101, 202), parsed48.map { it.pci })
        assertEquals(listOf(5, 7), parsed48.map { it.beam })
        assertEquals(listOf(null, null), parsed48.map { it.band })
        assertEquals(listOf(30, 30), parsed48.map { it.scsKhz })
        assertEquals(listOf(-90.0, -95.0), parsed48.map { it.rsrp })

        val best605 = Out().u32(31).u32(78).u32(630000).u32(1).u32(303)
            .u32(-8800).u32(-1050).u32(1800).u32(-6500)
            .u32(-8900).u32(-9100).u32(-8700).u32(-9300).bytes()
        val sa605 = sim(raw(605, 0x21, mapOf(metric(31) to item(best605, age = 5))))
        val c605 = sa605.diag!!.nr.single()
        assertEquals(30, c605.scsKhz)
        assertNull(c605.ssb)
        assertEquals(listOf(-89.0, -91.0, -87.0, -93.0), c605.rsrpRx)
    }

    @Test
    fun gsmDedicatedChannelFromSignallingAndEdgeServing() {
        val state = SdmState()
        fun rr(uplink: Boolean, vararg bytes: Int) {
            val payload = ByteArray(5 + bytes.size)
            payload[0] = 0x20 // KIND_GSM_RR
            payload[1] = if (uplink) 1 else 2
            payload[3] = (bytes.size and 0xFF).toByte()
            payload[4] = (bytes.size shr 8).toByte()
            bytes.forEachIndexed { i, b -> payload[5 + i] = b.toByte() }
            SdmDecode.log(com.efira.app.modem.qc.QcLogRaw(1, 1000L, 1, SdmRaw.signalCode(0x01, 0x03), payload), state)
        }
        fun edgeServing(chType: Int, chMode: Int = 7, cipherInd: Int = 1, desc: IntArray = intArrayOf(0, 0, 0)): ByteArray {
            val b = ByteArray(36)
            b[0] = 62; b[1] = 0 // ARFCN 62
            b[2] = 21 // BSIC
            b[3] = 35 // RxLev -75 dBm
            b[7] = 0x62; b[8] = 0xF2.toByte(); b[9] = 0x10 // PLMN 262-01
            b[10] = 0x12; b[11] = 0x34 // LAC
            b[13] = 0x56; b[14] = 0x78 // CID
            b[18] = 1 // DTX on
            b[22] = desc[0].toByte(); b[23] = desc[1].toByte(); b[24] = desc[2].toByte()
            b[25] = chMode.toByte()
            b[26] = chType.toByte()
            b[27] = cipherInd.toByte()
            b[28] = 19 // TX power 19 dBm
            b[29] = 4  // TA 4
            return b
        }
        fun readGsm(serving: ByteArray): com.efira.app.modem.qc.GsmDedicatedChannel? {
            val items = mapOf(SdmRaw.key(0x03, 0x05) to item(serving, age = 10))
            return (SdmDecode.reading(raw(900, 0x10, items), state) as Reading.Cells).snapshot.sims.single().diag!!.gsm!!.dedicated
        }

        // 1. Immediate Assignment (0x3F on CCCH): SDCCH/8 subchannel 3, TN 2, TSC 5, ARFCN 62 (non-hopping).
        // Channel Description: kind=8+3=11 (0x58) | TN=2 -> 0x5A; TSC=5 (0xA0) | H=0 | arfcnHi=0 -> 0xA0; arfcnLo=62 -> 0x3E.
        rr(false, 0x2D, 0x06, 0x3F, 0x00, 0x5A, 0xA0, 0x3E, 0x11, 0x22, 0x33, 0x04, 0x00)
        // 2. Ciphering Mode Command (0x35 on DCCH): SC=1, A5/3 (algorithm=2 -> (2<<1)|1 = 5).
        rr(false, 0x06, 0x35, 0x05)
        val sdcch = readGsm(edgeServing(chType = 4, chMode = 0, cipherInd = 1))!!
        assertEquals(3, sdcch.type)
        assertEquals(3, sdcch.subchannel)
        assertEquals(2, sdcch.timeslot)
        assertEquals(5, sdcch.tsc)
        assertEquals(false, sdcch.hopping)
        assertEquals(62, sdcch.arfcn)
        assertEquals(2, sdcch.cipher) // A5/3

        // 3. Assignment Command (0x2E on DCCH): TCH/F TN 4, TSC 3, hopping MAIO=12, HSN=27, Power=5,
        // optional Channel Mode (0x63 0x41 = speech v3) + Mobile Allocation (0x72 len=2 0x0F 0x03 -> 6 frequencies).
        // b0=(1<<3)|4=0x0C, b1=(3<<5)|0x10|(12>>2)=0x73, b2=((12&3)<<6)|27=0x1B.
        rr(false, 0x06, 0x2E, 0x0C, 0x73, 0x1B, 0x05, 0x63, 0x41, 0x72, 0x02, 0x0F, 0x03)
        val tch = readGsm(edgeServing(chType = 1, chMode = 7, cipherInd = 1))!!
        assertEquals(0, tch.type)
        assertNull(tch.subchannel)
        assertEquals(4, tch.timeslot)
        assertEquals(3, tch.tsc)
        assertEquals(true, tch.hopping)
        assertEquals(12, tch.maio)
        assertEquals(27, tch.hsn)
        assertNull(tch.arfcn)
        assertEquals(6, tch.frequencies)
        assertEquals(2, tch.cipher) // kept from Ciphering Mode Command
        assertEquals(0x41, tch.mode)
        assertEquals(4, tch.timingAdvance)

        // Cipher Ind == 0 (CipherOff) overrides cipher to null.
        assertNull(readGsm(edgeServing(chType = 1, chMode = 7, cipherInd = 0))!!.cipher)

        // 4. Channel Release (0x0D) clears OTA state; EDGE 0x05 bytes 22..24 act as fallback when mid-call.
        rr(false, 0x06, 0x0D, 0x00)
        // Fallback Channel Description: TCH/H subchannel 1 (kind=3), TN=5 -> 0x1D; TSC=2, non-hopping ARFCN=512 (0x200) -> 0x42, 0x00.
        val fb = readGsm(edgeServing(chType = 2, chMode = 1, cipherInd = 0, desc = intArrayOf(0x1D, 0x42, 0x00)))!!
        assertEquals(1, fb.type)
        assertEquals(1, fb.subchannel)
        assertEquals(5, fb.timeslot)
        assertEquals(2, fb.tsc)
        assertEquals(false, fb.hopping)
        assertEquals(512, fb.arfcn)
        assertNull(fb.cipher)
    }

    @Test
    fun icd703PdcpBytesAndTrailingZeroTrim() {
        // Real ICD 7.03 0x02:0x4C header: [u32 960][u32 0][u32 960] + UL DRB4 (2488 B) + DL DRB4 (5006 B).
        val full = hex("c003000000000000c0030000040200000a000000b80900000000000000000000040200000a0000008e1300000000000000000000")
        val decoded = SdmDecode.pdcpBytes(SdmDecode.Bytes(full))!!
        assertEquals(960, decoded.upMs)
        assertEquals(960, decoded.downMs)
        assertEquals(2488L, decoded.bytes.up)
        assertEquals(5006L, decoded.bytes.down)

        // Trailing zeros trimmed by helper (last 8 bytes stripped): still parses cleanly.
        val trimmed = full.copyOf(full.size - 8)
        val decodedTrimmed = SdmDecode.pdcpBytes(SdmDecode.Bytes(trimmed))!!
        assertEquals(2488L, decodedTrimmed.bytes.up)
        assertEquals(5006L, decodedTrimmed.bytes.down)

        // 2 UL + 2 DL DRBs (92 B).
        val two = hex(
            "c003000000000000c0030000" +
                "0302000001000000640000000000000000000000" +
                "0402000001000000c80000000000000000000000" +
                "03020000020000002c0100000000000000000000" +
                "0402000002000000900100000000000000000000",
        )
        val d2 = SdmDecode.pdcpBytes(SdmDecode.Bytes(two))!!
        assertEquals(300L, d2.bytes.up)
        assertEquals(700L, d2.bytes.down)
    }

    @Test
    fun lteL1EventRachFailureAndFallbackTrigger() {
        val state = SdmState()
        // 0x55 preamble sent (handover = 2 -> reason 4), followed immediately by 0x15 RACH_ATTEMPT (handover = 4) -> no duplicate trigger.
        val msg55 = com.efira.app.modem.qc.QcLogRaw(1, 1000L, 1, SdmRaw.signalCode(0x02, 0x55), hex("0002003f0000000000000000000000"))
        val trig = SdmDecode.log(msg55, state) as com.efira.app.modem.qc.RachTrigger
        assertEquals(4, trig.reason)
        val dup15 = com.efira.app.modem.qc.QcLogRaw(2, 1005L, 1, SdmRaw.signalCode(0x02, 0x15), byteArrayOf(0, 4))
        assertNull(SdmDecode.log(dup15, state))

        // 0x15 RACH_FAILURE (note 0 = FAIL_AT_MSG2) says what the following 0x17 does: no response (result 1).
        val fail15 = com.efira.app.modem.qc.QcLogRaw(3, 1150L, 1, SdmRaw.signalCode(0x02, 0x15), byteArrayOf(1, 0))
        assertNull(SdmDecode.log(fail15, state))
        val end17 = com.efira.app.modem.qc.QcLogRaw(4, 1155L, 1, SdmRaw.signalCode(0x02, 0x17), hex("32000000a20005000123ffffffffffffffff00"))
        val attempt = SdmDecode.log(end17, state) as com.efira.app.modem.qc.RachAttemptEnd
        assertEquals(1, attempt.result)

        // Standalone 0x15 RACH_ATTEMPT without a recent 0x55 emits RachTrigger.
        val solo15 = com.efira.app.modem.qc.QcLogRaw(5, 5000L, 1, SdmRaw.signalCode(0x02, 0x15), byteArrayOf(0, 1))
        val rlf = SdmDecode.log(solo15, state) as com.efira.app.modem.qc.RachTrigger
        assertEquals(1, rlf.reason)
    }

    /**
     * 0x1B (L1 Downlink Info v2) holds the PCell's last 1000 TTIs, as the window itself or added to running counters
     * by firmware: neither is the helper's second, so a round reads the same with it as without it.
     */
    @Test
    fun downlinkInfoV2IsNotRead() {
        fun fresh(items: Map<Int, SdmItem>, icd: Int) = (SdmDecode.reading(raw(icd, 0x17, items), SdmState()) as Reading.Cells).snapshot.sims.single()
        val lte = mapOf(SdmRaw.key(0x02, 0x02) to item(cellInfo()), SdmRaw.key(0x02, 0x19) to item(caInfo()))
        // ICD 9.00, windows added to counters: 1036 / 1452 / 607 / 0 blocks by modulation, RB sum 25949 over 2128 of
        // 40900 TTIs, CRC 2483 passed and 528 failed. The 0x12 snapshot unscheduled, the helper's second without blocks.
        val counters = hex("0c04ac055f020000af0a5d655008c49fb3091002")
        val busy = lte + mapOf(SdmRaw.key(0x02, 0x12) to item(hex("0000000004000000ffffffffffffff01")), summed(7) to item(hex("ea03")))
        // ICD 7.03, the window itself: 9 QPSK blocks, 6 passed, while 0x12 counted no block over the last second.
        val window = hex("0900000000000000000036000900e80306000000")
        val quiet = lte + mapOf(SdmRaw.key(0x02, 0x12) to item(hex("0000000012000000ffffff02ff")), summed(7) to item(hex("e803")))
        for ((items, icd, record) in listOf(Triple(busy, 900, counters), Triple(quiet, 703, window), Triple(lte, 900, counters))) {
            val without = fresh(items, icd).diag!!
            val with = fresh(items + (SdmRaw.key(0x02, 0x1B) to item(record)), icd).diag!!
            assertEquals(without.carriers, with.carriers)
            assertEquals(without.lteDownCounted, with.lteDownCounted)
            assertEquals(without.lteDownModsCounted, with.lteDownModsCounted)
            assertEquals(without.lteUpCounted, with.lteUpCounted)
            assertEquals(without.lteUpModsCounted, with.lteUpModsCounted)
            val pcell = with.carriers[0]
            assertNull(pcell.bler)
            assertNull(pcell.rbs)
            assertNull(pcell.modulation)
            assertNull(pcell.mods)
        }
        // No block in the second: none on the page, whatever the window still holds.
        val tail = fresh(quiet + (SdmRaw.key(0x02, 0x1B) to item(window)), 703).diag!!
        assertEquals(0, tail.carriers[0].transportBlocks)
        assertTrue(tail.lteDownCounted)
        // 0x1B alone says nothing about the second.
        val alone = fresh(lte + (SdmRaw.key(0x02, 0x1B) to item(counters)), 900).diag!!
        assertFalse(alone.lteDownCounted)
        assertFalse(alone.lteDownModsCounted)
        assertEquals(0, alone.carriers[0].transportBlocks)
    }

    /** Helper item 14: the SSB SINR fills a missing SINR; the PDSCH SINR some helpers append after it is no CSI-SINR. */
    @Test
    fun nrSsbSinrFillsSinrNotCsiSinr() {
        val ssbOnly = Out()
            .u32(1000)
            .u32(2).u32(46) // best chain: 23.0 dB
            .u32(2).u32(42).u32(2).u32(46).u32(0).u32(0).u32(0).u32(0) // RX0 21, RX1 23
            .bytes()
        val withPdsch = Out().also { it.stream.write(ssbOnly) }
            .u32(2).u32(58) // PDSCH best chain: 29.0 dB
            .u32(2).u32(56).u32(2).u32(58).u32(0).u32(0).u32(0).u32(0) // PDSCH RX0 28, RX1 29
            .bytes()
        assertEquals(44, ssbOnly.size)
        assertEquals(84, withPdsch.size)
        // Pre-6.06 0xF1 31: no per-RX SINR, SINR -204 dB (not measured).
        val nrPre606 = Out()
            .u32(31).u32(78).u32(628800).u32(1).u32(83)
            .u32(-9500).u32(-1100).u32(-20400).u32(-7200)
            .u32(-9500).u32(-9600).u32(-20400).u32(-20400)
            .bytes()
        for (bytes in listOf(ssbOnly, withPdsch)) {
            val parsed = SdmDecode.nrPhySinr(SdmDecode.Bytes(bytes))!!
            assertEquals(23.0, parsed.ssb!!, 1e-6)
            assertEquals(listOf(21.0, 23.0), parsed.ssbRx)
            val saSim = sim(raw(605, 0x21, mapOf(
                metric(31) to item(nrPre606, age = 10),
                metric(13) to item(Out().u32(13).u32(100).u32(200).bytes(), age = 10),
                summed(14) to item(bytes, age = 10),
            )))
            val nr0 = saSim.diag!!.nr.single()
            assertEquals(23.0, nr0.sinr!!, 1e-6)
            assertEquals(listOf(21.0, 23.0), nr0.sinrRx)
            assertNull(nr0.csiSinr)
            assertNull(nr0.csiSinrRx)
        }
    }
}
