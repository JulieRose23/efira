package com.efira.app.modem.mtk

import com.efira.app.modem.BandFamily
import com.efira.app.modem.ForcingCommand
import com.efira.app.modem.Rat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/** Pixel MediaTek modem detection and band masks (set, read back, restored), against a fake modem. */
class TensorBandsTest {
    /** Modelled on a Pixel 11 Pro XL: four NR fields set both masks, five are refused. */
    private class Modem {
        var lte = "154,147,524511,160,66,0,0,0,0,0"
        var nr = "\"0000009A\",\"00000093\",\"0008006F0000000000000002\",\"080000550000000000003000\""
        var second: String? = "\"080000550000000000001000\""
        val sent = ArrayList<String>()
        var locks: String? = null

        /** The second mask that results from setting the first. */
        var follows: (String) -> String? = { mask -> if (mask == "\"080000550000000000003000\"") "\"080000550000000000001000\"" else null }
        var takes = true
        var rat = "+ERAT: 23,0,22,128"

        /** Commands refused by their start. */
        var refuses = emptyList<String>()

        fun at(command: String): String {
            sent += command
            if (refuses.any { command.startsWith(it) }) throw IOException("$command: ERROR")
            return when {
                command == "AT+EPBSE?" -> "+EPBSE: $lte"
                command == "AT+EPBSE=?" -> "+EPBSE: 154,147,4294967295,255,127,0,0,0,0,0"
                command == "AT+EPBSEH?" -> "+EPBSEH: " + listOfNotNull(nr, second).joinToString(",")
                command == "AT+EPBSEH=?" -> "+EPBSEH: \"0000009A\",\"00000093\",\"FFFFFFFF000000FF0000007F\",\"" + "FFFFFFFFFFFFFFFFFFFFFFFF" + "0".repeat(40) + "0000001B\""
                command.startsWith("AT+EPBSE=") -> "".also { if (takes) lte = command.substringAfter('=') }
                command.startsWith("AT+EPBSEH=") -> {
                    val fields = command.substringAfter('=')
                    if (fields.count { it == ',' } != 3) throw IOException("$command: ERROR")
                    if (takes) {
                        nr = fields
                        second = follows(fields.substringAfterLast(','))
                    }
                    ""
                }
                command == "AT+ERAT?" -> rat
                command.startsWith("AT+ERAT=") -> "".also { rat = "+ERAT: 23,0," + command.substringAfter('=') }
                command == "AT+EMMCHLCK=?" -> locks ?: throw IOException("$command: +CME ERROR: 100")
                command == "AT+EMMCHLCK?" -> "+EMMCHLCK: 0"
                else -> throw IOException("$command: ERROR")
            }
        }

        val writes get() = sent.filter { it.startsWith("AT+EPBSE=") || it.startsWith("AT+EPBSEH=") }.filter { !it.endsWith("=?") }
    }

    private class Memory : TensorBands.Kept {
        val map = HashMap<String, String>()
        override fun get(key: String): String? = map[key]
        override fun set(key: String, value: String?) {
            if (value == null) map.remove(key) else map[key] = value
        }
    }

    private val modem = Modem()
    private val memory = Memory()
    private fun bands(sim: String = "sub1") = TensorBands(modem::at, memory, { sim }, pause = {})
    private val forcing = MediatekForcing(bands(), modem::at)

    private val lteStart = modem.lte
    private val nrStart = modem.nr

    // ── Modem detection ──

    @Test
    fun thePixelsModemIsToldByItsRadio() {
        assertTrue(MediatekSource.mediatekRadio("MTK-t900-release", "a900a-260716-260801-B-1", "Tensor G6"))
        assertFalse(MediatekSource.mediatekRadio("Samsung S.LSI Vendor RIL 5400 V2.3 Build 2026-10-28 00:00:58", "g5400c-260908-260923-B-16420331,g5400c-260908-260923-B-16420331", "Tensor G4"))
        // No RIL answer: decide by baseband version, then by chip.
        assertTrue(MediatekSource.mediatekRadio("", "a900a-MP_260716", "Tensor G6"))
        assertFalse(MediatekSource.mediatekRadio("", "g5400i-250909", "Tensor G5"))
        assertTrue(MediatekSource.mediatekRadio("", "", "Tensor G6"))
        assertFalse(MediatekSource.mediatekRadio("", "", "Tensor G5"))
    }

    // ── Reading ──

