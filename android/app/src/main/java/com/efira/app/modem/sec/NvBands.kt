package com.efira.app.modem.sec

import com.efira.app.modem.BandFamily
import com.efira.app.modem.ModemJournal
import java.io.IOException

/**
 * The band choice through NV, for a Pixel whose engineering menu has no "Multi Band Selection" (an Exynos 5123, or a
 * 5300 on g5300 firmware of 2026, where "Band Selection" picks one band at a time). The modem keeps to:
 * - LTE: the bands of `!SAEL3.Manual.Enabled.RFBands.BitMap` (the elements' bytes in a row, bit b − 1 for band b)
 *   while `!SAEL3.Manual.Band.Select Enb/ Dis` is 1; 0 is its own choice. An empty map is not a valid choice, so LTE
 *   off is band 255 alone, which no network uses.
 * - NR SA: the first `!NRRRC.NUM_MANUAL_NR_BAND_LIST` bands of `!NRRRC.MANUAL_NR_BAND_LIST`; none counts as all. Only in
 *   the manual mode below: without it the modem ignores the list, through a restart too (seen on an Exynos 5400).
 * - NR NSA: `!LTE.NR Manual Band List` up to its first 0 while `!LTE.NR Manual Band Enable/Disable` is 1. The switch
 *   has an element per SIM and the list a half for each ([nsaPart]).
 * - GSM: the bits of `GL3.Edge_Band_Config` (1 850, 2 900, 4 1800, 8 1900; none: GSM off), copied to
 *   `GL3.Operator Specific Band` where the firmware has it.
 * - WCDMA: the first `UL3.Etc.max_band` bands of `UL3.Etc.Storing Last Camped Bands` (a byte each; 0 or 0xFF: all),
 *   less the bits of `UL3.Etc.disabled_band` (bit b − 1 for band b; all set: WCDMA off).
 * - Manual mode: `NASU.SIPC.NetworkMode.ManualEnable` = 1 with the technologies' code in `…ManualMode` ([manualCode]). All
 *   lists are then taken from NV, a map of no LTE band as no LTE, so each has to be written whole.
 * GSM, WCDMA and NR NSA are optional: a firmware without them still has the rest. NR bands are u16 little-endian; the
 * modem's own are `!NRRRC.SUPPORTED_NR_BAND_LIST`. A change is stored at once and taken when the NR mode is set again in
 * the menu, or at the modem's next start (the caller's part). SIM 2 has the other items under names of its own ([Names]).
 *
 * Writes go through [ShannonNv], which journals each element's value before the app's first write.
 */
internal class NvBands(private val nv: ShannonNv) {
    /**
     * The choice of a SIM; a null list is the modem's own choice. [manual]: the manual mode, null without its items; [sa]
     * is what the list holds, in force or not. [supported]: the modem's NR bands, if it lists them
     * ([SUPPORTED]; empty where it doesn't). [hasNsa], [hasWcdma]: whether the SIM has the items at all; [gsm]: the GSM
     * bands, null without the item.
     */
    class Choice(
        val lte: Set<Int>?,
        val sa: Set<Int>?,
        val nsa: Set<Int>?,
        val hasNsa: Boolean,
        val supported: Set<Int>,
        val gsm: Set<Int>?,
        val wcdma: Set<Int>?,
        val hasWcdma: Boolean,
        val manual: Boolean?,
        /** The lists the manual mode leaves out by its technologies, whatever they hold. */
        val barred: Set<BandFamily>,
        internal val values: Map<String, NvValue>,
    )

    /** The SIM's choice; null when the firmware lacks the items for the SIM in [slot]. */
    fun read(slot: Int): Choice? {
        val names = names(slot) ?: return null
        val values = nv.read(names.every)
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
        val nsaSwitch = got[NSA_SWITCH]?.elements.orEmpty()
        val nsaList = got[NSA_LIST]?.elements.orEmpty()
        val nsaPart = nsaPart(slot, nsaSwitch, nsaList)
        val hasWcdma = names.wcdmaItems.all { it in got }
        val manual = if (names.manualItems.all { it in got }) on(got.getValue(names.manualOn).elements) else null
        return Choice(
            lte = lteBands(got.getValue(names.lteSwitch).elements, got.getValue(names.lteMap).elements),
            sa = saBands(got.getValue(names.saCount).elements, got.getValue(names.saList).elements),
            nsa = nsaPart?.let { nsaBands(listOf(nsaSwitch[slot]), nsaList.slice(it)) },
            hasNsa = nsaPart != null,
            supported = supported,
            gsm = got[names.gsm]?.elements?.let(::gsmBands),
            wcdma = if (hasWcdma) wcdmaBands(got.getValue(names.wcdmaOff).elements, got.getValue(names.wcdmaCount).elements, got.getValue(names.wcdmaList).elements) else null,
            hasWcdma = hasWcdma,
            manual = manual,
            barred = if (manual == true) barred(got.getValue(names.manualMode).elements) else emptySet(),
            values = got,
        )
    }

