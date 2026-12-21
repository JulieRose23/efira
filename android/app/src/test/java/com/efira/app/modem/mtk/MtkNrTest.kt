package com.efira.app.modem.mtk

import com.efira.app.modem.qc.DiagStats
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** MtkNr on bodies built from MtkNrLayouts (newest versions): a PCell on n78 and an SCell on n28. */
class MtkNrTest {
    /** A body of [code] in [version]: [values] by field name, and one value per record for repeated fields. */
    private fun body(code: Int, version: Int, values: Map<String, Long>, records: List<Map<String, Long>> = emptyList()): ByteArray {
        val layout = MtkNrLayouts.LAYOUTS.getValue(code).getValue(version)
        val out = ByteArray(1500)
        out[0] = version.toByte()
        fun put(bit: Int, width: Int, value: Long) {
            for (i in 0 until width) {
                val at = bit + i
                if ((value shr i) and 1L == 1L) out[at / 8] = (out[at / 8].toInt() or (1 shl (at % 8))).toByte()
            }
        }
        for ((name, value) in values) layout.fields[name]?.let { put(it.bit, it.width, value) }
        layout.count?.let { put(it.bit, it.width, records.size.toLong()) }
        records.forEachIndexed { k, record ->
            for ((name, value) in record) layout.fields[name]?.let { put(it.bit + k * layout.stride, it.width, value) }
        }
        return out
    }

    /** A record as the helper stores it: type 0x11, logcode at byte 6, body from byte 20. */
    private fun raw(code: Int, body: ByteArray): ByteArray {
        val head = ByteArray(20)
        head[0] = 0x11
        head[6] = (code and 0xFF).toByte()
        head[7] = (code shr 8).toByte()
        return head + body
    }

    private fun twos(value: Int, width: Int): Long = (value.toLong() and ((1L shl width) - 1))

