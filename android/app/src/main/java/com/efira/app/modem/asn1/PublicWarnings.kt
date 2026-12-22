package com.efira.app.modem.asn1

/**
 * Public warnings (TS 23.041) as cells broadcast them: LTE SIB11 and SIB12, NR SIB7 and SIB8. The text comes in segments,
 * one a message, repeated for as long as the warning lasts; it is known once each has been seen.
 */
internal class PublicWarnings {
    private class Parts {
        val segments = HashMap<Int, ByteArray>()
        var coding: Int? = null
        var last = -1
    }

    /** By SIM, message identifier and serial number, which changes with the text. */
    private val messages = object : LinkedHashMap<List<Any?>, Parts>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<List<Any?>, Parts>?): Boolean = size > 16
    }

    /** What a segment is of ([kind]), its number from 1, and the whole text once known. */
    class Segment(val kind: String, val number: Int, val text: String?)

    /** Takes in the segment of [sib], a SIB with a warning; null if it holds none or was zeroed in an anonymous copy. */
    fun on(sim: Int, sib: AsnNode): Segment? {
        fun value(field: String) = sib.children.firstOrNull { it.name.removeSuffix("-r9") == field }?.value
        val identifier = value("messageIdentifier")?.let(ReadableTree::bits)?.first?.toInt() ?: return null
        val number = value("warningMessageSegmentNumber")?.toIntOrNull() ?: return null
        val bytes = value("warningMessageSegment")?.let(::octets)?.takeIf { part -> part.any { it.toInt() != 0 } } ?: return null
        val parts = messages.getOrPut(listOf(sim, identifier, value("serialNumber"))) { Parts() }
        parts.segments[number] = bytes
        if (value("warningMessageSegmentType") == "lastSegment") parts.last = number
        // Given with the first segment only.
        value("dataCodingScheme")?.toIntOrNull(16)?.let { parts.coding = it }
        val coding = parts.coding
        val whole = if (coding != null && parts.last >= 0) (0..parts.last).map { parts.segments[it] ?: return Segment(kind(identifier), number + 1, null) } else emptyList()
        return Segment(kind(identifier), number + 1, if (whole.isEmpty()) null else text(whole.fold(ByteArray(0), ByteArray::plus), coding!!).ifEmpty { null })
    }

    companion object {
        /** The kind a primary ETWS notification gives (LTE SIB10, NR SIB6: warningType, 9.3.24): its first seven bits. */
        fun primary(type: String?): String? = type?.let(::octets)?.firstOrNull()?.let { listOf("earthquake", "tsunami", "earthquake and tsunami", "test", "other").getOrNull((it.toInt() and 0xFF) shr 1) }

        /** Message identifiers (9.4.1.2.2) of ETWS, and of WEA and EU-Alert, which are repeated 13 higher for another language. */
        private fun kind(identifier: Int): String = when (val local = if (identifier in 4383..4395) identifier - 13 else identifier) {
            4352 -> "earthquake"
            4353 -> "tsunami"
            4354 -> "earthquake and tsunami"
            4356 -> "other"
            4370 -> "national alert"
            4371, 4372 -> "extreme alert"
            in 4373..4378 -> "severe alert"
            4379 -> "child abduction"
            4381 -> "exercise"
            4396, 4397 -> "public safety"
            4355, 4380, 4398, 4399 -> "test"
            else -> "ID $local"
        }

        /**
         * CB data (9.4.2.2.5): the number of pages, then for each 82 octets and how many of them are used. Each page is
         * coded by itself and filled up with carriage returns.
         */
        fun text(data: ByteArray, coding: Int): String = buildString {
            val pages = data.firstOrNull()?.toInt()?.and(0xFF) ?: return ""
            for (page in 0 until pages) {
                val start = 1 + page * (PAGE + 1)
                if (start + PAGE >= data.size) break
                val used = (data[start + PAGE].toInt() and 0xFF).coerceAtMost(PAGE)
                append(cbsText(data.copyOfRange(start, start + used), coding).trimEnd('\r'))
            }
        }.replace(Regex("\\s+"), " ").trim()

        private const val PAGE = 82
    }
}