    /**
     * Sets [family] of the SIM in [slot] to [bands] (null: the modem's own choice, as the items were before the app's
     * first write; else all of [all] where they have no such state), as [choice] was read.
     */
    fun set(slot: Int, choice: Choice, family: BandFamily, bands: Set<Int>?, all: Set<Int>) {
        val names = names(slot) ?: throw IOException("this modem has no band choice for SIM ${slot + 1}")
        fun elements(name: String) = choice.values[name]?.elements ?: throw IOException("this modem has no ${family.title} band choice")
        val writes = when (family) {
            BandFamily.LTE -> lteWrites(names.lteSwitch, names.lteMap, elements(names.lteSwitch), elements(names.lteMap), bands)
            BandFamily.NR_SA -> saWrites(names.saCount, names.saList, elements(names.saCount), elements(names.saList), bands ?: all)
            BandFamily.NR_NSA -> nsaWrites(NSA_SWITCH, NSA_LIST, elements(NSA_SWITCH), elements(NSA_LIST), bands, slot)
            BandFamily.GSM -> gsmWrites(names.gsm, elements(names.gsm), choice.values[names.gsmOperator]?.let { names.gsmOperator to it.elements }, bands ?: all)
            BandFamily.WCDMA -> wcdmaWrites(names.wcdmaOff, names.wcdmaCount, names.wcdmaList, elements(names.wcdmaOff), elements(names.wcdmaCount), elements(names.wcdmaList), bands ?: all)
            else -> throw IOException("this modem's ${family.title} bands are not set through NV")
        }
        val before = if (bands == null) originals(slot, choice, items(names, family)) else emptyList()
        write(if (before.isNotEmpty() && ownState(slot, names, family, choice, before, all)) before else writes, slot, "${family.title} bands", bands?.sorted()?.joinToString(", ") ?: "the modem's own")
    }

    /** Whether the app has [family]'s items of the SIM in [slot] otherwise than they were before its first write. */
    fun written(slot: Int, choice: Choice, family: BandFamily): Boolean = names(slot)?.let { originals(slot, choice, items(it, family)).isNotEmpty() } == true

    /**
     * Turns the SIM's manual mode on for NR and the technologies [with] it, or off (null). True if that changed anything.
     */
    fun setManual(slot: Int, choice: Choice, with: Set<BandFamily>?): Boolean {
        val names = names(slot) ?: return false
        val enable = choice.values[names.manualOn]?.elements?.firstOrNull()?.takeIf { it.isNotEmpty() } ?: return false
        val mode = choice.values[names.manualMode]?.elements?.firstOrNull()?.takeIf { it.isNotEmpty() } ?: return false
        val writes = if (with != null) {
            listOf(NvWrite(names.manualMode, 0, ShannonNv.bytesOf(manualCode(with), mode.size)), NvWrite(names.manualOn, 0, ShannonNv.bytesOf(1, enable.size)))
        } else {
            listOf(NvWrite(names.manualOn, 0, ByteArray(enable.size))) + originals(slot, choice, listOf(names.manualMode))
        }
        val held = mapOf(names.manualOn to enable, names.manualMode to mode)
        if (writes.all { held[it.name].contentEquals(it.value) }) return false
        write(writes, slot, "manual mode", if (with != null) "NR" + with.joinToString("") { ", ${it.title}" } else "off")
        return true
    }

    /** The elements of [items] the app changed for the SIM in [slot], as writes of their values before its first change. */
    private fun originals(slot: Int, choice: Choice, items: List<String>): List<NvWrite> {
        val changes = nv.changes().groupBy { it.name }
        fun elements(name: String) = choice.values[name]?.elements.orEmpty()
        return items.flatMap { name ->
            // The NR NSA items hold both SIMs'.
            val mine: (Int) -> Boolean = when (name) {
                NSA_SWITCH -> { index -> index == slot }
                NSA_LIST -> nsaPart(slot, elements(NSA_SWITCH), elements(NSA_LIST)).let { part -> { index -> part != null && index in part } }
                else -> { _ -> true }
            }
            changes[name].orEmpty().filter { mine(it.index) && elements(name).getOrNull(it.index)?.size == it.original.size }
                .sortedBy { it.index }.map { NvWrite(name, it.index, it.original) }
        }
    }

