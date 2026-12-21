package com.efira.app.modem.shizuku

import com.efira.app.modem.CellRole
import com.efira.app.modem.NetworkMode
import com.efira.app.modem.RadioCell
import com.efira.app.modem.Rat
import com.efira.app.modem.Reading
import com.efira.app.modem.SimRadio
import com.efira.app.modem.nrArfcnMhz
import com.efira.app.modem.ordered
import com.efira.app.modem.qc.DiagNrCarrier
import com.efira.app.modem.qc.DiagStats
import com.efira.app.modem.qc.nrBandsHolding
import com.efira.app.modem.qc.nrSsbSpacingsKhz
import com.efira.app.modem.qc.soleNrBand
import com.efira.app.modem.qc.toJson
import kotlin.math.abs

/**
 * Per-slot 5G NR serving parameters exposed by Qualcomm RIL system properties (`ril.5ginfo_<slot>.*`).
 * Values remain in Android's property service after an NR leg drops, so callers only apply them to an active NR leg.
 * [arfcn] is the SSB channel and [scsKhz] the SSB's subcarrier spacing (`nr_scs` is µ: 0 → 15 kHz). The `bandwidth`
 * property is not read: its unit is not known.
 */
data class RilNrInfo(
    val slot: Int,
    val arfcn: Int? = null,
    val pci: Int? = null,
    val band: Int? = null,
    val scsKhz: Int? = null,
    val endcAvailable: Boolean? = null,
    val restrictDcnr: Boolean? = null,
    val release15: Boolean? = null,
) {
    /** True when at least one radio parameter (beyond EN-DC capability flags) is populated. */
    val hasCellData: Boolean get() = arfcn != null || pci != null || band != null || scsKhz != null

    /** True when any property for this slot yielded a valid value. */
    val hasAny: Boolean get() = hasCellData || endcAvailable != null || restrictDcnr != null || release15 != null
}

/**
 * Reads Qualcomm RIL 5G properties (`getprop | grep 'ril.5ginfo_'`) as the shell user and fills missing NR-ARFCN,
 * PCI, band and SSB subcarrier spacing on active 5G SA/NSA cells.
 */
object ShellRilNr {
    const val COMMAND = "getprop | grep 'ril.5ginfo_'"

    private val LINE = Regex("""\[ril\.5ginfo_(\d+)\.([A-Za-z0-9_]+)]:\s*\[([^]]*)]""")
    private val NR_ARFCN_RANGE = 100_000..3_279_165

    /** Parses `getprop` output into per-slot [RilNrInfo] entries; slots with only empty/invalid values are omitted. */
    fun parse(text: String): Map<Int, RilNrInfo> {
        val rawBySlot = LinkedHashMap<Int, MutableMap<String, String>>()
        for (match in LINE.findAll(text)) {
            val slot = match.groupValues[1].toIntOrNull() ?: continue
            val key = match.groupValues[2].lowercase()
            val value = match.groupValues[3].trim()
            rawBySlot.getOrPut(slot) { LinkedHashMap() }[key] = value
        }
        val out = LinkedHashMap<Int, RilNrInfo>()
        for ((slot, fields) in rawBySlot) {
            val arfcn = positiveInt(fields["nr_arfcn"])?.takeIf { it in NR_ARFCN_RANGE }
            val pci = nonNegativeInt(fields["nr_pci"])?.takeIf { it in 0..1007 }
            // The band value's meaning is not certain: kept only when the channel lies in that band.
            val band = parseBand(fields["band"])?.takeIf { arfcn != null && it in nrBandsHolding(arfcn.toLong()) }
            val scsKhz = parseScsKhz(fields["nr_scs"], arfcn, band)
            val info = RilNrInfo(
                slot = slot,
                arfcn = arfcn,
                pci = pci,
                band = band,
                scsKhz = scsKhz,
                endcAvailable = parseFlag(fields["endc_available"]),
                restrictDcnr = parseFlag(fields["restrict_dcnr"]),
                release15 = parseFlag(fields["r15"]),
            )
            if (info.hasAny) out[slot] = info
        }
        return out
    }

