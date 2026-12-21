package com.efira.app.modem

import com.efira.app.modem.qc.NrRachTrigger
import com.efira.app.modem.qc.NrRachTry
import com.efira.app.modem.qc.RachLogs
import com.efira.app.modem.qc.RadioTick
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Qualcomm NR random access (0xB889 trigger, 0xB88A tries) from an X52 SCG addition on n78: a
 * contention-free access whose first five preambles got no response and the sixth one did.
 */
class QcNrRachTest {
    private fun hex(s: String) = s.replace(" ", "").chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    private val trigger = hex("01000200 00000000 00000000 00000001 677a0000 0100ff00 00000000 00000000")

    /** Try [counter] (1–6), with [result] and the messages mask; [answer] the Msg2 block from byte 56 (16 bytes). */
    private fun attempt(counter: Int, result: Int, mask: Int, answer: String = "00".repeat(16)): ByteArray {
        val subframeFrame = (9 shl 10) or (265 + 8 * (counter - 1))
        val windowStart = 266 + 8 * (counter - 1)
        val head = "07000200 00000000 00000000 00000001 %02x000300 00%02x00%02x 0201 0000 %02x%02x0000 08c80d08 00003b00 00008700 %02x010001 %02x010001 00000000"
            .format(counter, result, mask, subframeFrame and 0xFF, subframeFrame shr 8, windowStart and 0xFF, (windowStart + 1) and 0xFF)
        return hex(head + answer + "00".repeat(108 - 72))
    }

    @Test
    fun theTriggerNamesTheCrntiAndAContentionFreeAccess() {
        val log = RachLogs.parse(1, 0, 1, 0xB889, trigger) as NrRachTrigger
        assertEquals(0x7A67, log.cRnti)
        assertEquals(0, log.reason)
        assertEquals(true, log.contentionFree)
    }

    @Test
    fun aTryWithoutItsAnswer() {
        val log = RachLogs.parse(2, 0, 1, 0xB88A, attempt(2, 1, 1)) as NrRachTry
        assertEquals(2, log.counter)
        assertEquals(3, log.ssb)
        assertEquals(1, log.result)
        assertEquals(true, log.contentionFree)
        assertFalse(log.answered)
        assertEquals(200, log.prachConfig)
        assertEquals(8, log.preamble)
        assertEquals(59, log.root)
        // RA-RNTI = 1 + first symbol (8) + 14 × subframe (9), TS 38.321.
        assertEquals(135, log.raRnti)
        assertEquals(RadioTick(273, 9), log.sentAt)
        assertNull(log.timingAdvance)
        assertNull(log.temporaryRnti)
    }

    @Test
    fun theAnsweredTryHasItsTimingAdvanceAndRnti() {
        // Msg2 at frame 306, subframe 3 (slot 1, 30 kHz), temporary C-RNTI 0x7A67, TA 37, result 1, 30 kHz.
        val log = RachLogs.parse(3, 0, 1, 0xB88A, attempt(6, 0, 3, "320d0101 0000 677a 2500 0101 00000000")) as NrRachTry
        assertTrue(log.answered)
        assertEquals(0, log.result)
        assertEquals(RadioTick(306, 3), log.answeredAt)
        assertEquals(0x7A67, log.temporaryRnti)
        assertEquals(37, log.timingAdvance)
    }

    @Test
    fun theTrackerPutsTheTriesIntoTheTriggersAccess() {
        val tracker = RachTracker()
        tracker.on(RachLogs.parse(1, 1_000, 1, 0xB889, trigger)!!)
        for (k in 1..5) tracker.on(RachLogs.parse(1L + k, 1_000L + 40 * k, 1, 0xB88A, attempt(k, if (k % 2 == 1) 2 else 1, 1))!!)
        tracker.on(RachLogs.parse(7, 1_300, 1, 0xB88A, attempt(6, 0, 3, "320d0101 0000 677a 2500 0101 00000000"))!!)
        val access = tracker.of(0).single()
        assertEquals(RachReason.CONNECTION_REQUEST, access.reason)
        assertEquals(false, access.contention)
        assertEquals(6, access.attempts.size)
        assertEquals(6, access.tries)
        assertEquals(RachResult.SUCCESS, access.result)
        assertEquals(RachResult.NO_RESPONSE, access.attempts.first().result)
        assertEquals(0x7A67, access.nr?.cRnti)
        assertEquals(200, access.nr?.prachConfig)
        val last = access.last!!
        assertEquals(37, last.timingAdvance)
        assertEquals(135, last.raRnti)
        assertEquals(3, last.ssb)
        // Msg1 at 305.9, Msg2 at 306.3: 4 ms on the millisecond clock.
        assertEquals(4, last.accessDelayMs)
    }

