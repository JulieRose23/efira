package com.efira.app.modem.mtk

import com.efira.app.modem.NetworkMode
import com.efira.app.modem.RadioSnapshot
import com.efira.app.modem.Rat
import com.efira.app.modem.Reading
import com.efira.app.modem.SimRadio
import com.efira.app.modem.SourceKind
import com.efira.app.modem.asn1.MessageDecoder
import com.efira.app.modem.mtk.MtkIcdLayouts.LTE_SERVING
import com.efira.app.modem.mtk.MtkIcdLayouts.LTE_SIB_READ
import com.efira.app.modem.qc.DiagStats
import com.efira.app.modem.qc.L3Message
import com.efira.app.modem.qc.QcDecode
import com.efira.app.modem.qc.QcLogRaw
import com.efira.app.modem.qc.hexToBytes
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

class MtkCompatTest {
    private val decoder = MessageDecoder { File("src/main/assets", it).inputStream() }

    private fun putBits(buf: ByteArray, bit: Int, width: Int, value: Long) {
        for (i in 0 until width) {
            if (((value shr i) and 1L) == 1L) {
                val at = bit + i
                buf[at / 8] = (buf[at / 8].toInt() or (1 shl (at % 8))).toByte()
            }
        }
    }

    private fun agentEm(emInfo: Int, bodySize: Int, fill: (ByteBuffer) -> Unit): Pair<MtkLayout.Message, ByteArray> {
        val raw = agentRaw(emInfo, bodySize, fill)
        val msg = MtkEmFallback.resolveAgent(raw)
        assertNotNull("Expected MtkEmFallback for em_info=$emInfo", msg)
        return msg!! to raw
    }

    /** An agent engineering record (0x13) of [emInfo] with a [bodySize]-byte body. */
    private fun agentRaw(emInfo: Int, bodySize: Int, fill: (ByteBuffer) -> Unit = {}): ByteArray {
        val raw = ByteArray(60 + bodySize)
        raw[0] = 0x13
        raw[1] = (raw.size and 0xFF).toByte()
        raw[2] = ((raw.size shr 8) and 0xFF).toByte()
        raw[3] = ((raw.size shr 16) and 0xFF).toByte()
        raw[4] = 0x10 // protocol stack 1
        val bb = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
        bb.putInt(24, bodySize + 8) // llen
        bb.putInt(56, emInfo)
        fill(bb)
        return raw
    }

    @Test
    fun lteSibRead0x7104ProvidesTxAntennasAndBandwidthFallback() {
        val sibBody = ByteArray(24)
        putBits(sibBody, 0, 8, 2) // version 2
        putBits(sibBody, 8, 8, 0) // MIBSIB Read Result = 0 (read successful)
        putBits(sibBody, 16, 16, 214) // PCI
        putBits(sibBody, 32, 32, 1300) // EARFCN
        putBits(sibBody, 64, 8, 4) // Antennas = 4 TX
        putBits(sibBody, 72, 8, 6) // Bandwidth = 6 -> 20 MHz

        val parsed = MtkLte.sibRead(sibBody)!!
        assertEquals(214, parsed.pci)
        assertEquals(1300L, parsed.earfcn)
        assertEquals(4, parsed.txAntennas)
        assertEquals(20.0, parsed.bandwidthMhz!!, 0.001)

        // Read failure (result = 1) must be ignored.
        val failed = sibBody.copyOf().also { it[1] = 1 }
        assertNull(MtkLte.sibRead(failed))

        // Serving measurement v1 has no bandwidth and no PBCH record: 0x7104 fills both tx and bw.
        val servBody = ByteArray(48)
        putBits(servBody, 0, 8, 1) // version 1
        putBits(servBody, 8, 9, 214) // PCI
        putBits(servBody, 17, 3, 0) // PCell
        putBits(servBody, 32, 16, 1300) // EARFCN
        putBits(servBody, 59, 5, 1) // 1 occasion
        putBits(servBody, 96, 16, (-88).toLong()) // RSRP
        putBits(servBody, 144, 8, (-9).toLong()) // RSRQ
        putBits(servBody, 224, 8, 16L) // SINR

        val stats = MtkLte.statistics(
            listOf(
                MtkNr.Record(LTE_SERVING, 100, servBody, protocol = 1),
                MtkNr.Record(LTE_SIB_READ, 500, sibBody, protocol = 1),
            ),
        )!!
        val c0 = stats.getJSONArray("carriers").getJSONObject(0)
        assertEquals(20.0, c0.getDouble("bw"), 0.001)
        assertEquals(4, c0.getInt("tx"))
    }

