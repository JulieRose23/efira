package com.efira.app.modem.mtk

import com.efira.app.modem.CellRole
import com.efira.app.modem.NetworkMode
import com.efira.app.modem.RadioCell
import com.efira.app.modem.RadioSnapshot
import com.efira.app.modem.Rat
import com.efira.app.modem.Reading
import com.efira.app.modem.SimRadio
import com.efira.app.modem.SourceKind
import com.efira.app.modem.qc.hexToBytes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 3G from MediaTek engineering messages ([MtkWcdma]), laid out per a Dimensity 8400 md1_mdmlayout (resources
 * mtk/dimensity8400_wcdma_layout.txt, array elements as the helper writes them). No real message has been captured yet:
 * records are a real engineering message header with values placed per the layout, in the engineering mode's units (cell
 * selection RSCP and Ec/No in 1/4096 dB, connected mode in whole dB).
 */
class MtkWcdmaTest {
    private val layout = MtkLayout.parse(javaClass.getResourceAsStream("/mtk/dimensity8400_wcdma_layout.txt")!!.bufferedReader().readLines().asSequence())

    /** A real engineering message header (from a 2G measurement report) with a zeroed body. */
    private val head = javaClass.getResourceAsStream("/mtk/dimensity8400_gsm.txt")!!.bufferedReader().readLines()
        .first { it.startsWith("EM ") }.let { hexToBytes(it.removePrefix("EM ")) }.copyOfRange(0, 56)

    private fun record(name: String, size: Int, vararg values: Pair<String, Number>): Pair<MtkLayout.Message, ByteArray> {
        val id = layout.idOf(name)!!
        val message = layout.message(id)!!
        val bytes = head + ByteArray(size - 56)
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        buffer.putInt(20, id)
        for ((field, value) in values) {
            val (path, shift) = field.split('+').let { it[0] to (it.getOrNull(1)?.toInt() ?: 0) }
            val f = message.fields.getValue(path)
            val at = f.offset + shift
            when (f.size) {
                1 -> bytes[at] = value.toInt().toByte()
                2 -> buffer.putShort(at, value.toInt().toShort())
                else -> buffer.putInt(at, value.toInt())
            }
        }
        return message to bytes
    }

    private fun serving() = record(
        "MSG_ID_FDD_EM_CSCE_SERV_CELL_S_STATUS_IND", 200,
        "serv_cell.uarfcn_DL" to 10712, "serv_cell.psc" to 123, "serv_cell.rscp" to -85 * 4096, "serv_cell.ec_no" to -30720, "serv_cell.band" to 1,
        "serv_cell.rssi" to -70 * 4096, "serv_cell.cell_identity" to 11_259_375, "serv_cell.multi_plmn_count" to 1,
        "serv_cell.multi_plmn_id[0].mcc1" to 2, "serv_cell.multi_plmn_id[0].mcc2" to 5, "serv_cell.multi_plmn_id[0].mcc3" to 5,
        "serv_cell.multi_plmn_id[0].mnc1" to 0, "serv_cell.multi_plmn_id[0].mnc2" to 6, "serv_cell.multi_plmn_id[0].mnc3" to 0x0F,
        "serv_cell.lac_valid" to 1, "serv_cell.lac" to 0x1234,
    )

    private fun connection(): Pair<MtkLayout.Message, ByteArray> {
        val stride = layout.message(layout.idOf("MSG_ID_FDD_EM_MEME_DCH_UMTS_CELL_INFO_IND")!!)!!.fields.getValue("umts_cell_list[0]").size
        fun cell(k: Int, uarfcn: Int, psc: Int, rscp: Int, ecno: Int, type: Int) = listOf(
            "umts_cell_list[0].UARFCN+${k * stride}" to uarfcn, "umts_cell_list[0].PSC+${k * stride}" to psc, "umts_cell_list[0].RSCP+${k * stride}" to rscp,
            "umts_cell_list[0].ECN0+${k * stride}" to ecno, "umts_cell_list[0].cell_type+${k * stride}" to type,
        )
        return record(
            "MSG_ID_FDD_EM_MEME_DCH_UMTS_CELL_INFO_IND", 64 + 3 * stride + 16, "num_cells" to 3,
            *(cell(0, 10712, 200, -95, -12, 3) + cell(1, 10712, 123, -80, -5, 0) + cell(2, 10737, 300, -101, -15, 4)).toTypedArray(),
        )
    }

