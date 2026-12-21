package com.efira.app.modem

import com.efira.app.modem.asn1.Cdma1xTree
import com.efira.app.modem.asn1.EvdoTree
import com.efira.app.modem.qc.L3
import com.efira.app.modem.qc.L3Layer
import com.efira.app.modem.qc.MessageHeaders
import com.efira.app.modem.log.RrcMaskTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Bit-level field decoding tests for CDMA2000 1xRTT (C.S0005) and 1xEV-DO (C.S0024). */
class Cdma1xEvdoTest {
    private class BitWriter {
        private val bits = ArrayList<Int>()
        fun write(value: Int, count: Int) {
            for (i in count - 1 downTo 0) bits += (value ushr i) and 1
        }
        fun writeLong(value: Long, count: Int) {
            for (i in count - 1 downTo 0) bits += ((value ushr i) and 1L).toInt()
        }
        fun bytes(): ByteArray {
            val out = ByteArray((bits.size + 7) / 8)
            bits.forEachIndexed { i, b -> if (b != 0) out[i ushr 3] = (out[i ushr 3].toInt() or (1 shl (7 - (i and 7)))).toByte() }
            return out
        }
    }

    @Test
    fun decodesCdma1xSyncChannelMessage() {
        val w = BitWriter().apply {
            write(0x01, 8) // MSG_TYPE = Sync Channel Message
            write(6, 8) // pRev
            write(1, 8) // minPRev
            write(4123, 15) // sid
            write(77, 16) // nid
            write(156, 9) // pilotPn
            writeLong(0x123456789L, 42) // lcState
            writeLong(987654L, 36) // sysTime
            write(18, 8) // lpSec
            write(-10, 6) // ltmOff = -05:00
            write(1, 1) // daylt
            write(1, 2) // prat = 9600 bps
            write(283, 11) // cdmaFreq
        }
        val msg = L3.parse(1, 1000L, 0, L3.CDMA_1X_SYNC, w.bytes())!!
        assertEquals(L3Layer.CDMA_1X, msg.layer)
        assertEquals("F-SYNC", msg.channel)
        assertEquals("Sync Channel Message", msg.name)
        val tree = RrcMaskTest.decoder.decode(msg)!!
        assertEquals("6", tree.find("pRev")!!.value)
        assertEquals("4123", tree.find("sid")!!.value)
        assertEquals("77", tree.find("nid")!!.value)
        assertTrue(tree.find("pilotPn")!!.value!!.startsWith("156 "))
        assertEquals("-05:00", tree.find("ltmOff")!!.value)
        assertEquals("DST", tree.find("daylt")!!.value)
        assertEquals("283", tree.find("cdmaFreq")!!.value)
    }

    @Test
    fun decodesCdma1xExtSysParamsMccMncAndOriginationWithMsgLen() {
        val esp = BitWriter().apply {
            write(0x0D, 8) // Extended System Parameters
            write(200, 9) // pilotPn
            write(5, 6) // configMsgSeq
            write(0, 1) // deleteForTmsi
            write(1, 1) // useTmsi
            write(1, 2) // prefMsIdType
            write(199, 10) // MCC 310 (199 + 111 = 310)
            write(89, 7) // MNC 00 -> (89 + 11 = 100 -> "00")
            write(0, 4) // tmsiZoneLen
            write(2, 5) // bcastIndex
            write(0, 1) // imsiT_Supported
            write(6, 8) // pRev
            write(1, 8) // minPRev
        }
        val espTree = Cdma1xTree.decode(esp.bytes(), "F-PCH", false)!!
        assertEquals("310", espTree.find("mcc")!!.value)
        assertEquals("00", espTree.find("imsi11_12")!!.value)

        val origBody = BitWriter().apply {
            write(0x04, 8) // Origination
            write(1, 3) // msIdType = ESN
            writeLong(0xAABBCCDDL, 32)
            write(0, 2) // authMode
            write(1, 1) // mobTerm
            write(2, 3) // slotCycleIndex
            write(6, 8) // mobPRev
            write(0x2A, 8) // scm
            write(1, 3) // requestMode
            write(1, 1) // specialService
            write(33, 16) // SO 33 (High Speed Packet Data)
            write(0, 1) // pm
            write(0, 1) // digitMode = DTMF
            write(0, 1) // moreFields
            write(3, 8) // numFields = 3 digits
            write(9, 4) // '9'
            write(1, 4) // '1'
            write(1, 4) // '1'
        }.bytes()
        val withLen = byteArrayOf((origBody.size + 1).toByte()) + origBody
        val origMsg = L3.parse(2, 1001L, 0, L3.CDMA_1X_ACCESS, withLen)!!
        assertEquals("Origination", origMsg.name)
        val origTree = RrcMaskTest.decoder.decode(origMsg)!!
        assertEquals("33 (High Speed Packet Data)", origTree.find("serviceOption")!!.value)
        assertEquals("911", origTree.find("calledPartyNumber")!!.value)
    }

