package com.efira.app.modem.log

import com.efira.app.modem.CellRole
import com.efira.app.modem.NciSplit
import com.efira.app.modem.NetworkMode
import com.efira.app.modem.RadioCell
import com.efira.app.modem.RadioSnapshot
import com.efira.app.modem.Rat
import com.efira.app.modem.SimRadio
import com.efira.app.modem.SourceKind
import com.efira.app.modem.asn1.NestedNas
import com.efira.app.modem.qc.DiagCarrier
import com.efira.app.modem.qc.DiagGprs
import com.efira.app.modem.qc.DiagGsm
import com.efira.app.modem.qc.GprsTbf
import com.efira.app.modem.qc.GsmDedicatedChannel
import com.efira.app.modem.qc.GsmFrequency
import com.efira.app.modem.qc.GsmReselection
import com.efira.app.modem.qc.GsmSpeech
import com.efira.app.modem.qc.GsmTimeslotChannel
import com.efira.app.modem.qc.DiagLteNeighbour
import com.efira.app.modem.qc.DiagNrCarrier
import com.efira.app.modem.qc.DiagNrNeighbour
import com.efira.app.modem.qc.DebugCarrier
import com.efira.app.modem.qc.DebugDrx
import com.efira.app.modem.qc.DebugIms
import com.efira.app.modem.qc.DiagStats
import com.efira.app.modem.qc.ModemDebug
import com.efira.app.modem.qc.L3
import com.efira.app.modem.qc.L3Message
import com.efira.app.modem.qc.QcDecode
import com.efira.app.modem.qc.QcLogRaw
import com.efira.app.modem.qc.ShellLogs
import com.efira.app.modem.qc.toJson
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import kotlin.random.Random

/** AnonymousLog: what the anonymous copy of a log keeps and what it must drop. Made-up data. */
class AnonymousLogTest {
    private val folder = Files.createTempDirectory("anonymous-log").toFile().apply { deleteOnExit() }
    private val stats = """{"ms":1000,"carriers":[{"slot":0,"earfcn":1300,"pci":429,"band":3,"bw":20.0,"rsrp":-97.5,"sinr":12.25,"tb":40,"mbps":12.5,"rank":2,"mod":"64QAM"}],""" +
        """"nr":[{"cc":0,"pcell":true,"pci":748,"arfcn":641760,"tb":10,"mbps":30.0,"ul_mbps":4.0,"ul_bler":10.0,"rsrp":-111.2}],"nr_nb":[[641760,235,3,-117.1,-12.4]],"lte_nb":[[3050,146,-119.0,-12.0,2.0]]}"""

    private fun lte(enb: Int, sector: Int, pci: Int, tac: Int = 1498, role: CellRole = CellRole.PRIMARY) = RadioCell(
        rat = Rat.LTE, role = role, mcc = "262", mnc = "01", tac = tac, cellId = enb * 256L + sector, pci = pci, arfcn = 1300, band = 3, bandwidthKhz = 20_000,
        rsrp = -97.0, rsrq = -11.0, sinr = 12.5, cqi = 11, timingAdvance = 7,
    )

    private fun reading(at: Long, vararg cells: RadioCell, carrier: String = "Mum's SIM") = CellsRecord(
        RadioSnapshot(SourceKind.SHANNON, at, listOf(SimRadio(17, 0, carrier, NetworkMode.LTE, cells.toList(), limited = true))), mapOf(0 to stats),
    ).let { CellsRecord(it.snapshot.withStats(it.stats), it.stats) }

    private fun log(vararg records: LogRecord): File = File(folder, "Home, Example Street.mlog").also { file ->
        LogWriter(file, LogMeta(1_780_000_000_000, "test", "Maker Model", 37, "Europe/Berlin", chip = "Chip")).use { writer ->
            val builder = ChunkBuilder()
            records.forEach(builder::add)
            writer.seal(builder.seal()!!.pack())
        }
    }

    private fun copy(source: File, random: Random = Random(7)): Pair<OpenedLog, List<LogRecord>> {
        val target = File(folder, "copy-${random.nextInt()}.mlog")
        AnonymousLog.make(source, target, RrcMaskTest.decoder, random)
        val opened = LogFormat.open(target)
        return opened to opened.chunks.flatMap { LogFormat.records(target, it) }
    }

    private val at = 1_780_000_000_000

    @Test
    fun onlyWhatIsKnownToBeSafeGoesIn() {
        val source = log(
            PlaceRecord(at, 52.5200066, 13.4049540),
            reading(at + 500, lte(105005, 0, 429), lte(105006, 1, 55, role = CellRole.NEIGHBOUR)),
            SignalRecord(QcLogRaw(1, at + 600, 1, L3.LTE_RRC, ByteArray(40) { it.toByte() })),
            RawsRecord(at + 700, "1.0", "{}", listOf(RawLog(0xB0C0, 1, listOf(RawPacket(at, 1, 4, byteArrayOf(1, 2, 3, 4)))))),
            AppRecord(at + 800, -1, "could not read /sdcard/home"),
            AppRecord(at + 900, 0, "Http_Get_Start: https://my.server/file"),
            NoteRecord(at + 1_000, 0, "Cell lock 1300/429, 1300/55 — no answer"),
            NoteRecord(at + 1_100, 0, "UE capability file my home.bin: on"),
        )
        val (opened, records) = copy(source)
        assertEquals(listOf("CellsRecord", "AppRecord", "NoteRecord"), records.map { it.javaClass.simpleName })
        assertEquals("Http_Get_Start", (records[1] as AppRecord).text)
        assertTrue(opened.meta.anonymous)
        assertEquals("UTC", opened.meta.zone)
        assertEquals("Maker Model", opened.meta.device)
        // Dates are shifted; intervals between records are kept.
        assertEquals(AnonymousLog.BEGINNING, opened.meta.startedAt)
        assertEquals(AnonymousLog.BEGINNING + 500, records[0].at)
        assertEquals(400L, records[1].at - records[0].at)
        // The lock note names the cells' new PCIs and drops the failure reason.
        val (first, second) = (records[0] as CellsRecord).snapshot.sims.single().cells
        assertEquals("Cell lock 1300/${first.pci}, 1300/${second.pci}", (records[2] as NoteRecord).text)
    }