    private fun sim(vararg cells: RadioCell) = Reading.Cells(RadioSnapshot(SourceKind.MEDIATEK, 0, listOf(SimRadio(1, 0, "SIM", NetworkMode.WCDMA, cells.toList()))))

    private val android = RadioCell(rat = Rat.WCDMA, role = CellRole.PRIMARY, mcc = "255", mnc = "06", pci = 123, arfcn = 10712, rsrp = -99.0, rsrq = -20.0, cellId = 1)
    private val listed = RadioCell(rat = Rat.WCDMA, role = CellRole.NEIGHBOUR, pci = 77, arfcn = 10712, rsrp = -100.0)

    @Test
    fun theCampedCell() {
        val sim = MediatekSource.withWcdma(sim(android, listed), mapOf(1 to mapOf("MSG_ID_FDD_EM_CSCE_SERV_CELL_S_STATUS_IND" to serving()))).snapshot.sims.single()
        val p = sim.primary!!
        assertEquals("10712/123 -85.0 -7.5 -70.0 255-06 4660 11259375 1", "${p.arfcn}/${p.pci} ${p.rsrp} ${p.rsrq} ${p.rssi} ${p.mcc}-${p.mnc} ${p.tac} ${p.cellId} ${p.band}")
        // Idle: no neighbours are read from this modem; Android's are kept.
        assertEquals(listOf(77), sim.neighbours.map { it.pci })
        // Whole dB where a modem reports them that way.
        val whole = record("MSG_ID_FDD_EM_CSCE_SERV_CELL_S_STATUS_IND", 200, "serv_cell.uarfcn_DL" to 10712, "serv_cell.psc" to 123, "serv_cell.rscp" to -85, "serv_cell.ec_no" to -7)
        assertEquals("-85.0 -7.0", MtkWcdma.read(mapOf("MSG_ID_FDD_EM_CSCE_SERV_CELL_S_STATUS_IND" to whole))!!.serving!!.let { "${it.rsrp} ${it.rsrq}" })
    }

    @Test
    fun aConnectionsPilotSet() {
        val messages = mapOf(
            "MSG_ID_FDD_EM_CSCE_SERV_CELL_S_STATUS_IND" to serving(),
            "MSG_ID_FDD_EM_MEME_DCH_UMTS_CELL_INFO_IND" to connection(),
            "MSG_ID_FDD_EM_URR_3G_GENERAL_STATUS_IND" to record("MSG_ID_FDD_EM_URR_3G_GENERAL_STATUS_IND", 80, "uas_3g_general_status.umts_rrc_state" to 4),
            "MSG_ID_FDD_EM_UL1_RFPD_AVG_INFO_IND" to record("MSG_ID_FDD_EM_UL1_RFPD_AVG_INFO_IND", 72, "Avg_TX_power" to 12),
        )
        val read = MediatekSource.withWcdma(sim(android, listed), mapOf(1 to messages))
        val sim = read.snapshot.sims.single()
        // The active set's cell with its identity from cell selection (same cell); the rest of the pilot set replaces
        // Android's neighbours.
        val p = sim.primary!!
        assertEquals("10712/123 -80.0 -5.0 11259375 4660", "${p.arfcn}/${p.pci} ${p.rsrp} ${p.rsrq} ${p.cellId} ${p.tac}")
        assertEquals("200 300", sim.neighbours.joinToString(" ") { "${it.pci}" })
        assertEquals("CELL_DCH 12.0", sim.diag!!.wcdma!!.let { "${it.rrcState} ${it.txPower}" })
        assertEquals(setOf(0), read.stats.keys)
        // The HS-DSCH serving cell is the primary, whether or not it is the strongest active one.
        val hs = messages + ("MSG_ID_FDD_EM_MEME_DCH_H_SERVING_CELL_INFO_IND" to record(
            "MSG_ID_FDD_EM_MEME_DCH_H_SERVING_CELL_INFO_IND", 76, "HSDSCH_Serving_UARFCN" to 10712, "HSDSCH_Serving_PSC" to 200,
        ))
        assertEquals(200, MediatekSource.withWcdma(sim(android, listed), mapOf(1 to hs)).snapshot.sims.single().primary!!.pci)
        // Android has the SIM on another RAT: no 3G data.
        val gsm = sim(RadioCell(rat = Rat.GSM, role = CellRole.PRIMARY, arfcn = 71))
        assertNull(MediatekSource.withWcdma(gsm, mapOf(1 to messages)).snapshot.sims.single().diag)
    }

