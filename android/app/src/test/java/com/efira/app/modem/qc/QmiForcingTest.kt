package com.efira.app.modem.qc

import com.efira.app.modem.BandFamily
import com.efira.app.modem.CellLock
import com.efira.app.modem.ForcingCommand
import com.efira.app.modem.NrMode
import com.efira.app.modem.PlmnLock
import com.efira.app.modem.Rat
import com.efira.app.modem.UsageSetting
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Forcing on a Qualcomm modem: requests byte for byte, and replies parsed into the modem's state. The replies in
 * [selection1], [selection2] and [capability] are a Snapdragon 750G's own (band lists, no identities); every
 * request's bytes were captured on that modem.
 */
class QmiForcingTest {
    /** A reply's values, behind the header of a reply to [message]. */
    private fun answer(message: Int, values: String): QmiReply {
        val body = hexToBytes(values)
        return QmiReply.parse(byteArrayOf(2, 1, 0, message.toByte(), (message shr 8).toByte(), body.size.toByte(), (body.size shr 8).toByte()) + body)
    }

    private fun value(type: Int, bytes: String) = "%02x%02x%02x".format(type, (bytes.length / 2) and 0xFF, (bytes.length / 2) shr 8) + bytes

    private val done = "02040000000000"

    /** SIM 1 (all technologies) and SIM 2 (the phone keeps the non-data SIM off NR and holds it to NSA). */
    private val selection1 = answer(
        0x0034,
        "02040000000000100100001102005c001208008001e80e00000200140200ff00150800ff3fdfffffe70100160100001804000200000019" +
            "0400000000001a08003f000000000000001c0500040c0805041d0400000000001f040001000000200400030000002202000000232000ff" +
            "3fdfffffe701004e000000000000000000000000000000000000000000004a2b0400000000002c4000d500080820010000003000000000" +
            "00000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000002d4000d500" +
            "08082001000000300000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000" +
            "00000000000000",
    )
    private val selection2 = answer(
        0x0034,
        "02040000000000100100001102001c001208008001e80e00000200140200ff00150800df000888a0010000160100001804000200000019" +
            "0400000000001a08003f000000000000001c0500040c0805041d0400000000001f040001000000200400030000002202000000232000df" +
            "000888a00100000000000000000000000000000000000000000000000000002b0400010000002c4000d500080820010000003000000000" +
            "00000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000002d4000d500" +
            "08082001000000300000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000000" +
            "00000000000000",
    )
    private val capability = answer(
        0x0045,
        "020400000000000108008001e80e00000200100800df000888a00100001108000000000000000000121c000d0001000200030004000500" +
            "0700080014001c0020002600280029001318000b000100030005000700080014001c00260029004d004e00",
    )

    private val hardware = QmiHardware.of(capability)!!

    private fun held(selection: QmiReply = selection1, lists: QmiNrLists? = null, nrLock: QmiNrLock? = null, lteCells: List<CellLock>? = emptyList()) =
        QmiHeld(QmiSelection.of(selection), hardware, lteCells, nrLock, lists)

    /** 64 bytes of band bits starting with [first]. */
    private fun nrBits(first: String) = first.padEnd(128, '0')

    private val phoneNr = nrBits("d5000808200100000030")

    @Test
    fun whatTheHardwareHas() {
        assertEquals(setOf(850, 900, 1800, 1900), hardware.gsm)
        assertEquals(setOf(1, 2, 4, 5, 6, 8), hardware.wcdma)
        assertEquals(setOf(1, 2, 3, 4, 5, 7, 8, 20, 28, 32, 38, 40, 41), hardware.lte)
        assertEquals(setOf(1, 3, 5, 7, 8, 20, 28, 38, 41, 77, 78), hardware.nr)
        // Bands past 64 are only in the list; the word and the list both count.
        val wide = QmiHardware.of(answer(0x0045, done + value(0x10, "0500000000000000") + value(0x12, "0300" + "0300" + "4200" + "4700") + value(0x13, "0100" + "0101")))!!
        assertEquals(setOf(1, 3, 66, 71), wide.lte)
        assertEquals(setOf(257), wide.nr)
        assertNull(QmiHardware.of(answer(0x0045, "02040001000300")))
    }

    @Test
    fun aModemLeftAloneHoldsNothing() {
        val free = held().forcing()!!
        assertEquals(setOf(Rat.GSM, Rat.WCDMA, Rat.LTE, Rat.NR), free.technologies)
        assertEquals(free.technologies, free.available)
        // The modem's list names bands the phone lacks (66, 71, 250…): only the phone's own count.
        assertTrue(free.bands.getValue(BandFamily.LTE).containsAll(setOf(66, 71, 250, 252, 255)))
        assertEquals(hardware.lte, free.allowed(BandFamily.LTE))
        assertEquals(hardware.nr, free.allowed(BandFamily.NR))
        assertEquals(setOf(850, 900, 1800, 1900), free.allowed(BandFamily.GSM))
        assertEquals(setOf(1, 2, 4, 5, 6, 8), free.allowed(BandFamily.WCDMA))
        assertFalse(BandFamily.entries.any(free::forced))
        // Not yet probed for separate NR lists: one NR list.
        assertEquals(listOf(BandFamily.LTE, BandFamily.NR, BandFamily.WCDMA, BandFamily.GSM), free.families)
        assertNull(free.nrSeparate)
        assertEquals(NrMode.BOTH, free.nrMode)
        assertFalse(free.any)
        assertEquals("", free.summary())
        assertEquals(emptyList<CellLock>(), free.lteCells)
        assertNull(free.nrCell)
        assertNull(free.nrCells)
        assertFalse(free.plmnForced)
        // Without the selection there is nothing to return; the reason is kept.
        assertNull(QmiHeld(null, hardware, null, null, null, "no answer").forcing())
        assertNull(QmiSelection.of(answer(0x0034, "02040001000300")))
    }

