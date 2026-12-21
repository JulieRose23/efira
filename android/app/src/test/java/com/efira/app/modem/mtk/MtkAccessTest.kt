package com.efira.app.modem.mtk

import com.efira.app.modem.qc.L3Layer
import com.efira.app.modem.qc.L3Message
import com.efira.app.modem.qc.ModemLog
import com.efira.app.modem.qc.NrRachTrigger
import com.efira.app.modem.qc.NrRachTry
import com.efira.app.modem.qc.QcDecode
import com.efira.app.modem.qc.QcLogRaw
import com.efira.app.modem.qc.RachAttemptEnd
import com.efira.app.modem.qc.RachMsg1
import com.efira.app.modem.qc.RachMsg2
import com.efira.app.modem.qc.RachMsg3
import com.efira.app.modem.qc.RachTrigger
import com.efira.app.modem.qc.RadioTick
import com.efira.app.modem.qc.RachMsg4
import com.efira.app.modem.qc.hexToBytes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Dimensity random access and SIP from its records, through the stored logs to the decoded results. */
class MtkAccessTest {
    private fun body(code: Int, version: Int, vararg values: Pair<String, Long>): ByteArray {
        val layout = MtkIcdLayouts.layout(code, version)!!
        val out = ByteArray(200)
        out[0] = version.toByte()
        for ((name, value) in values) layout.fields.getValue(name).let { f ->
            for (i in 0 until f.width) if ((value shr i) and 1L == 1L) out[(f.bit + i) / 8] = (out[(f.bit + i) / 8].toInt() or (1 shl ((f.bit + i) % 8))).toByte()
        }
        return out
    }

    private fun twos(value: Int, width: Int): Long = value.toLong() and ((1L shl width) - 1)

    private fun logs(access: MtkAccess, code: Int, body: ByteArray): List<ModemLog> =
        access.on(code, body).map { (log, json) -> QcDecode.log(QcLogRaw(1, 1000, 1, log, json.toString().toByteArray()))!! }

    @Test
    fun lteAccess() {
        val access = MtkAccess()
        assertTrue(access.on(MtkIcdLayouts.LTE_RACH_CONFIG, body(MtkIcdLayouts.LTE_RACH_CONFIG, 2, "Preamble Initial Power" to twos(-104, 8), "Step Power" to 2,
            "Max Preamble Attempts" to 10, "Contention Resolution Timer Value" to 64, "Max Retx Msg3" to 5, "Group A Preamble Index" to 52, "Rar Window Size" to 10)).isEmpty())
        val trigger = logs(access, MtkIcdLayouts.LTE_RACH_REASON, body(MtkIcdLayouts.LTE_RACH_REASON, 1, "Reason" to 2, "Contention" to 1)).single() as RachTrigger
        assertEquals(2, trigger.reason)
        assertEquals(true, trigger.contention)
        assertEquals(-104, trigger.config!!.targetPower)
        assertEquals(64, trigger.config!!.contentionTimerMs)
        val (msg1, msg2, msg3) = logs(access, MtkIcdLayouts.LTE_RACH, body(MtkIcdLayouts.LTE_RACH, 5,
            "M1 Msg1 valid" to 1, "M1 Prach SFN" to 300, "M1 Prach subframe number" to 4, "M1 PRACH TX power Actual" to twos(-7, 16), "M1 ZadOff Sequence Number" to 22,
            "M2 Msg2 valid" to 1, "M2 Timing_Advance_valid" to 1, "M2 Timing Advance Value" to 17, "M2 msg2 SFN" to 301, "M2 msg2 subframe number" to 1,
            "M3 Msg3 valid" to 1, "M3 MCS" to 5, "M3 Start RB" to 7, "M3 Number of RB" to 3, "M3 Msg3 SFN" to 301, "M3 Msg3 subframe number" to 7))
        assertEquals(RadioTick(300, 4).toString(), (msg1 as RachMsg1).sent.toString())
        assertEquals(-7, msg1.actualTxPower)
        assertEquals(17, (msg2 as RachMsg2).timingAdvance)
        assertEquals(3, (msg3 as RachMsg3).rbCount)
        val end = logs(access, MtkIcdLayouts.LTE_RACH_TRY, body(MtkIcdLayouts.LTE_RACH_TRY, 2, "Rach Attempt Counter" to 1, "Rach Result" to 0, "Contention Based" to 1, "Preamble Index" to 33,
            "RAR Success" to 1, "TA Value" to 17, "Temporary CRNTI" to 4660, "Physical Cell ID" to 245, "Earfcn" to 1300)).single() as RachAttemptEnd
        assertEquals(0, end.result)
        assertEquals(17, end.timingAdvance)
        assertEquals(33, end.preamble)
        assertEquals(1300, end.earfcn)
    }

