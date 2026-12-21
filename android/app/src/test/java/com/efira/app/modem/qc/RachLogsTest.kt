package com.efira.app.modem.qc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Fake random access logs in a Snapdragon 750G's packing (layouts in RachLogs). No value here was ever on air. */
class RachLogsTest {
    private fun bytes(hex: String) = ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    private fun parse(code: Int, hex: String) = RachLogs.parse(9, 2_000L, 2, code, bytes(hex))

    @Test
    fun theTriggerCarriesTheReasonAndTheCellsSettings() {
        val trigger = parse(
            RachLogs.MAC_TRIGGER,
            "01020000030820000101009cff02183008300007000417000400030a2c0105000408000005021800010002112233445566013fff06006eaabb000000",
        ) as RachTrigger
        assertEquals(2, trigger.sim)
        assertEquals(2, trigger.reason)
        assertEquals(true, trigger.contention)
        assertEquals(110, trigger.pathLoss)
        val config = trigger.config!!
        assertEquals(-100, config.targetPower)
        assertEquals(2, config.rampingStep)
        assertEquals(24, config.groupASize)
        assertEquals(48, config.preambles)
        assertEquals(8, config.maxPreambles)
        assertEquals(48, config.contentionTimerMs)
        assertEquals(7, config.groupAMessageBytes)
        assertEquals(23, config.maxPower)
        assertEquals(4, config.msg3Offset)
        assertEquals(3, config.prachConfigIndex)
        assertEquals(10, config.zeroCorrelationZone)
        assertEquals(300, config.rootSequence)
        assertEquals(5, config.frequencyOffset)
        assertEquals(false, config.highSpeed)
        assertEquals(4, config.maxMsg3Transmissions)
        assertEquals(8, config.responseWindow)
    }

    @Test
    fun theFourMessages() {
        val first = parse(RachLogs.ML1_MSG1, "2800000088022d0b15c32e000000c541c571c671050000001000000000000000") as RachMsg1
        assertEquals(17, first.preamble)
        assertEquals(641, first.root)
        assertEquals(357, first.cyclicShift)
        assertEquals(21, first.txPower)
        assertEquals(16, first.actualTxPower)
        assertEquals(RadioTick(453, 4), first.sent)
        assertEquals(RadioTick(453, 7), first.windowStart)
        assertEquals(RadioTick(454, 7), first.windowEnd)
        assertEquals(5, first.raRnti)

        // A phone close to the cell sends below 0 dBm.
        val quiet = parse(RachLogs.ML1_MSG1, "2800000088022d0bf6c32e000000c541c571c67105000000f600000000000000") as RachMsg1
        assertEquals(-10, quiet.txPower)
        assertEquals(-10, quiet.actualTxPower)

        val second = parse(RachLogs.ML1_MSG2, "1800000008850c05c5910500") as RachMsg2
        assertEquals(RadioTick(453, 9), second.received)
        assertEquals(5, second.timingAdvance)
        assertEquals(0x4321, second.temporaryRnti)

        val third = parse(RachLogs.ML1_MSG3, "2800000068b9817145212818") as RachMsg3
        assertEquals(RadioTick(454, 5), third.sent)
        assertEquals(10, third.rbStart)
        assertEquals(2, third.rbCount)
        assertEquals(5, third.mcs)
        assertEquals(3, third.harq)

        val fourth = parse(RachLogs.ML1_MSG4, "01000000c7c9e30c") as RachMsg4
        assertEquals(RadioTick(455, 2), fourth.received)
        assertEquals(true, fourth.passed)
        assertEquals(false, (parse(RachLogs.ML1_MSG4, "01000000c789e30c") as RachMsg4).passed)
    }

