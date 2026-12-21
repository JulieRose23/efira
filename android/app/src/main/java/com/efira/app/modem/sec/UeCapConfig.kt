package com.efira.app.modem.sec

import com.efira.app.modem.qc.CaCombo
import com.efira.app.modem.qc.ComboBand

/**
 * Band combinations of a Shannon (Exynos) modem on a Pixel, from its protobuf files in /vendor/firmware/uecapconfig (a
 * root module may replace them), which the vendor's shared_modem_platform hands to the modem on request. Layout as the
 * Exynos 5400 (g5400c) files confirm; the EN-DC / NR CA layout is also in shared_modem_platform itself (its
 * carrier_capa.proto, names in brackets here).
 *
 * - `lte_<n>.binarypb`, LTE CA: version (1), combinations (2: bands (1: band; 2, 3: downlink, uplink, each the class as
 *   one bit of bits 8–15, 0x80 = A, 0x40 = B…, and the layers of each carrier in bits 0–3: downlink 0 two, 1 four;
 *   uplink 0 one, 1 two; 0 = no uplink), a bandwidth combination set (2: a bit string from the top bit, 0x80000000 =
 *   set 0) and the carriers the combination is for (3, 4: one bit per carrier number, 0–63 in 3 and 64 on in 4; bit 0
 *   PLATFORM, 1 VZW, 17 VF_DE…; one file serves every carrier)), then a number tied to the file name, not its content
 *   (3: two files with the same combinations differ only in it).
 * - `<CARRIER>_<n>.binarypb`, EN-DC and NR CA [CarrierCapa]: version (1), carrier number (2 [carrier_category_id]),
 *   groups (3 [combo_list]: shared features (1 [combo_params]: bandwidth combination sets of the NR part (1), of
 *   intra-band EN-DC (2, only there) and of the LTE part (3), power class (4), intra-band EN-DC (5)), combinations
 *   (2 [combo_info_list]: bands (1), the hardware variants it is for (2 [hw_info]: a bit each on an Exynos
 *   5300; 0 in every Exynos 5400 file))), the per-carrier downlink (6) and uplink (7) feature sets the bands point at,
 *   and the same kind of number as the LTE file's last (9 [integrity_protection_field]). A band (1: band, NR + 10000;
 *   2, 3: downlink and uplink class, 1 = A, 0 = none; 4, 5: for LTE the 3GPP FeatureSetEUTRA downlink and uplink ids
 *   of a table the modem keeps to itself ([LTE_DOWNLINK], [LTE_UPLINK]), for NR 1 below 6 GHz and the uplink's
 *   layers; 6, 7: for NR one feature set id per carrier, for LTE a 0 per carrier). A per-carrier set: subcarrier
 *   spacing (1, numerology + 1), MIMO (2: downlink 1 = two layers, 2 four, 3 eight; uplink 1 one, 2 two), bandwidth in
 *   MHz (3), modulation (4: 1 = 64QAM, 2 = 256QAM), 90 MHz (5), the uplink's SRS resources per set (6).
 *
 * The modem reads `<CARRIER>_<n>` with n = [carrierHash] of the name × a per-phone number (the same for every carrier:
 * 4281104437 on an Exynos 5400), PLATFORM where the carrier map (ap_plmn_mapping.binarypb) names none.
 * shared_modem_platform doesn't pass the whole file: it walks the groups in file order, keeps those whose bands the
 * network asked about (else the country's), and stops at 500 with LTE and 500 without, so what comes first in the
 * file gets in (an Exynos 5400 file lost 1176 groups). What it passed it writes to
 * /data/vendor/radio/modem_temp_file/uecap_log_file-<size> in the same layout, with the file's own tables and last
 * number; every combination there is in the source file
 * ([holding]). Its logcat (tag shamp, gone within minutes) says the same: "[UECAP] Requested file name
 * PLATFORM_11376227466629817631.binarypb", the bands, "Passed: 44 SA, 500 ENDC. Skipped: … 1176 Budget". The LTE file
 * isn't requested there: the phone doesn't say which one the modem reads.
 *
 * An Exynos 5300 has neither the numbered names nor the carrier map nor an LTE file: one `<CARRIER>.binarypb` per
 * carrier serves the whole phone series ([perSeries]). Its combinations carry the hardware variants they are for (13
 * bits in use), the modem keeps those of its own, and shared_modem_platform passes the file on without looking at them.
 */
