package com.efira.app.modem.mtk

import com.efira.app.modem.CellRole
import com.efira.app.modem.NetworkMode
import com.efira.app.modem.RachResult
import com.efira.app.modem.RachTracker
import com.efira.app.modem.RadioCell
import com.efira.app.modem.RadioSnapshot
import com.efira.app.modem.Rat
import com.efira.app.modem.Reading
import com.efira.app.modem.SimRadio
import com.efira.app.modem.SourceKind
import com.efira.app.modem.qc.DiagStats
import com.efira.app.modem.qc.QcLogRaw
import com.efira.app.modem.qc.QcDecode
import com.efira.app.modem.qc.RachLog
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Engineering messages from a Helio A22 (MT6761, MOLY.LR12A) as md_monitor sent them, with the md1_mdmlayout fields
 * these tests read (resources/mtk). SIM 1: roaming on Telekom.de (B3 1300 / 429, then B8 3749 / 140 after
 * airplane mode); SIM 2: Vodafone.de (B7 2850 / 494). The random access is SIM 1's after airplane mode, with its
 * contention identity and Msg3 zeroed.
 */
class MtkMonitorTest {
    private val layout = MtkLayout.parse(javaClass.getResourceAsStream("/mtk/md1_mdmlayout_mt6761.txt")!!.bufferedReader().lineSequence())

