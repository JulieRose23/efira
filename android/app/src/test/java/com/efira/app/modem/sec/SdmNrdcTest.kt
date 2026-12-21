package com.efira.app.modem.sec

import com.efira.app.modem.CellRole
import com.efira.app.modem.NetworkMode
import com.efira.app.modem.Reading
import com.efira.app.modem.SimRadio
import com.efira.app.modem.qc.DiagNrCarrier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * NR-DC on an Exynos 5400 (docomo): n78 PCell and n79 SCell, beside them four n257 carriers of the secondary group
 * (PSCell of serving-cell index 8, SCells 9…11), one second of a download as the modem and helper v47 gave it. The master
 * group's identity is taken out.
 */
class SdmNrdcTest {
    private val sdm = SdmState()

    private fun bytes(hex: String) = hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    private fun item(hex: String, age: Int = 100) = SdmItem(age, bytes(hex))

    private val none = "50b0ffff"
    private val basic = SdmRaw.key(0x01, 0x00) to item("2104")

    /** 0xF1 31, 35 and 43: the master group. */
    private val best = "1f0000004e00000060c60900010000006700000014deffffeff9ffff71ffffff66eaffff0014defffff2ddffff5bddffff5adfffff34dbffffe5faffff5cf9ffff2efaffff19f8ffff" +
        "eb00000026feffff47ffffff8ffcffff95e8ffff2de9ffff5feaffff71e8ffff" + none.repeat(16)
    private val scells = "23000000010000000100a0af0a0001000000200000004f000000010026dfffffcefaffff8601000011ebffff" + none.repeat(4) +
        "9edcffff18e1ffff1fddffffdddcffffc8faffff85fbffff23faffff63faffff770000003b03000063ffffffd7fffffffae6ffff11ebffff48e8fffff4e7ffff" + none.repeat(16)
    private val serving = "2b000000020000006700000060c609004e0004040001000fffffffffff000000ffffff20000000a0af0a004f0004040001000fffffffffff000000ffffff"

    /** 0xF1 49 and 53: the secondary group. */
    private val pscell = "3100000001010000efa21f000400000052030000fadeffffcafbffff18060000ddeaffff1c86dfffff36dfffff9cdeffff50b0ffff50b0ffffccfbffffcbfbffff50b0ffff50b0ffff" +
        "84060000ff05000050b0ffff50b0ffff72eafffff5e9ffff" + none.repeat(18) + "08"
    private val group = "3500000003000000" +
        "0900ff951f00040000005003000001010000011cd7e1ffffcbfbfffff3070000ffebffff" + none.repeat(4) + "f1e0ffff67e2ffff50b0ffff50b0ffffcbfbffffcbfbffff50b0ffff50b0ffff" +
        "190800002708000050b0ffff50b0ffff9deaffffffebffff50b0ffff50b0ffff" + none.repeat(16) +
        "0a00779c1f00040000005103000001010000011d6de1ffffcbfbffff37080000a3ebffff" + none.repeat(4) + "74e0ffff0ee2ffff50b0ffff50b0ffffcbfbffffcefbffff50b0ffff50b0ffff" +
        "260800005a08000050b0ffff50b0ffff41eaffffa3ebffff50b0ffff50b0ffff" + none.repeat(16) +
        "0b0067a91f00040000005303000001010000011d20e1ffffcdfbffff860800007cebffff" + none.repeat(4) + "c0dfffffece1ffff50b0ffff50b0ffffd0fbffffcbfbffff50b0ffff50b0ffff" +
        "47080000b708000050b0ffff50b0ffff44e9ffff7cebffff50b0ffff50b0ffff" + none.repeat(16)

    /** 0xF1 13: every byte down on the primary cell and the n79 SCell, none on the secondary group's cells. */
    private val mac = "0d000000cb000100759b2700cb0001007a532500" + "000000000000000000" + "0100000000fa470200" + "000000000000000000".repeat(6) + "010000000000000000".repeat(4)

