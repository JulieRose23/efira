package efira.raw

import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.time.Instant
import java.util.zip.GZIPOutputStream
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Test

/** The host build of [name], a raw log's reader, in [dir]: from modemd/read, or where read.paths says its source lives. */
internal fun hostReader(name: String, dir: Path) {
    val modem = Path.of("../modemd")
    val source = if (Files.exists(modem.resolve("read/$name.c"))) "read/$name.c"
        else Files.readAllLines(modem.resolve("read.paths")).first { it.startsWith("$name.c ") }.substringAfter(' ')
    val build = ProcessBuilder("cc", "-w", "-D_GNU_SOURCE", "-I.", "-Itest/host", source, "-lm", "-lpthread",
        "-o", dir.resolve(name).toString()).directory(modem.toFile()).inheritIO().start()
    assertEquals(0, build.waitFor())
}

/**
 * Raw logs without a time of their own, opened with a track and without: a Shannon .sdmraw with no .idx and a MediaTek
 * .muxraw end where a Qualcomm log on 1980 uptime does (Open.guessedEnd). And a .dlf whose first records have no time,
 * as it is and gzipped. Files are built in a temporary folder.
 */
class RawUnclockedTest {
    private val trackStart = 1_700_000_000_000L
    private val trackEnd = trackStart + 400_000L
    private val twoYearsOn = trackEnd + 63_000_000_000L

    private fun ByteArrayOutputStream.u16(v: Int) { write(v); write(v shr 8) }

    private fun ByteArrayOutputStream.u32(v: Long) { for (b in 0 until 4) write((v shr 8 * b).toInt()) }

    /** Shannon DM frames of SIM 1, ten a second for a minute: a metric of a cell (0xF1 31) with nothing in it. */
    private fun sdmraw(): ByteArray {
        val out = ByteArrayOutputStream()
        for (i in 0..600) {
            val payload = ByteArray(64).also { it[0] = 31 }
            out.write(0x7F); out.u16(payload.size + 14); out.write(0); out.u16(payload.size + 11); out.u16(i)
            out.write(0xA1); out.write(1 shl 5 or 1); out.write(0xF1)
            out.u32(1_000_000L + i * 32_768L / 10)
            out.write(payload); out.write(0x7E)
        }
        return out.toByteArray()
    }

    /** MediaTek logger frames, ten a second for a minute, each one record of an LTE serving cell's levels. */
    private fun muxraw(): ByteArray {
        val hex = "113c0000180a017029460170b6249c6e8201c01003ef0000390700082b482303b5ffb5ffa4fff3f3f300c0ffc0ffafff0d0b0d000000000000000000"
        val record = ByteArray(hex.length / 2) { hex.substring(2 * it, 2 * it + 2).toInt(16).toByte() }
        val out = ByteArrayOutputStream()
        for (i in 0..600) {
            val ms = 5_000_000L + i * 100
            for (b in 0 until 4) record[12 + b] = (ms shr 8 * b).toByte()
            val magic = 0x10EFCAACL
            out.u32(magic); out.u32(record.size.toLong()); out.u32(0x10); out.u32(magic xor record.size.toLong() xor 0x10)
            out.write(record)
        }
        return out.toByteArray()
    }

    private fun gpx(file: Path): Path {
        val points = (0..40).joinToString("") { "<trkpt lat=\"1\" lon=\"1\"><time>${Instant.ofEpochMilli(trackStart + it * 10_000)}</time></trkpt>" }
        Files.write(file, "<gpx><trk><trkseg>$points</trkseg></trk></gpx>".toByteArray())
        return file
    }

