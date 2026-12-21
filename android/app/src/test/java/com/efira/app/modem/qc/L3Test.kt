package com.efira.app.modem.qc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Fake logs in the modem's layouts (the version 27 header as a Snapdragon 750G sends it). */
class L3Test {
    private fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }

    /** LTE RRC OTA, header version 27: PCI 51 on EARFCN 1500, channel number [pdu], then the message. */
    private fun lteRrc(pdu: Int, vararg message: Int) =
        bytes(0x1B, 0x10, 0x10, 0x0F, 0x90, 0x01, 51, 0, 0xDC, 0x05, 0, 0, 0x04, 0x19, pdu, 0, 0, 0, 0, message.size, 0, *message)

    private fun parse(code: Int, payload: ByteArray) = L3.parse(7, 1_000L, 1, code, payload)

    @Test
    fun lteRrcIsNamedByItsChannelAndFirstBits() {
        // DL-DCCH, message 4 of the first 16.
        val reconfiguration = parse(L3.LTE_RRC, lteRrc(9, 0x22, 0x10, 0x01))!!
        assertEquals(L3Layer.LTE_RRC, reconfiguration.layer)
        assertEquals("DL-DCCH", reconfiguration.channel)
        assertEquals("RRC Connection Reconfiguration", reconfiguration.name)
        assertEquals(false, reconfiguration.uplink)
        assertEquals(51, reconfiguration.pci)
        assertEquals(1500, reconfiguration.arfcn)
        assertEquals(3, reconfiguration.pdu.size)

        assertEquals("Paging", parse(L3.LTE_RRC, lteRrc(7, 0x40, 0x00))!!.name)
        assertEquals("RRC Connection Request", parse(L3.LTE_RRC, lteRrc(10, 0x40, 0x00))!!.name)
        assertEquals(true, parse(L3.LTE_RRC, lteRrc(10, 0x40, 0x00))!!.uplink)
        assertEquals("RRC Connection Setup", parse(L3.LTE_RRC, lteRrc(8, 0x60, 0x00))!!.name)
        assertEquals("Measurement Report", parse(L3.LTE_RRC, lteRrc(11, 0x08, 0x00))!!.name)
        assertEquals("RRC Connection Setup Complete", parse(L3.LTE_RRC, lteRrc(11, 0x20, 0x00))!!.name)
        assertEquals("System Information Block Type 1", parse(L3.LTE_RRC, lteRrc(3, 0x40, 0x00))!!.name)
        // The second set of uplink messages: the extension bit, then its first choice.
        assertEquals("SCG Failure Information", parse(L3.LTE_RRC, lteRrc(11, 0x8C, 0x00))!!.name)
    }

    @Test
    fun releaseSaysWhy() {
        // DL-DCCH message 5, transaction 0, the r8 form, no optional fields, cause 1.
        val release = parse(L3.LTE_RRC, lteRrc(9, 0x28, 0x02, 0x00))!!
        assertEquals("RRC Connection Release", release.name)
        assertEquals("other", release.detail)
    }

    @Test
    fun aHeaderThatDoesNotAddUpIsNotGuessed() {
        val good = lteRrc(9, 0x22, 0x10, 0x01)
        assertNull(parse(L3.LTE_RRC, good.copyOf(good.size - 1)))
        assertNull(parse(L3.LTE_RRC, good + 0))
        assertNull(parse(0xB173, good))
    }

    @Test
    fun aNumberThatIsNoChannelIsPassedOver() {
        // In version 27, log number 40 is a position's ellipsoid and 33 standalone capabilities: not messages.
        assertNull(parse(L3.LTE_RRC, lteRrc(40, 0x22, 0x10)))
        assertNull(parse(L3.LTE_RRC, lteRrc(33, 0x22, 0x10)))
        assertEquals("MCCH", parse(L3.LTE_RRC, lteRrc(6, 0x00, 0x00))!!.channel)
        assertEquals("MBSFN Area Configuration", parse(L3.LTE_RRC, lteRrc(6, 0x00, 0x00))!!.name)
        assertEquals("RRC Connection Resume Request", parse(L3.LTE_RRC, lteRrc(10, 0x80, 0x00))!!.name)
    }

    /**
     * Logs of other versions as modems wrote them, each with a known channel: the header grows with the versions and
     * the channel numbers shift.
     */
    @Test
    fun lteRrcOfEveryVersionKnown() {
        fun channel(log: String) = parse(L3.LTE_RRC, hex(log))!!.channel
        assertEquals("DL-DCCH", channel("080a72010e009c180000a933060000000002002e02"))
        assertEquals("PCCH", channel("090b700000011405000009910b000000000700400b8ec1dd13b0"))
        assertEquals("UL-DCCH", channel("0d0c74013200381800000000080000000002002c00"))
        assertEquals("PCCH", channel("0f0d21009e0014050000498c05000000000700400c8ec94289e0"))
        assertEquals("UL-CCCH-NB", channel("130e22000b00fa090000000032000000000900281840160808800000"))
        assertEquals("UL-DCCH", channel("140e300109019c1800000000090000000018000810a7145359a6054368c03bda3004a688028da2009a6840"))
        assertEquals("PCCH", channel("180f22006800e40c000009dc05000000000d0040858ec4e5bfe050dc29151600"))
        assertEquals("UL-DCCH", channel("1a0f400f40010e011307000000000b0000000002001015"))
        // Version 30: a 32-bit length and the segment marker byte.
        val newest = parse(L3.LTE_RRC, hex("1e112011400132001914000016ad090000000002000000004c10"))!!
        assertEquals("DL-DCCH", newest.channel)
        assertEquals(50, newest.pci)
        assertEquals(5145, newest.arfcn)
        assertEquals(2, newest.pdu.size)
    }

    /**
     * NR RRC OTA of [version] in that version's layout: PCI 425 on NR-ARFCN 431070, PDU number [number], the message,
     * and the segment marker byte where the version has it.
     */
    private fun nrRrc(version: Int, number: Int, message: ByteArray, mark: Int = 0): ByteArray {
        val head = bytes(version, 0, 0, 0, 0x11, 0x80, 1, 0xA9, 0x01) +
            (if (version >= 16) ByteArray(8) else ByteArray(0)) + bytes(0xDE, 0x93, 0x06, 0x00) +
            ByteArray(if (version >= 12) 3 else if (version >= 3) 4 else 2) + bytes(number, 0, 0, 0, 0)
        val long = version >= 23 && version != 25
        val length = if (long) bytes(message.size and 0xFF, message.size shr 8, 0, 0) else bytes(message.size and 0xFF, message.size shr 8)
        val tail = when {
            long -> (if (version >= 30) bytes(0, 0) else bytes(0)) + bytes(mark)
            version >= 18 -> bytes(0)
            else -> ByteArray(0)
        }
        return head + length + tail + message
    }

    @Test
    fun nrRrcChannelsMoveWithTheLogsVersion() {
        // UL-DCCH Measurement Report (first of its 16): number 8 up to version 17, 9 once MCCH was added, 10 with
        // multicast MCCH (Snapdragon X80, X85).
        val report = bytes(0x00, 0x00)
        for ((version, number) in listOf(9 to 8, 12 to 8, 17 to 8, 19 to 8, 25 to 8, 20 to 9, 24 to 9, 26 to 9, 27 to 10, 28 to 10, 30 to 10)) {
            val message = parse(L3.NR_RRC, nrRrc(version, number, report))
            assertEquals("version $version", "UL-DCCH", message?.channel)
            assertEquals("version $version", "Measurement Report", message?.name)
            assertEquals(true, message?.uplink)
            assertEquals(425, message?.pci)
            assertEquals(431070, message?.arfcn)
        }
        // UL-DCCH's old number belongs to another channel in newer logs.
        assertEquals("UL-CCCH1", parse(L3.NR_RRC, nrRrc(26, 8, bytes(0x00, 0x00)))!!.channel)
        assertEquals("RRC Resume Request 1", parse(L3.NR_RRC, nrRrc(26, 8, bytes(0x00, 0x00)))!!.name)
        assertEquals("UL-CCCH", parse(L3.NR_RRC, nrRrc(28, 8, bytes(0x00, 0x00)))!!.channel)
        assertEquals("Paging", parse(L3.NR_RRC, nrRrc(28, 7, bytes(0x00, 0x00)))!!.name)
        assertEquals("RRC Reconfiguration", parse(L3.NR_RRC, nrRrc(30, 4, bytes(0x00, 0x00)))!!.name)
        // The second set of uplink messages (Release 16).
        assertEquals("MCG Failure Information", parse(L3.NR_RRC, nrRrc(30, 10, bytes(0x88, 0x00)))!!.name)
    }

    /**
     * Version 31: a reconfiguration segment before its Complete and SIB12's extension after SIB9 shift what follows;
     * read with version 30's numbers, SIB2 comes out as SIB3 and the Complete is lost.
     */
    @Test
    fun nrRrcVersion31MovesThePiecesAndSibs() {
        assertEquals("Measurement Report", parse(L3.NR_RRC, nrRrc(31, 10, bytes(0x00, 0x00)))!!.name)
        assertEquals("RRC Reconfiguration (PDU)", parse(L3.NR_RRC, nrRrc(31, 13, bytes(0x00, 0x04)))!!.name)
        // 14 is the reconfiguration's standalone v15t0 extension: skipped.
        assertNull(parse(L3.NR_RRC, nrRrc(31, 14, bytes(0x00))))
        val complete = parse(L3.NR_RRC, nrRrc(31, 15, bytes(0x00)))!!
        assertEquals("RRC Reconfiguration Complete (PDU)", complete.name)
        assertEquals(true, complete.uplink)
        assertNull(parse(L3.NR_RRC, nrRrc(31, 23, bytes(0x00, 0x00))))
        assertEquals("SIB2", parse(L3.NR_RRC, nrRrc(31, 24, bytes(0x00, 0x00)))!!.name)
        assertEquals("SIB9", parse(L3.NR_RRC, nrRrc(31, 31, bytes(0x00, 0x00)))!!.name)
        assertNull(parse(L3.NR_RRC, nrRrc(31, 43, bytes(0x00))))
        assertEquals("Meas Result SCG-Failure (PDU)", parse(L3.NR_RRC, nrRrc(31, 44, bytes(0x00)))!!.name)
        assertEquals("Radio Bearer Config (PDU)", parse(L3.NR_RRC, nrRrc(31, 45, bytes(0x14)))!!.name)
    }

    @Test
    fun nrPiecesAreNamed() {
        // The SCG configuration LTE carried to the phone: 9 on a Snapdragon X52 (version 12), 13 on an X85.
        for ((version, number) in listOf(12 to 9, 19 to 9, 26 to 11, 28 to 13, 30 to 13)) {
            val piece = parse(L3.NR_RRC, nrRrc(version, number, bytes(0x00, 0x04)))!!
            assertNull(piece.channel)
            assertEquals("version $version", "RRC Reconfiguration (PDU)", piece.name)
            assertEquals("RRCReconfiguration", piece.asnType)
            assertEquals(false, piece.uplink)
            assertEquals(L3Kind(L3Group.NR_RRC, L3Kinds.PDU, "RRC Reconfiguration (PDU)"), L3Kinds.of(piece))
        }
        assertEquals("Radio Bearer Config (PDU)", parse(L3.NR_RRC, nrRrc(12, 25, bytes(0x14)))!!.name)
        assertEquals("Radio Bearer Config (PDU)", parse(L3.NR_RRC, nrRrc(30, 43, bytes(0x14)))!!.name)
        assertEquals("Meas Result SCG-Failure (PDU)", parse(L3.NR_RRC, nrRrc(28, 41, bytes(0x00)))!!.name)
        val complete = parse(L3.NR_RRC, nrRrc(28, 14, bytes(0x00)))!!
        assertEquals("RRC Reconfiguration Complete (PDU)", complete.name)
        assertEquals(true, complete.uplink)
        // A SIB the modem extracted from a System Information message.
        val sib = parse(L3.NR_RRC, nrRrc(28, 24, bytes(0x00, 0x00)))!!
        assertEquals("SIB4", sib.name)
        assertEquals("BCCH-DL-SCH", sib.channel)
        assertEquals("SIB4", sib.asnType)
        // SIB1 again, standalone capabilities, MCCH: skipped.
        assertNull(parse(L3.NR_RRC, nrRrc(28, 18, bytes(0x00))))
        assertNull(parse(L3.NR_RRC, nrRrc(28, 47, bytes(0x00))))
        assertNull(parse(L3.NR_RRC, nrRrc(28, 5, bytes(0x00))))
    }

    /** Version 26 as a modem wrote it: a radio bearer configuration, a reconfiguration Complete, the MIB, SIB1. */
    @Test
    fun nrRrcOfVersion26AsLogged() {
        val bearers = parse(L3.NR_RRC, hex("1a000000118001ffff0000000000000000ffffffff48fc5524000000000900000000001409289f8ec50a4d83"))!!
        assertEquals("Radio Bearer Config (PDU)", bearers.name)
        assertEquals(9, bearers.pdu.size)
        assertNull(bearers.pci)
        assertNull(bearers.arfcn)
        assertEquals("RRC Reconfiguration Complete (PDU)", parse(L3.NR_RRC, hex("1a000000118001a9010000000000000000de9306000000000c0000000001000000000000"))!!.name)
        val mib = parse(L3.NR_RRC, hex("1a0000001180ffa9010000000000000000de9306000000000100000000040000000000022394e0"))!!
        assertEquals("MIB", mib.name)
        assertEquals(425, mib.pci)
        assertEquals(431070, mib.arfcn)
        val sib1 = hex(
            "1a000000118000a9010000000000000000de930600105000020200000054000000000064858c1200012310309315403cd4100002200000d2ce19621f370402000001080004" +
                "106840280c2003384000bf73800000d3ab9c32c58022007171a88332460bce08dc21b8637106fb35f16a563a80539a6ec300",
        )
        assertEquals("SIB1", parse(L3.NR_RRC, sib1)!!.name)
    }

    @Test
    fun aVersionNewerThanKnownIsReadAsTheNewest() {
        // One more byte before the message than in versions 30 and 31; the sizes still locate it.
        val known = nrRrc(31, 4, bytes(0x00, 0x00))
        val newer = known.copyOf(known.size - 2) + bytes(0) + bytes(0x00, 0x00)
        newer[0] = 32
        assertEquals("RRC Reconfiguration", parse(L3.NR_RRC, newer)!!.name)
    }

    @Test
    fun aMessageLoggedInPiecesIsJoined() {
        val stream = L3Stream()
        fun raw(number: Long, at: Long, payload: ByteArray) = QcLogRaw(number, at, 1, L3.NR_RRC, payload)
        fun log(number: Long, at: Long, payload: ByteArray) = QcDecode.log(raw(number, at, payload), stream) as L3Message?
        // UL-DCCH UE Capability Information (9 of its 16) in three segments: 1 first, 5 second, 11 third and last
        // (bit 0 segment, bit 1 last, the number above them).
        assertNull(log(1, 1_000, nrRrc(28, 10, bytes(0x48, 0x01), mark = 1)))
        // A message logged whole between the segments stands on its own.
        assertEquals("Paging", log(2, 1_001, nrRrc(28, 7, bytes(0x00, 0x00)))!!.name)
        assertNull(log(3, 1_002, nrRrc(28, 10, bytes(0x02, 0x03), mark = 5)))
        val whole = log(4, 1_003, nrRrc(28, 10, bytes(0x04), mark = 11))!!
        assertEquals("UE Capability Information", whole.name)
        assertEquals("UL-DCCH", whole.channel)
        assertEquals(listOf(0x48, 0x01, 0x02, 0x03, 0x04), whole.pdu.map { it.toInt() and 0xFF })
        assertEquals(4L, whole.number)
        // In two, as an X85 logs its NR and LTE capabilities: 1, then 7 (second and last). 7 has both low bits set,
        // so it must not be read as a message logged whole.
        assertNull(log(5, 1_500, nrRrc(28, 10, bytes(0x48, 0x01), mark = 1)))
        val two = log(6, 1_522, nrRrc(28, 10, bytes(0xB1, 0xFF), mark = 7))!!
        assertEquals("UE Capability Information", two.name)
        assertEquals(listOf(0x48, 0x01, 0xB1, 0xFF), two.pdu.map { it.toInt() and 0xFF })
        // A single segment (3) is the whole message.
        assertEquals("UE Capability Information", log(7, 1_600, nrRrc(28, 10, bytes(0x48, 0x01), mark = 3))!!.name)
        // An out-of-order segment drops the message; segments without a first one yield nothing.
        assertNull(log(8, 2_000, nrRrc(28, 10, bytes(0x48, 0x01), mark = 1)))
        assertNull(log(9, 2_001, nrRrc(28, 10, bytes(0x04), mark = 11)))
        assertNull(log(10, 2_002, nrRrc(28, 10, bytes(0x02), mark = 7)))
        // Without the joiner a segment isn't taken for a message.
        assertNull(parse(L3.NR_RRC, nrRrc(28, 10, bytes(0x48, 0x01), mark = 1)))
    }

    @Test
    fun aSegmentTheHelperCutEndsTheMessage() {
        // Helpers up to efira-53 kept 8192 bytes of a log, so the X85's 8996-byte first segment was truncated.
        val stream = L3Stream()
        val first = ByteArray(8996) { (it and 0x7F).toByte() }.also { it[0] = 0x48 }
        assertNull(QcDecode.log(QcLogRaw(1, 1_000, 1, L3.NR_RRC, nrRrc(28, 10, first, mark = 1).copyOf(8192)), stream))
        val whole = QcDecode.log(QcLogRaw(2, 1_022, 1, L3.NR_RRC, nrRrc(28, 10, bytes(0xB1, 0xFF), mark = 7)), stream) as L3Message
        assertEquals("UE Capability Information", whole.name)
        // Up to the cut, and nothing after it: the bytes in between are unknown.
        assertTrue(first.copyOf(8192 - 35).contentEquals(whole.pdu))
        // A message logged whole and truncated the same way keeps its name too; a log of another size whose header
        // claims more isn't a known layout.
        assertEquals("RRC Reconfiguration", parse(L3.NR_RRC, nrRrc(28, 4, ByteArray(9000)).copyOf(8192))!!.name)
        assertNull(parse(L3.NR_RRC, nrRrc(28, 4, ByteArray(9000)).copyOf(8191)))
        assertNull(parse(L3.NR_RRC, nrRrc(28, 4, ByteArray(2)).also { it[29] = 0x7F; it[32] = 0x7F }.copyOf(8192)))
    }

    @Test
    fun lteNasIsNamedByItsMessageType() {
        val header = intArrayOf(1, 9, 5, 0)
        val attach = parse(L3.LTE_EMM_OUT, bytes(*header, 0x07, 0x41, 0x71))!!
        assertEquals(L3Layer.LTE_EMM, attach.layer)
        assertEquals("Attach Request", attach.name)
        assertEquals(true, attach.uplink)
        assertEquals("Tracking Area Update Accept", parse(L3.LTE_EMM_IN, bytes(*header, 0x07, 0x49, 0x00))!!.name)
        // A service request carries no message type: security header 12.
        assertEquals("Service Request", parse(L3.LTE_EMM_OUT, bytes(*header, 0xC7, 0x02, 0x11, 0x22))!!.name)
        val bearer = parse(L3.LTE_ESM_IN, bytes(*header, 0x52, 0x01, 0xC1, 0x00))!!
        assertEquals(L3Layer.LTE_ESM, bearer.layer)
        assertEquals("Activate Default EPS Bearer Context Request", bearer.name)
        assertTrue(parse(L3.LTE_EMM_IN, bytes(*header, 0x27, 0x00, 0x00))!!.name.contains("protected"))
        // Protected logs (0xB0E0/E1, 0xB0EA/EB): the message after the security header, when it reads whole, is the row;
        // the header stays beside it and in the log header.
        val esm = parse(L3.LTE_ESM_PROT_IN, bytes(*header, 0x27, 0x11, 0x22, 0x33, 0x44, 0x05, 0x02, 0x07, 0xD9))!!
        assertEquals(L3Layer.LTE_ESM, esm.layer)
        assertEquals("ESM Information Request", esm.name)
        assertEquals(listOf(0x02, 0x07, 0xD9), esm.pdu.map { it.toInt() and 0xFF })
        assertEquals(listOf(0x27, 0x11, 0x22, 0x33, 0x44, 0x05), esm.security!!.map { it.toInt() and 0xFF })
        assertEquals(10, esm.head!!.size)
        val tau = parse(L3.LTE_EMM_PROT_OUT, bytes(*header, 0x17, 0x11, 0x22, 0x33, 0x44, 0x05, 0x07, 0x48, 0x01, 0x0B, 0xF6, 0x00, 0xF1, 0x10, 0x00, 0x01, 0x01, 0x23, 0x45, 0x67, 0x89))!!
        assertEquals(L3Layer.LTE_EMM, tau.layer)
        assertEquals("Tracking Area Update Request", tau.name)
        assertEquals(true, tau.uplink)
        assertEquals("Identity Request", parse(L3.LTE_EMM_PROT_IN, bytes(*header, 0x27, 0x11, 0x22, 0x33, 0x44, 0x05, 0x07, 0x55, 0x01))!!.name)
        // Ciphertext, zeros, and bytes that only start like a message (a known type that does not read to its end): no row.
        assertNull(parse(L3.LTE_ESM_PROT_OUT, bytes(*header, 0x27, 0x11, 0xD0, 0x33, 0x44, 0x05, 0xAA, 0xBB)))
        assertNull(parse(L3.LTE_EMM_PROT_IN, bytes(*header, 0x27, 0x11, 0x22, 0x33, 0x44, 0x05, 0x70, 0x01, 0xD5, 0xD6, 0x7C, 0x89)))
        assertNull(parse(L3.LTE_EMM_PROT_OUT, bytes(*header, 0, 0, 0, 0, 0, 0, 0, 0)))
        assertNull(parse(L3.LTE_EMM_PROT_OUT, bytes(*header, 0x27, 0x11, 0x22, 0x33, 0x44, 0x05, 0x07, 0x48, 0x44, 0xD6, 0x10, 0xC2)))
        assertNull(parse(L3.LTE_EMM_PROT_IN, bytes(*header, 0x27, 0x11, 0x22, 0x33, 0x44, 0x05, 0x07, 0x46, 0x00)))
    }

    @Test
    fun nrNasIsNamedByItsMessageType() {
        // As an X85 writes it: version 1, release 15.4.0, then the message.
        val header = intArrayOf(1, 0, 0, 0, 15, 4, 0)
        assertEquals("Registration Request", parse(L3.NR_MM_OUT, bytes(*header, 0x7E, 0x00, 0x41, 0x79))!!.name)
        val session = parse(L3.NR_SM_IN, bytes(*header, 0x2E, 0x01, 0x01, 0xC2, 0x11))!!
        assertEquals(L3Layer.NR_SM, session.layer)
        assertEquals("PDU Session Establishment Accept", session.name)
        assertEquals(listOf(0x2E, 0x01, 0x01, 0xC2, 0x11), session.pdu.map { it.toInt() and 0xFF })
        // Table 9.7.1: the relay messages are 0x69–0x6D; 0x49–0x4B are not used.
        assertEquals("Relay Key Request", parse(L3.NR_MM_IN, bytes(*header, 0x7E, 0x00, 0x69))!!.name)
        assertEquals("Relay Authentication Response", parse(L3.NR_MM_IN, bytes(*header, 0x7E, 0x00, 0x6D))!!.name)
        assertEquals("5GMM message", parse(L3.NR_MM_IN, bytes(*header, 0x7E, 0x00, 0x49))!!.name)
        assertEquals("Remote UE Report", parse(L3.NR_SM_OUT, bytes(*header, 0x2E, 0x01, 0x01, 0xDA))!!.name)
        val complete = parse(L3.NR_MM_OUT, bytes(*header, 0x7E, 0x00, 0x43))!!
        assertEquals("Registration Complete", complete.name)
        assertEquals(L3Layer.NR_MM, complete.layer)
        assertEquals(true, complete.uplink)
        assertTrue(parse(L3.NR_MM_IN, bytes(*header, 0x7E, 0x02, 0x11, 0x22, 0x33, 0x44, 0x05))!!.name.contains("protected"))
        // Protected 5GMM logs (0xB808/0xB809): the readable message inside, else nothing.
        val update = parse(L3.NR_MM_PROT_IN, bytes(*header, 0x7E, 0x02, 0x11, 0x22, 0x33, 0x44, 0x05, 0x7E, 0x00, 0x54))!!
        assertEquals(L3Layer.NR_MM, update.layer)
        assertEquals("Configuration Update Command", update.name)
        assertEquals(listOf(0x7E, 0x02, 0x11, 0x22, 0x33, 0x44, 0x05), update.security!!.map { it.toInt() and 0xFF })
        // A 5GSM message from the network inside: PDU Session Release Command, PDU session 5, cause 36.
        val release = parse(L3.NR_MM_PROT_IN, bytes(*header, 0x7E, 0x02, 0x11, 0x22, 0x33, 0x44, 0x05, 0x2E, 0x05, 0x00, 0xD3, 0x24))!!
        assertEquals(L3Layer.NR_SM, release.layer)
        assertEquals("PDU Session Release Command", release.name)
        assertEquals(false, release.uplink)
        assertNull(parse(L3.NR_MM_PROT_OUT, bytes(*header, 0x7E, 0x02, 0x11, 0x22, 0x33, 0x44, 0x05, 0xAA)))
        // Truncated in the header, and an unknown version.
        assertNull(parse(L3.NR_MM_IN, bytes(*header, 0x7E, 0x00)))
        assertNull(parse(L3.NR_MM_IN, bytes(2, 0, 0, 0, 15, 4, 0, 0x7E, 0x00, 0x4E)))
    }

    @Test
    fun imsSipComesAsTextAfterItsCallId() {
        val callId = "abc123@example.invalid"
        val text = "SIP/2.0 200 OK\r\nCall-ID: $callId\r\nCSeq: 2 REGISTER\r\nContent-Length: 0\r\n\r\n"
        val body = text.toByteArray()
        fun header(direction: Int) = byteArrayOf(
            1, direction.toByte(), 0, callId.length.toByte(), (body.size - 1).toByte(), 0, body.size.toByte(), 0,
            7, 0, 200.toByte(), 0, 0xFF.toByte(), 0, 0, 0,
        )
        val received = L3.parse(1, 0, 1, L3.IMS_SIP, header(0) + callId.toByteArray() + body)!!
        assertEquals(L3Layer.SIP, received.layer)
        assertEquals(false, received.uplink)
        assertEquals("200 OK", received.name)
        assertEquals("REGISTER", received.detail)
        assertEquals(text, String(received.pdu))
        assertEquals(true, L3.parse(2, 0, 1, L3.IMS_SIP, header(1) + callId.toByteArray() + body)!!.uplink)
    }

    @Test
    fun imsSipPacketCaptureHeadersDecode() {
        val text = "INVITE tel:+49170000000 SIP/2.0\r\nCall-ID: cap-1@ue\r\nCSeq: 1 INVITE\r\nContent-Length: 0\r\n\r\n"
        val body = text.toByteArray()
        // Exact 16-byte 0x156E v1 header written by modemd/efira-diagd.c sip_on_msg().
        val diagHdr = ByteArray(16).apply {
            this[0] = 1
            this[1] = 1
            this[4] = (body.size and 0xFF).toByte(); this[5] = (body.size shr 8).toByte()
            this[6] = this[4]; this[7] = this[5]
        }
        val qc = L3.parse(3, 1_000L, 1, L3.IMS_SIP, diagHdr + body)!!
        assertEquals(L3Layer.SIP, qc.layer)
        assertEquals(true, qc.uplink)
        assertEquals("INVITE", qc.name)
        assertEquals(text, String(qc.pdu))

        // Exact 7-byte common 0x03 header written by modemd/efira-sdmd.c sdm_on_sip().
        val respText = "SIP/2.0 180 Ringing\r\nCall-ID: cap-1@ue\r\nCSeq: 1 INVITE\r\nContent-Length: 0\r\n\r\n"
        val respBody = respText.toByteArray()
        val sdmHdr = byteArrayOf(0x40, 0x41, 2, (respBody.size and 0xFF).toByte(), (respBody.size shr 8).toByte(), 0, 0)
        val sdmCode = com.efira.app.modem.sec.SdmRaw.signalCode(0x01, 0x03)
        val sdm = com.efira.app.modem.sec.SdmDecode.log(
            QcLogRaw(4, 2_000L, 1, sdmCode, sdmHdr + respBody),
            com.efira.app.modem.sec.SdmState(),
        ) as L3Message
        assertEquals(L3Layer.SIP, sdm.layer)
        assertEquals(false, sdm.uplink)
        assertEquals("180 Ringing", sdm.name)
        assertEquals("INVITE", sdm.detail)
        assertEquals(respText, String(sdm.pdu))
    }

    private fun hex(s: String) = s.replace(" ", "").chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    @Test
    fun gsmSignallingIsNamed() {
        // GSM RR (0x512F): CCCH downlink, an Immediate Assignment (header type, then the message after its L2 pseudo
        // length).
        val ia = L3.parse(1, 0, 1, L3.GSM_RR_LOG, hex("83 3f 17 2d 06 3f 10 0e 20 4a 7f 6c 56 01 00 4e a5 00 a0 96 74 4b 2b 2b 2b 2b"))!!
        assertEquals(L3Layer.GSM_RR, ia.layer)
        assertEquals("CCCH", ia.channel)
        assertEquals("Immediate Assignment", ia.name)
        assertEquals(false, ia.uplink)
        assertEquals(0x2d, ia.pdu[0].toInt() and 0xFF)
        assertEquals(L3Kind(L3Group.GERAN, "RR", "Immediate Assignment"), L3Kinds.of(ia))
        // GPRS RLC/MAC (0x5226): direction picks the list (uplink Ack/Nack sent down, EGPRS downlink Ack/Nack sent up).
        assertEquals("Packet Uplink Ack/Nack", L3.parse(2, 0, 1, L3.GPRS_MAC_LOG, hex("83 09 0a 24 0b 19 02 c0 5d 72 1e c2 30"))!!.name)
        val ack = L3.parse(3, 0, 1, L3.GPRS_MAC_LOG, hex("03 08 16 21 8b fe f8 21 ec 2b 0b 2b"))!!
        assertEquals("EGPRS Packet Downlink Ack/Nack", ack.name)
        assertEquals(true, ack.uplink)
        // GPRS NAS (0x5230): 1 is downlink; the protocol discriminator picks GMM or SM.
        val accept = L3.parse(4, 0, 1, L3.GPRS_NAS_LOG, hex("01 02 04 00 08 02 00 00"))!!
        assertEquals(L3Layer.GMM, accept.layer)
        assertEquals("Attach Accept", accept.name)
        assertEquals(false, accept.uplink)
        val request = L3.parse(5, 0, 1, L3.GPRS_NAS_LOG, hex("00 41 03 00 0a 41 05"))!!
        assertEquals(L3Layer.GSM_SM, request.layer)
        assertEquals("Activate PDP Context Request", request.name)
        assertEquals(L3Kind(L3Group.NAS, "SM", "Activate PDP Context Request"), L3Kinds.of(request))
    }

    /** 3G RRC (0x412F): logged samples of cell broadcast, and fake messages on other channels. */
    @Test
    fun wcdmaRrcIsNamedByItsChannelAndFirstBits() {
        // The newer form: UARFCN and scrambling code after the length. A BCH block as sent.
        val bch = parse(L3.WCDMA_RRC_LOG, hex("84281f00a7298d01a143f686e52a22282f36928cc1852026d2519830afacda4a330614909b4944"))!!
        assertEquals(L3Layer.UMTS_RRC, bch.layer)
        assertEquals("BCCH-BCH", bch.channel)
        assertEquals("System Information-BCH", bch.name)
        assertEquals(10663, bch.arfcn)
        assertEquals(397, bch.pci)
        assertEquals(31, bch.pdu.size)
        assertEquals(L3Kind(L3Group.UMTS, "BCCH-BCH", "System Information-BCH"), L3Kinds.of(bch))
        // A block the modem assembled: its number (67, an extension block) before it.
        val sib19 = parse(L3.WCDMA_RRC_LOG, hex("89282a00a7298d014365010240c80ea200618385110030071ba8801819c954400c1a2d7220049e22178885e22178885e2210"))!!
        assertEquals("SysInfoType 19", sib19.name)
        assertEquals("BCCH-BCH", sib19.channel)
        assertEquals(41, sib19.pdu.size)
        // Block 31 (25.331's extensionType) does not say which extension: an SDX55 sent an 11bis and a 19 under it.
        val extension = parse(L3.WCDMA_RRC_LOG, hex("f0282500a62990011f8685298e284d268094df941e934010a9b53a332e8368a9b50a332552b8a9b53a332c43a8"))!!
        assertEquals(L3.UMTS_EXTENSION_SIB, extension.name)
        assertEquals(36, extension.pdu.size)
        assertEquals("MIB", parse(L3.WCDMA_RRC_LOG, hex("fe 00 03 00 00 11 22"))!!.name)
        // The older form (no cell): channel, bearer, length, message. DL-DCCH with no integrity check, message 15.
        val release = parse(L3.WCDMA_RRC_LOG, bytes(3, 2, 2, 0, 0x3C, 0x00))!!
        assertEquals("RRC Connection Release", release.name)
        assertEquals("DL-DCCH", release.channel)
        assertEquals(false, release.uplink)
        assertNull(release.arfcn)
        // With the check: its bit, 36 bits of it, then uplink message 8 (bits 37–41).
        val report = parse(L3.WCDMA_RRC_LOG, bytes(1, 2, 6, 0, 0x80, 0, 0, 0, 0x02, 0x00))!!
        assertEquals("Measurement Report", report.name)
        assertEquals(true, report.uplink)
        assertEquals("RRC Connection Request", parse(L3.WCDMA_RRC_LOG, bytes(0, 0, 1, 0, 0x20))!!.name)
        assertEquals("RRC Connection Setup", parse(L3.WCDMA_RRC_LOG, bytes(2, 0, 1, 0, 0x30))!!.name)
        assertEquals("Paging Type 1", parse(L3.WCDMA_RRC_LOG, bytes(0x86, 0, 1, 0, 0xA7, 0x29, 0x8D, 0x01, 0x00))!!.name)
        // Channel 0x8A (System Information Container): leads with block-type byte 0x44 (68) before the UPER PDU.
        val container = parse(
            L3.WCDMA_RRC_LOG,
            hex(
                "8a288900bf29d700440041c4240192b86e03d0d858449c464604004f92468427802440c0420fc66ce0068953610f004a0a1b2c310b6b4023030020cafffffab088012a80d03a00ff03fffc1210f0290c0a8018000c8df2b15e6107f000003f5bca67032024789016640802008800c0445cac401ac2409b202018022198007886016db1a004308940b23085e8000c050000",
            ),
        )!!
        assertEquals("System Information Container", container.name)
        assertEquals(10687, container.arfcn)
        assertEquals(215, container.pci)
        assertEquals(136, container.pdu.size)
        assertNull(parse(L3.WCDMA_RRC_LOG, bytes(3, 2, 9, 0, 0x3C, 0x00)))
    }

    @Test
    fun umtsNasGoesToItsOwnReaderAndSaysItsDirection() {
        // 0x713A: direction, length (32 bits), message. Through the logs' entry point: the code lies inside the range
        // a Shannon modem's signalling is stored under.
        fun log(vararg payload: Int) = QcDecode.log(QcLogRaw(1, 0, 1, L3.UMTS_NAS_LOG, bytes(*payload))) as L3Message?
        val request = log(1, 2, 0, 0, 0, 0x05, 0x08)!!
        assertEquals(L3Layer.GSM_MM, request.layer)
        assertEquals("Location Updating Request", request.name)
        assertEquals(true, request.uplink)
        assertEquals(false, log(0, 2, 0, 0, 0, 0x08, 0x02)!!.uplink)
        // SMS and supplementary services, also listed under NAS.
        val sms = log(1, 2, 0, 0, 0, 0x09, 0x01)!!
        assertEquals(L3Layer.SMS, sms.layer)
        assertEquals("CP-Data", sms.name)
        assertEquals(L3Kind(L3Group.NAS, "SMS", "CP-Data"), L3Kinds.of(sms))
        val ss = log(0, 2, 0, 0, 0, 0x0B, 0x3A)!!
        assertEquals(L3Layer.SS, ss.layer)
        assertEquals("SS Facility", ss.name)
    }

    @Test
    fun aShannon3gBchBlockLoggedTwiceIsShownOnce() {
        val stream = L3Stream()
        // Common signalling (0x6103): 3G RRC on the BCH, downlink, 8 octets; a fake block, SFN′ 11, then 12.
        fun log(number: Long, at: Long, payload: String) = QcDecode.log(QcLogRaw(number, at, 1, 0x6103, hex(payload)), stream) as L3Message?
        assertEquals("System Information-BCH", log(1, 1_000, "3032020800 0166101f09105000")!!.name)
        assertNull(log(2, 1_000, "3032020800 0166101f09105000"))
        // The next frame's block is a different one; the same bytes a minute later aren't a duplicate either.
        assertEquals("System Information-BCH", log(3, 1_020, "3032020800 0186101f09105000")!!.name)
        assertEquals("System Information-BCH", log(4, 61_020, "3032020800 0186101f09105000")!!.name)
        // Read alone (no stream), each one is kept.
        assertEquals("System Information-BCH", (QcDecode.log(QcLogRaw(2, 1_000, 1, 0x6103, hex("3032020800 0166101f09105000"))) as L3Message).name)
    }

    @Test
    fun aPacketSideMessageInBothNasLogsIsShownOnce() {
        val stream = L3Stream()
        fun log(number: Long, at: Long, code: Int, payload: String) = QcDecode.log(QcLogRaw(number, at, 1, code, hex(payload)), stream) as L3Message?
        // An attach accept in GPRS's own log, then the same in the all-2G/3G-NAS log: one message.
        assertEquals("Attach Accept", log(1, 1_000, L3.GPRS_NAS_LOG, "01 02 04 00 08 02 00 00")!!.name)
        assertNull(log(2, 1_010, L3.UMTS_NAS_LOG, "00 04 00 00 00 08 02 00 00"))
        // The reverse order, and a circuit-switched message only one log has.
        assertEquals("Attach Complete", log(3, 2_000, L3.UMTS_NAS_LOG, "01 02 00 00 00 08 03")!!.name)
        assertNull(log(4, 2_005, L3.GPRS_NAS_LOG, "00 03 02 00 08 03"))
        assertEquals("Location Updating Accept", log(5, 2_010, L3.UMTS_NAS_LOG, "00 02 00 00 00 05 02")!!.name)
        // The same message again later is a separate message.
        assertEquals("Attach Complete", log(6, 9_000, L3.GPRS_NAS_LOG, "00 03 02 00 08 03")!!.name)
    }

    @Test
    fun theMibIsTheModemsMibLog() {
        // 0xB0C1 version 2 as a Snapdragon 750G wrote it with SIB1 after airplane mode.
        val mib = parse(L3.LTE_MIB_LOG, hex("026e004006000048030264"))!!
        assertEquals(L3Layer.LTE_RRC, mib.layer)
        assertEquals("BCCH-BCH", mib.channel)
        assertEquals("Master Information Block", mib.name)
        assertEquals(false, mib.uplink)
        assertEquals(110, mib.pci)
        assertEquals(1600, mib.arfcn)
        // Logs of versions 1 and 3 as modems wrote them.
        assertEquals(1300, parse(L3.LTE_MIB_LOG, hex("010001140554000264"))!!.arfcn)
        assertEquals(6200, parse(L3.LTE_MIB_LOG, hex("03160138180000d403023204"))!!.arfcn)
        // No bandwidth, an unknown version, a truncated log: no message.
        assertNull(parse(L3.LTE_MIB_LOG, hex("026e004006000048030263")))
        assertNull(parse(L3.LTE_MIB_LOG, hex("116e004006000048030264000000000000")))
        assertNull(parse(L3.LTE_MIB_LOG, hex("026e0040060000")))
    }
}