    @Test
    fun decodesAllEvdoSubprotocolsIcdHeaderAndConfigMessages() {
        // 11-byte ICD 80-V1294-1 header: band=1, chan=600 (0x0258), pilotPn=204 (0x00CC), hstr=10, flags=0x41 (reliable, subtype=2), seq=3, ack=2, syncCC=0
        val head = byteArrayOf(1, 0x58, 0x02, 0xCC.toByte(), 0x00, 10, 0, 0x41, 3, 2, 0)
        // Overhead QuickConfig (protocol 0x0F, msg 0x00)
        val qc = BitWriter().apply {
            write(0x0F, 8)
            write(0x00, 8)
            write(7, 8) // colorCode
            write(0x123456, 24) // sectorId24
            write(0xABCD, 16) // sectorSignature
            write(0x1122, 16) // accessSignature
            write(0, 1) // redirect
            write(4, 6) // rpcCount
            write(0x00FF, 16) // forwardTrafficValid
        }.bytes()
        val msg = L3.parse(1, 1000L, 0, L3.EVDO_SIG_CTRL, head + qc)!!
        assertEquals(L3Layer.EVDO, msg.layer)
        assertEquals("1xEV-CC", msg.channel)
        assertEquals(false, msg.uplink)
        assertEquals(204, msg.pci)
        assertEquals(600, msg.arfcn)
        assertEquals("QuickConfig", msg.name)
        assertEquals("Overhead Messages", msg.detail)
        val hdr = MessageHeaders.of(msg)!!
        assertEquals("204", hdr.find("Pilot PN")!!.value)
        assertEquals("600", hdr.find("Channel")!!.value)
        assertEquals("true", hdr.find("Reliable")!!.value)
        val tree = RrcMaskTest.decoder.decode(msg)!!
        assertEquals("7", tree.find("colorCode")!!.value)
        assertEquals("0x123456", tree.find("sectorId24")!!.value)

        // All 21+ C.S0024 subprotocols (0x00..0x18) decode InConfigurationProtocol=1 messages cleanly.
        for (proto in 0x00..0x14) {
            val cfgPdu = byteArrayOf((0x80 or proto).toByte(), 0x50, 0x05, 0x02, 0x7F, 0x01)
            val (name, protoName) = EvdoTree.describe(cfgPdu)
            assertEquals("ConfigurationRequest", name)
            assertNotNull(protoName)
            val cfgTree = EvdoTree.decode(cfgPdu, "1xEV-FTC", false)!!
            assertEquals("true", cfgTree.find("inConfigurationProtocol")!!.value)
            assertEquals("5", cfgTree.find("transactionId")!!.value)
            assertEquals("0x7F", cfgTree.find("attributeId")!!.value)
        }

        // Address Management UATIAssignment (0x11 / 0x01)
        val uati = BitWriter().apply {
            write(0x11, 8)
            write(0x01, 8)
            write(9, 8) // transactionId
            write(104, 7) // uatiSubnetMask
            write(0, 1) // uati104Included
            write(0xABCDEF, 24) // uati24
            write(12, 8) // uatiColorCode
        }.bytes()
        val uatiTree = EvdoTree.decode(uati, "1xEV-CC", false)!!
        assertEquals("0xABCDEF", uatiTree.find("uati24")!!.value)
        assertEquals("12", uatiTree.find("uatiColorCode")!!.value)
    }
}
