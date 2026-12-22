package com.efira.app.modem.shizuku

import com.efira.app.R
import com.efira.app.modem.CellRole
import com.efira.app.modem.RadioCell
import com.efira.app.modem.Rat
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Band and channel locks through the radio HAL, against fake radios that each behave differently. */
class SearchForcingTest {
    private val sim = Sim(0, 5)
    private val known = mapOf(
        Rat.LTE to listOf(1, 3, 7, 8, 20, 28, 38, 40, 41, 66, 71, 103),
        Rat.NR to listOf(1, 3, 28, 41, 77, 78, 105),
        Rat.WCDMA to listOf(1, 8),
        Rat.GSM to listOf(850, 900, 1800, 1900),
    )

    /** On B3 with a B7 neighbour. */
    private val onB3 = listOf(
        RadioCell(Rat.LTE, CellRole.PRIMARY, arfcn = 1300, band = 3),
        RadioCell(Rat.LTE, CellRole.NEIGHBOUR, arfcn = 3050, band = 7),
    )

    private class Stand(val radio: FakeRadio, val memory: FakeMemory, val forcing: SearchForcing, val restarts: MutableList<Sim>, val log: MutableList<String>)

    private fun stand(
        qualcomm: Boolean = false, mediatek: Boolean = false, samsungMenu: Boolean = false,
        /** Every wait of the post-lock watch, in order. */
        waits: MutableList<Long>? = null,
        model: String = "Maker.Model",
        firmware: String = "build/1",
        memory: FakeMemory = FakeMemory(),
        /** Channels seen on the SIM's network before. */
        remembered: (Rat) -> List<Int> = { emptyList() },
        cells: () -> List<RadioCell>? = { onB3 },
    ): Stand {
        val radio = FakeRadio()
        val restarts = ArrayList<Sim>()
        val log = ArrayList<String>()
        val phone = Phone(qualcomm, mediatek, model, samsungMenu, firmware).apply { fewNrBands = listOf(1, 3, 28, 78) }
        val forcing = SearchForcing(
            radio, memory, phone, sight = { _, _ -> cells() }, restartRadio = { restarts += it; null }, log = { log += it }, pause = { waits?.add(it) },
            remembered = { _, rat -> remembered(rat) },
        )
        return Stand(radio, memory, forcing, restarts, log)
    }

    private fun refusal(block: suspend () -> Any?): Remark = (runCatching { runBlocking { block() } }.exceptionOrNull() as Refusal).remark

    // ── What is kept ──

    @Test
    fun aBandLockStandsByWhileAChannelOfItsNetworkIsLocked() {
        val kept = KeptSearches(
            listOf(
                Kept(Rat.LTE, listOf(3), listOf(1300), pinned = true),
                Kept(Rat.LTE, listOf(3, 7), emptyList(), pinned = false),
                Kept(Rat.GSM, listOf(900, 1800), emptyList(), pinned = false),
            ),
        )
        assertEquals(listOf(Search(Rat.LTE, listOf(3), listOf(1300)), Search(Rat.GSM, listOf(9, 10, 11, 12))), kept.request())
        assertEquals(listOf(3, 7), kept.bands(Rat.LTE))
        assertEquals(listOf(1300), kept.channels(Rat.LTE))
        assertNull(kept.channels(Rat.NR))
        assertEquals(kept, KeptSearches.of(kept.text()))
        assertEquals(KeptSearches.NONE, KeptSearches.of("not a list"))
    }

    @Test
    fun whatEarlierVersionsSavedIsReadAsTheSame() {
        val earlier = """[{"ran":3,"bands":[3],"channels":[1300]},{"ran":3,"bands":[3,7],"channels":[],"bandLock":true},{"ran":1,"bands":[9,10,11,12],"channels":[],"bandLock":true},{"ran":6,"bands":[78],"channels":[643296],"bandLock":true}]"""
        assertEquals(
            listOf(
                Kept(Rat.LTE, listOf(3), listOf(1300), pinned = true),
                Kept(Rat.LTE, listOf(3, 7), emptyList(), pinned = false),
                Kept(Rat.GSM, listOf(900, 1800), emptyList(), pinned = false),
                // A band lock sent together with the visible channels is still a band lock.
                Kept(Rat.NR, listOf(78), listOf(643296), pinned = false),
            ),
            KeptSearches.ofEarlier(earlier)!!.all,
        )
    }

    @Test
    fun aRadioThatWasNeverToldAnythingIsReadByTheChannelsItReports() {
        val stand = stand()
        // A Samsung radio lists bands while nothing is locked, so only a channel counts as a lock.
        stand.radio.held = listOf(Search(Rat.LTE, listOf(1, 3, 7)), Search(Rat.NR, listOf(78), listOf(643296)))
        assertEquals(listOf(Kept(Rat.NR, listOf(78), listOf(643296), pinned = true)), stand.forcing.kept(sim).all)
    }

    // ── Bands ──

    @Test
    fun locksBandsAndKeepsThem() = runBlocking {
        val stand = stand()
        assertEquals(emptyList<Remark>(), stand.forcing.lockBands(sim, Rat.LTE, listOf(3, 7), known))
        assertEquals(listOf(listOf(Search(Rat.LTE, listOf(3, 7)))), stand.radio.requests)
        assertEquals(listOf(3, 7), stand.forcing.kept(sim).bands(Rat.LTE))
        // Another RAT's lock is sent together with the first one.
        stand.forcing.lockBands(sim, Rat.GSM, listOf(900), known)
        assertEquals(listOf(Search(Rat.LTE, listOf(3, 7)), Search(Rat.GSM, listOf(9, 10, 11))), stand.radio.requests.last())
    }

    @Test
    fun aLongListRefusedGoesOutInEights() = runBlocking {
        val stand = stand()
        stand.radio.onSearch = { request -> if (request.any { it.bands.size > 8 }) Taken.NO else Taken.YES }
        val bands = listOf(1, 3, 7, 8, 20, 28, 38, 40, 41, 66)
        stand.forcing.lockBands(sim, Rat.LTE, bands, known)
        assertEquals(listOf(Search(Rat.LTE, bands.take(8)), Search(Rat.LTE, bands.drop(8))), stand.radio.requests.last())
        assertEquals(bands, stand.forcing.kept(sim).bands(Rat.LTE))
    }

