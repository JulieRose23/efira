package com.efira.app.modem.log

import com.efira.app.modem.Blocked
import com.efira.app.modem.CellRole
import com.efira.app.modem.LatLon
import com.efira.app.modem.ModemProcessor
import com.efira.app.modem.NetworkMode
import com.efira.app.modem.RadioCell
import com.efira.app.modem.RadioSnapshot
import com.efira.app.modem.Rat
import com.efira.app.modem.Reading
import com.efira.app.modem.SimRadio
import com.efira.app.modem.SourceKind
import com.efira.app.modem.asn1.MessageDecoder
import com.efira.app.modem.qc.L3
import com.efira.app.modem.qc.QcLogRaw
import com.efira.app.modem.qc.QcRaw
import com.efira.app.modem.qc.QcSimRaw
import com.efira.app.modem.sec.SdmDecode
import com.efira.app.modem.sec.SdmItem
import com.efira.app.modem.sec.SdmRaw
import com.efira.app.modem.sec.SdmSimRaw
import com.efira.app.modem.sec.SdmState
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.Files

/** The modem log: records written and read back, chunks packed and split, the timeline as recorded. Made-up data. */
class ModemLogTest {
    /** What the Shannon decoder keeps between readings and packets: each test its own. */
    private val sdm = SdmState()

    private val decoder = MessageDecoder { File("src/main/assets", it).inputStream() }
    private val meta = LogMeta(1_000_000, "test", "Maker Model", 31, "Europe/Kyiv")

    private fun cell(pci: Int, rsrp: Double?, role: CellRole = CellRole.PRIMARY) = RadioCell(
        rat = Rat.LTE, role = role, mcc = "255", mnc = "03", tac = 26768, cellId = 113931L * 256 + 32, pci = pci, arfcn = 1500,
        band = 3, bandwidthKhz = 20_000, rsrp = rsrp, rsrq = -10.5, rssi = null, sinr = 12.3, cqi = 11, timingAdvance = 7,
    )

    private fun snapshot(at: Long, pci: Int, rsrp: Double = -95.0) = RadioSnapshot(
        SourceKind.ANDROID, at,
        listOf(SimRadio(7, 0, "Vodafone", NetworkMode.LTE, listOf(cell(pci, rsrp), cell(360, -104.2, CellRole.NEIGHBOUR).copy(cellId = null, mcc = null, mnc = null)))),
    )

    /** LTE RRC OTA, header version 27: PCI 51 on EARFCN 1500, channel number [pdu], then the message. */
    private fun rrc(number: Long, at: Long, pdu: Int, hex: String): QcLogRaw {
        val message = ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        val header = intArrayOf(0x1B, 0x10, 0x10, 0x0F, 0x90, 0x01, 51, 0, 0xDC, 0x05, 0, 0, 0x04, 0x19, pdu, 0, 0, 0, 0, message.size, 0)
        return QcLogRaw(number, at, 1, L3.LTE_RRC, ByteArray(header.size) { header[it].toByte() } + message)
    }

    private fun temp(): File = Files.createTempDirectory("modem-log").toFile().apply { deleteOnExit() }

    @Test
    fun everyKindOfRecordComesBackAsItWent() {
        val frame = ByteArray(40) { it.toByte() }
        val changed = frame.copyOf().also { it[10] = 99 }
        val longer = ByteArray(44) { (it * 3).toByte() }
        val records = listOf(
            RoundRecord(QcRaw(5_000, listOf(QcSimRaw(0, 1, "Telekom.de", true, linkedMapOf("004d" to frame, "0043" to longer), """{"ok":true}"""), QcSimRaw(1, 2, "", false, emptyMap(), null)))),
            // The same reply a second later with one byte changed (stored as a delta), and one of another length.
            RoundRecord(QcRaw(6_000, listOf(QcSimRaw(0, 1, "Telekom.de", true, linkedMapOf("004d" to changed, "0043" to frame), null)))),
            CellsRecord(snapshot(6_500, 51)),
            StoppedRecord(6_600, Blocked.LOCATION_OFF),
            SignalRecord(rrc(300, 6_550, 10, "511223344556")),
            SignalRecord(rrc(301, 6_560, 11, "2200040e90")),
            PlaceRecord(6_700, 50.4501234, 30.5234567),
            PlaceRecord(6_800, 50.4502, 30.5233),
            NoteRecord(6_900, 1, "Cell lock 1500/51"),
            AppRecord(6_950, -1, "efira-qmid 5.0.0-efira6 started, in place of 5.0.0-efira5"),
        )
        val builder = ChunkBuilder()
        records.forEach(builder::add)
        val sealed = builder.seal()!!
        assertEquals(records.size, sealed.records)
        assertEquals(5_000, sealed.firstAt)
        assertEquals(6_950, sealed.lastAt)
        val back = LogFormat.decode(sealed.raw)
        assertEquals(records.size, back.size)

        val first = (back[0] as RoundRecord).raw
        assertEquals(5_000, first.at)
        assertEquals(2, first.sims.size)
        assertEquals("Telekom.de", first.sims[0].carrier)
        assertArrayEquals(frame, first.sims[0].frames["004d"])
        assertArrayEquals(longer, first.sims[0].frames["0043"])
        assertEquals("""{"ok":true}""", first.sims[0].stats)
        assertEquals(false, first.sims[1].known)
        assertNull(first.sims[1].stats)
        val second = (back[1] as RoundRecord).raw
        assertArrayEquals(changed, second.sims[0].frames["004d"])
        assertArrayEquals(frame, second.sims[0].frames["0043"])

        val cells = (back[2] as CellsRecord).snapshot
        assertEquals(SourceKind.ANDROID, cells.source)
        assertEquals(6_500, cells.takenAt)
        val sim = cells.sims.single()
        assertEquals(7, sim.subscriptionId)
        assertEquals("Vodafone", sim.carrier)
        assertEquals(snapshot(6_500, 51).sims.single().cells, sim.cells)

        assertEquals(Blocked.LOCATION_OFF, (back[3] as StoppedRecord).reason)
        val signal = (back[5] as SignalRecord).raw
        assertEquals(301, signal.number)
        assertEquals(6_560, signal.at)
        assertEquals(L3.LTE_RRC, signal.code)
        assertArrayEquals(rrc(301, 6_560, 11, "2200040e90").payload, signal.payload)
        val place = back[6] as PlaceRecord
        assertEquals(50.4501234, place.lat, 1e-7)
        assertEquals(30.5234567, place.lon, 1e-7)
        assertEquals(30.5233, (back[7] as PlaceRecord).lon, 1e-7)
        val note = back[8] as NoteRecord
        assertEquals(1, note.slot)
        assertEquals("Cell lock 1500/51", note.text)
        val app = back[9] as AppRecord
        assertEquals(-1, app.slot)
        assertEquals(6_950, app.at)
        assertEquals("efira-qmid 5.0.0-efira6 started, in place of 5.0.0-efira5", app.text)
    }

