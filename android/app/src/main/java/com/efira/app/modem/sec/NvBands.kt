package com.efira.app.modem.sec

import com.efira.app.modem.BandFamily
import com.efira.app.modem.ModemJournal
import java.io.IOException

/**
 * The band choice through NV, for a Pixel whose engineering menu has no "Multi Band Selection" (an Exynos 5300 on
 * g5300 firmware of 2026, where "Band Selection" picks one band at a time). The modem keeps to:
 * - LTE: the bands of `!SAEL3.Manual.Enabled.RFBands.BitMap` (the elements' bytes in a row, bit b − 1 for band b)
 *   while `!SAEL3.Manual.Band.Select Enb/ Dis` is 1; 0 is its own choice. An empty map is not a valid choice, so LTE
 *   off is band 255 alone, which no network uses.
 * - NR SA: the first `!NRRRC.NUM_MANUAL_NR_BAND_LIST` bands of `!NRRRC.MANUAL_NR_BAND_LIST`; none counts as all.
 * - NR NSA: `!LTE.NR Manual Band List` up to its first 0 while `!LTE.NR Manual Band Enable/Disable` is 1.
 * - GSM: the bits of `GL3.Edge_Band_Config` (1 850, 2 900, 4 1800, 8 1900; none: GSM off), copied to
 *   `GL3.Operator Specific Band` where the firmware has it.
 * - WCDMA: the first `UL3.Etc.max_band` bands of `UL3.Etc.Storing Last Camped Bands` (a byte each; 0 or 0xFF: all),
 *   less the bits of `UL3.Etc.disabled_band` (bit b − 1 for band b; all set: WCDMA off).
 * GSM and WCDMA are optional: a firmware without them still has the rest. NR bands are u16 little-endian; the modem's own are `!NRRRC.SUPPORTED_NR_BAND_LIST`. A change is stored at once and
 * taken when the NR mode is set again in the menu (the caller's part). SIM 2 has the items with `_DS` where the
 * firmware has them.
 *
 * Writes go through [ShannonNv], which journals each element's value before the app's first write.
 */
internal class NvBands(private val nv: ShannonNv) {
    /**
     * The choice of a SIM; a null list is the modem's own choice. [supported]: the modem's NR bands, if it lists them
     * ([SUPPORTED]; empty where it doesn't). [gsm]: the GSM
     * bands, null without the item; [wcdma] null is all of them, or no item ([hasWcdma]).
     */
    class Choice(
        val lte: Set<Int>?,
        val sa: Set<Int>?,
        val nsa: Set<Int>?,
        val supported: Set<Int>,
        val gsm: Set<Int>?,
        val wcdma: Set<Int>?,
        val hasWcdma: Boolean,
        internal val values: Map<String, NvValue>,
    )

    /** The SIM's choice; null when the firmware lacks the items for the SIM in [slot]. */
    fun read(slot: Int): Choice? {
        val names = names(slot) ?: return null
        val values = nv.read(names.all + names.optional + SUPPORTED)
        // Why not, for the journal: no answer at all, or the items this firmware lacks.
        fun none(why: String): Choice? {
            val held = if (nv.interceptorRunning()) "; another modem app holds the AT channel" else ""
            ModemJournal.add("Bands through NV: $why$held", slot)
            return null
        }
        if (values.values.all { it == null }) return none("the modem did not answer AT+GOOGGETNV")
        val missing = names.all.filter { values[it] == null }
        if (missing.isNotEmpty()) return none("no ${missing.joinToString(", ")}")
        val got = HashMap<String, NvValue>()
        for (name in names.all) got[name] = values.getValue(name)!!
        for (name in names.optional) values[name]?.let { got[name] = it }
        // Optional: without it the caller takes the menu's list.
        val supported = values[SUPPORTED]?.elements?.let(::u16s).orEmpty().filter { it > 0 }.toSet()
        names.optional.filter { values[it] == null }.takeIf { it.isNotEmpty() }?.let { ModemJournal.add("Bands through NV: no ${it.joinToString(", ")}", slot) }
        val hasWcdma = names.wcdmaItems.all { it in got }
        return Choice(
            lte = lteBands(got.getValue(names.lteSwitch).elements, got.getValue(names.lteMap).elements),
            sa = saBands(got.getValue(names.saCount).elements, got.getValue(names.saList).elements),
            nsa = nsaBands(got.getValue(names.nsaSwitch).elements, got.getValue(names.nsaList).elements),
            supported = supported,
            gsm = got[names.gsm]?.elements?.let(::gsmBands),
            wcdma = if (hasWcdma) wcdmaBands(got.getValue(names.wcdmaOff).elements, got.getValue(names.wcdmaCount).elements, got.getValue(names.wcdmaList).elements) else null,
            hasWcdma = hasWcdma,
            values = got,
        )
    }