    @Test
    fun aRadioThatWantsTheChannelsNamedGetsThemAndIsRemembered() = runBlocking {
        val stand = stand()
        stand.radio.onSearch = { request -> if (request.any { it.rat == Rat.LTE && it.bands.isNotEmpty() && it.channels.isEmpty() }) Taken.NO else Taken.YES }
        assertEquals(listOf(Remark(R.string.shizuku_with_channels)), stand.forcing.lockBands(sim, Rat.LTE, listOf(3, 7), known))
        assertEquals(listOf(Search(Rat.LTE, listOf(3, 7), listOf(1300, 3050))), stand.radio.requests.last())
        // From now on the channels are sent at once.
        stand.radio.requests.clear()
        stand.forcing.lockBands(sim, Rat.LTE, listOf(3), known)
        assertEquals(listOf(listOf(Search(Rat.LTE, listOf(3), listOf(1300)))), stand.radio.requests)
        // A lock to bands with no visible cell is not sent at all.
        assertEquals(Remark(R.string.shizuku_needs_cell, "LTE"), refusal { stand.forcing.lockBands(sim, Rat.LTE, listOf(20), known) })
    }

    @Test
    fun aRadioThatDoesNotAnswerIsNotAskedInAnotherForm() {
        val stand = stand()
        stand.radio.onSearch = { Taken.SILENT }
        assertEquals(Remark(R.string.shizuku_search_unanswered), refusal { stand.forcing.lockBands(sim, Rat.LTE, listOf(3), known) })
        assertEquals(1, stand.radio.requests.size)
        assertNull(stand.memory.kept["searches.sim1"])
    }

    @Test
    fun aLockTheModemDoesNotFollowIsSaidSo() = runBlocking {
        // Locked to B7 with a B7 cell visible, but the phone stays on B3.
        val stand = stand(samsungMenu = true)
        val notes = stand.forcing.lockBands(sim, Rat.LTE, listOf(7), known)
        assertEquals(listOf(Remark(R.string.shizuku_two_sentences, Remark(R.string.shizuku_band_lock_ignored, "LTE", "B3"), Remark(R.string.shizuku_samsung_hint))), notes)
        assertEquals("B3", stand.forcing.strayBand(stand.forcing.kept(sim), onB3))
    }

    @Test
    fun aCellOnABandThatOverlapsTheLockedOneIsNotAstray() {
        val stand = stand()
        // EARFCN 2500 is B5 and also within B26's range, so a phone locked to B26 is correctly on it.
        val cells = listOf(RadioCell(Rat.LTE, CellRole.PRIMARY, arfcn = 2500))
        assertNull(stand.forcing.strayBand(KeptSearches(listOf(Kept(Rat.LTE, listOf(26), emptyList(), false))), cells))
        assertEquals("B5", stand.forcing.strayBand(KeptSearches(listOf(Kept(Rat.LTE, listOf(3), emptyList(), false))), cells))
        // NR beside LTE never counts as registered, so its carrier is checked too.
        val nsa = onB3 + RadioCell(Rat.NR, CellRole.SECONDARY, arfcn = 643296)
        assertEquals("n78", stand.forcing.strayBand(KeptSearches(listOf(Kept(Rat.NR, listOf(1), emptyList(), false))), nsa))
        assertNull(stand.forcing.strayBand(KeptSearches(listOf(Kept(Rat.NR, listOf(77), emptyList(), false))), nsa))
    }

    @Test
    fun aLockWithNoCellInSightIsTakenBackWhenThePhoneFindsNone() {
        var cells = onB3
        val stand = stand { cells }
        runBlocking { stand.forcing.lockBands(sim, Rat.LTE, listOf(3), known) }
        // No B20 cell visible; after the lock the phone is on 3G only.
        stand.radio.onSearch = { request ->
            if (request.any { it.rat == Rat.LTE && it.bands == listOf(20) }) cells = listOf(RadioCell(Rat.WCDMA, CellRole.PRIMARY, arfcn = 10612))
            Taken.YES
        }
        assertEquals(Remark(R.string.shizuku_blind_back), refusal { stand.forcing.lockBands(sim, Rat.LTE, listOf(20), known) })
        assertEquals(listOf(Search(Rat.LTE, listOf(3))), stand.radio.requests.last())
        assertEquals(listOf(3), stand.forcing.kept(sim).bands(Rat.LTE))
    }

    @Test
    fun aPhoneThatFallsTo3gWithBandsAloneGetsTheChannels() {
        var cells = onB3
        val stand = stand { cells }
        stand.radio.onSearch = { request ->
            // A radio that reads bands without channels as "no channel allowed".
            cells = if (request.any { it.rat == Rat.LTE && it.channels.isEmpty() }) listOf(RadioCell(Rat.WCDMA, CellRole.PRIMARY, arfcn = 10612)) else onB3
            Taken.YES
        }
        val notes = runBlocking { stand.forcing.lockBands(sim, Rat.LTE, listOf(3), known) }
        assertEquals(listOf(Remark(R.string.shizuku_fell_back)), notes)
        assertEquals(listOf(Search(Rat.LTE, listOf(3), listOf(1300))), stand.radio.requests.last())
        assertEquals("1", stand.memory.kept["wantsChannels.Maker.Model"])
    }

    // ── How long the phone is watched ──

    @Test
    fun aRadioWatchedOnceIsNotWaitedOutAgain() = runBlocking {
        val waits = ArrayList<Long>()
        val stand = stand(waits = waits)
        // Unknown radio: the first check is after 8 s. The phone stayed on LTE, which is remembered.
        stand.forcing.lockBands(sim, Rat.LTE, listOf(3, 7), known)
        assertEquals(listOf(8_000L), waits)
        assertEquals("1", stand.memory.kept["bandsAlone.Maker.Model"])
        // After that, a phone already where the lock wants it is done at the first reading.
        waits.clear()
        stand.forcing.lockBands(sim, Rat.LTE, listOf(3), known)
        assertEquals(listOf(1_500L), waits)
    }

    @Test
    fun aPhoneThatHasToMoveIsLookedAtUntilItHas() = runBlocking {
        val waits = ArrayList<Long>()
        var looks = 0
        val onB7 = listOf(RadioCell(Rat.LTE, CellRole.PRIMARY, arfcn = 3050, band = 7), RadioCell(Rat.LTE, CellRole.NEIGHBOUR, arfcn = 1300, band = 3))
        // On B3 with B7 visible; it moves after three checks.
        val stand = stand(waits = waits) { if (++looks > 4) onB7 else onB3 }
        stand.memory["bandsAlone.Maker.Model"] = "1"
        assertEquals(emptyList<Remark>(), stand.forcing.lockBands(sim, Rat.LTE, listOf(7), known))
        assertEquals(listOf(1_500L, 2_000L, 2_000L, 2_000L), waits)
        // One that never moves gets the same total as an unknown radio: 1.5 s + 9 × 2 s, against 8 s + 2 × 6 s.
        waits.clear()
        val still = stand(waits = waits)
        still.memory["bandsAlone.Maker.Model"] = "1"
        assertEquals(listOf(Remark(R.string.shizuku_band_lock_ignored, "LTE", "B3")), still.forcing.lockBands(sim, Rat.LTE, listOf(7), known))
        assertEquals(19_500L, waits.sum())
    }

