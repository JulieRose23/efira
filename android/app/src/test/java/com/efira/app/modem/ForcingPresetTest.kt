package com.efira.app.modem

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Forcing templates: their contents, and the commands that bring a modem to them. */
class ForcingPresetTest {
    private val saN78 = ForcingPreset("a", "", setOf(Rat.NR), NrMode.SA, mapOf(BandFamily.NR to setOf(78)))
    private val nsa = ForcingPreset("b", "", setOf(Rat.LTE, Rat.NR), NrMode.NSA, emptyMap())
    private val lte = ForcingPreset("c", "", setOf(Rat.LTE), null, emptyMap())

    /** Qualcomm: one NR band list, NR mode as set. */
    private val qualcomm = Forcing(
        technologies = setOf(Rat.GSM, Rat.WCDMA, Rat.LTE, Rat.NR),
        bands = mapOf(BandFamily.LTE to setOf(1, 3, 7, 20), BandFamily.NR to setOf(1, 3, 78), BandFamily.NR_SA to setOf(1, 3, 78), BandFamily.NR_NSA to setOf(1, 3, 78), BandFamily.WCDMA to setOf(1, 8), BandFamily.GSM to setOf(900, 1800)),
        nrMode = NrMode.BOTH,
        hardware = mapOf(BandFamily.LTE to setOf(1, 3, 7, 20), BandFamily.NR to setOf(1, 3, 78), BandFamily.NR_SA to setOf(1, 3, 78), BandFamily.NR_NSA to setOf(1, 3, 78), BandFamily.WCDMA to setOf(1, 8), BandFamily.GSM to setOf(900, 1800)),
        lteCells = emptyList(),
        nrCell = null,
    )

    /** Shannon: separate NR SA and NSA lists; a technology is turned off by emptying its list, NR by its mode. */
    private val shannon = qualcomm.copy(nrSeparate = true, nrModeForced = false)

    /** LTE only on B1, locked to 262 23: a network that rejects the SIM, observed in limited service. */
    private val oneAndOne = ForcingPreset("e", "", setOf(Rat.LTE), null, mapOf(BandFamily.LTE to setOf(1)), PlmnLock(true, 262, 23))

    /** A Qualcomm modem on automatic network selection (the network lock can be set). */
    private val automatic = qualcomm.copy(plmn = PlmnLock(false, 0, 0))

    @Test
    fun theNetworkIsLockedLast() {
        val modem = Modem(automatic)
        assertNull(modem.hold(oneAndOne).error)
        assertEquals(
            listOf(ForcingCommand.Bands(BandFamily.LTE, setOf(1)), ForcingCommand.Technologies(setOf(Rat.LTE)), ForcingCommand.LockPlmn(262, 23, 2)),
            modem.sent,
        )
        assertTrue(oneAndOne.heldBy(modem.state))
        assertEquals("LTE only · B1 · PLMN 262 23", oneAndOne.summary())
        // Already applied: nothing to send. Locked to another network: only the lock is resent.
        assertNull(oneAndOne.next(modem.state))
        assertEquals(ForcingCommand.LockPlmn(262, 23, 2), oneAndOne.next(modem.state.copy(plmn = PlmnLock(true, 262, 3))))
    }

    @Test
    fun aTemplateWithoutANetworkLeavesTheLock() {
        val modem = Modem(automatic.copy(plmn = PlmnLock(true, 262, 23)))
        assertNull(modem.hold(lte).error)
        assertTrue(modem.sent.none { it is ForcingCommand.LockPlmn || it == ForcingCommand.ReleasePlmn })
        assertEquals(PlmnLock(true, 262, 23), modem.state.plmn)
        assertTrue(lte.heldBy(modem.state))
        // A new template made from the current state keeps the lock.
        assertEquals(PlmnLock(true, 262, 23), ForcingPreset.of(modem.state).plmn)
    }

    @Test
    fun noNetworkLockWhereTheModemTakesNone() {
        // A modem access path that can't lock a network (MediaTek): the template can't be applied.
        assertEquals("PLMN 262 23", oneAndOne.missing(qualcomm))
        assertEquals(null, oneAndOne.missing(automatic))
    }

    @Test
    fun theNetworkIsKeptWithTheTemplate() {
        val threeDigits = oneAndOne.copy(plmn = PlmnLock(true, 310, 30, 3))
        assertEquals(threeDigits, ForcingPreset.fromJson(JSONObject(threeDigits.toJson().toString())))
        assertEquals("310 030", threeDigits.plmn.toString())
        assertEquals(PlmnLock(true, 310, 30, 3), PlmnLock.parse("310 030"))
        assertNull(PlmnLock.parse("2622"))
    }

    /** Qualcomm with the SIM voice-centric, the phone's default. */
    private val voice = qualcomm.copy(usage = UsageSetting.VOICE)

    /** NR SA only on n78, data-centric: a voice-centric phone without VoNR would not stay on SA. */
    private val saN78Data = saN78.copy(usage = UsageSetting.DATA)

    @Test
    fun theUsageSettingGoesBeforeTheNetworkType() {
        val modem = Modem(voice)
        assertNull(modem.hold(saN78Data).error)
        assertEquals(
            listOf(ForcingCommand.Bands(BandFamily.NR, setOf(78)), ForcingCommand.Mode(NrMode.SA), ForcingCommand.Usage(UsageSetting.DATA), ForcingCommand.Technologies(setOf(Rat.NR))),
            modem.sent,
        )
        assertTrue(saN78Data.heldBy(modem.state))
        assertTrue(modem.state.usageForced)
        assertEquals("NR SA only · n78 · Data-centric", saN78Data.summary())
        // SA on n78 but voice-centric again (changed by another app): only the usage setting is resent.
        assertEquals(ForcingCommand.Usage(UsageSetting.DATA), saN78Data.next(modem.state.copy(usage = UsageSetting.VOICE)))
        // A template without a usage setting leaves it alone and still counts as applied.
        assertTrue(saN78.heldBy(modem.state))
        // A new template made from the current state keeps the usage setting the app made.
        assertEquals(UsageSetting.DATA, ForcingPreset.of(modem.state).usage)
    }

