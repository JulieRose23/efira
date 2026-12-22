package com.efira.app.modem.mtk

import com.efira.app.modem.CellRole
import com.efira.app.modem.NetworkMode
import com.efira.app.modem.RadioCell
import com.efira.app.modem.RadioSnapshot
import com.efira.app.modem.Rat
import com.efira.app.modem.Reading
import com.efira.app.modem.SimRadio
import com.efira.app.modem.SourceKind
import com.efira.app.modem.qc.DiagStats
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Dimensity LTE carriers, neighbours and PUSCH power, on record bodies built from MtkIcdLayouts. */
class MtkIcdTest {
    private fun body(code: Int, version: Int, values: Map<String, Long>, records: List<Map<String, Long>> = emptyList()): ByteArray {
        val layout = MtkIcdLayouts.layout(code, version) ?: MtkNrLayouts.LAYOUTS.getValue(code).getValue(version)
        val out = ByteArray(1500)
        out[0] = version.toByte()
        fun put(bit: Int, width: Int, value: Long) {
            for (i in 0 until width) {
                val at = bit + i
                if ((value shr i) and 1L == 1L) out[at / 8] = (out[at / 8].toInt() or (1 shl (at % 8))).toByte()
            }
        }
        for ((name, value) in values) put(layout.fields.getValue(name).bit, layout.fields.getValue(name).width, value)
        layout.count?.let { put(it.bit, it.width, records.size.toLong()) }
        records.forEachIndexed { k, record -> for ((name, value) in record) layout.fields.getValue(name).let { put(it.bit + k * layout.stride, it.width, value) } }
        return out
    }

    private fun record(code: Int, version: Int, age: Long, values: Map<String, Long>, records: List<Map<String, Long>> = emptyList(), protocol: Int = 0): MtkNr.Record {
        val head = ByteArray(20)
        head[0] = 0x11
        head[4] = (protocol shl 4).toByte()
        head[6] = (code and 0xFF).toByte()
        head[7] = (code shr 8).toByte()
        return MtkNr.record(age, head + body(code, version, values, records))!!
    }

    private fun twos(value: Int, width: Int): Long = value.toLong() and ((1L shl width) - 1)

    private fun lte(protocol: Int = 0) = listOf(
        // Two occasions: the last one counts; a third without a level is skipped.
        record(MtkIcdLayouts.LTE_SERVING, 10, 100, mapOf("PCI" to 245, "Carrier type" to 0, "EARFCN" to 1300), listOf(
            mapOf("RSRP" to twos(-110, 16), "SINR" to twos(1, 8)),
            mapOf("RSRP" to twos(-97, 16), "RSRP RX0" to twos(-98, 16), "RSRP RX1" to twos(-101, 16), "RSRQ" to twos(-11, 8), "SINR" to twos(14, 8), "BAND" to 3, "Dl Bandwidth" to 5),
            mapOf("RSRP" to 0),
        ), protocol),
        record(MtkIcdLayouts.LTE_SERVING, 10, 200, mapOf("PCI" to 12, "Carrier type" to 1, "EARFCN" to 3050), listOf(mapOf("RSRP" to twos(-104, 16), "BAND" to 7, "Dl Bandwidth" to 3)), protocol),
        record(MtkIcdLayouts.LTE_TB0, 4, 50, mapOf("Serving Cell Index" to 0, "MIMO PDSCH Throughput0" to 60_000_000, "DL BLER0" to 8, "DL TB Number0" to 500), protocol = protocol),
        record(MtkIcdLayouts.LTE_TB1, 4, 50, mapOf("Serving Cell Index" to 0, "MIMO PDSCH Throughput1" to 40_000_000, "DL BLER1" to 4, "DL TB Number1" to 400), protocol = protocol),
        record(MtkIcdLayouts.LTE_UL, 5, 50, mapOf("Serving Cell Index" to 0, "UL throughput" to 12_000_000, "UL BLER" to 6), protocol = protocol),
        // Rank in one report, CQI in the next (whose rank field is meaningless).
        record(MtkIcdLayouts.LTE_CSF, 2, 50, emptyMap(), listOf(
            mapOf("Reporting Type" to 2, "Rank Indicator" to 1, "CQI Codeword 0" to 3, "Carrier Index" to 0),
            mapOf("Reporting Type" to 1, "Rank Indicator" to 0, "CQI Codeword 0" to 12, "CQI Codeword 1" to 10, "Carrier Index" to 0),
        ), protocol),
        record(MtkIcdLayouts.LTE_CONFIG, 6, 90_000, mapOf("Serving Cell ID" to 245, "EARFCN" to 1300, "Carrier Index" to 0, "Transmission Mode" to 4), protocol = protocol),
        record(MtkIcdLayouts.LTE_NEIGHBOUR, 6, 3_000, mapOf("EARFCN" to 1300, "occasions" to 1), listOf(
            mapOf("PCI" to 100, "RSRP" to twos(-112, 16), "RSRQ" to twos(-18, 8), "SNR" to twos(-3, 8)),
            mapOf("PCI" to 245, "RSRP" to twos(-97, 16), "RSRQ" to twos(-11, 8)),
            mapOf("PCI" to 301, "RSRP" to twos(-105, 16), "RSRQ" to twos(-15, 8), "SNR" to twos(2, 8)),
        ), protocol),
    )

    @Test
    fun lteCarriers() {
        val stats = DiagStats.parse(JSONObject(MtkLte.statistics(lte())!!.toString()))
        assertEquals(2, stats.carriers.size)
        val p = stats.carriers[0]
        assertEquals(1300L, p.earfcn)
        assertEquals(245, p.pci)
        assertEquals(3, p.band)
        assertEquals(20.0, p.bandwidthMhz!!, 0.0)
        assertEquals(-97.0, p.rsrp!!, 0.0)
        assertEquals(-11.0, p.rsrq!!, 0.0)
        assertEquals(14.0, p.sinr!!, 0.0)
        assertEquals(listOf(-98.0, -101.0), p.rsrpRx)
        // All scheduled blocks: 60 Mbit/s passed at 8 % BLER, 40 at 4 %.
        assertEquals(60 / 0.92 + 40 / 0.96, p.mbps, 1e-9)
        assertEquals(8.0, p.bler!!, 0.0)
        assertEquals(12.0, p.ulMbps!!, 1e-9)
        assertEquals(2, p.rank)
        assertEquals(4, p.transmissionMode)
        assertEquals(7, stats.carriers[1].band)
        // The serving cell is not its own neighbour; strongest first.
        assertEquals(listOf(301, 100), stats.lteNeighbours.map { it.pci })
        assertEquals(-105.0, stats.lteNeighbours[0].rsrp, 0.0)
        assertEquals(2.0, stats.lteNeighbours[0].sinr!!, 0.0)
    }