    /**
     * Two Dimensity 8400 accesses in record order: a connection (contention-based) and the NR leg addition
     * (contention-free; its end arrives before the messages).
     */
    @Test
    fun recordsOfAnLteAccess() {
        fun run(vararg records: Pair<Int, String>): List<ModemLog> = MtkAccess().let { access -> records.flatMap { (code, hex) -> logs(access, code, hexToBytes(hex)) } }
        val config = 0x7585 to "0217040a920c404934002900"
        val connect = run(
            config, 0x7582 to "01d95780000059101555c91600000000", 0x7006 to "03890e00cdb903000800040687121976d9686900c300a204055f810000a26400271a0000",
            0x7581 to "020168cc4c8661801b2dcc0064000014002700003d000059101555c916000900",
        )
        assertEquals("RachTrigger RachMsg1 RachMsg2 RachMsg3 RachMsg4 RachAttemptEnd", connect.joinToString(" ") { it.javaClass.simpleName })
        assertEquals("8 647.4", (connect[1] as RachMsg1).let { "${it.actualTxPower} ${it.sent}" })
        assertEquals("true 649.1", (connect[4] as RachMsg4).let { "${it.passed} ${it.received}" })
        val addition = run(
            config, 0x7582 to "015f2d400000458daee0efa800000000", 0x7581 to "020110cd4c8671805f2dcc0064000014002900003d0000458daee0efa8000900",
            config, 0x7006 to "03070700cdb903000600040606131974ff6a7900c3c0c104000000000000000000000000",
        )
        assertEquals("RachTrigger RachMsg1 RachMsg2 RachAttemptEnd", addition.joinToString(" ") { it.javaClass.simpleName })
        // One access with its result.
        val access = com.efira.app.modem.RachTracker().also { tracker -> addition.forEach { tracker.on(it as com.efira.app.modem.qc.RachLog) } }.of(0).single()
        assertEquals("SUCCESS 7 6 1", access.last!!.let { "${it.result} ${it.timingAdvance} ${it.actualTxPower} ${access.attempts.size}" })
        // Without the messages, the end is emitted with the next access.
        assertEquals(
            "RachTrigger RachAttemptEnd RachTrigger",
            run(0x7582 to "015f2d400000458daee0efa800000000", 0x7581 to "020110cd4c8671805f2dcc0064000014002900003d0000458daee0efa8000900", config, 0x7582 to "01d95780000059101555c91600000000")
                .joinToString(" ") { it.javaClass.simpleName },
        )
    }

