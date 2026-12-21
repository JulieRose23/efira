package com.efira.app.modem.mtk

import com.efira.app.modem.CellRole
import com.efira.app.modem.NetworkMode
import com.efira.app.modem.RadioCell
import com.efira.app.modem.Rat
import com.efira.app.modem.SimRadio
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

/**
 * The registered cell as the modem's NAS names it. The messages are laid out as four modems' logs have them (every NR
 * and 2G one named the cell its RRC or SI 3 did), with networks and identities made up.
 */
class MtkPlacesTest {
    /** [active]: the message's technology; [tech]: its own field for it; the network is 001 01, or 001 01x with [third]. */
    private fun rac(active: Int, tech: Int, area: Int, cellId: Long, third: Int = 0x0F): ByteArray {
        val b = ByteArray(100)
        fun put(at: Int, value: Int) { b[60 + at] = value.toByte() }
        b[0] = 0x13
        b[24] = 48
        b[56] = 251.toByte()
        put(4, active)
        listOf(0, 0, third, 1, 1, 0).forEachIndexed { k, digit -> put(11 + k, digit) }
        val nr = active >= 7
        if (active < 5) { put(17, area shr 8); put(18, area) } else { put(17, 0xFF); put(18, 0xFF) }
        if (active >= 5) for (k in 0 until if (nr) 3 else 2) put(20 + k, area shr (8 * ((if (nr) 2 else 1) - k))) else for (k in 20..22) put(k, 0xFF)
        for (k in 0..7) put(24 + k, (cellId shr (8 * k)).toInt())
        put(32, tech)
        return b
    }

    /** The message as a round takes it: the stacks' numbering, then the cell. */
    private class Nas {
        val stacks = MtkStacks()
        private val places = MtkPlaces(stacks)
        fun told(bytes: ByteArray, stack: Int = 1) {
            stacks.heard(stack, registered = true)
            places.on(MtkEmFallback.resolveAgent(bytes)!!, bytes, stacks.sims(stack, fromZero = false), stack)
        }
        fun fill(sim: SimRadio) = places.fill(sim)
    }

    private fun sim(cell: RadioCell, slot: Int = 0) = SimRadio(slot + 1, slot, "", NetworkMode.NONE, listOf(cell))
    private fun cell(rat: Rat, channel: Int, pci: Int?, id: Long? = null) = RadioCell(rat = rat, role = CellRole.PRIMARY, arfcn = channel, pci = pci, cellId = id)
    private fun Nas.named(cell: RadioCell, slot: Int = 0) = fill(sim(cell, slot)).cells.single().let { "${it.mcc} ${it.mnc} ${it.tac} ${it.cellId}" }
    private val none = "null null null null"

    @Test
    fun aCellNobodyNamed() {
        val places = Nas()
        places.told(rac(active = 5, tech = 4, area = 2_021, cellId = 0x0123405L))
        assertEquals("001 01 2021 1192965", places.named(cell(Rat.LTE, 1300, 77)))
        // Another technology's cell is not it.
        assertEquals(none, places.named(cell(Rat.NR, 156_510, 77)))
        places.told(rac(active = 7, tech = 0x80, area = 0x357F00, cellId = 0x1_2345_6789L, third = 0))
        assertEquals("001 010 3505920 4886718345", places.named(cell(Rat.NR, 520_110, 464)))
        // A Dimensity 8400 numbers NR 8; without the technology's own field saying NR neither is taken for it.
        places.told(rac(active = 8, tech = 0x80, area = 0xAD, cellId = 0x1_2345_678AL))
        assertEquals("001 01 173 4886718346", places.named(cell(Rat.NR, 156_510, 127)))
        places.told(rac(active = 7, tech = 4, area = 0xAD, cellId = 0x1_2345_678BL))
        assertEquals(none, places.named(cell(Rat.NR, 156_510, 128)))
        // 2G by engineering messages; the BSIC may come later.
        places.told(rac(active = 2, tech = 1, area = 18_708, cellId = 20_254))
        assertEquals("001 01 18708 20254", places.named(cell(Rat.GSM, 71, null)))
        assertEquals("001 01 18708 20254", places.named(cell(Rat.GSM, 71, 62)))
        // Limited service: the message still carries a cell, but the SIM is not registered there.
        places.told(rac(active = 1, tech = 1, area = 18_708, cellId = 20_254))
        assertEquals(none, places.named(cell(Rat.GSM, 71, 62)))
    }

    @Test
    fun aNamedCellStaysAsItIs() {
        val places = Nas()
        places.told(rac(active = 5, tech = 4, area = 2_021, cellId = 1_111))
        val whole = sim(cell(Rat.LTE, 1300, 77, id = 2_222).copy(mcc = "002", mnc = "02", tac = 9))
        assertSame(whole, places.fill(whole))
        assertSame(sim(cell(Rat.LTE, 1300, 77)).cells.size, 1)
        // The same cell, known by its number alone: its network and area are added.
        assertEquals("001 01 2021 1111", places.named(cell(Rat.LTE, 1849, 77, id = 1_111)))
    }

