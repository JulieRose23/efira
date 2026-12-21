package efira.raw

import com.efira.app.modem.CellRole
import com.efira.app.modem.NetworkMode
import com.efira.app.modem.Reading
import com.efira.app.modem.SimRadio
import com.efira.app.modem.SourceKind
import com.efira.app.modem.asn1.MessageDecoder
import com.efira.app.modem.log.ModemSession
import com.efira.app.modem.qc.hexToBytes
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * A .trp without the modem's packets, read from the values its recorder decoded ([TrpValues]): the cells and their
 * figures second by second, the messages at their own time, and nothing of a value that no longer holds. Made-up cells and
 * values, in files built as the recorder's: 8 bytes, then a zlib stream of length-prefixed protobuf that is not closed.
 */
class RecordedValuesTest {
    /** Protobuf, as far as these files go. */
    private class Proto {
        private val out = ByteArrayOutputStream()
        fun varint(v: Long): Proto = apply {
            var x = v
            while (x and 0x7F.inv().toLong() != 0L) { out.write(((x and 0x7F) or 0x80).toInt()); x = x ushr 7 }
            out.write(x.toInt())
        }
        fun number(field: Int, v: Long) = apply { varint(field.toLong() shl 3).varint(v) }
        fun bytes(field: Int, b: ByteArray) = apply { varint((field.toLong() shl 3) or 2).varint(b.size.toLong()); out.write(b) }
        fun text(field: Int, s: String) = bytes(field, s.toByteArray())
        fun inside(field: Int, p: Proto) = bytes(field, p.made())
        fun float(field: Int, v: Float) = apply {
            varint((field.toLong() shl 3) or 5)
            val bits = v.toRawBits()
            for (k in 0 until 4) out.write(bits ushr 8 * k)
        }
        /** A message after its length, as the files hold them. */
        fun next(p: Proto) = apply { p.made().let { varint(it.size.toLong()); out.write(it) } }
        fun made(): ByteArray = out.toByteArray()
    }

    /** The recorder's three files, the values in the order of their times. */
    private class Values {
        private val declarations = ArrayList<Proto>()
        private val tables = LinkedHashMap<String, MutableList<String>>()
        private val data = ArrayList<Pair<Long, Proto>>()
        private val first = HashMap<String, Int>()
        private val enums = HashMap<String, String>()
        private var next = 100

        private fun declare(name: String, table: String? = null, count: Int = 1) {
            first[name] = next
            table?.let { enums[name] = it }
            val p = Proto().text(1, name).number(2, next.toLong()).text(3, name)
            if (table != null) p.inside(5, Proto().text(6, table))
            declarations += p
            next += count
        }

        private val cells = 8
        init {
            for (n in listOf("Radio.ServingSystem.Mcc", "Radio.ServingSystem.Mnc", "Radio.Lte.ServingSystem.Tac", "Device.Identity")) declare(n)
            declare("Radio.ServingSystem.NetworkOperator")
            for (n in listOf("Pci", "Downlink.Earfcn", "CellIdentity.Complete", "Rsrp", "Rsrq", "RsSinr", "Pdsch.Throughput", "Pdsch.NumberOfResourceBlocks", "Pdsch.Bler",
                "Pdsch.ResourceBlockAllocationCount", "Pdsch.TtiAllocationCount")) declare("Radio.Lte.ServingCell[8].$n", count = cells)
            declare("Radio.Lte.ServingCell[8].CellType", "EpsCellType", cells)
            declare("Radio.Lte.ServingCell[8].Band", "EpsBand", cells)
            declare("Radio.Lte.ServingCell[8].Downlink.Bandwidth", "EpsBandwidth", cells)
            declare("Radio.Lte.ServingCell[8].Stream[2].Cqi", count = cells * 2)
            declare("Radio.Lte.ServingCell[8].Pdsch.Stream[2].Mcs", count = cells * 2)
            declare("Radio.Lte.ServingCell[8].Pdsch.Stream[2].Modulation", "Order", cells * 2)
            declare("Radio.Lte.ServingCell[8].Pdsch.Stream[2].Modulation[5].DistributionCountCurrent", count = cells * 10)
            declare("Radio.Lte.ServingCellTotal.Mac.Downlink.Throughput")
            // The message: an event whose own values are declared inside it.
            val parameters = Proto()
            for ((name, table) in listOf("MessageIdentity" to "Identity", "Protocol" to "Protocol", "ChannelType" to "Channel", "DeviceTime" to null, "Payload" to null)) {
                val p = Proto().text(1, "Message.3Gpp.Layer3Message.$name").number(2, (++next).toLong())
                if (table != null) p.inside(5, Proto().text(6, table))
                first["m.$name"] = next
                table?.let { enums["m.$name"] = it }
                parameters.inside(1, p)
            }
            first["message"] = ++next
            declarations += Proto().text(1, "Message.3Gpp.Layer3Message").number(2, next.toLong()).inside(6, Proto().inside(1, parameters))
            next++
        }

