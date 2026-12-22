package com.efira.app.modem.asn1

/**
 * Text in the Facility element of 2G/3G supplementary services (TS 24.080, BER-coded components): a USSD code or answer,
 * and the caller's name.
 */
internal object Supplementary {
    private class Field(val tag: Int, val content: ByteArray)

    /** The USSD string of a process, request or notify operation (24.080 4.5, codes 59–61), from [facility]'s hex. */
    fun ussd(facility: String): String? {
        val fields = octets(facility)?.let(::flat) ?: return null
        val operation = fields.indexOfFirst { it.tag == INTEGER && it.content.size == 1 && it.content[0].toInt() in 59..61 }
        if (operation < 0) return null
        // Its parameter: the data coding scheme, then the string.
        val (coding, text) = fields.drop(operation + 1).filter { it.tag == OCTETS }.takeIf { it.size >= 2 && it[0].content.size == 1 } ?: return null
        return cbsText(text.content, coding.content[0].toInt() and 0xFF).trimEnd('\r').replace(Regex("\\s+"), " ").trim().ifEmpty { null }
    }

    /** The name in a call's notification (nameIndicator, presentation allowed): coding, length in letters, text. */
    fun callerName(facility: String): String? {
        val fields = octets(facility)?.let(::flat) ?: return null
        val start = fields.indexOfFirst { it.tag == NAME_INDICATOR }
        if (start < 0) return null
        fun value(tag: Int) = fields.drop(start).firstOrNull { it.tag == tag }?.content
        val coding = value(0x80)?.firstOrNull()?.toInt()?.and(0xFF) ?: return null
        val letters = value(0x81)?.firstOrNull()?.toInt()?.and(0xFF)
        return cbsText(value(0x82) ?: return null, coding).let { if (letters != null) it.take(letters) else it }.trim().ifEmpty { null }
    }

    /** Every field in order, a constructed one before its contents; stops at bytes that are not BER. */
    private fun flat(bytes: ByteArray): List<Field> {
        val out = ArrayList<Field>()
        fun read(from: Int, to: Int) {
            var at = from
            while (at + 1 < to) {
                val tag = bytes[at++].toInt() and 0xFF
                // Tags of more than one octet are not used here.
                if (tag and 0x1F == 0x1F) return
                var length = bytes[at++].toInt() and 0xFF
                if (length > 0x82 || length == 0x80) return
                if (length > 0x80) repeat(length - 0x80) { length = (if (it == 0) 0 else length shl 8) or (if (at < to) bytes[at++].toInt() and 0xFF else return) }
                if (at + length > to) return
                out += Field(tag, bytes.copyOfRange(at, at + length))
                if (tag and CONSTRUCTED != 0) read(at, at + length)
                at += length
            }
        }
        read(0, bytes.size)
        return out
    }

    private const val INTEGER = 0x02
    private const val OCTETS = 0x04
    private const val CONSTRUCTED = 0x20

    /** NotifySS-Arg's nameIndicator [20], constructed. */
    private const val NAME_INDICATOR = 0xB4
}

/**
 * Text by a cell broadcast data coding scheme (TS 23.038 clause 5), which USSD uses too. Groups 01xx and 1001 give the
 * alphabet in two bits; 0001 0001 is UCS-2 after the language's two 7-bit letters. 8-bit data is no text.
 */
internal fun cbsText(data: ByteArray, coding: Int): String {
    val alphabet = if (coding shr 6 == 1 || coding shr 4 == 9) coding shr 2 and 3 else 0
    // Cells give odd lengths too: half a letter is left out.
    fun ucs2(from: Int) = String(data, minOf(from, data.size), (data.size - from).coerceAtLeast(0) and 1.inv(), Charsets.UTF_16BE)
    return when {
        coding == 0x11 -> ucs2(2)
        alphabet == 2 -> ucs2(0)
        alphabet == 1 -> ""
        // 0001 0000: the language's two letters and a carriage return come first.
        else -> Gsm7.unpack(data, 0, data.size * 8 / 7).let { if (coding == 0x10) it.drop(3) else it }
    }
}

/** Bytes of a field written in hex; null for anything else. */
internal fun octets(hex: String): ByteArray? {
    if (hex.length % 2 != 0) return null
    return ByteArray(hex.length / 2) { index ->
        val high = Character.digit(hex[index * 2], 16)
        val low = Character.digit(hex[index * 2 + 1], 16)
        if (high < 0 || low < 0) return null
        (high shl 4 or low).toByte()
    }
}
