package efira.raw

import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Test

/**
 * Where the raw-log reader is told that a gap is one ([0xED]): a .log's recorder pausing over 5 minutes
 * between two modem logs, and a chain of .qmdl files whose next file starts 10 minutes or more after the last, unless
 * another stream goes on meanwhile; the recorder's time a .log gives ([0xEE]); and where a log on 1980 uptime
 * is put in time without a given start, and how long it is. Files are built in a temporary folder.
 */
class RawClockGapsTest {
    private val gpsEpochMs = 315_964_800_000L
    private val start = 1_760_000_000_000L

    /** A DIAG log [u16 length][u16 code][u64 DIAG time][payload] stamped [ms]. */
    private fun diagLog(ms: Long, code: Int = 0xB0C0): ByteArray {
        val payload = byteArrayOf(1, 2, 3, 4)
        val n = 12 + payload.size
        val ts = ((ms - gpsEpochMs) * 4 / 5) shl 16
        val out = ByteArray(n)
        out[0] = n.toByte(); out[1] = (n shr 8).toByte()
        out[2] = code.toByte(); out[3] = (code shr 8).toByte()
        for (b in 0 until 8) out[4 + b] = (ts ushr 8 * b).toByte()
        payload.copyInto(out, 12)
        return out
    }

    private fun ByteArrayOutputStream.varint(v: Long) {
        var x = v
        while (x >= 0x80) { write(((x and 0x7F) or 0x80).toInt()); x = x ushr 7 }
        write(x.toInt())
    }

    /** A .log: its head (a Qualcomm module), a start record, then a modem log at each of [secondsIn]. */
    private fun fieldLog(dir: Path, secondsIn: List<Long>): Path {
        val out = ByteArrayOutputStream()
        out.write(FieldLog.MAGIC)
        val head = "<root><module><type>ModuleQualcomm</type><index>1</index></module></root>".toByteArray()
        out.varint(head.size.toLong()); out.write(head)
        fun record(module: Int, us: Long, type: Int, data: ByteArray) {
            out.write(module); out.varint(0); out.varint(us); out.write(type); out.varint(0)
            out.varint(data.size.toLong()); out.write(data)
        }
        val startUs = start * 1000
        record(0, 0, 0x00, ByteArray(8) { (startUs ushr 8 * it).toByte() })
        for (s in secondsIn) record(1, s * 1_000_000, 0x10, diagLog(start + s * 1000))
        val file = dir.resolve("test.log")
        Files.write(file, out.toByteArray())
        return file
    }

    private fun packetsOf(file: Path): List<ByteArray> {
        val log = FieldLog.open(file)
        val all = ArrayList<ByteArray>()
        FieldLog.stream(file, QcPackets.Counter()).use { input ->
            val packets = log.Packets(input)
            while (true) all.add(packets.next() ?: break)
        }
        return all
    }

    private fun isEnd(p: ByteArray) = p.size == 1 && (p[0].toInt() and 0xFF) == 0xED

    private fun isHeard(p: ByteArray) = p.size == 9 && (p[0].toInt() and 0xFF) == 0xEE

    /** The recorder's time a [0xEE] gives, ms since 1970. */
    private fun heardMs(p: ByteArray): Long = (0 until 8).fold(0L) { v, b -> v or ((p[1 + b].toLong() and 0xFF) shl 8 * b) }

    @Test
    fun aRecorderPauseOverFiveMinutesEndsTheWindow() {
        val dir = Files.createTempDirectory("rawgaps")
        val packets = packetsOf(fieldLog(dir, listOf(0, 1, 1 + 360, 2 + 360))).filterNot(::isHeard)
        assertEquals(listOf(false, false, true, false, false), packets.map(::isEnd))
        assertEquals(0xB0C0, Detect.u16(packets[3], 6))
    }

    @Test
    fun aShorterPauseDoesNot() {
        val dir = Files.createTempDirectory("rawgaps")
        val packets = packetsOf(fieldLog(dir, listOf(0, 1, 1 + 240, 2 + 240))).filterNot(::isHeard)
        assertEquals(4, packets.size)
        assertEquals(0, packets.count(::isEnd))
    }