    @Test
    fun theEndOfATry() {
        val end = parse(
            RachLogs.MAC_ATTEMPT,
            "010100000631340001000200010711ff9eff00000121430500b4dc000012000320061f11223344556600904c000010000100000000050000",
        ) as RachAttemptEnd
        assertEquals(2, end.counter)
        assertEquals(0, end.result)
        assertEquals(true, end.contention)
        assertEquals(17, end.preamble)
        assertEquals(-98, end.targetPower)
        assertEquals(0, end.backoffMs)
        assertEquals(0x4321, end.temporaryRnti)
        assertEquals(5, end.timingAdvance)
        assertEquals(18, end.grantBytes)
        assertEquals(19600, end.uplinkEarfcn)
        val grant = end.grant!!
        assertEquals(5, grant.mcs)
        assertEquals(4, grant.tpcDb)
        assertFalse(grant.hopping)
        assertFalse(grant.delayed)
    }

    @Test
    fun aTryThatGotNoAnswerHasOnlyItsPreamble() {
        // The full-length log with empty later parts, and a short one without them.
        for (hex in listOf(
            "010100000631340001000101010411ff9eff000000000000000000000000000000000000000000000000904c000010000100000000050000",
            "0101000006310e0001000101010411ff9eff",
        )) {
            val end = parse(RachLogs.MAC_ATTEMPT, hex) as RachAttemptEnd
            assertEquals(1, end.counter)
            assertEquals(1, end.result)
            assertEquals(17, end.preamble)
            assertNull(end.temporaryRnti)
            assertNull(end.timingAdvance)
            assertNull(end.grant)
        }
    }

    /**
     * An X105's MAC logs (SM8975, Telekom.de LTE; contention identity zeroed): settings 9, reason 5,
     * try 7. Two accesses: connection setup on band 8 (EARFCN 3749) and a handover to band 3 (1300) with a dedicated
     * preamble. Each value matches the cell's SIB2, the handover command, or the phone's Msg2 and Msg3 logs.
     */
    @Test
    fun anX105sAccesses() {
        val setup = parse(
            RachLogs.MAC_TRIGGER,
            "0102ffff03091c0002010098ff021c340a40000700040800130ca0000700050a050514000200000000000000000100ff06770000",
        ) as RachTrigger
        assertEquals(0, setup.reason)
        assertEquals(true, setup.contention)
        assertEquals(119, setup.pathLoss)
        val config = setup.config!!
        assertEquals(-104, config.targetPower)
        assertEquals(2, config.rampingStep)
        assertEquals(28, config.groupASize)
        assertEquals(52, config.preambles)
        assertEquals(10, config.maxPreambles)
        assertEquals(64, config.contentionTimerMs)
        assertEquals(7, config.groupAMessageBytes)    // b56
        assertNull(config.maxPower)                   // not in version 9
        assertEquals(8, config.msg3Offset)            // deltaPreambleMsg3 4, in steps of 2 dB
        assertEquals(19, config.prachConfigIndex)
        assertEquals(12, config.zeroCorrelationZone)
        assertEquals(160, config.rootSequence)
        assertEquals(7, config.frequencyOffset)
        assertEquals(false, config.highSpeed)
        assertEquals(5, config.maxMsg3Transmissions)
        assertEquals(10, config.responseWindow)

        val setupTry = parse(
            RachLogs.MAC_ATTEMPT,
            "0101b46506074800020001000100000000000000000000000000000704ff98fff7000000000154d010000000e21807000100000000000000e50600f5540000ff0001000000d2040000000000",
        ) as RachAttemptEnd
        assertEquals(1, setupTry.counter)
        assertEquals(0, setupTry.result)
        assertEquals(true, setupTry.contention)
        assertEquals(4, setupTry.preamble)
        assertEquals(-104, setupTry.targetPower)
        assertEquals(0, setupTry.backoffMs)
        assertEquals(0xD054, setupTry.temporaryRnti)     // as the RAR log (0xB168)
        assertEquals(16, setupTry.timingAdvance)
        assertEquals(7, setupTry.grantBytes)             // 56 bits: TBS index 0 on 3 RBs
        assertEquals(21749, setupTry.uplinkEarfcn)       // band 8's uplink of 3749
        val grant = setupTry.grant!!                    // the Msg3 log: MCS 0, power command 6
        assertEquals(0, grant.mcs)
        assertEquals(6, grant.tpcDb)
        assertFalse(grant.hopping)
        assertFalse(grant.delayed)
        assertFalse(grant.csiRequest)

        val handover = parse(
            RachLogs.MAC_TRIGGER,
            "0102010003091c0002010098ff021c380a40000700040800030bcc000800050a05051400020004000000000000003f00007a3f0c",
        ) as RachTrigger
        assertEquals(4, handover.reason)
        assertEquals(false, handover.contention)
        assertEquals(122, handover.pathLoss)
        val target = handover.config!!                   // the band 3 cell's, as the handover command gives them
        assertEquals(56, target.preambles)
        assertEquals(3, target.prachConfigIndex)
        assertEquals(11, target.zeroCorrelationZone)
        assertEquals(204, target.rootSequence)
        assertEquals(8, target.frequencyOffset)

        // Ends at Msg2, as a handover access does: Msg3's part (the grant) isn't read.
        val handoverTry = parse(
            RachLogs.MAC_ATTEMPT,
            "010100900607480002000100000000000000000000000000000000033f0098fff700000000013f0c11000001ac5807000300000000000000e50600644b00001800010000005f040000000000",
        ) as RachAttemptEnd
        assertEquals(1, handoverTry.counter)
        assertEquals(0, handoverTry.result)
        assertEquals(false, handoverTry.contention)
        assertEquals(63, handoverTry.preamble)          // ra-PreambleIndex 63
        assertEquals(0x0C3F, handoverTry.temporaryRnti)
        assertEquals(17, handoverTry.timingAdvance)
        assertNull(handoverTry.grant)
        assertNull(handoverTry.grantBytes)
        assertEquals(19300, handoverTry.uplinkEarfcn)  // band 3's uplink of 1300
    }

