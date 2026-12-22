package com.efira.app.modem.qc

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.sqrt

/**
 * One band of a combination: band number, how many of its carriers are aggregated (bandwidth class, 'A' = one) and
 * each carrier's MIMO layers, DL and UL. [ulClass] null: no uplink on this band in this combination. [dlLayers]
 * empty: the band is there for the uplink only.
 */
data class ComboBand(
    val band: Int,
    val nr: Boolean,
    val dlClass: Char,
    /** MIMO layers per DL carrier, highest first. */
    val dlLayers: List<Int>,
    val ulClass: Char?,
    val ulLayers: List<Int>,
    /**
     * DL carrier bandwidths, MHz, where the modem gives them (NR bands in a Qualcomm modem's own list): one number for
     * every carrier of the class, or one per carrier. Two list entries differing only in this are two combinations.
     */
    val dlMhz: List<Int> = emptyList(),
    /** UL modulation per carrier, 64 or 256 (QAM), where the modem gives it (Qualcomm's own lists); else empty. */
    val ulQam: List<Int> = emptyList(),
    /**
     * NR subcarrier spacing, kHz (15, 30, 120…), where the modem gives it (Qualcomm's own 0xB826 lists before version
     * 23); 0 where not given, and for LTE (always 15).
     */
    val scs: Int = 0,
    /** UL carrier bandwidths, MHz, where the modem gives them (as [dlMhz]); else empty. */
    val ulMhz: List<Int> = emptyList(),
    /**
     * Receive antennas per DL carrier, highest first, where the modem gives more than the layers (X105 0xB826: six on
     * n77, n78, n41, n38 in some combinations, [CaCombos.antennas]); empty means as many as the layers. Layers are what
     * a carrier carries and what rates count.
     */
    val dlRx: List<Int> = emptyList(),
    /**
     * DL modulation per carrier, QAM (256, 1024), where the phone states it: UE Capability Information names bands
     * with 1024-QAM ([com.efira.app.modem.asn1.CapabilityCombos]); a modem's own lists never do. Else empty.
     */
    val dlQam: List<Int> = emptyList(),
    /** NR: the band's rate factor on 1024-QAM (scalingFactor-1024QAM-FR1-r17: 0.4, 0.75, 0.8); null where not given. */
    val qam1024Scale: Double? = null,
) {
    /** "3", "n78": 3GPP combination notation writes LTE bands bare. */
    val name: String get() = if (nr) "n$band" else "$band"

    /** Whether the modem gives the layers: 0xB0CD version 24 does not (every carrier 0). */
    val layersSaid: Boolean get() = dlLayers.any { it > 0 }

    /**
     * "44": each DL carrier's layers as listed; where a carrier has more receive antennas than layers, layers ×
     * antennas, with carriers joined by a plus: "4×6", "4×6+4".
     */
    val dlLayersText: String
        get() = if (!layersSaid) "" else if (dlRx.isEmpty()) dlLayers.joinToString("")
        else dlLayers.mapIndexed { index, layers -> dlRx.getOrNull(index)?.takeIf { it > layers }?.let { "$layers×$it" } ?: "$layers" }.joinToString("+")

    /** "100", "100+60": the carrier bandwidths as text; empty where the modem doesn't give them. */
    val mhzText: String get() = if (dlMhz.distinct().size <= 1) dlMhz.firstOrNull()?.toString().orEmpty() else dlMhz.joinToString("+")

    /** "100", "100+60": the UL carrier bandwidths as text; empty where the modem doesn't give them. */
    val ulMhzText: String get() = if (ulMhz.distinct().size <= 1) ulMhz.firstOrNull()?.toString().orEmpty() else ulMhz.joinToString("+")

    /** "256", "256+64": the UL carriers' modulation as text; empty where the modem doesn't give it. */
    val ulQamText: String get() = if (ulQam.distinct().size <= 1) ulQam.firstOrNull()?.toString().orEmpty() else ulQam.joinToString("+")
}

/**
 * A band combination the modem can aggregate: LTE CA, EN-DC (LTE with NR) or NR CA.
 *
 * [ulSwitched]: UL Tx switching (38.331 BandCombination-UplinkTxSwitch): the phone's two transmitters serve one UL
 * band at a time (Rel-16: one on one band and two on the other, 2T1T; Rel-17: two on either, 2T2T), so the uplink is
 * the best single band, not the sum. Sending on two bands at once is plain UL CA, listed as a separate row.
 */
data class CaCombo(
    val bands: List<ComboBand>,
    val ulSwitched: Boolean = false,
    /** The phone's DL 1024-QAM limit for the combination's LTE carriers, where it states one; null else. */
    val qam1024Limit: Qam1024Limit? = null,
) {
    val dlCarriers: Int get() = bands.sumOf { it.dlLayers.size }

    /** UL carriers transmitting at once: one band's where UL switches between bands. */
    val ulCarriers: Int get() = if (ulSwitched) bands.maxOfOrNull { it.ulLayers.size } ?: 0 else bands.sumOf { it.ulLayers.size }

    /** UL MIMO layers at once: one band's where UL switches between bands. */
    val ulStreams: Int get() = if (ulSwitched) bands.maxOfOrNull { it.ulLayers.sum() } ?: 0 else bands.sumOf { it.ulLayers.sum() }

    /** DL MIMO layers at once over all carriers. */
    val dlStreams: Int get() = bands.sumOf { it.dlLayers.sum() }

    /** Whether the modem gives the layers ([ComboBand.layersSaid]); if not, there are no layers and no rate. */
    val layersSaid: Boolean get() = bands.any { it.layersSaid }

    val hasLte: Boolean get() = bands.any { !it.nr }
    val hasNr: Boolean get() = bands.any { it.nr }

    /** Bands with DL carriers: all but one that is there for UL only. */
    val downBands: List<ComboBand> get() = bands.filter { it.dlLayers.isNotEmpty() }

    /**
     * Bands the DL uses more than once as separate entries ("n78" in "3A-n78A-n78A"), by name; contiguous carriers
     * ("n78C") are one entry, not a repeat.
     */
    val repeats: Set<String>
        get() {
            var found: MutableSet<String>? = null
            for (at in bands.indices) {
                val band = bands[at]
                if (band.dlLayers.isEmpty()) continue
                for (before in 0 until at) {
                    val other = bands[before]
                    if (other.band != band.band || other.nr != band.nr || other.dlLayers.isEmpty()) continue
                    found = (found ?: LinkedHashSet()).apply { add(band.name) }
                }
            }
            return found.orEmpty()
        }

    /** 3GPP name of the DL side: "3C-7A-20A", "1A-3A-n78A". */
    val notation: String get() = downBands.joinToString("-") { it.name + it.dlClass }

    /** The UL bands: "3A", "1A-n78A"; empty if none is given. */
    val uplink: String get() = bands.filter { it.ulClass != null }.joinToString("-") { it.name + it.ulClass }

    /**
     * The same combination with bands in 3GPP naming order: LTE before NR, each by number ("1A-3A-7A-n78A"). Modems
     * list them in build order, which varies.
     */
    fun ordered(): CaCombo = CaCombo(bands.sortedWith(BAND_ORDER), ulSwitched)

    companion object {
        private val BAND_ORDER = compareBy<ComboBand>({ it.nr }, { it.band }, { -it.dlLayers.size }, { -it.dlLayers.sum() }, { it.dlClass }, { -it.ulLayers.size }, { -it.ulLayers.sum() })

        /**
         * List order: by bands in turn (so a band's combinations stay together and a combination precedes those
         * containing it), then fewer carriers first (1A before 1C), then more layers, then any other difference.
         */
        val LIST_ORDER: Comparator<CaCombo> = Comparator { a, b ->
            val shared = minOf(a.bands.size, b.bands.size)
            for (index in 0 until shared) {
                val x = a.bands[index]
                val y = b.bands[index]
                if (x.nr != y.nr) return@Comparator if (x.nr) 1 else -1
                if (x.band != y.band) return@Comparator x.band.compareTo(y.band)
            }
            if (a.bands.size != b.bands.size) return@Comparator a.bands.size.compareTo(b.bands.size)
            if (a.dlCarriers != b.dlCarriers) return@Comparator a.dlCarriers.compareTo(b.dlCarriers)
            if (a.dlStreams != b.dlStreams) return@Comparator b.dlStreams.compareTo(a.dlStreams)
            a.sortKey.compareTo(b.sortKey)
        }
    }

    private val sortKey: String by lazy {
        bands.joinToString("-") { it.dlClass + it.dlLayers.joinToString("") + "/" + it.mhzText.padStart(8, '0') } + "|" +
            bands.joinToString("-") { (it.ulClass ?: '-') + it.ulLayers.joinToString("") + "/" + it.ulQamText }
    }
}

