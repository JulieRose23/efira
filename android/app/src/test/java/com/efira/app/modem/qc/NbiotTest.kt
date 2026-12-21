package com.efira.app.modem.qc

import com.efira.app.modem.CellRole
import com.efira.app.modem.NetworkMode
import com.efira.app.modem.RachResult
import com.efira.app.modem.RachTracker
import com.efira.app.modem.Rat
import com.efira.app.modem.sampleOf
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Unit tests for NB-IoT (Cat-NB1/NB2) and Cat-M1 / eMTC parsing, JSON roundtrip, RACH, L3/MIB, trace and samples. */
class NbiotTest {
    private fun put16(b: ByteArray, at: Int, v: Int) {
        b[at] = (v and 0xFF).toByte()
        b[at + 1] = ((v ushr 8) and 0xFF).toByte()
    }

    private fun put32(b: ByteArray, at: Int, v: Int) {
        put16(b, at, v)
        put16(b, at + 2, v ushr 16)
    }

    private fun setBits(b: ByteArray, off: Int, w: Int, v: Int) {
        for (i in 0 until w) {
            val pos = off + i
            val bit = 1 shl (pos and 7)
            if (((v ushr i) and 1) != 0) b[pos ushr 3] = (b[pos ushr 3].toInt() or bit).toByte()
            else b[pos ushr 3] = (b[pos ushr 3].toInt() and bit.inv()).toByte()
        }
    }

    @Test
    fun diagStatsRoundtripAndPciMasking() {
        val raw = """
            {"ms":1000,"carriers":[{"slot":0,"earfcn":1850,"pci":100,"state":2,"tb":2,"mbps":0.05,"mbps_sched":0.05,"ce_mode":"B","dl_rep":16.0,"nb_idx":4}],
             "nbiot":{"earfcn":3740,"ul_earfcn":21740,"pci":215,"op":"Guard-Band","bw":10.0,"tx":2,"scs":15.0,"ab":true,"srxlev":25,"rank":-96,"ta":37,
              "rsrp":-101.0,"rsrq":-10.0,"rssi":-84.0,"snr":12.25,"rsrp_rx":[-102.0,-98.0],"snr_rx":[8.5,12.25],
              "cells":[[3740,300,-110.0,-14.0,-90.0,-105]],
              "dl":{"tb":2,"kbps":1.0,"kbps_sched":2.0,"bler":50.0,"ibler":50.0,"mcs":7.0},
              "ul":{"tb":2,"kbps":0.68,"kbps_phy":1.36,"bler":50.0,"mcs":10.0,"ru":4.0,"rep":4.0,"tones":6,"tx":19.5,"phr":3.5,"ack":100.0,"nack":0.0},
              "dci":{"n0":1,"n1":1,"dci_rep_n0":2.0,"dci_rep_n1":1.0,"dl_rep":16.0,"ul_rep":8.0},
              "rach":{"ecl":1,"cp":"Long","rep":8,"ra_rnti":12,"tx":15.0,"actual_tx":16.5,"msg3_mcs":4,"msg3_delay":2,"msg3_tones":3,"ok":true}}}
        """.trimIndent()
        val parsed = DiagStats.parse(JSONObject(raw))
        val c = parsed.carriers.single()
        assertEquals("B", c.ceMode)
        assertEquals(16.0, c.dlRepetitions!!, 1e-6)
        assertEquals(4, c.narrowband)

        val nb = parsed.nbiot!!
        assertEquals(3740L, nb.earfcn)
        assertEquals(215, nb.pci)
        assertEquals("Guard-Band", nb.operationMode)
        assertEquals(12.25, nb.snr!!, 1e-6)
        assertEquals(1.0, nb.downlink!!.kbps, 1e-6)
        assertEquals(0.68, nb.uplink!!.kbps, 1e-6)
        assertEquals(6, nb.uplink!!.tones)
        assertEquals(16.0, nb.dci!!.dlRepetitions!!, 1e-6)
        assertEquals(true, nb.rach!!.passed)

        // Exact roundtrip
        val back = DiagStats.parse(JSONObject(parsed.toJson().toString()))
        assertEquals(parsed, back)

        // Anonymous PCI masking covers both serving PCI and neighbour PCIs
        val masked = DiagStats.parse(JSONObject(parsed.toJson { _, pci -> (pci + 50) % 504 }.toString()))
        assertEquals(150, masked.carriers.single().pci)
        assertEquals(265, masked.nbiot!!.pci)
        assertEquals(350, masked.nbiot!!.cells.single().pci)
    }

