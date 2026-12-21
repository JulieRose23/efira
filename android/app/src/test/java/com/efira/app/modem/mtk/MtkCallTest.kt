package com.efira.app.modem.mtk

import com.efira.app.modem.ImsVoice
import com.efira.app.modem.qc.DiagStats
import com.efira.app.modem.qc.hexToBytes
import com.efira.app.modem.qc.toJson
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Dimensity IMS calls from its records of two calls (one over NR, one over LTE). */
class MtkCallTest {
    private val layout = MtkLayout.parse(
        """
        #MSG_INFO
        MSG_ID_EM_SPEECH_INFO_SPH_CODEC_IND(17511), em_info, 56, 4
        MSG_ID_EM_SPEECH_INFO_SPH_CODEC_IND(17511), ulSphCodec, 60, 1
        MSG_ID_EM_SPEECH_INFO_SPH_CODEC_IND(17511), dlSphCodec, 61, 1
        MSG_ID_EM_SPEECH_INFO_SPH_CODEC_IND(17511), sphNetwork, 62, 1
        """.trimIndent().lineSequence(),
    )

    private val lines = javaClass.getResourceAsStream("/mtk/dimensity8400_calls.txt")!!.bufferedReader().readLines().filter { it.isNotBlank() && !it.startsWith("#") }
        .map { line -> line.split(' ').let { Triple(it[0].toLong(), it[1].toInt(16), hexToBytes(it[2])) } }

    /** Call state after the records up to [until], ms. */
    private fun call(until: Long): MtkCall = MtkCall().also { call ->
        val speech = layout.message(layout.idOf(MtkCall.SPEECH)!!)!!
        for ((at, code, bytes) in lines) if (at <= until) if (code == 0x4467) call.speech(speech, bytes) else call.on(code, bytes, at)
    }

    private fun told(until: Long, now: Long = until): DiagStats? {
        val json = JSONObject().put("ms", 1000).put("carriers", JSONArray())
        call(until).put(json, now)
        return DiagStats.parse(json).takeIf { json.has("rtp_down") }
    }

    @Test
    fun aCallAsItGoes() {
        // Before the first packets only the negotiated codecs are known.
        assertNull(told(14_300))
        val ringing = told(15_300)!!
        assertEquals("AMR 12.20 AMR 12.20", "${ringing.speech!!.down} ${ringing.speech!!.up}")
        val down = told(22_300)!!.rtpDown!!
        assertEquals("9e777f81 283 0", "${down.ssrcText} ${down.total} ${down.totalLost}")
        // 239 ticks of a 16 kHz clock.
        assertEquals(14.9375, down.jitterMs, 1e-9)
        assertEquals("998 50", "${down.spanMs} ${down.packets}")
        assertNull(down.kbps)
        assertEquals(0.0, down.lossPercent!!, 0.0)
        assertNull(told(22_300)!!.rtpUp)
        // EVS in AMR-WB IO mode, kept through pauses (with or without silence frames).
        assertEquals("EVS IO 23.85 EVS IO 23.85", told(22_300)!!.speech!!.let { "${it.down} ${it.up}" })
        // No further reports: no call.
        assertNull(told(22_300, 26_500))
    }