    @Test
    fun aChannelLockAndASearchForACellAreNotWaitedOut() = runBlocking {
        val waits = ArrayList<Long>()
        val stand = stand(waits = waits)
        stand.forcing.lockChannel(sim, Rat.LTE, 1300, 3, pciAsked = false, known)
        assertEquals(listOf(1_500L), waits)
        // No B20 cell visible: the phone must find one, and is done when it has.
        waits.clear()
        var cells = onB3
        val searching = stand(waits = waits) { cells }
        searching.radio.onSearch = { request ->
            if (request.any { it.bands == listOf(20) }) cells = listOf(RadioCell(Rat.LTE, CellRole.PRIMARY, arfcn = 6300, band = 20))
            Taken.YES
        }
        assertEquals(emptyList<Remark>(), searching.forcing.lockBands(sim, Rat.LTE, listOf(20), known))
        assertEquals(listOf(1_500L), waits)
    }

    // ── Qualcomm ──

    @Test
    fun aQualcommRadioThatRefusesNewBandsIsLockedWithoutThem() = runBlocking {
        val stand = stand(qualcomm = true)
        stand.radio.onSearch = { request -> if (request.any { 103 in it.bands }) Taken.NO else Taken.YES }
        val notes = stand.forcing.lockBands(sim, Rat.LTE, listOf(3, 7, 103), known)
        assertEquals(listOf(Remark(R.string.shizuku_bands_left_out, listOf("B103"))), notes)
        assertEquals(listOf(3, 7), stand.forcing.kept(sim).bands(Rat.LTE))
    }

    @Test
    fun aQualcommRadioThatSwitchesOffWhatIsNotNamedIsToldEveryNetwork() = runBlocking {
        val stand = stand(qualcomm = true)
        stand.radio.held = listOf(Search(Rat.GSM, listOf(8, 9)), Search(Rat.WCDMA, listOf(1, 8)), Search(Rat.LTE, listOf(1, 3, 7)), Search(Rat.NR, listOf(78)))
        stand.forcing.lockBands(sim, Rat.LTE, listOf(3, 7), known)
        // The first request named only LTE, which dropped 2G, 3G and NR: now they are named beside the lock.
        assertEquals(listOf(Search(Rat.LTE, listOf(3, 7))), stand.radio.requests.first())
        assertEquals(
            listOf(Search(Rat.LTE, listOf(3, 7)), Search(Rat.NR, known.getValue(Rat.NR)), Search(Rat.GSM, listOf(8, 9, 10, 11, 12, 13)), Search(Rat.WCDMA, listOf(1, 2, 3, 4, 5, 8, 9, 19))),
            stand.radio.requests.last(),
        )
        assertEquals("1", stand.memory.kept["switchesOffUnnamed.Maker.Model"])
        // Only the lock is kept; the rest isn't one.
        assertEquals(listOf(Kept(Rat.LTE, listOf(3, 7), emptyList(), false)), stand.forcing.kept(sim).all)
    }

    @Test
    fun everyBandIsNamedInTheListThePhoneTakesAndThatIsRemembered() = runBlocking {
        val stand = stand(qualcomm = true)
        stand.memory["switchesOffUnnamed.Maker.Model"] = "1"
        // A radio that knows neither B103 nor n105.
        stand.radio.onSearch = { request -> if (request.any { 103 in it.bands || 105 in it.bands }) Taken.NO else Taken.YES }
        stand.forcing.lockBands(sim, Rat.GSM, listOf(900), known)
        val taken = stand.radio.requests.last()
        assertEquals(known.getValue(Rat.LTE) - 103, taken.first { it.rat == Rat.LTE }.bands)
        assertEquals(known.getValue(Rat.NR) - 105, taken.first { it.rat == Rat.NR }.bands)
        assertEquals("1", stand.memory.kept["firstList.Maker.Model.lte+nr"])
        // The next request starts there.
        stand.radio.requests.clear()
        stand.forcing.lockBands(sim, Rat.GSM, listOf(850), known)
        assertEquals(1, stand.radio.requests.size)
    }

    @Test
    fun anOldQualcommRadioHasItsListsWrittenOverBeforeARelease() = runBlocking {
        val stand = stand(qualcomm = true)
        stand.forcing.lockBands(sim, Rat.LTE, listOf(3), known)
        // It can't report what it holds.
        stand.radio.held = null
        stand.radio.requests.clear()
        val notes = stand.forcing.freeBands(sim, Rat.LTE, known)
        assertEquals(listOf(Search(Rat.LTE, listOf(1, 3, 7, 8, 20, 28, 38, 40)), Search(Rat.LTE, listOf(41, 66, 71, 103))), stand.radio.requests.first())
        assertEquals(emptyList<Search>(), stand.radio.requests.last())
        assertEquals(emptyList<Remark>(), notes)
        assertNull(stand.forcing.kept(sim).bands(Rat.LTE))
        // NR isn't overwritten (it holds at most eight bands): a remark says how to replace an old lock.
        stand.forcing.lockBands(sim, Rat.NR, listOf(78), known)
        assertEquals(listOf(Remark(R.string.shizuku_old_nr_bands, 8)), stand.forcing.freeBands(sim, Rat.NR, known))
        assertEquals(Remark(R.string.shizuku_nr_too_many, 8), refusal { stand.forcing.lockBands(sim, Rat.NR, (1..9).toList(), known) })
    }

    @Test
    fun aQualcommRadioThatKeepsItsLockAfterAReleaseIsNamedEveryBand() = runBlocking {
        val stand = stand(qualcomm = true)
        stand.radio.held = listOf(Search(Rat.GSM, listOf(8, 12)), Search(Rat.WCDMA, listOf(1)), Search(Rat.LTE, listOf(1, 3, 7)), Search(Rat.NR, listOf(78)))
        // It keeps what it is told, and "any" leaves it unchanged.
        stand.radio.keeps = false
        stand.radio.onSearch = { request ->
            if (request.isNotEmpty()) stand.radio.held = request + stand.radio.held!!.filter { old -> request.none { it.rat == old.rat } }
            Taken.YES
        }
        stand.forcing.lockBands(sim, Rat.LTE, listOf(3), known)
        stand.radio.requests.clear()
        val notes = stand.forcing.freeBands(sim, Rat.LTE, known)
        assertEquals(listOf(Remark(R.string.shizuku_named_every_band)), notes)
        assertEquals(listOf(emptyList(), listOf(Search(Rat.LTE, known.getValue(Rat.LTE))), emptyList()), stand.radio.requests)
    }

    // ── Qualcomm's radio interface and GSM 1800 ──

    /** What a Qualcomm modem holds after "anything": every band it has, GSM 1800 (12) first as its interface lists it. */
    private val capability = listOf(
        Search(Rat.GSM, listOf(12, 10, 9, 8, 13)),
        Search(Rat.WCDMA, listOf(1, 8)),
        Search(Rat.LTE, listOf(1, 3, 7, 8, 20, 28, 38, 40, 41, 66, 71)),
        Search(Rat.NR, listOf(1, 3, 28, 41, 77, 78)),
    )