        private fun code(table: String, name: String): Long {
            val names = tables.getOrPut(table) { arrayListOf("None") }
            if (name !in names) names += name
            return names.indexOf(name).toLong()
        }

        private fun typed(p: Proto, name: String, value: Any?): Proto = when (value) {
            null -> p
            is Float -> p.float(10, value)
            is Int -> p.number(8, value.toLong())
            is ByteArray -> p.bytes(13, value)
            is String -> enums[name]?.let { p.number(6, code(it, value) shl 1) } ?: p.text(12, value)
            else -> error("$value")
        }

        private fun at(ms: Long) = Proto().inside(1, Proto().number(1, ms / 1000).number(2, ms % 1000 * 1_000_000))

        /** [name]'s value from [ms] on; null when it no longer holds. */
        fun put(ms: Long, name: String, value: Any?, index: Int = 0) = apply {
            data += ms to at(ms).inside(3, typed(Proto().number(1, first.getValue(name).toLong() + index), name, value))
        }

        fun lte(ms: Long, name: String, value: Any?, index: Int = 0) = put(ms, "Radio.Lte.ServingCell[8].$name", value, index)

        fun message(ms: Long, identity: String, protocol: String, channel: String, ofDay: Int, payload: ByteArray) = apply {
            val inside = Proto()
            for ((name, value) in listOf("MessageIdentity" to identity, "Protocol" to protocol, "ChannelType" to channel, "DeviceTime" to ofDay, "Payload" to payload))
                inside.inside(1, typed(Proto().number(1, first.getValue("m.$name").toLong()), "m.$name", value))
            data += ms to at(ms).inside(3, Proto().number(1, first.getValue("message").toLong()).inside(15, inside))
        }

        /** 8 bytes, then the messages packed but the stream not ended, as a recorder that was switched off leaves it. */
        private fun file(messages: List<Proto>): ByteArray {
            val plain = Proto().also { all -> messages.forEach(all::next) }.made()
            val deflater = Deflater().apply { setInput(plain) }
            val out = ByteArrayOutputStream().apply { write(ByteArray(8)) }
            val part = ByteArray(1 shl 16)
            while (true) {
                val n = deflater.deflate(part, 0, part.size, Deflater.SYNC_FLUSH)
                if (n == 0) break
                out.write(part, 0, n)
            }
            deflater.end()
            return out.toByteArray()
        }

        fun files(): Map<String, ByteArray> {
            val data = file(data.sortedBy { it.first }.map { it.second })
            val named = tables.map { (name, rows) -> Proto().text(1, name).also { p -> rows.forEachIndexed { k, row -> p.inside(2, Proto().text(1, row).number(2, k.toLong())) } } }
            return mapOf("declarations.cdf" to file(declarations), "lookuptables.cdf" to file(named), "data.cdf" to data)
        }
    }

