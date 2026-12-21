package com.efira.app.modem.qc

import com.efira.app.modem.CellRole
import com.efira.app.modem.NetworkMode
import com.efira.app.modem.Rat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * An iPhone's QMI from its system log, turned into readings. Real packets from SIM 1 of an iPhone
 * (Telekom.de) as CommCenter logged them with the Baseband profile: one second of system info, signal info and Apple's
 * 0x5556, and a later signal info with the NR leg measured. Levels as `log show` prints them; cells as the modem
 * trace names them.
 */
class IphoneQmiTest {
    private val packets = javaClass.getResourceAsStream("/modem/iphone/qmi-rounds.txt")!!.bufferedReader().readLines()
        .filter { it.isNotBlank() }.mapNotNull(IphoneQmi::packet)

    @Test
    fun anIndicationReadsAsTheAnswerToItsRequest() {
        val signal = packets.first { it.message == 0x0051 }
        val reply = IphoneQmi.answer(signal)!!
        assertTrue(reply.ok)
        assertEquals(0x0051, reply.message)
        val levels = NasSignal.of(reply)
        assertEquals(-104, levels.lteRsrp)
        assertEquals(-8, levels.lteRsrq)
        assertEquals(-76, levels.lteRssi)
        assertEquals(12.0, levels.lteSnr!!, 0.0)
        assertNull(levels.nrRsrp)
    }

    @Test
    fun aSecondOfMessagesIsAReadingWithTheAggregationAndItsWidths() {
        val readings = IphoneQmi.readings(packets)
        assertEquals(listOf(1796737614999L, 1796737620999L), readings.map { it.first })
        val sim = readings[0].second.single()
        assertEquals(0, sim.slot)
        assertEquals(NetworkMode.LTE_CA, sim.mode)
        val primary = sim.primary!!
        assertEquals(Rat.LTE, primary.rat)
        assertEquals(1300, primary.arfcn)
        assertEquals(429, primary.pci)
        assertEquals(3, primary.band)
        assertEquals(1498, primary.tac)
        assertEquals(26881280L, primary.cellId)
        assertEquals("262", primary.mcc)
        assertEquals("01", primary.mnc)
        assertEquals(20_000, primary.bandwidthKhz)
        assertEquals(-104.0, primary.rsrp!!, 0.0)
        assertEquals(12.0, primary.sinr!!, 0.0)
        assertEquals(listOf(1444 to 386, 6400 to 55), sim.secondary.map { it.arfcn to it.pci }.sortedBy { it.first })
        assertTrue(sim.secondary.all { it.bandwidthKhz == 10_000 })
        // No NR level in this second's signal info: no NR leg, although Apple's message names the NR cell.
        assertTrue(sim.cells.none { it.rat == Rat.NR })
    }

    @Test
    fun theNrLegComesWithItsLevels() {
        val sim = IphoneQmi.readings(packets)[1].second.single()
        assertEquals(NetworkMode.NR_NSA, sim.mode)
        val leg = sim.cells.single { it.rat == Rat.NR }
        assertEquals(CellRole.SECONDARY, leg.role)
        assertEquals(431070, leg.arfcn)
        assertEquals(85, leg.pci)
        assertEquals(-108.0, leg.rsrp!!, 0.0)
        assertEquals(-11.0, leg.rsrq!!, 0.0)
        assertEquals(17.0, leg.sinr!!, 0.0)
        assertEquals(20_000, leg.bandwidthKhz)
    }

    @Test
    fun saIsTheNrCellAloneWithItsIdentityChannelAndWidth() {
        // The same iPhone switched to SA: Apple's 0x5556 first still NSA (B3 with the n78 leg), then SA (0xE0 / 0xE2);
        // SA system info with NR values under Apple's numbers; signal info with NR levels.
        val sa = javaClass.getResourceAsStream("/modem/iphone/sa.txt")!!.bufferedReader().readLines()
            .filter { it.isNotBlank() }.mapNotNull(IphoneQmi::packet)
        val readings = IphoneQmi.readings(sa)
        assertEquals(listOf(1796746964999L, 1796746968999L), readings.map { it.first })
        val sim = readings[0].second.single()
        assertEquals(NetworkMode.NR_SA, sim.mode)
        val cell = sim.cells.single()
        assertEquals(Rat.NR, cell.rat)
        assertEquals(CellRole.PRIMARY, cell.role)
        assertEquals(431070, cell.arfcn)
        assertEquals(85, cell.pci)
        // 431070 is n1, n65 and n66: QMI names no band, and none is picked.
        assertNull(cell.band)
        assertEquals(20_000, cell.bandwidthKhz)
        assertEquals(31021, cell.tac)
        assertEquals(21252260864L, cell.cellId)
        assertEquals("262", cell.mcc)
        assertEquals("01", cell.mnc)
        assertNull(cell.rsrp)
        val measured = readings[1].second.single().primary!!
        assertEquals(-109.0, measured.rsrp!!, 0.0)
        assertEquals(-11.0, measured.rsrq!!, 0.0)
        assertEquals(12.8, measured.sinr!!, 0.0)
        assertEquals(31021, measured.tac)
    }

