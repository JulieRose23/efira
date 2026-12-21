package com.efira.app.modem.shizuku

import com.efira.app.R
import com.efira.app.modem.BandFamily
import com.efira.app.modem.CellLock
import com.efira.app.modem.ForcingCommand
import com.efira.app.modem.Rat
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Rootless modem commands (Unisoc band words, MediaTek locks beside Android's) and radio restarts. */
class VendorWaysTest {
    private val sim = Sim(0, 5)

    // ── Modem vendor ──

    @Test
    fun theChipIsToldByWhatThePhoneSaysOfItself() {
        assertEquals("Qualcomm", ShizukuForcing.chipOf("qti qcom lito qualcomm ril 1.0 qcom", unisoc = false))
        assertEquals("MediaTek", ShizukuForcing.chipOf("mediatek mt6833 mt6833 android reference-ril mt6833", unisoc = false))
        // A Tensor Pixel with a MediaTek modem names it only in its radio software string.
        assertEquals("MediaTek", ShizukuForcing.chipOf("google tegu zuma mtk-t900-release tegu", unisoc = false))
        assertEquals("Tensor", ShizukuForcing.chipOf("google tokay zumapro samsung s.lsi vendor ril tokay", unisoc = false))
        assertEquals("Exynos", ShizukuForcing.chipOf("samsung s5e9925 universal9925 samsung ril", unisoc = false))
        assertEquals("unknown", ShizukuForcing.chipOf("acme board", unisoc = false))
    }

    @Test
    fun unisocIsToldByTheOneDetectorOnly() {
        assertEquals("Unisoc", ShizukuForcing.chipOf("unisoc ums9230_4h10 ums9230 android reference-ril", unisoc = true))
        assertEquals("Unisoc", ShizukuForcing.chipOf("acme board", unisoc = true))
        // The strings alone do not make a phone UNISOC: that is UnisocSource.likely's exact rule.
        assertEquals("unknown", ShizukuForcing.chipOf("unisoc ums9230_4h10 ums9230 android reference-ril", unisoc = false))
        assertEquals("unknown", ShizukuForcing.chipOf("spreadtrum sp9863a sprd", unisoc = false))
    }

    // ── Unisoc ──

    @Test
    fun unisocBandsAreBitsOfSixteenBitWords() {
        // Words for bands 49–64, 33–48, 17–32, 1–16, 65–80.
        assertEquals(listOf(1, 3, 20, 38, 66), UnisocBands.lteBands(listOf(0, 1 shl 5, 1 shl 3, 0b101, 1 shl 1)))
        // Older modems have no fifth word.
        assertEquals(listOf(7, 8), UnisocBands.lteBands(listOf(0, 0, 0, 0b11000000)))
        // NR: paired bands, an empty word, unpaired bands.
        assertEquals(listOf(1, 28, 41, 78), UnisocBands.nrBands(listOf(1 or (1 shl 9), 0, (1 shl 4) or (1 shl 8))))
        // A modem's LTE capability reply to AT+SPLBAND=5, same words.
        assertEquals(listOf(1, 3, 5, 8, 39, 41), UnisocBands.lteBands(listOf(0, 320, 0, 149, 0)))
    }

    @Test
    fun unisocListsTheFddBandsItHasAndOffersOnlyWhatThePhoneTold() {
        fun modem(fdd: String) = UnisocBands { command ->
            when (command) {
                "AT+SPLBAND=0" -> "+SPLBAND: 0,0,0,0\nOK"
                "AT+SPBANDCTRL=0,5" -> fdd
                else -> "ERROR"
            }
        }
        assertEquals(listOf(1, 3, 7, 20), modem("+SPBANDCTRL: 5,1,3,7,20\r\nOK").read(false).lteHas)
        assertEquals(emptyList<Int>(), modem("+SPBANDCTRL: 5\r\nOK").read(false).lteHas)
        assertNull(modem("ERROR").read(false).lteHas)
        assertNull(modem("+SPBANDCTRL: 4,1,3\r\nOK").read(false).lteHas)
        assertNull(UnisocBands { command -> if (command == "AT+SPLBAND=0") "+SPLBAND: 0,0,0,0\nOK" else throw java.io.IOException("gone") }.read(false).lteHas)

        // The modem's FDD list, the bands this phone has been on (TDD B40 here), and those now on; nothing else.
        val nameable = (1..64).toList()
        assertEquals(setOf(1, 3, 7, 20, 40), ShizukuForcing.unisocLte(emptyList(), listOf(1, 3, 7, 20), emptyList(), setOf(40), nameable))
        assertEquals(setOf(3, 38), ShizukuForcing.unisocLte(emptyList(), emptyList(), listOf(3), setOf(38, 71), nameable))
        assertEquals(emptySet<Int>(), ShizukuForcing.unisocLte(emptyList(), emptyList(), emptyList(), emptySet(), nameable))
    }

    @Test
    fun unisocReadsAndWritesAsManyWordsAsTheModemHas() {
        val sent = ArrayList<String>()
        val modem = UnisocBands { command ->
            sent += command
            when {
                command == "AT+SPLBAND=0" -> "+SPLBAND: 0,32,8,5\nOK"
                command == "AT+SPLBAND=3" -> "+SPLBAND: 1,0,256\nOK"
                command.startsWith("AT+SP5GCMDS") -> "+SP5GCMDS: get nr support_band,4,1,28,41,78\nOK"
                else -> "OK"
            }
        }
        val state = modem.read(withNr = true)
        assertEquals(listOf(1, 3, 20, 38), state.lte)
        assertEquals((1..64).toList(), state.lteNameable)
        assertEquals(listOf(1, 78), state.nr)
        assertEquals(listOf(1, 28, 41, 78), state.nrHas)
        sent.clear()
        modem.hold(lte = listOf(3, 7, 40), nr = emptyList())
        // Four LTE words, as reported, and three NR words; no NR band means all.
        assertEquals(listOf("AT+SPLBAND=0", "AT+SPLBAND=1,0,128,0,68", "AT+SPLBAND=3", "AT+SPLBAND=2,0,0,0"), sent)
        // A band its words can't name, and an NR band it doesn't list.
        assertEquals(Remark(R.string.shizuku_unisoc_unsettable, "B66"), (runCatching { modem.hold(listOf(66), null) }.exceptionOrNull() as Refusal).remark)
        assertEquals(Remark(R.string.shizuku_unisoc_unsettable, "n3"), (runCatching { modem.hold(null, listOf(3)) }.exceptionOrNull() as Refusal).remark)
    }

    @Test
    fun unisocSaysWhatTheModemAnsweredWhenItIsNoBands() {
        val refused = UnisocBands { "+CME ERROR: 3" }
        assertEquals(Remark(R.string.shizuku_at_refused, "AT+SPLBAND=0", "+CME ERROR: 3"), (runCatching { refused.read(false) }.exceptionOrNull() as Refusal).remark)
        val odd = UnisocBands { "+SPLBAND: a,b\nOK" }
        assertEquals(R.string.shizuku_unisoc_unreadable, (runCatching { odd.read(false) }.exceptionOrNull() as Refusal).remark.text)
        // A failing NR part still leaves LTE read.
        val lteOnly = UnisocBands { command -> if (command == "AT+SPLBAND=0") "+SPLBAND: 0,0,0,1\nOK" else "ERROR" }
        val state = lteOnly.read(withNr = true)
        assertEquals(listOf(1), state.lte)
        assertNull(state.nr)
        assertTrue(state.nrProblem != null)
    }

    // ── MediaTek ──

    /** A fake MediaTek modem: bands B1/3/7/20 and n1/78, with B20 disabled by the network. */
    private class Modem {
        val sent = ArrayList<String>()
        var bands = "\"0000008A\",\"00000081\",\"00080045\",\"00000001000000000000200000000000\""
        var lock = "+EMMCHLCK: 0"
        var lockRefused = false
        var keepsLock = true

        fun answer(command: String): String {
            sent += command
            return when {
                command == "AT+EPBSEH=?" -> "+EPBSEH: \"0000008A\",\"00000081\",\"00080045\",\"00000001000000000000200000000000\"\nOK"
                command == "AT+EPBSEH?" -> "+EPBSEH: $bands\nOK"
                command.startsWith("AT+EPBSEH=") -> {
                    // B20 (bit 19 of the first LTE word) is never enabled.
                    val fields = Regex("\"([0-9A-Fa-f]*)\"").findAll(command).map { it.groupValues[1] }.toMutableList()
                    fields[2] = "%08X".format(fields[2].take(8).toLong(16) and 0x80000L.inv()) + fields[2].drop(8)
                    bands = fields.joinToString(",") { "\"$it\"" }
                    "OK"
                }
                command == "AT+ERAT?" -> "+ERAT: 7,0,22,128\nOK"
                command == "AT+EMMCHLCK=?" -> "+EMMCHLCK: (0-1),(0,2,7,11),(0,1),(0-3279165),(0-1007),(0-3)\nOK"
                command == "AT+EMMCHLCK?" -> if (lockRefused) "+CME ERROR: 100" else "$lock\nOK"
                command == "AT+EMMCHLCK=0" -> "OK".also { lock = "+EMMCHLCK: 0" }
                command.startsWith("AT+EMMCHLCK=1,") -> "OK".also { if (keepsLock) lock = "+EMMCHLCK: " + command.substringAfter('=') }
                else -> "OK"
            }
        }
    }

    private class Stand(val modem: Modem, val radio: FakeRadio, val memory: FakeMemory, val way: MediatekWay)

    private fun stand(): Stand {
        val modem = Modem()
        val radio = FakeRadio()
        val memory = FakeMemory()
        val phone = Phone(qualcomm = false, mediatek = true, model = "Maker.Model")
        var now = 0L
        val restart = RadioRestart(radio, pause = { now += it }, clock = { now })
        val searches = SearchForcing(radio, memory, phone, sight = { _, _ -> emptyList() }, restartRadio = { null }, pause = { })
        return Stand(modem, radio, memory, MediatekWay({ _, command -> modem.answer(command) }, memory, "Maker.Model", searches, restart, pause = { }))
    }

    @Test
    fun bandsANetworkKeepsOffAreLearntWhenAFamilyIsOpened() {
        val stand = stand()
        // Opened: all hardware bands are sent; the modem comes back without B20.
        val notes = stand.way.bands(sim, "26201", BandFamily.LTE, null)
        assertEquals(listOf(Remark(R.string.shizuku_mtk_kept_off, listOf("B20"))), notes)
        assertEquals(setOf(20), stand.way.keptOff(sim, "26201", BandFamily.LTE))
        // On another network nothing is known about it.
        assertTrue(stand.way.keptOff(sim, "26202", BandFamily.LTE).isEmpty())
        // A lock ends the learning; a requested band that wasn't enabled is reported.
        assertEquals(listOf(Remark(R.string.shizuku_mtk_bands_off, listOf("B20"))), stand.way.bands(sim, "26201", BandFamily.LTE, setOf(3, 20)))
        assertTrue(stand.memory.keys().none { it.startsWith("mtkLearning.") })
        assertEquals(emptyList<Remark>(), stand.way.bands(sim, "26201", BandFamily.LTE, setOf(1, 3)))
    }

    @Test
    fun aCellIsLockedByTheModemAndTheRadioRestarted() = runBlocking {
        val stand = stand()
        val notes = stand.way.lockCell(sim, Rat.LTE, 1300, listOf(429, 430), 3, emptyMap())
        // The modem holds one PCI only.
        assertEquals(listOf(Remark(R.string.shizuku_mtk_one_pci, 429)), notes)
        assertTrue("AT+EMMCHLCK=1,7,0,1300,429,3" in stand.modem.sent)
        assertEquals(listOf(CellLock(1300, 429)) to emptyList<CellLock>(), stand.way.cells(0))
        assertEquals(listOf("radio off", "radio on"), stand.radio.calls)
        stand.way.releaseCells(sim, emptyMap())
        assertEquals(emptyList<CellLock>() to emptyList<CellLock>(), stand.way.cells(0))
    }

    @Test
    fun aModemThatDoesNotKeepItsLockIsLockedThroughTheRadioFromThenOn() = runBlocking {
        val stand = stand()
        stand.modem.keepsLock = false
        stand.way.lockCell(sim, Rat.LTE, 1300, emptyList(), 3, emptyMap())
        // The modem's own lock is released and the channel goes to Android's radio HAL.
        assertEquals("AT+EMMCHLCK=0", stand.modem.sent.last { it.startsWith("AT+EMMCHLCK=") })
        assertEquals(listOf(Search(Rat.LTE, listOf(3), listOf(1300))), stand.radio.requests.last())
        assertTrue(stand.way.locksThroughRadio(0))
        assertNull(stand.way.cells(0))
        // clear() retries the modem's own lock.
        stand.way.clear(sim, "26201", emptyMap())
        assertFalse(stand.way.locksThroughRadio(0))
        assertFalse(stand.memory.keys().any { it.startsWith("mtkLockIgnored") })
        // A modem without such a lock behaves the same, without remembering it.
        val other = stand()
        other.modem.lockRefused = true
        assertTrue(other.way.locksThroughRadio(0))
        assertFalse(other.memory.keys().any { it.startsWith("mtkLockIgnored") })
    }

    @Test
    fun aGsmOr3gCellIsHeldByTheModemsOwnLockAlone() = runBlocking {
        val stand = stand()
        stand.way.lockOlderCell(sim, ForcingCommand.LockCellOf(Rat.WCDMA, 10713, 100))
        assertTrue("AT+EMMCHLCK=1,2,0,10713,100" in stand.modem.sent)
        // Not an LTE or NR lock: only the modem's own state shows it.
        assertEquals(emptyList<CellLock>() to emptyList<CellLock>(), stand.way.cells(0))
        assertEquals(listOf(CellLock(10713, 100)), stand.way.modem(0).read().wcdmaCells)
        // clear() releases it like any lock.
        stand.way.clear(sim, "26201", emptyMap())
        assertEquals(emptyList<CellLock>(), stand.way.modem(0).read().wcdmaCells)
        // A modem whose cells are locked through Android's radio HAL has no such lock.
        val other = stand()
        other.modem.lockRefused = true
        assertEquals(Remark(R.string.shizuku_modem_only), (runCatching { other.way.lockOlderCell(sim, ForcingCommand.LockCellOf(Rat.GSM, 71, null)) }.exceptionOrNull() as Refusal).remark)
    }

    // ── Radio restart ──

    @Test
    fun theModemIsRestartedWhereTheRadioDoesItElseTheSimsRadio() = runBlocking {
        var now = 0L
        val radio = FakeRadio()
        val restart = RadioRestart(radio, pause = { now += it }, clock = { now })
        assertNull(restart.modem(sim))
        assertEquals(listOf("reboot"), radio.calls)
        // A radio that won't: the SIM's radio off (it takes a while) and on again.
        radio.calls.clear()
        radio.reboots = false
        radio.offAfter = 20
        assertEquals(Remark(R.string.shizuku_reboot_radio), restart.modem(sim))
        assertEquals(listOf("reboot", "radio off", "radio on"), radio.calls)
        assertEquals(true, radio.radio)
        // Where one SIM's radio can't be switched: airplane mode briefly.
        radio.calls.clear()
        radio.radio = null
        assertTrue(restart.simRadio(sim))
        assertEquals(listOf("airplane on", "airplane off"), radio.calls)
    }
}
