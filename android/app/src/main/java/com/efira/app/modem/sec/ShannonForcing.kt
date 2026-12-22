package com.efira.app.modem.sec

import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import android.telephony.SubscriptionManager
import com.efira.app.R
import com.efira.app.modem.AndroidUsage
import com.efira.app.modem.BandFamily
import com.efira.app.modem.CellLock
import com.efira.app.modem.ClearSteps
import com.efira.app.modem.Forcing
import com.efira.app.modem.ForcingCommand
import com.efira.app.modem.ModemJournal
import com.efira.app.modem.NrMode
import com.efira.app.modem.PlmnLock
import com.efira.app.modem.Rat
import com.efira.app.modem.SimSlots
import com.efira.app.modem.UsageSetting
import com.efira.app.modem.qc.lteBandForEarfcn
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

/**
 * Forcing on a Shannon modem, scripted through its engineering menu ("Network Setting"). Every step opens the menu from
 * the top and picks lines by their text. The modem keeps all settings through a reboot. Verified on an Exynos 5400.
 *
 * - Bands: the "Multi Band Selection" lists; "Done" applies them ("Manual Mode"), "Reset" + "Done" returns to the
 *   modem's choice. Only changed lists are touched: "Reset" also empties the NR NSA list, whose sub-6 bands the menu
 *   cannot tick again.
 * - Technologies: GSM, UMTS and LTE by their band lists ([bandChanges] for LTE off), NR by "NR MODE SETTING".
 * - Cell locks: "Frequency Lock" forms, accepted only while idle and applied only at the modem's next start, so the
 *   modem alone is restarted after a change ([EngMenu.restartModem]; where telephony refuses, the next reboot applies
 *   it). "Freq Lock Reset" alone leaves channel and PCI in force, so LTE is released by the vendor RIL's request
 *   ([EngMenu.unlock]) and NR SA by writing the form's "nothing" ([releaseCell]). On a Pixel the NR SA lock is read
 *   and written in NV instead, where the form keeps it ([NvNrLock]: no typing, and taken in a connection too). Where
 *   the RIL has no lock request (an Exynos 5123), LTE locks a channel through NV ([NvChannelLock]), as do locks of
 *   several LTE channels on any Pixel; all applied by the same restart.
 * - GSM and 3G locks: on a Pixel through NV ([NvOlderLock]), with the band choice held to that technology ([lockOlder]).
 *   A SIM has one lock at a time, of any technology. A GSM lock is taken when the SIM's radio comes on, a 3G one set and
 *   released with the modem's restart.
 * - PLMN lock and usage setting: not in the menu; Android's own, set through the root helper ([EngMenu.chooseNetwork],
 *   [EngMenu.chooseUsage]). A new usage setting makes the SIM re-register (about 3 s without service).
 *
 * With [overPort] the menu goes over the modem's diagnostic port ([EngMenu]), for phones without the vendor's HAL. No
 * number can be typed there, so the menu's cell locks are neither set nor released; the rest works the same.
 *
 * A menu without "Multi Band Selection" (an Exynos 5300 on g5300 firmware of 2026, an Exynos 5123: "Band Selection" and
 * "Band Disable" instead) has its LTE and NR bands set through NV ([NvBands]) on a Pixel, taken when the NR mode is set
 * again ([adopt]); the LTE bands it has are those of "Band Disable" › "LTE Disable". Without NV it is read without bands
 * and technologies ([Forcing.bandsNote]). Its other sections work as above. The 5123's has no "NR MODE SETTING" and no
 * "Frequency Lock" either: the mode is set through "NR SETTING" ([NrSettingPage]), and bands are taken by a modem restart.
 * A menu with sections of other names ([whole]) is read the same way, its NR mode as not reported.
 */
class ShannonForcing(context: Context, overPort: () -> Boolean = { false }) {
    private val menu = EngMenu(context, overPort)
    private val channels = NvChannelLock(ShannonNv.of(context))
    private val nv = ShannonNv.of(context)
    private val nvBands = NvBands(nv)
    private val nvNr = NvNrLock(nv)
    private val nvMode = NvNrMode(nv)
    private val nvOlder = NvOlderLock(nv)
    private val firmware = nv.firmware
    private val usages = AndroidUsage(context)
    private val prefs = context.getSharedPreferences("modem_shannon", Context.MODE_PRIVATE)
    private val resolver = context.contentResolver
    private val subscriptions = context.getSystemService(SubscriptionManager::class.java)
    private val telephony = context.getSystemService(android.telephony.TelephonyManager::class.java)
    private val bandsUnknown = context.getString(R.string.modem_forcing_bands_menu)

    /**
     * Carries out [command] (null only reads) and returns the SIM's state and a failure message. [slot] is 0-based.
     * [hold]: more commands follow, so a modem restart this one needs is left to [settle], one for them all.
     */
    @Synchronized
    fun control(slot: Int, command: ForcingCommand?, hold: Boolean = false): Pair<Forcing?, String?> {
        var failure: String? = null
        nrKnown = null
        channelsKnown = null
        olderKnown = null
        restartDue = false
        radioDue = false
        networkNext = null
        if (command != null) watched++
        // What the command before read still holds only within a series of them.
        if (!series) {
            forget()
            if (command != null) cameFrom = null
        }
        series = false
        try {
            // A modem restarted after a lock answers nothing until it is up.
            awaitModem(slot)
            // The NV items come over another channel than the menu's pages: both are read at the same time.
            readLocks(slot)
            var was: String? = null
            if (command != null) {
                registeredIn(slot)?.let { cameFrom = it }
                try {
                    // The band page last, so that it is on the screen for a change of it.
                    if (command.locks() || command is ForcingCommand.Bands || command is ForcingCommand.Technologies || command is ForcingCommand.Choice) {
                        readMode(slot)
                        readBands(slot)
                    }
                    // The lock in force is the one the modem started with: note it before this command changes it.
                    if (command.locks()) {
                        was = signature(slot, lteRecord(slot), heldNr(slot)).also { startedWith(slot, it) }
                    }
                    if (command is ForcingCommand.Bands || command is ForcingCommand.Technologies || command is ForcingCommand.Mode || command is ForcingCommand.Choice) networkDue = true
                    apply(slot, command)
                } catch (error: IOException) {
                    failure = error.message ?: "the menu did not answer"
                    was = null
                }
            }
            // Right after a change the modem may be busy (network selection, the search after it) and leave the RIL's
            // request unanswered for seconds: retry. A failed read here would skip the restart that applies a release.
            val changed = command != null
            channelsKnown = null
            if (command != null) readLocks(slot, after = command)
            val (bands, mode) = settled(changed) { readBands(slot) to readMode(slot) }
            val (record, nr) = settled(changed) { lteRecord(slot) to heldNr(slot) }
            val held = signature(slot, record, nr)
            // A lock set or released applies only from the modem's next start, so restart it after reading its state
            // (it goes down 0.5 s after the request and answers again about 8 s later; the next command waits for it).
            var state = settled(changed) { state(slot, bands, mode, record, nr, held) }
            val due = restartDue || command != null && lockDue(slot, was, held, state.technologies)
            // Last, as the modem takes a network only a while after the bands ([NETWORK_AFTER_MS]).
            val network = networkNext
            if (network != null && failure == null) {
                try {
                    holdNetwork(slot, network)
                } catch (error: com.efira.app.modem.qc.RootFailure) {
                    throw error
                } catch (error: IOException) {
                    failure = error.message
                }
                state = state.copy(plmn = network(slot))
            } else if (networkDue && !hold && !due) {
                networkAgain(slot)
            }
            // In a series once, at its end: every "Done" drops it again.
            if (hold) modesDue = modesDue || command != null else if (command != null) keepModes(slot)
            // A reading in the middle of a series leaves the restart to its end too.
            if (hold || command == null) {
                if (restartDue) owedBands = true
                owed = held.takeIf { due || owedBands || command == null && owed != null }
                series = hold
                if (owed != null) return state to failure
            }
            if (due) {
                if (restartNow(slot)) {
                    noteStarted(slot, held)
                    return state.copy(lockPending = false) to failure
                }
                if (restartDue && failure == null) failure = "the bands are stored, but the modem takes them only at its next start"
            }
            // A GSM lock is read as the SIM's radio comes on; a restart does that too.
            if (radioDue) {
                try {
                    cycleRadio(slot)
                } catch (error: IOException) {
                    failure = failure ?: "the GSM lock is stored and taken when the SIM's radio next comes on; turning it off and on failed: ${error.message}"
                }
            }
            series = hold
            return state to failure
        } catch (error: IOException) {
            return null to (failure ?: error.message ?: "the menu did not answer")
        } finally {
            if (!series) forget()
            menu.close()
        }
    }

    /** [keepModes] is due at the end of a series ([settle]). */
    private var modesDue = false

    /** More commands follow the last one ([control]'s hold): what it read last holds for them. */
    private var series = false

    /** Drops what was read of the modem, which others may change between commands. */
    private fun forget() {
        nv.forget()
        bandsSeen = null
        modeSeen = null
    }

    /** The locks ([signature]) that wait for the restart [control] held back; null when none does. */
    private var owed: String? = null

    /** [owed] for bands the modem takes at its start only, whatever its locks. */
    private var owedBands = false

    /**
     * Whether the modem must restart for its locks: [was], before the command (null: it changes none), and [held], after
     * it. A lock of a technology that is off is in nobody's way: the restart that ends it waits until that technology is on
     * again ("later_"), and falls away when the lock is set again.
     */
    private fun lockDue(slot: Int, was: String?, held: String, technologies: Set<Rat>): Boolean {
        val started = startedWith(slot, held)
        val later = prefs.getBoolean("later_$slot", false)
        if (was == null && !later && owed == null) return false
        if (started == held) {
            if (later) prefs.edit().remove("later_$slot").apply()
            return !later && was != null && held != was
        }
        val due = lockInWay(started, held, technologies)
        if (!due && !later) {
            prefs.edit().putBoolean("later_$slot", true).apply()
            ModemJournal.add("Cell lock released with its technology off: the modem restarts for it once that is on", slot)
        }
        return due
    }

    /** The restart held back by [control]. False when nothing waits for one, or telephony won't restart the modem. */
    @Synchronized
    fun settle(slot: Int): Boolean {
        series = false
        // The modes as the last command left them.
        if (modesDue) {
            modesDue = false
            keepModes(slot)
        }
        forget()
        owedBands = false
        val held = owed ?: run {
            if (networkDue) networkAgain(slot)
            return false
        }
        owed = null
        if (!restartNow(slot)) return false
        noteStarted(slot, held)
        return true
    }

    /**
     * Has the NV items of the SIM's locks and of the NR modes read together (each read of its own costs a root shell)
     * while the menu is used ([ShannonNv.aheadMeanwhile]). [after] a command only what it may have changed is read
     * again: the vendor's lock is kept in these items too, and a "Done" on the bands drops a lock.
     */
    private fun readLocks(slot: Int, after: ForcingCommand? = null) {
        if (!ShannonNv.pixel) return
        val lte = NvChannelLock.names(slot)?.toList().orEmpty()
        val nr = NvNrLock.Names.of(slot)
        val older = NvOlderLock.Names.of(slot)?.all.orEmpty()
        val locks = lte + nr?.all.orEmpty() + older
        val choice = NvNrMode.all + bandItems(slot)
        val stale = when {
            after == null -> (locks + choice).filterNot(nv::knows)
            after is ForcingCommand.LockCellOf || !older.all(nv::knows) || nvOlder.held(slot)?.any == true -> locks + choice
            // No GSM or 3G lock before, so none now.
            after.locks() || !locks.all(nv::knows) || !channels.held(slot)?.first.isNullOrEmpty() || nvNr.held(slot)?.lock != null -> lte + listOfNotNull(nr?.arfcn, nr?.pci) + choice
            after is ForcingCommand.LockPlmn || after == ForcingCommand.ReleasePlmn || after is ForcingCommand.Usage -> emptyList()
            after is ForcingCommand.Mode -> NvNrMode.all
            else -> choice
        }
        if (stale.isNotEmpty()) nv.aheadMeanwhile(stale)
    }

    /** The NV items of the band choice, on a menu without the band page ([bandless]). */
    private fun bandItems(slot: Int): List<String> = if (bandless) NvBands.names(slot)?.every.orEmpty() else emptyList()

    /** The menu read last has no band page. */
    private var bandless = false

    /**
     * Runs [read], retrying for [SETTLE_MS] while the modem doesn't answer if [changed] (on an Exynos 5400 the lock
     * read after [ForcingCommand.ClearAll] goes unanswered while SIM 1 searches for its network).
     */
    private fun <T> settled(changed: Boolean, read: () -> T): T {
        if (!changed) return read()
        val until = SystemClock.elapsedRealtime() + SETTLE_MS
        while (true) {
            try {
                return read()
            } catch (failure: com.efira.app.modem.qc.RootFailure) {
                throw failure
            } catch (failure: NoMenu) {
                // No such menu on this phone: retrying won't help.
                throw failure
            } catch (failure: IOException) {
                if (SystemClock.elapsedRealtime() >= until) throw failure
                Thread.sleep(SETTLE_STEP_MS)
            }
        }
    }

    /** True if the command sets or releases a cell lock, which the modem applies only at its next start. */
    private fun ForcingCommand.locks(): Boolean = this is ForcingCommand.LockCells || this is ForcingCommand.LockNrCell ||
        this == ForcingCommand.ReleaseCells || this == ForcingCommand.ReleaseNrCell || this is ForcingCommand.ClearAll ||
        this is ForcingCommand.LockCellOf || this is ForcingCommand.ReleaseCellOf

    fun shutdown() = menu.shutdown()

    // ── Manual menu access ────────────────────────────────────────────────
    // Shares the menu with forcing, hence the same lock.

    @Synchronized
    fun engOpen(part: Int): EngScreen {
        awaitModem(0)
        return menu.openPart(part)
    }

    @Synchronized
    fun engSelect(number: Int): EngScreen = menu.select(number)

