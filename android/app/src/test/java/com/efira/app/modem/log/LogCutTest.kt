package com.efira.app.modem.log

import com.efira.app.modem.CellRole
import com.efira.app.modem.LatLon
import com.efira.app.modem.ModemJournal
import com.efira.app.modem.ModemProcessor
import com.efira.app.modem.NetworkMode
import com.efira.app.modem.RadioCell
import com.efira.app.modem.RadioSnapshot
import com.efira.app.modem.Rat
import com.efira.app.modem.Reading
import com.efira.app.modem.SimRadio
import com.efira.app.modem.SourceKind
import com.efira.app.modem.asn1.MessageDecoder
import com.efira.app.modem.qc.ShellLogs
import com.efira.app.modem.sec.SdmState
import com.efira.app.ui.modem.CutRequest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files

/** A part of a log as a log of its own: edges cut, the middle copied as it was, the start's state kept. Made-up data. */
class LogCutTest {
    private val decoder = MessageDecoder { File("src/main/assets", it).inputStream() }
    private val meta = LogMeta(START, "test", "Maker Model", 31, "Europe/Berlin")

    private fun temp(): File = Files.createTempDirectory("log-cut").toFile().apply { deleteOnExit() }

    private fun snapshot(at: Long, rsrp: Double) = RadioSnapshot(
        SourceKind.ANDROID, at,
        listOf(SimRadio(7, 0, "Telekom.de", NetworkMode.LTE, listOf(RadioCell(
            rat = Rat.LTE, role = CellRole.PRIMARY, mcc = "262", mnc = "01", tac = 1, cellId = 1, pci = 51, arfcn = 1300,
            band = 3, bandwidthKhz = 20_000, rsrp = rsrp, rsrq = -10.0, rssi = null, sinr = 10.0, cqi = 10, timingAdvance = 1,
        )))),
    )

    /**
     * Ten minutes of readings a second (chunks sealed every three minutes), the data SIM said once at the start, a fix
     * every half minute, raw DIAG every second, marks at 1:00, 4:30 (taken back at 5:00) and 5:30.
     */
    private fun tenMinutes(file: File, close: Boolean = true): ModemSession {
        val live = ModemSession.live(file, meta, ModemProcessor(decoder), SdmState())
        live.addSignals(listOf(ShellLogs.dataSim(1, START, 1, true)))
        for (second in 0 until 600) {
            val at = START + second * 1_000L
            val shot = snapshot(at, -80.0 - second % 30)
            live.addReading(CellsRecord(shot), Reading.Cells(shot))
            if (second % 30 == 0) live.addPlace(at + 10, LatLon(52.5 + second * 1e-5, 13.4))
            live.addDiag(DiagRecord(at + 20, DiagRecord.QUALCOMM, ByteArray(300) { (second + it).toByte() }))
            when (second) {
                60, 270, 330 -> assertTrue(live.mark(at))
                300 -> assertTrue(live.unmark(START + 270_000))
            }
        }
        if (close) live.close() else live.drain()
        return live
    }

    @Test
    fun aPartKeepsItsReadingsAndTheMiddleAsItWas() {
        val dir = temp()
        val file = File(dir, "drive.mlog")
        tenMinutes(file)
        val session = ModemSession.load(file, decoder)
        assertEquals(listOf(START + 60_000, START + 330_000), session.marks())
        val from = START + 150_000
        val to = START + 450_000
        val part = File(dir, "part.mlog")
        LogCut.write(file, part, from, to, session.lead(from, to), diag = true)

        val cut = ModemSession.load(part, decoder)
        assertEquals(301, cut.readingCount)
        assertEquals(from, cut.firstReadingAt)
        assertEquals(to, cut.lastReadingAt)
        assertEquals(from, LogFormat.open(part).meta.startedAt)
        // The mark taken back stays taken back; the one before the part is not in it.
        assertEquals(listOf(START + 330_000), cut.marks())
        assertTrue(cut.allEvents().none { it.title == ModemJournal.MARK && it.at == START + 270_000 })
        // From its first reading on: the data SIM said before the part, the fix of 2:00 (the next comes at 2:30).
        val first = cut.view(from)
        assertEquals(true, first.android[0]?.data)
        assertEquals(52.5 + 120 * 1e-5, first.place!!.lat, 1e-7)
        // Raw DIAG of the part only.
        val diag = LogFormat.open(part).diag.flatMap { LogFormat.records(part, it) }.map { it.at }
        assertEquals(300, diag.size)
        assertTrue(diag.all { it in from..to })

        // The chunk of 3:00–6:00 lies inside the part: its bytes are the original's.
        val middle = LogFormat.open(file).chunks.single { it.firstAt >= from && it.lastAt <= to }
        val copied = LogFormat.open(part).chunks.single { it.firstAt == middle.firstAt && it.lastAt == middle.lastAt }
        assertArrayEquals(bytesOf(file, middle), bytesOf(part, copied))
    }