    @Test
    fun aTemplateWithoutAUsageSettingLeavesIt() {
        val modem = Modem(voice.copy(usage = UsageSetting.DATA, usageBefore = UsageSetting.VOICE))
        assertNull(modem.hold(lte).error)
        assertTrue(modem.sent.none { it is ForcingCommand.Usage })
        assertEquals(UsageSetting.DATA, modem.state.usage)
    }

    @Test
    fun usageAsTheModemTakesIt() {
        // No usage setting available (MediaTek; Android without it): the template can't be applied.
        assertEquals("Data-centric", saN78Data.missing(qualcomm))
        assertNull(saN78Data.missing(voice))
        // A tablet that is data-centric by default satisfies a data-centric template. The app didn't set it, so a new
        // template omits it unless exact.
        val tablet = qualcomm.copy(usage = UsageSetting.DATA)
        assertNull(saN78Data.copy(technologies = null, nrMode = null, bands = emptyMap()).next(tablet))
        assertNull(ForcingPreset.of(tablet).usage)
        assertEquals(UsageSetting.DATA, ForcingPreset.of(tablet, exact = true).usage)
    }

    @Test
    fun aFailedTemplatePutsTheUsageSettingBack() {
        // Previously locked to LTE B3, voice-centric; the network type is rejected after the switch to data-centric.
        val start = voice.copy(bands = voice.bands + (BandFamily.LTE to setOf(3)))
        val modem = Modem(start, rejects = setOf(ForcingCommand.Technologies::class.java))
        val result = modem.hold(lte.copy(usage = UsageSetting.DATA))
        assertEquals("rejected", result.error)
        assertTrue(result.undone)
        assertTrue(ForcingCommand.Usage(UsageSetting.DATA) in modem.sent)
        assertEquals(ForcingCommand.Usage(UsageSetting.VOICE), modem.sent.last())
        assertEquals(UsageSetting.VOICE, modem.state.usage)
        assertEquals(setOf(3), modem.state.bands[BandFamily.LTE])
        // Nothing was forced before: ClearAll restores the phone's own setting.
        val free = Modem(voice, rejects = setOf(ForcingCommand.Technologies::class.java))
        assertTrue(free.hold(lte.copy(usage = UsageSetting.DATA)).undone)
        assertTrue(free.sent.last() is ForcingCommand.ClearAll)
        assertEquals(UsageSetting.VOICE, free.state.usage)
    }

    @Test
    fun theUsageSettingIsKeptWithTheTemplate() {
        assertEquals(saN78Data, ForcingPreset.fromJson(JSONObject(saN78Data.toJson().toString())))
        val voiceLte = lte.copy(usage = UsageSetting.VOICE)
        assertEquals(voiceLte, ForcingPreset.fromJson(JSONObject(voiceLte.toJson().toString())))
        // Saved before usage settings existed: none.
        assertNull(ForcingPreset.fromJson(JSONObject(lte.toJson().toString()))!!.usage)
    }

    /** [oneAndOne] on one cell of its B1 channel. */
    private val oneAndOneCell = oneAndOne.copy(cells = listOf(CellLock(350, 207)))

    @Test
    fun theCellIsLockedBeforeTheNetwork() {
        val modem = Modem(automatic)
        assertNull(modem.hold(oneAndOneCell).error)
        assertEquals(
            listOf(ForcingCommand.Bands(BandFamily.LTE, setOf(1)), ForcingCommand.Technologies(setOf(Rat.LTE)), ForcingCommand.LockCells(350, listOf(207)), ForcingCommand.LockPlmn(262, 23, 2)),
            modem.sent,
        )
        assertTrue(oneAndOneCell.heldBy(modem.state))
        assertEquals("LTE only · B1 · cell 350/207 · PLMN 262 23", oneAndOneCell.summary())
        // Locked to another cell: only the lock is resent. A template without cells leaves the lock.
        assertEquals(ForcingCommand.LockCells(350, listOf(207)), oneAndOneCell.next(modem.state.copy(lteCells = listOf(CellLock(350, 208)))))
        assertTrue(oneAndOne.heldBy(modem.state))
        // A new template made from the current state keeps the cell.
        assertEquals(listOf(CellLock(350, 207)), ForcingPreset.of(modem.state).cells)
        assertNull(ForcingPreset.of(automatic).cells)
    }

    @Test
    fun cellsAsTheModemTakesThem() {
        // No cell lock at all (lteCells null), or a whole channel where only cells can be locked (Qualcomm SIM 2).
        assertEquals("cell 350", oneAndOneCell.missing(automatic.copy(lteCells = null)))
        val channel = lte.copy(cells = listOf(CellLock(350, -1)))
        assertEquals("cell 350", channel.missing(qualcomm))
        assertNull(channel.missing(qualcomm.copy(pciOptional = true)))
        assertEquals(ForcingCommand.LockCells(350, emptyList()), channel.next(qualcomm.copy(technologies = setOf(Rat.LTE), pciOptional = true)))
        // One cell at a time (Shannon): the first requested.
        val two = lte.copy(cells = listOf(CellLock(350, 207), CellLock(350, 208)))
        val one = qualcomm.copy(technologies = setOf(Rat.LTE), maxCells = 1)
        assertEquals(ForcingCommand.LockCells(350, listOf(207)), two.next(one))
        assertNull(two.next(one.copy(lteCells = listOf(CellLock(350, 207)))))
        // Without PCI locking (Android radio HAL) the channel is locked, and a channel lock satisfies the template.
        val hal = one.copy(pciLock = false)
        assertEquals(ForcingCommand.LockCells(350, emptyList()), two.next(hal))
        assertNull(two.next(hal.copy(lteCells = listOf(CellLock(350, -1)))))
    }

