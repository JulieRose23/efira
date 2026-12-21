package com.efira.app.modem.qc

import com.efira.app.modem.sec.SdmRaw
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Log headers placed above a message's fields, on X52 and Pixel 9 (Shannon) logs. */
class MessageHeadersTest {
    private fun bytes(hex: String) = hex.replace(" ", "").let { clean -> ByteArray(clean.length / 2) { clean.substring(it * 2, it * 2 + 2).toInt(16).toByte() } }
    private fun message(code: Int, hex: String) = QcDecode.log(QcLogRaw(1, 0, 1, code, bytes(hex))) as L3Message
    private fun header(code: Int, hex: String) = MessageHeaders.of(message(code, hex))?.text()

    @Test
    fun aSnapdragonsLteRrcLogSaysTheReleaseTheCellAndTheFrame() {
        // A paging on Telekom.de's B3, PCI 429, and the header fields above it.
        val paging = "1b 10 10 0f 90 00 ad 01 14 05 00 00 e9 5e 07 00 00 00 00 0d 00 40 87 a2 08 40 7a 60 50 cc bf 61 19 00"
        assertEquals(
            """
            LTE RRC OTA Packet
              version : 27
              LTE RRC Release : 16.1.0
              NR RRC Release : 15.9.0
              Radio Bearer ID : 0
              phyCellId : 429
              freq : 1300
              sfn : 494, subframe 9
              pduNum : 7 (PCCH)
              length : 13
            """.trimIndent(),
            header(L3.LTE_RRC, paging),
        )
        // The header isn't part of the message: its bytes and name are unchanged.
        assertEquals("Paging", message(L3.LTE_RRC, paging).name)
        assertEquals(13, message(L3.LTE_RRC, paging).pdu.size)
    }

    @Test
    fun theOtherSnapdragonLogs() {
        // An NR configuration piece carried by LTE: no cell of its own (all ones), so none is given.
        assertEquals(
            """
            NR5G RRC OTA Packet
              Version : 12
              NR RRC Release : 15.9.0
              Radio Bearer ID : 1
              Sfn : 16453704
              Pdu Number : 25 (Radio Bearer Config (PDU))
              length : 8
            """.trimIndent(),
            header(L3.NR_RRC, "0c 00 00 00 0f 90 01 ff ff ff ff ff ff 48 10 fb 19 00 00 00 00 08 00 14 09 28 d7 ae c0 0c 20"),
        )
        assertEquals(
            """
            LTE NAS EMM plain OTA incoming msg
              Version : 1
              Release Version : 9.5.0
            """.trimIndent(),
            header(L3.LTE_EMM_IN, "01 09 05 00 07 55 03"),
        )
        assertEquals("LTE NAS ESM plain OTA outgoing msg", header(L3.LTE_ESM_OUT, "01 09 05 00 62 00 c2")!!.lines().first())
        assertEquals("LTE NAS ESM protected OTA incoming msg", header(L3.LTE_ESM_PROT_IN, "01 09 05 00 27 11 22 33 44 05 02 07 d9")!!.lines().first())
        assertEquals("LTE NAS EMM protected OTA outgoing msg", header(L3.LTE_EMM_PROT_OUT, "01 09 05 00 17 11 22 33 44 05 07 43 00 03 52 00 c2")!!.lines().first())
        assertEquals(
            """
            NR5G NAS MM5G Plain OTA Incoming Msg
              Version : 1
              Release Version : 15.4.0
            """.trimIndent(),
            header(L3.NR_MM_IN, "01 00 00 00 0f 04 00 7e 00 4e 50 02 06 00"),
        )
        assertEquals("NR5G NAS MM5G Protected OTA Outgoing Msg", header(L3.NR_MM_PROT_OUT, "01 00 00 00 0f 04 00 7e 02 11 22 33 44 05 7e 00 43")!!.lines().first())
        assertEquals("NR5G NAS SM5G Plain OTA Outgoing Msg", header(L3.NR_SM_OUT, "01 00 00 00 0f 04 00 2e 02 10 d4")!!.lines().first())
        // The MIB log is all fields and no message: no header above it.
        assertNull(header(L3.LTE_MIB_LOG, "02 48 00 40 06 00 00 24 01 02 64"))
    }

    @Test
    fun aShannonsItemSaysTheWayAndTheChannel() {
        val lte = SdmRaw.signalCode(0x02, 0x52)
        assertEquals(
            """
            Shannon LTE RRC OTA Packet
              Direction : Downlink
              Channel : 1 (PCCH)
              Length : 7
            """.trimIndent(),
            header(lte, "01 00 07 00 40 05 0e 41 95 9d 90"),
        )
        assertEquals(
            """
            Shannon LTE RRC OTA Packet
              Direction : Uplink
              Channel : 4 (UL-DCCH)
              Length : 2
            """.trimIndent(),
            header(lte, "04 01 02 00 14 00"),
        )
        assertEquals(
            """
            Shannon NR RRC OTA Packet
              Direction : Downlink
              Channel : 2 (BCCH-BCH)
              Message ID : 19
              Length : 4
            """.trimIndent(),
            header(SdmRaw.signalCode(0x01, 0x08), "01 01 13 02 00 04 00 12 20 15 40"),
        )
        assertEquals(
            """
            Shannon NR NAS Message
              Direction : Downlink
              Length : 4
            """.trimIndent(),
            header(SdmRaw.signalCode(0x01, 0x09), "00 04 00 00 5b 7e 00 5b 01"),
        )
    }

    @Test
    fun aShannonsItemStartsWithTheModemsTimeWhereTheHelperToldIt() {
        // Helper v34: the SDM header's time beside the message, in 1/32768 s; "TickTime" is it in seconds.
        val paging = QcDecode.log(QcLogRaw(1, 0, 1, SdmRaw.signalCode(0x02, 0x52), bytes("01 00 07 00 40 05 0e 41 95 9d 90"), tick = 0x12345678)) as L3Message
        assertEquals(
            """
            Shannon LTE RRC OTA Packet
              TickTime : 9320.676
              Direction : Downlink
              Channel : 1 (PCCH)
              Length : 7
            """.trimIndent(),
            MessageHeaders.of(paging)?.text(),
        )
        // What the contents add stays with the message.
        assertEquals(0x12345678L, paging.with(inside = "x", detail = null).tick)
        // The time isn't part of the message.
        assertEquals("Paging", paging.name)
        assertEquals(7, paging.pdu.size)
        val nas = QcDecode.log(QcLogRaw(2, 0, 1, SdmRaw.signalCode(0x01, 0x09), bytes("00 04 00 00 5b 7e 00 5b 01"), tick = 98_304)) as L3Message
        assertEquals("  TickTime : 3.000", MessageHeaders.of(nas)?.text()?.lines()?.get(1))
    }
}