    @Test
    fun androidsCarrierCountAndNrMicrosecondsComeBack() {
        // Without root: Android's NR timing advance (µs, not the modem's steps) and the connection's carrier count.
        val nr = RadioCell(rat = Rat.NR, role = CellRole.PRIMARY, pci = 222, arfcn = 158_650, band = 28, rsrp = -99.0, rsrq = -11.0, timingAdvanceUs = 31)
        val sims = listOf(
            SimRadio(3, 0, "vodafone.de", NetworkMode.NR_SA, listOf(nr), carriers = 3),
            // More carriers than the field holds: clamped to its maximum.
            SimRadio(4, 1, "Telekom.de", NetworkMode.LTE, listOf(cell(51, -97.0).copy(sinrReported = true)), carriers = 9),
            SimRadio(5, 2, "FONIC", NetworkMode.GSM, listOf(cell(51, -71.0).copy(rat = Rat.GSM)), packet = true, egprs = true),
        )
        val builder = ChunkBuilder()
        builder.add(CellsRecord(RadioSnapshot(SourceKind.ANDROID, 7_000, sims)))
        val back = (LogFormat.decode(builder.seal()!!.raw).single() as CellsRecord).snapshot.sims
        assertEquals(31, back[0].cells.single().timingAdvanceUs)
        assertNull(back[0].cells.single().timingAdvance)
        assertEquals(3, back[0].carriers)
        assertEquals(7, back[1].carriers)
        assertTrue(back[1].cells.single().sinrReported)
        assertFalse(back[0].cells.single().sinrReported)
        assertNull(back[2].carriers)
        assertEquals(true, back[2].egprs)
    }

    @Test
    fun aKindOfALaterVersionIsPassedOver() {
        // An older app skips a record kind it does not know, as it does unknown app lines.
        val sink = ByteSink()
        val codec = RecordCodec()
        codec.write(sink, NoteRecord(1_000, 0, "before"))
        // Kind, time step, length, body.
        sink.byte(99)
        sink.zigzag(0L)
        sink.varint(3)
        sink.bytes(byteArrayOf(1, 2, 3))
        codec.write(sink, NoteRecord(1_020, 1, "after"))
        val back = LogFormat.decode(sink.toByteArray())
        assertEquals(listOf("before", "after"), back.map { (it as NoteRecord).text })
        assertEquals(1_020, back[1].at)
    }

    @Test
    fun theHeaderNamesTheBuildAndTheModemsFirmware() {
        val full = LogMeta(
            1_000_000, "1.0.0", "Maker Model", 34, "Europe/Kyiv", commit = "73963dc3+", chip = "QTI SM8475",
            baseband = "MPSS.DE.1.0-1234", firmware = "1.0.0", fingerprint = "maker/model/model:14/AB1A/1:user/release-keys",
            helpers = mapOf("qmi" to "5.0.0-efira6", "diag" to "efira-7"),
        )
        val back = LogMeta.fromJson(org.json.JSONObject(full.toJson().toString()))
        assertEquals("73963dc3+", back.commit)
        assertEquals("QTI SM8475", back.chip)
        assertEquals("MPSS.DE.1.0-1234", back.baseband)
        assertEquals("1.0.0", back.firmware)
        assertEquals(full.fingerprint, back.fingerprint)
        assertEquals(full.helpers, back.helpers)
        // An older header has none of these fields.
        val old = LogMeta.fromJson(org.json.JSONObject("""{"format":1,"startedAt":5,"app":"1.0.0","device":"Maker Model","android":34,"zone":"Europe/Kiev"}"""))
        assertEquals("Maker Model", old.device)
        assertNull(old.commit)
        assertNull(old.baseband)
        assertTrue(old.helpers.isEmpty())
    }

