package com.efira.app.modem.shizuku

import com.efira.app.modem.CallLink
import com.efira.app.modem.CellRole
import com.efira.app.modem.ImsVoice
import com.efira.app.modem.NetworkMode
import com.efira.app.modem.RadioCell
import com.efira.app.modem.Rat
import com.efira.app.modem.Reading
import com.efira.app.modem.SimRadio
import com.efira.app.modem.SpeechCodecs
import com.efira.app.modem.nrArfcnMhz
import com.efira.app.modem.ordered
import com.efira.app.modem.qc.DiagCarrier
import com.efira.app.modem.qc.DiagGsm
import com.efira.app.modem.qc.DiagNrCarrier
import com.efira.app.modem.qc.DiagStats
import com.efira.app.modem.qc.SourceTotals
import com.efira.app.modem.qc.lteBandForEarfcn
import com.efira.app.modem.qc.lteUplinkPairs
import com.efira.app.modem.qc.nrSsbSpacingsKhz
import com.efira.app.modem.qc.orNone
import com.efira.app.modem.qc.soleNrBand
import com.efira.app.modem.qc.toJson
import kotlin.math.abs
import kotlin.math.roundToInt

/** One screen of Samsung's service mode (`*#0011#`) as logged under `ModemServiceMode:I`, timed by its first row. */
internal data class ServiceModeScreen(val atMs: Long, val lines: List<String>)

/**
 * Splits `logcat -b main -v epoch -s ModemServiceMode:I` into screens. The menu logs every row of a screen as
 * `Line <n> : <text>`, the whole screen at once and again on each refresh (about 1 s); a row number that does not grow
 * starts the next screen, and `onDestroy` means the activity is gone. A screen is complete when the next one starts or
 * when no row came for [QUIET_MS]: rows of one screen arrive within milliseconds, so a screen read earlier may lack
 * rows.
 */
internal class ServiceModeLog {
    data class Snapshot(
        /** The last complete screen after the last `onDestroy`. */
        val screen: ServiceModeScreen?,
        /** `Line` rows seen. */
        val rows: Int,
        /** When the last of them was logged; 0: none was. */
        val rowAtMs: Long = 0L,
        /** The rows so far of the screen after [screen], not complete yet. */
        val partial: ServiceModeScreen? = null,
    )

    private var frameAtMs: Long? = null
    private var frameLastAtMs = 0L

    /** When the last row reached us: a busy phone hands a screen's rows over long after they were logged. */
    private var heardAtMs = 0L
    private var lastLineNo = -1
    private val frameLines = ArrayList<String>()
    private var complete: ServiceModeScreen? = null
    private var rows = 0

    /** True when the last line fed was an `onDestroy`. */
    var destroyedNow = false
        private set

    /** True when the last line fed was a screen row. */
    var rowNow = false
        private set

    /** When the menu logged the last row fed, wall clock ms: rows replayed from the log buffer keep their own time. */
    @Volatile
    var rowAtMs = 0L
        private set

    /** Feeds one raw logcat line that came at [now] (0: with the whole log); returns the screen it completed, if any. */
    @Synchronized
    fun onLine(raw: String, now: Long = 0L): ServiceModeScreen? {
        destroyedNow = false
        rowNow = false
        val (atMs, body) = entry(raw) ?: return null
        if ("onDestroy" in body) {
            destroyedNow = true
            frameAtMs = null
            lastLineNo = -1
            frameLines.clear()
            complete = null
            return null
        }
        val (number, row) = screenRow(body) ?: return null
        val text = row.trim { it == '_' || it.isWhitespace() }
        rows++
        rowNow = true
        rowAtMs = atMs
        heardAtMs = now
        val done = if (frameAtMs != null && number <= lastLineNo) finish() else null
        if (frameAtMs == null) frameAtMs = atMs
        frameLines += text
        frameLastAtMs = atMs
        lastLineNo = number
        return done
    }

    /** Completes the open screen when no row came for [QUIET_MS] up to [now]; returns it if it completed now. */
    @Synchronized
    fun settle(now: Long): ServiceModeScreen? =
        if (frameAtMs != null && now - maxOf(frameLastAtMs, heardAtMs) >= QUIET_MS) finish() else null

    @Synchronized
    fun snapshot(): Snapshot = Snapshot(complete, rows, rowAtMs, frameAtMs?.let { ServiceModeScreen(it, frameLines.toList()) })

    @Synchronized
    fun reset() {
        destroyedNow = false
        frameAtMs = null
        frameLastAtMs = 0L
        heardAtMs = 0L
        rowAtMs = 0L
        lastLineNo = -1
        frameLines.clear()
        complete = null
        rows = 0
    }

    private fun finish(): ServiceModeScreen {
        val screen = ServiceModeScreen(frameAtMs!!, frameLines.toList())
        complete = screen
        frameAtMs = null
        frameLines.clear()
        lastLineNo = -1
        return screen
    }

    companion object {
        /** Rows of one screen are logged together; a gap this long ends it. */
        const val QUIET_MS = 300L

        private const val TAG = "ModemServiceMode"
        private val BLANKS = Regex("""\s+""")

        /**
         * A `logcat -v epoch` entry of [TAG]: `<seconds>.<fraction> <pid> <tid> <level> ModemServiceMode: <message>`
         * as (time in ms, message); null for any other line.
         */
        private fun entry(raw: String): Pair<Long, String>? {
            val tagAt = raw.indexOf(TAG)
            if (tagAt < 0) return null
            val colon = raw.indexOf(':', tagAt + TAG.length)
            if (colon < 0 || raw.substring(tagAt + TAG.length, colon).isNotBlank()) return null
            val head = raw.substring(0, tagAt).trim().split(BLANKS)
            if (head.size != 4 || head[3].length != 1) return null
            val seconds = head[0].substringBefore('.').toLongOrNull() ?: return null
            val fraction = head[0].substringAfter('.', "")
            if (fraction.isEmpty() || !fraction.all(Char::isDigit)) return null
            val millis = fraction.padEnd(3, '0').take(3).toLong()
            return seconds * 1_000L + millis to raw.substring(colon + 1).trim()
        }

        /** `Line <n> : <text>`, the form the menu logs each row in, as (n, text). */
        private fun screenRow(message: String): Pair<Int, String>? {
            if (!message.startsWith("Line")) return null
            val colon = message.indexOf(':')
            if (colon < 0) return null
            val number = message.substring(4, colon).trim().takeIf { it.length in 1..3 }?.toIntOrNull() ?: return null
            return number to message.substring(colon + 1)
        }

        /** Parses a `logcat -d` dump in one pass, completing its last screen as of [now]. */
        fun parse(text: String, now: Long): Snapshot {
            val log = ServiceModeLog()
            for (line in text.lineSequence()) log.onLine(line)
            log.settle(now)
            return log.snapshot()
        }
    }
}

/**
 * Layout of a `*#0011#` screen, told by its rows. Snapdragon phones name the technology on `Serving PLMN(…) - <RAT>`,
 * Exynos phones start their pages with `LTE-BASIC Info`, `NR-BASIC Info` or `2G-BASIC Info` (an LTE page also has
 * `Registered PLMN` and a serving-cell row, `ServingCellID:0x…PCI:n` or `Serving Cell ID:n (PCI:n)`), MediaTek
 * phones with `BASIC INFORMATION (SIM<n>)`. Menus list rows such as `[1] SIM1 INFORMATION` and never refresh.
 */
internal enum class ServiceModeKind(val page: Boolean) {
    MENU(false),
    SNAPDRAGON_LTE(true),
    SNAPDRAGON_NR(true),
    SNAPDRAGON_GSM(true),
    SNAPDRAGON_OTHER(true),
    EXYNOS_LTE(true),
    EXYNOS_NR(true),
    EXYNOS_GSM(true),
    MEDIATEK_LTE(true),
    MEDIATEK_NR(true),
    MEDIATEK_OTHER(true),
    UNKNOWN(false),
    ;

    val sa: Boolean get() = this == SNAPDRAGON_NR || this == EXYNOS_NR || this == MEDIATEK_NR
    val gsm: Boolean get() = this == SNAPDRAGON_GSM || this == EXYNOS_GSM
}

/**
 * One LTE carrier of a screen (PCell or an SCell). Widths in kHz, levels in dBm / dB. [active]: false for an SCell
 * the page lists as configured but not activated (no serving cell). [ulConfigured]: whether the page gives the SCell an
 * uplink; null where it doesn't say. [rsrpRx] / [rsrqRx]: per receive chain, where the page numbers the chains.
 */
internal data class ServiceModeCarrier(
    val band: Int? = null,
    val bandwidthKhz: Int? = null,
    val earfcn: Int? = null,
    val ulEarfcn: Int? = null,
    val pci: Int? = null,
    val rsrp: Double? = null,
    val rsrq: Double? = null,
    val rssi: Double? = null,
    val sinr: Double? = null,
    val transmissionMode: Int? = null,
    val active: Boolean = true,
    val ulConfigured: Boolean? = null,
    val rsrpRx: List<Double?>? = null,
    val rsrqRx: List<Double?>? = null,
)

/**
 * The NR cell of a 5G SA page or the NR leg of an LTE page. [arfcn] is the SSB channel (the one Android names), [scsKhz]
 * the SSB's subcarrier spacing. [puschDbm] / [pucchDbm]: the transmit power, set only on the channel the screen names;
 * [txDbm]: where it names none.
 */
internal data class ServiceModeNr(
    val arfcn: Int? = null,
    val pci: Int? = null,
    val band: Int? = null,
    val bandwidthKhz: Int? = null,
    val rsrp: Double? = null,
    val rsrq: Double? = null,
    val sinr: Double? = null,
    val ssbIndex: Int? = null,
    val scsKhz: Int? = null,
    val rrcState: String? = null,
    val puschDbm: Double? = null,
    val pucchDbm: Double? = null,
    val txDbm: Double? = null,
    val cqi: Int? = null,
    /** The rank the phone reports (1…8). */
    val ri: Int? = null,
    /** The last DL and UL grant's MCS index, modulation and layers; set only from a screen with traffic that way. */
    val mcs: Int? = null,
    val modulation: String? = null,
    val layers: Int? = null,
    val ulMcs: Int? = null,
    val ulModulation: String? = null,
    val ulLayers: Int? = null,
)

/**
 * An NR SCell by the index its page gives [id]: a Snapdragon `SCC ID`, an Exynos `SCellIdx`. [active]: activated (a
 * serving cell); otherwise configured only. [arfcn] the SSB channel; [ulArfcn] the uplink carrier's channel. Levels only
 * where the page prints real ones for an activated SCell.
 */
internal data class ServiceModeNrScc(
    val id: Int,
    val active: Boolean,
    val arfcn: Int,
    val pci: Int,
    val band: Int? = null,
    val bandwidthKhz: Int? = null,
    val rsrp: Double? = null,
    val rsrq: Double? = null,
    val ulArfcn: Int? = null,
    /** False where the page says the SCell has no uplink; true with [ulArfcn]; null where it doesn't say. */
    val ulConfigured: Boolean? = ulArfcn?.let { true },
)

/** The serving GSM cell of a 2G page; [rssiDbm] the received level, [txDbm] the transmit power. */
internal data class ServiceModeGsm(
    val arfcn: Int? = null,
    val bandMhz: Int? = null,
    val rssiDbm: Double? = null,
    val txDbm: Int? = null,
    val timingAdvance: Int? = null,
)

/**
 * An IMS call's rows, on the page only while one is up. [codecs]: both ways alike where the page names one codec for the
 * call. [access] and [outgoing]: null where the page has only the codec.
 */
internal data class ServiceModeCall(val codecs: SpeechCodecs, val access: ImsVoice? = null, val outgoing: Boolean? = null)