    /**
     * Enriches active NR legs in [reading] with matching [bySlot] entries. Never promotes pure LTE to 5G NSA or adds
     * an NR cell when Android does not report an active NR connection, avoiding stale property values after release.
     */
    fun mergeInto(reading: Reading.Cells, bySlot: Map<Int, RilNrInfo>): Reading.Cells {
        if (bySlot.isEmpty()) return reading
        var changed = false
        var statsMap: MutableMap<Int, String>? = null
        val sims = reading.snapshot.sims.map { sim ->
            val info = bySlot[sim.slot]?.takeIf { it.hasCellData } ?: return@map sim
            val merged = sim.withRilNr(info)
            if (merged === sim) return@map sim
            changed = true
            if (merged.diag != null && merged.diag != sim.diag) {
                val map = statsMap ?: reading.stats.toMutableMap().also { statsMap = it }
                map[sim.slot] = merged.diag.toJson().toString()
            }
            merged
        }
        if (!changed) return reading
        return reading.copy(
            snapshot = reading.snapshot.copy(sims = sims),
            stats = statsMap ?: reading.stats,
        )
    }

    /** One-line summary for checks and the debug archive; null when no slot carries NR cell parameters. */
    fun describe(bySlot: Map<Int, RilNrInfo>): String? {
        val parts = bySlot.entries.sortedBy { it.key }.mapNotNull { (_, info) ->
            if (!info.hasCellData) return@mapNotNull null
            val pieces = ArrayList<String>(3)
            (info.band ?: info.arfcn?.let { soleNrBand(it.toLong()) })?.let { pieces += "n$it" }
            info.scsKhz?.let { pieces += "$it kHz" }
            if (pieces.isEmpty()) info.arfcn?.let { pieces += "ARFCN $it" }
            pieces.takeIf { it.isNotEmpty() }?.joinToString(" ")
        }
        return if (parts.isEmpty()) null else "RIL 5G: ${parts.joinToString(", ")}"
    }

    private fun SimRadio.withRilNr(info: RilNrInfo): SimRadio {
        val serving = primary
        val activeNr = mode == NetworkMode.NR_SA ||
            mode == NetworkMode.NR_NSA ||
            cells.any { it.rat == Rat.NR && it.role != CellRole.NEIGHBOUR }
        if (!activeNr) return this

        val sa = serving?.rat == Rat.NR
        val targetRole = if (sa) CellRole.PRIMARY else CellRole.SECONDARY
        val list = cells.toMutableList()
        var cellsChanged = false

        val existing = findMatchingNr(list, targetRole, info)
        if (existing != null) {
            val updated = list[existing].enrichWith(info)
            if (updated != list[existing]) {
                list[existing] = updated
                cellsChanged = true
            }
        } else if (!sa && mode == NetworkMode.NR_NSA && list.none { it.rat == Rat.NR && it.role == CellRole.SECONDARY }) {
            // Android knows 5G NSA is connected, but the cell list omitted or only listed the NR leg as a neighbour.
            val neighbour = findMatchingNr(list, CellRole.NEIGHBOUR, info, requirePositiveMatch = true)
            if (neighbour != null) {
                list[neighbour] = list[neighbour].copy(role = CellRole.SECONDARY).enrichWith(info)
                cellsChanged = true
            } else if (info.arfcn != null && info.pci != null) {
                list += RadioCell(
                    rat = Rat.NR,
                    role = CellRole.SECONDARY,
                    pci = info.pci,
                    arfcn = info.arfcn,
                    band = info.band ?: soleNrBand(info.arfcn.toLong()),
                )
                cellsChanged = true
            }
        }

        val nextDiag = diag?.enrichNr(info)
        val diagChanged = nextDiag != null && nextDiag != diag
        if (!cellsChanged && !diagChanged) return this
        return copy(
            cells = if (cellsChanged) list.ordered() else cells,
            diag = nextDiag ?: diag,
        )
    }