    @Test
    fun withoutDiagTheRecordsAreTheSame() {
        val dir = temp()
        val file = File(dir, "drive.mlog")
        tenMinutes(file)
        val session = ModemSession.load(file, decoder)
        val with = File(dir, "with.mlog")
        val without = File(dir, "without.mlog")
        LogCut.write(file, with, START + 30_000, START + 500_000, session.lead(START + 30_000, START + 500_000), diag = true)
        LogCut.write(file, without, START + 30_000, START + 500_000, session.lead(START + 30_000, START + 500_000), diag = false)
        assertTrue(LogFormat.open(without).diag.isEmpty())
        fun records(of: File) = LogFormat.open(of).chunks.flatMap { LogFormat.records(of, it) }.map { it.javaClass.simpleName to it.at }
        assertEquals(records(with), records(without))
        assertTrue(without.length() < with.length())
        val size = LogCut.estimate(LogFormat.open(file), START + 30_000, START + 500_000)
        // Within a third of what it came to.
        assertEquals(with.length().toDouble(), (size.records + size.diag).toDouble(), with.length() * 0.3)
    }

    @Test
    fun aLogStillWrittenIsCutFromWhatIsSealed() {
        val dir = temp()
        val file = File(dir, "live.mlog")
        val live = tenMinutes(file, close = false)
        // Its last minute is only in memory and on the open end.
        live.checkpoint()
        val from = START + 500_000
        val to = START + 599_000
        val part = File(dir, "part.mlog")
        LogCut.write(file, part, from, to, live.lead(from, to), diag = false, openEnd = false)
        val cut = ModemSession.load(part, decoder)
        assertEquals(100, cut.readingCount)
        assertEquals(to, cut.lastReadingAt)
        live.close()
    }

    @Test
    fun anOpenEndIsPartOfThePart() {
        val dir = temp()
        val file = File(dir, "killed.mlog")
        // Never closed: the app was killed, its last minute on the open end.
        tenMinutes(file, close = false)
        val from = START + 560_000
        val part = File(dir, "part.mlog")
        LogCut.write(file, part, from, START + 600_000, emptyList(), diag = false)
        assertEquals(40, ModemSession.load(part, decoder).readingCount)
        assertTrue(LogFormat.open(part).chunks.none { it.codec == LogFormat.OPEN })
    }

    @Test
    fun aPartWithNothingInItIsNoLog() {
        val dir = temp()
        val file = File(dir, "drive.mlog")
        tenMinutes(file)
        val part = File(dir, "part.mlog")
        val failure = runCatching { LogCut.write(file, part, START + 900_000, START + 950_000, emptyList(), diag = true) }.exceptionOrNull()
        assertTrue(failure is LogStore.EmptyLog)
        assertFalse(part.exists())
    }

    @Test
    fun anIndoorWalkGoingOnKeepsItsPlanAndPins() {
        val dir = temp()
        val file = File(dir, "walk.mlog")
        val live = ModemSession.live(file, meta, ModemProcessor(decoder), SdmState())
        val plan = IndoorStep.Plan(77L, "Floor 1", 400, 300, ByteArray(5_000) { (it % 97).toByte() })
        live.addIndoor(START, plan)
        for (second in 0 until 120) {
            val at = START + 1_000 + second * 1_000L
            val shot = snapshot(at, -90.0)
            live.addReading(CellsRecord(shot), Reading.Cells(shot))
            when (second) {
                0 -> live.addIndoor(at, IndoorStep.Pin(77L, 10f, 10f))
                30 -> live.addIndoor(at, IndoorStep.Pin(77L, 100f, 10f))
                90 -> live.addIndoor(at, IndoorStep.Pin(77L, 100f, 200f))
            }
        }
        live.close()
        val session = ModemSession.load(file, decoder)
        val from = START + 61_000
        val to = START + 120_000
        val part = File(dir, "part.mlog")
        LogCut.write(file, part, from, to, session.lead(from, to), diag = false)
        val walk = IndoorWalk.of(ModemSession.load(part, decoder).indoorUpTo()).single()
        assertEquals(77L, walk.plan.id)
        assertEquals(listOf(10f, 100f, 100f), walk.pins.map { it.x })
        assertNotNull(walk.placeAt(from))
    }