    /**
     * Legacy Snapdragon 835 / 845 LTE RACH logs (settings subpacket 4, try subpacket 3, ML1 Msg1 version 25;
     * contention identities zeroed): a contention-based setup and a handover on an MSM8998 (matching the handover
     * reconfiguration's RACH parameters and the paired Msg2 log), a blank settings subpacket on an SDM845, and failed
     * Msg2 attempts whose RAR-matched flag is zero (0xA5A5 / 0x005A RNTI and 0xFFFF TA sentinels, plus 0xFF preamble on
     * v0x31).
     */
    @Test
    fun legacySdm835And845AccessesAndUnmatchedMsg2() {
        val handoverTrigger = parse(
            RachLogs.MAC_TRIGGER,
            "010220000304200000010098ff021c340a400007000417000400000590010c00040a030005021800000004000000000000003f00000068d0be000000",
        ) as RachTrigger
        assertEquals(4, handoverTrigger.reason)
        assertEquals(false, handoverTrigger.contention)
        assertEquals(104, handoverTrigger.pathLoss)
        val config = handoverTrigger.config!!
        assertEquals(-104, config.targetPower)
        assertEquals(2, config.rampingStep)
        assertEquals(28, config.groupASize)
        assertEquals(52, config.preambles)
        assertEquals(10, config.maxPreambles)
        assertEquals(64, config.contentionTimerMs)
        assertEquals(7, config.groupAMessageBytes)
        assertEquals(23, config.maxPower)
        assertEquals(4, config.msg3Offset)
        assertEquals(0, config.prachConfigIndex)
        assertEquals(5, config.zeroCorrelationZone)
        assertEquals(400, config.rootSequence)
        assertEquals(12, config.frequencyOffset)
        assertEquals(false, config.highSpeed)
        assertEquals(4, config.maxMsg3Transmissions)
        assertEquals(10, config.responseWindow)

        // SDM845 writes subpacket 3 version 4 with an all-zero config body: keep reason/path loss, drop blank config.
        val blankTrigger = parse(
            RachLogs.MAC_TRIGGER,
            "01022c620304200001010000000000000000000000000000000000000000000000000000050218000100000000000000000100ff0600758020000000",
        ) as RachTrigger
        assertEquals(0, blankTrigger.reason)
        assertEquals(true, blankTrigger.contention)
        assertEquals(117, blankTrigger.pathLoss)
        assertNull(blankTrigger.config)

        // ML1 Msg1 version 25: same 32-byte layout as version 40.
        val msg1 = parse(
            RachLogs.ML1_MSG1,
            "190000009086a00effc3668008015a205a505b5003001197ff68e100c90a0000",
        ) as RachMsg1
        assertEquals(18, msg1.preamble)
        assertEquals(67, msg1.root)
        assertEquals(468, msg1.cyclicShift)
        assertEquals(-1, msg1.txPower)
        assertEquals(-1, msg1.actualTxPower)
        assertEquals(RadioTick(90, 2), msg1.sent)
        assertEquals(RadioTick(90, 5), msg1.windowStart)
        assertEquals(RadioTick(91, 5), msg1.windowEnd)
        assertEquals(3, msg1.raRnti)

        // ML1 Msg1 version 24 (MSM8996, 28 bytes): same offsets as 25/40; normal quiet preamble and power-clamped ramp.
        val msg1V24 = parse(
            RachLogs.ML1_MSG1,
            "1800000018900400ee0dd30600006d416d816e8105000000ee000000",
        ) as RachMsg1
        assertEquals(3, msg1V24.preamble)
        assertEquals(584, msg1V24.root)
        assertEquals(0, msg1V24.cyclicShift)
        assertEquals(-18, msg1V24.txPower)
        assertEquals(-18, msg1V24.actualTxPower)
        assertEquals(RadioTick(365, 4), msg1V24.sent)
        assertEquals(RadioTick(365, 8), msg1V24.windowStart)
        assertEquals(RadioTick(366, 8), msg1V24.windowEnd)
        assertEquals(5, msg1V24.raRnti)

        val clampedV24 = parse(
            RachLogs.ML1_MSG1,
            "181b1000b03b03401d0d1b040000f312f352f4520200740216000000",
        ) as RachMsg1
        assertEquals(29, clampedV24.txPower)
        assertEquals(22, clampedV24.actualTxPower)
        assertEquals(RadioTick(755, 1), clampedV24.sent)
        assertEquals(2, clampedV24.raRnti)

        // MAC attempt subpacket 6 version 3: contention-based success matching Msg1 (preamble 18) and Msg2 (0xC28E, TA 1).
        val cbraTry = parse(
            RachLogs.MAC_ATTEMPT,
            "010102000603280000000100010712ff98ff0000018ec201000c380200070000000000000000000000000000",
        ) as RachAttemptEnd
        assertEquals(1, cbraTry.counter)
        assertEquals(0, cbraTry.result)
        assertEquals(true, cbraTry.contention)
        assertEquals(18, cbraTry.preamble)
        assertEquals(-104, cbraTry.targetPower)
        assertEquals(0, cbraTry.backoffMs)
        assertEquals(0xC28E, cbraTry.temporaryRnti)
        assertEquals(1, cbraTry.timingAdvance)
        assertEquals(7, cbraTry.grantBytes)
        assertEquals(0, cbraTry.grant!!.mcs)
        assertEquals(0, cbraTry.grant.tpcDb)
        assertNull(cbraTry.uplinkEarfcn)

        // Handover try in version 3 ends at Msg2 (mask 0x03): no grant read.
        val handoverTry = parse(
            RachLogs.MAC_ATTEMPT,
            "0101a4db060328000000010000033f0098ff000001d0be03004c160600070000000000000000000000000000",
        ) as RachAttemptEnd
        assertEquals(false, handoverTry.contention)
        assertEquals(63, handoverTry.preamble)
        assertEquals(0xBED0, handoverTry.temporaryRnti)
        assertEquals(3, handoverTry.timingAdvance)
        assertNull(handoverTry.grant)
        assertNull(handoverTry.grantBytes)

        // Failed Msg2 (result 1, mask 0x03, RAR-matched flag 0): keep backoff, reject uninitialized RNTI and 0xFFFF TA.
        val noAnswerV3 = parse(
            RachLogs.MAC_ATTEMPT,
            "0101383a060328000000010101031c0f98ff000000a5a5ffff0000000007000000000000000000000000ff13",
        ) as RachAttemptEnd
        assertEquals(1, noAnswerV3.result)
        assertEquals(28, noAnswerV3.preamble)
        assertEquals(0, noAnswerV3.backoffMs)
        assertNull(noAnswerV3.temporaryRnti)
        assertNull(noAnswerV3.timingAdvance)
        assertNull(noAnswerV3.grant)

        // Same unmatched Msg2 in version 0x31, plus 0xFF placeholder preamble.
        val noAnswerV49 = parse(
            RachLogs.MAC_ATTEMPT,
            "0101240806313400010001010103ffff92ff0000005a00ffff00000000090001000000000000000000001e5f0000170000000000ffffff0f",
        ) as RachAttemptEnd
        assertEquals(1, noAnswerV49.result)
        assertNull(noAnswerV49.preamble)
        assertEquals(-110, noAnswerV49.targetPower)
        assertEquals(0, noAnswerV49.backoffMs)
        assertNull(noAnswerV49.temporaryRnti)
        assertNull(noAnswerV49.timingAdvance)
        assertEquals(24350, noAnswerV49.uplinkEarfcn)
    }

