package com.efira.app.modem.log

import com.efira.app.modem.CellRole
import com.efira.app.modem.ModemProcessor
import com.efira.app.modem.NetworkMode
import com.efira.app.modem.RadioCell
import com.efira.app.modem.RadioSnapshot
import com.efira.app.modem.Rat
import com.efira.app.modem.Reading
import com.efira.app.modem.SimRadio
import com.efira.app.modem.SourceKind
import com.efira.app.modem.asn1.MessageDecoder
import com.efira.app.modem.sec.SdmState
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files
import kotlin.random.Random

/**
 * Raw DIAG in a modem log: separate chunks before the open end, skipped by page readers, left out of efira.app and
 * anonymous copies, exported as .qmdl, .sdmraw and .muxraw. Made-up data, except a Dimensity 8400's records (mtk/).
 */
class RawDiagLogTest {
    private val decoder = MessageDecoder { File("src/main/assets", it).inputStream() }
    private val meta = LogMeta(1_000_000, "test", "Maker Model", 31, "Europe/Kyiv")

    private fun temp(): File = Files.createTempDirectory("raw-diag").toFile().apply { deleteOnExit() }

    private fun snapshot(at: Long, rsrp: Double) = RadioSnapshot(
        SourceKind.ANDROID, at,
        listOf(SimRadio(7, 0, "Telekom.de", NetworkMode.LTE, listOf(RadioCell(
            rat = Rat.LTE, role = CellRole.PRIMARY, mcc = "262", mnc = "01", tac = 1, cellId = 1, pci = 51, arfcn = 1300,
            band = 3, bandwidthKhz = 20_000, rsrp = rsrp, rsrq = -10.0, rssi = null, sinr = 10.0, cqi = 10, timingAdvance = 1,
        )))),
    )

    /** An entry of the helper's stream (modemd/stream_ring.h): kind, SIM, ms, length, bytes. */
    private fun entry(kind: Int, sim: Int, at: Long, bytes: ByteArray): ByteArray {
        val head = ByteArray(14)
        head[0] = kind.toByte()
        head[1] = sim.toByte()
        for (i in 0 until 8) head[2 + i] = (at ushr (8 * i)).toByte()
        for (i in 0 until 4) head[10 + i] = (bytes.size ushr (8 * i)).toByte()
        return head + bytes
    }

    /** A Qualcomm log from its length field: [u16 length][u16 code][u64 time][payload]. */
    private fun log(code: Int, payload: ByteArray): ByteArray {
        val size = 12 + payload.size
        return byteArrayOf(size.toByte(), (size shr 8).toByte(), code.toByte(), (code shr 8).toByte(), 1, 2, 3, 4, 5, 6, 7, 8) + payload
    }

    /** A live log of [seconds] readings, with a raw-stream reply of [perReply] bytes every second. */
    private fun liveLog(file: File, seconds: Int, perReply: Int): Pair<ModemSession, ByteArray> {
        val random = Random(7)
        val live = ModemSession.live(file, meta, ModemProcessor(decoder), SdmState())
        val all = ByteArrayOutputStream()
        var at = 1_000_000L
        for (second in 0 until seconds) {
            at += 1_000
            val snapshot = snapshot(at, -90.0 - second % 7)
            live.addReading(CellsRecord(snapshot), Reading.Cells(snapshot))
            val reply = ByteArrayOutputStream()
            var made = 0
            while (made < perReply) {
                val payload = ByteArray(200 + random.nextInt(300)) { (random.nextInt(16) * 17).toByte() }
                val one = entry(0x10, 1 + second % 2, at, log(0xB193, payload))
                reply.write(one)
                made += one.size
            }
            all.write(reply.toByteArray())
            live.addDiag(DiagRecord(at + 1, DiagRecord.QUALCOMM, reply.toByteArray()))
        }
        return live to all.toByteArray()
    }

    private fun diagOf(file: File, opened: OpenedLog = LogFormat.open(file)): ByteArray {
        val out = ByteArrayOutputStream()
        for (chunk in opened.diag) for (record in LogFormat.records(file, chunk)) out.write((record as DiagRecord).entries)
        return out.toByteArray()
    }