object UeCapConfig {
    /** A file's version and carrier number (NR files; LTE files carry only the version). */
    class Header(val version: Long, val id: Long?)

    /**
     * An EN-DC / NR CA file: combinations with LTE, those without, and each one's exact form ([keys]). [endcVariants] and
     * [nrcaVariants] hold each combination's hardware variants ([hw_info]), in the lists' order.
     */
    class NrFile(
        val version: Long,
        val id: Long,
        val endc: List<CaCombo>,
        val nrca: List<CaCombo>,
        val keys: Set<String>,
        val endcVariants: List<Long> = emptyList(),
        val nrcaVariants: List<Long> = emptyList(),
    ) {
        val size: Int get() = endc.size + nrca.size

        /** The EN-DC and NR CA combinations of hardware variant [bit] (an Exynos 5300 file's). */
        fun variant(bit: Int): Pair<List<CaCombo>, List<CaCombo>> {
            fun List<CaCombo>.of(variants: List<Long>) = filterIndexed { i, _ -> (variants.getOrElse(i) { 0L } shr bit) and 1L == 1L }
            return endc.of(endcVariants) to nrca.of(nrcaVariants)
        }
    }

    class LteFile(val version: Long, val combos: List<CaCombo>)

    /**
     * The first factor of a file's number: the name's polynomial hash, h = 31·h + c over its bytes, modulo 2³² − 1
     * (DT_DE 65395344, PLATFORM 2657311363).
     */
    fun carrierHash(name: String): Long {
        var h = 0L
        for (c in name.toByteArray(Charsets.US_ASCII)) h = (31 * h + (c.toLong() and 0xFF)) % 0xFFFFFFFFL
        return h
    }

    /** The per-phone factor of a file's number; null if the number isn't a multiple of the name's hash. */
    fun variant(fileName: String): Long? {
        val match = NAME.matchEntire(fileName) ?: return null
        val number = match.groupValues[2].toULongOrNull() ?: return null
        val hash = carrierHash(match.groupValues[1]).toULong()
        if (hash == 0UL || number % hash != 0UL) return null
        return (number / hash).toLong()
    }

    /** Numbered filename of [carrier] for per-phone hardware [variant]. */
    fun fileName(carrier: String, variant: Long): String = "${carrier}_${variant.toULong() * carrierHash(carrier).toULong()}.binarypb"

    /** "PLATFORM" of "PLATFORM_11376227466629817631.binarypb", "lte" of an LTE file. */
    fun carrierOf(fileName: String): String? = NAME.matchEntire(fileName)?.groupValues?.get(1)

    private val NAME = Regex("""([A-Za-z0-9_]+?)_(\d+)\.binarypb""")

    /**
     * Whether files named [names] serve a whole phone series (Exynos 5300: no file named `<CARRIER>_<n>`): which of
     * their combinations are this phone's depends on a hardware bit that nothing on the phone names.
     */
    fun perSeries(names: Collection<String>): Boolean = names.any { it.endsWith(".binarypb") } && names.none { carrierOf(it) != null }

    /** Reads the leading fields from a file's first bytes; null if it doesn't start like one. */
    fun header(start: ByteArray): Header? {
        var version: Long? = null
        var id: Long? = null
        try {
            val reader = Proto(start, 0, start.size)
            while (reader.next()) {
                if (reader.wire != 0) break
                when (reader.field) {
                    1 -> version = reader.value
                    2 -> id = reader.value
                }
            }
        } catch (_: IllegalArgumentException) {
            // The bytes end inside a field: what came before is the header.
        }
        return version?.let { Header(it, id) }
    }

    /** Carrier names by carrier number, from the carrier map. */
    fun carrierNames(map: ByteArray): Map<Long, String> = runCatching {
        val names = HashMap<Long, String>()
        val reader = Proto(map, 0, map.size)
        while (reader.next()) {
            if (reader.field != 1 || reader.wire != 2) continue
            val entry = reader.sub()
            var id: Long? = null
            var name: String? = null
            while (entry.next()) when {
                entry.field == 2 && entry.wire == 0 -> id = entry.value
                entry.field == 3 && entry.wire == 2 -> name = entry.text()
            }
            if (id != null && name != null) names[id] = name
        }
        names
    }.getOrDefault(emptyMap())

