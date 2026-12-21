package com.efira.app.modem.sec

import com.efira.app.modem.sec.UeCapWire.bytes
import com.efira.app.modem.sec.UeCapWire.number
import com.efira.app.modem.sec.UeCapWire.packed
import java.io.ByteArrayOutputStream

/**
 * Data preferences for a Pixel's Shannon modem: NR and LTE capabilities removed from the combination files the modem
 * builds its UE capability from ([UeCapConfig]), the subset of the Qualcomm ones (qc/RadioSettings) this modem can
 * support. Its NV has no switch for them: `!NR_SUB6RF.AS.UL_MIMO_SUPPORT` = 0 for every band leaves the capability
 * unchanged, while the file rewritten for one uplink layer makes the modem report one layer per carrier (Telekom.de n1
 * goes from rank 2 to 1: maxRank 1, one SRS port).
 *
 * [apply] returns the file without what the disabled preferences remove; [present] says which ones a file has (one the
 * phone's own file lacks is not offered).
 * - LTE CA: drops every multi-carrier combination (the file has nothing else, so it ends up empty).
 * - LTE UL CA: drops combinations with uplink on more than one carrier.
 * - LTE DL MIMO in CA: two downlink layers instead of four on every band of every combination. Only in CA: the modem
 *   reports four layers on a single carrier by itself.
 * - NR CA: drops combinations with more than one NR downlink carrier (SA, and the NR part of EN-DC).
 * - NR UL CA: drops combinations with uplink on more than one NR carrier (EN-DC's LTE uplink beside one NR one stays).
 * - NR UL MIMO: one layer in every per-carrier uplink feature set and every NR band's uplink layers.
 * - NR DL MIMO: two layers in every per-carrier downlink feature set.
 * A group left without combinations goes, as with the editor's removals ([UeCapEdit.compose]); everything else stays
 * byte for byte. A file that doesn't parse is returned unchanged.
 *
 * Verified on an Exynos 5400 (vodafone.de SA, Telekom.de and vodafone.de LTE): the capability has only single-carrier
 * combinations, one layer up and two down, and the network adds no SCell and sets maxRank 1. The Qualcomm 256-QAM
 * preferences are not here: with 64QAM feature sets in both directions the network keeps its qam256 MCS tables, since
 * it goes by the capability's pdsch-256QAM-FR1 and pusch-256QAM, which the modem doesn't take from this file.
 */
object UeCapPrefs {
    /** A preference, in qc/RadioSettings order; [key] is what the module stores; [lte]: changes the LTE CA file. */
    enum class Pref(val key: String, val title: String, val lte: Boolean = false) {
        LTE_CA("lte_ca", "LTE CA", lte = true),
        LTE_UL_CA("lte_ul_ca", "LTE UL CA", lte = true),
        LTE_DL_MIMO_CA("lte_dl_mimo_ca", "LTE DL MIMO in CA", lte = true),
        NR_CA("nr_ca", "NR CA"),
        NR_UL_MIMO("nr_ul_mimo", "NR UL MIMO"),
        NR_DL_MIMO("nr_dl_mimo", "NR DL MIMO"),
        NR_UL_CA("nr_ul_ca", "NR UL CA"),
        ENDC_TDD_FDD("endc_tdd_fdd", "EN-DC TDD + FDD"),
        ENDC_FDD_FDD("endc_fdd_fdd", "EN-DC FDD + FDD"),
        ENDC_TDD_TDD("endc_tdd_tdd", "EN-DC TDD + TDD"),
        INTRA_ENDC("intra_endc", "Intra-band EN-DC"),
    }

    /** Per-band NR cap: 0 leaves that dimension unchanged (`dlMimo`: 2, `ulMimo`: 1, `maxBw`: MHz cap). */
    data class BandLimit(val band: Int, val dlMimo: Int = 0, val ulMimo: Int = 0, val maxBw: Int = 0) {
        val active: Boolean get() = dlMimo > 0 || ulMimo > 0 || maxBw > 0
    }

