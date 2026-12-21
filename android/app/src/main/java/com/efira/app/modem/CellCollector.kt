package com.efira.app.modem

import com.efira.app.modem.asn1.FactKind
import com.efira.app.modem.log.ModemSession
import com.efira.app.modem.log.Timed
import com.efira.app.modem.qc.L3Message

/**
 * The cells the phone is on, each once it is certain which cell that is. A reading alone does not say: after a handover
 * Android may give the last cell's identity with the new PCI (for 17 s, on an Exynos modem; the modem's own readings have
 * theirs sorted out, com.efira.app.modem.sec.SdmIdentity). What settles it:
 * - the cell's own SIB1 with the identity, received while the phone was on that PCI and channel (no identity was seen
 *   with two PCIs). Exynos logs do not say which PCI a SIB1 came on, and a phone looking for a network reads those of
 *   many cells with the PCI of one: there the network must not have changed meanwhile;
 * - without a SIB1 (Android's readings, no root), that the identity and the PCI changed together: a change of the
 *   identity with the PCI is rarely wrong, a change of the PCI alone often. Where a session begins, or the identity
 *   comes later, a minute without a change.
 *
 * Only LTE and NR: in a 3G call the C-Id is an old cell's, in a 2G call the channel is the traffic's.
 */
class CellCollector internal constructor(
    /** Only cells the phone was on at this time or later. */
    private val from: Long,
    /** A SIM slot's serving cells up to a time, as they changed, and its messages. */
    private val servedUpTo: (slot: Int, at: Long) -> List<Timed<RadioCell>>,
    private val messagesUpTo: (slot: Int, at: Long) -> List<L3Message>,
) {
    constructor(session: ModemSession, from: Long) : this(from, session::servedUpTo, session::messagesUpTo)

    private val slots = List(SLOTS) { Slot(it) }

    /** The cells that have become certain by [at], a call for a later time than the last; each stay gives its cell once. */
    fun upTo(at: Long): List<RadioCell> = slots.flatMap { it.upTo(at) }

    /** A stay on a cell that is certain, and since when both its PCI and its identity are those. */
    internal class Stay(val cell: RadioCell, val since: Long)

    /** The stay going on at the time of the last [upTo]; null while the cell is not certain. */
    internal fun on(slot: Int): Stay? = slots[slot].stay

    /** A SIB1; the channel and PCI it came on are null where the modem's log has none. */
    private class Broadcast(val at: Long, val rat: Rat, val id: Long, val area: Int, val arfcn: Int?, val pci: Int?) {
        fun fits(cell: RadioCell): Boolean = rat == cell.rat && (pci == null || pci == cell.pci) && (arfcn == null || arfcn == cell.arfcn)
    }

    private inner class Slot(private val slot: Int) {
        private var servedRead = 0
        private var messagesRead = 0
        private val broadcasts = ArrayDeque<Broadcast>()

        private var cell: RadioCell? = null

        /** Since when the phone is on this PCI and channel, and since when the modem gives this identity. */
        private var radioSince = 0L
        private var idSince = 0L
        private var lastId: Long? = null

        /** Since when an identity is given at all: none is in a search and for a moment past a handover. */
        private var shownSince = 0L

        /** Since when the phone is on this network without a break; a search shows one after another and none between. */
        private var networkSince = 0L

        /** The identity is the session's first: what was before is not known. */
        private var idFirst = true
        private var given = false
        var stay: Stay? = null
            private set

        fun upTo(at: Long): List<RadioCell> {
            val served = servedUpTo(slot, at)
            val out = ArrayList<RadioCell>(1)
            while (servedRead < served.size) {
                val next = served[servedRead++]
                settled(next.at)?.let { out += it }
                turn(next.at, next.value)
            }
            settled(at)?.let { out += it }
            return out
        }

        private fun turn(at: Long, next: RadioCell) {
            val last = cell
            if (last == null || last.rat != next.rat || last.pci != next.pci || last.arfcn != next.arfcn) {
                radioSince = at
                given = false
                stay = null
            }
            if (next.cellId != null && next.cellId != lastId) {
                idFirst = lastId == null
                idSince = at
                lastId = next.cellId
                given = false
                stay = null
            }
            if (next.cellId != null && last?.cellId == null) shownSince = at
            if (next.mcc == null || next.mcc != last?.mcc || next.mnc != last.mnc) networkSince = at
            cell = next
        }

        /** The cell the phone is on at [at], if that is when it becomes certain. */
        private fun settled(at: Long): RadioCell? {
            val now = cell ?: return null
            if (given || at < from || !now.isWhole()) return null
            readBroadcasts(at)
            // The modem reports a move up to a second after the SIB1 of the cell moved to; one older than the identity's
            // own change is the last cell's.
            val lead = if (idSince < radioSince - TOGETHER_MS) 0 else LEAD_MS
            val heard = broadcasts.lastOrNull { it.at >= radioSince - lead && it.fits(now) }
            val own = heard?.takeIf { it.id == now.cellId }
            val held = at - maxOf(radioSince, idSince, shownSince, networkSince)
            val needed = when {
                own != null && (own.pci != null && own.arfcn != null || networkSince <= radioSince - SETTLED_MS) -> CONFIRMED_MS
                own != null -> TOGETHER_HELD_MS
                heard != null && heard.at >= radioSince -> return null
                idSince < radioSince - TOGETHER_MS -> return null
                !idFirst && idSince <= radioSince + TOGETHER_MS -> TOGETHER_HELD_MS
                else -> FIRST_MS
            }
            if (held < needed) return null
            given = true
            return (if (own != null && own.area >= 0) now.copy(tac = own.area) else now).also { stay = Stay(it, maxOf(radioSince, idSince)) }
        }

        private fun readBroadcasts(at: Long) {
            val messages = messagesUpTo(slot, at)
            while (messagesRead < messages.size) {
                val message = messages[messagesRead++]
                for (fact in message.facts) if (fact.kind == FactKind.CELL) for (cell in fact.cells) {
                    if (cell.id >= 0 && (cell.rat == Rat.LTE || cell.rat == Rat.NR)) broadcasts += Broadcast(message.at, cell.rat, cell.id, cell.area, message.arfcn, message.pci)
                }
            }
            while (broadcasts.isNotEmpty() && broadcasts.first().at < radioSince - LEAD_MS) broadcasts.removeFirst()
        }
    }

    companion object {
        internal const val SLOTS = 2
        private const val LEAD_MS = 1_500L
        private const val TOGETHER_MS = 2_500L
        private const val SETTLED_MS = 5_000L
        private const val CONFIRMED_MS = 2_000L
        private const val TOGETHER_HELD_MS = 10_000L
        private const val FIRST_MS = 60_000L

        /** Has all a file's row needs, in the ranges of TS 36.211 and TS 38.211 and not a modem's filler (65535, all ones). */
        private fun RadioCell.isWhole(): Boolean {
            val id = cellId ?: return false
            val code = pci ?: return false
            if (FileCellIndex.networkOf(mcc, mnc) == null || (arfcn ?: 0) <= 0) return false
            return when (rat) {
                Rat.LTE -> id in 256 until (1L shl 28) - 1 && code in 0..503
                Rat.NR -> id in 1 until (1L shl 36) - 1 && code in 0..1007
                else -> false
            }
        }
    }
}