    /** GSM as a list naming every band leaves it: 850, the three 900s and 1900, no 1800. */
    private val gsmWithout1800 = Search(Rat.GSM, listOf(10, 9, 8, 11, 13))

    /**
     * A Qualcomm radio interface: a list sets every RAT, those it leaves out to nothing, and GSM without 1800 (its GERAN
     * mapping has no DCS 1800); "anything" sets every band the modem has. [listsNr]: it reports NR at all.
     */
    private fun FakeRadio.likeQualcomm(listsNr: Boolean = true, anythingResets: Boolean = true) {
        keeps = false
        held = capability.filter { listsNr || it.rat != Rat.NR }
        onSearch = { request ->
            if (request.isNotEmpty()) {
                held = listOf(Rat.GSM, Rat.WCDMA, Rat.LTE, Rat.NR).mapNotNull { rat ->
                    val bands = request.filter { it.rat == rat }.flatMap { it.bands }.distinct().filter { rat != Rat.GSM || it != 12 }
                    Search(rat, bands).takeIf { bands.isNotEmpty() && (listsNr || rat != Rat.NR) }
                }
            } else if (anythingResets) {
                held = capability.filter { listsNr || it.rat != Rat.NR }
            }
            Taken.YES
        }
    }

    @Test
    fun anOldQualcommRadioIsOneThatCannotSayWhatItHolds() {
        // Asked once per SIM: the answer stays for the run.
        val old = stand(qualcomm = true).apply { radio.held = null }
        assertTrue(old.forcing.oldQualcomm(sim))
        old.radio.held = emptyList()
        assertTrue(old.forcing.oldQualcomm(sim))
        assertTrue(!stand(qualcomm = true).forcing.oldQualcomm(sim))
        assertTrue(!stand().apply { radio.held = null }.forcing.oldQualcomm(sim))
    }

    @Test
    fun gsmAndUmtsAreNamedTogetherOnQualcomm() = runBlocking {
        // One band mask in the modem holds both: a list with one alone leaves the other with no band. The lock goes
        // last, for radios that keep only the last entry.
        val stand = stand(qualcomm = true)
        stand.radio.held = null
        stand.forcing.lockBands(sim, Rat.WCDMA, listOf(1), known)
        assertEquals(listOf(Search(Rat.GSM, listOf(8, 9, 10, 11, 12, 13)), Search(Rat.WCDMA, listOf(1))), stand.radio.requests.last())
        // The release of either names both before "anything", the released one last.
        stand.radio.requests.clear()
        stand.forcing.freeBands(sim, Rat.WCDMA, known)
        assertEquals(listOf(Rat.GSM, Rat.WCDMA), stand.radio.requests.first().map { it.rat })
        assertEquals(emptyList<Search>(), stand.radio.requests.last())
    }

    @Test
    fun aReleaseOnQualcommIsAnythingAndBringsGsm1800Back() = runBlocking {
        val stand = stand(qualcomm = true)
        stand.radio.likeQualcomm()
        // The lock names every network beside it, and GSM comes out without 1800: that is said.
        val notes = stand.forcing.lockBands(sim, Rat.LTE, listOf(3), known)
        assertEquals(listOf(Remark(R.string.shizuku_gsm_1800_off)), notes)
        assertEquals("1", stand.memory.kept["switchesOffUnnamed.Maker.Model"])
        // Clear all: "anything" alone, which gives the modem every band back, 1800 too.
        stand.radio.requests.clear()
        assertEquals(emptyList<Remark>(), stand.forcing.freeAll(sim, known))
        assertEquals(listOf(emptyList<Search>()), stand.radio.requests)
        assertEquals(capability, stand.radio.held)
        assertEquals(KeptSearches.NONE, stand.forcing.kept(sim))
        // Releasing the one RAT locked is the same.
        stand.forcing.lockBands(sim, Rat.LTE, listOf(3), known)
        stand.radio.requests.clear()
        assertEquals(emptyList<Remark>(), stand.forcing.freeBands(sim, Rat.LTE, known))
        assertEquals(listOf(emptyList<Search>()), stand.radio.requests)
    }

    @Test
    fun aRadioThatNeverListsNrIsNotToldEveryBandAfterARelease() = runBlocking {
        val stand = stand(qualcomm = true)
        stand.radio.likeQualcomm(listsNr = false)
        stand.memory["switchesOffUnnamed.Maker.Model"] = "1"
        stand.forcing.lockBands(sim, Rat.LTE, listOf(3), known)
        stand.radio.requests.clear()
        // No NR in its answer before or after: that is no lost NR, and "anything" stays the last word.
        assertEquals(emptyList<Remark>(), stand.forcing.freeAll(sim, known))
        assertEquals(listOf(emptyList<Search>()), stand.radio.requests)
        assertTrue(GsmBands.DCS_1800 in stand.radio.held!!.first { it.rat == Rat.GSM }.bands)
    }

    @Test
    fun gsm1800IsNotSentToAQualcommRadioInALock() = runBlocking {
        val stand = stand(qualcomm = true)
        stand.radio.likeQualcomm()
        // Alone, it would leave the phone with no GSM at all.
        assertEquals(Remark(R.string.shizuku_gsm_1800_alone), refusal { stand.forcing.lockBands(sim, Rat.GSM, listOf(1800), known) })
        assertTrue(stand.radio.requests.isEmpty())
        // Beside other bands, it is left out and said so; the lock is what the radio holds.
        assertEquals(listOf(Remark(R.string.shizuku_gsm_1800_left_out, listOf("900"))), stand.forcing.lockBands(sim, Rat.GSM, listOf(900, 1800), known))
        assertEquals(listOf(900), stand.forcing.kept(sim).bands(Rat.GSM))
        assertTrue(stand.radio.requests.none { request -> request.any { it.rat == Rat.GSM && 12 in it.bands && it.bands.size < 4 } })
    }

    @Test
    fun aGsmListWithout1800LeftOnTheRadioShowsAsALock() = runBlocking {
        // Left by an every-band request whose record is gone (the app was reinstalled), or after the app's own release.
        for (record in listOf(null, KeptSearches.NONE.text())) {
            val stand = stand(qualcomm = true)
            stand.radio.likeQualcomm()
            stand.radio.held = listOf(gsmWithout1800) + capability.drop(1)
            record?.let { stand.memory["searches.sim1"] = it }
            assertEquals(listOf(Kept(Rat.GSM, listOf(850, 900, 1900), emptyList(), pinned = false)), stand.forcing.kept(sim).all)
            // Clear all gives 1800 back, and then nothing is held.
            assertEquals(emptyList<Remark>(), stand.forcing.freeAll(sim, known))
            assertEquals(listOf(emptyList<Search>()), stand.radio.requests)
            assertEquals(KeptSearches.NONE, stand.forcing.kept(sim))
        }
        // A Samsung radio lists bands of its own while unlocked: never taken for a lock.
        val samsung = stand(qualcomm = true, model = "samsung.SM-S936B")
        samsung.radio.held = listOf(gsmWithout1800) + capability.drop(1)
        assertEquals(KeptSearches.NONE, samsung.forcing.kept(sim))
        // Nor on a radio that, after a release, showed no 1800 at all.
        val without = stand(qualcomm = true)
        without.memory["unseen1800.Maker.Model"] = "1"
        without.radio.held = listOf(gsmWithout1800) + capability.drop(1)
        assertEquals(KeptSearches.NONE, without.forcing.kept(sim))
    }