/**
 * A combination search in the usual notations: "3C-7A-20A", "1A + n78A", "B3 B7", "n78", "3 3". Each band named (LTE
 * bare or with B, NR with n, optionally followed by its DL class) must match its own band in the combination, so
 * "3-3" asks for band 3 twice. A class letter counts only if no digit follows ("3B7" is bands 3 and 7). Text without
 * a band searches nothing.
 */
class ComboQuery(text: String) {
    private data class Term(val band: Int, val nr: Boolean, val dlClass: Char?) {
        val name: String get() = if (nr) "n$band" else "$band"
    }

    // Classed terms first: a bare band matches any carrier, so it takes what the classed ones leave.
    private val terms: List<Term> = TERM.findAll(text).mapNotNull { match ->
        val band = match.groupValues[2].toIntOrNull() ?: return@mapNotNull null
        Term(band, match.groupValues[1].equals("n", ignoreCase = true), match.groupValues[3].firstOrNull()?.uppercaseChar())
    }.sortedBy { it.dlClass == null }.toList()

    val empty: Boolean get() = terms.isEmpty()

    /** The bands named, in [ComboBand.name] form. */
    val bands: Set<String> = terms.mapTo(LinkedHashSet()) { it.name }

    /** Bands named more than once: the search asks for their repeat. */
    val repeats: Set<String> = terms.groupingBy { it.name }.eachCount().filterValues { it > 1 }.keys

    fun matches(combo: CaCombo): Boolean {
        val free = combo.bands.toMutableList()
        for (term in terms) {
            val at = free.indexOfFirst { it.band == term.band && it.nr == term.nr && (term.dlClass == null || it.dlClass.uppercaseChar() == term.dlClass) }
            if (at < 0) return false
            free.removeAt(at)
        }
        return true
    }

    private companion object {
        val TERM = Regex("(?i)([bn]?)(\\d+)([a-z](?!\\d))?")
    }
}

/**
 * Bands picked as a filter (names: "3", "n78"). With [only], a combination stays if all its bands are picked (all a
 * network with those bands can use, from one band to the longest); otherwise if it has every picked band. Nothing
 * picked keeps all.
 */
class BandPick(val picked: Set<String>, val only: Boolean) {
    fun matches(combo: CaCombo): Boolean = when {
        picked.isEmpty() -> true
        only -> combo.bands.all { it.name in picked }
        else -> picked.all { name -> combo.bands.any { it.name == name } }
    }
}

/**
 * Shows or hides combinations with a repeated band ("n78+n78", [CaCombo.repeats]) per band: a combination stays
 * unless it repeats a band in [hidden]. A repeat the search itself asks for ([asked]: "n78 n78") is never hidden.
 */
class RepeatPick(hidden: Set<String>, asked: Set<String>) {
    private val gone = hidden - asked

    fun matches(combo: CaCombo): Boolean = gone.isEmpty() || combo.repeats.none { it in gone }

    companion object {
        /**
         * Bands whose repeats are a real choice among [found] (after search and band picks): some combinations repeat
         * them and some don't (if all do, hiding would leave nothing), plus those already [hidden]. Most common first.
         */
        fun offered(found: List<CaCombo>, hidden: Set<String>, asked: Set<String>): List<String> {
            val counts = HashMap<String, Int>()
            for (combo in found) for (band in combo.repeats) counts[band] = (counts[band] ?: 0) + 1
            return counts.filter { (band, count) -> band !in asked && (band in hidden || count < found.size) }.entries
                .sortedWith(compareBy({ -it.value }, { it.key.startsWith("n") }, { it.key.removePrefix("n").toIntOrNull() }))
                .map { it.key }
        }
    }
}

