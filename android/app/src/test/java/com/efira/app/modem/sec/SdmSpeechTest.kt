package com.efira.app.modem.sec

import com.efira.app.modem.Reading
import com.efira.app.modem.SpeechCodecs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** A 3G call's speech frames (HSPA 0x60 received, 0x61 sent), in the records of a Tensor G5 call on AMR-WB 12.65. */
class SdmSpeechTest {
    private val sdm = SdmState()

    private fun hex(text: String) = ByteArray(text.length / 2) { text.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    /** A record with one codec mode's counts at [mode] (18 modes of [size] bytes). */
    private fun record(size: Int, mode: Int, counts: String): ByteArray =
        ByteArray(18 * size).also { out -> hex(counts).copyInto(out, mode * size) }

    private fun received(mode: Int, counts: String) = SdmDecode.Bytes(record(8, mode, counts))
    private fun sent(mode: Int, counts: String) = SdmDecode.Bytes(record(4, mode, counts))

    @Test
    fun receivedFramesNameTheCodecAndTheCommonestType() {
        // Silence: one SID update and nine frames without data in 200 ms.
        val silence = SdmDecode.umtsSpeech(received(10, "0000000000010009"), sent = false)!!
        assertEquals("AMR-WB 12.65", silence.codec)
        assertEquals(7, silence.frame)
        // The far end talking: ten good frames.
        assertEquals(0, SdmDecode.umtsSpeech(received(10, "0a00000000000000"), sent = false)!!.frame)
        // Speech starting: two good, a SID first, a SID update, six without data.
        assertEquals(7, SdmDecode.umtsSpeech(received(10, "0200000001010006"), sent = false)!!.frame)
        // AMR (narrowband) 12.2 and a degraded majority.
        val narrow = SdmDecode.umtsSpeech(received(7, "0306000000000000"), sent = false)!!
        assertEquals("AMR 12.20", narrow.codec)
        assertEquals(1, narrow.frame)
        // Outside a call: all zero.
        assertNull(SdmDecode.umtsSpeech(SdmDecode.Bytes(ByteArray(144)), sent = false))
    }

    @Test
    fun sentFramesAreNamedAsTheirReceiveTypes() {
        assertEquals(0, SdmDecode.umtsSpeech(sent(10, "0a000000"), sent = true)!!.frame)
        // Speech ending: eight frames, then a SID first, then no data.
        assertEquals(0, SdmDecode.umtsSpeech(sent(10, "08010001"), sent = true)!!.frame)
        // Silence: two SID updates, eight without data.
        assertEquals(7, SdmDecode.umtsSpeech(sent(10, "00000208"), sent = true)!!.frame)
        // A tie goes to the earlier type: SID update before no data.
        assertEquals(5, SdmDecode.umtsSpeech(sent(10, "00000505"), sent = true)!!.frame)
        assertEquals("AMR-WB 12.65", SdmDecode.umtsSpeech(sent(10, "00000109"), sent = true)!!.codec)
    }

    @Test
    fun aCallOn3gShowsItsCodecAndFrames() {
        fun key(command: Int) = SdmRaw.key(0x04, command)
        val connected = SdmRaw.key(0x01, 0x00) to SdmItem(100, hex("12040100c5ee7dc0cc4d390000000000ffffffffffffff"))
        val idle = SdmRaw.key(0x01, 0x00) to SdmItem(100, hex("12020100c5ee7dc0cc4d390000000000ffffffffffffff"))
        val network = key(0x22) to SdmItem(100, hex("8e25442955026f"))
        val rf = key(0x10) to SdmItem(100, hex("4429b7010624104c"))
        val down = key(0x60) to SdmItem(100, record(8, 10, "0a00000000000000"))
        val up = key(0x61) to SdmItem(100, record(4, 10, "00000109"))
        fun read(vararg items: Pair<Int, SdmItem>) =
            (SdmDecode.reading(SdmRaw(2_000L, 0, listOf(SdmSimRaw(0, 1, "", true, mapOf(*items)))), sdm) as Reading.Cells).snapshot.sims.single()

        val call = read(connected, network, rf, down, up).diag!!
        assertEquals(SpeechCodecs("AMR-WB 12.65", "AMR-WB 12.65"), call.speech)
        assertEquals(0, call.wcdma!!.speechFrameDown)
        assertEquals(7, call.wcdma!!.speechFrameUp)
        // Without a connection the counts are not read.
        assertNull(read(idle, network, rf, down, up).diag?.speech)
        // Only the vocoder items: the reading still carries them.
        assertEquals("AMR-WB 12.65", read(connected, network, down).diag!!.speech!!.down)
    }
}