    @Test
    fun whatIsHeldIsNamed() {
        // SIM 2 as the phone holds it: no NR, and NSA, which counts as forced only when the app set it.
        val second = held(selection2)
        assertEquals(setOf(Rat.GSM, Rat.WCDMA, Rat.LTE), second.forcing()!!.technologies)
        assertTrue(second.forcing()!!.technologiesForced)
        assertEquals(NrMode.NSA, second.selection!!.nrMode)
        assertFalse(second.forcing()!!.modeForced)
        assertTrue(second.forcing(NrMode.NSA)!!.modeForced)
        assertFalse(second.forcing(NrMode.SA)!!.modeForced)
        // SA alone is never a default.
        val sa = held(answer(0x0034, done + value(0x11, "5c00") + value(0x2B, "02000000"))).forcing()!!
        assertTrue(sa.modeForced)
        assertEquals("NR SA", sa.summary().substringAfterLast(" · "))
        // Bands: LTE held to B3 and B7, GSM to 900 (either of its two bits), NR to n78 in both lists.
        val bands = held(
            answer(
                0x0034,
                done + value(0x11, "1000") + value(0x12, "0001400000000200") + value(0x15, "4400000000000000") + value(0x23, "44".padEnd(64, '0')) +
                    value(0x2C, nrBits("00000000000000000020")) + value(0x2D, nrBits("04000000000000000020")),
            ),
            lteCells = listOf(CellLock(1300, 429)),
        ).forcing()!!
        assertEquals(setOf(Rat.LTE), bands.technologies)
        assertEquals(setOf(3, 7), bands.allowed(BandFamily.LTE))
        assertEquals(setOf(900), bands.allowed(BandFamily.GSM))
        assertEquals(setOf(1, 8), bands.allowed(BandFamily.WCDMA))
        assertEquals(setOf(78), bands.allowed(BandFamily.NR))
        assertEquals("LTE · LTE B3, B7 · NR n78 · WCDMA B1, B8 · GSM 900 · cell 1300/429", bands.summary())
        // A modem without the 256-bit LTE value is read from the old one.
        assertEquals(setOf(3, 7), QmiSelection.of(answer(0x0034, done + value(0x15, "4400000000000000")))!!.lte)
    }

    @Test
    fun theNrListsApartOnceTheModemSaidSo() {
        assertTrue(held().unprobed)
        assertFalse(held(lists = QmiNrLists(true, true)).unprobed)
        // A modem without NR isn't probed.
        assertFalse(QmiHeld(QmiSelection.of(selection1), QmiHardware(0, setOf(1), emptySet()), null, null, null).unprobed)
        val apart = held(lists = QmiNrLists(true, true)).forcing()!!
        assertEquals(true, apart.nrSeparate)
        assertEquals(listOf(BandFamily.LTE, BandFamily.NR_NSA, BandFamily.NR_SA, BandFamily.WCDMA, BandFamily.GSM), apart.families)
        assertEquals(false, held(lists = QmiNrLists(true, false)).forcing()!!.nrSeparate)
        // One of the two got no reply: unknown, one list.
        assertNull(held(lists = QmiNrLists(true, null)).forcing()!!.nrSeparate)
        // Each list unchanged, on its own.
        val (sa, nsa) = QmiForcing.probe(QmiSelection.of(selection1)!!)
        assertEquals("0033:170100012f4000$phoneNr", sa!!.wire)
        assertEquals("0033:17010001304000$phoneNr", nsa!!.wire)
        val (none, alone) = QmiForcing.probe(QmiSelection.of(answer(0x0034, done + value(0x2D, phoneNr)))!!)
        assertNull(none)
        assertEquals("0033:17010001304000$phoneNr", alone!!.wire)
    }

    @Test
    fun theUsageSettingIsReadAndWritten() {
        fun usage(values: String) = QmiSelection.of(answer(0x0034, done + values))!!.usage
        // A Snapdragon 750G as it is and after the write below; the write is what it accepted.
        assertEquals(UsageSetting.VOICE, QmiSelection.of(selection1)!!.usage)
        assertEquals(UsageSetting.DATA, usage(value(0x1F, "02000000")))
        assertNull(usage(value(0x1F, "00000000")))
        assertNull(usage(value(0x11, "5c00")))
        assertEquals(listOf("0033:1701000121040002000000"), wires(ForcingCommand.Usage(UsageSetting.DATA)))
        assertEquals(listOf("0033:1701000121040001000000"), wires(ForcingCommand.Usage(UsageSetting.VOICE)))

        // Reported where the modem gives it; forced only where the app changed it, then restored to the original.
        val data = held(answer(0x0034, done + value(0x11, "5c00") + value(0x1F, "02000000")))
        assertEquals(UsageSetting.DATA, data.forcing()!!.usage)
        assertFalse(data.forcing()!!.usageForced)
        assertFalse(data.forcing()!!.copy(usageBefore = UsageSetting.DATA).usageForced)
        val forced = data.forcing()!!.copy(usageBefore = UsageSetting.VOICE)
        assertTrue(forced.usageForced)
        assertTrue(forced.any)
        assertEquals("Data-centric", forced.summary().substringAfterLast(" · "))
        assertEquals("0033:1701000121040001000000", wires(ForcingCommand.ClearAll(forced), data).last())
        assertTrue(wires(ForcingCommand.ClearAll(held().forcing()!!)).isEmpty())
        // A data-centric tablet the app set to voice goes back to data.
        val tablet = held().forcing()!!.copy(usageBefore = UsageSetting.DATA)
        assertEquals(listOf("0033:1701000121040002000000"), wires(ForcingCommand.ClearAll(tablet)))
    }