    @Test
    fun nothingWithoutAFreshPrimaryCell() {
        assertNull(MtkLte.statistics(listOf(record(MtkIcdLayouts.LTE_SERVING, 10, 5_000, mapOf("PCI" to 1, "EARFCN" to 1300), listOf(mapOf("RSRP" to twos(-97, 16)))))))
        assertNull(MtkLte.statistics(lte().filter { it.code != MtkIcdLayouts.LTE_SERVING }))
        assertNull(MtkLte.serving(ByteArray(300).also { it[0] = 77 }))
    }

    /**
     * One second of two loaded carriers, newest first: Mbit/s per PCell codeword (the SCell's half), blocks, MAC rate.
     */
    private class Second(val cw: Double, val blocks: Int, val mac: Double)

    /** [lte] cells plus records for [seconds] as the helper keeps them, 1 s apart (MAC records 0.5 s later). */
    private fun loaded(vararg seconds: Second) = lte().filter { it.code != MtkIcdLayouts.LTE_TB0 && it.code != MtkIcdLayouts.LTE_TB1 } +
        seconds.flatMapIndexed { k, s ->
            val age = 50L + 1_000L * k
            listOf(0L, 1L).flatMap { carrier ->
                val bits = (s.cw * 1e6 / (carrier + 1)).toLong()
                listOf(
                    record(MtkIcdLayouts.LTE_TB0, 4, age, mapOf("Serving Cell Index" to carrier, "MIMO PDSCH Throughput0" to bits, "DL TB Number0" to s.blocks.toLong())),
                    record(MtkIcdLayouts.LTE_TB1, 4, age, mapOf("Serving Cell Index" to carrier, "MIMO PDSCH Throughput1" to bits, "DL TB Number1" to s.blocks.toLong())),
                )
            } + record(MtkIcdLayouts.LTE_MAC_DL, 3, age + 500, mapOf("EMAC Throughput DL" to (s.mac * 1e6).toLong()))
        }

    @Test
    fun downlinkTheL1MissedIsTheMacs() {
        // Dimensity 8400, B3 + B3 at 239 Mbit/s: the L1 counted 41 blocks per codeword (7.5 Mbit/s), the MAC 240/s.
        val json = MtkLte.statistics(loaded(*Array(5) { Second(2.5, 41, 240.0) }))!!
        val stats = DiagStats.parse(JSONObject(json.toString()))
        assertEquals(160.0, stats.carriers[0].mbps, 1e-6)
        assertEquals(80.0, stats.carriers[1].mbps, 1e-6)
        assertEquals(listOf(80.0, 80.0), stats.carriers[0].cwMbps!!.map { Math.round(it * 1e6) / 1e6 })
        // Block counts stay the L1's; the log records the scaling factor.
        assertEquals(82, stats.carriers[0].transportBlocks)
        assertEquals(32.0, json.getDouble("l1_raised"), 1e-9)
    }

    /** An "EL1 PDSCH Decoding Results" record of passed [blocks]: (carrier, RBs, codeword, size in bytes). */
    private fun decoded(age: Long, vararg blocks: List<Int>): MtkNr.Record {
        val layout = MtkIcdLayouts.layout(MtkIcdLayouts.LTE_PDSCH, 6)!!
        val body = body(MtkIcdLayouts.LTE_PDSCH, 6, mapOf("Serving Cell ID" to 245, "TM" to 4))
        fun put(bit: Int, width: Int, value: Long) {
            for (i in 0 until width) if ((value shr i) and 1L == 1L) body[(bit + i) / 8] = (body[(bit + i) / 8].toInt() or (1 shl ((bit + i) % 8))).toByte()
        }
        fun field(name: String, at: Int, value: Int) = layout.fields.getValue(name).let { put(it.bit + at, it.width, value.toLong()) }
        put(layout.count!!.bit, layout.count!!.width, blocks.size.toLong())
        // One codeword per record; each record starts 64 + 96 bits after the previous one.
        blocks.forEachIndexed { k, (carrier, rbs, word, bytes) ->
            val at = k * (64 + 96)
            put(layout.partCount!!.bit + at, layout.partCount!!.width, 1)
            field("Carrier Index", at, carrier); field("Number of RBs", at, rbs); field("MCS", at, 22); field("Modulation Scheme", at, 3)
            field("Codeword Index", at, word); field("CRC Result", at, 1); field("TB Size", at, bytes)
        }
        val head = ByteArray(20).also { it[0] = 0x11; it[6] = 0x0D; it[7] = 0x70 }
        return MtkNr.record(age, head + body)!!
    }

    @Test
    fun theMacIsSharedByTheDecodedBlocks() {
        // Dimensity 8400, B3 20 MHz + B3 10 MHz: the L1 counted 389 PCell blocks (21.4 and 9.0 Mbit/s) and 1196 SCell
        // blocks (15.2 and 13.2); the MAC 192 every second. Decoding results: equally frequent blocks, the PCell's
        // twice as large (92 RBs vs 46 at MCS 22, 256QAM).
        val l1 = lte().filter { it.code != MtkIcdLayouts.LTE_TB0 && it.code != MtkIcdLayouts.LTE_TB1 } + (0 until 5).flatMap { k ->
            val age = 50L + 1_000L * k
            listOf(
                record(MtkIcdLayouts.LTE_TB0, 4, age, mapOf("Serving Cell Index" to 0, "MIMO PDSCH Throughput0" to 21_400_000, "DL TB Number0" to 210)),
                record(MtkIcdLayouts.LTE_TB1, 4, age, mapOf("Serving Cell Index" to 0, "MIMO PDSCH Throughput1" to 9_000_000, "DL TB Number1" to 179)),
                record(MtkIcdLayouts.LTE_TB0, 4, age, mapOf("Serving Cell Index" to 1, "MIMO PDSCH Throughput0" to 15_200_000, "DL TB Number0" to 620)),
                record(MtkIcdLayouts.LTE_TB1, 4, age, mapOf("Serving Cell Index" to 1, "MIMO PDSCH Throughput1" to 13_200_000, "DL TB Number1" to 576)),
                record(MtkIcdLayouts.LTE_MAC_DL, 3, age + 500, mapOf("EMAC Throughput DL" to 192_000_000)),
            )
        }
        val pcell = listOf(listOf(0, 92, 0, 9_000), listOf(0, 92, 1, 9_000))
        val scell = listOf(listOf(1, 46, 0, 4_500), listOf(1, 46, 1, 4_500))
        val decoded = (0 until 6).map { k -> decoded(100L + 200 * k, *(pcell + scell).toTypedArray()) }
        val json = MtkLte.statistics(l1 + decoded)!!
        val stats = DiagStats.parse(JSONObject(json.toString()))
        // Two thirds of the MAC rate for the PCell, one third for the SCell; the L1 had it reversed, 81 to 111.
        assertEquals(listOf(128.0, 64.0), stats.carriers.map { Math.round(it.mbps * 1e6) / 1e6 })
        assertEquals(listOf(64.0, 64.0), stats.carriers[0].cwMbps!!.map { Math.round(it * 1e6) / 1e6 })
        assertEquals(192.0 / 58.8, json.getDouble("l1_raised"), 1e-9)
        // Too few decoded blocks: the L1's own shares.
        val few = DiagStats.parse(JSONObject(MtkLte.statistics(l1 + decoded(100L, *pcell.toTypedArray()))!!.toString()))
        assertEquals((21.4 + 9.0) / 58.8 * 192, few.carriers[0].mbps, 1e-6)
        // A codeword whose L1 rate exceeds its share keeps the L1 rate.
        val more = l1.map { r ->
            if (r.code == MtkIcdLayouts.LTE_TB1 && r.ageMs == 50L && MtkNr.read(r.code, r.body)!!.once["Serving Cell Index"] == 1L)
                record(MtkIcdLayouts.LTE_TB1, 4, 50, mapOf("Serving Cell Index" to 1, "MIMO PDSCH Throughput1" to 40_000_000, "DL TB Number1" to 900)) else r
        }
        val kept = DiagStats.parse(JSONObject(MtkLte.statistics(more + decoded)!!.toString()))
        assertEquals(listOf(32.0, 40.0), kept.carriers[1].cwMbps!!.map { Math.round(it * 1e6) / 1e6 })
    }