    @Synchronized
    fun engBack(): EngScreen = menu.back()

    @Synchronized
    fun engText(text: String): EngScreen = menu.type(text)

    @Synchronized
    fun engScreen(): EngScreen = menu.current()

    @Synchronized
    fun engClose() = menu.close()

    /** The menu's parts that can be opened now ([EngMenu.parts]). */
    fun engParts(): List<Int> = menu.parts()

    /** True while only lines with a key can be picked (the menu over the diagnostic port). */
    fun engKeysOnly(): Boolean = !menu.canType

    /**
     * Restarts the modem alone on request (telephony's modem reboot; the phone stays up) and waits until its
     * menu answers. Held locks apply after it. False when telephony won't restart it.
     */
    @Synchronized
    fun restartModem(
        slot: Int,
        onStage: (com.efira.app.modem.qc.QualcommSource.RestartStage) -> Unit = {},
    ): Boolean {
        nrKnown = null
        channelsKnown = null
        olderKnown = null
        try {
            awaitModem(slot)
            onStage(com.efira.app.modem.qc.QualcommSource.RestartStage.RESTARTING)
            if (!restartNow(slot)) return false
            onStage(com.efira.app.modem.qc.QualcommSource.RestartStage.WAITING_MODEM)
            awaitModem(slot)
            runCatching { noteStarted(slot, signature(slot, lteRecord(slot), heldNr(slot))) }
            return true
        } finally {
            menu.close()
        }
    }

    /** Turns the SIM's radio off for 2 s and back on; falls back to `AT+CFUN=4/1` on Pixel without the menu. */
    @Synchronized
    fun cycleRadio(slot: Int) {
        val sub = runCatching { subscription(slot) }.getOrNull()
        if (sub != null) {
            try {
                menu.radio(false, sub)
                try {
                    Thread.sleep(2_000)
                } finally {
                    menu.radio(true, sub)
                }
                return
            } catch (_: NoMenu) {
                if (!ShannonNv.pixel) throw NoMenu(NO_MENU)
            }
        }
        if (!ShannonNv.pixel) throw IOException("no SIM in slot ${slot + 1}")
        if (!nv.cycleRadio()) throw IOException("AT+CFUN cycle failed")
    }

    /** Set by a step of the current command that the modem takes only at its next start ([adopt]). */
    private var restartDue = false

    /** elapsedRealtime of the last restart request; 0 if none, or the modem is up since. */
    @Volatile
    private var restartedAt = 0L

    /**
     * Tells the modem to restart (the phone stays up; the reply comes at once, the modem goes down after it). Held
     * locks apply from then, so all noted start states are cleared ([startedWith] notes each SIM's next reading; the
     * caller notes its own). A lock on one SIM also changes the other's record ([lteLock]).
     */
    private fun restartNow(slot: Int): Boolean {
        menu.close()
        val networks = heldNetworks()
        if (!menu.restartModem(slot)) {
            // Where telephony refuses, the firmware's own restart (a Pixel's).
            if (!ShannonNv.pixel || !nv.resetModem()) return false
            ModemJournal.add("Modem restart: telephony refused, so through AT+GOOGCPRESET", slot)
        }
        restartedAt = SystemClock.elapsedRealtime()
        owed = null
        networkDue = false
        forget()
        prefs.edit().apply { for (key in prefs.all.keys) if (key.startsWith("started_") || key.startsWith("later_")) remove(key) }.apply()
        networksAfterRestart(networks)
        return true
    }

    /**
     * Waits for a just-restarted modem: it answers as before for 0.5 s, then neither the RIL nor the menu answers until
     * it is up, about 8 s on an Exynos 5400. Returns at once if it wasn't restarted, or long enough ago.
     */
    private fun awaitModem(slot: Int) {
        val since = restartedAt
        if (since == 0L) return
        val until = since + RESTART_WINDOW_MS
        val down = since + RESTART_DOWN_MS - SystemClock.elapsedRealtime()
        if (down > 0) Thread.sleep(down)
        while (SystemClock.elapsedRealtime() < until) {
            val up = try {
                menu.lock(slot, RESTART_PROBE_MS)
                menu.answers()
            } catch (failure: com.efira.app.modem.qc.RootFailure) {
                throw failure
            } catch (_: IOException) {
                false
            }
            if (up) break
            Thread.sleep(RESTART_STEP_MS)
        }
        restartedAt = 0L
    }

    // ── What the menu shows ───────────────────────────────────────────────
    // Every step starts from the menu's top: a screen read before a change may be stale (a notice line the modem adds
    // or removes shifts every line below it).

    /** "Multi Band Selection": whether manual mode is on, and each technology's bands. */
    private class Bands(val manual: Boolean, val lists: Map<BandFamily, Set<Int>>)

    /**
     * [named]: chosen by name, though it may be the operator's own ([byDefault], asked for only where it is shown);
     * [atStart]: setting the mode again does not make the modem reload its bands, only its next start does ([adopt]).
     */
    private class Mode(val mode: NrMode?, val off: Boolean, val named: Boolean, val text: String, val atStart: Boolean = mode == null && !off, own: () -> Boolean = { false }) {
        val byDefault: Boolean by lazy(LazyThreadSafetyMode.NONE) { !named || own() }
    }

    private fun section(slot: Int, label: String): EngScreen = onScreen(slot, label) ?: titled(slot, label, menu.pick(menu.open(slot), label, page = true))

    /** A section's page, while the menu shows it. */
    private class Shown(val slot: Int, val label: String, val page: EngScreen, val step: Int)

    /** The page [titled] opened last. */
    private var shown: Shown? = null

    private fun onScreen(slot: Int, label: String): EngScreen? = shown?.takeIf { it.slot == slot && it.label == label && it.step == menu.steps }?.page

    /**
     * [page], opened by [label], or that page opened again: right after a change the modem may still draw a screen of
     * before, which then comes in its place. A page carries its section's name in its title.
     */
    private fun titled(slot: Int, label: String, page: EngScreen): EngScreen {
        var now = menu.settled(page) { it.has(label) }
        for (attempt in 1..PAGE_TRIES) {
            if (now.has(label)) break
            Thread.sleep(PAGE_STEP_MS)
            now = menu.settled(menu.pick(menu.open(slot), label, page = true)) { it.has(label) }
        }
        shown = Shown(slot, label, now, menu.steps).takeIf { now.has(label) }
        return now
    }

    /** What a page said, good while nothing changed since ([EngMenu.changes]). */
    private class Seen<T>(val slot: Int, val change: Int, val value: T)

    private var bandsSeen: Seen<Bands?>? = null
    private var modeSeen: Seen<Mode>? = null

    private fun <T> Seen<T>?.holds(slot: Int): Boolean = this != null && this.slot == slot && change == menu.changes

    /**
     * Whether [top] ("Network Setting") is drawn whole, for a menu that lacks a section the app looks for: one drawn only
     * in part lacks it too, but comes out longer when opened again.
     */
    private fun whole(slot: Int, top: EngScreen): Boolean {
        val drawn = sections(top)
        if (drawn in wholeMenus) return true
        if (drawn.size < 2) return false
        Thread.sleep(WHOLE_PAGE_MS)
        return (sections(menu.open(slot)) == drawn).also { if (it) wholeMenus += drawn }
    }

    /** The menus [whole] found whole in this run, by their sections. */
    private val wholeMenus = HashSet<List<String>>()

    /** Null on a menu without "Multi Band Selection" ([noBandPage], [whole]); its band pages are journaled once a run. */
    private fun readBands(slot: Int): Bands? {
        bandsSeen?.let { if (it.holds(slot)) return it.value }
        val bands = onScreen(slot, BANDS_PAGE)?.let(::bandsOf) ?: bandPage(slot)
        bandless = bands == null
        bandsSeen = Seen(slot, menu.changes, bands)
        return bands
    }

    private fun bandsOf(page: EngScreen) = Bands(page.has("Manual Mode : ON"), parseLists(page))

    private fun bandPage(slot: Int): Bands? {
        val top = menu.open(slot)
        if (noBandPage(top) || top.item(BANDS_PAGE) == null && whole(slot, top)) {
            noteBandPages(slot, top)
            return null
        }
        return bandsOf(titled(slot, BANDS_PAGE, menu.pick(top, BANDS_PAGE, page = true)))
    }

    /** SIMs whose band pages ([bandPages]) were journaled in this run. */
    private val bandPagesNoted = HashSet<Int>()

    /**
     * Journals the first screen of each of [top]'s band pages, for a menu whose bands the app can't set yet. Only
     * pages are opened: a line inside them may apply a choice when picked.
     */
    private fun noteBandPages(slot: Int, top: EngScreen) {
        if (!bandPagesNoted.add(slot)) return
        val pages = bandPages(top)
        val named = if (pages.isEmpty()) "no band page" else "band pages " + pages.joinToString { "«$it»" }
        ModemJournal.add("Engineering menu: no «$BANDS_PAGE», $named on $top", slot)
        // Where the NR mode is not in its usual section, the setting pages too: one of them may hold it.
        val nrPages = if (top.item(MODE_PAGE) == null) sections(top).filter { it.endsWith("SETTING", ignoreCase = true) } else emptyList()
        for (label in pages + nrPages) {
            val page = try {
                menu.pick(menu.open(slot), label).toString()
            } catch (failure: com.efira.app.modem.qc.RootFailure) {
                throw failure
            } catch (failure: IOException) {
                "nothing (${failure.message})"
            }
            ModemJournal.add("Engineering menu: «$label» shows $page", slot)
        }
    }

    private fun readMode(slot: Int): Mode {
        modeSeen?.let { if (it.holds(slot)) return it.value }
        return modePage(slot).also { modeSeen = Seen(slot, menu.changes, it) }
    }

    private fun modePage(slot: Int): Mode {
        val top = menu.open(slot)
        if (NrSettingPage.on(top)) return readOptions(slot, titled(slot, NrSettingPage.SECTION, menu.pick(top, NrSettingPage.SECTION, page = true)))
        if (top.item(MODE_PAGE) == null && whole(slot, top)) return noMode()
        return modeOf(slot, titled(slot, MODE_PAGE, menu.pick(top, MODE_PAGE, page = true)))
    }

    private fun modeOf(slot: Int, screen: EngScreen): Mode {
        // "NR: NSA(0x1)", then "NR mode is Default(user)" or "NR mode is Manual".
        val value = screen.lines.firstOrNull { it.text.startsWith("NR:") }?.text?.substringAfter(':')?.trim().orEmpty()
        val name = value.substringBefore('(').trim().uppercase()
        val mode = when (name) {
            "NSA" -> NrMode.NSA
            "SA" -> NrMode.SA
            "SA+NSA", "NSA+SA" -> NrMode.BOTH
            else -> null
        }
        val named = !screen.lines.any { it.text.contains("mode is Default", ignoreCase = true) }
        // The page calls both SIMs' modes manual once either's is ([NvNrMode]).
        return Mode(mode, name.startsWith("DISABLE"), named, value) { ShannonNv.pixel && ownMode(slot) == true }
    }

    /** [NvNrMode.keep] after a change, before a restart could lose the modes. */
    private fun keepModes(slot: Int) {
        if (!ShannonNv.pixel) return
        try {
            nvMode.keep()
        } catch (failure: com.efira.app.modem.qc.RootFailure) {
            throw failure
        } catch (failure: IOException) {
            ModemJournal.add("NR mode: ${failure.message}", slot)
        }
    }

    /** [NvNrMode.own], null as well when the modem doesn't answer. */
    private fun ownMode(slot: Int): Boolean? = try {
        nvMode.own(slot)
    } catch (failure: com.efira.app.modem.qc.RootFailure) {
        throw failure
    } catch (_: IOException) {
        null
    }

    /** The NR mode of a menu that doesn't say it. */
    private fun noMode() = Mode(null, off = false, named = false, text = "Not reported", atStart = true)

    /** The mode as "NR SETTING" ([page]) holds it. The page names no default: that is the mode before the app's change. */
    private fun readOptions(slot: Int, page: EngScreen): Mode {
        val value = NrSettingPage.value(page) ?: run {
            ModemJournal.add("Engineering menu: no NR mode on $page", slot)
            return noMode()
        }
        val off = value == NrSettingPage.OFF
        val own = ownOptions(slot, value)
        return Mode(NrSettingPage.mode(value), off, own != null && own != value, if (off) "Disable" else "ENDC 0x%02X".format(value), atStart = true)
    }

    /** The lists under "Default Setting:" / "Current Setting:" ("SA :  1  2  3", more lines, "WCDMA :  I_2100 …"). */
    private fun parseLists(screen: EngScreen): Map<BandFamily, Set<Int>> = parseLists(screen.lines.map { it.text })

    // ── Changes ───────────────────────────────────────────────────────────