    @Test
    fun aFailedTemplateLetsGoOfItsCell() {
        // Previously on B1 and B3 without a cell lock; the network lock is rejected: the cell lock is undone too.
        val start = automatic.copy(bands = automatic.bands + (BandFamily.LTE to setOf(1, 3)))
        val modem = Modem(start, rejects = setOf(ForcingCommand.LockPlmn::class.java))
        val result = modem.hold(oneAndOneCell)
        assertEquals("rejected", result.error)
        assertTrue(result.undone)
        assertTrue(ForcingCommand.ReleaseCells in modem.sent)
        assertEquals(emptyList<CellLock>(), modem.state.lteCells)
        assertEquals(setOf(1, 3), modem.state.bands[BandFamily.LTE])
    }

    @Test
    fun aFailedTemplatePutsAGsmOr3gLockBack() {
        val free = automatic.copy(gsmCells = emptyList(), wcdmaCells = emptyList())
        for (lock in listOf(ForcingCommand.LockCellOf(Rat.GSM, 976, null, more = listOf(1020)), ForcingCommand.LockCellOf(Rat.WCDMA, 3007, 100))) {
            val modem = Modem(free, rejects = setOf(ForcingCommand.LockPlmn::class.java))
            modem.force(lock)
            val held = modem.state
            modem.sent.clear()
            val result = modem.hold(oneAndOneCell)
            assertEquals("rejected", result.error)
            assertTrue(result.undone)
            assertEquals(ForcingCommand.ReleaseCellOf(lock.rat), modem.sent.first())
            assertEquals(lock, modem.sent.last())
            assertEquals(held, modem.state)
            assertEquals(held, result.state)
            // Its own release still returns every technology.
            modem.force(ForcingCommand.ReleaseCellOf(lock.rat))
            assertEquals(free, modem.state)
        }
    }

    @Test
    fun aGsmLockThatDoesNotComeBackIsNotReportedAsUndone() {
        val modem = Modem(automatic.copy(gsmCells = emptyList(), wcdmaCells = emptyList()), rejects = setOf(ForcingCommand.LockPlmn::class.java))
        modem.force(ForcingCommand.LockCellOf(Rat.GSM, 976, null))
        val result = runBlocking {
            oneAndOneCell.applyFrom(modem.state, { if (it is ForcingCommand.LockCellOf) ForcingResult(modem.state, "refused") else modem.force(it) })
        }
        assertEquals("rejected", result.error)
        assertFalse(result.undone)
    }

    @Test
    fun aNetworkThatRefusesTheSimStaysLocked() {
        // Android's selection reports no registration in 262 23 but keeps the network selected. That is the
        // template's purpose (limited service): nothing is undone or reported.
        val modem = Modem(automatic, takesButSays = setOf(ForcingCommand.LockPlmn::class.java))
        val result = modem.hold(oneAndOneCell)
        assertNull(result.error)
        assertNull(result.note)
        assertFalse(result.undone)
        assertTrue(modem.sent.none { it is ForcingCommand.ClearAll || it == ForcingCommand.ReleasePlmn })
        assertTrue(oneAndOneCell.heldBy(modem.state))
        // Rejected and not applied (another network stays): a failure, undone.
        val other = Modem(automatic, rejects = setOf(ForcingCommand.LockPlmn::class.java))
        assertEquals("rejected", other.hold(oneAndOneCell).error)
    }

    /** NR SA only on n78, locked to one cell on 643334 (as on O2.de n78). */
    private val saCell = saN78.copy(nrCells = listOf(CellLock(643_334, 105)))

    @Test
    fun theNrCellIsLockedAfterTheRest() {
        val modem = Modem(qualcomm.copy(nrCells = emptyList()))
        assertNull(modem.hold(saCell).error)
        assertEquals(
            listOf(ForcingCommand.Bands(BandFamily.NR, setOf(78)), ForcingCommand.Mode(NrMode.SA), ForcingCommand.Technologies(setOf(Rat.NR)), ForcingCommand.LockNrCell(643_334, 105)),
            modem.sent,
        )
        assertTrue(saCell.heldBy(modem.state))
        assertEquals("NR SA only · n78 · NR cell 643334/105", saCell.summary())
        // Locked to another cell: only the lock is resent; a template without one leaves it.
        assertEquals(ForcingCommand.LockNrCell(643_334, 105), saCell.next(modem.state.copy(nrCells = listOf(CellLock(643_334, 7)))))
        assertTrue(saN78.heldBy(modem.state))
        // A new template from the current state keeps the cell; a whole-channel lock is sent without a PCI.
        assertEquals(listOf(CellLock(643_334, 105)), ForcingPreset.of(modem.state).nrCells)
        assertNull(ForcingPreset.of(qualcomm.copy(nrCells = emptyList())).nrCells)
        val channel = saN78.copy(nrCells = listOf(CellLock(643_334, -1)))
        assertEquals(ForcingCommand.LockNrCell(643_334, null), channel.next(modem.state))
        assertEquals("NR SA only · n78 · NR cell 643334", channel.summary())
    }

