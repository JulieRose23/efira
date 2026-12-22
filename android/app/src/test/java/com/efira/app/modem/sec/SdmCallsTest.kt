package com.efira.app.modem.sec

import com.efira.app.modem.CallState
import com.efira.app.modem.RachReason
import com.efira.app.modem.RachResult
import com.efira.app.modem.RachTracker
import com.efira.app.modem.VolteTracker
import com.efira.app.modem.qc.L3Layer
import com.efira.app.modem.qc.L3Message
import com.efira.app.modem.qc.QcLogRaw
import com.efira.app.modem.qc.RachAttemptEnd
import com.efira.app.modem.qc.RachLog
import com.efira.app.modem.qc.RachTrigger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Shannon items read on a Pixel 9 (Vodafone.de): uplink power control, cell PHY parameters, a random access, SIP. The
 * bytes are the modem's own.
 */
class SdmCallsTest {
    /** What the Shannon decoder keeps between readings and packets: each test its own. */
    private val sdm = SdmState()

    private fun hex(text: String) = text.replace(" ", "").chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    @Test
    fun uplinkPowerIsRead() {
        // "PUCCH TX" 5.0 dBm at that moment; RS power 17 dBm − path loss 117 dB = RSRP −100.
        val power = SdmDecode.uplinkPower(SdmDecode.Bytes(hex("84 03 00 00 3e 00 00 00 03 00 00 78 05 f4 01 e8 03 00 00 b4 2d a4 06")))!!
        assertEquals(5.0, power.pucch!!, 0.001)
        assertEquals(117.0, power.pathloss!!, 0.001)
        assertEquals(17.0, power.rsPower!!, 0.001)
        assertEquals(-2.0, SdmDecode.uplinkPower(SdmDecode.Bytes(hex("f4 01 00 00 97 00 00 00 03 00 00 6c 07 38 ff e8 03 00 00 ec 2c a4 06")))!!.pucch!!, 0.001)
    }

    @Test
    fun enbAntennasOfThePCellAndEachSCell() {
        // The call on B28 291 with SCells on B1 (PCI 255, four ports) and B3 (PCI 81, two).
        val cells = SdmDecode.phyParameters(
            SdmDecode.Bytes(
                hex(
                    "03 00 00 00 00 00 00 00 01 00 00 00 02 00 00 00 23 01 03 00 00 00 00 00 00 00 02 00 00 00 " +
                        "05 00 00 00 00 00 00 00 04 00 00 00 02 00 00 00 ff 00 ff ff ff ff ff ff ff ff " +
                        "05 00 00 00 00 00 00 00 02 00 00 00 02 00 00 00 51 00 ff ff ff ff ff ff ff ff",
                ),
            ),
        )
        assertEquals(listOf(291, 255, 81), cells.map { it.pci })
        assertEquals(listOf(2, 4, 2), cells.map { it.enbAntennas })
        assertEquals(listOf(2, 2, 2), cells.map { it.rxAntennas })
        assertTrue(cells.all { it.normalPrefix })
        // The SCells have no uplink.
        assertEquals(listOf(false, null, null), cells.map { it.ulExtendedPrefix })
    }

    @Test
    fun uplinkPrefixOfThePCellAndEachSCell() {
        // Pixel 9 on vodafone.de: PCell B7 PCI 494, SCells PCI 477 (with uplink) and 238; the PCell's UL CP is normal.
        val cells = SdmDecode.phyParameters(
            SdmDecode.Bytes(
                hex(
                    "05 00 00 00 00 00 00 00 01 00 00 00 02 00 00 00 ee 01 05 00 00 00 00 00 00 00 02 00 00 00 " +
                        "05 00 00 00 00 00 00 00 02 00 00 00 02 00 00 00 dd 01 05 00 00 00 00 00 00 00 " +
                        "03 00 00 00 00 00 00 00 02 00 00 00 02 00 00 00 ee 00 ff ff ff ff ff ff ff ff",
                ),
            ),
        )
        assertEquals(listOf(494, 477, 238), cells.map { it.pci })
        assertEquals(listOf(false, false, null), cells.map { it.ulExtendedPrefix })
        // Extended CP is 1; a word the helper truncated (zeros dropped) reads as normal.
        val extended = hex("05 00 00 00 00 00 00 00 01 00 00 00 02 00 00 00 ee 01 05 00 00 00 01 00 00 00")
        assertEquals(true, SdmDecode.phyParameters(SdmDecode.Bytes(extended)).single().ulExtendedPrefix)
        assertEquals(false, SdmDecode.phyParameters(SdmDecode.Bytes(extended.copyOf(20))).single().ulExtendedPrefix)
    }