    /** Whether [family]'s items with [writes] over them are the modem's own choice: no choice, or every band of [all]. */
    private fun ownState(slot: Int, names: Names, family: BandFamily, choice: Choice, writes: List<NvWrite>, all: Set<Int>): Boolean {
        fun after(name: String): List<ByteArray> = choice.values[name]?.elements.orEmpty().toMutableList().also { list -> for (write in writes) if (write.name == name) list[write.index] = write.value }
        val bands = when (family) {
            BandFamily.LTE -> lteBands(after(names.lteSwitch), after(names.lteMap))
            BandFamily.NR_SA -> saBands(after(names.saCount), after(names.saList))
            BandFamily.WCDMA -> wcdmaBands(after(names.wcdmaOff), after(names.wcdmaCount), after(names.wcdmaList))
            BandFamily.GSM -> gsmBands(after(names.gsm))
            BandFamily.NR_NSA -> nsaPart(slot, after(NSA_SWITCH), after(NSA_LIST))?.let { nsaBands(listOf(after(NSA_SWITCH)[slot]), after(NSA_LIST).slice(it)) }
            else -> return false
        }
        return bands == null || bands == all
    }

    /** The items of [family], a switch or a count after what it covers. */
    private fun items(names: Names, family: BandFamily): List<String> = when (family) {
        BandFamily.LTE -> listOf(names.lteSwitch, names.lteMap)
        BandFamily.NR_SA -> listOf(names.saList, names.saCount)
        BandFamily.WCDMA -> listOf(names.wcdmaList, names.wcdmaCount, names.wcdmaOff)
        BandFamily.GSM -> listOf(names.gsm, names.gsmOperator)
        BandFamily.NR_NSA -> listOf(NSA_SWITCH, NSA_LIST)
        else -> emptyList()
    }

    private fun write(writes: List<NvWrite>, slot: Int, what: String, value: String) {
        val result = nv.write(writes, requireAll = true)
        if (result.failed.isNotEmpty() || result.absent.isNotEmpty()) {
            val why = if (result.intercepted) "; another app holds the modem's AT channel" else ""
            throw IOException("the modem did not take the $what (${(result.failed + result.absent).distinct().joinToString(", ")})$why")
        }
        ModemJournal.add("${what.replaceFirstChar { it.uppercase() }} through NV: $value", slot)
    }

    /**
     * The items of a SIM. The [second] one's have the mark in front, in each layer's own spelling (`!DS_SAEL3.…`,
     * `DS_GL3.…`, `ds_UL3.…`), except the NR SA list's (`…_DS`); the NR NSA items are the same for both.
     */
    internal class Names(second: Boolean) {
        val lteSwitch = if (second) "!DS_" + LTE_SWITCH.drop(1) else LTE_SWITCH
        val lteMap = if (second) "!DS_" + LTE_MAP.drop(1) else LTE_MAP
        val saCount = if (second) SA_COUNT + "_DS" else SA_COUNT
        val saList = if (second) SA_LIST + "_DS" else SA_LIST
        val all = listOf(lteSwitch, lteMap, saCount, saList)
        val gsm = if (second) "DS_$GSM_BANDS" else GSM_BANDS
        val gsmOperator = if (second) "DS_$GSM_OPERATOR" else GSM_OPERATOR
        val wcdmaOff = if (second) "ds_$WCDMA_OFF" else WCDMA_OFF
        val wcdmaCount = if (second) "ds_$WCDMA_COUNT" else WCDMA_COUNT
        val wcdmaList = if (second) "ds_$WCDMA_LIST" else WCDMA_LIST
        val wcdmaItems = listOf(wcdmaOff, wcdmaCount, wcdmaList)
        val manualOn = if (second) "DS_$MANUAL_ON" else MANUAL_ON
        val manualMode = if (second) "DS_$MANUAL_MODE" else MANUAL_MODE
        val manualItems = listOf(manualOn, manualMode)
        val optional = listOf(NSA_SWITCH, NSA_LIST, gsm, gsmOperator) + wcdmaItems + manualItems

        /** Everything [read] asks for. */
        val every = all + optional + SUPPORTED
    }