    /**
     * Carries out [command]. The current bands and NR mode are read lazily, only by commands that need them (each menu
     * step takes about 50 ms and starts from the top), always before anything changes.
     */
    private fun apply(slot: Int, command: ForcingCommand) {
        val read by lazy(LazyThreadSafetyMode.NONE) { readBands(slot) }
        // Commands that change bands need the band page; the others go on without it.
        val before by lazy(LazyThreadSafetyMode.NONE) { read ?: throw IOException(NO_BAND_PAGE) }
        val mode by lazy(LazyThreadSafetyMode.NONE) { readMode(slot) }
        val defaults by lazy(LazyThreadSafetyMode.NONE) { read?.let { defaults(slot) ?: it.lists }.orEmpty() }
        val current by lazy(LazyThreadSafetyMode.NONE) { if (before.manual) before.lists else defaults }
        // The bands once a GSM or 3G lock, if held, is let go together with the band choice it made.
        fun freed(): Bands? {
            if (olderHeld(slot)?.any != true) return read
            releaseCell(slot, defaults, mode, read)
            return readBands(slot)
        }
        when (command) {
            is ForcingCommand.Choice -> {
                choose(slot, command, before, defaults, mode)
                networkNext = command.network
            }
            is ForcingCommand.Technologies -> {
                if (read == null) {
                    val over = overOlder(slot)
                    nvTechnologies(slot, command.technologies, mode)
                    if (over) rememberNv(slot)
                    return
                }
                choose(slot, ForcingCommand.Choice(command.technologies, emptyMap(), null), before, defaults, mode)
            }
            is ForcingCommand.Bands -> {
                if (read == null) return nvSetBands(slot, command.family, command.bands, mode)
                setBands(slot, mapOf(command.family to command.bands), defaults, mode)
            }
            is ForcingCommand.Mode -> setMode(slot, command.mode)
            is ForcingCommand.LockCells -> {
                val over = freed()
                val wanted = (listOf(command.earfcn) + command.more).distinct()
                if (wanted.size > 1) {
                    lockChannels(slot, wanted)
                } else {
                    // Without a record a lock could be neither confirmed nor released.
                    if (lteRecord(slot) == null) throw IOException("this modem does not report its LTE cell lock, so the app sets none")
                    // The modem keeps one lock: channels locked through NV go first.
                    if (heldChannels(slot).channels != null) releaseChannels(slot)
                    // NV holds channels only: a PCI asked for is left out.
                    if (lteByNv) channels.lock(slot, wanted) else lockCell(slot, nr = false, command.earfcn, command.pcis.firstOrNull(), over, defaults)
                }
            }
            is ForcingCommand.LockNrCell -> lockCell(slot, nr = true, command.arfcn, command.pci, freed(), defaults)
            // The modem holds one lock at a time (the last "Done" wins), so either release clears it.
            ForcingCommand.ReleaseCells, ForcingCommand.ReleaseNrCell, is ForcingCommand.ReleaseCellOf -> releaseCell(slot, defaults, mode, read)
            is ForcingCommand.LockCellOf -> lockOlder(slot, command, defaults, mode, read)
            is ForcingCommand.BlockGsm, is ForcingCommand.BlockLte -> throw IOException("this modem has no list of cells or channels to avoid")
            // Not in the menu: Android's network selection, through telephony.
            is ForcingCommand.LockPlmn -> {
                // Not registered there (another operator's network, out of range): the choice stays, and limited
                // service on that network is what such a lock is for. A failure only if Android dropped it.
                holdNetwork(slot, command)
            }
            ForcingCommand.ReleasePlmn -> automaticNetwork(slot)
            is ForcingCommand.Usage -> setUsage(slot, command.usage)
            is ForcingCommand.Aggregation -> throw IOException("Shannon: the menu has no aggregation switch")
            is ForcingCommand.ClearAll -> {
                // Every step is tried (a held NR cell lock, for one, cannot be released over the diagnostic port), and
                // every refusal reported together.
                val steps = ClearSteps()
                steps.run("Cell lock") { releaseCell(slot, null, mode, read) }
                var nvCleared = false
                steps.run("Bands") {
                    // Set as soon as NV is written back, so a failed menu step after it still leads to adopt().
                    nvCleared = read == null && nvClear(slot)
                    // The release changed the state: read it again.
                    if (readBands(slot)?.manual == true) automaticBands(slot)
                }
                steps.run("NR mode") {
                    val modeNow = readMode(slot)
                    if (nvCleared && (modeNow.byDefault || modeNow.atStart)) adopt(slot, modeNow)
                    if (modeNow.named) resetMode(slot)
                }
                steps.run("PLMN lock") { if (network(slot)?.manual == true) automaticNetwork(slot) }
                if (command.state.usageForced) command.state.usageBefore?.let { before -> steps.run("Usage setting") { setUsage(slot, before) } }
                steps.failure()?.let { throw IOException(it) }
            }
        }
    }

    /** Whether the SIM has a GSM or 3G lock; a choice of the user's over it is not undone by its release. */
    private fun overOlder(slot: Int): Boolean {
        val over = olderHeld(slot)?.any == true
        if (over) prefs.edit().remove("prelock_$slot").apply()
        return over
    }

    /**
     * Technologies, bands and NR mode with one "Done": GSM, UMTS and LTE by their band lists (empty: off; re-enabled: the
     * modem's own bands), NR by its mode. [before], [mode]: as they were.
     */
    private fun choose(slot: Int, command: ForcingCommand.Choice, before: Bands, defaults: Map<BandFamily, Set<Int>>, mode: Mode) {
        val current = if (before.manual) before.lists else defaults
        val nrOn = Rat.NR in command.technologies
        val wanted = HashMap<BandFamily, Set<Int>>()
        for (family in BY_LISTS) {
            wanted[family] = if (RATS[family] in command.technologies) command.bands[family] ?: current[family].orEmpty().ifEmpty { defaults[family].orEmpty() } else emptySet()
        }
        if (wanted.values.all { it.isEmpty() } && !nrOn) throw IOException("nothing would be left to use")
        if (nrOn) for (family in listOf(BandFamily.NR_SA, BandFamily.NR_NSA)) command.bands[family]?.let { wanted[family] = it }
        // The NR NSA list was emptied with LTE (see setBands): restore the modem's own along with LTE.
        if (current[BandFamily.LTE].isNullOrEmpty() && !wanted[BandFamily.LTE].isNullOrEmpty() && current[BandFamily.NR_NSA].isNullOrEmpty()) {
            wanted.getOrPut(BandFamily.NR_NSA) { defaults[BandFamily.NR_NSA].orEmpty() }
        }
        val changed = wanted.filter { (family, bands) -> bands != current[family].orEmpty() }
        val check = {
            overOlder(slot)
            // An LTE lock writes "LTE, all bands", with numbers the list has no line for: LTE stays on under it.
            if (Rat.LTE !in command.technologies && heldLte(slot) != null) throw IOException("the LTE cell lock keeps LTE on; release it first")
        }
        if (changed.isNotEmpty()) setBands(slot, changed, defaults, null, check = check) else check()
        // "Done" set the mode from the NR lines: SA with LTE off.
        when {
            !nrOn -> if (!readMode(slot).off) setMode(slot, null)
            command.mode != null -> if (readMode(slot).mode != command.mode) setMode(slot, command.mode)
            mode.off -> resetMode(slot)
            else -> restoreMode(slot, mode)
        }
        leaveNsa(slot, command.technologies)
    }

    /**
     * Ticks exactly [wanted] in the "Multi Band Selection" lists and applies with "Done", or returns to the modem's own
     * choice when the result equals it. "Done" also sets the NR mode from the NR lines, so the previous [mode] is
     * restored (null: left to the caller). [check] runs right before "Done", when nothing is changed yet, as it may have to wait
     * for the NV items ([readLocks]). Throws with the modem's message when it refuses.
     */
    private fun setBands(slot: Int, wanted: Map<BandFamily, Set<Int>>, defaults: Map<BandFamily, Set<Int>>, mode: Mode?, force: Boolean = false, check: () -> Unit = {}) {
        var screen = section(slot, "Multi Band Selection")
        val manual = screen.has("Manual Mode : ON")
        val now = if (manual) parseLists(screen) else defaults
        // No LTE band with the NR NSA line ticked is refused ("NSA should be set with LTE"): see bandChanges.
        val changes = bandChanges(wanted, now)
        val result = LISTED.associateWith { changes[it] ?: now[it].orEmpty() }
        val nsaOwn = changes[BandFamily.NR_NSA].let { it == null || it == defaults[BandFamily.NR_NSA].orEmpty() }
        if (!force && nsaOwn && LISTED.all { result[it] == defaults[it].orEmpty() }) {
            if (manual) automaticBands(slot)
            return
        }
        // The NR NSA list shows its sub-6 bands only in manual mode (a menu quirk). If they must change and are
        // missing, apply the current bands first, then the rest with one "Done". To be emptied they need no ticks.
        if (!manual && !changes[BandFamily.NR_NSA].isNullOrEmpty()) {
            setBands(slot, mapOf(BandFamily.LTE to now[BandFamily.LTE].orEmpty()), defaults, mode, force = true, check = check)
            setBands(slot, changes, defaults, mode)
            return
        }
        // Per changed list: the bands it should end with, and those it offers.
        val asked = HashMap<BandFamily, Pair<Set<Int>, Set<Int>>>()
        for ((family, bands) in changes) {
            // A list is known by its "set ALL".
            var list = menu.settled(menu.pick(screen, MENU_NAMES.getValue(family), page = true)) { it.item("set ALL") != null }
            val offered = list.lines.mapNotNull { line -> bandNumber(family, line.label)?.let { band -> band } }.toSet()
            asked[family] = (bands intersect offered) to offered
            fun line(band: Int) = list.lines.firstOrNull { bandNumber(family, it.label) == band }
            val ticked = list.lines.filter { it.checked == true }.mapNotNull { bandNumber(family, it.label) }.toSet()
            val untick = ticked - bands
            val tick = (bands intersect offered) - ticked
            if (untick.isEmpty() && tick.isEmpty()) {
                // Outside manual mode the sub-6 bands are held unseen, and a list only looked at keeps its line ticked: a
                // tick set and taken off again unticks it. The modem may still list its sub-6 bands afterwards ([state]).
                if (family == BandFamily.NR_NSA && !manual) {
                    list.lines.firstOrNull { bandNumber(family, it.label) != null }?.let { line ->
                        menu.select(line, quiet = FLIP_QUIET_MS)
                        menu.select(line)
                    }
                }
                screen = menu.settled(menu.back()) { it.has(BANDS_PAGE) }
                continue
            }
            if (!bands.all { it in offered }) throw IOException("the ${MENU_NAMES[family]} list has no ${(bands - offered).sorted().joinToString(", ")}")
            // Most bands wanted: tick all, then untick the rest.
            val flips = if (bands.size * 2 > offered.size && tick.size > 1) {
                list = pickAll(list)
                (offered - bands).filter { line(it)?.checked == true }
            } else {
                (untick + tick).toList()
            }
            // The lines stay where they are, so only the last flip's page has to be waited out.
            val lines = flips.mapNotNull(::line)
            lines.forEachIndexed { index, line -> list = menu.select(line, quiet = FLIP_QUIET_MS.takeIf { index < lines.lastIndex }) }
            fun ticks(page: EngScreen) = page.lines.filter { it.checked == true }.mapNotNull { bandNumber(family, it.label) }.toSet()
            list = menu.settled(list) { ticks(it) == bands intersect offered }
            // The modem may hold a band twice (NR NSA's list in its two halves): a pick takes off one of them.
            repeat(FLIP_AGAIN) {
                val now = ticks(list)
                val wrong = (now - bands) + ((bands intersect offered) - now)
                wrong.mapNotNull(::line).forEach { line -> list = menu.select(line) }
            }
            if (ticks(list) != bands intersect offered) throw IOException("the ${MENU_NAMES[family]} list did not take the bands")
            screen = menu.settled(menu.back()) { it.has(BANDS_PAGE) }
        }
        check()
        done(slot, screen) { page ->
            val lists = parseLists(page)
            // Bands with no line in the menu stay in a list whatever is ticked.
            page.has("Manual Mode : ON") && asked.all { (family, list) -> lists[family].orEmpty() intersect list.second == list.first }
        }
        // Forced: the first of two "Done".
        if (!force && mode != null) restoreMode(slot, mode)
    }

    /**
     * Picks "Done" on [screen] and waits until the band page reads as [taken]. The modem may answer it with a notice only,
     * or draw nothing, though it took the choice, so the page is opened again rather than waited for. Throws when it
     * neither answered nor took the choice, and with its words when it refused.
     */
    private fun done(slot: Int, screen: EngScreen, taken: (EngScreen) -> Boolean) {
        val answer = menu.pick(screen, "Done", until = BANDS_PAGE, waitMs = DONE_ANSWER_MS)
        // It sets the NR mode as well.
        nv.forget(NvNrMode.all)
        choseAt = SystemClock.elapsedRealtime()
        // "Manual Band Setting Failed" and the reason, instead of the page.
        if (answer.has("Failed")) throw IOException(answer.lines.filterNot { it.text.startsWith("Notice!") }.joinToString(" ") { it.text.trim() })
        val until = SystemClock.elapsedRealtime() + DONE_TAKEN_MS
        while (true) {
            shown = null
            val page = try {
                section(slot, BANDS_PAGE)
            } catch (failure: com.efira.app.modem.qc.RootFailure) {
                throw failure
            } catch (_: IOException) {
                null
            }
            if (page != null && taken(page)) {
                bandsSeen = Seen(slot, menu.changes, bandsOf(page))
                return
            }
            if (SystemClock.elapsedRealtime() >= until) {
                if (answer.stale) throw IOException("the modem did not take the bands")
                return
            }
            Thread.sleep(DONE_STEP_MS)
        }
    }

    // ── Bands through NV ──────────────────────────────────────────────────

    /**
     * A menu without the band page, on a Pixel: the NV choice ([NvBands]) and the LTE, NR and WCDMA bands the modem
     * has ([nr] empty: NR's lists are left out; [wcdma] null: WCDMA is).
     */
    private class NvView(val choice: NvBands.Choice, lte: Set<Int>, nr: Set<Int>, wcdma: Set<Int>?) {
        /** Every band of each list: the modem's own choice. */
        val own: Map<BandFamily, Set<Int>> = buildMap {
            put(BandFamily.LTE, lte)
            if (nr.isNotEmpty()) {
                put(BandFamily.NR_SA, nr)
                if (choice.hasNsa) put(BandFamily.NR_NSA, nr)
            }
            if (choice.gsm != null) put(BandFamily.GSM, GSM_ALL)
            if (choice.hasWcdma && wcdma != null) put(BandFamily.WCDMA, wcdma)
        }

        /** The lists, whether or not the manual mode's technologies leave them out. */
        val lists: Map<BandFamily, Set<Int>> = buildMap {
            put(BandFamily.LTE, choice.lte ?: lte)
            if (nr.isNotEmpty()) {
                put(BandFamily.NR_SA, choice.sa?.takeIf { choice.manual != false } ?: nr)
                if (choice.hasNsa) put(BandFamily.NR_NSA, choice.nsa ?: nr)
            }
            choice.gsm?.let { put(BandFamily.GSM, it) }
            own[BandFamily.WCDMA]?.let { all -> put(BandFamily.WCDMA, choice.wcdma ?: all) }
        }