    /** Helper v47's items 12 and 13. */
    private val down = "e803000006000000" +
        "00000000cd05000010ed0500224c000030000000500200000b0300004200000000000000ce0500009e0800007d0000008bd302000200000003000000" +
        "02000000dd0400004ed70400ff4e00002e000000b000000029020000d601000000000000df0400001406000056000000909d02000200000008000000" +
        "03000000ef160000aae1050028450200000000000000000000000000ef16000000000000ee160000dc2d0000e4010000116f0900020000000f000000" +
        "07000000bf1500009a910500a9160200000000000000000000000000bf15000000000000bf1500007e2b0000f40100000a9b08000100000000000000" +
        "08000000d5150000d2950500c7260200000000000000000000000000d515000000000000d6150000ac2b0000f801000017e208000100000000000000" +
        "09000000bf150000829005008d200200000000000000000000000000bf15000000000000bf1500007e2b0000f80100005fc6080001"
    private val up = "e803000002000000" +
        "00000000380100003801000023010000c5d70000af580000fe5200003801000007ab00000200000000000000de0000005a000000000000000000000002000000" +
        "feffffff000000000000000000000000000000000000000000000000010008000d002a0051004a00000039001900030000000000000000000000000000000000" +
        "0000000000000000000000000000030005000000854d2b0044862800" +
        "030000002b0300002b030000df0200001388000067cc0000eebe00002b03000081770000020000000000000001000000000000002a0300000000000000000000" +
        "00000000000000000000000000000000000000000100000000000000000000000000000000000000000000000000000000000000000000000000000000000200" +
        "00002f002600270103017a001c000000000013007cce63007d3a5d"

    /** 0xF2 28: its PHY carrier number, cell group, SIM, serving-cell index. */
    private fun downlink(phy: Int, group: Int, index: Int, cqi: Int) =
        "1c000000" + listOf(phy, group, 0, index).joinToString("") { "%02x".format(it) } + "00".repeat(25) + "%02x00".format(cqi)

    private val config = mapOf(
        SdmRaw.key(0x81, 44) to item("2c0000006400000064000000010000001e0000000f00000006d1090006d10900", 4_000_000),
        SdmRaw.key(0x81, 55) to item("370000006400000064000000010000007800000003000000efa21f00efa21f00", 4_000_000),
        SdmRaw.key(0x82, 40) to item("28000000010001004f0020006400000001001e000f000000000066bb0a", 4_000_000),
        SdmRaw.key(0x82, 42) to item(
            "2a0000000301" + "0900010150036400000001007800030000000000ff951f00" + "0a00010151036400000001007800030000000000779c1f00" + "0b00010153036400000001007800030000000000" + "67a91f00",
            4_000_000,
        ),
        SdmRaw.key(0x82, 52) to item("3400000004", 4_000_000),
    )
    private val master = mapOf(
        basic, SdmRaw.key(0x81, 31) to item(best, 60), SdmRaw.key(0x81, 35) to item(scells, 60), SdmRaw.key(0x81, 43) to item(serving, 30_000),
        SdmRaw.key(0x81, 13) to item(mac, 400), SdmRaw.key(0x82, 28) to item(downlink(0, 0, 0, 3)), SdmRaw.key(0x84, 1) to item(downlink(2, 0, 1, 8)),
    ) + config
    private val secondary = mapOf(
        SdmRaw.key(0x81, 49) to item(pscell, 60), SdmRaw.key(0x81, 53) to item(group, 60), SdmRaw.key(0x83, 12) to item(down, 300), SdmRaw.key(0x83, 13) to item(up, 300),
        SdmRaw.key(0x84, 0) to item(downlink(3, 1, 0, 15)), SdmRaw.key(0x84, 9) to item(downlink(9, 1, 9, 0)), SdmRaw.key(0x84, 10) to item(downlink(8, 1, 10, 0)),
        SdmRaw.key(0x84, 11) to item(downlink(7, 1, 11, 0)),
    )

    private fun read(items: Map<Int, SdmItem>, at: Long = 1_000_000L, state: SdmState = sdm): SimRadio =
        (SdmDecode.reading(SdmRaw(at, 900, listOf(SdmSimRaw(0, 1, "docomo", true, items))), state) as Reading.Cells).snapshot.sims.single()