    @Test
    fun downlinkTheL1CountedStays() {
        // The MAC's second is slightly ahead of the L1's; over 5 s the two agree.
        val agree = DiagStats.parse(JSONObject(MtkLte.statistics(loaded(Second(20.0, 500, 80.0), *Array(4) { Second(20.0, 500, 55.0) }))!!.toString()))
        assertEquals(listOf(40.0, 20.0), agree.carriers.map { it.mbps })
        // When a burst ends the L1 counts every block again and the MAC second is empty: the L1 rate stands.
        val end = MtkLte.statistics(loaded(Second(30.0, 600, 0.0), *Array(4) { Second(2.5, 41, 240.0) }))!!
        assertEquals(listOf(60.0, 30.0), DiagStats.parse(JSONObject(end.toString())).carriers.map { it.mbps })
        assertNull(end.opt("l1_raised"))
        // A burst starts: two blocks are too few to split the MAC rate.
        val start = DiagStats.parse(JSONObject(MtkLte.statistics(loaded(Second(0.0001, 1, 18.8), *Array(4) { Second(0.0, 0, 0.1) }))!!.toString()))
        assertEquals(0.0002, start.carriers[0].mbps, 1e-9)
    }

    private fun nr(protocol: Int = 0) = listOf(
        record(MtkNrLayouts.SERVING, 6, 100, mapOf("PCI" to 248, "Carrier type" to 0, "SSB_SCS" to 0, "NARFCN" to 372750, "Band" to 3), listOf(mapOf("SSB Index" to 0, "Serving Beam Flag" to 1, "RSRP" to twos(-104, 16), "RSRQ" to twos(-13, 8), "SINR" to twos(1, 8))), protocol),
        record(MtkIcdLayouts.NR_PUSCH, 14, 100, mapOf("Carrier Index" to 0), listOf(mapOf("Transmitted Power" to twos(20, 8)), mapOf("Transmitted Power" to twos(-4, 8))), protocol),
        record(MtkIcdLayouts.NR_NEIGHBOUR, 6, 4_000, mapOf("NARFCN" to 628800, "occasions" to 1), listOf(
            mapOf("PCI" to 210, "SSB Index" to 2, "Band" to 78, "RSRP" to twos(-118, 16), "RSRQ" to twos(-18, 8)),
            mapOf("PCI" to 610, "SSB Index" to 1, "Band" to 78, "RSRP" to twos(-111, 16), "RSRQ" to twos(-12, 8)),
        ), protocol),
        record(MtkIcdLayouts.NR_NEIGHBOUR, 6, 20_000, mapOf("NARFCN" to 156510, "occasions" to 1), listOf(mapOf("PCI" to 127, "RSRP" to twos(-98, 16), "RSRQ" to twos(-11, 8))), protocol),
    )

    @Test
    fun nrNeighboursAndPower() {
        val stats = DiagStats.parse(JSONObject(MtkNr.statistics(nr())!!.toString()))
        // Mean of 20 and −4.
        assertEquals(8.0, stats.nr[0].ulPower!!, 0.0)
        // Strongest first; the one measured long ago is dropped.
        val beside = stats.nrNeighbours!!
        assertEquals(listOf(610, 210), beside.map { it.pci })
        assertEquals(628800L, beside[0].arfcn)
        assertEquals(1, beside[0].beam)
        assertEquals(-12.0, beside[0].rsrq, 0.0)
    }

    private fun sim(slot: Int, rat: Rat) = SimRadio(slot + 1, slot, "SIM", NetworkMode.entries.first(), listOf(RadioCell(rat = rat, role = CellRole.PRIMARY, pci = 1, arfcn = 1)))

    private fun cells(vararg sims: SimRadio) = Reading.Cells(RadioSnapshot(SourceKind.MEDIATEK, 0, sims.toList()))

    @Test
    fun eachSimItsOwn() {
        // Each stack's records go to that slot's SIM (stacks count from 1)…
        val two = MediatekSource.withRecords(cells(sim(0, Rat.NR), sim(1, Rat.LTE)), nr(1) + lte(2))
        assertEquals(248, two.snapshot.sims[0].diag!!.nr[0].pci)
        assertEquals(245, two.snapshot.sims[1].diag!!.carriers[0].pci)
        assertEquals(setOf(0, 1), two.stats.keys)
        // …or to the SIM on that RAT if the slot's SIM is not…
        val one = MediatekSource.withRecords(cells(sim(0, Rat.LTE), sim(1, Rat.NR)), nr(1))
        assertNull(one.snapshot.sims[0].diag)
        assertNotNull(one.snapshot.sims[1].diag)
        // …a record of stack 0 beside them takes no SIM, whichever comes first…
        for (records in listOf(nr(0) + nr(1) + lte(2), nr(1) + lte(2) + nr(0))) {
            val beside = MediatekSource.withRecords(cells(sim(0, Rat.NR), sim(1, Rat.LTE)), records)
            assertEquals(248, beside.snapshot.sims[0].diag!!.nr[0].pci)
            assertEquals(245, beside.snapshot.sims[1].diag!!.carriers[0].pci)
        }
        // …or count from 0 where the modem does.
        val zero = MediatekSource.withRecords(cells(sim(0, Rat.NR), sim(1, Rat.NR)), nr(1), stacksFromZero = true)
        assertNull(zero.snapshot.sims[0].diag)
        assertNotNull(zero.snapshot.sims[1].diag)
        // NSA: both LTE and NR.
        val both = MediatekSource.withRecords(cells(sim(0, Rat.LTE)), lte() + nr())
        assertEquals(2, both.snapshot.sims[0].diag!!.carriers.size)
        assertEquals(1, both.snapshot.sims[0].diag!!.nr.size)
        val none = MediatekSource.withRecords(cells(sim(0, Rat.LTE)), emptyList())
        assertNull(none.snapshot.sims[0].diag)
    }

