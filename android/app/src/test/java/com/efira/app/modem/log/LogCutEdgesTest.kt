package com.efira.app.modem.log

import com.efira.app.modem.Blocked
import com.efira.app.modem.CellRole
import com.efira.app.modem.NetworkMode
import com.efira.app.modem.RadioCell
import com.efira.app.modem.RadioSnapshot
import com.efira.app.modem.Rat
import com.efira.app.modem.SimRadio
import com.efira.app.modem.SourceKind
import com.efira.app.modem.asn1.MessageDecoder
import com.efira.app.modem.qc.L3
import com.efira.app.modem.qc.QcLogRaw
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.tukaani.xz.LZMA2InputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files

/**
 * What a part of a log holds where its edges meet records out of order, damage, a later version's records, marks and
 * messages in pieces. The logs are made chunk by chunk. Made-up data.
 */
class LogCutEdgesTest {
    private val decoder = MessageDecoder { File("src/main/assets", it).inputStream() }
    private val dir: File = Files.createTempDirectory("log-cut-edges").toFile().apply { deleteOnExit() }
    private var number = 0L

    // ── Logs ──────────────────────────────────────────────────────────────

    private fun cells(at: Long) = CellsRecord(RadioSnapshot(
        SourceKind.ANDROID, at,
        listOf(SimRadio(7, 0, "Telekom.de", NetworkMode.LTE, listOf(RadioCell(
            rat = Rat.LTE, role = CellRole.PRIMARY, mcc = "262", mnc = "01", tac = 1, cellId = 1, pci = 51, arfcn = 1300,
            band = 3, bandwidthKhz = 20_000, rsrp = -80.0 - at / 1000 % 30, rsrq = -10.0, rssi = null, sinr = 10.0, cqi = 10, timingAdvance = 1,
        )))),
    ))

    private fun bytes(hex: String) = ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    /** LTE RRC (0xB0C0), header version 27, PCI 51 on EARFCN 1500: an UL-DCCH message. */
    private fun rrc(at: Long, hex: String = "0800${"%02x".format(at / 1000 % 256)}"): SignalRecord {
        val message = bytes(hex)
        val header = intArrayOf(0x1B, 0x10, 0x10, 0x0F, 0x90, 0x01, 51, 0, 0xDC, 0x05, 0, 0, 0x04, 0x19, 11, 0, 0, 0, 0, message.size, 0)
        return SignalRecord(QcLogRaw(++number, at, 1, L3.LTE_RRC, ByteArray(header.size) { header[it].toByte() } + message))
    }

    /** The same, header version 30: segment [index] of a message, [last] or not. */
    private fun segment(at: Long, index: Int, last: Boolean, hex: String): SignalRecord {
        val message = bytes(hex)
        val header = intArrayOf(30, 0, 0, 0, 0, 0, 51, 0, 0xDC, 0x05, 0, 0, 0, 0, 11, 0, 0, 0, 0, message.size, 0, 0, 0, index shl 2 or (if (last) 3 else 1))
        return SignalRecord(QcLogRaw(++number, at, 1, L3.LTE_RRC, ByteArray(header.size) { header[it].toByte() } + message))
    }

    /** A second of a log: its reading, a fix, two messages. */
    private fun second(at: Long): List<LogRecord> = listOf(cells(at), PlaceRecord(at + 10, 52.5 + at % 1_000_000 * 1e-8, 13.4), rrc(at + 300), rrc(at + 500))

    private fun seconds(range: IntRange): List<LogRecord> = range.flatMap { second(START + it * 1_000L) }

    private fun diag(at: Long) = DiagRecord(at, DiagRecord.QUALCOMM, ByteArray(80) { (at / 100 * 31 + it * 7).toByte() })

    private fun raw(records: List<LogRecord>): ByteArray = ChunkBuilder().apply { records.forEach(::put) }.openBytes()