    @Test
    fun theSecondaryGroupIsReadFromItsOwnRecords() {
        val sim = read(master + secondary)
        assertEquals(NetworkMode.NR_SA, sim.mode)
        assertEquals(listOf(640_608 to 103), sim.cells.filter { it.role == CellRole.PRIMARY }.map { it.arfcn to it.pci })
        val group = sim.secondary.drop(1)
        assertEquals(79, sim.secondary.first().band)
        assertEquals(listOf(2_073_327 to 850, 2_070_015 to 848, 2_071_671 to 849, 2_074_983 to 851), group.map { it.arfcn to it.pci })
        assertEquals(listOf(257, 257, 257, 257), group.map { it.band })
        assertEquals(listOf(100_000, 100_000, 100_000, 100_000), group.map { it.bandwidthKhz })
        assertEquals(listOf(-84.54, -77.21, -78.27, -79.04), group.map { it.rsrp })
        assertEquals(listOf(28, 28, 29, 29), group.map { it.beam })

        val nr = sim.diag!!.nr
        assertEquals(listOf(false, false, true, true, true, true), nr.map { it.scg })
        assertEquals(listOf(850), nr.filter { it.pscell }.map { it.pci })
        assertEquals(listOf(30, 30, 120, 120, 120, 120), nr.map { it.scsKhz })
        assertEquals(15.6, nr[2].sinr!!, 1e-9)
        assertTrue(sim.diag!!.nrUnnamed.isEmpty())
    }

    /** Each cell's slot records go by the PHY number 28 names beside its index: 2 and 3 apart, 9 for index 9. */
    @Test
    fun theCellsHaveTheirOwnPhyCarriers() {
        val nr = read(master + secondary).diag!!.nr
        assertEquals(listOf(185.2, 171.4, 618.3, 575.1, 582.2, 564.0), nr.map { Math.round(it.dlPhyMbps!! * 10) / 10.0 })
        assertEquals(listOf(2, 2, 2, 1, 1, 1), nr.map { it.ri })
        assertEquals(listOf(3, 8, 15, null, null, null), nr.map { it.cqi })
        assertEquals("256QAM", nr[2].modulation)
        // Up: the PCell and the PSCell.
        assertEquals(listOf(true, false, true, false, false, false), nr.map { it.ulPhyMbps != null })
        assertEquals("64QAM", nr[2].ulModulation)
    }

    /**
     * 13 put the secondary group's 2.2 Gbit/s on the primary cell. The cells share the MAC's total by their blocks' bits;
     * without the group it stays as 13 gives it.
     */
    @Test
    fun theMacsTotalIsSharedByTheBlocks() {
        val diag = read(master + secondary).diag!!
        val total = diag.nrLayers!!.macDown
        assertEquals(2_595.701, total, 1e-9)
        assertEquals(total, diag.nr.sumOf { it.mbps }, 1e-6)
        assertEquals(listOf(178, 165, 595, 554, 560, 543), diag.nr.map { Math.round(it.mbps).toInt() })
        assertEquals(diag.nr.map { it.mbps }, diag.nr.map(DiagNrCarrier::dlMacMbps))
        assertEquals(diag.nrLayers!!.macUp, diag.nr.sumOf { it.ulMbps ?: 0.0 }, 1e-6)
        assertTrue(diag.nr[2].ulMbps!! > diag.nr[0].ulMbps!!)

        val alone = read(master).diag!!
        assertEquals(listOf(2_446.202, 149.498), alone.nr.map { it.mbps })
    }

    @Test
    fun theGroupEndsWithItsRecords() {
        fun group(pscellAge: Int, groupAge: Int, hex: String = group) =
            read(master + secondary + mapOf(SdmRaw.key(0x81, 49) to item(pscell, pscellAge), SdmRaw.key(0x81, 53) to item(hex, groupAge))).diag!!.nr.count { it.scg }
        // Released: one record more, with no cells. A PSCell alone: none either, but its own go on.
        assertEquals(0, group(600, 500, "35"))
        assertEquals(1, group(150, 100, "35"))
        // Gone without one (RRC Release): behind the primary cell's, which goes on.
        assertEquals(4, group(900, 900))
        assertEquals(0, group(1_200, 1_200))
        // All paused: still up.
        val paused = master + secondary + listOf(31, 49, 53).associate { SdmRaw.key(0x81, it) to SdmItem(2_500, bytes(mapOf(31 to best, 49 to pscell, 53 to group).getValue(it))) }
        assertEquals(4, read(paused).diag!!.nr.count { it.scg })
        // Idle.
        assertEquals(0, read(master + secondary + (SdmRaw.key(0x82, 52) to item("3400000002"))).diag!!.nr.count { it.scg })
        assertNull(SdmDecode.secondaryGroup(null, item(group), null))
    }

