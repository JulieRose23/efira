package com.efira.app.modem.qc

import com.efira.app.modem.BandFamily
import com.efira.app.modem.CellLock
import com.efira.app.modem.Forcing
import com.efira.app.modem.ForcingCommand
import com.efira.app.modem.ForcingResult
import com.efira.app.modem.GsmCellId
import com.efira.app.modem.NrMode
import com.efira.app.modem.Rat
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** GSM and 3G locks of a Qualcomm modem: its NV items, the bar of a GSM cell, and the technologies around a lock. */
class OlderLocksTest {
    private fun b(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }

    /** NV item files as an X52 has them: the 3G ones there, the GSM ones not. */
    private class Files(val held: MutableMap<String, ByteArray> = mutableMapOf()) : OlderLocks.Files {
        val done = ArrayList<String>()
        override fun read(path: String, max: Int): ByteArray? = held[path]?.let { it.copyOf(minOf(it.size, max)) }
        override fun write(path: String, content: ByteArray) {
            held[path] = content
            done += "write ${path.substringAfterLast('/')}"
        }

        override fun delete(path: String) {
            held.remove(path)
            done += "delete ${path.substringAfterLast('/')}"
        }
    }

    private val second = "_Subscription01"
    private fun x52() = Files(
        mutableMapOf(
            OlderLocks.WCDMA_CHANNEL to b(0, 0), OlderLocks.WCDMA_CHANNEL + second to b(0, 0),
            OlderLocks.WCDMA_STAY to b(0), OlderLocks.WCDMA_STAY + second to b(0),
        ),
    )

    @Test
    fun nothingIsHeldOnAFreshModem() {
        assertEquals(OlderLocks.Held(emptyList(), null, false), OlderLocks(x52()).held(0))
        assertEquals(OlderLocks.Held(emptyList(), null, null), OlderLocks(Files()).held(1))
    }

    @Test
    fun aGsmLockAndItsRelease() {
        val files = x52()
        val locks = OlderLocks(files)
        locks.writeGsm(0, listOf(977, 975))
        assertEquals(listOf("write rr_efs_arfcn_list", "write feature_lock_arfcn_enabled"), files.done)
        assertArrayEquals(b(0xD1, 0x03, 0xCF, 0x03), files.held[OlderLocks.GSM_LIST])
        assertEquals(listOf(977, 975), locks.held(0).gsm)
        assertEquals(emptyList<Int>(), locks.held(1).gsm)
        files.done.clear()
        locks.writeGsm(0, emptyList())
        assertEquals(listOf("delete feature_lock_arfcn_enabled", "delete rr_efs_arfcn_list"), files.done)
        assertEquals(emptyList<Int>(), locks.held(0).gsm)
        // Nothing there: nothing to delete.
        files.done.clear()
        locks.writeGsm(0, emptyList())
        assertEquals(emptyList<String>(), files.done)
        assertThrows(IllegalArgumentException::class.java) { locks.writeGsm(0, (1..7).toList()) }
        assertThrows(IllegalArgumentException::class.java) { locks.writeGsm(0, listOf(1024)) }
    }

    /** Six places with 0xFFFF in the unused ones; without the switch it holds nothing. */
    @Test
    fun aListWrittenElsewhere() {
        val list = b(0xD0, 0x03, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF, 0xFF)
        assertEquals(listOf(976), OlderLocks(Files(mutableMapOf(OlderLocks.GSM_LIST to list, OlderLocks.GSM_SWITCH to b(1)))).held(0).gsm)
        assertEquals(emptyList<Int>(), OlderLocks(Files(mutableMapOf(OlderLocks.GSM_LIST to list))).held(0).gsm)
    }

    @Test
    fun aWcdmaLockIsEachSimsOwn() {
        val files = x52()
        val locks = OlderLocks(files)
        locks.writeWcdma(1, 3007, stay = false)
        assertArrayEquals(b(0xBF, 0x0B), files.held[OlderLocks.WCDMA_CHANNEL + second])
        assertEquals(OlderLocks.Held(emptyList(), 3007, false), locks.held(1))
        assertNull(locks.held(0).wcdma)
        locks.writeWcdma(1, 3007, stay = true)
        assertEquals(true, locks.held(1).stay)
        locks.writeWcdma(1, null, stay = false)
        assertEquals(OlderLocks.Held(emptyList(), null, false), locks.held(1))
        assertThrows(IllegalArgumentException::class.java) { locks.writeWcdma(0, 20, stay = false) }
    }

    @Test
    fun onlyTechnologiesTheModemHasAreOffered() {
        val state = forcing(setOf(Rat.GSM, Rat.LTE))
        val shown = OlderLocks.shown(state, OlderLocks.Held(listOf(976, 977), 3007, true))
        assertEquals(listOf(CellLock(976, -1), CellLock(977, -1)), shown.gsmCells)
        assertEquals(6, shown.older.channels[Rat.GSM])
        val gsmOnly = OlderLocks.shown(state.copy(hardware = state.hardware - BandFamily.WCDMA), OlderLocks.Held(emptyList(), 3007, true))
        assertNull(gsmOnly.wcdmaCells)
        assertNull(gsmOnly.wcdmaStay)
    }