    /** Parses an EN-DC / NR CA file (or shared_modem_platform's log of one); null if it isn't one. */
    fun nr(bytes: ByteArray): NrFile? = runCatching { readNr(bytes) }.getOrNull()

    /** Parses an LTE CA file; null if it isn't one. */
    fun lte(bytes: ByteArray): LteFile? = runCatching { readLte(bytes) }.getOrNull()

    /**
     * The file among [candidates] that holds every combination of shared_modem_platform's [log], i.e. the one the
     * modem read (a carrier's other variants share part of theirs). Null if none holds them all.
     */
    fun <T> holding(log: NrFile, candidates: List<Pair<T, NrFile>>): T? =
        candidates.filter { (_, file) -> file.id == log.id && file.keys.containsAll(log.keys) }
            .maxByOrNull { (_, file) -> if (file.version == log.version) 1 else 0 }?.first

    // --- NR ---

    private class Component(val band: Int, val dl: Int, val ul: Int, val dlFeature: Int, val ulFeature: Int, val dlPerCc: List<Int>, val ulPerCc: List<Int>)

    private class PerCc(val scs: Int, val mimo: Int, val bandwidth: Int, val modulation: Int, val bw90: Boolean)

    private fun readNr(bytes: ByteArray): NrFile {
        var version = 0L
        var id = 0L
        val groups = ArrayList<List<Pair<List<Component>, Long>>>()
        val down = ArrayList<PerCc>()
        val up = ArrayList<PerCc>()
        val top = Proto(bytes, 0, bytes.size)
        while (top.next()) when {
            top.field == 1 && top.wire == 0 -> version = top.value
            top.field == 2 && top.wire == 0 -> id = top.value
            top.field == 3 && top.wire == 2 -> groups += readGroup(top.sub())
            top.field == 6 && top.wire == 2 -> down += readPerCc(top.sub())
            top.field == 7 && top.wire == 2 -> up += readPerCc(top.sub())
            top.field in 1..3 -> throw IllegalArgumentException("not an NR file")
        }
        val endc = ArrayList<CaCombo>()
        val nrca = ArrayList<CaCombo>()
        val endcVariants = ArrayList<Long>()
        val nrcaVariants = ArrayList<Long>()
        val keys = HashSet<String>()
        for (group in groups) for ((components, variants) in group) {
            if (components.isEmpty()) continue
            val bands = components.map { band(it, down, up) }.sortedBy { it.nr }
            if (bands.any { !it.nr }) {
                endc += CaCombo(bands)
                endcVariants += variants
            } else {
                nrca += CaCombo(bands)
                nrcaVariants += variants
            }
            keys += components.joinToString(";") { key(it, down, up) }
        }
        require(endc.isNotEmpty() || nrca.isNotEmpty() || groups.isEmpty())
        return NrFile(version, id, endc, nrca, keys, endcVariants, nrcaVariants)
    }

    /** A group's combinations, each with its hardware variants ([hw_info], 0 where the file gives none). */
    private fun readGroup(group: Proto): List<Pair<List<Component>, Long>> {
        val combos = ArrayList<Pair<List<Component>, Long>>()
        while (group.next()) {
            if (group.field != 2 || group.wire != 2) continue
            val combo = group.sub()
            val components = ArrayList<Component>()
            var variants = 0L
            while (combo.next()) when {
                combo.field == 1 && combo.wire == 2 -> components += readComponent(combo.sub())
                combo.field == 2 && combo.wire == 0 -> variants = variants or combo.value
            }
            combos += components to variants
        }
        return combos
    }

    private fun readComponent(component: Proto): Component {
        var band = 0
        var dl = 0
        var ul = 0
        var dlFeature = 0
        var ulFeature = 0
        val dlPerCc = ArrayList<Int>()
        val ulPerCc = ArrayList<Int>()
        while (component.next()) when {
            component.field == 6 -> dlPerCc += component.integers()
            component.field == 7 -> ulPerCc += component.integers()
            component.wire != 0 -> Unit
            component.field == 1 -> band = component.value.toInt()
            component.field == 2 -> dl = component.value.toInt()
            component.field == 3 -> ul = component.value.toInt()
            component.field == 4 -> dlFeature = component.value.toInt()
            component.field == 5 -> ulFeature = component.value.toInt()
        }
        require(band > 0)
        return Component(band, dl, ul, dlFeature, ulFeature, dlPerCc, ulPerCc)
    }

