package com.efira.app.modem.shizuku

import com.efira.app.R
import com.efira.app.modem.Rat
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/** A SIM as telephony knows it: slot (from 0) and subscription. */
internal data class Sim(val slot: Int, val subId: Int) {
    /** 1-based SIM number (SIM 1, SIM 2). */
    val number: Int get() = slot + 1
}

/**
 * Restricts a SIM's RATs through Android's allowed network types (the user reason, one of several Android combines).
 * Android accepts a setting and answers only for itself: the modem may have refused it, apply it only with the radio
 * off, or keep the SIM where it was. So each change is read back and nudged along.
 */
internal class TypeForcing(private val radio: PhoneRadio, private val pause: suspend (Long) -> Unit = { delay(it) }) {
    /** A SIM's current allowance. */
    class State(
        /** Types in force (the user reason's own when Android holds part of them back); null when unknown. */
        val allowed: Long?,
        /** What the phone's modems support; null when unknown. */
        val supported: Long?,
        /** Why Android holds part of the user reason's mask back, if it does. */
        val heldBack: Remark?,
        /** Every reason's mask in one line, for the debug archive. */
        val masks: String,
    ) {
        /** RATs the modem lacks, when it reports what it has; the list counts as complete only if it includes LTE. */
        val missing: Set<Rat>
            get() {
                val has = supported?.takeIf { NetworkTypes.has(it, Rat.LTE) } ?: return emptySet()
                return setOf(Rat.GSM, Rat.WCDMA, Rat.NR).filter { !NetworkTypes.has(has, it) }.toSet()
            }

        /** Whether the phone has NR: yes unless the modem's complete list omits it. */
        val hasNr: Boolean get() = Rat.NR !in missing
    }

    fun read(sim: Sim): State {
        val user = radio.typesFor(sim.subId, NetworkTypes.USER)
        val modem = radio.typesInForce(sim.subId)
        val others = others(sim)
        val supported = listOfNotNull(radio.typesOfModem(0), radio.typesOfModem(1)).fold(0L, Long::or).takeIf { it > 0 }
        val expected = user?.let { NetworkTypes.reachable(it, supported) }
        // The modem runs fewer RATs than chosen: exactly what the other reasons leave of the choice.
        val held = expected != null && modem != null && NetworkTypes.rats(modem) != NetworkTypes.rats(expected) &&
            NetworkTypes.rats(modem) == NetworkTypes.rats(within(expected, others))
        val masks = buildString {
            fun line(whose: String, mask: Long?) = append(if (isEmpty()) "" else "; ").append(whose).append(' ').append(NetworkTypes.text(mask))
            line("the person", user)
            line("the power saver", radio.typesFor(sim.subId, NetworkTypes.POWER))
            line("the carrier", radio.typesFor(sim.subId, NetworkTypes.CARRIER))
            line("«Allow 2G»", radio.typesFor(sim.subId, NetworkTypes.ALLOW_2G))
            line("in force", modem)
            line("the modem has", supported)
        }
        return State(if (held) user else modem ?: user, supported, if (held) heldBack(expected!!, others) else null, masks)
    }

    /** Masks of the non-user reasons that are set (an unset reason holds Android's default). */
    private fun others(sim: Sim): Map<Int, Long> {
        val unset = radio.typesUnset()
        return listOf(NetworkTypes.POWER, NetworkTypes.CARRIER, NetworkTypes.ALLOW_2G).mapNotNull { reason ->
            radio.typesFor(sim.subId, reason)?.takeIf { it > 0 && it != unset }?.let { reason to it }
        }.toMap()
    }

    private fun within(mask: Long, others: Map<Int, Long>): Long = others.values.fold(mask, Long::and)

    /** Which of [asked]'s generations the other reasons remove, and which reason removes each; null when none. */
    private fun heldBack(asked: Long, others: Map<Int, Long>): Remark? {
        val causes = ArrayList<Remark>()
        val off = LinkedHashSet<String>()
        for ((reason, mask) in others) {
            val taken = (NetworkTypes.rats(asked) - NetworkTypes.rats(mask)).sortedBy { it.ordinal }.map(::generation)
            if (taken.isEmpty()) continue
            off += taken
            causes += when (reason) {
                NetworkTypes.POWER -> Remark(R.string.shizuku_types_held_power)
                NetworkTypes.CARRIER -> Remark(R.string.shizuku_types_held_carrier, taken)
                else -> Remark(R.string.shizuku_types_held_2g)
            }
        }
        return if (off.isEmpty()) null else Remark(R.string.shizuku_types_held, off.toList(), causes)
    }

    private fun generation(rat: Rat): String = when (rat) {
        Rat.GSM -> "2G"
        Rat.WCDMA -> "3G"
        Rat.LTE -> "4G"
        Rat.NR -> "5G"
        Rat.CDMA -> "CDMA"
        Rat.EVDO -> "1xEV"
    }

    /** A change in progress: the user reason's mask, what the modem reports, and what the other reasons hold. */
    private class Change(val sim: Sim, val wanted: Long, val modem: Long?, val others: Map<Int, Long>) {
        /**
         * The choice in the forms a modem may accept, most specific first: as is; without CDMA types (a modem without
         * CDMA rejects masks containing them); and cut to the types the modem lists.
         */
        fun spellings(): Set<Long> = linkedSetOf(wanted, wanted and NetworkTypes.CDMA.inv(), wanted and (modem ?: wanted)) - 0L
    }