    @Test
    fun theRecorderTimeGoesBeforeTheLogsOnceASecondAndAfterTheWindowEnd() {
        val dir = Files.createTempDirectory("rawgaps")
        val packets = packetsOf(fieldLog(dir, listOf(0, 0, 1, 1 + 360)))
        assertEquals(listOf("heard", "log", "log", "heard", "log", "end", "heard", "log"), packets.map {
            when {
                isEnd(it) -> "end"
                isHeard(it) -> "heard"
                else -> "log"
            }
        })
        assertEquals(listOf(start, start + 1_000, start + 361_000), packets.filter(::isHeard).map(::heardMs))
    }

    /** [logs] as a .qmdl: HDLC frames, the CRC-16/X.25 low byte first, 7E and 7D escaped. */
    private fun qmdl(file: Path, logs: List<ByteArray>): Path {
        val out = ByteArrayOutputStream()
        for (log in logs) {
            val p = byteArrayOf(0x10, 0, log.size.toByte(), (log.size shr 8).toByte()) + log
            val crc = Detect.crc(p, 0, p.size)
            for (b in p + byteArrayOf(crc.toByte(), (crc shr 8).toByte())) {
                val x = b.toInt() and 0xFF
                if (x == 0x7E || x == 0x7D) { out.write(0x7D); out.write(x xor 0x20) } else out.write(x)
            }
            out.write(0x7E)
        }
        Files.write(file, out.toByteArray())
        return file
    }

    private fun chain(gapMs: Long, beside: List<ByteArray> = emptyList(), untimedFirst: Int = 0): List<ByteArray> {
        val dir = Files.createTempDirectory("rawgaps")
        val a = qmdl(dir.resolve("a.qmdl"), (0 until 5).map { diagLog(start + it * 1000L) })
        val b = qmdl(dir.resolve("b.qmdl"), List(untimedFirst) { diagLog(gpsEpochMs + 1_000) } +
            (0 until 5).map { diagLog(start + 4000 + gapMs + it * 1000L) })
        val files = mutableMapOf(Detect.Kind.QMDL to listOf(a, b))
        if (beside.isNotEmpty()) {
            val dlf = dir.resolve("c.dlf")
            Files.write(dlf, beside.fold(ByteArray(0)) { all, log -> all + log })
            files[Detect.Kind.DLF] = listOf(dlf)
        }
        val packets = QcPackets(files, null, null, QcPackets.Counter())
        val all = ArrayList<ByteArray>()
        while (true) all.add(packets.next()?.data() ?: break)
        return all
    }

    @Test
    fun aFileTenMinutesOnStartsAWindow() {
        val packets = chain(gapMs = 11 * 60_000L)
        assertEquals(11, packets.size)
        assertEquals((0 until 11).map { it == 5 }, packets.map(::isEnd))
    }

    @Test
    fun aFileTenMinutesOnWhileAnotherStreamGoesOnDoesNotEndTheWindow() {
        val other = (0 until 15).map { diagLog(start + 500 + it * 60_000L, code = 0xB0C1) }
        val packets = chain(gapMs = 11 * 60_000L, beside = other)
        assertEquals(25, packets.size)
        assertEquals(0, packets.count(::isEnd))
    }

    @Test
    fun aFileWithoutATimeIsNotHeldWhole() {
        val packets = chain(gapMs = 11 * 60_000L, untimedFirst = 5_000)
        assertEquals(5 + 5_000 + 1 + 5, packets.size)
        // Past the bound the untimed opening goes on as it comes; the session's [0xED] stays before its first timed log.
        assertEquals((0 until packets.size).map { it == 5 + 5_000 }, packets.map(::isEnd))
    }

    @Test
    fun aFileWithAShortUntimedOpeningHasItBehindTheWindowEnd() {
        val packets = chain(gapMs = 11 * 60_000L, untimedFirst = 100)
        assertEquals(5 + 1 + 100 + 5, packets.size)
        assertEquals((0 until packets.size).map { it == 5 }, packets.map(::isEnd))
    }