    @Test
    fun shannonRoundsComeBackAsTheyWent() {
        val item = ByteArray(30) { (it * 7).toByte() }
        val changed = item.copyOf().also { it[3] = 42 }
        val records = listOf(
            SdmRoundRecord(SdmRaw(7_000, 900, listOf(SdmSimRaw(0, 3, "Telekom.de", true, linkedMapOf(SdmRaw.key(2, 0x19) to SdmItem(120, item), SdmRaw.key(1, 0) to SdmItem(5, byteArrayOf(0x17))))))),
            // A second later, one byte changed (stored as a delta), and the second SIM without a name.
            SdmRoundRecord(SdmRaw(8_000, 900, listOf(SdmSimRaw(0, 3, "Telekom.de", true, linkedMapOf(SdmRaw.key(2, 0x19) to SdmItem(80, changed))), SdmSimRaw(1, 2, "", false, emptyMap())))),
            SignalRecord(QcLogRaw(9, 8_100, 1, SdmRaw.signalCode(2, 0x52), byteArrayOf(4, 0, 2, 0, 0x28, 0x02))),
        )
        val builder = ChunkBuilder()
        records.forEach(builder::add)
        val back = LogFormat.decode(builder.seal()!!.raw)
        val first = (back[0] as SdmRoundRecord).raw
        assertEquals(7_000, first.at)
        assertEquals(900, first.icd)
        assertEquals("Telekom.de", first.sims.single().carrier)
        assertEquals(120, first.sims.single().items[SdmRaw.key(2, 0x19)]!!.ageMs)
        assertArrayEquals(item, first.sims.single().items[SdmRaw.key(2, 0x19)]!!.bytes)
        assertArrayEquals(byteArrayOf(0x17), first.sims.single().items[SdmRaw.key(1, 0)]!!.bytes)
        val second = (back[1] as SdmRoundRecord).raw
        assertArrayEquals(changed, second.sims[0].items[SdmRaw.key(2, 0x19)]!!.bytes)
        assertEquals(false, second.sims[1].known)
        assertEquals(SdmRaw.signalCode(2, 0x52), (back[2] as SignalRecord).raw.code)
    }

    @Test
    fun shannonSignallingKeepsTheModemsTime() {
        val rrc = SdmRaw.signalCode(2, 0x52)
        val pdu = byteArrayOf(4, 0, 2, 0, 0x28, 0x02)
        val records = listOf(
            SignalRecord(QcLogRaw(9, 8_100, 1, rrc, pdu, tick = 0xFFFFFFFEL)),
            // An older helper sent no tick: none comes back, and the record is encoded as before.
            SignalRecord(QcLogRaw(10, 8_200, 1, rrc, pdu)),
            SignalRecord(QcLogRaw(11, 8_300, 2, rrc, pdu, tick = 0)),
            SignalRecord(QcLogRaw(12, 8_400, 1, L3.LTE_RRC, ByteArray(20) { it.toByte() })),
        )
        val builder = ChunkBuilder()
        records.forEach(builder::add)
        val back = LogFormat.decode(builder.seal()!!.raw).map { (it as SignalRecord).raw }
        assertEquals(listOf(0xFFFFFFFEL, null, 0L, null), back.map { it.tick })
        assertEquals(listOf(9L, 10L, 11L, 12L), back.map { it.number })
        assertEquals(listOf(8_100L, 8_200L, 8_300L, 8_400L), back.map { it.at })
        assertArrayEquals(pdu, back[0].payload)
        assertArrayEquals(ByteArray(20) { it.toByte() }, back[3].payload)
        // Without a tick the encoding is the old one, 5 bytes shorter.
        val plain = ChunkBuilder().apply { add(SignalRecord(QcLogRaw(10, 8_200, 1, rrc, pdu))) }.seal()!!.raw
        val timed = ChunkBuilder().apply { add(SignalRecord(QcLogRaw(10, 8_200, 1, rrc, pdu, tick = 0xFFFFFFFEL))) }.seal()!!.raw
        assertEquals(plain.size + 5, timed.size)
    }

    @Test
    fun chunksPackAndUnpackEitherWay() {
        val builder = ChunkBuilder()
        for (second in 0 until 300) builder.add(CellsRecord(snapshot(10_000L + second * 1_000, 51 + second % 3, -95.0 - second % 7)))
        val sealed = builder.seal()!!
        for (codec in listOf(LogFormat.LZMA2, LogFormat.DEFLATE, LogFormat.STORED)) {
            val packed = sealed.pack(codec)
            val file = File(temp(), "log.mlog")
            LogWriter(file, meta).use { it.seal(packed) }
            val opened = LogFormat.open(file)
            val chunk = opened.chunks.single()
            assertEquals(codec, chunk.codec)
            assertEquals(300, chunk.records)
            val back = LogFormat.records(file, chunk)
            assertEquals(300, back.size)
            assertEquals(51 + 299 % 3, (back.last() as CellsRecord).snapshot.sims.single().primary!!.pci)
            if (codec != LogFormat.STORED) assertTrue("packed ${packed.packed.size} of ${sealed.raw.size}", packed.packed.size * 10 < sealed.raw.size)
        }
    }

    @Test
    fun aLogCutShortIsReadToItsLastWholeChunk() {
        val file = File(temp(), "cut.mlog")
        LogWriter(file, meta).use { writer ->
            for (chunk in 0 until 3) {
                val builder = ChunkBuilder()
                for (second in 0 until 50) builder.add(CellsRecord(snapshot(chunk * 100_000L + second * 1_000, 51)))
                writer.seal(builder.seal()!!.pack())
            }
        }
        // The app was killed while sealing the third chunk.
        RandomAccessFile(file, "rw").use { it.setLength(it.length() - 20) }
        val opened = LogFormat.open(file)
        assertEquals(1_000_000, opened.meta.startedAt)
        assertEquals("Maker Model", opened.meta.device)
        assertEquals(2, opened.chunks.size)
        assertEquals(149_000L, opened.lastAt)
        assertEquals(50, LogFormat.records(file, opened.chunks[1]).size)
    }

