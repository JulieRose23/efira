package com.efira.app.modem.mtk

import com.efira.app.modem.CellRole
import com.efira.app.modem.RadioCell
import com.efira.app.modem.Rat
import com.efira.app.modem.SimRadio

/**
 * Where each SIM is registered, as the modem's NAS names it on change (EM 251): network, location or tracking area and
 * cell identity with the technology, but no channel or PCI. It names a serving cell that neither RRC, which names one
 * only when it changes, nor Android has named.
 *
 * NAS follows RRC by up to 0.8 s after a change of cell, so an identity already seen on another cell is not given to
 * the new one.
 *
 * An LTE or NR cell is known by the physical layer's number of its protocol stack, so it is named only once the
 * engineering messages' numbering is known ([stacks]). A 2G or 3G cell comes by engineering messages itself, under the
 * same number.
 */
class MtkPlaces(private val stacks: MtkStacks) {
    private class Named(val rat: Rat, val mcc: String, val mnc: String, val area: Int, val cellId: Long)

    private val bySim = HashMap<Int, Named?>()
    private val byStack = HashMap<Int, Named?>()

    /** The cell (channel, PCI) each identity was first seen on, the last [KEPT] identities. */
    private val seen = object : LinkedHashMap<Pair<Rat, Long>, Pair<Int?, Int?>>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Pair<Rat, Long>, Pair<Int?, Int?>>) = size > KEPT
    }

    /** Takes a [MESSAGE] ([message], [record]) that serves [sims] (1, 2), from protocol [stack]; 0 where it names none. */
    fun on(message: MtkLayout.Message, record: ByteArray, sims: List<Int>, stack: Int = 0) {
        val named = read(message, record)
        for (sim in sims) bySim[sim] = named
        if (stack > 0) byStack[stack] = named
    }

    /** [sim] with its serving cell named where it had no identity. */
    fun fill(sim: SimRadio): SimRadio {
        val cell = sim.cells.firstOrNull { it.role == CellRole.PRIMARY } ?: return sim
        val made = named(cell, of(sim, cell.rat)?.takeIf { it.rat == cell.rat })
        return if (made === cell) sim else sim.copy(cells = sim.cells.map { if (it === cell) made else it })
    }

    private fun of(sim: SimRadio, rat: Rat): Named? {
        val slot = sim.slot.takeIf { it in 0..1 } ?: 0
        if (byStack.isEmpty()) return bySim[slot + 1]
        val first = stacks.first ?: return bySim[slot + 1].takeIf { rat != Rat.LTE && rat != Rat.NR }
        return byStack[first + slot]
    }

    private fun named(cell: RadioCell, named: Named?): RadioCell {
        // A GSM cell's BSIC may come later than its channel.
        val on = cell.arfcn to cell.pci.takeIf { cell.rat != Rat.GSM }
        cell.cellId?.let { id ->
            seen[cell.rat to id] = on
            if (named?.cellId != id) return cell
            val network = if (cell.mcc == null) named.mcc to named.mnc else cell.mcc to cell.mnc
            return if (cell.mcc != null && cell.tac != null) cell else cell.copy(mcc = network.first, mnc = network.second, tac = cell.tac ?: named.area)
        }
        if (named == null || seen.getOrPut(named.rat to named.cellId) { on } != on) return cell
        return cell.copy(mcc = named.mcc, mnc = named.mnc, tac = named.area, cellId = named.cellId)
    }

    /** Null while the SIM is not in normal service, or without a whole identity. */
    private fun read(message: MtkLayout.Message, record: ByteArray): Named? {
        fun u8(name: String, k: Int = 0): Int? = message.fields[name]?.let { record.getOrNull(it.offset + k) }?.toInt()?.and(0xFF)
        val rat = when (u8("active_rat_info")) {
            2 -> Rat.GSM
            3, 4 -> Rat.WCDMA
            5, 6 -> Rat.LTE
            // A Dimensity 8400 has one more value before NR's than a 1050; the technology's own field settles it.
            7, 8 -> Rat.NR.takeIf { u8("rat") == RAT_NR }
            else -> null
        } ?: return null
        val mcc = (1..3).map { u8("plmn_id.mcc$it") }.takeIf { d -> d.all { it in 0..9 } }?.joinToString("") ?: return null
        val mnc = listOf(u8("plmn_id.mnc1"), u8("plmn_id.mnc2")).takeIf { d -> d.all { it in 0..9 } }?.joinToString("") ?: return null
        val third = u8("plmn_id.mnc3")?.takeIf { it in 0..9 }?.toString() ?: ""
        // Areas are as over the air, high byte first; the cell identity is a number.
        val field = if (rat == Rat.GSM || rat == Rat.WCDMA) "la_code[0]" else "ta_code[0]"
        val area = (0 until if (rat == Rat.NR) 3 else 2).fold(0) { sum, k -> (sum shl 8) or (u8(field, k) ?: return null) }
        val cellId = (7 downTo 0).fold(0L) { sum, k -> (sum shl 8) or (u8("cell_id", k) ?: return null).toLong() }
        val bits = when (rat) { Rat.GSM -> 16; Rat.NR -> 36; else -> 28 }
        if (area !in 1 until (if (rat == Rat.NR) 0xFFFFFF else 0xFFFE) || cellId !in 1 until (1L shl bits) - 1) return null
        return Named(rat, mcc, mnc + third, area, cellId)
    }

    companion object {
        const val MESSAGE = "MSG_ID_EM_RAC_INFO_IND"
        private const val RAT_NR = 0x80
        private const val KEPT = 64
    }
}