/** One screen read into figures. Only what the screen shows with a known meaning and unit is set. */
internal data class ServiceModeReport(
    val atMs: Long,
    val kind: ServiceModeKind,
    /** 0-based SIM slot the screen names ("Slot 2 …" → 1); null when it names none. */
    val simSlot: Int?,
    val mcc: String?,
    val mnc: String?,
    val cellId: Long? = null,
    val tac: Int? = null,
    /** Serving LTE carrier; null on 5G SA and 2G pages. */
    val primary: ServiceModeCarrier? = null,
    val rank: Int? = null,
    /** The PCell's wideband CQI as last reported. */
    val cqi: Int? = null,
    val rbDl: Double? = null,
    val rbUl: Double? = null,
    val dlModulation: String? = null,
    val ulModulation: String? = null,
    /** The PCell's DL modulation per codeword (the second null at rank 1); null where the page doesn't split them. */
    val cwModulation: List<String?>? = null,
    /** SCells by their 1-based index on the screen (S1, S2, ...), activated and configured ([ServiceModeCarrier.active]). */
    val secondaries: Map<Int, ServiceModeCarrier> = emptyMap(),
    val nr: ServiceModeNr? = null,
    /** NR SCells by their index, in screen order. */
    val nrSecondaries: List<ServiceModeNrScc> = emptyList(),
    val gsm: ServiceModeGsm? = null,
    /** Rates of LTE and NR as a whole (the page's own whole Mbit/s) and powers the page names no channel for. */
    val totals: SourceTotals? = null,
    val call: ServiceModeCall? = null,
) {
    /** Outcome of [mergeInto]: the reading, the SIM slot merged into, and why none when none. */
    data class Merge(val reading: Reading.Cells, val slot: Int?, val reason: String?)

    /**
     * Merges this report into the one SIM of [reading] whose serving cell is the screen's: levels, band and width of
     * the cells, plus a [DiagStats] (and its JSON in [Reading.Cells.stats]) when the SIM has none. When the screen names
     * a slot, that SIM's cell must agree too. Of two SIMs on the cell it is the one the menu was [opened] on (a slot), if
     * known. No SIM, or more than one, leaves [reading] as it is.
     */
    fun mergeInto(reading: Reading.Cells, opened: Int? = null): Merge {
        val sims = reading.snapshot.sims.toMutableList()
        val matching = sims.indices.filter { matches(sims[it]) }
        val target = if (simSlot != null) {
            val named = sims.indexOfFirst { it.slot == simSlot }
            when {
                named >= 0 && named in matching -> named
                named >= 0 -> return Merge(reading, null, "SIM ${simSlot + 1}'s cell differs")
                matching.size == 1 && sims[matching[0]].slot < 0 -> matching[0]
                else -> return Merge(reading, null, "no SIM ${simSlot + 1}")
            }
        } else {
            when (matching.size) {
                1 -> matching[0]
                0 -> return Merge(reading, null, "no SIM matches")
                // Two SIMs of one network on one cell.
                else -> matching.firstOrNull { sims[it].slot == opened } ?: return Merge(reading, null, "two SIMs match")
            }
        }
        val sim = sims[target]
        val updatedCells = mergeCells(sim)
        val diag = sim.diag ?: buildDiag(updatedCells.firstOrNull { it.role == CellRole.PRIMARY })
        val stats = if (sim.diag == null && diag != null) {
            reading.stats + (sim.slot to diag.toJson().toString())
        } else {
            reading.stats
        }
        val mode = when {
            kind.gsm -> NetworkMode.GSM
            kind.sa -> NetworkMode.NR_SA
            updatedCells.any { it.role == CellRole.SECONDARY && it.rat == Rat.NR } -> NetworkMode.NR_NSA
            sim.mode == NetworkMode.LTE && updatedCells.any { it.role == CellRole.SECONDARY && it.rat == Rat.LTE } -> NetworkMode.LTE_CA
            else -> sim.mode
        }
        sims[target] = sim.copy(mode = mode, cells = updatedCells, diag = diag, carriers = null)
        return Merge(reading.copy(snapshot = reading.snapshot.copy(sims = sims), stats = stats), sim.slot, null)
    }

    /** True when [sim]'s serving cell is the cell this report describes: PLMN plus cell id, or channel and PCI. */
    internal fun matches(sim: SimRadio): Boolean {
        if (kind.gsm) {
            val g = gsm ?: return false
            val serving = sim.primary?.takeIf { it.rat == Rat.GSM } ?: return false
            if (!samePlmn(serving.mcc, serving.mnc)) return false
            return g.arfcn != null && serving.arfcn == g.arfcn
        }
        if (kind.sa) {
            val leg = nr ?: return false
            val serving = sim.primary?.takeIf { it.rat == Rat.NR } ?: return false
            if (!samePlmn(serving.mcc, serving.mnc)) return false
            if (leg.pci == null || serving.pci != leg.pci) return false
            val ours = serving.arfcn
            val theirs = leg.arfcn
            if (ours != null && theirs != null && ours != theirs) {
                // The same cell's SSB and carrier channels differ by less than half the carrier width.
                val halfMhz = (leg.bandwidthKhz ?: serving.bandwidthKhz ?: 0) / 2_000.0
                if (halfMhz <= 0.0 || abs(nrArfcnMhz(ours) - nrArfcnMhz(theirs)) > halfMhz) return false
            }
            return true
        }
        val lte = primary ?: return false
        val serving = sim.primary?.takeIf { it.rat == Rat.LTE } ?: return false
        if (!samePlmn(serving.mcc, serving.mnc)) return false
        if (cellId != null && serving.cellId != null) return serving.cellId == cellId
        val earfcn = lte.earfcn ?: return false
        val pci = lte.pci ?: return false
        return serving.arfcn == earfcn && serving.pci == pci
    }

    private fun samePlmn(otherMcc: String?, otherMnc: String?): Boolean {
        if (mcc == null || mnc == null || otherMcc == null || otherMnc == null) return true
        if (otherMcc != mcc) return false
        return otherMnc == mnc || otherMnc.toIntOrNull() == mnc.toIntOrNull()
    }

    private fun mergeCells(sim: SimRadio): List<RadioCell> {
        val cells = sim.cells.toMutableList()
        if (kind.gsm) {
            val g = gsm ?: return cells
            val pIndex = cells.indexOfFirst { it.role == CellRole.PRIMARY && it.rat == Rat.GSM }
            if (pIndex >= 0) {
                val p = cells[pIndex]
                cells[pIndex] = p.copy(
                    arfcn = g.arfcn ?: p.arfcn,
                    rssi = g.rssiDbm ?: p.rssi,
                    timingAdvance = g.timingAdvance ?: p.timingAdvance,
                )
            }
            return cells.ordered()
        }
        if (kind.sa) {
            val leg = nr ?: return cells
            val pIndex = cells.indexOfFirst { it.role == CellRole.PRIMARY && it.rat == Rat.NR }
            if (pIndex >= 0) {
                val p = cells[pIndex]
                val mergedArfcn = p.arfcn ?: leg.arfcn
                cells[pIndex] = p.copy(
                    arfcn = mergedArfcn,
                    pci = leg.pci ?: p.pci,
                    band = leg.band ?: p.band ?: mergedArfcn?.let { soleNrBand(it.toLong()) },
                    bandwidthKhz = leg.bandwidthKhz ?: p.bandwidthKhz,
                    rsrp = leg.rsrp ?: p.rsrp,
                    rsrq = leg.rsrq ?: p.rsrq,
                    sinr = leg.sinr ?: p.sinr,
                    sinrReported = if (leg.sinr != null) false else p.sinrReported,
                    beam = leg.ssbIndex ?: p.beam,
                )
            }
            mergeNrScells(cells)
            return cells.ordered()
        }
        val lte = primary ?: return cells
        val pIndex = cells.indexOfFirst { it.role == CellRole.PRIMARY && it.rat == Rat.LTE }
        if (pIndex >= 0) {
            val p = cells[pIndex]
            cells[pIndex] = p.copy(
                tac = tac ?: p.tac,
                cellId = cellId ?: p.cellId,
                arfcn = lte.earfcn ?: p.arfcn,
                pci = lte.pci ?: p.pci,
                band = lte.band ?: p.band,
                bandwidthKhz = lte.bandwidthKhz ?: p.bandwidthKhz,
                rsrp = lte.rsrp ?: p.rsrp,
                rsrq = lte.rsrq ?: p.rsrq,
                rssi = lte.rssi ?: p.rssi,
                sinr = lte.sinr ?: p.sinr,
                sinrReported = if (lte.sinr != null) false else p.sinrReported,
            )
        }
        // Activated SCells into existing secondary or neighbour rows of the same channel and PCI, or appended. A configured
        // one is no serving cell.
        val claimedLte = HashSet<Int>()
        for ((_, sc) in secondaries.toSortedMap()) {
            if (!sc.active) continue
            val earfcn = sc.earfcn
            val pci = sc.pci
            if (earfcn == null && pci == null) continue
            val at = cells.indices.firstOrNull { index ->
                index !in claimedLte &&
                    cells[index].role != CellRole.PRIMARY &&
                    cells[index].rat == Rat.LTE &&
                    (pci == null || cells[index].pci == pci) &&
                    (earfcn == null || cells[index].arfcn == null || cells[index].arfcn == earfcn)
            }
            if (at != null) {
                val c = cells[at]
                cells[at] = c.copy(
                    role = CellRole.SECONDARY,
                    arfcn = earfcn ?: c.arfcn,
                    pci = pci ?: c.pci,
                    band = sc.band ?: c.band,
                    bandwidthKhz = sc.bandwidthKhz ?: c.bandwidthKhz,
                    rsrp = sc.rsrp ?: c.rsrp,
                    rsrq = sc.rsrq ?: c.rsrq,
                    rssi = sc.rssi ?: c.rssi,
                    sinr = sc.sinr ?: c.sinr,
                    sinrReported = if (sc.sinr != null) false else c.sinrReported,
                )
                claimedLte += at
            } else if (earfcn != null && pci != null) {
                cells += RadioCell(
                    rat = Rat.LTE,
                    role = CellRole.SECONDARY,
                    pci = pci,
                    arfcn = earfcn,
                    band = sc.band ?: lteBandForEarfcn(earfcn),
                    bandwidthKhz = sc.bandwidthKhz,
                    rsrp = sc.rsrp,
                    rsrq = sc.rsrq,
                    rssi = sc.rssi,
                    sinr = sc.sinr,
                )
                claimedLte += cells.lastIndex
            }
        }
        nr?.let { leg ->
            val nrArfcn = leg.arfcn
            val nrPci = leg.pci
            val band = leg.band ?: nrArfcn?.let { soleNrBand(it.toLong()) }
            val at = cells.indices.firstOrNull { index ->
                val c = cells[index]
                c.rat == Rat.NR && c.role != CellRole.PRIMARY &&
                    (nrPci == null || c.pci == null || c.pci == nrPci) &&
                    (nrArfcn == null || c.arfcn == null || c.arfcn == nrArfcn) &&
                    (nrPci != null || nrArfcn != null)
            }
            if (at != null) {
                val c = cells[at]
                cells[at] = c.copy(
                    role = CellRole.SECONDARY,
                    arfcn = nrArfcn ?: c.arfcn,
                    pci = nrPci ?: c.pci,
                    band = band ?: c.band,
                    bandwidthKhz = leg.bandwidthKhz ?: c.bandwidthKhz,
                    rsrp = leg.rsrp ?: c.rsrp,
                    rsrq = leg.rsrq ?: c.rsrq,
                    sinr = leg.sinr ?: c.sinr,
                    sinrReported = if (leg.sinr != null) false else c.sinrReported,
                    beam = leg.ssbIndex ?: c.beam,
                )
            } else if (nrArfcn != null && nrPci != null) {
                cells += RadioCell(
                    rat = Rat.NR,
                    role = CellRole.SECONDARY,
                    pci = nrPci,
                    arfcn = nrArfcn,
                    band = band,
                    bandwidthKhz = leg.bandwidthKhz,
                    rsrp = leg.rsrp,
                    rsrq = leg.rsrq,
                    sinr = leg.sinr,
                    beam = leg.ssbIndex,
                )
            }
        }
        mergeNrScells(cells)
        return cells.ordered()
    }

    /**
     * Activated NR SCells into a secondary or neighbour row of the same channel and PCI, or appended. A configured one is
     * no serving cell.
     */
    private fun mergeNrScells(cells: MutableList<RadioCell>) {
        val claimedNr = HashSet<Int>()
        for (sc in nrSecondaries.filter { it.active }) {
            val at = cells.indices.firstOrNull { index ->
                val c = cells[index]
                index !in claimedNr && c.rat == Rat.NR && c.role != CellRole.PRIMARY && c.pci == sc.pci &&
                    (c.arfcn == null || c.arfcn == sc.arfcn)
            }
            if (at != null) {
                val c = cells[at]
                cells[at] = c.copy(
                    role = CellRole.SECONDARY,
                    arfcn = sc.arfcn,
                    band = sc.band ?: c.band,
                    bandwidthKhz = sc.bandwidthKhz ?: c.bandwidthKhz,
                    rsrp = sc.rsrp ?: c.rsrp,
                    rsrq = sc.rsrq ?: c.rsrq,
                )
                claimedNr += at
            } else {
                cells += RadioCell(
                    rat = Rat.NR,
                    role = CellRole.SECONDARY,
                    pci = sc.pci,
                    arfcn = sc.arfcn,
                    band = sc.band,
                    bandwidthKhz = sc.bandwidthKhz,
                    rsrp = sc.rsrp,
                    rsrq = sc.rsrq,
                )
                claimedNr += cells.lastIndex
            }
        }
    }

    private fun buildDiag(serving: RadioCell?): DiagStats? {
        gsm?.let { g ->
            if (g.txDbm == null && g.timingAdvance == null) return null
            return DiagStats(
                windowMs = 1_000L,
                carriers = emptyList(),
                nr = emptyList(),
                gsm = DiagGsm(ci = null, dedicated = null, txDbm = g.txDbm, timingAdvance = g.timingAdvance),
                ratesMeasured = false,
            )
        }
        val lteList = ArrayList<DiagCarrier>()
        primary?.let { lte ->
            val pEarfcn = lte.earfcn ?: serving?.arfcn
            val pPci = lte.pci ?: serving?.pci
            if (pEarfcn != null && pPci != null) {
                lteList += DiagCarrier(
                    slot = 0,
                    earfcn = pEarfcn.toLong(),
                    pci = pPci,
                    band = lte.band ?: serving?.band ?: lteBandForEarfcn(pEarfcn),
                    bandwidthMhz = (lte.bandwidthKhz ?: serving?.bandwidthKhz)?.let { it / 1000.0 },
                    state = 2,
                    rsrp = lte.rsrp ?: serving?.rsrp,
                    rsrq = lte.rsrq ?: serving?.rsrq,
                    sinr = lte.sinr ?: serving?.sinr,
                    transportBlocks = 0,
                    mbps = 0.0,
                    ulMbps = null,
                    bler = null,
                    mcs = null,
                    rbs = rbDl,
                    modulation = dlModulation,
                    rank = rank,
                    transmissionMode = lte.transmissionMode,
                    txAntennas = null,
                    rxAntennas = null,
                    rsrpRx = lte.rsrpRx,
                    rsrqRx = lte.rsrqRx,
                    // The page has only the rank last reported, so the whole second counts as that one.
                    ranks = rank?.takeIf { it in 1..4 }?.let { last -> List(4) { if (it == last - 1) 1L else 0L } },
                    ulRbs = rbUl,
                    ulModulation = ulModulation,
                    // Exynos pages give no CQI of the PCell; Android has it.
                    cqi0 = (cqi ?: serving?.takeIf { it.rat == Rat.LTE }?.cqi)?.toDouble(),
                    cwModulation = cwModulation,
                    ulEarfcn = lte.ulEarfcn?.toLong(),
                )
            }
        }
        for ((index, sc) in secondaries.toSortedMap()) {
            val earfcn = sc.earfcn ?: continue
            val pci = sc.pci ?: continue
            lteList += DiagCarrier(
                slot = index,
                earfcn = earfcn.toLong(),
                pci = pci,
                band = sc.band ?: lteBandForEarfcn(earfcn),
                bandwidthMhz = sc.bandwidthKhz?.let { it / 1000.0 },
                state = if (sc.active) 2 else 1,
                rsrp = sc.rsrp,
                rsrq = sc.rsrq,
                sinr = sc.sinr,
                transportBlocks = 0,
                mbps = 0.0,
                ulMbps = null,
                bler = null,
                mcs = null,
                rbs = null,
                modulation = null,
                rank = null,
                transmissionMode = sc.transmissionMode,
                txAntennas = null,
                rxAntennas = null,
                ulConfigured = sc.ulConfigured,
                ulEarfcn = sc.ulEarfcn?.toLong(),
            )
        }
        val nrList = ArrayList<DiagNrCarrier>()
        nr?.let { leg ->
            val nrServing = serving?.takeIf { kind.sa && it.rat == Rat.NR }
            val arfcn = leg.arfcn ?: nrServing?.arfcn
            val pci = leg.pci ?: nrServing?.pci
            if (arfcn != null && pci != null) {
                nrList += DiagNrCarrier(
                    cc = 0,
                    pcell = true,
                    pci = pci,
                    arfcn = arfcn.toLong(),
                    dlArfcn = null,
                    band = leg.band ?: nrServing?.band ?: soleNrBand(arfcn.toLong()),
                    bandwidthMhz = (leg.bandwidthKhz ?: nrServing?.bandwidthKhz)?.let { (it / 1000.0).roundToInt() },
                    scsKhz = leg.scsKhz,
                    maxLayers = null,
                    rsrp = leg.rsrp ?: nrServing?.rsrp,
                    rsrq = leg.rsrq ?: nrServing?.rsrq,
                    sinr = leg.sinr ?: nrServing?.sinr,
                    cqi = leg.cqi,
                    ri = leg.ri,
                    transportBlocks = 0,
                    mbps = 0.0,
                    ulMbps = null,
                    bler = null,
                    mcs = leg.mcs?.toDouble(),
                    rbs = null,
                    layers = leg.layers?.toDouble(),
                    modulation = leg.modulation,
                    rxAntennas = null,
                    ulMcs = leg.ulMcs?.toDouble(),
                    ulModulation = leg.ulModulation,
                    ulLayers = leg.ulLayers?.toDouble(),
                    ulPower = leg.puschDbm,
                    ulPucch = leg.pucchDbm,
                    ssb = leg.ssbIndex,
                )
                // A configured SCell is listed as the modem's readings list one: a carrier with no serving cell.
                for (sc in nrSecondaries) {
                    nrList += DiagNrCarrier(
                        cc = sc.id,
                        pcell = false,
                        pci = sc.pci,
                        arfcn = sc.arfcn.toLong(),
                        dlArfcn = null,
                        band = sc.band ?: soleNrBand(sc.arfcn.toLong()),
                        bandwidthMhz = sc.bandwidthKhz?.let { it / 1_000 },
                        scsKhz = null,
                        maxLayers = null,
                        rsrp = sc.rsrp,
                        rsrq = sc.rsrq,
                        sinr = null,
                        cqi = null,
                        ri = null,
                        transportBlocks = 0,
                        mbps = 0.0,
                        ulMbps = null,
                        bler = null,
                        mcs = null,
                        rbs = null,
                        layers = null,
                        modulation = null,
                        rxAntennas = null,
                        ulArfcn = sc.ulArfcn?.toLong(),
                        ulConfigured = sc.ulConfigured,
                    )
                }
            }
        }
        if (lteList.isEmpty() && nrList.isEmpty() && nr?.rrcState == null) return null
        return DiagStats(
            windowMs = 1_000L, carriers = lteList, nr = nrList, nrRrcState = nr?.rrcState, ratesMeasured = false, totals = totals,
            speech = call?.codecs,
            callLink = call?.takeIf { it.access != null || it.outgoing != null }?.let { CallLink(null, null, null, it.access, it.outgoing) },
        )
    }
}