    private fun wires(command: ForcingCommand, held: QmiHeld = held(), carriers: List<DiagNrCarrier> = emptyList()) =
        QmiForcing.requests(command, held, carriers).map { it.wire }

    @Test
    fun theRequestsOfEachCommand() {
        assertEquals(listOf("0033:170100011102005000"), wires(ForcingCommand.Technologies(setOf(Rat.NR, Rat.LTE))))
        assertEquals("0033:170100011102005c00", QmiForcing.technologies(setOf(Rat.GSM, Rat.WCDMA, Rat.LTE, Rat.NR)).wire)
        assertEquals("0033:170100011102001000", QmiForcing.technologies(setOf(Rat.LTE)).wire)
        assertEquals("0033:170100011102004000", QmiForcing.technologies(setOf(Rat.NR)).wire)
        assertEquals("0033:170100011102000400", QmiForcing.technologies(setOf(Rat.GSM)).wire)
        assertEquals("0033:170100011102000800", QmiForcing.technologies(setOf(Rat.WCDMA)).wire)

        assertEquals(listOf("0033:170100011508004400000000000000"), wires(ForcingCommand.Bands(BandFamily.LTE, setOf(7, 3))))
        assertEquals("0033:17010001150800c5000808a0010000", QmiForcing.lteBands(setOf(1, 3, 7, 8, 20, 28, 38, 40, 41)).wire)
        // A band past 64: every band in the 256-bit value, the old one not sent at all.
        assertEquals("0033:17010001242000" + "0400000000000000420000".padEnd(64, '0'), QmiForcing.lteBands(setOf(3, 66, 71)).wire)
        assertEquals("0033:17010001242000" + "000000000000000000001000".padEnd(64, '0'), QmiForcing.lteBands(setOf(85)).wire)

        assertEquals(listOf("0033:170100012b4000" + nrBits("00000000000000000020")), wires(ForcingCommand.Bands(BandFamily.NR, setOf(78))))
        assertEquals(listOf("0033:170100012f4000" + nrBits("01000000000000000020")), wires(ForcingCommand.Bands(BandFamily.NR_SA, setOf(1, 78))))
        assertEquals(listOf("0033:17010001304000" + nrBits("04000000000000000020")), wires(ForcingCommand.Bands(BandFamily.NR_NSA, setOf(3, 78))))
        assertEquals("0033:170100012b4000" + nrBits("000000000000000000400000000000000000000000000000000000000000000001"), QmiForcing.nrBands(BandFamily.NR, setOf(79, 257)).wire)

        // GSM and WCDMA share a word: one family is written, the other stays as the modem has it.
        assertEquals(listOf("0033:170100011208000003c00e00000200"), wires(ForcingCommand.Bands(BandFamily.GSM, setOf(900))))
        assertEquals(listOf("0033:170100011208008003c00e00000200"), wires(ForcingCommand.Bands(BandFamily.GSM, setOf(900, 1800))))
        assertEquals(listOf("0033:170100011208008001680000000200"), wires(ForcingCommand.Bands(BandFamily.WCDMA, setOf(1, 8))))

        assertEquals(listOf("0033:170100012e040002000000"), wires(ForcingCommand.Mode(NrMode.SA)))
        assertEquals(listOf("0033:170100012e040001000000"), wires(ForcingCommand.Mode(NrMode.NSA)))
        assertEquals(listOf("0033:170100012e040000000000"), wires(ForcingCommand.Mode(NrMode.BOTH)))

        assertEquals(listOf("00d8:01070001ad011405000010010001"), wires(ForcingCommand.LockCells(1300, listOf(429))))
        assertEquals(listOf("00d8:01130003ad01140500000700140500000c001405000010010001"), wires(ForcingCommand.LockCells(1300, listOf(429, 7, 12, 429))))
        assertEquals(listOf("00d8:010700010300350c010010010001"), wires(ForcingCommand.LockCells(68661, listOf(3))))
        assertEquals(listOf("00d8:0101000010010001"), wires(ForcingCommand.ReleaseCells))
        assertEquals(QmiForcing.MAX_CELLS, QmiForcing.requests(ForcingCommand.LockCells(1300, (1..9).toList()), held()).single().values[3].toInt())

        // An empty choice sends nothing: an empty list would cut the phone off.
        assertTrue(wires(ForcingCommand.Technologies(emptySet())).isEmpty())
        assertTrue(wires(ForcingCommand.Bands(BandFamily.LTE, emptySet())).isEmpty())
        assertTrue(wires(ForcingCommand.LockCells(1300, emptyList())).isEmpty())
    }

    @Test
    fun aBandTheModemHasNotIsNotAskedFor() {
        fun refused(command: ForcingCommand, held: QmiHeld = held()) = assertThrows(IllegalArgumentException::class.java) { QmiForcing.requests(command, held) }.message
        assertEquals("LTE bands the modem does not have: 66, 71", refused(ForcingCommand.Bands(BandFamily.LTE, setOf(3, 66, 71))))
        assertEquals("NR bands the modem does not have: 79", refused(ForcingCommand.Bands(BandFamily.NR, setOf(78, 79))))
        assertEquals("WCDMA bands the modem does not have: 3", refused(ForcingCommand.Bands(BandFamily.WCDMA, setOf(1, 3))))
        assertEquals("GSM bands the modem does not have: 450", refused(ForcingCommand.Bands(BandFamily.GSM, setOf(450, 900))))
        assertEquals("the modem does not name its bands", refused(ForcingCommand.Bands(BandFamily.LTE, setOf(3)), QmiHeld(QmiSelection.of(selection1), null, null, null, null)))
    }