    @Test
    fun nrCellsAsTheModemTakesThem() {
        // This modem access path has no NR lock.
        assertEquals("NR cell 643334", saCell.missing(qualcomm))
        // Without PCI locking (Android radio HAL) the channel is locked, and a channel lock satisfies the template.
        val hal = qualcomm.copy(technologies = setOf(Rat.NR), nrMode = NrMode.SA, nrModeForced = true, nrCells = emptyList(), pciLock = false,
            bands = qualcomm.bands + mapOf(BandFamily.NR to setOf(78), BandFamily.NR_SA to setOf(78), BandFamily.NR_NSA to setOf(78)))
        assertEquals(ForcingCommand.LockNrCell(643_334, null), saCell.next(hal))
        assertNull(saCell.next(hal.copy(nrCells = listOf(CellLock(643_334, -1)))))
        // A lock known only as text (set by another tool) is released by a template without one.
        val none = saN78.copy(nrCells = emptyList())
        assertEquals(ForcingCommand.ReleaseNrCell, none.next(hal.copy(nrCell = "pci")))
        assertNull(none.next(hal))
    }

    @Test
    fun aShannonNrLocksOwnBandChoiceIsNotUndone() {
        // Only the cell requested: the lock leaves NR only on n78, which is not reset to all technologies and bands.
        val cellOnly = ForcingPreset("n", "", null, null, emptyMap(), nrCells = listOf(CellLock(643_334, 105)))
        val modem = Modem(shannon.copy(nrCells = emptyList()))
        assertNull(modem.hold(cellOnly).error)
        assertEquals(listOf<ForcingCommand>(ForcingCommand.LockNrCell(643_334, 105)), modem.sent)
        assertEquals(setOf(Rat.NR), modem.state.technologies)
        assertTrue(cellOnly.heldBy(modem.state))
        // LTE + NR on n1 and n78: also applied; n1 only (without the cell's band) sets the bands again.
        val both = ForcingPreset("m", "", setOf(Rat.LTE, Rat.NR), null, mapOf(BandFamily.NR_SA to setOf(1, 78)), nrCells = listOf(CellLock(643_334, 105)))
        assertTrue(both.heldBy(modem.state))
        val n1 = both.copy(bands = mapOf(BandFamily.NR_SA to setOf(1)))
        assertEquals(ForcingCommand.Bands(BandFamily.NR_SA, setOf(1)), n1.next(modem.state))
        // Before the lock applies, every list is set from the template as usual.
        assertEquals(ForcingCommand.Bands(BandFamily.NR_SA, setOf(1, 78)), both.next(modem.state.copy(nrCells = emptyList())))
    }

    @Test
    fun aCellLockTheTemplateRulesOutIsReleasedFirst() {
        // Shannon SIM held by "LTE only · B1 · cell 350 · PLMN 262 23"; then "NR SA only · PLMN 262 03", which names no
        // cell. The LTE lock would keep LTE on and the network type would be refused: it is released before the rest.
        val held = shannon.copy(
            technologies = setOf(Rat.LTE), nrModeForced = true,
            bands = shannon.bands + mapOf(BandFamily.LTE to setOf(1), BandFamily.WCDMA to emptySet(), BandFamily.GSM to emptySet()),
            lteCells = listOf(CellLock(350, -1)), plmn = PlmnLock(true, 262, 23),
        )
        val o2Sa = ForcingPreset("o", "", setOf(Rat.NR), NrMode.SA, emptyMap(), PlmnLock(true, 262, 3))
        val modem = Modem(held)
        val result = modem.hold(o2Sa)
        assertNull(result.error)
        assertEquals(ForcingCommand.ReleaseCells, modem.sent.first())
        assertEquals(listOf(ForcingCommand.Mode(NrMode.SA), ForcingCommand.Technologies(setOf(Rat.NR)), ForcingCommand.LockPlmn(262, 3, 2)), modem.sent.drop(1))
        assertTrue(o2Sa.heldBy(modem.state))
        // A lock on a band the template leaves out goes too; one on its band, or with LTE on all bands, stays.
        assertEquals(ForcingCommand.ReleaseCells, lte.copy(bands = mapOf(BandFamily.LTE to setOf(3))).next(held))
        // A GSM or 3G lock stays only while its technology does.
        assertEquals(ForcingCommand.ReleaseCellOf(Rat.GSM), saN78.next(held.copy(lteCells = emptyList(), gsmCells = listOf(CellLock(48, -1)))))
        assertNull(oneAndOne.copy(plmn = null).next(held))
        assertEquals(ForcingCommand.Bands(BandFamily.LTE, setOf(1, 3, 7, 20)), lte.next(held))
        // An NR lock under a template without NR, or without the lock's band.
        val nrHeld = qualcomm.copy(nrCells = listOf(CellLock(643_334, 105)))
        assertEquals(ForcingCommand.ReleaseNrCell, lte.next(nrHeld))
        assertEquals(ForcingCommand.ReleaseNrCell, saN78.copy(bands = mapOf(BandFamily.NR to setOf(1))).next(nrHeld))
        assertEquals(ForcingCommand.Bands(BandFamily.NR, setOf(78)), saN78.next(nrHeld))
    }

    @Test
    fun aTemplateInPlaceOfAnotherReleasesWhatThatOneSet() {
        val modem = Modem(automatic)
        assertNull(modem.hold(oneAndOneCell).error)
        modem.sent.clear()
        // "LTE only" after "LTE only · B1 · cell 350/207 · PLMN 262 23": the cell first, then all LTE bands, the
        // network last.
        val all = listOf(saN78, lte, oneAndOneCell)
        val result = runBlocking { lte.after(all, modem.state).applyFrom(modem.state, { modem.force(it) }) }
        assertNull(result.error)
        assertEquals(listOf(ForcingCommand.ReleaseCells, ForcingCommand.Bands(BandFamily.LTE, setOf(1, 3, 7, 20)), ForcingCommand.ReleasePlmn), modem.sent)
        assertEquals(emptyList<CellLock>(), modem.state.lteCells)
        assertEquals(false, modem.state.plmn?.manual)
        assertTrue(lte.heldBy(modem.state))
        // A template that names them keeps its own; one set by hand, held by no template, stays.
        assertEquals(oneAndOneCell, oneAndOneCell.after(all, modem.state))
        val byHand = automatic.copy(technologies = setOf(Rat.LTE), lteCells = listOf(CellLock(350, 207)), plmn = PlmnLock(true, 262, 23))
        assertEquals(lte, lte.after(all, byHand))
        // The usage setting a replaced template set goes back to the SIM's own.
        val data = Modem(voice)
        assertNull(data.hold(saN78Data).error)
        assertEquals(UsageSetting.VOICE, nsa.after(listOf(saN78Data), data.state).usage)
        assertNull(nsa.after(listOf(saN78Data), voice).usage)
    }

