package com.efira.app.modem

import com.efira.app.modem.qc.L3
import com.efira.app.modem.qc.ModemLog
import com.efira.app.modem.qc.NrConnectionRnti
import com.efira.app.modem.qc.NrPrachSent
import com.efira.app.modem.qc.NrRachRecord
import com.efira.app.modem.qc.NrRachStep
import com.efira.app.modem.qc.QcLogRaw
import com.efira.app.modem.qc.RachLog
import com.efira.app.modem.sec.SdmDecode
import com.efira.app.modem.sec.SdmRaw
import com.efira.app.modem.sec.SdmState
import com.efira.app.ui.modem.prachFormat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** NR random access on Shannon: Pixel 9 records (SA n28, Vodafone.de) and the accesses built from them. */
class NrRachTest {
    /** What the Shannon decoder keeps between readings and packets: each test its own. */
    private val sdm = SdmState()

    private var number = 0L

    private fun hex(text: String): ByteArray = text.split(' ').filter { it.isNotEmpty() }.map { it.toInt(16).toByte() }.toByteArray()

    private fun log(at: Long, sim: Int, command: Int, body: String): ModemLog? =
        SdmDecode.log(QcLogRaw(++number, at, sim, SdmRaw.signalCode(1, command), hex(body)), sdm)

    /** 0xF1 20: try, preamble, SSB, RSRP, TA, the RAR word, step (a byte; a word on interfaces [older] than 9.00). */
    private fun step(at: Long, counter: Int, preamble: Int, rsrp: Int, ta: Int, step: Int, sim: Int = 1, older: Boolean = false): RachLog {
        fun u32(v: Int) = (0..3).joinToString(" ") { "%02x".format((v shr (8 * it)) and 0xFF) }
        val body = listOf(u32(20), u32(1), u32(counter), u32(preamble), u32(3), u32(rsrp), u32(0), u32(ta), u32(if (ta > 0) 16 else 0), if (older) u32(step) else "%02x".format(step))
        return log(at, sim, 0xF1, body.joinToString(" ")) as RachLog
    }

    private fun setupRequest(at: Long, sim: Int = 1) = L3.nrRrcMessage(++number, at, sim, "UL-CCCH", hex("01 9f bf 7e 2b 28"), null, null)

    private fun RachTracker.feed(vararg logs: ModemLog) = logs.forEach { if (it is RachLog) on(it) else if (it is com.efira.app.modem.qc.L3Message) onMessage(it) }

    @Test
    fun decodesTheStepsOfATry() {
        val msg1 = log(1_000, 1, 0xF1, "14 00 00 00 01 00 00 00 01 00 00 00 0b 00 00 00 03 00 00 00 9a ff ff ff 00 00 00 00 00 00 00 00 00 00 00 00 00") as NrRachRecord
        assertEquals(NrRachStep.MSG1, msg1.step)
        assertEquals(1, msg1.counter)
        assertEquals(11, msg1.preamble)
        assertEquals(3, msg1.ssb)
        assertEquals(-102, msg1.ssbRsrp)
        assertNull(msg1.timingAdvance)
        val rar = log(1_001, 1, 0xF1, "14 00 00 00 01 00 00 00 01 00 00 00 0b 00 00 00 03 00 00 00 9a ff ff ff 00 00 00 00 08 00 00 00 10 00 00 00 07") as NrRachRecord
        assertEquals(NrRachStep.RESPONSE, rar.step)
        assertEquals(8, rar.timingAdvance)
        // The helper may drop a preamble record's trailing zeros.
        assertEquals(NrRachStep.MSG1, (log(1_002, 1, 0xF1, "14 00 00 00 01 00 00 00 01 00 00 00 0b 00 00 00 03 00 00 00 9a ff ff ff") as NrRachRecord).step)
    }

