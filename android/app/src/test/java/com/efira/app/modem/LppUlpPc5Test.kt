package com.efira.app.modem

import com.efira.app.modem.asn1.MessageSummary
import com.efira.app.modem.log.AnonymousLog
import com.efira.app.modem.log.ChunkBuilder
import com.efira.app.modem.log.LogFormat
import com.efira.app.modem.log.LogMeta
import com.efira.app.modem.log.LogWriter
import com.efira.app.modem.log.SignalRecord
import com.efira.app.modem.qc.L3
import com.efira.app.modem.qc.L3Group
import com.efira.app.modem.qc.L3Kinds
import com.efira.app.modem.qc.L3Layer
import com.efira.app.modem.qc.MessageHeaders
import com.efira.app.modem.qc.QcDecode
import com.efira.app.modem.qc.QcLogRaw
import com.efira.app.modem.log.RrcMaskTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import kotlin.random.Random

/** Tests for LPP, ULP (SUPL), PC5/V2X Sidelink RRC, X.691 character strings, and embedded positioning decoding. */
class LppUlpPc5Test {
    private fun hex(s: String): ByteArray = s.replace(" ", "").chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    // Vectors produced directly from official specs with asn1tools (ULP ThirdParty.uri uses X.691 §30.5.3 direct 7-bit ASCII).
    private val lppReqCap = hex("900e0031c0")
    private val lppAck = hex("a20f80c0")
    private val lppProvLoc = hex("92132809280a84c401091a2b3828a00415028a32")
    private val lppProvCommon = hex("19420800007d1000fa00")
    private val ulpInit = hex("0018020000404080c110fe3ad7106af66cb5c6a074dec00020")
    private val ulpPos = hex("001e020000c00dd41400000202040608028000009080084000248070018e00")
    private val ulpTrigStop = hex("001302000080030c0000000000000002080500")
    private val ulpStartUri = hex("002e0200008000541400000230d10008300200c80190404508038968e9d387374bd7e15d97c61dbc36655fe000")
    private val ulpEndUtc = hex("002002000080005414000002a806b26cc593260c1ab36ac185a00003e88007d0")
    private val lteMibSl = hex("6aaf480000")
    private val lteMibV2x = hex("a04870000000")
    private val nrMibSl = hex("2942791200")
    private val nrReconfSl = hex("1800")
    private val nrUeCapSl = hex("540000")
    private val nrNotifC2 = hex("8200")
    private val nrUuTx = hex("6401c04488cd11559800")
    private val lteNasLpp = hex("0768010005900e0031c0")
    private val lteDlInfoLpp = hex("0800503b4008002c8070018e00")
    private val nrNasLpp = hex("7e0068030005900e0031c0")
    private val nrDlInfoLpp = hex("28816fc00d006000b201c0063800")

    private val decoder get() = RrcMaskTest.decoder

    @Test
    fun decodesStandaloneLppMessagesAndSummary() {
        val reqCap = L3.lppMessage(1, 0L, 1, lppReqCap, uplink = false)
        assertEquals(L3Layer.LPP, reqCap.layer)
        assertEquals("Request Capabilities", reqCap.name)
        assertEquals(L3Group.POSITIONING, L3Kinds.of(reqCap).group)
        val reqTree = decoder.decode(reqCap)!!
        assertNotNull(reqTree.find("a-gnss-RequestCapabilities"))
        assertNotNull(reqTree.find("otdoa-RequestCapabilities"))
        assertEquals("A-GNSS,OTDOA", MessageSummary.of(reqCap, decoder::decode)!!.detail)

        val ack = L3.lppMessage(2, 0L, 1, lppAck, uplink = true)
        assertEquals("LPP Acknowledgement", ack.name)
        assertEquals("3", decoder.decode(ack)!!.find("ackIndicator")!!.value)

        val provLoc = L3.lppMessage(3, 0L, 1, lppProvLoc, uplink = true)
        assertEquals("Provide Location Information", provLoc.name)
        val locTree = decoder.decode(provLoc)!!
        assertEquals("42", locTree.find("physCellId")!!.value)
        assertEquals("1300", locTree.find("arfcnEUTRA")!!.value)
        assertEquals("ECID", MessageSummary.of(provLoc, decoder::decode)!!.detail)

        val common = L3.lppMessage(4, 0L, 1, lppProvCommon, uplink = true)
        assertEquals("1000", decoder.decode(common)!!.find("degreesLatitude")!!.value)
    }