    @Test
    fun theCellsAreKeptWithTheTemplate() {
        val cells = oneAndOne.copy(cells = listOf(CellLock(350, 207), CellLock(350, 208)))
        assertEquals(cells, ForcingPreset.fromJson(JSONObject(cells.toJson().toString())))
        val channel = oneAndOne.copy(cells = listOf(CellLock(1300, -1)))
        assertEquals(channel, ForcingPreset.fromJson(JSONObject(channel.toJson().toString())))
        assertEquals(oneAndOne, ForcingPreset.fromJson(JSONObject(oneAndOne.toJson().toString())))
        assertEquals(saCell, ForcingPreset.fromJson(JSONObject(saCell.toJson().toString())))
        val nrChannel = saN78.copy(nrCells = listOf(CellLock(643_334, -1)))
        assertEquals(nrChannel, ForcingPreset.fromJson(JSONObject(nrChannel.toJson().toString())))
        assertEquals(CellLock(350, 207), ForcingPreset.parseCell("350 / 207"))
        assertNull(ForcingPreset.parseCell("350/x"))
    }

    @Test
    fun nrTakenByThePhoneIsNoForcing() {
        // The non-data SIM on a phone that allows 5G on one SIM only (Snapdragon 750G): the phone removed NR.
        val idle = qualcomm.copy(technologies = setOf(Rat.GSM, Rat.WCDMA, Rat.LTE), technologiesByPhone = true)
        assertFalse(idle.technologiesForced)
        assertFalse(idle.any)
        assertEquals("", idle.summary())
        // The same SIM set to LTE only is forced, whatever the phone does with NR.
        assertTrue(idle.copy(technologies = setOf(Rat.LTE), technologiesByPhone = false).technologiesForced)
        assertTrue(qualcomm.copy(technologies = setOf(Rat.GSM, Rat.WCDMA, Rat.LTE)).technologiesForced)
    }

    @Test
    fun twoGKeptOffByAndroidIsNoForcing() {
        // Android's allow-2G switch off (a Xiaomi): telephony itself keeps GSM out of the modem.
        val noTwoG = qualcomm.copy(technologies = setOf(Rat.WCDMA, Rat.LTE, Rat.NR), androidOff = setOf(Rat.GSM))
        assertFalse(noTwoG.technologiesForced)
        assertFalse(noTwoG.any)
        assertEquals("", noTwoG.summary())
        assertEquals(setOf(Rat.WCDMA, Rat.LTE, Rat.NR), noTwoG.openTechnologies)
        // A template without technologies doesn't re-enable 2G; one that names 2G still gets it.
        val bandsOnly = ForcingPreset("d", "", null, null, mapOf(BandFamily.LTE to setOf(3)))
        val modem = Modem(noTwoG)
        assertNull(modem.hold(bandsOnly).error)
        assertEquals(listOf(ForcingCommand.Bands(BandFamily.LTE, setOf(3))), modem.sent)
        assertEquals(setOf(Rat.GSM, Rat.LTE), ForcingPreset("f", "", setOf(Rat.GSM, Rat.LTE), null, emptyMap()).technologiesFor(noTwoG))
        // LTE only still counts as forced; without Android's switch, so does a SIM without 2G.
        assertTrue(noTwoG.copy(technologies = setOf(Rat.LTE)).technologiesForced)
        assertEquals("LTE", noTwoG.copy(technologies = setOf(Rat.LTE)).summary())
        assertTrue(qualcomm.copy(technologies = setOf(Rat.WCDMA, Rat.LTE, Rat.NR)).technologiesForced)
        // With NR also removed by the phone (non-data SIM): still nothing forced.
        assertFalse(noTwoG.copy(technologies = setOf(Rat.WCDMA, Rat.LTE), technologiesByPhone = true).any)
    }