    @Test
    fun aRadioWhoseAnythingKeepsItsListsSaysGsm1800StayedOff() = runBlocking {
        val stand = stand(qualcomm = true)
        stand.radio.likeQualcomm(anythingResets = false)
        stand.forcing.lockBands(sim, Rat.LTE, listOf(3), known)
        stand.radio.requests.clear()
        // "Anything" leaves the LTE lock: every band is named, and "anything" once more still leaves 1800 out.
        val notes = stand.forcing.freeAll(sim, known)
        assertEquals(Remark(R.string.shizuku_named_every_band), notes.first())
        assertEquals(Remark(R.string.shizuku_gsm_1800_stayed_off), notes.last())
        assertEquals(emptyList<Search>(), stand.radio.requests.first())
        assertEquals(emptyList<Search>(), stand.radio.requests.last())
        assertTrue(stand.radio.held!!.first { it.rat == Rat.LTE }.bands.size > 1)
        // From then on a list without 1800 is no lock there, and isn't said again; 1800 shows as off.
        assertEquals("1", stand.memory.kept["unseen1800.Maker.Model"])
        assertEquals(KeptSearches.NONE, stand.forcing.kept(sim))
        assertEquals(SearchForcing.Gsm1800.STAYS_OFF, stand.forcing.gsm1800(sim, stand.forcing.kept(sim)))
        stand.forcing.lockBands(sim, Rat.LTE, listOf(3), known)
        assertEquals(emptyList<Remark>(), stand.forcing.freeAll(sim, known).filter { it.text == R.string.shizuku_gsm_1800_stayed_off })
    }

    /**
     * A Qualcomm radio interface that sets only the masks a list names, GSM and UMTS sharing one, and leaves everything
     * as it is on "anything".
     */
    private fun FakeRadio.likeQualcommByMask() {
        keeps = false
        held = capability
        onSearch = { request ->
            val older = setOf(Rat.GSM, Rat.WCDMA)
            val named = request.map { it.rat }.toSet().let { if (it.any(older::contains)) it + older else it }
            held = listOf(Rat.GSM, Rat.WCDMA, Rat.LTE, Rat.NR).mapNotNull { rat ->
                if (rat !in named) held!!.firstOrNull { it.rat == rat }
                else request.filter { it.rat == rat }.flatMap { it.bands }.distinct().filter { rat != Rat.GSM || it != 12 }.ifEmpty { null }?.let { Search(rat, it) }
            }
            Taken.YES
        }
    }

    @Test
    fun anLteLockLeavesGsm1800OnWhereItsMaskIsNotNamed() = runBlocking {
        val stand = stand(qualcomm = true)
        stand.radio.likeQualcommByMask()
        // Stored by older versions from a GSM lock alone: ignored.
        stand.memory["namesEveryNetwork.Maker.Model"] = "1"
        assertEquals(SearchForcing.Gsm1800.AT_RISK, stand.forcing.gsm1800(sim, stand.forcing.kept(sim)))
        assertEquals(emptyList<Remark>(), stand.forcing.lockBands(sim, Rat.LTE, listOf(3), known))
        assertEquals(listOf(listOf(Search(Rat.LTE, listOf(3)))), stand.radio.requests)
        assertTrue(GsmBands.DCS_1800 in stand.radio.held!!.first { it.rat == Rat.GSM }.bands)
        stand.forcing.freeAll(sim, known)
        assertTrue(GsmBands.DCS_1800 in stand.radio.held!!.first { it.rat == Rat.GSM }.bands)
        // Nor does a GSM lock teach it: UMTS is named beside the lock, LTE and NR stay.
        stand.forcing.lockBands(sim, Rat.GSM, listOf(900), known)
        assertNull(stand.memory.kept["switchesOffUnnamed.Maker.Model"])
    }

    @Test
    fun a3gLostToAGsmListIsNamedAgainByARelease() = runBlocking {
        val stand = stand(qualcomm = true)
        stand.radio.likeQualcommByMask()
        stand.radio.held = listOf(gsmWithout1800) + capability.drop(2)
        stand.memory["unseen1800.Maker.Model"] = "1"
        stand.forcing.freeAll(sim, known)
        val held = stand.radio.held!!
        assertTrue(held.any { it.rat == Rat.WCDMA } && held.any { it.rat == Rat.GSM })
        // 2G lost the same way comes back too, if without 1800.
        stand.radio.held = capability.drop(1)
        stand.forcing.freeAll(sim, known)
        assertEquals(setOf(8, 9, 10, 11, 13), stand.radio.held!!.first { it.rat == Rat.GSM }.bands.toSet())
        assertEquals(SearchForcing.Gsm1800.STAYS_OFF, stand.forcing.gsm1800(sim, stand.forcing.kept(sim)))
    }

    @Test
    fun aModemThatLacks3gIsLeftOnAnythingAfterARelease() = runBlocking {
        // It resets on "anything" and has no 3G: a list naming every band would only take 1800 away again.
        val stand = stand(qualcomm = true)
        stand.radio.keeps = false
        val own = capability.filter { it.rat != Rat.WCDMA }
        stand.radio.held = listOf(gsmWithout1800) + own.drop(1)
        stand.radio.onSearch = { request ->
            if (request.isEmpty()) stand.radio.held = own
            Taken.YES
        }
        assertEquals(emptyList<Remark>(), stand.forcing.freeAll(sim, known))
        assertEquals(listOf(emptyList<Search>()), stand.radio.requests)
        // It gave 1800 back, so a lock is no risk there.
        assertNull(stand.forcing.gsm1800(sim, stand.forcing.kept(sim)))
    }

    // ── MediaTek ──

