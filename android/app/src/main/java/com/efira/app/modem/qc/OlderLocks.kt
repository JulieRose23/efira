package com.efira.app.modem.qc

import android.content.Context
import com.efira.app.modem.CellLock
import com.efira.app.modem.Forcing
import com.efira.app.modem.GsmCellId
import com.efira.app.modem.OlderLockRules
import com.efira.app.modem.Rat

/**
 * GSM and 3G channel locks of a Qualcomm modem, kept in NV item files, a set per SIM (SIM 2's with `_Subscription01`).
 *
 * - GSM: `rr_efs_arfcn_list`, u16 ARFCNs, in force while `feature_lock_arfcn_enabled` is 1. The modem reads both when
 *   it starts, and when its radio goes off and on while the SIM is on GSM. After each power scan it keeps to the listed
 *   channels it heard; where it heard none it camps as usual, so a lock on an absent channel does not cost the service.
 * - 3G: `wcdma_rrc_freq_lock_item`, one u16 UARFCN, 0 for none; `wcdma_rrc_enable_psc_lock` 1 keeps the phone on the
 *   cell it is on. Both are read only when the modem starts.
 *
 * Seen on an X52 on both SIMs: the GSM lock held a cell 20 dB weaker than its neighbour; with a UARFCN set the modem
 * tried that channel alone (its search logs), where it otherwise went through some 370. The scrambling code switch is
 * not confirmed to work.
 */
internal class OlderLocks(private val files: Files) {
    /** The modem's NV item files: [read] is null for an absent one, and each throws when the modem can't be asked. */
    interface Files {
        fun read(path: String, max: Int): ByteArray?
        fun write(path: String, content: ByteArray)
        fun delete(path: String)
    }

    /** [stay]: 3G is kept on its cell; null where the modem has no such item. */
    data class Held(val gsm: List<Int>, val wcdma: Int?, val stay: Boolean?)

    fun held(slot: Int): Held {
        val on = files.read(item(GSM_SWITCH, slot), 1)?.firstOrNull()?.toInt() == 1
        return Held(
            gsm = if (on) files.read(item(GSM_LIST, slot), GSM_READ_MAX)?.let(::channelsOf).orEmpty() else emptyList(),
            wcdma = files.read(item(WCDMA_CHANNEL, slot), 2)?.let(::channelsOf)?.firstOrNull { it != 0 },
            stay = files.read(item(WCDMA_STAY, slot), 1)?.firstOrNull()?.let { it.toInt() == 1 },
        )
    }

    /** Writes the GSM channels (empty: none); in force after the radio's next start. */
    fun writeGsm(slot: Int, channels: List<Int>) {
        val switch = item(GSM_SWITCH, slot)
        val list = item(GSM_LIST, slot)
        if (channels.isEmpty()) {
            // The switch first: a list without it holds nothing.
            for (path in listOf(switch, list)) if (files.read(path, GSM_READ_MAX) != null) files.delete(path)
            return
        }
        require(channels.size <= GSM_MAX) { "the modem locks up to $GSM_MAX GSM channels" }
        channels.firstOrNull { it !in 0..GsmCellId.MAX_ARFCN }?.let { throw IllegalArgumentException("ARFCN $it is out of range") }
        files.write(list, bytesOf(channels))
        files.write(switch, byteArrayOf(1))
    }

    /** Writes the 3G channel (null: none) and whether to stay on its cell; in force after the modem's next start. */
    fun writeWcdma(slot: Int, channel: Int?, stay: Boolean) {
        if (channel != null) require(wcdmaBandForUarfcn(channel) != null) { "UARFCN $channel is in no 3G band" }
        files.write(item(WCDMA_CHANNEL, slot), bytesOf(listOf(channel ?: 0)))
        // An item the modem lacks is created only to turn the switch on.
        val path = item(WCDMA_STAY, slot)
        val now = files.read(path, 1)?.firstOrNull()?.toInt() == 1
        if (now != stay) files.write(path, byteArrayOf(if (stay) 1 else 0))
    }

    companion object {
        private const val GERAN = "/nv/item_files/modem/geran"
        private const val WCDMA = "/nv/item_files/wcdma/rrc"
        const val GSM_LIST = "$GERAN/rr_efs_arfcn_list"
        const val GSM_SWITCH = "$GERAN/grr/feature_lock_arfcn_enabled"
        const val WCDMA_CHANNEL = "$WCDMA/wcdma_rrc_freq_lock_item"
        const val WCDMA_STAY = "$WCDMA/wcdma_rrc_enable_psc_lock"

        /** Channels one GSM lock takes from the app; the modem reads up to 20 from the list. */
        const val GSM_MAX = 6
        private const val GSM_READ_MAX = 40

        /** An unused place in the GSM list. */
        private const val UNUSED = 0xFFFF

        /** Neither lock names a cell: GSM ones are channels, and 3G only stays on the cell it finds. */
        val RULES = OlderLockRules(channels = mapOf(Rat.GSM to GSM_MAX), codes = emptySet(), restart = setOf(Rat.WCDMA), narrows = true)

        fun item(path: String, slot: Int): String = if (slot == 0) path else "${path}_Subscription%02d".format(slot)

        fun channelsOf(bytes: ByteArray): List<Int> = (0 until bytes.size / 2)
            .map { (bytes[it * 2].toInt() and 0xFF) or ((bytes[it * 2 + 1].toInt() and 0xFF) shl 8) }
            .filter { it != UNUSED }.distinct()

        fun bytesOf(channels: List<Int>): ByteArray = ByteArray(channels.size * 2) { (channels[it / 2] shr (8 * (it % 2))).toByte() }

        /** [state] with the locks [held]; the bands say whether the modem has the technology at all. */
        fun shown(state: Forcing, held: Held): Forcing = state.copy(
            gsmCells = if (Rat.GSM in state.available) held.gsm.map { CellLock(it, -1) } else null,
            wcdmaCells = if (Rat.WCDMA in state.available) listOfNotNull(held.wcdma?.let { CellLock(it, -1) }) else null,
            wcdmaStay = held.stay?.takeIf { Rat.WCDMA in state.available },
            older = RULES,
        )
    }
}

/**
 * GSM cells a SIM must avoid (NAS 0x00BE bars one cell for a time). The modem keeps the bars in memory only and tells
 * nobody what it holds, so the list lives here and is sent again while the modem is read ([QualcommSource]).
 */
class GsmBlockMemory(context: Context) {
    private val prefs = context.getSharedPreferences("forcing_gsm_blocked", Context.MODE_PRIVATE)

    fun get(slot: Int): List<GsmCellId> = prefs.getString(key(slot), null)?.lines()?.mapNotNull(GsmCellId::parse).orEmpty()

    fun set(slot: Int, cells: List<GsmCellId>) {
        prefs.edit().apply { if (cells.isEmpty()) remove(key(slot)) else putString(key(slot), cells.joinToString("\n")) }.apply()
    }

    private fun key(slot: Int) = "slot$slot"

    companion object {
        /** Cells the list takes. */
        const val MAX = 6
    }
}