    @Test
    fun decodesThePrachAndTheCrnti() {
        val prach = log(1_000, 0, 0xF1, "0c 00 00 00 80 7d 00 00 4b 00 f0 06 13 10 c1 1d dc 47 3d 00 00 00 00 00 00 80 01 00 b2 04 ca 00") as NrPrachSent
        assertEquals(19, prach.configIndex)
        assertEquals(202, prach.powerTenths)
        assertEquals(1, prach.counter)
        assertEquals(11, prach.preamble)
        // A later try of a failed access: try 4, preamble 7, at 24.0 dBm.
        val fourth = log(1_000, 0, 0xF1, "0c 00 00 00 70 78 00 00 07 01 50 02 13 70 c0 1d 00 ce 3c 00 00 00 00 00 00 80 01 00 3f 06 f0 00") as NrPrachSent
        assertEquals(4, fourth.counter)
        assertEquals(7, fourth.preamble)
        assertEquals(240, fourth.powerTenths)
        assertEquals(0xD917, (log(1_000, 1, 0xF2, "3e 00 00 00 01 17 d9") as NrConnectionRnti).rnti)
        assertNull((log(1_000, 1, 0xF2, "3e 00 00 00 00 00 00") as NrConnectionRnti).rnti)
        // The same record on interfaces 7.03 (75) and 7.00 (55); 7.03's own 62 is longer and another one.
        assertEquals(0xB36B, (log(1_000, 1, 0xF2, "4b 00 00 00 01 6b b3") as NrConnectionRnti).rnti)
        assertEquals(0x51C4, (log(1_000, 1, 0xF2, "37 00 00 00 01 c4 51") as NrConnectionRnti).rnti)
        assertNull(log(1_000, 0, 0xF2, "3e 00 00 00 8f 88 0d 00 a1 a6 02 00 00"))
        // Other metrics are not signalling.
        assertNull(log(1_000, 1, 0xF1, "1f 00 00 00 00 00 00 00"))
    }

    /** Interfaces 7.00 and 7.03 leave step 0 in the RAR's record: still one attempt, with its timing advance. */
    @Test
    fun anAccessOnAnOlderInterface() {
        val tracker = RachTracker()
        tracker.feed(
            setupRequest(10_000), step(10_050, 1, 6, -100, 0, 0, older = true), step(10_060, 1, 6, -100, 10, 0, older = true),
            step(10_070, 1, 6, -100, 10, 1, older = true),
            log(10_080, 1, 0xF2, "4b 00 00 00 01 6b b3")!!,
        )
        val access = tracker.of(0).single()
        assertEquals(RachResult.SUCCESS, access.result)
        assertEquals(10, access.attempts.single().timingAdvance)
        assertEquals(0xB36B, access.nr?.cRnti)
        // On interface 9.00 a preamble's record may keep the last access's RAR word: a new access all the same.
        tracker.feed(step(20_000, 1, 7, -100, 8, 0))
        assertEquals(2, tracker.of(0).size)
    }

    @Test
    fun anAccessOutOfIdle() {
        val tracker = RachTracker()
        tracker.feed(
            setupRequest(10_000),
            step(10_100, 1, 11, -102, 0, 0),
            log(10_140, 0, 0xF1, "0c 00 00 00 80 7d 00 00 4b 00 f0 06 13 10 c1 1d dc 47 3d 00 00 00 00 00 00 80 01 00 b2 04 ca 00")!!,
            step(10_130, 1, 11, -102, 8, 7), step(10_150, 1, 11, -102, 8, 8), step(10_150, 1, 11, -102, 8, 1),
            log(10_190, 1, 0xF2, "3e 00 00 00 01 17 d9")!!,
        )
        val access = tracker.of(0).single()
        assertEquals(RachReason.CONNECTION_REQUEST, access.reason)
        assertEquals(19, access.nr?.prachConfig)
        assertEquals(0xD917, access.nr?.cRnti)
        assertEquals(RachResult.SUCCESS, access.result)
        assertEquals(1, access.tries)
        val attempt = access.attempts.single()
        assertEquals(11, attempt.preamble)
        assertEquals(3, attempt.ssb)
        assertEquals(-102, attempt.ssbRsrp)
        assertEquals(202, attempt.powerTenths)
        // Power truncated to whole dBm.
        assertEquals(20, attempt.actualTxPower)
        assertEquals(8, attempt.timingAdvance)
        assertEquals(true, attempt.contentionPassed)
    }