    /** A Shannon LTE RRC item: channel, direction, length, message (and any trailing bytes). */
    private fun shannon(at: Long, channel: Int, up: Boolean, pdu: ByteArray, after: ByteArray = ByteArray(0)) =
        SignalRecord(QcLogRaw(3, at, 1, 0x6252, byteArrayOf(channel.toByte(), if (up) 1 else 0, pdu.size.toByte(), 0) + pdu + after))

    /** A Snapdragon LTE RRC log: a version 27 header with [pci], [earfcn] and other fields, then the message. */
    private fun snapdragon(at: Long, pci: Int, earfcn: Int, pdu: ByteArray): SignalRecord {
        fun u16(value: Int) = byteArrayOf(value.toByte(), (value shr 8).toByte())
        val head = byteArrayOf(0x1b, 0x10, 0x10, 0x0f, 0x71, 0x72) + u16(pci) + u16(earfcn) + u16(0) + byteArrayOf(0x73, 0x74, 9, 0x75, 0x76, 0x77, 0x78) + u16(pdu.size)
        return SignalRecord(QcLogRaw(4, at, 1, L3.LTE_RRC, head + pdu))
    }

    @Test
    fun rrcMessagesStayUnderABareHeader() {
        val nas = byteArrayOf(0x27, 1, 2, 3, 4, 5, 6, 7)
        val source = log(
            shannon(at - 60_000, 1, up = false, RrcMaskTest.paging(0x60, 0xD61E2AE9)),
            reading(at, lte(105005, 2, 429)),
            shannon(at + 100, 4, up = true, RrcMaskTest.report(429, 105005 * 256L + 2, 1498), after = byteArrayOf(9, 9, 9)),
            snapdragon(at + 200, 429, 1300, RrcMaskTest.transfer(nas)),
            SignalRecord(QcLogRaw(5, at + 300, 1, L3.LTE_EMM_IN, byteArrayOf(1, 2, 3, 4) + nas)),
            // One that does not decode, and an Android event.
            shannon(at + 400, 4, up = false, RrcMaskTest.transfer(nas).copyOf(5)),
            SignalRecord(QcLogRaw(6, at + 500, 1, ShellLogs.CODE_EVENT, "{}".toByteArray())),
        )
        val (opened, records) = copy(source)
        assertEquals(listOf("SignalRecord", "CellsRecord", "SignalRecord", "SignalRecord", "SignalRecord"), records.map { it.javaClass.simpleName })
        // Time starts at the message that precedes the readings.
        assertEquals(listOf(0L, 60_000L, 60_100L, 60_200L, 60_300L), records.map { it.at - AnonymousLog.BEGINNING })
        assertEquals(AnonymousLog.BEGINNING + 60_000, opened.meta.startedAt)
        val cell = (records[1] as CellsRecord).snapshot.sims.single().cells.single()
        val (report, transfer, emm) = records.takeLast(3).map { QcDecode.log((it as SignalRecord).raw) as L3Message }
        val tree = RrcMaskTest.decoder.decode(report)!!
        with(RrcMaskTest) {
            assertEquals(cell.pci.toString(), tree.find("physCellId")!!.value)
            assertEquals(cell.cellId, tree.find("cellIdentity")!!.number())
            assertEquals(cell.tac!!.toLong(), tree.find("trackingAreaCode")!!.number())
        }
        // Trailing bytes are dropped, and the header keeps only what decoding needs.
        assertEquals(4 + report.pdu.size, (records[2] as SignalRecord).raw.payload.size)
        assertEquals(cell.pci, transfer.pci)
        assertEquals(1300, transfer.arfcn)
        assertEquals("DL Information Transfer", transfer.name)
        // A ciphered NAS message keeps its header and is zero-filled to its length.
        assertTrue(emm.pdu.contentEquals(byteArrayOf(0x27, 0, 0, 0, 0, 5, 0, 0)))
        val payload = (records[3] as SignalRecord).raw.payload
        for (byte in 0x71..0x78) assertFalse(byte.toByte() in payload)
    }

    /** A modem's own events carry no identity: a paging it passed on without the message, an access's delay. */
    @Test
    fun aModemsWordOfAPagingAndADelayIsCopied() {
        val events = listOf(0x9133 to byteArrayOf(2, 0, 0xC4.toByte(), 3, 7, 0, 1, 1, 0, 0, 0, 0), 0x9128 to """{"ms":20,"nr":true}""".toByteArray())
        val source = log(reading(at, lte(105005, 2, 429)), *events.map { (code, bytes) -> SignalRecord(QcLogRaw(6, at + 100, 1, code, bytes)) }.toTypedArray())
        val copied = copy(source).second.filterIsInstance<SignalRecord>().map { it.raw }
        assertEquals(events.map { it.first }, copied.map { it.code })
        assertTrue(copied[0].payload.contentEquals(events[0].second))
        assertEquals("Paging", (QcDecode.log(copied[0]) as L3Message).name)
    }

