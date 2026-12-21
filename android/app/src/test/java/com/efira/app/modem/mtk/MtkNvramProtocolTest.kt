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
    private val protocol = MtkNvramProtocol(
        inject = 0x0E, moduleFilter = 0x29, sapFilter = 0x2A, module = 7, sap = 4, readRequest = 7759, readConfirm = 7760, writeRequest = 7761, writeConfirm = 7762,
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
}