        /** The lists in force. */
        val now: Map<BandFamily, Set<Int>> = lists.mapValues { (family, bands) -> if (family in choice.barred) emptySet() else bands }

        /** What NV holds for [family]; null: no choice of its own. */
        fun held(family: BandFamily): Set<Int>? = when (family) {
            BandFamily.LTE -> choice.lte
            BandFamily.NR_SA -> choice.sa
            BandFamily.NR_NSA -> choice.nsa
            BandFamily.GSM -> choice.gsm
            BandFamily.WCDMA -> choice.wcdma
            else -> null
        }
    }

    /** The NV choice of the SIM in [slot]; null off a Pixel, or where the firmware lacks the items or the LTE list. */
    private fun nvView(slot: Int): NvView? {
        if (!ShannonNv.pixel) return null
        return try {
            val choice = nvBands.read(slot) ?: return null
            val lte = (menuBands(slot, "Band Disable", "LTE Disable", BandFamily.LTE) ?: menuBands(slot, "Band Selection", "NR/LTE", BandFamily.LTE) ?: run {
                ModemJournal.add("Bands through NV: no LTE list in «Band Disable» › «LTE Disable» nor «Band Selection» › «NR/LTE»", slot)
                return null
            }) - NvBands.LTE_NONE
            // The modem's NR list where it has one, else the NR lines of a band page (opening it picks nothing).
            val nr = choice.supported.ifEmpty { menuBands(slot, "Band Selection", "NR/LTE", BandFamily.NR_SA).orEmpty() }
            if (nr.isEmpty()) ModemJournal.add("Bands through NV: no NR band list, NR's left out", slot)
            val wcdma = if (choice.hasWcdma) menuBands(slot, "Band Disable", "WCDMA Disable", BandFamily.WCDMA)?.minus(NvBands.WCDMA_INNER) else null
            ModemJournal.add(
                "Bands through NV: LTE ${choice.lte?.sorted() ?: "own"} of ${lte.sorted()}, NR SA ${choice.sa?.sorted() ?: "own"}, " +
                    "NSA ${if (choice.hasNsa) choice.nsa?.sorted() ?: "own" else "-"} of ${nr.sorted()}, GSM ${choice.gsm?.sorted() ?: "-"}, WCDMA ${if (choice.hasWcdma) choice.wcdma?.sorted() ?: "own" else "-"}, manual mode ${choice.manual ?: "-"}",
                slot,
            )
            NvView(choice, lte, nr, wcdma)
        } catch (failure: com.efira.app.modem.qc.RootFailure) {
            throw failure
        } catch (failure: IOException) {
            ModemJournal.add("Bands through NV not read: ${failure.message}", slot)
            null
        }
    }

    /**
     * The bands of [section] › [page] ("Band Disable" › "LTE Disable", "Band Selection" › "NR/LTE"), the modem's own
     * (opening the pages changes nothing; picking a band there would). Of a page of both, LTE and NR take only their own
     * lines. Kept per firmware.
     */
    private fun menuBands(slot: Int, section: String, page: String, family: BandFamily): Set<Int>? {
        val key = "nv_${family.name.lowercase()}_$firmware"
        prefs.getString(key, null)?.let { saved -> runCatching { JSONArray(saved) }.getOrNull()?.let { list -> return (0 until list.length()).map { list.optInt(it) }.toSet() } }
        val parent = menu.open(slot).item(section)?.let { menu.select(it) } ?: return null
        val list = parent.item(page)?.let { menu.select(it) }
        val mixed = section == "Band Selection"
        val bands = list?.lines.orEmpty().filter { it.checked != null }.mapNotNull {
            when {
                family == BandFamily.NR_SA -> NvBands.nrBand(it.label)
                family == BandFamily.LTE && mixed -> NvBands.lteBand(it.label)
                else -> bandNumber(family, it.label)
            }
        }.toSet()
        if (bands.isEmpty()) {
            if (bandListsNoted.add("$slot $section $page ${family.name}")) ModemJournal.add("Engineering menu: no ${family.title} bands in «$section» › «$page»: ${list ?: parent}", slot)
            return null
        }
        prefs.edit().putString(key, JSONArray(bands.sorted()).toString()).apply()
        return bands
    }

    /** The band lists of [menuBands] journaled as missing in this run. */
    private val bandListsNoted = HashSet<String>()

    /** Sets [family] to [bands] through NV (all of them: the modem's own choice) and has the modem take it. */
    private fun nvSetBands(slot: Int, family: BandFamily, bands: Set<Int>, mode: Mode) {
        val view = nvView(slot) ?: throw IOException(NO_BAND_PAGE)
        val own = view.own[family] ?: throw IOException("this modem's ${family.title} bands are not set here")
        if (!own.containsAll(bands)) throw IOException("the modem has no ${family.title} ${(bands - own).sorted().joinToString(", ")}")
        if (family == BandFamily.LTE && bands.isEmpty() && heldLte(slot) != null) throw IOException("the LTE cell lock keeps LTE on; release it first")
        nvWrite(slot, view, mapOf(family to bands))
        adopt(slot, mode)
    }

    /**
     * Writes [changes] over the lists in force; true if NV changed (the caller has the modem take it). A choice of NR SA
     * bands or of technologies needs the modem's manual mode ([NvBands]), which takes every list from NV: they are all
     * written whole then, as the menu's "Done" does on an Exynos 5400.
     */
    private fun nvWrite(slot: Int, view: NvView, changes: Map<BandFamily, Set<Int>>): Boolean {
        val wanted = view.lists + changes
        fun chosen(family: BandFamily) = family in view.own && wanted[family] != view.own[family]
        val lteOff = wanted[BandFamily.LTE].orEmpty().isEmpty()
        val manual = view.choice.manual != null &&
            (chosen(BandFamily.NR_SA) || chosen(BandFamily.WCDMA) || chosen(BandFamily.GSM) || lteOff || view.choice.manual && view.own.keys.any(::chosen))
        var changed = false
        for ((family, own) in view.own) {
            // NR NSA is anchored on LTE: without it the menu leaves its list out.
            val bands = wanted.getValue(family).takeIf { (manual || it != own) && !(family == BandFamily.NR_NSA && lteOff) }
            val held = view.held(family)
            // Every band named is no choice either, but the app's own writing is taken back.
            if (held == bands || bands == null && (held == null || held == own) && !nvBands.written(slot, view.choice, family)) continue
            nvBands.set(slot, view.choice, family, bands, own)
            changed = true
        }
        val with = BY_LISTS.filterTo(HashSet()) { wanted[it]?.isNotEmpty() ?: true }
        return nvBands.setManual(slot, view.choice, with.takeIf { manual }) || changed
    }

    /**
     * GSM, WCDMA and LTE on (the modem's own bands) or off through NV (LTE: band [NvBands.LTE_NONE] alone), NR by its
     * mode.
     */
    private fun nvTechnologies(slot: Int, technologies: Set<Rat>, mode: Mode) {
        val view = nvView(slot) ?: throw IOException(NO_BAND_PAGE)
        val nr = Rat.NR in technologies
        val families = BY_LISTS.filter { it in view.own }
        if (families.none { RATS[it] in technologies } && !nr) throw IOException("nothing would be left to use")
        if (Rat.LTE !in technologies && heldLte(slot) != null) throw IOException("the LTE cell lock keeps LTE on; release it first")
        val changed = nvWrite(slot, view, families.associateWith { family ->
            if (RATS[family] in technologies) view.lists[family].orEmpty().ifEmpty { view.own.getValue(family) } else emptySet()
        })
        if (changed && mode.atStart) adopt(slot, mode)
        when {
            nr && mode.off -> resetMode(slot)
            !nr && !mode.off -> setMode(slot, null)
            changed && !mode.atStart -> adopt(slot, mode)
        }
        leaveNsa(slot, technologies)
    }

    /** NR without LTE has nothing to use in the NSA mode, which is anchored on LTE: SA then. */
    private fun leaveNsa(slot: Int, technologies: Set<Rat>) {
        if (Rat.NR in technologies && Rat.LTE !in technologies && readMode(slot).mode == NrMode.NSA) setMode(slot, NrMode.SA)
    }

    /** Puts every NV list back to the modem's own choice; true if one changed (the caller has the modem take it). */
    private fun nvClear(slot: Int): Boolean {
        val view = nvView(slot) ?: return false
        return nvWrite(slot, view, view.own)
    }

    /**
     * Saves the band choice before the menu's LTE lock on a menu without the band page: the lock's "Done" leaves LTE
     * alone in the modem's manual mode ([NvBands]), and its release keeps it so.
     */
    private fun rememberNv(slot: Int) {
        val view = nvView(slot) ?: return
        val saved = JSONObject()
        for ((family, bands) in view.lists) if (bands != view.own[family]) saved.put(family.name, JSONArray(bands.sorted()))
        prefs.edit().putString("prelock_nv_$slot", saved.toString()).apply()
    }

    /** Puts the choice of [rememberNv] back, or the modem's own where none was saved; the restart after a release takes it. */
    private fun restoreNv(slot: Int) {
        val saved = prefs.getString("prelock_nv_$slot", null)?.let { runCatching { JSONObject(it) }.getOrNull() }
        val view = nvView(slot) ?: return
        // Nothing saved: only what such a lock leaves is taken back, not another choice.
        if (saved == null && BandFamily.NR_SA !in view.choice.barred) return
        val lists = view.own.mapValues { (family, own) -> saved?.optJSONArray(family.name)?.let { list -> (0 until list.length()).map { list.optInt(it) }.toSet() } ?: own }
        nvWrite(slot, view, lists)
        prefs.edit().remove("prelock_nv_$slot").apply()
    }

    /**
     * Has the modem take band NV just written: setting the NR mode in the menu, even to the one in force, reloads its
     * band choice. A mode the app can't name is left alone, and "NR SETTING" is not known to reload it: the modem is
     * restarted instead, once the command is done ([control]).
     */
    private fun adopt(slot: Int, mode: Mode) {
        if (mode.atStart) restartDue = true else setMode(slot, mode.mode)
    }

    private fun pickAll(list: EngScreen): EngScreen {
        val all = list.lines.firstOrNull { it.label.equals("set ALL", ignoreCase = true) } ?: throw IOException("no «set ALL» in «${list.title}»")
        return menu.select(all)
    }

    /** "Reset", "Done": the modem chooses bands and technologies itself again. */
    private fun automaticBands(slot: Int) {
        val screen = menu.pick(section(slot, "Multi Band Selection"), "Reset")
        done(slot, screen) { !it.has("Manual Mode : ON") }
    }

    /** Sets the NR mode; null turns NR off. */
    private fun setMode(slot: Int, mode: NrMode?) {
        val top = menu.open(slot)
        if (NrSettingPage.on(top)) return setOptions(slot, NrSettingPage.options(mode))
        val page = menu.pick(menu.pick(top, MODE_PAGE, page = true), mode?.let(MODE_NAMES::getValue) ?: "Disable")
        nv.forget(NvNrMode.all)
        modeTaken(slot, page) { if (mode == null) it.off else it.mode == mode }
    }

    /**
     * Waits until the mode page shows the choice just picked ([taken]), from [first] on: it is mostly drawn 0.4 s after
     * the pick with the new mode, but may come at once and again later.
     */
    private fun modeTaken(slot: Int, first: EngScreen, taken: (Mode) -> Boolean) {
        val until = SystemClock.elapsedRealtime() + MODE_TAKEN_MS
        var page = first
        while (true) {
            val mode = if (page.has(MODE_PAGE)) modeOf(slot, page) else null
            if (mode != null && taken(mode)) {
                choseAt = SystemClock.elapsedRealtime()
                modeSeen = Seen(slot, menu.changes, mode)
                return
            }
            if (SystemClock.elapsedRealtime() >= until) return
            Thread.sleep(MODE_STEP_MS)
            page = menu.current()
        }
    }

    /** Returns the NR mode to the modem's own; turns NR back on where it is off. */
    private fun resetMode(slot: Int) {
        val top = menu.open(slot)
        if (NrSettingPage.on(top)) {
            // No line for it: the mode before the app's first change, or option 3 where that is unknown.
            return setOptions(slot, ownOptions(slot, options(slot)) ?: NrSettingPage.NSA)
        }
        val screen = menu.pick(top, MODE_PAGE, page = true)
        val page = menu.select(screen.lines.firstOrNull { it.label.startsWith("Reset", ignoreCase = true) } ?: throw IOException("no NR mode «Reset»"))
        nv.forget(NvNrMode.all)
        modeTaken(slot, page) { !it.named }
    }

    /**
     * Restores the NR mode from before "Done" set it from the NR lines. Its default follows the bands (NSA while the
     * modem chooses them, SA+NSA in manual mode), so the previous mode is set by name.
     */
    private fun restoreMode(slot: Int, before: Mode) {
        val after = readMode(slot)
        if (after.text == before.text) return
        if (before.off || before.mode != null) setMode(slot, before.mode) else resetMode(slot)
    }

    // ── The NR mode through "NR SETTING" ──────────────────────────────────

    /** Always from a page opened again: the options change a moment after a pick, on a page already shown. */
    private fun options(slot: Int): Int {
        shown = null
        val page = section(slot, NrSettingPage.SECTION)
        return NrSettingPage.value(page) ?: throw IOException("the menu does not say its NR mode")
    }

    /**
     * Sets the deployment options ([NrSettingPage]) to [wanted], a line at a time. Two together may be beyond the page:
     * then through their NV item ([storeOptions]), and if that fails too, back to the options of before.
     */
    private fun setOptions(slot: Int, wanted: Int) {
        val start = options(slot)
        if (start == wanted) return
        val own = ownOptions(slot, start) ?: start
        var value = start
        try {
            NrSettingPage.reach(start, wanted) { now, option -> pickOption(slot, now, option).also { value = it } }
            if (value != wanted) value = storeOptions(slot, value, wanted)
            if (value != wanted) {
                if (value != start && start.countOneBits() <= 1) value = pickOption(slot, value, start)
                throw IOException(if (wanted.countOneBits() > 1) "this modem takes NSA or SA, not both together" else "the modem did not take the NR mode")
            }
        } finally {
            noteOptions(slot, own, value)
        }
        keepOptions()
    }