    /** True if [name] is an LTE CA file (`lte_<n>.binarypb`), which the LTE preferences change. */
    fun lteFile(name: String): Boolean = UeCapConfig.carrierOf(name) == "lte"

    // File fields (UeCapConfig): groups, per-carrier downlink and uplink feature sets; a group's params and
    // combinations; a combination's bands; a band's number (NR + 10000), uplink class, NR uplink layers, feature set
    // ids down and up; a feature set's scs (1), mimo (2: down 1=2L, 2=4L, 3=8L; up 1=1L, 2=2L), max_bw (3),
    // modulation (4), bw_90mhz (5), max_num_srs_res_per_set (6).
    private const val GROUP = 3
    private const val GROUP_PARAMS = 1
    private const val PARAM_INTRABAND = 5
    private const val DL_SET = 6
    private const val UL_SET = 7
    private const val COMBO = 2
    private const val BAND = 1
    private const val NUMBER = 1
    private const val UL_CLASS = 3
    private const val UL_LAYERS = 5
    private const val DL_IDS = 6
    private const val UL_IDS = 7
    private const val SCS = 1
    private const val MIMO = 2
    private const val MAX_BW = 3
    private const val MOD = 4
    private const val BW_90 = 5
    private const val SRS = 6
    private const val MAX_PER_CC = 32
    private const val NR = 10000L
    private val FR2_BWS = longArrayOf(50L, 100L, 200L, 400L)
    private val NR_TDD = setOf(
        34, 38, 39, 40, 41, 46, 47, 48, 50, 51, 53, 54,
        77, 78, 79, 90, 96, 102, 104,
        257, 258, 259, 260, 261, 262, 263,
    )

    /** The stored form of the disabled preferences: their keys, one per line. */
    fun keys(off: Set<Pref>): String = Pref.entries.filter { it in off }.joinToString("\n") { it.key }

    /** Serialises both disabled preferences and active per-band NR limits. */
    fun format(off: Set<Pref>, bandLimits: List<BandLimit>): String = buildList {
        Pref.entries.filter { it in off }.forEach { add(it.key) }
        bandLimits.filter { it.active }.sortedBy { it.band }.forEach { add("band:${it.band}:${it.dlMimo}:${it.ulMimo}:${it.maxBw}") }
    }.joinToString("\n")

    fun parse(text: String): Set<Pref> = text.lines().mapNotNull { line -> Pref.entries.firstOrNull { it.key == line.trim() } }.toSet()

    fun parseBandLimits(text: String): List<BandLimit> = text.lines().mapNotNull { raw ->
        val parts = raw.trim().split(':')
        if (parts.size != 5 || parts[0] != "band") return@mapNotNull null
        val band = parts[1].toIntOrNull()?.takeIf { it in 1..512 } ?: return@mapNotNull null
        val dl = parts[2].toIntOrNull()?.takeIf { it == 0 || it == 2 } ?: 0
        val ul = parts[3].toIntOrNull()?.takeIf { it == 0 || it == 1 } ?: 0
        val bw = parts[4].toIntOrNull()?.takeIf { it >= 0 } ?: 0
        BandLimit(band, dl, ul, bw).takeIf { it.active }
    }.distinctBy { it.band }.sortedBy { it.band }

    /** Distinct NR band numbers present in an EN-DC / NR CA file, sorted. */
    fun nrBands(file: ByteArray): List<Int> = runCatching {
        val out = sortedSetOf<Int>()
        for (top in UeCapWire.fields(file)) {
            if (top.field != GROUP || top.wire != 2) continue
            for (combo in UeCapWire.fields(file, top.from, top.to)) {
                if (combo.field != COMBO || combo.wire != 2) continue
                for (band in UeCapWire.fields(file, combo.from, combo.to)) {
                    if (band.field != BAND || band.wire != 2) continue
                    val number = UeCapWire.fields(file, band.from, band.to).firstOrNull { it.field == NUMBER && it.wire == 0 }?.value ?: 0L
                    if (number > NR) out += (number - NR).toInt()
                }
            }
        }
        out.toList()
    }.getOrDefault(emptyList())