    @Test
    fun nbiotAndCatM1RachLogsAndTracker() {
        val tracker = RachTracker()

        // NB-IoT MSG1 (0xB240 v3)
        val m1 = ByteArray(24)
        m1[0] = 3
        setBits(m1, 56, 3, 2) // ECL 2
        setBits(m1, 64, 6, 14) // SC index
        setBits(m1, 70, 6, 3) // SC offset
        setBits(m1, 84, 7, 15) // 16 reps
        put16(m1, 12, 9) // RA-RNTI
        put16(m1, 14, (5 shl 12) or 100) // sent 100.5
        put16(m1, 20, 150) // 15.0 dBm
        put16(m1, 22, 165) // 16.5 dBm
        val msg1 = RachLogs.parse(1, 1000, 1, RachLogs.NB_ML1_MSG1, m1) as RachMsg1
        assertTrue(msg1.nbiot)
        assertEquals(2, msg1.ceLevel)
        assertEquals(16, msg1.repetitions)
        assertEquals(165, msg1.powerTenths)
        assertEquals(RadioTick(100, 5), msg1.sent)

        // NB-IoT MSG2 (0xB241 v1)
        val m2 = ByteArray(12)
        m2[0] = 1
        setBits(m2, 38, 16, 0x1234)
        setBits(m2, 54, 1, 1) // TA included
        put16(m2, 8, 42)
        put16(m2, 10, (9 shl 12) or 100) // 100.9
        val msg2 = RachLogs.parse(2, 1010, 1, RachLogs.NB_ML1_MSG2, m2) as RachMsg2
        assertEquals(42, msg2.timingAdvance)
        assertEquals(0x1234, msg2.temporaryRnti)

        // NB-IoT MSG3 (0xB242 v2)
        val m3 = ByteArray(10)
        m3[0] = 2
        setBits(m3, 39, 4, 3) // 3 tones
        setBits(m3, 43, 6, 12) // SC 12
        setBits(m3, 51, 3, 2) // repIdx 2 -> 4 reps
        setBits(m3, 54, 3, 4) // MCS 4
        setBits(m3, 64, 10, 101)
        setBits(m3, 74, 4, 7)
        val msg3 = RachLogs.parse(3, 1020, 1, RachLogs.NB_ML1_MSG3, m3) as RachMsg3
        assertTrue(msg3.nbiot)
        assertEquals(4, msg3.repetitions)
        assertEquals(3, msg3.rbCount)
        assertEquals(4, msg3.mcs)

        // NB-IoT MSG4 (0xB243 v2 PASS)
        val m4 = ByteArray(12)
        m4[0] = 2
        setBits(m4, 42, 10, 103)
        setBits(m4, 52, 4, 2)
        setBits(m4, 56, 1, 1)
        val msg4 = RachLogs.parse(4, 1030, 1, RachLogs.NB_ML1_MSG4, m4) as RachMsg4
        assertEquals(true, msg4.passed)

        listOf(msg1, msg2, msg3, msg4).forEach(tracker::on)
        val access = tracker.of(0).single()
        assertEquals(RachResult.SUCCESS, access.result)
        assertTrue(access.last!!.nbiot)
        assertEquals(2, access.last!!.ceLevel)
        assertEquals(16, access.last!!.repetitions)
        assertEquals(4, access.last!!.msg3Repetitions)
        assertTrue(access.last!!.closed)

        // Cat-M1 0xB167 v7 + 0xB168 v1 (TA on & off) + 0xB169 v3
        val cm1 = ByteArray(28)
        cm1[0] = 7
        setBits(cm1, 32, 1, 1) // CAT-M1 PRACH
        setBits(cm1, 33, 6, 19) // preamble 19
        setBits(cm1, 176, 2, 1) // CE level 1
        setBits(cm1, 178, 8, 20) // actual TX 20 dBm
        cm1[24] = 8 // 8 repetitions
        val parsedCm1 = RachLogs.parse(5, 2000, 1, RachLogs.ML1_MSG1, cm1) as RachMsg1
        assertTrue(parsedCm1.catM1)
        assertEquals(19, parsedCm1.preamble)
        assertEquals(1, parsedCm1.ceLevel)
        assertEquals(8, parsedCm1.repetitions)
        assertEquals(20, parsedCm1.actualTxPower)

        val cm2Off = ByteArray(12); cm2Off[0] = 1; put16(cm2Off, 6, 55); cm2Off[8] = 0
        assertNull((RachLogs.parse(6, 2010, 1, RachLogs.ML1_MSG2, cm2Off) as RachMsg2).timingAdvance)
        val cm2On = ByteArray(12); cm2On[0] = 1; put16(cm2On, 6, 55); cm2On[8] = 1
        assertEquals(55, (RachLogs.parse(7, 2015, 1, RachLogs.ML1_MSG2, cm2On) as RachMsg2).timingAdvance)

        val cm3 = ByteArray(16); cm3[0] = 3; setBits(cm3, 96, 12, 32)
        assertEquals(32, (RachLogs.parse(8, 2020, 1, RachLogs.ML1_MSG3, cm3) as RachMsg3).repetitions)
    }