    @Test
    fun theDataSimOfTheLogIsTheOneMarkedWhenItIsPlayed() {
        // Replay marks the SIM that carried mobile data at the time (DataSimLog), not today's: SIM 2, SIM 1, data off,
        // then SIM 2 again, read back from the file moment by moment.
        val file = File(temp(), "data-sim.mlog")
        val live = ModemSession.live(file, meta, ModemProcessor(decoder), sdm)
        var at = 1_000_000L
        fun second(dataSim: Int? = null, on: Boolean = true) {
            at += 1_000
            live.addReading(CellsRecord(snapshot(at, 51)), Reading.Cells(snapshot(at, 51)))
            if (dataSim != null) live.addSignals(listOf(com.efira.app.modem.qc.ShellLogs.dataSim(at, at, dataSim, on)))
        }
        second()
        val before = at
        second(2)
        val onSim2 = at
        repeat(5) { second() }
        second(1)
        val onSim1 = at
        second(1, on = false)
        val off = at
        second(2)
        val back = at
        live.close()
        val loaded = ModemSession.load(file, decoder)
        fun carrying(moment: Long) = loaded.view(moment).android.filterValues { it.carries }.keys
        assertEquals(emptySet<Int>(), carrying(before))
        assertEquals(setOf(1), carrying(onSim2))
        assertEquals(setOf(1), carrying(onSim1 - 1_000))
        assertEquals(setOf(0), carrying(onSim1))
        assertEquals(emptySet<Int>(), carrying(off))
        assertEquals(setOf(1), carrying(back))
    }

    @Test
    fun theImsVoiceOfTheLogIsTheOneShownWhenItIsPlayed() {
        // SIM 1 registered over NR, then Wi-Fi, then not at all; SIM 2 over LTE throughout, read back from the file.
        val file = File(temp(), "ims-voice.mlog")
        val live = ModemSession.live(file, meta, ModemProcessor(decoder), sdm)
        var at = 1_000_000L
        fun second(vararg voices: Pair<Int, com.efira.app.modem.ImsVoice?>) {
            at += 1_000
            live.addReading(CellsRecord(snapshot(at, 51)), Reading.Cells(snapshot(at, 51)))
            if (voices.isNotEmpty()) live.addSignals(voices.map { (sim, voice) -> com.efira.app.modem.qc.ShellLogs.imsVoice(at, at, sim, voice) })
        }
        second()
        val before = at
        second(1 to com.efira.app.modem.ImsVoice.NR, 2 to com.efira.app.modem.ImsVoice.LTE)
        val onNr = at
        repeat(3) { second() }
        second(1 to com.efira.app.modem.ImsVoice.WIFI)
        val onWifi = at
        second(1 to null)
        val gone = at
        live.close()
        val loaded = ModemSession.load(file, decoder)
        fun voice(moment: Long, slot: Int) = loaded.view(moment).android[slot]?.ims
        assertEquals(null, voice(before, 0))
        assertEquals(com.efira.app.modem.ImsVoice.NR, voice(onNr, 0))
        assertEquals(com.efira.app.modem.ImsVoice.NR, voice(onWifi - 1_000, 0))
        assertEquals(com.efira.app.modem.ImsVoice.WIFI, voice(onWifi, 0))
        assertEquals(null, voice(gone, 0))
        assertEquals(com.efira.app.modem.ImsVoice.LTE, voice(gone, 1))
    }

    @Test
    fun anOlderLogWithoutTheDataSimTakesItFromAndroidsCounters() {
        // Without root and on MediaTek, Android's traffic counters go only to the data SIM (AndroidExtras): a log
        // written before the data SIM was recorded marks that SIM.
        val live = ModemSession.live(File(temp(), "rates.mlog"), meta, ModemProcessor(decoder), sdm)
        val at = 1_001_000L
        live.addReading(CellsRecord(snapshot(at, 51)), Reading.Cells(snapshot(at, 51)))
        live.addSignals(listOf(
            com.efira.app.modem.qc.ShellLogs.rates(1, at, 1, com.efira.app.modem.AndroidRates()),
            com.efira.app.modem.qc.ShellLogs.rates(2, at, 2, com.efira.app.modem.AndroidRates(downKbps = 120, upKbps = 30)),
        ))
        live.drain()
        assertEquals(setOf(1), live.view(at).android.filterValues { it.carries }.keys)
        live.close()
    }

    @Test
    fun anAppKilledWhileItRecordedLosesNothing() {
        val file = File(temp(), "killed.mlog")
        val live = ModemSession.live(file, meta, ModemProcessor(decoder), sdm)
        var at = 1_000_000L
        for (second in 0 until 500) {
            at += 1_000
            live.addReading(CellsRecord(snapshot(at, 51, -90.0 - second % 10)), Reading.Cells(snapshot(at, 51, -90.0 - second % 10)))
        }
        live.addSignals(listOf(rrc(1, at + 100, 10, "511223344556")))
        live.drain()
        // Never closed: two chunks packed (three minutes each), the rest is the open end.
        val opened = LogFormat.open(file)
        assertEquals(listOf(LogFormat.LZMA2, LogFormat.LZMA2, LogFormat.OPEN), opened.chunks.map { it.codec })
        assertEquals(at + 100, opened.lastAt)
        val loaded = ModemSession.load(file, decoder)
        assertEquals(500, loaded.readingCount)
        assertEquals(listOf("RRC Connection Request"), loaded.view(Long.MAX_VALUE).messages[0]!!.map { it.name })

        // Repacked on the next start (the app was killed): the same records, all in packed chunks, much smaller.
        val copy = File(file.parentFile, "copy.mlog").also { file.copyTo(it) }
        assertTrue(LogFormat.repack(copy))
        assertEquals(listOf(LogFormat.LZMA2, LogFormat.LZMA2, LogFormat.LZMA2), LogFormat.open(copy).chunks.map { it.codec })
        assertTrue(copy.length() < file.length())
        assertEquals(500, ModemSession.load(copy, decoder).readingCount)
        assertEquals(false, LogFormat.repack(copy))

        // Closing packs the open end too.
        live.close()
        assertEquals(listOf(LogFormat.LZMA2, LogFormat.LZMA2, LogFormat.LZMA2), LogFormat.open(file).chunks.map { it.codec })
        assertEquals(500, ModemSession.load(file, decoder).readingCount)
    }