/**
 * Band combinations the modem can aggregate, read from the logs it writes while building its capabilities (radio on,
 * PS attach): the full list it supports, not only what one network asked for in UE Capability.
 *
 * - LTE CA, DIAG log 0xB0CD ("LTE RRC Supported CA Combos"): a version byte, the count (16 bits up to version 40, a
 *   byte after), then the records. Version 40: always 100 records of 42 bytes, `count` of them filled; the list
 *   continues over packets of 100 and the last names fewer. A record is six bands of seven bytes: band (16 bits), DL
 *   class (1 = A), DL MIMO code, UL class (0 = none), UL MIMO code, UL modulation ([qams]); an unused band is all
 *   zeros. Version 41: a record is a band-count byte, then seven bytes per band, the UL class now before the DL MIMO
 *   code; nothing marks the list's last packet. Version 32: six bytes per band (no modulation), and the MIMO fields
 *   are each carrier's layers, not a code (read as a code, a 2 on a 3C would be one carrier and the packet rejected).
 *   Version 24: four bytes per band (band, DL class, UL class), no MIMO or modulation, so the layers are unknown
 *   ([ComboBand.layersSaid]).
 * - EN-DC and NR CA, 0xB826 ("NR5G RRC Supported CA Combos"): version (32 bits), total in the list, first record's
 *   number, count in this packet (16 bits each), a byte, then records of bit fields, lowest bit of a byte first.
 *   Version 7: a record starts with four bytes, twice the band count in the first (the count in bits 1–7) and a 16-bit
 *   number (shared by variants of one combination) in the last two; then ten bytes per band: band (16 bits), an NR
 *   bit, DL class (7 bits), DL MIMO code (8), a bit, UL class (7), UL MIMO code (8), UL modulation (8, [qams]), SRS
 *   (8), subcarrier spacing (6), and DL and UL carrier bandwidth (a 5-bit code each, [oldWidths]). Spacing from
 *   version 8 is 15 × 2^(code − 1) kHz, undefined on LTE bands. From version 8 the fields are narrower (band 9 bits,
 *   class 5, MIMO code 7, no bit before the UL class, modulation 1 (one less than [qams]' code: 0 64-QAM, 1 256-QAM),
 *   SRS 4, spacing 3, widths 5, from version 10 6 bits, [newWidths]) and a band takes 8 bytes (9 from version 17,
 *   widths 7 bits). Version 14 starts a record with 29 bytes, the band count in bits 27–30. Version 23 starts one
 *   with 15 bytes, the band count in bits 6–9, and a band takes 10 bytes without spacing: the widths follow SRS, and
 *   the 27 bits after them are not read; after its records a packet has five zero bytes per record. The modem sends
 *   one list with LTE (EN-DC) and one without (NR CA; empty if it has none). The byte after the packet's count gives
 *   the list's source: 0 RF, 1 PM, 2 PRUNE in every version; from version 12 also its kind: 3 RF_ENDC, 4 RF_NRCA,
 *   5 RF_NRDC. So NR-DC is a separate list only from version 12, by kind or within the NR CA numbering; older modems
 *   can't express it (a Snapdragon 888 puts mmWave only in EN-DC).
 *
 * A MIMO code enumerates the ways n carriers can have 1, 2 or 4 layers: n² is all with one layer, n² + k (k ≤ n) is k
 * carriers with two and the rest one, n² + n + k is k carriers with four and the rest two. So 2 is one carrier with
 * two layers, 3 one with four, 6 two with two, 7 four and two, 8 four and four, 12 three with two. Beyond those for
 * eight carriers, an X105's version 26 has codes for carriers with six receive antennas: 85 one carrier of six, 87 six
 * and four, 89 six and six (on n77, n78, n41 and n38), four layers each, [antennas].
 *
 * Layouts seen: LTE 40 and NR 7 on a Snapdragon 750G (X52; matches its UE Capability, MIMO included); LTE 41 and NR 8
 * on a Snapdragon 888 (X60); 0xB0CD 41 and 0xB826 14 on an SM8550; NR 23 on an SM8750 (not checked
 * against UE Capability; no record had more than six bands, so a 3- or 4-bit band count is unproven); NR 24 on an
 * SM8850; NR 26 on an X105 (SM8975), where only the six-antenna codes are new and the phone encrypts the log
 * ([hasNrVersion]); NR 21 (version 17's layout plus one zero byte per record) and NR 22 (23's) on an SM7635. In no list
 * seen: 15, 16 and 25 (laid out as 17), and 18–20, whose records start with 19 bytes, the band count in bits 6–9, and
 * take 11 bytes per band: version 17's fields, then a 16-bit band group; 18 has that group after the band number.
 *
 * NR version 8 has 40 bits before the bands: a pruned-out bit, simultaneous Rx/Tx in EN-DC and in CA, 3 bits muting
 * state, 3 power class, 4 envelope mask, the 12-bit combination number, 2 intra-band type, the 4-bit band count, 3
 * more. Width codes above 63 are not in [newWidths] but, for the versions that have them, in [newerWidths].
 *
 * In a version with a known layout a record is taken as written whatever its bands say (as many bands as its count,
 * including ones with a missing class or layers). A version without a known layout is accepted only where every band
 * of every record makes sense in the version 40 or 7 layout (a known band, a class matching the MIMO code's carriers)
 * and the records end exactly at the packet's end.
 *
 * UL Tx switching ([CaCombo.ulSwitched]): 2 bits of a record's head, bits 34–35 in versions 13–17, 21 and 25, 13–14 in
 * 18–20, 22–24 and 26.
 * Non-zero marks a switched row, not the switchedUL / dualUL / both option: on an SM8850, 3 means one UL carrier on
 * one band and two on the other (2T1T), 1 two and two (2T2T), matching its UE Capability's UplinkTxSwitch list.
 * Plain UL CA, single-band UL and EN-DC rows are 0.
 */
object CaCombos {
    const val LTE_LOG = 0xB0CD
    const val NR_LOG = 0xB826

    fun isCombos(code: Int): Boolean = code == LTE_LOG || code == NR_LOG

    private const val LTE_BANDS = 6
    private const val MAX_BANDS = 10
    private const val NR_HEADER = 11

    /**
     * List kinds in the 0xB826 packet header byte (version 12+; values 0–2 give only the source, and the kind shows in
     * the bands).
     */
    const val KIND_ENDC = 3
    const val KIND_NRCA = 4
    const val KIND_NRDC = 5

    /**
     * A 0xB0CD version's record layout: bytes before the bands ([counted]: the first is the band count, else six
     * bands), bytes per band, and the offsets after a band's 16-bit number of DL class and MIMO code, UL class and MIMO
     * code, and UL modulation (−1: absent). [plain]: the MIMO fields are each carrier's layers, not a code; [tail]:
     * bytes after a record's bands.
     */
    private class LteLayout(
        val head: Int, val band: Int, val counted: Boolean, val dlClass: Int, val dlCode: Int, val ulClass: Int, val ulCode: Int, val ulMod: Int,
        val plain: Boolean = false, val tail: Int = 0,
    )

    private val LTE_LAYOUTS = mapOf(
        24 to LteLayout(0, 4, false, 0, -1, 1, -1, -1),
        25 to LteLayout(0, 6, false, 1, 0, 3, 2, -1),
        32 to LteLayout(0, 6, false, 0, 1, 2, 3, -1, plain = true),
        40 to LteLayout(0, 7, false, 0, 1, 2, 3, 4),
        41 to LteLayout(1, 7, true, 0, 2, 1, 3, 4),
    )

    /**
     * UL carrier modulations from the modem's code (the Snapdragon 750G writes 2 for every single UL carrier and 5 for
     * a 3C, both 256-QAM): 1 one carrier at 64-QAM, 2 at 256; 3–5 two carriers with none, one or both at 256; 6–9
     * three with none to all three. A one-carrier code given for more (a one-bit field per band) applies to all.
     * Empty for 0 or an unknown code.
     */
    fun qams(code: Int, carriers: Int): List<Int> {
        if (carriers <= 0) return emptyList()
        val (many, high) = when (code) {
            1, 2 -> 1 to code - 1
            in 3..5 -> 2 to code - 3
            in 6..9 -> 3 to code - 6
            else -> return emptyList()
        }
        val said = List(high) { 256 } + List(many - high) { 64 }
        return when {
            said.size == carriers -> said
            said.distinct().size == 1 -> List(carriers) { said[0] }
            else -> List(carriers) { said.getOrElse(it) { said.last() } }
        }
    }

    /**
     * A 0xB826 version's bit layout: bits before a record's bands and where the band count sits in them, bits per
     * band, then the widths of the band number, classes, MIMO codes and the bit before the UL class (the band number is
     * always followed by one NR bit), and of the fields after the UL MIMO code: UL modulation, SRS, subcarrier spacing
     * (0 bits: absent in this version) and the carrier bandwidth code (twice: DL, UL).
     */
    private class NrLayout(
        val head: Int, val band: Int, val countAt: Int, val countBits: Int, val bandBits: Int, val classBits: Int, val codeBits: Int, val ulTypeBits: Int,
        val modBits: Int, val srsBits: Int, val scsBits: Int, val widthBits: Int,
        /** Bit offset of the 2 UL Tx switching bits in a record's head (−1: absent); non-zero means switched. */
        val switchAt: Int = -1,
        /** Bits between a band's number and its NR bit (the band group, where a version keeps it there). */
        val groupBits: Int = 0,
    )

    private val NR_V7 = NrLayout(32, 80, 1, 7, 16, 7, 8, 1, 8, 8, 6, 5)
    private val NR_V8 = NrLayout(40, 64, 27, 4, 9, 5, 7, 0, 1, 4, 3, 5)
    private val NR_V10 = NrLayout(104, 64, 27, 4, 9, 5, 7, 0, 1, 4, 3, 6)
    private val NR_V17 = NrLayout(232, 72, 27, 4, 9, 5, 7, 0, 1, 4, 3, 7, switchAt = 34)
    private val NR_V20 = NrLayout(152, 88, 6, 4, 9, 5, 7, 0, 1, 4, 3, 7, switchAt = 13)
    private val NR_V23 = NrLayout(120, 80, 6, 4, 9, 5, 7, 0, 1, 4, 0, 7, switchAt = 13)