    @Test
    fun aMediatekRadioGetsTheBandsWithTheirChannels() = runBlocking {
        // Its radio turns the request into the modem's channel lock: bands alone would lock no channel.
        var cells = onB3
        val stand = stand(mediatek = true) { cells }
        stand.radio.onSearch = { request ->
            if (request.any { 3050 in it.channels }) cells = listOf(RadioCell(Rat.LTE, CellRole.PRIMARY, arfcn = 3050, band = 7))
            Taken.YES
        }
        val notes = stand.forcing.lockBands(sim, Rat.LTE, listOf(7), known)
        assertEquals(listOf(listOf(Search(Rat.LTE, listOf(7), listOf(3050)))), stand.radio.requests)
        assertEquals(listOf(Remark(R.string.shizuku_mtk_channels, "EARFCN", listOf(3050))), notes)
        assertEquals(listOf(7), stand.forcing.kept(sim).bands(Rat.LTE))
    }

    @Test
    fun aMediatekRadioThatDoesNotFollowTheLockGetsItTakenBack() {
        val memory = FakeMemory()
        val stand = stand(mediatek = true, memory = memory)
        // The phone stays on B3 with a B7 cell in sight, even after the radio restart.
        assertEquals(Remark(R.string.shizuku_mtk_lock_ignored, "LTE", "B3"), refusal { stand.forcing.lockBands(sim, Rat.LTE, listOf(7), known) })
        assertEquals(listOf(sim), stand.restarts)
        assertEquals(Search(Rat.LTE, listOf(7), listOf(3050)), stand.radio.requests.first().single())
        assertTrue(stand.radio.requests.last().none { it.rat == Rat.LTE && it.bands == listOf(7) })
        assertNull(stand.forcing.kept(sim).bands(Rat.LTE))
        // A later lock isn't sent at all on that firmware.
        val sent = stand.radio.requests.size
        assertEquals(Remark(R.string.shizuku_mtk_ignores_locks), refusal { stand.forcing.lockBands(sim, Rat.LTE, listOf(3), known) })
        assertEquals(sent, stand.radio.requests.size)
        // After a firmware update it is tried again.
        val updated = stand(mediatek = true, memory = memory, firmware = "build/2")
        runBlocking { updated.forcing.lockBands(sim, Rat.LTE, listOf(3), known) }
        assertEquals(listOf(Search(Rat.LTE, listOf(3), listOf(1300))), updated.radio.requests.last())
    }

    @Test
    fun aMediatekLockOnChannelsSeenOnlyBeforeIsNotHeldAgainstTheRadio() {
        // No cell of the band in sight: the phone may have stayed for want of one, so later locks still go out.
        val stand = stand(mediatek = true, remembered = { if (it == Rat.LTE) listOf(6300) else emptyList() })
        assertEquals(Remark(R.string.shizuku_mtk_lock_ignored, "LTE", "B3"), refusal { stand.forcing.lockBands(sim, Rat.LTE, listOf(20), known) })
        val sent = stand.radio.requests.size
        assertEquals(Remark(R.string.shizuku_mtk_lock_ignored, "LTE", "B3"), refusal { stand.forcing.lockBands(sim, Rat.LTE, listOf(20), known) })
        assertTrue(stand.radio.requests.size > sent)
    }

    @Test
    fun aMediatekRadioIsSentNothingWithoutAChannelOfTheBands() {
        val stand = stand(mediatek = true, remembered = { listOf(1300, 3050) })
        assertEquals(Remark(R.string.shizuku_mtk_needs_channel, "LTE", listOf("B20")), refusal { stand.forcing.lockBands(sim, Rat.LTE, listOf(20), known) })
        assertTrue(stand.radio.requests.isEmpty())
        assertNull(stand.forcing.kept(sim).bands(Rat.LTE))
    }

    @Test
    fun aMediatekRadioIsToldTheChannelsSeenOnTheNetworkBefore() = runBlocking {
        var cells = onB3
        val stand = stand(mediatek = true, remembered = { if (it == Rat.LTE) listOf(6300, 1300, 6400) else emptyList() }) { cells }
        stand.radio.onSearch = { request ->
            if (request.any { 6300 in it.channels }) cells = listOf(RadioCell(Rat.LTE, CellRole.PRIMARY, arfcn = 6300, band = 20))
            Taken.YES
        }
        assertEquals(listOf(Remark(R.string.shizuku_mtk_channels, "EARFCN", listOf(6300, 6400))), stand.forcing.lockBands(sim, Rat.LTE, listOf(20), known))
        assertEquals(listOf(Search(Rat.LTE, listOf(20), listOf(6300, 6400))), stand.radio.requests.last())
        assertTrue(stand.restarts.isEmpty())
    }

    @Test
    fun aMediatekRadioThatRefusesNrKeepsTheLocksOfBefore() {
        val stand = stand(mediatek = true, remembered = { if (it == Rat.NR) listOf(643296) else emptyList() })
        runBlocking { stand.forcing.lockBands(sim, Rat.LTE, listOf(3), known) }
        stand.radio.onSearch = { request -> if (request.any { it.rat == Rat.NR }) Taken.NO else Taken.YES }
        assertEquals(Remark(R.string.shizuku_mtk_no_nr_lock), refusal { stand.forcing.lockBands(sim, Rat.NR, listOf(78), known) })
        // Its radio switched the old lock off before refusing: it goes out again.
        assertEquals(listOf(Search(Rat.LTE, listOf(3), listOf(1300))), stand.radio.requests.last())
        assertEquals(listOf(3), stand.forcing.kept(sim).bands(Rat.LTE))
        assertNull(stand.forcing.kept(sim).bands(Rat.NR))
    }

    @Test
    fun aMediatekRadioIsRestartedAfterARelease() = runBlocking {
        val stand = stand(mediatek = true)
        stand.forcing.lockBands(sim, Rat.LTE, listOf(3), known)
        assertTrue(stand.restarts.isEmpty())
        assertEquals(listOf(Remark(R.string.shizuku_radio_restarted)), stand.forcing.freeBands(sim, Rat.LTE, known))
        assertEquals(listOf(sim), stand.restarts)
    }

    // ── Channels ──

    @Test
    fun locksAChannelInTheFormTheRadioTakes() = runBlocking {
        val stand = stand()
        stand.forcing.lockBands(sim, Rat.LTE, listOf(3, 7), known)
        // Band plus channel is refused; the channel alone is accepted.
        stand.radio.onSearch = { request -> if (request.any { it.channels.isNotEmpty() && it.bands.isNotEmpty() }) Taken.NO else Taken.YES }
        assertEquals(listOf(Remark(R.string.shizuku_cells_hint)), stand.forcing.lockChannel(sim, Rat.LTE, 1300, 3, pciAsked = true, known))
        // The LTE band lock waits in the background.
        assertEquals(listOf(Search(Rat.LTE, emptyList(), listOf(1300))), stand.radio.requests.last())
        assertEquals(listOf(1300), stand.forcing.kept(sim).channels(Rat.LTE))
        assertNull(stand.forcing.strayChannel(stand.forcing.kept(sim), onB3))
        // Once the channel is released, the band lock applies again.
        stand.radio.onSearch = { Taken.YES }
        stand.forcing.freeChannels(sim, known)
        assertEquals(listOf(Search(Rat.LTE, listOf(3, 7))), stand.radio.requests.last())
    }