    @Test
    fun diagChunksGoInBeforeTheOpenEndAndApartFromTheRecords() {
        val file = File(temp(), "raw.mlog")
        val (live, sent) = liveLog(file, seconds = 45, perReply = 120_000)
        live.drain()
        // While recording: readings so far on the open end, raw diagnostics in separate chunks.
        val writing = LogFormat.open(file)
        assertTrue(writing.diag.size >= 4)
        assertEquals(45, writing.chunks.sumOf { LogFormat.records(file, it).count { it is CellsRecord } })
        assertTrue(writing.chunks.flatMap { LogFormat.records(file, it) }.none { it is DiagRecord })
        // LZMA2, or DEFLATE while compression lags (this loop is faster than any modem); never stored.
        assertTrue(writing.diag.all { it.kind == LogFormat.DIAG && (it.codec == LogFormat.LZMA2 || it.codec == LogFormat.DEFLATE) })
        live.close()

        val opened = LogFormat.open(file)
        assertArrayEquals(sent, diagOf(file, opened))
        val loaded = ModemSession.load(file, decoder)
        assertEquals(45, loaded.readingCount)
        assertEquals(-90.0 - 44 % 7, (loaded.view(Long.MAX_VALUE - 1).reading as Reading.Cells).snapshot.sims.single().primary!!.rsrp!!, 0.01)
    }

    @Test
    fun aLogWithoutItsDiagIsTheRestByteForByte() {
        val file = File(temp(), "raw.mlog")
        val (live, _) = liveLog(file, seconds = 30, perReply = 80_000)
        live.close()
        val stripped = File(temp(), "stripped.mlog")
        RandomAccessFile(file, "r").use { input -> stripped.outputStream().use { LogFormat.withoutDiag(input.channel, it) } }
        val before = LogFormat.open(file)
        val after = LogFormat.open(stripped)
        assertTrue(after.diag.isEmpty())
        assertEquals(before.size - before.diag.sumOf { LogFormat.CHUNK_HEADER + it.packedLength.toLong() }, stripped.length())
        assertEquals(before.chunks.flatMap { LogFormat.records(file, it) }.map { it.at }, after.chunks.flatMap { LogFormat.records(stripped, it) }.map { it.at })
        assertEquals(30, ModemSession.load(stripped, decoder).readingCount)
    }

    @Test
    fun theAnonymousCopyGoesWithoutThem() {
        val file = File(temp(), "raw.mlog")
        val (live, _) = liveLog(file, seconds = 20, perReply = 60_000)
        live.close()
        val copy = File(temp(), "anonymous.mlog")
        AnonymousLog.make(file, copy, decoder)
        val opened = LogFormat.open(copy)
        assertTrue(opened.diag.isEmpty())
        assertTrue(opened.chunks.flatMap { LogFormat.records(copy, it) }.none { it is DiagRecord })
    }

    /** CRC-16/X.25, bit by bit (not the export's table). */
    private fun crc(bytes: ByteArray): Int {
        var c = 0xFFFF
        for (b in bytes) {
            c = c xor (b.toInt() and 0xFF)
            repeat(8) { c = if (c and 1 != 0) (c ushr 1) xor 0x8408 else c ushr 1 }
        }
        return c.inv() and 0xFFFF
    }

    /** The QMDL frames, unescaped, with CRC checked and stripped. */
    private fun frames(qmdl: ByteArray): List<ByteArray> {
        val out = ArrayList<ByteArray>()
        val frame = ByteArrayOutputStream()
        var escape = false
        for (b in qmdl) {
            val v = b.toInt() and 0xFF
            when {
                v == 0x7E -> {
                    val f = frame.toByteArray()
                    frame.reset()
                    val body = f.copyOf(f.size - 2)
                    assertEquals(crc(body), (f[f.size - 2].toInt() and 0xFF) or ((f[f.size - 1].toInt() and 0xFF) shl 8))
                    out += body
                }
                escape -> { frame.write(v xor 0x20); escape = false }
                v == 0x7D -> escape = true
                else -> frame.write(v)
            }
        }
        assertEquals(0, frame.size())
        return out
    }