/** The NR cell's channel report (CQI, rank) and last DL / UL grants, as far as a screen proves them. */
internal data class Grants(
    val cqi: Int? = null,
    val rank: Int? = null,
    val mcs: Int? = null,
    val modulation: String? = null,
    val layers: Int? = null,
    val ulMcs: Int? = null,
    val ulModulation: String? = null,
    val ulLayers: Int? = null,
)

/** What [ServiceModeParser.read] made of one screen: its kind, the report (if any), and which rows it read. */
internal data class ServiceModeRead(
    val kind: ServiceModeKind,
    val report: ServiceModeReport?,
    /** Figures read, `name=value unit`, in screen order. */
    val fields: List<String>,
    /** Non-blank rows no pattern read. */
    val unmatched: List<String>,
)

/**
 * Reads `*#0011#` screens of the three layouts. Every pattern is anchored to the start of a row (rows come trimmed of
 * spaces and `_`), so a label never matches inside another row. A value without a known meaning or unit is not read.
 */
internal object ServiceModeParser {
    // The MNC is printed without leading zeros ("420-4").
    private val SERVING_PLMN = Regex("""^Serving PLMN\s*\(\s*(\d{3})\s*-\s*(\d{1,3})F?\s*\)\s*-\s*([A-Za-z0-9_]+)""", RegexOption.IGNORE_CASE)
    private val SLOT = Regex("""^Slot\s+([1-9])\b""", RegexOption.IGNORE_CASE)
    private val MENU_ROW = Regex("""^\[[0-9A-Za-z*#]]\s+\S""")
    private val CA_ROW = Regex("""^(?:UL-)?CA-(?:Act|Add)\b""", RegexOption.IGNORE_CASE)

    // Snapdragon LTE.
    private val S_LTE_RRC = Regex("""^LTE RRC\s*:.*?\bBAND\s*:\s*(\d+)(?:\s+BW\s*:\s*(\d+(?:\.\d+)?)(?:\s*MHz)?\b)?""", RegexOption.IGNORE_CASE)
    private val S_LTE_STATE = Regex("""^LTE RRC\s*:\s*([A-Za-z]+)""", RegexOption.IGNORE_CASE)
    // SCell rows may repeat their `(Sn)` prefix.
    private val S_EARFCN = Regex("""^(?:\(S\d+\)\s*)?Earfcn\s*:\s*(\d+)\s*,\s*PCI\s*:\s*(\d+)""", RegexOption.IGNORE_CASE)
    // An uplink SCell: `UL-CA-Add(S1) UL-BW:20MHz`, then `UL-Earfcn:19348`, under its downlink block.
    private val S_UL_CA = Regex("""^UL-CA-(?:Add|Act)\s*\(S(\d+)\)""", RegexOption.IGNORE_CASE)
    private val S_UL_EARFCN = Regex("""^UL-Earfcn\s*:\s*(\d+)""", RegexOption.IGNORE_CASE)
    private val S_UL_CA_NONE = Regex("""^UL[- ]CA Not Configured""", RegexOption.IGNORE_CASE)
    // A row longer than the screen's 31 characters is cut: an SNR left ending in "." has lost a digit and is not read.
    private val S_LEVELS = Regex("""^(?:\(S\d+\)\s*)?RSRP\s*:\s*(-?\d+)\s+RSRQ\s*:\s*(-?\d+)\s+SNR\s*:\s*(?:(-?\d+(?:\.\d+)?)(?![.\d])|-?\d+\.$)""", RegexOption.IGNORE_CASE)
    // Case-sensitive: a CDMA 1x block above the LTE rows prints `TX pwr : -128 dBm`.
    private val S_TX = Regex("""^Tx Pwr\s*:\s*(-?\d+)\s*dBm""")
    private val S_TAC = Regex("""\bTAC\((\d+)\)""")
    private val S_MIMO = Regex("""^PCC MIMO Configured\s*:\s*(\d)\s*$""", RegexOption.IGNORE_CASE)
    private val S_MOD = Regex("""^(DL|UL)\s+Modulation-Layer[1-4]\s*:\s*(\S+)""", RegexOption.IGNORE_CASE)
    // `CA-Act` an activated SCell, `CA-Add` a configured one, like Exynos `CA:ACTIVATED` / `CA:ADDED`.
    private val S_CA = Regex("""^CA-(Act|Add)\s*\(S(\d+)\)\s*BAND\s*:\s*(\d+)\s*BW\s*:\s*(\d+(?:\.\d+)?)\s*MHz""", RegexOption.IGNORE_CASE)
    // The PCC's transmission mode, in the block that follows the CA rows.
    private val S_TM = Regex("""^TM_MODE\s*:\s*(\d+)\s*$""", RegexOption.IGNORE_CASE)
    // What a configured SCell's level rows print without a measurement: the top of both scales together, and SNR 0.0.
    private const val ADDED_NO_RSRP = -44.0
    private const val ADDED_NO_RSRQ = -3.0

    // Snapdragon NR (5G SA page, or the NR leg of an LTE page).
    private val S_NR_RSRP = Regex("""^NR5G[_ ]RSRP\s*:\s*(-?\d+)""", RegexOption.IGNORE_CASE)
    private val S_NR_SINR = Regex("""^NR5G[_ ]SINR\s*:\s*(-?\d+(?:\.\d+)?)""", RegexOption.IGNORE_CASE)
    private val S_NR_RSRQ = Regex("""^NR5G[_ ]RSRQ\s*:\s*(-?\d+)""", RegexOption.IGNORE_CASE)
    private val S_NR_ARFCN = Regex("""^NR_E?ARFCN\s*:\s*(\d+)""", RegexOption.IGNORE_CASE)
    private val S_NR_PCI = Regex("""^NR_PCI\s*:\s*(\d+)""", RegexOption.IGNORE_CASE)
    private val S_NR_BAND = Regex("""^NR_BAND\s*:\s*n(\d+)""", RegexOption.IGNORE_CASE)
    private val S_NR_SSB = Regex("""^NR_SSB_Index\s*:\s*(\d+)""", RegexOption.IGNORE_CASE)
    // `NR_BW: 100MHz BWP : 255/-1` prints the BWP apart, so the width is the carrier's.
    private val S_NR_BW = Regex("""^NR_BW\s*:\s*(\d+)(?:\s*MHz)?(?:\s+BWP\s*:\s*-?\d+\s*/\s*-?\d+)?\s*$""", RegexOption.IGNORE_CASE)
    private val S_NR_SCS = Regex("""^NR_SCS\s*:\s*(\d+)\s*kHz""", RegexOption.IGNORE_CASE)
    private val S_NR_TX = Regex("""^NR_Tx Pwr\s*:\s*(-?\d+)\s*dBm""", RegexOption.IGNORE_CASE)
    private val S_NR_TX_CHANNEL = Regex("""^NR_Tx Phy Channel Type\s*:\s*(PUSCH|PUCCH)\b""", RegexOption.IGNORE_CASE)
    private val S_NR_RRC = Regex("""^NR_RRC\s*:\s*([A-Za-z_]+)""", RegexOption.IGNORE_CASE)
    // NR SA CA blocks: a head row, then `BAND : n28  BW : 10MHz`, `NRARFCN : 156510  PCI : 394`, and on an `Act`
    // block `RSRP : -110  RSRQ: -12` (−140 / −43 where the modem has no level).
    private val S_NR_SCC = Regex("""^NR SA (Add|Act) CA SCC ID\s*:\s*(\d+)\s*$""", RegexOption.IGNORE_CASE)
    private val S_NR_UL_SCC = Regex("""^NR SA UL SCC ID\s*:\s*(\d+)\s*$""", RegexOption.IGNORE_CASE)
    private val S_SCC_BAND = Regex("""^BAND\s*:\s*n(\d+)\s+BW\s*:\s*(\d+)\s*MHz\s*$""", RegexOption.IGNORE_CASE)
    private val S_SCC_CHANNEL = Regex("""^NRARFCN\s*:\s*(\d+)\s+PCI\s*:\s*(\d+)\s*$""", RegexOption.IGNORE_CASE)
    private val S_SCC_LEVELS = Regex("""^RSRP\s*:\s*(-?\d+)\s+RSRQ\s*:\s*(-?\d+)\s*$""", RegexOption.IGNORE_CASE)
    private const val SCC_NO_RSRP = -140.0
    private const val SCC_NO_RSRQ = -43.0

    // Snapdragon GSM.
    private val S_GSM_BAND = Regex("""^(?:GSM|DCS|PCS)(850|900|1800|1900)\s*:""", RegexOption.IGNORE_CASE)
    private val S_GSM_BCCH = Regex("""\bBCCH\s*:\s*(\d+)""", RegexOption.IGNORE_CASE)
    private val S_GSM_RX = Regex("""^Rx Pwr\s*:\s*(-?\d+)""", RegexOption.IGNORE_CASE)

