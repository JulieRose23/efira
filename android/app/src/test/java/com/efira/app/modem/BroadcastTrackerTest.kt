package com.efira.app.modem

import com.efira.app.modem.asn1.MessageDecoder
import com.efira.app.modem.qc.L3
import com.efira.app.modem.qc.L3Message
import com.efira.app.modem.qc.RachConfig
import com.efira.app.modem.qc.RachGrant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Uplink cyclic prefix and random access settings from synthetic SIBs and handover commands (UPER-encoded). */
class BroadcastTrackerTest {
    private val decoder = MessageDecoder { File("src/main/assets", it).inputStream() }
    private val tracker = BroadcastTracker { decoder.decode(it) }
    private var number = 0L

    /** LTE RRC OTA, header version 27: PCI [pci] on EARFCN 1500, channel number [pdu], then the message. */
    private fun rrc(pdu: Int, hex: String, pci: Int = 51, sim: Int = 1): L3Message {
        val message = ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        val header = intArrayOf(0x1B, 0x10, 0x10, 0x0F, 0x90, 0x01, pci, 0, 0xDC, 0x05, 0, 0, 0x04, 0x19, pdu, 0, 0, 0, 0, message.size, 0)
        return L3.parse(++number, 5_000, sim, L3.LTE_RRC, ByteArray(header.size) { header[it].toByte() } + message)!!
    }

    private companion object {
        const val BCCH = 3
        const val DL_DCCH = 9
        const val SIB2_NORMAL = "00000c61bf8c92c0d4165a000000100481ab155596dcc00c"
        const val SIB2_EXTENDED = "00000c61bf8c92c0d4165a000000100481ab1555d6dcc00c"
        const val SIB3_ONLY = "000440e81148"
        const val HANDOVER_TO_EXTENDED = "2208209a0514a246800005000004"
        const val HANDOVER_TO_NORMAL = "2208209a0514a246800005000000"
    }

    @Test
    fun sib2NamesTheCellsUplinkPrefix() {
        assertTrue(tracker.on(rrc(BCCH, SIB2_NORMAL)))
        assertEquals(mapOf(BroadcastTracker.key(0, 1500, 51) to false), tracker.uplinkPrefixes())
        // A repeat changes nothing; another cell or the other SIM with the extended prefix does.
        assertFalse(tracker.on(rrc(BCCH, SIB2_NORMAL)))
        assertTrue(tracker.on(rrc(BCCH, SIB2_EXTENDED, pci = 52)))
        assertTrue(tracker.on(rrc(BCCH, SIB2_EXTENDED, sim = 2)))
        assertEquals(
            mapOf(BroadcastTracker.key(0, 1500, 51) to false, BroadcastTracker.key(0, 1500, 52) to true, BroadcastTracker.key(1, 1500, 51) to true),
            tracker.uplinkPrefixes(),
        )
        // System information without SIB2 changes nothing.
        assertFalse(tracker.on(rrc(BCCH, SIB3_ONLY, pci = 60)))
        assertEquals(3, tracker.uplinkPrefixes().size)
    }

    @Test
    fun aHandoverCommandNamesItForTheTargetCell() {
        assertTrue(tracker.on(rrc(DL_DCCH, HANDOVER_TO_EXTENDED)))
        assertEquals(mapOf(BroadcastTracker.key(0, 1300, 77) to true), tracker.uplinkPrefixes())
        assertTrue(tracker.on(rrc(DL_DCCH, HANDOVER_TO_NORMAL)))
        assertEquals(mapOf(BroadcastTracker.key(0, 1300, 77) to false), tracker.uplinkPrefixes())
    }

    @Test
    fun sib2AndAHandoverNameTheRandomAccessSettings() {
        assertTrue(tracker.on(rrc(BCCH, SIB2_NORMAL)))
        val settings = LteAccessSettings(prachConfigIndex = 3, frequencyOffset = 5, rootSequence = 300, zeroCorrelationZone = 10, highSpeed = false, msg3Offset = 4)
        assertEquals(settings, tracker.accessSettings(0, 1500, 51)!!.copy(common = null))
        val common = tracker.accessSettings(0, 1500, 51)!!.common!!
        assertEquals(listOf(52, 52, -104, 2, 10, 10, 64, 5), with(common) { listOf(preambles, groupASize, targetPower, rampingStep, maxPreambles, responseWindow, contentionTimerMs, maxMsg3Transmissions) })
        assertNull(tracker.accessSettings(1, 1500, 51))
        // The handover's target: only the root sequence.
        assertTrue(tracker.on(rrc(DL_DCCH, HANDOVER_TO_NORMAL)))
        assertEquals(LteAccessSettings(rootSequence = 5, handoverPreamble = 0), tracker.accessSettings(0, 1300, 77))
        // The modem's own settings stay.
        val own = RachConfig(-98, 2, 40, 48, 10, 64, null, null, null, 6, null, null, null, null, 5, 10)
        val filled = settings.fill(own)
        assertEquals(6, filled.prachConfigIndex)
        assertEquals(300, filled.rootSequence)
        assertEquals(4, filled.msg3Offset)
        assertNull(filled.maxPower)
    }

    /** A handover contends unless its command assigned the preamble; the target's settings are the command's. */
    @Test
    fun aHandoversKindComesFromItsTarget() {
        val target = LteAccessSettings(prachConfigIndex = 3, common = RachConfig(-104, 2, 28, 36, 10, 64, null, null, null, null, null, null, null, null, 5, 10))
        fun handover(preamble: Int) = RachAccess(
            1_000, RachReason.HANDOVER, null, null, null,
            listOf(RachAttempt(preamble = preamble, grant = RachGrant(false, 0, 6, false, false), rbStart = 13, rbCount = 3, mcs = 0, result = RachResult.SUCCESS, closed = true)),
        )
        val dedicated = handover(35).on(target.copy(handoverPreamble = 35))
        assertEquals(false, dedicated.contention)
        assertNull(dedicated.last!!.rbCount)
        assertNull(dedicated.last!!.contentionPassed)
        assertEquals(36, dedicated.config!!.preambles)
        assertEquals(3, dedicated.config!!.prachConfigIndex)
        // The command is not known: neither is the kind.
        assertNull(handover(35).on(target).contention)
        val random = handover(12).on(target.copy(handoverPreamble = 0))
        assertEquals(true, random.contention)
        assertEquals(3, random.last!!.rbCount)
        assertEquals(true, random.last!!.contentionPassed)
    }

    @Test
    fun aMessageWithoutItsCellTakesTheServingOne() {
        val bytes = ByteArray(SIB2_NORMAL.length / 2) { SIB2_NORMAL.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        val message = L3.lteRrcMessage(1, 5_000, 1, "BCCH-DL-SCH", bytes, null, null)
        assertTrue(tracker.isCandidate(message))
        assertFalse(tracker.on(message))
        assertTrue(tracker.on(message, 2850 to 438))
        assertEquals(300, tracker.accessSettings(0, 2850, 438)!!.rootSequence)
    }
}