    /** A Dimensity 8400 NR access in record order: the L1 record first, then the access start and its attempt. */
    @Test
    fun recordsOfAnNrAccess() {
        val access = MtkAccess()
        val made = listOf(
            0x9006 to "0c00000602000000c73d0000004800000f00187d00000000c9158c8b201701008c018c0000000000c93500000000000000000000cb0504b90673070000000000000000000000000000000000000000000000000000000000",
            0x9580 to "0400001e01000300027afc81cb26000492ff0a00170c0010000010ff0a00000004000000",
            0x9581 to "0402500e0641090011200c13183502007f000000630000000000002f027afc81cb26000000000b00000000000000000000000000",
        ).flatMap { (code, hex) -> logs(access, code, hexToBytes(hex)) }
        assertEquals("NrRachTrigger NrRachTry", made.joinToString(" ") { it.javaClass.simpleName })
        val attempt = made[1] as NrRachTry
        assertEquals("2 18 15 739.7 740.2 14 17", attempt.let { "${it.ssb} ${it.prachConfig} ${it.txPower} ${it.sentAt} ${it.answeredAt} ${it.preamble} ${it.timingAdvance}" })
        val kept = com.efira.app.modem.RachTracker().also { tracker -> made.forEach { tracker.on(it as com.efira.app.modem.qc.RachLog) } }.of(0).single()
        assertEquals("15 2 127", kept.last!!.let { "${it.actualTxPower} ${it.ssb} ${it.pci}" })
    }

    /**
     * How long the access took, as the modem measured it, on Dimensity 8400 records: LTE's comes in a second's record
     * after the access (0 in the others), NR's right after its attempt.
     */
    @Test
    fun theDelayIsTheModemsOwn() {
        fun tracked(sim: MtkAccess, vararg records: Pair<Int, String>): Pair<List<String>, com.efira.app.modem.RachAccess> {
            val logs = records.flatMap { (code, hex) -> logs(sim, code, hexToBytes(hex)) }
            val tracker = com.efira.app.modem.RachTracker().also { tracker -> logs.forEach { tracker.on(it as com.efira.app.modem.qc.RachLog) } }
            return logs.map { it.javaClass.simpleName } to tracker.of(0).single()
        }
        val quiet = 0x7082 to "010000000000000000000000"
        val (_, connect) = tracked(
            MtkAccess(), quiet, 0x7582 to "01d95780000059101555c91600000000", 0x7006 to "03890e00cdb903000800040687121976d9686900c300a204055f810000a26400271a0000",
            0x7581 to "020168cc4c8661801b2dcc0064000014002700003d000059101555c916000900", quiet, 0x7082 to "01000000040000001e000000", quiet,
        )
        assertEquals("SUCCESS 30 1", "${connect.result} ${connect.last!!.accessDelayMs} ${connect.attempts.size}")
        // Another access began and failed its first try within that second: the delay is still the first one's.
        val sim = MtkAccess()
        val again = com.efira.app.modem.RachTracker()
        for ((code, bytes) in listOf(
            0x7582 to hexToBytes("01d95780000059101555c91600000000"), 0x7581 to hexToBytes("020168cc4c8661801b2dcc0064000014002700003d000059101555c916000900"),
            MtkIcdLayouts.LTE_RACH_REASON to body(MtkIcdLayouts.LTE_RACH_REASON, 1, "Reason" to 2, "Contention" to 1),
            MtkIcdLayouts.LTE_RACH_TRY to body(MtkIcdLayouts.LTE_RACH_TRY, 2, "Rach Attempt Counter" to 1, "Rach Result" to 1, "Contention Based" to 1),
            0x7082 to hexToBytes("01000000040000001e000000"),
        )) logs(sim, code, bytes).forEach { again.on(it as com.efira.app.modem.qc.RachLog) }
        assertEquals("SUCCESS 30, NO_RESPONSE null", again.of(0).joinToString { "${it.result} ${it.last!!.accessDelayMs}" })
        // A contention-free access ends before its messages come: a quiet second in between does not cut it short.
        val (order, addition) = tracked(
            MtkAccess(), 0x7582 to "015f2d400000458daee0efa800000000", 0x7581 to "020110cd4c8671805f2dcc0064000014002900003d0000458daee0efa8000900",
            quiet, 0x7006 to "03070700cdb903000600040606131974ff6a7900c3c0c104000000000000000000000000", 0x7082 to "01000000040000000d000000",
        )
        assertEquals("RachTrigger RachMsg1 RachMsg2 RachAttemptEnd RachDelay", order.joinToString(" "))
        assertEquals("SUCCESS 13", "${addition.result} ${addition.last!!.accessDelayMs}")
        // The preamble and its answer are 5 ms apart here, the whole access took 20.
        val (_, nr) = tracked(
            MtkAccess(),
            0x9006 to "0c00000602000000c73d0000004800000f00187d00000000c9158c8b201701008c018c0000000000c93500000000000000000000cb0504b90673070000000000000000000000000000000000000000000000000000000000",
            0x9580 to "0400001e01000300027afc81cb26000492ff0a00170c0010000010ff0a00000004000000",
            0x9581 to "0402500e0641090011200c13183502007f000000630000000000002f027afc81cb26000000000b00000000000000000000000000",
            0x9082 to "020000000500000014000000",
        )
        assertEquals("SUCCESS 20 739.7 740.2", nr.last!!.let { "${nr.result} ${it.accessDelayMs} ${it.sent} ${it.answered}" })
    }

