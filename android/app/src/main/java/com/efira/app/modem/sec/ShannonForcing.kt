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
 * - PLMN lock and usage setting: not in the menu; Android's own, set through the root helper ([EngMenu.chooseNetwork],
 *   [EngMenu.chooseUsage]). A new usage setting makes the SIM re-register (about 3 s without service).
 *
 * With [overPort] the menu goes over the modem's diagnostic port ([EngMenu]), for phones without the vendor's HAL. No
 * number can be typed there, so the menu's cell locks are neither set nor released; the rest works the same.
 *
 * A menu without "Multi Band Selection" (an Exynos 5300 on g5300 firmware of 2026: "Band Selection" and "Band
 * Disable" instead) has its LTE and NR bands set through NV ([NvBands]) on a Pixel, taken when the NR mode is set again
 * ([adopt]); the LTE bands it has are those of "Band Disable" › "LTE Disable". Without NV it is read without bands and
 * technologies ([Forcing.bandsNote]). Its other sections work as above.
 */
class ShannonForcing(context: Context, overPort: () -> Boolean = { false }) {
    private val menu = EngMenu(context, overPort)
    private val channels = NvChannelLock(ShannonNv.of(context))
    private val nv = ShannonNv.of(context)
    private val nvBands = NvBands(nv)
    private val nvNr = NvNrLock(nv)
    private val firmware = nv.firmware
    private val usages = AndroidUsage(context)
    private val prefs = context.getSharedPreferences("modem_shannon", Context.MODE_PRIVATE)
    private val resolver = context.contentResolver
    private val subscriptions = context.getSystemService(SubscriptionManager::class.java)
    private val bandsUnknown = context.getString(R.string.modem_forcing_bands_menu)

    /** Carries out [command] (null only reads) and returns the SIM's state and a failure message. [slot] is 0-based. */
    @Synchronized
    fun control(slot: Int, command: ForcingCommand?): Pair<Forcing?, String?> {
        var failure: String? = null
        nrKnown = null
        channelsKnown = null
        try {
            // A modem restarted after a lock answers nothing until it is up.
            awaitModem(slot)
            var was: String? = null
            if (command != null) {
                try {
                    // The lock in force is the one the modem started with: note it before this command changes it.
                    if (command.locks()) was = signature(slot, lteRecord(slot), heldNr(slot)).also { startedWith(slot, it) }
                    apply(slot, command)
                } catch (error: IOException) {
                    failure = error.message ?: "the menu did not answer"
                    was = null
                }
            }
            // Right after a change the modem may be busy (network selection, the search after it) and leave the RIL's
            // request unanswered for seconds: retry. A failed read here would skip the restart that applies a release.
            val changed = command != null
            val (record, nr) = settled(changed) { lteRecord(slot) to heldNr(slot) }
            val held = signature(slot, record, nr)
            // A lock set or released applies only from the modem's next start, so restart it after reading its state
            // (it goes down 0.5 s after the request and answers again about 8 s later; the next command waits for it).
            val restart = was != null && (held != was || startedWith(slot, held) != held)
            val state = settled(changed) { state(slot, readBands(slot), readMode(slot), record, nr, held) }
            if (restart && restartNow(slot)) {
                noteStarted(slot, held)
                return state.copy(lockPending = false) to failure
            }
            return state to failure
        } catch (error: IOException) {
            return null to (failure ?: error.message ?: "the menu did not answer")
        } finally {
            menu.close()
        }
    }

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
        this == ForcingCommand.ReleaseCells || this == ForcingCommand.ReleaseNrCell || this is ForcingCommand.ClearAll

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
        if (!menu.restartModem(slot)) {
            // Where telephony refuses, the firmware's own restart (a Pixel's).
            if (!ShannonNv.pixel || !nv.resetModem()) return false
            ModemJournal.add("Modem restart: telephony refused, so through AT+GOOGCPRESET", slot)
        }
        restartedAt = SystemClock.elapsedRealtime()
        prefs.edit().apply { for (key in prefs.all.keys) if (key.startsWith("started_")) remove(key) }.apply()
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

    private class Mode(val mode: NrMode?, val off: Boolean, val byDefault: Boolean, val text: String)

    private fun section(slot: Int, label: String): EngScreen = menu.pick(menu.open(slot), label)

    /** Null on a menu without "Multi Band Selection" ([noBandPage]); its band pages are journaled once a run. */
    private fun readBands(slot: Int): Bands? {
        val top = menu.open(slot)
        if (noBandPage(top)) {
            noteBandPages(slot, top)
            return null
        }
        val screen = menu.pick(top, BANDS_PAGE)
        return Bands(screen.has("Manual Mode : ON"), parseLists(screen))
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
        for (label in pages) {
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
        val screen = section(slot, "NR MODE SETTING")
        // "NR: NSA(0x1)", then "NR mode is Default(user)" or "NR mode is Manual".
        val value = screen.lines.firstOrNull { it.text.startsWith("NR:") }?.text?.substringAfter(':')?.trim().orEmpty()
        val name = value.substringBefore('(').trim().uppercase()
        val mode = when (name) {
            "NSA" -> NrMode.NSA
            "SA" -> NrMode.SA
            "SA+NSA", "NSA+SA" -> NrMode.BOTH
            else -> null
        }
        val byDefault = screen.lines.any { it.text.contains("mode is Default", ignoreCase = true) }
        return Mode(mode, name.startsWith("DISABLE"), byDefault, value)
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
        when (command) {
            is ForcingCommand.Technologies -> {
                if (read == null) return nvTechnologies(slot, command.technologies, mode)
                // GSM, UMTS and LTE by band lists (empty: off; re-enabled: the modem's own bands), NR by its mode.
                val wanted = BY_LISTS.associateWith { family ->
                    if (RATS[family] in command.technologies) current[family].orEmpty().ifEmpty { defaults[family].orEmpty() } else emptySet()
                }
                if (BY_LISTS.all { wanted[it].isNullOrEmpty() } && Rat.NR !in command.technologies) throw IOException("nothing would be left to use")
                // An LTE lock writes "LTE, all bands", with numbers the list has no line for: LTE stays on under it.
                if (Rat.LTE !in command.technologies && heldLte(slot) != null) throw IOException("the LTE cell lock keeps LTE on; release it first")
                val changed = wanted.filterTo(HashMap()) { (family, bands) -> bands != current[family].orEmpty() }
                // The NR NSA list was emptied with LTE (see setBands): restore the modem's own along with LTE.
                if (current[BandFamily.LTE].isNullOrEmpty() && !wanted[BandFamily.LTE].isNullOrEmpty() && current[BandFamily.NR_NSA].isNullOrEmpty()) {
                    changed[BandFamily.NR_NSA] = defaults[BandFamily.NR_NSA].orEmpty()
                }
                if (changed.isNotEmpty()) setBands(slot, changed, defaults, mode)
                val nrOn = Rat.NR in command.technologies
                if (nrOn && mode.off) resetMode(slot)
                if (!nrOn && !mode.off) pickMode(slot, "Disable")
            }
            is ForcingCommand.Bands -> {
                if (read == null) return nvSetBands(slot, command.family, command.bands, mode)
                setBands(slot, mapOf(command.family to command.bands), defaults, mode)
            }
            is ForcingCommand.Mode -> pickMode(slot, MODE_NAMES.getValue(command.mode))
            is ForcingCommand.LockCells -> {
                val wanted = (listOf(command.earfcn) + command.more).distinct()
                if (wanted.size > 1) {
                    lockChannels(slot, wanted)
                } else {
                    // Without a record a lock could be neither confirmed nor released.
                    if (lteRecord(slot) == null) throw IOException("this modem does not report its LTE cell lock, so the app sets none")
                    // The modem keeps one lock: channels locked through NV go first.
                    if (heldChannels(slot).channels != null) releaseChannels(slot)
                    // NV holds channels only: a PCI asked for is left out.
                    if (lteByNv) channels.lock(slot, wanted) else lockCell(slot, nr = false, command.earfcn, command.pcis.firstOrNull(), read, defaults)
                }
            }
            is ForcingCommand.LockNrCell -> lockCell(slot, nr = true, command.arfcn, command.pci, read, defaults)
            // The modem holds one lock at a time (the last "Done" wins), so either release clears it.
            ForcingCommand.ReleaseCells, ForcingCommand.ReleaseNrCell -> releaseCell(slot, defaults, mode, read)
            // Not in the menu: Android's network selection, through telephony.
            is ForcingCommand.LockPlmn -> {
                val code = "%03d".format(command.mcc) + command.mnc.toString().padStart(command.mncDigits, '0')
                // Not registered there (another operator's network, out of range): the choice stays, and limited
                // service on that network is what such a lock is for. A failure only if Android dropped it.
                if (!menu.chooseNetwork(subscription(slot), code)) {
                    if (network(slot)?.holds(PlmnLock(true, command.mcc, command.mnc, command.mncDigits)) == false) throw IOException("Android did not keep network $code")
                    ModemJournal.add("PLMN lock $code: not registered there, the choice stays", slot)
                }
            }
            ForcingCommand.ReleasePlmn -> menu.chooseNetwork(subscription(slot), null)
            is ForcingCommand.Usage -> setUsage(slot, command.usage)
            is ForcingCommand.LockCellOf -> throw IOException("Shannon: the menu has no ${command.rat.label} cell lock")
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
                    if (!modeNow.byDefault) resetMode(slot) else if (nvCleared) adopt(slot, modeNow)
                }
                steps.run("PLMN lock") { if (network(slot)?.manual == true) menu.chooseNetwork(subscription(slot), null) }
                if (command.state.usageForced) command.state.usageBefore?.let { before -> steps.run("Usage setting") { setUsage(slot, before) } }
                steps.failure()?.let { throw IOException(it) }
            }
        }
    }

    /**
     * Ticks exactly [wanted] in the "Multi Band Selection" lists and applies with "Done", or returns to the modem's own
     * choice when the result equals it. "Done" also sets the NR mode from the NR lines, so the previous mode is
     * restored. Throws with the modem's message when it refuses.
     */
    private fun setBands(slot: Int, wanted: Map<BandFamily, Set<Int>>, defaults: Map<BandFamily, Set<Int>>, mode: Mode, force: Boolean = false) {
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
        // missing, apply the current bands first, then the rest with one "Done" (LTE emptied but for NSA is refused).
        if (BandFamily.NR_NSA in changes && !manual) {
            setBands(slot, mapOf(BandFamily.LTE to now[BandFamily.LTE].orEmpty()), defaults, mode, force = true)
            setBands(slot, changes, defaults, mode)
            return
        }
        for ((family, bands) in changes) {
            var list = menu.pick(screen, MENU_NAMES.getValue(family))
            val offered = list.lines.mapNotNull { line -> bandNumber(family, line.label)?.let { band -> band } }.toSet()
            fun line(band: Int) = list.lines.firstOrNull { bandNumber(family, it.label) == band }
            val ticked = list.lines.filter { it.checked == true }.mapNotNull { bandNumber(family, it.label) }.toSet()
            val untick = ticked - bands
            val tick = (bands intersect offered) - ticked
            if (untick.isEmpty() && tick.isEmpty()) {
                screen = menu.back()
                continue
            }
            if (!bands.all { it in offered }) throw IOException("the ${MENU_NAMES[family]} list has no ${(bands - offered).sorted().joinToString(", ")}")
            // Most bands wanted: tick all, then untick the rest.
            if (bands.size * 2 > offered.size && tick.size > 1) {
                list = pickAll(list)
                for (band in offered - bands) line(band)?.takeIf { it.checked == true }?.let { list = menu.select(it) }
            } else {
                for (band in untick + tick) line(band)?.let { list = menu.select(it) }
            }
            val got = list.lines.filter { it.checked == true }.mapNotNull { bandNumber(family, it.label) }.toSet()
            if (got != (bands intersect offered)) throw IOException("the ${MENU_NAMES[family]} list did not take the bands")
            screen = menu.back()
        }
        val answer = menu.pick(screen, "Done", until = BANDS_PAGE)
        // "Manual Band Setting Failed" and the reason, instead of the page.
        if (answer.has("Failed")) throw IOException(answer.lines.filterNot { it.text.startsWith("Notice!") }.joinToString(" ") { it.text.trim() })
        if (answer.stale) throw IOException("the modem did not take the bands")
        restoreMode(slot, mode)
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
                put(BandFamily.NR_NSA, nr)
            }
            if (choice.gsm != null) put(BandFamily.GSM, GSM_ALL)
            if (choice.hasWcdma && wcdma != null) put(BandFamily.WCDMA, wcdma)
        }
        val now: Map<BandFamily, Set<Int>> = buildMap {
            put(BandFamily.LTE, choice.lte ?: lte)
            if (nr.isNotEmpty()) {
                put(BandFamily.NR_SA, choice.sa ?: nr)
                put(BandFamily.NR_NSA, choice.nsa ?: nr)
            }
            choice.gsm?.let { put(BandFamily.GSM, it) }
            own[BandFamily.WCDMA]?.let { all -> put(BandFamily.WCDMA, choice.wcdma ?: all) }
        }
    }

    /** The NV choice of the SIM in [slot]; null off a Pixel, or where the firmware lacks the items or the LTE list. */
    private fun nvView(slot: Int): NvView? {
        if (!ShannonNv.pixel) return null
        return try {
            val choice = nvBands.read(slot) ?: return null
            val lte = menuBands(slot, "Band Disable", "LTE Disable", BandFamily.LTE) ?: run {
                ModemJournal.add("Bands through NV: no LTE list in «Band Disable» › «LTE Disable»", slot)
                return null
            }
            // The modem's NR list where it has one, else the NR lines of a band page (opening it picks nothing).
            val nr = choice.supported.ifEmpty { menuBands(slot, "Band Selection", "NR/LTE", BandFamily.NR_SA).orEmpty() }
            if (nr.isEmpty()) ModemJournal.add("Bands through NV: no NR band list, NR's left out", slot)
            val wcdma = if (choice.hasWcdma) menuBands(slot, "Band Disable", "WCDMA Disable", BandFamily.WCDMA) else null
            ModemJournal.add(
                "Bands through NV: LTE ${choice.lte?.sorted() ?: "own"} of ${lte.sorted()}, NR SA ${choice.sa?.sorted() ?: "own"}, " +
                    "NSA ${choice.nsa?.sorted() ?: "own"} of ${nr.sorted()}, GSM ${choice.gsm?.sorted() ?: "-"}, WCDMA ${if (choice.hasWcdma) choice.wcdma?.sorted() ?: "own" else "-"}",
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
     * (opening the pages changes nothing; picking a band there would). NR takes only the NR lines. Kept per firmware.
     */
    private fun menuBands(slot: Int, section: String, page: String, family: BandFamily): Set<Int>? {
        val key = "nv_${family.name.lowercase()}_$firmware"
        prefs.getString(key, null)?.let { saved -> runCatching { JSONArray(saved) }.getOrNull()?.let { list -> return (0 until list.length()).map { list.optInt(it) }.toSet() } }
        val parent = menu.open(slot).item(section)?.let { menu.select(it) } ?: return null
        val list = parent.item(page)?.let { menu.select(it) } ?: return null
        val nr = family == BandFamily.NR_SA
        val bands = list.lines.filter { it.checked != null }.mapNotNull { if (nr) NvBands.nrBand(it.label) else bandNumber(family, it.label) }.toSet()
        if (bands.isEmpty()) return null
        prefs.edit().putString(key, JSONArray(bands.sorted()).toString()).apply()
        return bands
    }

    /** Sets [family] to [bands] through NV (all of them: the modem's own choice) and has the modem take it. */
    private fun nvSetBands(slot: Int, family: BandFamily, bands: Set<Int>, mode: Mode) {
        val view = nvView(slot) ?: throw IOException(NO_BAND_PAGE)
        val own = view.own[family] ?: throw IOException("this modem's ${family.title} bands are not set here")
        if (!own.containsAll(bands)) throw IOException("the modem has no ${family.title} ${(bands - own).sorted().joinToString(", ")}")
        if (family == BandFamily.LTE && bands.isEmpty() && heldLte(slot) != null) throw IOException("the LTE cell lock keeps LTE on; release it first")
        nvBands.set(slot, view.choice, family, bands.takeIf { it != own }, own)
        adopt(slot, mode)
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
        var changed = false
        for (family in families) {
            val on = RATS[family] in technologies
            if (on == view.now[family].orEmpty().isNotEmpty()) continue
            nvBands.set(slot, view.choice, family, if (on) null else emptySet(), view.own.getValue(family))
            changed = true
        }
        when {
            nr && mode.off -> resetMode(slot)
            !nr && !mode.off -> pickMode(slot, "Disable")
            changed -> adopt(slot, mode)
        }
    }

    /** Puts every NV list back to the modem's own choice; true if one changed (the caller has the modem take it). */
    private fun nvClear(slot: Int): Boolean {
        val view = nvView(slot) ?: return false
        val choice = view.choice
        val back = buildList {
            if (choice.lte != null) add(BandFamily.LTE)
            if (BandFamily.NR_SA in view.own && choice.sa != null && choice.sa != view.own[BandFamily.NR_SA]) add(BandFamily.NR_SA)
            if (BandFamily.NR_NSA in view.own && choice.nsa != null) add(BandFamily.NR_NSA)
            if (BandFamily.GSM in view.own && view.now[BandFamily.GSM] != view.own[BandFamily.GSM]) add(BandFamily.GSM)
            if (BandFamily.WCDMA in view.own && choice.wcdma != null) add(BandFamily.WCDMA)
        }
        for (family in back) nvBands.set(slot, choice, family, null, view.own[family].orEmpty())
        return back.isNotEmpty()
    }

    /**
     * Has the modem take band NV just written: setting the NR mode in the menu, even to the one in force, reloads its
     * band choice. A mode the app can't name is left alone and the modem restarted instead.
     */
    private fun adopt(slot: Int, mode: Mode) {
        when {
            mode.off -> pickMode(slot, "Disable")
            mode.mode != null -> pickMode(slot, MODE_NAMES.getValue(mode.mode))
            !restartNow(slot) -> throw IOException("the bands are stored, but the modem takes them only at its next start")
        }
    }

    private fun pickAll(list: EngScreen): EngScreen {
        val all = list.lines.firstOrNull { it.label.equals("set ALL", ignoreCase = true) } ?: throw IOException("no «set ALL» in «${list.title}»")
        return menu.select(all)
    }

    /** "Reset", "Done": the modem chooses bands and technologies itself again. */
    private fun automaticBands(slot: Int) {
        val screen = menu.pick(section(slot, "Multi Band Selection"), "Reset")
        menu.pick(screen, "Done", until = BANDS_PAGE)
    }

    private fun pickMode(slot: Int, label: String) {
        menu.pick(section(slot, "NR MODE SETTING"), label, quiet = MODE_QUIET_MS)
    }

    private fun resetMode(slot: Int) {
        val screen = section(slot, "NR MODE SETTING")
        menu.select(screen.lines.firstOrNull { it.label.startsWith("Reset", ignoreCase = true) } ?: throw IOException("no NR mode «Reset»"), quiet = MODE_QUIET_MS)
    }

    /**
     * Restores the NR mode from before "Done" set it from the NR lines. Its default follows the bands (NSA while the
     * modem chooses them, SA+NSA in manual mode), so the previous mode is set by name.
     */
    private fun restoreMode(slot: Int, before: Mode) {
        val after = readMode(slot)
        if (after.text == before.text) return
        when {
            before.off -> pickMode(slot, "Disable")
            before.mode != null -> pickMode(slot, MODE_NAMES.getValue(before.mode))
            else -> resetMode(slot)
        }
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
                var form = menu.pick(section(slot, "Frequency Lock"), "$name Cell Locking")
                val bands = menu.pick(form, "Freq Set Band")
                val line = if (band != null) {
                    bands.lines.firstOrNull { it.label.equals("$name $band", ignoreCase = true) } ?: throw IOException("the modem has no $name band $band")
                } else {
                    bands.lines.firstOrNull { it.label.startsWith("$name ", ignoreCase = true) && it.checked != null } ?: throw IOException("the modem lists no $name band")
                }
                if (line.checked != true) menu.select(line)
                form = menu.back()
                check(menu.pick(form, "Freq Set Freq"), if (nr) "ARFCN" else "EARFCN")
                if (!menu.type(channel.first).has(": ${channel.second}")) throw IOException("the modem did not take channel ${channel.first}")
                form = menu.back()
                check(menu.pick(form, "Freq Set PSCPCI"), "PCI")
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
        if (heldChannels(slot).channels != null) releaseChannels(slot)
        // This SIM's own lock only: the RIL's release also resets the PCI, which the modem shares between SIMs, so
        // releasing the other SIM's cell lock seen here ([lteLock]) would turn it into a channel lock.
        if (heldLte(slot) != null) {
            if (lteByNv) channels.release(slot) else menu.unlock(slot)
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
        menu.open(slot).item("Frequency Lock")?.let { menu.pick(menu.select(it), "Freq Lock Reset") }
        nrKnown = null
        if (heldLte(slot) != null || heldNr(slot) != null) throw IOException("the modem did not let go of the lock")
        val saved = prefs.getString("prelock_$slot", null)?.let { runCatching { JSONObject(it) }.getOrNull() }
        prefs.edit().remove(lockKey(slot)).remove("prelock_$slot").apply()
        // A menu without the band page has no band choice to restore.
        if (defaults == null || before == null) return
        if (saved == null) {
            // A lock this app didn't set: "LTE, all bands" is the lock's doing, not a choice to keep.
            val bands = readBands(slot) ?: return
            if (bands.manual && lockMade(bands.lists[BandFamily.LTE], defaults)) automaticBands(slot)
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
        if (!lteByNv && record?.let { lteLock(it) } != null) menu.unlock(slot)
        channels.lock(slot, earfcns)
        channelsKnown = null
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
     * neither can say) and the NR SA lock [nr].
     */
    private fun signature(slot: Int, lock: IntArray?, nr: CellLock?): String =
        (if (lock != null && lteByNv) NV_RECORD else "") + (lock?.take(4)?.joinToString("/") ?: "-") + "|" + (nr?.toString() ?: "") +
            (heldChannels(slot).channels?.let { "|channels " + it.joinToString(",") } ?: "")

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
            bands?.manual == true -> bands.lists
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
            lockOnRestart = true,
            lockPending = startedWith(slot, held) != held,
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

        /** After an NR mode is picked, the page redraws about 300 ms later. */
        private const val MODE_QUIET_MS = 450L

        /** Lists that decide manual mode: when all equal the modem's own, the modem chooses. */
        private val LISTED = listOf(BandFamily.LTE, BandFamily.WCDMA, BandFamily.GSM, BandFamily.NR_SA)

        /** Band choice for an NR SA lock on [band] ([keepToBand]): NR SA on that band only (NSA goes with LTE). */
        fun lockBands(band: Int): Map<BandFamily, Set<Int>> =
            mapOf(BandFamily.NR_SA to setOf(band), BandFamily.LTE to emptySet(), BandFamily.WCDMA to emptySet(), BandFamily.GSM to emptySet())

        /** Marks a [signature] whose LTE record is NV's channel lock. */
        private const val NV_RECORD = "nv "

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
         * section is there. A page drawn only in part is not taken for another menu.
         */
        fun noBandPage(top: EngScreen): Boolean =
            top.item(BANDS_PAGE) == null && (top.item("NR MODE SETTING") != null || top.item("Frequency Lock") != null)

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
