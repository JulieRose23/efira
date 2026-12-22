package com.efira.app.modem.sec

import com.efira.app.modem.ModemJournal
import com.efira.app.modem.qc.lteBandForEarfcn
import java.io.IOException

/**
 * LTE channel lock through NV: on a Pixel whose vendor RIL has no frequency lock request (an Exynos 5123 answers it
 * with REQUEST_NOT_SUPPORTED), and on any Pixel for several channels at once. The modem camps only on the EARFCNs of `!LTEL3.Fixed Earfcn List` (ten elements, u32
 * little-endian on an Exynos 5400; unused ones all bits set) while `!LTEL3.Use Only Fixed Earfcn List` is 1. Both are
 * read when the modem starts, so a change applies after telephony's modem restart. Channels only, no PCI. SIM 2 has
 * the items with `_DS` where the firmware has them (the 5400 does; the 5123's names list has none, so there SIM 2 gets
 * no lock).
 *
 * Writes go through [ShannonNv], which journals each element's value before the app's first write; the release puts
 * the list back to those values.
 */
internal class NvChannelLock(private val nv: ShannonNv) {
    /**
     * The lock in the vendor RIL's record layout ([EngMenu.lock]: mode, technology, PCI, EARFCN), so it reads like
     * one: mode 1 while locked, PCI "none". Null when the firmware has no such items for the SIM in [slot].
     */
    fun record(slot: Int): IntArray? {
        val (use, list) = names(slot) ?: return null
        val values = nv.read(listOf(use, list))
        val switch = values[use]?.elements?.firstOrNull() ?: return null
        val channels = values[list]?.elements?.takeIf { it.isNotEmpty() } ?: return null
        return record(switch, channels)
    }

    /**
     * The channels the SIM in [slot] is locked to (empty while the switch is off) and how many the list holds; null
     * when the firmware has no such items for the SIM.
     */
    fun held(slot: Int): Pair<List<Int>, Int>? {
        val (use, list) = names(slot) ?: return null
        val values = nv.read(listOf(use, list))
        val switch = values[use]?.elements?.firstOrNull() ?: return null
        val channels = values[list]?.elements?.takeIf { it.isNotEmpty() } ?: return null
        return held(switch, channels) to channels.size
    }

    /** Locks the SIM in [slot] to [earfcns]; the modem keeps to them from its next start. */
    fun lock(slot: Int, earfcns: List<Int>) {
        val (use, list) = names(slot) ?: throw IOException("this modem has no LTE channel lock for SIM ${slot + 1}")
        val values = nv.read(listOf(use, list))
        val switch = values[use]?.elements?.firstOrNull() ?: throw IOException("this modem has no LTE channel lock for SIM ${slot + 1}")
        val channels = values[list]?.elements?.takeIf { it.isNotEmpty() } ?: throw IOException("this modem has no LTE channel lock for SIM ${slot + 1}")
        written(nv.write(lockWrites(use, list, switch, channels, earfcns), requireAll = true), "take the channel lock")
        ModemJournal.add("LTE channel lock through NV: EARFCN ${earfcns.joinToString(", ")}", slot)
    }

    /** Releases the lock: the switch off first, then the list back to what it held before the app wrote it. */
    fun release(slot: Int) {
        val (use, list) = names(slot) ?: return
        val values = nv.read(listOf(use, list))
        val switch = values[use]?.elements?.firstOrNull() ?: return
        val channels = values[list]?.elements.orEmpty()
        val originals = channels.indices.map { nv.original(list, it) }
        written(nv.write(releaseWrites(use, list, switch, channels, originals)), "let go of the channel lock")
        ModemJournal.add("LTE channel lock through NV released", slot)
    }

    private fun written(result: NvWriteResult, what: String) {
        if (result.failed.isEmpty() && result.absent.isEmpty()) return
        val why = if (result.intercepted) "; another app holds the modem's AT channel" else ""
        throw IOException("the modem did not $what (${(result.failed + result.absent).distinct().joinToString(", ")})$why")
    }