    /** Which preferences [file] (an LTE CA file when [lte]) has; empty if it doesn't parse. */
    fun present(file: ByteArray, lte: Boolean = false): Set<Pref> = if (lte) ltePresent(file) else runCatching {
        val out = HashSet<Pref>()
        for (top in UeCapWire.fields(file)) {
            if (top.wire != 2) continue
            when (top.field) {
                DL_SET -> if ((varints(file, top)[MIMO] ?: 0L) > 1) out += Pref.NR_DL_MIMO
                UL_SET -> if ((varints(file, top)[MIMO] ?: 0L) > 1) out += Pref.NR_UL_MIMO
                GROUP -> {
                    val intraGroup = groupIntra(file, top)
                    for (combo in UeCapWire.fields(file, top.from, top.to)) {
                        if (combo.field != COMBO || combo.wire != 2) continue
                        val nr = carriers(file, combo, intraGroup)
                        if (nr.down > 1) out += Pref.NR_CA
                        if (nr.up > 1) out += Pref.NR_UL_CA
                        if (nr.layers > 1) out += Pref.NR_UL_MIMO
                        nr.duplex?.let { out += it }
                        if (nr.intra) out += Pref.INTRA_ENDC
                    }
                }
            }
        }
        out
    }.getOrDefault(emptySet())

    /** [file] (an LTE CA file when [lte]) without what [off] and [bandLimits] remove or cap. */
    fun apply(
        file: ByteArray,
        off: Set<Pref>,
        lte: Boolean = false,
        bandLimits: List<BandLimit> = emptyList(),
    ): ByteArray {
        val activeLimits = if (lte) emptyList() else bandLimits.filter { it.active }
        if (off.none { it.lte == lte } && activeLimits.isEmpty()) return file
        if (lte) return runCatching { lteApply(file, off) }.getOrDefault(file)
        return runCatching {
            val top = UeCapWire.fields(file)
            val byBand = activeLimits.associateBy { it.band }
            val dlSets = ArrayList<PerCcSet>()
            val ulSets = ArrayList<PerCcSet>()
            val addedDl = ArrayList<ByteArray>()
            val addedUl = ArrayList<ByteArray>()
            for (field in top) {
                if (field.wire != 2) continue
                when (field.field) {
                    DL_SET -> dlSets += readPerCcSet(file, field, capMimo = Pref.NR_DL_MIMO in off)
                    UL_SET -> ulSets += readPerCcSet(file, field, capMimo = Pref.NR_UL_MIMO in off)
                }
            }
            val dlAt = top.indexOfLast { it.field == DL_SET && it.wire == 2 }.let { if (it < 0) -1 else it + 1 }
            val ulAt = top.indexOfLast { it.field == UL_SET && it.wire == 2 }.let { if (it < 0) -1 else it + 1 }
            val groupBytes = HashMap<Int, ByteArray?>()
            if (byBand.isNotEmpty() || off.any { !it.lte && it != Pref.NR_DL_MIMO }) {
                for (i in top.indices) {
                    val field = top[i]
                    if (field.field == GROUP && field.wire == 2) {
                        groupBytes[i] = group(file, field, off, byBand, dlSets, ulSets, addedDl, addedUl)
                    }
                }
            }
            val out = ByteArrayOutputStream(file.size + 128)
            for (i in 0..top.size) {
                if (i == dlAt) addedDl.forEach { out.bytes(DL_SET, it) }
                if (i == ulAt) addedUl.forEach { out.bytes(UL_SET, it) }
                val field = top.getOrNull(i) ?: break
                when {
                    field.wire != 2 -> field.copy(file, out)
                    field.field == DL_SET && Pref.NR_DL_MIMO in off -> {
                        val changed = oneMimo(file, field)
                        if (changed.contentEquals(field.payload(file))) field.copy(file, out) else out.bytes(DL_SET, changed)
                    }
                    field.field == UL_SET && Pref.NR_UL_MIMO in off -> {
                        val changed = oneMimo(file, field)
                        if (changed.contentEquals(field.payload(file))) field.copy(file, out) else out.bytes(UL_SET, changed)
                    }
                    field.field == GROUP && i in groupBytes -> {
                        val changed = groupBytes[i] ?: continue
                        if (changed.contentEquals(field.payload(file))) field.copy(file, out) else out.bytes(GROUP, changed)
                    }
                    else -> field.copy(file, out)
                }
            }
            out.toByteArray()
        }.getOrDefault(file)
    }