    @Test
    fun masksAreReadInBothForms() {
        val state = forcing.read()
        assertEquals(setOf(1, 2, 3, 4, 5, 7, 8, 20, 38, 40, 66, 71), state.bands[BandFamily.LTE])
        assertEquals(setOf(1, 3, 5, 7, 28, 77, 78), state.bands[BandFamily.NR])
        assertEquals(setOf(850, 900, 1800, 1900), state.bands[BandFamily.GSM])
        assertEquals(setOf(1, 2, 5, 8), state.bands[BandFamily.WCDMA])
        // The modem lists more bands than the phone uses: they are available, and not a forcing.
        assertTrue(state.hardware.getValue(BandFamily.NR).containsAll(setOf(2, 96, 257, 258, 260, 261)))
        assertEquals(state.bands, state.own)
        assertFalse(state.any)
        assertEquals(emptyList<String>(), modem.writes)
        // No cell lock support reported: none offered.
        assertNull(state.lteCells)
        assertNull(state.nrCells)
    }

    @Test
    fun otherFormsAreNotTaken() {
        assertNull(TensorBands.Masks.parse("+EPBSE: 154,147,524511,160", nr = false))
        assertNull(TensorBands.Masks.parse("+EPBSE: 154,147,4294967296,160,66,0,0,0,0,0", nr = false))
        assertNull(TensorBands.Masks.parse("+EPBSEH: \"0000009A\",\"00000093\",\"0008006F0000000000000002\"", nr = true))
        // Not whole 8-digit words.
        assertNull(TensorBands.Masks.parse("+EPBSEH: \"0000009A\",\"00000093\",\"0008006F0000000000000002\",\"0800005\"", nr = true))
        modem.lte = "1,2,3"
        assertTrue(runCatching { forcing.read() }.isFailure)
        assertTrue(runCatching { forcing.apply(ForcingCommand.Bands(BandFamily.LTE, setOf(3))) }.isFailure)
        assertEquals(emptyList<String>(), modem.writes)
    }

    // ── Locking ──

    @Test
    fun lteGoesByTheDecimalCommandAndNothingElseWithIt() {
        forcing.apply(ForcingCommand.Bands(BandFamily.LTE, setOf(3, 38, 66)))
        assertEquals(listOf("AT+EPBSE=154,147,4,32,2,0,0,0,0,0"), modem.writes)
        assertEquals(nrStart, modem.nr)
        val state = forcing.read()
        assertTrue(state.forced(BandFamily.LTE))
        assertFalse(state.forced(BandFamily.NR))
        assertEquals("LTE B3, B38, B66", state.summary())
        assertEquals(setOf(1, 2, 3, 4, 5, 7, 8, 20, 38, 40, 66, 71), state.open(BandFamily.LTE))
    }

    @Test
    fun nrKeepsTheOtherFieldsAndGoesOutInFour() {
        forcing.apply(ForcingCommand.Bands(BandFamily.NR, setOf(66)))
        assertEquals(listOf("AT+EPBSEH=\"0000009A\",\"00000093\",\"0008006F0000000000000002\",\"000000000000000000000002\""), modem.writes)
        assertEquals(setOf(66), forcing.read().bands[BandFamily.NR])
        // n258 (ninth word) can be selected too.
        forcing.apply(ForcingCommand.Bands(BandFamily.NR, setOf(78, 258)))
        assertEquals("AT+EPBSEH=\"0000009A\",\"00000093\",\"0008006F0000000000000002\",\"" + "000000000000000000002000" + "0".repeat(40) + "00000002\"", modem.writes.last())
        assertEquals(setOf(78, 258), forcing.read().bands[BandFamily.NR])
    }

    @Test
    fun unknownGsmBitsStay() {
        modem.lte = "411,147,524511,160,66,0,0,0,0,0" // 0x19B: a bit of none of the four bands
        forcing.apply(ForcingCommand.Bands(BandFamily.GSM, setOf(900)))
        assertEquals("AT+EPBSE=259,147,524511,160,66,0,0,0,0,0", modem.writes.single())
    }

    // ── Releasing ──

    @Test
    fun aLockIsLetGoToWhatWasFoundAtFirst() {
        forcing.apply(ForcingCommand.Bands(BandFamily.NR, setOf(78)))
        forcing.apply(ForcingCommand.Bands(BandFamily.NR, setOf(1, 78)))
        val state = forcing.read()
        forcing.apply(ForcingCommand.Bands(BandFamily.NR, state.open(BandFamily.NR)))
        // The original field is written back, and the second mask returns with it.
        assertEquals(nrStart, modem.nr)
        assertEquals("\"080000550000000000001000\"", modem.second)
        assertEquals(emptyMap<String, String>(), memory.map)
        assertFalse(forcing.read().any)
    }

    @Test
    fun clearAllPutsBothBackAndTouchesNothingElse() {
        forcing.apply(ForcingCommand.Bands(BandFamily.LTE, setOf(3)))
        forcing.apply(ForcingCommand.Bands(BandFamily.WCDMA, setOf(1)))
        forcing.apply(ForcingCommand.Bands(BandFamily.NR, setOf(78)))
        modem.sent.clear()
        forcing.apply(ForcingCommand.ClearAll(forcing.read()))
        assertEquals(lteStart, modem.lte)
        assertEquals(nrStart, modem.nr)
        assertEquals(emptyMap<String, String>(), memory.map)
        assertTrue(modem.sent.none { it.startsWith("AT+ERAT=") || it == MediatekAt.UNLOCK })
        // Nothing changed: nothing is sent.
        modem.sent.clear()
        forcing.apply(ForcingCommand.ClearAll(forcing.read()))
        assertEquals(emptyList<String>(), modem.writes)
    }