    /** The request as an X52 takes it, for a made-up cell: 262 03, LAC 12345, CID 23456, ARFCN 1020, BSIC 37. */
    @Test
    fun theBarOfAGsmCell() {
        val cell = GsmCellId.of(1020, CellLock.bsicOf("37"), 12345, 23456, "262", "03")!!
        assertEquals("00be:010a00fc031f62f230a05b393002040000000071", QmiForcing.barGsm(cell, bar = true).wire)
        assertEquals("00be:010a00fc031f62f230a05b393002040001000000", QmiForcing.barGsm(cell, bar = false).wire)
        assertArrayEquals(b(0x13, 0x00, 0x30), QmiForcing.plmnOctets(310, 30, 3))
        assertArrayEquals(b(0x13, 0x00, 0x14), QmiForcing.plmnOctets(310, 410, 3))
    }

    /** The blocked LTE channels: offered only where the modem's own item list names them. */
    @Test
    fun theLteBlacklist() {
        val x52 = Files(mutableMapOf(LteBlacklist.CONF to "/nv/item_files/modem/lte/rrc/efs/cell_lock_list\n".toByteArray()))
        assertNull(LteBlacklist(x52).held(0))
        assertNull(LteBlacklist(Files()).held(0))
        val conf = "/nv/reg_files/modem/lte/rrc/csp/pref_freq_list\r\n${LteBlacklist.ITEM}\r\n${LteBlacklist.ITEM}_Subscription01\r\n".toByteArray()
        val files = Files(mutableMapOf(LteBlacklist.CONF to conf))
        val list = LteBlacklist(files)
        assertEquals(emptyList<Int>(), list.held(1))
        list.write(1, listOf(9560))
        assertArrayEquals(b(0x58, 0x25, 0, 0), files.held[LteBlacklist.ITEM + second])
        assertEquals(listOf(9560), list.held(1))
        assertEquals(emptyList<Int>(), list.held(0))
        list.write(0, listOf(1600, 66486))
        assertEquals(listOf(1600, 66486), list.held(0))
        list.write(1, emptyList())
        assertNull(files.held[LteBlacklist.ITEM + second])
        assertThrows(IllegalArgumentException::class.java) { list.write(0, listOf(262_140)) }
        assertThrows(IllegalArgumentException::class.java) { list.write(0, (100..106).toList()) }
    }

    @Test
    fun aGsmCellIsNamedOnlyByItsWholeIdentity() {
        assertNull(GsmCellId.of(1020, 31, 12345, null, "262", "03"))
        assertNull(GsmCellId.of(1020, 31, null, 23456, "262", "03"))
        assertNull(GsmCellId.of(1020, 31, 12345, 0xFFFF, "262", "03"))
        assertNull(GsmCellId.of(1020, 31, 12345, 23456, null, "03"))
        val cell = GsmCellId.of(1020, 31, 12345, 23456, "310", "030")!!
        assertEquals("1020/37 12345 23456 310 030", cell.toString())
        assertEquals(cell, GsmCellId.parse(cell.toString()))
        assertNull(GsmCellId.parse("1020/37 12345 23456"))
    }

    // ── The technologies around a lock ───────────────────────────────────────────────────────────────────────────────

    private val hardware = mapOf(BandFamily.GSM to setOf(900), BandFamily.WCDMA to setOf(1), BandFamily.LTE to setOf(3), BandFamily.NR to setOf(78))
    private fun forcing(technologies: Set<Rat>) = Forcing(technologies, hardware, NrMode.BOTH, hardware, emptyList(), null, gsmCells = emptyList(), wcdmaCells = emptyList(), older = OlderLocks.RULES)

    private class Memory(var kept: Set<Rat>? = null) : OlderLockSteps.Memory {
        override fun get() = kept
        override fun set(technologies: Set<Rat>?) {
            kept = technologies
        }
    }

    private inner class Modem(var state: Forcing, val refuses: (ForcingCommand) -> Boolean = { false }) {
        val memory = Memory()
        val sent = ArrayList<ForcingCommand>()
        val steps = OlderLockSteps(memory) { command ->
            if (command != null) sent += command
            if (command != null && refuses(command)) ForcingResult(state, "refused") else {
                state = when (command) {
                    is ForcingCommand.Technologies -> state.copy(technologies = command.technologies)
                    // A 3G lock restarts the modem, after which the phone puts its own network types back.
                    is ForcingCommand.LockCellOf -> if (command.rat == Rat.GSM) state.copy(gsmCells = command.channels.map { CellLock(it, -1) })
                    else state.copy(wcdmaCells = command.channels.map { CellLock(it, -1) }, technologies = all)
                    is ForcingCommand.ReleaseCellOf -> state.copy(gsmCells = emptyList())
                    else -> state
                }
                ForcingResult(state, null)
            }
        }
    }