    @Test
    fun theTriggerOfAnX105() {
        // SM8975 (X105), log version 5.1.
        val request = RachLogs.parse(1, 0, 2, 0xB889, hex(
            "01000500 00000001 b8170000 00000000 0000ff00 00000000 00000101 01000100 00010900 10000a00 9cff000a 400c1400" +
                "0404202a 03000000 00000000 001c0000 01010000 f4010000 00000000")) as NrRachTrigger
        assertEquals(0, request.reason)
        assertEquals(false, request.contentionFree)
        assertEquals(1, request.contentionKind)
        assertNull(request.cRnti)
        val handover = RachLogs.parse(2, 0, 2, 0xB889, hex(
            "01000500 00000001 0a100101 c6540200 0000ff00 00000000 01010101 02000002 00010700 c8000a00 9cff0014 40005200" +
                "0404020c 05000000 00000000 05060000 01010000 f4010000 00000000")) as NrRachTrigger
        assertEquals(2, handover.reason)
        assertEquals(true, handover.contentionFree)
        assertEquals(0, handover.contentionKind)
        assertEquals(21702, handover.cRnti)
    }

    // ── Later log versions (X60 … X85), synthetic accesses ──

    /** A [size]-byte payload of version [major].[minor] with the given bytes and 16-bit words at their offsets. */
    private fun payload(major: Int, minor: Int, size: Int, bytes: Map<Int, Int> = emptyMap(), words: Map<Int, Int> = emptyMap()): ByteArray {
        val out = ByteArray(size)
        fun word(at: Int, value: Int) {
            out[at] = value.toByte()
            out[at + 1] = (value shr 8).toByte()
        }
        word(0, minor)
        word(2, major)
        for ((at, value) in bytes) out[at] = value.toByte()
        for ((at, value) in words) word(at, value)
        return out
    }

    /** A timestamp as logged: frame in the low 10 bits, subframe in the top 6. */
    private fun moment(frame: Int, subframe: Int) = (subframe shl 10) or frame

    @Test
    fun aLaterTriggerNamesItsReasonInSevenBits() {
        // Version 3.14 (X85): a handover with its C-RNTI; the bit above the 7-bit reason is not part of it.
        val handover = RachLogs.parse(1, 0, 1, 0xB889, payload(3, 14, 72, bytes = mapOf(7 to 1, 14 to 0x82, 26 to 4), words = mapOf(12 to 0xF0A1))) as NrRachTrigger
        assertEquals(2, handover.reason)
        assertEquals(0xF0A1, handover.cRnti)
        // Mixed mode: the try tells whether the preamble was dedicated.
        assertNull(handover.contentionFree)
        val request = RachLogs.parse(2, 0, 1, 0xB889, payload(3, 14, 72, bytes = mapOf(7 to 1, 14 to 0, 26 to 1))) as NrRachTrigger
        assertEquals(0, request.reason)
        assertNull(request.cRnti)
        assertEquals(false, request.contentionFree)
        // 3.4 keeps the same three fields elsewhere; a truncated payload gives nothing.
        val older = RachLogs.parse(3, 0, 1, 0xB889, payload(3, 4, 44, bytes = mapOf(14 to 8, 17 to 0), words = mapOf(12 to 0x4321))) as NrRachTrigger
        assertEquals(8, older.reason)
        assertEquals(true, older.contentionFree)
        assertEquals(0x4321, older.cRnti)
        assertNull((RachLogs.parse(4, 0, 1, 0xB889, payload(3, 14, 20)) as NrRachTrigger).reason)
        // 5.2: 5.1's offsets, followed by the L1/L2-triggered mobility part.
        val ltm = RachLogs.parse(6, 0, 1, 0xB889, payload(5, 2, 80, bytes = mapOf(14 to 4, 30 to 0), words = mapOf(12 to 0x5150))) as NrRachTrigger
        assertEquals(4, ltm.reason)
        assertEquals(0x5150, ltm.cRnti)
        assertEquals(true, ltm.contentionFree)
        // A version with no known layout.
        assertNull((RachLogs.parse(5, 0, 1, 0xB889, payload(5, 3, 80, bytes = mapOf(14 to 2))) as NrRachTrigger).reason)
    }