    /** Version 4 onwards; older packets start differently (no total and first number). */
    private val NR_LAYOUTS = mapOf(
        4 to NrLayout(8, 80, 1, 7, 16, 7, 8, 1, 8, 8, 6, 5),
        5 to NrLayout(8, 80, 1, 7, 16, 7, 8, 1, 8, 8, 6, 5),
        6 to NrLayout(16, 80, 1, 7, 16, 7, 8, 1, 8, 8, 6, 5),
        7 to NR_V7,
        8 to NR_V8,
        9 to NrLayout(104, 64, 27, 4, 9, 5, 7, 0, 1, 4, 3, 5),
        10 to NR_V10,
        11 to NR_V10,
        12 to NR_V10,
        13 to NrLayout(104, 64, 27, 4, 9, 5, 7, 0, 1, 4, 3, 6, switchAt = 34),
        14 to NrLayout(232, 64, 27, 4, 9, 5, 7, 0, 1, 4, 3, 6, switchAt = 34),
        15 to NR_V17,
        16 to NR_V17,
        17 to NR_V17,
        18 to NrLayout(152, 88, 6, 4, 9, 5, 7, 0, 1, 4, 3, 7, switchAt = 13, groupBits = 16),
        19 to NR_V20,
        20 to NR_V20,
        21 to NR_V17,
        22 to NR_V23,
        23 to NR_V23,
        24 to NR_V23,
        25 to NR_V17,
        26 to NR_V23,
    )

    private fun times(mhz: Int, carriers: Int) = List(carriers) { mhz }

    /**
     * Bandwidths per code in versions 6 and 7, table with 10 MHz ([OldWidths.TEN]), MHz per carrier. Single widths are
     * 3GPP's (5, 10, 15, 20, 25, 30, 40, 50, 60, 80, 100) from code 5 on. Fits the Snapdragon 750G's list and two
     * others; other modems of these versions use [withoutTenWidths].
     */
    private val oldWidths: Map<Int, List<Int>> = buildMap {
        for (carriers in 2..5) put(carriers - 1, times(20, carriers))
        listOf(5, 10, 15, 20, 25, 30, 40, 50, 60, 80, 100).forEachIndexed { index, mhz -> put(5 + index, listOf(mhz)) }
        for (carriers in 2..5) put(14 + carriers, times(50, carriers))
        put(20, listOf(100, 60))
        for (carriers in 2..8) put(19 + carriers, times(100, carriers))
    }

    /**
     * The other table for versions 6 and 7, used by most lists: [oldWidths] without 10 MHz, every code from 6 on one
     * less (6 is 15 MHz, 14 is 100, 15–18 carriers of 50, 19 is 100 and 60, 20–26 carriers of 100).
     */
    private val withoutTenWidths: Map<Int, List<Int>> = buildMap {
        for ((code, mhz) in oldWidths) if (code <= 5) put(code, mhz) else if (code >= 7) put(code - 1, mhz)
    }

    /** Bandwidths per code from version 8 on. */
    private val newWidths: Map<Int, List<Int>> = buildMap {
        listOf(5, 10, 15, 20).forEachIndexed { index, mhz -> put(1 + index, listOf(mhz)) }
        for (carriers in 2..5) put(3 + carriers, times(20, carriers))
        listOf(25, 30, 40, 50).forEachIndexed { index, mhz -> put(9 + index, listOf(mhz)) }
        for (carriers in 2..5) put(11 + carriers, times(50, carriers))
        listOf(60, 70, 80, 90, 100).forEachIndexed { index, mhz -> put(17 + index, listOf(mhz)) }
        put(22, listOf(100, 60))
        for (carriers in 2..8) put(21 + carriers, times(100, carriers))
        put(30, listOf(40, 40)); put(31, listOf(60, 40)); put(32, listOf(100, 40))
        for (carriers in 1..4) put(32 + carriers, times(200, carriers))
        put(37, listOf(10, 10)); put(38, listOf(25, 25)); put(39, listOf(40, 10)); put(40, listOf(40, 20)); put(41, listOf(35))
        put(42, listOf(30, 20)); put(43, listOf(60, 60)); put(44, listOf(30, 30)); put(45, listOf(45)); put(46, listOf(50, 5))
        put(47, listOf(50, 10)); put(48, listOf(50, 15)); put(49, listOf(50, 20)); put(50, listOf(40, 15)); put(51, listOf(15, 15))
        put(52, listOf(30, 25)); put(53, listOf(20, 10)); put(54, listOf(20, 15)); put(55, listOf(5, 5)); put(56, listOf(80, 80))
        put(57, listOf(80, 20)); put(58, listOf(40, 30)); put(59, listOf(100, 90)); put(60, listOf(30, 10)); put(61, listOf(100, 20))
        put(62, listOf(80, 40)); put(63, listOf(50, 40))
    }

    /**
     * [newWidths] plus two codes in versions 17–20, 22–24 and 26: 64 is 100 and 50 MHz, 65 is 100 and 80 (a version 17
     * list's n78C rows beside n40A always total 200 MHz). The other versions' own tables end at 63; version 21 writes
     * 64–66 without a 100 MHz carrier, so they leave them unread ([nr]).
     */
    private val newerWidths: Map<Int, List<Int>> = newWidths + mapOf(64 to listOf(100, 50), 65 to listOf(100, 80))

    /** Part of the LTE list; [last]: the list ends with it (not full). */
    class LtePart(val version: Int, val combos: List<CaCombo>, val last: Boolean)

    /**
     * Part of an NR list: [count] records from number [start] of the list's [total], and the list kind ([kind],
     * [KIND_NRDC] for NR-DC). [combos] are the records with a band to show, fewer than [count] where the modem wrote
     * empty ones.
     */
    class NrPart(val version: Int, val total: Int, val start: Int, val count: Int, val kind: Int, val combos: List<CaCombo>)

    /**
     * MIMO codes for carriers with more than four receive antennas, antennas per carrier, highest first: six (X105
     * 0xB826 version 26) and eight (81, in a version 17 list next to 85 on n77, n78 and n41). Codes 82–84, 86 and 88
     * are in no list seen; 86 and 88 are 82 and 87 with the carriers the other way round. Six antennas carry four
     * layers: NR has no six-layer capability (38.331 maxNumberMIMO-LayersPDSCH is two, four or eight), the phone's UE
     * Capability says four on every such band, and it sounds them as four (SRS t1r4, t2r4). Eight are also taken as
     * four, as no UE Capability has said otherwise yet.
     */
    private val MANY_RX = mapOf(
        81 to listOf(8), 82 to listOf(8, 4), 83 to listOf(8, 4, 4), 84 to listOf(8, 8), 85 to listOf(6), 86 to listOf(8, 4),
        87 to listOf(6, 4), 88 to listOf(6, 4), 89 to listOf(6, 6),
    )

    /** [MANY_RX] of 0xB826 version 19, which numbers the codes from 84 on its own way. */
    private val MANY_RX_19 = MANY_RX.filterKeys { it <= 83 } + mapOf(84 to listOf(6), 85 to listOf(6, 4), 86 to listOf(8, 8))

    /**
     * Receive antennas per carrier for a MIMO code of a 0xB826 [version] (0: any but 19) where they exceed its layers;
     * empty for any other code.
     */
    fun antennas(code: Int, version: Int = 0): List<Int> = (if (version == 19) MANY_RX_19 else MANY_RX)[code].orEmpty()

    /** Per-carrier layers for a MIMO code, highest first; empty for 0 (not given). [version]: as in [antennas]. */
    fun layers(code: Int, version: Int = 0): List<Int> {
        if (code <= 0) return emptyList()
        antennas(code, version).takeIf { it.isNotEmpty() }?.let { many -> return many.map { minOf(it, 4) } }
        val n = sqrt(code.toDouble()).toInt().let { if ((it + 1) * (it + 1) <= code) it + 1 else it }
        val k = code - n * n
        return when {
            k == 0 -> List(n) { 1 }
            k <= n -> List(k) { 2 } + List(n - k) { 1 }
            else -> List(k - n) { 4 } + List(2 * n - k) { 2 }
        }
    }

