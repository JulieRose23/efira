package com.efira.app.modem

import com.efira.app.modem.asn1.MessageDecoder
import com.efira.app.modem.qc.L3
import com.efira.app.modem.qc.L3Message
import com.efira.app.modem.qc.RachLogs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Event names from synthetic logs and messages (ASN.1-encoded from invented values). */
class EventTrackerTest {
    private val decoder = MessageDecoder { File("src/main/assets", it).inputStream() }
    private val tracker = EventTracker { decoder.decode(it) }
    private var number = 0L

    private fun bytes(hex: String) = ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    /** LTE RRC OTA, header version 27: PCI 51 on EARFCN 1500, channel number [pdu], then the message. */
    private fun rrc(pdu: Int, hex: String, sim: Int = 1): L3Message {
        val message = bytes(hex)
        val header = intArrayOf(0x1B, 0x10, 0x10, 0x0F, 0x90, 0x01, 51, 0, 0xDC, 0x05, 0, 0, 0x04, 0x19, pdu, 0, 0, 0, 0, message.size, 0)
        return L3.parse(++number, 5_000, sim, L3.LTE_RRC, ByteArray(header.size) { header[it].toByte() } + message)!!
    }

    private fun nas(code: Int, vararg message: Int) = L3.parse(++number, 5_000, 1, code, ByteArray(4) + ByteArray(message.size) { message[it].toByte() })!!

    private fun titles(vararg logs: com.efira.app.modem.qc.ModemLog) = logs.flatMap(tracker::on).map { it.title }

    private companion object {
        const val UL_CCCH = 10
        const val DL_DCCH = 9
        const val UL_DCCH = 11
        const val REQUEST = "511223344556"
        const val SETUP_COMPLETE = "2200040e90"
        const val RELEASE = "2a02"
        const val MEASUREMENTS = "22100540400a40a162024b4e100001006180"
        const val GAP_RELEASE = "22100040"
        const val REMOVE_FIRST = "2210020000"
        const val HANDOVER = "2208209a0514a246800005000000"
        const val RECONFIGURED = "1200"
        const val REPORT_1 = "0810285001352d"
        const val REPORT_2 = "0810a85001352d"
        const val REESTABLISH = "0246833abcd4"
    }

    @Test
    fun aRegistrationHandedOnTwice() {
        fun request(at: Long) = L3.nrNasMessage(++number, at, 1, bytes("7e004109000bf662f220"), uplink = true, sm = false)!!
        // MediaTek 5G modems log each message twice (as sent and whole): one event. A later one is a new attempt.
        assertEquals(listOf("NR_Registration_Attempt", "NR_Registration_Attempt"), titles(request(1_000), request(1_004), request(16_000)))
    }

    @Test
    fun aConnectionFromTheAccessToItsEnd() {
        val access = listOf(
            RachLogs.MAC_TRIGGER to "01020000030820000101009cff02183008300007000417000400030a2c0105000408000005021800010000112233445566013fff06006eaabb000000",
            RachLogs.ML1_MSG1 to "2800000088022d0b15c32e000000c541c571c671050000001000000000000000",
            RachLogs.ML1_MSG2 to "1800000008850c05c5910500",
            RachLogs.ML1_MSG3 to "2800000068b9817145212818",
            RachLogs.ML1_MSG4 to "01000000c7c9e30c",
            RachLogs.MAC_ATTEMPT to "010100000631340001000100010711ff9eff00000121430500b4dc000012000320061f11223344556600904c000010000100000000050000",
        ).map { (code, hex) -> RachLogs.parse(++number, 5_000, 1, code, bytes(hex))!! }
        val events = (listOf(rrc(UL_CCCH, REQUEST)) + access + rrc(UL_DCCH, SETUP_COMPLETE) + rrc(DL_DCCH, RELEASE)).flatMap(tracker::on)
        assertEquals(
            listOf(
                "ERRC_Connection_Attempt", "LTE_RACH_Attempt", "LTE_RACH_Msg1", "LTE_RACH_Msg2", "LTE_RACH_Msg3", "LTE_RACH_Msg4", "LTE_RACH_Attempt_OK",
                "ERRC_Connection_Setup_OK", "ERRC_Connection_Complete",
            ),
            events.map { it.title },
        )
        assertEquals("EARFCN:1500, PCI: 51", events.first().detail)
        assertEquals("Connection Request", events[1].detail)
        assertEquals("Preamble 17, 16 dBm", events[2].detail)
        assertEquals("TA 5", events[3].detail)
        assertEquals("other", events.last().detail)
        assertEquals(0, events.first().slot)
        assertEquals(false, tracker.connected(0))
        assertNull(tracker.connected(1))
    }