    @Test
    fun nrPagingEventsAreSignalling() {
        // The modem passes on that a paging came (0x9617), not the message: an entry with what the event says.
        fun told(body: ByteArray): String {
            val message = QcDecode.log(QcLogRaw(7, 2_000, 1, 0x9133, body)) as L3Message
            assertEquals("NR_RRC false PCCH Paging null", "${message.layer} ${message.uplink} ${message.channel} ${message.name} ${message.detail}")
            val tree = decoder.decode(message)!!
            assertEquals("NR Paging Event", tree.name)
            return tree.children.joinToString { "${it.name}=${it.value ?: it.children.joinToString("+") { one -> one.value!! }}" }
        }
        // Real ones of a Dimensity 1050 (version 1) and 8400 (version 2), for other phones.
        assertEquals("pagingRecordMatch=not matched", told(hexToBytes("01000000")))
        assertEquals("pagingRecordMatch=not matched, systemFrameNumber=964, subframe=7, slot=0", told(hexToBytes("0200c40307000000")))
        val mine = ByteArray(12)
        putBits(mine, 0, 8, 2) // version
        putBits(mine, 16, 16, 512) // sfn
        putBits(mine, 32, 8, 4) // sf
        putBits(mine, 40, 8, 1) // slot
        putBits(mine, 48, 8, 1) // a record matched
        putBits(mine, 56, 8, 1) // one of them
        putBits(mine, 64, 8, 0) // by the 5G-S-TMSI
        assertEquals("pagingRecordMatch=matched, matchedRecords=ng-5G-S-TMSI, systemFrameNumber=512, subframe=4, slot=1", told(mine))
        // Of a version the app does not know nothing is made.
        assertNull(QcDecode.log(QcLogRaw(7, 2_000, 1, 0x9133, hexToBytes("09000000"))))
    }

    @Test
    fun theLteStateIsTheModems() {
        val heard = MtkNr.Heard()
        val body = ByteArray(40)
        putBits(body, 0, 8, 3) // version
        putBits(body, 8, 9, 77) // PCI
        putBits(body, 32, 17, 1300) // EARFCN
        putBits(body, 59, 5, 1) // one occasion
        putBits(body, 96, 16, -95L and 0xFFFF) // RSRP
        val reading = Reading.Cells(RadioSnapshot(SourceKind.MEDIATEK, 0, listOf(SimRadio(1, 0, "", NetworkMode.NONE, emptyList()))))
        fun state(vararg events: String): String? {
            for (event in events) heard.on(0x7602, hexToBytes(event), 0)
            return MediatekSource.withRecords(reading, listOf(MtkNr.Record(LTE_SERVING, 50, body, protocol = 1)), heard = mapOf(1 to heard)).snapshot.sims.single().diag!!.lteRrcState
        }
        // Bodies as logged: camped, a request, up, released, camped, no service.
        assertNull(state())
        assertEquals("Idle Camped", state("0102ff"))
        assertEquals("Connecting", state("01030b"))
        assertEquals("Connected", state("010420"))
        // Leaving for another technology is no state of its own.
        assertEquals("Connected", state("0406ff"))
        assertEquals("Closing", state("040527"))
        assertEquals("Idle Camped", state("0402ff"))
        assertEquals("IRAT To LTE Started", state("0407ff"))
        assertNull(state("010001"))
    }