    @Test
    fun aRadioWithNoChannelLocksGetsTheBand() = runBlocking {
        val stand = stand()
        stand.radio.onSearch = { request -> if (request.any { it.channels.isNotEmpty() }) Taken.NO else Taken.YES }
        assertEquals(listOf(Remark(R.string.shizuku_band_only, "n78")), stand.forcing.lockChannel(sim, Rat.NR, 643296, 78, pciAsked = false, known))
        assertEquals(listOf(78), stand.forcing.kept(sim).bands(Rat.NR))
        assertNull(stand.forcing.kept(sim).channels(Rat.NR))
    }

    @Test
    fun aQualcommModemIsSaidToKeepToTheBandOfAChannel() = runBlocking {
        // With or without a PCI: such a modem usually takes the channel for its band.
        val stand = stand(qualcomm = true)
        assertEquals(listOf(Remark(R.string.shizuku_cells_hint_qualcomm)), stand.forcing.lockChannel(sim, Rat.LTE, 1300, 3, pciAsked = false, known))
        assertEquals(listOf(Remark(R.string.shizuku_cells_hint_qualcomm)), stand.forcing.lockChannel(sim, Rat.LTE, 1300, 3, pciAsked = true, known))
    }

    private fun gsm(arfcn: Int, role: CellRole = CellRole.PRIMARY) = RadioCell(Rat.GSM, role, band = null, arfcn = arfcn)

    @Test
    fun gsmChannelsAreLockedBesideTheOtherLocksAndReleasedAlone() = runBlocking {
        val stand = stand { listOf(gsm(6), gsm(48, CellRole.NEIGHBOUR)) }
        stand.forcing.lockChannel(sim, Rat.LTE, 1300, 3, pciAsked = false, known)
        assertEquals(emptyList<Remark>(), stand.forcing.lockOlder(sim, Rat.GSM, listOf(6, 77), pcs1900 = false, known))
        val lte = Search(Rat.LTE, listOf(3), listOf(1300))
        assertEquals(listOf(Search(Rat.GSM, listOf(9, 10, 11), listOf(6, 77)), lte), stand.radio.requests.last())
        assertEquals(listOf(6, 77), stand.forcing.kept(sim).channels(Rat.GSM))
        // Another lock takes the place of the first; ARFCN 512–810 is 1800 or 1900.
        stand.forcing.lockOlder(sim, Rat.GSM, listOf(6, 700), pcs1900 = false, known)
        assertEquals(Search(Rat.GSM, listOf(9, 10, 11, 12), listOf(6, 700)), stand.radio.requests.last().first())
        stand.forcing.lockOlder(sim, Rat.GSM, listOf(6, 600), pcs1900 = true, known)
        assertEquals(Search(Rat.GSM, listOf(9, 10, 11, 13), listOf(6, 600)), stand.radio.requests.last().first())
        assertEquals(emptyList<Remark>(), stand.forcing.freeChannels(sim, known, setOf(Rat.GSM)))
        assertEquals(listOf(lte), stand.radio.requests.last())
        assertEquals(listOf(1300), stand.forcing.kept(sim).channels(Rat.LTE))
    }

    @Test
    fun olderChannelsTheRadioDropsAreTakenBackAndNotTriedAgain() = runBlocking {
        val stand = stand { listOf(gsm(48)) }
        stand.radio.keeps = false
        assertTrue(stand.forcing.locksOlder(Rat.WCDMA))
        assertEquals(Remark(R.string.shizuku_older_ignored, "3G"), refusal { stand.forcing.lockOlder(sim, Rat.WCDMA, listOf(10588), pcs1900 = false, known) })
        assertEquals(emptyList<Search>(), stand.radio.requests.last())
        assertEquals(KeptSearches.NONE, stand.forcing.kept(sim))
        assertFalse(stand.forcing.locksOlder(Rat.WCDMA))
        assertTrue(stand.forcing.locksOlder(Rat.GSM))
        // Refused before anything is sent; an update of the phone tries again.
        val sent = stand.radio.requests.size
        assertEquals(Remark(R.string.shizuku_older_ignored, "3G"), refusal { stand.forcing.lockOlder(sim, Rat.WCDMA, listOf(10588), pcs1900 = false, known) })
        assertEquals(sent, stand.radio.requests.size)
        assertTrue(stand(firmware = "build/2", memory = stand.memory).forcing.locksOlder(Rat.WCDMA))
    }

    @Test
    fun a3gBandLockTheRadioDropsIsTakenBack() = runBlocking {
        // As a Pixel's radio: yes to UMTS, and an old LTE channel in force instead.
        val stand = stand()
        stand.radio.keeps = false
        stand.radio.onSearch = { request -> Taken.YES.also { stand.radio.held = if (request.any { it.rat == Rat.WCDMA }) listOf(Search(Rat.LTE, listOf(3), listOf(1801))) else request } }
        assertEquals(Remark(R.string.shizuku_older_ignored, "3G"), refusal { stand.forcing.lockBands(sim, Rat.WCDMA, listOf(1), known) })
        assertEquals(emptyList<Search>(), stand.radio.held)
        assertEquals(KeptSearches.NONE, stand.forcing.kept(sim))
        // GSM bands, which it reports, stay.
        assertEquals(emptyList<Remark>(), stand.forcing.lockBands(sim, Rat.GSM, listOf(900), known))
        assertEquals(listOf(900), stand.forcing.kept(sim).bands(Rat.GSM))
    }

    @Test
    fun aGsmLockThePhoneDoesNotFollowIsTakenBack() = runBlocking {
        for (heard in listOf(true, false)) {
            val stand = stand { listOf(gsm(48)) + if (heard) listOf(gsm(6, CellRole.NEIGHBOUR)) else emptyList() }
            stand.radio.held = null
            assertEquals(Remark(R.string.shizuku_channel_ignored, "ARFCN 48"), refusal { stand.forcing.lockOlder(sim, Rat.GSM, listOf(6), pcs1900 = false, known) })
            assertEquals(emptyList<Search>(), stand.radio.requests.last())
            assertEquals(KeptSearches.NONE, stand.forcing.kept(sim))
            assertEquals(!heard, stand.forcing.locksOlder(Rat.GSM))
        }
        // On no cell: the channel may not be on air here, and the lock is what was asked for.
        val silent = stand { emptyList() }
        assertEquals(emptyList<Remark>(), silent.forcing.lockOlder(sim, Rat.GSM, listOf(6), pcs1900 = false, known))
    }

    @Test
    fun olderChannelsAreNotSentToAQualcommRadio() = runBlocking {
        val stand = stand(qualcomm = true) { listOf(gsm(48)) }
        assertFalse(stand.forcing.locksOlder(Rat.GSM))
        refusal { stand.forcing.lockOlder(sim, Rat.GSM, listOf(6), pcs1900 = false, known) }
        assertTrue(stand.radio.requests.isEmpty())
    }

