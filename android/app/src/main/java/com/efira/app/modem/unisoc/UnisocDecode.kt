package com.efira.app.modem.unisoc

import com.efira.app.modem.CellRole
import com.efira.app.modem.NetworkMode
import com.efira.app.modem.RadioCell
import com.efira.app.modem.Rat
import com.efira.app.modem.Reading
import com.efira.app.modem.SourceKind
import com.efira.app.modem.ordered
import com.efira.app.modem.qc.DiagCarrier
import com.efira.app.modem.qc.DiagLteNeighbour
import com.efira.app.modem.qc.DiagNrCarrier
import com.efira.app.modem.qc.DiagStats
import com.efira.app.modem.qc.gsmBandForArfcn
import com.efira.app.modem.qc.lteBandForEarfcn
import com.efira.app.modem.qc.lteBandsForEarfcn
import com.efira.app.modem.qc.nrBandFitsArfcn
import com.efira.app.modem.qc.toJson

/**
 * Decodes UNISOC / Spreadtrum engineering replies (`AT+SPENGMD`, `AT+CESQ`) into Efira cells and [DiagStats].
 *
 * An `AT+SPENGMD` reply is one line of fields split by `-`, a negative value written right after the separator
 * (`--9077`); a field of a serving-cell reply is a comma list with one entry per carrier (PCell first, 0 = none):
 *   `3,0-1650,0-431,0--9077,0--482,0--12800,0-0,0-5,0-…`
 * Only the field positions read below are used; levels are hundredths of dBm or dB in them,
 * always. The positions differ between modem generations, so every carrier must also be consistent in
 * itself (band and channel) and every level within the range 3GPP reports, else it is not taken.
 */
object UnisocDecode {
    data class LteCarrier(
        val band: Int,
        val earfcn: Int,
        val pci: Int,
        val rsrp: Double?,
        val rsrq: Double?,
        val bandwidthMhz: Double? = null,
    )

    data class NrCarrier(
        val band: Int,
        val arfcn: Int,
        val pci: Int,
        val rsrp: Double?,
        val rsrq: Double?,
        val sinr: Double?,
    )

    data class GsmServing(
        val arfcn: Int,
        val bsic: Int?,
        val rxDbm: Double?,
    )

    data class CesqReading(
        val rxDbm: Double?,
        val rscp: Double?,
        val ecno: Double?,
        val rsrq: Double?,
        val rsrp: Double?,
    )

    /**
     * Parses standard 3GPP TS 27.007 §8.69 `AT+CESQ` reply (`+CESQ: <rxlev>,<ber>,<rscp>,<ecno>,<rsrq>,<rsrp>`).
     * Used as fallback on UNISOC firmwares where `AT+SPENGMD` is disabled or omits signal metrics.
     */
    fun parseCesq(reply: String): CesqReading? {
        val line = reply.lineSequence().map { it.trim() }.firstOrNull { it.startsWith("+CESQ:", ignoreCase = true) } ?: return null
        val f = line.substringAfter(':').split(',').map { it.trim().toIntOrNull() }
        if (f.size < 6) return null
        val rxDbm = f[0]?.takeIf { it in 0..63 }?.let { it - 110.0 }
        val rscp = f[2]?.takeIf { it in 0..96 }?.let { it - 121.0 }
        val ecno = f[3]?.takeIf { it in 0..49 }?.let { Math.round((it / 2.0 - 24.5) * 10.0) / 10.0 }
        val rsrq = f[4]?.takeIf { it in 0..34 }?.let { Math.round((it / 2.0 - 20.0) * 10.0) / 10.0 }
        val rsrp = f[5]?.takeIf { it in 0..97 }?.let { it - 141.0 }
        if (rxDbm == null && rscp == null && ecno == null && rsrq == null && rsrp == null) return null
        return CesqReading(rxDbm, rscp, ecno, rsrq, rsrp)
    }

    /**
     * Splits a UNISOC hyphen-separated vector while preserving negative numbers (e.g. `41,0-39990,0--9356,0` ->
     * `["41,0", "39990,0", "-9356,0"]`). A `-` acts as a field separator only when immediately preceded by an ASCII digit.
     */
    internal fun splitDashFields(raw: String): List<String> {
        val text = raw.trim()
        if (text.isEmpty()) return emptyList()
        val out = ArrayList<String>()
        var start = 0
        for (i in 1 until text.length) {
            if (text[i] == '-' && text[i - 1].isDigit()) {
                out += text.substring(start, i)
                start = i + 1
            }
        }
        out += text.substring(start)
        return out
    }