    /**
     * Sets [family] of the SIM in [slot] to [bands] (null: the modem's own choice, all of [all] where the items have
     * no such state), as [choice] was read.
     */
    fun set(slot: Int, choice: Choice, family: BandFamily, bands: Set<Int>?, all: Set<Int>) {
        val names = names(slot) ?: throw IOException("this modem has no band choice for SIM ${slot + 1}")
        fun elements(name: String) = choice.values[name]?.elements ?: throw IOException("this modem has no ${family.title} band choice")
        val writes = when (family) {
            BandFamily.LTE -> lteWrites(names.lteSwitch, names.lteMap, elements(names.lteSwitch), elements(names.lteMap), bands)
            BandFamily.NR_SA -> saWrites(names.saCount, names.saList, elements(names.saCount), elements(names.saList), bands ?: all)
            BandFamily.NR_NSA -> nsaWrites(names.nsaSwitch, names.nsaList, elements(names.nsaSwitch), elements(names.nsaList), bands)
            BandFamily.GSM -> gsmWrites(names.gsm, elements(names.gsm), choice.values[names.gsmOperator]?.let { names.gsmOperator to it.elements }, bands ?: all)
            BandFamily.WCDMA -> wcdmaWrites(names.wcdmaOff, names.wcdmaCount, names.wcdmaList, elements(names.wcdmaOff), elements(names.wcdmaCount), elements(names.wcdmaList), bands ?: all)
            else -> throw IOException("this modem's ${family.title} bands are not set through NV")
        }
        val result = nv.write(writes, requireAll = true)
        if (result.failed.isNotEmpty() || result.absent.isNotEmpty()) {
            val why = if (result.intercepted) "; another app holds the modem's AT channel" else ""
            throw IOException("the modem did not take the ${family.title} bands (${(result.failed + result.absent).distinct().joinToString(", ")})$why")
        }
        ModemJournal.add("${family.title} bands through NV: ${bands?.sorted()?.joinToString(", ") ?: "the modem's own"}", slot)
    }

    /** The items of the SIM in [slot] (from 0); null beyond SIM 2. A firmware without them reads as no choice. */
    private fun names(slot: Int): Names? = when (slot) {
        0 -> Names("")
        1 -> Names("_DS")
        else -> null
    }

    private class Names(suffix: String) {
        val lteSwitch = LTE_SWITCH + suffix
        val lteMap = LTE_MAP + suffix
        val saCount = SA_COUNT + suffix
        val saList = SA_LIST + suffix
        val nsaSwitch = NSA_SWITCH + suffix
        val nsaList = NSA_LIST + suffix
        val all = listOf(lteSwitch, lteMap, saCount, saList, nsaSwitch, nsaList)
        val gsm = GSM_BANDS + suffix
        val gsmOperator = GSM_OPERATOR + suffix
        val wcdmaOff = WCDMA_OFF + suffix
        val wcdmaCount = WCDMA_COUNT + suffix
        val wcdmaList = WCDMA_LIST + suffix
        val wcdmaItems = listOf(wcdmaOff, wcdmaCount, wcdmaList)
        val optional = listOf(gsm, gsmOperator) + wcdmaItems
    }

    companion object {
        private const val LTE_SWITCH = "!SAEL3.Manual.Band.Select Enb/ Dis"
        private const val LTE_MAP = "!SAEL3.Manual.Enabled.RFBands.BitMap"
        private const val SA_COUNT = "!NRRRC.NUM_MANUAL_NR_BAND_LIST"
        private const val SA_LIST = "!NRRRC.MANUAL_NR_BAND_LIST"
        private const val NSA_SWITCH = "!LTE.NR Manual Band Enable/Disable"
        private const val NSA_LIST = "!LTE.NR Manual Band List"
        private const val SUPPORTED = "!NRRRC.SUPPORTED_NR_BAND_LIST"
        private const val GSM_BANDS = "GL3.Edge_Band_Config"
        private const val GSM_OPERATOR = "GL3.Operator Specific Band"
        private const val WCDMA_OFF = "UL3.Etc.disabled_band"
        private const val WCDMA_COUNT = "UL3.Etc.max_band"
        private const val WCDMA_LIST = "UL3.Etc.Storing Last Camped Bands"

        /** GSM bands by their bit in `GL3.Edge_Band_Config`. */
        private val GSM_BITS = listOf(850 to 1, 900 to 2, 1800 to 4, 1900 to 8)

        /** WCDMA band numbers the list holds (3GPP bands I–XIX). */
        private val WCDMA_RANGE = 1..19

        /** The LTE band that stands for "no LTE": the map must name one, and no network uses band 255. */
        const val LTE_NONE = 255

        private fun on(switch: List<ByteArray>): Boolean = switch.firstOrNull()?.firstOrNull()?.toInt()?.and(0xFF)?.let { it != 0 } == true

        private fun u16s(elements: List<ByteArray>): List<Int> = elements.map { ShannonNv.numberOf(it).toInt() }

        /** LTE bands of the map while [switch] is on (empty: LTE off); null while the modem chooses. */
        fun lteBands(switch: List<ByteArray>, map: List<ByteArray>): Set<Int>? {
            if (!on(switch)) return null
            val bytes = map.flatMap { it.toList() }
            val bands = HashSet<Int>()
            bytes.forEachIndexed { index, byte -> for (bit in 0 until 8) if ((byte.toInt() shr bit) and 1 == 1) bands += index * 8 + bit + 1 }
            return bands - LTE_NONE
        }

        /** NR SA bands of the list's first [count] elements; null when none (all of them). */
        fun saBands(count: List<ByteArray>, list: List<ByteArray>): Set<Int>? {
            val n = count.firstOrNull()?.let { ShannonNv.numberOf(it).toInt() } ?: 0
            return u16s(list.take(n.coerceIn(0, list.size))).filter { it > 0 }.toSet().ifEmpty { null }
        }

        /** NR NSA bands up to the list's first 0 while [switch] is on; null while the modem chooses. */
        fun nsaBands(switch: List<ByteArray>, list: List<ByteArray>): Set<Int>? {
            if (!on(switch)) return null
            return u16s(list).takeWhile { it > 0 }.toSet().ifEmpty { null }
        }

        /** An NR band as a menu line names it ("NR_SA_78", "NR_78", "N78"); null for another technology's line. */
        fun nrBand(label: String): Int? = NR_LINE.matchEntire(label.trim())?.groupValues?.get(1)?.toIntOrNull()

        private val NR_LINE = Regex("NR?(?:[_ ]N?SA)?[_ ]?(\\d{1,3})", RegexOption.IGNORE_CASE)

        /** GSM bands of the first byte's bits; empty: GSM off. */
        fun gsmBands(config: List<ByteArray>): Set<Int> {
            val bits = config.firstOrNull()?.firstOrNull()?.toInt()?.and(0xFF) ?: 0
            return GSM_BITS.filter { (_, bit) -> bits and bit != 0 }.map { it.first }.toSet()
        }

        /** The writes for GSM [bands] (empty: off), to the operator's copy too where there is one. */
        fun gsmWrites(name: String, config: List<ByteArray>, operator: Pair<String, List<ByteArray>>?, bands: Set<Int>): List<NvWrite> {
            val width = config.firstOrNull()?.size?.takeIf { it > 0 } ?: throw IOException("this modem's GSM band item is empty")
            val bits = GSM_BITS.filter { it.first in bands }.sumOf { it.second }.toLong()
            return listOf(NvWrite(name, 0, ShannonNv.bytesOf(bits, width))) +
                listOfNotNull(operator?.let { (copy, elements) -> elements.firstOrNull()?.takeIf { it.isNotEmpty() }?.let { NvWrite(copy, 0, ShannonNv.bytesOf(bits, it.size)) } })
        }

        private fun allSet(bytes: ByteArray?): Boolean = bytes != null && bytes.isNotEmpty() && bytes.all { it == 0xFF.toByte() }

        /** WCDMA bands of the list's first [count] elements less the disabled bits; null for all; empty: off. */
        fun wcdmaBands(disabled: List<ByteArray>, count: List<ByteArray>, list: List<ByteArray>): Set<Int>? {
            val off = disabled.firstOrNull()
            if (allSet(off)) return emptySet()
            val n = count.firstOrNull()?.firstOrNull()?.toInt()?.and(0xFF) ?: 0
            if (n == 0 || n == 0xFF) return null
            val mask = off?.let { ShannonNv.numberOf(it) } ?: 0L
            return list.take(n.coerceAtMost(list.size)).map { ShannonNv.numberOf(it).toInt() }
                .filter { it in WCDMA_RANGE && mask and (1L shl (it - 1)) == 0L }.toSet()
        }

        /**
         * The writes for WCDMA [bands]: none turns it off (every disabled bit set, the list kept); else the list in
         * order, its count, and no band disabled, last.
         */
        fun wcdmaWrites(offName: String, countName: String, listName: String, disabled: List<ByteArray>, count: List<ByteArray>, list: List<ByteArray>, bands: Set<Int>): List<NvWrite> {
            val offWidth = disabled.firstOrNull()?.size?.takeIf { it > 0 } ?: throw IOException("this modem's WCDMA band switch is empty")
            if (bands.isEmpty()) return listOf(NvWrite(offName, 0, ByteArray(offWidth) { 0xFF.toByte() }))
            val countWidth = count.firstOrNull()?.size?.takeIf { it > 0 } ?: throw IOException("this modem's WCDMA band count is empty")
            if (bands.any { it !in WCDMA_RANGE }) throw IOException("WCDMA band ${bands.first { it !in WCDMA_RANGE }} is not in this modem's list")
            if (bands.size > list.size) throw IOException("this modem takes up to ${list.size} WCDMA bands")
            val sorted = bands.sorted()
            return sorted.mapIndexed { index, band -> NvWrite(listName, index, ShannonNv.bytesOf(band.toLong(), list[index].size)) } +
                NvWrite(countName, 0, ShannonNv.bytesOf(sorted.size.toLong(), countWidth)) +
                NvWrite(offName, 0, ByteArray(offWidth))
        }

        /**
         * The writes for LTE [bands] (null: the modem's own choice; empty: LTE off), each element in its own width:
         * the map first, the switch last, so it goes on only over a complete map.
         */
        fun lteWrites(switchName: String, mapName: String, switch: List<ByteArray>, map: List<ByteArray>, bands: Set<Int>?): List<NvWrite> {
            val first = switch.firstOrNull()?.takeIf { it.isNotEmpty() } ?: throw IOException("this modem's LTE band switch is empty")
            if (bands == null) return listOf(NvWrite(switchName, 0, ByteArray(first.size)))
            val width = map.firstOrNull()?.size ?: 0
            val bytes = ByteArray(width * map.size)
            for (band in bands.ifEmpty { setOf(LTE_NONE) }) {
                if (band < 1 || band > bytes.size * 8) throw IOException("LTE band $band does not fit this modem's band map")
                bytes[(band - 1) / 8] = (bytes[(band - 1) / 8].toInt() or (1 shl ((band - 1) % 8))).toByte()
            }
            return map.indices.map { NvWrite(mapName, it, bytes.copyOfRange(it * width, (it + 1) * width)) } +
                NvWrite(switchName, 0, ByteArray(first.size).also { it[0] = 1 })
        }

        /** The writes for NR SA [bands], in order, with the elements past them cleared and the count last. */
        fun saWrites(countName: String, listName: String, count: List<ByteArray>, list: List<ByteArray>, bands: Set<Int>): List<NvWrite> {
            val countWidth = count.firstOrNull()?.size ?: throw IOException("this modem's NR SA band count is empty")
            if (bands.isEmpty()) throw IOException("NR SA needs a band: set the NR mode to NSA to leave SA out")
            if (bands.size > list.size) throw IOException("this modem takes up to ${list.size} NR SA bands")
            val sorted = bands.sorted()
            return list.indices.mapNotNull { index ->
                val value = sorted.getOrNull(index) ?: 0
                if (value == 0 && ShannonNv.numberOf(list[index]) == 0L) null else NvWrite(listName, index, ShannonNv.bytesOf(value.toLong(), list[index].size))
            } + NvWrite(countName, 0, ShannonNv.bytesOf(sorted.size.toLong(), countWidth))
        }

        /** The writes for NR NSA [bands] (null: the modem's own choice): the list ended by a 0, the switch last. */
        fun nsaWrites(switchName: String, listName: String, switch: List<ByteArray>, list: List<ByteArray>, bands: Set<Int>?): List<NvWrite> {
            val first = switch.firstOrNull()?.takeIf { it.isNotEmpty() } ?: throw IOException("this modem's NR NSA band switch is empty")
            if (bands == null) return listOf(NvWrite(switchName, 0, ByteArray(first.size)))
            if (bands.isEmpty()) throw IOException("NR NSA needs a band: set the NR mode to SA to leave NSA out")
            if (bands.size >= list.size) throw IOException("this modem takes up to ${list.size - 1} NR NSA bands")
            val sorted = bands.sorted()
            val ended = u16s(list).indexOfFirst { it == 0 }.let { if (it < 0) list.size else it }
            return list.indices.mapNotNull { index ->
                val value = sorted.getOrNull(index) ?: 0
                if (index > sorted.size && index > ended) null else NvWrite(listName, index, ShannonNv.bytesOf(value.toLong(), list[index].size))
            } + NvWrite(switchName, 0, ByteArray(first.size).also { it[0] = 1 })
        }
    }
}