    /** The helper's packet count (record 0x2300) gives the bytes the modem's events omit during a call. */
    @Test
    fun theBytesOfACallThatGoesAreTheHelpersCount() {
        val speech = layout.message(layout.idOf(MtkCall.SPEECH)!!)!!
        val said = ArrayList<String>()
        val call = MtkCall().also { it.note = said::add }
        fun feed(from: Long, until: Long) {
            for ((at, code, bytes) in lines) if (at in (from + 1)..until) if (code == 0x4467) call.speech(speech, bytes) else call.on(code, bytes, at)
        }
        feed(0, 22_300)
        // Helper answer: the received stream (SSRC from the modem's events), the sent one, and a stale one (dropped).
        fun answer(got: Int, sent: Int) = MtkCall.countedOf(
            JSONObject().put(
                "streams",
                JSONArray()
                    .put(JSONObject().put("stack", 1).put("ssrc", 0x9e777f81L).put("pt", 104).put("n", got).put("bytes", got * 61L).put("first", 10).put("last", 10 + got - 1).put("cycles", 0).put("age", 20))
                    .put(JSONObject().put("stack", 1).put("ssrc", 0x11223344L).put("pt", 104).put("n", sent).put("bytes", sent * 61L).put("first", 65_500).put("last", (65_500 + sent) % 65_536).put("cycles", 1).put("age", 5))
                    .put(JSONObject().put("stack", 1).put("ssrc", 7L).put("pt", 96).put("n", 9).put("bytes", 90L).put("first", 1).put("last", 9).put("cycles", 0).put("age", 60_000)),
            ),
        ).getValue(1)
        assertEquals(2, answer(233, 200).size)
        call.counted(answer(233, 200), 21_300)
        // Too soon after the previous count: the measuring span continues.
        call.counted(answer(250, 215), 21_700)
        call.counted(answer(283, 250), 22_300)
        val json = JSONObject().put("ms", 1000).put("carriers", JSONArray())
        call.put(json, 22_300)
        val stats = DiagStats.parse(json)
        val down = stats.rtpDown!!
        assertEquals("9e777f81 1000 50 3050 61 104", "${down.ssrcText} ${down.spanMs} ${down.packets} ${down.bytes} ${down.payloadBytes} ${down.payloadType}")
        assertEquals(24.4, down.kbps!!, 1e-9)
        // The modem's own count and jitter for the received stream are kept.
        assertEquals("283 14.9375", "${down.total} ${down.jitterMs}")
        val up = stats.rtpUp!!
        // Sequence numbers (wrapping past 65535) show one packet lost, before this span; none within it.
        assertEquals("11223344 50 3050 0 1 104", "${up.ssrcText} ${up.packets} ${up.bytes} ${up.lost} ${up.totalLost} ${up.payloadType}")
        assertEquals(24.4, up.kbps!!, 1e-9)
        // At call end the modem's totals take over, and the helper count is logged beside them.
        feed(22_300, 27_300)
        val ended = JSONObject().put("ms", 1000).put("carriers", JSONArray()).also { call.put(it, 27_300) }.let(DiagStats::parse)
        assertEquals(30427, ended.rtpDown!!.bytes)
        assertTrue(said.single().startsWith("the call's packets counted — received: 283 packets, 17263 bytes; another: 250 packets, 15250 bytes — the modem's sums: received 505 / 30427"))
        // Without a helper count there are no bytes during the call.
        assertNull(told(22_300)!!.rtpDown!!.bytes)
    }

    @Test
    fun theCallsSumsWhenItIsOver() {
        val stats = told(27_300)!!
        val (down, up) = stats.rtpDown!! to stats.rtpUp!!
        assertEquals("505 30427 60 12753", "${down.total} ${down.bytes} ${down.payloadBytes} ${down.spanMs}")
        assertEquals("251 11610 46", "${up.total} ${up.bytes} ${up.payloadBytes}")
        assertEquals(19.087, down.kbps!!, 1e-3)
        assertNull(up.ssrcText)
        assertEquals("EVS IO 23.85", stats.speech!!.down)
        assertNull(told(27_300, 50_000))
        // The next call's stream is new: no totals carried over, only its own packets.
        val next = told(50_400)!!
        assertNull(next.rtpUp)
        assertEquals("5fcdbac8 262 0.625", next.rtpDown!!.let { "${it.ssrcText} ${it.total} ${it.jitterMs}" })
    }

    @Test
    fun inALogAndInAnAnonymousOne() {
        val json = JSONObject().put("ms", 1000).put("carriers", JSONArray())
        call(27_300).put(json, 27_300)
        val live = DiagStats.parse(JSONObject(json.toString()))
        assertEquals("9e777f81", live.rtpDown!!.ssrcText)
        val text = live.toJson { _, pci -> pci }.toString()
        assertFalse(text, text.contains("${live.rtpDown!!.ssrc}"))
        val back = DiagStats.parse(JSONObject(text))
        assertEquals(live.copy(rtpDown = live.rtpDown!!.copy(ssrc = 0)), back)
        assertNull(back.rtpDown!!.ssrcText)
        assertTrue(back.rtpDown!!.total == 505L)
    }

    /** The access each call ran over, as its state events (0x2200) name it: NR, then LTE. */
    @Test
    fun theAccessOfEachCall() {
        fun access(until: Long, now: Long = until) = JSONObject().put("ms", 1000).put("carriers", JSONArray()).also { call(until).put(it, now) }.let(DiagStats::parse).callLink?.access
        // While it is set up, before any media.
        assertEquals(ImsVoice.NR, access(14_000))
        assertEquals(ImsVoice.NR, access(22_300))
        // Over: kept while its sums show, then gone.
        assertEquals(ImsVoice.NR, access(27_300))
        assertNull(access(27_300, 48_000))
        assertEquals(ImsVoice.LTE, access(50_400))
        // Neither call had an RTCP round trip.
        assertNull(JSONObject().put("ms", 1000).put("carriers", JSONArray()).also { call(27_300).put(it, 27_300) }.let(DiagStats::parse).callLink!!.roundTripMs)
    }