    /**
     * From a Dimensity 8400 log: a configured second B3 carrier, active only for seconds at a time, stays among the
     * cells while inactive, and the NSA NR cell gets its bandwidth from the configuration.
     */
    @Test
    fun aConfiguredCarrierStaysAmongTheCellsAndNrBesideTheAnchorHasItsWidth() {
        val primary = RadioCell(rat = Rat.LTE, role = CellRole.PRIMARY, pci = 245, arfcn = 1300)
        val leg = RadioCell(rat = Rat.NR, role = CellRole.SECONDARY, pci = 248, arfcn = 372750, rsrp = -100.0)
        val sim = SimRadio(1, 0, "SIM", NetworkMode.entries.first(), listOf(primary, leg))
        // The SCell of lte() (3050 / 12), configured but inactive.
        val idle = record(MtkIcdLayouts.LTE_CA, 3, 100, mapOf("Enable" to 1), listOf(mapOf("Earfcn" to 3050, "Physical Cell ID" to 12, "Freq Band Indicator" to 7, "DL Bandwidth" to 5, "DL State" to 0)))
        // NR carrier configuration: 20 MHz of n3.
        val settings = record(MtkIcdLayouts.NR_CONFIG, 32, 60_000, mapOf("Physical Cell ID" to 248, "DL NARFCN" to 372750, "DL Frequency Band" to 3, "DL Carrier Bandwidth" to 3, "DL BWP SCS" to 0))
        val read = MediatekSource.withRecords(cells(sim), lte().filter { it.code != MtkIcdLayouts.LTE_CA } + idle + nr() + settings).snapshot.sims[0]
        assertEquals(1, read.diag!!.carriers.first { it.slot == 1 }.state)
        assertEquals("PRIMARY 245 SECONDARY 12", read.cells.filter { it.rat == Rat.LTE && it.role != CellRole.NEIGHBOUR }.joinToString(" ") { "${it.role} ${it.pci}" })
        val nr = read.cells.single { it.rat == Rat.NR && it.role != CellRole.NEIGHBOUR }
        // Neighbour beams of nr(), one cell each.
        assertEquals("610/1 210/2", read.cells.filter { it.rat == Rat.NR && it.role == CellRole.NEIGHBOUR }.joinToString(" ") { "${it.pci}/${it.beam}" })
        assertEquals(20, read.diag!!.nr[0].bandwidthMhz)
        assertEquals(20_000, nr.bandwidthKhz)
        assertEquals(3, nr.band)
        assertEquals(CellRole.SECONDARY, nr.role)
    }

    /** Aggregated LTE carriers appear among the SIM's cells (Android lists only the PCell), as on a Helio. */
    @Test
    fun aggregatedLteCarriersAmongTheCells() {
        val primary = RadioCell(rat = Rat.LTE, role = CellRole.PRIMARY, pci = 245, arfcn = 1300)
        // Also measured as a neighbour: now an SCell.
        val neighbour = RadioCell(rat = Rat.LTE, role = CellRole.NEIGHBOUR, pci = 12, arfcn = 3050, rsrp = -110.0)
        val sim = SimRadio(1, 0, "SIM", NetworkMode.entries.first(), listOf(primary, neighbour))
        val cells = MediatekSource.withRecords(cells(sim), lte()).snapshot.sims[0].cells.filter { it.rat == Rat.LTE }
        // Neighbours come from the modem: the PCell's own measurement row is not one, and Android's neighbour 12 is now
        // an SCell.
        assertEquals("PRIMARY 245 SECONDARY 12 NEIGHBOUR 301 NEIGHBOUR 100", cells.joinToString(" ") { "${it.role} ${it.pci}" })
        assertEquals("1300 -105.0 -15.0 2.0", cells[2].let { "${it.arfcn} ${it.rsrp} ${it.rsrq} ${it.sinr}" })
        assertEquals("7 3050 -104.0", cells[1].let { "${it.band} ${it.arfcn} ${it.rsrp}" })
        // Android gave only the PCell's channel: band and bandwidth come from the modem.
        assertEquals("3 20000", cells[0].let { "${it.band} ${it.bandwidthKhz}" })
        // A Dimensity 8400 serving cell record (v8) has no band: the PCell's comes from its EARFCN.
        val stats = DiagStats.parse(JSONObject(MtkLte.statistics(lte().filter { it.code != MtkIcdLayouts.LTE_SERVING } +
            record(MtkIcdLayouts.LTE_SERVING, 8, 100, mapOf("PCI" to 245, "Carrier type" to 0, "EARFCN" to 1300), listOf(mapOf("RSRP" to twos(-97, 16)))))!!.toString()))
        assertEquals(3, stats.carriers.single().band)
    }