    // Exynos LTE.
    private val E_BAND = Regex("""^Band\s*:\s*(\d+)\s+BW\s*:\s*(\d+(?:\.\d+)?)\s*MHz""", RegexOption.IGNORE_CASE)
    private val E_FREQ = Regex("""^DL & UL Frequency\s*:\s*(\d+)\s*/\s*(\d+)""", RegexOption.IGNORE_CASE)
    private val E_RANK = Regex("""^MIMO Mode/MIMO RI\s*:.*/\s*(\d+)\s*$""", RegexOption.IGNORE_CASE)
    private val E_CELL = Regex("""^ServingCellID\s*:\s*(0x[0-9A-Fa-f]+?)(?=PCI:|\s|$)(?:\s*PCI\s*:\s*(\d+))?""")
    // The number before the PCI is no 28-bit cell identity (values 3, 11, 17 on real pages): not read.
    private val E_CELL_SHORT = Regex("""^Serving Cell ID\s*:\s*\d+\s*\(\s*PCI\s*:\s*(\d+)\s*\)""", RegexOption.IGNORE_CASE)
    private val E_PLMN = Regex("""^Registered PLMN\s*:\s*(\d{3})\s+(\d{2,3})\b""", RegexOption.IGNORE_CASE)
    private val E_LEVELS = Regex("""^RSRP\s*:\s*(-?\d+)\s+RSRQ\s*:\s*(-?\d+)\s+RSSI\s*:\s*(-?\d+)""", RegexOption.IGNORE_CASE)
    private val E_TAC_SINR = Regex("""^TAC\s*:\s*(\d+)\s+SINR\s*:\s*(-?\d+)""", RegexOption.IGNORE_CASE)
    private val E_TX = Regex("""^Tx Pwr\s*:\s*(-?\d+)\s*$""", RegexOption.IGNORE_CASE)
    private val E_TM = Regex("""^PCell TM\s*:\s*(\d+)""", RegexOption.IGNORE_CASE)
    private val E_RB = Regex("""^RB\(DL/UL\)\s*:\s*(\d+)\s*/\s*(\d+)""", RegexOption.IGNORE_CASE)
    private val E_SCELL = Regex("""^\(S(\d+)\)BAND\s*:\s*(\d+)\s*,\s*BW\s*:\s*(\d+(?:\.\d+)?)\s*Mhz\s*,\s*DL\s*:\s*(\d+)""", RegexOption.IGNORE_CASE)
    private val E_SCELL_PCI = Regex("""^\(S(\d+)\)PCI\s*:\s*(\d+)\s*,\s*TM\s*:\s*(\d+)""", RegexOption.IGNORE_CASE)
    private val E_SCELL_LEVELS = Regex("""^\(S(\d+)\)RSRP\s*:\s*(-?\d+)\s*,\s*RSRQ\s*:\s*(-?\d+)\s*,\s*SINR\s*:\s*(?:(-?\d+)|--)""", RegexOption.IGNORE_CASE)
    // `CA:ACTIVATED, SC_NUM:2`; `CA:ADDED` and an `(Sn)ADD,WB_CQI:--,RI:--` row mark configured SCells (SINR `--`).
    private val E_CA_STATE = Regex("""^CA\s*:\s*([A-Za-z]+)""")
    private val E_SCELL_ADDED = Regex("""^\(S(\d+)\)ADD\s*,""")
    // `ULCA:NONE, UL_SC_NUM:0`: no SCell sends; `(S1)ULCA ADD, BAND:7` / `(S1)ULCA ACT, BAND:7`: S1 has an uplink.
    private val E_ULCA_STATE = Regex("""^ULCA\s*:\s*([A-Za-z]+)""")
    private val E_SCELL_ULCA = Regex("""^\(S(\d+)\)ULCA\s+(?:ADD|ACT)\s*,\s*BAND\s*:\s*(\d+)""", RegexOption.IGNORE_CASE)
    // The PCell's last grants: `LTE TP ALL DL:6Mbps,UL:0Mbps` (whole Mbit/s, SCells included) says whether anything was
    // sent; `DL MCS1:6` / `DL MCS2:4` / `UL MCS1:2` print each codeword's modulation order (only 0, 2, 4, 6 and 8 on real
    // pages, never an MCS index), `<Invalid>65535` none. Without traffic the rows keep the last grant's values.
    private val E_LTE_TP = Regex("""^LTE TP ALL DL\s*:\s*(\d+(?:\.\d+)?)\s*M\w*\s*,\s*UL\s*:\s*(\d+(?:\.\d+)?)""", RegexOption.IGNORE_CASE)
    private val E_DL_QM = Regex("""^DL MCS([12])\s*:\s*(\d+)\s*$""", RegexOption.IGNORE_CASE)
    private val E_UL_QM = Regex("""^UL MCS1\s*:\s*(\d+)\s*$""", RegexOption.IGNORE_CASE)

    // Exynos NR: the NR block of an LTE page carries the `NR` prefixes, the 5G SA page the same rows without them.
    // `NR-CHBW` / `CHBW` is not read as the carrier's width: it showed 50 on a 90 MHz n41 carrier.
    private val E_NSA_LEG = Regex("""^NR Band\s*:\s*(\d+)\s*,\s*NR-ARFCN\s*:\s*(\d+)""", RegexOption.IGNORE_CASE)
    private val E_NSA_SSB = Regex("""^NR-SSB Index\s*:\s*(\d+)""", RegexOption.IGNORE_CASE)
    private val E_NSA_RSRP = Regex("""^NR-SSB RSRP\s*:\s*(-?\d+)""", RegexOption.IGNORE_CASE)
    private val E_NSA_SCS = Regex("""^NR-SCS\s*:\s*(\d+)""", RegexOption.IGNORE_CASE)
    private val E_NSA_TX = Regex("""^NR Tx Pwr\s*:\s*(-?\d+)""", RegexOption.IGNORE_CASE)
    private val E_NR_LEG = Regex("""^Band\s*:\s*(\d+)\s*,\s*ARFCN\s*:\s*(\d+)""", RegexOption.IGNORE_CASE)
    // Newer pages split it: `Band: 78`, then `ARFCN: SSB(643296) Mid(643334)`; the SSB value is the one-row form's ARFCN.
    private val E_NR_BAND = Regex("""^Band\s*:\s*(\d+)\s*$""", RegexOption.IGNORE_CASE)
    private val E_NR_SSB_ARFCN = Regex("""^ARFCN\s*:\s*SSB\s*\(\s*(\d+)\s*\)""", RegexOption.IGNORE_CASE)
    private val E_NR_SSB = Regex("""^SSB Index\s*:\s*(\d+)""", RegexOption.IGNORE_CASE)
    private val E_NR_RSRP = Regex("""^SSB RSRP\s*:\s*(-?\d+)""", RegexOption.IGNORE_CASE)
    private val E_NR_SCS = Regex("""^SCS\s*:\s*(\d+)\s*$""", RegexOption.IGNORE_CASE)
    private val E_NR_RRC = Regex("""^RRC\s*:\s*([A-Za-z_]+)""", RegexOption.IGNORE_CASE)
    private val E_PCI = Regex("""^PCI\s*:\s*(\d+)\s*$""", RegexOption.IGNORE_CASE)
    private val E_MCC_MNC = Regex("""^MCC\s*:\s*(\d{3})\s+MNC\s*:\s*(\d{2,3})\b""", RegexOption.IGNORE_CASE)
    private val E_ENDC = Regex("""^ENDC Status\s*:\s*([A-Za-z]+)""", RegexOption.IGNORE_CASE)
    // `NR SINR: 10, RI: 0, CQI: 15` (the LTE page's NR block) / `SINR: 30, RI: 0, CQI: 15` (SA page). RI is the report's
    // field, rank − 1: 0…3 on real pages, never 4, and 3 wherever 4 layers were sent. All three 0: no report.
    private val E_NSA_RI_CQI = Regex("""^NR SINR\s*:\s*-?\d+\s*,\s*RI\s*:\s*(\d+)\s*,\s*CQI\s*:\s*(\d+)""", RegexOption.IGNORE_CASE)
    private val E_NR_RI_CQI = Regex("""^SINR\s*:\s*-?\d+\s*,\s*RI\s*:\s*(\d+)\s*,\s*CQI\s*:\s*(\d+)""", RegexOption.IGNORE_CASE)
    // The NR rate rows say whether a grant was sent that way in the last second: `TP DL:NR 58Mbps,LTE 7Mbps` and
    // `TP UL:NR 1Mbps,LTE 0Mbps` (LTE page), `TP DL: 72Mbps` / `TP UL: 2Mbps` (SA page). Without traffic the grant rows
    // below keep the last grant's values.
    private val E_NSA_TP = Regex("""^TP (DL|UL)\s*:\s*NR\s*(\d+(?:\.\d+)?)\s*M(?:\w*\s*,\s*LTE\s*(\d+(?:\.\d+)?)\s*M)?""", RegexOption.IGNORE_CASE)
    private val E_NR_TP = Regex("""^TP (DL|UL)\s*:\s*(\d+(?:\.\d+)?)\s*M""", RegexOption.IGNORE_CASE)
    // The last grant: `MCS DL/UL : 14/24`, or `MCS DL:22 TYPE:256-QAM` and `MCS UL:24 TYPE: 256-QAM` (every index and type
    // on real pages fits a table of TS 38.214 5.1.3.1); layers `numLayer DL : 4` / `numLayer UL : 1`, older
    // `numLayer : 2, DL BLER: 0` (DL). The BLER there has no unit and is not read.
    private val E_NR_MCS_PAIR = Regex("""^MCS DL/UL\s*:\s*(\d+)\s*/\s*(\d+)""", RegexOption.IGNORE_CASE)
    private val E_NR_MCS = Regex("""^MCS (DL|UL)\s*:\s*(\d+)\s*TYPE\s*:\s*(\S+)""", RegexOption.IGNORE_CASE)
    private val E_NR_LAYERS = Regex("""^numLayer (DL|UL)\s*:\s*(\d+)""", RegexOption.IGNORE_CASE)
    private val E_NR_LAYERS_OLD = Regex("""^numLayer\s*:\s*(\d+)\s*,\s*DL BLER""", RegexOption.IGNORE_CASE)
    // `<NR CA Information>`: `[S1]SCellIdx: 2`, `[S1]PCI: 649`, `[S1]BandId: 28, BW: 10`, `[S1]SsbAbsFreq: 156510`,
    // `[S1]SCellStatus: Deactivated`; an uplink as `[S2]<NR SA UL SCC>`, `[S2]BandId(3) BW(20)`, `[S2]NRARFCN(354020)
    // PCI(18)`, none as `[S1]<No NR SA UL SCC>`. `SecCellRsRsp/Rsq` name no reference signal and are not read.
    private val E_SCC_ROW = Regex("""^\[S(\d+)]\s*(.*)$""")
    private val E_SCC_INDEX = Regex("""^SCellIdx\s*:\s*(\d+)\s*$""", RegexOption.IGNORE_CASE)
    private val E_SCC_PCI = Regex("""^PCI\s*:\s*(\d+)\s*$""", RegexOption.IGNORE_CASE)
    private val E_SCC_BAND = Regex("""^BandId\s*:\s*(\d+)(?:\s*,\s*BW\s*:\s*(\d+))?\s*$""", RegexOption.IGNORE_CASE)
    private val E_SCC_SSB = Regex("""^SsbAbsFreq\s*:\s*(\d+)\s*$""", RegexOption.IGNORE_CASE)
    private val E_SCC_STATUS = Regex("""^SCellStatus\s*:\s*(Activated|Deactivated)\s*$""", RegexOption.IGNORE_CASE)
    private val E_SCC_UL = Regex("""^<(No )?NR SA UL SCC>\s*$""", RegexOption.IGNORE_CASE)
    private val E_SCC_UL_BAND = Regex("""^BandId\((\d+)\)\s*BW\((\d+)\)\s*$""", RegexOption.IGNORE_CASE)
    private val E_SCC_UL_CHANNEL = Regex("""^NRARFCN\((\d+)\)\s*PCI\((\d+)\)\s*$""", RegexOption.IGNORE_CASE)

    // Exynos GSM.
    private val E_GSM_BAND = Regex("""\bBand\s*:\s*(DCS1800|PCS1900|[EP]?GSM900|GSM850)\b""", RegexOption.IGNORE_CASE)
    private val E_GSM_BCCH = Regex("""^BCCH arfcn\s*:\s*(\d+)\s*,\s*Rx Lvl\s*:\s*(-?\d+)""", RegexOption.IGNORE_CASE)
    private val E_GSM_TCH = Regex("""^TCH Rx Lvl\s*:\s*-?\d+""", RegexOption.IGNORE_CASE)
    private val E_GSM_TA = Regex("""^Timing Advance\s*:\s*(\d+)""", RegexOption.IGNORE_CASE)

    // MediaTek.
    private val M_LTE_RRC = Regex("""^LTE RRC\s*:.*?\bBAND\s*:\s*(\d+)""", RegexOption.IGNORE_CASE)
    private val M_BW = Regex("""^BW\s*:\s*(\d+(?:\.\d+)?)\s*MHz""", RegexOption.IGNORE_CASE)
    private val M_LEVELS = Regex("""^RSRP\s*:\s*(-?\d+)\s*,\s*RSRQ\s*:\s*(-?\d+)\s*,\s*SNR\s*:\s*(-?\d+)""", RegexOption.IGNORE_CASE)
    private val M_RI_CQI = Regex("""^RI\s*:\s*(\d+)\s+CQI\s*:\s*(\d+)""", RegexOption.IGNORE_CASE)
    private val M_MOD = Regex("""^MOD\(QAM\)\s*:\s*DL\s*:\s*([^,]+?)\s*,\s*UL\s*:\s*(\S+)""", RegexOption.IGNORE_CASE)
    private val M_NR_LEG = Regex("""^NR Band\s*:\s*(\d+)\s*,\s*NARFCN\s*:\s*(\d+)""", RegexOption.IGNORE_CASE)
    private val M_NR_PCI = Regex("""^NR PCI\s*:\s*(\d+)\s*,\s*SCS\s*:\s*(\d+)\s*KHz""", RegexOption.IGNORE_CASE)
    // `NR CHBW: n, BWP ID: n` is the active BWP's width (10 in idle, 25 connected on one 25 MHz carrier): not read.
    private val M_NR_SSB = Regex("""^NR\b.*\bSSB ID\s*:\s*(\d+)""", RegexOption.IGNORE_CASE)
    private val M_NR_LEVELS = Regex("""^NR RSRP\s*:\s*(-?\d+)\s*,\s*RSRQ\s*:\s*(-?\d+)""", RegexOption.IGNORE_CASE)
    private val M_NR_RI_CQI = Regex("""^NR RI\s*:\s*(\d+)\s*,\s*CQI\s*:\s*(\d+)""", RegexOption.IGNORE_CASE)
    private val M_NR_LAYERS = Regex("""^# of DL layer\s*:\s*(\d+)""", RegexOption.IGNORE_CASE)
    private val M_NR_RRC = Regex("""^NR RRC\s*:\s*([A-Za-z_]+)""", RegexOption.IGNORE_CASE)
    private val M_NR_TX = Regex("""^NR TX Pwr\s*:\s*(-?\d+(?:\.\d+)?)""", RegexOption.IGNORE_CASE)
    private val M_LTE_CONNECTED = Regex("""^LTE RRC\s*:\s*CONN""", RegexOption.IGNORE_CASE)
    // The PCell per receive chain: `R0 RSRP: -105, RSRQ: -10, SNR:1` (the NR block's `R0 RSRP : -100` has no RSRQ).
    private val M_CHAIN = Regex("""^R([01])\s+RSRP\s*:\s*(-?\d+)\s*,\s*RSRQ\s*:\s*(-?\d+)""", RegexOption.IGNORE_CASE)
    // The NR leg's last grants: `MCS DL Idx 1: 0, Type 1: QPSK` (`Idx 2: 255` none), `MCS UL Idx: 20, Type: 256QAM`,
    // `# of DL layer: 2, DL BLER: 0`, `# of UL layer: 1`; traffic from `TP DL ALL: 0.0 Mbps` / `TP UL ALL: 1.1 Mbps`,
    // with NR's share on the next row (`TP NR: 1.1, LTE: 0.0`) where LTE carries some.
    private val M_NR_MCS_DL = Regex("""^MCS DL Idx 1\s*:\s*(\d+)\s*,\s*Type 1\s*:\s*(\S+)""", RegexOption.IGNORE_CASE)
    private val M_NR_MCS_UL = Regex("""^MCS UL Idx\s*:\s*(\d+)\s*,\s*Type\s*:\s*(\S+)""", RegexOption.IGNORE_CASE)
    private val M_NR_UL_LAYERS = Regex("""^# of UL layer\s*:\s*(\d+)""", RegexOption.IGNORE_CASE)
    private val M_TP_ALL = Regex("""^TP (DL|UL) ALL\s*:\s*(\d+(?:\.\d+)?)""", RegexOption.IGNORE_CASE)
    private val M_TP_NR = Regex("""^TP NR\s*:\s*(\d+(?:\.\d+)?)(?:\s*,\s*LTE\s*:\s*(\d+(?:\.\d+)?))?""", RegexOption.IGNORE_CASE)

