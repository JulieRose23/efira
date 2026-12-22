package efira.raw

import java.io.ByteArrayOutputStream
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** A .log of a phone with a 5G modem of its own beside the chip's (module 0xFF): one stream on one clock. */
class FieldTwoModemsTest {
    private val start = 1_565_960_779_000_000L

    private class Log(startUs: Long) {
        private val out = ByteArrayOutputStream()

        init {
            out.write(FieldLog.MAGIC)
            val head = "<root><module><type>ModuleQualcomm</type><index>1</index></module></root>".toByteArray()
            varint(head.size.toLong())
            out.write(head)
            record(0, 0x00, 0, ByteArray(8) { (startUs ushr 8 * it).toByte() })
        }

        private fun varint(v: Long) {
            var x = v
            while (x >= 0x80) { out.write(((x and 0x7F) or 0x80).toInt()); x = x ushr 7 }
            out.write(x.toInt())
        }

        fun record(module: Int, type: Int, us: Long, data: ByteArray) {
            out.write(module); varint(0); varint(us); out.write(type); varint(0)
            varint(data.size.toLong()); out.write(data)
        }

        fun bytes(): ByteArray = out.toByteArray()
    }

    private fun Log.diag(module: Int, code: Int, heardMs: Long, modemMs: Long) {
        val ts = (modemMs - Detect.GPS_EPOCH_MS) * 4 / 5 shl 16
        record(module, 0x10, heardMs * 1000, ByteArray(16).also { b ->
            b[0] = 16; b[2] = code.toByte(); b[3] = (code ushr 8).toByte()
            for (i in 0 until 8) b[4 + i] = (ts ushr 8 * i).toByte()
        })
    }

    /** The log's packets as code to time, ms after the start by the modem's clock. */
    private fun packets(log: Log): List<Pair<Int, Long>> {
        val dir = Files.createTempDirectory("twomodems")
        try {
            val file = Files.write(dir.resolve("a.log"), log.bytes())
            val field = FieldLog.open(file)
            return FieldLog.stream(file, QcPackets.Counter()).use { input ->
                val packets = field.Packets(input)
                generateSequence { packets.next() }.filterNot(QcPackets::marker)
                    .map { Detect.u16(it, 6) to Detect.diagMs(Detect.u64(it, 8)) - start / 1000 }.toList()
            }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun theSecondModemsNrLogsComeOnTheFirstsClock() {
        // The chip's clock is 1 s behind the recorder's, the second modem's 4 s; both take 20–120 ms to the recorder.
        val log = Log(start)
        for (i in 0L until 100) {
            val at = i * 50
            log.diag(1, 0xB193, at + 20 + i % 3 * 50, start / 1000 + at - 1000)
            log.diag(0xFF, 0xB97F, at + 45 + i % 2 * 70, start / 1000 + at + 25 - 4000)
        }
        val made = packets(log)
        assertEquals(200, made.size)
        val nr = made.filter { it.first == 0xB97F }.map { it.second }
        assertEquals(100, nr.size)
        for ((i, ms) in nr.withIndex()) assertEquals(i * 50L + 25 - 1000, ms, 6)
        // None is handed on before the chip's logs of its time.
        var chip = Long.MIN_VALUE
        for ((code, ms) in made.dropLast(4)) if (code == 0xB193) chip = maxOf(chip, ms) else assertTrue("$ms after $chip", ms <= chip)
    }

    @Test
    fun itsClockMayBeSetAndASingleWrongTimeIsNot() {
        val log = Log(start)
        for (i in 0L until 400) {
            val at = i * 50
            log.diag(1, 0xB193, at + 20, start / 1000 + at)
            // Set back by 2 s after 10 s; before that, one log from a year ahead.
            val off = if (i < 200) 0 else -2000
            log.diag(0xFF, 0xB887, at + 25, if (i == 100L) start / 1000 + 31_536_000_000 else start / 1000 + at + 5 + off)
        }
        val nr = packets(log).filter { it.first == 0xB887 }.map { it.second }
        assertEquals(400, nr.size)
        for (i in 0 until 200) assertEquals("log $i", i * 50L + 5, nr[i], 25)
        for (i in 300 until 400) assertEquals("log $i", i * 50L + 5, nr[i], 25)
        assertTrue(nr.all { it <= 400 * 50 })
    }

    @Test
    fun onlyNrLogsAreTakenOfTheSecondModem() {
        val log = Log(start)
        log.diag(0xFF, 0xB97F, 5, start / 1000)            // before the first modem's clock is known
        log.diag(1, 0xB193, 20, start / 1000)
        log.diag(0xFF, 0x1FFB, 25, start / 1000 + 900_000_000_000)
        log.diag(0xFF, 0xB0C0, 26, start / 1000)
        log.diag(0xFF, 0xC000, 27, start / 1000)
        log.diag(0xFF, 0xB800, 30, start / 1000 + 5)
        assertEquals(listOf(0xB193, 0xB800), packets(log).map { it.first })
    }

    private fun assertEquals(expected: Long, actual: Long, within: Long) = assertEquals("", expected, actual, within)

    private fun assertEquals(what: String, expected: Long, actual: Long, within: Long) =
        assertTrue("$what: $actual, not $expected ± $within", kotlin.math.abs(actual - expected) <= within)
}