    @Test
    fun fromTheFirstReadingToTheLastIsAllOfTheLog() {
        val dir = temp()
        val file = File(dir, "drive.mlog")
        val live = ModemSession.live(file, meta, ModemProcessor(decoder), SdmState())
        // What comes before the first reading and after the last one has no place on the timeline.
        live.addApp(START - 2_000, -1, "helper started")
        for (second in 0 until 30) snapshot(START + second * 1_000L, -90.0).let { live.addReading(CellsRecord(it), Reading.Cells(it)) }
        live.addApp(START + 31_000, -1, "recording ended")
        live.close()
        val session = ModemSession.load(file, decoder)
        fun times(request: CutRequest): List<Long> {
            val part = File(dir, "part.mlog")
            LogCut.write(file, part, request.range.first, request.range.last, emptyList(), diag = true)
            return LogFormat.open(part).chunks.flatMap { LogFormat.records(part, it) }.map { it.at }
        }
        val (first, last) = session.firstReadingAt!! to session.lastReadingAt!!
        assertEquals(32, times(CutRequest(session, file, live = false, first, last)).size)
        assertEquals(listOf(START + 30_000 - 1_000, START + 31_000), times(CutRequest(session, file, live = false, last, last)))
        assertEquals(listOf(START - 2_000, START, START + 1_000), times(CutRequest(session, file, live = false, first, first + 1_000)))
        // A log being recorded goes on after the part's end.
        assertEquals(31, times(CutRequest(session, file, live = true, first, last)).size)
    }

    @Test
    fun aLogIsCutWhileItIsWritten() {
        val dir = temp()
        val file = File(dir, "live.mlog")
        val live = tenMinutes(file, close = false)
        // Readings and raw DIAG go on coming: chunks are sealed and the open end is written anew all the time.
        val going = java.util.concurrent.atomic.AtomicBoolean(true)
        val recording = kotlin.concurrent.thread {
            var at = START + 600_000
            while (going.get()) {
                at += 1_000
                val shot = snapshot(at, -90.0)
                live.addReading(CellsRecord(shot), Reading.Cells(shot))
                live.addDiag(DiagRecord(at + 20, DiagRecord.QUALCOMM, ByteArray(50_000) { (at / 1_000 * it).toByte() }))
            }
        }
        try {
            repeat(20) { round ->
                assertEquals(null, live.checkpoint())
                val part = File(dir, "part-$round.mlog")
                val gaps = LogCut.write(file, part, START + 300_500, START + 599_500, emptyList(), diag = true, openEnd = false)
                assertTrue(gaps.replaceable)
                fun times(chunks: List<ChunkInfo>, kind: Class<*>) = chunks.flatMap { LogFormat.records(part, it) }.filter(kind::isInstance).map { it.at }
                val made = LogFormat.open(part)
                assertEquals((301..599).map { START + it * 1_000L }, times(made.chunks, CellsRecord::class.java))
                assertEquals((301..599).map { START + it * 1_000L + 20 }, times(made.diag, DiagRecord::class.java))
            }
        } finally {
            going.set(false)
            recording.join()
            live.close()
        }
    }

    @Test
    fun whatNeverReachedTheDiskIsToldOf() {
        val dir = temp()
        val live = tenMinutes(File(dir, "live.mlog"), close = false)
        assertEquals(null, live.checkpoint())
        // The disk fills up: from here on the records are in memory only.
        val writer = ModemSession::class.java.getDeclaredField("writer").apply { isAccessible = true }.get(live)
        (LogWriter::class.java.getDeclaredField("out").apply { isAccessible = true }.get(writer) as RandomAccessFile).close()
        for (second in 600 until 620) snapshot(START + second * 1_000L, -90.0).let { live.addReading(CellsRecord(it), Reading.Cells(it)) }
        assertEquals(START + 600_000, live.checkpoint())
        assertEquals(START + 600_000, live.checkpoint())
        live.close()
    }

    @Test
    fun aChunksHeaderTellsItsEarliestRecord() {
        val dir = temp()
        val file = File(dir, "live.mlog")
        val live = ModemSession.live(file, meta, ModemProcessor(decoder), SdmState())
        for (second in 10 until 20) snapshot(START + second * 1_000L, -90.0).let { live.addReading(CellsRecord(it), Reading.Cells(it)) }
        // A mark on a moment gone does not make the chunk an old one: it goes on being filled.
        assertTrue(live.mark(START + 1_000))
        for (second in 20 until 40) snapshot(START + second * 1_000L, -90.0).let { live.addReading(CellsRecord(it), Reading.Cells(it)) }
        live.drain()
        val open = LogFormat.open(file).chunks.single()
        assertEquals(listOf(START + 1_000, START + 39_000), listOf(open.firstAt, open.lastAt))
        live.close()
        val sealed = LogFormat.open(file).chunks.single()
        assertEquals(listOf(START + 1_000, START + 39_000), listOf(sealed.firstAt, sealed.lastAt))
    }

    private fun bytesOf(file: File, chunk: ChunkInfo): ByteArray = RandomAccessFile(file, "r").use { input ->
        input.seek(chunk.offset)
        ByteArray(chunk.packedLength).also(input::readFully)
    }

    private companion object {
        const val START = 1_700_000_000_000L
    }
}