    private companion object {
        /** 2026-01-10 11:00:00 UTC, an hour before the phone's 12:00. */
        const val START = 1_768_042_800_000L
        const val IDENTITY = "490154203237518"
        const val CELL = 0x0A1B2C3
        const val NOON = 12 * 3_600_000

        /** A SIB1 of network 262-01 with the cell. */
        fun sib1(): ByteArray {
            val bits = StringBuilder()
            fun put(value: Long, count: Int) { for (i in count - 1 downTo 0) bits.append((value shr i) and 1L) }
            put(0b01, 2); put(0b000, 3); put(0, 1); put(0, 3); put(1, 1)
            for (digit in intArrayOf(2, 6, 2)) put(digit.toLong(), 4)
            put(0, 1); for (digit in intArrayOf(0, 1)) put(digit.toLong(), 4)
            put(1, 1); put(1000, 16); put(CELL.toLong(), 28)
            while (bits.length < 30 * 8) bits.append('0')
            return ByteArray(30) { bits.substring(it * 8, it * 8 + 8).toInt(2).toByte() }
        }
    }

    private fun log(dir: Path, values: Values, vararg more: Pair<String, ByteArray>): Path {
        val file = dir.resolve("drive.trp")
        ZipOutputStream(Files.newOutputStream(file)).use { zip ->
            fun entry(name: String, b: ByteArray) { zip.putNextEntry(ZipEntry(name)); zip.write(b); zip.closeEntry() }
            entry("trp/content.xml", ("<Content><StartTime><Time>2026-01-10T11:00:00Z</Time><UtcOffset>60</UtcOffset></StartTime>" +
                "<StopTime><Time>2026-01-10T11:00:30Z</Time><UtcOffset>60</UtcOffset></StopTime></Content>").toByteArray())
            entry("trp/providers/sp1/serviceprovider.xml", ("<P><Properties><Property><Name>Label</Name><Value>EQ1</Value></Property><Property><Name>ManufacturerModelName</Name>" +
                "<Value>Maker Model</Value></Property><Property><Name>IMEI</Name><Value>$IDENTITY</Value></Property></Properties></P>").toByteArray())
            for ((name, b) in values.files()) entry("trp/providers/sp1/cdf/$name", b)
            for ((name, b) in more) entry(name, b)
        }
        return file
    }