    /** Picks the line of [option] and returns the options after it, waiting for them to differ from [before]. */
    private fun pickOption(slot: Int, before: Int, option: Int): Int {
        val page = section(slot, NrSettingPage.SECTION)
        val line = NrSettingPage.line(page, option) ?: run {
            ModemJournal.add("Engineering menu: no NR option 0x%02X on $page".format(option), slot)
            throw IOException("the menu has no line for this NR mode")
        }
        menu.select(line, quiet = OPTION_QUIET_MS)
        nv.forget(NvNrMode.all)
        repeat(OPTION_READS) {
            val now = options(slot)
            if (now != before) return now
            Thread.sleep(OPTION_STEP_MS)
        }
        return before
    }

    /**
     * Sets [wanted] through the options' NV item and restarts the modem, which reads it at its start. Only where the
     * item holds the page's [value]; put back when the page doesn't show [wanted] after it. Returns the options then.
     */
    private fun storeOptions(slot: Int, value: Int, wanted: Int): Int {
        val name = NrSettingPage.item(slot)
        if (name == null || !ShannonNv.pixel) return value
        val items = nv.read(listOf(name, NrSettingPage.MANUAL))
        val held = items[name]?.elements?.firstOrNull()
        val manual = items[NrSettingPage.MANUAL]?.elements?.firstOrNull()?.takeIf { it.isNotEmpty() }
        if (held == null || held.isEmpty() || ShannonNv.numberOf(held) != value.toLong()) return value
        fun write(options: Int, keep: ByteArray?): Boolean {
            val result = nv.write(listOfNotNull(NvWrite(name, 0, ShannonNv.bytesOf(options.toLong(), held.size)), keep?.let { NvWrite(NrSettingPage.MANUAL, 0, it) }))
            return result.failed.isEmpty() && result.absent.isEmpty()
        }
        if (!write(wanted, manual?.let { ShannonNv.bytesOf(1, it.size) }) || !restartNow(slot)) {
            write(value, manual)
            return value
        }
        awaitModem(slot)
        // This start took the bands written before it as well.
        restartDue = false
        val now = settled(true) { options(slot) }
        ModemJournal.add("NR mode through NV: 0x%02X, the menu shows 0x%02X".format(wanted, now), slot)
        if (now != wanted) write(now, manual)
        return now
    }

    /**
     * Keeps the options over the modem's restarts ([NrSettingPage.MANUAL]) while the app has changed a SIM's, and puts
     * the item back once it has changed neither's.
     */
    private fun keepOptions() {
        if (!ShannonNv.pixel) return
        val changed = prefs.contains("options_0") || prefs.contains("options_1")
        try {
            val held = nv.read(listOf(NrSettingPage.MANUAL))[NrSettingPage.MANUAL]?.elements?.firstOrNull()?.takeIf { it.isNotEmpty() } ?: return
            val wanted = (if (changed) ShannonNv.bytesOf(1, held.size) else nv.original(NrSettingPage.MANUAL, 0)) ?: return
            if (!held.contentEquals(wanted)) nv.write(listOf(NvWrite(NrSettingPage.MANUAL, 0, wanted)))
        } catch (failure: com.efira.app.modem.qc.RootFailure) {
            throw failure
        } catch (failure: IOException) {
            ModemJournal.add("NR mode: not kept over a modem restart (${failure.message})", slot = -1)
        }
    }

    /**
     * The options before the app's first change, while those it set last ([now]) are still in force; null when it
     * changed none, or something else did since.
     */
    private fun ownOptions(slot: Int, now: Int): Int? {
        val saved = prefs.getString("options_$slot", null)?.split('/')?.mapNotNull { it.toIntOrNull() } ?: return null
        return saved.takeIf { it.size == 2 && it[1] == now }?.first()
    }

    private fun noteOptions(slot: Int, own: Int, now: Int) {
        prefs.edit().apply { if (own == now) remove("options_$slot") else putString("options_$slot", "$own/$now") }.apply()
    }

    /**
     * Fills "LTE Cell Locking" / "NR SA Cell Locking" with band, channel and PCI (null: whole channel). The modem then
     * keeps to that technology alone (an LTE lock makes the band choice "LTE, all bands"), so the previous choice is
     * saved for the release. [before] null: a menu without the band page, with no band choice to save or narrow.
     */
    private fun lockCell(slot: Int, nr: Boolean, channel: Int, pci: Int?, before: Bands?, defaults: Map<BandFamily, Set<Int>>) {
        val band = if (nr) {
            com.efira.app.modem.qc.nrBandForArfcn(channel.toLong(), defaults[BandFamily.NR_SA].orEmpty()) ?: throw IOException("NR-ARFCN $channel is in no NR band")
        } else {
            lteBandForEarfcn(channel) ?: throw IOException("EARFCN $channel is in no LTE band")
        }
        val free = heldLte(slot) == null && heldNr(slot) == null
        if (before == null && free) rememberNv(slot)
        // The field keeps the previous lock's PCI: for a whole channel write the form's "none".
        val none = if (nr) NR_NO_PCI else LTE_NO_PCI
        if (nr && nvNrHeld(slot) != null) {
            nvNr.lock(slot, channel, pci)
            nrKnown = null
        } else {
            writeLock(slot, nr, band, channel.toString() to channel.toString(), pci?.let { "$it" to "$it" } ?: none)
        }
        // Without the band page an NR SA lock holds in idle only ([keepToBand]).
        if (before == null) return
        // Bands to restore: those before the first lock. Over an existing lock (whose bands it set) nothing new is
        // saved; over a lock this app didn't set, the modem's own choice.
        if (free || prefs.getString("prelock_$slot", null) == null) rememberBands(slot, before.takeIf { free }, defaults)
        if (nr) keepToBand(slot, band, defaults)
    }

    /**
     * Restricts the band choice to "NR only, the lock's band": in a connection the modem keeps measuring other cells
     * and follows handovers, so an NR SA lock holds only if no other band is offered. "Done" does this itself only from
     * the modem's own choice (Telekom.de: with n1, 3, 28 chosen and n28 locked, the network made n1 the PCell 1.2 s
     * into the connection). Restored on release ([releaseCell]).
     */
    private fun keepToBand(slot: Int, band: Int, defaults: Map<BandFamily, Set<Int>>) {
        val now = readBands(slot) ?: return
        val lists = if (now.manual) now.lists else defaults
        val changes = lockBands(band).filter { (family, bands) -> lists[family].orEmpty() != bands }
        if (changes.isNotEmpty()) setBands(slot, changes, defaults, readMode(slot))
    }

    // ── GSM and 3G locks ──────────────────────────────────────────────────

    /** The SIM's radio is to go off and on once the command is done: a GSM lock was set or released. */
    private var radioDue = false

    /** [olderHeld] cached per command, cleared when it is written. */
    private var olderKnown: OlderHeld? = null

    private class OlderHeld(val slot: Int, val locks: NvOlderLock.Held?)

    /** The SIM's GSM and 3G locks; null off a Pixel or where the firmware lacks the items. */
    private fun olderHeld(slot: Int): NvOlderLock.Held? {
        olderKnown?.takeIf { it.slot == slot }?.let { return it.locks }
        val read = if (!ShannonNv.pixel) null else try {
            nvOlder.held(slot)
        } catch (failure: com.efira.app.modem.qc.RootFailure) {
            throw failure
        } catch (_: IOException) {
            null
        }
        olderKnown = OlderHeld(slot, read)
        return read
    }

    /** Lets go of the SIM's GSM and 3G locks in NV and returns them; the band choice they made stays. */
    private fun releaseOlder(slot: Int): NvOlderLock.Held? {
        val held = olderHeld(slot)?.takeIf { it.any } ?: return null
        for (rat in listOf(Rat.GSM, Rat.WCDMA)) if (held.of(rat) != null) nvOlder.release(slot, rat)
        if (held.gsm != null) radioDue = true
        olderKnown = null
        return held
    }

    /**
     * Locks the SIM to a GSM channel or a 3G channel and scrambling code ([NvOlderLock]). The modem keeps to it only
     * while on that technology, so the band choice is held to it, as the menu's lock forms do; the choice of before is
     * restored on release ([releaseCell]).
     */
    private fun lockOlder(slot: Int, command: ForcingCommand.LockCellOf, defaults: Map<BandFamily, Set<Int>>, mode: Mode, read: Bands?) {
        val rat = command.rat
        val now = olderHeld(slot) ?: throw IOException("this modem has no ${rat.label} lock the app knows")
        if (command.channels.size > 1) throw IOException("this modem locks one ${rat.label} channel at a time")
        // Read before anything changes: an LTE or NR lock's release restores the choice it was made over.
        var before = read
        if (heldLte(slot) != null || heldNr(slot) != null) {
            releaseCell(slot, defaults, mode, read)
            before = readBands(slot)
        }
        if (!now.any) {
            if (before != null) rememberBands(slot, before, defaults) else {
                rememberNv(slot)
                val saved = JSONObject().put("nrOff", mode.off)
                mode.mode?.takeIf { !mode.byDefault }?.let { saved.put("nrMode", it.name) }
                prefs.edit().putString("prelock_$slot", saved.toString()).apply()
            }
        } else if (now.of(rat) == null) {
            releaseOlder(slot)
        }
        olderKnown = null
        nvOlder.lock(slot, rat, command.channel, command.code)
        try {
            holdTo(slot, rat, defaults, before)
        } catch (failure: IOException) {
            // Without the band choice the lock holds nothing: let go of it and restore the choice.
            runCatching { releaseCell(slot, defaults, mode, before) }
            throw failure
        }
        if (rat == Rat.GSM) radioDue = true
    }

    /** Holds the band choice to [rat]; the menu may refuse a choice it takes, so what it shows afterwards decides. */
    private fun holdTo(slot: Int, rat: Rat, defaults: Map<BandFamily, Set<Int>>, before: Bands?) {
        if (before == null) return nvTechnologies(slot, setOf(rat), readMode(slot))
        val wanted = NvOlderLock.onlyBands(rat, defaults)
        fun held() = readBands(slot)?.let { bands -> bands.manual && wanted.all { (family, list) -> bands.lists[family].orEmpty() == list } } == true
        if (held()) return
        try {
            setBands(slot, wanted, defaults, readMode(slot))
        } catch (failure: IOException) {
            if (!held()) throw failure
        }
    }

    /**
     * After a GSM or 3G lock on a menu without the band page: the NR mode from before it ([saved] by [lockOlder]), which
     * has the modem take the bands put back in NV too.
     */
    private fun restoreNrMode(slot: Int, saved: JSONObject?) {
        val mode = readMode(slot)
        val named = saved?.optString("nrMode")?.takeIf { it.isNotEmpty() }?.let { name -> NrMode.entries.firstOrNull { it.name == name } }
        when {
            saved?.optBoolean("nrOff") == true -> adopt(slot, mode)
            named != null -> setMode(slot, named)
            mode.off -> resetMode(slot)
            else -> adopt(slot, mode)
        }
        if (mode.atStart) restartDue = true
    }

    /** Saves the band choice to restore on release: [before], or the modem's own if null. */
    private fun rememberBands(slot: Int, before: Bands?, defaults: Map<BandFamily, Set<Int>>) {
        // "LTE, all bands" left by a lock set elsewhere is not a band choice to restore either.
        val chosen = before != null && before.manual && !lockMade(before.lists[BandFamily.LTE], defaults)
        val saved = JSONObject().put("manual", chosen)
        if (chosen) for ((family, bands) in before!!.lists) saved.put(family.name, JSONArray(bands.sorted()))
        prefs.edit().putString("prelock_$slot", saved.toString()).apply()
    }

    /**
     * Fills a lock form and picks "Done": the band's line ([band]; null: the first), then channel and PCI, each as
     * (typed, shown by the field). Throws unless the modem says "Cell Locking Done".
     *
     * In a connection "Done" is refused (and the typed channel is lost), so that SIM's radio is turned off and the form
     * retried until the modem goes idle, under 1 s on an Exynos 5400.
     */
    private fun writeLock(slot: Int, nr: Boolean, band: Int?, channel: Pair<String, String>, cell: Pair<String, String>) {
        if (!menu.canType) throw IOException(NO_NUMBERS)
        val name = if (nr) "NR SA" else "LTE"
        if (nr) nrKnown = null
        var answer: EngScreen? = null
        var quiet = false
        var until = Long.MAX_VALUE
        try {
            while (true) {
                var form = menu.pick(section(slot, "Frequency Lock"), "$name Cell Locking", page = true)
                val bands = menu.pick(form, "Freq Set Band", page = true)
                val line = if (band != null) {
                    bands.lines.firstOrNull { it.label.equals("$name $band", ignoreCase = true) } ?: throw IOException("the modem has no $name band $band")
                } else {
                    bands.lines.firstOrNull { it.label.startsWith("$name ", ignoreCase = true) && it.checked != null } ?: throw IOException("the modem lists no $name band")
                }
                if (line.checked != true) menu.select(line)
                form = menu.back()
                check(menu.pick(form, "Freq Set Freq", page = true), if (nr) "ARFCN" else "EARFCN")
                if (!menu.type(channel.first).has(": ${channel.second}")) throw IOException("the modem did not take channel ${channel.first}")
                form = menu.back()
                check(menu.pick(form, "Freq Set PSCPCI", page = true), "PCI")
                if (!menu.type(cell.first).has(": ${cell.second}")) throw IOException("the modem did not take PCI ${cell.second}")
                form = menu.back()
                val done = menu.pick(form, "Freq Lock Done")
                answer = done
                // "Cell Locking Done", or "Freq Locking is blocked in Connected state / Please, try in idle mode or
                // on flight mode": switch the radio off briefly.
                if (!done.has("Connected state") || SystemClock.elapsedRealtime() > until) break
                if (!quiet) {
                    quiet = true
                    until = SystemClock.elapsedRealtime() + LOCK_WAIT_MS
                    runCatching { menu.radio(false, subscription(slot)) }
                }
                Thread.sleep(LOCK_PAUSE_MS)
            }
        } finally {
            if (quiet) runCatching { menu.radio(true, subscription(slot)) }
            // The form's "Done" sets the band choice too.
            nv.forget(NvChannelLock.names(slot)?.toList().orEmpty() + bandItems(slot))
        }
        val done = answer ?: throw IOException("the modem did not take the lock")
        when {
            done.has("Locking Done") -> Unit
            done.has("Connected state") -> throw IOException("the modem takes a lock only while idle, and stayed in a connection: turn airplane mode on and lock again")
            done.stale -> throw IOException("the modem did not take the lock")
            // "<WRONG INPUT ERROR> Band:3 1200=< Channel =<1949 Please, re-input the value".
            else -> throw IOException(done.lines.filterNot { it.text.startsWith("Notice!") }.joinToString(" ") { it.text }.replace(Regex("\\s+"), " ").trim().take(120))
        }
    }