    @Test
    fun phoneReceiveAntennasOfEachCell() {
        // A Pixel 9 on vodafone.de under load: four receive antennas on the PCell and first SCell, two on the second.
        val cells = SdmDecode.phyParameters(
            SdmDecode.Bytes(
                hex(
                    "05 00 00 00 00 00 00 00 02 00 00 00 04 00 00 00 69 00 05 00 00 00 00 00 00 00 02 00 00 00 " +
                        "05 00 00 00 00 00 00 00 04 00 00 00 04 00 00 00 a8 00 ff ff ff ff ff ff ff ff " +
                        "03 00 00 00 00 00 00 00 04 00 00 00 02 00 00 00 8f 01 ff ff ff ff ff ff ff ff",
                ),
            ),
        )
        assertEquals(listOf(105, 168, 399), cells.map { it.pci })
        assertEquals(listOf(4, 4, 4), cells.map { it.enbAntennas })
        assertEquals(listOf(4, 4, 2), cells.map { it.rxAntennas })
    }

    @Test
    fun randomAccessTriggerAndTry() {
        // A connection request (cause 1), preamble 19; the attempt: RA-RNTI 2, 13 dBm, C-RNTI 93BA, TA 3, success.
        val trigger = SdmDecode.log(QcLogRaw(1, 1_000, 1, SdmRaw.signalCode(0x02, 0x55), hex("00 01 00 13 00 00 00 00 00 00 00 00 00 00 00")), sdm) as RachTrigger
        assertEquals(0, trigger.reason)
        val done = SdmDecode.log(QcLogRaw(2, 1_010, 1, SdmRaw.signalCode(0x02, 0x17), hex("64 00 00 00 dd 01 02 00 01 0d 18 aa 01 00 ba 93 03 00 01")), sdm) as RachAttemptEnd
        assertEquals(1, done.counter)
        assertEquals(0, done.result)
        assertEquals(0x93BA, done.temporaryRnti)
        assertEquals(3, done.timingAdvance)
        assertEquals(13, done.actualTxPower)
        assertEquals(2, done.raRnti)
        assertEquals(19, done.preamble)
        // The grant (0x1AA18): MCS 0, +6 dB; no blocks while the uplink's width is not known.
        assertEquals(0, done.grant!!.mcs)
        assertEquals(6, done.grant!!.tpcDb)
        assertNull(done.rbCount)
        // The response's own record repeats the attempt: skipped.
        assertNull(SdmDecode.log(QcLogRaw(3, 1_005, 1, SdmRaw.signalCode(0x02, 0x55), hex("01 01 00 13 00 00 00 03 00 00 00 ba 93 00 00")), sdm))
        // With the cell's settings read (0x35 as the helper keeps it, trailing zero dropped), the attempt uses them:
        // 48 random preambles (19 among them: contention), target −104 dBm + path loss 114 dB = 10 dBm initial.
        val reading = SdmRaw(
            0, 900, listOf(
                SdmSimRaw(
                    0, 1, "", true,
                    mapOf(
                        SdmRaw.key(0x02, 0x35) to SdmItem(100, hex("30 00 18")), SdmRaw.key(0x02, 0x36) to SdmItem(100, hex("02 98")),
                        SdmRaw.key(0x02, 0x37) to SdmItem(100, hex("0a 0a 40")), SdmRaw.key(0x02, 0x38) to SdmItem(100, hex("05")),
                        // PCI 477, 20 MHz both ways.
                        SdmRaw.key(0x02, 0x06) to SdmItem(100, hex("05 00 00 00 00 00 00 00 02 00 00 00 04 00 00 00 dd 01 05 00 00 00 00 00 00 00 00 00 00 00")),
                        SdmRaw.key(0x02, 0x13) to SdmItem(100, hex("84 03 00 00 3e 00 00 00 03 00 00 78 05 f4 01 e8 03 00 00 88 2c a4 06")),
                    ),
                ),
            ),
        )
        SdmDecode.reading(reading, sdm)
        // A record repeated without a preamble of its own is the second SIM's access: skipped.
        assertNull(SdmDecode.log(QcLogRaw(4, 1_015, 1, SdmRaw.signalCode(0x02, 0x17), hex("64 00 00 00 dd 01 02 00 01 0d 18 aa 01 00 ba 93 03 00 01")), sdm))
        SdmDecode.log(QcLogRaw(5, 1_018, 1, SdmRaw.signalCode(0x02, 0x55), hex("00 01 00 13 00 00 00 00 00 00 00 00 00 00 00")), sdm)
        // So is one with the ended attempt's C-RNTI, while the SIM's next preamble is out.
        assertNull(SdmDecode.log(QcLogRaw(5, 1_019, 1, SdmRaw.signalCode(0x02, 0x17), hex("64 00 00 00 dd 01 02 00 01 0d 18 aa 01 00 ba 93 03 00 01")), sdm))
        val settled = SdmDecode.log(QcLogRaw(6, 1_020, 1, SdmRaw.signalCode(0x02, 0x17), hex("64 00 00 00 dd 01 02 00 01 0d 18 aa 01 00 bb 93 03 00 01")), sdm) as RachAttemptEnd
        // The grant on 100 blocks: 3 from 13, 56 bits.
        assertEquals(listOf(13, 3, 7), listOf(settled.rbStart, settled.rbCount, settled.grantBytes))
        assertEquals(48, settled.config!!.preambles)
        assertEquals(-104, settled.config!!.targetPower)
        assertEquals(10, settled.config!!.maxPreambles)
        assertEquals(64, settled.config!!.contentionTimerMs)
        assertEquals(10, settled.txPower)
        assertEquals(true, settled.contention)
        // A handover: cause 2. Its dedicated preamble has no contention, so no Msg3 either.
        assertEquals(4, (SdmDecode.log(QcLogRaw(4, 2_000, 1, SdmRaw.signalCode(0x02, 0x55), hex("00 02 00 3e 00 00 00 00 00 00 00 00 00 00 00")), sdm) as RachTrigger).reason)
        val moved = SdmDecode.log(QcLogRaw(7, 2_010, 1, SdmRaw.signalCode(0x02, 0x17), hex("64 00 00 00 dd 01 02 00 01 0d 18 aa 01 00 bc 93 03 00 01")), sdm) as RachAttemptEnd
        assertEquals(false, moved.contention)
        // The settings read are the cell's before the handover.
        assertNull(moved.config)
        assertNull(moved.pathLoss)
        assertNull(moved.grant)
        assertEquals(false, moved.early)
    }