    @Test
    fun theRestorePointOutlivesTheAppAndIsTheSims() {
        forcing.apply(ForcingCommand.Bands(BandFamily.LTE, setOf(20)))
        val later = MediatekForcing(bands(), modem::at)
        assertEquals(setOf(1, 2, 3, 4, 5, 7, 8, 20, 38, 40, 66, 71), later.read().open(BandFamily.LTE))
        // Another SIM was not locked here: its bands are its own, the rest are available.
        val other = MediatekForcing(bands("sub2"), modem::at).read()
        assertFalse(other.forced(BandFamily.LTE))
        assertTrue(7 in other.hardware.getValue(BandFamily.LTE))
        later.apply(ForcingCommand.ClearAll(later.read()))
        assertEquals(lteStart, modem.lte)
    }

    // ── Rejected changes ──

    @Test
    fun aChangeNotTakenIsToldAndLeavesNoRestorePoint() {
        modem.takes = false
        val failure = runCatching { forcing.apply(ForcingCommand.Bands(BandFamily.LTE, setOf(3))) }.exceptionOrNull()
        assertTrue(failure?.message.orEmpty(), failure?.message.orEmpty().contains("after B3; put back as it was"))
        assertEquals(lteStart, modem.lte)
        assertEquals(emptyMap<String, String>(), memory.map)
    }

    @Test
    fun aSecondMaskThatStaysWiderIsNotALock() {
        modem.follows = { "\"080000550000000000001000\"" }
        val failure = runCatching { forcing.apply(ForcingCommand.Bands(BandFamily.NR, setOf(66))) }.exceptionOrNull()
        assertTrue(failure?.message.orEmpty(), failure?.message.orEmpty().endsWith("after n66; put back as it was"))
        assertEquals(nrStart, modem.nr)
        assertEquals(emptyMap<String, String>(), memory.map)
    }

    // ── RATs ──

    @Test
    fun technologiesGoBackToThePhonesOwn() {
        // 2G is disabled by the phone itself: not offered, not a forcing.
        modem.rat = "+ERAT: 22,0,21,128"
        val own = setOf(Rat.WCDMA, Rat.LTE, Rat.NR)
        assertEquals(own, forcing.read().available)
        assertFalse(forcing.read().any)
        forcing.apply(ForcingCommand.Technologies(setOf(Rat.LTE)))
        val state = forcing.read()
        assertEquals(setOf(Rat.LTE), state.technologies)
        assertEquals(own, state.available)
        assertTrue(state.technologiesForced)
        forcing.apply(ForcingCommand.ClearAll(state))
        assertEquals(own, forcing.read().technologies)
        assertEquals(emptyMap<String, String>(), memory.map)
        assertEquals(emptyList<String>(), modem.writes)
    }

    @Test
    fun clearAllPutsTheBandsBackWhenTheNetworkTypeIsRefused() {
        forcing.apply(ForcingCommand.Technologies(setOf(Rat.LTE)))
        forcing.apply(ForcingCommand.Bands(BandFamily.LTE, setOf(3)))
        modem.refuses = listOf("AT+ERAT=")
        val failure = runCatching { forcing.apply(ForcingCommand.ClearAll(forcing.read())) }.exceptionOrNull()
        assertTrue(failure?.message.orEmpty(), failure?.message.orEmpty().startsWith("Network type: AT+ERAT="))
        assertEquals(lteStart, modem.lte)
        assertEquals(nrStart, modem.nr)
        // The network type is still to be restored: the next clear tries it again.
        modem.refuses = emptyList()
        modem.sent.clear()
        forcing.apply(ForcingCommand.ClearAll(forcing.read()))
        assertTrue(modem.sent.any { it.startsWith("AT+ERAT=") })
        assertEquals(setOf(Rat.GSM, Rat.WCDMA, Rat.LTE, Rat.NR), forcing.read().technologies)
    }

    // ── The cell lock ──

    @Test
    fun aCellLockIsOfferedWhereTheModemNamesIt() {
        modem.locks = "+EMMCHLCK: (0-1),(0,2,7,11),(0,1),(0-3279165),(0-1007),(0-3)"
        val state = MediatekForcing(bands(), modem::at).read()
        assertEquals(emptyList<Any>(), state.lteCells)
        assertEquals(emptyList<Any>(), state.nrCells)
        assertEquals(setOf(Rat.GSM, Rat.WCDMA, Rat.LTE, Rat.NR), state.technologies)
    }
}
