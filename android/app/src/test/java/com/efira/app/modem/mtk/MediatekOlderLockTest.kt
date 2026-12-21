package com.efira.app.modem.mtk

import com.efira.app.modem.CellLock
import com.efira.app.modem.ForcingCommand
import com.efira.app.modem.Rat
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * GSM and 3G cell locks and the CA switch against a fake modem modelled on a Helio A22 (MT6761): its lock lists GSM,
 * 3G and LTE, accepts a GSM channel but refuses one with a BSIC, and accepts a 3G cell with its scrambling code.
 */
class MediatekOlderLockTest {
    private class Helio {
        val sent = ArrayList<String>()
        var lock = "+EMMCHLCK: 0"
        var form: String? = "+EMMCHLCK: (0-1),(0,2,7),(0,1),(0-46589),(0-511)"
        var keeps = true

        /** Whether an LTE or NR lock with the mode (six fields) is refused. */
        var refusesMode = false

        /** CA switch state; null for a modem without the command. */
        var aggregation: Int? = 0
        var takesAggregation = false

        /** Commands refused by their start. */
        var refuses = emptyList<String>()

        fun answer(command: String): String {
            sent += command
            if (refuses.any { command.startsWith(it) }) throw IOException("$command: ERROR")
            return when {
                command == "AT+EPBSEH=?" -> throw IOException("$command: ERROR")
                command == "AT+EPBSE=?" || command == "AT+EPBSE?" -> "+EPBSE: 154,147,524511,160,0,0,0,0,0,0"
                command == "AT+ERAT?" -> "+ERAT: 7,0,6,4"
                command == "AT+EMMCHLCK=?" -> form ?: throw IOException("$command: ERROR")
                command == "AT+EMMCHLCK?" -> lock
                command == "AT+EMMCHLCK=0" -> "".also { lock = "+EMMCHLCK: 0" }
                command.startsWith("AT+EMMCHLCK=1,") -> {
                    val fields = command.substringAfter('=').split(',')
                    if (fields[1] == "0" && fields.size > 4) throw IOException("$command: ERROR")
                    if (refusesMode && fields.size > 5) throw IOException("$command: +CME ERROR: 50")
                    if (keeps) lock = "+EMMCHLCK: " + fields.joinToString(",")
                    ""
                }
                command == "AT+ECASW?" -> aggregation?.let { "+ECASW: $it" } ?: throw IOException("$command: ERROR")
                command.startsWith("AT+ECASW=") -> "".also { if (takesAggregation) aggregation = command.substringAfter('=').toInt() }
                else -> ""
            }
        }
    }

    private fun forcing(modem: Helio) = MediatekForcing(at = modem::answer)

    @Test
    fun aGsmLockGoesAsAChannelWhereTheModemTakesNoBsic() {
        val modem = Helio()
        val forcing = forcing(modem)
        forcing.apply(ForcingCommand.LockCellOf(Rat.GSM, 71, 6))
        // Refused with the BSIC, accepted without; then read back from the modem.
        assertEquals(listOf("AT+EMMCHLCK=?", "AT+EMMCHLCK=1,0,0,71,6", "AT+EMMCHLCK=1,0,0,71", "AT+EMMCHLCK?"), modem.sent)
        val state = forcing.read()
        assertEquals(listOf(CellLock(71, -1)), state.gsmCells)
        assertEquals(emptyList<CellLock>(), state.wcdmaCells)
        assertEquals(emptyList<CellLock>(), state.lteCells)
        assertTrue(state.cellForced)
        assertEquals("GSM cell 71", state.summary())
        // A refused form is not sent again; a PCS 1900 channel sets the lock's third number.
        modem.sent.clear()
        forcing.apply(ForcingCommand.LockCellOf(Rat.GSM, 600, 17, pcs1900 = true))
        assertEquals("AT+EMMCHLCK=1,0,1,600", modem.sent.first())
        // Released like any cell lock.
        forcing.apply(ForcingCommand.ReleaseCells)
        assertEquals(emptyList<CellLock>(), forcing.read().gsmCells)
        assertFalse(forcing.read().cellForced)
    }

