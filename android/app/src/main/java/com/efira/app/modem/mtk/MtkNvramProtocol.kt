package com.efira.app.modem.mtk

/**
 * Reading an NVRAM record through the modem's own NVRAM task: MSG_ID_NVRAM_READ_REQ is injected from the NVRAM module
 * to itself (so its confirm goes back to that module and only the log sees it), and MSG_ID_NVRAM_READ_CNF is caught in
 * the log as a protocol-stack message: record 0x15 of kind 0, its 8-byte head (with flag 4 a caller address after it),
 * u16 source and destination module, u16 SAP, u16 message, u32 local parameters' length, u32 peer buffer's, two
 * addresses, then the local parameters and the peer buffer.
 *
 * nvram_read_req_struct (16 bytes): the local parameters' header (u8 ref_count 1, u8 0, u16 length), u8 access_id,
 * three spare bytes, u32 file_idx (the LID), u16 para (the record, from 1), u16 rec_amount. nvram_read_cnf_struct (20):
 * the header, access_id at 4, file_idx at 8, para at 12, u16 length at 14, u8 result at 16 (0 = read). The peer buffer:
 * u16 pdu_len, u8 ref_count, u8 0, u16 free header space, u16 free tail space, then the record. The message struct the
 * modem's DHL takes (ilmessage, 32 bytes): u16 source, u16 destination, u16 SAP, u16 message at 0, 2, 4, 6, the local
 * parameters' length (u16) at 10, the local parameters pointer at 16; the peer buffer's length (u16) at 20, its pointer
 * at 24, its ref_count (u8) at 28 — the database names 10 and 20 as the lengths of the two pointers.
 *
 * Writing: MSG_ID_NVRAM_WRITE_REQ the same way, nvram_write_req_struct (16 bytes: the header, access_id at 4, file_idx at
 * 8, para at 12) and the whole record as the peer buffer's bytes (the modem builds the buffer's own header); its confirm,
 * nvram_write_cnf_struct (16): access_id at 4, file_idx at 8, para at 12, u8 result at 14 (0 = written). Every layout
 * here was read off a Dimensity 8400's database and its log (the modem's own reads and writes of NVRAM in it have the
 * same shape); the numbers come from the phone's own database.
 */