    companion object {
        /** The items of the SIM in [slot] (from 0); null beyond SIM 2. A firmware without them reads as no choice. */
        internal fun names(slot: Int): Names? = if (slot in 0..1) Names(second = slot == 1) else null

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
        private const val MANUAL_ON = "NASU.SIPC.NetworkMode.ManualEnable"
        private const val MANUAL_MODE = "NASU.SIPC.NetworkMode.ManualMode"

        /**
         * The manual mode's code for NR with the technologies of [with], as an Exynos 5400's "Multi Band Selection" writes
         * it. NR is always in it: its mode turns it off, not this.
         */
        fun manualCode(with: Set<BandFamily>): Long = when (with.intersect(setOf(BandFamily.LTE, BandFamily.WCDMA, BandFamily.GSM))) {
            emptySet<BandFamily>() -> 0x0C
            setOf(BandFamily.LTE) -> 0x0D
            setOf(BandFamily.LTE, BandFamily.WCDMA, BandFamily.GSM) -> 0x0E
            setOf(BandFamily.LTE, BandFamily.GSM) -> 0x0F
            setOf(BandFamily.LTE, BandFamily.WCDMA) -> 0x10
            setOf(BandFamily.GSM) -> 0x11
            setOf(BandFamily.WCDMA) -> 0x12
            else -> 0x13
        }

        /** The code of LTE alone: what an LTE cell lock's "Done" sets, and its release leaves. */
        private const val LTE_ALONE = 0x02L

        /** The lists that the manual mode's code [mode] leaves out; none for a code not known here. */
        fun barred(mode: List<ByteArray>): Set<BandFamily> {
            val code = mode.firstOrNull()?.let(ShannonNv::numberOf) ?: return emptySet()
            if (code == LTE_ALONE) return setOf(BandFamily.NR_SA, BandFamily.NR_NSA, BandFamily.WCDMA, BandFamily.GSM)
            val others = listOf(BandFamily.LTE, BandFamily.WCDMA, BandFamily.GSM)
            val sets = (0..7).map { bits -> others.filterIndexedTo(HashSet()) { index, _ -> bits shr index and 1 == 1 } }
            return sets.firstOrNull { manualCode(it) == code }?.let { others.toSet() - it } ?: emptySet()
        }

        /** Bands "WCDMA Disable" lists that the modem doesn't offer as a choice: 6 and 19 lie within band 5's range. */
        val WCDMA_INNER = setOf(6, 19)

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

        /**
         * The elements of the NR NSA list that are the SIM's in [slot]: the list shared evenly by the [switch]'s elements,
         * one per SIM (2 and 88 on an Exynos 5400). Null where the switch has none for it.
         */
        fun nsaPart(slot: Int, switch: List<ByteArray>, list: List<ByteArray>): IntRange? {
            if (slot !in switch.indices || list.size < switch.size) return null
            val size = list.size / switch.size
            return slot * size until (slot + 1) * size
        }

        /** NR NSA bands up to the list's first 0 while [switch] is on; null while the modem chooses. */
        fun nsaBands(switch: List<ByteArray>, list: List<ByteArray>): Set<Int>? {
            if (!on(switch)) return null
            return u16s(list).takeWhile { it > 0 }.toSet().ifEmpty { null }
        }

        /** An LTE band as a line of a page of several technologies names it ("LTE_3", "LTE_B3"); null for another's. */
        fun lteBand(label: String): Int? = LTE_LINE.matchEntire(label.trim())?.groupValues?.get(1)?.toIntOrNull()

        private val LTE_LINE = Regex("LTE[_ ]?B?(\\d{1,3})", RegexOption.IGNORE_CASE)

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

        /**
         * The writes for NR NSA [bands] (null: the modem's own choice) of the SIM in [slot], in its part of [whole]: the
         * bands ended by a 0, the switch last.
         */
        fun nsaWrites(switchName: String, listName: String, switch: List<ByteArray>, whole: List<ByteArray>, bands: Set<Int>?, slot: Int = 0): List<NvWrite> {
            val part = nsaPart(slot, switch, whole)
            val first = switch.getOrNull(slot)?.takeIf { it.isNotEmpty() }
            if (part == null || first == null) throw IOException("this modem's NR NSA band switch is empty")
            if (bands == null) return listOf(NvWrite(switchName, slot, ByteArray(first.size)))
            val list = whole.slice(part)
            if (bands.isEmpty()) throw IOException("NR NSA needs a band: set the NR mode to SA to leave NSA out")
            if (bands.size >= list.size) throw IOException("this modem takes up to ${list.size - 1} NR NSA bands")
            val sorted = bands.sorted()
            val ended = u16s(list).indexOfFirst { it == 0 }.let { if (it < 0) list.size else it }
            return list.indices.mapNotNull { index ->
                val value = sorted.getOrNull(index) ?: 0
                if (index > sorted.size && index > ended) null else NvWrite(listName, part.first + index, ShannonNv.bytesOf(value.toLong(), list[index].size))
            } + NvWrite(switchName, slot, ByteArray(first.size).also { it[0] = 1 })
        }
    }
}