    @Test
    fun theWordOfGsmAndWcdma() {
        val word = 0x0002_0000_0EE8_0180L
        assertEquals(setOf(850, 900, 1800, 1900), LegacyBands.bands(BandFamily.GSM, word))
        assertEquals(setOf(1, 2, 4, 5, 6, 8), LegacyBands.bands(BandFamily.WCDMA, word))
        // Either of GSM 900's two bits is the band; both are written.
        assertEquals(setOf(900), LegacyBands.bands(BandFamily.GSM, 1L shl 9))
        assertEquals(0x300L, LegacyBands.with(BandFamily.GSM, 0, setOf(900)))
        // Other families' bits, and those the word keeps for obsolete technologies, stay.
        assertEquals(0x0002_0000_0EC0_0001L or (1L shl 19), LegacyBands.with(BandFamily.GSM, word or 1, setOf(850)))
        assertEquals(0x0028_0180L or (1L shl 22) or (1L shl 61), LegacyBands.with(BandFamily.WCDMA, word, setOf(1, 11)))
        assertEquals(setOf(9, 11, 19), LegacyBands.bands(BandFamily.WCDMA, (1L shl 50) or (1L shl 60) or (1L shl 61)))
        assertNull(LegacyBands.with(BandFamily.WCDMA, word, setOf(12)))
        assertNull(LegacyBands.with(BandFamily.GSM, word, setOf(450)))
    }

    @Test
    fun everyBandBack() {
        val all = listOf(
            "0033:170100011208008001e80e00000200", "0033:17010001150800df000888a0010000",
            "0033:170100012b4000$phoneNr", "0033:170100012f4000$phoneNr", "0033:17010001304000$phoneNr",
        )
        assertEquals(all, QmiForcing.allBands(hardware, null).map { it.wire })
        assertEquals(all, QmiForcing.allBands(hardware, QmiNrLists(true, null)).map { it.wire })
        // A modem that refused a single list isn't sent it: the one list for both covers it.
        assertEquals(all.take(3), QmiForcing.allBands(hardware, QmiNrLists(false, false)).map { it.wire })
        assertEquals(all.take(3) + all[4], QmiForcing.allBands(hardware, QmiNrLists(false, true)).map { it.wire })
        // Bands past 64 in the hardware: the 256-bit LTE value. No NR: nothing for NR.
        val wide = QmiHardware(-1, (1..64).toSet() + setOf(66, 71, 85), emptySet())
        assertEquals(
            listOf("0033:17010001120800ffffffffffffffff", "0033:17010001242000" + "ffffffffffffffff42001000".padEnd(64, '0')),
            QmiForcing.allBands(wide, null).map { it.wire },
        )
        assertThrows(IllegalArgumentException::class.java) { QmiForcing.allBands(QmiHardware(0, emptySet(), emptySet()), null) }
    }

    @Test
    fun noTdScdmaIsReadOrWritten() {
        // A capability reply with TD-SCDMA bands (0x11): nothing of them is read, and opening all bands asks for none.
        val withTds = QmiHardware.of(answer(0x0045, done + value(0x01, "8001e80e00000200") + value(0x10, "0500000000000000") + value(0x11, "2100000000000000")))!!
        assertEquals(setOf(BandFamily.GSM, BandFamily.WCDMA, BandFamily.LTE), BandFamily.entries.filterTo(HashSet()) { withTds.bands(it).isNotEmpty() })
        val all = QmiForcing.allBands(withTds, null).map { it.wire }
        assertEquals(2, all.size)
        assertTrue(all.none { it.startsWith("0033:170100011d") })
        // A technology write carries no TD-SCDMA bit (0x20).
        assertEquals("0033:170100011102001000", QmiForcing.technologies(setOf(Rat.LTE)).wire)
    }

    @Test
    fun cdmaBandClassesAreTheServicesBits() {
        // Bit 15 is BC11, 18 GSM 750 (no CDMA band), 29 BC14, 31 BC15.
        assertEquals(setOf(11, 14, 15), LegacyBands.bands(BandFamily.CDMA, (1L shl 15) or (1L shl 18) or (1L shl 29) or (1L shl 31)))
        assertEquals(setOf(2, 8, 9, 12, 16, 17, 18, 19), LegacyBands.bands(BandFamily.CDMA, (1L shl 3) or (0xFL shl 56) or (1L shl 12) or (1L shl 13) or (1L shl 28)))
        // BC0, GSM 900 (two bits each) and WCDMA B1: BC15 replaces BC0, the GSM and WCDMA bits stay.
        val word = 0x3L or 0x300L or (1L shl 22)
        assertEquals(0x300L or (1L shl 22) or (1L shl 31), LegacyBands.with(BandFamily.CDMA, word, setOf(15)))
    }

