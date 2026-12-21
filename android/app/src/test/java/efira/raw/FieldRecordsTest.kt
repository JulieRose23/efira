package efira.raw

import com.efira.app.modem.ModemEvent
import com.efira.app.modem.ModemJournal
import com.efira.app.modem.asn1.MessageDecoder
import com.efira.app.modem.log.ModemSession
import com.efira.app.modem.qc.hexToBytes
import com.efira.app.modem.qc.toHex
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Test

/**
 * A .log's records that hold more than they say: DIAG logs behind a mask (0x03), the states of its test
 * downloads (0x21, and 0x11 and 0x12 of group 1), what the modem was told by QMI (0x11), asynchronous packets (0x1C).
 * The masked records are a modem's own, of its random access.
 */
class FieldRecordsTest {
    private class Log(module: String, private val startUs: Long) {
        private val out = ByteArrayOutputStream()

        init {
            out.write(FieldLog.MAGIC)
            val head = "<root><module><type>$module</type><index>1</index></module></root>".toByteArray()
            varint(head.size.toLong())
            out.write(head)
            record(0, 0x00, startUs, ByteArray(8) { (startUs ushr 8 * it).toByte() })
        }

        private fun varint(v: Long) {
            var x = v
            while (x >= 0x80) { out.write(((x and 0x7F) or 0x80).toInt()); x = x ushr 7 }
            out.write(x.toInt())
        }

        fun record(module: Int, type: Int, us: Long, data: ByteArray, group: Int = 0) = apply {
            out.write(module); varint(0); varint(us - startUs); out.write(type); varint(group.toLong())
            varint(data.size.toLong()); out.write(data)
        }

        fun write(to: Path): Path = Files.write(to, out.toByteArray())
    }