    /** Feeds the SIM's random access records: command, modem clock in ms, bytes. */
    private fun RachTracker.feed(sim: Int, vararg records: Triple<Int, Long, String>) = records.forEach { (command, ms, bytes) ->
        (SdmDecode.log(QcLogRaw(ms, 50_000 + ms, sim, SdmRaw.signalCode(0x02, command), hex(bytes), tick = ms * 32_768 / 1000), sdm) as? RachLog)?.let(::on)
    }

    @Test
    fun aLostContentionUndoesTheAnswerAndTheNextPreambleIsTheSameAccess() {
        val tracker = RachTracker()
        val preamble = "00 01 00 1b 00 00 00 00 00 00 00 00 00 00 00"
        // Answered, then nothing for the 64 ms of the contention timer: 0x15 tells at 70 ms. The next preamble is answered.
        tracker.feed(
            1, Triple(0x55, 100, preamble), Triple(0x15, 100, "00 00"), Triple(0x17, 118, "e8 03 01 00 8c 01 02 00 01 01 2c d0 00 00 3e cc 0e 00 01"),
        )
        assertEquals(RachResult.SUCCESS, tracker.of(0).single().result)
        tracker.feed(1, Triple(0x15, 188, "01 01"))
        assertEquals(RachResult.TIMER_EXPIRED, tracker.of(0).single().result)
        assertNull(tracker.of(0).single().last!!.contentionPassed)
        tracker.feed(1, Triple(0x55, 189, preamble), Triple(0x15, 189, "00 00"), Triple(0x17, 200, "e8 03 01 00 8c 01 02 00 02 01 2c d0 00 00 38 9e 0f 00 01"))
        val access = tracker.of(0).single()
        assertEquals(listOf(RachResult.TIMER_EXPIRED, RachResult.SUCCESS), access.attempts.map { it.result })
        assertEquals(2, access.tries)
        // A note long after the answer is not its own.
        tracker.feed(1, Triple(0x15, 900, "01 01"))
        assertEquals(RachResult.SUCCESS, tracker.of(0).single().result)
    }