    /** A chunk as older versions wrote it: its first time is the first record's. */
    private fun chunk(records: List<LogRecord>, kind: Int = LogFormat.RECORDS, raw: ByteArray = raw(records), more: Int = 0): ByteArray {
        val packed = LogFormat.pack(raw, raw.size, records.size + more, records.first().at, records.maxOf { it.at }, kind = kind)
        return LogFormat.chunkHeader(packed) + packed.packed
    }

    private fun damaged(bytes: ByteArray): ByteArray = bytes.copyOf().also {
        val middle = LogFormat.CHUNK_HEADER + (it.size - LogFormat.CHUNK_HEADER) / 2
        it[middle] = (it[middle].toInt() xor 0x55).toByte()
    }

    private fun log(vararg chunks: ByteArray, head: ByteArray = LogFormat.header(LogMeta(START, "test", "Maker Model", 31, "Europe/Berlin"))): File =
        File.createTempFile("log", ".mlog", dir).apply { writeBytes(chunks.fold(head) { all, next -> all + next }) }

    // ── What a log holds, read without the trimming's own code ────────────

    private fun said(record: LogRecord): String = "${record.at} " + when (record) {
        is CellsRecord -> record.snapshot.toString()
        is SignalRecord -> "signal ${record.raw.number} ${record.raw.code} ${record.raw.payload.joinToString("") { "%02x".format(it) }}"
        is PlaceRecord -> "place ${record.lat} ${record.lon}"
        is DiagRecord -> "diag ${record.entries.joinToString("") { "%02x".format(it) }}"
        is AppRecord -> "app ${record.text}"
        is UnmarkRecord -> "unmark ${record.mark}"
        is StoppedRecord -> "stopped ${record.reason}"
        else -> record.javaClass.simpleName
    }

    private fun records(file: File): List<LogRecord> = LogFormat.open(file).let { opened -> opened.chunks.flatMap { LogFormat.records(file, it) } }
    private fun diags(file: File): List<LogRecord> = LogFormat.open(file).let { opened -> opened.diag.flatMap { LogFormat.records(file, it) } }

    private fun assertHoldsItsRange(file: File, part: File, from: Long, to: Long) {
        assertEquals(records(file).filter { it.at in from..to }.map(::said).sorted(), records(part).map(::said).sorted())
        assertEquals(diags(file).filter { it.at in from..to }.map(::said).sorted(), diags(part).map(::said).sorted())
    }

    /** Records as stored: kind, time, body; with kinds this version doesn't know. */
    private fun stored(file: File): List<String> = LogFormat.open(file).chunks.flatMap { chunk ->
        val packed = RandomAccessFile(file, "r").use { input -> input.seek(chunk.offset); ByteArray(chunk.packedLength).also(input::readFully) }
        val source = ByteSource(LZMA2InputStream(packed.inputStream(), chunk.dictionary).readBytes())
        var at = 0L
        val out = ArrayList<String>()
        while (source.remaining > 0) {
            val kind = source.byte()
            at += source.zigzag()
            out += "$kind $at " + source.bytes(source.varintInt()).joinToString("") { "%02x".format(it) }
        }
        out
    }

    private fun cut(file: File, from: Long, to: Long, diag: Boolean = true, progress: (Float) -> Unit = {}): Pair<File, LogCut.Gaps> {
        val part = File.createTempFile("part", ".mlog", dir)
        return part to LogCut.write(file, part, from, to, emptyList(), diag, progress = progress)
    }

    // ── Records out of order ──────────────────────────────────────────────

