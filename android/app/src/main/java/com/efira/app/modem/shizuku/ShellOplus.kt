package com.efira.app.modem.shizuku

import android.os.Build
import com.efira.app.BuildConfig
import com.efira.app.modem.CellRole
import com.efira.app.modem.ModemJournal
import com.efira.app.modem.NetworkMode
import com.efira.app.modem.RadioCell
import com.efira.app.modem.Rat
import com.efira.app.modem.Reading
import com.efira.app.modem.SimRadio
import com.efira.app.modem.nrArfcnMhz
import com.efira.app.modem.qc.lteBandForEarfcn
import com.efira.app.modem.qc.soleNrBand
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread
import kotlin.math.abs

/**
 * One `CellularQosInfo` sample emitted by ColorOS / OxygenOS / Realme UI's `RadioAtomTracker:D` logger. Only the
 * channel, PCI and band are read, which their names define: the unit and meaning of the `Snr`, bandwidth, BLER,
 * `CalcPower` and `Mtpl` fields are not known.
 */
data class OplusQosSample(
    val subId: Int,
    val rat: Rat,
    val arfcn: Int,
    val pci: Int,
    val band: Int? = null,
    val atMs: Long,
)

/** Unsmoothed serving SINR emitted by `OplusSignalSmooth:D` (`mOrigSignalStrength:`) for one 0-based SIM slot. */
data class OplusSmoothSample(
    val slot: Int,
    val lteSinrDb: Double? = null,
    val nrSinrDb: Double? = null,
    val atMs: Long,
)

/**
 * Stateless parser for ColorOS / OxygenOS / Realme UI telephony logcat lines:
 * - `RadioAtomTracker:D` (`CellularQosInfo<subId>{...}`): 4G/5G channel, PCI and band.
 * - `OplusSignalSmooth:D` (`mOrigSignalStrength:`): raw unsmoothed LTE and NR SINR per SIM slot.
 */
object OplusLogParser {
    private val EPOCH = Regex("""(?:^|\s)(\d{10})\.(\d+)""")
    private val QOS = Regex("""CellularQosInfo(\d+)\{(ModemTs=\d+,\s*)?(4G|5G),\s*(\d+)/(\d+),\s*([^}]*)\}""")
    private val SMOOTH_SLOT = Regex("""OplusSignalSmooth/(\d+)""")
    private val SMOOTH_LTE_SINR = Regex("""mLte=CellSignalStrengthLte[^,}\n]*?\brssnr\s*=\s*(-?\d+)""")
    private val SMOOTH_NR_SINR = Regex("""mNr=CellSignalStrengthNr[:{][^}\n]*?\bssSinr\s*=\s*(-?\d+)""")

    /** Parses a `RadioAtomTracker` line with `-v epoch` timestamp; returns null if not a valid `CellularQosInfo`. */
    fun parseQos(line: String): OplusQosSample? {
        if ("CellularQosInfo" !in line) return null
        val atMs = parseEpochMs(line) ?: return null
        val match = QOS.find(line) ?: return null
        val subId = match.groupValues[1].toIntOrNull() ?: return null
        val rat = when (match.groupValues[3]) {
            "4G" -> Rat.LTE
            "5G" -> Rat.NR
            else -> return null
        }
        val arfcn = match.groupValues[4].toIntOrNull()?.takeIf { it > 0 } ?: return null
        val pciLimit = if (rat == Rat.LTE) 503 else 1007
        val pci = match.groupValues[5].toIntOrNull()?.takeIf { it in 0..pciLimit } ?: return null
        val body = match.groupValues[6]

        val band = fieldInt(body, "Band")?.takeIf { it in 1..261 }

        return OplusQosSample(
            subId = subId,
            rat = rat,
            arfcn = arfcn,
            pci = pci,
            band = band,
            atMs = atMs,
        )
    }

