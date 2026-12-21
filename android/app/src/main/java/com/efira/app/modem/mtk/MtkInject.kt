package com.efira.app.modem.mtk

/**
 * A message handed to one of the modem's modules through its DHL (command DHL_CMD_INJECT_ILM; the helper wraps it in a
 * tool command record). Structs travel with their pointers resolved: u8 the struct's pointer count, a u16 per pointer
 * (the byte offset of its field in the struct, 0xFFFF for none), the struct's bytes — each pointer field holding the
 * length of what it points to, 0 for nothing —, then what each points to, in the same layout (a struct without pointers
 * or plain bytes: u8 0, then the bytes). The message struct's local parameters pointer takes the first slot, the peer
 * buffer's the second. Offsets, sizes and numbers all come from the modem's own database: no two builds are known to
 * share them.
 */
object MtkInject {
    /** A field of the message struct: its byte offset and size. */
    class Field(val offset: Int, val size: Int)

    /**
     * The payload for a message struct [message] (already filled: modules, SAP, message number) whose pointers are
     * [localPointer] and [peerPointer]; [local] the local parameters' struct bytes, [peer] the peer buffer's, either
     * absent.
     */
    fun payload(message: ByteArray, localPointer: Field, peerPointer: Field, local: ByteArray?, peer: ByteArray?): ByteArray {
        val image = message.copyOf()
        put(image, localPointer, local?.size ?: 0)
        put(image, peerPointer, peer?.size ?: 0)
        val out = java.io.ByteArrayOutputStream(5 + image.size + (local?.size ?: 0) + (peer?.size ?: 0) + 2)
        out.write(2)
        u16(out, localPointer.offset)
        u16(out, peerPointer.offset)
        out.write(image)
        for (part in listOfNotNull(local, peer)) {
            out.write(0)
            out.write(part)
        }
        return out.toByteArray()
    }

    /** Writes [value] little-endian into [field] of [into]. */
    fun put(into: ByteArray, field: Field, value: Long) {
        require(field.offset >= 0 && field.offset + field.size <= into.size) { "field outside the struct" }
        for (k in 0 until field.size) into[field.offset + k] = (value ushr (8 * k)).toByte()
    }

    private fun put(into: ByteArray, field: Field, value: Int) = put(into, field, value.toLong() and 0xFFFFFFFFL)

    private fun u16(out: java.io.ByteArrayOutputStream, value: Int) {
        out.write(value and 0xFF)
        out.write((value ushr 8) and 0xFF)
    }
}