    @Test
    fun nrGrantsAndConfiguration() {
        val records = nr() + listOf(
            // Two DL DCIs, one UL; one is a retransmission (MCS 30) and one slot is empty.
            record(MtkIcdLayouts.NR_DCI, 13, 100, mapOf("Phys Cell ID" to 248, "Carrier Index" to 0), listOf(
                mapOf("DL DL DCI valid" to 1, "DL NUM RB" to 50, "DL MCS index 1" to 20, "DL MCS type 1" to 2, "DL Num of layers" to 1),
                mapOf("DL DL DCI valid" to 1, "DL NUM RB" to 100, "DL MCS index 1" to 24, "DL MCS type 1" to 3, "DL Num of layers" to 3),
                mapOf("DL DL DCI valid" to 1, "DL NUM RB" to 10, "DL MCS index 1" to 30, "DL MCS type 1" to 3),
                mapOf("UL UL Grant Valid" to 1, "UL NUM RB" to 12, "UL MCS index" to 9, "UL Modulation type" to 2, "UL Number of layers" to 0),
            )),
            record(MtkIcdLayouts.NR_DCI, 13, 100, mapOf("Phys Cell ID" to 610, "Carrier Index" to 1), listOf(
                mapOf("DL DL DCI valid" to 1, "DL NUM RB" to 270, "DL MCS index 1" to 27, "DL MCS type 1" to 3, "DL Num of layers" to 3),
            )),
            record(MtkIcdLayouts.NR_CONFIG, 32, 60_000, mapOf("Physical Cell ID" to 248, "DL NARFCN" to 372750, "DL Frequency Band" to 3, "DL Carrier Bandwidth" to 3, "DL BWP SCS" to 0, "Max Rank" to 3), listOf(
                mapOf("S PCI" to 610, "S NARFCN" to 628800, "S Band" to 78, "S Cell Index" to 1, "S BWP Bandwidth" to 9, "S BWP SCS" to 1),
            )),
            record(MtkIcdLayouts.NR_PUCCH, 12, 100, mapOf("Carrier Index" to 0), listOf(mapOf("Transmitted Power" to twos(-12, 8)))),
            record(MtkIcdLayouts.NR_SRS, 10, 100, mapOf("Carrier Index" to 0), listOf(mapOf("SRS real power" to twos(7, 16)))),
            record(MtkIcdLayouts.NR_MAC_DL, 4, 100, mapOf("NMAC Throughput DL" to 120_000_000)),
            record(MtkIcdLayouts.NR_PDCP_DL, 3, 100, mapOf("PDCP Throughput DL" to 110_000_000)),
            record(MtkIcdLayouts.NR_RSSI, 7, 100, mapOf("Carrier index" to 0, "RSSI" to twos(-71, 16))),
        )
        val stats = DiagStats.parse(JSONObject(MtkNr.statistics(records)!!.toString()))
        assertEquals(2, stats.nr.size)
        val p = stats.nr[0]
        assertEquals(75.0, p.rbs!!, 0.0)
        assertEquals(22.0, p.mcs!!, 0.0)
        assertEquals(3.0, p.layers!!, 0.0)
        assertEquals(listOf(0L, 0L, 1L, 1L, 0L), p.mods)
        assertEquals(12.0, p.ulRbs!!, 0.0)
        assertEquals("16QAM", p.ulModulation)
        assertEquals(listOf(0L, 0L, 1L, 0L, 0L, 0L), p.ulMods)
        assertEquals(20, p.bandwidthMhz)
        assertEquals(15, p.scsKhz)
        assertEquals(4, p.maxLayers)
        assertEquals(-12.0, p.ulPucch!!, 0.0)
        assertEquals(7.0, p.ulSrs!!, 0.0)
        // The SCell named by the DCIs, with channel and bandwidth from the configuration.
        val s = stats.nr[1]
        assertEquals(610, s.pci)
        assertEquals(628800L, s.arfcn)
        assertEquals(80, s.bandwidthMhz)
        assertEquals(30, s.scsKhz)
        assertEquals("256QAM", s.modulation)
        assertEquals(120.0, stats.nrLayers!!.macDown, 1e-9)
        assertEquals(110.0, stats.nrLayers!!.pdcpDown!!, 1e-9)
        assertEquals(-71.0, MtkNr.rssi(records)!!, 0.0)
    }

    @Test
    fun lteBlocksUplinkAndAggregation() {
        val layout = MtkIcdLayouts.layout(MtkIcdLayouts.LTE_PDSCH, 6)!!
        // Two records, with two streams and one: the second starts where the first's streams end.
        val body = body(MtkIcdLayouts.LTE_PDSCH, 6, mapOf("Serving Cell ID" to 245, "TM" to 4))
        fun put(bit: Int, width: Int, value: Long) {
            for (i in 0 until width) if ((value shr i) and 1L == 1L) body[(bit + i) / 8] = (body[(bit + i) / 8].toInt() or (1 shl ((bit + i) % 8))).toByte()
        }
        fun field(name: String, at: Int, value: Long) = layout.fields.getValue(name).let { put(it.bit + at, it.width, value) }
        put(layout.count!!.bit, layout.count!!.width, 2)
        val second = 64 + 2 * 96
        for ((at, streams) in listOf(0 to 2L, second to 1L)) put(layout.partCount!!.bit + at, layout.partCount!!.width, streams)
        field("Number of RBs", 0, 40); field("MCS", 0, 20); field("Modulation Scheme", 0, 2); field("CRC Result", 0, 1)
        field("MCS", 96, 10); field("Modulation Scheme", 96, 1); field("Codeword Index", 96, 1); field("CRC Result", 96, 1)
        field("Number of RBs", second, 100); field("MCS", second, 27); field("Modulation Scheme", second, 3)
        val blocks = MtkLte.blocks(body)
        assertEquals(listOf(40, 40, 100), blocks.map { it.rbs })
        assertEquals(listOf(20, 10, 27), blocks.map { it.mcs })
        assertEquals(listOf(0, 1, 0), blocks.map { it.word })
        assertEquals(listOf(true, true, false), blocks.map { it.passed })
        val head = ByteArray(20).also { it[0] = 0x11; it[6] = 0x0D; it[7] = 0x70 }
        val records = lte() + listOf(
            MtkNr.record(50, head + body)!!,
            record(MtkIcdLayouts.LTE_PUSCH, 5, 50, mapOf("Serving Cell ID" to 245, "Carrier Index" to 0), listOf(
                mapOf("Modulation Order" to 1, "Number of RBs" to 24, "IMCS" to 15, "Power" to twos(18, 8), "Frequency Hopping" to 1),
                mapOf("Modulation Order" to 2, "Number of RBs" to 50, "IMCS" to 22, "Power" to twos(21, 8), "Frequency Hopping" to 0),
            )),
            record(MtkIcdLayouts.LTE_DCI, 3, 50, emptyMap(), listOf(mapOf("UL UL Grant Valid" to 1, "UL MCS IDX" to 18, "UL NUM RB" to 24, "Serving Cell Index" to 0))),
            record(MtkIcdLayouts.LTE_PUCCH, 3, 50, mapOf("Carrier Index" to 0), listOf(mapOf("Power" to twos(3, 8)))),
            record(MtkIcdLayouts.LTE_CA, 3, 100_000, mapOf("Enable" to 1), listOf(mapOf("Earfcn" to 3050, "Physical Cell ID" to 12, "Freq Band Indicator" to 7, "DL Bandwidth" to 5, "DL State" to 0))),
            record(MtkIcdLayouts.LTE_MAC_DL, 3, 50, mapOf("EMAC Throughput DL" to 90_000_000)),
            record(MtkIcdLayouts.LTE_IP_DL, 2, 50, mapOf("IP Throughput DL" to 80_000_000)),
        )
        val stats = DiagStats.parse(JSONObject(MtkLte.statistics(records)!!.toString()))
        val p = stats.carriers[0]
        assertEquals(60.0, p.rbs!!, 0.0)
        assertEquals(19.0, p.mcs!!, 0.0)
        assertEquals(37.0, p.ulRbs!!, 0.0)
        assertEquals(18.0, p.ulMcs!!, 0.0)
        assertEquals(21.0, p.ulPower!!, 0.0)
        assertEquals(3.0, p.ulPucch!!, 0.0)
        // The SCell is configured but inactive.
        assertEquals(1, stats.carriers[1].state)
        assertEquals(90.0, stats.lteLayers!!.macDown, 1e-9)
        assertEquals(80.0, stats.lteLayers!!.pdcpDown!!, 1e-9)
    }