    @Test
    fun aQualcommLogsDiagExportsAsAQmdl() {
        assertEquals(0x906E, crc("123456789".toByteArray()))
        val first = log(0xB0C0, byteArrayOf(0x7E, 0x7D, 0x01, 0x7E))
        val second = log(0xB821, ByteArray(300) { it.toByte() })
        val event = byteArrayOf(0x34, 0x02, 1, 2, 3, 4, 5, 6, 7, 8)
        val entries = entry(0x10, 2, 5, first) + entry(0x60, 1, 6, event) + entry(0x10, 0, 7, second)
        val file = File(temp(), "qc.mlog")
        val live = ModemSession.live(file, meta, ModemProcessor(decoder), SdmState())
        val snapshot = snapshot(1_001_000, -90.0)
        live.addReading(CellsRecord(snapshot), Reading.Cells(snapshot))
        live.addDiag(DiagRecord(1_001_001, DiagRecord.QUALCOMM, entries))
        live.close()

        val out = ByteArrayOutputStream()
        RandomAccessFile(file, "r").use { input ->
            assertEquals(DiagExport.QMDL, DiagExport.extension(input.channel))
            assertEquals(3L, DiagExport.write(input.channel, out))
        }
        val packets = frames(out.toByteArray())
        assertEquals(3, packets.size)
        // SIM 2's log inside the multi-SIM header, then 0x10, 0, its length and the log.
        assertArrayEquals(byteArrayOf(0x98.toByte(), 1, 0, 0, 2, 0, 0, 0, 0x10, 0, first.size.toByte(), 0) + first, packets[0])
        assertArrayEquals(byteArrayOf(0x98.toByte(), 1, 0, 0, 1, 0, 0, 0, 0x60, event.size.toByte(), 0) + event, packets[1])
        // No SIM given: no header.
        assertArrayEquals(byteArrayOf(0x10, 0, second.size.toByte(), (second.size shr 8).toByte()) + second, packets[2])
    }

    @Test
    fun aShannonLogsDiagIsItsFramesAsTheyCame() {
        val frameA = byteArrayOf(0x7F, 0x0F, 0, 0, 0x0C, 0, 0, 0, 0xA1.toByte(), 0x22, 0x10, 0, 0, 0, 0, 1, 0x7E)
        val frameB = byteArrayOf(0x7F, 0x0F, 0, 0, 0x0C, 0, 0, 0, 0xA1.toByte(), 0x41, 0x12, 0, 0, 0, 0, 2, 0x7E)
        val file = File(temp(), "sec.mlog")
        val live = ModemSession.live(file, meta, ModemProcessor(decoder), SdmState())
        val snapshot = snapshot(1_001_000, -90.0)
        live.addReading(CellsRecord(snapshot), Reading.Cells(snapshot))
        live.addDiag(DiagRecord(1_001_001, DiagRecord.SHANNON, entry(0x7F, 1, 5, frameA) + entry(0x7F, 2, 6, frameB)))
        live.close()
        val out = ByteArrayOutputStream()
        RandomAccessFile(file, "r").use { input ->
            assertEquals(DiagExport.SDMRAW, DiagExport.extension(input.channel))
            DiagExport.write(input.channel, out)
        }
        assertArrayEquals(frameA + frameB, out.toByteArray())
    }

    /** Whole records of a Dimensity 8400's modem log (resources mtk/, one truncated), as efira-mtkd keeps them. */
    private fun mtkRecords(name: String): List<ByteArray> =
        javaClass.getResourceAsStream("/mtk/$name")!!.bufferedReader().readLines()
            .filter { it.isNotBlank() && !it.startsWith("#") }
            .map { com.efira.app.modem.qc.hexToBytes(it.substringAfter(' ')) }
            .filter { r -> ((r[1].toInt() and 0xFF) or ((r[2].toInt() and 0xFF) shl 8) or ((r[3].toInt() and 0xFF) shl 16)) == r.size }

    private fun u32(b: ByteArray, at: Int): Int =
        (b[at].toInt() and 0xFF) or ((b[at + 1].toInt() and 0xFF) shl 8) or ((b[at + 2].toInt() and 0xFF) shl 16) or ((b[at + 3].toInt() and 0xFF) shl 24)

    private fun mtkLog(name: String, vararg replies: ByteArray): File {
        val file = File(temp(), name)
        val live = ModemSession.live(file, meta, ModemProcessor(decoder), SdmState())
        val snapshot = snapshot(1_001_000, -90.0)
        live.addReading(CellsRecord(snapshot), Reading.Cells(snapshot))
        replies.forEachIndexed { i, reply -> live.addDiag(DiagRecord(1_001_001L + i, DiagRecord.MEDIATEK, reply)) }
        live.close()
        return file
    }

    private fun export(file: File, expectedExt: String = DiagExport.MUXRAW): ByteArray {
        val out = ByteArrayOutputStream()
        RandomAccessFile(file, "r").use { input ->
            assertEquals(expectedExt, DiagExport.extension(input.channel))
            DiagExport.write(input.channel, out)
        }
        return out.toByteArray()
    }