    // The call's codec. Snapdragon (MediaTek has the row's place: `UNKNOWN - kbit/s`): `EVS:SWB 24.4 kbit/s`, in newer
    // firmware the rate on the next row. Exynos: `RAT:MO VoLTE, CODEC:EVS_SWB(32K)`, then `VC:DL : 24.400k, UL : 24.400k`;
    // older `VC : 24.400(VOLTE SWB)`, which names the bandwidth and not the codec.
    private val S_CODEC = Regex("""^(EVS|AMR)[:_-](NB|WB|SWB|FB)(?:\s+(?:-\s*)?(\d+(?:\.\d+)?)\s*kbit\s?/s\b.*)?$""", RegexOption.IGNORE_CASE)
    private val S_CODEC_RATE = Regex("""^(\d+(?:\.\d+)?)\s*kbit\s?/s\b""", RegexOption.IGNORE_CASE)
    private val E_CALL = Regex("""^RAT\s*:\s*(MO|MT)\s+(VoLTE|VoNR)\s*,\s*CODEC\s*:\s*(?:(EVS|AMR)_(NB|WB|SWB|FB)\b)?""", RegexOption.IGNORE_CASE)
    private val E_CALL_RATES = Regex("""^VC\s*:\s*DL\s*:\s*(\d+(?:\.\d+)?)k\s*,\s*UL\s*:\s*(\d+(?:\.\d+)?)k""", RegexOption.IGNORE_CASE)
    private val E_CALL_OLD = Regex("""^VC\s*:\s*(\d+(?:\.\d+)?)\s*\(\s*(VoLTE|VoNR)\s+(NB|WB|SWB|FB)\s*\)""", RegexOption.IGNORE_CASE)

    /** Codec rates, kbit/s: EVS primary (TS 26.441 table 1), AMR (TS 26.071), AMR-WB (TS 26.171). */
    private val EVS_KBPS = setOf(5.9, 7.2, 8.0, 9.6, 13.2, 16.4, 24.4, 32.0, 48.0, 64.0, 96.0, 128.0)
    private val AMR_KBPS = setOf(4.75, 5.15, 5.9, 6.7, 7.4, 7.95, 10.2, 12.2)
    private val AMR_WB_KBPS = setOf(6.6, 8.85, 12.65, 14.25, 15.85, 18.25, 19.85, 23.05, 23.85)

    /** LTE levels a page can show, dBm / dB; a row with another value prints no measurement. */
    private val RSRP_RANGE = -160.0..-20.0
    private val RSRQ_RANGE = -50.0..20.0

    /** Transmit powers a phone can have, dBm; pages also print 85 and the like for none. */
    private val TX_RANGE = -60.0..40.0

    /** LTE channel widths, kHz (TS 36.101 5.6). */
    private val LTE_WIDTHS_KHZ = setOf(1_400, 3_000, 5_000, 10_000, 15_000, 20_000)

    /** NR channel widths, MHz (TS 38.101-1 5.3.2, TS 38.101-2 5.3.2). */
    private val NR_WIDTHS_MHZ = setOf(5, 10, 15, 20, 25, 30, 35, 40, 45, 50, 60, 70, 80, 90, 100, 200, 400)

    /** The row of SIM [sim] in the SIM menu: `[2] SIM2 INFORMATION`, or `STACK 2` in a stack menu. */
    fun simRow(sim: Int): Regex = Regex("""^\s*(?:\[\d]\s*SIM$sim\s+INFORMATION\b|.*\bSTACK\s*$sim\b)""", RegexOption.IGNORE_CASE)

    /** The layout of a screen from its rows. */
    fun kind(lines: List<String>): ServiceModeKind {
        val first = lines.firstOrNull { it.isNotBlank() }?.trim().orEmpty()
        val rat = lines.firstNotNullOfOrNull { SERVING_PLMN.find(it.trim()) }?.groupValues?.get(3)?.uppercase()
        if (first.startsWith("BASIC INFORMATION (SIM", ignoreCase = true)) {
            return when {
                rat == null -> ServiceModeKind.MEDIATEK_OTHER
                rat.startsWith("LTE") -> ServiceModeKind.MEDIATEK_LTE
                rat.startsWith("NR") -> ServiceModeKind.MEDIATEK_NR
                else -> ServiceModeKind.MEDIATEK_OTHER
            }
        }
        if (rat != null) {
            return when {
                rat.startsWith("LTE") -> ServiceModeKind.SNAPDRAGON_LTE
                rat.startsWith("NR") -> ServiceModeKind.SNAPDRAGON_NR
                rat == "GSM" -> ServiceModeKind.SNAPDRAGON_GSM
                else -> ServiceModeKind.SNAPDRAGON_OTHER
            }
        }
        val lteCellRow = lines.any { row ->
            val r = row.trimStart()
            r.startsWith("ServingCellID:", ignoreCase = true) || E_CELL_SHORT.containsMatchIn(r)
        }
        if ((first.equals("LTE-BASIC Info", ignoreCase = true) || lteCellRow) &&
            lines.any { it.trimStart().startsWith("Registered PLMN:", ignoreCase = true) }
        ) {
            return ServiceModeKind.EXYNOS_LTE
        }
        if (first.equals("NR-BASIC Info", ignoreCase = true)) return ServiceModeKind.EXYNOS_NR
        if (first.equals("2G-BASIC Info", ignoreCase = true)) return ServiceModeKind.EXYNOS_GSM
        if (first.equals("Select STACK", ignoreCase = true) || lines.any { MENU_ROW.containsMatchIn(it.trim()) }) {
            return ServiceModeKind.MENU
        }
        return ServiceModeKind.UNKNOWN
    }

    /** Reads [screen]: its kind, the report when the kind is read and the serving cell is on it, and the rows read. */
    fun read(screen: ServiceModeScreen): ServiceModeRead {
        val lines = screen.lines.map { it.trim() }
        val kind = kind(lines)
        val rows = Rows(lines)
        val report = when (kind) {
            ServiceModeKind.SNAPDRAGON_LTE -> snapdragonLte(screen.atMs, kind, rows)
            ServiceModeKind.SNAPDRAGON_NR -> snapdragonNrSa(screen.atMs, kind, rows)
            ServiceModeKind.SNAPDRAGON_GSM -> snapdragonGsm(screen.atMs, kind, rows)
            ServiceModeKind.EXYNOS_LTE -> exynosLte(screen.atMs, kind, rows)
            ServiceModeKind.EXYNOS_NR -> exynosNrSa(screen.atMs, kind, rows)
            ServiceModeKind.EXYNOS_GSM -> exynosGsm(screen.atMs, kind, rows)
            ServiceModeKind.MEDIATEK_LTE -> mediatekLte(screen.atMs, kind, rows)
            ServiceModeKind.MEDIATEK_NR -> mediatekNrSa(screen.atMs, kind, rows)
            else -> null
        }
        val called = if (report != null && !kind.gsm) report.copy(call = call(rows)) else report
        return ServiceModeRead(kind, called, rows.fields.toList(), rows.unmatched())
    }

    /** The screen's rows, which of them a pattern read, and the figures read. */
    private class Rows(val lines: List<String>) {
        private val used = BooleanArray(lines.size)
        val fields = ArrayList<String>()

        class Hit(val index: Int, val groupValues: List<String>) {
            fun int(group: Int): Int? = groupValues.getOrNull(group)?.takeIf { it.isNotEmpty() }?.toIntOrNull()
            fun double(group: Int): Double? = groupValues.getOrNull(group)?.takeIf { it.isNotEmpty() }?.toDoubleOrNull()
            fun text(group: Int): String? = groupValues.getOrNull(group)?.takeIf { it.isNotEmpty() }
        }

        /** The first row in [from] until [until] that [regex] matches, marked as read. */
        fun find(regex: Regex, from: Int = 0, until: Int = lines.size): Hit? {
            for (i in from.coerceAtLeast(0) until until.coerceAtMost(lines.size)) {
                val match = regex.find(lines[i]) ?: continue
                used[i] = true
                return Hit(i, match.groupValues)
            }
            return null
        }

        /** Every row in [from] until [until] that [regex] matches, marked as read. */
        fun all(regex: Regex, from: Int = 0, until: Int = lines.size): List<Hit> {
            val out = ArrayList<Hit>()
            for (i in from.coerceAtLeast(0) until until.coerceAtMost(lines.size)) {
                val match = regex.find(lines[i]) ?: continue
                used[i] = true
                out += Hit(i, match.groupValues)
            }
            return out
        }

        /** Like [find], but the row is marked as read only by [use]: for a value a condition may leave unread. */
        fun peek(regex: Regex, from: Int = 0, until: Int = lines.size): Hit? {
            for (i in from.coerceAtLeast(0) until until.coerceAtMost(lines.size)) {
                val match = regex.find(lines[i]) ?: continue
                return Hit(i, match.groupValues)
            }
            return null
        }

        /** Every row [regex] matches, not marked as read. */
        fun peekAll(regex: Regex): List<Hit> = lines.indices.mapNotNull { i -> regex.find(lines[i])?.let { Hit(i, it.groupValues) } }

        /** [hit]'s row as read; returns [value]. */
        fun <T> use(hit: Hit?, value: T?): T? {
            if (hit != null && value != null) used[hit.index] = true
            return value
        }

        fun indexOf(regex: Regex, from: Int = 0): Int? = (from until lines.size).firstOrNull { regex.containsMatchIn(lines[it]) }

        fun <T> note(name: String, value: T?, unit: String = ""): T? {
            if (value != null) fields += if (unit.isEmpty()) "$name=$value" else "$name=$value $unit"
            return value
        }

        fun unmatched(): List<String> = lines.indices.filter { !used[it] && lines[it].isNotBlank() }.map { lines[it] }
    }

    private fun call(rows: Rows): ServiceModeCall? {
        val head = rows.find(E_CALL)
        if (head != null) {
            val rates = rows.find(E_CALL_RATES, from = head.index + 1, until = head.index + 2)
            fun codec(rate: Int) = head.text(3)?.let { codec(it, head.groupValues[4], rates?.double(rate)) }
            return ServiceModeCall(
                codecs = SpeechCodecs(rows.note("codec DL", codec(1)), rows.note("codec UL", codec(2))),
                access = accessOf(rows.note("call", head.text(2))),
                outgoing = rows.note("outgoing", head.text(1).equals("MO", ignoreCase = true)),
            )
        }
        val one = rows.find(S_CODEC)
        if (one != null) {
            val rate = one.double(3) ?: rows.find(S_CODEC_RATE, from = one.index + 1, until = one.index + 2)?.double(1)
            val codec = rows.note("codec", codec(one.groupValues[1], one.groupValues[2], rate))
            return ServiceModeCall(SpeechCodecs(codec, codec))
        }
        val old = rows.find(E_CALL_OLD) ?: return null
        // The rate tells the codec, unless both have it on this bandwidth (NB 5.9).
        val band = old.groupValues[3]
        val rate = old.double(1)
        val name = listOf("EVS", "AMR").filter { rate in ratesOf(it, band) }.singleOrNull()
        val codec = rows.note("codec", name?.let { codec(it, band, rate) })
        return ServiceModeCall(SpeechCodecs(codec, codec), access = accessOf(rows.note("call", old.text(2))))
    }

    private fun accessOf(name: String?): ImsVoice? = when (name?.uppercase()) {
        "VOLTE" -> ImsVoice.LTE
        "VONR" -> ImsVoice.NR
        else -> null
    }

    private fun ratesOf(codec: String, band: String): Set<Double> = when {
        codec.equals("EVS", ignoreCase = true) -> EVS_KBPS
        band.equals("NB", ignoreCase = true) -> AMR_KBPS
        band.equals("WB", ignoreCase = true) -> AMR_WB_KBPS
        else -> emptySet()
    }

    /** As the modem's own reports name it ([SpeechCodecs]); without a rate where [kbps] is none of the codec's. */
    private fun codec(name: String, band: String, kbps: Double?): String {
        val codec = when {
            !name.equals("AMR", ignoreCase = true) -> "EVS-${band.uppercase()}"
            band.equals("NB", ignoreCase = true) -> "AMR"
            else -> "AMR-${band.uppercase()}"
        }
        val rate = kbps?.takeIf { it in ratesOf(name, band) } ?: return codec
        return codec + " " + rate.toString().removeSuffix(".0")
    }

    private fun slot(rows: Rows): Int? = rows.note("slot", rows.find(SLOT)?.int(1))?.let { it - 1 }