    @Test
    fun theSecondSimsAccessEndsWithItsOwnRecords() {
        val tracker = RachTracker()
        val first = "6e 14 00 00 9a 01 08 00 01 13 2c ba 00 00 38 05 07 00 01"
        tracker.feed(1, Triple(0x55, 100, "00 01 00 18 00 00 00 00 00 00 00 00 00 00 00"), Triple(0x17, 115, first))
        // The second SIM's preamble goes unanswered once, then gets its response; the modem repeats the first SIM's record.
        tracker.feed(2, Triple(0x55, 9_000, "00 01 00 06 00 00 00 00 00 00 00 00 00 00 00"), Triple(0x15, 9_020, "01 00"))
        assertEquals(RachResult.NO_RESPONSE, tracker.of(1).single().result)
        tracker.feed(2, Triple(0x55, 9_020, "00 01 00 07 00 00 00 00 00 00 00 00 00 00 00"), Triple(0x55, 9_036, "01 01 00 07 00 00 00 0b 00 00 00 c9 aa 00 00"))
        tracker.feed(1, Triple(0x17, 9_036, first))
        val access = tracker.of(1).single()
        assertEquals(RachResult.SUCCESS, access.result)
        assertEquals(RachReason.CONNECTION_REQUEST, access.reason)
        assertEquals(2, access.tries)
        assertEquals(11, access.last!!.timingAdvance)
        assertEquals(0xAAC9, access.last!!.temporaryRnti)
        assertEquals(1, tracker.of(0).size)
        // The copy before the first SIM's first access, ahead of the second SIM's own records.
        assertNull(SdmDecode.log(QcLogRaw(1, 1_000, 1, SdmRaw.signalCode(0x02, 0x17), hex("00".repeat(10) + "ff".repeat(8) + "00")), SdmState()))
    }

    private fun sip(n: Long, up: Boolean, text: String): L3Message {
        // The kind (0x40 request, 0x41 answer) and direction (1 from the phone, 2 to it).
        val head = byteArrayOf(0x40, if (text.startsWith("SIP/")) 0x41 else 0x40, if (up) 0x01 else 0x02, 0, 0, 0, 0)
        return SdmDecode.log(QcLogRaw(n, n * 100, 1, SdmRaw.signalCode(0x01, 0x03), head + text.toByteArray()), sdm) as L3Message
    }

    /**
     * An INVITE with its SDP, longer than one 2000-byte frame: the modem sends it in parts (common 0x06) and the helper
     * hands it over joined, as one common 0x03 item with the whole length and the method code ("00 00") once.
     */
    @Test
    fun anInviteJoinedFromPartsIsOneUplinkMessage() {
        val sdp = (1..80).joinToString("") { "a=rtpmap:$it AMR-WB/16000/1\r\n" }
        val text = "INVITE tel:+10 SIP/2.0\r\nContent-Type: application/sdp\r\nContent-Length: ${sdp.length}\r\n\r\n$sdp"
        val body = byteArrayOf(0, 0) + text.toByteArray()
        assertTrue(body.size > 2000)
        val head = byteArrayOf(0x40, 0x40, 0x01, (body.size and 0xff).toByte(), (body.size shr 8).toByte())
        val invite = SdmDecode.log(QcLogRaw(1, 100, 1, SdmRaw.signalCode(0x01, 0x03), head + body), sdm) as L3Message
        assertEquals(L3Layer.SIP, invite.layer)
        assertEquals("INVITE", invite.name)
        assertEquals(true, invite.uplink)
        assertTrue(String(invite.pdu).endsWith("a=rtpmap:80 AMR-WB/16000/1\r\n"))
    }