    @Test
    fun aMediatekLogsRecordsGoBackIntoTheLoggersFrames() {
        val records = mtkRecords("dimensity8400_nr.txt") + mtkRecords("dimensity8400_lte.txt") + mtkRecords("dimensity8400_events.txt")
        assertEquals(70, records.size)
        val half = records.size / 2
        val file = mtkLog(
            "mtk.mlog",
            records.take(half).fold(ByteArray(0)) { all, r -> all + entry(0x70, 0, 5, r) },
            records.drop(half).fold(ByteArray(0)) { all, r -> all + entry(0x70, 0, 6, r) },
        )
        val out = export(file)
        // One data frame per helper reply, records in arrival order, as the logger port delivers them.
        val back = ArrayList<ByteArray>()
        var at = 0
        var frames = 0
        while (at < out.size) {
            assertEquals(0x10EFCAAC, u32(out, at))
            val length = u32(out, at + 4)
            assertEquals(0x10, u32(out, at + 8))
            assertEquals(0x10EFCAAC xor length xor 0x10, u32(out, at + 12))
            var r = at + 16
            while (r < at + 16 + length) {
                val size = (out[r + 1].toInt() and 0xFF) or ((out[r + 2].toInt() and 0xFF) shl 8) or ((out[r + 3].toInt() and 0xFF) shl 16)
                back += out.copyOfRange(r, r + size)
                r += size
            }
            assertEquals(at + 16 + length, r)
            at = r
            frames++
        }
        assertEquals(2, frames)
        assertEquals(records.size, back.size)
        records.indices.forEach { assertArrayEquals(records[it], back[it]) }
    }

    @Test
    fun aMediatekLogsBytesAndTrapsAsTheyCame() {
        val bytesA = ByteArray(300) { (it * 3).toByte() }
        val bytesB = ByteArray(50) { (it * 5).toByte() }
        val record = mtkRecords("dimensity8400_events.txt").first()
        val trap = byteArrayOf(3, 4, 0, 0, 0, 1, 2, 3, 4)
        val file = mtkLog("mtk-all.mlog", entry(0x71, 0, 5, bytesA) + entry(0x70, 0, 6, record) + entry(0x72, 0, 7, trap) + entry(0x71, 0, 8, bytesB))
        val out = export(file)
        val frame = ByteArray(16).also {
            for (i in 0 until 4) {
                it[i] = (0x10EFCAAC ushr (8 * i)).toByte()
                it[4 + i] = (record.size ushr (8 * i)).toByte()
                it[8 + i] = (0x10 ushr (8 * i)).toByte()
                it[12 + i] = ((0x10EFCAAC xor record.size xor 0x10) ushr (8 * i)).toByte()
            }
        } + record
        val mcp = byteArrayOf(0xAE.toByte(), 0xCD.toByte(), 0xE8.toByte(), 0xF4.toByte(), 0xAC.toByte(), 0xCA.toByte(), trap.size.toByte(), 0, 0, 0) + trap
        assertArrayEquals(bytesA + frame + mcp + bytesB, out)
    }

    @Test
    fun unisocRoundtripsAndExportsItsRawStream() {
        val smpFrame = byteArrayOf(0x7E, 0x7E, 0x7E, 0x7E, 0x0C, 0x00, 0x01, 0x9C.toByte(), 0x00, 0x00, 0x52, 0x63, 1, 2, 3, 4)
        val uFile = File(temp(), "unisoc.mlog")
        val uLive = ModemSession.live(uFile, meta, ModemProcessor(decoder), SdmState())
        val uSnap = snapshot(1_001_000L, -88.0).copy(source = SourceKind.UNISOC)
        uLive.addReading(CellsRecord(uSnap), Reading.Cells(uSnap))
        uLive.addDiag(DiagRecord(1_001_001L, DiagRecord.UNISOC, entry(0x74, 0, 1_001_001L, smpFrame)))
        uLive.close()

        val uLoaded = ModemSession.load(uFile, decoder)
        assertEquals(SourceKind.UNISOC, (uLoaded.view(Long.MAX_VALUE - 1).reading as Reading.Cells).snapshot.source)
        RandomAccessFile(uFile, "r").use { raf ->
            assertEquals(DiagExport.SMPRAW, DiagExport.extension(raf.channel))
        }
        assertArrayEquals(smpFrame, export(uFile, DiagExport.SMPRAW))
    }
}