    @Test
    fun aPagingEventKeepsOnlyTheBytesLaidOut() {
        // Version 2 with one record; version 1 with two. Bytes no layout names are 0x5A, and two follow the records.
        val two = byteArrayOf(2, 0x5A, 0xC4.toByte(), 3, 7, 0, 1, 1, 1, 0x5A, 0x5A, 0x5A, 0x5A, 0x5A)
        val one = byteArrayOf(1, 1, 2, 0x5A, 0, 0x5A, 0x5A, 0x5A, 1, 0x5A, 0x5A, 0x5A, 0x5A, 0x5A)
        val source = log(reading(at, lte(105005, 2, 429)), *listOf(two, one).map { SignalRecord(QcLogRaw(6, at + 100, 1, 0x9133, it)) }.toTypedArray())
        val copied = copy(source).second.filterIsInstance<SignalRecord>().map { it.raw.payload }
        assertTrue(copied[0].contentEquals(byteArrayOf(2, 0, 0xC4.toByte(), 3, 7, 0, 1, 1, 1, 0, 0, 0)))
        assertTrue(copied[1].contentEquals(byteArrayOf(1, 1, 2, 0, 0, 0, 0, 0, 1, 0, 0, 0)))
        assertEquals(com.efira.app.modem.mtk.MtkSignal.pagingFields(two)?.text(), com.efira.app.modem.mtk.MtkSignal.pagingFields(copied[0])?.text())
        assertEquals(com.efira.app.modem.mtk.MtkSignal.pagingFields(one)?.text(), com.efira.app.modem.mtk.MtkSignal.pagingFields(copied[1])?.text())
    }

    @Test
    fun aMessageLoggedProtectedAndPlainIsCopiedOnce() {
        fun bytes(hex: String) = hex.replace(" ", "").chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        // Identity Response with a test IMSI (001010123456789), logged after security header 2 (MAC 11223344, sequence 5)
        // and plain: by a Snapdragon's protected and plain logs, and by a Shannon's NAS items.
        val response = bytes("07 56 08 09 10 10 10 32 54 76 98")
        val secured = bytes("27 11 22 33 44 05") + response
        fun item(number: Long, after: Long, nas: ByteArray) = SignalRecord(QcLogRaw(number, at + after, 1, 0x625A, byteArrayOf(1, nas.size.toByte(), 0, 0) + nas))
        val source = log(
            reading(at, lte(105005, 2, 429)),
            SignalRecord(QcLogRaw(5, at + 100, 1, L3.LTE_EMM_OUT, byteArrayOf(1, 9, 5, 0) + response)),
            SignalRecord(QcLogRaw(6, at + 101, 1, L3.LTE_EMM_PROT_OUT, byteArrayOf(1, 9, 5, 0) + secured)),
            item(7, 2_000, secured),
            item(8, 2_001, response),
        )
        val raws = copy(source).second.drop(1).map { (it as SignalRecord).raw }
        assertEquals(listOf(L3.LTE_EMM_OUT, 0x625A), raws.map { it.code })
        val digits = bytes("32 54 76 98").toList()
        for (raw in raws) assertFalse(raw.payload.toList().windowed(digits.size).any { it == digits })
        val (plain, item) = raws.map { QcDecode.log(it) as L3Message }
        assertEquals("Identity Response", plain.name)
        assertNull(plain.security)
        // The Shannon item kept its security header, MAC and sequence number zeroed, and reads back as the same row.
        assertEquals("Identity Response", item.name)
        assertEquals(listOf(0x27, 0, 0, 0, 0, 0), item.security!!.map { it.toInt() and 0xFF })
        assertEquals(response.size, item.pdu.size)
        assertEquals("integrity protected and ciphered", RrcMaskTest.decoder.decode(item)!!.children.first { it.name == "securityHeaderType" }.value)
    }

    @Test
    fun aSnapdragons5gNasReadsAndNamesNobody() {
        fun nas(after: Long, code: Int, hex: String) = hex.replace(" ", "").chunked(2).map { it.toInt(16).toByte() }.toByteArray()
            .let { SignalRecord(QcLogRaw(after, at + after, 1, code, byteArrayOf(1, 0, 0, 0, 15, 4, 0) + it)) }
        val source = log(
            reading(at, lte(105005, 2, 429)),
            nas(100, L3.NR_MM_OUT, "7e 00 4c 10 00 07 f4 6120 c602f1c7"),
            nas(200, L3.NR_MM_IN, "7e 00 42 01 01 77 00 0b f2 62f220 ea 6120 c602f1c7 54 07 00 62f220 001234"),
            nas(300, L3.NR_SM_IN, "2e 01 01 c2 11 0006 01 0003 310101 06 06 0032 06 0020 29 05 01 0a0b0c0d"),
        )
        val raws = copy(source).second.drop(1).map { (it as SignalRecord).raw }
        val messages = raws.map { QcDecode.log(it) as L3Message }
        assertEquals(listOf("Service Request", "Registration Accept", "PDU Session Establishment Accept"), messages.map { it.name })
        val (service, accept, session) = messages.map { RrcMaskTest.decoder.decode(it)!! }
        with(RrcMaskTest) {
            assertEquals(accept.find("guti")!!.find("tmsi")!!.value, service.find("sTmsi")!!.find("tmsi")!!.value)
            assertNotEquals("c602f1c7", service.find("sTmsi")!!.find("tmsi")!!.value)
            assertEquals("0.0.0.0", session.find("ipv4")!!.value)
        }
        // The header unchanged, the message at its original length.
        assertEquals(listOf(13, 28, 27), messages.map { it.pdu.size })
        for (raw in raws) assertTrue(raw.payload.copyOf(7).contentEquals(byteArrayOf(1, 0, 0, 0, 15, 4, 0)))
    }