    private fun common(n: Long, item: String) = SdmDecode.log(QcLogRaw(n, n * 100, 1, SdmRaw.signalCode(0x01, 0x03), hex(item)), sdm) as L3Message?

    /** The item's 2G and 3G kinds on logged samples. */
    @Test
    fun commonSignallingCarries2gAnd3g() {
        // NAS: an authentication request to the phone, an attach complete from it.
        val authentication = common(1, "01ff0225000512015abc10a19d3a136b8240e4b9795537c82010d2fea6dac1e87fff23883f052940131d")!!
        assertEquals(L3Layer.GSM_MM, authentication.layer)
        assertEquals("Authentication Request", authentication.name)
        assertEquals(false, authentication.uplink)
        val complete = common(2, "01ff0102000803")!!
        assertEquals(L3Layer.GMM, complete.layer)
        assertEquals("Attach Complete", complete.name)
        assertEquals(true, complete.uplink)
        // GPRS RLC/MAC: the message after the block's MAC header.
        val dummy = common(3, "21ff02170047942b2b2b2b2b2b2b2b2b2b2b2b2b2b2b2b2b2b2b2b2b")!!
        assertEquals(L3Layer.GSM_RMAC, dummy.layer)
        assertEquals("Packet Downlink Dummy Control Block", dummy.name)
        assertEquals(0x94, dummy.pdu[0].toInt() and 0xFF)
        val ack = common(4, "21ff01170040212b771021ec118acacacacacacacacacacacacacaca")!!
        assertEquals("EGPRS Packet Downlink Ack/Nack", ack.name)
        assertEquals(true, ack.uplink)
        // GSM RR: after an L2 pseudo length (the common channel), and from RR's own discriminator (a dedicated one).
        val paging = common(5, "20ff0217002d062200f5d97e6de1eae02d2b2b2b2b2b2b2b2b2b2b2b")!!
        assertEquals(L3Layer.GSM_RR, paging.layer)
        assertEquals("Paging Request Type 2", paging.name)
        assertEquals("CCCH", paging.channel)
        assertEquals(0x2d, paging.pdu[0].toInt() and 0xFF)
        val report = common(6, "20ff0217000615121200d55cc805d345e00000000000000000000000")!!
        assertEquals("Measurement Report", report.name)
        assertNull(report.channel)
        assertEquals("Classmark Change", common(7, "20ff011300061603535986200b611401eca4477140049080")!!.name)
        // 3G RRC on the dedicated channel (synthetic): no integrity check, message 14 of downlink, 5 of uplink.
        val setup = common(8, "30 31 02 02 00 38 00")!!
        assertEquals(L3Layer.UMTS_RRC, setup.layer)
        assertEquals("DL-DCCH", setup.channel)
        assertEquals("Radio Bearer Setup", setup.name)
        assertEquals("Initial Direct Transfer", common(9, "3031010200" + "1400")!!.name)
        // An unknown kind, and bytes under SIP's kind that aren't a SIP start line: skipped.
        assertNull(common(10, "55ff020200aabb"))
        assertNull(common(11, "40400202000000aabbccdd"))
    }

    @Test
    fun sipDirectionIsItsOwnByte() {
        // The network's request and the phone's answer: direction comes from its own byte, not the message type.
        val notify = sip(1, false, "NOTIFY sip:x@ims SIP/2.0\r\nCall-ID: n1@x\r\nCSeq: 1 NOTIFY\r\n\r\n")
        assertEquals("NOTIFY", notify.name)
        assertEquals(false, notify.uplink)
        assertEquals(true, sip(2, true, "SIP/2.0 200 OK\r\nCall-ID: n1@x\r\nCSeq: 1 NOTIFY\r\n\r\n").uplink)
    }