    @Test
    fun decodesUlpWithFqdnUtcTimeDirectAsciiUriAndEmbeddedLpp() {
        val init = L3.ulpMessage(1, 0L, 1, ulpInit, uplink = false)
        assertEquals(L3Layer.ULP, init.layer)
        assertEquals("SUPL INIT", init.name)
        assertEquals("supl.example.org", decoder.decode(init)!!.find("fqdn")!!.value)

        val pos = L3.ulpMessage(2, 0L, 1, ulpPos, uplink = true)
        assertEquals("SUPL POS", pos.name)
        val posTree = decoder.decode(pos)!!
        assertNotNull(posTree.find("requestCapabilities"))
        assertEquals("Request Capabilities", MessageSummary.of(pos, decoder::decode)!!.inside)

        val stop = L3.ulpMessage(3, 0L, 1, ulpTrigStop, uplink = true)
        assertEquals("SUPL TRIGGERED STOP", stop.name)
        assertEquals("unspecified", decoder.decode(stop)!!.find("statusCode")!!.value)

        val start = L3.ulpMessage(4, 0L, 1, ulpStartUri, uplink = true)
        assertEquals("SUPL START", start.name)
        assertEquals("https://a.example/x", decoder.decode(start)!!.find("uri")!!.value)

        val end = L3.ulpMessage(5, 0L, 1, ulpEndUtc, uplink = false)
        assertEquals("SUPL END", end.name)
        assertEquals("261220053500Z", decoder.decode(end)!!.find("timestamp")!!.value)
    }

    @Test
    fun decodesLppInsideNasAndThreeLevelRrcNasLpp() {
        val lteNas = L3.lteNasMessage(1, 0L, 1, lteNasLpp, uplink = false, esm = false)!!
        assertEquals("Downlink Generic NAS Transport", lteNas.name)
        val lteNasTree = decoder.decode(lteNas)!!
        assertNotNull(lteNasTree.find("a-gnss-RequestCapabilities"))
        assertEquals("Request Capabilities", MessageSummary.of(lteNas, decoder::decode)!!.inside)

        val lteRrc = L3.lteRrcMessage(2, 0L, 1, "DL-DCCH", lteDlInfoLpp, 10, 1300)
        assertNotNull(decoder.decode(lteRrc)!!.find("a-gnss-RequestCapabilities"))

        val nrNas = L3.nrNasMessage(3, 0L, 1, nrNasLpp, uplink = false, sm = false)!!
        assertEquals("DL NAS Transport", nrNas.name)
        assertNotNull(decoder.decode(nrNas)!!.find("a-gnss-RequestCapabilities"))
        assertEquals("Request Capabilities", MessageSummary.of(nrNas, decoder::decode)!!.inside)

        val nrRrc = L3.nrRrcMessage(4, 0L, 1, "DL-DCCH", nrDlInfoLpp, 20, 641760)
        assertNotNull(decoder.decode(nrRrc)!!.find("a-gnss-RequestCapabilities"))
    }