    @Test
    fun the3gBroadcastNamesTheCellTheReadingsDo() {
        fun block(number: Int, pdu: ByteArray) = SignalRecord(QcLogRaw(8, at + 100, 1, L3.WCDMA_RRC_LOG, byteArrayOf(0x89.toByte(), 7, (pdu.size + 1).toByte(), 0, 0x9C.toByte(), 0x29, 100, 0, number.toByte()) + pdu))
        // SysInfoType3: RNC 0x2AF, C-ID 0x37BD; SysInfoType1: LAC 0x1234.
        val cell = 0x2AF37BDL
        val third = byteArrayOf(0x0A, 0xBC.toByte(), 0xDE.toByte(), 0xF4.toByte()) + ByteArray(20)
        val first = byteArrayOf(0x04, 0x48, 0xD0.toByte()) + ByteArray(20)
        val records = copy(log(
            reading(at, RadioCell(rat = Rat.WCDMA, role = CellRole.PRIMARY, mcc = "262", mnc = "01", tac = 0x1234, cellId = cell, pci = 100, arfcn = 10652)), block(3, third), block(1, first),
        )).second
        val serving = (records[0] as CellsRecord).snapshot.sims.single().cells.single()
        assertNotEquals(cell, serving.cellId)
        val messages = records.drop(1).map { QcDecode.log((it as SignalRecord).raw) as L3Message }
        assertEquals(listOf("SysInfoType 3", "SysInfoType 1"), messages.map { it.name })
        with(RrcMaskTest) {
            assertEquals(serving.cellId, decoder.decode(messages[0])!!.find("cellIdentity")!!.number())
            assertEquals(serving.tac.toString(), decoder.decode(messages[1])!!.find("cn-CommonGSM-MAP-NAS-SysInfo")!!.find("lac")!!.value)
        }
        assertEquals(listOf(serving.pci, 10652), listOf(messages[0].pci, messages[0].arfcn))
        // A 0x412F channel 0x8A System Information Container masks its contained MIB/SIB1/SIB3 identities and keeps the 0x44 byte.
        val containerRaw = "8a288900bf29d700440041c4240192b86e03d0d858449c464604004f92468427802440c0420fc66ce0068953610f004a0a1b2c310b6b4023030020cafffffab088012a80d03a00ff03fffc1210f0290c0a8018000c8df2b15e6107f000003f5bca67032024789016640802008800c0445cac401ac2409b202018022198007886016db1a004308940b23085e8000c050000"
            .chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val maskedContainer = copy(log(
            reading(at, RadioCell(rat = Rat.WCDMA, role = CellRole.PRIMARY, mcc = "424", mnc = "03", tac = 0x2468, cellId = 0x0A1B2C3L, pci = 215, arfcn = 10687)),
            SignalRecord(QcLogRaw(9, at + 100, 1, L3.WCDMA_RRC_LOG, containerRaw)),
        )).second
        val maskedCell = (maskedContainer[0] as CellsRecord).snapshot.sims.single().cells.single()
        val maskedMsg = QcDecode.log((maskedContainer[1] as SignalRecord).raw) as L3Message
        assertEquals("System Information Container", maskedMsg.name)
        assertEquals(maskedCell.pci, maskedMsg.pci)
        with(RrcMaskTest) {
            val tree = decoder.decode(maskedMsg)!!
            fun part(name: String) = tree.children.first { it.name == name }
            assertEquals(maskedCell.cellId, part("sysInfoType3").find("cellIdentity")!!.number())
            assertEquals(maskedCell.tac.toString(), part("sysInfoType1").find("cn-CommonGSM-MAP-NAS-SysInfo")!!.find("lac")!!.value)
        }
    }

    @Test
    fun the2gMessagesComeUnderTheirHeads() {
        fun shared(kind: Int, body: String) = body.chunked(2).map { it.toInt(16).toByte() }.toByteArray().let { SignalRecord(QcLogRaw(9, at + 100, 1, 0x6103, byteArrayOf(kind.toByte(), 1, 2, it.size.toByte(), 0) + it)) }
        val records = copy(log(
            reading(at, RadioCell(rat = Rat.GSM, role = CellRole.PRIMARY, mcc = "262", mnc = "01", tac = 0x3727, cellId = 0xCCAD, pci = 29, arfcn = 24)),
            shared(0x20, "49061bccad62f2103727c8001e556544a400004e252b2b"), shared(0x21, "47942b2b2b2b2b2b2b2b2b2b2b2b2b2b2b2b2b2b2b2b2b"), shared(0x01, "050462f220"),
        )).second
        val serving = (records[0] as CellsRecord).snapshot.sims.single().cells.single()
        val messages = records.drop(1).map { QcDecode.log((it as SignalRecord).raw) as L3Message }
        assertEquals(listOf("System Information Type 3", "Packet Downlink Dummy Control Block", "Location Updating Reject"), messages.map { it.name })
        with(RrcMaskTest) {
            val broadcast = decoder.decode(messages[0])!!
            assertEquals(serving.cellId.toString(), broadcast.find("cellIdentity")!!.value)
            assertEquals("262-01 LAC ${serving.tac}", broadcast.find("locationAreaIdentification")!!.value)
        }
    }

    @Test
    fun aMessageWithACellsNumberAnywhereInItStaysOut() {
        val message = shannon(at + 100, 4, up = true, RrcMaskTest.report(429, 105005 * 256L + 2, 1498))
        val kept = (copy(log(reading(at, lte(105005, 2, 429)), message)).second[1] as SignalRecord).raw.payload
        // A cell whose identity matches the first 28 bits kept from the message: the message is dropped.
        val unlucky = Octets.get(kept, 0, 28)
        val log = log(reading(at, lte(105005, 2, 429), lte((unlucky shr 8).toInt(), (unlucky and 0xFF).toInt(), 55)), message)
        assertEquals(listOf("CellsRecord"), copy(log).second.map { it.javaClass.simpleName })
    }

    /** A Snapdragon 5G NAS message ([hex]) [after] ms after the start. */
    private fun nas(after: Long, code: Int, hex: String) = hex.replace(" ", "").chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        .let { SignalRecord(QcLogRaw(after, at + after, 1, code, byteArrayOf(1, 0, 0, 0, 15, 4, 0) + it)) }