    @Test
    fun aTrackFindsWhatCameByAMoment() {
        val track = Track<Timed<String>> { it.at }
        assertNull(track.last(100))
        listOf(10L to "a", 20L to "b", 19L to "early", 30L to "c").forEach { (at, value) -> track.add(Timed(at, value)) }
        assertEquals(listOf("a"), track.upTo(15).map { it.value })
        // A record stamped slightly before the previous one is still found with it.
        assertEquals(listOf("a", "b", "early"), track.upTo(20).map { it.value })
        assertEquals("c", track.last(1_000)?.value)
        val view = track.all()
        repeat(40) { track.add(Timed(40L + it, "more")) }
        assertEquals(4, view.size)
    }

    @Test
    fun aFixThatStaysIsWrittenAgainOnlyNowAndThen() {
        // A stationary phone reports the same fix every second. ModemTrack accepts a fix up to a minute old, so a
        // record every 20 s keeps the readings placed.
        val live = ModemSession.live(File(temp(), "standing.mlog"), meta, ModemProcessor(decoder), sdm)
        for (second in 0 until 60) live.addPlace(1_000_000L + second * 1_000L, LatLon(50.45, 30.52))
        live.addPlace(1_060_500L, LatLon(50.4501, 30.52))
        assertEquals(listOf(1_000_000L, 1_020_000L, 1_040_000L, 1_060_500L), live.placesUpTo().map { it.at })
        live.close()
    }

    @Test
    fun theChartsGetTheLastReadingsOfTheirSpan() {
        // More readings than a chart keeps (HISTORY_MOST) and a gap longer than its span (CHART_KEEP_MS): the charts
        // get a window of the session's own track, its last readings minus those outside the span.
        val live = ModemSession.live(File(temp(), "charts.mlog"), meta, ModemProcessor(decoder), sdm)
        var at = 1_000_000L
        for (second in 0 until 2_900) {
            at += if (second == 2_000) 700_000 else 1_000
            live.addReading(CellsRecord(snapshot(at, 51, -90.0 - second % 7)), Reading.Cells(snapshot(at, 51, -90.0 - second % 7)))
        }
        for (moment in listOf(1_000_500L, 1_005_000L, 1_700_000L, 2_500_000L, 3_000_000L, 3_605_000L, 3_750_000L, 4_400_000L, Long.MAX_VALUE)) {
            val recent = live.samplesUpTo(0, moment).takeLast(com.efira.app.modem.HISTORY_MOST)
            val end = recent.lastOrNull()?.at ?: 0L
            val expected = recent.filter { it.at > end - com.efira.app.modem.CHART_KEEP_MS }
            assertEquals("at $moment", expected.map { it.at }, live.view(moment).history[0].orEmpty().map { it.at })
        }
        assertEquals(live.view(Long.MAX_VALUE).history[0]!!.map { it.at }, live.latest().history[0]!!.map { it.at })
        live.close()
    }

    @Test
    fun aLogOpensOnItsFirstServingCellWhenItSoonFollows() {
        fun empty(at: Long) = RadioSnapshot(SourceKind.ANDROID, at, listOf(SimRadio(7, 0, "Vodafone", NetworkMode.NONE, emptyList())))
        fun session(name: String, servedAfterMs: Long): ModemSession {
            val live = ModemSession.live(File(temp(), name), meta, ModemProcessor(decoder), sdm)
            live.addReading(CellsRecord(empty(1_000_000)), Reading.Cells(empty(1_000_000)))
            for (step in 0 until 5) {
                val at = 1_000_000 + servedAfterMs + step * 1_000L
                live.addReading(CellsRecord(snapshot(at, 51)), Reading.Cells(snapshot(at, 51)))
            }
            return live
        }
        // The modem's first answer half a second after the source started.
        session("answer.mlog", 500).let { assertEquals(1_000_500L, it.openingAt()); it.close() }
        // Out of service for longer: the log opens on its first reading.
        session("lost.mlog", 30_000).let { assertEquals(1_000_000L, it.openingAt()); it.close() }
        // Never a serving cell.
        val none = ModemSession.live(File(temp(), "none.mlog"), meta, ModemProcessor(decoder), sdm)
        none.addReading(CellsRecord(empty(1_000_000)), Reading.Cells(empty(1_000_000)))
        assertEquals(1_000_000L, none.openingAt())
        none.close()
    }