    private fun readPerCc(set: Proto): PerCc {
        var scs = 0
        var mimo = 0
        var bandwidth = 0
        var modulation = 0
        var bw90 = false
        while (set.next()) if (set.wire == 0) when (set.field) {
            1 -> scs = set.value.toInt()
            2 -> mimo = set.value.toInt()
            3 -> bandwidth = set.value.toInt()
            4 -> modulation = set.value.toInt()
            5 -> bw90 = set.value != 0L
        }
        return PerCc(scs, mimo, bandwidth, modulation, bw90)
    }

    private fun band(c: Component, down: List<PerCc>, up: List<PerCc>): ComboBand {
        val nr = c.band > NR_OFFSET
        val dlLayers: List<Int>
        val ulLayers: List<Int>
        if (nr) {
            dlLayers = c.dlPerCc.map { id -> nrDownLayers(down.getOrNull(id - 1)?.mimo ?: 0) }
            ulLayers = if (c.ul == 0) emptyList() else c.ulPerCc.map { id -> nrUpLayers(up.getOrNull(id - 1)?.mimo ?: 0) }
        } else {
            // The class gives the carrier count; a one-carrier feature set (3C with id 1, in a module's file) is the
            // band's MIMO for each carrier, as 3GPP's FeatureSetDL-r15 is per band.
            dlLayers = lteLayers(LTE_DOWNLINK.getOrNull(c.dlFeature - 1), lteCarriers(c.dl))
            ulLayers = if (c.ul == 0) emptyList() else lteLayers(LTE_UPLINK.getOrNull(c.ulFeature - 1), lteCarriers(c.ul))
        }
        return ComboBand(
            band = if (nr) c.band - NR_OFFSET else c.band,
            nr = nr,
            dlClass = letter(c.dl),
            dlLayers = dlLayers.sortedDescending(),
            ulClass = if (c.ul == 0) null else letter(c.ul),
            ulLayers = ulLayers.sortedDescending(),
        )
    }

    /** A band exactly as the file has it, its carriers' feature sets by value (a log may number them differently). */
    private fun key(c: Component, down: List<PerCc>, up: List<PerCc>): String {
        fun PerCc?.text() = if (this == null) "-" else "$scs/$mimo/$bandwidth/$modulation/${if (bw90) 1 else 0}"
        val dl = c.dlPerCc.joinToString(",") { if (c.band > NR_OFFSET) down.getOrNull(it - 1).text() else "$it" }
        val ul = c.ulPerCc.joinToString(",") { if (c.band > NR_OFFSET) up.getOrNull(it - 1).text() else "$it" }
        return "${c.band}:${c.dl}:${c.ul}:${c.dlFeature}:${c.ulFeature}:$dl:$ul"
    }

    private fun lteLayers(set: List<Int>?, carriers: Int): List<Int> = when {
        set == null -> List(carriers) { 0 }
        set.size == carriers -> set
        else -> List(carriers) { set.getOrElse(it) { set.max() } }
    }

    private fun nrDownLayers(mimo: Int): Int = when (mimo) {
        1 -> 2
        2 -> 4
        3 -> 8
        else -> 1
    }

    private fun nrUpLayers(mimo: Int): Int = when (mimo) {
        2 -> 2
        3 -> 4
        else -> 1
    }

    private fun letter(cls: Int): Char = if (cls in 1..26) 'A' + (cls - 1) else '?'

    private const val NR_OFFSET = 10000

    /**
     * The FeatureSetEUTRA downlink and uplink sets an LTE band of an EN-DC combination points at (ids from 1): each
     * carrier's MIMO layers. The modem keeps them to itself; this table matches what it sends.
     */
    private val LTE_DOWNLINK = listOf(
        listOf(4), listOf(2), listOf(4, 4), listOf(2, 4), listOf(4, 2), listOf(2, 2),
        listOf(4, 4, 4), listOf(2, 2, 2), listOf(4, 4, 4, 4), listOf(2, 2, 2, 2),
    )
    private val LTE_UPLINK = listOf(listOf(2), listOf(1), listOf(2, 1), listOf(1, 1))

    /** Uplink set for one carrier with one layer: what every LTE uplink band in the files uses. */
    internal const val LTE_UPLINK_ONE_LAYER = 2

    /** Layers per carrier of downlink set [id] (1-based); null if not in the table. */
    internal fun lteDownlinkSet(id: Int): List<Int>? = LTE_DOWNLINK.getOrNull(id - 1)

