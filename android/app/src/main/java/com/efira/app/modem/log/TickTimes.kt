package com.efira.app.modem.log

import com.efira.app.modem.qc.QcLogRaw
import com.efira.app.modem.sec.SdmDecode
import com.efira.app.modem.sec.SdmRaw

/**
 * Times signalling by the modem's own clock where its arrival time is wrong. At the start of a diagnostics session the
 * modem hands over what it kept from before (seconds to hours of it), all arriving within milliseconds, so the helper
 * stamps it all alike. [QcLogRaw.tick] counts [TICKS_A_SECOND] (Shannon) and wraps every 36.4 h; a message that arrived
 * [LATE_MS] or more after its tick's time gets that time.
 *
 * The clock is read only from what is known to be live: the helper's own reading of it ([SdmRaw.CLOCK], v39: the packet
 * of any kind that arrived least after its tick, as the modem's answer at the session's start), or a message that
 * arrived [LIVE_AFTER_MS] after the session's first, since the hand-over comes at once. The hand-over's own newest
 * message can be minutes old, and reading the clock from it would give wrong times that look right. So the session's
 * first batches wait for a live one, up to [HOLD_MS] (by the readings' time); without one they go on as they came, and
 * so does all until one comes.
 *
 * A modem that restarts counts from zero again. Its messages then lag by as long as it ran before, like kept ones; what
 * tells them apart is that the count is shorter than the time since the last live message, so it began after it.
 *
 * Live and read back alike: batches and readings come in the same order. Not thread-safe; the session calls it under
 * its lock.
 */
internal class TickTimes {
    /** A live message: its arrival and tick. */
    private var anchorAt = 0L
    private var anchorTick = 0L
    private var anchored = false

    /** Arrival of the last message on time by the clock. */
    private var liveAt = 0L

    /** Arrival of the first message after the modem's last restart: an older [SdmRaw.CLOCK] is of the clock before. */
    private var restartedAt = Long.MIN_VALUE

    /** Ticks of torn packets ([SdmDecode.torn]), which the helper may have read its clock from. */
    private val tornTicks = HashSet<Long>()

    /** Arrival of the session's first message with a tick. */
    private var firstAt: Long? = null

    private val held = ArrayList<QcLogRaw>()
    private var holding = true

    /** Takes a batch in arrival order; returns what is ready to be ingested (none while holding). */
    fun signals(batch: List<QcLogRaw>): List<QcLogRaw> {
        if (batch.isEmpty()) return batch
        for (raw in batch) if (raw.tick != null && SdmDecode.torn(raw)) tornTicks += raw.tick
        if (anchored) return placed(batch)
        val ticked = batch.filter(::timed)
        val first = firstAt ?: ticked.minOfOrNull { it.at }?.also { firstAt = it }
        val live = ticked.filter { it.code == SdmRaw.CLOCK || (first != null && it.at - first >= LIVE_AFTER_MS) }
        if (live.isNotEmpty()) {
            anchor(live.first())
            anchor(live.minBy { lag(it) })
            val all = ArrayList(held).apply { addAll(batch) }
            held.clear()
            holding = false
            return placed(all)
        }
        if (holding && first != null) {
            held += batch
            return emptyList()
        }
        return batch
    }

    /** A reading at [at]: ends the first hold after [HOLD_MS], times as they came. */
    fun reading(at: Long): List<QcLogRaw> {
        val first = firstAt ?: return emptyList()
        if (!holding || at - first < HOLD_MS) return emptyList()
        holding = false
        return rest()
    }

    /** What is still held, at the session's end: no live message came, so as it came. */
    fun rest(): List<QcLogRaw> {
        if (held.isEmpty()) return emptyList()
        val all = ArrayList(held)
        held.clear()
        return all
    }

    /** [raw] has a tick to go by. */
    private fun timed(raw: QcLogRaw): Boolean = when {
        raw.tick == null -> false
        raw.code == SdmRaw.CLOCK -> raw.at >= restartedAt && raw.tick !in tornTicks
        else -> !SdmDecode.torn(raw)
    }

    private fun placed(batch: List<QcLogRaw>): List<QcLogRaw> {
        // By arrival: a clock reading comes first in its batch, whenever it was taken.
        val ticked = batch.indices.filter { timed(batch[it]) }.sortedBy { batch[it].at }
        if (ticked.isEmpty()) return batch
        val out = batch.toMutableList()
        var moved = false
        var from = 0
        for ((n, index) in ticked.withIndex()) {
            val raw = batch[index]
            if (restarted(raw)) {
                moved = place(ticked.subList(from, n), out) || moved
                from = n
                anchor(raw)
                restartedAt = raw.at
            } else if (lag(raw) < LATE_MS) {
                liveAt = maxOf(liveAt, raw.at)
            }
        }
        moved = place(ticked.subList(from, ticked.size), out) || moved
        // The modem hands its store over by kind, not in time order.
        return if (moved) out.sortedBy { it.at } else batch
    }

    /** Times the messages of [out] at [indices], all of one run of the modem; true if any moved. */
    private fun place(indices: List<Int>, out: MutableList<QcLogRaw>): Boolean {
        if (indices.isEmpty()) return false
        val best = out[indices.minBy { lag(out[it]) }]
        val least = lag(best)
        // A message on time resets the clock to it, following the modem clock's drift. Where every message lags past
        // MAX_BACK_MS none is an old one: the clock is another.
        if (least < LATE_MS || least > MAX_BACK_MS) anchor(best)
        var moved = false
        for (index in indices) {
            val raw = out[index]
            val lag = lag(raw)
            if (lag !in LATE_MS..MAX_BACK_MS) continue
            out[index] = QcLogRaw(raw.number, raw.at - lag, raw.sim, raw.code, raw.payload, raw.tick)
            moved = true
        }
        return moved
    }

    /** The modem's count at [raw], off the clock, began after the last live message. */
    private fun restarted(raw: QcLogRaw): Boolean =
        lag(raw) !in -LATE_MS..LATE_MS && raw.at - raw.tick!! * 1000 / TICKS_A_SECOND > liveAt

    private fun anchor(raw: QcLogRaw) {
        anchorAt = raw.at
        anchorTick = raw.tick ?: return
        anchored = true
        liveAt = maxOf(liveAt, raw.at)
    }

    /** How much later [raw] arrived than its tick says, ms; the tick difference is taken modulo 2³² (signed). */
    private fun lag(raw: QcLogRaw): Long = raw.at - anchorAt - Math.round((raw.tick!! - anchorTick).toInt() * 1000.0 / TICKS_A_SECOND)

    companion object {
        const val TICKS_A_SECOND = 32_768L

        /** Live messages arrive within 0.5 s of their tick (Exynos 5123, Exynos 5400 logs); more is a kept one. */
        const val LATE_MS = 1_000L

        /** Kept messages seen up to 3.5 h old; past this the tick is taken as another clock's. */
        const val MAX_BACK_MS = 12 * 3_600_000L

        /** The hand-over arrives within milliseconds; a message this much later came after it. */
        const val LIVE_AFTER_MS = 1_000L

        /** Longest wait for a live message at the session's start: an idle phone reads MIB and SIB1 every ~3.2 s. */
        const val HOLD_MS = 5_000L
    }
}