    @Test
    fun theTriesOfVersionFive() {
        // 5.0 and 5.1 use the 3.19 layout; from 5.2 the Msg1 part starts 4 bytes later and the Msg2 part 12.
        for ((minor, msg1, msg2, size) in listOf(listOf(0, 128, 172, 240), listOf(1, 128, 172, 240), listOf(2, 132, 184, 256), listOf(4, 132, 184, 256))) {
            val log = RachLogs.parse(
                1, 0, 1, 0xB88A,
                payload(
                    5, minor, size, bytes = mapOf(7 to 1, 11 to 5, 15 to 0, 18 to 1, 19 to 3, msg1 + 10 to 22),
                    words = mapOf(8 to 1, msg1 to moment(300, 2), msg1 + 6 to 16, msg1 + 8 to 129, msg1 + 16 to 29, msg2 to moment(300, 6), msg2 + 10 to 0x4E21, msg2 + 12 to 7),
                ),
            ) as NrRachTry
            assertEquals("5.$minor", 1, log.counter)
            assertEquals("5.$minor", 5, log.ssb)
            assertEquals("5.$minor", false, log.contentionFree)
            assertEquals("5.$minor", 16, log.prachConfig)
            assertEquals("5.$minor", 22, log.preamble)
            assertEquals("5.$minor", 129, log.root)
            assertEquals("5.$minor", 29, log.raRnti)
            assertEquals("5.$minor", RadioTick(300, 2), log.sentAt)
            assertEquals("5.$minor", RadioTick(300, 6), log.answeredAt)
            assertEquals("5.$minor", 0x4E21, log.temporaryRnti)
            assertEquals("5.$minor", 7, log.timingAdvance)
        }
        // A 5.2 payload of 5.1's length is rejected.
        assertNull((RachLogs.parse(2, 0, 1, 0xB88A, payload(5, 2, 190, bytes = mapOf(19 to 3))) as NrRachTry).counter)
    }

    @Test
    fun aLaterTryReadsWhole() {
        // Version 3.19 (X85): first try of a contention-based access with all four messages, FDD cell with long
        // preambles (configuration 16): RA-RNTI = 1 + 0 + 14 × subframe 1.
        val log = RachLogs.parse(
            1, 0, 1, 0xB88A,
            payload(
                3, 19, 240, bytes = mapOf(7 to 1, 11 to 3, 15 to 0, 18 to 1, 19 to 15, 138 to 15),
                words = mapOf(8 to 1, 128 to moment(537, 1), 134 to 16, 136 to 796, 144 to 15, 172 to moment(537, 5), 182 to 0xF0BB, 184 to 3),
            ),
        ) as NrRachTry
        assertEquals(1, log.counter)
        assertEquals(3, log.ssb)
        assertEquals(0, log.result)
        assertEquals(false, log.contentionFree)
        assertTrue(log.answered)
        assertTrue(log.resolved)
        assertEquals(16, log.prachConfig)
        assertEquals(15, log.preamble)
        assertEquals(796, log.root)
        assertEquals(15, log.raRnti)
        assertEquals(RadioTick(537, 1), log.sentAt)
        assertEquals(RadioTick(537, 5), log.answeredAt)
        assertEquals(0xF0BB, log.temporaryRnti)
        assertEquals(3, log.timingAdvance)
        // Truncated before the Msg2 part: rejected.
        assertNull((RachLogs.parse(2, 0, 1, 0xB88A, payload(3, 19, 180, bytes = mapOf(19 to 15))) as NrRachTry).counter)
    }

