package com.efira.app.modem.qc

import android.content.Context
import com.efira.app.modem.Forcing
import com.efira.app.modem.ForcingCommand
import com.efira.app.modem.ForcingResult
import com.efira.app.modem.OlderLockRules
import com.efira.app.modem.Rat

/**
 * A GSM or 3G lock with the SIM's technologies around it: on a Qualcomm modem, and through Android's radio interface. The
 * modem keeps to the locked channel only while it is on that technology, so the SIM is held to it alone, and gets its
 * technologies back with the release.
 * [carry] carries out one command (null reads).
 *
 * The order depends on how the modem takes the lock. A GSM lock is read while the SIM is on GSM: technologies first. A
 * lock that restarts the modem ([OlderLockRules.restart]) goes first: an X52 with a 3G lock holds itself to 3G from its
 * start and refuses any other choice, so there may be nothing left to set. Otherwise [settle] waits until the SIM is up
 * again, as a phone's system may then put its own network types back (MIUI does) over ones set earlier.
 */
internal class OlderLockSteps(private val memory: Memory, private val settle: suspend () -> Unit = {}, private val carry: suspend (ForcingCommand?) -> ForcingResult) {
    /** The technologies a lock took away: empty means all the phone allows. */
    interface Memory {
        fun get(): Set<Rat>?
        fun set(technologies: Set<Rat>?)
    }

    suspend fun lock(command: ForcingCommand.LockCellOf, known: Forcing?): ForcingResult {
        val before = known ?: carry(null).let { it.state ?: return it }
        val narrow = !before.on(command.rat)
        // Over another such lock the technologies of before the first one stay noted.
        fun note() {
            if (narrow && memory.get() == null) memory.set(if (before.technologiesForced) before.technologies intersect before.available else emptySet())
        }
        if (command.rat in before.older.restart) {
            val locked = carry(command)
            if (locked.error != null) return locked
            note()
            return hold(command.rat, locked, restarted = true)
        }
        if (narrow) {
            val narrowed = carry(ForcingCommand.Technologies(setOf(command.rat)))
            if (narrowed.error != null) return narrowed
            note()
        }
        val locked = carry(command)
        if (locked.error == null) return hold(command.rat, locked)
        if (!narrow) return locked
        // The lock was refused: the SIM isn't left on the older technology for nothing.
        val back = restore(locked.state ?: before) ?: return locked
        return ForcingResult(back.state ?: locked.state, locked.error, locked.note)
    }

    suspend fun release(command: ForcingCommand.ReleaseCellOf): ForcingResult {
        val released = carry(command)
        val now = released.state
        if (released.error != null || now == null) return released
        // Technologies changed since the lock are the user's own choice, kept.
        if (!now.on(command.rat)) {
            memory.set(null)
            return released
        }
        if (command.rat in now.older.restart) settle()
        val back = restore(now) ?: return released
        return ForcingResult(back.state ?: now, back.error, back.note ?: released.note)
    }

    private fun Forcing.on(rat: Rat): Boolean = (technologies intersect available) == setOf(rat)

    /** Holds the SIM to [rat] after a lock that [locked], unless it is held already. */
    private suspend fun hold(rat: Rat, locked: ForcingResult, restarted: Boolean = false): ForcingResult {
        val now = locked.state ?: return locked
        if (now.on(rat)) return locked
        if (restarted) settle()
        val held = carry(ForcingCommand.Technologies(setOf(rat)))
        return ForcingResult(held.state ?: now, held.error, held.note ?: locked.note)
    }

    private suspend fun restore(now: Forcing): ForcingResult? {
        val back = memory.get() ?: return null
        memory.set(null)
        return carry(ForcingCommand.Technologies(back.ifEmpty { now.openTechnologies }))
    }
}

/** [OlderLockSteps.Memory] of a SIM (slot from 0), kept over the app's restarts. */
internal class OlderTypeMemory(context: Context, private val slot: Int) : OlderLockSteps.Memory {
    private val prefs = context.getSharedPreferences("forcing_older_types", Context.MODE_PRIVATE)

    override fun get(): Set<Rat>? =
        prefs.getString("slot$slot", null)?.split(',')?.mapNotNull { name -> Rat.entries.firstOrNull { it.name == name } }?.toSet()

    override fun set(technologies: Set<Rat>?) {
        prefs.edit().apply { if (technologies == null) remove("slot$slot") else putString("slot$slot", technologies.joinToString(",") { it.name }) }.apply()
    }
}