    @Test
    fun aMessageNestedWithoutEndLeavesTheCopyWhole() {
        fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
        val source = log(
            reading(at, lte(105005, 2, 429)),
            nas(100, L3.NR_MM_IN, hex(NestedNas.payloads(2000))),
            nas(200, L3.NR_MM_IN, hex(NestedNas.sessionTransports(2000))),
            nas(300, L3.NR_MM_OUT, hex(NestedNas.containers(2000))),
        )
        var records = emptyList<LogRecord>()
        NestedNas.onSmallStack { records = copy(source).second }
        assertEquals(listOf("CellsRecord", "SignalRecord", "SignalRecord", "SignalRecord"), records.map { it.javaClass.simpleName })
        val raws = records.drop(1).map { (it as SignalRecord).raw }
        assertEquals(listOf("DL NAS Transport", "DL NAS Transport", "Registration Request"), raws.map { (QcDecode.log(it) as L3Message).name })
        // After the header, every octet of what the decoder leaves as bytes is zero: the multiple payloads, the 5GMM
        // message given as N1 SM information, the NAS message container of the contained registration request.
        for ((raw, from) in raws.zip(listOf(6, 6, 20))) assertTrue(raw.payload.drop(7 + from).all { it == 0.toByte() })
        for (raw in raws) assertNull(SignalMask(RrcMaskTest.decoder, KnownIds()).leak(raw, BitScan(emptyMap())))
    }

    @Test
    fun aDataNetworksNameForThePhoneLeavesNoTrace() {
        val nai = "alice.smith@corp-vpn.example".toByteArray()
        val request = "2e 05 01 c1 ffff 91 a1 39 %02x %s".format(nai.size, nai.joinToString("") { "%02x".format(it) })
        val transport = "7e 00 67 01 %04x %s 12 05 81".format(request.replace(" ", "").length / 2, request)
        val messages = listOf(nas(100, L3.NR_SM_OUT, request), nas(200, L3.NR_MM_OUT, transport))
        val source = log(reading(at, lte(105005, 2, 429)), *messages.toTypedArray())
        val raws = copy(source).second.drop(1).map { (it as SignalRecord).raw }
        assertEquals(2, raws.size)
        fun holds(payload: ByteArray) = (0..payload.size - nai.size).any { at -> nai.indices.all { payload[at + it] == nai[it] } }
        for (raw in raws) {
            assertFalse(holds(raw.payload))
            val tree = RrcMaskTest.decoder.decode(QcDecode.log(raw) as L3Message)!!
            with(RrcMaskTest) { assertEquals("0".repeat(2 * nai.size), tree.find("dnSpecificIdentity")!!.value) }
        }
        // The copy's own check finds the identity in the messages as they were.
        for (message in messages) assertEquals("bytes that were to be empty", SignalMask(RrcMaskTest.decoder, KnownIds()).leak(message.raw, BitScan(emptyMap())))
    }

    @Test
    fun aMessageWithThePhonesOwnNumbersAnywhereInItStaysOut() {
        val message = shannon(at + 100, 4, up = true, RrcMaskTest.report(429, 105005 * 256L + 2, 1498))
        val kept = (copy(log(reading(at, lte(105005, 2, 429)), message)).second[1] as SignalRecord).raw.payload
        // 32 bits kept from the message happen to equal the UE's TMSI (from a 5G GUTI) or its session's address.
        val unlucky = "%08x".format(Octets.get(kept, 0, 32))
        val accept = nas(200, L3.NR_MM_IN, "7e 00 42 01 01 77 00 0b f2 62f220 ea 6120 $unlucky 54 07 00 62f220 001234")
        val session = nas(200, L3.NR_SM_IN, "2e 01 01 c2 11 0006 01 0003 310101 06 06 0032 06 0020 29 05 01 $unlucky")
        for (own in listOf(accept, session)) {
            assertEquals(listOf("CellsRecord", "SignalRecord"), copy(log(reading(at, lte(105005, 2, 429)), message, own)).second.map { it.javaClass.simpleName })
        }
        // With other numbers the message stays.
        val other = nas(200, L3.NR_MM_IN, "7e 00 42 01 01 77 00 0b f2 62f220 ea 6120 c602f1c7 54 07 00 62f220 001234")
        assertEquals(3, copy(log(reading(at, lte(105005, 2, 429)), message, other)).second.size)
    }

    @Test
    fun thePhonesNumbersAreLookedForAsMessagesWriteThem() {
        fun bytes(hex: String) = hex.replace(" ", "").chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val scan = BitScan(KnownIds().apply { identity("262019876543210") }.patterns(emptySet()))
        // NAS BCD (first digit beside the type), ASN.1 digits (four bits each, any bit offset), a SUCI's own part.
        assertTrue(scan.finds(bytes("17 08 29 26 10 89 67 45 23 01")))
        assertTrue(scan.finds(bytes("a0 26 20 19 87 65 43 21 0c")))
        assertTrue(scan.finds(bytes("01 62 f2 10 f0 ff 00 00 89 67 45 23 01")))
        // Zeroed, or a different number.
        assertFalse(scan.finds(bytes("17 08 09 00 00 00 00 00 00 00")))
        assertFalse(scan.finds(bytes("17 08 29 26 10 89 67 45 23 02")))
        // Too short to identify anyone.
        assertTrue(KnownIds().apply { identity("12345678") }.patterns(emptySet()).isEmpty())
        // An address the network gives every UE (::2) identifies nobody and would match the end of any zeroed field.
        assertTrue(KnownIds().apply { address(bytes("0000000000000002")) }.patterns(emptySet()).isEmpty())
        assertEquals(setOf(64), KnownIds().apply { address(bytes("2a1b3c4d5e6f7081")) }.patterns(emptySet()).keys)
    }

    /** Android-only cell figures go into the copy too: timing advance in µs and the SINR-reported flag. */
    @Test
    fun aCellReadWithoutTheModemKeepsItsOwnFigures() {
        val cell = lte(105005, 0, 429).copy(timingAdvance = null, timingAdvanceUs = 31, sinrReported = true)
        val told = reading(at, cell).let { CellsRecord(it.snapshot.copy(sims = it.snapshot.sims.map { sim -> sim.copy(carriers = 3) }), it.stats) }
        val sim = (copy(log(told)).second.single() as CellsRecord).snapshot.sims.single()
        val copied = sim.cells.single()
        assertEquals(31, copied.timingAdvanceUs)
        assertTrue(copied.sinrReported)
        assertNull(copied.timingAdvance)
        assertEquals(3, sim.carriers)
    }