    private fun <T> inFolder(work: (Path) -> T): T {
        val dir = Files.createTempDirectory("fieldrecords")
        try {
            return work(dir)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    /** The modem's packets of a log, without the reader's own marks. */
    private fun packets(log: Log): List<String> = inFolder { dir ->
        val file = log.write(dir.resolve("a.log"))
        val field = FieldLog.open(file)
        FieldLog.stream(file, QcPackets.Counter()).use { input ->
            val packets = field.Packets(input)
            generateSequence { packets.next() }.filterNot(QcPackets::marker).map { it.toHex() }.toList()
        }
    }

    @Test
    fun aMaskedLogIsTheLogBehindTheMask() {
        // A 3G access (0x4160), 33 bytes: eight words masked, the last byte, its 22 dBm, not.
        val first = 1_680_104_702_540_121L
        val masked = listOf(
            "69a593bb64a53b51f7eda3783bb2a5106da25b157e3d5a9e7da55b115fa75b1016",
            "69a593bb64a53b51edd177793bb2a5106da25b1a713d5a847da55b113d5ba4ef16",
        )
        val log = Log("ModuleQualcomm", first - 1_000_000)
        masked.forEachIndexed { i, hex -> log.record(1, 0x03, first + i * 373, hexToBytes(hex)) }
        assertEquals(
            listOf("10001d00" + "1d0060418e48f8684217fe00140700050798018e040000012602000016", "10001d00" + "1d00604194742c694217fe001407000a089801940400000144feffff16"),
            packets(log),
        )
    }

    @Test
    fun theFirstMaskedLogsHaveTheirCodeForAMark() {
        // LTE accesses (0xB160, 0xB168) of a log where each record's mark is its code: the upper half of the mask is
        // known by the log's time alone.
        val at = 1_578_624_781_422_734L
        val log = Log("ModuleQualcomm", at - 1_000_000)
            .record(1, 0x03, at, hexToBytes("543582825c3582826260a2eb150509334635e033cf26723ccd24e333"))
            .record(1, 0x03, at + 694_253, hexToBytes("54358a825c358a82f3b892e9150509335c35e2334cf07036cb57e633"))
        assertEquals(
            listOf("10001800" + "180060b1265540d85130eb00020002008b13900f89110100", "10001800" + "180068b1b78d70da5130eb001800000008c592058f620400"),
            packets(log),
        )
    }

    @Test
    fun whatIsNoMaskedLogIsLeftOut() {
        val at = 1_680_104_702_540_121L
        val whole = hexToBytes("69a593bb64a53b51f7eda3783bb2a5106da25b157e3d5a9e7da55b115fa75b1016")
        val log = Log("ModuleQualcomm", at - 1_000_000)
            // Before the mask is known, and after: a record cut short, one of another type.
            .record(1, 0x03, at, whole.copyOf(29))
            .record(1, 0x03, at, whole)
            .record(1, 0x03, at, whole.copyOf(29))
            .record(1, 0x03, at, whole.copyOf().also { it[0] = (it[0].toInt() xor 3).toByte() })
        assertEquals(1, packets(log).size)
    }

    @Test
    fun anAsynchronousPacketIsCountedAsEnciphered() = inFolder { dir ->
        val at = 1_733_042_041_353_000L
        // [9E 01][…][u32 SIM]…[the log: its length, code and time in the clear, the rest enciphered].
        val sealed = hexToBytes("9e01c7000100000001010000690000000000000010002e2b8a24eb22982f3070000017e0")
        val file = Log("ModuleQualcomm", at - 1_000_000).record(1, 0x1C, at, sealed.also { it[20] = 16; it[21] = 0 })
            .record(1, 0x1C, at, hexToBytes("808732010000000004000000")).write(dir.resolve("a.log"))
        val log = FieldLog.open(file)
        val from = QcPackets(mapOf(Detect.Kind.LOG to listOf(file)), null, log, QcPackets.Counter())
        assertNull(from.next())
        assertEquals(1, from.counts.asyncEnciphered)
        assertEquals(1, from.counts.packets)
    }

    private fun json(state: String, more: String = "", id: Int = 7, type: String = "get-http", code: Int = 0) = byteArrayOf(0x11, 1, 0, 0) +
        """{"code": $code, "id": $id, "name": "A test", "state": "$state", "type-string": "$type", "url": ["http://files.example.net/1GB.zip", "http://example.org/a"]$more}""".toByteArray()

    private fun steps(vararg said: Pair<Long, ByteArray>): List<String> =
        TestSteps().also { steps -> for ((ms, record) in said) steps.json(ms * 1000, record, record.size) }.steps.map { "${it.ms()} ${it.text()}" }

    @Test
    fun aTestDownloadIsItsSteps() = assertEquals(
        listOf("1000 Http_Get_Start: files.example.net +1", "1161 Http_Get_Connect: 161 ms", "1240 Http_Get_FirstData: 240 ms", "9241 Http_Get_Success: 100.0 Mbit/s, 100.0 MB"),
        steps(
            990L to json("construct"), 1_000L to json("begin"), 1_161L to json("connected"), 1_240L to json("activated"),
            2_240L to json("downloading", ", \"received-byte\": 12000000, \"duration\": 1"),
            9_240L to json("downloaded", ", \"received-byte\": 100000000, \"duration\": 8, \"average-bitrate\": 2666666"),
            9_241L to json("end", ", \"received-byte\": 100000000, \"duration\": 8, \"average-bitrate\": 2666666"),
        ),
    )

    @Test
    fun aTestThatFailedSaysWhy() {
        val cancelled = steps(
            0L to json("begin", type = "post-http"), 100L to json("connected", type = "post-http"), 200L to json("activated", type = "post-http"),
            4_200L to json("uploaded", ", \"sent-byte\": 1000000, \"cause\": \"user cancel\"", type = "post-http", code = -1),
            4_201L to json("end", ", \"sent-byte\": 1000000, \"cause\": \"user cancel\"", type = "post-http", code = -1),
        )
        assertEquals("4201 Http_Post_Failure: user cancel, 2.0 Mbit/s, 1.0 MB", cancelled.last())
        val unreachable = steps(0L to json("begin"), 12_000L to json("end", ", \"received-byte\": 0, \"cause\": \"Net Exception: Network is unreachable\"", code = 101))
        assertEquals("12000 Http_Get_Failure: Network is unreachable", unreachable.last())
        // Told without an error, though nothing was ever reached.
        assertEquals("1000 Http_Get_Failure: no connection", steps(0L to json("begin"), 1_000L to json("downloaded"), 1_000L to json("end", ", \"received-byte\": 0")).last())
        assertEquals("1000 Http_Get_Failure: no data", steps(0L to json("begin"), 50L to json("connected"), 1_000L to json("end")).last())
    }

    @Test
    fun testsSideBySideKeepApart() = assertEquals(
        listOf("0 Http_Get_Start: files.example.net +1", "5 Http_Get_Start: files.example.net +1", "50 Http_Get_Connect: 45 ms", "60 Http_Get_Connect: 60 ms", "900 Http_Get_Failure: no data"),
        steps(0L to json("begin", id = 1), 5L to json("begin", id = 2), 50L to json("connected", id = 2), 60L to json("connected", id = 1), 900L to json("end", id = 2), 950L to json("end", id = 3)),
    )

    /** An older record of a test: [version] 1 has 52 bytes between the name and the address, 2 has 64. */
    private fun older(version: Int, state: Int, moved: Long, post: Boolean, code: Int = 0): ByteArray {
        val out = ByteArrayOutputStream()
        fun le(v: Long, n: Int) { for (b in 0 until n) out.write((v shr 8 * b).toInt()) }
        out.write(6); out.write("Upload".toByteArray())
        for (v in listOf(version, 0, 1, 0x76A50002, state, code)) le(v.toLong(), 4)
        le(if (post) moved else -1, 8); le(if (post) -1 else moved, 8)
        repeat(3) { le(0, 4) }
        if (version > 1) repeat(3) { le(0, 4) }
        val url = "http://up.example.net/upload.php".toByteArray()
        out.write(url.size); out.write(url)
        return out.toByteArray()
    }

    @Test
    fun anOlderTestIsItsStepsToo() {
        val post = TestSteps()
        for ((ms, state, moved) in listOf(Triple(0L, 1, -1L), Triple(194L, 8, -1L), Triple(200L, 9, 1_000L), Triple(1_200L, 6, 500_000L), Triple(4_200L, 7, 2_000_000L), Triple(4_201L, 2, 2_000_000L))) {
            older(2, state, moved, post = true).let { post.binary(ms * 1000, true, it, it.size) }
        }
        assertEquals(
            listOf("Http_Post_Start: up.example.net", "Http_Post_Connect: 194 ms", "Http_Post_FirstData: 200 ms", "Http_Post_Success: 4.0 Mbit/s, 2.0 MB"),
            post.steps.map { it.text() },
        )
        // The first version tells neither the connection nor the first data, and has −1 for the result.
        val get = TestSteps()
        for ((ms, state, moved) in listOf(Triple(0L, 1, -1L), Triple(1_000L, 4, 500_000L), Triple(2_000L, 5, 1_000_000L), Triple(2_003L, 2, 1_000_000L))) {
            older(1, state, moved, post = false, code = -1).let { get.binary(ms * 1000, false, it, it.size) }
        }
        assertEquals(listOf("Http_Get_Start: up.example.net", "Http_Get_Success: 4.0 Mbit/s, 1.0 MB"), get.steps.map { it.text() })
        older(2, 1, -1, post = true).let { cut -> TestSteps().also { it.binary(0, true, cut, cut.size - 1) } }.let { assertEquals(0, it.steps.size) }
    }

    /** A Shannon frame's fields (0x18): a metric of a cell with nothing in it. */
    private fun shannon(tick: Long): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0x84.toByte(), 3, 0, 0, 0xA1.toByte(), (1 shl 5 or 1).toByte(), 0xF1.toByte()))
        for (b in 0 until 4) out.write((tick shr 8 * b).toInt())
        out.write(ByteArray(64).also { it[0] = 31 })
        return out.toByteArray()
    }

    @Test
    fun theOpenedLogHasTheStepsAndTheChangesAmongItsEvents() = inFolder { dir ->
        assumeFalse(Open.WINDOWS)
        hostReader("efira-sdmread", dir)
        val start = 1_700_000_000_000_000L
        val log = Log("ModuleExynos", start)
        for (i in 0..200) log.record(1, 0x18, start + i * 100_000L, shannon(1_000_000L + i * 32_768L / 10))
        log.record(1, 0x35, start, byteArrayOf(0x42) + """{"event":"subscriptionsChanged","defaultDataSubscriptionId":3,"subscriptions":[{"subscriptionId":3,"simSlotIndex":0}]}""".toByteArray())
        log.record(1, 0x21, start + 4_000_000, json("begin"))
        log.record(1, 0x21, start + 9_000_000, json("end", ", \"cause\": \"user cancel\"", code = -1))
        // After the last reading: not of the log.
        log.record(1, 0x21, start + 90_000_000, json("begin", id = 8))
        // NAS 0x0033, its transaction 5: LTE band 20 alone, and the modem's answer.
        val qmi = "0100000003000000"
        log.record(1, 0x11, start + 6_000_000, hexToBytes(qmi + "00050033000f00" + "17010001" + "1508000000080000000000"))
        log.record(1, 0x11, start + 6_050_000, hexToBytes(qmi + "02050033000700" + "02040000000000"))
        val file = log.write(dir.resolve("a.log"))
        val out = dir.resolve("a.mlog")
        assertNull(Open.make(arrayOf(file.toString(), out.toString(), "--tools", dir.toString()), PrintStream(ByteArrayOutputStream())))
        val assets = File("src/main/assets")
        val session = ModemSession.load(out.toFile(), MessageDecoder { File(assets, it).inputStream() })
        try {
            val said = session.allEvents().filter { it.title == ModemSession.NOTE_TITLE || ModemJournal.SCRIPT_EVENT.matches(it.title) }
            fun at(event: ModemEvent) = (event.at - start / 1000) to "${event.title}: ${event.detail}"
            assertEquals(
                listOf(4_000L to "Http_Get_Start: files.example.net +1", 6_050L to "Forcing: LTE bands 20", 9_000L to "Http_Get_Failure: user cancel"),
                said.map(::at),
            )
            assertTrue(said.all { it.slot == 0 })
        } finally {
            session.close()
        }
    }
}