    /** Parses an `OplusSignalSmooth` `mOrigSignalStrength:` line with `-v epoch` timestamp. */
    fun parseSmooth(line: String): OplusSmoothSample? {
        if ("mOrigSignalStrength:" !in line) return null
        val atMs = parseEpochMs(line) ?: return null
        val slot = SMOOTH_SLOT.find(line)?.groupValues?.get(1)?.toIntOrNull() ?: return null
        val lteSinr = SMOOTH_LTE_SINR.find(line)?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it in -20..30 }?.toDouble()
        val nrSinr = SMOOTH_NR_SINR.find(line)?.groupValues?.get(1)?.toIntOrNull()?.takeIf { it in -23..40 }?.toDouble()
        if (lteSinr == null && nrSinr == null) return null
        return OplusSmoothSample(slot = slot, lteSinrDb = lteSinr, nrSinrDb = nrSinr, atMs = atMs)
    }

    private fun parseEpochMs(line: String): Long? {
        val match = EPOCH.find(line) ?: return null
        val sec = match.groupValues[1].toLongOrNull() ?: return null
        val frac = match.groupValues[2].take(3).padEnd(3, '0').toLongOrNull() ?: return null
        return sec * 1_000L + frac
    }

    private fun fieldInt(body: String, name: String): Int? =
        Regex("""\b$name=(-?\d+)""").find(body)?.groupValues?.get(1)?.toIntOrNull()
}

/**
 * Passive OPPO / OnePlus / Realme logcat follower without root: tails `RadioAtomTracker:D` and `OplusSignalSmooth:D`
 * as the shell user (through Shizuku) and merges fresh 4G/5G band and raw SINR into the serving cells of
 * [Reading.Cells].
 */