    private fun check(screen: EngScreen, what: String) {
        if (!screen.has(what)) throw IOException("the menu showed «${screen.title}» instead of the $what field")
    }

    /**
     * Releases the lock: LTE (GSM and WCDMA with it) by the vendor RIL's request; NR SA by writing "nothing" into its
     * form, then "Freq Lock Reset", which alone would leave the modem on the old channel at every start (no 5G SA
     * again, or "emergency calls only" with another SIM). With [defaults], restores the band choice from before.
     */
    private fun releaseCell(slot: Int, defaults: Map<BandFamily, Set<Int>>?, mode: Mode, before: Bands?) {
        val older = releaseOlder(slot)
        if (heldChannels(slot).channels != null) releaseChannels(slot)
        // This SIM's own lock only: the RIL's release also resets the PCI, which the modem shares between SIMs, so
        // releasing the other SIM's cell lock seen here ([lteLock]) would turn it into a channel lock.
        if (heldLte(slot) != null) {
            if (lteByNv) channels.release(slot) else unlock(slot)
        }
        if (heldNr(slot) != null) {
            // Its "Done" sets the band choice to NR only; the previous choice is restored below.
            if (before != null && prefs.getString("prelock_$slot", null) == null) rememberBands(slot, before, defaults ?: emptyMap())
            if (nvNrHeld(slot) != null) {
                nvNr.release(slot)
                nrKnown = null
            } else {
                writeLock(slot, nr = true, band = null, channel = "0" to "0", cell = NR_NO_PCI)
            }
        }
        // A menu without the section has no lock of its own to reset.
        menu.open(slot).item("Frequency Lock")?.let { menu.pick(menu.select(it, page = true), "Freq Lock Reset") }
        nrKnown = null
        if (heldLte(slot) != null || heldNr(slot) != null) throw IOException("the modem did not let go of the lock")
        val saved = prefs.getString("prelock_$slot", null)?.let { runCatching { JSONObject(it) }.getOrNull() }
        prefs.edit().remove(lockKey(slot)).remove("prelock_$slot").apply()
        // A menu without the band page has its band choice in NV.
        if (before == null) {
            restoreNv(slot)
            if (older != null) restoreNrMode(slot, saved)
            return
        }
        if (defaults == null) return
        if (saved == null) {
            // A lock this app didn't set: "LTE, all bands" is the lock's doing, not a choice to keep.
            val bands = readBands(slot) ?: return
            // So are the bands of a GSM or 3G lock's technology alone.
            val narrowed = older != null && listOf(Rat.GSM, Rat.WCDMA).any { rat -> older.of(rat) != null && NvOlderLock.onlyBands(rat, defaults).all { (family, list) -> bands.lists[family].orEmpty() == list } }
            if (bands.manual && (narrowed || lockMade(bands.lists[BandFamily.LTE], defaults))) automaticBands(slot)
            return
        }
        // NR NSA too: an NR SA lock empties it ([keepToBand]).
        val lists = (LISTED + BandFamily.NR_NSA).associateWith { family ->
            saved.optJSONArray(family.name)?.let { list -> (0 until list.length()).map { list.optInt(it) }.toSet() }.orEmpty()
        }
        if (!saved.optBoolean("manual") || lockMade(lists[BandFamily.LTE], defaults)) {
            if (readBands(slot)?.manual == true) automaticBands(slot)
        } else {
            // The lock's "LTE, all bands" holds numbers the LTE list has no line for, so no untick removes them and
            // LTE could never be emptied again: start from the modem's own choice.
            if (lockMade(readBands(slot)?.lists?.get(BandFamily.LTE), defaults)) automaticBands(slot)
            setBands(slot, lists, defaults, mode)
        }
        restoreMode(slot, mode)
    }

    /**
     * Locks LTE to several whole channels through NV ([NvChannelLock]), taken at the modem's next start. A lock of the
     * RIL's goes first: the modem keeps to one.
     */
    private fun lockChannels(slot: Int, earfcns: List<Int>) {
        val capacity = heldChannels(slot).capacity
        if (capacity < earfcns.size) throw IOException(if (capacity == 0) "this modem locks one LTE channel at a time" else "this modem locks up to $capacity LTE channels")
        earfcns.firstOrNull { lteBandForEarfcn(it) == null }?.let { throw IOException("EARFCN $it is in no LTE band") }
        val record = lteRecord(slot)
        if (!lteByNv && record?.let { lteLock(it) } != null) unlock(slot)
        channels.lock(slot, earfcns)
        channelsKnown = null
    }

    /** The vendor's release of its lock, which writes the NV items of it too. */
    private fun unlock(slot: Int) {
        nv.forget()
        menu.unlock(slot)
    }

    private fun releaseChannels(slot: Int) {
        channels.release(slot)
        channelsKnown = null
    }

    // ── The network selection ─────────────────────────────────────────────

    /** Subscription ID of the SIM in [slot]; telephony identifies SIMs by it. */
    private fun subscription(slot: Int): Int =
        SimSlots.subscription(subscriptions, slot) ?: throw IOException("no SIM in slot ${slot + 1}")

    /** The network the SIM is locked to; null without a SIM or when telephony won't say. */
    private fun network(slot: Int): PlmnLock? {
        val subscription = runCatching { subscription(slot) }.getOrNull() ?: return null
        return try {
            val (manual, code) = menu.network(subscription)
            plmnLock(manual, code)
        } catch (failure: com.efira.app.modem.qc.RootFailure) {
            throw failure
        } catch (_: IOException) {
            // Telephony doesn't expose it on this Android version.
            null
        }
    }

    /**
     * Holds the SIM to a network. The modem shows it 0.4–2 s after the request, later when just started, and refuses
     * at once while it takes a change of bands: asked again then.
     */
    private fun holdNetwork(slot: Int, command: ForcingCommand.LockPlmn) {
        networkDue = false
        val lock = PlmnLock(true, command.mcc, command.mnc, command.mncDigits)
        val code = plmnCode(lock)
        val early = choseAt + NETWORK_AFTER_MS - SystemClock.elapsedRealtime()
        if (choseAt > 0 && early > 0) Thread.sleep(early)
        val start = SystemClock.elapsedRealtime()
        var refused = !menu.chooseNetwork(subscription(slot), code)
        while (network(slot)?.holds(lock) == false) {
            val waited = SystemClock.elapsedRealtime() - start
            if (waited >= if (refused) NETWORK_REFUSED_MS else NETWORK_WAIT_MS) {
                // Android stores the network before it asks the modem, and would bring it back unseen later.
                runCatching { automaticNetwork(slot) }
                throw IOException("the modem did not take network $code")
            }
            if (refused) {
                Thread.sleep(NETWORK_AGAIN_MS)
                refused = !menu.chooseNetwork(subscription(slot), code)
            } else {
                Thread.sleep(NETWORK_STEP_MS)
            }
        }
        if (refused) ModemJournal.add("PLMN lock $code: not registered there, the choice stays", slot)
        watchNetwork(slot, code)
    }

    /** The network the SIM was last registered in as a command of the series started; null: in none. */
    private var cameFrom: String? = null

    /** The modem chose its network anew since the SIM was last held to one ([networkAgain]). */
    private var networkDue = false

    /** The network the command holds the SIM to once the rest is done ([ForcingCommand.Choice]). */
    private var networkNext: ForcingCommand.LockPlmn? = null

    /** elapsedRealtime of the last "Done" of the bands or pick of an NR mode. */
    private var choseAt = 0L

    /** Counts commands: a [watchNetwork] of an earlier one ends. */
    @Volatile
    private var watched = 0

    /**
     * Asks for [code] again should the SIM go back to its own network or to the one it was in ([cameFrom]): the modem may
     * take the request and do so all the same, and a request made before its restart is lost. Not waited for: it takes
     * seconds, over a restart more than ten.
     */
    private fun watchNetwork(slot: Int, code: String) {
        val subscription = subscription(slot)
        val phone = telephony.createForSubscriptionId(subscription)
        val others = setOfNotNull(cameFrom, runCatching { phone.simOperator }.getOrNull()?.takeIf { it.isNotEmpty() }) - code
        if (others.isEmpty()) return
        val mine = watched
        kotlin.concurrent.thread(name = "network-watch", isDaemon = true) {
            val until = SystemClock.elapsedRealtime() + WATCH_MS
            var left = false
            var asked = 0
            var from = SystemClock.elapsedRealtime()
            while (SystemClock.elapsedRealtime() < until && asked < WATCH_TRIES) {
                Thread.sleep(WATCH_STEP_MS)
                if (watched != mine) return@thread
                val service = runCatching { phone.serviceState }.getOrNull() ?: continue
                // The modem needs a second or two to leave its network, and is asked in vain while it registers.
                if (service.operatorNumeric !in others) left = true
                if (service.operatorNumeric !in others || service.state != android.telephony.ServiceState.STATE_IN_SERVICE) continue
                if (!left && SystemClock.elapsedRealtime() - from < WATCH_LEAVE_MS) continue
                synchronized(this) {
                    if (watched != mine) return@thread
                    ModemJournal.add("PLMN lock $code: the SIM went back to ${service.operatorNumeric}, asked for again", slot)
                    runCatching { menu.chooseNetwork(subscription, code) }
                }
                asked++
                left = false
                from = SystemClock.elapsedRealtime()
            }
        }
    }

    /** PLMN locks the app set and has not let go of. */
    private val plmnLocks = com.efira.app.modem.qc.PlmnLockMemory(context)

    /** The app's PLMN locks in force, by SIM slot. */
    private fun heldNetworks(): Map<Int, PlmnLock> =
        (0..1).mapNotNull { slot -> plmnLocks.get(slot)?.takeIf { network(slot)?.holds(it) == true }?.let { slot to it } }.toMap()

    /**
     * Holds the SIMs to [networks] again once the restarted modem is up: it starts on its own network, though Android and
     * the modem itself go on calling the choice manual. Not waited for, as the restart isn't.
     */
    private fun networksAfterRestart(networks: Map<Int, PlmnLock>) {
        if (networks.isEmpty()) return
        kotlin.concurrent.thread(name = "network-restart", isDaemon = true) {
            synchronized(this) { runCatching { awaitModem(networks.keys.first()) } }
            for ((slot, lock) in networks) {
                val until = SystemClock.elapsedRealtime() + SIM_UP_MS
                // Let go of meanwhile, or replaced: the command that did it has seen to it.
                while (plmnLocks.get(slot) == lock && SystemClock.elapsedRealtime() < until) {
                    val taken = synchronized(this) {
                        runCatching {
                            menu.chooseNetwork(subscription(slot), plmnCode(lock))
                            network(slot)?.holds(lock) == true
                        }.getOrDefault(false)
                    }
                    if (taken) {
                        ModemJournal.add("PLMN lock $lock: asked for again after the modem's restart", slot)
                        runCatching { watchNetwork(slot, plmnCode(lock)) }
                        break
                    }
                    Thread.sleep(SIM_UP_STEP_MS)
                }
            }
        }
    }

    private fun plmnCode(lock: PlmnLock): String = "%03d".format(lock.mcc) + lock.mnc.toString().padStart(lock.mncDigits, '0')

    /** The network the SIM is registered in; null where Android doesn't say. */
    private fun registeredIn(slot: Int): String? =
        runCatching { telephony.createForSubscriptionId(subscription(slot)).networkOperator }.getOrNull()?.takeIf { it.isNotEmpty() }

    /**
     * A "Done" and a mode pick have the modem look for its own network again, though Android goes on holding the SIM to
     * another one: that one is asked for again.
     */
    private fun networkAgain(slot: Int) {
        networkDue = false
        val lock = network(slot)?.takeIf { it.manual && it.mcc > 0 } ?: return
        try {
            holdNetwork(slot, ForcingCommand.LockPlmn(lock.mcc, lock.mnc, lock.mncDigits))
        } catch (failure: com.efira.app.modem.qc.RootFailure) {
            throw failure
        } catch (failure: IOException) {
            ModemJournal.add("PLMN lock $lock not asked for again: ${failure.message}", slot)
        }
    }

    /**
     * Leaves the choice of the network to the modem. One busy with another change refuses it, which telephony does not
     * tell: it is asked again until it says so. A choice left manual without a network keeps the SIM from looking for its
     * own.
     */
    private fun automaticNetwork(slot: Int) {
        val subscription = subscription(slot)
        val until = SystemClock.elapsedRealtime() + AUTOMATIC_WAIT_MS
        while (true) {
            val asked = SystemClock.elapsedRealtime()
            menu.chooseNetwork(subscription, null)
            // A refusal comes at once; otherwise the answer waits for the registration, and the choice shows before it.
            val again = asked + if (SystemClock.elapsedRealtime() - asked < AUTOMATIC_REFUSED_MS) AUTOMATIC_STEP_MS else AUTOMATIC_TAKEN_MS
            do {
                // Null: telephony does not say.
                if (network(slot)?.manual != true) return
                Thread.sleep(NETWORK_STEP_MS)
            } while (SystemClock.elapsedRealtime() < again)
            if (SystemClock.elapsedRealtime() >= until) break
        }
        throw IOException("the modem did not go back to its own choice of network")
    }