    private fun snapdragonLte(atMs: Long, kind: ServiceModeKind, rows: Rows): ServiceModeReport? {
        val plmn = rows.find(SERVING_PLMN) ?: return null
        rows.note("PLMN", "${plmn.groupValues[1]}-${plmn.groupValues[2]}")
        val slot = slot(rows)
        val caStart = rows.indexOf(CA_ROW) ?: rows.lines.size
        val rrc = rows.find(S_LTE_RRC, until = caStart)
        val earfcnRow = rows.find(S_EARFCN, until = caStart)
        val levels = rows.find(S_LEVELS, until = caStart)
        val pcell = lteCarrier(
            rows,
            band = rrc?.int(1),
            widthMhz = rrc?.double(2),
            earfcn = earfcnRow?.int(1),
            pci = earfcnRow?.int(2),
            rsrp = levels?.double(1),
            rsrq = levels?.double(2),
            rssi = null,
            sinr = levels?.double(3),
            tm = rows.find(S_TM)?.int(1),
        )
        // The row names no uplink channel, so the power is not shown as any channel's.
        val lteTx = power(rows, "LTE Tx", rows.find(S_TX, until = caStart)?.double(1), sends = rows.peek(S_LTE_STATE, until = caStart)?.text(1)?.startsWith("CONN", ignoreCase = true))
        // The PCC's MIMO and modulation rows follow the CA blocks on some pages.
        rows.note("PCC MIMO Configured", rows.find(S_MIMO)?.int(1))
        val tac = rows.note("TAC", rows.find(S_TAC, until = caStart)?.int(1)?.takeIf { it in 0..65_534 })
        val mods = rows.all(S_MOD)
        val dlMod = rows.note("DL modulation", highest(mods.filter { it.groupValues[1].equals("DL", true) }.map { it.groupValues[2] }))
        val ulMod = rows.note("UL modulation", highest(mods.filter { it.groupValues[1].equals("UL", true) }.map { it.groupValues[2] }))

        val secondaries = sortedMapOf<Int, ServiceModeCarrier>()
        var i = caStart
        while (i < rows.lines.size) {
            val ca = rows.find(S_CA, from = i, until = i + 1)
            if (ca == null) {
                i++
                continue
            }
            val end = rows.indexOf(CA_ROW, i + 1) ?: rows.lines.size
            val active = ca.text(1).equals("Act", ignoreCase = true)
            val index = ca.int(2) ?: 0
            val e = rows.find(S_EARFCN, from = i + 1, until = end)
            val l = rows.find(S_LEVELS, from = i + 1, until = end)
            if (index > 0) {
                rows.note("S$index", if (active) "active" else "configured")
                // A level row with a value no report can carry is no measurement, nor are the rest of its values.
                val rsrp = l?.double(1)
                val rsrq = l?.double(2)
                val noLevels = (!active && rsrp == ADDED_NO_RSRP && rsrq == ADDED_NO_RSRQ) ||
                    (rsrp != null && rsrp !in RSRP_RANGE) || (rsrq != null && rsrq !in RSRQ_RANGE)
                secondaries[index] = lteCarrier(
                    rows, prefix = "S$index ",
                    band = ca.int(3), widthMhz = ca.double(4), earfcn = e?.int(1), pci = e?.int(2),
                    rsrp = rsrp.takeUnless { noLevels }, rsrq = rsrq.takeUnless { noLevels }, rssi = null,
                    sinr = l?.double(3)?.takeUnless { noLevels || (!active && it == 0.0) }, tm = null,
                ).copy(active = active)
            }
            i = end
        }
        for (ul in rows.all(S_UL_CA)) {
            val index = ul.int(1) ?: continue
            val sc = secondaries[index] ?: continue
            val channel = rows.find(S_UL_EARFCN, from = ul.index + 1, until = ul.index + 3)?.int(1)
            secondaries[index] = sc.copy(
                ulConfigured = rows.note("S$index UL", true),
                ulEarfcn = rows.note("S$index UL EARFCN", uplink(sc.earfcn, channel)),
            )
        }
        if (rows.find(S_UL_CA_NONE) != null) {
            for ((index, sc) in secondaries) if (sc.ulConfigured == null) secondaries[index] = sc.copy(ulConfigured = rows.note("S$index UL", false))
        }
        val nr = snapdragonNr(rows)
        if (pcell.earfcn == null || pcell.pci == null) return null
        return ServiceModeReport(
            atMs = atMs, kind = kind, simSlot = slot, mcc = plmn.groupValues[1], mnc = plmn.groupValues[2],
            tac = tac, primary = pcell, dlModulation = dlMod, ulModulation = ulMod, secondaries = secondaries, nr = nr,
            totals = SourceTotals(lteTxPower = lteTx, nrTxPower = nr?.txDbm).orNone(),
        )
    }

    private fun snapdragonNrSa(atMs: Long, kind: ServiceModeKind, rows: Rows): ServiceModeReport? {
        val plmn = rows.find(SERVING_PLMN) ?: return null
        rows.note("PLMN", "${plmn.groupValues[1]}-${plmn.groupValues[2]}")
        val slot = slot(rows)
        val nr = snapdragonNr(rows) ?: return null
        if (nr.arfcn == null && nr.pci == null) return null
        return ServiceModeReport(
            atMs = atMs, kind = kind, simSlot = slot, mcc = plmn.groupValues[1], mnc = plmn.groupValues[2], nr = nr,
            nrSecondaries = snapdragonNrScells(rows), totals = SourceTotals(nrTxPower = nr.txDbm).orNone(),
        )
    }

    /**
     * The NR SA SCell blocks; one without its channel row is not read. A `UL SCC` block numbers the uplink SCells apart
     * (its ID 1 can be the downlink's ID 2): it goes to the one downlink SCell of its PCI and band, else nowhere.
     */
    private fun snapdragonNrScells(rows: Rows): List<ServiceModeNrScc> {
        class Block(val band: Int?, val widthMhz: Int?, val arfcn: Int, val pci: Int, val channelRow: Int)
        fun block(head: Int): Block? {
            val bandRow = rows.find(S_SCC_BAND, from = head + 1, until = head + 2)
            val channel = rows.find(S_SCC_CHANNEL, from = head + 1, until = head + 3) ?: return null
            return Block(
                band = bandRow?.int(1)?.takeIf { it in 1..1_024 },
                widthMhz = bandRow?.int(2)?.takeIf { it in NR_WIDTHS_MHZ },
                arfcn = channel.int(1)?.takeIf { it in 0..3_279_165 } ?: return null,
                pci = channel.int(2)?.takeIf { it in 0..1_007 } ?: return null,
                channelRow = channel.index,
            )
        }
        val out = ArrayList<ServiceModeNrScc>()
        for (head in rows.all(S_NR_SCC)) {
            val id = head.int(2) ?: continue
            val active = head.text(1).equals("Act", ignoreCase = true)
            val b = block(head.index) ?: continue
            val levels = if (active) rows.find(S_SCC_LEVELS, from = b.channelRow + 1, until = b.channelRow + 2) else null
            val name = "NR S$id"
            rows.note(name, if (active) "active" else "configured")
            out += ServiceModeNrScc(
                id = id,
                active = active,
                arfcn = rows.note("$name ARFCN", b.arfcn)!!,
                pci = rows.note("$name PCI", b.pci)!!,
                band = rows.note("$name band", b.band ?: soleNrBand(b.arfcn.toLong())),
                bandwidthKhz = rows.note("$name width", b.widthMhz?.let { it * 1_000 }, "kHz"),
                rsrp = rows.note("$name SS-RSRP", levels?.double(1)?.takeIf { it != SCC_NO_RSRP && it in -160.0..-20.0 }, "dBm"),
                rsrq = rows.note("$name SS-RSRQ", levels?.double(2)?.takeIf { it != SCC_NO_RSRQ && it in -50.0..20.0 }, "dB"),
            )
        }
        for (head in rows.all(S_NR_UL_SCC)) {
            val ul = block(head.index) ?: continue
            val match = out.indices.filter { out[it].pci == ul.pci && (ul.band == null || out[it].band == ul.band) }.singleOrNull() ?: continue
            out[match] = out[match].copy(ulArfcn = rows.note("NR S${out[match].id} UL ARFCN", ul.arfcn), ulConfigured = true)
        }
        return out
    }

    private fun snapdragonNr(rows: Rows): ServiceModeNr? {
        // The one-row `NR-RSRP: … SINR: … RSRQ: …` form is not read: filled, it is longer than a row and is cut.
        val rsrp = rows.find(S_NR_RSRP)?.double(1)
        val sinr = rows.find(S_NR_SINR)?.double(1)
        val rsrq = rows.find(S_NR_RSRQ)?.double(1)
        val arfcn = rows.find(S_NR_ARFCN)?.int(1)?.takeIf { it in 0..3_279_165 }
        val rrc = rows.find(S_NR_RRC)?.text(1)
        // Idle, the row keeps the last connection's power.
        val tx = rows.find(S_NR_TX)?.double(1)?.takeIf { it in TX_RANGE && !rrc.equals("IDLE", ignoreCase = true) }
        val channel = rows.find(S_NR_TX_CHANNEL)?.text(1)?.uppercase()
        return nrLeg(
            rows,
            arfcn = arfcn,
            pci = rows.find(S_NR_PCI)?.int(1),
            band = rows.find(S_NR_BAND)?.int(1),
            widthMhz = rows.find(S_NR_BW)?.int(1),
            rsrp = rsrp,
            rsrq = rsrq,
            sinr = sinr,
            ssb = rows.find(S_NR_SSB)?.int(1),
            scs = rows.find(S_NR_SCS)?.int(1),
            rrc = rrc,
            pusch = tx.takeIf { channel == "PUSCH" },
            pucch = tx.takeIf { channel == "PUCCH" },
            unnamedTx = tx.takeIf { channel == null },
        )
    }

    private fun snapdragonGsm(atMs: Long, kind: ServiceModeKind, rows: Rows): ServiceModeReport? {
        val plmn = rows.find(SERVING_PLMN) ?: return null
        rows.note("PLMN", "${plmn.groupValues[1]}-${plmn.groupValues[2]}")
        val slot = slot(rows)
        val band = rows.note("band", rows.find(S_GSM_BAND)?.int(1), "MHz")
        val arfcn = rows.note("ARFCN", rows.find(S_GSM_BCCH)?.int(1)?.takeIf { it in 0..1_023 })
        val rssi = rows.note("RSSI", rows.find(S_GSM_RX)?.double(1)?.takeIf { it in -120.0..-20.0 }, "dBm")
        val tx = rows.note("Tx", rows.find(S_TX)?.int(1)?.takeIf { it in -10..43 }, "dBm")
        if (arfcn == null) return null
        return ServiceModeReport(
            atMs = atMs, kind = kind, simSlot = slot, mcc = plmn.groupValues[1], mnc = plmn.groupValues[2],
            gsm = ServiceModeGsm(arfcn = arfcn, bandMhz = band, rssiDbm = rssi, txDbm = tx),
        )
    }

    private fun exynosLte(atMs: Long, kind: ServiceModeKind, rows: Rows): ServiceModeReport? {
        val plmn = rows.find(E_PLMN) ?: return null
        rows.note("PLMN", "${plmn.groupValues[1]}-${plmn.groupValues[2]}")
        val bandRow = rows.find(E_BAND)
        val freq = rows.find(E_FREQ)
        val cell = rows.find(E_CELL)
        val shortCell = if (cell == null) rows.find(E_CELL_SHORT) else null
        val levels = rows.find(E_LEVELS)
        val tacSinr = rows.find(E_TAC_SINR)
        val cellId = rows.note("cell id", cell?.text(1)?.drop(2)?.toLongOrNull(16)?.takeIf { it in 0L..268_435_455L })
        val pcell = lteCarrier(
            rows,
            band = bandRow?.int(1),
            widthMhz = bandRow?.double(2),
            earfcn = freq?.int(1),
            pci = cell?.int(2) ?: shortCell?.int(1),
            rsrp = levels?.double(1),
            rsrq = levels?.double(2),
            rssi = levels?.double(3),
            sinr = tacSinr?.double(2),
            tm = rows.find(E_TM)?.int(1),
        ).let { it.copy(ulEarfcn = rows.note("UL EARFCN", uplink(it.earfcn, freq?.int(2)))) }
        val tac = rows.note("TAC", tacSinr?.int(1)?.takeIf { it in 0..65_534 })
        val rank = rows.note("rank", rows.find(E_RANK)?.int(1)?.takeIf { it in 1..8 })
        // The row names no uplink channel, so the power is not shown as any channel's.
        val lteTx = power(rows, "LTE Tx", rows.find(E_TX)?.double(1), sends = rows.peek(E_NR_RRC)?.text(1)?.equals("CONNECTED", ignoreCase = true))
        // The PCell's last grants, only from a screen that shows traffic that way.
        val tp = rows.find(E_LTE_TP)
        val dlSent = rows.note("LTE DL sent", tp?.double(1)?.let { it > 0 })
        val ulSent = rows.note("LTE UL sent", tp?.double(2)?.let { it > 0 })
        val rb = rows.peek(E_RB)
        val rbDl = rows.note("RB DL", rows.use(rb, rb?.int(1)?.takeIf { dlSent == true && it in 0..110 }))?.toDouble()
        val rbUl = rows.note("RB UL", rows.use(rb, rb?.int(2)?.takeIf { ulSent == true && it in 0..110 }))?.toDouble()
        val dlQm = rows.peekAll(E_DL_QM).associateBy { it.int(1) }
        val codewords = (1..2).map { word ->
            val row = dlQm[word]
            rows.note("DL modulation CW${word - 1}", rows.use(row, row?.int(2)?.takeIf { dlSent == true }?.let(::modulationOrder)))
        }
        val cwModulation = codewords.takeIf { list -> list.any { it != null } }
        val ulQm = rows.peek(E_UL_QM)
        val ulMod = rows.note("UL modulation", rows.use(ulQm, ulQm?.int(1)?.takeIf { ulSent == true }?.let(::modulationOrder)))

        val secondaries = sortedMapOf<Int, ServiceModeCarrier>()
        val caState = rows.note("CA", rows.find(E_CA_STATE)?.text(1)?.uppercase())
        val added = rows.all(E_SCELL_ADDED).mapNotNullTo(HashSet()) { it.int(1) }
        val ulNone = rows.note("ULCA", rows.find(E_ULCA_STATE)?.text(1)?.uppercase()) == "NONE"
        val ulBands = rows.all(E_SCELL_ULCA).mapNotNull { hit -> hit.int(1)?.let { it to hit.int(2) } }.toMap()
        val heads = rows.all(E_SCELL)
        val pcis = rows.all(E_SCELL_PCI).associateBy { it.int(1) }
        val scellLevels = rows.all(E_SCELL_LEVELS).associateBy { it.int(1) }
        for (head in heads) {
            val index = head.int(1)?.takeIf { it > 0 } ?: continue
            // A configured SCell is listed as such and is no serving cell, as on Snapdragon pages.
            val active = caState != "ADDED" && index !in added
            rows.note("S$index", if (active) "active" else "configured")
            val p = pcis[index]
            val l = scellLevels[index]
            val sc = lteCarrier(
                rows, prefix = "S$index ",
                band = head.int(2), widthMhz = head.double(3), earfcn = head.int(4), pci = p?.int(2),
                rsrp = l?.double(2), rsrq = l?.double(3), rssi = null, sinr = l?.double(4), tm = p?.int(3),
            )
            val ul = when {
                index in ulBands -> (ulBands[index] == null || ulBands[index] == sc.band).takeIf { it }
                ulNone -> false
                else -> null
            }
            secondaries[index] = sc.copy(active = active, ulConfigured = rows.note("S$index UL", ul))
        }
        val nr = exynosNsa(rows)
        if (pcell.earfcn == null && cellId == null) return null
        // Beside an NR leg its block splits the same second between the two; the LTE block's own row counts another one.
        val shares = if (nr != null) rows.peekAll(E_NSA_TP) else emptyList()
        fun share(way: String, group: Int) = shares.firstOrNull { it.text(1).equals(way, ignoreCase = true) }?.double(group)
        val totals = SourceTotals(
            lteDown = rows.note("LTE DL", share("DL", 3) ?: tp?.double(1), "Mbps"),
            lteUp = rows.note("LTE UL", share("UL", 3) ?: tp?.double(2), "Mbps"),
            nrDown = rows.note("NR DL", share("DL", 2), "Mbps"),
            nrUp = rows.note("NR UL", share("UL", 2), "Mbps"),
            lteTxPower = lteTx,
            nrTxPower = nr?.txDbm,
        )
        return ServiceModeReport(
            atMs = atMs, kind = kind, simSlot = null, mcc = plmn.groupValues[1], mnc = plmn.groupValues[2],
            cellId = cellId, tac = tac, primary = pcell, rank = rank, rbDl = rbDl, rbUl = rbUl,
            dlModulation = highest(codewords.filterNotNull()), ulModulation = ulMod, cwModulation = cwModulation,
            secondaries = secondaries, nr = nr, nrSecondaries = if (nr != null) exynosNrScells(rows) else emptyList(),
            totals = totals.orNone(),
        )
    }