    /** Strips echo, `+SPENGMD:` prefix, `OK`, and whitespace to find the payload line. */
    private fun payloadLine(reply: String): String? = reply.lineSequence()
        .map { it.trim() }
        .filter { it.isNotEmpty() && !it.equals("OK", ignoreCase = true) && !it.startsWith("AT+", ignoreCase = true) && !it.startsWith("ERROR", ignoreCase = true) && !it.startsWith("+CME", ignoreCase = true) }
        .map { line -> if (line.startsWith("+SPENGMD:", ignoreCase = true)) line.substringAfter(':').trim() else line }
        .firstOrNull { it.any(Char::isDigit) }

    /** The payload's fields, each a list of its comma entries. */
    private fun fields(reply: String): List<List<Int?>>? =
        payloadLine(reply)?.let(::splitDashFields)?.map { field -> field.split(',').map { it.trim().toIntOrNull() } }

    /** Hundredths to one decimal; null outside [range]. */
    private fun centi(raw: Int?, range: ClosedFloatingPointRange<Double>): Double? =
        raw?.let { Math.round(it / 10.0) / 10.0 }?.takeIf { it in range }

    // Reporting ranges: RSRP −156…−31 dBm (TS 36.133 / 38.133), RSRQ −43…20 dB (TS 38.133, extended), SS-SINR −23…40 dB.
    private val RSRP = -156.0..-31.0
    private val RSRQ = -43.0..20.0
    private val SINR = -23.0..40.0

    /** LTE bandwidth code of `AT+SPENGMD=0,6,0` field 7, MHz; 255 means none. */
    private fun lteBwMhz(code: Int?): Double? = when (code) {
        0 -> 1.4
        1 -> 3.0
        2 -> 5.0
        3 -> 10.0
        4 -> 15.0
        5 -> 20.0
        else -> null
    }

    /**
     * Parses `AT+SPENGMD=0,6,0` (LTE serving cell and carriers): field 0 band, 1 EARFCN, 2 PCI, 3 RSRP, 4 RSRQ, 7 the
     * bandwidth code. Field 5 has no known meaning and 6 is the duplex mode; neither is read. A band the EARFCN can't be
     * on (TS 36.331 multiBandInfoList allows a few) means the layout is another one: that carrier is dropped.
     */
    fun parseLteServing(reply: String): List<LteCarrier> {
        val f = fields(reply)?.takeIf { it.size >= 5 } ?: return emptyList()
        return (0 until f[0].size).mapNotNull { k ->
            val band = f[0][k]?.takeIf { it >= 1 } ?: return@mapNotNull null
            val earfcn = f[1].getOrNull(k)?.takeIf { it > 0 } ?: return@mapNotNull null
            val pci = f[2].getOrNull(k)?.takeIf { it in 0..503 } ?: return@mapNotNull null
            val bands = lteBandsForEarfcn(earfcn)
            if (bands.isNotEmpty() && band !in bands) return@mapNotNull null
            LteCarrier(
                band, earfcn, pci, centi(f[3].getOrNull(k), RSRP), centi(f[4].getOrNull(k), RSRQ),
                f.getOrNull(7)?.getOrNull(k)?.let(::lteBwMhz),
            )
        }
    }

    /**
     * Parses `AT+SPENGMD=0,14,1` (NR serving cell), its first entry only: field 0 band, 1 ARFCN, 2 PCI, 3 RSRP, 4 RSRQ,
     * 15 SINR. The bandwidth (field 7) is left out: its unit is not known.
     */
    fun parseNrServing(reply: String): NrCarrier? {
        val f = fields(reply)?.takeIf { it.size >= 5 } ?: return null
        val band = f[0].firstOrNull()?.takeIf { it >= 1 } ?: return null
        val arfcn = f[1].firstOrNull()?.takeIf { it > 0 } ?: return null
        val pci = f[2].firstOrNull()?.takeIf { it in 0..1007 } ?: return null
        if (!nrBandFitsArfcn(band, arfcn.toLong())) return null
        return NrCarrier(
            band, arfcn, pci, centi(f[3].firstOrNull(), RSRP), centi(f[4].firstOrNull(), RSRQ), centi(f.getOrNull(15)?.firstOrNull(), SINR),
        )
    }