    @Test
    fun ntnRecordsGiveNoCell() {
        // NTN IoT records (0xA040 signal, 0xA241 serving cell, 0xAA0B RX signal) are logged, not read: a SIM with no
        // LTE or NR measurement gets neither a cell nor NB-IoT figures from them.
        val servBody = ByteArray(32)
        putBits(servBody, 0, 8, 1) // v1
        putBits(servBody, 16, 16, 255) // DL Band 255 (L-band NTN)
        putBits(servBody, 32, 32, 255_100) // DL EARFCN
        putBits(servBody, 80, 16, 123) // PCI
        val sigBody = ByteArray(36)
        putBits(sigBody, 0, 8, 2) // v2
        putBits(sigBody, 8, 8, 1) // Coverage Status
        putBits(sigBody, 16, 16, (-118).toLong()) // Serving RSRP
        putBits(sigBody, 56, 8, 6L) // Serving SNR
        putBits(sigBody, 112, 16, 123L) // pci
        putBits(sigBody, 128, 32, 255_100L) // earfcn
        val il1Body = ByteArray(20)
        putBits(il1Body, 0, 8, 1) // v1
        putBits(il1Body, 16, 16, 77) // pci
        putBits(il1Body, 32, 32, 255_200) // earfcn
        putBits(il1Body, 64, 16, (-115).toLong()) // rx0_rsrp

        val sim = SimRadio(1, 0, "", NetworkMode.NONE, emptyList())
        val reading = Reading.Cells(RadioSnapshot(SourceKind.MEDIATEK, 0, listOf(sim)))
        val records = listOf(
            MtkNr.Record(0xA241, 100, servBody, protocol = 1),
            MtkNr.Record(0xA040, 100, sigBody, protocol = 1),
            MtkNr.Record(0xAA0B, 100, il1Body, protocol = 1),
        )
        val out = MediatekSource.withRecords(reading, records).snapshot.sims.single()
        assertEquals(sim, out)
        assertNull(out.diag)
        assertTrue(out.cells.isEmpty())
    }

    @Test
    fun gsmTasAndWcdmaTasEmFallbacksDecode() {
        // GSM em=950 (L1 TAS): fills RX level and C/I (= raw / 64.0 dB) when measurement report has neither.
        val gsmMeas = agentEm(6, 728) { b ->
            b.put(60 + 0, 3) // IDLE
            b.putShort(60 + 2, 42) // ARFCN
            b.put(60 + 4, 12) // BSIC
            b.putShort(60 + 8, -1000) // sentinel (-250 dBm -> ignored)
        }
        val gsmTas = agentEm(950, 72) { b ->
            b.put(60 + 0, 1) // utas_info_valid
            b.putShort(60 + 4, -74) // gsm_tx_antenna_rxLevel
            b.putShort(60 + 6, -79) // gsm_drx_antenna_rxLevel
            b.putInt(60 + 8, 1280) // 1280 / 64.0 = 20.0 dB
        }
        val gsmTold = MtkGsm.read(gsmMeas, null, tas = gsmTas)!!
        assertEquals(-74.0, gsmTold.rxDbm!!, 0.001)
        assertEquals(20.0, gsmTold.gsm.getDouble("ci"), 0.001)

        // WCDMA em=70 (RRC Status uarfcn_dl/psc fallback) + em=201 (L1 TAS V2 36B).
        val wGen = agentEm(70, 10) { b ->
            b.put(60 + 0, 0)
            b.put(60 + 1, 4) // CELL_DCH
            b.putShort(60 + 2, 10712) // uarfcn_dl
            b.putShort(60 + 4, 333) // psc
        }
        val wTas = agentEm(201, 36) { b ->
            b.put(60 + 0, 1)
            b.putShort(60 + 2, 1) // band 1
            b.putShort(60 + 4, -85) // rscp_max
            b.putShort(60 + 6, -7) // ecno_max
            b.putShort(60 + 8, -78) // rssi_max
            b.putShort(60 + 10, 12) // dpcch_tx_pwr
            b.putShort(60 + 30, -79) // tx_index_rssi
            b.putShort(60 + 32, -83) // rx_index_rssi
        }
        val wTold = MtkWcdma.read(mapOf(wGen.first.name to wGen, wTas.first.name to wTas))!!
        val wStats = DiagStats.parse(JSONObject().put("ms", 1000).put("carriers", JSONArray()).put("wcdma", wTold.wcdma)).wcdma!!
        assertEquals("CELL_DCH", wStats.rrcState)
        assertEquals(10712, wStats.cell!!.dlUarfcn)
        assertEquals(333, wStats.cell.psc)
        assertEquals(12.0, wStats.txPower!!, 0.001)
        assertEquals(-78.0, wStats.rssi!!, 0.001)
        // TAS V2's per-antenna RSSI is not read.
        assertNull(wStats.rssiRx)

        // Speech Voice Quality em=631 is not read.
        assertNull(MtkEmFallback.resolveAgent(agentRaw(631, 52)))
    }