    // ── The usage setting ─────────────────────────────────────────────────

    private fun setUsage(slot: Int, wanted: UsageSetting) {
        val subscription = subscription(slot)
        menu.chooseUsage(subscription, wanted)
        if (!usages.settled(subscription, wanted)) throw IOException("Android did not keep the usage setting")
    }

    /** True for "LTE, all bands" (more than the modem has): what a lock does to the band choice, not a choice. */
    private fun lockMade(lte: Set<Int>?, defaults: Map<BandFamily, Set<Int>>): Boolean = lte.orEmpty().size > defaults[BandFamily.LTE].orEmpty().size

    // ── The lock the modem holds ──────────────────────────────────────────

    /** The LTE lock, read from the modem ([lteRecord]; the menu doesn't show it); null too where nothing can say. */
    private fun heldLte(slot: Int, lock: IntArray? = lteRecord(slot)): CellLock? =
        heldChannels(slot).channels?.let { CellLock(it.first(), -1) } ?: lock?.let { lteLock(it) }

    /**
     * Several LTE channels locked through NV ([channels]); null when it holds one or none (a single channel shows in
     * the RIL's record, or [lteRecord]'s from NV). [capacity]: how many the list takes, 0 without the items.
     */
    private class HeldChannels(val slot: Int, val channels: List<Int>?, val capacity: Int)

    /** [HeldChannels] cached per command, cleared when the list is written. */
    private var channelsKnown: HeldChannels? = null

    private fun heldChannels(slot: Int): HeldChannels {
        channelsKnown?.takeIf { it.slot == slot }?.let { return it }
        val read = if (ShannonNv.pixel) {
            try {
                channels.held(slot)
            } catch (failure: com.efira.app.modem.qc.RootFailure) {
                throw failure
            } catch (_: IOException) {
                null
            }
        } else {
            null
        }
        return HeldChannels(slot, read?.first?.takeIf { it.size > 1 }, read?.second ?: 0).also { channelsKnown = it }
    }

    /**
     * The LTE lock record: the vendor RIL's ([EngMenu.lock]), or on a Pixel whose RIL has no such request the NV
     * channel lock's in the same layout ([NvChannelLock.record]). Null when neither can say. Notes which ([lteByNv]).
     */
    private fun lteRecord(slot: Int): IntArray? {
        menu.lock(slot)?.let {
            lteByNv = false
            return it
        }
        lteByNv = ShannonNv.pixel
        return if (lteByNv) channels.record(slot) else null
    }

    /** The last [lteRecord] came from NV: locks there are by channel, set and released through [channels]. */
    private var lteByNv = false

    /**
     * The NR SA lock, read from its form: the modem keeps to the channel (and PCI) written there; the band's tick,
     * which "Freq Lock Reset" removes, doesn't matter. Cached per command (writing the form clears it). No channel
     * means no lock, and the PCI isn't read. A menu without the form has no NR SA lock ([NrHeld.form]).
     */
    private fun heldNr(slot: Int): CellLock? {
        nrKnown?.let { return it.lock }
        // A Pixel's lock is read from NV, where the form keeps it ([NvNrLock]).
        nvNrHeld(slot)?.let { held ->
            nrKnown = NrHeld(held.lock, form = true, nv = true)
            return held.lock
        }
        val locks = menu.open(slot).item("Frequency Lock")?.let { menu.select(it) }
        val line = locks?.item("NR SA Cell Locking")
        if (line == null) {
            com.efira.app.modem.ModemJournal.add("Engineering menu: no NR SA cell lock form (${locks ?: "no «Frequency Lock»"})", slot)
            nrKnown = NrHeld(null, form = false)
            return null
        }
        var form = menu.select(line)
        val channel = fieldValue(menu.pick(form, "Freq Set Freq").lines.map { it.text })
        val lock = if (nrLock(channel, null) == null) {
            null
        } else {
            form = menu.back()
            nrLock(channel, fieldValue(menu.pick(form, "Freq Set PSCPCI").lines.map { it.text }))
        }
        nrKnown = NrHeld(lock, form = true)
        return lock
    }

    /** NR SA lock cached for the current command; null if not read yet or written since. */
    private var nrKnown: NrHeld? = null

    private class NrHeld(val lock: CellLock?, val form: Boolean, val nv: Boolean = false)

    /** The NR SA lock from NV on a Pixel; null off a Pixel or where the firmware lacks the items. */
    private fun nvNrHeld(slot: Int): NvNrLock.Held? {
        if (!ShannonNv.pixel) return null
        return try {
            nvNr.held(slot)
        } catch (failure: com.efira.app.modem.qc.RootFailure) {
            throw failure
        } catch (_: IOException) {
            null
        }
    }

    /**
     * The locks as one comparable string: the LTE record [lock] ([lteRecord]: the RIL's, or NV's, marked; null where
     * neither can say), the NR SA lock [nr] and the 3G lock. The GSM lock isn't in it: it needs no restart.
     */
    private fun signature(slot: Int, lock: IntArray?, nr: CellLock?): String =
        (if (lock != null && lteByNv) NV_RECORD else "") + (lock?.let(::lteRecordText) ?: "-") + "|" + (nr?.toString() ?: "") +
            (heldChannels(slot).channels?.let { "|channels " + it.joinToString(",") } ?: "") +
            (olderHeld(slot)?.wcdma?.let { "|3G $it" } ?: "")

    /**
     * The lock the modem started with, which is the one in force (locks apply and release only at start): the first
     * one read since boot, or the one noted when the app restarted the modem ([now] when this is that reading). One
     * noted from another kind of record ([recordKind]) is noted again: the records differ without a lock too.
     */
    private fun startedWith(slot: Int, now: String): String {
        val boot = bootCount()
        val saved = prefs.getString("started_$slot", null)?.let { runCatching { JSONObject(it) }.getOrNull() }
        if (saved != null && boot >= 0 && saved.optInt("boot", -2) == boot && recordKind(saved.optString("lock")) == recordKind(now)) return saved.optString("lock")
        noteStarted(slot, now)
        return now
    }

    private fun bootCount(): Int = runCatching { Settings.Global.getInt(resolver, Settings.Global.BOOT_COUNT, -1) }.getOrDefault(-1)

    private fun noteStarted(slot: Int, lock: String) {
        prefs.edit().putString("started_$slot", JSONObject().put("boot", bootCount()).put("lock", lock).toString()).apply()
    }

    // ── The resulting state ───────────────────────────────────────────────

    /**
     * The [Forcing] state of [bands], [mode] and the locks ([record]: RIL's, null where it can't say; [nr]: NR SA
     * form's; [held]: both). A lock the modem can't report is left out (null), not shown as off. [bands] null: a menu
     * without the band page, where no band is known (lists saved before may be another firmware's).
     */
    private fun state(slot: Int, bands: Bands?, mode: Mode, record: IntArray?, nr: CellLock?, held: String): Forcing {
        // The modem's own lists are visible only outside manual mode: save them then.
        if (bands != null && !bands.manual && bands.lists.isNotEmpty()) saveDefaults(slot, bands.lists)
        val nv = if (bands == null) nvView(slot) else null
        val defaults = when {
            nv != null -> nv.own
            bands == null -> emptyMap()
            else -> defaults(slot) ?: bands.lists
        }
        val now = when {
            nv != null -> nv.now
            // NR NSA is anchored on LTE: what its list holds without LTE is not in use.
            bands?.manual == true -> if (bands.lists[BandFamily.LTE].isNullOrEmpty()) bands.lists - BandFamily.NR_NSA else bands.lists
            else -> defaults
        }
        val technologies = buildSet {
            if (now[BandFamily.GSM].orEmpty().isNotEmpty()) add(Rat.GSM)
            if (now[BandFamily.WCDMA].orEmpty().isNotEmpty()) add(Rat.WCDMA)
            if (now[BandFamily.LTE].orEmpty().isNotEmpty()) add(Rat.LTE)
            if (!mode.off && (now[BandFamily.NR_SA].orEmpty().isNotEmpty() || now[BandFamily.NR_NSA].orEmpty().isNotEmpty())) add(Rat.NR)
        }
        val hardware = HashMap<BandFamily, Set<Int>>()
        for (family in listOf(BandFamily.LTE, BandFamily.NR_SA, BandFamily.WCDMA, BandFamily.GSM)) defaults[family]?.let { hardware[family] = it }
        // NR NSA: the modem's own list is shorter than what it ticks in manual mode, so every band ever seen there is
        // selectable, and all of them count as allowed while the modem chooses.
        if (bands != null) {
            val nsaSeen = remembered(slot, "nsa") + defaults[BandFamily.NR_NSA].orEmpty() + (if (bands.manual) bands.lists[BandFamily.NR_NSA].orEmpty() else emptySet())
            remember(slot, "nsa", nsaSeen)
            val sub6 = nsaSeen.filter { it < 257 }.toSet()
            if (sub6.isNotEmpty()) hardware[BandFamily.NR_NSA] = sub6
        }
        nv?.own?.get(BandFamily.NR_NSA)?.let { hardware[BandFamily.NR_NSA] = it }
        // NR as a technology and mode; its band list is the SA one (NSA is handled as a whole).
        defaults[BandFamily.NR_SA]?.let { hardware[BandFamily.NR] = it }
        val lte = record?.let { lteLock(it) }
        val allowed = HashMap(now)
        if (nv == null && bands?.manual != true) hardware[BandFamily.NR_NSA]?.let { allowed[BandFamily.NR_NSA] = it }
        return Forcing(
            technologies = technologies,
            bands = allowed.filterKeys { it in hardware },
            nrMode = mode.mode ?: NrMode.BOTH,
            hardware = hardware,
            lteCells = heldChannels(slot).channels?.map { CellLock(it, -1) } ?: record?.let { listOfNotNull(lte) },
            // Where no number can be typed only a lock already held is shown (it cannot be released there either).
            nrCells = listOfNotNull(nr).takeIf { nrKnown?.form != false && (menu.canType || nrKnown?.nv == true || it.isNotEmpty()) },
            nrCell = null,
            nrSeparate = true,
            maxCells = 1,
            maxChannels = heldChannels(slot).capacity.coerceAtLeast(1),
            pciOptional = true,
            nrModeForced = !mode.byDefault,
            nrModeText = mode.text.takeIf { mode.mode == null && it.isNotEmpty() },
            bandsRestart = nv != null && mode.atStart,
            lockOnRestart = true,
            choiceAtOnce = bands != null,
            lockPending = lockInWay(startedWith(slot, held), held, technologies),
            gsmCells = olderHeld(slot)?.takeIf { !hardware[BandFamily.GSM].isNullOrEmpty() }?.let { listOfNotNull(it.gsm) },
            wcdmaCells = olderHeld(slot)?.takeIf { !hardware[BandFamily.WCDMA].isNullOrEmpty() }?.let { listOfNotNull(it.wcdma) },
            older = NvOlderLock.RULES,
            // NV locks channels only.
            pciLock = !lteByNv,
            plmn = network(slot),
            usage = runCatching { subscription(slot) }.getOrNull()?.let(usages::read),
            via = if (menu.canType) null else VIA_PORT,
            viaModemMenu = !menu.canType,
            bandsNote = bandsUnknown.takeIf { bands == null && nv == null },
        )
    }

    private fun lockKey(slot: Int) = "lock_$slot"

    private fun remembered(slot: Int, name: String): Set<Int> {
        val list = prefs.getString("${name}_$slot", null)?.let { runCatching { JSONArray(it) }.getOrNull() } ?: return emptySet()
        return (0 until list.length()).map { list.optInt(it) }.toSet()
    }

    private fun remember(slot: Int, name: String, bands: Set<Int>) {
        prefs.edit().putString("${name}_$slot", JSONArray(bands.sorted()).toString()).apply()
    }

    private fun saveDefaults(slot: Int, lists: Map<BandFamily, Set<Int>>) {
        val json = JSONObject()
        for ((family, bands) in lists) json.put(family.name, JSONArray(bands.sorted()))
        prefs.edit().putString("defaults_$slot", json.toString()).apply()
    }

    private fun defaults(slot: Int): Map<BandFamily, Set<Int>>? {
        val json = prefs.getString("defaults_$slot", null)?.let { runCatching { JSONObject(it) }.getOrNull() } ?: return null
        return BandFamily.entries.mapNotNull { family ->
            json.optJSONArray(family.name)?.let { list -> family to (0 until list.length()).map { list.optInt(it) }.toSet() }
        }.toMap()
    }