    private fun exynosNsa(rows: Rows): ServiceModeNr? {
        val leg = rows.find(E_NSA_LEG) ?: return null
        // The LTE connection carries the NR leg's reports while EN-DC is active.
        val endc = rows.note("ENDC", rows.find(E_ENDC)?.text(1)?.uppercase())
        val connected = rows.note("RRC", rows.find(E_NR_RRC)?.text(1)?.uppercase()) == "CONNECTED" && endc != "INACTIVE"
        // The row names no uplink channel.
        val tx = power(rows, "NR Tx", rows.find(E_NSA_TX, from = leg.index)?.double(1), sends = connected)
        val grants = exynosGrants(rows, leg.index, E_NSA_TP, E_NSA_RI_CQI, connected)
        return nrLeg(
            rows,
            arfcn = leg.int(2),
            pci = rows.find(E_PCI, from = leg.index + 1)?.int(1),
            band = leg.int(1),
            widthMhz = null,
            rsrp = rows.find(E_NSA_RSRP, from = leg.index)?.double(1),
            rsrq = null,
            sinr = null,
            ssb = rows.find(E_NSA_SSB, from = leg.index)?.int(1),
            scs = rows.find(E_NSA_SCS, from = leg.index)?.int(1),
            rrc = null,
            grants = grants,
        )?.copy(txDbm = tx)
    }

    /**
     * The NR cell's channel report and last grants on an Exynos page from row [from] on: CQI and rank only while
     * [connected] (an idle page keeps the last connection's), MCS, modulation and layers only in a direction the page's
     * rate row ([tp]) shows traffic in.
     */
    private fun exynosGrants(rows: Rows, from: Int, tp: Regex, csi: Regex, connected: Boolean): Grants {
        val rates = rows.peekAll(tp).filter { it.index >= from }
        val dlRate = rates.firstOrNull { it.text(1).equals("DL", ignoreCase = true) }
        val ulRate = rates.firstOrNull { it.text(1).equals("UL", ignoreCase = true) }
        val dlSent = rows.note("NR DL sent", rows.use(dlRate, dlRate?.double(2)?.let { it > 0 }))
        val ulSent = rows.note("NR UL sent", rows.use(ulRate, ulRate?.double(2)?.let { it > 0 }))
        val report = rows.peek(csi, from = from)
        val cqi = report?.int(2)?.takeIf { connected && it in 1..15 }
        val rank = report?.int(1)?.takeIf { cqi != null && it in 0..7 }?.plus(1)
        rows.use(report, cqi)
        val pair = rows.peek(E_NR_MCS_PAIR, from = from)
        val typed = rows.peekAll(E_NR_MCS).filter { it.index >= from }
        val dlTyped = typed.firstOrNull { it.text(1).equals("DL", ignoreCase = true) }
        val ulTyped = typed.firstOrNull { it.text(1).equals("UL", ignoreCase = true) }
        val layers = rows.peekAll(E_NR_LAYERS).filter { it.index >= from }
        val dlLayers = layers.firstOrNull { it.text(1).equals("DL", ignoreCase = true) }
        val ulLayers = layers.firstOrNull { it.text(1).equals("UL", ignoreCase = true) }
        val oldLayers = if (dlLayers == null) rows.peek(E_NR_LAYERS_OLD, from = from) else null
        fun mcs(value: Int?) = value?.takeIf { it in 0..31 }
        fun layerCount(value: Int?) = value?.takeIf { it in 1..8 }
        return Grants(
            cqi = cqi,
            rank = rank,
            mcs = if (dlSent == true) rows.use(dlTyped, mcs(dlTyped?.int(2))) ?: rows.use(pair, mcs(pair?.int(1))) else null,
            modulation = if (dlSent == true) rows.use(dlTyped, dlTyped?.text(3)?.let(::normalizeModulation)) else null,
            layers = if (dlSent == true) rows.use(dlLayers, layerCount(dlLayers?.int(2))) ?: rows.use(oldLayers, layerCount(oldLayers?.int(1))) else null,
            ulMcs = if (ulSent == true) rows.use(ulTyped, mcs(ulTyped?.int(2))) ?: rows.use(pair, mcs(pair?.int(2))) else null,
            ulModulation = if (ulSent == true) rows.use(ulTyped, ulTyped?.text(3)?.let(::normalizeModulation)) else null,
            ulLayers = if (ulSent == true) rows.use(ulLayers, layerCount(ulLayers?.int(2))) else null,
        )
    }

    /**
     * The NR SCells of an Exynos `<NR CA Information>` block, by `[Sn]` rows: the SSB channel (`SsbAbsFreq`), PCI, band
     * and status, and whether it has an uplink (`<NR SA UL SCC>` of its band, or `<No NR SA UL SCC>`). Widths (`BW`) are
     * not read: this page's `CHBW` is no carrier width either.
     */
    private fun exynosNrScells(rows: Rows): List<ServiceModeNrScc> {
        class Block {
            var index: Int? = null
            var pci: Int? = null
            var band: Int? = null
            var ssb: Int? = null
            var active: Boolean? = null
            var uplink: Boolean? = null
            var ulBand: Int? = null
            var ulArfcn: Int? = null
            var ulPci: Int? = null
        }
        val blocks = sortedMapOf<Int, Block>()
        for (row in rows.peekAll(E_SCC_ROW)) {
            val n = row.int(1) ?: continue
            val b = blocks.getOrPut(n) { Block() }
            val rest = row.text(2) ?: continue
            fun <T> take(regex: Regex, value: (Rows.Hit) -> T?): Boolean {
                val m = regex.find(rest) ?: return false
                rows.use(row, value(Rows.Hit(row.index, m.groupValues)) ?: return false)
                return true
            }
            when {
                take(E_SCC_INDEX) { h -> h.int(1)?.also { b.index = it } } -> Unit
                take(E_SCC_PCI) { h -> h.int(1)?.also { b.pci = it } } -> Unit
                take(E_SCC_BAND) { h -> h.int(1)?.also { b.band = it } } -> Unit
                take(E_SCC_SSB) { h -> h.int(1)?.also { b.ssb = it } } -> Unit
                take(E_SCC_STATUS) { h -> h.text(1)?.equals("Activated", ignoreCase = true)?.also { b.active = it } } -> Unit
                take(E_SCC_UL) { h -> (h.text(1) == null).also { b.uplink = it } } -> Unit
                take(E_SCC_UL_BAND) { h -> h.int(1)?.also { b.ulBand = it } } -> Unit
                take(E_SCC_UL_CHANNEL) { h -> h.int(1)?.also { b.ulArfcn = it; b.ulPci = h.int(2) } } -> Unit
            }
        }
        val out = ArrayList<ServiceModeNrScc>()
        for ((n, b) in blocks) {
            val ssb = b.ssb?.takeIf { it in 0..3_279_165 } ?: continue
            val pci = b.pci?.takeIf { it in 0..1_007 } ?: continue
            val band = b.band?.takeIf { it in 1..1_024 } ?: soleNrBand(ssb.toLong())
            val id = b.index?.takeIf { it in 1..31 } ?: n
            val name = "NR S$id"
            val active = b.active == true
            rows.note(name, if (active) "active" else "configured")
            // The uplink rows' PCI need not be the SCell's (one real page differs): their channel only with the same PCI.
            val uplink = when {
                b.uplink == true && (b.ulBand == null || b.ulBand == band) -> true
                b.uplink == false -> false
                else -> null
            }
            val ul = b.ulArfcn?.takeIf { uplink == true && b.ulPci == pci && it in 0..3_279_165 }
            out += ServiceModeNrScc(
                id = id,
                active = active,
                arfcn = rows.note("$name ARFCN", ssb)!!,
                pci = rows.note("$name PCI", pci)!!,
                band = rows.note("$name band", band),
                ulArfcn = rows.note("$name UL ARFCN", ul),
                ulConfigured = rows.note("$name UL", uplink),
            )
        }
        return out
    }

    private fun exynosNrSa(atMs: Long, kind: ServiceModeKind, rows: Rows): ServiceModeReport? {
        val plmn = rows.find(E_MCC_MNC) ?: return null
        rows.note("PLMN", "${plmn.groupValues[1]}-${plmn.groupValues[2]}")
        val oneRow = rows.find(E_NR_LEG)
        val bandRow = if (oneRow == null) rows.find(E_NR_BAND) else null
        val ssbRow = bandRow?.let { rows.find(E_NR_SSB_ARFCN, from = it.index + 1, until = it.index + 2) }
        val legAt = oneRow?.index ?: ssbRow?.index ?: return null
        val rrc = rows.find(E_NR_RRC)?.text(1)
        // The row names no uplink channel.
        val tx = power(rows, "NR Tx", rows.find(E_TX, from = legAt)?.double(1), sends = rrc?.equals("CONNECTED", ignoreCase = true))
        val nr = nrLeg(
            rows,
            arfcn = oneRow?.int(2) ?: ssbRow?.int(1),
            pci = rows.find(E_PCI, from = legAt + 1)?.int(1),
            band = oneRow?.int(1) ?: bandRow?.int(1),
            widthMhz = null,
            rsrp = rows.find(E_NR_RSRP, from = legAt)?.double(1),
            rsrq = null,
            sinr = null,
            ssb = rows.find(E_NR_SSB, from = legAt)?.int(1),
            scs = rows.find(E_NR_SCS, from = legAt)?.int(1),
            rrc = rrc,
            grants = exynosGrants(rows, legAt, E_NR_TP, E_NR_RI_CQI, rrc.equals("CONNECTED", ignoreCase = true)),
        )?.copy(txDbm = tx) ?: return null
        val rates = rows.peekAll(E_NR_TP)
        fun rate(way: String) = rates.firstOrNull { it.index >= legAt && it.text(1).equals(way, ignoreCase = true) }?.double(2)
        return ServiceModeReport(
            atMs = atMs, kind = kind, simSlot = null, mcc = plmn.groupValues[1], mnc = plmn.groupValues[2], nr = nr,
            nrSecondaries = exynosNrScells(rows),
            totals = SourceTotals(nrDown = rows.note("NR DL", rate("DL"), "Mbps"), nrUp = rows.note("NR UL", rate("UL"), "Mbps"), nrTxPower = tx).orNone(),
        )
    }

    private fun exynosGsm(atMs: Long, kind: ServiceModeKind, rows: Rows): ServiceModeReport? {
        val plmn = rows.find(E_MCC_MNC) ?: return null
        rows.note("PLMN", "${plmn.groupValues[1]}-${plmn.groupValues[2]}")
        val band = rows.note("band", rows.find(E_GSM_BAND)?.text(1)?.filter(Char::isDigit)?.toIntOrNull(), "MHz")
        val bcch = rows.find(E_GSM_BCCH)
        val arfcn = rows.note("ARFCN", bcch?.int(1)?.takeIf { it in 0..1_023 })
        val rssi = rows.note("RSSI", bcch?.double(2)?.takeIf { it in -120.0..-20.0 }, "dBm")
        // A timing advance exists only on a dedicated channel; idle pages show a stale 0.
        val dedicated = rows.find(E_GSM_TCH) != null
        val ta = rows.find(E_GSM_TA)?.int(1)?.takeIf { dedicated && it in 0..63 }
        rows.note("TA", ta)
        if (arfcn == null) return null
        return ServiceModeReport(
            atMs = atMs, kind = kind, simSlot = null, mcc = plmn.groupValues[1], mnc = plmn.groupValues[2],
            gsm = ServiceModeGsm(arfcn = arfcn, bandMhz = band, rssiDbm = rssi, timingAdvance = ta),
        )
    }