    @Test
    fun recordsStampedBeforeTheirChunksFirstGoByTheirOwnTime() {
        // The second chunk begins with a reading; the messages after it were stamped up to 700 ms before.
        val minute = START + 60_000
        val file = log(
            chunk(seconds(0..58)),
            chunk(listOf(diag(START + 200), diag(START + 59_800)), LogFormat.DIAG),
            chunk(listOf(cells(minute), rrc(minute - 700), rrc(minute - 650)) + seconds(61..119)),
            chunk(listOf(diag(minute + 100), diag(minute - 100), diag(minute + 5_000)), LogFormat.DIAG),
        )
        val (before, gapsBefore) = cut(file, START, minute - 1)
        val (after, gapsAfter) = cut(file, minute, START + 120_000)
        assertHoldsItsRange(file, before, START, minute - 1)
        assertHoldsItsRange(file, after, minute, START + 120_000)
        // The two parts together hold every record once.
        assertEquals(records(file).map(::said).sorted(), (records(before) + records(after)).map(::said).sorted())
        assertEquals(diags(file).map(::said).sorted(), (diags(before) + diags(after)).map(::said).sorted())
        assertTrue(gapsBefore.replaceable && gapsAfter.replaceable)
    }

    @Test
    fun rawDiagGoesOnToTheLogsEnd() {
        val records = seconds(0..119)
        val file = log(chunk(records), chunk((0..130).map { diag(START - 500 + it * 1_000L) }, LogFormat.DIAG))
        val last = records.maxOf { it.at }
        // The log's last reply is 10 s past its last record.
        val (end, _) = cut(file, START + 60_000, last)
        assertEquals(diags(file).filter { it.at >= START + 60_000 }.map(::said), diags(end).map(::said))
        // The same at its beginning.
        val (start, _) = cut(file, START, START + 30_000)
        assertEquals(diags(file).filter { it.at <= START + 30_000 }.map(::said), diags(start).map(::said))
        // Not past an end that is the part's own.
        val (middle, _) = cut(file, START + 10_000, START + 20_000)
        assertHoldsItsRange(file, middle, START + 10_000, START + 20_000)
    }

    // ── Damage ────────────────────────────────────────────────────────────

    @Test
    fun aDamagedChunkIsToldOf() {
        val file = log(chunk(seconds(0..59)), damaged(chunk(seconds(60..119))), chunk(seconds(120..179)))
        // The part's edge goes through it: what it held of the part is gone.
        val (_, through) = cut(file, START, START + 90_000)
        assertEquals(listOf(1, 0), listOf(through.lost, through.damaged))
        assertFalse(through.whole || through.replaceable)
        // Whole in the part: it goes along as it is, for whatever may read it one day.
        val (all, around) = cut(file, START, START + 180_000)
        assertEquals(listOf(0, 1), listOf(around.lost, around.damaged))
        assertFalse(around.whole || around.replaceable)
        assertEquals(3, LogFormat.open(all).chunks.size)
        assertEquals(records(chunksOnly(file, 0, 2)).map(::said), records(chunksOnly(all, 0, 2)).map(::said))
        // Out of the part: the part is whole, but the log is not one to delete.
        val (_, apart) = cut(file, START, START + 50_000)
        assertTrue(apart.whole)
        assertFalse(apart.replaceable)
    }

    /** [file] with only its record chunks numbered [numbers]. */
    private fun chunksOnly(file: File, vararg numbers: Int): File {
        val all = file.readBytes()
        val chunks = LogFormat.open(file).chunks
        return log(*numbers.map { n -> chunks[n].let { all.copyOfRange(it.offset.toInt() - LogFormat.CHUNK_HEADER, it.offset.toInt() + it.packedLength) } }.toTypedArray())
    }

    @Test
    fun whatFollowsADamagedHeaderIsToldOf() {
        val third = chunk(seconds(120..179))
        third[1] = 0
        val fourth = chunk(seconds(180..239))
        val file = log(chunk(seconds(0..59)), chunk(seconds(60..119)), third, fourth)
        val (part, gaps) = cut(file, START, START + 240_000)
        assertEquals((third.size + fourth.size).toLong(), gaps.unread)
        assertFalse(gaps.whole || gaps.replaceable)
        assertEquals(480, records(part).size)
    }