    @Test
    fun caConfigVersionOneReadsScellsAndWidths() {
        fun hex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        // Real 0x7105 v1 from a Dimensity 800U: B3 PCell + 3 configured-inactive SCells (B20@10, B7@20, B1@15).
        val enabled = hex(
            "0101000339070000ef0003000500000038180000ef00140003000000220b0000ef000700050000000b020000ef00010004000000",
        )
        val scells = MtkLte.scells(enabled)!!
        assertEquals(
            listOf("6200 239 20 10.0 false", "2850 239 7 20.0 false", "523 239 1 15.0 false"),
            scells.map { "${it.earfcn} ${it.pci} ${it.band} ${it.bandwidthMhz} ${it.active}" },
        )
        // With DL State = 1 on the first SCell: active.
        val active = enabled.copyOf().also { it[25] = 1 }
        assertEquals(listOf(true, false, false), MtkLte.scells(active)!!.map { it.active })
        // Enable = 0: CA ended.
        assertEquals(emptyList<MtkLte.SCell>(), MtkLte.scells(hex("0100010038180000ef00140003000000")))
    }

    @Test
    fun pdcpPreferredOverIpAndSinrSentinelFiltered() {
        fun hex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        // Real Dimensity 8500 Ultra payloads: 0x708B v2 = 22032 bps, 0x708C v2 = 36128 bps. PDCP DL is read; the UL
        // rate is IP's (0x708C is not read).
        val pdcpDl = MtkNr.record(50, ByteArray(20).also { it[0] = 0x11; it[6] = 0x8B.toByte(); it[7] = 0x70 } +
            hex("02000000105600007004000040050000300b0000c009000070370000"))!!
        val pdcpUl = MtkNr.record(50, ByteArray(20).also { it[0] = 0x11; it[6] = 0x8C.toByte(); it[7] = 0x70 } +
            hex("02000000208d00000001000080010000e07d0000000a0000c0020000"))!!
        // Antenna record 0x701A with sentinel SINR = 40 dB on inactive chains.
        val chains = record(
            MtkIcdLayouts.LTE_RX, 2, 50,
            mapOf(
                "Carrier type" to 0,
                "DL RSRP RX0" to twos(-97, 16), "DL RSRP RX1" to twos(-100, 16),
                "DL SINR RX0" to twos(40, 16), "DL SINR RX1" to twos(40, 16),
            ),
        )
        // Neighbour with sentinel SNR = 40 dB must emit null SINR, not 40.0.
        val nb40 = record(
            MtkIcdLayouts.LTE_NEIGHBOUR, 6, 500, mapOf("EARFCN" to 1300, "occasions" to 1),
            listOf(mapOf("PCI" to 400, "RSRP" to twos(-108, 16), "RSRQ" to twos(-14, 8), "SNR" to twos(40, 8))),
        )
        val records = lte().filter { it.code != MtkIcdLayouts.LTE_NEIGHBOUR } + listOf(
            pdcpDl, pdcpUl,
            record(MtkIcdLayouts.LTE_IP_DL, 2, 50, mapOf("IP Throughput DL" to 99_000_000)),
            record(MtkIcdLayouts.LTE_IP_UL, 1, 50, mapOf("IP Throughput UL" to 44_000_000)),
            chains, nb40,
        )
        val stats = DiagStats.parse(JSONObject(MtkLte.statistics(records)!!.toString()))
        assertEquals(0.022032, stats.lteLayers!!.pdcpDown!!, 1e-9)
        assertEquals(44.0, stats.lteLayers.pdcpUp!!, 1e-9)
        assertNull(stats.carriers[0].sinrRx)
        assertNull(stats.lteNeighbours.single { it.pci == 400 }.sinr)
    }

    @Test
    fun rachLatencyHeadroomAndRrcStateLayouts() {
        fun hex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        // Real Dimensity 8500 Ultra payloads for 0x7082, 0x9082, 0x7602, 0x9085 v1.
        val lteRach = MtkNr.read(MtkIcdLayouts.LTE_RACH_LATENCY, hex("01000000040000001e000000"))!!
        assertEquals(4L, lteRach.once["Msg2 Latency"])
        assertEquals(30L, lteRach.once["Rach Delay"])
        val nrRach = MtkNr.read(MtkIcdLayouts.NR_RACH_LATENCY, hex("020100000400000016000000"))!!
        assertEquals(1L, nrRach.once["Cell group ID"])
        assertEquals(4L, nrRach.once["Msg2 Latency"])
        assertEquals(22L, nrRach.once["Rach Delay"])
        val rrc = MtkNr.read(MtkIcdLayouts.LTE_RRC_STATE, hex("04030d"))!!
        assertEquals(3L, rrc.once["RRC State"])
        assertEquals(13L, rrc.once["RRC State Change Cause"])
        val ulV1 = MtkNr.read(MtkIcdLayouts.NR_MAC_UL_STATS, body(MtkIcdLayouts.NR_MAC_UL_STATS, 1, mapOf("Num Received Grants" to 120, "Used Grant Bytes" to 8192)))!!
        assertEquals(120L, ulV1.once["Num Received Grants"])
        assertEquals(8192L, ulV1.once["Used Grant Bytes"])
    }