    @Test
    fun decodesCgpsLogPacketsAndLteNrPc5SidelinkRrc() {
        val cgpsHead16 = byteArrayOf(1, 0, 0, 0, 10, 0, 0, 0, 0x34, 0x12, 0, 0, lppReqCap.size.toByte(), 0, 0, 0)
        val cgpsLpp = L3.parse(1, 0L, 1, L3.CGPS_REP_SVR_RX, cgpsHead16 + lppReqCap)!!
        assertEquals(L3Layer.LPP, cgpsLpp.layer)
        assertEquals("Request Capabilities", cgpsLpp.name)
        assertEquals("10", MessageHeaders.of(cgpsLpp)!!.find("Link Type")!!.value)

        val cgpsHead4 = byteArrayOf(1, 2, ulpEndUtc.size.toByte(), 0)
        val cgpsUlp = L3.parse(2, 0L, 1, L3.CGPS_REP_SVR_TX, cgpsHead4 + ulpEndUtc)!!
        assertEquals(L3Layer.ULP, cgpsUlp.layer)
        assertEquals("SUPL END", cgpsUlp.name)
        assertEquals("2", MessageHeaders.of(cgpsUlp)!!.find("Source")!!.value)

        val mibSl = L3.pc5RrcMessage(3, 0L, 1, "SBCCH-SL-BCH", lteMibSl)
        assertEquals(L3Layer.PC5_RRC, mibSl.layer)
        assertEquals(L3Group.PC5, L3Kinds.of(mibSl).group)
        assertEquals("n50", decoder.decode(mibSl)!!.find("sl-Bandwidth-r12")!!.value)
        assertTrue(MessageSummary.of(mibSl, decoder::decode)!!.detail!!.contains("in coverage"))

        val mibV2x = L3.pc5RrcMessage(4, 0L, 1, "SBCCH-SL-BCH-V2X", lteMibV2x)
        assertEquals("n100", decoder.decode(mibV2x)!!.find("sl-Bandwidth-r14")!!.value)

        val nrMib = L3.pc5RrcMessage(5, 0L, 1, "SBCCH-SL-BCH-NR", nrMibSl)
        assertEquals("true", decoder.decode(nrMib)!!.find("inCoverage-r16")!!.value)

        val nrReconf = L3.pc5RrcMessage(6, 0L, 1, "SCCH-NR", nrReconfSl)
        assertEquals("RRC Reconfiguration Sidelink", nrReconf.name)
        assertEquals("2", decoder.decode(nrReconf)!!.find("rrc-TransactionIdentifier-r16")!!.value)

        val nrCap = L3.pc5RrcMessage(7, 0L, 1, "SCCH-NR", nrUeCapSl)
        assertEquals("UE Capability Information Sidelink", nrCap.name)
        assertEquals("rel16", decoder.decode(nrCap)!!.find("accessStratumReleaseSidelink-r16")!!.value)

        val nrNotif = L3.pc5RrcMessage(8, 0L, 1, "SCCH-NR", nrNotifC2)
        assertEquals("Notification Message Sidelink", nrNotif.name)
        assertEquals("relayUE-Uu-RLF", decoder.decode(nrNotif)!!.find("indicationType-r17")!!.value)

        val nrUu = L3.pc5RrcMessage(9, 0L, 1, "SCCH-NR", nrUuTx)
        assertEquals("Uu Message Transfer Sidelink", nrUu.name)
        assertNotNull(decoder.decode(nrUu)!!.find("ng-5G-S-TMSI"))
    }

    @Test
    fun anonymousLogDropsPositioningPc5AndZeroesNasLppContainer() {
        val dir = Files.createTempDirectory("lpp-anon").toFile().apply { deleteOnExit() }
        val src = File(dir, "src.mlog")
        val dst = File(dir, "dst.mlog")
        val at = 1_780_000_000_000L
        val head16 = byteArrayOf(1, 0, 0, 0, 1, 0, 0, 0, 0, 0, 0, 0, lppReqCap.size.toByte(), 0, 0, 0)
        LogWriter(src, LogMeta(at, "test", "Device", 35, "UTC")).use { writer ->
            val b = ChunkBuilder()
            b.add(SignalRecord(QcLogRaw(1, at + 10, 1, L3.CGPS_REP_SVR_RX, head16 + lppReqCap)))
            b.add(SignalRecord(QcLogRaw(2, at + 20, 1, L3.LTE_EMM_IN, byteArrayOf(1, 9, 5, 0) + lteNasLpp)))
            b.add(SignalRecord(QcLogRaw(3, at + 30, 1, L3.LTE_ESM_PROT_IN, byteArrayOf(1, 9, 5, 0, 0x27, 0x11, 0x22, 0x33, 0x44, 0x05, 0xAA.toByte(), 0xBB.toByte()))))
            b.add(SignalRecord(QcLogRaw(4, at + 40, 1, L3.NR_MM_PROT_OUT, byteArrayOf(1, 0, 0, 0, 15, 4, 0, 0x7E, 0x02, 0x11, 0x22, 0x33, 0x44, 0x05, 0xCC.toByte()))))
            writer.seal(b.seal()!!.pack())
        }
        AnonymousLog.make(src, dst, decoder, Random(7))
        val records = LogFormat.open(dst).chunks.flatMap { LogFormat.records(dst, it) }.map { QcDecode.log((it as SignalRecord).raw) as com.efira.app.modem.qc.L3Message }
        // CGPS dropped; Generic NAS Transport kept with zeroed LPP container; protected ESM and NR MM with ciphertext are
        // no message, so they stay out.
        assertEquals(1, records.size)
        assertTrue(records[0].pdu.contentEquals(byteArrayOf(0x07, 0x68, 0x00, 0x00, 0x05, 0, 0, 0, 0, 0)))
    }
}