    /** Carriers an LTE bandwidth class aggregates (36.101 table 5.6A-1: B and C two, D three…). */
    private fun lteCarriers(cls: Int): Int = when (cls) {
        1 -> 1
        2, 3 -> 2
        else -> cls - 1
    }

    private fun letter(cls: Int): Char = 'A' + (cls - 1)

    private fun order(payload: ByteArray): ByteBuffer = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN)

    /**
     * Part of the LTE list (0xB0CD payload after the log header); null if the layout doesn't match. Some modems write
     * a newer version than their records use (41 over records of 40, 40 over 32, 32 over 24, 24 over an older one),
     * so a packet that doesn't parse in its own version is tried in earlier ones, accepted only where its records fill
     * it to the byte.
     */
    fun lte(payload: ByteArray): LtePart? {
        if (payload.size < 2) return null
        val version = payload[0].toInt() and 0xFF
        val known = LTE_LAYOUTS[version]
        lteAs(payload, version, known ?: LTE_LAYOUTS.getValue(40), wide = known == null || version <= 40, exact = known == null)?.let { return it }
        if (known == null) return null
        var older = LTE_OLDER[version]
        while (older != null) {
            lteAs(payload, version, LTE_LAYOUTS[older] ?: LTE_PRE_24, wide = true, exact = true)?.let { return it }
            older = LTE_OLDER[older]
        }
        return null
    }

    /** The previous 0xB0CD version, for packets claiming a newer one ([lte]); 0: the one before 24. */
    private val LTE_OLDER = mapOf(41 to 40, 40 to 32, 32 to 24, 24 to 0)

    /** The version before 24: version 24's bands plus two bytes after each record. */
    private val LTE_PRE_24 = LteLayout(0, 4, false, 0, -1, 1, -1, -1, tail = 2)

    /**
     * Reads [payload] in [layout]: [wide] for a 16-bit count (up to version 40); [exact] accepts only records filling
     * the packet to the byte (for a layout not the packet's own).
     */
    private fun lteAs(payload: ByteArray, version: Int, layout: LteLayout, wide: Boolean, exact: Boolean): LtePart? {
        if (wide && payload.size < 3) return null
        val count = if (wide) (payload[1].toInt() and 0xFF) or ((payload[2].toInt() and 0xFF) shl 8) else payload[1].toInt() and 0xFF
        var o = if (wide) 3 else 2
        // Fixed-size records fill every packet but the last.
        val record = layout.head + LTE_BANDS * layout.band + layout.tail
        val capacity = (payload.size - o) / record
        if (!layout.counted && (count > capacity || (exact && (payload.size - o) % record != 0))) return null
        val combos = ArrayList<CaCombo>(count)
        repeat(count) {
            val many = if (layout.counted) (if (o < payload.size) payload[o].toInt() and 0xFF else return null) else LTE_BANDS
            val first = o + layout.head
            if (many !in 1..MAX_BANDS || first + many * layout.band > payload.size) return null
            val bands = ArrayList<ComboBand>(many)
            for (slot in 0 until many) {
                val at = first + slot * layout.band
                val band = (payload[at].toInt() and 0xFF) or ((payload[at + 1].toInt() and 0xFF) shl 8)
                if (band == 0) continue
                // −1: field absent in this version.
                fun field(index: Int) = if (index < 0) -1 else payload[at + 2 + index].toInt() and 0xFF
                val mod = if (layout.ulMod >= 0) field(layout.ulMod) else 0
                bands += lteBand(band, field(layout.dlClass), field(layout.dlCode), field(layout.ulClass), field(layout.ulCode), mod, layout.plain) ?: return null
            }
            if (bands.isEmpty()) return null
            combos += CaCombo(bands)
            o = first + many * layout.band + layout.tail
        }
        return LtePart(version, combos, last = !layout.counted && count < capacity)
    }

    private fun lteBand(band: Int, dlClass: Int, dlCode: Int, said: Int, ulCode: Int, ulMod: Int, plain: Boolean): ComboBand? {
        // Band 30 in version 41 lists (Snapdragon 888, SM8550): its UL class is always 0, yet some records have the UL
        // MIMO code (1) and modulation (2), and exactly in those no other band has an uplink: the variant that
        // transmits on band 30 (the same DL is listed again with UL elsewhere). Read as one class A carrier, as the
        // code says; otherwise the combination would have no uplink at all.
        val ulClass = if (said == 0 && ulCode > 0 && (plain || layers(ulCode).size == 1)) 1 else said
        if (band > 256 || dlClass !in 1..6 || ulClass > 6) return null
        // Version 32 gives one layer count per carrier of the band (as a code, a 2 on a 3C would be one carrier).
        // Version 24 has no MIMO fields: the carriers are there, layers unknown (0).
        fun said(code: Int, cls: Int) = when {
            code < 0 -> List(lteCarriers(cls)) { 0 }
            !plain -> layers(code)
            code in 1..8 -> List(lteCarriers(cls)) { code }
            else -> emptyList()
        }
        val down = said(dlCode, dlClass)
        if (down.size != lteCarriers(dlClass)) return null
        val up = if (ulClass == 0) emptyList() else said(ulCode, ulClass)
        if (ulClass != 0 && up.size != lteCarriers(ulClass)) return null
        return ComboBand(band, nr = false, letter(dlClass), down, if (ulClass == 0) null else letter(ulClass), up, ulQam = qams(ulMod, up.size))
    }

    /** [width] bits from bit [at] of [bytes], lowest bit of a byte first. */
    private fun bits(bytes: ByteArray, at: Int, width: Int): Int {
        var value = 0
        for (index in 0 until width) {
            val bit = at + index
            if ((bytes[bit ushr 3].toInt() ushr (bit and 7)) and 1 == 1) value = value or (1 shl index)
        }
        return value
    }

    /**
     * The 0xB826 packet header (version 4+) as an [NrPart] without combinations, whether or not the records parse.
     * Null if too short or not such a packet.
     */
    fun nrHead(payload: ByteArray): NrPart? {
        if (payload.size < NR_HEADER) return null
        val buffer = order(payload)
        val version = buffer.getInt(0)
        val total = buffer.getShort(4).toInt() and 0xFFFF
        val start = buffer.getShort(6).toInt() and 0xFFFF
        val count = buffer.getShort(8).toInt() and 0xFFFF
        if (start + count > total || version !in 1..0xFFFF) return null
        return NrPart(version, total, start, count, payload[10].toInt() and 0xFF, emptyList())
    }

    /**
     * Whether a 0xB826 packet starts with a plausible version ([u16] under 64, then [u16] under 16), the helper's test
     * for a log that arrived as an async packet. An X105 (SM8975) encrypts the log, so its first bytes
     * are random ("Unsupported log version: 0xB826 v-949683805, …") and the packet is no list of an unknown version.
     * The helper (efira-65 on) drops these; lists saved by older helpers may still contain them.
     */
    fun hasNrVersion(payload: ByteArray): Boolean {
        if (payload.size < 4) return false
        fun at(index: Int) = payload[index].toInt() and 0xFF
        return at(0) < 64 && at(1) == 0 && at(2) < 16 && at(3) == 0
    }

    /**
     * The width table a version 6 or 7 modem uses (a list's codes reveal it, [oldTableOf]): [TEN], 3GPP widths from
     * code 5, including 10 MHz ([oldWidths]: Snapdragon 750G); [WITHOUT_TEN], without 10, every later code one less
     * ([withoutTenWidths]: most lists of these versions).
     */
    enum class OldWidths { TEN, WITHOUT_TEN }

    /** A 0xB826 record band's fields as written. */
    private class NrFields(
        val band: Int, val nr: Boolean, val dlClass: Int, val dlCode: Int, val ulClass: Int, val ulCode: Int,
        val mod: Int, val spacing: Int, val width: Int, val ulWidth: Int,
    )

    /** A record of 0xB826 as written: its bands' fields and whether its uplink is switched. */
    private class NrRecord(val bands: List<NrFields>, val switched: Boolean)

    /** The records of an NR packet in [layout]; null if they run past it. */
    private fun nrRecords(payload: ByteArray, count: Int, layout: NrLayout, known: Boolean): List<NrRecord>? {
        val size = payload.size * 8
        var at = NR_HEADER * 8
        val records = ArrayList<NrRecord>(count)
        repeat(count) {
            if (at + layout.head > size) return null
            val many = bits(payload, at + layout.countAt, layout.countBits)
            val switched = known && layout.switchAt >= 0 && bits(payload, at + layout.switchAt, 2) != 0
            val first = at + layout.head
            // A known layout's band count is trusted (flagship mmWave rows exceed ten bands); a guess must be likely.
            if ((!known && many !in 1..MAX_BANDS) || first + many * layout.band > size) return null
            val bands = ArrayList<NrFields>(many)
            for (slot in 0 until many) {
                var o = first + slot * layout.band
                fun take(width: Int): Int = bits(payload, o, width).also { o += width }
                val band = take(layout.bandBits)
                take(layout.groupBits)
                val nr = take(1) == 1
                val dlClass = take(layout.classBits)
                val dlCode = take(layout.codeBits)
                take(layout.ulTypeBits)
                val ulClass = take(layout.classBits)
                val ulCode = take(layout.codeBits)
                val mod = take(layout.modBits)
                take(layout.srsBits)
                val spacing = take(layout.scsBits)
                val width = take(layout.widthBits)
                bands += NrFields(band, nr, dlClass, dlCode, ulClass, ulCode, mod, spacing, width, take(layout.widthBits))
            }
            records += NrRecord(bands, switched)
            at = first + many * layout.band
        }
        // Guessed version: the layout must end exactly where the packet does.
        if (!known && at != size) return null
        return records
    }

    /**
     * The width table a version 6 or 7 packet uses, where its codes tell: a code on a single-carrier band that means
     * one carrier in one table and several in the other (15: one of 100 MHz with 10 in the table, two of 50
     * without), an LTE carrier at 8 (20 MHz with 10; 25, too wide for LTE, without) or 7 (20 without), or a single
     * n41, n77, n78, n79 or mmWave carrier at 14 (100 MHz without 10). Every list of these versions seen, the
     * Snapdragon 750G's included, leans one way throughout. Null for another version or nothing to go by (few bands,
     * empty).
     */
    fun oldTableOf(payload: ByteArray): OldWidths? {
        val head = nrHead(payload) ?: return null
        if (head.version != 6 && head.version != 7) return null
        val records = nrRecords(payload, head.count, NR_LAYOUTS.getValue(head.version), known = true) ?: return null
        var ten = 0
        var withoutTen = 0
        for (fields in records.flatMap { it.bands }) {
            val carriers = layers(fields.dlCode).size
            if (fields.band == 0 || carriers == 0 || fields.width == 0) continue
            val withTen = oldWidths[fields.width]?.size == carriers
            val without = withoutTenWidths[fields.width]?.size == carriers
            if (withTen && !without) ten++ else if (without && !withTen) withoutTen++
            if (carriers != 1) continue
            if (!fields.nr && fields.width == 8) ten++
            if (!fields.nr && fields.width == 7) withoutTen++
            if (fields.nr && fields.width == 14 && (fields.band in HUNDRED_MHZ || fields.band >= 257)) withoutTen++
        }
        return if (ten > withoutTen) OldWidths.TEN else if (withoutTen > ten) OldWidths.WITHOUT_TEN else null
    }

    /** NR bands every 5G modem runs at 100 MHz (a single carrier at 14 is 100 MHz in the table without 10). */
    private val HUNDRED_MHZ = setOf(41, 77, 78, 79)

    /**
     * Part of an NR list (0xB826 payload after the log header); null if the layout doesn't match. [old]: the version
     * 6 or 7 width table where the packet itself doesn't tell ([oldTableOf]; other packets of the list may), else the
     * one without 10 MHz.
     */
    fun nr(payload: ByteArray, old: OldWidths? = null): NrPart? {
        val head = nrHead(payload) ?: return null
        val version = head.version
        val count = head.count
        val known = NR_LAYOUTS[version]
        val layout = known ?: NR_V7
        val records = nrRecords(payload, count, layout, known != null) ?: return null
        // A guessed layout says nothing reliable about the fields after the MIMO codes.
        val widths = when {
            known == null -> emptyMap()
            version in 17..20 || version in 22..24 || version == 26 -> newerWidths
            version >= 8 -> newWidths
            version < 6 -> emptyMap()
            (oldTableOf(payload) ?: old ?: OldWidths.WITHOUT_TEN) == OldWidths.WITHOUT_TEN -> withoutTenWidths
            else -> oldWidths
        }
        val combos = ArrayList<CaCombo>(count)
        for (record in records) {
            val bands = ArrayList<ComboBand>(record.bands.size)
            for (f in record.bands) {
                // Skip an empty band and one marked as such (214).
                if (f.band == 0 || f.band == 214) continue
                val read = if (known != null) nrBandAsSaid(f, version) else nrBand(f.band, f.nr, f.dlClass, f.dlCode, f.ulClass, f.ulCode) ?: return null
                // Bandwidth for NR carriers only: an LTE carrier is at most 20 MHz whatever the field says. Modulation:
                // from version 8 the field plus one (a single bit); none for a guessed layout.
                val qam = qams(if (known == null) 0 else if (version < 8) f.mod else f.mod + 1, read?.ulLayers?.size ?: 0)
                if (read != null) {
                    var kept = read.copy(ulQam = qam)
                    if (f.nr) {
                        // Versions 4 and 5 write the bandwidth in MHz as a 10-bit number spanning both code fields, the
                        // same for UL (version 4 lists: n41, n77, n78, n79 and mmWave 100, n12 15, FDD bands 20).
                        val plain = if (known != null && version < 6) (f.width or (f.ulWidth shl layout.widthBits)).takeIf { it > 0 }?.let(::listOf).orEmpty() else null
                        if (read.dlLayers.isNotEmpty()) kept = kept.copy(dlMhz = plain ?: widths[f.width].orEmpty())
                        if (read.ulLayers.isNotEmpty()) kept = kept.copy(ulMhz = plain ?: widths[f.ulWidth].orEmpty())
                        // Spacing as 15 × 2^(code − 1): 1 on FDD bands, 2 on n41/n77/n78/n79, 4 on mmWave in versions
                        // 8 and 14; likewise in the low 4 bits of the older layouts' 6-bit field in every version 4–7
                        // list (1, 2, 4; the upper 2 bits always 0).
                        val spacing = if (version >= 8) f.spacing else f.spacing and 0xF
                        if (known != null && spacing in 1..5) kept = kept.copy(scs = 15 shl (spacing - 1))
                    }
                    bands += kept
                }
            }
            if (bands.isEmpty() && known == null) return null
            // Switching needs at least two UL bands (the modem marks no other case).
            if (bands.isNotEmpty()) combos += CaCombo(bands, ulSwitched = record.switched && bands.count { it.ulLayers.isNotEmpty() } >= 2)
        }
        return NrPart(version, head.total, head.start, count, head.kind, combos)
    }

    private fun nrBand(band: Int, nr: Boolean, dlClass: Int, dlCode: Int, ulClass: Int, ulCode: Int): ComboBand? {
        if ((!nr && band > 256) || (nr && band > 1024) || dlClass !in 1..26 || ulClass > 26) return null
        val down = layers(dlCode)
        if (down.isEmpty() || (!nr && down.size != lteCarriers(dlClass))) return null
        val up = if (ulClass == 0) emptyList() else layers(ulCode)
        return ComboBand(band, nr, letter(dlClass), down, if (ulClass == 0) null else letter(ulClass), up)
    }

    /** The class of [carriers] contiguous carriers where the modem named none (A, C, D, E…). */
    private fun classOf(carriers: Int): Char = if (carriers <= 1) 'A' else 'A' + carriers

    /**
     * A band of a known layout, taken as written, so nothing in a band rejects its packet. No class: the one implied
     * by the MIMO code's carriers. No DL carriers: the band is there for UL; neither: nothing to show (null).
     */
    private fun nrBandAsSaid(f: NrFields, version: Int): ComboBand? {
        val down = layers(f.dlCode, version)
        val up = layers(f.ulCode, version)
        if (down.isEmpty() && up.isEmpty()) return null
        fun name(cls: Int, carriers: Int): Char = if (cls in 1..26) letter(cls) else classOf(carriers)
        val ulLetter = if (up.isEmpty()) null else name(f.ulClass, up.size)
        return ComboBand(f.band, f.nr, if (down.isEmpty()) ulLetter ?: 'A' else name(f.dlClass, down.size), down, ulLetter, up, dlRx = antennas(f.dlCode, version))
    }
}