    @Test
    fun aRecordedSessionReadsBackAsItWasLive() {
        val file = File(temp(), "session.mlog")
        val live = ModemSession.live(file, meta, ModemProcessor(decoder), sdm)
        var at = 1_000_000L
        for (second in 0 until 400) {
            at += 1_000
            // A cell change halfway, and a connection set up and released in between.
            val pci = if (second < 200) 51 else 52
            live.addReading(CellsRecord(snapshot(at, pci, -90.0 - second % 10)), Reading.Cells(snapshot(at, pci, -90.0 - second % 10)))
            if (second == 100) live.addSignals(listOf(rrc(1, at + 100, 10, "511223344556"), rrc(2, at + 200, 11, "2200040e90")))
            if (second == 150) live.addSignals(listOf(rrc(3, at + 100, 9, "2a02")))
            if (second % 30 == 0) live.addPlace(at, LatLon(50.45 + second / 10_000.0, 30.52))
            if (second == 300) live.addNote(at, 0, "Cell lock 1500/52")
            if (second == 310) live.addApp(at, -1, "DIAG lost: no libdiag")
        }
        val moments = listOf(1_050_000L, 1_101_500L, 1_160_000L, 1_250_000L, 1_399_000L, 1_401_000L)
        val before = moments.map(live::view)
        live.close()

        val loaded = ModemSession.load(file, decoder)
        assertEquals(400, loaded.readingCount)
        assertEquals(live.firstReadingAt, loaded.firstReadingAt)
        assertEquals(live.lastReadingAt, loaded.lastReadingAt)
        for ((index, moment) in moments.withIndex()) {
            val was = before[index]
            val now = loaded.view(moment)
            assertEquals(was.readingAt, now.readingAt)
            fun pci(view: SessionView) = ((view.reading as Reading.Cells).snapshot.sims.single().primary!!.pci)
            assertEquals(pci(was), pci(now))
            assertEquals(was.messages[0]!!.map { it.name }, now.messages[0]!!.map { it.name })
            assertEquals(was.events[0]!!.map { it.title + it.detail }, now.events[0]!!.map { it.title + it.detail })
            assertEquals(was.history[0]!!.map { it.rsrp }, now.history[0]!!.map { it.rsrp })
            assertEquals(was.ahead[0]!!.map { it.at }, now.ahead[0]!!.map { it.at })
            // Places are stored to 1e-7 degree (about a centimetre).
            assertEquals(was.place!!.lat, now.place!!.lat, 1e-7)
        }
        val end = loaded.view(Long.MAX_VALUE)
        assertEquals(listOf("RRC Connection Request", "RRC Connection Setup Complete", "RRC Connection Release"), end.messages[0]!!.map { it.name })
        val titles = end.events[0]!!.map { it.title }
        assertTrue(titles.toString(), "ERRC_Connection_Attempt" in titles && "Forcing" in titles && "App" in titles)
        // An app line belongs to no SIM: listed under each, marked once on the timeline.
        assertEquals(listOf("DIAG lost: no libdiag"), end.events[1]!!.map { it.detail })
        assertEquals(1, loaded.allEvents().count { it.title == "App" })
        assertEquals(400, end.history[0]!!.size)
        // In replay the charts get readings after the moment: the widest chart span plus as much again for the
        // right-hand labels (200 s in all), plus one reading. Here that reaches the log's end (150 s on); at the end,
        // none.
        assertEquals((1_251_000L..1_400_000L step 1_000).toList(), loaded.view(1_250_000).ahead[0]!!.map { it.at })
        assertEquals((1_101_000L..1_301_000L step 1_000).toList(), loaded.view(1_100_000).ahead[0]!!.map { it.at })
        assertTrue(end.ahead[0]!!.isEmpty())
        // Stepping moves one reading at a time and stops at the ends.
        assertEquals(1_101_000L, loaded.stepFrom(1_100_000, 1))
        assertEquals(1_099_000L, loaded.stepFrom(1_100_500, -1))
        assertNull(loaded.stepFrom(loaded.lastReadingAt!!, 1))
    }

    /** One processor serves every log of a run: a cell whose SIB1 the log before had is known to the next one too. */
    @Test
    fun aNewLogKnowsTheCellsOfTheOneBefore() {
        // A Samsung n77 cell (the NCI is made up: 0x4000).
        val pdu = ("6ca921a0104c469000000020000080010220205901056808434043d20238cb710980380000620c08966bfd637040200000a080004106b4035808701460324" +
            "056809100b0b08809030f2c6b6c6bfd6370402000051080004106b4035808701460324056809100b0000000c41c0896652090098b8ed73d70002728237146e10" +
            "df80be1052e748093c0360120080c0201000014c220946e35b63a904804c5c76b9eb8000050540004050189ca08dc51b8437e036414b80204cc00013dc841" +
            "4410e000").chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        fun sib1(at: Long) = L3.nrRrcMessage(at, at, 1, "BCCH-DL-SCH", pdu, 522, 647328)
        val cell = com.efira.app.modem.VendorTracker.nrKey(311, 480, 0x4000)
        val processor = ModemProcessor(decoder)
        assertNull(processor.known().vendors)
        val before = processor.onLogs(listOf(sib1(1_000_000)))
        assertEquals(com.efira.app.modem.RanVendor.SAMSUNG, before.vendors!!.getValue(cell).vendor)
        // Read again, the cell changes nothing, so nothing is reported.
        assertNull(processor.onLogs(listOf(sib1(1_001_000))).vendors)

        val next = ModemSession.live(File(temp(), "next.mlog"), meta, processor, sdm)
        for (view in listOf(next.latest(), next.view(1_002_000))) {
            assertEquals(com.efira.app.modem.RanVendor.SAMSUNG, view.vendors[cell]?.vendor)
            assertEquals(before.frames!!.getValue(0).nrSib1, view.frames[0]?.nrSib1)
        }
        next.close()
        // A processor of its own knows nothing.
        val other = ModemSession.live(File(temp(), "other.mlog"), meta, ModemProcessor(decoder), sdm)
        assertTrue(other.latest().vendors.isEmpty() && other.latest().frames.isEmpty())
        other.close()
    }