    @Test
    fun consecutiveFilesStayOneWindow() {
        val packets = chain(gapMs = 2_000L)
        assertEquals(10, packets.size)
        assertEquals(0, packets.count(::isEnd))
        assertArrayEquals(byteArrayOf(0x10, 0, 16, 0), packets[5].copyOf(4))
    }

    private val trackStart = 1_700_000_000_000L
    private val trackEnd = trackStart + 400_000L
    private val track = listOf(Places.Fix(trackStart, 0.0, 0.0), Places.Fix(trackEnd, 0.0, 0.0))

    @Test
    fun anUnsetClockEndsWithItsTrackWhenTheFileTimeIsElsewhere() {
        val twoYearsOn = 1_766_000_000_000L
        val a = Open.unsetAnchor(track, twoYearsOn, 826_000)
        assertEquals("track", a.from())
        assertEquals(trackEnd - 826_000, a.ms())
    }

    @Test
    fun anUnsetClockEndsAtTheFileTimeWithinItsTrack() {
        val saved = trackEnd + 5 * 60_000
        val a = Open.unsetAnchor(track, saved, 826_000)
        assertEquals("file time", a.from())
        assertEquals(saved - 826_000, a.ms())
    }

    @Test
    fun theLogSpanIsItsTrackElseAGivenStartAndTheFileTime() {
        assertArrayEquals(longArrayOf(trackStart, trackEnd), Open.logSpan(track, null, 1_766_000_000_000L))
        assertArrayEquals(longArrayOf(trackStart, 1_766_000_000_000L), Open.logSpan(emptyList(), trackStart, 1_766_000_000_000L))
        assertArrayEquals(longArrayOf(0, 0), Open.logSpan(emptyList(), null, 0))
    }

    @Test
    fun anUnsetClockWithoutPlacesEndsAtTheFileTime() {
        val a = Open.unsetAnchor(emptyList(), 1_766_000_000_000L, 1_000)
        assertEquals("file time", a.from())
        assertEquals(1_766_000_000_000L - 1_000, a.ms())
    }

    @Test
    fun anUptimeRestartKeepsBothStretchesBeforeTheFileEnd() {
        assumeFalse(Open.WINDOWS)
        val dir = Files.createTempDirectory("rawrestart")
        try {
            // Use the host reader for the actual STEP decision and final partial second.
            hostReader("efira-qdss", dir)
            val logs = listOf(100_000L, 5_000L).flatMap { base ->
                List(3_000) { diagLog(gpsEpochMs + base + it * 10) }
            }
            val input = qmdl(dir.resolve("restart.qmdl"), logs)
            Files.setLastModifiedTime(input, FileTime.fromMillis(trackEnd))
            val output = dir.resolve("restart.mlog")
            val lines = dir.resolve("lines")
            val args = arrayOf(input.toString(), output.toString(), "--tools", dir.toString(), "--keep", lines.toString())
            assertNull(Open.make(args, PrintStream(ByteArrayOutputStream())))
            val times = Files.readAllLines(lines.resolve("qualcomm.lines"))
                .filter { it.startsWith("S 1 ") }.map { it.split(' ', limit = 4)[2].toLong() }
            assertTrue(times.first() in trackEnd - 60_000..trackEnd - 58_000)
            assertEquals(trackEnd, times.last())
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    /** A log packet [10 00 len len][the log] stamped [ms] on the 1980 uptime clock. */
    private fun uptimeLog(ms: Long) = byteArrayOf(0x10, 0, 16, 0) + diagLog(gpsEpochMs + ms)

    @Test
    fun anUnsetClockSpanLeavesOutAStepAndALoneStrayLog() {
        val clock = Open.UnsetClock()
        for (s in 0..60) clock.see(uptimeLog(60_000L + s * 1000))
        clock.see(uptimeLog(60_000L + 5 * 3_600_000))
        for (s in 61..70) clock.see(uptimeLog(60_000L + s * 1000))
        for (s in 0..30) clock.see(uptimeLog(60_000L + 20 * 60_000 + s * 1000))
        assertEquals(70_000L + 30_000, clock.span)
    }
}