    /**
     * Try subpacket 50 as an X75 wrote it (contention identity zeroed): Msg1's part is seven bytes (power limit and
     * group after the target power), so Msg2's part starts at 13; the grant is big-endian. The temporary RNTI and TA
     * are the paired RAR log's, the grant's MCS the Msg3 log's.
     */
    @Test
    fun tryVersion50() {
        val end = parse(
            RachLogs.MAC_ATTEMPT,
            "010110000632380002000100010708ff92ff2201000000018b2802000001884c09000700000000000000000000644b00001d0001000000ce06000000",
        ) as RachAttemptEnd
        assertEquals(1, end.counter)
        assertEquals(0, end.result)
        assertEquals(true, end.contention)
        assertEquals(8, end.preamble)
        assertEquals(-110, end.targetPower)
        assertEquals(0, end.backoffMs)
        assertEquals(0x288B, end.temporaryRnti)
        assertEquals(2, end.timingAdvance)
        assertEquals(9, end.grantBytes)
        assertEquals(19300, end.uplinkEarfcn)
        val grant = end.grant!!
        assertEquals(2, grant.mcs)
        assertEquals(0, grant.tpcDb)
        assertFalse(grant.hopping)
    }

    /** Msg3 version 24 (MSM8937): the HARQ process one bit later than in 40; RIV 304 = 4 RBs from RB 4. */
    @Test
    fun msg3Version24() {
        val third = parse(RachLogs.ML1_MSG3, "1800000040c0045580400861") as RachMsg3
        assertEquals(RadioTick(340, 0), third.sent)
        assertEquals(4, third.rbStart)
        assertEquals(4, third.rbCount)
        assertEquals(1, third.mcs)
        assertEquals(6, third.harq)
    }

    @Test
    fun aVersionNotKnownStillCountsAsTheLog() {
        // Msg1 of another version: an event without fields rather than fields from the wrong offsets.
        val other = parse(RachLogs.ML1_MSG1, "3000000088022d0b15c32e000000c541c571c671050000001000000000000000") as RachMsg1
        assertNull(other.preamble)
        assertNull(other.sent)
        val trigger = parse(RachLogs.MAC_TRIGGER, "0101000003020800aabbccdd") as RachTrigger
        assertNull(trigger.config)
        assertNull(trigger.reason)
        // Truncated: a subpacket that claims more than is there.
        assertNull((parse(RachLogs.MAC_ATTEMPT, "0101000006313400") as RachAttemptEnd).counter)
        assertNull(RachLogs.parse(1, 0, 1, 0xB0C0, bytes("00")))
    }

    @Test
    fun theCellsClockTurnsEveryTenSeconds() {
        assertEquals(5, RadioTick(453, 9).since(RadioTick(453, 4)))
        assertEquals(18, RadioTick(1, 2).since(RadioTick(1023, 4)))
        assertTrue(RadioTick(0, 0).since(RadioTick(0, 0)) == 0)
    }
}