    @Test
    fun applesSystemInfoGoesUnderTheNumbersOfAndroids() {
        // NR's status 0x4C, cell 0x4D, TAC 0x52, PCI 0x56, identity 0x60, network 0x61, channel 0x64 → 0x4A … 0x60.
        val sa = javaClass.getResourceAsStream("/modem/iphone/sa.txt")!!.bufferedReader().readLines()
            .filter { it.isNotBlank() }.mapNotNull(IphoneQmi::packet)
        val system = NasSystem.of(IphoneQmi.answer(sa.first { it.message == 0x004E })!!)
        assertTrue(system.inService(Rat.NR))
        assertTrue(!system.inService(Rat.LTE))
        assertEquals(85, system.nrPci)
        assertEquals(431070L, system.nrArfcn)
        assertEquals(31021, system.nrTac)
        assertEquals(21252260864L, system.nrCellId)
        assertEquals(NasPlmn("262", "01"), system.network)
        assertEquals(NasPlmn("262", "01"), system.camp(Rat.NR)!!.network)
        // NSA system info keeps its LTE (first file: LTE in service, NR status "none").
        val nsa = NasSystem.of(IphoneQmi.answer(packets.first { it.message == 0x004E })!!)
        assertTrue(nsa.inService(Rat.LTE))
        assertTrue(!nsa.inService(Rat.NR))
    }

    @Test
    fun theCallsCodecComesFromIosMediaSessionWhileItIsOn() {
        // A VoLTE call's media settings (service 0x52, message 0x0043): payload type, frame length and clock (0x13),
        // codec 1 mode 2 (0x14), its options (0x15); no address or port.
        val codec = IphoneQmi.packet("Q 1 1796760059590 01310000520100050043002500130900686814002800803e691408000100000002000000150b000700000000000000ff0000")!!
        assertEquals("AMR-WB 12.65", IphoneQmi.codecOf(codec.bytes))
        // The session end (0x004F) clears it: the codec belongs to the call only.
        val end = IphoneQmi.packet("Q 1 1796760163758 010c000052010000004f000000")!!
        val withCall = IphoneQmi.readings(packets + codec)
        assertEquals("AMR-WB 12.65", withCall.last().second.single().diag!!.speech!!.down)
        val after = IphoneQmi.readings(packets + codec + end)
        assertNull(after.last().second.single().diag)
    }

    @Test
    fun zerosTheModemToldComingBackToACellAreNoLevels() {
        // A second after returning from a B8 cell: RSRP 0, RSRQ 0, RSSI −125, SNR −18.4.
        val zeros = IphoneQmi.packet(
            "Q 1 1796738182914 01480080030d04c46851003c001406008300000048ff170400008000801802000080a2010032a4200002640001000000000000000000000000a700000095ffffff0000000084e59dbc",
        )!!
        val sim = IphoneQmi.readings(packets + zeros).last().second.single()
        val primary = sim.primary!!
        assertNull(primary.rsrp)
        assertNull(primary.rssi)
        assertNull(primary.sinr)
        assertEquals(1300, primary.arfcn)
    }

    /** [packet] as CommCenter logged it for another QMUX [client], with [sim] (0: none named) at [at]. */
    private fun again(packet: IphoneQmi.Packet, sim: Int, at: Long, client: Int = packet.bytes[5].toInt() and 0xFF) =
        IphoneQmi.Packet(sim, at, packet.bytes.copyOf().also { it[5] = client.toByte() })

    @Test
    fun aSignalIndicationWithoutASimIsTheOnlySimNamedSoFar() {
        // From an hour-long log: client 0x13 never names a SIM, and its indications carry SIM 1's levels.
        val signal = packets.first { it.message == 0x0051 }
        val later = again(signal, 0, 1796737630332L, client = 0x13)
        val readings = IphoneQmi.readings(packets + later)
        assertEquals(listOf(1796737614999L, 1796737620999L, 1796737630999L), readings.map { it.first })
        val sim = readings.last().second.single()
        assertEquals(0, sim.slot)
        assertEquals(-104.0, sim.primary!!.rsrp!!, 0.0)
    }

    @Test
    fun aPacketWithoutASimTakesTheSimItsClientNamedLast() {
        val system = packets.first { it.message == 0x004E }
        val signal = packets.first { it.message == 0x0051 }
        // SIM 2's system info from client 0x02, then that client's signal indication with no SIM named.
        val second = listOf(again(system, 2, 1796737640100L, client = 0x02), again(signal, 0, 1796737640200L, client = 0x02))
        val sims = IphoneQmi.readings(packets + second).last().second
        assertEquals(listOf(0, 1), sims.map { it.slot })
        assertEquals(-104.0, sims[1].primary!!.rsrp!!, 0.0)
        // Before any packet names one: SIM 1 (the modem's primary subscription).
        assertEquals(listOf(1, 1), IphoneQmi.withSims(packets.map { IphoneQmi.Packet(0, it.at, it.bytes) }).take(2).map { it.sim })
        assertEquals(IphoneQmi.readings(packets).map { it.first }, IphoneQmi.readings(packets.map { IphoneQmi.Packet(0, it.at, it.bytes) }).map { it.first })
    }
}