    @Test
    fun aLogCutShortInAChunkIsToldOf() {
        val second = chunk(seconds(60..119))
        val (_, gaps) = cut(log(chunk(seconds(0..59)), second.copyOf(second.size - 100)), START, START + 120_000)
        assertEquals(second.size - 100L, gaps.unread)
    }

    @Test
    fun anOpenEndKeepsItsWholeRecords() {
        // The app was killed while it wrote the last one: nothing that was ever there is missing.
        val raw = raw(seconds(60..80) + AppRecord(START + 81_000, -1, "A line the phone had no time to finish"))
        val file = log(chunk(seconds(0..59)), LogFormat.openHeader() + raw.copyOf(raw.size - 10))
        val (part, gaps) = cut(file, START + 30_000, START + 90_000)
        assertHoldsItsRange(file, part, START + 30_000, START + 90_000)
        assertTrue(gaps.replaceable)
        assertTrue(LogFormat.open(part).chunks.none { it.codec == LogFormat.OPEN })
    }

    @Test
    fun anOpenEndThatStopsMakingSenseIsToldOf() {
        // No checksum there. A hole of zeros, then a place whose body is not one, then megabytes nothing is made of.
        val good = raw(seconds(60..80))
        val file = log(chunk(seconds(0..59)), LogFormat.openHeader() + good + byteArrayOf(5, 0, 1, -1) + ByteArray(100_000) { -1 })
        val (part, gaps) = cut(file, START, START + 90_000)
        assertEquals(100_004L, gaps.unread)
        assertFalse(gaps.whole || gaps.replaceable)
        assertEquals(81 * 4, records(part).size)
    }

    // ── A later version's records ─────────────────────────────────────────

    /** A record this version doesn't know, at the time of the one before it. */
    private val later = byteArrayOf(99, 0, 3, 1, 2, 3)

    @Test
    fun aLaterVersionsRecordStaysAsItIs() {
        val file = log(chunk(seconds(0..59), raw = raw(seconds(0..29)) + later + rest(0..29, 30..59), more = 1))
        assertEquals(241, stored(file).size)
        // The part ends in the chunk: its records before the cut are the log's, byte for byte.
        val (part, gaps) = cut(file, START, START + 45_000)
        assertEquals(stored(file).filter { it.split(' ')[1].toLong() <= START + 45_000 }, stored(part))
        assertTrue(stored(part).any { it.startsWith("99 ${START + 29_500} 010203") })
        assertTrue(gaps.replaceable)
        // Cut before it, it may be stored as a step from what is gone: left out, and told.
        val (_, after) = cut(file, START + 10_000, START + 59_900)
        assertEquals(1, after.lost)
        assertFalse(after.whole || after.replaceable)
    }

    /** The bytes of seconds [then] as they go on after those of [first]. */
    private fun rest(first: IntRange, then: IntRange): ByteArray {
        val started = number
        number = 0
        val builder = ChunkBuilder()
        seconds(first).forEach(builder::put)
        val from = builder.rawSize
        seconds(then).forEach(builder::put)
        val all = builder.openBytes()
        number = maxOf(started, number)
        return all.copyOfRange(from, all.size)
    }

