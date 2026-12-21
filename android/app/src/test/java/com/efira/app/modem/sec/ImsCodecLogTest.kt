package com.efira.app.modem.sec

import com.efira.app.modem.withEvsBand
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The codec bandwidth a Pixel's IMS service logs for a call. */
class ImsCodecLogTest {
    private fun line(at: String, rate: Int, hz: Int) =
        "   $at  2553  2553 I SHANNON_IMS: 7175 [NETW] #:PURP:# UNSOL {RILC_UNSOL_AIMS_CODEC_INFO} : call-id : 0  audio-quality : 12  min-bitrate : 5900  max-bitrate : 24400  " +
            "current-bitrate : $rate  min-bandwidth : 8000  max-bandwidth : 32000  current-bandwidth : $hz  limit-voice-band : 0  (NetworkAdaptor)"

    @Test
    fun theNewestLineOfThisCall() {
        val log = line("1765796700.100", 12_200, 8_000) + "\n" + line("1765797962.191", 24_400, 32_000) + "\n"
        val info = ImsCodecLog.latest(log, 1_765_797_960_000)!!
        assertEquals(32_000, info.bandwidthHz)
        assertEquals(24_400, info.bitrate)
        assertEquals(1_765_797_962_191, info.at)
        // Only an earlier call's, an unknown bandwidth, nothing.
        assertNull(ImsCodecLog.latest(log, 1_765_798_000_000))
        assertNull(ImsCodecLog.latest(line("1765797962.191", 0, 0), 0))
        assertNull(ImsCodecLog.latest("", 0))
    }

    @Test
    fun readWhileRtpFlowsAndForgottenAfter() {
        var log = ""
        var reads = 0
        val codec = ImsCodecLog({ reads++; log }, { it() })
        val start = 1_765_797_962_500L
        assertNull(codec.item(false, start - 1_000))
        assertEquals(0, reads)
        assertNull(codec.item(true, start))
        log = line("1765797962.191", 24_400, 32_000)
        // Not asked again within the second.
        assertNull(codec.item(true, start + 500))
        val item = codec.item(true, start + 1_000)!!
        assertEquals(32_000, SdmDecode.Bytes(item.bytes).u32(0))
        assertEquals(2, reads)
        // Found: every five seconds from the next one, for a change.
        codec.item(true, start + 2_000)
        codec.item(true, start + 3_000)
        assertEquals(3, reads)
        log += "\n" + line("1765797966.000", 13_200, 16_000)
        assertEquals(16_000, SdmDecode.Bytes(codec.item(true, start + 7_000)!!.bytes).u32(0))
        // The call is over; the next one does not take its line.
        assertNull(codec.item(false, start + 8_000))
        assertNull(codec.item(true, start + 60_000))
    }

    private fun quality(at: String, trip: Int) =
        "   $at  2553  2553 I SHANNON_IMS: 7205 [NETW] #:PURP:# UNSOL {RILC_UNSOL_AIMS_VOICE_RTP_QUALITY} : call-id : 0  call-duration : 15000  num-rtp-trans : 445  " +
            "avg-rel-jitter : 0  max-rel-jitter : 2  avg-round-trip-time : $trip  rtp-inactivity-detected : false  (NetworkAdaptor)"

    @Test
    fun roundTripOnceMeasured() {
        val log = quality("1765797967.191", 0) + "\n" + quality("1765797977.190", 12)
        assertNull(ImsCodecLog.roundTrip(quality("1765797967.191", 0), 0))
        assertEquals(12, ImsCodecLog.roundTrip(log, 1_765_797_960_000))
        assertNull(ImsCodecLog.roundTrip(log, 1_765_798_000_000))
        // Kept beside the codec, and alone before it.
        val start = 1_765_797_962_500L
        val both = ImsCodecLog({ line("1765797962.191", 24_400, 32_000) + "\n" + log }, { it() }).item(true, start)!!
        assertEquals(listOf(32_000, 24_400, 12), listOf(0, 4, 8).map { SdmDecode.Bytes(both.bytes).u32(it) })
        val alone = ImsCodecLog({ log }, { it() }).item(true, start)!!
        assertEquals(listOf(0, 0, 12), listOf(0, 4, 8).map { SdmDecode.Bytes(alone.bytes).u32(it) })
    }

    @Test
    fun evsNames() {
        assertEquals("EVS-SWB 24.4", withEvsBand("EVS 24.4", 32_000))
        assertEquals("EVS-FB", withEvsBand("EVS", 48_000))
        assertEquals("EVS-NB 7.2", withEvsBand("EVS 7.2", 8_000))
        assertEquals("EVS IO 12.65", withEvsBand("EVS IO 12.65", 16_000))
        assertEquals("AMR-WB 12.65", withEvsBand("AMR-WB 12.65", 16_000))
        assertEquals("EVS 24.4", withEvsBand("EVS 24.4", null))
    }
}
