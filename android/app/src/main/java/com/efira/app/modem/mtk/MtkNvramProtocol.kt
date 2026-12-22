package com.efira.app.modem.mtk

/**
 * Reading an NVRAM record through the modem's own NVRAM task: MSG_ID_NVRAM_READ_REQ is injected from the NVRAM module
 * to itself (so its confirm goes back to that module and only the log sees it), and MSG_ID_NVRAM_READ_CNF is caught in
 * the log as a protocol-stack message: record 0x15 of kind 0, its 8-byte head (with flag 4 a caller address after it),
 * u16 source and destination module, u16 SAP, u16 message, u32 local parameters' length, u32 peer buffer's, two
 * addresses, then the local parameters and the peer buffer.
 *
 * The local parameters (nvram_read_req_struct …) begin with a header (u8 ref_count 1, u8 0, u16 length) and u8 access_id
 * at 4; then file_idx (the LID), para (the record, from 1), in a read request rec_amount, in a confirm result (u8, 0 =
 * done), at offsets that differ by build ([Fields], from the database): file_idx is u32 at 8 on a Dimensity 8400, u16 at
 * 6 on an 800U, and the rest moves with it. The peer buffer: u16 pdu_len, u8 ref_count, u8 0, u16 free header space, u16
 * free tail space, then the record. The message struct the
 * modem's DHL takes (ilmessage, 32 bytes): u16 source, u16 destination, u16 SAP, u16 message at 0, 2, 4, 6, the local
 * parameters' length (u16) at 10, the local parameters pointer at 16; the peer buffer's length (u16) at 20, its pointer
 * at 24, its ref_count (u8) at 28 — the database names 10 and 20 as the lengths of the two pointers.
 *
 * Writing: MSG_ID_NVRAM_WRITE_REQ the same way, with the whole record as the peer buffer's bytes (the modem builds the
 * buffer's own header). The message struct is the same in the databases of both chips, and the modems' own NVRAM
 * messages in their logs have the shapes above; the numbers come from the phone's own database.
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
    val readRequest: Message,
    val readConfirm: Message,
    /** MSG_ID_NVRAM_WRITE_REQ, MSG_ID_NVRAM_WRITE_CNF; null where the database does not name them. */
    val writeRequest: Message? = null,
    val writeConfirm: Message? = null,
) {
    /** A message's [number] and where its local parameters have their fields. */
    class Message(val number: Int, val fields: Fields)

    /** Local parameters of [size] bytes: file_idx, para; rec_amount of a read request; result of a confirm. */
    class Fields(val size: Int, val lid: MtkInject.Field, val record: MtkInject.Field, val amount: MtkInject.Field? = null, val result: MtkInject.Field? = null)

    /** What a confirm said: [result] the modem's code (0 = done), [bytes] the record (a read's; empty for a write). */
    class Confirm(val access: Int, val lid: Int, val record: Int, val result: Int, val bytes: ByteArray)

    /** The injected message reading record [record] (from 1) of LID [lid], tagged [access]. */
    fun readMessage(lid: Int, record: Int, access: Int): ByteArray {
        val local = local(readRequest.fields, lid, record, access)
        val message = ByteArray(ILM_SIZE)
        u16(message, 0, module)
        u16(message, 2, module)
        u16(message, 4, sap)
        u16(message, 6, readRequest.number)
        u16(message, 10, local.size)
        return MtkInject.payload(message, LOCAL_POINTER, PEER_POINTER, local, null)
    }

    /** The injected message writing [data] as record [record] (from 1) of LID [lid], tagged [access]. */
    fun writeMessage(lid: Int, record: Int, access: Int, data: ByteArray): ByteArray {
        val request = writeRequest ?: throw IllegalStateException("no write request in the database")
        require(data.isNotEmpty() && data.size <= 0xFFFF) { "a record of ${data.size} bytes" }
        val local = local(request.fields, lid, record, access)
        val message = ByteArray(ILM_SIZE)
        u16(message, 0, module)
        u16(message, 2, module)
        u16(message, 4, sap)
        u16(message, 6, request.number)
        u16(message, 10, local.size)
        u16(message, 20, data.size)
        message[28] = 1
        return MtkInject.payload(message, LOCAL_POINTER, PEER_POINTER, local, data)
    }

    /** A request's local parameters. */
    private fun local(fields: Fields, lid: Int, record: Int, access: Int): ByteArray {
        require(fields.lid.size >= 4 || lid ushr (8 * fields.lid.size) == 0) { "LID $lid in ${fields.lid.size} bytes" }
        val local = ByteArray(fields.size)
        local[0] = 1
        u16(local, 2, fields.size)
        local[4] = access.toByte()
        MtkInject.put(local, fields.lid, lid.toLong() and 0xFFFFFFFFL)
        MtkInject.put(local, fields.record, record.toLong())
        fields.amount?.let { MtkInject.put(local, it, 1) }
        return local
    }

    /** The write confirm in log record [bytes], or null when it is none of the NVRAM module. */
    fun written(bytes: ByteArray): Confirm? = writeConfirm?.let { confirm(bytes, it) { _, _ -> ByteArray(0) } }

    /** The confirm in log record [bytes], or null when it is no read confirm of the NVRAM module. */
    fun confirm(bytes: ByteArray): Confirm? = confirm(bytes, readConfirm) { peer, end ->
        if (end - peer < 8) return@confirm ByteArray(0)
        val start = peer + 8
        bytes.copyOfRange(start, minOf(start + u16(bytes, peer), end))
    }

    /** Message [message] in log record [bytes]; [data] makes its bytes of where the peer buffer begins and ends. */
    private fun confirm(bytes: ByteArray, message: Message, data: (Int, Int) -> ByteArray): Confirm? {
        val fields = message.fields
        val result = fields.result ?: return null
        if (bytes.size < 12 || (bytes[0].toInt() and 0xFF) != 0x15 || bytes[5].toInt() != 0) return null
        val head = 8 + if ((bytes[4].toInt() and 4) != 0) 4 else 0
        if (bytes.size < head + 24) return null
        if (u16(bytes, head + 6) != message.number || u16(bytes, head) != module || u16(bytes, head + 2) != module) return null
        val localLength = u32(bytes, head + 8)
        val peerLength = u32(bytes, head + 12)
        val local = head + 24
        if (localLength < fields.size || peerLength < 0 || local.toLong() + localLength + peerLength > bytes.size) return null
        fun field(field: MtkInject.Field): Int = (0 until field.size).fold(0) { value, k -> value or ((bytes[local + field.offset + k].toInt() and 0xFF) shl (8 * k)) }
        val peer = local + localLength
        return Confirm(bytes[local + 4].toInt() and 0xFF, field(fields.lid), field(fields.record), field(result), data(peer, peer + peerLength))
    }

    companion object {
        const val ILM_SIZE = 32
        val LOCAL_POINTER = MtkInject.Field(16, 4)
        val PEER_POINTER = MtkInject.Field(24, 4)

        private fun u16(b: ByteArray, at: Int, v: Int) {
            b[at] = v.toByte()
            b[at + 1] = (v ushr 8).toByte()
        }

        private fun u16(b: ByteArray, at: Int): Int = (b[at].toInt() and 0xFF) or ((b[at + 1].toInt() and 0xFF) shl 8)

        private fun u32(b: ByteArray, at: Int): Int = u16(b, at) or (u16(b, at + 2) shl 16)
    }
}