    @Test
    fun nrPuschStatsAndMacTimingAdvance() {
        // 0x9037 NL1 PUSCH Stats v7: supplies fallback UL power and band when 0x9011 is absent.
        val puschStats = record(
            MtkIcdLayouts.NR_PUSCH_STATS, 7, 100,
            mapOf("Cell Index" to 0, "Avg Configure Power" to twos(17, 8), "Physical Cell ID" to 248, "NARFCN" to 372750, "Band" to 3),
        )
        val ps = MtkNr.puschStats(puschStats.body)!!
        assertEquals(17.0, ps.power!!, 0.0)
        assertEquals(3, ps.band)
        val withoutPusch = nr().filter { it.code != MtkIcdLayouts.NR_PUSCH } + puschStats
        val stats = DiagStats.parse(JSONObject(MtkNr.statistics(withoutPusch)!!.toString()))
        assertEquals(17.0, stats.nr.single().ulPower!!, 0.0)

        // 0x9584 NL2 MAC Timing Advance Event (v1..v3): relative delta (T_A - 31) adjusts RACH-seeded TA when 0x9506 is absent.
        val heard = MtkNr.Heard()
        val macUp = body(MtkIcdLayouts.NR_MAC_TA, 3, mapOf("Cell group ID" to 0, "TAG ID" to 0, "Timing Advance" to 35)) // +4
        val macDown = body(MtkIcdLayouts.NR_MAC_TA, 3, mapOf("Cell group ID" to 0, "TAG ID" to 0, "Timing Advance" to 29)) // -2
        val macScg = body(MtkIcdLayouts.NR_MAC_TA, 3, mapOf("Cell group ID" to 1, "TAG ID" to 0, "Timing Advance" to 40)) // SCG ignored
        heard.on(MtkIcdLayouts.NR_MAC_TA, macUp, 1_000)
        heard.on(MtkIcdLayouts.NR_MAC_TA, macDown, 1_100)
        heard.on(MtkIcdLayouts.NR_MAC_TA, macScg, 1_200)
        assertEquals(2, heard.macTaDelta())
        val fallbackTa = MediatekSource.withRecords(cells(sim(0, Rat.NR)), nr(), nrAdvance = mapOf(1 to (248 to 10)), heard = mapOf(1 to heard))
        assertEquals(12, fallbackTa.snapshot.sims[0].diag!!.nrTimingAdvance)

        // Authoritative 0x9506 resets MAC delta and takes precedence (zero double-counting).
        heard.on(MtkIcdLayouts.NR_TIMING, body(MtkIcdLayouts.NR_TIMING, 3, mapOf("TAG ID" to 0, "NTA" to 160)), 1_300)
        assertEquals(0, heard.macTaDelta())
        assertEquals(10, heard.advance(15))
    }

    @Test
    fun nrCsiRsAndSyncBeam() {
        // 0x9016 NL1 Serving Cell CSIRS Measurement (v1, v4, v5): supplies PCell csi_rsrp / csinr when 0x9023 is absent.
        val csirsV1 = record(MtkIcdLayouts.NR_CSIRS, 1, 100, mapOf("RSRP" to twos(-94, 16), "SINR" to twos(15, 8)))
        assertEquals(-94.0, MtkNr.csiRs(csirsV1.body)!!.rsrp!!, 0.0)
        assertEquals(15.0, MtkNr.csiRs(csirsV1.body)!!.sinr!!, 0.0)
        val csirsV5 = record(MtkIcdLayouts.NR_CSIRS, 5, 50, mapOf("RSRP" to twos(-88, 16), "SINR" to twos(21, 8)))
        assertEquals(-88.0, MtkNr.csiRs(csirsV5.body)!!.rsrp!!, 0.0)
        assertEquals(21.0, MtkNr.csiRs(csirsV5.body)!!.sinr!!, 0.0)

        // 0x9033 NL1 Sync Serving Beam Measurement (v1, v4, v5): RSRP/SINR fallback only.
        val beamV1 = record(
            MtkIcdLayouts.NR_SYNC_BEAM, 1, 80, mapOf("Carrier index" to 0),
            listOf(
                mapOf("SNR average" to twos(12, 16), "RSRP average" to twos(-99, 16)),
                mapOf("SNR average" to twos(19, 16), "RSRP average" to twos(-91, 16)),
            ),
        )
        val sb1 = MtkNr.syncBeam(beamV1.body)!!
        assertEquals(0, sb1.carrier)
        assertEquals(-91.0, sb1.rsrp!!, 0.0)
        assertEquals(19.0, sb1.snr!!, 0.0)
        val beamV5 = record(
            MtkIcdLayouts.NR_SYNC_BEAM, 5, 40, mapOf("Carrier index" to 0),
            listOf(
                mapOf("SNR average" to twos(11, 16), "RSRP average" to twos(-102, 16)),
                mapOf("SNR average" to twos(23, 16), "RSRP average" to twos(-86, 16)),
            ),
        )
        val sb5 = MtkNr.syncBeam(beamV5.body)!!
        assertEquals(-86.0, sb5.rsrp!!, 0.0)
        assertEquals(23.0, sb5.snr!!, 0.0)

        // Merged into NR statistics: 0x9016 fills csiRsrp/csiSinr; 0x9033 does not override 0x9001 RSRP/SINR.
        val nrStats = DiagStats.parse(JSONObject(MtkNr.statistics(nr() + csirsV5 + beamV5)!!.toString()))
        val pcell = nrStats.nr.single()
        assertEquals(-88.0, pcell.csiRsrp!!, 0.0)
        assertEquals(21.0, pcell.csiSinr!!, 0.0)
        assertNull(pcell.beamSinr)
        assertEquals(-104.0, pcell.rsrp!!, 0.0)
        assertEquals(1.0, pcell.sinr!!, 0.0)

        // When 0x9001 is absent and only DCI + 0x9033 exist, 0x9033 supplies fallback RSRP and SINR.
        val dciOnly = record(MtkNrLayouts.DCI, 10, 50, mapOf("Cell Index" to 0, "Physical Cell ID" to 248, "NARFCN" to 372750))
        val beamFallback = DiagStats.parse(JSONObject(MtkNr.statistics(listOf(dciOnly, beamV5))!!.toString())).nr.single()
        assertEquals(-86.0, beamFallback.rsrp!!, 0.0)
        assertEquals(23.0, beamFallback.sinr!!, 0.0)
        assertNull(beamFallback.beamSinr)

        // When 0x9023 TRS is present for the same PCI, 0x9023 takes precedence over 0x9016.
        val trs = record(
            MtkIcdLayouts.NR_TRS_RX, 5, 30, mapOf("PCI" to 248, "Carrier index" to 0),
            listOf(mapOf("Sync TRS RSRP RX0" to twos(-84, 16), "Sync TRS SNR RX0" to twos(25, 16), "Sync TRS RSRP avarage" to twos(-84, 16))),
        )
        val withTrs = DiagStats.parse(JSONObject(MtkNr.statistics(nr() + csirsV5 + trs)!!.toString())).nr.single()
        assertEquals(-84.0, withTrs.csiRsrp!!, 0.0)
        assertEquals(25.0, withTrs.csiSinr!!, 0.0)
    }