internal class ShellOplus(
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private data class Key(val subId: Int, val rat: Rat)

    private val qosByKey = ConcurrentHashMap<Key, OplusQosSample>()
    private val qosHeardAt = ConcurrentHashMap<Key, Long>()
    private val smoothBySlot = ConcurrentHashMap<Int, OplusSmoothSample>()
    private val smoothHeardAt = ConcurrentHashMap<Int, Long>()

    @Volatile
    private var tail: Running? = null

    @Volatile
    private var lastSummary: String? = null

    /** True when either `RadioAtomTracker` or `OplusSignalSmooth` has fresh data at [now]. */
    fun hasFresh(now: Long = clock()): Boolean = freshQos(now).isNotEmpty() || freshSmooth(now).isNotEmpty()

    /** One-line summary while fresh OPlus telemetry arrives, for checks and the debug archive; null when idle. */
    val status: String?
        get() = describe(clock())

    /** Starts tailing `RadioAtomTracker:D` and `OplusSignalSmooth:D` if not already running. */
    fun ensure(runner: ShellRunner) {
        if (tail?.alive == true) return
        tail?.stop()
        val process = runCatching { runner.start(COMMAND) }.getOrNull() ?: return
        tail = process
        thread(name = "efira-shell-oplus-log", isDaemon = true) {
            runCatching {
                process.output.bufferedReader().forEachLine(::onLine)
            }
        }
    }

    /** Feeds one raw `logcat -v epoch` line from `RadioAtomTracker` or `OplusSignalSmooth`. */
    internal fun onLine(raw: String) {
        val now = clock()
        OplusLogParser.parseQos(raw)?.let { sample ->
            if (!isFreshTimestamp(sample.atMs, now)) return
            val key = Key(sample.subId, sample.rat)
            qosByKey[key] = sample
            qosHeardAt[key] = now
            recordSummary(now)
            return
        }
        OplusLogParser.parseSmooth(raw)?.let { sample ->
            if (!isFreshTimestamp(sample.atMs, now)) return
            smoothBySlot[sample.slot] = sample
            smoothHeardAt[sample.slot] = now
            recordSummary(now)
        }
    }

    /** Enriches [reading] with fresh OPlus QoS figures (band, NR channel and PCI) and unsmoothed SINR. */
    fun apply(reading: Reading.Cells): Reading.Cells {
        val now = reading.snapshot.takenAt
        val qos = freshQos(now)
        val smooth = freshSmooth(now)
        if (qos.isEmpty() && smooth.isEmpty()) return reading

        var changed = false
        val sims = reading.snapshot.sims.map { sim ->
            val merged = mergeSim(sim, qos, smooth[sim.slot])
            if (merged !== sim) changed = true
            merged
        }
        if (!changed) return reading
        return reading.copy(snapshot = reading.snapshot.copy(sims = sims))
    }

    fun stop() {
        tail?.stop()
        tail = null
        qosByKey.clear()
        qosHeardAt.clear()
        smoothBySlot.clear()
        smoothHeardAt.clear()
        lastSummary = null
    }

    private fun freshQos(now: Long): List<OplusQosSample> = qosByKey.entries.mapNotNull { (key, sample) ->
        val heard = qosHeardAt[key] ?: return@mapNotNull null
        if (now - heard >= FRESH_MS || !isFreshTimestamp(sample.atMs, now)) null else sample
    }

    private fun freshSmooth(now: Long): Map<Int, OplusSmoothSample> {
        val out = HashMap<Int, OplusSmoothSample>()
        for ((slot, sample) in smoothBySlot) {
            val heard = smoothHeardAt[slot] ?: continue
            if (now - heard < FRESH_MS && isFreshTimestamp(sample.atMs, now)) out[slot] = sample
        }
        return out
    }

    private fun isFreshTimestamp(atMs: Long, now: Long): Boolean = now - atMs in -CLOCK_SKEW_MS..FRESH_MS

    private fun recordSummary(now: Long) {
        val summary = describe(now) ?: return
        if (summary != lastSummary) {
            lastSummary = summary
            ModemJournal.add(summary)
        }
    }

    private fun describe(now: Long): String? {
        val qos = freshQos(now)
        val smooth = freshSmooth(now)
        if (qos.isEmpty() && smooth.isEmpty()) return null
        if (qos.isEmpty()) return "OPlus telemetry: raw SINR"
        val tags = qos.sortedWith(compareBy({ it.subId }, { it.rat.ordinal })).map { sample ->
            val band = sample.band ?: when (sample.rat) {
                Rat.LTE -> lteBandForEarfcn(sample.arfcn)
                Rat.NR -> soleNrBand(sample.arfcn.toLong())
                else -> null
            }
            val label = when {
                band != null && sample.rat == Rat.NR -> "n$band"
                band != null -> "B$band"
                else -> sample.rat.label
            }
            label
        }.distinct()
        return "OPlus telemetry: ${tags.joinToString("+")}"
    }

    private fun mergeSim(sim: SimRadio, qos: List<OplusQosSample>, smooth: OplusSmoothSample?): SimRadio {
        val serving = sim.primary ?: return sim
        val forSim = qos.filter { sample -> sim.subscriptionId < 0 || sample.subId == sim.subscriptionId }

        val list = sim.cells.toMutableList()
        var cellsChanged = false

        // 1. Serving LTE cell: band from the matching RadioAtomTracker 4G sample, SINR from OplusSignalSmooth.
        val lteIndex = list.indexOfFirst { it.rat == Rat.LTE && it.role == CellRole.PRIMARY }.takeIf { it >= 0 }
        val lteSample = lteIndex?.let { matchLte(list[it], forSim) }
        if (lteIndex != null) {
            val cell = list[lteIndex]
            val wantsSinr = cell.sinr == null || cell.sinrReported || cell.sinr == 0.0
            val newSinr = if (wantsSinr) smooth?.lteSinrDb else null
            val updated = cell.copy(
                band = cell.band ?: lteSample?.band ?: lteSample?.arfcn?.let(::lteBandForEarfcn),
                sinr = newSinr ?: cell.sinr,
                sinrReported = if (newSinr != null) false else cell.sinrReported,
            )
            if (updated != cell) {
                list[lteIndex] = updated
                cellsChanged = true
            }
        }

        // 2. Active NR cell (primary in SA, secondary in NSA): check every active NR carrier for a match (multi-CC NSA).
        val nrRole = if (serving.rat == Rat.NR) CellRole.PRIMARY else CellRole.SECONDARY
        val nrIndices = if (serving.rat == Rat.NR || sim.mode == NetworkMode.NR_NSA || sim.cells.any { it.rat == Rat.NR && it.role == CellRole.SECONDARY }) {
            list.indices.filter { list[it].rat == Rat.NR && list[it].role == nrRole }
        } else {
            emptyList()
        }
        val matchedNr = nrIndices.firstNotNullOfOrNull { idx -> matchNr(list[idx], forSim)?.let { idx to it } }
        val nrIndex = matchedNr?.first ?: nrIndices.firstOrNull()
        val nrSample = matchedNr?.second
        if (nrIndex != null) {
            val cell = list[nrIndex]
            val wantsSinr = cell.sinr == null || cell.sinrReported || cell.sinr == 0.0
            val newSinr = if (wantsSinr) smooth?.nrSinrDb else null
            val mergedArfcn = cell.arfcn ?: nrSample?.arfcn
            val updated = cell.copy(
                arfcn = mergedArfcn,
                pci = cell.pci ?: nrSample?.pci,
                band = cell.band ?: nrSample?.band ?: mergedArfcn?.let { soleNrBand(it.toLong()) },
                sinr = newSinr ?: cell.sinr,
                sinrReported = if (newSinr != null) false else cell.sinrReported,
            )
            if (updated != cell) {
                list[nrIndex] = updated
                cellsChanged = true
            }
        }

        return if (cellsChanged) sim.copy(cells = list) else sim
    }

    private fun matchLte(cell: RadioCell, samples: List<OplusQosSample>): OplusQosSample? {
        val lte = samples.filter { it.rat == Rat.LTE }
        if (lte.isEmpty()) return null
        return lte.filter { sample ->
            (cell.arfcn == null || sample.arfcn == cell.arfcn) &&
                (cell.pci == null || sample.pci == cell.pci)
        }.maxByOrNull { it.atMs }
    }

    private fun matchNr(cell: RadioCell, samples: List<OplusQosSample>): OplusQosSample? {
        val nr = samples.filter { it.rat == Rat.NR }
        if (nr.isEmpty()) return null
        return nr.filter { sample ->
            if (cell.pci != null && sample.pci != cell.pci) return@filter false
            val ours = cell.arfcn
            if (ours != null && sample.arfcn != ours) {
                // Allow SSB vs carrier-centre channel offset when PCI matches and both lie in the carrier width.
                if (cell.pci == null || sample.pci != cell.pci) return@filter false
                if (cell.band != null && sample.band != null && cell.band != sample.band) return@filter false
                val halfMhz = (cell.bandwidthKhz ?: return@filter false) / 2000.0
                if (abs(nrArfcnMhz(ours) - nrArfcnMhz(sample.arfcn)) > halfMhz) return@filter false
            }
            true
        }.maxByOrNull { it.atMs }
    }

    companion object {
        /** Streams `RadioAtomTracker:D` and `OplusSignalSmooth:D` across main, system and radio logcat buffers. */
        val COMMAND = arrayOf(
            "logcat", "-b", "main", "-b", "system", "-b", "radio",
            "-v", "epoch", "-T", "60",
            "-s", "RadioAtomTracker:D", "OplusSignalSmooth:D",
        )

        /** Samples older than this are dropped when telemetry stops arriving. */
        const val FRESH_MS = 15_000L

        /** Tolerance for minor wall-clock skew between logcat epoch and System.currentTimeMillis(). */
        private const val CLOCK_SKEW_MS = 5_000L

        private val VENDORS = setOf("oppo", "oneplus", "realme")

        /** True on OPPO / OnePlus / Realme devices (ColorOS / OxygenOS / Realme UI), or debug override. */
        fun likely(): Boolean {
            if (Build.MANUFACTURER?.lowercase() in VENDORS || Build.BRAND?.lowercase() in VENDORS) return true
            if (!property("ro.build.version.oplusrom").isNullOrBlank()) return true
            if (!property("ro.build.version.opporom").isNullOrBlank()) return true
            return BuildConfig.DEBUG && property("debug.efira.oplus") == "1"
        }

        private fun property(name: String): String? = runCatching {
            Class.forName("android.os.SystemProperties").getMethod("get", String::class.java).invoke(null, name) as? String
        }.getOrNull()
    }
}
