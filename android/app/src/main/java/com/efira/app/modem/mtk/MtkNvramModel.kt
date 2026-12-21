package com.efira.app.modem.mtk

/** One kind of record the modem keeps in its NVRAM (an LID), as the modem's own database lists it. */
class NvramLid(
    /** "NVRAM_EF_CLASSMARK_RACAP_LID". */
    val name: String,
    /** The number the modem's NVRAM task knows it by (its file index). */
    val number: Int,
    /** How many records it has. */
    val records: Int,
    /** The record's type in the database ("nvram_ef_classmark_racap_struct"); null when it names none. */
    val struct: String?,
    /** The database's version word for it. */
    val version: Int,
    /**
     * Marked so in the database: every RF calibration record has the mark, and IMEI, the barcode, the classmark, while
     * protocol and user records have not. Read like any other; never to be written ([NvramGuard]).
     */
    val guarded: Boolean,
    /** The bits the database describes, by byte; empty for most. */
    val bits: List<NvramBits> = emptyList(),
) {
    /** The name without NVRAM_EF_ and _LID, as lists show it. */
    val short: String get() = name.removePrefix("NVRAM_EF_").removeSuffix("_LID")
}

/**
 * Fields the database describes in a record's word at [offset], least significant bit first: a field's bits count from
 * that byte on, little-endian, so one past bit 7 lies in the next byte (words of up to 32 bits).
 */
class NvramBits(val offset: Int, val fields: List<Field>) {
    /** [width] bits from bit [position]; [labels] value → its name, where the database gives them. */
    class Field(val name: String, val width: Int, val position: Int, val note: String, val labels: Map<Int, String>) {
        /** The bytes from the word's start that hold it. */
        val span: Int get() = (position + width + 7) / 8

        /** Its bits within those bytes, as one little-endian word. */
        val mask: Long get() = valueMask(width) shl position
    }

    companion object {
        /** The largest value of [width] bits. */
        fun valueMask(width: Int): Long = if (width >= 64) -1L else (1L shl width) - 1

        /** The value of [field] in the word at [offset] of [bytes]. */
        fun read(bytes: ByteArray, offset: Int, field: Field): Long = (word(bytes, offset, field.span) ushr field.position) and valueMask(field.width)

        /** [bytes] with [field] of the word at [offset] set to [value]; bits of [value] that do not fit are dropped. */
        fun write(bytes: ByteArray, offset: Int, field: Field, value: Long): ByteArray {
            val out = bytes.copyOf()
            val updated = (word(bytes, offset, field.span) and field.mask.inv()) or ((value shl field.position) and field.mask)
            for (i in 0 until field.span) out[offset + i] = (updated ushr (8 * i)).toByte()
            return out
        }

        private fun word(bytes: ByteArray, offset: Int, span: Int): Long {
            var word = 0L
            for (i in 0 until span) word = word or ((bytes[offset + i].toLong() and 0xFF) shl (8 * i))
            return word
        }
    }
}

/** A record as the modem gave it: its bytes, or why none came. */
class NvramRead(val lid: NvramLid, val record: Int, val bytes: ByteArray?, val failure: String?)

/**
 * A field of a decoded record: [name] its name, [depth] how far it is nested, [offset] and [size] its bytes in the
 * record (a bit field: the byte it is in, size 1); [value] as shown, null for a heading; [label] what the database calls
 * that value, [note] its own words on the field.
 */
class NvramField(
    val name: String,
    val depth: Int,
    val offset: Int,
    val size: Int,
    val type: String,
    val value: String?,
    val note: String = "",
    val label: String = "",
    /** The bit field it decodes, and its value as a number; null for what is not one. */
    val bits: NvramBits.Field? = null,
    val number: Long? = null,
) {
    /** [bytes] with this bit field set to [value]. */
    fun set(bytes: ByteArray, value: Long): ByteArray = NvramBits.write(bytes, offset, bits ?: throw IllegalStateException("$name is no bit field"), value)

    /** Whether any of its bits is set in [mask] (per byte of the record). */
    fun touches(mask: ByteArray): Boolean {
        val field = bits ?: return false
        return (0 until field.span).any { i -> offset + i < mask.size && ((mask[offset + i].toLong() and 0xFF) and ((field.mask ushr (8 * i)) and 0xFF)) != 0L }
    }
}