    @Test
    fun carriersOfAPrimaryCellAndAnScell() {
        val serving = MtkNrLayouts.SERVING
        val records = listOf(
            MtkNr.record(300, raw(serving, body(serving, 6, mapOf("PCI" to 512, "Carrier type" to 0, "SSB_SCS" to 1, "NARFCN" to 641760, "Band" to 78), listOf(
                // Two beams: the second is serving, though the first is stronger.
                mapOf("SSB Index" to 3, "Serving Beam Flag" to 0, "RSRP" to twos(-80, 16), "RSRQ" to twos(-10, 8), "SINR" to twos(20, 8)),
                mapOf("SSB Index" to 5, "Serving Beam Flag" to 1, "RSRP" to twos(-90, 16), "RSRP RX0" to twos(-91, 16), "RSRP RX1" to twos(-93, 16),
                    "RSRQ" to twos(-11, 8), "SINR" to twos(12, 8), "SINR RX0" to twos(11, 8), "SINR RX1" to twos(9, 8)),
            ))))!!,
            MtkNr.record(400, raw(serving, body(serving, 6, mapOf("PCI" to 99, "Carrier type" to 1, "SSB_SCS" to 0, "NARFCN" to 154570, "Band" to 28), listOf(
                mapOf("SSB Index" to 0, "Serving Beam Flag" to 1, "RSRP" to twos(-100, 16), "RSRQ" to twos(-12, 8), "SINR" to twos(5, 8)),
            ))))!!,
            // DCI Stats maps each carrier index to a cell.
            MtkNr.record(200, raw(MtkNrLayouts.DCI, body(MtkNrLayouts.DCI, 10, mapOf("Cell Index" to 0, "Physical Cell ID" to 512, "NARFCN" to 641760,
                "Num of DCI 1_1" to 1500, "Num of DCI 0_1" to 400,
                // Mean RBs per grant, and per slot (empty slots included), which is not used.
                "DL Modulation Order" to 3, "DL Rb Num" to 245, "Avg DL Rb Num" to 180, "Avg DL MCS Index" to 24, "Avg DL Layers" to 3, "UL Rb Num" to 60, "Avg UL Rb Num" to 12,
                "Avg UL MCS Index" to 15, "UL Modulation Order" to 3))))!!,
            MtkNr.record(200, raw(MtkNrLayouts.DCI, body(MtkNrLayouts.DCI, 10, mapOf("Cell Index" to 1, "Physical Cell ID" to 99, "NARFCN" to 154570,
                "Num of DCI 1_1" to 200, "DL Modulation Order" to 2, "DL Rb Num" to 50, "Avg DL MCS Index" to 17, "Avg DL Layers" to 1))))!!,
            MtkNr.record(100, raw(MtkNrLayouts.PDSCH, body(MtkNrLayouts.PDSCH, 13, mapOf("Carrier Index" to 0, "DL BLER" to 10,
                "MIMO PDSCH Throughput0" to 37_500, "MIMO PDSCH Throughput1" to 12_500, "DL TB0 Size" to 28_000, "DL TB1 Size" to 9_000, "Total DL Assign Num" to 1500))))!!,
            MtkNr.record(100, raw(MtkNrLayouts.PDSCH, body(MtkNrLayouts.PDSCH, 13, mapOf("Carrier Index" to 1, "DL BLER" to 5, "MIMO PDSCH Throughput0" to 5_000))))!!,
            MtkNr.record(100, raw(MtkNrLayouts.CSI, body(MtkNrLayouts.CSI, 7, emptyMap(), listOf(
                mapOf("Carrier Index" to 0, "WB CQI0 Valid" to 1, "WB CQI0 Value" to 13, "RI Valid" to 1, "RI Value" to 3),
                mapOf("Carrier Index" to 1, "WB CQI0 Valid" to 1, "WB CQI0 Value" to 9, "RI Valid" to 0, "RI Value" to 1),
            ))))!!,
            MtkNr.record(100, raw(MtkNrLayouts.UL, body(MtkNrLayouts.UL, 14, mapOf("Carrier Index" to 0, "UL BLER" to 8, "UL throughput" to 3_125, "Total UL Assignment num" to 400))))!!,
            // Too old to count as current.
            MtkNr.record(5_000, raw(MtkNrLayouts.PDSCH, body(MtkNrLayouts.PDSCH, 13, mapOf("Carrier Index" to 0, "MIMO PDSCH Throughput0" to 1))))!!,
        )
        val json = MtkNr.statistics(records)!!
        val stats = DiagStats.parse(JSONObject(json.toString()))
        assertEquals(2, stats.nr.size)
        val p = stats.nr[0]
        assertEquals(true, p.pcell)
        assertEquals(512, p.pci)
        assertEquals(641760L, p.arfcn)
        assertEquals(78, p.band)
        assertEquals(30, p.scsKhz)
        // The serving beam's levels, not the strongest one's.
        assertEquals(5, p.ssb)
        assertEquals(-90.0, p.rsrp!!, 0.0)
        assertEquals(-11.0, p.rsrq!!, 0.0)
        assertEquals(12.0, p.sinr!!, 0.0)
        assertEquals(listOf(-91.0, -93.0), p.rsrpRx)
        assertEquals(13, p.cqi)
        assertEquals(4, p.ri)
        // The rate counts passed blocks; all scheduled ones: 37 000 bytes × 1500.
        assertEquals(444.0, p.dlPhyMbps!!, 1e-9)
        assertEquals(400.0, p.dlMacMbps!!, 1e-9)
        assertEquals(10.0, p.bler!!, 0.0)
        assertEquals(245.0, p.rbs!!, 0.0)
        assertEquals(24.0, p.mcs!!, 0.0)
        assertEquals(4.0, p.layers!!, 0.0)
        assertEquals("256QAM", p.modulation)
        // 25 Mbit/s passed at 8 % BLER.
        assertEquals(25 / 0.92, p.ulMbps!!, 1e-9)
        assertEquals(25.0, p.ulMacMbps!!, 1e-9)
        assertEquals(8.0, p.ulBler!!, 0.0)
        assertEquals(60.0, p.ulRbs!!, 0.0)
        assertEquals("64QAM", p.ulModulation)
        assertEquals(1500.0, p.dlGrants!!, 0.0)
        val s = stats.nr[1]
        assertEquals(false, s.pcell)
        assertEquals(99, s.pci)
        assertEquals(28, s.band)
        assertEquals(-100.0, s.rsrp!!, 0.0)
        assertEquals(9, s.cqi)
        // Its RI is flagged invalid.
        assertNull(s.ri)
        assertEquals(40.0, s.dlMacMbps!!, 1e-9)
        assertEquals(40 / 0.95, s.dlPhyMbps!!, 1e-9)
        assertEquals(2.0, s.layers!!, 0.0)
        assertTrue(stats.nrRatesByCarrier)
    }