    @Test
    fun cdmaChoicesOnlyWhereTheModemHasThem() {
        fun forcing(technologies: String, legacy: Long, nr: Set<Int> = emptySet()): com.efira.app.modem.Forcing {
            val word = (0 until 8).joinToString("") { "%02x".format((legacy ushr (8 * it)) and 0xFF) }
            val selection = answer(0x0034, done + value(0x11, technologies) + value(0x12, word) + value(0x15, "0500000000000000"))
            return QmiHeld(QmiSelection.of(selection), QmiHardware(legacy, setOf(1, 3), nr), emptyList(), null, null).forcing()!!
        }
        val gsmWcdma = 0x300L or (1L shl 22)
        // CDMA bands listed, CDMA not among the technologies: neither the chips nor the band row.
        val off = forcing("1c00", gsmWcdma or 0x3L)
        assertEquals(setOf(Rat.GSM, Rat.WCDMA, Rat.LTE), off.available)
        assertFalse(BandFamily.CDMA in off.families)
        // CDMA among them: both chips and the row.
        val on = forcing("1f00", gsmWcdma or 0x3L)
        assertEquals(setOf(Rat.CDMA, Rat.EVDO, Rat.GSM, Rat.WCDMA, Rat.LTE), on.available)
        assertTrue(BandFamily.CDMA in on.families)
        assertEquals(on.technologies, on.shownTechnologies)
        // CDMA bits in the preference of a modem without CDMA bands: not listed, as no chip offers them.
        val none = forcing("1f00", gsmWcdma)
        assertEquals(setOf(Rat.CDMA, Rat.EVDO, Rat.GSM, Rat.WCDMA, Rat.LTE), none.technologies)
        assertEquals(setOf(Rat.GSM, Rat.WCDMA, Rat.LTE), none.shownTechnologies)
        assertFalse(BandFamily.CDMA in none.families)
        // The same preference on a modem with NR bands holds NR off: the summary names the rest, not CDMA or 1xEV.
        val nrOff = forcing("1f00", gsmWcdma, nr = setOf(78))
        assertTrue(nrOff.technologiesForced)
        assertEquals("GSM, UMTS, LTE", nrOff.summary().substringBefore(" · "))
    }

    @Test
    fun requestsAreNamed() {
        fun name(request: QmiRequest) = QmiForcing.name(request)
        assertEquals("Network type", name(QmiForcing.technologies(setOf(Rat.LTE, Rat.NR))))
        assertEquals("GSM/WCDMA bands", name(QmiForcing.legacyBands(hardware.legacy)))
        assertEquals("LTE bands", name(QmiForcing.lteBands(setOf(3, 7))))
        assertEquals("LTE bands", name(QmiForcing.lteBands(setOf(3, 66))))
        assertEquals("NR bands", name(QmiForcing.nrBands(BandFamily.NR, setOf(78))))
        assertEquals("NR SA bands", name(QmiForcing.nrBands(BandFamily.NR_SA, setOf(78))))
        assertEquals("NR NSA bands", name(QmiForcing.nrBands(BandFamily.NR_NSA, setOf(78))))
        assertEquals("NR mode", name(QmiForcing.mode(NrMode.SA)))
        assertEquals("PLMN lock", name(QmiForcing.network(null)))
        assertEquals("PLMN lock", name(QmiForcing.network(ForcingCommand.LockPlmn(310, 30, 3))))
        assertEquals("Usage setting", name(QmiForcing.usage(UsageSetting.DATA)))
        // A value this list does not know, or none past the duration.
        assertEquals("Selection preference", name(qmiRequest(0x0033) { value(0x17) { u8(1) }; value(0x99) { u8(0) } }))
        assertEquals("Selection preference", name(qmiRequest(0x0033) { value(0x17) { u8(1) } }))
        assertEquals("LTE cell lock", name(QmiForcing.lteLock(0, emptyList())))
        assertEquals("NR cell lock", name(QmiForcing.NR_RELEASE))
        assertEquals("NAS 0x00DE", name(QmiForcing.barNr(262, 1, false, 30_000)))
    }

    @Test
    fun whatIsRefusedForGood() {
        fun refusal(error: Int) = QmiPipe.Answer(hexToBytes("020100330007000204000100" + "%02x00".format(error)), null, null)
        for (error in listOf(1, 17, 25, 48, 58, 71, 94)) assertTrue("$error", QmiForcing.refusedForGood(refusal(error)))
        // Busy, no effect, the radio on: not for good.
        for (error in listOf(3, QMI_NO_EFFECT, QMI_INCOMPATIBLE_STATE)) assertFalse("$error", QmiForcing.refusedForGood(refusal(error)))
        assertFalse(QmiForcing.refusedForGood(QmiPipe.Answer(hexToBytes("0201003300070002040000000000"), null, null)))
        assertFalse(QmiForcing.refusedForGood(QmiPipe.Answer(null, null, "timeout")))
        // Only a lasting answer about the NR lists is saved, and that stays the modem's "no such list" (17) alone.
        assertTrue(QmiForcing.lasting(refusal(17)))
        assertFalse(QmiForcing.lasting(refusal(58)))
    }