    @Test
    fun nbiotMibAndRrcNaming() {
        // 0xB0C1 v18 NB-IoT MIB (22 bytes, Op Mode 1 = In-Band Diff-PCI)
        val mib = ByteArray(22)
        mib[0] = 18
        put16(mib, 1, 215)
        put32(mib, 3, 3740)
        put16(mib, 7, 512)
        mib[9] = 8 // SFN MSB4
        mib[10] = 2 // HSFN LSB2
        mib[11] = 4 // SIB1 sched
        mib[12] = 7 // value tag
        mib[13] = 1 // AB enabled
        mib[14] = 1 // In-Band Diff-PCI
        mib[15] = 1 // CRS ports = 4
        mib[16] = 2 // Raster offset = +2.5 kHz
        mib[17] = 2 // 2 TX antennas
        mib[18] = 1 // Additional Tx SIB1
        mib[19] = 0
        mib[20] = 1
        mib[21] = 3

        val msg = L3.parse(1, 0, 1, L3.LTE_MIB_LOG, mib)!!
        assertEquals("BCCH-BCH-NB", msg.channel)
        assertEquals("Master Information Block-NB", msg.name)
        assertEquals(215, msg.pci)
        assertEquals(3740, msg.arfcn)

        val fields = L3.mibLogFields(mib)!!
        val map = fields.children.associate { it.name to it.value }
        assertEquals("In-Band Diff-PCI", map["Operation Mode"])
        assertEquals("4", map["CRS Ports"])
        assertEquals("+2.5 kHz", map["Channel Raster Offset"])
        assertEquals("2", map["Num TX Antennas"])
        assertEquals("true", map["Additional Transmission SIB1"])

        val masked = L3.bareMib(mib) { 99 }!!
        assertEquals(22, masked.size)
        assertEquals(99, L3.mibLog(masked)!!.pci)

        // NB-IoT RRC channel message naming (TS 36.331 §6.7.2)
        assertEquals("Master Information Block-NB", L3.lteRrcMessage(1, 0, 1, "BCCH-BCH-NB", byteArrayOf(0), 1, 3740).name)
        assertEquals("System Information-NB", L3.lteRrcMessage(1, 0, 1, "BCCH-DL-SCH-NB", byteArrayOf(0x00), 1, 3740).name)
        assertEquals("System Information Block Type 1-NB", L3.lteRrcMessage(1, 0, 1, "BCCH-DL-SCH-NB", byteArrayOf(0x40), 1, 3740).name)
        assertEquals("Paging-NB", L3.lteRrcMessage(1, 0, 1, "PCCH-NB", byteArrayOf(0x00), 1, 3740).name)
        assertEquals("SCPTM Configuration-NB", L3.lteRrcMessage(1, 0, 1, "SC-MCCH-NB", byteArrayOf(0x00), 1, 3740).name)
        // DL-CCCH-NB: outer 0 + 3-bit index 3 (0011_0000 = 0x30) -> RRC Connection Setup-NB; index 4 (0100_0000 = 0x40) -> Early Data Complete-NB
        assertEquals("RRC Connection Setup-NB", L3.lteRrcMessage(1, 0, 1, "DL-CCCH-NB", byteArrayOf(0x30), 1, 3740).name)
        assertEquals("RRC Early Data Complete-NB", L3.lteRrcMessage(1, 0, 1, "DL-CCCH-NB", byteArrayOf(0x40), 1, 3740).name)
        // UL-CCCH-NB: outer 0 + 2-bit index 1 (0010_0000 = 0x20) -> Request-NB; index 3 (0110_0000 = 0x60) -> Early Data Request-NB
        assertEquals("RRC Connection Request-NB", L3.lteRrcMessage(1, 0, 1, "UL-CCCH-NB", byteArrayOf(0x20), 1, 3740).name)
        assertEquals("RRC Early Data Request-NB", L3.lteRrcMessage(1, 0, 1, "UL-CCCH-NB", byteArrayOf(0x60), 1, 3740).name)
        // DL-DCCH-NB: outer 0 + 3-bit index 1 (0001_0000 = 0x10) -> Reconfiguration-NB; index 2 (0010_0000 = 0x20) -> Release-NB
        assertEquals("RRC Connection Reconfiguration-NB", L3.lteRrcMessage(1, 0, 1, "DL-DCCH-NB", byteArrayOf(0x10), 1, 3740).name)
        assertEquals("RRC Connection Release-NB", L3.lteRrcMessage(1, 0, 1, "DL-DCCH-NB", byteArrayOf(0x20), 1, 3740).name)
        // UL-DCCH-NB: outer 0 + 4-bit index 2 (0001_0000 = 0x10) -> Setup Complete-NB; index 9 (0100_1000 = 0x48) -> PUR Configuration Request-NB
        assertEquals("RRC Connection Setup Complete-NB", L3.lteRrcMessage(1, 0, 1, "UL-DCCH-NB", byteArrayOf(0x10), 1, 3740).name)
        assertEquals("PUR Configuration Request-NB", L3.lteRrcMessage(1, 0, 1, "UL-DCCH-NB", byteArrayOf(0x48), 1, 3740).name)
    }