    /** Parses `AT+SPENGMD=0,6,6` (LTE neighbours): one neighbour per field, its entries EARFCN, PCI, RSRP, RSRQ. */
    fun parseLteNeighbors(reply: String): List<RadioCell> {
        val f = fields(reply) ?: return emptyList()
        return f.mapNotNull { n ->
            val earfcn = n.getOrNull(0)?.takeIf { it > 0 } ?: return@mapNotNull null
            val pci = n.getOrNull(1)?.takeIf { it in 0..503 } ?: return@mapNotNull null
            RadioCell(
                rat = Rat.LTE, role = CellRole.NEIGHBOUR, pci = pci, arfcn = earfcn, band = lteBandForEarfcn(earfcn),
                rsrp = centi(n.getOrNull(2), RSRP), rsrq = centi(n.getOrNull(3), RSRQ),
            )
        }.distinctBy { it.arfcn to it.pci }
    }

    /**
     * Parses `AT+SPENGMD=0,0,0` (GSM serving cell): field 0 ARFCN, 1 BSIC, 2 cell identity, 3 interference, 4 the RX
     * level (0…63, as in TS 45.008: level − 110 dBm).
     */
    fun parseGsmServing(reply: String): GsmServing? {
        val f = fields(reply)?.takeIf { it.size >= 2 } ?: return null
        val arfcn = f[0].firstOrNull()?.takeIf { it in 0..1023 } ?: return null
        val bsic = f[1].firstOrNull()?.takeIf { it in 0..63 }
        val rx = f.getOrNull(4)?.firstOrNull()?.takeIf { it in 0..63 }?.let { it - 110.0 }
        return GsmServing(arfcn, bsic, rx)
    }