    private val all = setOf(Rat.GSM, Rat.WCDMA, Rat.LTE, Rat.NR)
    private val lock = ForcingCommand.LockCellOf(Rat.GSM, 976, null)

    @Test
    fun aLockHoldsTheSimToItsTechnologyAndTheReleaseGivesTheOthersBack() = runBlocking {
        val modem = Modem(forcing(all))
        assertNull(modem.steps.lock(lock, modem.state).error)
        assertEquals(listOf(ForcingCommand.Technologies(setOf(Rat.GSM)), lock), modem.sent)
        assertEquals(emptySet<Rat>(), modem.memory.kept)
        // Another channel: the technologies stay, and so does what to give back.
        modem.sent.clear()
        modem.steps.lock(lock.copy(channel = 977), modem.state)
        assertEquals(1, modem.sent.size)
        modem.sent.clear()
        val released = modem.steps.release(ForcingCommand.ReleaseCellOf(Rat.GSM))
        assertEquals(listOf(ForcingCommand.ReleaseCellOf(Rat.GSM), ForcingCommand.Technologies(all)), modem.sent)
        assertEquals(all, released.state?.technologies)
        assertNull(modem.memory.kept)
    }

    @Test
    fun aLockThatRestartsTheModemGoesBeforeTheTechnologies() = runBlocking {
        val modem = Modem(forcing(all))
        val wcdma = ForcingCommand.LockCellOf(Rat.WCDMA, 3007, null)
        val locked = modem.steps.lock(wcdma, modem.state)
        assertEquals(listOf(wcdma, ForcingCommand.Technologies(setOf(Rat.WCDMA))), modem.sent)
        assertEquals(setOf(Rat.WCDMA), locked.state?.technologies)
        // Another channel: the restart undid the technologies, so they are set again; what to give back stays noted.
        modem.sent.clear()
        modem.steps.lock(wcdma.copy(channel = 10588), modem.state)
        assertEquals(listOf(wcdma.copy(channel = 10588), ForcingCommand.Technologies(setOf(Rat.WCDMA))), modem.sent)
        assertEquals(emptySet<Rat>(), modem.memory.kept)
    }

    @Test
    fun aNarrowerChoiceIsGivenBackAsItWas() = runBlocking {
        val modem = Modem(forcing(setOf(Rat.GSM, Rat.LTE)))
        modem.steps.lock(lock, modem.state)
        assertEquals(setOf(Rat.GSM, Rat.LTE), modem.memory.kept)
        modem.steps.release(ForcingCommand.ReleaseCellOf(Rat.GSM))
        assertEquals(setOf(Rat.GSM, Rat.LTE), modem.state.technologies)
    }

    @Test
    fun aSimAlreadyOnGsmAloneStaysSo() = runBlocking {
        val modem = Modem(forcing(setOf(Rat.GSM)))
        modem.steps.lock(lock, modem.state)
        modem.steps.release(ForcingCommand.ReleaseCellOf(Rat.GSM))
        assertEquals(listOf(lock, ForcingCommand.ReleaseCellOf(Rat.GSM)), modem.sent)
    }

    @Test
    fun aRefusedLockLeavesTheTechnologiesAsTheyWere() = runBlocking {
        val modem = Modem(forcing(all)) { it is ForcingCommand.LockCellOf }
        assertEquals("refused", modem.steps.lock(lock, modem.state).error)
        assertEquals(all, modem.state.technologies)
        assertNull(modem.memory.kept)
        val types = Modem(forcing(all)) { it is ForcingCommand.Technologies }
        assertEquals("refused", types.steps.lock(lock, types.state).error)
        assertTrue(lock !in types.sent)
    }

    @Test
    fun technologiesChosenOverTheLockStay() = runBlocking {
        val modem = Modem(forcing(all))
        modem.steps.lock(lock, modem.state)
        modem.state = modem.state.copy(technologies = setOf(Rat.GSM, Rat.LTE))
        modem.sent.clear()
        modem.steps.release(ForcingCommand.ReleaseCellOf(Rat.GSM))
        assertEquals(listOf<ForcingCommand>(ForcingCommand.ReleaseCellOf(Rat.GSM)), modem.sent)
        assertNull(modem.memory.kept)
    }

    @Test
    fun theNotesInTheLog() {
        assertEquals("GSM cell lock 976, 977", ForcingCommand.LockCellOf(Rat.GSM, 976, null, more = listOf(977)).describe())
        assertEquals("WCDMA cell lock 3007, staying on its cell", ForcingCommand.LockCellOf(Rat.WCDMA, 3007, null, stay = true).describe())
        assertEquals("WCDMA cell lock released", ForcingCommand.ReleaseCellOf(Rat.WCDMA).describe())
        assertEquals("GSM cells blocked 1020/37", ForcingCommand.BlockGsm(listOf(GsmCellId(1020, 31, 12345, 23456, 262, 3))).describe())
    }
}
