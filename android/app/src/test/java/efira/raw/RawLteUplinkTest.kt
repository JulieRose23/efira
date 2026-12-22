package efira.raw

import com.efira.app.modem.Reading
import com.efira.app.modem.asn1.MessageDecoder
import com.efira.app.modem.log.ModemSession
import com.efira.app.modem.qc.DiagStats
import com.efira.app.modem.qc.hexToBytes
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Test

/**
 * A raw Qualcomm log's LTE uplink from the file to the reading: by its PUSCH blocks (0xB139) where they are whole, by the
 * MAC's own count (0xB067) where the recorder kept only a few, with nothing told of blocks that are missing. The log is
 * built in a temporary folder; the reader is the phone's helper, built for the computer.
 */
class RawLteUplinkTest {
    private val start = 1_760_000_000_000L

    /** A .dlf record [u16 length][u16 code][u64 DIAG time][payload] stamped [ms]. */
    private fun ByteArrayOutputStream.log(ms: Long, code: Int, payload: ByteArray) {
        val head = ByteArray(12)
        val n = 12 + payload.size
        val ts = ((ms - 315_964_800_000L) * 4 / 5) shl 16
        head[0] = n.toByte(); head[1] = (n shr 8).toByte()
        head[2] = code.toByte(); head[3] = (code shr 8).toByte()
        for (b in 0 until 8) head[4 + b] = (ts ushr 8 * b).toByte()
        write(head); write(payload)
    }

    private fun ByteArray.u32(at: Int, v: Int) { for (b in 0 until 4) this[at + b] = (v shr 8 * b).toByte() }

    /** 0xB067 with subpacket 0x0B version 4: the bytes granted in the 100 ms before it, and those used. */
    private fun mac(granted: Int, used: Int) = ByteArray(88).also {
        it[0] = 1; it[1] = 1
        it[4] = 0x0B; it[5] = 4; it[6] = 84; it[8] = 1; it[9] = 100
        it.u32(18, granted); it.u32(22, used)
    }

    /** 0xB139 version 161 with one 64QAM block of 10 RBs on the PCell. */
    private fun block(bytes: Int) = ByteArray(108).also {
        it[0] = 161.toByte(); it[2] = 2
        it.u32(12, 10 shl 15)
        it[16] = bytes.toByte(); it[17] = (bytes shr 8).toByte()
        it[44] = 12
    }

    /** The serving cell's levels (0xB193): EARFCN 1700, PCI 113. */
    private val cell = hexToBytes("0101000019309c00a4060000010003000001ffff711000009001000068690100b4b4800c9089150066b546006d0400000555450000202e00626556007ae945" +
        "17740100007ae99517a8b20d0000000000a8020000f5ff0500000000002c002c00000000000000f0da4cb47b022eca1c00e1b50200000000001803030053160000e99f02" +
        "0000000000000000007a010000df1c00007d0d00000000000000000000")

    @Test
    fun theUplinkIsTheModemsOwnCountWhereItsBlocksAreFew() {
        assumeFalse(Open.WINDOWS)
        val dir = Files.createTempDirectory("rawuplink")
        val assets = Open.assets
        try {
            hostReader("efira-qdss", dir)
            // Six seconds with every block, six with one of ten, each second 100 000 bytes granted, 25 000 of them used.
            val raw = ByteArrayOutputStream()
            for (i in 0 until 120) {
                val at = start + i * 100L
                if (i % 5 == 0) raw.log(at + 10, 0xB193, cell)
                if (i < 60 || i % 10 == 5) raw.log(at + 50, 0xB139, block(10_000))
                raw.log(at + 95, 0xB067, mac(10_000, 2_500))
            }
            val input = dir.resolve("a.dlf")
            Files.write(input, raw.toByteArray())
            val out = dir.resolve("a.mlog")
            Open.assets = java.util.function.Function { File("src/main/assets", it).inputStream() }
            assertNull(Open.make(arrayOf(input.toString(), out.toString(), "--tools", dir.toString()), PrintStream(ByteArrayOutputStream())))
            val session = ModemSession.load(out.toFile(), MessageDecoder { File("src/main/assets", it).inputStream() })
            /** The statistics of the log's second [n], told at its end. */
            fun second(n: Int): DiagStats = (session.readingAt(start + (n + 1) * 1000L + 500).first as Reading.Cells).snapshot.sims.single().diag!!
            fun up(of: DiagStats) = of.carriers.single()
            for (second in (1..5).map(::second)) {
                assertFalse(second.lteUpPartial)
                assertEquals(0.8, up(second).ulMbps!!, 0.01)
                assertEquals(10.0, up(second).ulRbs!!, 0.0)
                assertEquals("64QAM", up(second).ulModulation)
                assertEquals(0.8, second.lteLayers!!.macUp, 0.01)
            }
            for (second in (6..10).map(::second)) {
                assertTrue(second.lteUpPartial)
                assertEquals(0.8, up(second).ulMbps!!, 0.01)
                assertNull(up(second).ulRbs)
                assertNull(up(second).ulModulation)
                assertEquals(0.2, second.lteLayers!!.macUp, 0.01)
                assertNotNull(up(second).rsrp)
            }
        } finally {
            Open.assets = assets
            dir.toFile().deleteRecursively()
        }
    }
}