    @Test
    fun a3gLockKeepsItsCode() {
        val modem = Helio()
        val forcing = forcing(modem)
        forcing.apply(ForcingCommand.LockCellOf(Rat.WCDMA, 10713, 100))
        assertTrue("AT+EMMCHLCK=1,2,0,10713,100" in modem.sent)
        val state = forcing.read()
        assertEquals(listOf(CellLock(10713, 100)), state.wcdmaCells)
        assertEquals(emptyList<CellLock>(), state.gsmCells)
        assertEquals("WCDMA cell 10713/100", state.summary())
        // A whole channel.
        forcing.apply(ForcingCommand.LockCellOf(Rat.WCDMA, 10713, null))
        assertEquals(listOf(CellLock(10713, -1)), forcing.read().wcdmaCells)
    }

    @Test
    fun aLockTheModemTakesAndDoesNotShowIsLetGoAndSaid() {
        val modem = Helio().apply { keeps = false }
        val failure = runCatching { forcing(modem).apply(ForcingCommand.LockCellOf(Rat.WCDMA, 10713, 100)) }.exceptionOrNull()
        assertEquals("MediaTek: the modem took the UMTS lock and does not hold it", failure?.message)
        assertEquals("AT+EMMCHLCK=0", modem.sent.last())
    }

    /**
     * An LTE lock is sent with the connected-mode flag even though the modem lists five fields (on an MT6899 a
     * lock without it holds B8 in idle, but a handover moves it to B3). A modem that refuses the mode is locked without
     * it and the state notes IDLE_ONLY.
     */
    @Test
    fun anLteLockHoldsInAConnectionWhereTheModemTakesTheMode() {
        val poco = Helio().apply { form = "+EMMCHLCK: (0-3),(0,2,7,11),(0,1),(0-2279165),(0-1007)" }
        val forcing = forcing(poco)
        forcing.apply(ForcingCommand.LockCells(3749, listOf(29)))
        assertEquals("AT+EMMCHLCK=1,7,0,3749,29,3", poco.sent.last { it.startsWith("AT+EMMCHLCK=1,") })
        val held = forcing.read()
        assertEquals(listOf(CellLock(3749, 29)), held.lteCells)
        assertNull(held.note)
        // An idle-only lock set by another tool is reported as such.
        poco.lock = "+EMMCHLCK: 1,7,0,3749,29,0"
        assertEquals(MediatekForcing.IDLE_ONLY, forcing.read().note)

        val refusing = Helio().apply { refusesMode = true }
        val older = forcing(refusing)
        older.apply(ForcingCommand.LockCells(1300, listOf(429)))
        assertEquals(listOf("AT+EMMCHLCK=1,7,0,1300,429,3", "AT+EMMCHLCK=1,7,0,1300,429"), refusing.sent.filter { it.startsWith("AT+EMMCHLCK=1,") })
        assertEquals(MediatekForcing.IDLE_ONLY, older.read().note)
        older.apply(ForcingCommand.ReleaseCells)
        assertNull(older.read().note)
    }

    @Test
    fun olderLocksAreOfferedOnlyWhereTheModemNamesThemItself() {
        // No lock format reported: LTE locking is still tried; GSM and 3G locks are not offered.
        val silent = forcing(Helio().apply { form = null }).read()
        assertNull(silent.gsmCells)
        assertNull(silent.wcdmaCells)
        assertEquals(emptyList<CellLock>(), silent.lteCells)
        // An LTE-only lock.
        val lteOnly = forcing(Helio().apply { form = "+EMMCHLCK: (0-1),(7),(0),(0-262143),(0-503)" })
        assertNull(lteOnly.read().gsmCells)
        assertEquals("MediaTek: this modem has no GSM lock", runCatching { lteOnly.apply(ForcingCommand.LockCellOf(Rat.GSM, 71, null)) }.exceptionOrNull()?.message)
        // LTE and NR have their own commands.
        assertTrue(runCatching { forcing(Helio()).apply(ForcingCommand.LockCellOf(Rat.LTE, 1300, 429)) }.isFailure)
    }

    @Test
    fun theAggregationSwitchReadsAndSaysWhenItIsNotTaken() {
        // A modem that accepts the command and changes nothing (the Helio A22 on LTE).
        val none = Helio()
        assertEquals(false, forcing(none).read().aggregation)
        val failure = runCatching { forcing(none).apply(ForcingCommand.Aggregation(true)) }.exceptionOrNull()
        assertTrue(failure?.message.orEmpty().startsWith("MediaTek: the modem took the switch and still says off"))
        assertTrue("AT+ECASW=1" in none.sent)
        // One that applies it.
        val taking = Helio().apply { aggregation = 1; takesAggregation = true }
        val forcing = forcing(taking)
        forcing.apply(ForcingCommand.Aggregation(false))
        val off = forcing.read()
        assertEquals(false, off.aggregation)
        // Off alone is not a forcing (a phone may be off by default); ClearAll restores the phone's original state.
        assertFalse(off.any)
        forcing.apply(ForcingCommand.ClearAll(off))
        assertEquals(true, forcing.read().aggregation)
        // A modem without the command reports null.
        assertNull(forcing(Helio().apply { aggregation = null }).read().aggregation)
    }

