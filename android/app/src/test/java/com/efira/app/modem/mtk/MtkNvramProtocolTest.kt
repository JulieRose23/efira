package com.efira.app.modem.mtk

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The NVRAM read and write requests and their confirms, with a Dimensity 8400's numbers (MOD_NVRAM 7, PS_NVRAM_SAP 4,
 * READ_REQ 7759, READ_CNF 7760, WRITE_REQ 7761, WRITE_CNF 7762, DHL_CMD_INJECT_ILM 0x0E). The confirms' heads are real
 * ones from that phone's log (the modem's own read of LID 0x0B48, its emergency number list, and write of 0x0992), turned
 * to the NVRAM module and cut to a short record.
 */
class MtkNvramProtocolTest {
    private fun message(number: Int, size: Int, lid: Pair<Int, Int>, record: Int, amount: Int? = null, result: Int? = null) = MtkNvramProtocol.Message(
        number, MtkNvramProtocol.Fields(size, MtkInject.Field(lid.first, lid.second), MtkInject.Field(record, 2), amount?.let { MtkInject.Field(it, 2) }, result?.let { MtkInject.Field(it, 1) }),
    )

    private val protocol = MtkNvramProtocol(
        inject = 0x0E, moduleFilter = 0x29, sapFilter = 0x2A, module = 7, sap = 4,
        readRequest = message(7759, 16, 8 to 4, 12, amount = 14), readConfirm = message(7760, 20, 8 to 4, 12, result = 16),
        writeRequest = message(7761, 16, 8 to 4, 12), writeConfirm = message(7762, 16, 8 to 4, 12, result = 14),
    )

    /** A Dimensity 800U's: MOD_NVRAM 6, the LID a u16. */
    private val narrow = MtkNvramProtocol(
        inject = 0x0E, moduleFilter = 0x29, sapFilter = 0x2A, module = 6, sap = 4,
        readRequest = message(7562, 12, 6 to 2, 8, amount = 10), readConfirm = message(7563, 14, 6 to 2, 8, result = 12),
        writeRequest = message(7564, 10, 6 to 2, 8), writeConfirm = message(7565, 12, 6 to 2, 8, result = 10),
    )

    private fun hex(s: String): ByteArray = s.replace(" ", "").chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    @Test
    fun readRequestIsLaidOutAsTheModemsOwn() {
        val expected = hex(
            "02 1000 1800" +
                "0700 0700 0400 4f1e 0000 1000 00000000 10000000 00000000 00000000 00000000" +
                "00" +
                "01 00 1000 5a 000000 480b0000 0100 0100",
        )
        assertArrayEquals(expected, protocol.readMessage(lid = 0x0B48, record = 1, access = 0x5A))
    }

    /** A confirm record: the head as the log had it, source and destination [destination], [data] as the record. */
    private fun confirmRecord(destination: Int, data: ByteArray, result: Int = 0): ByteArray {
        val local = hex("010b1400 5a000000 480b0000 0100") + byteArrayOf(data.size.toByte(), (data.size shr 8).toByte(), result.toByte(), 0, 0, 0)
        val peer = byteArrayOf(data.size.toByte(), (data.size shr 8).toByte(), 1, 0, 0, 0, 0, 0) + data
        val length = 36 + local.size + peer.size
        val head = hex("15") + byteArrayOf(length.toByte(), (length shr 8).toByte(), 0) + hex("0400f8fc 044f0b90 0700") +
            byteArrayOf(destination.toByte(), (destination shr 8).toByte()) + hex("0400 501e") +
            byteArrayOf(local.size.toByte(), 0, 0, 0, peer.size.toByte(), 0, 0, 0) + hex("e8dee526 40134326")
        return head + local + peer
    }

    @Test
    fun confirmGivesTheRecord() {
        val data = "191\u0000\u0000\u0000".toByteArray()
        val confirm = protocol.confirm(confirmRecord(7, data))
        assertNotNull(confirm)
        assertEquals(0x5A, confirm!!.access)
        assertEquals(0x0B48, confirm.lid)
        assertEquals(1, confirm.record)
        assertEquals(0, confirm.result)
        assertArrayEquals(data, confirm.bytes)
    }

    @Test
    fun confirmToAnotherModuleIsNotOurs() {
        assertNull(protocol.confirm(confirmRecord(466, ByteArray(4))))
    }