    @Test
    fun aTryThatFailedSaysHow() {
        val end = RachLogs.parse(1, 0, 2, RachLogs.MAC_ATTEMPT, bytes("0101000006310e0001000101010411ff9eff"))!!
        val event = tracker.on(end).single()
        assertEquals("LTE_RACH_Attempt_Failure", event.title)
        assertEquals("Failure at Msg2, try 1", event.detail)
        assertEquals(1, event.slot)
    }

    @Test
    fun measurementGapsAndTheEventsTheMeasurementsReport() {
        val set = tracker.on(rrc(DL_DCCH, MEASUREMENTS)).single()
        assertEquals("LTE_MeasGap_Setup", set.title)
        assertEquals("gp0 12", set.detail)
        assertEquals(true, tracker.connected(0))
        // Measurement 1 is configured for A3; measurement 2 is periodic, so no event.
        val reported = tracker.on(rrc(UL_DCCH, REPORT_1)).single()
        assertEquals("ERRC_Meas_Event_A3", reported.title)
        assertEquals("PCell −101 dBm, PCI 77 −96 dBm", reported.detail)
        assertTrue(tracker.on(rrc(UL_DCCH, REPORT_2)).isEmpty())
        // The other SIM has no measurement config.
        assertTrue(tracker.on(rrc(UL_DCCH, REPORT_1, sim = 2)).isEmpty())
        assertEquals(listOf("LTE_MeasGap_Release"), titles(rrc(DL_DCCH, GAP_RELEASE)))
        // A removed measurement reports no event; a new connection starts with no measurements.
        assertTrue(titles(rrc(DL_DCCH, REMOVE_FIRST), rrc(UL_DCCH, REPORT_1)).isEmpty())
        tracker.on(rrc(DL_DCCH, MEASUREMENTS))
        assertEquals(listOf("ERRC_Connection_Complete"), titles(rrc(DL_DCCH, RELEASE)))
        assertTrue(tracker.on(rrc(UL_DCCH, REPORT_1)).isEmpty())
    }

    @Test
    fun aHandoverThatWorksAndOneThatDoesNot() {
        val ordered = tracker.on(rrc(DL_DCCH, HANDOVER)).single()
        assertEquals("LTE_Handover_Attempt", ordered.title)
        assertEquals("EARFCN:1300, PCI: 77", ordered.detail)
        assertEquals(listOf("LTE_Handover_Complete"), titles(rrc(UL_DCCH, RECONFIGURED)))
        // Reconfiguration complete without a preceding handover is no event.
        assertTrue(titles(rrc(UL_DCCH, RECONFIGURED)).isEmpty())
        tracker.on(rrc(DL_DCCH, HANDOVER))
        val failed = tracker.on(rrc(UL_CCCH, REESTABLISH))
        assertEquals(listOf("LTE_Handover_Failure", "LTE_Radio_Link_Failure"), failed.map { it.title })
        assertEquals("handover failure, EARFCN:1500, PCI: 51", failed.last().detail)
    }

    @Test
    fun registrationAndBearers() {
        assertEquals(
            listOf("Attach_Attempt", "Default_EPS_Bearer_Activation_Attempt", "Attach", "TAU_Attempt", "TAU_Complete", "Detach"),
            titles(
                nas(L3.LTE_EMM_OUT, 0x07, 0x41), nas(L3.LTE_ESM_IN, 0x52, 0x01, 0xC1), nas(L3.LTE_EMM_IN, 0x07, 0x42),
                nas(L3.LTE_EMM_OUT, 0x07, 0x48), nas(L3.LTE_EMM_IN, 0x07, 0x49), nas(L3.LTE_EMM_OUT, 0x07, 0x45),
            ),
        )
        // Most messages are no event.
        assertTrue(titles(nas(L3.LTE_EMM_IN, 0x07, 0x61), nas(L3.LTE_EMM_OUT, 0x07, 0x43)).isEmpty())
        // A modem that passes a whole integrity-only PDU (MediaTek): the Extended Service Request's service type
        // follows the 6-byte security header.
        val esr = L3.lteNasMessage(++number, 5_000, 1, bytes("171122334405074c00"), uplink = true, esm = false)!!
        assertEquals("Extended Service Request", esr.name)
        assertEquals(listOf("Extended_Service_Request", "Outgoing_Call_Attempt"), titles(esr))
        // A message logged protected and plain (Qualcomm, Shannon) is one row (QcDecode with a stream): one event.
        val stream = com.efira.app.modem.qc.L3Stream()
        fun logged(code: Int, hex: String) = com.efira.app.modem.qc.QcDecode.log(com.efira.app.modem.qc.QcLogRaw(++number, 6_000 + number, 1, code, bytes("01090500$hex")), stream)
        val tau = "0748010bf600f11000010123456789"
        assertEquals(listOf("TAU_Attempt"), listOfNotNull(logged(L3.LTE_EMM_OUT, tau), logged(L3.LTE_EMM_PROT_OUT, "171122334405$tau")).flatMap(tracker::on).map { it.title })
    }