    /** A Qualcomm round that ended at [at], with a diagnostics window of [windowMs] before its request. */
    private fun round(at: Long, windowMs: Long): Reading.Cells {
        val raw = QcRaw(at, listOf(QcSimRaw(0, 7, "vodafone.de", true, emptyMap(), """{"ok":true,"ms":$windowMs,"carriers":[]}""")))
        return Reading.Cells(snapshot(at, 51).copy(source = SourceKind.QUALCOMM), raw)
    }

    private fun records(file: File): List<LogRecord> = LogFormat.open(file).let { log -> log.chunks.flatMap { LogFormat.records(file, it) } }

    @Test
    fun aRoundSoonAfterALongOneIsKeptWithItsWindow() {
        // Rounds as an X52 ran them: started a second apart, stamped when done; the third and sixth took a
        // third of a second longer, so the next came 0.7 s later. Each carries the diagnostics window since the
        // previous request: one second of modem counters, reported once.
        val file = File(temp(), "windows.mlog")
        val live = ModemSession.live(file, meta, ModemProcessor(decoder), sdm)
        val took = listOf(300L, 290, 625, 300, 310, 667, 295, 300)
        val rounds = took.mapIndexed { index, ms -> round(2_000_000L + index * 1_000 + ms, 1_000) }
        rounds.forEach { live.addReading(it) }
        live.close()

        val kept = records(file).filterIsInstance<RoundRecord>()
        assertEquals(rounds.map { it.snapshot.takenAt }, kept.map { it.at })
        // The windows cover the log's span (the first also the second before it): no stretch of counters is missing.
        val windows = kept.sumOf { org.json.JSONObject(it.raw.sims.single().stats!!).getLong("ms") }
        assertEquals(7_000L, kept.last().at - kept.first().at)
        assertEquals(8_000L, windows)
    }

    @Test
    fun everySourcesReadingGoesInAsItCame() {
        // Two readings a third of a second apart from each source type (Android's own can come that fast on a
        // change): both are logged, in the shape the source gave.
        val file = File(temp(), "kinds.mlog")
        val live = ModemSession.live(file, meta, ModemProcessor(decoder), sdm)
        val statistics = mapOf(0 to """{"ms":1000,"carriers":[]}""")
        fun shannon(at: Long) = Reading.Cells(
            snapshot(at, 51).copy(source = SourceKind.SHANNON),
            sdm = SdmRaw(at, 900, listOf(SdmSimRaw(0, 7, "Telekom.de", true, linkedMapOf(SdmRaw.key(2, 0x19) to SdmItem(40, byteArrayOf(1, 2, 3)))))),
        )
        fun mediatek(at: Long) = Reading.Cells(snapshot(at, 51).copy(source = SourceKind.MEDIATEK), stats = statistics)
        val readings = listOf(
            round(3_000_000, 1_000), round(3_000_300, 300), shannon(3_001_000), shannon(3_001_300),
            mediatek(3_002_000), mediatek(3_002_300), Reading.Cells(snapshot(3_003_000, 51)), Reading.Cells(snapshot(3_003_400, 52)),
        )
        readings.forEach { live.addReading(it) }
        live.close()

        val kept = records(file)
        assertEquals(readings.map { it.snapshot.takenAt }, kept.map { it.at })
        assertEquals(
            listOf("RoundRecord", "RoundRecord", "SdmRoundRecord", "SdmRoundRecord", "CellsRecord", "CellsRecord", "CellsRecord", "CellsRecord"),
            kept.map { it.javaClass.simpleName },
        )
        assertEquals(listOf(statistics, statistics, emptyMap(), emptyMap()), kept.filterIsInstance<CellsRecord>().map { it.stats })
        assertEquals(8, ModemSession.load(file, decoder).readingCount)
    }

    @Test
    fun anLteSinrTheModemLeftUncomputedIsDroppedOnReading() {
        val told = snapshot(7_000, 51).let { s -> s.copy(sims = s.sims.map { sim -> sim.copy(cells = sim.cells.map { it.copy(rat = Rat.LTE, sinr = 40.0) }) }) }
        val json = """{"ms":1000,"carriers":[{"slot":0,"sinr":12},{"slot":1,"sinr":40,"sinr_rx":[40,40]}]}"""
        val builder = ChunkBuilder()
        builder.add(CellsRecord(told, mapOf(0 to json)))
        // Without the modem's statistics the reading is Android's: kept.
        builder.add(CellsRecord(told))
        val (modem, android) = LogFormat.decode(builder.seal()!!.raw).map { (it as CellsRecord).snapshot.sims.first() }
        assertEquals(listOf(null), modem.cells.map { it.sinr }.distinct())
        assertEquals(listOf(12.0, null), modem.diag!!.carriers.map { it.sinr })
        assertEquals(listOf(null, null), modem.diag!!.carriers[1].sinrRx)
        assertEquals(listOf(40.0), android.cells.map { it.sinr }.distinct())
    }

    /** A Pixel 9 SA round: the primary measured on n78 641760 / [pci], RRC's cell list naming it with [nci]. */
    private fun saRound(at: Long, pci: Int, nci: Long): Reading.Cells {
        fun le(size: Int, fill: java.nio.ByteBuffer.() -> Unit) =
            java.nio.ByteBuffer.allocate(size).order(java.nio.ByteOrder.LITTLE_ENDIAN).apply(fill).array()
        val measured = le(40) { putInt(31); putInt(78); putInt(641760); putInt(30); putInt(pci); putInt(-9500); putInt(-1100); putInt(500); putInt(-6000); put(3) }
        val listed = le(8 + 27) {
            putInt(43); putInt(1); putInt(pci); putInt(641760); putShort(78)
            put(byteArrayOf(2, 6, 2, 0, 1, 0x0F))
            for (byte in 0 until 5) put((nci shr (8 * byte)).toByte())
            put(byteArrayOf(0, 0, 0, 0, 0x79, 0x2F))
        }
        val items = mapOf(
            SdmRaw.key(1, 0) to SdmItem(100, byteArrayOf(0x21, 0, 2)),
            SdmRaw.key(0x81, 31) to SdmItem(100, measured),
            SdmRaw.key(0x81, 43) to SdmItem(200, listed),
        )
        return SdmDecode.reading(SdmRaw(at, 900, listOf(SdmSimRaw(1, 2, "Telekom.de", true, items))), sdm) as Reading.Cells
    }