/**
 * A record the app has written: its bytes before the first write ([before]) and every bit the app has changed in it
 * since ([mask]), kept until put back or forgotten. Putting back restores only those bits, so whatever the modem itself
 * wrote into the record meanwhile stays.
 */
class NvramKept(val lid: String, val number: Int, val record: Int, val at: Long, val before: ByteArray, val mask: ByteArray) {
    val short: String get() = lid.removePrefix("NVRAM_EF_").removeSuffix("_LID")
    val key: String get() = "$lid.$record"

    /** How many bits the app has changed. */
    val changedBits: Int get() = mask.sumOf { Integer.bitCount(it.toInt() and 0xFF) }

    /** [current] with the changed bits as they were before. */
    fun restored(current: ByteArray): ByteArray = ByteArray(current.size) { i ->
        val m = if (i < mask.size) mask[i].toInt() and 0xFF else 0
        val old = if (i < before.size) before[i].toInt() and 0xFF else 0
        ((current[i].toInt() and m.inv()) or (old and m)).toByte()
    }

    /** True when [current] has every changed bit as it was before. */
    fun isBack(current: ByteArray): Boolean = restored(current).contentEquals(current)
}

/**
 * What the app never writes, beyond the database's own mark ([NvramLid.guarded]): records and fields that hold the
 * phone's identity, calibration, security, thermal protection, transmit power limits, or the SIM and carrier locks — by
 * the words of their names, as the modem's database spells them. The database's mark misses some of them (the thermal
 * records, the calibration flag, the FCC lock), and inside records it may write the bits beside such a field.
 */
object NvramGuard {
    private val lidWords = setOf("CAL", "CALIBRATION", "CALIBRATION2", "IMEI", "BARCODE", "SECURITY", "SECURE", "SIGNED", "THERMAL", "HPUE", "SAR", "TXPWR", "SML", "SIMLOCK", "PA")
    private val lidPhrases = listOf("POWER_THROTTLE", "FCC_LOCK", "SIM_LOCK", "TX_POWER", "TX_PWR")
    private val fieldWords = setOf(
        "HPUE", "AMPR", "MPR", "PMPR", "MPE", "SAR", "EIRP", "PMAX", "PCMAX", "TXPWR", "PPOWERCLASS", "POWERCLASS", "IMEI", "SML", "SIMLOCK", "THERMAL", "ETXPWRSTUS",
    )
    private val fieldPhrases = listOf("TX_PWR", "TX_POWER", "POWER_CLASS", "SIM_LOCK", "CARRIER_RESTRICTION", "ILLEGAL_ME", "ILLEGAL_UE", "FCC_LOCK")
    private val decibels = Regex("\\d+DBM")

    /** The whole record stays as it is. */
    fun lid(lid: NvramLid): Boolean = lid.guarded || matches(lid.name, lidWords, lidPhrases)

    /** The field stays as it is. */
    fun field(name: String): Boolean = matches(name, fieldWords, fieldPhrases)

    /** Whether [field] may change: a bit field this does not keep. */
    fun changeable(field: NvramField): Boolean = field.bits != null && !field(field.name)

    /** Per byte of a record of [size] bytes, the bits that [fields] (the record's decoded fields) let change. */
    fun changeableBits(fields: List<NvramField>, size: Int): ByteArray {
        val allowed = ByteArray(size)
        for (field in fields) {
            val bits = field.bits ?: continue
            if (!changeable(field) || field.offset + bits.span > size) continue
            for (i in 0 until bits.span) allowed[field.offset + i] = (allowed[field.offset + i].toLong() or ((bits.mask ushr (8 * i)) and 0xFF)).toByte()
        }
        return allowed
    }

    private fun matches(name: String, words: Set<String>, phrases: List<String>): Boolean {
        val upper = name.uppercase()
        return upper.split('_').any { it in words || decibels.matches(it) } || phrases.any { upper.contains(it) }
    }
}