    /** The 1-based downlink set for [carriers] carriers of [layers] layers each; null if not in the table. */
    internal fun lteDownlinkId(carriers: Int, layers: Int): Int? =
        LTE_DOWNLINK.indexOfFirst { set -> set.size == carriers && set.all { it == layers } }.takeIf { it >= 0 }?.plus(1)

    // --- LTE ---

    private fun readLte(bytes: ByteArray): LteFile {
        var version = 0L
        val combos = ArrayList<CaCombo>()
        val top = Proto(bytes, 0, bytes.size)
        while (top.next()) when {
            top.field == 1 && top.wire == 0 -> version = top.value
            top.field == 1 || (top.field == 2 && top.wire != 2) -> throw IllegalArgumentException("not an LTE file")
            top.field == 2 -> {
                val combo = top.sub()
                val bands = ArrayList<ComboBand>()
                while (combo.next()) if (combo.field == 1 && combo.wire == 2) bands += lteBand(combo.sub())
                if (bands.isNotEmpty()) combos += CaCombo(bands)
            }
        }
        return LteFile(version, combos)
    }

    private fun lteBand(component: Proto): ComboBand {
        var band = 0
        var dl = 0
        var ul = 0
        while (component.next()) if (component.wire == 0) when (component.field) {
            1 -> band = component.value.toInt()
            2 -> dl = component.value.toInt()
            3 -> ul = component.value.toInt()
        }
        val dlClass = lteClass(dl)
        require(band in 1..255 && dlClass > 0)
        val ulClass = lteClass(ul)
        return ComboBand(
            band = band,
            nr = false,
            dlClass = letter(dlClass),
            dlLayers = List(lteCarriers(dlClass)) { ((dl and 0xF) + 1) * 2 },
            ulClass = if (ulClass == 0) null else letter(ulClass),
            ulLayers = if (ulClass == 0) emptyList() else List(lteCarriers(ulClass)) { (ul and 0xF) + 1 },
        )
    }

    /** The class from the highest set bit of bits 15…8 (0x80 = A); 0 for none. */
    private fun lteClass(raw: Int): Int {
        val bits = (raw shr 8) and 0xFF
        if (bits == 0) return 0
        return Integer.numberOfLeadingZeros(bits) - 23
    }

    /** How many carriers an LTE bandwidth class aggregates (36.101 table 5.6A-1: B and C two, D three…). */
    private fun lteCarriers(cls: Int): Int = when (cls) {
        2, 3 -> 2
        in 4..26 -> cls - 1
        else -> 1
    }
}

/** A protobuf message read field by field: [field], [wire] and, for a number, [value]; [sub] reads a nested one. */
private class Proto(private val bytes: ByteArray, private var at: Int, private val end: Int) {
    var field = 0
        private set
    var wire = 0
        private set
    var value = 0L
        private set
    private var from = 0
    private var to = 0

    fun next(): Boolean {
        if (at >= end) return false
        val key = varint()
        field = (key ushr 3).toInt()
        wire = (key and 7).toInt()
        when (wire) {
            0 -> value = varint()
            1 -> skip(8)
            2 -> {
                val length = varint()
                require(length in 0..(end - at).toLong())
                from = at
                to = at + length.toInt()
                at = to
            }
            5 -> skip(4)
            else -> throw IllegalArgumentException("wire type $wire")
        }
        return true
    }

    fun sub(): Proto = Proto(bytes, from, to)

    fun text(): String = String(bytes, from, to - from, Charsets.UTF_8)

    /** A repeated number field: packed (one length-delimited run) or one value. */
    fun integers(): List<Int> {
        if (wire == 0) return listOf(value.toInt())
        if (wire != 2) return emptyList()
        val inner = Proto(bytes, from, to)
        val out = ArrayList<Int>()
        while (inner.at < inner.end) out += inner.varint().toInt()
        return out
    }

    private fun skip(count: Int) {
        require(at + count <= end)
        at += count
    }

    private fun varint(): Long {
        var result = 0L
        var shift = 0
        while (true) {
            require(at < end && shift < 64)
            val byte = bytes[at++].toInt() and 0xFF
            result = result or ((byte and 0x7F).toLong() shl shift)
            if (byte < 0x80) return result
            shift += 7
        }
    }
}