class MtkNvramProtocol(
    /** DHL_CMD_INJECT_ILM, DHL_CMD_SET_PARTIAL_PRIM_MOD_FILTER, DHL_CMD_SET_PARTIAL_PRIM_SAP_FILTER. */
    val inject: Int,
    val moduleFilter: Int,
    val sapFilter: Int,
    /** MOD_NVRAM, PS_NVRAM_SAP. */
    val module: Int,
    val sap: Int,
    /** MSG_ID_NVRAM_READ_REQ, MSG_ID_NVRAM_READ_CNF. */
    val readRequest: Int,
    val readConfirm: Int,
    /** MSG_ID_NVRAM_WRITE_REQ, MSG_ID_NVRAM_WRITE_CNF; null where the database does not name them. */
    val writeRequest: Int? = null,
    val writeConfirm: Int? = null,
) {
    /** What a confirm said: [result] the modem's code (0 = done), [bytes] the record (a read's; empty for a write). */
    class Confirm(val access: Int, val lid: Int, val record: Int, val result: Int, val bytes: ByteArray)

    /** The injected message reading record [record] (from 1) of LID [lid], tagged [access]. */
    fun readMessage(lid: Int, record: Int, access: Int): ByteArray {
        val local = ByteArray(READ_REQ_SIZE)
        local[0] = 1
        u16(local, 2, READ_REQ_SIZE)
        local[4] = access.toByte()
        u32(local, 8, lid)
        u16(local, 12, record)
        u16(local, 14, 1)
        val message = ByteArray(ILM_SIZE)
        u16(message, 0, module)
        u16(message, 2, module)
        u16(message, 4, sap)
        u16(message, 6, readRequest)
        u16(message, 10, READ_REQ_SIZE)
        return MtkInject.payload(message, LOCAL_POINTER, PEER_POINTER, local, null)
    }

    /** The injected message writing [data] as record [record] (from 1) of LID [lid], tagged [access]. */
    fun writeMessage(lid: Int, record: Int, access: Int, data: ByteArray): ByteArray {
        val request = writeRequest ?: throw IllegalStateException("no write request in the database")
        require(data.isNotEmpty() && data.size <= 0xFFFF) { "a record of ${data.size} bytes" }
        val local = ByteArray(WRITE_REQ_SIZE)
        local[0] = 1
        u16(local, 2, WRITE_REQ_SIZE)
        local[4] = access.toByte()
        u32(local, 8, lid)
        u16(local, 12, record)
        val message = ByteArray(ILM_SIZE)
        u16(message, 0, module)
        u16(message, 2, module)
        u16(message, 4, sap)
        u16(message, 6, request)
        u16(message, 10, WRITE_REQ_SIZE)
        u16(message, 20, data.size)
        message[28] = 1
        return MtkInject.payload(message, LOCAL_POINTER, PEER_POINTER, local, data)
    }

    /** The write confirm in log record [bytes], or null when it is none of the NVRAM module. */
    fun written(bytes: ByteArray): Confirm? {
        val confirm = writeConfirm ?: return null
        val local = local(bytes, confirm, WRITE_CNF_SIZE) ?: return null
        return Confirm(bytes[local + 4].toInt() and 0xFF, u32(bytes, local + 8), u16(bytes, local + 12), bytes[local + 14].toInt() and 0xFF, ByteArray(0))
    }

    /** Where the local parameters of message [message] begin in log record [bytes], at least [size] of them. */
    private fun local(bytes: ByteArray, message: Int, size: Int): Int? {
        if (bytes.size < 12 || (bytes[0].toInt() and 0xFF) != 0x15 || bytes[5].toInt() != 0) return null
        val head = 8 + if ((bytes[4].toInt() and 4) != 0) 4 else 0
        if (bytes.size < head + 24) return null
        if (u16(bytes, head + 6) != message || u16(bytes, head) != module || u16(bytes, head + 2) != module) return null
        val localLength = u32(bytes, head + 8)
        val peerLength = u32(bytes, head + 12)
        if (localLength < size || peerLength < 0 || head.toLong() + 24 + localLength + peerLength > bytes.size) return null
        return head + 24
    }

    /** The confirm in log record [bytes], or null when it is no read confirm of the NVRAM module. */
    fun confirm(bytes: ByteArray): Confirm? {
        if (bytes.size < 12 || (bytes[0].toInt() and 0xFF) != 0x15 || bytes[5].toInt() != 0) return null
        val head = 8 + if ((bytes[4].toInt() and 4) != 0) 4 else 0
        if (bytes.size < head + 24) return null
        if (u16(bytes, head + 6) != readConfirm || u16(bytes, head) != module || u16(bytes, head + 2) != module) return null
        val localLength = u32(bytes, head + 8)
        val peerLength = u32(bytes, head + 12)
        val local = head + 24
        if (localLength < 17 || peerLength < 0 || local.toLong() + localLength + peerLength > bytes.size) return null
        val result = bytes[local + 16].toInt() and 0xFF
        val data = if (peerLength >= 8) {
            val pdu = u16(bytes, local + localLength)
            val start = local + localLength + 8
            bytes.copyOfRange(start, minOf(start + pdu, local + localLength + peerLength))
        } else {
            ByteArray(0)
        }
        return Confirm(bytes[local + 4].toInt() and 0xFF, u32(bytes, local + 8), u16(bytes, local + 12), result, data)
    }

    companion object {
        const val ILM_SIZE = 32
        const val READ_REQ_SIZE = 16
        const val WRITE_REQ_SIZE = 16
        const val WRITE_CNF_SIZE = 16
        val LOCAL_POINTER = MtkInject.Field(16, 4)
        val PEER_POINTER = MtkInject.Field(24, 4)

        private fun u16(b: ByteArray, at: Int, v: Int) {
            b[at] = v.toByte()
            b[at + 1] = (v ushr 8).toByte()
        }

        private fun u32(b: ByteArray, at: Int, v: Int) {
            for (k in 0 until 4) b[at + k] = (v ushr (8 * k)).toByte()
        }

        private fun u16(b: ByteArray, at: Int): Int = (b[at].toInt() and 0xFF) or ((b[at + 1].toInt() and 0xFF) shl 8)

        private fun u32(b: ByteArray, at: Int): Int = u16(b, at) or (u16(b, at + 2) shl 16)
    }
}