    @Test
    fun eachVersionKeepsItsOwnPlaces() {
        // 3.8 (X60): header one byte shorter, the Msg2 C-RNTI right after its timestamp.
        val x60 = RachLogs.parse(
            1, 0, 1, 0xB88A,
            payload(
                3, 8, 160, bytes = mapOf(10 to 2, 14 to 0, 15 to 0, 16 to 3, 62 to 40),
                words = mapOf(8 to 2, 52 to moment(100, 9), 58 to 159, 60 to 1, 68 to 127, 96 to moment(101, 4), 102 to 0x1234, 104 to 12),
            ),
        ) as NrRachTry
        assertEquals(2, x60.counter)
        assertEquals(2, x60.ssb)
        assertEquals(true, x60.contentionFree)
        assertTrue(x60.answered)
        assertFalse(x60.resolved)
        assertEquals(159, x60.prachConfig)
        assertEquals(40, x60.preamble)
        assertEquals(1, x60.root)
        assertEquals(127, x60.raRnti)
        assertEquals(RadioTick(100, 9), x60.sentAt)
        assertEquals(RadioTick(101, 4), x60.answeredAt)
        assertEquals(0x1234, x60.temporaryRnti)
        assertEquals(12, x60.timingAdvance)
        // 2.8: PRACH configuration in 9 bits (the bits above belong to another field), no root.
        val nine = RachLogs.parse(
            2, 0, 1, 0xB88A,
            payload(2, 8, 108, bytes = mapOf(18 to 1, 21 to 1, 22 to 1, 23 to 1, 36 to 7), words = mapOf(16 to 1, 28 to moment(7, 2), 34 to (0x2A00 or 200), 42 to 29)),
        ) as NrRachTry
        assertEquals(200, nine.prachConfig)
        assertEquals(7, nine.preamble)
        assertNull(nine.root)
        assertEquals(29, nine.raRnti)
        assertEquals(1, nine.result)
        assertFalse(nine.answered)
        assertNull(nine.timingAdvance)
        // 1.1 to 2.2: the 2.x head, Msg1's part from byte 24 (no subcarrier spacings before it), Msg2's from 56.
        val early = RachLogs.parse(
            3, 0, 1, 0xB88A,
            payload(
                2, 1, 104, bytes = mapOf(18 to 4, 23 to 3, 29 to 158, 31 to 22),
                words = mapOf(16 to 1, 24 to moment(300, 1), 34 to 129, 38 to 15, 56 to moment(301, 5), 62 to 0x4321, 64 to 9),
            ),
        ) as NrRachTry
        assertEquals(1, early.counter)
        assertEquals(4, early.ssb)
        assertEquals(true, early.contentionFree)
        assertTrue(early.answered)
        assertEquals(158, early.prachConfig)
        assertEquals(22, early.preamble)
        assertEquals(129, early.root)
        assertEquals(15, early.raRnti)
        assertEquals(RadioTick(300, 1), early.sentAt)
        assertEquals(RadioTick(301, 5), early.answeredAt)
        assertEquals(0x4321, early.temporaryRnti)
        assertEquals(9, early.timingAdvance)
        // Unknown versions keep fields null rather than reading wrong offsets.
        assertNull((RachLogs.parse(3, 0, 1, 0xB88A, payload(1, 5, 104, bytes = mapOf(23 to 3), words = mapOf(64 to 5))) as NrRachTry).counter)
    }

    @Test
    fun aHandoversOwnPreambleIsToldByItsTry() {
        // X85: the trigger says mixed, the try says dedicated preamble; the access is the handover's.
        val tracker = RachTracker()
        tracker.on(RachLogs.parse(1, 5_000, 1, 0xB889, payload(3, 14, 72, bytes = mapOf(7 to 1, 14 to 2, 26 to 4), words = mapOf(12 to 0xF0A1)))!!)
        tracker.on(
            RachLogs.parse(
                2, 5_040, 1, 0xB88A,
                payload(
                    3, 19, 240, bytes = mapOf(7 to 1, 11 to 3, 15 to 0, 18 to 0, 19 to 3, 138 to 32),
                    words = mapOf(8 to 1, 128 to moment(106, 1), 134 to 16, 136 to 800, 144 to 15, 172 to moment(106, 5), 182 to 0xF0A1, 184 to 3),
                ),
            )!!,
        )
        val access = tracker.of(0).single()
        assertEquals(RachReason.HANDOVER, access.reason)
        assertEquals(false, access.contention)
        assertEquals(RachResult.SUCCESS, access.result)
        assertEquals(0xF0A1, access.nr?.cRnti)
        assertEquals(16, access.nr?.prachConfig)
        assertEquals(32, access.last?.preamble)
        assertEquals(3, access.last?.timingAdvance)
        assertEquals(4, access.last?.accessDelayMs)
    }
}