    /** The first and last ms of a log [bytes] named [name], last written at [written], as opened, and what was told of it. */
    private fun opened(name: String, bytes: ByteArray, reader: String, written: Long, track: Boolean): Triple<Long, Long, JSONObject> {
        val dir = Files.createTempDirectory("rawunclocked")
        try {
            hostReader(reader, dir)
            val raw = Files.write(dir.resolve(name), bytes)
            Files.setLastModifiedTime(raw, FileTime.fromMillis(written))
            val said = ByteArrayOutputStream()
            val args = listOfNotNull(raw, if (track) gpx(dir.resolve("track.gpx")) else null, dir.resolve("out.mlog")).map(Path::toString) +
                listOf("--tools", dir.toString(), "--keep", dir.resolve("kept").toString())
            assertNull(Open.make(args.toTypedArray(), PrintStream(said)))
            val info = JSONObject(said.toString("UTF-8").lines().first { it.startsWith("I ") }.substring(2))
            val end = Files.list(dir.resolve("kept")).use { it.toList() }.single { it.toString().endsWith(".lines") }
                .let(Files::readAllLines).last { it.startsWith("E ") }.split(' ')
            val at = if (reader == "efira-sdmread") 5 else 6
            return Triple(end[at].toLong(), end[at + 1].toLong(), info)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    private fun endsWithItsTrack(name: String, bytes: ByteArray, reader: String) {
        assumeFalse(Open.WINDOWS)
        val (first, last, info) = opened(name, bytes, reader, twoYearsOn, track = true)
        assertEquals(trackEnd, last)
        assertEquals(trackEnd - 60_000, first)
        assertEquals("track", info.getString("timeFrom"))
        assertTrue(info.getBoolean("timeGuessed"))
        assertTrue(info.getInt("places") > 0)
    }

    private fun endsAtItsFileTimeWithoutOne(name: String, bytes: ByteArray, reader: String) {
        assumeFalse(Open.WINDOWS)
        val (first, last, info) = opened(name, bytes, reader, twoYearsOn, track = false)
        assertEquals(listOf(twoYearsOn - 60_000, twoYearsOn), listOf(first, last))
        assertEquals("file time", info.getString("timeFrom"))
        assertTrue(info.getBoolean("timeGuessed"))
    }

    @Test
    fun aShannonLogEndsWithItsTrack() = endsWithItsTrack("a.sdmraw", sdmraw(), "efira-sdmread")

    @Test
    fun aMediatekLogEndsWithItsTrack() = endsWithItsTrack("a.muxraw", muxraw(), "efira-muxread")

    @Test
    fun aShannonLogWithoutATrackEndsAtItsFileTime() = endsAtItsFileTimeWithoutOne("a.sdmraw", sdmraw(), "efira-sdmread")

    @Test
    fun aMediatekLogWithoutATrackEndsAtItsFileTime() = endsAtItsFileTimeWithoutOne("a.muxraw", muxraw(), "efira-muxread")

    @Test
    fun aFileTimeWithinTheTrackIsTheEnd() {
        val track = listOf(Places.Fix(trackStart, 1.0, 1.0), Places.Fix(trackEnd, 1.0, 1.0))
        assertEquals(Open.Anchor(trackEnd + 300_000, "file time"), Open.guessedEnd(track, trackEnd + 300_000))
        assertEquals(Open.Anchor(trackEnd, "track"), Open.guessedEnd(track, trackEnd + 601_000))
        assertEquals(Open.Anchor(trackEnd, "track"), Open.guessedEnd(track, trackStart - 601_000))
    }

    /** A DLF record [u16 length][u16 code][u64 DIAG time][payload] stamped [ms]; null: no time. */
    private fun record(code: Int, ms: Long?, payload: Int = 20): ByteArray {
        val out = ByteArrayOutputStream()
        out.u16(12 + payload); out.u16(code)
        val ts = if (ms == null) 0 else ((ms - Detect.GPS_EPOCH_MS) * 4 / 5) shl 16
        out.u32(ts and 0xFFFFFFFFL); out.u32(ts ushr 32)
        out.write(ByteArray(payload) { (it * 7).toByte() })
        return out.toByteArray()
    }

    /** What a recorder's own .dlf begins with (records of its own without a time), then the modem's logs, some without one. */
    private val opening = listOf(record(0x1FFD, null, 149), record(0x1FFC, null, 6_985), record(0x1FEE, null, 43), record(0x1FEA, null, 8))
    private val logs = (0 until 40).map { record(if (it % 3 == 0) 0xB18F else 0xB0C0, if (it % 3 == 0) null else trackStart + it * 100) }

    private fun joined(records: List<ByteArray>) = records.fold(ByteArray(0)) { all, r -> all + r }

    private fun gzipped(bytes: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        GZIPOutputStream(out).use { zip: OutputStream -> zip.write(bytes) }
        return out.toByteArray()
    }

    private fun kind(bytes: ByteArray, name: String) = Detect.of(bytes.copyOf(minOf(bytes.size, Detect.HEAD)), bytes.size.toLong(), name)

    @Test
    fun aDlfThatBeginsWithoutATimeIsOne() {
        assertEquals(Detect.Kind.DLF, kind(joined(opening + logs), "a.dlf"))
        assertEquals(Detect.Kind.DLF, kind(gzipped(joined(opening + logs)), "a.dlf.gz"))
    }

    @Test
    fun recordsWithoutAnyTimeAreNoDlf() {
        assertEquals(Detect.Kind.UNKNOWN, kind(joined(opening), "a.bin"))
        assertEquals(Detect.Kind.UNKNOWN, kind(joined(opening + logs.take(4) + record(0xB0C0, 0L.minus(1) + Detect.Y2015)), "a.bin"))
    }

    @Test
    fun otherGzipsStayGzip() {
        assertEquals(Detect.Kind.GZIP, kind(gzipped("nothing of a modem's".toByteArray()), "a.gz"))
        assertEquals(Detect.Kind.GZIP, kind(gzipped(sdmraw()), "a.sdmraw.gz"))
        // A tar whose first file is a Qualcomm log: an archive, not a log.
        val head = ByteArray(512).also { "logs/a.dlf".toByteArray().copyInto(it); "ustar".toByteArray().copyInto(it, 257) }
        assertEquals(Detect.Kind.GZIP, kind(gzipped(head + joined(logs)), "a.tar.gz"))
    }

    private fun packets(name: String, bytes: ByteArray): List<ByteArray> {
        val dir = Files.createTempDirectory("rawunclocked")
        try {
            val file = Files.write(dir.resolve(name), bytes)
            val from = QcPackets(mapOf(Detect.Kind.DLF to listOf(file)), null, null, QcPackets.Counter())
            return generateSequence { from.next()?.data() }.toList()
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun aGzippedLogReadsAsTheLog() {
        val bytes = joined(opening + logs)
        val plain = packets("a.dlf", bytes)
        assertEquals(opening.size + logs.size, plain.size)
        val packed = packets("a.dlf.gz", gzipped(bytes))
        assertEquals(plain.size, packed.size)
        plain.zip(packed).forEach { (a, b) -> assertArrayEquals(a, b) }
    }

    @Test
    fun aGzippedLogCutShortReadsUpToTheCut() {
        val random = java.util.Random(7)
        val many = (0 until 2_000).map { i -> record(0xB0C0, trackStart + i, 100).also { r -> for (k in 12 until r.size) r[k] = random.nextInt().toByte() } }
        val packed = gzipped(joined(many))
        val read = packets("a.dlf.gz", packed.copyOf(packed.size / 2))
        assertTrue("read ${read.size}", read.size in 900..1_100)
        read.forEachIndexed { i, p -> assertArrayEquals(many[i], p.copyOfRange(4, p.size)) }
    }
}