    /**
     * Before v47: the PSCell's 28 under the primary cell's key, slot records by half the PHY number, no records of the
     * group. Its cells' MAC rates go out by index; the primary cell keeps only its own.
     */
    @Test
    fun anOlderHelperGivesTheGroupsRatesOnly() {
        fun words(vararg of: Int) = of.joinToString("") { v -> (0..3).joinToString("") { "%02x".format(v shr (8 * it) and 0xFF) } }
        val halved = words(1_000) + words(1_485, 388_368, 19_490, 48, 592, 779, 66, 0, 1_486, 2_206, 125, 185_227, 2) +
            words(7_000, 700_000, 170_000, 0, 0, 0, 7_000, 0, 7_000, 14_000, 500, 789_000, 2)
        val rates = "0d000000740501004e9d2400978700003dfd0400" + "000000000000000000" + "010000000000000000" + "000000000000000000".repeat(6) +
            "01f2540000999a0700" + "010000000090ef0700" + "010000000063d70700" + "01e9280000833e0800"
        val diag = read(
            master + mapOf(
                SdmRaw.key(0x82, 28) to item(downlink(3, 1, 0, 15)), SdmRaw.key(0x83, 8) to item(halved), SdmRaw.key(0x81, 13) to item(rates),
            ),
        ).diag!!
        assertEquals(2, diag.nr.size)
        assertFalse(diag.nr.any { it.scg })
        assertNull(diag.nr[0].cqi)
        assertEquals(185.227, diag.nr[0].dlPhyMbps!!, 1e-9)
        assertNull(diag.nr[1].dlPhyMbps)
        assertEquals(listOf(8, 9, 10, 11), diag.nrUnnamed.map { it.index })
        assertEquals(listOf(498.329, 520.08, 513.891, 540.291), diag.nrUnnamed.map { it.downMbps })
        assertEquals(21.746, diag.nrUnnamed.first().upMbps, 1e-9)

        // An index of no secondary group's SCell (13 keeps a released SCell's): the carriers keep their records.
        val released = "0d000000740501004e9d2400978700003dfd0400" + "000000000000000000" + "010000000000000000" + "010000000000000000"
        val kept = read(master + mapOf(SdmRaw.key(0x83, 8) to item(halved), SdmRaw.key(0x81, 13) to item(released))).diag!!
        assertEquals(listOf(2), kept.nrUnnamed.map { it.index })
        assertEquals(789.0, kept.nr[1].dlPhyMbps!!, 1e-9)
    }

    /** The PSCell's access (SSB 29) leaves the primary cell the timing advance of its own. */
    @Test
    fun thePscellsAccessIsNotThePrimaryCells() {
        // Attempt, preamble 50 on SSB 0, TA 1; then the PSCell's on SSB 29, TA 3.
        fun access(ssb: Int, ta: Int) = "14000000" + "02000000" + "01000000" + "32000000" + "%02x000000".format(ssb) + "b1ffffff" + "09e00000" + "%02x000000".format(ta) + "10000000" + "01"
        val rach = SdmRaw.key(0x81, 20)
        val state = SdmState()
        fun ta(at: Long, ssb: Int, ta: Int, rachAt: Long, up: Boolean) =
            read(master + (if (up) secondary else emptyMap()) + (rach to item(access(ssb, ta), (at - rachAt).toInt())), at, state).diag!!.nrTimingAdvance
        assertEquals(1, ta(100_300, 0, 1, 100_000, up = false))
        assertEquals(1, ta(101_300, 0, 1, 100_000, up = false))
        assertEquals(1, ta(102_000, 29, 3, 101_700, up = false))
        assertEquals(1, ta(110_000, 29, 3, 101_700, up = true))
        // A later access of the primary cell does not count for a moment before it.
        assertEquals(7, ta(200_000, 0, 7, 190_000, up = true))
        assertEquals(1, ta(110_000, 29, 3, 101_700, up = true))
        // A copy of the state decides alike and leaves it unchanged.
        assertEquals(1, read(master + secondary + (rach to item(access(29, 3), 8_300)), 110_000, state.copy()).diag!!.nrTimingAdvance)
        // Known to be the PSCell's only: none.
        assertNull(read(master + secondary + (rach to item(access(29, 3), 8_300)), 110_000, SdmState()).diag!!.nrTimingAdvance)
    }

    private val SimRadio.secondary get() = cells.filter { it.role == CellRole.SECONDARY }
}