    @Test
    fun clearingWritesOnlyWhatIsHeld() {
        val free = held().forcing()!!
        assertTrue(wires(ForcingCommand.ClearAll(free)).isEmpty())
        // GSM that Android keeps off (its allow-2G setting) is neither cleared nor restored with the rest.
        val noTwoG = free.copy(technologies = setOf(Rat.WCDMA, Rat.LTE, Rat.NR), androidOff = setOf(Rat.GSM))
        assertTrue(wires(ForcingCommand.ClearAll(noTwoG)).isEmpty())
        assertEquals(listOf(QmiForcing.technologies(setOf(Rat.WCDMA, Rat.LTE, Rat.NR)).wire), wires(ForcingCommand.ClearAll(noTwoG.copy(technologies = setOf(Rat.LTE)))))
        val narrowed = held(answer(0x0034, done + value(0x11, "5c00") + value(0x12, "8001e80e00000200") + value(0x23, "40".padEnd(64, '0')) + value(0x2C, phoneNr) + value(0x2D, phoneNr)))
        assertEquals(QmiForcing.allBands(hardware, null).map { it.wire }, wires(ForcingCommand.ClearAll(narrowed.forcing()!!), narrowed))
        // Everything at once, in send order: technologies, bands, NR mode, locks, network.
        val all = QmiHeld(
            QmiSelection.of(
                answer(
                    0x0034,
                    done + value(0x11, "1000") + value(0x12, "8001e80e00000200") + value(0x23, "04".padEnd(64, '0')) + value(0x2B, "02000000") +
                        value(0x2C, phoneNr) + value(0x2D, phoneNr) + value(0x16, "01") + value(0x1B, "0601010000"),
                ),
            ),
            hardware, listOf(CellLock(100, 1)), QmiNrLock(listOf(CellLock(636672, -1)), null, false), QmiNrLists(false, false),
        )
        assertEquals(
            listOf("0033:170100011102005c00") + QmiForcing.allBands(hardware, QmiNrLists(false, false)).map { it.wire } +
                listOf("0033:170100012e040000000000", "00d8:0101000010010001", "010e:01040002000000", "0033:170100011605000000000000"),
            wires(ForcingCommand.ClearAll(all.forcing()!!), all),
        )
    }

    /** The modem's NR carriers: SSB ARFCN, the carrier's own, band and spacing. */
    private val nrCarriers = DiagStats.parse(
        JSONObject(
            """{"ms":1000,"carriers":[],"nr":[
            {"cc":0,"pcell":true,"pci":85,"arfcn":431090,"dl_arfcn":432000,"band":1,"bw":10,"scs":30},
            {"cc":1,"pcell":false,"pci":85,"arfcn":648672,"dl_arfcn":650000,"band":77,"bw":60,"scs":30},
            {"cc":2,"pcell":false,"pci":7,"arfcn":176210,"band":5,"bw":10,"scs":30},
            {"cc":3,"pcell":false,"pci":9,"arfcn":636672,"band":41,"bw":100}]}""",
        ),
    ).nr

    private fun nrLock(arfcn: Int, pci: Int?, bands: Set<Int> = emptySet()) =
        QmiForcing.requests(ForcingCommand.LockNrCell(arfcn, pci), QmiHeld(null, QmiHardware(0, emptySet(), bands), null, null, null), nrCarriers).single()

    @Test
    fun anNrLockNamesTheBandAndTheSsbsSpacing() {
        assertEquals("010e:01040000000000104a00d5010100000060b40900" + nrBits("00000000000000000020"), QmiForcing.nrCellLock(636000, 469, 30, 78).wire)
        assertEquals("010e:01040001000000110900019893060000000000", QmiForcing.nrChannelLock(431000, 15).wire)
        assertEquals("010e:01040002000000", QmiForcing.NR_RELEASE.wire)
        assertThrows(IllegalArgumentException::class.java) { QmiForcing.nrChannelLock(431000, 20) }
        // The band is the carrier's, not the channel's most common one (n78); n1's SSB is 15 kHz whatever the SCS.
        assertEquals(QmiForcing.nrCellLock(648672, 85, 30, 77), nrLock(648672, 85, setOf(77, 78)))
        assertEquals(QmiForcing.nrCellLock(431090, 85, 15, 1), nrLock(431090, 85))
        // n5's may be either: the carrier's. A cell named by its carrier's own channel is locked by its SSB.
        assertEquals(QmiForcing.nrCellLock(176210, 7, 30, 5), nrLock(176210, 7))
        assertEquals(QmiForcing.nrChannelLock(431090, 15), nrLock(432000, null))
        // A band not holding the channel is a misread; a channel the phone isn't on is resolved by the phone's bands.
        assertEquals(QmiForcing.nrCellLock(636672, 9, 30, 78), nrLock(636672, 9))
        assertEquals(QmiForcing.nrCellLock(529950, 1, 15, 7), nrLock(529950, 1, setOf(1, 7)))
        assertEquals(QmiForcing.nrCellLock(529950, 1, 30, 41), nrLock(529950, 1, setOf(1, 41)))
        // With no band known a cell lock can't be written; a channel lock needs none.
        assertThrows(IllegalArgumentException::class.java) { nrLock(100, 1) }
        assertEquals(QmiForcing.nrChannelLock(100, 15), nrLock(100, null))
        assertTrue(QmiForcing.changesNrLock(QmiForcing.NR_RELEASE))
        assertFalse(QmiForcing.changesNrLock(QmiForcing.lteLock(0, emptyList())))
        assertFalse(QmiForcing.changesNrLock(QmiNrLock.REQUEST))
    }

    /**
     * A mmWave cell: n261's SSB uses 240 kHz on Verizon (per its measurement object), which the band can't
     * tell since every FR2 band allows 120 and 240, and 28 GHz is in n257 too. RRC's data for the frequency gives both;
     * without it, 120 kHz and the phone's bands.
     */
    @Test
    fun anFr2LockTakesWhatRrcToldOfTheFrequency() {
        val hardware = QmiHeld(null, QmiHardware(0, emptySet(), setOf(257, 258, 260, 261)), null, null, null)
        val told = mapOf(2_074_267L to com.efira.app.modem.SsbCarrier(240, 261))
        assertEquals(QmiForcing.nrCellLock(2_074_267, 955, 240, 261), QmiForcing.requests(ForcingCommand.LockNrCell(2_074_267, 955), hardware, emptyList(), told).single())
        assertEquals(QmiForcing.nrChannelLock(2_074_267, 240), QmiForcing.requests(ForcingCommand.LockNrCell(2_074_267, null), hardware, emptyList(), told).single())
        assertEquals(QmiForcing.nrCellLock(2_074_267, 955, 120, 257), QmiForcing.requests(ForcingCommand.LockNrCell(2_074_267, 955), hardware).single())
        // A band from RRC that doesn't hold the channel is ignored.
        val wrong = mapOf(2_074_267L to com.efira.app.modem.SsbCarrier(null, 260))
        assertEquals(QmiForcing.nrCellLock(2_074_267, 955, 120, 257), QmiForcing.requests(ForcingCommand.LockNrCell(2_074_267, 955), hardware, emptyList(), wrong).single())
    }