    /**
     * Merges the modem's engineering measurements into Android's [reading] for [slot], tagging the snapshot as
     * [source] (rootless callers pass [SourceKind.SHIZUKU]) and filling [Reading.Cells.stats] for log replay.
     *
     * Which SIM a reply speaks for is not always known, so the modem's cells go in only where they are the cell Android
     * names for [slot] (same channel and PCI, or Android lacks either), or where Android has no serving cell and the
     * reading has one SIM. Otherwise the slot stays as Android gives it and [mismatch] hears both cells.
     */
    fun merge(
        reading: Reading.Cells,
        lte: List<LteCarrier> = emptyList(),
        nr: NrCarrier? = null,
        lteNeighbors: List<RadioCell> = emptyList(),
        gsm: GsmServing? = null,
        cesq: CesqReading? = null,
        slot: Int = 0,
        source: SourceKind = SourceKind.UNISOC,
        mismatch: ((String) -> Unit)? = null,
    ): Reading.Cells {
        val statsMap = HashMap(reading.stats)
        val alone = reading.snapshot.sims.size == 1
        val sims = reading.snapshot.sims.map { sim ->
            if (sim.slot != slot) return@map sim
            val cells = sim.cells.toMutableList()
            var mode = sim.mode
            val primaryIdx = cells.indexOfFirst { it.role == CellRole.PRIMARY }
            val primary = cells.getOrNull(primaryIdx)
            // True: the modem's cell is Android's serving cell (as far as Android names it); false: another one; null:
            // Android serves on another RAT, or names no cell on a phone with more SIMs.
            fun sameAs(rat: Rat, channel: Int, pci: Int?): Boolean? = when {
                primary == null -> if (alone) true else null
                primary.rat != rat -> null
                primary.arfcn != null && primary.arfcn != channel -> false
                else -> pci == null || primary.pci == null || primary.pci == pci
            }
            fun said(rat: Rat, channel: Int, pci: Int?) {
                if (primary != null && primary.rat == rat) mismatch?.invoke("modem ${rat.name} $channel/${pci ?: "-"}, Android ${primary.arfcn ?: "-"}/${primary.pci ?: "-"}")
            }

            var lteTaken = emptyList<LteCarrier>()
            var neighboursTaken = emptyList<RadioCell>()
            lte.firstOrNull()?.let { pcell ->
                when (sameAs(Rat.LTE, pcell.earfcn, pcell.pci)) {
                    true -> lteTaken = lte
                    false -> said(Rat.LTE, pcell.earfcn, pcell.pci)
                    null -> Unit
                }
            }
            lteTaken.firstOrNull()?.let { pcell ->
                if (primary != null) {
                    cells[primaryIdx] = primary.copy(
                        arfcn = pcell.earfcn,
                        pci = pcell.pci,
                        band = pcell.band,
                        bandwidthKhz = pcell.bandwidthMhz?.let { Math.round(it * 1000).toInt() } ?: primary.bandwidthKhz,
                        rsrp = pcell.rsrp ?: primary.rsrp,
                        rsrq = pcell.rsrq ?: primary.rsrq,
                    )
                } else {
                    cells += RadioCell(
                        rat = Rat.LTE, role = CellRole.PRIMARY, pci = pcell.pci, arfcn = pcell.earfcn, band = pcell.band,
                        bandwidthKhz = pcell.bandwidthMhz?.let { Math.round(it * 1000).toInt() }, rsrp = pcell.rsrp, rsrq = pcell.rsrq,
                    )
                }
                for (sc in lteTaken.drop(1)) {
                    val existingIdx = cells.indexOfFirst { it.rat == Rat.LTE && it.role == CellRole.SECONDARY && it.arfcn == sc.earfcn && it.pci == sc.pci }
                    if (existingIdx >= 0) {
                        val cur = cells[existingIdx]
                        cells[existingIdx] = cur.copy(
                            band = sc.band,
                            bandwidthKhz = sc.bandwidthMhz?.let { Math.round(it * 1000).toInt() } ?: cur.bandwidthKhz,
                            rsrp = sc.rsrp ?: cur.rsrp,
                            rsrq = sc.rsrq ?: cur.rsrq,
                        )
                    } else {
                        cells += RadioCell(
                            rat = Rat.LTE, role = CellRole.SECONDARY, pci = sc.pci, arfcn = sc.earfcn, band = sc.band,
                            bandwidthKhz = sc.bandwidthMhz?.let { Math.round(it * 1000).toInt() }, rsrp = sc.rsrp, rsrq = sc.rsrq,
                        )
                    }
                }
                if (lteTaken.size > 1 && mode == NetworkMode.LTE) mode = NetworkMode.LTE_CA
                else if (mode == NetworkMode.NONE) mode = if (lteTaken.size > 1) NetworkMode.LTE_CA else NetworkMode.LTE

                if (lteNeighbors.isNotEmpty()) {
                    val servingKeys = cells.filter { it.rat == Rat.LTE && it.role != CellRole.NEIGHBOUR }.map { it.arfcn to it.pci }.toSet()
                    neighboursTaken = lteNeighbors.filter { (it.arfcn to it.pci) !in servingKeys }
                    cells.removeAll { it.rat == Rat.LTE && it.role == CellRole.NEIGHBOUR }
                    cells += neighboursTaken
                }
            }

            // NR: the NSA leg beside a taken LTE PCell, only where Android says NSA or names no mode (what the NR reply holds
            // on LTE alone is not known); else the NR serving cell Android names (or none, alone).
            var nrTaken: NrCarrier? = null
            if (nr != null) {
                if (lteTaken.isNotEmpty()) {
                    if (sim.mode == NetworkMode.NR_NSA || sim.mode == NetworkMode.NONE) {
                        nrTaken = nr
                        val existingIdx = cells.indexOfFirst { it.rat == Rat.NR && it.role == CellRole.SECONDARY && it.arfcn == nr.arfcn && it.pci == nr.pci }
                        if (existingIdx >= 0) {
                            val cur = cells[existingIdx]
                            cells[existingIdx] = cur.copy(
                                band = nr.band, rsrp = nr.rsrp ?: cur.rsrp, rsrq = nr.rsrq ?: cur.rsrq, sinr = nr.sinr ?: cur.sinr,
                                sinrReported = nr.sinr != null || cur.sinrReported,
                            )
                        } else {
                            // The LTE PCell matched, so the modem speaks for this SIM: its leg replaces the one Android names
                            // on its channel, else Android's first (Android's lags behind a change of the leg). Android's width
                            // was another cell's and is not carried over.
                            val leg = RadioCell(
                                rat = Rat.NR, role = CellRole.SECONDARY, pci = nr.pci, arfcn = nr.arfcn, band = nr.band,
                                rsrp = nr.rsrp, rsrq = nr.rsrq, sinr = nr.sinr, sinrReported = nr.sinr != null,
                            )
                            val androidLeg = cells.indexOfFirst { it.rat == Rat.NR && it.role == CellRole.SECONDARY && it.arfcn == nr.arfcn }
                                .takeIf { it >= 0 } ?: cells.indexOfFirst { it.rat == Rat.NR && it.role == CellRole.SECONDARY }
                            if (androidLeg >= 0) cells[androidLeg] = leg else cells += leg
                        }
                        mode = NetworkMode.NR_NSA
                    }
                } else {
                    when (sameAs(Rat.NR, nr.arfcn, nr.pci)) {
                        true -> {
                            nrTaken = nr
                            if (primary != null) {
                                cells[primaryIdx] = primary.copy(
                                    arfcn = nr.arfcn, pci = nr.pci, band = nr.band, rsrp = nr.rsrp ?: primary.rsrp, rsrq = nr.rsrq ?: primary.rsrq,
                                    sinr = nr.sinr ?: primary.sinr, sinrReported = nr.sinr != null || primary.sinrReported,
                                )
                            } else {
                                cells += RadioCell(
                                    rat = Rat.NR, role = CellRole.PRIMARY, pci = nr.pci, arfcn = nr.arfcn, band = nr.band,
                                    rsrp = nr.rsrp, rsrq = nr.rsrq, sinr = nr.sinr, sinrReported = nr.sinr != null,
                                )
                            }
                            // Android's mode stays: an NR primary in NR_NSA is NSA.
                            if (mode == NetworkMode.NONE) mode = NetworkMode.NR_SA
                        }
                        false -> said(Rat.NR, nr.arfcn, nr.pci)
                        null -> Unit
                    }
                }
            }

            if (gsm != null) {
                when (sameAs(Rat.GSM, gsm.arfcn, null)) {
                    true -> if (primary != null) {
                        cells[primaryIdx] = primary.copy(
                            arfcn = gsm.arfcn, pci = gsm.bsic ?: primary.pci, band = primary.band ?: gsmBandForArfcn(gsm.arfcn),
                            rssi = gsm.rxDbm ?: primary.rssi,
                        )
                    } else {
                        cells += RadioCell(rat = Rat.GSM, role = CellRole.PRIMARY, pci = gsm.bsic, arfcn = gsm.arfcn, band = gsmBandForArfcn(gsm.arfcn), rssi = gsm.rxDbm)
                        if (mode == NetworkMode.NONE) mode = NetworkMode.GSM
                    }
                    false -> said(Rat.GSM, gsm.arfcn, null)
                    null -> Unit
                }
            }

            if (cesq != null) {
                val idx = cells.indexOfFirst { it.role == CellRole.PRIMARY }
                if (idx >= 0) {
                    val cur = cells[idx]
                    cells[idx] = when (cur.rat) {
                        Rat.LTE -> cur.copy(rsrp = cur.rsrp ?: cesq.rsrp, rsrq = cur.rsrq ?: cesq.rsrq)
                        Rat.WCDMA -> cur.copy(rsrp = cur.rsrp ?: cesq.rscp, rsrq = cur.rsrq ?: cesq.ecno)
                        Rat.GSM -> cur.copy(rssi = cur.rssi ?: cesq.rxDbm)
                        else -> cur
                    }
                }
            }

            val diag = buildDiagStats(lteTaken, nrTaken, neighboursTaken)
            if (diag != null) {
                statsMap[sim.slot] = diag.toJson().toString()
            }
            sim.copy(mode = mode, cells = cells.ordered(), diag = diag ?: sim.diag)
        }
        return reading.copy(snapshot = reading.snapshot.copy(source = source, sims = sims), stats = statsMap)
    }