    // --- LTE: version (1), combinations (2: bands (1: number, 2 down, 3 up; the class one bit of bits 8–15, 0x80 = A,
    // the layers in bits 0–3: down 0 two, 1 four), sets and carriers), the file's number (3).
    private const val LTE_COMBO = 2

    private fun ltePresent(file: ByteArray): Set<Pref> = runCatching {
        val out = HashSet<Pref>()
        for (combo in UeCapWire.fields(file)) {
            if (combo.field != LTE_COMBO || combo.wire != 2) continue
            val lte = lteCarriers(file, combo)
            if (lte.down > 1) out += Pref.LTE_CA
            if (lte.up > 1) out += Pref.LTE_UL_CA
            if (lte.fourLayers) out += Pref.LTE_DL_MIMO_CA
        }
        out
    }.getOrDefault(emptySet())

    private fun lteApply(file: ByteArray, off: Set<Pref>): ByteArray {
        val out = ByteArrayOutputStream(file.size)
        for (top in UeCapWire.fields(file)) {
            if (top.field != LTE_COMBO || top.wire != 2) {
                top.copy(file, out)
                continue
            }
            val lte = lteCarriers(file, top)
            if ((Pref.LTE_CA in off && lte.down > 1) || (Pref.LTE_UL_CA in off && lte.up > 1)) continue
            if (Pref.LTE_DL_MIMO_CA in off && lte.fourLayers) out.bytes(LTE_COMBO, twoLayersDown(file, top)) else top.copy(file, out)
        }
        return out.toByteArray()
    }

    /** An LTE combination: its carriers down and up, and whether any band has four downlink layers. */
    private class LteCarriers(val down: Int, val up: Int, val fourLayers: Boolean)

    private fun lteCarriers(file: ByteArray, combo: UeCapWire.Field): LteCarriers {
        var down = 0
        var up = 0
        var four = false
        for (band in UeCapWire.fields(file, combo.from, combo.to)) {
            if (band.field != BAND || band.wire != 2) continue
            val fields = UeCapWire.fields(file, band.from, band.to).filter { it.wire == 0 }
            val dl = fields.firstOrNull { it.field == 2 }?.value ?: 0L
            down += lteClassCarriers(dl)
            up += lteClassCarriers(fields.firstOrNull { it.field == 3 }?.value ?: 0L)
            if (lteClassCarriers(dl) > 0 && (dl and 0xF) == 1L) four = true
        }
        return LteCarriers(down, up, four)
    }

    /** Carriers aggregated by the class in bits 8–15 (36.101 table 5.6A-1: A one, B and C two, D three…); 0 none. */
    private fun lteClassCarriers(raw: Long): Int {
        val bits = ((raw shr 8) and 0xFF).toInt()
        if (bits == 0) return 0
        return when (val cls = Integer.numberOfLeadingZeros(bits) - 23) {
            2, 3 -> 2
            in 4..26 -> cls - 1
            else -> 1
        }
    }