    @Test
    fun theRequestLoggedJustAfterThePreamble() {
        val tracker = RachTracker()
        // PRACH record, preamble, then the RRC request; all three orders occur.
        tracker.feed(
            log(20_000, 0, 0xF1, "0c 00 00 00 30 71 00 00 52 00 f0 06 13 10 c1 1d 77 48 39 00 00 00 00 00 00 80 01 00 a4 04 bc 00")!!,
            step(20_010, 1, 18, -102, 0, 0), setupRequest(20_016), step(20_060, 1, 18, -102, 8, 7), step(20_060, 1, 18, -102, 8, 1),
        )
        val access = tracker.of(0).single()
        assertEquals(RachReason.CONNECTION_REQUEST, access.reason)
        assertEquals(188, access.last?.powerTenths)
        assertEquals(19, access.nr?.prachConfig)
    }

    @Test
    fun aFailedAccessAndTheNextOne() {
        val tracker = RachTracker()
        tracker.feed(setupRequest(30_000))
        val preambles = listOf(18, 14, 4, 7)
        for ((index, preamble) in preambles.withIndex()) tracker.feed(step(30_050L + index * 20, index + 1, preamble, -143, 0, 0), step(30_060L + index * 20, index + 1, preamble, -143, 0, 2))
        tracker.feed(step(30_200, 4, 7, -143, 0, 6))
        val failed = tracker.of(0).single()
        assertEquals(4, failed.tries)
        assertEquals(4, failed.attempts.size)
        assertEquals(RachResult.NO_RESPONSE, failed.result)
        assertTrue(failed.attempts.all { it.result == RachResult.NO_RESPONSE })
        // The next access starts over at try 1, on a new request.
        tracker.feed(setupRequest(32_000), step(32_100, 1, 10, -100, 0, 0), step(32_120, 1, 10, -100, 7, 7), step(32_130, 1, 10, -100, 7, 1))
        val accesses = tracker.of(0)
        assertEquals(2, accesses.size)
        assertEquals(RachResult.SUCCESS, accesses.last().result)
        assertEquals(1, accesses.last().tries)
        assertEquals(RachReason.CONNECTION_REQUEST, accesses.last().reason)
    }

    @Test
    fun anAccessOnAConnection() {
        val tracker = RachTracker()
        tracker.feed(L3.nrRrcMessage(++number, 40_000, 1, "DL-DCCH", hex("00"), null, null), step(50_000, 1, 40, -95, 0, 0), step(50_020, 1, 40, -95, 3, 7), step(50_030, 1, 40, -95, 3, 1))
        val access = tracker.of(0).single()
        // No request before it: an access while connected, for a reason the modem does not log.
        assertNull(access.reason)
        assertEquals(RachResult.SUCCESS, access.result)
    }

    @Test
    fun nrAndLteAccessesStayApart() {
        val tracker = RachTracker()
        tracker.feed(setupRequest(60_000), step(60_100, 1, 11, -102, 8, 0), step(60_150, 1, 11, -102, 8, 1))
        tracker.feed(setupRequest(70_000, sim = 2), step(70_100, 1, 5, -90, 4, 0, sim = 2))
        assertEquals(1, tracker.of(0).size)
        assertEquals(1, tracker.of(1).size)
        assertTrue(tracker.of(0).all { it.nr != null })
    }

    @Test
    fun theRrcStateNow() {
        fun state(hex: String) = SdmDecode.nrRrcState(SdmDecode.Bytes(hex(hex)))
        assertEquals("IDLE", state("34 00 00 00 01 00"))
        assertEquals("IDLE", state("34 00 00 00 02 00"))
        assertEquals("CONNECTING", state("34 00 00 00 03 00"))
        assertEquals("CONNECTED", state("34 00 00 00 04 00"))
        // The helper drops trailing zeros: state 0 arrives as the bare record number.
        assertNull(state("34"))
    }

    @Test
    fun preambleFormats() {
        assertEquals("FORMAT_0", prachFormat(19, 28))
        assertEquals("FORMAT_1", prachFormat(28, 28))
        assertEquals("FORMAT_C2", prachFormat(255, 1))
        // Unpaired (TDD), against worked examples: 4 → 0, 78 → A1, 131 → A3, 136 → B1, 160 → B4.
        assertEquals("FORMAT_0", prachFormat(4, 78))
        assertEquals("FORMAT_A1", prachFormat(78, 78))
        assertEquals("FORMAT_A3", prachFormat(131, 78))
        assertEquals("FORMAT_B1", prachFormat(136, 78))
        assertEquals("FORMAT_B4", prachFormat(160, 78))
        assertNull(prachFormat(19, null))
        assertNull(prachFormat(19, 257))
    }
}