    @Test
    fun anNrIdentityOfTheCellBeforeGoesLiveAndReadBack() {
        // After a handover the modem's list keeps the old cell's NCI until it reads the new cell's SIB1 (Pixel 9,
        // Telekom.de SA): that reading goes without a cell ID, live, after unpacking and on replay.
        val file = File(temp(), "nci.mlog")
        val live = ModemSession.live(file, meta, ModemProcessor(decoder), sdm)
        val rounds = listOf(saRound(5_000_000, 395, 21_249_742_598), saRound(5_000_500, 196, 21_249_742_598), saRound(5_001_000, 196, 21_249_736_453))
        val shown = rounds.map { (live.addReading(it) as Reading.Cells).snapshot.sims.single().primary!! }
        assertEquals(listOf(21_249_742_598, null, 21_249_736_453), shown.map { it.cellId })
        assertEquals(listOf(31023, null, 31023), shown.map { it.tac })
        assertEquals(listOf(395, 196, 196), shown.map { it.pci })

        fun cellId(session: ModemSession, at: Long) = (session.view(at).reading as Reading.Cells).snapshot.sims.single().primary!!.cellId
        assertNull(cellId(live, 5_000_500))
        live.close()
        val loaded = ModemSession.load(file, decoder)
        assertEquals(listOf(21_249_742_598, null, 21_249_736_453), rounds.map { cellId(loaded, it.snapshot.takenAt) })
    }

    /** A Shannon round with the LTE random access settings (target −104 dBm) and the PCell's path loss at [at]. */
    private fun rachRound(at: Long, pathlossCentiDb: Int): Reading.Cells {
        fun bytes(vararg b: Int) = ByteArray(b.size) { b[it].toByte() }
        val uplink = bytes(0x84, 3, 0, 0, 0x3E, 0, 0, 0, 3, 0, 0, 0x78, 5, 0xF4, 1, 0xE8, 3, 0, 0, pathlossCentiDb and 0xFF, pathlossCentiDb shr 8, 0xA4, 6)
        val items = mapOf(
            SdmRaw.key(0x02, 0x35) to SdmItem(100, bytes(0x30, 0, 0x18)), SdmRaw.key(0x02, 0x36) to SdmItem(100, bytes(2, 0x98)),
            SdmRaw.key(0x02, 0x37) to SdmItem(100, bytes(10, 10, 0x40)), SdmRaw.key(0x02, 0x13) to SdmItem(100, uplink),
        )
        return SdmDecode.reading(SdmRaw(at, 900, listOf(SdmSimRaw(0, 1, "", true, items))), sdm) as Reading.Cells
    }

    @Test
    fun aPastMomentReadAgainLeavesTheLiveRandomAccessBe() {
        // Viewing a past moment during recording decodes the first round (path loss 114 dB) again; the access after the
        // second round (102.4 dB) must still use the live path loss.
        val live = ModemSession.live(File(temp(), "rach.mlog"), meta, ModemProcessor(decoder), sdm)
        live.addReading(rachRound(5_000_000, 11_400))
        live.addReading(rachRound(5_001_000, 10_240))
        live.view(5_000_000)
        fun raw(n: Long, at: Long, command: Int, hex: String) =
            QcLogRaw(n, at, 1, SdmRaw.signalCode(0x02, command), hex.split(' ').map { it.toInt(16).toByte() }.toByteArray())
        live.addSignals(listOf(
            raw(1, 5_001_500, 0x55, "00 01 00 13 00 00 00 00 00 00 00 00 00 00 00"),
            raw(2, 5_001_510, 0x17, "64 00 00 00 dd 01 02 00 01 0d 18 aa 01 00 ba 93 03 00 01"),
        ))
        val access = live.latest().rach.values.flatten().single()
        assertEquals(102, access.pathLoss)
        assertEquals(-2, access.last!!.txPower)
        live.close()
    }

    /** A picked file is identified by its first bytes: a log of this or an older format, a newer one, or not a log. */
    @Test
    fun aFileIsToldByItsFirstBytes() {
        val start = LogFormat.header(meta).copyOf(LogFormat.CHECKED)
        LogFormat.check(start)
        LogFormat.check(LogFormat.header(meta))
        val newer = start.copyOf().also { it[LogFormat.CHECKED - 1] = (LogFormat.VERSION + 1).toByte() }
        assertTrue(runCatching { LogFormat.check(newer) }.exceptionOrNull() is LogFormat.NewerFormat)
        for (other in listOf(ByteArray(0), start.copyOf(LogFormat.CHECKED - 1), "PK\u0003\u0004zip".toByteArray(), "UKMLOX\u0001".toByteArray())) {
            assertTrue(runCatching { LogFormat.check(other) }.exceptionOrNull() is LogFormat.NotALog)
        }
        val file = File(temp(), "not.mlog").apply { writeBytes("hello, world".toByteArray()) }
        assertTrue(runCatching { LogFormat.open(file) }.exceptionOrNull() is LogFormat.NotALog)
    }
}