    /** An LTE combination's payload with every band's downlink at two layers. */
    private fun twoLayersDown(file: ByteArray, combo: UeCapWire.Field): ByteArray = UeCapWire.message {
        for (band in UeCapWire.fields(file, combo.from, combo.to)) {
            if (band.field != BAND || band.wire != 2) {
                band.copy(file, this)
                continue
            }
            bytes(BAND, UeCapWire.message {
                for (field in UeCapWire.fields(file, band.from, band.to)) {
                    if (field.field == 2 && field.wire == 0 && (field.value and 0xF) == 1L) number(2, field.value and 0xFL.inv()) else field.copy(file, this)
                }
            })
        }
    }

    /** A combination's NR part, EN-DC duplex classification, and intra-band flag. */
    private class NrCarriers(val down: Int, val up: Int, val layers: Long, val duplex: Pref?, val intra: Boolean)

    private data class PerCcSet(
        val scs: Long,
        val mimo: Long,
        val bw: Long,
        val mod: Long,
        val bw90: Long,
        val srs: Long,
        val raw: ByteArray,
    )

    private fun readPerCcSet(file: ByteArray, field: UeCapWire.Field, capMimo: Boolean): PerCcSet {
        val m = varints(file, field)
        val mimo = if (capMimo && (m[MIMO] ?: 0L) > 1L) 1L else (m[MIMO] ?: 0L)
        return PerCcSet(
            scs = m[SCS] ?: 0L,
            mimo = mimo,
            bw = m[MAX_BW] ?: 0L,
            mod = m[MOD] ?: 0L,
            bw90 = m[BW_90] ?: 0L,
            srs = m[SRS] ?: 0L,
            raw = field.payload(file),
        )
    }

    private fun buildPerCc(template: ByteArray, mimo: Long, bw: Long, bw90: Long, srs: Long, hasSrs: Boolean): ByteArray =
        UeCapWire.message {
            val seen = HashSet<Int>()
            for (f in UeCapWire.fields(template)) {
                seen += f.field
                when {
                    f.field == MIMO && f.wire == 0 -> number(MIMO, mimo)
                    f.field == MAX_BW && f.wire == 0 -> number(MAX_BW, bw)
                    f.field == BW_90 && f.wire == 0 -> number(BW_90, bw90)
                    f.field == SRS && f.wire == 0 && hasSrs -> number(SRS, srs)
                    else -> f.copy(template, this)
                }
            }
            if (BW_90 !in seen && bw90 != 0L) number(BW_90, bw90)
            if (hasSrs && SRS !in seen) number(SRS, srs)
        }

    private fun remapSetId(
        id: Int,
        sets: MutableList<PerCcSet>,
        added: MutableList<ByteArray>,
        isUl: Boolean,
        limit: BandLimit,
    ): Int {
        val current = sets.getOrNull(id - 1) ?: return id
        val wantedMimo = when {
            isUl && limit.ulMimo == 1 && current.mimo > 1L -> 1L
            !isUl && limit.dlMimo == 2 && current.mimo > 1L -> 1L
            else -> current.mimo
        }
        val wantedBw = capBw(current.scs, current.bw, limit.maxBw)
        val wantedBw90 = if (wantedBw < 90L) 0L else current.bw90
        val wantedSrs = if (isUl && wantedMimo == 1L && current.srs > 1L) 1L else current.srs
        if (wantedMimo == current.mimo && wantedBw == current.bw && wantedBw90 == current.bw90 && wantedSrs == current.srs) return id
        val existing = sets.indexOfFirst {
            it.scs == current.scs && it.mimo == wantedMimo && it.bw == wantedBw &&
                it.mod == current.mod && it.bw90 == wantedBw90 && (!isUl || it.srs == wantedSrs)
        }
        if (existing >= 0) return existing + 1
        if (sets.size >= MAX_PER_CC) return id
        val built = buildPerCc(current.raw, wantedMimo, wantedBw, wantedBw90, wantedSrs, hasSrs = isUl)
        sets += PerCcSet(current.scs, wantedMimo, wantedBw, current.mod, wantedBw90, wantedSrs, built)
        added += built
        return sets.size
    }