    @Test
    fun cdmaAndEvdoEmMessagesDecodeIntoDiagCdmaAndDiagEvdo() {
        // Not read: the L1D state (em=770), EV-DO RLP counts (em=840) and registration state (em=898) are not the 1x
        // searcher state, the EV-DO AT state or a physical-layer packet error rate.
        for (em in listOf(770, 840, 898)) assertNull(MtkEmFallback.resolveAgent(agentRaw(em, 96)))
        // A modem that sends only the radio info of the 1x voice layer (em=880): channel, band class, pilot PN.
        val rtt = agentEm(880, 40) { b ->
            b.putShort(60 + 0, 384)
            b.putShort(60 + 2, 1)
            b.putShort(60 + 4, 72)
        }
        assertEquals("1 384 72", MtkCdma.read(mapOf(rtt.first.name to rtt))!!.cdma!!.let { "${it.getInt("band")} ${it.getInt("ch")} ${it.getInt("pn")}" })
        val tasV2 = agentEm(782, 20) { b ->
            b.putShort(60 + 0, 283) // Channel
            b.putShort(60 + 2, 0) // BandClass 0
            b.putShort(60 + 4, 168) // PilotPnOffset
            b.putShort(60 + 6, 14) // TxPower
            b.putShort(60 + 16, -82) // RxPower
            b.putShort(60 + 18, -86) // DRxPower
        }
        val crc = agentEm(775, 32) { b ->
            // Slot 0: rate=4, good (qual=1)
            b.put(60 + 8, 4); b.put(60 + 9, 1); b.putInt(60 + 12, 10)
            // Slot 1: rate=4, bad (qual=0) -> 50.0% FER
            b.put(60 + 24, 4); b.put(60 + 25, 0); b.putInt(60 + 28, 20)
        }
        val xl3Set = agentEm(816, 100) { b ->
            b.put(60 + 3, 2) // 2 active pilots
            b.putShort(60 + 4, 168); b.put(60 + 8, 14) // -7.0 dB
            b.putShort(60 + 16, 204); b.put(60 + 20, 22) // -11.0 dB
        }
        val evServing = agentEm(826, 8) { b ->
            b.put(60 + 0, 0) // BC0
            b.putShort(60 + 2, 384) // Channel
            b.putShort(60 + 4, 312) // RefPilotPN
        }

        val messages = mapOf(
            tasV2.first.name to tasV2,
            crc.first.name to crc,
            xl3Set.first.name to xl3Set,
            evServing.first.name to evServing,
        )
        val emptySim = Reading.Cells(RadioSnapshot(SourceKind.MEDIATEK, 0, listOf(SimRadio(1, 0, "", NetworkMode.NONE, emptyList()))))
        val seeded = MediatekSource.seedLegacy(emptySim, mapOf(1 to messages))
        val sim = MediatekSource.withCdma(seeded, mapOf(1 to messages)).snapshot.sims.single()

        assertEquals(Rat.CDMA, sim.primary!!.rat)
        assertEquals(168, sim.primary!!.pci)
        assertEquals(283, sim.primary!!.arfcn)
        assertEquals(listOf(204), sim.neighbours.map { it.pci })

        val cdma = sim.diag!!.cdma!!
        assertEquals(0, cdma.band)
        assertEquals(283, cdma.channel)
        assertEquals(168, cdma.pn)
        assertNull(cdma.state)
        assertEquals(-82.0, cdma.rssi!!, 0.001)
        assertEquals(listOf(-82.0, -86.0), cdma.rssiRx)
        assertEquals(-7.0, cdma.ecio!!, 0.001)
        assertEquals(14.0, cdma.txPower!!, 0.001)
        assertEquals(50.0, cdma.fer!!, 0.001)
        assertEquals(2, cdma.pilots.size)

        val evdo = sim.diag!!.evdo!!
        assertEquals(0, evdo.band)
        assertEquals(384, evdo.channel)
        assertEquals(312, evdo.pn)
        assertNull(evdo.state)
        assertNull(evdo.per)
    }
}