    /** NAS follows RRC by up to 0.8 s: right after a handover the last identity is still the old cell's. */
    @Test
    fun theOldCellsIdentityDoesNotPassToTheNewOne() {
        val places = Nas()
        places.told(rac(active = 5, tech = 4, area = 2_021, cellId = 1_111))
        assertEquals("001 01 2021 1111", places.named(cell(Rat.LTE, 1300, 77)))
        assertEquals(none, places.named(cell(Rat.LTE, 1300, 78)))
        places.told(rac(active = 5, tech = 4, area = 2_021, cellId = 1_112))
        assertEquals("001 01 2021 1112", places.named(cell(Rat.LTE, 1300, 78)))
        // Also when RRC or Android named the old cell.
        places.named(cell(Rat.LTE, 6200, 5, id = 3_333))
        places.told(rac(active = 5, tech = 4, area = 2_021, cellId = 3_333))
        assertEquals(none, places.named(cell(Rat.LTE, 6200, 6)))
    }

    /**
     * A Dimensity 800U numbers its engineering messages' stacks from 2: "2" is SIM 1's there, SIM 2's on the others.
     * Until it is known which, an LTE cell stays unnamed rather than get the other SIM's.
     */
    @Test
    fun whichSimAStackIs() {
        val places = Nas()
        places.told(rac(active = 5, tech = 4, area = 2_021, cellId = 1_111), stack = 2)
        assertEquals(none, places.named(cell(Rat.LTE, 1300, 77), slot = 0))
        assertEquals(none, places.named(cell(Rat.LTE, 1849, 78), slot = 1))
        places.told(rac(active = 5, tech = 4, area = 2_021, cellId = 2_222), stack = 3)
        assertEquals("001 01 2021 1111", places.named(cell(Rat.LTE, 1300, 77), slot = 0))
        assertEquals("001 01 2021 2222", places.named(cell(Rat.LTE, 1849, 78), slot = 1))

        // The speech codec's message, of no SIM, has 1 there: it changes nothing.
        places.stacks.heard(1)
        assertEquals("001 01 2021 1111", places.named(cell(Rat.LTE, 1300, 77), slot = 0))

        val usual = Nas()
        usual.told(rac(active = 5, tech = 4, area = 2_021, cellId = 1_111), stack = 2)
        usual.stacks.heard(1, registered = true)
        assertEquals(none, usual.named(cell(Rat.LTE, 1300, 77), slot = 0))
        assertEquals("001 01 2021 1111", usual.named(cell(Rat.LTE, 1849, 78), slot = 1))
        // A 2G cell comes by such messages itself.
        val gsm = Nas()
        gsm.told(rac(active = 2, tech = 1, area = 18_708, cellId = 20_254), stack = 2)
        assertEquals("001 01 18708 20254", gsm.named(cell(Rat.GSM, 71, 62), slot = 1))
        assertEquals(none, gsm.named(cell(Rat.GSM, 71, 62), slot = 0))
    }

    /** The selection parameters name no channel: they stay with the one measured first after they came. */
    @Test
    fun whoseTheSelectionParametersAre() {
        fun message(info: Int, size: Int, write: (ByteArray) -> Unit): Pair<MtkLayout.Message, ByteArray> {
            val b = ByteArray(60 + size)
            b[0] = 0x13
            b[24] = (size + 8).toByte()
            b[25] = ((size + 8) shr 8).toByte()
            b[56] = info.toByte()
            write(b)
            return MtkEmFallback.resolveAgent(b)!! to b
        }
        val select = message(0, 8) { it[60] = 6; it[62] = 4; it[67] = 24 }
        fun on(channel: Int) = hashMapOf(MtkGsm.CELL_SELECT to select, MtkGsm.MEASUREMENT to message(6, 728) { it[60] = 3; it[62] = channel.toByte() })
        val selected = MtkGsm.Selected()
        fun kept(channel: Int, cameAt: Long) = on(channel).also { selected.check(it, cameAt) }.containsKey(MtkGsm.CELL_SELECT)
        assertEquals(listOf(true, true, false, true), listOf(kept(71, 5_000), kept(71, 5_010), kept(72, 4_990), kept(71, 5_000)))
        // Another selection: they are the new cell's.
        assertEquals(listOf(true, false), listOf(kept(72, 9_000), kept(71, 9_000)))
        assertNull(MtkGsm.selection(select.first to select.second.copyOf().also { it[60] = 15 }))
    }
}