    @Test
    fun identitiesAreReplacedAndTheRestStays() {
        val source = log(reading(at, lte(105005, 0, 429)), reading(at + 1_000, lte(105005, 2, 55)), reading(at + 2_000, lte(1, 0, 429, tac = 1)))
        val sims = copy(source).second.map { (it as CellsRecord).snapshot.sims.single() }
        val (one, two, three) = sims.map { it.cells.single() }
        // Cells of one station stay together with their local cell numbers; a different station stays different.
        assertEquals(one.enb, two.enb)
        assertEquals(listOf(0, 2), listOf(one.localCell, two.localCell))
        assertNotEquals(one.enb, three.enb)
        assertEquals(one.pci, three.pci)
        assertNotEquals(one.tac, three.tac)
        // No issued number equals one from the log: neither the eNB nor the TAC.
        for (cell in listOf(one, two, three)) {
            assertFalse(cell.enb in listOf(105005, 1))
            assertFalse(cell.tac in listOf(1498, 1))
        }
        assertEquals("262-01", sims[0].carrier)
        assertEquals(1, sims[0].subscriptionId)
        assertTrue(sims[0].limited)
        val kept = lte(105005, 0, 429)
        assertEquals(kept.copy(tac = null, cellId = null, pci = null), one.copy(tac = null, cellId = null, pci = null))
        // The diagnostics name the cells the same way.
        val diag = sims[0].diag!!
        assertEquals(one.pci, diag.carriers.single().pci)
        assertEquals(-97.5, diag.carriers.single().rsrp!!, 0.0)
        assertNotNull(diag.nr.single())
    }

    @Test
    fun cellsOfOneGnbStayItsCells() {
        // Four 24-bit gNBs with two cells each: the gNB ID length shows in the NCIs themselves.
        val ncis = listOf(0x401231L, 0x401232L, 0x401235L, 0x40123EL).flatMap { gnb -> listOf(11L, 21L).map { (gnb shl 12) or it } }
        val source = log(reading(at, *Array(ncis.size) { RadioCell(rat = Rat.NR, role = CellRole.PRIMARY, mcc = "262", mnc = "02", cellId = ncis[it], pci = 100 + it) }))
        val cells = (copy(source).second.single() as CellsRecord).snapshot.sims.single().cells.map { it.cellId!! }
        for (bits in NciSplit.LENGTHS) {
            assertEquals(4, cells.map { NciSplit.gnb(it, bits) }.toSet().size)
            for (pair in cells.chunked(2)) assertEquals(1, pair.map { NciSplit.gnb(it, bits) }.toSet().size)
        }
    }

    @Test
    fun twoCopiesHaveNothingInCommon() {
        val source = log(reading(at, *Array(40) { lte(105000 + it, 0, it * 12) }))
        val codes = listOf(1, 2).map { seed -> (copy(source, Random(seed)).second.single() as CellsRecord).snapshot.sims.single().cells.map { it.pci } }
        assertNotEquals(codes[0], codes[1])
        assertEquals(40, codes[0].toSet().size)
    }

    @Test
    fun aCountThatHappensToBeACellGoesWithoutItsReadingsStatistics() {
        val count = 105005 * 256L
        val unlucky = reading(at, lte(105005, 0, 429)).let { record ->
            val json = stats.replace("\"tb\":40", "\"tb\":40,\"mods\":[$count,0,0,0]")
            CellsRecord(record.snapshot.withStats(mapOf(0 to json)), mapOf(0 to json))
        }
        val records = copy(log(unlucky, reading(at + 1_000, lte(105005, 0, 429)))).second
        assertNull((records[0] as CellsRecord).snapshot.sims.single().diag)
        assertNotNull((records[1] as CellsRecord).snapshot.sims.single().diag)
    }

    @Test
    fun statisticsComeBackAsTheyWere() {
        val parsed = DiagStats.parse(JSONObject(stats))
        val back = DiagStats.parse(JSONObject(parsed.toJson().toString()))
        assertEquals(parsed, back)
        assertEquals(3.6, back.nr.single().ulMacMbps!!, 1e-9)
        val partial = DiagStats.parse(JSONObject(stats).put("lte_ul_part", true))
        assertTrue(partial.lteUpPartial)
        assertEquals(partial, DiagStats.parse(JSONObject(partial.toJson().toString())))
    }