    /** Fake modem recording commands; each command changes [state] as the real modem would. */
    /**
     * A Shannon modem that takes a cell lock at its next start: the lock leaves LTE alone with every band, and the modem
     * takes no network while it waits. The network goes first, the lock before the bands, and one restart ends it all.
     */
    @Test
    fun aLockTakenAtARestartGoesBeforeTheBandsAndTheRestartLast() {
        val b7 = ForcingPreset("b7", "", setOf(Rat.LTE), null, mapOf(BandFamily.LTE to setOf(7)), PlmnLock(true, 262, 23), listOf(CellLock(3200, -1)))
        val b1 = b7.copy(id = "b1", bands = mapOf(BandFamily.LTE to setOf(1)), cells = listOf(CellLock(350, -1)))
        val modem = Modem(automatic.copy(lockOnRestart = true, nrSeparate = true, pciOptional = true))
        val sent = mutableListOf<String>()
        fun apply(preset: ForcingPreset) = runBlocking {
            preset.applyFrom(modem.state, { command ->
                sent += command.describe()
                assertTrue(command !is ForcingCommand.LockPlmn || !modem.state.lockPending)
                modem.force(command)
                if (command is ForcingCommand.LockCells) modem.state = modem.state.copy(
                    technologies = setOf(Rat.LTE), lockPending = true,
                    bands = modem.state.bands + mapOf(BandFamily.LTE to modem.state.hardware.getValue(BandFamily.LTE), BandFamily.WCDMA to emptySet(), BandFamily.GSM to emptySet()),
                )
                ForcingResult(modem.state, null)
            }, { sent += "restart"; modem.state = modem.state.copy(lockPending = false); true })
        }
        val first = apply(b7)
        assertNull(first.error)
        assertEquals(false, first.state?.lockPending)
        assertEquals(listOf("PLMN lock 262 23", "Frequency lock 3200", "LTE bands 7", "restart"), sent)
        assertTrue(b7.heldBy(modem.state))
        sent.clear()
        assertNull(apply(b1).error)
        assertEquals(listOf("Frequency lock 350", "LTE bands 1", "restart"), sent)
        // Closed midway, the page still leaves no lock waiting.
        sent.clear()
        val stopped = runCatching {
            runBlocking { b7.applyFrom(modem.state, { throw kotlinx.coroutines.CancellationException("closed") }, { sent += "restart"; true }) }
        }
        assertTrue(stopped.isFailure)
        assertEquals(listOf("restart"), sent)
    }

    /** Where the app sets them together: one change instead of up to four, each of which has the modem look for a network. */
    @Test
    fun technologiesBandsModeAndNetworkGoTogether() {
        val shannon = automatic.copy(lockOnRestart = true, nrSeparate = true, pciOptional = true, choiceAtOnce = true)
        val sa = ForcingPreset("sa", "", setOf(Rat.NR), NrMode.SA, emptyMap(), PlmnLock(true, 262, 3))
        val o2 = ForcingCommand.LockPlmn(262, 3, 2)
        val modem = Modem(shannon)
        assertNull(modem.hold(sa).error)
        assertEquals(listOf<ForcingCommand>(ForcingCommand.Choice(setOf(Rat.NR), emptyMap(), NrMode.SA, o2)), modem.sent)
        assertEquals("Network type NR · NR SA · PLMN lock 262 03", modem.sent.single().describe())
        assertTrue(sa.heldBy(modem.state))
        // Bands with them; LTE's come back on, so do its lists.
        modem.sent.clear()
        val lte = ForcingPreset("lte", "", setOf(Rat.LTE), null, mapOf(BandFamily.LTE to setOf(3)), PlmnLock(true, 262, 3))
        assertNull(modem.hold(lte).error)
        assertEquals(listOf<ForcingCommand>(ForcingCommand.Choice(setOf(Rat.LTE), mapOf(BandFamily.LTE to setOf(3)), null)), modem.sent)
        assertTrue(lte.heldBy(modem.state))
        // One thing alone keeps its own command, and a cell lock still goes before the bands.
        assertEquals(ForcingCommand.Bands(BandFamily.LTE, setOf(7)), lte.copy(bands = mapOf(BandFamily.LTE to setOf(7))).next(modem.state))
        assertEquals(ForcingCommand.LockPlmn(262, 23, 2), lte.copy(plmn = PlmnLock(true, 262, 23)).next(modem.state))
        assertEquals(ForcingCommand.LockCells(1300, emptyList()), lte.copy(cells = listOf(CellLock(1300, -1)), bands = mapOf(BandFamily.LTE to setOf(7))).next(modem.state))
        // The usage setting before them, as it may drop service.
        val usage = sa.copy(usage = UsageSetting.DATA)
        assertEquals(ForcingCommand.Usage(UsageSetting.DATA), usage.next(shannon.copy(usage = UsageSetting.VOICE)))
        // Other modems: one at a time.
        assertEquals(ForcingCommand.Mode(NrMode.SA), sa.next(shannon.copy(choiceAtOnce = false)))
    }