    /** Caps channel bandwidth, snapping FR2 (120/240 kHz SCS) to valid 3GPP TS 38.101-2 bandwidths (≥ 50 MHz). */
    private fun capBw(scs: Long, current: Long, limit: Int): Long {
        if (limit <= 0 || current <= limit.toLong()) return current
        if (scs >= 4L) {
            val valid = FR2_BWS.lastOrNull { it <= limit.toLong() } ?: FR2_BWS.first()
            return minOf(current, valid)
        }
        return limit.toLong()
    }

    private fun groupIntra(file: ByteArray, group: UeCapWire.Field): Boolean =
        UeCapWire.fields(file, group.from, group.to).any { inner ->
            inner.field == GROUP_PARAMS && inner.wire == 2 && (varints(file, inner)[PARAM_INTRABAND] ?: 0L) != 0L
        }

    private fun carriers(file: ByteArray, combo: UeCapWire.Field, intraGroup: Boolean): NrCarriers {
        var down = 0
        var up = 0
        var layers = 0L
        var lteTdd = false
        var lteFdd = false
        var nrTdd = false
        var nrFdd = false
        val lteBands = HashSet<Int>()
        val nrBands = HashSet<Int>()
        for (band in UeCapWire.fields(file, combo.from, combo.to)) {
            if (band.field != BAND || band.wire != 2) continue
            val fields = UeCapWire.fields(file, band.from, band.to)
            val number = fields.firstOrNull { it.field == NUMBER && it.wire == 0 }?.value ?: 0L
            if (number <= NR) {
                if (number > 0) {
                    val b = number.toInt()
                    lteBands += b
                    if (b in 33..64) lteTdd = true else lteFdd = true
                }
                continue
            }
            val b = (number - NR).toInt()
            nrBands += b
            if (b in NR_TDD) nrTdd = true else nrFdd = true
            val ulClass = fields.firstOrNull { it.field == UL_CLASS && it.wire == 0 }?.value ?: 0L
            val dlIds = fields.filter { it.field == DL_IDS }.sumOf { UeCapWire.numbers(file, it).size }
            val ulIds = fields.filter { it.field == UL_IDS }.sumOf { UeCapWire.numbers(file, it).size }
            // One feature set per carrier; a band naming none still counts as one.
            down += maxOf(dlIds, 1)
            if (ulClass > 0) up += maxOf(ulIds, 1)
            layers = maxOf(layers, fields.firstOrNull { it.field == UL_LAYERS && it.wire == 0 }?.value ?: 0L)
        }
        val isEndc = lteBands.isNotEmpty() && nrBands.isNotEmpty()
        val duplex = if (!isEndc) {
            null
        } else {
            when {
                !lteTdd && !nrTdd -> Pref.ENDC_FDD_FDD
                !lteFdd && !nrFdd -> Pref.ENDC_TDD_TDD
                else -> Pref.ENDC_TDD_FDD
            }
        }
        val intra = isEndc && (intraGroup || lteBands.any { it in nrBands })
        return NrCarriers(down, up, layers, duplex, intra)
    }