    @Test
    fun refusalKeepsItsCode() {
        assertEquals(3, protocol.confirm(confirmRecord(7, ByteArray(0), result = 3))!!.result)
    }

    @Test
    fun writeRequestCarriesTheRecordAsItsPeerBuffer() {
        val data = ByteArray(132) { it.toByte() }
        val expected = hex(
            "02 1000 1800" +
                "0700 0700 0400 511e 0000 1000 0000 0000 10000000 8400 0000 84000000 01 00 00 00" +
                "00" +
                "01 00 1000 5a 000000 92090000 0100 0000" +
                "00",
        ) + data
        assertArrayEquals(expected, protocol.writeMessage(lid = 0x0992, record = 1, access = 0x5A, data = data))
    }

    /** A write confirm as the log had it (the modem's own write of LID 0x0992), source and destination [destination]. */
    private fun writtenRecord(destination: Int, result: Int): ByteArray {
        val local = hex("01091000 5a000000 92090000 0100") + byteArrayOf(result.toByte(), 0x25)
        val length = 36 + local.size
        return hex("15") + byteArrayOf(length.toByte(), 0, 0) + hex("0400f8fc 044f0b90 0700") +
            byteArrayOf(destination.toByte(), (destination shr 8).toByte()) + hex("0400 521e") +
            byteArrayOf(local.size.toByte(), 0, 0, 0, 0, 0, 0, 0) + hex("e8dee526 00000000") + local
    }

    @Test
    fun writeConfirmGivesItsResult() {
        val written = protocol.written(writtenRecord(7, 0))
        assertNotNull(written)
        assertEquals(0x5A, written!!.access)
        assertEquals(0x0992, written.lid)
        assertEquals(1, written.record)
        assertEquals(0, written.result)
        assertEquals(5, protocol.written(writtenRecord(7, 5))!!.result)
        assertNull(protocol.written(writtenRecord(1010, 0)))
        assertNull(protocol.confirm(writtenRecord(7, 0)))
    }

    @Test
    fun narrowRequests() {
        assertArrayEquals(
            hex("02 1000 1800" + "0600 0600 0400 8a1d 0000 0c00 00000000 0c000000 00000000 00000000 00000000" + "00" + "01 00 0c00 5a 00 c003 0100 0100"),
            narrow.readMessage(lid = 0x03C0, record = 1, access = 0x5A),
        )
        // The local parameters as in the modem's own write of LID 0x0A81 in a log: 01.. 0a00 01.. 810a 0100.
        assertArrayEquals(
            hex("02 1000 1800" + "0600 0600 0400 8c1d 0000 0a00 0000 0000 0a000000 0200 0000 02000000 01 00 00 00" + "00" + "01 00 0a00 01 00 810a 0100" + "00" + "aabb"),
            narrow.writeMessage(lid = 0x0A81, record = 1, access = 1, data = hex("aabb")),
        )
    }

    @Test
    fun narrowConfirms() {
        // The modem's own confirm of that write as the log had it, turned to the NVRAM module (it was for 0x17).
        val written = narrow.written(hex("152c0000 0000f8f8 0600 0600 0400 8d1d 0c000000 00000000 10e32e2a 00000000 01240c00 01f7 810a 0100 00f2"))!!
        assertEquals(listOf(1, 0x0A81, 1, 0), listOf(written.access, written.lid, written.record, written.result))
        // A read's, made up in the same shape: three bytes of a record.
        val read = narrow.confirm(hex("15390000 0000f8f8 0600 0600 0400 8b1d 0e000000 0b000000 10e32e2a 7ce42e2a 01000e00 5a00 c003 0200 0300 0000" + "0300 01 00 0000 0000" + "010203"))!!
        assertEquals(listOf(0x5A, 0x03C0, 2, 0), listOf(read.access, read.lid, read.record, read.result))
        assertArrayEquals(hex("010203"), read.bytes)
        // Parameters of the other build's size are not this one's.
        assertNull(protocol.confirm(hex("15390000 0000f8f8 0700 0700 0400 501e 0e000000 0b000000 10e32e2a 7ce42e2a 01000e00 5a00 c003 0200 0300 0000" + "0300 01 00 0000 0000" + "010203")))
    }
}