    @Test
    fun anNrLockIsReadAndLetGo() {
        fun lock(values: String) = QmiNrLock.of(answer(0x010F, done + values))!!
        // A modem that doesn't answer the lock query offers no lock.
        assertNull(QmiNrLock.of(answer(0x010F, "02040001000300")))
        assertNull(held().forcing()!!.nrCells)
        val free = lock(value(0x10, "02000000"))
        assertTrue(free.none)
        assertEquals(emptyList<CellLock>(), held(nrLock = free).forcing()!!.nrCells)
        assertFalse(held(nrLock = free).forcing()!!.any)
        // Most firmware refuses to release a lock it doesn't have: sent only when there is one.
        assertTrue(wires(ForcingCommand.ReleaseNrCell, held(nrLock = free)).isEmpty())
        assertThrows(IllegalArgumentException::class.java) { QmiForcing.requests(ForcingCommand.ReleaseNrCell, held()) }

        val cell = lock(value(0x10, "00000000") + value(0x11, "5500" + "00000000" + "f2930600" + nrBits("01")))
        assertEquals(listOf(CellLock(431090, 85)), cell.cells)
        val shown = held(nrLock = cell).forcing()!!
        assertEquals(listOf(CellLock(431090, 85)), shown.nrCells)
        assertNull(shown.nrCell)
        assertFalse(shown.nrLockSa)
        assertEquals("NR cell 431090/85", shown.summary())
        assertEquals(listOf("010e:01040002000000"), wires(ForcingCommand.ReleaseNrCell, held(nrLock = cell)))
        assertEquals(listOf("010e:01040002000000"), wires(ForcingCommand.ClearAll(shown), held(nrLock = cell)))

        val channels = lock(value(0x10, "01000000") + value(0x12, "02" + "00b70900" + "01000000" + "98930600" + "00000000"))
        assertEquals(listOf(CellLock(636672, -1), CellLock(431000, -1)), channels.cells)
        assertEquals("NR cell 636672, 431000", held(nrLock = channels).forcing()!!.summary())

        // A kind the app doesn't set is named, and released with the rest.
        val several = lock(value(0x10, "03000000") + value(0x13, "00"))
        assertEquals("several cells", held(nrLock = several).forcing()!!.nrCell)
        assertEquals(emptyList<CellLock>(), held(nrLock = several).forcing()!!.nrCells)
        assertEquals(listOf("010e:01040002000000"), wires(ForcingCommand.ClearAll(held(nrLock = several).forcing()!!), held(nrLock = several)))
        assertEquals("gNodeBs", lock(value(0x10, "04000000")).other)
        // A kind reported without its contents, or no kind: no lock to show, none known to be absent.
        assertEquals(emptyList<CellLock>(), lock(value(0x10, "00000000")).cells)
        assertFalse(lock("").none)
    }

    @Test
    fun lteCellsAsTheModemListsThem() {
        assertEquals(emptyList<CellLock>(), QmiForcing.lteCells(answer(0x00D7, done + value(0x10, "00"))))
        assertEquals(emptyList<CellLock>(), QmiForcing.lteCells(answer(0x00D7, done)))
        assertEquals(listOf(CellLock(1300, 429), CellLock(1300, 7)), QmiForcing.lteCells(answer(0x00D7, done + value(0x10, "02" + "ad01" + "1405" + "0700" + "1405"))))
        assertNull(QmiForcing.lteCells(answer(0x00D7, "02040001000300")))
    }

    @Test
    fun theNetworkIsReadAndWritten() {
        fun network(values: String) = QmiSelection.of(answer(0x0034, done + values))!!.network
        // Automatic: nothing forced; likewise a modem that reports nothing.
        assertFalse(network(value(0x16, "00")).manual)
        assertFalse(network("").manual)
        assertFalse(QmiSelection.of(selection1)!!.network.manual)
        // Manual on 262 01, 2-digit MNC; 310 030 by the reply's own flag, 310 260 by its size.
        assertEquals(PlmnLock(true, 262, 1, 2), network(value(0x16, "01") + value(0x1B, "0601010000")))
        assertEquals("310 030", network(value(0x16, "01") + value(0x1B, "36011e0001")).toString())
        assertEquals("310 260", network(value(0x16, "01") + value(0x1B, "3601040100")).toString())
        // Only the network held, no selection mode reported: held.
        assertTrue(network(value(0x1B, "0601010000")).manual)
        // Manual with no network is a modem that lost it (radio restart): none held. Automatic is automatic.
        assertFalse(network(value(0x16, "01")).manual)
        assertFalse(network(value(0x16, "00") + value(0x1B, "0601010000")).manual)

        assertEquals(listOf("0033:170100011605000106010100"), wires(ForcingCommand.LockPlmn(262, 1)))
        assertEquals(listOf("0033:170100011605000136010401"), wires(ForcingCommand.LockPlmn(310, 260)))
        // Three digits with a leading zero: distinguished from 310 30 by its own TLV.
        assertEquals(listOf("0033:17010001160500013601" + "1e00" + "1a010001"), wires(ForcingCommand.LockPlmn(310, 30, 3)))
        assertEquals(listOf("0033:170100011605000000000000"), wires(ForcingCommand.ReleasePlmn))
    }