    @Test
    fun clearAllLeavesAnAggregationSwitchThePhoneKeepsOffByItself() {
        val modem = Helio().apply { takesAggregation = true }
        val forcing = forcing(modem)
        // Off as the phone had it: nothing is sent.
        forcing.apply(ForcingCommand.ClearAll(forcing.read()))
        assertTrue(modem.sent.none { it.startsWith("AT+ECASW=") })
        // Turned on by the app, it is switched back off; turned on and off again, nothing is left to restore.
        forcing.apply(ForcingCommand.Aggregation(true))
        forcing.apply(ForcingCommand.ClearAll(forcing.read()))
        assertEquals("AT+ECASW=0", modem.sent.last { it.startsWith("AT+ECASW=") })
        modem.sent.clear()
        forcing.apply(ForcingCommand.Aggregation(true))
        forcing.apply(ForcingCommand.Aggregation(false))
        modem.sent.clear()
        forcing.apply(ForcingCommand.ClearAll(forcing.read()))
        assertTrue(modem.sent.none { it.startsWith("AT+ECASW=") })
    }

    @Test
    fun clearAllTriesEveryStepAndNamesEveryRefusal() {
        val modem = Helio().apply { refuses = listOf("AT+EMMCHLCK=0", "AT+EPBSE=") }
        val forcing = forcing(modem)
        val failure = runCatching { forcing.apply(ForcingCommand.ClearAll(forcing.read())) }.exceptionOrNull()
        // The technologies still went between the two refused steps.
        assertTrue(modem.sent.any { it.startsWith("AT+ERAT=") })
        val text = failure?.message.orEmpty()
        assertTrue(text, text.startsWith("Cell lock: AT+EMMCHLCK=0: ERROR; Bands: AT+EPBSE=") && text.endsWith(": ERROR"))
    }

    @Test
    fun clearAllNamesARefusedAggregationSwitchAfterTheOtherSteps() {
        val modem = Helio().apply { takesAggregation = true }
        val forcing = forcing(modem)
        forcing.apply(ForcingCommand.Aggregation(true))
        modem.refuses = listOf("AT+ECASW=")
        modem.sent.clear()
        val failure = runCatching { forcing.apply(ForcingCommand.ClearAll(forcing.read())) }.exceptionOrNull()
        assertEquals("Carrier aggregation: AT+ECASW=0: ERROR", failure?.message)
        assertTrue(modem.sent.any { it.startsWith("AT+ERAT=") } && modem.sent.any { it.startsWith("AT+EPBSE=") })
        // Tried once: the switch to restore is forgotten either way.
        modem.sent.clear()
        forcing.apply(ForcingCommand.ClearAll(forcing.read()))
        assertTrue(modem.sent.none { it.startsWith("AT+ECASW=") })
    }

    @Test
    fun theLogSaysWhatWasAsked() {
        assertEquals("GSM cell lock 71", ForcingCommand.LockCellOf(Rat.GSM, 71, null).describe())
        // A BSIC is written as NCC and BCC digits and parsed back from that form.
        assertEquals("GSM cell lock 74/21", ForcingCommand.LockCellOf(Rat.GSM, 74, 17).describe())
        assertEquals("74 / 21", CellLock(74, 17).text(Rat.GSM))
        assertEquals(17, CellLock.bsicOf("21"))
        assertEquals(6, CellLock.bsicOf("6"))
        assertNull(CellLock.bsicOf("18"))
        assertNull(CellLock.bsicOf(""))
        assertEquals("WCDMA cell lock 10713/100", ForcingCommand.LockCellOf(Rat.WCDMA, 10713, 100).describe())
        assertEquals("Carrier aggregation off", ForcingCommand.Aggregation(false).describe())
        assertEquals(true, MediatekAt.aggregationOf("+ECASW: 1"))
        assertNull(MediatekAt.aggregationOf(""))
    }
}
