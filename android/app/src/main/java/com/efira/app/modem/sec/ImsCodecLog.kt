package com.efira.app.modem.sec

import com.efira.app.modem.qc.RootShell

/**
 * What the modem tells a Pixel's IMS service about a call and the service logs, read (root) from the system log while RTP
 * flows, on a thread of its own; the log keeps seconds to minutes, so more often at first.
 * - `AIMS_CODEC_INFO`, as the media starts and at every change: the codec's audio bandwidth (`current-bandwidth`, the
 *   sampling rate in Hz), which RTP does not carry and the SDP gives only as a range (`bw=nb-swb`).
 * - `AIMS_VOICE_RTP_QUALITY`, every five seconds: `avg-round-trip-time`, ms, from RTCP; 0 until the first report.
 */
class ImsCodecLog(private val read: () -> String? = { RootShell.run(COMMAND, 5_000)?.out }, private val run: (() -> Unit) -> Unit = { Thread(it, "ims-codec").start() }) {
    /** What the modem said: sampling rate (8000 NB, 16000 WB, 32000 SWB, 48000 FB) and codec rate, bit/s. */
    class Info(val at: Long, val bandwidthHz: Int, val bitrate: Int)

    @Volatile
    private var found: Info? = null

    /** The last round trip, ms. */
    @Volatile
    private var roundTrip: Int? = null

    @Volatile
    private var reading = false
    private var startedAt = 0L
    private var heardAt = 0L
    private var nextAt = 0L
    private var tries = 0

    /** The call's codec as of [now] (System.currentTimeMillis); [media]: its RTP flows. Returns at once. */
    fun item(media: Boolean, now: Long): SdmItem? {
        if (media) {
            if (now - heardAt > CALL_GAP_MS) {
                startedAt = now
                found = null
                roundTrip = null
                nextAt = now
                tries = 0
            }
            heardAt = now
            if (now >= nextAt && !reading) {
                reading = true
                nextAt = now + if (found == null && tries++ < FIRST_TRIES) FIRST_MS else LATER_MS
                val since = startedAt - BEFORE_MEDIA_MS
                run {
                    try {
                        // A newer call may have begun meanwhile: its own reading follows.
                        val log = read().orEmpty()
                        if (since == startedAt - BEFORE_MEDIA_MS) {
                            latest(log, since)?.let { found = it }
                            roundTrip(log, since)?.let { roundTrip = it }
                        }
                    } catch (_: Exception) {
                        // The next one asks again.
                    } finally {
                        reading = false
                    }
                }
            }
        }
        val info = found
        val trip = roundTrip
        if (!media || info == null && trip == null) return null
        val words = intArrayOf(info?.bandwidthHz ?: 0, info?.bitrate ?: 0, trip ?: 0)
        return SdmItem(0, ByteArray(4 * words.size) { (words[it / 4] ushr (8 * (it % 4))).toByte() })
    }

    companion object {
        private const val COMMAND = "logcat -d -v epoch -s SHANNON_IMS:I | grep -E 'AIMS_(CODEC_INFO|VOICE_RTP_QUALITY)' | tail -n 60"

        /** RTP absent this long ends the call. */
        private const val CALL_GAP_MS = 15_000L

        /** The codec is told a little before its first packet. */
        private const val BEFORE_MEDIA_MS = 10_000L
        private const val FIRST_TRIES = 5
        private const val FIRST_MS = 1_000L
        private const val LATER_MS = 5_000L

        private val LINE = Regex("""^\s*(\d+)\.(\d{3}).*AIMS_CODEC_INFO.*\bcurrent-bitrate\s*:\s*(\d+).*\bcurrent-bandwidth\s*:\s*(\d+)""")

        private val QUALITY = Regex("""^\s*(\d+)\.(\d{3}).*AIMS_VOICE_RTP_QUALITY.*\bavg-round-trip-time\s*:\s*(\d+)""")

        /** The newest measured round trip in [log] not older than [since], ms; null before the first one. */
        internal fun roundTrip(log: String, since: Long): Int? = log.lineSequence().mapNotNull { line ->
            val (seconds, millis, trip) = QUALITY.find(line)?.destructured ?: return@mapNotNull null
            if ((seconds.toLongOrNull() ?: return@mapNotNull null) * 1000 + millis.toLong() < since) null else trip.toIntOrNull()?.takeIf { it in 1..10_000 }
        }.lastOrNull()

        /** The newest line of [log] (`-v epoch`) not older than [since], ms; null if none names a known bandwidth. */
        internal fun latest(log: String, since: Long): Info? = log.lineSequence().mapNotNull { line ->
            val (seconds, millis, bitrate, bandwidth) = LINE.find(line)?.destructured ?: return@mapNotNull null
            Info((seconds.toLongOrNull() ?: return@mapNotNull null) * 1000 + millis.toLong(), bandwidth.toIntOrNull() ?: 0, bitrate.toIntOrNull() ?: 0)
        }.lastOrNull { it.at >= since }?.takeIf { it.bandwidthHz in setOf(8_000, 16_000, 32_000, 48_000) }
    }
}