    @Test
    fun valuesOfALaterVersionStayAsTheyAre() {
        // A reason, a source of readings and an addition to a message that this version reads otherwise or not at all.
        val builder = ChunkBuilder()
        val all = ArrayList<LogRecord>()
        var raw = ByteArray(0)
        fun add(record: LogRecord, change: (ByteArray) -> ByteArray = { it }) {
            all += record
            raw += change(builder.add(record))
        }
        seconds(0..9).forEach { add(it) }
        add(StoppedRecord(START + 9_600, Blocked.NO_SIM)) { bytes -> bytes.also { it[bodyOf(it)] = 77 } }
        add(cells(START + 10_000)) { bytes -> bytes.also { it[bodyOf(it)] = 9 } }
        add(AppRecord(START + 10_100, -1, "line")) { bytes -> bytes.also { it[bodyOf(it) - 1]++ } + byteArrayOf(5) }
        seconds(11..19).forEach { add(it) }
        val file = log(chunk(all, raw = raw))
        for ((from, to) in listOf(START to START + 15_000, START + 5_000 to START + 19_900)) {
            val (part, gaps) = cut(file, from, to)
            val want = stored(file).filter { it.split(' ')[1].toLong() in from..to }
            val has = stored(part)
            assertEquals(want.size, has.size)
            // Kinds stored whole: the same bytes. (Messages and places are steps from the one before.)
            fun whole(all: List<String>) = all.filter { it.substringBefore(' ') in setOf("2", "3", "8") }
            assertEquals(whole(want), whole(has))
            assertEquals(records(file).filter { it.at in from..to }.map(::said), records(part).map(::said))
            assertTrue(gaps.replaceable)
        }
    }

    private fun bodyOf(record: ByteArray): Int = ByteSource(record).run { byte(); zigzag(); varintInt(); at }

    @Test
    fun whatALaterVersionSaysOfTheLogStays() {
        val about = JSONObject().put("format", 1).put("startedAt", START).put("app", "9.0").put("device", "Maker Model").put("android", 40)
            .put("zone", "Europe/Berlin").put("later", "kept").toString().toByteArray()
        val head = LogFormat.header(LogMeta(START, "", "", 0, "")).copyOf(8) + ByteSink().apply { u32(about.size) }.toByteArray() + about
        val (part, _) = cut(log(chunk(seconds(0..59)), head = head), START + 10_000, START + 20_000)
        val source = ByteSource(part.readBytes(), 8)
        val json = JSONObject(String(source.bytes(source.u32())))
        assertEquals("kept", json.getString("later"))
        assertEquals(START + 10_000, json.getLong("startedAt"))
    }

    // ── Marks ─────────────────────────────────────────────────────────────

    @Test
    fun aMarkPutOnAnEarlierMomentIsInThatMomentsPart() {
        val mark = START + 20_500
        val file = log(chunk(seconds(0..59)), chunk(seconds(60..119)), chunk(seconds(120..179) + AppRecord(mark, -1, "Mark")))
        val (part, gaps) = cut(file, START + 10_000, START + 30_000)
        assertHoldsItsRange(file, part, START + 10_000, START + 30_000)
        assertEquals(listOf(mark), ModemSession.load(part, decoder).marks())
        assertTrue(gaps.replaceable)
        // And not in the part of the time it was put.
        assertEquals(emptyList<Long>(), ModemSession.load(cut(file, START + 130_000, START + 180_000).first, decoder).marks())
    }

    @Test
    fun aMarkTakenBackLaterStaysTakenBack() {
        val first = START + 20_500
        val second = START + 25_500
        val file = log(
            chunk(seconds(0..20) + AppRecord(first, -1, "Mark") + seconds(21..25) + AppRecord(second, -1, "Mark: door") + seconds(26..59)),
            // The second one is taken back, then put on again.
            chunk(seconds(60..119) + listOf(UnmarkRecord(START + 119_600, first), UnmarkRecord(START + 119_700, second), AppRecord(second, -1, "Mark"))),
        )
        assertEquals(listOf(second), ModemSession.load(file, decoder).marks())
        val (part, gaps) = cut(file, START + 10_000, START + 30_000)
        val session = ModemSession.load(part, decoder)
        assertEquals(listOf(second), session.marks())
        assertTrue(session.allEvents().none { it.title == "Mark" && it.at == first })
        assertTrue(session.lastAt <= START + 30_000)
        assertTrue(gaps.replaceable)
    }

    // ── A message in pieces ───────────────────────────────────────────────