    /** Fields reach anonymous logs only by hand (AnonymousLog.cell, DiagStatsJson): note each new one here. */
    @Test
    fun everyFieldIsDecidedOn() {
        fun fields(type: Class<*>) = type.declaredFields.filter { !java.lang.reflect.Modifier.isStatic(it.modifiers) }.map { it.name }.sorted().joinToString(" ")
        assertEquals("arfcn band bandwidthKhz beam cellId cqi csiRsrp csiRsrq csiSinr mcc mnc pci rat role rsrp rsrq rssi sinr sinrReported tac timingAdvance timingAdvanceUs", fields(RadioCell::class.java))
        assertEquals("carrier carriers cells diag egprs limited mode packet slot subscriptionId", fields(SimRadio::class.java))
        assertEquals(
            "callLink carriers cdma debug drx esmBearer evdo gprs gsm lteDownCounted lteDownModsCounted lteLayers lteNeighbours lteRrcState lteTimingAdvance lteUpCounted lteUpModsCounted lteUpPartial nas nbiot nr nrDownByCarrier nrLayers nrModem nrNeighbours nrPrachPower nrRatesByCarrier nrRrcState nrTimingAdvance nrUnnamed nrUpByCarrier ratesMeasured rtpDown rtpLoss rtpUp speech subscriptions totals vocoder wcdma windowMs",
            fields(DiagStats::class.java),
        )
        // lteRrcState (LTE RRC state text, Shannon 0x02:0x51) identifies nothing: written as is ("lte_rrc").
        // RTP loss, vocoder headers, non-identifying NAS states and the LTE ESM bearer context carry no SSRC/VSID/TMSI/GUTI.
        assertEquals("codec frames lost totalLost totalPkts type", fields(com.efira.app.modem.qc.DiagRtpLoss::class.java))
        assertEquals("frameHdr frames mediaId rate umtsBfi umtsFrames", fields(com.efira.app.modem.qc.DiagVocoder::class.java))
        assertEquals("cmDom cmSrv emm emmSub", fields(com.efira.app.modem.qc.DiagNasState::class.java))
        assertEquals("bearerId contextType qci rbId state", fields(com.efira.app.modem.qc.DiagEsmBearer::class.java))
        // callLink (RTCP round trip and RoHC rates of a call, efira-71; the RAT of its RTP, efira-81; who called) identifies nothing:
        // written as is.
        assertEquals("access outgoing rohcDown rohcUp roundTripMs", fields(com.efira.app.modem.CallLink::class.java))
        // nrPrachPower (last preamble power, Qualcomm B884) identifies nothing: written as is.
        // nrModem (NR from a modem beside the chip's, efira-134) serves only to find the leg in a raw round: not written.
        // subscriptions (helper logs by subscription and log code, efira-70) identify nothing: written as is.
        // nrUpByCarrier (Shannon uplink by carrier, helper v31) only says how the modem counted: written as is.
        // lteUpPartial (LTE uplink counted without its blocks, raw Qualcomm logs) likewise: written as is ("lte_ul_part").
        // ratesMeasured (false where a text screen gives no rates: Samsung's service mode) only says whether the
        // source counts rates: written as is. totals (rates and transmit powers of a technology from such a source)
        // identify nothing: written as is.
        // nrUnnamed (Shannon: MAC rates of cells no record names) serves only with the SCG's RRC, which the copy zeroes:
        // not written.
        // lteDownCounted, lteDownModsCounted, lteUpCounted, lteUpModsCounted (Shannon: was the LTE scheduler read) are
        // derived again from the raw items, not written.
        // 3G: cell (0x4127 cellId/LAC/RAC) is not written by toJson (RadioCell carries masked identity); speechFrameDown
        // and speechFrameUp (TS 26.093 frame type indices) are not written either; cells' PSCs are mapped through
        // code(Rat.WCDMA, psc); the remaining RF/RACH/HSPA/RLC figures identify nothing.
        assertEquals(
            "bler cell cells hsdpa hsupa powerControlAlgorithm rachAichStatus rachMaxPreambles rachMaxTxPower rachMessageLength rachPowerOffset rachPreambles rachTxPower rlcDownError rlcDownMbps rlcUpMbps rlcUpRetx rrcState rssi rssiRx rssiSecondary sir speechFrameDown speechFrameUp tpcDown tpcStepDb tpcUp txPower",
            fields(com.efira.app.modem.qc.DiagWcdma::class.java),
        )
        assertEquals("ecio psc rscp set uarfcn", fields(com.efira.app.modem.qc.WcdmaCellMeas::class.java))
        assertEquals("ack bler carriers category codes cqi dtx dualCarrier initialBler mbps mbpsScheduled mods modulation nack qam64", fields(com.efira.app.modem.qc.WcdmaHsdpa::class.java))
        assertEquals("bler codes cqi index mbps mbpsScheduled mods modulation transportBlocks", fields(com.efira.app.modem.qc.WcdmaHsdpaCarrier::class.java))
        assertEquals("ack dpcchPower dtx etfci happy mbps mbpsPhy modulation nack retx servingGrant spreadingFactor ttiMs", fields(com.efira.app.modem.qc.WcdmaHsupa::class.java))
        // NB-IoT: serving pci and neighbour cells' pci are mapped through code(Rat.LTE, pci); RF/DCI/RACH/data figures identify nothing.
        assertEquals(
            "accessBarring bandwidthMhz cells dci downlink earfcn operationMode pci rach rank rsrp rsrpRx rsrq rsrqRx rssi rssiRx scsKhz snr snrRx srxlev timingAdvance txAntennas ulEarfcn uplink",
            fields(com.efira.app.modem.qc.DiagNbiot::class.java),
        )
        assertEquals("earfcn pci rank rsrp rsrq rssi", fields(com.efira.app.modem.qc.NbiotCellMeas::class.java))
        assertEquals("bler initialBler kbps kbpsScheduled mcs transportBlocks", fields(com.efira.app.modem.qc.NbiotDownlink::class.java))
        assertEquals("ack bler kbps kbpsPhy mcs nack phr repetitions resourceUnits tones transportBlocks txPower", fields(com.efira.app.modem.qc.NbiotUplink::class.java))
        assertEquals("dciRepN0 dciRepN1 dlGrants dlRepetitions ulGrants ulRepetitions", fields(com.efira.app.modem.qc.NbiotDci::class.java))
        assertEquals("actualTxPower cpLength ecl msg3Delay msg3Mcs msg3Tones passed raRnti repetitions txPower", fields(com.efira.app.modem.qc.NbiotRach::class.java))
        // CDMA2000 1xRTT / 1xEV-DO: pn and pilot PNs are mapped through code(Rat.CDMA/EVDO, pn); RF/DRC/state figures identify nothing.
        assertEquals("band channel ecio fer pilots pn radioConfig rssi rssiRx state txPower", fields(com.efira.app.modem.qc.DiagCdma::class.java))
        assertEquals(
            "band channel colorCode dlKbps drc ecio hybrid per pilots pn rssi rssiRx sessionState sinr state txClosedLoop txOpenLoop txPilotPower txPower",
            fields(com.efira.app.modem.qc.DiagEvdo::class.java),
        )
        assertEquals("band channel ecio pn set", fields(com.efira.app.modem.qc.CdmaPilot::class.java))
        assertEquals(
            "band bandwidthMhz bler ceMode cqi0 cqi1 cwMbps cwMcs cwModulation dlRepetitions earfcn frameTiming layers mbps mcs mods modulation narrowband pathloss pci pmi prefixes rank ranks rbs reportedRank " +
                "rsPower rsrp rsrpRx rsrq rsrqRx rxAntennas sinr sinrRx slot state transmissionMode transportBlocks txAntennas ulAntennas ulBler ulConfigured ulEarfcn ulExtendedPrefix ulHopping " +
                "ulMbps ulMcs ulMods ulModulation ulPower ulPucch ulRbs",
            fields(DiagCarrier::class.java),
        )
        // bandwidthMhz includes the serving DL width from 0xB823 and is kept as a radio measurement.
        // bwp (a BWP id, 0–4) is written; bwps is not: the BWPs are derived again from the RRC, which the copy keeps
        // (RrcMask).
        assertEquals(
            "arfcn band bandwidthMhz beamSinr bler bwp bwps cc cqi csiPorts csiRsrp csiSinr csiSinrRx dciFormats dciLevels dlArfcn dlGrants dlMacMbps dlPhyMbps heldDlTpPrb heldUlTpPrb layers maxLayers mbps mcs mods modulation pcell pci pscell rbs ri " +
                "rsrp rsrpRx rsrq rssi rssiRx rxAntennas scg scsKhz sinr sinrRx ssb transportBlocks ulArfcn ulBler ulConfigured ulGrants ulHeadroom ulLayers ulMacMbps ulMaxPower ulMbps ulMcs ulMods ulModulation " +
                "ulPhyMbps ulPower ulPowerLimit ulPucch ulRbs ulSrs ulTxMode",
            fields(DiagNrCarrier::class.java),
        )
        // scg and pscell (an NR-DC secondary group carrier, its PSCell where the modem names it) are written as is, and
        // so is ulConfigured (a flag: the SCell has an uplink). ulMaxPower (withNrMaxPower) and ulPowerLimit
        // (withNrPowerLimit) are not written: they are derived from the RRC, which the copy keeps as RrcMask leaves
        // it. heldDlTpPrb / heldUlTpPrb (withHeld) are not written either: they are derived again from the readings.
        assertEquals("carriers drx ims paMode rfTemperature upBuffer", fields(ModemDebug::class.java))
        assertEquals(
            "antennas cc formats frequencyError levels snr timingError timingOffset",
            fields(DebugCarrier::class.java),
        )
        assertEquals("active awake inactivityMs longCycleMs onDurationMs retransmissionDown retransmissionUp shortCycleMs shortCycles", fields(DebugDrx::class.java))
        // The proxy's address is not written.
        assertEquals("leftSeconds proxy state", fields(DebugIms::class.java))
        assertEquals("earfcn pci rsrp rsrq sinr", fields(DiagLteNeighbour::class.java))
        assertEquals("arfcn beam pci rsrp rsrq sinr", fields(DiagNrNeighbour::class.java))
        // frequencies (a hopping channel's frequencies with their timeslots, level and C/I, efira-97) are channels and
        // levels, as channels and their hopping lists are: written as is. cell (the cell the modem selected, with its CI,
        // LAC and network, efira-119), around (the cells measured with their BSIC), and flat bsic/cellId/lac (0x5134) are
        // not written by toJson; dsc, bcchArfcn, baCount and surroundCount identify nothing.
        assertEquals("around baCount bcchArfcn bsic cell cellId channels ci dedicated dsc frequencies lac reselection selection speech surroundCount timingAdvance txDbm", fields(DiagGsm::class.java))
        // selection (hysteresis, RXLEV_ACCESS_MIN, NECI, link timeout as the cell broadcasts them, MediaTek) and the
        // dedicated channel's radioLinkMax identify nothing: written as is.
        // gmskCvBep and psk8CvBep (EGPRS CV BEP 0..7, Qualcomm 0x5211 or Shannon 0x03:0x03) identify nothing: written as is.
        assertEquals(
            "dlBlocks dlCodingScheme dlKbps dlRlcKbps dlTbf dlTimeslots egprsCValue gmskCvBep gmskMeanBep llcBler llcRetx psk8CvBep psk8MeanBep rlcRetx rxDbm timingAdvance txDbm ulBlocks ulCodingScheme ulKbps ulRlcKbps ulTbf ulTimeslots",
            fields(DiagGprs::class.java),
        )
        // tsc (the cell's colour code, the last digit of its BSIC) is not written, as GsmMask zeroes it in signalling;
        // the rest of the dedicated channel (hopping with MAIO and HSN, cipher, mode, levels) is written as is.
        assertEquals(
            "arfcn cipher dtx frequencies hopping hsn maio mode radioLinkCounter radioLinkMax rxLevFull rxLevSub rxQualFull rxQualSub subchannel timeslot timingAdvance tsc txLevel type",
            fields(GsmDedicatedChannel::class.java),
        )
        // Timeslots, frequencies, reselection values and speech codecs are channels and levels: written as is.
        assertEquals("arfcn ci hopping rxDbm timeslot", fields(GsmTimeslotChannel::class.java))
        assertEquals("arfcn ci rxDbm timeslots", fields(GsmFrequency::class.java))
        assertEquals("arfcn c1 c2 rxLev", fields(GsmReselection::class.java))
        assertEquals("acsDl acsUl channel dlMode quality ulIndex", fields(GsmSpeech::class.java))
        // tfi (a TBF's flow number on its timeslots, 0–31, kept in signalling too) identifies nothing: written as is.
        assertEquals("egprs tfi timeslots window", fields(GprsTbf::class.java))
    }
}