    /**
     * Makes the SIM use [rats] (those the modem has). Returns remarks on how it went; throws a [Refusal]
     * when the radio won't accept it.
     */
    suspend fun set(sim: Sim, rats: Set<Rat>): List<Remark> {
        val wanted = NetworkTypes.mask(rats - read(sim).missing)
        if (NetworkTypes.rats(wanted).isEmpty()) throw Refusal(Remark(R.string.shizuku_keep_one_network))
        val before = radio.typesFor(sim.subId, NetworkTypes.USER) ?: radio.typesInForce(sim.subId)
        val change = Change(sim, wanted, radio.typesOfModem(sim.slot), others(sim))
        // What each form led to, for the log.
        val tried = ArrayList<String>()
        fun note(spelling: Long, outcome: String) = tried.add("0x${spelling.toString(16)} $outcome")
        val taken = change.spellings().firstOrNull { spelling ->
            val objection = try {
                if (radio.setTypes(sim.subId, spelling)) null else "refused"
            } catch (missing: NoSuchCall) {
                throw missing
            } catch (failure: Exception) {
                failure.message ?: failure.javaClass.simpleName
            }
            if (objection != null) note(spelling, objection)
            objection == null
        }
        if (taken != null) {
            if (inForce(change, taken)) return done(change, taken, airplane = false)
            // Accepted but not in force; another form would fare no better. Some modems change RATs only with no
            // connection open, and Android forwards only a value different from its current one: so, with the radio
            // off, send the earlier choice and then this one.
            note(taken, "taken, not in force")
            val then = offTheAir {
                if (before != null && before != taken) runCatching { radio.setTypes(sim.subId, before) }
                runCatching { radio.setTypes(sim.subId, taken) }.getOrDefault(false) && inForce(change, taken)
            }
            if (then) return done(change, taken, airplane = true)
        }
        // Nothing worked. Restore the earlier choice where possible; the refusal says how it ended and, where another
        // reason blocks the choice, which one.
        val back = before != null && runCatching { radio.setTypes(sim.subId, before) }.getOrDefault(false)
        var words = Remark(if (back) R.string.shizuku_types_restored else R.string.shizuku_types_refused)
        heldBack(NetworkTypes.reachable(wanted, change.modem), change.others)?.let { words = Remark(R.string.shizuku_two_sentences, words, it) }
        throw Refusal(words, (tried + read(sim).masks).joinToString("; "))
    }

    /** Whether the modem switched to [mask]: read a few times, by generation, with and without other reasons' cuts. */
    private suspend fun inForce(change: Change, mask: Long): Boolean {
        val right = HashSet<Set<Rat>>()
        for (form in listOf(mask, NetworkTypes.reachable(mask, change.modem))) {
            right += NetworkTypes.rats(form)
            right += NetworkTypes.rats(within(form, change.others))
        }
        right.remove(emptySet())
        repeat(READS) { read ->
            if (read > 0) pause(READ_GAP_MS)
            val now = radio.typesInForce(change.sim.subId) ?: return true
            if (NetworkTypes.rats(now) in right) return true
        }
        return false
    }

    private suspend fun done(change: Change, mask: Long, airplane: Boolean): List<Remark> {
        val sim = change.sim
        val notes = ArrayList<Remark>()
        val now = radio.typesInForce(sim.subId)
        val held = if (now != null && NetworkTypes.rats(now) != NetworkTypes.rats(NetworkTypes.reachable(mask, change.modem))) heldBack(mask, change.others) else null
        if (airplane) notes += Remark(R.string.shizuku_types_airplane)
        // Some radios report the new technologies while the SIM stays on its old network.
        if (!airplane && held == null && !arrives(sim, mask)) {
            val again = runCatching { again(sim, mask) }
            notes += Remark(if (again.isSuccess) R.string.shizuku_types_again else R.string.shizuku_types_stayed, sim.number)
        }
        if (held != null) notes += Remark(R.string.shizuku_types_later, held)
        return notes
    }

    /** Whether the SIM lands on a network [mask] allows within ten seconds. */
    private suspend fun arrives(sim: Sim, mask: Long): Boolean {
        repeat(ARRIVAL_CHECKS) { check ->
            if (check > 0) pause(ARRIVAL_GAP_MS)
            if (NetworkTypes.allows(mask, radio.networkType(sim.subId) ?: 0)) return true
        }
        return false
    }

    /** Resends [mask] with the radio off, after a different one, so the modem takes it as new. */
    private suspend fun again(sim: Sim, mask: Long) {
        val other = radio.typesUnset()?.takeIf { it != mask } ?: NetworkTypes.EVERY
        val taken = offTheAir {
            runCatching { radio.setTypes(sim.subId, other) }
            radio.setTypes(sim.subId, mask)
        }
        if (!taken) throw Refusal(Remark(R.string.shizuku_types_refused_off))
    }

    /** Runs [work] in airplane mode; the radio comes back on regardless, even if the caller is gone. */
    private suspend fun <T> offTheAir(work: suspend () -> T): T = withContext(NonCancellable) {
        radio.setAirplaneMode(true)
        try {
            pause(RADIO_OFF_MS)
            work()
        } finally {
            runCatching { radio.setAirplaneMode(false) }
        }
    }

    private companion object {
        const val READS = 5
        const val READ_GAP_MS = 500L
        const val ARRIVAL_CHECKS = 10
        const val ARRIVAL_GAP_MS = 1_000L

        /** How long the radio stays off before anything is sent. */
        const val RADIO_OFF_MS = 2_500L
    }
}