    @Test
    fun aMessageBegunBeforeThePartIsInIt() {
        val edge = START + 60_000
        val pieces = listOf(segment(edge - 400, 0, false, "38010203"), segment(edge - 100, 1, false, "04050607"), segment(edge + 600, 2, true, "08090a0b"))
        val before = seconds(0..58)
        val after = seconds(61..119)
        val files = listOf(
            // In one chunk; with the part beginning at a chunk; the pieces in three chunks.
            log(chunk(before + pieces + after)),
            log(chunk(before + pieces.take(2)), chunk(pieces.drop(2) + after)),
            log(chunk(before + pieces[0]), chunk(listOf(pieces[1])), chunk(listOf(pieces[2]) + after)),
        )
        for (file in files) {
            val (part, gaps) = cut(file, edge, START + 120_000)
            fun messages(of: File) = ModemSession.load(of, decoder).messagesUpTo(0).filter { it.at >= edge }.map { "${it.at} ${it.name} ${it.pdu.joinToString("") { b -> "%02x".format(b) }}" }
            assertEquals(messages(file), messages(part))
            assertTrue(messages(part).first().endsWith("3801020304050607" + "08090a0b"))
            // Nothing else came from before the part.
            assertEquals(pieces.take(2).map(::said), records(part).filter { it.at < edge }.map(::said))
            assertTrue(gaps.replaceable)
        }
        // A part that ends before the message does has no need of it.
        val (short, _) = cut(files[1], START, edge - 1)
        assertHoldsItsRange(files[1], short, START, edge - 1)
    }

    // ── Read back ─────────────────────────────────────────────────────────

    @Test
    fun aPartThatIsNotTheLogsOwnIsNoPart() {
        val file = log(chunk(seconds(0..59)), chunk(seconds(60..119)), chunk(seconds(120..179)))
        RandomAccessFile(file, "r").use { source ->
            val part = LogPart(source.channel, LogFormat.open(source.channel), START + 30_000, START + 150_000)
            val made = File(dir, "made.mlog")
            made.outputStream().use { part.write(it, emptyList(), diag = true) {} }
            fun right(of: File) = RandomAccessFile(of, "r").use { input -> runCatching { part.check(input.channel) { _, _ -> } }.isSuccess }
            assertTrue(right(made))
            // Without its middle, with it twice, with another chunk, with one not cut, with one damaged.
            assertFalse(right(chunksOnly(made, 0, 2)))
            assertFalse(right(chunksOnly(made, 0, 1, 1, 2)))
            assertFalse(right(log(made.readBytes(), chunk(listOf(AppRecord(START + 40_000, -1, "line"))), head = ByteArray(0))))
            assertFalse(right(log(chunk(seconds(0..59)), made.readBytes().copyOfRange(LogFormat.open(made).chunks[1].offset.toInt() - LogFormat.CHUNK_HEADER, made.length().toInt()))))
            assertFalse(right(log(damaged(made.readBytes()), head = ByteArray(0))))
            assertTrue(right(chunksOnly(made, 0, 1, 2)))
        }
    }

    // ── Stopped halfway ───────────────────────────────────────────────────

    @Test
    fun calledOffAtAnyMomentItLeavesNothing() {
        val file = log(chunk(seconds(0..59)), chunk(listOf(diag(START + 100)), LogFormat.DIAG), chunk(seconds(60..119)), chunk(seconds(120..179)))
        val before = file.readBytes()
        var steps = 0
        cut(file, START + 30_000, START + 150_000) { steps++ }
        assertTrue(steps > 3)
        for (last in 1..steps) {
            val part = File(dir, "stopped.mlog")
            var left = last
            val failure = runCatching { LogCut.write(file, part, START + 30_000, START + 150_000, emptyList(), diag = true) { if (--left == 0) throw IllegalStateException("stop") } }.exceptionOrNull()
            assertEquals("stop", failure?.message)
            assertFalse(part.exists())
        }
        assertArrayEquals(before, file.readBytes())
    }

    private companion object {
        const val START = 1_700_000_000_000L
    }
}