    private fun mediatekLte(atMs: Long, kind: ServiceModeKind, rows: Rows): ServiceModeReport? {
        val plmn = rows.find(SERVING_PLMN) ?: return null
        rows.note("PLMN", "${plmn.groupValues[1]}-${plmn.groupValues[2]}")
        val slot = slot(rows)
        val earfcnRow = rows.find(S_EARFCN)
        val levels = rows.find(M_LEVELS)
        val pcell = lteCarrier(
            rows,
            band = rows.find(M_LTE_RRC)?.int(1),
            widthMhz = rows.find(M_BW)?.double(1),
            earfcn = earfcnRow?.int(1),
            pci = earfcnRow?.int(2),
            rsrp = levels?.double(1),
            rsrq = levels?.double(2),
            rssi = null,
            sinr = levels?.double(3),
            tm = null,
        )
        val tac = rows.note("TAC", rows.find(S_TAC)?.int(1)?.takeIf { it in 0..65_534 })
        // A channel report exists only in a connection; an idle page keeps the last one's.
        val connected = rows.indexOf(M_LTE_CONNECTED) != null
        val riCqi = rows.peek(M_RI_CQI)
        val rank = rows.note("rank", rows.use(riCqi, riCqi?.int(1)?.takeIf { connected && it in 1..8 }))
        val cqi = rows.note("CQI", rows.use(riCqi, riCqi?.int(2)?.takeIf { connected && it in 1..15 }))
        val chains = rows.all(M_CHAIN).associateBy { it.int(1) }
        val rsrpRx = listOf(0, 1).map { chains[it]?.double(2)?.takeIf { v -> v in -160.0..-20.0 } }
        val rsrqRx = listOf(0, 1).map { chains[it]?.double(3)?.takeIf { v -> v in -50.0..20.0 } }
        rsrpRx.forEachIndexed { chain, v -> rows.note("RSRP R$chain", v, "dBm") }
        rsrqRx.forEachIndexed { chain, v -> rows.note("RSRQ R$chain", v, "dB") }
        // The row names no uplink channel.
        val lteTx = power(rows, "LTE Tx", rows.find(S_TX)?.double(1), sends = connected)
        val mod = rows.find(M_MOD)
        val dlMod = rows.note("DL modulation", mod?.text(1)?.let(::normalizeModulation))
        val ulMod = rows.note("UL modulation", mod?.text(2)?.let(::normalizeModulation))
        val nr = mediatekNr(rows, sa = false)
        if (pcell.earfcn == null || pcell.pci == null) return null
        return ServiceModeReport(
            atMs = atMs, kind = kind, simSlot = slot, mcc = plmn.groupValues[1], mnc = plmn.groupValues[2],
            tac = tac, primary = pcell.copy(
                rsrpRx = rsrpRx.takeIf { list -> list.any { it != null } },
                rsrqRx = rsrqRx.takeIf { list -> list.any { it != null } },
            ),
            rank = rank, cqi = cqi, dlModulation = dlMod, ulModulation = ulMod, nr = nr,
            totals = mediatekTotals(rows, sa = false).copy(lteTxPower = lteTx, nrTxPower = nr?.txDbm).orNone(),
        )
    }

    private fun mediatekNrSa(atMs: Long, kind: ServiceModeKind, rows: Rows): ServiceModeReport? {
        val plmn = rows.find(SERVING_PLMN) ?: return null
        rows.note("PLMN", "${plmn.groupValues[1]}-${plmn.groupValues[2]}")
        val slot = slot(rows)
        val nr = mediatekNr(rows, sa = true) ?: return null
        if (nr.arfcn == null && nr.pci == null) return null
        return ServiceModeReport(
            atMs = atMs, kind = kind, simSlot = slot, mcc = plmn.groupValues[1], mnc = plmn.groupValues[2], nr = nr,
            totals = mediatekTotals(rows, sa = true).copy(nrTxPower = nr.txDbm).orNone(),
        )
    }

    /** The rates of `TP DL ALL` / `TP UL ALL`; on an LTE page only where the next row splits them into NR and LTE. */
    private fun mediatekTotals(rows: Rows, sa: Boolean): SourceTotals {
        fun way(name: String): Pair<Double?, Double?> {
            val all = rows.peekAll(M_TP_ALL).firstOrNull { it.text(1).equals(name, ignoreCase = true) } ?: return null to null
            if (sa) return null to all.double(2)
            val split = rows.peek(M_TP_NR, from = all.index + 1, until = all.index + 2) ?: return null to null
            return split.double(2) to split.double(1)
        }
        val (lteDown, nrDown) = way("DL")
        val (lteUp, nrUp) = way("UL")
        return SourceTotals(
            lteDown = rows.note("LTE DL", lteDown, "Mbps"), lteUp = rows.note("LTE UL", lteUp, "Mbps"),
            nrDown = rows.note("NR DL", nrDown, "Mbps"), nrUp = rows.note("NR UL", nrUp, "Mbps"),
        )
    }

    /**
     * The transmit power of a row that names no channel, noted as [name]; none while the phone sends nothing ([sends]
     * false: an idle page keeps the last connection's) or for a number no phone sends at.
     */
    private fun power(rows: Rows, name: String, dbm: Double?, sends: Boolean?): Double? =
        dbm?.takeIf { it in TX_RANGE && sends != false }?.also { rows.note(name, it.roundToInt(), "dBm") }

    /** [sa]: a 5G SA page, whose rates are all NR's; an LTE page gives NR's share on its own `TP NR` row. */
    private fun mediatekNr(rows: Rows, sa: Boolean): ServiceModeNr? {
        val leg = rows.find(M_NR_LEG) ?: return null
        val pciScs = rows.find(M_NR_PCI, from = leg.index)
        val levels = rows.find(M_NR_LEVELS, from = leg.index)
        // A channel report exists only in a connection (SA) or while EN-DC is active; an idle page keeps the last one's.
        val connected = if (sa) {
            rows.peek(M_NR_RRC)?.text(1).equals("CONNECTED", ignoreCase = true)
        } else {
            rows.find(E_ENDC)?.text(1).equals("Active", ignoreCase = true)
        }
        val riCqi = rows.peek(M_NR_RI_CQI, from = leg.index)
        fun sent(direction: String): Boolean? {
            val all = rows.peekAll(M_TP_ALL).firstOrNull { it.index > leg.index && it.text(1).equals(direction, ignoreCase = true) } ?: return null
            val nrShare = rows.peek(M_TP_NR, from = all.index + 1, until = all.index + 2)
            val rate = if (nrShare != null) rows.use(nrShare, nrShare.double(1)) else all.double(2).takeIf { sa }
            return rows.note("NR $direction sent", rows.use(all, rate?.let { it > 0 }))
        }
        val dlSent = sent("DL") == true
        val ulSent = sent("UL") == true
        val dl = rows.peek(M_NR_MCS_DL, from = leg.index)
        val ul = rows.peek(M_NR_MCS_UL, from = leg.index)
        val dlLayers = rows.peek(M_NR_LAYERS, from = leg.index)
        val ulLayers = rows.peek(M_NR_UL_LAYERS, from = leg.index)
        val cqi = rows.use(riCqi, riCqi?.int(2)?.takeIf { connected && it in 1..15 })
        val grants = Grants(
            cqi = cqi,
            rank = rows.use(riCqi, riCqi?.int(1)?.takeIf { cqi != null && it in 1..8 }),
            mcs = rows.use(dl, dl?.int(1)?.takeIf { dlSent && it in 0..31 }),
            modulation = rows.use(dl, dl?.text(2)?.takeIf { dlSent }?.let(::normalizeModulation)),
            layers = rows.use(dlLayers, dlLayers?.int(1)?.takeIf { dlSent && it in 1..8 }),
            ulMcs = rows.use(ul, ul?.int(1)?.takeIf { ulSent && it in 0..31 }),
            ulModulation = rows.use(ul, ul?.text(2)?.takeIf { ulSent }?.let(::normalizeModulation)),
            ulLayers = rows.use(ulLayers, ulLayers?.int(1)?.takeIf { ulSent && it in 1..8 }),
        )
        return nrLeg(
            rows,
            arfcn = leg.int(2),
            pci = pciScs?.int(1),
            band = leg.int(1),
            widthMhz = null,
            rsrp = levels?.double(1),
            rsrq = levels?.double(2),
            sinr = null,
            ssb = rows.find(M_NR_SSB, from = leg.index)?.int(1),
            scs = pciScs?.int(2),
            rrc = rows.find(M_NR_RRC)?.text(1),
            unnamedTx = rows.find(M_NR_TX, from = leg.index)?.double(1)?.takeIf { connected && it in TX_RANGE },
            grants = grants,
        )
    }

    private fun lteCarrier(
        rows: Rows,
        prefix: String = "",
        band: Int?,
        widthMhz: Double?,
        earfcn: Int?,
        pci: Int?,
        rsrp: Double?,
        rsrq: Double?,
        rssi: Double?,
        sinr: Double?,
        tm: Int?,
    ): ServiceModeCarrier {
        val e = rows.note("${prefix}EARFCN", earfcn?.takeIf { it in 0..262_143 })
        return ServiceModeCarrier(
            band = rows.note("${prefix}band", band?.takeIf { it in 1..256 } ?: e?.let(::lteBandForEarfcn), ""),
            bandwidthKhz = rows.note("${prefix}width", widthMhz?.let { (it * 1_000).roundToInt() }?.takeIf { it in LTE_WIDTHS_KHZ }, "kHz"),
            earfcn = e,
            pci = rows.note("${prefix}PCI", pci?.takeIf { it in 0..503 }),
            rsrp = rows.note("${prefix}RSRP", rsrp?.takeIf { it in RSRP_RANGE }, "dBm"),
            rsrq = rows.note("${prefix}RSRQ", rsrq?.takeIf { it in RSRQ_RANGE }, "dB"),
            rssi = rows.note("${prefix}RSSI", rssi?.takeIf { it in -160.0..0.0 }, "dBm"),
            sinr = rows.note("${prefix}SINR", sinr?.takeIf { it in -50.0..60.0 }, "dB"),
            transmissionMode = rows.note("${prefix}TM", tm?.takeIf { it in 1..10 }),
        )
    }

    private fun nrLeg(
        rows: Rows,
        arfcn: Int?,
        pci: Int?,
        band: Int?,
        widthMhz: Int?,
        rsrp: Double?,
        rsrq: Double?,
        sinr: Double?,
        ssb: Int?,
        scs: Int?,
        rrc: String?,
        pusch: Double? = null,
        pucch: Double? = null,
        unnamedTx: Double? = null,
        grants: Grants = Grants(),
    ): ServiceModeNr? {
        val a = rows.note("NR ARFCN", arfcn?.takeIf { it in 0..3_279_165 })
        val b = rows.note("NR band", band?.takeIf { it in 1..1_024 } ?: a?.let { soleNrBand(it.toLong()) })
        val nr = ServiceModeNr(
            arfcn = a,
            pci = rows.note("NR PCI", pci?.takeIf { it in 0..1_007 }),
            band = b,
            bandwidthKhz = rows.note("NR width", widthMhz?.takeIf { it in NR_WIDTHS_MHZ }?.let { it * 1_000 }, "kHz"),
            rsrp = rows.note("SS-RSRP", rsrp?.takeIf { it in -160.0..-20.0 }, "dBm"),
            rsrq = rows.note("SS-RSRQ", rsrq?.takeIf { it in -50.0..20.0 }, "dB"),
            sinr = rows.note("SS-SINR", sinr?.takeIf { it in -50.0..60.0 }, "dB"),
            ssbIndex = rows.note("SSB", ssb?.takeIf { it in 0..63 }),
            scsKhz = rows.note("SSB SCS", ssbScs(scs, a, b), "kHz"),
            rrcState = rows.note("NR RRC", rrc?.uppercase()),
            puschDbm = rows.note("PUSCH Tx", pusch, "dBm"),
            pucchDbm = rows.note("PUCCH Tx", pucch, "dBm"),
            txDbm = unnamedTx,
            cqi = rows.note("NR CQI", grants.cqi?.takeIf { it in 0..15 }),
            ri = rows.note("NR rank", grants.rank?.takeIf { it in 1..8 }),
            mcs = rows.note("NR DL MCS", grants.mcs),
            modulation = rows.note("NR DL modulation", grants.modulation),
            layers = rows.note("NR DL layers", grants.layers),
            ulMcs = rows.note("NR UL MCS", grants.ulMcs),
            ulModulation = rows.note("NR UL modulation", grants.ulModulation),
            ulLayers = rows.note("NR UL layers", grants.ulLayers),
        )
        // The page shows the power without the channel it was sent on.
        rows.note("NR Tx (no channel)", unnamedTx?.roundToInt(), "dBm")
        if (nr.arfcn == null && nr.pci == null && nr.rsrp == null && nr.rsrq == null && nr.sinr == null) return null
        return nr
    }

    /**
     * The SSB subcarrier spacing, only if the cell's band allows it: the row is not always the serving cell's (an n78
     * page showing 240 kHz of an NR-DC group).
     */
    private fun ssbScs(scs: Int?, arfcn: Int?, band: Int?): Int? =
        scs?.takeIf { it in nrSsbSpacingsKhz(band, arfcn?.toLong()) }

    /**
     * The uplink EARFCN a row gives, kept only when it pairs with the downlink [earfcn]: rows end at 31 characters,
     * which cuts a 6-digit uplink after a 5-digit downlink (`67036 / 1325`).
     */
    private fun uplink(earfcn: Int?, ul: Int?): Int? = ul?.takeIf { earfcn != null && lteUplinkPairs(earfcn, it) }

    /** A modulation order (bits per symbol, TS 36.211 7.1) as its modulation; 0 and others none. */
    private fun modulationOrder(qm: Int): String? = when (qm) {
        2 -> "QPSK"
        4 -> "16QAM"
        6 -> "64QAM"
        8 -> "256QAM"
        10 -> "1024QAM"
        else -> null
    }

    private fun highest(raw: List<String>): String? =
        raw.mapNotNull(::normalizeModulation).maxByOrNull { MOD_ORDER.indexOf(it) }

    internal fun normalizeModulation(raw: String): String? {
        val compact = raw.uppercase().replace("_", "").replace("-", "").trim()
        return when {
            compact.isEmpty() || compact == "NONE" || compact == "N/A" || compact == "TBD" -> null
            "1024" in compact -> "1024QAM"
            "256" in compact -> "256QAM"
            "64" in compact -> "64QAM"
            "16" in compact -> "16QAM"
            "QPSK" in compact -> "QPSK"
            "BPSK" in compact -> "BPSK"
            else -> null
        }
    }

    private val MOD_ORDER = listOf("BPSK", "QPSK", "16QAM", "64QAM", "256QAM", "1024QAM")
}
