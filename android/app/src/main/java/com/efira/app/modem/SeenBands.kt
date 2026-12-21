package com.efira.app.modem

import android.content.Context
import com.efira.app.modem.qc.lteBandForEarfcn
import com.efira.app.modem.qc.nrBandForArfcn
import com.efira.app.modem.qc.wcdmaBandForUarfcn

/**
 * Bands this phone has been on (serving cells, carriers and measured neighbours from every reading and scan), kept
 * across runs. Without root Android doesn't say which bands the modem supports (the radio HAL accepts any band of the
 * standard), but a measured cell is on a supported band, so band lists put these first ([BandGroups]).
 *
 * Kept by [BandRegion] of the network they were heard on, so bands from a trip abroad don't stay at the top of lists at
 * home.
 */
class SeenBands(context: Context) {
    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    @Volatile
    private var known: Map<BandRegion, Map<BandFamily, Set<Int>>> = load()

    /** Region of the last serving cell with a network code; kept across runs, so [here] works before a reading. */
    @Volatile
    var region: BandRegion? = prefs.getString(REGION, null)?.let { name -> BandRegion.entries.firstOrNull { it.name == name } }
        private set

    fun of(region: BandRegion, family: BandFamily): Set<Int> = known[region]?.get(family).orEmpty()

    /** Bands seen in the region the phone is in ([region]); none before a serving cell gave its network code. */
    fun here(family: BandFamily): Set<Int> = region?.let { of(it, family) }.orEmpty()

    /** Cells of one reading: their region is a serving cell's (it becomes [region]), else the last one known. */
    fun add(cells: Collection<RadioCell>) {
        if (cells.isEmpty()) return
        val serving = regionOf(cells)
        if (serving != null && serving != region) {
            region = serving
            prefs.edit().putString(REGION, serving.name).apply()
        }
        add(cells, serving ?: region ?: return)
    }

    /** Cells heard in [region], such as a scanned network's; [SeenBands.region] stays. */
    fun add(cells: Collection<RadioCell>, region: BandRegion) {
        if (cells.isEmpty()) return
        val found = cells.mapNotNull(::bandOf).filter { (family, band) -> band !in of(region, family) }
        if (found.isEmpty()) return
        synchronized(this) {
            val before = known[region].orEmpty()
            val next = before.toMutableMap()
            for ((family, band) in found) next[family] = next[family].orEmpty() + band
            if (next == before) return
            known = known + (region to next)
            prefs.edit().apply { for ((family, bands) in next) putString(key(region, family), bands.sorted().joinToString(",")) }.apply()
        }
    }

    /** Keys named by the family alone held one set for every region: they are removed, and readings fill regions in. */
    private fun load(): Map<BandRegion, Map<BandFamily, Set<Int>>> {
        val old = FAMILIES.map { it.name }.filter(prefs::contains)
        if (old.isNotEmpty()) prefs.edit().apply { old.forEach(::remove) }.apply()
        return BandRegion.entries.associateWith { region ->
            FAMILIES.associateWith { family ->
                prefs.getString(key(region, family), null)?.split(',')?.mapNotNull { it.toIntOrNull() }?.toSet().orEmpty()
            }
        }
    }

    companion object {
        private const val PREFS = "seen_bands"
        private const val REGION = "region"
        private val FAMILIES = listOf(BandFamily.LTE, BandFamily.NR, BandFamily.WCDMA, BandFamily.GSM, BandFamily.CDMA)

        private fun key(region: BandRegion, family: BandFamily) = "${region.name}.${family.name}"

        /** Region of the first serving cell with a network code; neighbours often carry none. */
        fun regionOf(cells: Collection<RadioCell>): BandRegion? =
            cells.firstNotNullOfOrNull { cell -> cell.mcc?.takeIf { cell.role == CellRole.PRIMARY }?.toIntOrNull()?.let(BandRegion::of) }

        /** A cell's band number (GSM by MHz: 850, 900, 1800, 1900); null if the cell doesn't give one. */
        fun bandOf(cell: RadioCell): Pair<BandFamily, Int>? {
            val arfcn = cell.arfcn
            return when (cell.rat) {
                // An EARFCN maps to one band; the cell's band is used only without a channel.
                Rat.LTE -> (arfcn?.let(::lteBandForEarfcn) ?: cell.band)?.let { BandFamily.LTE to it }
                // NR bands overlap (n78 inside n77, n1 inside n65): take the most deployed band holding the channel.
                Rat.NR -> (arfcn?.let { nrBandForArfcn(it.toLong()) } ?: cell.band)?.let { BandFamily.NR to it }
                Rat.WCDMA -> (arfcn?.let(::wcdmaBandForUarfcn) ?: cell.band)?.let { BandFamily.WCDMA to it }
                Rat.GSM -> (gsmBand(arfcn, cell.mcc) ?: cell.band?.takeIf { it in GSM_BANDS })?.let { BandFamily.GSM to it }
                Rat.CDMA, Rat.EVDO -> cell.band?.let { BandFamily.CDMA to it }
            }
        }

        private val GSM_BANDS = setOf(850, 900, 1800, 1900)

        /** TS 45.005 §2: 512–810 is PCS 1900 in the Americas (MCC 3xx), DCS 1800 elsewhere. */
        private fun gsmBand(arfcn: Int?, mcc: String?): Int? = when (arfcn) {
            null -> null
            in 0..124, in 955..1023 -> 900
            in 128..251 -> 850
            in 512..810 -> if (mcc?.startsWith("3") == true) 1900 else 1800
            in 811..885 -> 1800
            else -> null
        }
    }
}
