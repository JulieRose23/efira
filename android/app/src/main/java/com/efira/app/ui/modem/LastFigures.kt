package com.efira.app.ui.modem

import com.efira.app.modem.CallLink
import com.efira.app.modem.Rat
import com.efira.app.modem.ResolvedSim
import com.efira.app.modem.SpeechCodecs
import com.efira.app.modem.qc.DiagStats
import kotlin.math.abs

/**
 * The carrier figures each SIM last had, without root. They come beside Android's cells and only while both name the same
 * cell, and after a handover the two do so a second or two apart. Such a reading keeps the last figures, so the pages of
 * carriers don't blink away and back. So does the call of a source that tells of one only by its codec. Live and in a
 * log, by the readings' own time.
 */
internal class LastFigures {
    private class Kept(val at: Long, val rat: Rat?, val diag: DiagStats)

    private class Talk(val at: Long, val rat: Rat?, val speech: SpeechCodecs, val link: CallLink?)

    private val bySlot = HashMap<Int, Kept>()
    private val talks = HashMap<Int, Talk>()

    fun fill(sim: ResolvedSim, at: Long): ResolvedSim {
        val slot = sim.sim.slot
        val rat = sim.primary?.cell?.rat
        sim.sim.diag?.let { own ->
            bySlot[slot] = Kept(at, rat, own)
            own.speech?.let { talks[slot] = Talk(at, rat, it, own.callLink) }
            return with(sim, talking(slot, rat, own, at))
        }
        val kept = bySlot[slot]?.takeIf { abs(at - it.at) < KEEP_MS && it.rat == rat } ?: return sim
        return with(sim, talking(slot, rat, kept.diag, at))
    }

    /** [diag] with the SIM's call of a moment ago where it has none; the access it ran over only on the same technology. */
    private fun talking(slot: Int, rat: Rat?, diag: DiagStats, at: Long): DiagStats {
        if (diag.speech != null || diag.ratesMeasured || (rat != Rat.LTE && rat != Rat.NR)) return diag
        val talk = talks[slot]?.takeIf { abs(at - it.at) < KEEP_MS } ?: return diag
        return diag.copy(speech = talk.speech, callLink = talk.link?.let { if (talk.rat == rat) it else it.copy(access = null) })
    }

    private fun with(sim: ResolvedSim, diag: DiagStats): ResolvedSim =
        if (diag === sim.sim.diag) sim else ResolvedSim(sim.sim.copy(diag = diag), sim.operator, sim.primary, sim.secondary, sim.neighbours)

    private companion object {
        /** Two readings and a bit: one lacks them, the next has the new cell's. */
        const val KEEP_MS = 4_000L
    }
}