    private fun bytes(name: String): ByteArray {
        val text = javaClass.getResourceAsStream("/mtk/$name.hex")!!.bufferedReader().readText().trim()
        return ByteArray(text.length / 2) { text.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }

    private fun message(name: String) = layout.message(layout.idOf(name)!!)!!

    @Test
    fun modulesNameTheirSim() {
        assertEquals(1, layout.simOf(752))
        assertEquals(2, layout.simOf(753))
        assertEquals(2, layout.simOf(664))
        assertEquals(1, layout.simOf(626))
        assertEquals(2, layout.simOf(627))
    }

    @Test
    fun el1StatusWithItsUplink() {
        val carriers = MtkEm.el1Status(message(MtkEm.EL1_STATUS), bytes("el1"))
        assertEquals(1, carriers.size)
        val pcell = carriers[0]
        assertEquals(7, pcell.band)
        assertEquals(494, pcell.pci)
        assertEquals(2850, pcell.earfcn)
        assertEquals(20000, pcell.bandwidthKhz)
        assertEquals(-95.0, pcell.rsrp!!, 0.0)
        assertEquals(listOf(-98.0, -95.0), pcell.rsrpRx)
        assertEquals(listOf(-88.0, -84.0), pcell.rssiRx)
        assertEquals(2, pcell.txPorts)
        // Idle: nothing scheduled, the L1 writes "none" values (65535, 255, −50 dBm), which are dropped.
        assertNull(pcell.cqi)
        assertNull(pcell.mcs)
        assertNull(pcell.modulation)
        assertTrue(pcell.sinrRx.isEmpty())
        val up = pcell.up!!
        assertNull(up.pusch)
        assertNull(up.pucch)
        // Its "tx_ant" (0 here, transmitting) is the antenna's index, not their count: no "Antennas".
        assertEquals(0, message(MtkEm.EL1_STATUS).int(bytes("el1"), "ul_info[0].tx_ant"))
        assertNull(DiagStats.parse(JSONObject(MtkEm.statistics(carriers, null, null, null, null).toString())).carriers.single().ulAntennas)
    }

    @Test
    fun neighboursAsRrcMeasuredThem() {
        val measured = MtkEm.mobMeas(message(MtkEm.MOB_MEAS), bytes("mob"))!!
        assertEquals(2850, measured.earfcn)
        assertEquals(494, measured.pci)
        assertEquals(7, measured.band)
        assertEquals(-95.5, measured.rsrp!!, 0.0)
        assertEquals(8.0, measured.snr!!, 0.0)
        assertEquals(
            listOf(
                MtkEm.Neighbour(2850, 420, -99.0, -13.25),
                MtkEm.Neighbour(6300, 238, -87.75, -12.5),
                MtkEm.Neighbour(100, 477, -92.75, -7.25),
                MtkEm.Neighbour(1801, 237, -104.25, -8.25),
                MtkEm.Neighbour(1801, 81, -109.5, -10.5),
            ),
            measured.neighbours,
        )
    }

    private fun reading(vararg cells: RadioCell, mode: NetworkMode = NetworkMode.LTE_CA, slot: Int = 1) =
        Reading.Cells(RadioSnapshot(SourceKind.MEDIATEK, 0, listOf(SimRadio(slot + 1, slot, "SIM", mode, cells.toList()))))

    /**
     * The modem's cells take precedence over Android's: the L1's cell while Android still reports the pre-handover one,
     * RRC-measured neighbours instead of Android's, and the identity from RRC.
     */
    @Test
    fun theModemsCellsBeforeAndroids() {
        val got = mapOf(2 to mapOf(MtkEm.EL1_STATUS to bytes("el1"), MtkEm.MOB_MEAS to bytes("mob")))
        val left = RadioCell(rat = Rat.LTE, role = CellRole.PRIMARY, mcc = "262", mnc = "02", tac = 1, cellId = 1, pci = 429, arfcn = 1300, rsrp = -80.0)
        val listed = RadioCell(rat = Rat.LTE, role = CellRole.NEIGHBOUR, pci = 430, arfcn = 1300, rsrp = -90.0)
        val sim = MediatekSource.merged(reading(left, listed), layout, got).snapshot.sims.single()
        val p = sim.primary!!
        assertEquals("2850/494 262-02 null null 7 20000 -95.0", "${p.arfcn}/${p.pci} ${p.mcc}-${p.mnc} ${p.tac} ${p.cellId} ${p.band} ${p.bandwidthKhz} ${p.rsrp}")
        assertEquals(NetworkMode.LTE, sim.mode)
        assertEquals(listOf(81, 237, 238, 420, 477), sim.neighbours.mapNotNull { it.pci }.sorted())
        assertEquals(-87.75, sim.neighbours.single { it.pci == 238 }.rsrp!!, 0.0)
        // On another RAT Android's cell is kept: the L1's last status lingers for seconds after leaving LTE.
        val wcdma = RadioCell(rat = Rat.WCDMA, role = CellRole.PRIMARY, pci = 100, arfcn = 10700)
        assertEquals(Rat.WCDMA, MediatekSource.merged(reading(wcdma, mode = NetworkMode.WCDMA), layout, got).snapshot.sims.single().primary!!.rat)
        // Without the L1 status (the other SIM's): RRC levels take precedence over Android's.
        val same = left.copy(pci = 494, arfcn = 2850)
        val rrc = MediatekSource.merged(reading(same), layout, mapOf(2 to mapOf(MtkEm.MOB_MEAS to bytes("mob")))).snapshot.sims.single().primary!!
        assertEquals("-95.5 8.0", "${rrc.rsrp} ${rrc.sinr}")
        // The identity from RRC takes precedence over Android's.
        val named = MediatekSource.merged(reading(left.copy(pci = 140, arfcn = 3749), slot = 0), layout, mapOf(1 to mapOf(MtkEm.SERVING to bytes("serving"))))
            .snapshot.sims.single().primary!!
        assertEquals("26881287 1498 8 10000", "${named.cellId} ${named.tac} ${named.band} ${named.bandwidthKhz}")
    }

    @Test
    fun servingCellIdentity() {
        val serving = MtkEm.serving(message(MtkEm.SERVING), bytes("serving"))!!
        assertEquals(3749, serving.earfcn)
        assertEquals(140, serving.pci)
        assertEquals(26881287L, serving.cellId)
        assertEquals(1498, serving.tac)
        assertEquals(21749, serving.ulEarfcn)
        assertEquals(8, serving.band)
        assertEquals(10000, serving.bandwidthKhz)
    }

    @Test
    fun statisticsReadAsTheOtherModems() {
        val carriers = MtkEm.el1Status(message(MtkEm.EL1_STATUS), bytes("el1"))
        val measured = MtkEm.mobMeas(message(MtkEm.MOB_MEAS), bytes("mob"))
        val data = MtkEm.dataRates(message(MtkEm.PS_RATE), bytes("ps"))
        val stats = DiagStats.parse(JSONObject(MtkEm.statistics(carriers, measured, null, data, 4).toString()))
        val pcell = stats.forPcell(2850, 494)!!
        assertEquals(-95.0, pcell.rsrp!!, 0.0)
        assertEquals(20.0, pcell.bandwidthMhz!!, 0.0)
        assertEquals(listOf<Double?>(-98.0, -95.0), pcell.rsrpRx)
        assertEquals(0.0, pcell.mbps, 0.0)
        assertEquals(4, stats.lteTimingAdvance)
        assertEquals(5, stats.lteNeighbours.size)
        assertEquals(238, stats.lteNeighbours.first().pci)
        assertNotNull(stats.lteLayers)
        assertNull(stats.lteLayers!!.rlcDown)
    }

    @Test
    fun macCountsStandInForTheL1() {
        // SIM 1 (Telekom.de) during a download: no L1 status, but a MAC one (500 ms).
        val mac = MtkEm.mac(message(MtkEm.MAC_500), bytes("mac"))!!
        // Four times the message's count (its counters cover half of the 500 ms, per the measured data rate).
        assertEquals(0.488416, mac.down, 1e-9)
        assertEquals(0.063104, mac.up, 1e-9)
        assertEquals(72, mac.blocks)
        assertEquals(0.0, mac.bler!!, 0.0)
        assertEquals(3 * 100.0 / 17, mac.ulBler!!, 1e-9)
        val measured = MtkEm.mobMeas(message(MtkEm.MOB_MEAS), bytes("mob"))!!
        val stats = DiagStats.parse(JSONObject(MtkEm.statistics(listOf(measured.asCarrier(null)), measured, mac, null, null).toString()))
        val pcell = stats.forPcell(2850, 494)!!
        assertEquals(0.488416, pcell.mbps, 1e-9)
        assertEquals(0.063104, pcell.ulMbps!!, 1e-9)
        assertEquals(72, pcell.transportBlocks)
        assertEquals(-95.5, pcell.rsrp!!, 0.0)
        assertEquals(20.0, pcell.bandwidthMhz!!, 0.0)
    }

    @Test
    fun downlinkBlocksDuringASpeedTest() {
        // SIM 1 at about 60 Mbit/s (UPCM reported 7.5 MB/s that second): 400 blocks over 243 ms.
        val blocks = MtkEm.dlBlocks(message(MtkEm.DL_TBS), bytes("tbs"))!!
        assertEquals(400, blocks.count)
        assertEquals(243, blocks.spanMs)
        assertEquals(1_853_915L, blocks.bytes)
        assertEquals(61.03, blocks.mbps, 0.01)
        assertEquals(1646, blocks.perSecond)
        val mac = MtkEm.mac(message(MtkEm.MAC_500), bytes("mac"))!!
        val measured = MtkEm.mobMeas(message(MtkEm.MOB_MEAS), bytes("mob"))!!
        val stats = DiagStats.parse(JSONObject(MtkEm.statistics(listOf(measured.asCarrier(null)), measured, mac, null, null, blocks).toString()))
        val pcell = stats.forPcell(2850, 494)!!
        assertEquals(61.03, pcell.mbps, 0.01)
        assertEquals(1646, pcell.transportBlocks)
        assertEquals(61.03, stats.lteLayers!!.macDown, 0.01)
    }

    @Test
    fun sim1ThroughTheRil() {
        // SIM 1 (Telekom.de) during a download: the L1 status as rild logged it (+ENWINFO 249, cut after 500 bytes),
        // with the helper's 28-byte header; plus its PUSCH and uplink rate (291, 943).
        val carriers = MtkEm.el1Status(message(MtkEm.EL1_STATUS), bytes("el1_ril"))
        val pcell = carriers.single()
        assertEquals(1300, pcell.earfcn)
        assertEquals(429, pcell.pci)
        assertEquals(5_959_742L, pcell.downBytes)
        assertEquals(22, pcell.mcs)
        assertEquals(75, pcell.rbs)
        assertEquals("64QAM", pcell.modulation)
        assertEquals(listOf("64QAM", "64QAM"), pcell.modulations)
        assertEquals(2, pcell.rank)
        assertEquals(11, pcell.cqi)
        assertEquals(1557, pcell.blocks)
        assertEquals(9, pcell.bler)
        assertEquals(4, pcell.transmissionMode)
        assertEquals(2, pcell.rsrpRx.size)
        // The uplink part is beyond the cut.
        assertNull(pcell.up?.bytes)
        val ciq = MtkEm.ciq(message(MtkEm.CIQ_PUSCH), bytes("ciq_ril"))!!
        assertEquals(15, ciq.power)
        assertEquals(listOf(4L, 99L, 0L, 0L), ciq.ranks)
        assertEquals(1.327248, MtkEm.ulRate(message(MtkEm.UL_TPUT), bytes("ultput_ril"))!!, 1e-9)
        assertEquals(true, MtkEm.ulRate(message(MtkEm.UL_TPUT), bytes("ultput_up_ril"))!! > 17.0)
        val stats = DiagStats.parse(JSONObject(MtkEm.statistics(carriers, null, null, null, null, null, ciq, 1.327248).toString()))
        val diag = stats.forPcell(1300, 429)!!
        assertEquals(47.68, diag.mbps, 0.01)
        assertEquals(1.327248, diag.ulMbps!!, 1e-9)
        assertEquals(15.0, diag.ulPower!!, 0.0)
        assertEquals(22.0, diag.mcs!!, 0.0)
        assertEquals(75.0, diag.rbs!!, 0.0)
        assertEquals("64QAM", diag.modulation)
        assertEquals(listOf(4L, 99L, 0L, 0L), diag.ranks)
    }

    @Test
    fun puschTransmissionsThroughTheRil() {
        // SIM 1 uploading (speed test, 15 Mbit/s): the first 12 PUSCH transmissions of a report (+ENWINFO 932; the 12th
        // cut after its power, RBs, modulation and retransmission flag), 4 of them retransmissions.
        val pusch = MtkEm.puschReport(message(MtkEm.PUSCH_RPT), bytes("pusch_ril"))!!
        assertEquals(12, pusch.transmissions)
        assertEquals(58.75, pusch.rbs, 0.01)
        assertEquals("16QAM", pusch.modulation)
        assertEquals(listOf(0L, 0L, 12L, 0L, 0L), pusch.mods)
        assertEquals(20.75, pusch.power!!, 0.01)
        assertEquals(33.33, pusch.retransmitted, 0.01)
        val carriers = MtkEm.el1Status(message(MtkEm.EL1_STATUS), bytes("el1_ril"))
        val stats = DiagStats.parse(JSONObject(MtkEm.statistics(carriers, null, null, null, null, null, null, 15.0, pusch).toString()))
        val diag = stats.forPcell(1300, 429)!!
        assertEquals(58.75, diag.ulRbs!!, 0.01)
        assertEquals("16QAM", diag.ulModulation)
        assertEquals(listOf(0L, 0L, 12L, 0L, 0L), diag.ulMods)
        assertEquals(20.75, diag.ulPower!!, 0.01)
        assertEquals(33.33, diag.ulBler!!, 0.01)
        assertNull(diag.ulMcs)
    }

    @Test
    fun randomAccessInTheProcedureOrder() {
        val builder = MtkRach.Builder()
        // In arrival order: trigger, Msg2, end, success, Msg4.
        val raws = ArrayList<QcLogRaw>()
        var number = 1L
        for ((name, file) in listOf(MtkRach.TRIGGER to "trigger", MtkRach.MSG2 to "msg2", MtkRach.FINISH to "finish", MtkRach.SUCCESS to "success", MtkRach.MSG4 to "msg4")) {
            for ((code, json) in builder.on(name, message(name), bytes(file))) raws += QcLogRaw(number++, 1_000 + number, 1, code, json.toString().toByteArray())
        }
        assertEquals(listOf(MtkRach.CODE_TRIGGER, MtkRach.CODE_MSG2, MtkRach.CODE_MSG4, MtkRach.CODE_END), raws.map { it.code })
        assertTrue(builder.flush().isEmpty())
        val tracker = RachTracker()
        for (raw in raws) tracker.on(QcDecode.log(raw) as RachLog)
        val access = tracker.of(0).single()
        assertEquals(com.efira.app.modem.RachReason.CONNECTION_REQUEST, access.reason)
        assertEquals(true, access.contention)
        assertEquals(-104, access.config!!.targetPower)
        assertEquals(2, access.config!!.rampingStep)
        assertEquals(52, access.config!!.preambles)
        assertEquals(10, access.config!!.maxPreambles)
        assertEquals(64, access.config!!.contentionTimerMs)
        val attempt = access.attempts.single()
        assertEquals(RachResult.SUCCESS, attempt.result)
        assertEquals(4, attempt.timingAdvance)
        assertEquals(12220, attempt.temporaryRnti)
        assertEquals(true, attempt.contentionPassed)
        assertEquals(3749, attempt.earfcn)
        assertEquals(140, attempt.pci)
        assertNotNull(attempt.grant)
    }

    @Test
    fun anEndWithoutItsMsg4GoesWhenFlushed() {
        val builder = MtkRach.Builder()
        builder.on(MtkRach.TRIGGER, message(MtkRach.TRIGGER), bytes("trigger"))
        builder.on(MtkRach.FINISH, message(MtkRach.FINISH), bytes("finish"))
        assertTrue(builder.on(MtkRach.SUCCESS, message(MtkRach.SUCCESS), bytes("success")).isEmpty())
        assertEquals(listOf(MtkRach.CODE_END), builder.flush().map { it.first })
        // Msg4 of an already finished access is ignored.
        assertTrue(builder.on(MtkRach.MSG4, message(MtkRach.MSG4), bytes("msg4")).isEmpty())
    }
}