    @Test
    fun whatTheReadingsThemselvesShow() {
        fun cell(pci: Int, arfcn: Int, rat: Rat = Rat.LTE) = RadioCell(rat = rat, role = CellRole.PRIMARY, pci = pci, arfcn = arfcn)
        fun sim(mode: NetworkMode, vararg cells: RadioCell) = SimRadio(1, 0, "", mode, cells.toList())
        val on72 = sim(NetworkMode.LTE, cell(72, 1600))
        val found = ModemEvents.between(sim(NetworkMode.NONE), on72, 1).single()
        assertEquals("LTE_Cell_Selection", found.title)
        assertEquals("EARFCN:1600, PCI: 72", found.detail)
        assertEquals(listOf("No_Service_Mode"), ModemEvents.between(on72, sim(NetworkMode.NONE), 1).map { it.title })
        val on80 = sim(NetworkMode.LTE, cell(80, 1600))
        // Idle: reselection. Connected: the signalling reports the handover. Unknown state (no root): a plain change.
        assertEquals(listOf("LTE_Cell_Reselection"), ModemEvents.between(on72, on80, 1, connected = false).map { it.title })
        assertTrue(ModemEvents.between(on72, on80, 1, connected = true).isEmpty())
        assertEquals(listOf("LTE_Cell_Change"), ModemEvents.between(on72, on80, 1).map { it.title })
        assertEquals(listOf("RAT_Change"), ModemEvents.between(on72, sim(NetworkMode.WCDMA, cell(300, 10588, Rat.WCDMA)), 1).map { it.title })
        val aggregated = sim(NetworkMode.LTE_CA, cell(72, 1600), RadioCell(rat = Rat.LTE, role = CellRole.SECONDARY, pci = 9, arfcn = 3050))
        assertEquals(listOf("LTE_CA_Activation", "LTE_SCell_Added"), ModemEvents.between(on72, aggregated, 1).map { it.title })
        assertEquals(listOf("LTE_CA_Deactivation", "LTE_SCell_Removed"), ModemEvents.between(aggregated, on72, 1).map { it.title })
        // A text screen (Samsung's service mode) opened or closed between the two: its carriers became known or unknown,
        // none was added. While it is there on both sides, or the modem itself lists them, a change is one.
        val screen = com.efira.app.modem.qc.DiagStats(1_000L, emptyList(), ratesMeasured = false)
        val listed = com.efira.app.modem.qc.DiagStats(1_000L, emptyList())
        assertTrue(ModemEvents.between(on72, aggregated.copy(diag = screen), 1).isEmpty())
        assertTrue(ModemEvents.between(aggregated.copy(diag = screen), on72, 1).isEmpty())
        assertEquals(listOf("LTE_CA_Activation", "LTE_SCell_Added"), ModemEvents.between(on72.copy(diag = screen), aggregated.copy(diag = screen), 1).map { it.title })
        assertEquals(listOf("LTE_CA_Activation", "LTE_SCell_Added"), ModemEvents.between(on72, aggregated.copy(diag = listed), 1).map { it.title })
        // The serving cell is Android's all along.
        assertEquals(listOf("LTE_Cell_Change"), ModemEvents.between(on80, aggregated.copy(diag = screen), 1).map { it.title })
        assertTrue(ModemEvents.between(on72, on72, 1).isEmpty())
    }

    @Test
    fun anIdentityThatComesLaterIsNoChangeOfCell() {
        fun on(id: Long?, pci: Int = 72) =
            SimRadio(1, 0, "", NetworkMode.LTE, listOf(RadioCell(rat = Rat.LTE, role = CellRole.PRIMARY, pci = pci, arfcn = 1600, cellId = id)))
        fun titles(before: SimRadio, now: SimRadio) = ModemEvents.between(before, now, 1, connected = false).map { it.title }
        assertTrue(titles(on(null), on(256)).isEmpty())
        assertTrue(titles(on(256), on(null)).isEmpty())
        assertEquals(listOf("LTE_Cell_Reselection"), titles(on(256), on(null, pci = 80)))
        assertEquals("another cell with the same PCI", listOf("LTE_Cell_Reselection"), titles(on(256), on(257)))
    }
}