    private fun fallbackAgent(emInfo: Int, bodySize: Int, write: (ByteBuffer) -> Unit): Pair<MtkLayout.Message, ByteArray> {
        val bytes = agentRaw(emInfo, bodySize, write)
        return MtkEmFallback.resolveAgent(bytes)!! to bytes
    }

    private fun agentRaw(emInfo: Int, bodySize: Int, write: (ByteBuffer) -> Unit = {}): ByteArray {
        val total = 60 + bodySize
        val bytes = ByteArray(total)
        bytes[0] = 0x13
        bytes[1] = (total and 0xFF).toByte()
        bytes[2] = ((total shr 8) and 0xFF).toByte()
        bytes[3] = ((total shr 16) and 0xFF).toByte()
        bytes[4] = 0x18
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        buf.putInt(24, bodySize + 8)
        buf.putInt(56, emInfo)
        write(buf)
        return bytes
    }

    @Test
    fun idleNeighboursHspaRlcAndFallbackWithoutLayout() {
        val serv = fallbackAgent(75, 132) { b ->
            b.putShort(60 + 2, 10712); b.putShort(60 + 4, 123)
            b.putInt(60 + 20, -84 * 4096); b.putInt(60 + 24, -24576)
            b.put(60 + 31, 1); b.putInt(60 + 32, -71 * 4096); b.putInt(60 + 36, 11_259_375)
            b.put(60 + 49, 1); b.put(60 + 50, 2); b.put(60 + 51, 5); b.put(60 + 52, 5)
            b.put(60 + 53, 0); b.put(60 + 54, 6); b.put(60 + 55, 0x0F)
            b.put(60 + 86, 1); b.putShort(60 + 88, 0x1234); b.put(60 + 90, 1); b.put(60 + 91, 42)
            b.putShort(60 + 126, 9762)
        }
        val neigh = fallbackAgent(76, 4 + 2 * 112) { b ->
            b.put(60 + 0, 2); b.put(60 + 1, 1); b.put(60 + 2, 0)
            b.putShort(60 + 6, 10712); b.putShort(60 + 8, 210); b.putInt(60 + 24, -92 * 4096); b.putInt(60 + 28, -40960)
            b.putShort(60 + 112 + 6, 10737); b.putShort(60 + 112 + 8, 315); b.putInt(60 + 112 + 24, -98 * 4096); b.putInt(60 + 112 + 28, -49152)
        }
        val hspaStats = fallbackAgent(178, 48) { b ->
            b.put(60 + 0, 1) // dl_64qam_on
            b.put(60 + 2, 1); b.put(60 + 3, 0) // ul_16qam_on, edch_tti=2ms
            b.put(60 + 6, 1); b.putShort(60 + 8, 10737); b.putShort(60 + 10, 315); b.put(60 + 12, 1) // DC-HSDPA secondary
            b.putShort(60 + 14, 7); b.putShort(60 + 16, 12); b.put(60 + 20, 2); b.putShort(60 + 22, 15); b.putShort(60 + 24, 24); b.putShort(60 + 26, 5)
            b.putShort(60 + 28, 9); b.putShort(60 + 30, 14); b.put(60 + 34, 1); b.putShort(60 + 36, 10); b.putShort(60 + 38, 19); b.putShort(60 + 40, 10)
            b.putShort(60 + 42, 92); b.putShort(60 + 44, 15)
        }
        val rlcTput = fallbackAgent(191, 12) { b ->
            b.putInt(60 + 0, 3_500_000); b.putInt(60 + 4, 28_000_000); b.putInt(60 + 8, 4)
        }
        // HSPA config (em=160) and RLC stats (em=190) are not read.
        for (em in listOf(160, 190)) assertNull(MtkEmFallback.resolveAgent(agentRaw(em, 32)))
        val speech = fallbackAgent(630, 4) { b ->
            b.put(60 + 0, 34); b.put(60 + 1, 34); b.put(60 + 2, 2) // AMR-WB 12.65 on 3G CS
        }
        val call = MtkCall().also { it.speech(speech.first, speech.second) }
        val messages = mapOf(serv.first.name to serv, neigh.first.name to neigh, hspaStats.first.name to hspaStats, rlcTput.first.name to rlcTput)
        // Offline seed without Android cells: seedLegacy + withWcdma populates primary, idle neighbours, HSDPA, RLC and CS speech.
        val emptySim = Reading.Cells(RadioSnapshot(SourceKind.MEDIATEK, 0, listOf(SimRadio(1, 0, "", NetworkMode.NONE, emptyList()))))
        val seeded = MediatekSource.seedLegacy(emptySim, mapOf(1 to messages))
        val out = MediatekSource.withWcdma(seeded, mapOf(1 to messages), mapOf(1 to call)).snapshot.sims.single()
        assertEquals("10712/123 -84.0 -6.0", "${out.primary!!.arfcn}/${out.primary!!.pci} ${out.primary!!.rsrp} ${out.primary!!.rsrq}")
        assertEquals(listOf(210, 315), out.neighbours.map { it.pci })
        val w = out.diag!!.wcdma!!
        assertEquals(9762, w.cell!!.ulUarfcn)
        assertNull(w.cell!!.rac)
        assertNull(w.cell!!.cellId)
        // The RLC rate each way; no error or retransmission share.
        assertEquals(28.0, w.rlcDownMbps!!, 1e-6)
        assertEquals(3.5, w.rlcUpMbps!!, 1e-6)
        assertNull(w.rlcDownError)
        assertNull(w.rlcUpRetx)
        // DC-HSDPA with each carrier's CQI and codes. No rate is measured (no zero), and the BLER fields count no
        // received blocks: no BLER. No iBLER, modulation or HSUPA.
        val h = w.hsdpa!!
        assertEquals(true, h.dualCarrier)
        assertEquals("24.0 15.0", "${h.cqi} ${h.codes}")
        assertEquals(listOf("0 24.0 15.0", "1 19.0 10.0"), h.carriers.map { "${it.index} ${it.cqi} ${it.codes}" })
        assertTrue(h.carriers.all { it.mbps == null && it.mbpsScheduled == null && it.bler == null && it.modulation == null })
        assertNull(h.mbps)
        assertNull(h.mbpsScheduled)
        assertEquals(false, h.qam64)
        assertEquals("null null null null", "${h.bler} ${h.initialBler} ${h.modulation} ${h.dtx}")
        assertNull(w.hsupa)
        assertEquals("AMR-WB 12.65", out.diag!!.speech!!.down)
        // In CELL_DCH the secondary carrier is marked set 1 among the pilot set.
        val pilots = fallbackAgent(500, 4 + 2 * 84) { b ->
            b.put(60 + 2, 2)
            b.putShort(60 + 4, 10712); b.putShort(60 + 6, 123); b.putInt(60 + 8, -82); b.putInt(60 + 12, -6); b.put(60 + 16, 0)
            b.putShort(60 + 4 + 84, 10737); b.putShort(60 + 6 + 84, 315); b.putInt(60 + 8 + 84, -85); b.putInt(60 + 12 + 84, -7); b.put(60 + 16 + 84, 1)
        }
        val dc = MediatekSource.withWcdma(sim(android), mapOf(1 to mapOf(pilots.first.name to pilots, hspaStats.first.name to hspaStats))).snapshot.sims.single().diag!!.wcdma!!
        assertEquals(listOf("10712/123 0", "10737/315 1"), dc.cells.map { "${it.uarfcn}/${it.psc} ${it.set}" })
        // Connected mode: cell_type 1 (intra-monitored) is NOT active set (only 0 is active set).
        val dch = fallbackAgent(500, 4 + 2 * 84) { b ->
            b.put(60 + 2, 2)
            // Stronger cell is monitored (type 1); weaker cell is active (type 0).
            b.putShort(60 + 4, 10712); b.putShort(60 + 6, 400); b.putInt(60 + 8, -70); b.putInt(60 + 12, -4); b.put(60 + 16, 1)
            b.putShort(60 + 4 + 84, 10712); b.putShort(60 + 6 + 84, 123); b.putInt(60 + 8 + 84, -82); b.putInt(60 + 12 + 84, -6); b.put(60 + 16 + 84, 0)
        }
        val dchOut = MediatekSource.withWcdma(sim(android, listed), mapOf(1 to mapOf(dch.first.name to dch))).snapshot.sims.single()
        assertEquals(123, dchOut.primary!!.pci)
        assertEquals(listOf(400), dchOut.neighbours.map { it.pci })
    }
}
