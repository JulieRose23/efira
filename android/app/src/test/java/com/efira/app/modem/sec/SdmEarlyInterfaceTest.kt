package com.efira.app.modem.sec

import com.efira.app.modem.CellRole
import com.efira.app.modem.NetworkMode
import com.efira.app.modem.Rat
import com.efira.app.modem.Reading
import com.efira.app.modem.qc.QcLogRaw
import com.efira.app.modem.qc.RachAttemptEnd
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

/** LTE items of interface versions before 5.15 (Exynos phones before the 5123), laid out per version. */
class SdmEarlyInterfaceTest {
    private class Out {
        val stream = ByteArrayOutputStream()
        fun u8(v: Int) = apply { stream.write(v and 0xFF) }
        fun u16(v: Int) = apply { u8(v); u8(v shr 8) }
        fun u32(v: Int) = apply { u16(v); u16(v shr 16) }
        fun zeros(n: Int) = apply { repeat(n) { u8(0) } }
        fun bytes() = stream.toByteArray()
    }

    private fun item(bytes: ByteArray) = SdmItem(100, bytes)

    /** Basic information with the older technology numbering: 6 is LTE. */
    private fun basic(rat: Int) = Out().u8(rat).u8(0).u8(2).u32(1_815_000_000).u32(1_720_000_000).bytes()

    /** Up to 6.06: EARFCN 16 bits, PCI, RSSI −70.5, a half, RSRP −98.25, RSRQ −6, one LTE neighbour of 19 bytes. */
    private fun cellInfo(): ByteArray = Out()
        .u32(25501).u32(0).u16(1300).u32(99).u16(-7050).u16(0).u32(9825).u32(600).u8(1)
        .u8(0).u16(6400).u32(176).u16(7600).u32(11000).u32(1700).u16(0)
        .bytes()

    /** Up to 4.99: the PCell's EARFCN 16 bits, no uplink fields; one activated SCell of 29 bytes. */
    private fun caInfo(): ByteArray = Out()
        .u8(2).u8(1).u32(1200).u32(300)
        .u16(99).u16(1300).u8(5).u8(3).u8(4).u16(-98).u16(-6).u16(-70).u16(18).u8(2).u8(11).u32(1000).u32(300)
        .u8(1).u8(1).u16(55).u32(6400).u8(3).u8(20).u8(3).u16(-104).u16(-10).u16(-78).u16(6).u8(1).u8(7).u32(200).u32(0)
        .bytes()

    @Test
    fun anInterface4LteReading() {
        // RF: two antennas' RSSI, then transmit power 15 dBm at 4 (8 from 5.13 on).
        val rf = Out().u16(9000).u16(9100).u16(15).u32(0).bytes()
        // Channel quality: two antennas' SINR, CQI 11 and 0, rank 1, PMI 2, a byte; no SCell records.
        val quality = Out().u16(1210).u16(980).u8(11).u8(0).u8(1).u8(2).u8(0).u32(0).bytes()
        val raw = SdmRaw(
            at = 1_000L, icd = 480,
            sims = listOf(
                SdmSimRaw(
                    0, 3, "Test", true,
                    mapOf(
                        SdmRaw.key(0x01, 0x00) to item(basic(6)),
                        SdmRaw.key(0x02, 0x02) to item(cellInfo()),
                        SdmRaw.key(0x02, 0x19) to item(caInfo()),
                        SdmRaw.key(0x02, 0x10) to item(rf),
                        SdmRaw.key(0x02, 0x05) to item(quality),
                    ),
                ),
            ),
        )
        val sim = (SdmDecode.reading(raw, SdmState()) as Reading.Cells).snapshot.sims.single()
        assertEquals(NetworkMode.LTE_CA, sim.mode)
        val primary = sim.primary!!
        assertEquals(1300, primary.arfcn)
        assertEquals(99, primary.pci)
        assertEquals(-98.25, primary.rsrp!!, 1e-9)
        assertEquals(listOf(6400 to 176), sim.cells.filter { it.role == CellRole.NEIGHBOUR }.map { it.arfcn to it.pci })
        val diag = sim.diag!!
        assertEquals(listOf(1300L, 6400L), diag.carriers.map { it.earfcn })
        assertEquals(20.0, diag.carriers[0].bandwidthMhz!!, 1e-9)
        assertEquals(4, diag.carriers[0].transmissionMode)
        assertEquals(10.0, diag.carriers[1].bandwidthMhz!!, 1e-9)
        assertEquals(-104.0, diag.carriers[1].rsrp!!, 1e-9)
        assertEquals(15.0, diag.carriers[0].ulPower!!, 1e-9)
        assertEquals(11.0, diag.carriers[0].cqi0!!, 1e-9)
        assertEquals(listOf(12.1, 9.8), diag.carriers[0].sinrRx)
    }