    private fun findMatchingNr(
        cells: List<RadioCell>,
        role: CellRole,
        info: RilNrInfo,
        requirePositiveMatch: Boolean = false,
    ): Int? {
        val candidates = cells.indices.filter { index ->
            val cell = cells[index]
            cell.rat == Rat.NR && cell.role == role && compatibleNr(cell, info)
        }
        if (candidates.isEmpty()) return null
        val exact = candidates.firstOrNull { index ->
            val cell = cells[index]
            (info.arfcn != null && cell.arfcn == info.arfcn) || (info.pci != null && cell.pci == info.pci)
        }
        return exact ?: if (requirePositiveMatch) null else candidates.first()
    }

    private fun compatibleNr(cell: RadioCell, info: RilNrInfo): Boolean {
        if (cell.pci != null && info.pci != null && cell.pci != info.pci) return false
        val ours = cell.arfcn
        val theirs = info.arfcn
        if (ours != null && theirs != null && ours != theirs) {
            // Allow SSB vs carrier-centre offset on the same cell when PCI matches and both lie inside the carrier width.
            if (cell.pci == null || info.pci == null || cell.pci != info.pci) return false
            if (cell.band != null && info.band != null && cell.band != info.band) return false
            val halfMhz = (cell.bandwidthKhz ?: return false) / 2000.0
            if (abs(nrArfcnMhz(ours) - nrArfcnMhz(theirs)) > halfMhz) return false
        }
        return true
    }

    private fun RadioCell.enrichWith(info: RilNrInfo): RadioCell {
        val mergedArfcn = arfcn ?: info.arfcn
        val mergedBand = band ?: info.band ?: mergedArfcn?.let { soleNrBand(it.toLong()) }
        return copy(
            arfcn = mergedArfcn,
            pci = pci ?: info.pci,
            band = mergedBand,
        )
    }

    private fun DiagStats.enrichNr(info: RilNrInfo): DiagStats {
        if (nr.isEmpty()) return this
        var changed = false
        val updated = nr.map { carrier ->
            if (!compatibleDiagNr(carrier, info)) return@map carrier
            val next = carrier.copy(
                band = carrier.band ?: info.band ?: soleNrBand(carrier.arfcn),
                scsKhz = carrier.scsKhz ?: info.scsKhz,
            )
            if (next != carrier) changed = true
            next
        }
        return if (changed) copy(nr = updated) else this
    }

    private fun compatibleDiagNr(carrier: DiagNrCarrier, info: RilNrInfo): Boolean {
        if (info.pci != null && carrier.pci != info.pci) return false
        if (info.arfcn != null && carrier.arfcn != info.arfcn.toLong()) {
            if (carrier.band != null && info.band != null && carrier.band != info.band) return false
            val halfMhz = (carrier.bandwidthMhz?.times(1000) ?: return false) / 2000.0
            if (abs(nrArfcnMhz(carrier.arfcn.toInt()) - nrArfcnMhz(info.arfcn)) > halfMhz) return false
        }
        return true
    }

    private fun nonNegativeInt(raw: String?): Int? {
        if (raw.isNullOrBlank() || raw.equals("n/a", ignoreCase = true)) return null
        return raw.toIntOrNull()?.takeIf { it >= 0 && it != Int.MAX_VALUE }
    }

    private fun positiveInt(raw: String?): Int? = nonNegativeInt(raw)?.takeIf { it > 0 }

    private fun parseBand(raw: String?): Int? {
        if (raw.isNullOrBlank() || raw.equals("n/a", ignoreCase = true)) return null
        val cleaned = raw.trim().removePrefix("n").removePrefix("N")
        return cleaned.toIntOrNull()?.takeIf { it in 1..261 }
    }

    /** µ as kHz (15 · 2^µ), kept only if an SSB spacing of the cell's band (or of the channel's bands). */
    private fun parseScsKhz(raw: String?, arfcn: Int?, band: Int?): Int? {
        val value = nonNegativeInt(raw) ?: return null
        val khz = when (value) {
            in 0..4 -> 15 shl value
            15, 30, 60, 120, 240 -> value
            else -> return null
        }
        arfcn ?: return null
        return khz.takeIf { it in nrSsbSpacingsKhz(band, arfcn.toLong()) }
    }

    private fun parseFlag(raw: String?): Boolean? = when (raw?.trim()) {
        "1" -> true
        "0" -> false
        else -> null
    }
}