    companion object {
        /** Technology names in "Multi Band Selection" and its lists. */
        private val RATS = mapOf(BandFamily.NR_SA to Rat.NR, BandFamily.NR_NSA to Rat.NR, BandFamily.LTE to Rat.LTE, BandFamily.WCDMA to Rat.WCDMA, BandFamily.GSM to Rat.GSM)
        private val MENU_NAMES = mapOf(BandFamily.NR_SA to "NR SA", BandFamily.NR_NSA to "NR NSA", BandFamily.LTE to "LTE", BandFamily.WCDMA to "WCDMA", BandFamily.GSM to "GSM")
        private val LIST_NAMES = mapOf("SA" to BandFamily.NR_SA, "NSA" to BandFamily.NR_NSA, "LTE" to BandFamily.LTE, "WCDMA" to BandFamily.WCDMA, "GSM" to BandFamily.GSM)
        private val MODE_NAMES = mapOf(NrMode.BOTH to "SA+NSA", NrMode.NSA to "NSA", NrMode.SA to "SA")
        private val ROMAN = mapOf("I" to 1, "II" to 2, "III" to 3, "IV" to 4, "V" to 5, "VI" to 6, "VII" to 7, "VIII" to 8, "IX" to 9, "X" to 10, "XI" to 11, "XIX" to 19)

        /** A band as the menu writes it: "3", "LTE_3", "NR_78", "NSA_257", "I_2100", "WCDMA_I_2100", "GSM_850". */
        fun bandNumber(family: BandFamily, token: String): Int? {
            val parts = token.trim().split('_').filter { it.isNotEmpty() }
            if (parts.isEmpty()) return null
            return when (family) {
                BandFamily.WCDMA -> parts.firstNotNullOfOrNull { ROMAN[it] }
                else -> parts.lastOrNull()?.toIntOrNull()?.takeIf { parts.size == 1 || parts.first() in PREFIXES }
            }
        }

        private val PREFIXES = setOf("LTE", "NR", "NSA", "GSM")

        /**
         * Android's network selection as a lock: [manual], and the PLMN code with MCC and MNC together ("26201",
         * "310030"; empty when the modem chooses, or when Android before 11 doesn't say).
         */
        fun plmnLock(manual: Boolean, code: String): PlmnLock {
            val mcc = code.take(3).toIntOrNull()
            val mnc = code.drop(3)
            if (!manual) return PlmnLock(false, 0, 0)
            if (mcc == null || mnc.length !in 2..3 || mnc.toIntOrNull() == null) return PlmnLock(true, 0, 0)
            return PlmnLock(true, mcc, mnc.toInt(), mnc.length)
        }

        /** The vendor RIL's technology number for LTE in its lock record. */
        private const val RIL_LTE = 3

        /** The highest LTE channel number (36.101). */
        private const val MAX_EARFCN = 262143

        /**
         * The LTE lock in the vendor RIL's record (mode, technology, LTE PCI, EARFCN, …): mode 1, technology 3; PCI
         * 65535 means the whole channel. No lock reads as mode 0, technology 255, or mode 1 with EARFCN −1 (locked to
         * nothing).
         *
         * Mode 1 with channel 65535 (no band) isn't this SIM's lock either: the modem keeps ONE PCI for both SIMs,
         * and the other SIM's cell lock shows up here without a channel (Exynos 5400: SIM 1 locked to 100/477, SIM 2
         * reads 1, 3, 477, 65535). It still applies (this SIM uses LTE only on cells with that PCI, in practice falling
         * back to 2G), but it belongs to the other SIM's lock and is released with it.
         */
        fun lteLock(lock: IntArray): CellLock? {
            if (lock.size < 4 || lock[0] != 1 || lock[1] != RIL_LTE || lock[3] !in 0..MAX_EARFCN || lteBandForEarfcn(lock[3]) == null) return null
            return CellLock(lock[3], lock[2].takeIf { it in 0..503 } ?: -1)
        }

        /** The LTE part of the RIL's record; one of a GSM or 3G lock (technology 1 or 2) reads as no lock does. */
        fun lteRecordText(lock: IntArray): String =
            if (lock.size > 1 && lock[0] == 1 && lock[1] in 1..2) "0/255/-1/-1" else lock.take(4).joinToString("/")

        /**
         * "No PCI" (whole channel) as the lock forms store it, as (typed, shown). LTE 65535; NR −1, typed as its 32
         * bits (65535 there is taken as a PCI and finds nothing).
         */
        private val LTE_NO_PCI = "65535" to "65535"
        private val NR_NO_PCI = "4294967295" to "-1"

        /** Parses a lock form field (": 631968", ": -1"); null if the screen has none. */
        fun fieldValue(lines: List<String>): Long? = lines.firstOrNull { it.trimStart().startsWith(":") }?.substringAfter(':')?.trim()?.toLongOrNull()

        /** The NR SA lock from its form's channel and PCI; null while the channel is the form's "nothing" (0). */
        fun nrLock(channel: Long?, pci: Long?): CellLock? {
            if (channel == null || channel <= 0 || channel > Int.MAX_VALUE) return null
            return CellLock(channel.toInt(), pci?.takeIf { it in 0..1007 }?.toInt() ?: -1)
        }

        /**
         * "Done" retry interval and limit while the modem is in a connection with the SIM's radio off (accepted under
         * 1 s after radio off on an Exynos 5400; the radio turns itself back on after 20 s).
         */
        private const val LOCK_PAUSE_MS = 300L
        private const val LOCK_WAIT_MS = 12_000L

        /**
         * A restarted modem still answers for 0.5 s, then is down for about 8 s (Exynos 5400). Probed from
         * [RESTART_DOWN_MS] on, every [RESTART_STEP_MS] (the RIL with a short wait, since it fails fast while down,
         * then the menu), for at most [RESTART_WINDOW_MS].
         */
        private const val RESTART_DOWN_MS = 1_500L
        private const val RESTART_STEP_MS = 300L
        private const val RESTART_PROBE_MS = 800L
        private const val RESTART_WINDOW_MS = 30_000L

        /** Retry window and interval for a read right after a change while the modem doesn't answer. */
        private const val SETTLE_MS = 20_000L
        private const val SETTLE_STEP_MS = 1_000L

        /** The page shown after "Done" (preceded by a notice in manual mode). */
        private const val BANDS_PAGE = "Multi Band Selection"

        /** How often a page is opened again when another came in its place ([titled]), and the pause before. */
        private const val PAGE_TRIES = 3
        private const val PAGE_STEP_MS = 150L

        /** Between the flips of a band list: each redraws the page once. */
        private const val FLIP_QUIET_MS = 2L

        /** How often bands that did not change with their flip are flipped again. */
        private const val FLIP_AGAIN = 2

        /**
         * "Done": how long its own answer is waited for, then how long and how often the page is opened again for the
         * choice (an Exynos 5400 shows it at once, and often draws nothing by itself).
         */
        private const val DONE_ANSWER_MS = 400L
        private const val DONE_TAKEN_MS = 3_000L
        private const val DONE_STEP_MS = 150L

        /**
         * How long after a "Done" the modem is asked for a network: up to 0.6 s after it (Exynos 5400) it takes the request
         * and goes back to its own network all the same, from 0.7 s on it keeps to it.
         */
        private const val NETWORK_AFTER_MS = 900L

        /** How long after a restart a SIM gets to take its network again ([networksAfterRestart]), and how often it is asked. */
        private const val SIM_UP_MS = 10_000L
        private const val SIM_UP_STEP_MS = 300L

        /**
         * How long, and how often, the SIM is watched for going back; how often it is asked, and how long it gets to leave
         * its network ([watchNetwork]).
         */
        private const val WATCH_MS = 30_000L
        private const val WATCH_STEP_MS = 150L
        private const val WATCH_TRIES = 3
        private const val WATCH_LEAVE_MS = 4_000L

        /** How long the modem gets to show the network it is held to. */
        private const val NETWORK_WAIT_MS = 15_000L

        /** How long, and how far apart, it is asked again where it refuses. */
        private const val NETWORK_REFUSED_MS = 6_000L
        private const val NETWORK_AGAIN_MS = 250L
        private const val NETWORK_STEP_MS = 100L

        /** How long, and how far apart, the modem is asked to choose the network itself. */
        private const val AUTOMATIC_WAIT_MS = 8_000L
        private const val AUTOMATIC_STEP_MS = 300L
        private const val AUTOMATIC_REFUSED_MS = 300L
        private const val AUTOMATIC_TAKEN_MS = 3_000L

        private const val MODE_PAGE = "NR MODE SETTING"

        /** After an NR mode is picked: the longest wait for a page with it ([modeTaken]), and how often it is looked at. */
        private const val MODE_TAKEN_MS = 450L
        private const val MODE_STEP_MS = 40L

        /** After an NR option is picked, the page redraws about 300 ms later. */
        private const val OPTION_QUIET_MS = 450L

        /** Pause before a menu is opened again to tell a whole page from one drawn in part ([whole]). */
        private const val WHOLE_PAGE_MS = 600L

        /** The sections of [top] ("Network Setting"), by their labels. */
        fun sections(top: EngScreen): List<String> = top.lines.filter { it.checked != null }.map { it.label }

        /** How often, and how far apart, "NR SETTING" is read again for the option just picked. */
        private const val OPTION_READS = 5
        private const val OPTION_STEP_MS = 200L

        /** Lists that decide manual mode: when all equal the modem's own, the modem chooses. */
        private val LISTED = listOf(BandFamily.LTE, BandFamily.WCDMA, BandFamily.GSM, BandFamily.NR_SA)

        /** Band choice for an NR SA lock on [band] ([keepToBand]): NR SA on that band only (NSA goes with LTE). */
        fun lockBands(band: Int): Map<BandFamily, Set<Int>> =
            mapOf(BandFamily.NR_SA to setOf(band), BandFamily.LTE to emptySet(), BandFamily.WCDMA to emptySet(), BandFamily.GSM to emptySet())

        /** Marks a [signature] whose LTE record is NV's channel lock. */
        private const val NV_RECORD = "nv "

        /**
         * Whether a lock the modem [started] with, or lacks since, still matters with [technologies] on, now that [held]
         * is stored (both as [signature]). An LTE lock with a PCI does in any case: the modem has one PCI for both SIMs.
         */
        fun lockInWay(started: String, held: String, technologies: Set<Rat>): Boolean {
            fun parts(signature: String) = signature.removePrefix(NV_RECORD).split('|')
            fun lte(signature: String) = parts(signature).let { parts -> listOf(parts[0]) + parts.filter { it.startsWith("channels ") } }
            fun nr(signature: String) = parts(signature).getOrNull(1)
            fun umts(signature: String) = parts(signature).filter { it.startsWith("3G ") }
            val pci = parts(started)[0].split('/').takeIf { it.size == 4 && it[0] == "1" }?.get(2)?.toIntOrNull()
            return lte(started) != lte(held) && (Rat.LTE in technologies || pci in 0..503) ||
                nr(started) != nr(held) && Rat.NR in technologies ||
                umts(started) != umts(held) && Rat.WCDMA in technologies
        }

        /**
         * Which record a lock signature was made from: 0 none, 1 the RIL's, 2 NV's. The menu over the diagnostic port
         * reads no RIL record, so switching it changes the kind on a phone that has both.
         */
        fun recordKind(signature: String): Int = when {
            signature.startsWith(NV_RECORD) -> 2
            signature.startsWith("-|") -> 0
            else -> 1
        }

        /** Why a menu cell lock is refused while the menu goes over the diagnostic port ([EngMenu.canType]). */
        const val NO_NUMBERS = "the modem's menu takes no typed channel or PCI over its diagnostic port, so its cell locks are not set or released that way"

        /** [Forcing.via] while the menu goes over the diagnostic port. */
        const val VIA_PORT = "Root · the modem's menu over its diagnostic port"

        /**
         * Whether the menu over the diagnostic port is offered: on phones without the vendor's HAL (not Google's). A
         * Pixel has the HAL and would only lose its cell locks, so there only a debug build offers it, for testing.
         */
        val portOffered: Boolean get() = !ShannonNv.pixel || com.efira.app.BuildConfig.DEBUG

        /** Why a band or technology change is refused on a menu without the band page ([noBandPage]). */
        private const val NO_BAND_PAGE = "this modem's menu has no band page the app knows"

        /**
         * True when [top] ("Network Setting") is a whole page without "Multi Band Selection": its NR mode or cell lock
         * section is there, an Exynos 5123's by its own name. A page drawn only in part is not taken for another menu.
         */
        fun noBandPage(top: EngScreen): Boolean =
            top.item(BANDS_PAGE) == null && (top.item(MODE_PAGE) != null || top.item("Frequency Lock") != null || NrSettingPage.on(top))

        /** Sections of [top] that may hold the bands on a menu without "Multi Band Selection": not the forbid lists. */
        fun bandPages(top: EngScreen): List<String> = top.lines
            .filter { it.checked != null && it.label.contains("Band", ignoreCase = true) && !it.label.contains("Forbid", ignoreCase = true) }
            .map { it.label }

        /** The GSM bands a Shannon modem has (`GL3.Edge_Band_Config`'s four bits). */
        private val GSM_ALL = setOf(850, 900, 1800, 1900)

        /** Technologies switched on and off by their band lists (NR by its mode instead). */
        private val BY_LISTS = listOf(BandFamily.LTE, BandFamily.WCDMA, BandFamily.GSM)

        /**
         * The lists a "Done" applies: [wanted], plus the NR NSA list emptied (last) whenever LTE ends up with no band
         * ([now]: current lists). The modem refuses "Done" with no LTE band while the "NR NSA" line is ticked ("NSA
         * should be set with LTE … add at least one LTE band"), and re-ticks that line each time it draws the page,
         * list empty or not (Exynos 5400). Entering the NSA list and backing out unticks it, so with LTE off this is
         * done before every "Done".
         */
        fun bandChanges(wanted: Map<BandFamily, Set<Int>>, now: Map<BandFamily, Set<Int>>): Map<BandFamily, Set<Int>> {
            val lte = wanted[BandFamily.LTE] ?: now[BandFamily.LTE].orEmpty()
            if (lte.isNotEmpty()) return wanted
            return (wanted - BandFamily.NR_NSA) + (BandFamily.NR_NSA to emptySet())
        }

        /**
         * Parses the lists under "Default Setting:" / "Current Setting:": "SA :  1  2  3", continuation lines,
         * "WCDMA :  I_2100 …".
         */
        fun parseLists(lines: List<String>): Map<BandFamily, Set<Int>> {
            val lists = HashMap<BandFamily, MutableSet<Int>>()
            var family: BandFamily? = null
            var started = false
            for (text in lines) {
                if (text.endsWith("Setting:")) {
                    started = true
                    continue
                }
                if (!started) continue
                val head = Regex("^\\s*([A-Z]+)\\s*:(.*)$").find(text)
                val rest = if (head != null) {
                    family = LIST_NAMES[head.groupValues[1]]
                    head.groupValues[2]
                } else {
                    text
                }
                val target = family ?: continue
                for (token in rest.trim().split(Regex("\\s+"))) bandNumber(target, token)?.let { lists.getOrPut(target) { HashSet() } += it }
            }
            return lists
        }
    }
}