    /** No rates are measured here: transport blocks and Mbps are 0 only because the model requires them. */
    private fun buildDiagStats(lte: List<LteCarrier>, nr: NrCarrier?, lteNeighbors: List<RadioCell>): DiagStats? {
        if (lte.isEmpty() && nr == null) return null
        val diagCarriers = lte.mapIndexed { idx, c ->
            DiagCarrier(
                slot = idx, earfcn = c.earfcn.toLong(), pci = c.pci, band = c.band, bandwidthMhz = c.bandwidthMhz,
                state = 2, rsrp = c.rsrp, rsrq = c.rsrq, sinr = null,
                transportBlocks = 0, mbps = 0.0, ulMbps = null, bler = null, mcs = null, rbs = null,
                modulation = null, rank = null, transmissionMode = null, txAntennas = null, rxAntennas = null,
            )
        }
        val diagNr = listOfNotNull(nr).map { n ->
            DiagNrCarrier(
                cc = 0, pcell = true, pci = n.pci, arfcn = n.arfcn.toLong(),
                dlArfcn = null, band = n.band, bandwidthMhz = null, scsKhz = null, maxLayers = null,
                rsrp = n.rsrp, rsrq = n.rsrq, sinr = n.sinr, cqi = null, ri = null,
                transportBlocks = 0, mbps = 0.0, ulMbps = null, bler = null, mcs = null, rbs = null,
                layers = null, modulation = null, rxAntennas = null,
            )
        }
        val diagNeighbours = lteNeighbors.mapNotNull { n ->
            val e = n.arfcn ?: return@mapNotNull null
            val p = n.pci ?: return@mapNotNull null
            val rsrp = n.rsrp ?: return@mapNotNull null
            DiagLteNeighbour(e.toLong(), p, rsrp, n.rsrq, null)
        }
        return DiagStats(
            windowMs = 1_000, carriers = diagCarriers, nr = diagNr, lteNeighbours = diagNeighbours,
            ratesMeasured = false,
        )
    }
}