/**
 * What one SIM's modem last listed (or a Shannon modem's files hold): LTE CA, EN-DC, NR CA, NR-DC (null where that
 * list never arrived, empty where it arrived empty), the log versions seen, those not readable here, and the raw logs.
 */
class CaComboSet(
    val lte: List<CaCombo>?,
    val endc: List<CaCombo>?,
    val nrca: List<CaCombo>?,
    val lteVersion: Int?,
    val nrVersion: Int?,
    /** Logs with a layout not read here, as "0xB0CD v41". */
    val unknown: Set<String>,
    /** When the newest list arrived. */
    val at: Long,
    val raw: List<QcLogRaw>,
    /** Files the lists were read from (a Shannon modem's .binarypb); empty for a Qualcomm modem's logs. */
    val files: List<String> = emptyList(),
    /** Lists short of what the modem counted (packets lost on the way); empty if all are complete. */
    val partial: List<Partial> = emptyList(),
    /** When the newest part of an NR list (EN-DC, NR CA, NR-DC, or empty) arrived; 0 if never. */
    val nrAt: Long = 0,
    /**
     * NR-DC: NR bands in two cell groups (FR1 beside mmWave), the modem's own list. Only modems that name their lists
     * (0xB826 version 12+) have one; empty means the modem says it has none.
     */
    val nrdc: List<CaCombo>? = null,
) {
    /** A list as far as it arrived: [got] of the [total] records the modem counted. */
    class Partial(val name: String, val got: Int, val total: Int) {
        val missing: Int get() = total - got
    }

    val empty: Boolean get() = lte.isNullOrEmpty() && endc.isNullOrEmpty() && nrca.isNullOrEmpty() && nrdc.isNullOrEmpty()

    /** Records the modem counted in the EN-DC list that never arrived; 0 if complete. */
    val endcMissing: Int get() = partial.firstOrNull { it.name == ENDC }?.missing ?: 0

    /** The same for the NR CA list (together with NR-DC where the modem counts them as one). */
    val nrcaMissing: Int get() = partial.firstOrNull { it.name == NRCA || it.name == NRCA_NRDC }?.missing ?: 0

    companion object {
        const val ENDC = "EN-DC"
        const val NRCA = "NR CA"
        const val NRDC = "NR-DC"
        const val NRCA_NRDC = "NR CA + NR-DC"

        /**
         * A list ready for display: each combination's bands in one order ([CaCombo.ordered]), duplicates (same bands,
         * classes, layers, widths and uplink; other differences are ignored) once, all in [CaCombo.LIST_ORDER].
         */
        fun tidy(combos: List<CaCombo>): List<CaCombo> = combos.mapTo(LinkedHashSet()) { it.ordered() }.sortedWith(CaCombo.LIST_ORDER)

        /**
         * Builds the lists from raw logs in arrival order: each list is assembled from its parts, and a newer one of a
         * kind replaces the previous (the modem repeats them several times per attach). An NR list need not arrive
         * complete: its parts carry their position, so one that lost packets is kept as far as it got, filled in from
         * other repeats of the same list, and reports what is still missing ([CaComboSet.partial]).
         */
        fun of(raws: List<QcLogRaw>): CaComboSet? {
            var lte: List<CaCombo>? = null
            var lteVersion: Int? = null
            var lteRaw: List<QcLogRaw> = emptyList()
            val lteParts = ArrayList<CaCombo>()
            val lteGot = ArrayList<QcLogRaw>()
            var lteFirst: List<CaCombo>? = null
            var lteAt = 0L
            // Packets of the incoming list; one arriving twice means the list is being repeated.
            val lteSeen = HashSet<List<CaCombo>>()
            var nrVersion: Int? = null
            var nrAt = 0L
            // NR lists kept by name, the one still arriving, and an empty list (the modem's NR CA where it has none).
            val kept = HashMap<String, NrList>()
            var run: NrList? = null
            var runLast = -1
            var emptyRaw: QcLogRaw? = null
            // The modem's own empty NR-DC list: it has none (only modems that name their lists send it).
            var noNrdc: QcLogRaw? = null
            // Unreadable logs are kept for sharing (only the newest few: the modem repeats itself).
            val unread = ArrayDeque<QcLogRaw>()
            var lteReadAt = 0L
            var at = 0L

            fun notRead(raw: QcLogRaw) {
                unread += raw
                if (unread.size > UNKNOWN_KEPT) unread.removeFirst()
            }

            fun closeLte() {
                if (lteParts.isNotEmpty()) {
                    lte = lteParts.toList()
                    lteRaw = lteGot.toList()
                }
                lteParts.clear()
                lteGot.clear()
                lteSeen.clear()
                lteFirst = null
            }

            // One repeat of an NR list is complete: it is NR-DC if its packets say so, else EN-DC if it has LTE, else
            // NR CA, and it merges with what earlier repeats of that list left (several per attach).
            fun closeRun() {
                val told = run ?: return
                run = null
                runLast = -1
                if (told.parts.isEmpty()) return
                val name = when {
                    told.kind == CaCombos.KIND_NRDC -> NRDC
                    told.parts.values.any { part -> part.combos.any { it.hasLte } } -> ENDC
                    else -> NRCA
                }
                kept[name] = told.over(kept[name])
                if (name == NRDC) noNrdc = null
            }

            // The width table of a version 6 or 7 NR list, where some packets tell; the others follow it.
            val oldTable = raws.asSequence().filter { it.code == CaCombos.NR_LOG }.mapNotNull { CaCombos.oldTableOf(it.payload) }
                .groupingBy { it }.eachCount().maxByOrNull { it.value }?.key

            for (raw in raws) {
                when (raw.code) {
                    CaCombos.LTE_LOG -> {
                        val part = CaCombos.lte(raw.payload)
                        if (part == null) {
                            notRead(raw)
                            continue
                        }
                        lteReadAt = maxOf(lteReadAt, raw.at)
                        // A list that filled a packet ends only when the next starts a while later, or when the modem
                        // restarts the same list (version 41 doesn't mark the last packet).
                        val again = part.combos.isNotEmpty() && part.combos == lteFirst
                        if (lteParts.isNotEmpty() && (raw.at - lteAt > PAUSE_MS || again)) closeLte()
                        if (lteGot.isEmpty()) lteFirst = part.combos
                        lteAt = raw.at
                        lteVersion = part.version
                        at = maxOf(at, raw.at)
                        // A packet already in the list: the list is being repeated and the repeat's first packet was
                        // lost (nothing else marks a version 41 restart). Counted once.
                        if (part.combos.isNotEmpty() && !lteSeen.add(part.combos)) continue
                        lteParts += part.combos
                        lteGot += raw
                        if (part.last) closeLte()
                    }
                    CaCombos.NR_LOG -> {
                        val part = CaCombos.nr(raw.payload, oldTable)
                        if (part == null) {
                            // Encrypted (no version at the start): not an unknown-version list, nothing to share.
                            if (CaCombos.hasNrVersion(raw.payload)) notRead(raw)
                            continue
                        }
                        nrVersion = part.version
                        at = maxOf(at, raw.at)
                        nrAt = maxOf(nrAt, raw.at)
                        if (part.total == 0) {
                            closeRun()
                            when (part.kind) {
                                // The modem's NR-DC list is now empty, whatever it held before.
                                CaCombos.KIND_NRDC -> {
                                    noNrdc = raw
                                    kept.remove(NRDC)
                                }
                                // An empty EN-DC list says nothing of NR CA.
                                CaCombos.KIND_ENDC -> Unit
                                else -> emptyRaw = raw
                            }
                            continue
                        }
                        // Parts of one repeat arrive in order; one that doesn't follow (the list restarting, another
                        // list) starts the next. A lost part leaves a gap, not a new list.
                        val told = run
                        if (told == null || told.total != part.total || told.kind != part.kind || part.start <= runLast) {
                            closeRun()
                            run = NrList(part.total, part.kind)
                        }
                        run?.parts?.put(part.start, NrList.Part(part.count, part.combos, raw))
                        runLast = part.start
                    }
                }
            }
            closeRun()
            // The modem repeats a list several times per attach: an incoming list that so far matches the start of the
            // previous one is that list again, which stays whole meanwhile instead of restarting from 100.
            val before = lte
            if (before != null && lteParts.size < before.size && before.subList(0, lteParts.size) == lteParts) {
                lteParts.clear()
                lteGot.clear()
            }
            closeLte()
            val endcList = kept[ENDC]
            val nrcaList = kept[NRCA]
            val nrdcList = kept[NRDC]
            // The modem's empty list is its NR CA list when it has none (EN-DC is never empty alongside NR).
            val nrca = nrcaList?.combos() ?: emptyRaw?.let { emptyList<CaCombo>() }
            val nrcaRaw = nrcaList?.raw() ?: listOfNotNull(emptyRaw)
            // An unread log no longer matters once the lists made up for it: the same NR list part has since arrived
            // complete (a truncated packet stays on disk beside the complete list), or lists of its log code were read
            // well after it.
            unread.removeAll { raw ->
                if (raw.code == CaCombos.LTE_LOG) return@removeAll raw.at + STALE_MS < lteReadAt
                if (raw.at + STALE_MS < nrAt) return@removeAll true
                val head = CaCombos.nrHead(raw.payload) ?: return@removeAll false
                kept.values.any { it.total == head.total && it.parts[head.start]?.count == head.count }
            }
            val unknown = unread.mapTo(LinkedHashSet()) { raw ->
                if (raw.code == CaCombos.LTE_LOG) "0xB0CD v${raw.payload.firstOrNull()?.toInt()?.and(0xFF)}"
                else "0xB826 v${if (raw.payload.size >= 4) ByteBuffer.wrap(raw.payload).order(ByteOrder.LITTLE_ENDIAN).getInt(0) else -1}"
            }
            if (lte == null && kept.isEmpty() && nrca == null && noNrdc == null && unread.isEmpty()) return null
            if (unread.isNotEmpty()) at = maxOf(at, unread.maxOf { it.at })
            val partial = ArrayList<Partial>()
            endcList?.let { if (it.got() < it.total) partial += Partial(ENDC, it.got(), it.total) }
            if (nrcaList != null && nrdcList != null && nrcaList.total == nrdcList.total && !nrcaList.overlaps(nrdcList)) {
                // One numbering for both: NR-DC packets continue where NR CA ones end.
                val got = nrcaList.got() + nrdcList.got()
                if (got < nrcaList.total) partial += Partial(NRCA_NRDC, got, nrcaList.total)
            } else {
                nrcaList?.let { if (it.got() < it.total) partial += Partial(NRCA, it.got(), it.total) }
                nrdcList?.let { if (it.got() < it.total) partial += Partial(NRDC, it.got(), it.total) }
            }
            return CaComboSet(
                lte?.let(::tidy), endcList?.combos()?.let(::tidy), nrca?.let(::tidy), lteVersion, nrVersion, unknown, at,
                lteRaw + endcList?.raw().orEmpty() + nrcaRaw + (nrdcList?.raw() ?: listOfNotNull(noNrdc)) + unread,
                partial = partial, nrAt = nrAt, nrdc = nrdcList?.combos()?.let(::tidy) ?: noNrdc?.let { emptyList() },
            )
        }

        /** Parts of one list further apart than this belong to two lists. */
        private const val PAUSE_MS = 5_000L
        private const val UNKNOWN_KEPT = 24

        /** An unread log this much older than readable lists of the same code belongs to an earlier attach. */
        private const val STALE_MS = 60_000L
    }

    /**
     * An NR list (0xB826) as far as it arrived: parts by their first record's number, of the [total] the modem says the
     * list has, and the kind its packets give ([kind]). A list missing packets is kept as far as it got and reports
     * how much is missing.
     */
    private class NrList(val total: Int, val kind: Int) {
        /** [count] records the packet held, [combos] of them with a band to show. */
        class Part(val count: Int, val combos: List<CaCombo>, val raw: QcLogRaw)

        val parts = java.util.TreeMap<Int, Part>()

        /**
         * This repeat of the list merged over what earlier repeats left ([kept]): the same list (same length, and the
         * same wherever both have a part) is filled in from them; a different one replaces them.
         */
        fun over(kept: NrList?): NrList {
            if (kept == null || kept.total != total || kept.kind != kind) return this
            if (parts.any { (start, part) -> kept.parts[start]?.let { it.combos != part.combos } == true }) return this
            for ((start, part) in kept.parts) if (start !in parts) parts[start] = part
            return this
        }

        /** Combinations of every part, in list order. */
        fun combos(): List<CaCombo> = parts.values.flatMap { it.combos }

        /** Records of the list received: what the parts cover, a record in two parts counted once. */
        fun got(): Int {
            var covered = 0
            var end = 0
            for ((start, part) in parts) {
                val from = maxOf(start, end)
                end = maxOf(end, start + part.count)
                covered += (end - from).coerceAtLeast(0)
            }
            return covered.coerceAtMost(total)
        }

        /** Whether a record number is in both lists: two separate lists, not two halves of one numbering. */
        fun overlaps(other: NrList): Boolean = parts.any { (start, part) ->
            other.parts.any { (theirs, their) -> start < theirs + their.count && theirs < start + part.count }
        }

        fun raw(): List<QcLogRaw> = parts.values.map { it.raw }
    }
}