    private fun <T> inFolder(work: (Path) -> T): T {
        val dir = Files.createTempDirectory("recordedvalues")
        try {
            return work(dir)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    private fun open(dir: Path, log: Path, vararg more: String): ModemSession {
        val out = dir.resolve("made.mlog")
        val assets = Open.assets
        Open.assets = java.util.function.Function { File("src/main/assets", it).inputStream() }
        try {
            assertNull(Open.make(arrayOf(log.toString(), out.toString(), *more), PrintStream(ByteArrayOutputStream(), true)))
        } finally {
            Open.assets = assets
        }
        return ModemSession.load(out.toFile(), MessageDecoder { File("src/main/assets", it).inputStream() })
    }

    private fun ModemSession.at(second: Int): Reading.Cells = readingAt(START + second * 1000L + 500).first as Reading.Cells
    private fun ModemSession.sim(second: Int): SimRadio = at(second).snapshot.sims.single()

    /** Ten seconds on a PCell with an SCell; the recorder writes each second's values a second after it. */
    private fun drive(): Values = Values().apply {
        val t = START + 1000
        put(t, "Device.Identity", IDENTITY)
        put(t, "Radio.ServingSystem.Mcc", 262).put(t, "Radio.ServingSystem.Mnc", 1).put(t, "Radio.ServingSystem.NetworkOperator", "Net").put(t, "Radio.Lte.ServingSystem.Tac", 1000)
        lte(t, "CellType", "ServingPrimaryCell").lte(t, "Pci", 51).lte(t, "Downlink.Earfcn", 1300).lte(t, "Band", "Band3").lte(t, "Downlink.Bandwidth", "Bandwidth20MHz").lte(t, "CellIdentity.Complete", CELL)
        lte(t, "CellType", "ServingSecondaryCell", 1).lte(t, "Pci", 77, 1).lte(t, "Downlink.Earfcn", 6300, 1).lte(t, "Band", "Band20", 1).lte(t, "Downlink.Bandwidth", "Bandwidth10MHz", 1)
        for (s in 0 until 10) {
            val at = t + s * 1000L + 100
            lte(at, "Rsrp", -80f - s).lte(at, "Rsrq", -9f).lte(at, "RsSinr", 20f).lte(at, "Stream[2].Cqi", 12)
            // The SCell is measured for six seconds; the recorder goes on listing it.
            if (s < 6) lte(at, "Rsrp", -90f, 1)
            // Data for four seconds; the SCell's rate goes on being written after its RBs stop.
            if (s < 4) {
                lte(at, "Pdsch.Throughput", 40_000f).lte(at, "Pdsch.NumberOfResourceBlocks", 80f).lte(at, "Pdsch.Bler", 5f)
                lte(at, "Pdsch.Stream[2].Mcs", 20).lte(at, "Pdsch.Stream[2].Mcs", 18, 1).lte(at, "Pdsch.Stream[2].Modulation", "Qam256").lte(at, "Pdsch.Stream[2].Modulation", "Qam64", 1)
                lte(at, "Pdsch.Stream[2].Modulation[5].DistributionCountCurrent", 6, 3).lte(at, "Pdsch.Stream[2].Modulation[5].DistributionCountCurrent", 4, 5 + 2)
                lte(at, "Pdsch.NumberOfResourceBlocks", 40f, 1)
                // Its window ended: the recorder takes these back before the next second's.
                lte(at + 700, "Pdsch.NumberOfResourceBlocks", null).lte(at + 700, "Pdsch.Bler", null).lte(at + 700, "Pdsch.NumberOfResourceBlocks", null, 1)
            }
            if (s < 6) lte(at, "Pdsch.Throughput", 10_000f, 1)
        }
    }

    @Test
    fun theCellsAndTheirFiguresAreReadSecondBySecond() = inFolder { dir ->
        val session = open(dir, log(dir, drive()))
        assertEquals("Maker Model", session.meta.device)
        assertEquals(SourceKind.RECORDED, session.at(2).snapshot.source)
        val sim = session.sim(2)
        assertEquals("Net", sim.carrier)
        assertEquals(NetworkMode.LTE_CA, sim.mode)
        val cell = sim.primary!!
        assertEquals(listOf<Any?>("262", 51, 1300, 3, 20_000, 1000, CELL.toLong()), listOf(cell.mcc, cell.pci, cell.arfcn, cell.band, cell.bandwidthKhz, cell.tac, cell.cellId))
        assertEquals(listOf(77), sim.cells.filter { it.role == CellRole.SECONDARY }.map { it.pci })
        val diag = sim.diag!!
        val (first, second) = diag.carriers
        assertEquals(40.0, first.mbps, 0.001)
        assertEquals(80.0, first.rbs!!, 0.001)
        assertEquals(19.0, first.mcs!!, 0.001)
        assertEquals("256QAM", first.modulation)
        assertEquals(listOf(0L, 0L, 4L, 6L, 0L), first.mods)
        assertEquals("two codewords take two layers at least", 2.0, first.layers!!, 0.001)
        assertEquals(12.0, first.cqi0!!, 0.001)
        assertEquals(listOf(2, 10.0), listOf(second.state, second.mbps))
        // LTE's MAC is not counted by this recorder: the carriers' rates together.
        assertEquals(50.0, diag.lteLayers!!.macDown, 0.001)
    }

    @Test
    fun aValueThatNoLongerHoldsIsNone() = inFolder { dir ->
        val session = open(dir, log(dir, drive()))
        // The data has ended, but the SCell's last rate is still written: no rate without RBs.
        val quiet = session.sim(5)
        assertEquals(NetworkMode.LTE, quiet.mode)
        val carriers = quiet.diag!!.carriers
        assertEquals(listOf(0.0, 0.0), carriers.map { it.mbps })
        assertEquals(listOf(null, null), carriers.map { it.rbs })
        assertEquals("configured, not active", 1, carriers[1].state)
        // The SCell is listed, but measured no more.
        assertEquals(listOf(51), session.sim(8).cells.map { it.pci })
        assertEquals(-88.0, session.sim(8).primary!!.rsrp!!, 1.01)
    }

    @Test
    fun aMessageHasItsOwnTimeAndWritesTheNetworkCode() = inFolder { dir ->
        val values = drive()
        // Written a second late; its own time is the phone's local 12:00:03.250.
        values.message(START + 4300, "EpsSystemInformationBlockType1", "EpsRrc", "BcchSch", NOON + 3250, sib1())
        // The blocks the recorder also gives one by one are in the System Information message.
        values.message(START + 4400, "EpsSystemInformationBlock2", "EpsRrc", "BcchSch", NOON + 3300, hexToBytes("0000"))
        val session = open(dir, log(dir, values))
        val message = session.messagesUpTo(0).single()
        assertEquals("System Information Block Type 1", message.name)
        assertEquals(START + 3250, message.at)
        // The recorder has the network code as a number; SIB1 says it has two digits.
        assertEquals("01", session.sim(6).primary!!.mnc)
    }

    @Test
    fun rbsAreCountedWhereTheRecorderCountsEachBlock() = inFolder { dir ->
        val values = drive()
        for (s in 0 until 4) {
            val at = START + 1000 + s * 1000L + 110
            values.put(at, "Radio.Lte.ServingCellTotal.Mac.Downlink.Throughput", 38_000f)
            values.lte(at, "Pdsch.ResourceBlockAllocationCount", 6000).lte(at, "Pdsch.TtiAllocationCount", 100)
        }
        val diag = open(dir, log(dir, values)).sim(2).diag!!
        assertEquals("6000 RBs over 100 subframes, not the last subframe's 80", 60.0, diag.carriers[0].rbs!!, 0.001)
        assertEquals(38.0, diag.lteLayers!!.macDown, 0.001)
    }

    @Test
    fun packetsAreReadBeforeValues() = inFolder { dir ->
        val channel = "trp/providers/sp1/channels/ch1/"
        val file = log(dir, drive(), channel + "serviceproviderchannel.xml" to ("<C><Properties><Property><Name>ChannelCategory</Name><Value>AirInterface</Value></Property>" +
            "<Property><Name>ProducerIdentity</Name><Value>QualcommGenericFrame</Value></Property></Properties></C>").toByteArray(), channel + "channel.log" to ByteArray(64))
        Trp(file, null, true).use { assertEquals(Trp.VALUES, it.phone.vendor) }
        Trp(file, null, false).use { trp -> assertFalse("the packets come first: ${trp.phones}", trp.phones.any { it.vendor == Trp.VALUES }) }
    }

    private val wanted: Set<String>
        get() = (TrpValues::class.java.getDeclaredField("WANTED").apply { isAccessible = true }.get(null) as List<*>).map { it as String }.toSet()

    /** The page sends the elements the converter reads, and no other. */
    @Test
    fun theWebViewerSendsWhatIsRead() {
        val folders = listOf(File("../../viewer")) + File("../../server").listFiles().orEmpty()
        val page = folders.map { File(it, "view.js") }.filter(File::isFile).map(File::readText).firstOrNull { "const TRP_VALUES = {" in it }
        assumeTrue("no web viewer beside the app, or one that reads no values", page != null)
        val list = page!!.substringAfter("const TRP_VALUES = {").substringBefore("\n  };")
        val sent = Regex("'(Radio\\.[^' ]*)':((?:\\s*\\+?\\s*'[^']*')+)").findAll(list).flatMap { group ->
            Regex("'([^']*)'").findAll(group.groupValues[2]).joinToString("") { it.groupValues[1] }.split(' ').map { group.groupValues[1] + it }
        }.toSet()
        assertEquals(wanted.sorted(), sent.sorted())
    }

    @Test
    fun noIdentityIsRead() = inFolder { dir ->
        assertTrue(wanted.none { Regex("Ime|Ims|Iccid|Msisdn|Tmsi|Guti|Supi|Suci|Phone|Serial|Address|Ssid", RegexOption.IGNORE_CASE).containsMatchIn(it) })
        val session = open(dir, log(dir, drive()))
        assertNotNull(session.sim(2).primary)
        assertFalse((1..9).any { IDENTITY in session.at(it).toString() })
    }
}