    @Test
    fun nrAccess() {
        val access = MtkAccess()
        val trigger = logs(access, MtkIcdLayouts.NR_RACH_START, body(MtkIcdLayouts.NR_RACH_START, 4, "Reason" to 2, "Contention" to 1, "UE CRNTI" to 17000)).single() as NrRachTrigger
        assertEquals(3, trigger.reason)
        assertEquals(false, trigger.contentionFree)
        assertTrue(logs(access, MtkIcdLayouts.NR_RACH, body(MtkIcdLayouts.NR_RACH, 15, "ssb index" to 5, "M1 Msg1 valid" to 1, "M1 Preamble SFN" to 100, "M1 Preamble Subframe" to 9,
            "M2 Msg2 valid" to 1, "M2 RAR SFN" to 101, "M2 RAR Subframe" to 2, "M2 Timing_Advance_valid" to 1, "M2 Timing Advance Value" to 40)).isEmpty())
        val attempt = logs(access, MtkIcdLayouts.NR_RACH_TRY, body(MtkIcdLayouts.NR_RACH_TRY, 4, "Rach Attempt Counter" to 1, "Rach Result" to 0, "Contention Based" to 1,
            "Preamble Index" to 12, "TA Value" to 40, "RAR Success" to 1, "RA RNTI" to 15)).single() as NrRachTry
        assertEquals(0, attempt.result)
        assertEquals(5, attempt.ssb)
        assertEquals(40, attempt.timingAdvance)
        assertEquals("101.2", attempt.answeredAt.toString())
        assertTrue(attempt.answered && attempt.resolved)
        // The next attempt inherits nothing from this one.
        val failed = logs(access, MtkIcdLayouts.NR_RACH_TRY, body(MtkIcdLayouts.NR_RACH_TRY, 4, "Rach Attempt Counter" to 2, "Rach Result" to 1)).single() as NrRachTry
        assertEquals(1, failed.result)
        assertNull(failed.ssb)
        assertNull(failed.timingAdvance)
    }

    @Test
    fun sip() {
        val text = "INVITE tel:+491701234567 SIP/2.0\r\nVia: SIP/2.0/TCP [2001:db8::1]\r\nCall-ID: abc@host\r\nCSeq: 1 INVITE\r\nContent-Length: 0\r\n\r\n"
        // Before the message: the request line alone, addresses, Call-ID, then its length; padding after it.
        val before = byteArrayOf(5, 0, 1, 0, 0, 1, 0, 0) + "INVITE tel:+491701234567 SIP/2.0\u00002001:db8::1\u0000abc@host\u0000".toByteArray()
        val body = before + byteArrayOf(text.length.toByte(), (text.length shr 8).toByte()) + text.toByteArray() + ByteArray(8)
        val message = QcDecode.log(QcLogRaw(1, 1, 2, MtkSignal.SIP, MtkSignal.sipPayload(body)!!)) as L3Message
        assertEquals(L3Layer.SIP, message.layer)
        assertEquals(true, message.uplink)
        assertEquals(text, String(message.pdu))
        assertEquals(2, message.sim)
        assertNull(MtkSignal.sipPayload(ByteArray(100)))
    }
}