    private class Modem(
        var state: Forcing,
        val refuses: Set<Class<*>> = emptySet(),
        val rejects: Set<Class<*>> = emptySet(),
        /** Applied, but with a note (Shannon: a network that rejects the SIM stays selected). */
        val takesButSays: Set<Class<*>> = emptySet(),
    ) {
        val sent = mutableListOf<ForcingCommand>()

        /** The state a GSM or 3G lock was made over. */
        private var over: Forcing? = null

        fun force(command: ForcingCommand): ForcingResult {
            sent += command
            val result = taken(command)
            return if (command.javaClass in takesButSays) ForcingResult(result.state, "not registered") else result
        }

        private fun taken(command: ForcingCommand): ForcingResult {
            // Claims success without changing anything, or rejects (Xiaomi radio with an unsupported network type).
            if (command.javaClass in refuses) return ForcingResult(state, null)
            if (command.javaClass in rejects) return ForcingResult(state, "rejected")
            val split = state.nrSeparate == true
            state = when (command) {
                is ForcingCommand.Technologies -> if (split) {
                    // Shannon: the lists of excluded technologies are emptied (NR NSA goes with LTE). While an LTE
                    // channel is locked, LTE stays in the band choice with all its bands.
                    val keepLte = !state.lteCells.isNullOrEmpty()
                    val technologies = if (keepLte) command.technologies + Rat.LTE else command.technologies
                    val lists = state.bands.toMutableMap()
                    for (family in listOf(BandFamily.LTE, BandFamily.WCDMA, BandFamily.GSM)) {
                        lists[family] = if (ForcingPreset.ratOf(family) in technologies) state.hardware.getValue(family) else emptySet()
                    }
                    if (Rat.LTE !in technologies) lists[BandFamily.NR_NSA] = emptySet()
                    state.copy(technologies = technologies, bands = lists, nrModeForced = true)
                } else state.copy(technologies = command.technologies)
                is ForcingCommand.Mode -> state.copy(nrMode = command.mode, nrModeForced = command.mode != NrMode.BOTH)
                is ForcingCommand.Bands -> {
                    val family = command.family
                    val changed = if (family == BandFamily.NR) listOf(BandFamily.NR, BandFamily.NR_SA, BandFamily.NR_NSA) else listOf(family)
                    state.copy(bands = state.bands + changed.associateWith { command.bands })
                }
                is ForcingCommand.ClearAll -> state.copy(technologies = state.available, nrMode = NrMode.BOTH, nrModeForced = null, bands = state.hardware, plmn = state.plmn?.let { PlmnLock(false, 0, 0) }, lteCells = state.lteCells?.let { emptyList() }, usage = state.usageBefore ?: state.usage, usageBefore = null)
                // As in ModemMonitor (UsageMemory): the SIM's setting before the app's first change.
                is ForcingCommand.Usage -> state.copy(usage = command.usage, usageBefore = state.usageBefore ?: state.usage?.takeIf { it != command.usage })
                is ForcingCommand.LockPlmn -> state.copy(plmn = PlmnLock(true, command.mcc, command.mnc, command.mncDigits))
                ForcingCommand.ReleasePlmn -> state.copy(plmn = PlmnLock(false, 0, 0))
                is ForcingCommand.LockCells -> state.copy(lteCells = if (command.pcis.isEmpty()) listOf(CellLock(command.earfcn, -1)) else command.pcis.map { CellLock(command.earfcn, it) })
                ForcingCommand.ReleaseCells -> state.copy(lteCells = emptyList())
                // Shannon: the lock narrows the band choice to NR only on the lock's band (n78 here).
                is ForcingCommand.LockNrCell -> state.copy(nrCells = listOf(CellLock(command.arfcn, command.pci ?: -1))).let { locked ->
                    if (!split) locked else locked.copy(
                        technologies = setOf(Rat.NR), nrModeForced = true,
                        bands = locked.bands + mapOf(BandFamily.NR_SA to setOf(78), BandFamily.NR_NSA to emptySet(), BandFamily.LTE to emptySet(), BandFamily.WCDMA to emptySet(), BandFamily.GSM to emptySet()),
                    )
                }
                ForcingCommand.ReleaseNrCell -> state.copy(nrCells = emptyList())
                // The lock holds the SIM to its technology; the release returns the choice it was made over.
                is ForcingCommand.LockCellOf -> {
                    over = state.copy(gsmCells = emptyList(), wcdmaCells = emptyList())
                    val cells = command.channels.map { CellLock(it, command.code ?: -1) }
                    state.copy(
                        technologies = setOf(command.rat), gsmCells = if (command.rat == Rat.GSM) cells else emptyList(),
                        wcdmaCells = if (command.rat == Rat.WCDMA) cells else emptyList(),
                    )
                }
                is ForcingCommand.ReleaseCellOf -> state.copy(technologies = over?.technologies ?: state.available, gsmCells = emptyList(), wcdmaCells = emptyList())
                is ForcingCommand.Choice -> {
                    command.bands.forEach { (family, bands) -> taken(ForcingCommand.Bands(family, bands)) }
                    val lists = state.bands
                    taken(ForcingCommand.Technologies(command.technologies))
                    command.mode?.let { taken(ForcingCommand.Mode(it)) }
                    command.network?.let { taken(it) }
                    state.copy(bands = state.bands + command.bands.filterKeys { state.bands[it] != emptySet<Int>() }.mapValues { lists.getValue(it.key) })
                }
                else -> state
            }
            return ForcingResult(state, null)
        }
    }

    private fun Modem.hold(preset: ForcingPreset): PresetResult = runBlocking { preset.applyFrom(state, { force(it) }) }

    @Test
    fun saOnN78OnAQualcommModem() {
        val modem = Modem(qualcomm)
        val result = modem.hold(saN78)
        assertNull(result.error)
        assertEquals(
            // The network type goes last: it can take the phone off the air.
            listOf(ForcingCommand.Bands(BandFamily.NR, setOf(78)), ForcingCommand.Mode(NrMode.SA), ForcingCommand.Technologies(setOf(Rat.NR))),
            modem.sent,
        )
        assertTrue(saN78.heldBy(modem.state))
        // Already applied: nothing more to send.
        assertNull(saN78.next(modem.state))
    }

    @Test
    fun saOnN78OnAShannonModemSetsTheSaListOnly() {
        val modem = Modem(shannon)
        assertNull(modem.hold(saN78).error)
        assertEquals(ForcingCommand.Bands(BandFamily.NR_SA, setOf(78)), modem.sent.first())
        // The NSA list is untouched: it was emptied with LTE.
        assertTrue(modem.sent.none { it is ForcingCommand.Bands && it.family == BandFamily.NR_NSA })
        assertTrue(saN78.heldBy(modem.state))
    }

    @Test
    fun fromSaToLteAndToNsa() {
        val modem = Modem(qualcomm)
        modem.hold(saN78)
        modem.sent.clear()
        assertNull(modem.hold(lte).error)
        // Without NR, its bands and mode don't matter.
        assertEquals(listOf(ForcingCommand.Technologies(setOf(Rat.LTE))), modem.sent)
        assertTrue(lte.heldBy(modem.state))
        assertFalse(saN78.heldBy(modem.state))
        modem.sent.clear()
        assertNull(modem.hold(nsa).error)
        // NR back: its mode and all its bands are set again.
        assertEquals(
            listOf(ForcingCommand.Bands(BandFamily.NR, setOf(1, 3, 78)), ForcingCommand.Mode(NrMode.NSA), ForcingCommand.Technologies(setOf(Rat.LTE, Rat.NR))),
            modem.sent,
        )
    }