    @Test
    fun iphoneTraceAndSampleFallbackForNbiot() {
        val stats = DiagStats(
            windowMs = 1000,
            carriers = emptyList(),
            nbiot = DiagNbiot(
                earfcn = 3740, pci = 215, operationMode = "Standalone", timingAdvance = 14,
                rsrp = -105.0, rsrq = -11.0, rssi = -89.0, snr = 6.5,
                cells = listOf(NbiotCellMeas(3740, 301, -112.0, -14.0, -94.0, -110)),
                downlink = NbiotDownlink(2, 12.5, 15.0, 10.0, 5.0, 7.0),
                uplink = NbiotUplink(1, 4.0, 4.0, 0.0, 6.0, 4.0, 2.0, 3, 18.0, 5.0, null, null),
                dci = NbiotDci(1, 2, 1.0, 1.0, 8.0, 2.0),
            ),
        )
        val sim = IphoneTrace.sim(0, stats, emptyMap())
        assertNotNull(sim)
        assertEquals(NetworkMode.LTE, sim!!.mode)
        assertEquals(2, sim.cells.size)
        val primary = sim.cells.first { it.role == CellRole.PRIMARY }
        assertEquals(Rat.LTE, primary.rat)
        assertEquals(215, primary.pci)
        assertEquals(200, primary.bandwidthKhz)
        assertEquals(14, primary.timingAdvance)

        val sample = sampleOf(5000L, sim)!!
        assertEquals(-105.0, sample.rsrp!!, 1e-6)
        assertEquals(6.5, sample.sinr!!, 1e-6)
        assertEquals(18.0, sample.pusch!!, 1e-6)
        assertEquals(0.0125, sample.down!!, 1e-6)
        assertEquals(0.004, sample.up!!, 1e-6)
        assertEquals(14, sample.ta)
        assertFalse(sim.cells.none { it.role == CellRole.NEIGHBOUR && it.pci == 301 })
    }
}