    companion object {
        private const val USE = "!LTEL3.Use Only Fixed Earfcn List"
        private const val LIST = "!LTEL3.Fixed Earfcn List"

        /** The RIL record's values: technology LTE, and "no PCI" as the lock forms store it. */
        private const val RIL_LTE = 3
        private const val NO_PCI = 65535

        /** The switch and the list of the SIM in [slot] (from 0); null beyond SIM 2. */
        fun names(slot: Int): Pair<String, String>? = when (slot) {
            0 -> USE to LIST
            1 -> "${USE}_DS" to "${LIST}_DS"
            else -> null
        }

        /** The EARFCNs of [channels] in an LTE band while [switch] is on, in list order; empty while off. */
        fun held(switch: ByteArray, channels: List<ByteArray>): List<Int> {
            if (switch.isEmpty() || switch[0].toInt() != 1) return emptyList()
            return channels.mapNotNull(::channel).distinct()
        }

        /**
         * The channel an element holds; null for an unused one: all bits set, or 0 (the RIL's own lock fills one element
         * and leaves zeros in the rest). No carrier has EARFCN 0, the very edge of band 1.
         */
        private fun channel(element: ByteArray): Int? =
            ShannonNv.numberOf(element).takeIf { it in 1..MAX_EARFCN }?.toInt()?.takeIf { lteBandForEarfcn(it) != null }

        /** [EngMenu.lock]'s layout for [switch] and [channels]: locked to the first channel in an LTE band while on. */
        fun record(switch: ByteArray, channels: List<ByteArray>): IntArray {
            val earfcn = channels.firstNotNullOfOrNull(::channel)
            val on = switch.isNotEmpty() && switch[0].toInt() == 1 && earfcn != null
            return intArrayOf(if (on) 1 else 0, RIL_LTE, NO_PCI, earfcn ?: -1)
        }

        fun lockWrites(use: String, list: String, switch: ByteArray, channels: List<ByteArray>, earfcn: Int): List<NvWrite> =
            lockWrites(use, list, switch, channels, listOf(earfcn))

        /**
         * The writes that lock to [earfcns], each element in its own width: the channels first, the other elements
         * unused (all bits set, as the modem keeps them; a lock so written held on an Exynos 5400), the switch last, so
         * it goes on only over a complete list.
         */
        fun lockWrites(use: String, list: String, switch: ByteArray, channels: List<ByteArray>, earfcns: List<Int>): List<NvWrite> {
            val width = channels.first().size
            if (earfcns.isEmpty()) throw IOException("no channel to lock")
            if (earfcns.size > channels.size) throw IOException("this modem locks up to ${channels.size} LTE channels")
            earfcns.firstOrNull { width < 4 && it > 0xFFFF }?.let { throw IOException("EARFCN $it does not fit this modem's channel list") }
            if (switch.isEmpty()) throw IOException("this modem's channel lock switch is empty")
            val unused = ByteArray(width) { 0xFF.toByte() }
            return channels.indices.map { NvWrite(list, it, earfcns.getOrNull(it)?.let { e -> ShannonNv.bytesOf(e.toLong(), width) } ?: unused) } +
                NvWrite(use, 0, ByteArray(switch.size).also { it[0] = 1 })
        }

        /** The writes that release: the switch off, then each list element back to its [originals] value where known. */
        fun releaseWrites(use: String, list: String, switch: ByteArray, channels: List<ByteArray>, originals: List<ByteArray?>): List<NvWrite> =
            listOf(NvWrite(use, 0, ByteArray(switch.size))) +
                channels.indices.mapNotNull { index ->
                    originals.getOrNull(index)?.takeIf { it.size == channels[index].size }?.let { NvWrite(list, index, it) }
                }

        /** TS 36.101: EARFCNs reach 262143. */
        private const val MAX_EARFCN = 262143L
    }
}