    /** A group's payload minus combinations [off] drops (null: none left), with uplink/per-band caps applied. */
    private fun group(
        file: ByteArray,
        group: UeCapWire.Field,
        off: Set<Pref>,
        bandLimits: Map<Int, BandLimit>,
        dlSets: MutableList<PerCcSet>,
        ulSets: MutableList<PerCcSet>,
        addedDl: MutableList<ByteArray>,
        addedUl: MutableList<ByteArray>,
    ): ByteArray? {
        val intraGroup = groupIntra(file, group)
        val out = ByteArrayOutputStream(group.to - group.from)
        var had = 0
        var kept = 0
        for (inner in UeCapWire.fields(file, group.from, group.to)) {
            if (inner.field != COMBO || inner.wire != 2) {
                inner.copy(file, out)
                continue
            }
            had++
            val nr = carriers(file, inner, intraGroup)
            if ((Pref.NR_CA in off && nr.down > 1) ||
                (Pref.NR_UL_CA in off && nr.up > 1) ||
                (nr.duplex != null && nr.duplex in off) ||
                (Pref.INTRA_ENDC in off && nr.intra)
            ) continue
            kept++
            val globalUlOne = Pref.NR_UL_MIMO in off && nr.layers > 1
            if (globalUlOne || bandLimits.isNotEmpty()) {
                val changed = capCombo(file, inner, globalUlOne, bandLimits, dlSets, ulSets, addedDl, addedUl)
                if (changed.contentEquals(inner.payload(file))) inner.copy(file, out) else out.bytes(COMBO, changed)
            } else {
                inner.copy(file, out)
            }
        }
        return if (kept > 0 || had == 0) out.toByteArray() else null
    }

    private fun capCombo(
        file: ByteArray,
        combo: UeCapWire.Field,
        globalUlOne: Boolean,
        bandLimits: Map<Int, BandLimit>,
        dlSets: MutableList<PerCcSet>,
        ulSets: MutableList<PerCcSet>,
        addedDl: MutableList<ByteArray>,
        addedUl: MutableList<ByteArray>,
    ): ByteArray = UeCapWire.message {
        for (band in UeCapWire.fields(file, combo.from, combo.to)) {
            if (band.field != BAND || band.wire != 2) {
                band.copy(file, this)
                continue
            }
            val fields = UeCapWire.fields(file, band.from, band.to)
            val number = fields.firstOrNull { it.field == NUMBER && it.wire == 0 }?.value ?: 0L
            val limit = if (number > NR) bandLimits[(number - NR).toInt()] else null
            val forceUlOne = globalUlOne || limit?.ulMimo == 1
            if (!forceUlOne && limit == null) {
                band.copy(file, this)
                continue
            }
            var touched = false
            val rebuilt = UeCapWire.message {
                for (field in fields) when {
                    field.field == UL_LAYERS && field.wire == 0 && forceUlOne && field.value > 1 -> {
                        touched = true
                        number(UL_LAYERS, 1)
                    }
                    field.field == DL_IDS && limit != null -> {
                        val oldIds = UeCapWire.numbers(file, field).map { it.toInt() }
                        val newIds = oldIds.map { remapSetId(it, dlSets, addedDl, isUl = false, limit = limit) }
                        if (newIds != oldIds) {
                            touched = true
                            packed(DL_IDS, newIds)
                        } else {
                            field.copy(file, this)
                        }
                    }
                    field.field == UL_IDS && limit != null -> {
                        val oldIds = UeCapWire.numbers(file, field).map { it.toInt() }
                        val newIds = oldIds.map { remapSetId(it, ulSets, addedUl, isUl = true, limit = limit) }
                        if (newIds != oldIds) {
                            touched = true
                            packed(UL_IDS, newIds)
                        } else {
                            field.copy(file, this)
                        }
                    }
                    else -> field.copy(file, this)
                }
            }
            if (touched) bytes(BAND, rebuilt) else band.copy(file, this)
        }
    }

    /** A feature set's payload with its MIMO at most 1 (two layers down, one up). */
    private fun oneMimo(file: ByteArray, set: UeCapWire.Field): ByteArray = UeCapWire.message {
        for (field in UeCapWire.fields(file, set.from, set.to)) {
            if (field.field == MIMO && field.wire == 0 && field.value > 1) number(MIMO, 1) else field.copy(file, this)
        }
    }

    /** A message's number fields by field number (the last of each). */
    private fun varints(file: ByteArray, message: UeCapWire.Field): Map<Int, Long> =
        UeCapWire.fields(file, message.from, message.to).filter { it.wire == 0 }.associate { it.field to it.value }
}