    @Test
    fun aTasAntennaIsNoAntennaCount() {
        fun hex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        // Real 0x7017 v2 (EL1 TAS Info) bodies of two Dimensity modems: their "Tx Antenna" is an index (0 = main),
        // not the count of transmit antennas, and is not read.
        val tas = listOf("023d0000008001ff01ff01ff01ff0000", "023d000000a0aeff01ffa5ffafffafff").map { MtkNr.Record(0x7017, 50, hex(it)) }
        val stats = DiagStats.parse(JSONObject(MtkLte.statistics(lte() + tas)!!.toString()))
        assertEquals(2, stats.carriers.size)
        assertTrue(stats.carriers.all { it.ulAntennas == null })
        assertTrue(0x7017 !in MtkLte.CODES)
    }

    @Test
    fun scgFailureEndsTheNrdcLeg() {
        val heard = MtkNr.Heard()
        heard.on(MtkIcdLayouts.NR_RRC_STATE, body(MtkIcdLayouts.NR_RRC_STATE, 9, mapOf("RRC State" to 11)), 1_250)
        heard.on(MtkIcdLayouts.NR_SERVING_EVENT, body(MtkIcdLayouts.NR_SERVING_EVENT, 12, mapOf("Cell group ID" to 1, "Information valid" to 1, "DL NRarfcn" to 640000, "Physical Cell ID" to 55)), 1_260)
        assertNotNull(heard.nrdcCell)
        heard.on(MtkIcdLayouts.NR_SCG_FAILURE, body(MtkIcdLayouts.NR_SCG_FAILURE, 2, mapOf("SCG Failure Cause" to 3)), 1_350)
        assertEquals(1_350L, heard.scgFailedAt)
        assertNull(heard.nrdcCell)
        // Later versions name the failure's type in the same place (count 1, type 2, then the scenario).
        for (version in 3..5) assertEquals(1_000L + version, MtkNr.Heard().apply { on(0x960F, byteArrayOf(version.toByte(), 1, 2, 0, 0, 0, 0, 0), 1_000L + version) }.scgFailedAt)
    }

    /** Layers and PMI of real Dimensity 800U and 8400 records beside a made-up serving cell. */
    @Test
    fun lteLayersAndPrecoding() {
        fun hex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        fun carrier(vararg records: Pair<Int, String>) =
            DiagStats.parse(JSONObject(MtkLte.statistics(lte().filter { it.code != MtkIcdLayouts.LTE_CSF } + records.map { (code, bytes) -> MtkNr.Record(code, 50, hex(bytes)) })!!.toString())).carriers[0]
        // Allocations of one layer with one codeword, two and one, three with two.
        val used = carrier(
            0x700D to "0378c708010000002b116200c8100e40f10350061022040011000000",
            0x700D to "0378c70802000000390a0001d8401280511f0011c02f040021000000591f0011c02f0600210000003b0e8200d8400a4061011008c820040001000000",
            0x700D to "0300c01a0100000016178a0098a41a80b10000087020040001000000a9010008e820060001000000",
        )
        assertEquals("1.75 [2, 1, 1, 0]", "${used.layers} ${used.ranks}")
        // The PMI is in reports of CQI and PMI; one of the rank alone, the later here, says 0 for it.
        assertEquals(15, carrier(0x7013 to "010100000000211a0f0f0000", 0x7013 to "0101000000001a3200000000").pmi)
        assertEquals(3, carrier(0x7013 to "020100008f12211a0e036400").pmi)
        assertNull(carrier(0x7013 to "0101000000001a3200000000").pmi)
    }

    /** The records the helper is asked for every round: those read into a page, none whose figures go nowhere. */
    @Test
    fun whatTheHelperIsAskedFor() {
        assertEquals(
            listOf(
                MtkIcdLayouts.NR_RRC_STATE, MtkIcdLayouts.NR_TIMING, MtkIcdLayouts.NR_MAC_TA, MtkIcdLayouts.NR_HEADROOM, MtkIcdLayouts.NR_DRX,
                MtkIcdLayouts.NR_SERVING_EVENT, MtkIcdLayouts.NR_SCG_FAILURE, MtkIcdLayouts.LTE_RRC_STATE,
            ),
            MtkNr.Heard.CODES,
        )
        // Logged by the modem, not read (LTE paging 0x7613: the message itself comes too).
        val unread = listOf(
            0x7009, 0x7017, 0x708C, 0x7101, 0x7500, 0x7613, 0x7690, 0x9000, 0x900D, 0x90ED, 0x90EE,
            0x9101, 0x9103, 0x9586, 0x95D4, 0x9600, 0x9610, 0x9611, 0x9613, 0x961B, 0x9680, 0x9684, 0x9685, 0x9689,
            0xA040, 0xA240, 0xA241, 0xA242, 0xA243, 0xA285, 0xAA0B,
        )
        val asked = MtkNr.CODES + MtkLte.CODES + MtkNr.Heard.CODES
        assertEquals(emptyList<Int>(), (asked + MtkAccess.CODES + MtkCall.CODES).filter { it in unread })
        assertEquals(asked.size, asked.toSet().size)
        assertEquals(31, MtkNr.CODES.size)
        assertEquals(24, MtkLte.CODES.size)
        val names = MtkWcdma.MESSAGES + MtkCdma.MESSAGES
        for (gone in listOf("RRCE_HSPA_CONFIG_IND", "URLC_STATUS_IND", "XL1_STATUS_INFO_IND", "EVL2_FWD_CHANNEL_INFO_IND", "L4_STATE_INFO_IND")) {
            assertTrue(gone, names.none { it.endsWith(gone) })
        }
        assertEquals(
            listOf(251, 4, 5, 6, 11, 12, 950, 951, 70, 75, 76, 178, 191, 201, 202, 500, 503, 630, 772, 775, 777, 782, 816, 826, 880),
            MtkEmFallback.RECORD_EM_INFOS,
        )
    }

    @Test
    fun everyLayoutParses() {
        assertEquals(67, MtkIcdLayouts.codes.size)
        var all = 0
        for (code in MtkIcdLayouts.codes) for (version in MtkIcdLayouts.versions(code)) {
            val layout = MtkIcdLayouts.layout(code, version)!!
            all++
            assertNotNull(layout.fields.values.firstOrNull())
            // A repeated part has a stride; a layout covering only the first record has none.
            if (layout.parts.isNotEmpty()) assertNotNull(layout.partCount)
            MtkNr.read(code, ByteArray(1200) { if (it == 0) version.toByte() else 0xFF.toByte() })
            MtkNr.read(code, byteArrayOf(version.toByte(), 1, 2))
        }
        assertEquals(351, all)
    }
}