    @Test
    fun sipAndTheCallItMakes() {
        val trying = sip(1, false, "SIP/2.0 100 Trying\r\nCall-ID: 5b98@x\r\nCSeq: 1 INVITE\r\n\r\n")
        assertEquals(L3Layer.SIP, trying.layer)
        assertEquals("100 Trying", trying.name)
        assertEquals("INVITE", trying.detail)
        assertEquals(false, trying.uplink)
        val tracker = VolteTracker()
        assertTrue(tracker.on(trying))
        assertEquals(CallState.CALLING, tracker.of(0)!!.state)
        tracker.on(sip(2, false, "SIP/2.0 183 Session Progress\r\nCall-ID: 5b98@x\r\nCSeq: 1 INVITE\r\n\r\nv=0\r\nm=audio 4224 RTP/AVP 104 102\r\na=rtpmap:104 AMR-WB/16000/1\r\na=rtpmap:102 AMR/8000/1\r\n"))
        tracker.on(sip(3, false, "SIP/2.0 200 OK\r\nCall-ID: 5b98@x\r\nCSeq: 1 INVITE\r\n\r\n"))
        assertEquals(CallState.CONNECTED, tracker.of(0)!!.state)
        assertEquals("AMR-WB/16000/1", tracker.of(0)!!.codecs[104])
        val bye = sip(4, true, "BYE sip:+49@ims SIP/2.0\r\nCall-ID: 5b98@x\r\nCSeq: 3 BYE\r\n\r\n")
        assertEquals("BYE", bye.name)
        assertEquals(true, bye.uplink)
        tracker.on(bye)
        tracker.on(sip(5, false, "SIP/2.0 200 OK\r\nCall-ID: 5b98@x\r\nCSeq: 3 BYE\r\n\r\n"))
        val call = tracker.of(0)!!
        assertEquals(CallState.ENDED, call.state)
        assertEquals("BYE", call.request)
        assertEquals("200 OK", call.response)
        // Registration is not a call.
        assertTrue(!tracker.on(sip(6, true, "REGISTER sip:ims SIP/2.0\r\nCall-ID: r1@x\r\nCSeq: 1 REGISTER\r\n\r\n")))
    }

    @Test
    fun scellsWithThePcellsPciKeepTheirOwnAntennas() {
        fun le(size: Int, fill: java.nio.ByteBuffer.() -> Unit) = java.nio.ByteBuffer.allocate(size).order(java.nio.ByteOrder.LITTLE_ENDIAN).apply(fill).array()
        // 0x19: the PCell and two SCells, B3 1300, B7 2850 and B28 9460, their PCIs in [pcis]; null: the slot is empty.
        fun carriers(vararg pcis: Int?) = SdmDecode.caInfo(SdmDecode.Bytes(le(43 + 36 * (pcis.size - 1)) {
            put(1, (pcis.size - 1).toByte())
            pcis.forEachIndexed { n, pci ->
                val at = if (n == 0) 10 else 43 + 36 * (n - 1) + 2
                if (n > 0 && pci != null) { put(at - 2, 1); put(at - 1, 1) }
                if (pci != null) { putShort(at, pci.toShort()); putInt(at + 2, listOf(1300, 2850, 9460)[n]) }
            }
        }))!!
        // 0x06: UE antennas 4, 4 and 2, in the same order.
        val phy = SdmDecode.phyParameters(SdmDecode.Bytes(le(82) {
            putInt(8, 2); putInt(12, 4); putShort(16, 370); putInt(26, 2)
            putInt(30 + 8, 4); putInt(30 + 12, 4); putShort(30 + 16, 370)
            putInt(56 + 8, 2); putInt(56 + 12, 2); putShort(56 + 16, 370)
        }))
        fun rx(all: List<SdmDecode.Carrier>, entries: List<SdmDecode.PhyParams> = phy) = all.map { c -> SdmDecode.ofCarrier(entries, c, all) { it.pci }?.rxAntennas }
        assertEquals(listOf(4, 4, 2), rx(carriers(370, 370, 370)))
        // The first SCell's slot is empty: the second is still the modem's number 2, not the second in the list.
        assertEquals(listOf(4, 2), rx(carriers(370, null, 370)))
        // An SCell without an entry of its own has none, not the PCell's.
        assertEquals(listOf(4, null), rx(carriers(370, 370), phy.take(1)))
        // Lists that differ around a change: a PCI only one carrier has finds its entry.
        val other = listOf(phy[0], SdmDecode.PhyParams(12, 2, 2, true, null))
        assertEquals(listOf(4, 2), rx(carriers(370, null, 12), other))
    }
}