    @Test
    fun aChannelLockThePhoneDoesNotFollowIsSaidSo() = runBlocking {
        val stand = stand()
        assertEquals(listOf(Remark(R.string.shizuku_channel_ignored, "EARFCN 1300")), stand.forcing.lockChannel(sim, Rat.LTE, 3050, 7, pciAsked = false, known))
    }

    @Test
    fun everythingIsLetGo() = runBlocking {
        val stand = stand()
        stand.forcing.lockBands(sim, Rat.LTE, listOf(3), known)
        stand.forcing.lockChannel(sim, Rat.LTE, 1300, 3, pciAsked = false, known)
        assertEquals(emptyList<Remark>(), stand.forcing.freeAll(sim, known))
        assertEquals(emptyList<Search>(), stand.radio.requests.last())
        assertEquals(KeptSearches.NONE, stand.forcing.kept(sim))
    }

    // ── Reboots ──

    private fun counted(radio: FakeRadio, memory: FakeMemory, qualcomm: Boolean, log: MutableList<String>, boot: () -> Int?) =
        SearchForcing(radio, memory, Phone(qualcomm, false, "Maker.Model"), sight = { _, _ -> onB3 }, restartRadio = { null }, log = { log += it }, pause = { }, boot = boot)

    @Test
    fun aLockFromBeforeARestartIsCheckedWithARadioThatSays() = runBlocking {
        var boot = 5
        val radio = FakeRadio()
        val log = ArrayList<String>()
        val forcing = counted(radio, FakeMemory(), qualcomm = false, log, boot = { boot })
        forcing.lockBands(sim, Rat.LTE, listOf(3, 7), known)
        assertEquals(listOf(3, 7), forcing.kept(sim).bands(Rat.LTE))
        // After a reboot the radio still holds the lock: it stays as recorded.
        boot = 6
        assertEquals(listOf(3, 7), forcing.kept(sim).bands(Rat.LTE))
        assertTrue(!forcing.uncertain(sim) && log.none { "started again" in it })
        // Another reboot, and the radio holds nothing: its word wins, and the lock stays forgotten.
        boot = 7
        radio.held = emptyList()
        assertNull(forcing.kept(sim).bands(Rat.LTE))
        assertTrue(log.any { "started again" in it })
        radio.held = listOf(Search(Rat.LTE, listOf(20)))
        assertNull(forcing.kept(sim).bands(Rat.LTE))
    }

    @Test
    fun aRadioThatCannotSayKeepsItsLockMarkedAsNotKnown() = runBlocking {
        var boot = 5
        val radio = FakeRadio().apply { held = null }
        val forcing = counted(radio, FakeMemory(), qualcomm = true, ArrayList(), boot = { boot })
        forcing.lockBands(sim, Rat.LTE, listOf(3, 7), known)
        assertTrue(!forcing.uncertain(sim))
        boot = 6
        assertEquals(listOf(3, 7), forcing.kept(sim).bands(Rat.LTE))
        assertTrue(forcing.uncertain(sim))
        // Set again after this boot: known again.
        forcing.lockBands(sim, Rat.LTE, listOf(3), known)
        assertTrue(!forcing.uncertain(sim))
    }

    @Test
    fun whatWasKeptBeforeStartsWereCountedIsTakenAsThisStarts() = runBlocking {
        var boot: Int? = null
        val radio = FakeRadio()
        val memory = FakeMemory()
        // Written by a version without the boot count.
        counted(radio, memory, qualcomm = false, ArrayList(), boot = { boot }).lockBands(sim, Rat.LTE, listOf(3, 7), known)
        boot = 9
        val forcing = counted(radio, memory, qualcomm = false, ArrayList(), boot = { boot })
        radio.held = emptyList()
        assertEquals(listOf(3, 7), forcing.kept(sim).bands(Rat.LTE))
        // From then on a reboot is noticed.
        boot = 10
        assertNull(forcing.kept(sim).bands(Rat.LTE))
    }

    @Test
    fun theWatchAfterALockIsWrittenDownLookByLook() = runBlocking {
        // On B3 with B7 visible; the phone moves to B7 only at the third check.
        val onB7 = listOf(RadioCell(Rat.LTE, CellRole.PRIMARY, arfcn = 3050, band = 7))
        var looks = 0
        val stand = stand(cells = { if (++looks < 4) onB3 else onB7 })
        stand.forcing.lockBands(sim, Rat.LTE, listOf(7), known)
        val watch = stand.log.filter { "look " in it || "watching" in it }
        // The watch plan, then each check with its time and the phone's cell.
        assertTrue(watch.toString(), watch.first().startsWith("SIM 1: the lock is out, watching where the phone goes — first look after 8.0 s, then every 6 s, 2 more at most"))
        assertEquals(3, watch.count { ", look " in it })
        assertTrue(watch.toString(), Regex("""SIM 1, look 1 at \+\d+\.\d s: not where the lock wants it — LTE B3 1300""").matches(watch[1]))
        assertTrue(watch.toString(), Regex("""SIM 1, look 3 at \+\d+\.\d s: nothing against the lock — LTE B7 3050""").matches(watch[3]))
    }

    @Test
    fun aPhoneLeftOnNoCellGetsItsBandsBack() {
        // Out of service after the lock and through every look: the lock is taken back, and the log says where the
        // phone was.
        var cells = onB3
        val stand = stand { cells }
        runBlocking { stand.forcing.lockBands(sim, Rat.LTE, listOf(3), known) }
        stand.radio.onSearch = { request ->
            if (request.any { it.bands == listOf(7) }) cells = emptyList()
            Taken.YES
        }
        assertEquals(Remark(R.string.shizuku_blind_back), refusal { stand.forcing.lockBands(sim, Rat.LTE, listOf(7), known) })
        assertTrue(stand.log.toString(), stand.log.any { Regex("""SIM 1, look 1 at \+\d+\.\d s: not where the lock wants it — on no cell""").matches(it) })
        assertEquals(listOf(Search(Rat.LTE, listOf(3))), stand.radio.requests.last())
        assertEquals(listOf(3), stand.forcing.kept(sim).bands(Rat.LTE))
    }

    @Test
    fun aPhoneSearchingForACellAfterALockIsWaitedFor() = runBlocking {
        val onB7 = listOf(RadioCell(Rat.LTE, CellRole.PRIMARY, arfcn = 3050, band = 7))
        var looks = 0
        val stand = stand(cells = { when (++looks) { 1 -> onB3; 2 -> emptyList(); else -> onB7 } })
        assertEquals(emptyList<Remark>(), stand.forcing.lockBands(sim, Rat.LTE, listOf(7), known))
        assertEquals(listOf(7), stand.forcing.kept(sim).bands(Rat.LTE))
    }
}