    @Test
    fun aModeThePhoneHoldsByItselfStaysWithoutOneAsked() {
        val ownNsa = qualcomm.copy(nrMode = NrMode.NSA, nrModeForced = false)
        assertNull(ForcingPreset("d", "", null, null, emptyMap()).next(ownNsa))
        // Forced by the app: reset to both.
        assertEquals(ForcingCommand.Mode(NrMode.BOTH), ForcingPreset("d", "", null, null, emptyMap()).next(ownNsa.copy(nrModeForced = true)))
    }

    @Test
    fun whatTheModemLacks() {
        val noN78 = qualcomm.copy(hardware = qualcomm.hardware + (BandFamily.NR to setOf(1, 3)))
        assertEquals("n78", saN78.missing(noN78))
        val noNr = qualcomm.copy(hardware = qualcomm.hardware - BandFamily.NR - BandFamily.NR_SA - BandFamily.NR_NSA)
        assertEquals("NR", saN78.missing(noNr))
        assertNull(lte.missing(noNr))
        // Some of the requested bands suffice: the modem is locked to those.
        val some = ForcingPreset("e", "", setOf(Rat.LTE), null, mapOf(BandFamily.LTE to setOf(3, 38)))
        assertNull(some.missing(qualcomm))
        assertEquals(ForcingCommand.Bands(BandFamily.LTE, setOf(3)), some.next(qualcomm.copy(technologies = setOf(Rat.LTE))))
    }

    @Test
    fun aModemThatDoesNotTakeAChangeIsGivenUpOnAndPutBack() {
        val modem = Modem(qualcomm, refuses = setOf(ForcingCommand.Mode::class.java))
        val result = modem.hold(saN78)
        assertEquals("NR SA", result.error)
        // n78, the mode once (no retry), then ClearAll since nothing was forced before.
        assertEquals(listOf(ForcingCommand.Bands(BandFamily.NR, setOf(78)), ForcingCommand.Mode(NrMode.SA)), modem.sent.take(2))
        assertTrue(modem.sent.last() is ForcingCommand.ClearAll)
        assertEquals(3, modem.sent.size)
        assertTrue(result.undone)
        assertEquals(qualcomm, modem.state)
    }

    @Test
    fun aRefusedBandLockLeavesTheSimAsItWas() {
        // Without root, a Qualcomm radio locks NR bands only while it sees a cell on them: nothing else changes.
        val modem = Modem(qualcomm, rejects = setOf(ForcingCommand.Bands::class.java))
        val result = modem.hold(saN78)
        assertEquals("rejected", result.error)
        assertFalse(result.undone)
        assertEquals(1, modem.sent.size)
        assertEquals(qualcomm, modem.state)
    }

    @Test
    fun aRejectedNetworkTypePutsTheBandsBack() {
        val modem = Modem(qualcomm, rejects = setOf(ForcingCommand.Technologies::class.java))
        val result = modem.hold(ForcingPreset("u", "", setOf(Rat.WCDMA), null, mapOf(BandFamily.WCDMA to setOf(8))))
        assertEquals("rejected", result.error)
        assertTrue(result.undone)
        assertTrue(modem.sent.last() is ForcingCommand.ClearAll)
        assertEquals(qualcomm, modem.state)
    }

    @Test
    fun aSimHeldBeforeIsPutBackListByList() {
        // Previously LTE and NR only: restored list by list, including the disabled technology's list.
        val start = qualcomm.copy(technologies = setOf(Rat.LTE, Rat.NR))
        val modem = Modem(start, rejects = setOf(ForcingCommand.Technologies::class.java))
        val result = modem.hold(ForcingPreset("u", "", setOf(Rat.WCDMA), null, mapOf(BandFamily.WCDMA to setOf(8))))
        assertTrue(result.undone)
        assertEquals(ForcingCommand.Bands(BandFamily.WCDMA, setOf(1, 8)), modem.sent.last())
        assertEquals(start, modem.state)
    }

    @Test
    fun summaries() {
        assertEquals("NR SA only · n78", saN78.summary())
        assertEquals("LTE + NR NSA", nsa.summary())
        assertEquals("LTE only", lte.summary())
        assertEquals("LTE only · B3, B20", ForcingPreset("f", "", setOf(Rat.LTE), null, mapOf(BandFamily.LTE to setOf(20, 3))).summary())
        assertEquals("", ForcingPreset("g", "", null, null, emptyMap()).summary())
        assertEquals("Mine", ForcingPreset("h", " Mine ", null, null, emptyMap()).title)
    }

    @Test
    fun keptAndReadBack() {
        val preset = ForcingPreset("x", "Test", setOf(Rat.LTE, Rat.NR), NrMode.NSA, mapOf(BandFamily.NR_NSA to setOf(78), BandFamily.LTE to setOf(3)))
        assertEquals(preset, ForcingPreset.fromJson(JSONObject(preset.toJson().toString())))
        val all = ForcingPreset("y", "", null, null, emptyMap())
        assertEquals(all, ForcingPreset.fromJson(JSONObject(all.toJson().toString())))
    }

    @Test
    fun listsReadAcross() {
        // One NR list read on a two-list modem; two lists read by NR mode on a one-list modem.
        assertEquals(setOf(78), saN78.bandsFor(BandFamily.NR_SA))
        val split = ForcingPreset("z", "", setOf(Rat.LTE, Rat.NR), NrMode.SA, mapOf(BandFamily.NR_SA to setOf(78), BandFamily.NR_NSA to setOf(3)))
        assertEquals(setOf(78), split.bandsFor(BandFamily.NR))
        assertEquals(setOf(3, 78), split.copy(nrMode = null).bandsFor(BandFamily.NR))
    }
}