    @Test
    fun recordsOfOtherKindsOrVersionsGiveNothing() {
        assertNull(MtkNr.record(0, byteArrayOf(0x15, 0, 0, 0, 0, 0, 1, 0x90.toByte())))
        // A version without a known layout.
        val unknown = ByteArray(200).also { it[0] = 99 }
        assertNull(MtkNr.serving(unknown))
        assertNull(MtkNr.statistics(listOf(MtkNr.Record(MtkNrLayouts.SERVING, 0, unknown))))
    }

    @Test
    fun aCarrierNarrowerThanItsBandwidthPartTakesThePartsWidth() {
        // NL1 Physical Configuration v23 of a Dimensity 1050 on T-Mobile n41 (SA, PCI 464): carrier bandwidth 0 (5 MHz) beside
        // the active BWP 1 of 273 RBs, bandwidth code 11 (100 MHz). The record as the helper stored it.
        val hex = "11a80100180a149029b215908634c2799401d4fd17003a03aeef470a6d8000220600000089000000000000001ce807031ce8470a" +
            "09190300000000008eff0000000000003809000001000000000000000000000000000000000000000000000000000000000000000000" +
            "000089220000091000040b000000011000040f00000001100004911a00000810000838015201000000000000000000000000000000009000" +
            "b0ff01151c0028d000010000000000000000000000000000000000000000000000000100d0533200000041910001050050530000000041e1" +
            "21003900d0532d00000041e921003d005053000000000000000001000000000000000110310b000000004b0400000110310b000000004b04" +
            "0000a0500c20a0502c20a0504c20a0506c20a0508c20a050ac20000000000000000001"
        val record = MtkNr.record(0, ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() })!!
        val primary = MtkNr.configs(record.body).single()
        assertEquals(464, primary.pci)
        assertEquals(520110L, primary.arfcn)
        assertEquals(100, primary.bandwidthMhz)
        assertEquals(1, primary.bwp)
    }

    @Test
    fun csiReportVersionOneReadsCqiAndRank() {
        // Real 0x9015 v1 body from a Dimensity 800U (n78 60 MHz): 2 reports, first invalid, second CQI 12, RI 2 (rank
        // 3).
        val hex = "01020000681e12000000000000000000000000000000000000000000000000000000000069520ac9a0c02280" +
            "000000000000000000000000000000000000000000000000"
        val reports = MtkNr.csi(ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() })
        assertEquals(2, reports.size)
        assertNull(reports[0].cqi)
        assertNull(reports[0].rank)
        assertEquals(0, reports[1].carrier)
        assertEquals(12, reports[1].cqi)
        assertEquals(3, reports[1].rank)
        // A later report with CQI/RI invalid (e.g. a beam report) must not wipe out an earlier valid CQI/RI in the same window.
        val invalid = hex.substring(0, 72) + hex.substring(8, 72)
        val hexBytes = { s: String -> ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() } }
        val serving = MtkNrLayouts.SERVING
        val stats = DiagStats.parse(MtkNr.statistics(listOf(
            MtkNr.record(300, raw(serving, body(serving, 6, mapOf("PCI" to 239, "Carrier type" to 0, "SSB_SCS" to 1, "NARFCN" to 628416, "Band" to 78), listOf(
                mapOf("SSB Index" to 4, "Serving Beam Flag" to 1, "RSRP" to twos(-70, 16), "RSRQ" to twos(-3, 8), "SINR" to twos(28, 8)),
            ))))!!,
            MtkNr.record(200, raw(MtkNrLayouts.CSI, hexBytes(hex)))!!,
            MtkNr.record(100, raw(MtkNrLayouts.CSI, hexBytes(invalid)))!!,
        ))!!)
        assertEquals(12, stats.nr.single().cqi)
        assertEquals(3, stats.nr.single().ri)
    }

    @Test
    fun sdapIsNoPdcpRate() {
        // Real Dimensity 8500 Ultra payloads: 0x90ED v2 (SDAP DL) = 516208 bit/s, 0x90EE v1 (SDAP UL) = 361800 bit/s.
        // SDAP is not PDCP: without PDCP records the layer rates stay empty.
        val serving = MtkNrLayouts.SERVING
        val records = listOf(
            MtkNr.record(100, raw(serving, body(serving, 6, mapOf("PCI" to 512, "Carrier type" to 0, "SSB_SCS" to 1, "NARFCN" to 641760, "Band" to 78), listOf(
                mapOf("SSB Index" to 0, "Serving Beam Flag" to 1, "RSRP" to twos(-88, 16), "RSRQ" to twos(-10, 8), "SINR" to twos(15, 8)),
            ))))!!,
            MtkNr.record(50, raw(SDAP_DL, hex("020000000000000070e0070000000000")))!!,
            MtkNr.record(50, raw(SDAP_UL, hex("0100000048850500")))!!,
        )
        val stats = DiagStats.parse(MtkNr.statistics(records)!!)
        assertEquals(1, stats.nr.size)
        assertNull(stats.nrLayers)
        assertTrue(SDAP_DL !in MtkNr.CODES && SDAP_UL !in MtkNr.CODES)
    }

    @Test
    fun rrcMeasurementAddsNoNeighbour() {
        // Real records of an NSA n78 carrier (628416, PCI 239): 0x9101 v2 lists intra cells 237, 238 and, as its last
        // entry, 397 at raw 126/87/47, a cell no L1 neighbour record measured; the L1 0x9002 v1 of 149 ms before.
        val rrc = MtkNr.Record(NRRC_MEAS_INFO, 0, hex("0200ef00c0960900595b6b000001030000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000ed00402920000000ee00391e150000008d017e572f000000"), protocol = 1)
        val l1 = MtkNr.Record(MtkIcdLayouts.NR_NEIGHBOUR, 149, hex("01c09609203c000001000000ee08000093ff93ff93ff0000ddddd800b7ffb7ffbbff0000f2f2ee0001000000ed040000a0ff9bffa0ff0000e6e5e600bbffb7ffbbff0000f9f7f90001000000ed000000a5ff9fffa5ff0000eae9ea00bbffb7ffbbff0000f9f7f90001000000ed0c00009eff98ff9eff0000e4e1e400bbffb7ffbbff0000f8f5f80001000000ed0800009bff95ff9bff0000e1dfe100bbffb7ffbbff0000f7f4f70001000000ee1400009dff9bff9dff0000e4e4e200bbffb7ffbbff0000eeeeec0001000000ee0c000097ff97ff94ff0000e0e0da00b7ffb7ffbbff0000f5f5ed0001000000ee08000093ff93ff93ff0000ddddd900b7ffb7ffbbff0000f2f2ee0001000000ed040000a1ff9bffa1ff0000e6e5e600bbffb7ffbbff0000f9f7f90001000000ed000000a5ff9fffa5ff0000eae9ea00bbffb7ffbbff0000f9f7f90001000000ed0c00009eff98ff9eff0000e4e1e400bbffb7ffbbff0000f8f6f80001000000ed0800009bff96ff9bff0000e1dfe100bbffb7ffbbff0000f7f4f70001000000ee1400009dff9bff9dff0000e4e4e200bbffb7ffbbff0000eeeeec0001000000ee0c000097ff97ff94ff0000e0e0da00b7ffb7ffbbff0000f5f5ed0001000000ee08000094ff94ff93ff0000ddddd800b7ffb7ffbbff0000f2f2ee00"), protocol = 1)
        val beams = MtkNr.beams(listOf(l1, rrc))!!
        assertEquals(MtkNr.beams(listOf(l1)).toString(), beams.toString())
        for (i in 0 until beams.length()) {
            val row = beams.getJSONArray(i)
            assertTrue(row.toString(), row.getInt(1) != 397 && !row.isNull(2))
        }
        // Alone it yields nothing: neither serving levels nor neighbours.
        assertNull(MtkNr.beams(listOf(rrc)))
        assertNull(MtkNr.statistics(listOf(rrc)))
    }

    @Test
    fun rrcMeasurementAddsNoCarrier() {
        // Real records of an SA n41 PCell (464 on 520110, L1 0x9001 v5) and the SCell's 0x9101 v2 of 181 ms before
        // (ServIndex 1, 464 on 502110, Serv SINR raw 127, valid 0, intra cell 462). L1 reports no SCell here, so
        // only the PCell is a carrier and nothing is heard on 502110.
        val pcell = MtkNr.Record(MtkNrLayouts.SERVING, 0, hex("05d08100aeef470a140000002e1d000005010000c4ffc3ffc4ff0000f6f6f600ceffceffceff0000201c20002e1d000003000000c1ffbaffc1ff0000f6f6f600cbffc4ffcbff00001b121b002e1d000004000000b9ffb3ffb9ff0000f6f5f600c4ffbeffc4ff0000150615002e1d000001000000b0ffb0ffaeff0000f5f5f500bcffbcffb9ff00000d090d002e1d000002000000b6ffb3ffb6ff0000f6f5f600c0ffbeffc0ff0000170c17002e1d000000000000b1ffb1ffb0ff0000f6f4f600bdffbdffbbff00000d030d00301d000005010000c5ffc3ffc5ff0000f6f6f600d0ffcdffd0ff0000201c2000301d000003000000c1ffbbffc1ff0000f6f6f600ccffc6ffccff00001b131b00301d000004000000baffb4ffbaff0000f6f5f600c5ffc0ffc5ff000015081500301d000001000000b1ffb1ffb0ff0000f6f5f600bdffbdffbbff00000e0a0e00301d000002000000b5ffb3ffb5ff0000f6f5f600c0ffbeffc0ff0000150b1500301d000000000000b0ffb0ffafff0000f5f4f500bdffbdffbbff00000a030a00321d000005010000c5ffc3ffc5ff0000f6f6f600d0ffcdffd0ff0000201c2000321d000003000000c1ffbcffc1ff0000f6f6f600ccffc7ffccff00001c141c00321d000004000000baffb5ffbaff0000f6f5f600c5ffc0ffc5ff000015091500321d000001000000b2ffb2ffb0ff0000f6f5f600bdffbdffbbff00000e0b0e00321d000002000000b5ffb2ffb5ff0000f6f5f600c0ffbdffc0ff0000150b1500321d000000000000b1ffb1ffafff0000f5f4f500bdffbdffbaff00000a030a00341d000005010000c5ffc2ffc5ff0000f6f6f600cfffcdffcfff0000211c2100341d000003000000c1ffbdffc1ff0000f6f6f600ccffc8ffccff00001c141c00"), protocol = 1)
        val rrc = MtkNr.Record(NRRC_MEAS_INFO, 181, hex("0201d0015ea907005c417f000000010000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000ce01433626000000"), protocol = 1)
        val stats = MtkNr.statistics(listOf(pcell, rrc))!!
        val nr = stats.getJSONArray("nr")
        assertEquals(1, nr.length())
        val c = nr.getJSONObject(0)
        assertEquals("0 520110 32.0", "${c.getInt("cc")} ${c.getLong("arfcn")} ${c.getDouble("sinr")}")
        val beams = stats.getJSONArray("nr_nb")
        for (i in 0 until beams.length()) assertEquals(520110L, beams.getJSONArray(i).getLong(0))
        assertEquals(MtkNr.statistics(listOf(pcell)).toString(), stats.toString())
    }

    private fun hex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    private companion object {
        /** NRRC Measurement Info: logged by the modem, not read. */
        const val NRRC_MEAS_INFO = 0x9101

        /** NL2 SDAP Throughput DL / UL: logged by the modem, not read. */
        const val SDAP_DL = 0x90ED
        const val SDAP_UL = 0x90EE
    }
}