    @Test
    fun theRoundTripDuringTheCallAndAtItsEnd() {
        fun u32(vararg values: Int) = values.fold(ByteArray(0)) { all, v -> all + ByteArray(4) { (v shr (8 * it)).toByte() } }
        val call = MtkCall()
        fun link(now: Long) = JSONObject().put("ms", 1000).put("carriers", JSONArray()).also { call.put(it, now) }.let(DiagStats::parse).callLink
        // The received stream (0x2222 v4), then a periodic report (0x222C v1): SSRC, 5 s in, 250 sent, 249 received and
        // one lost, a round trip of 84 ms.
        call.on(0x2222, u32(4, 0x11223344, 0, 0, 0, 0, 0, 160, 0, 0, 0, 0, 249), 5_000)
        call.on(0x222C, u32(1, 0x11223344, 5_000, 250, 0, 249, 1, 84) + ByteArray(12), 5_100)
        assertEquals(42, link(5_500)!!.latencyMs)
        // Without its stream the periodic round trip goes.
        assertNull(link(12_000))
        // At the end, the call's statistics (0x2225 v3): addresses and ports, then 12.75 s, packets and bytes each way,
        // jitter and a round trip of 120 ms.
        call.on(0x2225, u32(3) + ByteArray(36) + u32(12_753, 251, 505, 11_610, 30_427, 16, 120, 0, 0), 13_000)
        assertEquals(120, link(13_500)!!.roundTripMs)
        assertNull(link(40_000))
    }

    /** The call's end as the modem told it (0x2200 v4: the record's first 8 bytes, its Call-ID left out), as the app logs it. */
    @Test
    fun theStateOfACallForItsEvents() {
        val body = hexToBytes("040001010001e803") + ByteArray(232)
        "User ends call".toByteArray().copyInto(body, 108)
        val state = com.efira.app.modem.qc.QcDecode.log(MtkCall.stateLog(0x2200, body, 7, 27_106, 1)!!) as com.efira.app.modem.qc.ImsCallState
        assertEquals("0 true NR 1 1000 null null User ends call", state.let { "${it.status} ${it.outgoing} ${it.access} ${it.cause} ${it.reason} ${it.sipError} ${it.endReason} ${it.text}" })
        assertEquals("by the phone", state.side)
        // Other records and unknown versions give no log.
        assertNull(MtkCall.stateLog(0x2222, body, 7, 27_106, 1))
        assertNull(MtkCall.stateLog(0x2200, byteArrayOf(9, 0, 1, 1, 0, 1), 7, 27_106, 1))
    }

    @Test
    fun earlierVersionsOfTheEvents() {
        fun u32(vararg values: Int) = values.fold(ByteArray(0)) { all, v -> all + ByteArray(4) { (v shr (8 * it)).toByte() } }
        fun jitter(body: ByteArray): DiagStats = JSONObject().put("ms", 1000).put("carriers", JSONArray()).also { json -> MtkCall().also { it.on(0x2222, body, 1_000) }.put(json, 1_100) }.let(DiagStats::parse)
        assertEquals("2.0 null", jitter(u32(1, 7, 32)).rtpDown!!.let { "${it.jitterMs} ${it.total}" })
        assertEquals("3.0 4 null", jitter(u32(2, 7, 4, 0, 0, 0, 48, 0, 0, 0, 0)).rtpDown!!.let { "${it.jitterMs} ${it.totalLost} ${it.lossPercent}" })
        assertEquals("3.0 4", jitter(u32(3, 7, 4, 0, 0, 0, 0, 48, 0, 0, 0, 0)).rtpDown!!.let { "${it.jitterMs} ${it.totalLost}" })
        // Unknown version or truncated record: nothing.
        for (body in listOf(u32(9, 7, 32), u32(4, 7, 0), ByteArray(0))) assertNull(jitter(body).rtpDown)
    }

    @Test
    fun framesCodecs() {
        assertEquals(
            listOf("AMR 12.20", "AMR 4.75", null, "AMR-WB 6.60", "AMR-WB 23.85", "EVS-NB 5.9", "EVS-WB 13.2", "EVS-SWB 24.4", null, "EVS-FB 128.0", "EVS IO 6.60", null, null, null),
            listOf(3, 10, 11, 32, 40, 128, 148, 166, 172, 187, 208, 217, 223, 255).map(MtkCall::spoken),
        )
    }
}