    @Test
    fun caInfoOfExactly500IsNotRead() {
        assertNull(SdmDecode.caInfo(SdmDecode.Bytes(caInfo()), 500))
        assertEquals(2, SdmDecode.caInfo(SdmDecode.Bytes(caInfo()), 499)!!.size)
    }

    @Test
    fun downlinkBlocksByVersion() {
        fun read(bytes: ByteArray, icd: Int) = SdmDecode.lteDownlink(SdmDecode.Bytes(bytes), icd)
        // 5.03–5.12: BLER 2.5 %, 50 RBs, 64QAM and 16QAM (no MCS); an SCell of 31 bytes: 25 RBs, QPSK.
        val v510 = Out().u32(250).u8(50).u8(6).u8(4).zeros(24).u32(1).u32(0).u8(25).u8(2).u8(0).zeros(24).bytes()
        val pcell = read(v510, 510)[0]!!
        assertEquals(50.0, pcell.rbs!!, 1e-9)
        assertEquals("64QAM / 16QAM", pcell.modulation)
        assertNull(pcell.mcs)
        assertEquals(2.5, pcell.bler!!, 1e-9)
        assertEquals("QPSK", read(v510, 510)[1]!!.modulation)
        // Up to 5.02 the same bytes hold an "MCS level": nothing read but RBs and BLER.
        val v500 = read(v510, 500)[0]!!
        assertNull(v500.modulation)
        assertEquals(50.0, v500.rbs!!, 1e-9)
        // 5.13: a 16-bit RB counter, RBs at 6, MCS 20 and 18 at 7, orders at 9; the SCell from 39.
        val v513 = Out().u32(0).u16(100).u8(80).u8(20).u8(18).u8(8).u8(6).zeros(24).u32(1).u32(0).u16(10).u8(40).u8(9).u8(0).u8(4).u8(0).zeros(24).bytes()
        val p513 = read(v513, 513)
        assertEquals(80.0, p513[0]!!.rbs!!, 1e-9)
        assertEquals(19.0, p513[0]!!.mcs!!, 1e-9)
        assertEquals("256QAM / 64QAM", p513[0]!!.modulation)
        assertEquals(40.0, p513[1]!!.rbs!!, 1e-9)
        // 5.14: the PCell's counter is 32 bits (block 37), its SCells keep 5.13's 35-byte blocks.
        val v514 = Out().u32(0).u32(100).u8(80).u8(20).u8(18).u8(8).u8(6).zeros(24).u32(1).u32(0).u16(10).u8(40).u8(9).u8(0).u8(4).u8(0).zeros(24).bytes()
        val p514 = read(v514, 514)
        assertEquals(80.0, p514[0]!!.rbs!!, 1e-9)
        assertEquals(40.0, p514[1]!!.rbs!!, 1e-9)
        assertEquals("16QAM", p514[1]!!.modulation)
        // Nothing scheduled: no RBs.
        assertNull(read(Out().zeros(40).bytes(), 510).firstOrNull())
    }

