package com.efira.app.modem.shizuku

import com.efira.app.modem.ModemJournal
import com.efira.app.modem.NetworkMode
import com.efira.app.modem.RadioCell
import com.efira.app.modem.Rat
import com.efira.app.modem.Reading
import com.efira.app.modem.SourceKind
import com.efira.app.modem.qc.gsmBandForArfcn
import com.efira.app.modem.unisoc.UnisocDecode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap

/**
 * UNISOC / Spreadtrum modem measurements without root, queried as the shell user via Shizuku through the modem's
 * radio tools ([OemAt]: `irit`, `IToolControl`, `ILogControl` or vendor telephony AT calls). Polls `AT+SPENGMD`
 * (LTE serving + CA, LTE neighbours, 5G NR serving, GSM) with `AT+CESQ` fallback per active SIM slot
 * and merges fresh readings into [Reading.Cells] through [UnisocDecode] while keeping [SourceKind.SHIZUKU].
 */
internal class ShellUnisoc(
    private val transport: () -> Transport? = ::oemTransport,
    private val clock: () -> Long = System::currentTimeMillis,
    private val pollIntervalMs: Long = POLL_MS,
    private val refusedIntervalMs: Long = REFUSED_POLL_MS,
) {
    /** One AT channel to the UNISOC modem; [namesSim] is false when all requests hit the main SIM only. */
    interface Transport {
        val name: String
        val namesSim: Boolean
        fun send(slot: Int, command: String): String
    }

    internal data class SlotReading(
        val atMs: Long,
        val lte: List<UnisocDecode.LteCarrier> = emptyList(),
        val nr: UnisocDecode.NrCarrier? = null,
        val lteNeighbors: List<RadioCell> = emptyList(),
        val gsm: UnisocDecode.GsmServing? = null,
        val cesq: UnisocDecode.CesqReading? = null,
    ) {
        val hasL1: Boolean get() = lte.isNotEmpty() || nr != null || lteNeighbors.isNotEmpty() || gsm != null
        val hasAny: Boolean get() = hasL1 || cesq != null
    }

    internal enum class PollOutcome { DATA, EMPTY, REFUSED, STOP }

    private data class SlotHint(val rat: Rat?, val mode: NetworkMode)

    private data class Cooldown(val strikes: Int, val untilMs: Long)

    /** One-line state for the checks and the debug archive; null before the first probe. */
    @Volatile
    var status: String? = null
        private set

    @Volatile
    private var lastLoggedStatus: String? = null

    /** Slot (from 0) -> latest polled snapshot. */
    private val kept = ConcurrentHashMap<Int, SlotReading>()

    /** Slot (from 0) -> latest RAT and mode seen in Android's readings. */
    private val hints = ConcurrentHashMap<Int, SlotHint>()

    /** Active SIM slots reported by Android's latest reading. */
    @Volatile
    private var observedSlots: List<Int> = emptyList()

    /** Per-(slot, command) refusal backoff so unsupported commands (e.g. NR on a 4G-only modem) are not spammed. */
    private val cooldowns = ConcurrentHashMap<Pair<Int, String>, Cooldown>()

    private var transportErrors = 0

    /** True while at least one SIM has fresh L1 carrier figures from `AT+SPENGMD`. */
    val active: Boolean get() = freshSlots(clock()).values.any { it.hasL1 }

    /** True while at least one SIM has any fresh reading (`AT+SPENGMD` or `AT+CESQ`). */
    fun hasFresh(now: Long = clock()): Boolean = freshSlots(now).isNotEmpty()

    /** Records each SIM's current RAT and mode so the poller queries matching AT blocks and drops stale RAT data. */
    fun observe(reading: Reading.Cells) {
        val sims = reading.snapshot.sims
        if (sims.isEmpty()) return
        val slots = ArrayList<Int>(sims.size)
        for (sim in sims) {
            slots += sim.slot
            val next = SlotHint(sim.primary?.rat, sim.mode)
            val prev = hints.put(sim.slot, next)
            if (prev != null && prev.rat != next.rat) {
                if (prev.rat != null) kept.remove(sim.slot)
                clearCooldowns(sim.slot)
            } else if (prev != null && prev.mode != next.mode && (next.mode == NetworkMode.NR_NSA || next.mode == NetworkMode.NR_SA)) {
                cooldowns.remove(sim.slot to CMD_NR)
            }
        }
        observedSlots = slots
    }

    /** Probes the UNISOC AT channel and polls active slots until cancelled or the channel repeatedly fails. */
    suspend fun run(slots: List<Int>) {
        val channel = try {
            withContext(Dispatchers.IO) { transport() }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            setStatus("$LABEL: needs root here, ${failure.message ?: failure.javaClass.simpleName}")
            return
        }
        if (channel == null) {
            setStatus("$LABEL: needs root here, no radio tool answered")
            return
        }
        try {
            while (currentCoroutineContext().isActive) {
                val outcome = try {
                    withContext(Dispatchers.IO) { pollOnce(channel, slots) }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                }
                when (outcome) {
                    PollOutcome.STOP -> return
                    PollOutcome.REFUSED -> delay(refusedIntervalMs)
                    PollOutcome.DATA, PollOutcome.EMPTY -> delay(pollIntervalMs)
                }
            }
        } finally {
            stop()
        }
    }

    /** Runs one synchronous poll across the active SIM slots; returns how the round went. */
    internal fun pollOnce(channel: Transport, fallbackSlots: List<Int>): PollOutcome {
        val targets = targetSlots(channel, fallbackSlots)
        var answered = 0
        var refused = 0
        var anyData = false
        for (slot in targets) {
            val result = try {
                pollSlot(channel, slot)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                transportErrors++
                if (transportErrors >= MAX_TRANSPORT_ERRORS) {
                    kept.clear()
                    setStatus("$LABEL (${channel.name}): stopped (${failure.message ?: failure.javaClass.simpleName})")
                    return PollOutcome.STOP
                }
                return PollOutcome.EMPTY
            }
            transportErrors = 0
            answered += result.answered
            refused += result.refused
            if (result.snapshot != null) {
                kept[slot] = result.snapshot
                anyData = true
            }
        }
        val fresh = freshSlots(clock())
        return when {
            fresh.isNotEmpty() -> {
                setStatus(describe(channel.name, fresh))
                PollOutcome.DATA
            }
            answered == 0 && refused > 0 -> {
                setStatus("$LABEL (${channel.name}): modem refused +SPENGMD")
                PollOutcome.REFUSED
            }
            anyData -> {
                setStatus("$LABEL (${channel.name}): connected")
                PollOutcome.DATA
            }
            else -> {
                setStatus("$LABEL (${channel.name}): connected, waiting for cell data")
                PollOutcome.EMPTY
            }
        }
    }

    private class SlotPoll(val snapshot: SlotReading?, val answered: Int, val refused: Int)

    private fun pollSlot(channel: Transport, slot: Int): SlotPoll {
        val hint = hints[slot]
        val rat = hint?.rat
        val mode = hint?.mode
        var answered = 0
        var refused = 0

        fun query(command: String): String? {
            val now = clock()
            val key = slot to command
            val held = cooldowns[key]
            if (held != null && now < held.untilMs) return null
            val reply = channel.send(slot, command)
            if (isErrorReply(reply)) {
                refused++
                val strikes = (held?.strikes ?: 0) + 1
                val wait = (REFUSAL_BASE_MS shl (strikes - 1).coerceAtMost(2)).coerceAtMost(REFUSAL_MAX_MS)
                cooldowns[key] = Cooldown(strikes, now + wait)
                return null
            }
            cooldowns.remove(key)
            answered++
            return reply
        }

        val queryLte = rat == null || rat == Rat.LTE || (rat == Rat.NR && mode != NetworkMode.NR_SA)
        val queryNr = rat == null || rat == Rat.LTE || rat == Rat.NR || mode == NetworkMode.NR_NSA || mode == NetworkMode.NR_SA
        val lte = if (queryLte) query(CMD_LTE)?.let(UnisocDecode::parseLteServing).orEmpty() else emptyList()
        val nr = if (queryNr) query(CMD_NR)?.let(UnisocDecode::parseNrServing) else null
        val neighbors = if (lte.isNotEmpty()) query(CMD_LTE_NEIGHBORS)?.let(UnisocDecode::parseLteNeighbors).orEmpty() else emptyList()
        val gsm = if (rat == Rat.GSM || (rat == null && lte.isEmpty() && nr == null)) query(CMD_GSM)?.let(UnisocDecode::parseGsmServing) else null
        val cesq = if (lte.isEmpty() && nr == null && gsm == null) query(CMD_CESQ)?.let(UnisocDecode::parseCesq) else null

        val snapshot = SlotReading(clock(), lte, nr, neighbors, gsm, cesq).takeIf { it.hasAny }
        return SlotPoll(snapshot, answered, refused)
    }

    /** Merges all fresh per-slot UNISOC readings into [reading], preserving [SourceKind.SHIZUKU]. */
    fun apply(reading: Reading.Cells): Reading.Cells {
        val now = reading.snapshot.takenAt
        val fresh = freshSlots(now)
        if (fresh.isEmpty()) return reading
        var out = reading
        for (sim in reading.snapshot.sims) {
            val snap = fresh[sim.slot] ?: continue
            val rat = sim.primary?.rat
            val lte = when {
                rat == null || rat == Rat.LTE -> snap.lte
                rat == Rat.NR && sim.mode == NetworkMode.NR_NSA -> snap.lte
                else -> emptyList()
            }
            val nr = if (rat == null || rat == Rat.LTE || rat == Rat.NR) snap.nr else null
            val neighbors = if (lte.isNotEmpty()) snap.lteNeighbors else emptyList()
            val gsm = if (rat == null || rat == Rat.GSM) snap.gsm else null
            val cesq = snap.cesq
            if (lte.isEmpty() && nr == null && neighbors.isEmpty() && gsm == null && cesq == null) continue
            out = UnisocDecode.merge(
                reading = out,
                lte = lte,
                nr = nr,
                lteNeighbors = neighbors,
                gsm = gsm,
                cesq = cesq,
                slot = sim.slot,
                source = SourceKind.SHIZUKU,
            )
        }
        return out
    }

    /** Clears cached snapshots and per-command state when reading stops. */
    fun stop() {
        kept.clear()
        hints.clear()
        cooldowns.clear()
        observedSlots = emptyList()
        transportErrors = 0
    }

    private fun targetSlots(channel: Transport, fallbackSlots: List<Int>): List<Int> {
        val candidates = observedSlots.ifEmpty { fallbackSlots }.ifEmpty { listOf(0) }.distinct().sorted()
        return if (channel.namesSim) candidates else candidates.take(1)
    }

    private fun freshSlots(now: Long): Map<Int, SlotReading> = kept.filterValues { now - it.atMs in -CLOCK_SKEW_MS..FRESH_MS }

    private fun clearCooldowns(slot: Int) {
        cooldowns.keys.removeAll { it.first == slot }
    }

    private fun setStatus(line: String) {
        status = line
        if (line != lastLoggedStatus) {
            lastLoggedStatus = line
            ModemJournal.add(line)
        }
    }

    private fun describe(via: String, fresh: Map<Int, SlotReading>): String {
        val multi = fresh.size > 1
        val parts = fresh.entries.sortedBy { it.key }.map { (slot, snap) ->
            val label = describeSlot(snap)
            if (multi) "SIM ${slot + 1} $label" else label
        }
        return "$LABEL ($via): ${parts.joinToString("; ")}"
    }

    private fun describeSlot(snap: SlotReading): String {
        val ltePart = snap.lte.takeIf { it.isNotEmpty() }?.let { lte -> "LTE " + lte.map { it.band }.distinct().joinToString("+") { "B$it" } }
        val nrPart = snap.nr?.let { "n${it.band}" }
        return when {
            ltePart != null && nrPart != null -> "$ltePart + $nrPart"
            ltePart != null -> ltePart
            nrPart != null -> "5G $nrPart"
            snap.gsm != null -> gsmBandForArfcn(snap.gsm.arfcn)?.let { "2G $it" } ?: "2G"
            else -> "+CESQ"
        }
    }

    companion object {
        /** No UNISOC phone has been read this way yet. */
        internal const val LABEL = "UNISOC AT · Not tested"
        internal const val CMD_LTE = "AT+SPENGMD=0,6,0"
        internal const val CMD_LTE_NEIGHBORS = "AT+SPENGMD=0,6,6"
        internal const val CMD_NR = "AT+SPENGMD=0,14,1"
        internal const val CMD_GSM = "AT+SPENGMD=0,0,0"
        internal const val CMD_CESQ = "AT+CESQ"

        /** Normal poll cadence for `AT+SPENGMD`. */
        internal const val POLL_MS = 2_000L

        /** Slow retry cadence when the modem refused every engineering command. */
        internal const val REFUSED_POLL_MS = 30_000L

        /** Maximum age of a polled snapshot before it stops being overlaid onto Android's cells. */
        internal const val FRESH_MS = 8_000L

        private const val CLOCK_SKEW_MS = 1_000L
        private const val AT_WAIT_MS = 4_000L
        private const val REFUSAL_BASE_MS = 15_000L
        private const val REFUSAL_MAX_MS = 60_000L
        private const val MAX_TRANSPORT_ERRORS = 3

        internal fun isErrorReply(reply: String): Boolean = reply.lineSequence().map(String::trim).any { line ->
            line.equals("ERROR", ignoreCase = true) ||
                line.startsWith("+CME ERROR", ignoreCase = true) ||
                line.startsWith("+CMS ERROR", ignoreCase = true)
        }

        private fun oemTransport(): Transport? {
            val at = OemAt(ShizukuGate, mediatek = false, subscription = { -1 })
            if (!at.available) return null
            return object : Transport {
                override val name: String get() = at.name ?: "AT"
                override val namesSim: Boolean get() = at.namesSim
                override fun send(slot: Int, command: String): String = at.send(slot, command, waitMs = AT_WAIT_MS)
            }
        }
    }
}