    @Test
    fun attachingAndTheNrBar() {
        assertEquals("0045:01010000", QmiForcing.bind(1).wire)
        assertEquals("0045:01010001", QmiForcing.bind(2).wire)
        assertEquals("0023:10010001", QmiForcing.attach(true).wire)
        assertEquals("0023:10010002", QmiForcing.attach(false).wire)
        assertEquals("00de:100400307500000105000601010000", QmiForcing.barNr(262, 1, false, 30_000).wire)
        assertEquals("00de:10040030750000010500360104" + "0101", QmiForcing.barNr(310, 260, false, 30_000).wire)
        assertEquals("005d", QmiForcing.LTE_DETACH.wire)
        assertEquals("00e0", QmiForcing.LIFT_BARS.wire)
    }

    @Test
    fun whyARequestDidNotGoThrough() {
        fun answered(hex: String?, failure: String? = null) = QmiPipe.Answer(hex?.let(::hexToBytes), null, failure)
        val taken = answered("0201003300070002040000000000")
        assertNull(QmiForcing.failure(taken))
        assertFalse(QmiForcing.refused(taken))
        val refused = answered("0201003300070002040001001100")
        assertEquals("the modem refused (QMI error 17)", QmiForcing.failure(refused))
        assertTrue(QmiForcing.refused(refused))
        assertFalse(QmiForcing.noEffect(refused))
        // "No effect" is the modem's code 26: already so.
        assertTrue(QmiForcing.noEffect(answered("0201003300070002040001001a00")))
        val silent = answered(null, "timeout")
        assertEquals("no answer from the modem (timeout)", QmiForcing.failure(silent))
        assertFalse(QmiForcing.refused(silent))
        assertFalse(QmiForcing.noEffect(silent))
    }

    // ── Changes heard in a recorded exchange ──

    /** One message as the log keeps it: control byte, transaction, message, values. */
    private fun message(control: Int, transaction: Int, message: Int, values: String): ByteArray {
        val body = hexToBytes(values)
        return byteArrayOf(control.toByte(), transaction.toByte(), 0, message.toByte(), (message shr 8).toByte(), body.size.toByte(), (body.size shr 8).toByte()) + body
    }

    /** A selection answer's values: the LTE bands and both NR lists of [reply], in the order the modem sends them. */
    private fun values(reply: QmiReply) = reply.values.entries.joinToString("") { (type, bytes) -> value(type, bytes.toHex()) }

    private fun QmiChanges.asks(values: String, answer: String = done): List<String> {
        assertEquals(emptyList<String>(), heard(QmiService.NAS, message(0, 9, 0x0033, value(0x17, "01") + values)))
        return heard(QmiService.NAS, message(2, 9, 0x0033, answer))
    }

    @Test
    fun aRecordedChangeIsTheCommandThatMadeIt() {
        val changes = QmiChanges()
        changes.heard(QmiService.DMS, message(2, 1, 0x0045, values(capability)))
        changes.heard(QmiService.NAS, message(2, 2, 0x0034, values(selection1)))
        // Requests a recorder sent, byte for byte.
        assertEquals(listOf("LTE bands 20"), changes.asks(value(0x15, "0000080000000000")))
        assertEquals(listOf("LTE bands 1, 20"), changes.asks(value(0x15, "0100080000000000")))
        assertEquals(listOf("Network type NR"), changes.asks(value(0x11, "4000")))
        assertEquals(listOf("Network type LTE + NR"), changes.asks(value(0x11, "5000")))
        assertEquals(listOf("GSM bands none", "WCDMA bands all"), changes.asks(value(0x12, "0000c00e00000210")))
        assertEquals(listOf("GSM bands none", "WCDMA bands 8, 19"), changes.asks(value(0x12, "0000000000000210")))
        assertEquals(listOf("NR SA"), changes.asks(value(0x2E, "02000000")))
        assertNull(changes.sim)
        changes.heard(QmiService.NAS, message(0, 3, 0x0045, value(0x01, "01")))
        assertEquals(1, changes.sim)
    }

    @Test
    fun aRecordedChangeSaysOnlyWhatChanged() {
        val changes = QmiChanges()
        changes.heard(QmiService.DMS, message(2, 1, 0x0045, values(capability)))
        changes.heard(QmiService.NAS, message(2, 2, 0x0034, values(selection1)))
        val lte = value(0x24, selection1.value(0x23)!!.toHex())
        val nr = value(0x2B, "93000809a0810000021400" + "00".repeat(53))
        assertEquals(emptyList<String>(), changes.asks(lte))
        assertEquals(listOf("NR bands 1, 2, 5, 8, 20, 25, 28, 38, 40, 41, 48, 66, 75, 77"), changes.asks(lte + nr))
        // Every band the modem has, whatever else is named with them.
        changes.heard(QmiService.NAS, message(2, 2, 0x0034, values(selection2)))
        assertEquals(listOf("LTE bands all"), changes.asks(lte))
        assertEquals(listOf("LTE bands 7 — the modem refused (QMI error 57)"), changes.asks(value(0x15, "4000000000000000"), "02040001003900"))
        // An answer to a request not heard, a message cut short, another service's.
        assertEquals(emptyList<String>(), changes.heard(QmiService.NAS, message(2, 77, 0x0033, done)))
        assertEquals(emptyList<String>(), changes.heard(QmiService.NAS, byteArrayOf(0, 1)))
        assertEquals(emptyList<String>(), changes.heard(QmiService.DMS, message(2, 9, 0x0033, done)))
    }
}