    @Test
    fun uplinkBlocksUpTo512() {
        // BLER 1 %, 12 RBs, 16QAM, PUSCH 18.5 dBm, PUCCH 3 dBm, PRACH, SRS, path loss 110.25 dB, RS power 15.2 dBm.
        fun block(order: Int) = Out().u32(100).u8(12).u8(order).u16(1850).u16(300).u16(0).u16(0).u16(11025).u16(1520).zeros(30).bytes()
        val v510 = block(4) + Out().u32(0).bytes()
        val up = SdmDecode.lteUplink(SdmDecode.Bytes(v510), 510)!!
        assertEquals(12.0, up.rbs!!, 1e-9)
        assertEquals("16QAM", up.modulation)
        assertNull(up.mcs)
        assertEquals(18.5, up.power!!, 1e-9)
        assertEquals(1.0, up.bler!!, 1e-9)
        val power = SdmDecode.uplinkPower(SdmDecode.Bytes(v510), 510)!!
        assertEquals(110.25, power.pathloss!!, 1e-9)
        assertEquals(3.0, power.pucch!!, 1e-9)
        assertEquals(15.2, power.rsPower!!, 1e-9)
        // Up to 5.02 byte 5 is not a modulation order.
        assertNull(SdmDecode.lteUplink(SdmDecode.Bytes(v510), 502)!!.modulation)
        // An SCell with an uplink: its 48-byte block after the count.
        val withScell = block(4) + Out().u32(1).bytes() + block(2)
        assertEquals("QPSK", SdmDecode.lteUplinkScells(SdmDecode.Bytes(withScell), 510).single()!!.modulation)
    }

    @Test
    fun channelQualityOfEarlyAndDeactivatedCarriers() {
        // Up to 5.12 two antennas: 9-byte records.
        val early = Out().u16(1210).u16(980).u8(11).u8(0).u8(1).u8(2).u8(0).u32(1).u16(500).u16(-3000).u8(7).u8(0).u8(1).u8(0).u8(0).bytes()
        val q = SdmDecode.channelQuality(SdmDecode.Bytes(early), 480)
        assertEquals(listOf(12.1, 9.8), q[0].sinrRx)
        assertEquals(listOf(5.0), q[1].sinrRx)
        // An SCell record with rank 0 (deactivated) holds nothing measured: left empty, not SINR 0 dB.
        val idle = Out().u16(1210).u16(980).u16(-3000).u16(-3000).u8(11).u8(0).u8(1).u8(2).u8(0).u32(1).u16(0).u16(-3000).u16(-3000).u16(-3000).u8(0).u8(0).u8(0).u8(0).u8(0).bytes()
        val both = SdmDecode.channelQuality(SdmDecode.Bytes(idle), 900)
        assertEquals(listOf(12.1, 9.8), both[0].sinrRx)
        assertTrue(both[1].sinrRx.isEmpty())
        assertNull(both[1].rank)
    }

    @Test
    fun ueAntennasAreACodeUpTo499() {
        // PCell: DL width, prefix, eNB antenna code 1 (two), UE antennas 1, PCI 99, UL width, UL prefix; no SCells.
        val phy = Out().u32(5).u32(0).u32(1).u32(1).u16(99).u32(5).u32(0).u32(0).bytes()
        assertEquals(2, SdmDecode.phyParameters(SdmDecode.Bytes(phy), 480).single().rxAntennas)
        assertEquals(1, SdmDecode.phyParameters(SdmDecode.Bytes(phy), 900).single().rxAntennas)
    }

    @Test
    fun randomAccessAttemptBothLengths() {
        fun attempt(bytes: ByteArray) = SdmDecode.log(QcLogRaw(1, 1_000, 1, SdmRaw.signalCode(0x02, 0x17), bytes), SdmState()) as RachAttemptEnd
        // Up to 6.06 (17 bytes): EARFCN 1300 (16 bits), PCI 99, RA-RNTI 2, 1 preamble, 7 dBm, the grant, C-RNTI, TA 12, success.
        val early = attempt(Out().u16(1300).u16(99).u16(2).u8(1).u8(7).u32(0x123456).u16(0x4321).u16(12).u8(1).bytes())
        assertEquals(1300, early.earfcn)
        assertEquals(99, early.pci)
        assertEquals(12, early.timingAdvance)
        assertEquals(0x4321, early.temporaryRnti)
        assertEquals(0, early.result)
        // From 6.07 (19 bytes): the TA is 16 bits; 0xFFFF without a response is no TA.
        val none = attempt(Out().u32(1300).u16(99).u16(2).u8(1).u8(7).u32(0).u16(0).u16(0xFFFF).u8(0).bytes())
        assertNull(none.timingAdvance)
        assertEquals(1300, none.earfcn)
        val late = attempt(Out().u32(1300).u16(99).u16(0x102).u8(1).u8(7).u32(0).u16(0x4321).u16(300).u8(1).bytes())
        assertEquals(300, late.timingAdvance)
        assertEquals(0x102, late.raRnti)
    }
}
