package com.efira.app.modem.shizuku

import com.efira.app.R
import com.efira.app.modem.CellRole
import com.efira.app.modem.OlderLockRules
import com.efira.app.modem.RadioCell
import com.efira.app.modem.Rat
import com.efira.app.modem.qc.gsmBandsForArfcn
import com.efira.app.modem.qc.lteBandsForEarfcn
import com.efira.app.modem.qc.nrBandsForArfcn
import com.efira.app.modem.qc.wcdmaBandsForUarfcn
import kotlinx.coroutines.delay

/** Phone traits the locks depend on. */
internal class Phone(
    /** Qualcomm radio: keeps its last band list, and may switch off RATs a request leaves out. */
    val qualcomm: Boolean,
    /** MediaTek radio: accepts a lock at once but may follow it only after a radio restart. */
    val mediatek: Boolean,
    /** "<maker>.<model>": the key for what was learnt about the radio. */
    val model: String,
    /** Samsung's own band menu is on the phone. */
    val samsungMenu: Boolean = false,
    /** The build fingerprint: what was learnt against one firmware is asked again after an update. */
    val firmware: String = "",
    /** The radio is known to say yes to 3G channels and hold none (a Pixel's, seen on an Exynos 5400). */
    val drops3gChannels: Boolean = false,
) {
    /** NR bands for radios that take only eight: those this phone has used, then the SIM country's. Set per change. */
    @Volatile
    var fewNrBands: List<Int> = emptyList()

    /** UMTS bands this phone has used, then the SIM country's: named first for 3G. */
    @Volatile
    var ownWcdmaBands: List<Int> = emptyList()
}

/**
 * Band and channel locks through Android 11's radio interface (system selection channels). Radios differ: one wants
 * the channels in sight named with the bands, one keeps its last list when told "anything", one switches off RATs a
 * request doesn't name, one accepts and stays put. So requests go out in the form this phone accepts, the phone is
 * watched afterwards, and what was learnt is kept ([Memory]).
 *
 * [sight] gives a SIM's cells (fresh: read after the call); null when none came in time. [restartRadio] cycles a SIM's
 * radio and returns what went wrong, if anything. [remembered] gives the channels of a RAT seen on the SIM's network
 * before, for radios that lock bands only by their channels.
 */
internal class SearchForcing(
    private val radio: PhoneRadio,
    private val memory: Memory,
    private val phone: Phone,
    private val sight: suspend (sim: Sim, fresh: Boolean) -> List<RadioCell>?,
    private val restartRadio: suspend (Sim) -> Remark?,
    private val log: (String) -> Unit = {},
    private val pause: suspend (Long) -> Unit = { delay(it) },
    /** Android's boot count; null where unknown. */
    private val boot: () -> Int? = { null },
    private val remembered: (sim: Sim, rat: Rat) -> List<Int> = { _, _ -> emptyList() },
) {
    /** The radio rejected a request (as opposed to: couldn't be asked, didn't answer). */
    private class Rejected(remark: Remark) : Refusal(remark)

    /** The radio didn't answer: it may lack such requests entirely, so another form won't help. */
    private class Unanswered : Refusal(Remark(R.string.shizuku_search_unanswered))

    // ── What is kept ──

    private fun key(sim: Sim) = "${PreferencesMemory.SEARCHES}.sim${sim.number}"

    private fun bootKey(sim: Sim) = "${PreferencesMemory.BOOT}.sim${sim.number}"

    /** Records what the SIM's radio was sent, and in which boot. */
    private fun keep(sim: Sim, text: String?) {
        memory[key(sim)] = text
        memory[bootKey(sim)] = boot()?.toString()
    }

    /**
     * The SIM's locks: what the app last sent, else the channels the radio reports. A request sent before the last
     * reboot may be gone: a radio that reports its locks is believed; otherwise the entry is marked [uncertain].
     */
    fun kept(sim: Sim): KeptSearches {
        val own = memory[key(sim)]?.let(KeptSearches::of)
        if (own == null || own.all.isEmpty() && phone.qualcomm) return leftBehind(sim, own)
        val now = boot() ?: return own
        val then = memory[bootKey(sim)]
        when {
            // Kept by a version that didn't record boots: taken as this boot's.
            then == null -> memory[bootKey(sim)] = now.toString()
            then.removeSuffix(UNKNOWN).toIntOrNull() == now || own.all.isEmpty() -> Unit
            else -> {
                val said = reported(sim)
                if (said == null) {
                    memory[bootKey(sim)] = "$now$UNKNOWN"
                } else {
                    // Still what was sent: keep the app's record (a band lock with channels reads back as channels).
                    fun plain(searches: List<Search>) = searches.map { Triple(it.rat, it.bands.sorted(), it.channels.sorted()) }.toSet()
                    if (plain(said) == plain(own.request())) {
                        memory[bootKey(sim)] = now.toString()
                    } else {
                        val holds = KeptSearches.reported(said)
                        log("SIM ${sim.number}: the phone started again and the radio no longer holds what it was sent (${own.text()}); it holds ${holds.text()}")
                        keep(sim, holds.text())
                        return holds
                    }
                }
            }
        }
        return own
    }

    /**
     * Locks the radio holds while the app holds none ([own]: the app's empty record, or null when it never sent one):
     * channels set elsewhere (only without a record), and a GSM list that left 1800 out ([narrowGsm]).
     */
    private fun leftBehind(sim: Sim, own: KeptSearches?): KeptSearches {
        val said = reported(sim) ?: return own ?: KeptSearches.NONE
        val pins = if (own == null) KeptSearches.reported(said).all else emptyList()
        return KeptSearches(listOfNotNull(narrowGsm(said)) + pins)
    }

    /**
     * GSM held as the four bands without 1800, as a request naming every band leaves a Qualcomm radio (its radio
     * interface drops 1800 from band lists): a lock, as only "anything" gives 1800 back. A Samsung radio lists bands of
     * its own while unlocked, so it is left out.
     */
    private fun narrowGsm(said: List<Search>): Kept? {
        if (!phone.qualcomm || samsung || unseen1800) return null
        val gsm = gsmOf(said).toSet()
        if (gsm != GsmBands.numbers(GsmBands.all).toSet() - GsmBands.DCS_1800) return null
        return Kept(Rat.GSM, GsmBands.names(gsm), emptyList(), pinned = false)
    }

    private val samsung: Boolean get() = phone.model.startsWith("samsung.", ignoreCase = true)

    /** True when the SIM's kept lock predates the last reboot and the radio can't report what it holds. */
    fun uncertain(sim: Sim): Boolean = memory[bootKey(sim)]?.endsWith(UNKNOWN) == true && memory[key(sim)]?.let(KeptSearches::of)?.all?.isNotEmpty() == true

    private fun reported(sim: Sim): List<Search>? = runCatching { radio.searches(sim.subId) }.getOrNull()

    private var wantsChannels: Boolean
        get() = memory["${PreferencesMemory.WANTS_CHANNELS}.${phone.model}"] != null
        set(value) {
            memory["${PreferencesMemory.WANTS_CHANNELS}.${phone.model}"] = if (value) "1" else null
        }

    private var namesEveryNetwork: Boolean
        get() = memory["${PreferencesMemory.NAMES_EVERY_NETWORK}.${phone.model}"] != null
        set(value) {
            memory["${PreferencesMemory.NAMES_EVERY_NETWORK}.${phone.model}"] = if (value) "1" else null
        }

    /**
     * This radio was seen holding an LTE or NR band lock without channels (not reading it as "no channel allowed"), so
     * later locks needn't be waited out.
     */
    private var bandsAloneHold: Boolean
        get() = memory["${PreferencesMemory.BANDS_ALONE}.${phone.model}"] != null
        set(value) {
            memory["${PreferencesMemory.BANDS_ALONE}.${phone.model}"] = if (value) "1" else null
        }

    /**
     * This firmware's MediaTek radio took a band lock and kept the phone outside it through a radio restart while a
     * cell of the band was in sight: it doesn't follow locks from Android, so later ones are refused before sending.
     */
    private var ignoresLocks: Boolean
        get() = memory["${PreferencesMemory.IGNORES_LOCKS}.${phone.model}"].let { it != null && it == phone.firmware }
        set(value) {
            memory["${PreferencesMemory.IGNORES_LOCKS}.${phone.model}"] = if (value) phone.firmware else null
        }

    private fun ignoresOlderKey(rat: Rat) = "${PreferencesMemory.IGNORES_OLDER}.${phone.model}.${rat.name.lowercase()}"

    /**
     * Whether the SIM can be locked to channels of [rat] (GSM or WCDMA). Never on Qualcomm: its radio interface keeps
     * only the channel's band, and any GSM list costs GSM 1800 ([gsm1800]).
     */
    fun locksOlder(rat: Rat): Boolean = !phone.qualcomm && !ignoresLocks && !(rat == Rat.WCDMA && phone.drops3gChannels) &&
        memory[ignoresOlderKey(rat)].let { it == null || it != phone.firmware }

    /** After "anything" this radio reported GSM without 1800: it doesn't give the band back, or its modem lacks it. */
    private var unseen1800: Boolean
        get() = memory["${PreferencesMemory.UNSEEN_1800}.${phone.model}"] != null
        set(value) {
            memory["${PreferencesMemory.UNSEEN_1800}.${phone.model}"] = if (value) "1" else null
        }

    /** "Anything" was seen to turn GSM 1800 back on. */
    private var restores1800: Boolean
        get() = memory["${PreferencesMemory.RESTORES_1800}.${phone.model}"] != null
        set(value) {
            memory["${PreferencesMemory.RESTORES_1800}.${phone.model}"] = if (value) "1" else null
        }

    /** How GSM 1800 stands on a Qualcomm radio that reports its lists. */
    enum class Gsm1800 {
        /** On, but a 2G or 3G lock turns it off, and this radio wasn't seen to give it back. */
        AT_RISK,

        /** Off beside a lock of other bands. */
        OFF,

        /** Off, and "anything" doesn't turn it on. */
        STAYS_OFF,
    }

    /** [Gsm1800] of [sim]; null where there is nothing to say: 1800 is safe, unknown, or GSM itself is locked. */
    fun gsm1800(sim: Sim, kept: KeptSearches): Gsm1800? {
        if (!phone.qualcomm || samsung || kept.bands(Rat.GSM) != null) return null
        val gsm = reported(sim)?.let(::gsmOf)?.ifEmpty { null } ?: return null
        return when {
            GsmBands.DCS_1800 in gsm -> Gsm1800.AT_RISK.takeUnless { restores1800 }
            unseen1800 -> Gsm1800.STAYS_OFF
            else -> Gsm1800.OFF
        }
    }

    /** What was learnt about this phone's radio, for the debug archive. */
    fun learnt(): String = "wants channels: $wantsChannels, holds bands alone: $bandsAloneHold, names every network: $namesEveryNetwork, " +
        "no GSM 1800 after release: $unseen1800, GSM 1800 back after release: $restores1800, ignores locks: $ignoresLocks, doesn't hold channels of: ${listOf(Rat.GSM, Rat.WCDMA).filter { memory[ignoresOlderKey(it)] != null }.map { it.label }}, first list: " +
        listOf("lte", "nr", "lte+nr").joinToString(", ") { "$it=${memory["${PreferencesMemory.FIRST_LIST}.${phone.model}.$it"] ?: 0}" }

    /** An old Qualcomm radio: can't report what it holds, and "anything" only restores its last list. */
    private fun silentQualcomm(sim: Sim): Boolean = phone.qualcomm && reported(sim) == null

    /** Per SIM, whether its radio failed to report what it holds the first time it was asked (reads come often). */
    private val silentSims = java.util.concurrent.ConcurrentHashMap<Int, Boolean>()

    /**
     * An old Qualcomm radio, asked once per SIM: one tested keeps only the last of the GSM and UMTS entries and leaves its
     * lists on "anything", so a 2G or 3G lock can't be taken back fully there.
     */
    fun oldQualcomm(sim: Sim): Boolean = phone.qualcomm && silentSims.getOrPut(sim.number) { reported(sim) == null }

    // ── Sending ──

    /** Sends one request; if refused, retries once with long band lists cut into eights ([cut]). */
    private fun deliver(sim: Sim, request: List<Search>, cut: Boolean = true) {
        if (sim.subId < 0) throw Refusal(Remark(R.string.shizuku_no_subscription))
        fun ask(list: List<Search>): Taken = try {
            radio.search(sim.subId, list)
        } catch (failure: NoSuchCall) {
            throw failure
        } catch (failure: Exception) {
            throw Refusal(Remark(R.string.shizuku_search_not_started), "${failure.javaClass.simpleName}: ${failure.message}")
        }
        var taken = ask(request)
        if (taken == Taken.NO && cut) {
            // Samsung's Snapdragon radio refuses an entry of more than eight bands.
            val pieces = request.flatMap { if (it.channels.isEmpty() && it.bands.size > FEW) it.bands.chunked(FEW).map { part -> Search(it.rat, part) } else listOf(it) }
            if (pieces.size != request.size) taken = ask(pieces)
        }
        when (taken) {
            Taken.YES -> Unit
            Taken.SILENT -> throw Unanswered()
            Taken.NO -> throw Rejected(if (request.any { it.bands.size > FEW }) Remark(R.string.shizuku_search_refused_long, FEW) else Remark(R.string.shizuku_search_refused))
        }
    }

    /** Sends [kept] to the radio in the form this phone accepts, and stores it. */
    private fun send(sim: Sim, kept: KeptSearches, known: Map<Rat, List<Int>>) {
        val request = kept.request()
        val unnamed = ALL_RATS.filter { rat -> (rat != Rat.NR || Rat.NR in known) && request.none { it.rat == rat } }.toSet()
        when {
            !phone.qualcomm -> deliver(sim, request)
            // "Anything": a newer Qualcomm radio interface then sets every band of the modem, GSM 1800 too, which no
            // list can name; an older one leaves the lists as they are.
            request.isEmpty() -> deliver(sim, request)
            namesEveryNetwork -> withEveryBand(sim, request, unnamed, known)
            else -> {
                // GSM and UMTS share one band mask in a Qualcomm modem: a list naming one leaves the other with none.
                // Some radio interfaces keep only the last of the two entries, so the lock goes last.
                val paired = listOfNotNull(partner(request, known)) + request
                val before = reported(sim)
                deliver(sim, paired)
                val after = reported(sim)
                fun List<Search>.has(rat: Rat) = any { it.rat == rat && it.bands.isNotEmpty() }
                if (before != null && after != null && (unnamed - paired.map { it.rat }.toSet()).any { before.has(it) && !after.has(it) }) {
                    log("the radio switched off the networks the lock did not name: from now on every request names them all")
                    namesEveryNetwork = true
                    withEveryBand(sim, request, unnamed, known)
                }
            }
        }
        keep(sim, kept.text())
    }

    /** Every band of GSM or UMTS where [request] names only the other of the two and it is not locked. */
    private fun partner(request: List<Search>, known: Map<Rat, List<Int>>): Search? {
        val named = request.map { it.rat }.toSet()
        return when {
            Rat.GSM in named && Rat.WCDMA !in named && Rat.WCDMA in known -> Search(Rat.WCDMA, fewWcdma())
            Rat.WCDMA in named && Rat.GSM !in named && Rat.GSM in known -> Search(Rat.GSM, GsmBands.numbers(GsmBands.all))
            else -> null
        }
    }

    /** Whether [work] went through; its failure goes into [failures]. */
    private inline fun trySend(failures: MutableList<Refusal>? = null, work: () -> Unit): Boolean = try {
        work()
        true
    } catch (failure: Refusal) {
        failures?.add(failure)
        false
    }

    /**
     * Sends [named] plus every band of the RATs in [open], for radios that must be told all they may use. Lists go from
     * longest to shortest (all bands; LTE up to B88 with old radios' NR bands; old radios' LTE bands; a few NR bands),
     * each retried with LTE in entries of eight, since one unknown band fails the whole request. Returns the NR bands
     * sent.
     */
    private fun withEveryBand(sim: Sim, named: List<Search>, open: Set<Rat>, known: Map<Rat, List<Int>>): List<Int> {
        val lte = known[Rat.LTE].orEmpty()
        val nr = known[Rat.NR].orEmpty()
        val lteLists = listOf(lte, lte.filter { it <= ANDROID_11_LAST_LTE }, lte.filter { it in OLD_LTE }, lte.filter { it in OLD_LTE })
        val nrLists = listOf(nr, nr.filter { it in OLD_NR }, nr.filter { it in OLD_NR }, phone.fewNrBands.filter { it in nr }.ifEmpty { nr.filter { it in OLD_NR }.take(FEW) })
        val mix = listOfNotNull("lte".takeIf { Rat.LTE in open }, "nr".takeIf { Rat.NR in open }).joinToString("+").ifEmpty { null }
        val firstKey = mix?.let { "${PreferencesMemory.FIRST_LIST}.${phone.model}.$it" }
        val first = firstKey?.let { memory[it]?.toIntOrNull() }?.coerceIn(0, LISTS * 2 - 1) ?: 0
        val sent = HashSet<List<Search>>()
        var last: Refusal? = null
        var onlyRejected = true
        for (attempt in first until LISTS * 2) {
            val size = if (attempt >= LISTS) FEW else Int.MAX_VALUE
            val lteOpen = if (Rat.LTE in open) lteLists[attempt % LISTS].chunked(size).map { Search(Rat.LTE, it) } else emptyList()
            val nrOpen = if (Rat.NR in open) nrLists[attempt % LISTS] else emptyList()
            val request = buildList {
                for (entry in named) {
                    if (entry.rat == Rat.LTE && entry.channels.isEmpty()) addAll(entry.bands.chunked(size).map { Search(Rat.LTE, it) }) else add(entry)
                }
                addAll(lteOpen)
                // Never split: of several NR entries only the last counts.
                if (nrOpen.isNotEmpty()) add(Search(Rat.NR, nrOpen))
                if (Rat.GSM in open) add(Search(Rat.GSM, GsmBands.numbers(GsmBands.all)))
                if (Rat.WCDMA in open) add(Search(Rat.WCDMA, fewWcdma()))
            }
            if (!sent.add(request)) continue
            try {
                deliver(sim, request, cut = false)
            } catch (failure: Refusal) {
                if (failure is Unanswered) throw failure
                if (failure !is Rejected) onlyRejected = false
                log("every band, list ${attempt + 1}: ${failure.detail ?: "refused"}")
                last = failure
                continue
            }
            // Later requests start from the list this phone accepted, but not a row's last: it omits likely NR bands.
            if (firstKey != null && last != null && onlyRejected && attempt > first) memory[firstKey] = (if (attempt % LISTS == LISTS - 1) attempt - 1 else attempt).toString()
            if (named.isEmpty() && lteOpen.size > 1) {
                // The phone kept only the last of several LTE entries, so every band can't be named: send "anything".
                val now = reported(sim)?.filter { it.rat == Rat.LTE }?.flatMap { it.bands }.orEmpty()
                if (now.isNotEmpty() && lteOpen.last().bands.containsAll(now)) {
                    deliver(sim, emptyList(), cut = false)
                    return emptyList()
                }
            }
            return nrOpen
        }
        throw last ?: Rejected(Remark(R.string.shizuku_search_refused))
    }

    /** One entry of UMTS bands to open 3G (old radios take no more): the phone's own first, then the most used. */
    private fun fewWcdma(): List<Int> = (phone.ownWcdmaBands + WCDMA_BY_USE).distinct().take(FEW).sorted()

    /**
     * Before releasing an old Qualcomm radio the app has locked, overwrites its saved lists with every band, or the
     * release would only restore the old lock. NR is not overwritten (it takes eight bands at most).
     */
    private fun overwriteLists(sim: Sim, freed: Set<Rat>, known: Map<Rat, List<Int>>) {
        if (memory[key(sim)] == null || !silentQualcomm(sim)) return
        if (Rat.LTE in freed) {
            val lte = known[Rat.LTE].orEmpty()
            for (list in listOf(lte, lte.filter { it <= ANDROID_11_LAST_LTE }, lte.filter { it in OLD_LTE }).distinct()) {
                val failures = ArrayList<Refusal>()
                if (trySend(failures) { deliver(sim, list.chunked(FEW).map { Search(Rat.LTE, it) }, cut = false) }) break
                log("LTE's saved list, ${list.size} bands: ${failures.first().detail ?: "refused"}")
            }
        }
        // GSM and UMTS share one band mask: both are named, or the one left out loses every band. Some radio interfaces
        // keep only the last entry, so a released RAT goes last.
        val older = if (Rat.GSM !in freed && Rat.WCDMA !in freed) emptyList() else listOfNotNull(
            Search(Rat.GSM, GsmBands.numbers(GsmBands.all)).takeIf { Rat.GSM in known },
            Search(Rat.WCDMA, fewWcdma()).takeIf { Rat.WCDMA in known },
        ).sortedBy { it.rat in freed }
        if (older.isNotEmpty() && !trySend { deliver(sim, older, cut = false) }) log("the saved lists of 2G and 3G were not taken")
    }

    // ── Cells in sight ──

    private fun bandsOf(cell: RadioCell): List<Int> {
        val channel = cell.arfcn ?: return listOfNotNull(cell.band)
        return when (cell.rat) {
            Rat.LTE -> lteBandsForEarfcn(channel)
            Rat.NR -> nrBandsForArfcn(channel.toLong())
            Rat.WCDMA -> wcdmaBandsForUarfcn(channel)
            Rat.GSM -> gsmBandsForArfcn(channel)
            Rat.CDMA, Rat.EVDO -> listOfNotNull(cell.band)
        }
    }

    /** Channels in sight on [bands] of a RAT (at most 32). */
    private fun channelsInSight(cells: List<RadioCell>, rat: Rat, bands: Collection<Int>): List<Int> =
        cells.filter { cell -> cell.rat == rat && cell.arfcn != null && (cell.band?.let { it in bands } ?: bandsOf(cell).any { it in bands }) }
            .mapNotNull { it.arfcn }.distinct().take(MOST_CHANNELS)

    /**
     * A band the phone is on despite the band lock ("B1"): the registered cell, and for NR a secondary carrier (never
     * marked registered). RATs with a channel lock are skipped, as their band lock is suspended.
     */
    fun strayBand(kept: KeptSearches, cells: List<RadioCell>): String? {
        for (lock in kept.bandLocks) {
            if (lock.bands.isEmpty() || kept.pins.any { it.rat == lock.rat }) continue
            val on = cells.filter { it.rat == lock.rat && (it.role == CellRole.PRIMARY || lock.rat == Rat.NR && it.role == CellRole.SECONDARY) }
            for (cell in on) {
                val bands = bandsOf(cell)
                if (bands.isNotEmpty() && bands.none { it in lock.bands }) return label(lock.rat, bands.first())
            }
        }
        return null
    }

    /** A channel of [rats] the phone is registered on despite a channel lock that leaves it out ("EARFCN 75"). */
    fun strayChannel(kept: KeptSearches, cells: List<RadioCell>, rats: List<Rat> = listOf(Rat.LTE, Rat.NR)): String? {
        for (rat in rats) {
            val locked = kept.channels(rat) ?: continue
            val on = cells.firstOrNull { it.rat == rat && it.role == CellRole.PRIMARY && it.arfcn != null && it.arfcn !in locked } ?: continue
            return "${channelName(rat)} ${on.arfcn}"
        }
        return null
    }

    /**
     * The phone's cells after it has had time to move: read at 8 s, then every 6 s while [astray], up to [rechecks]
     * times (a misread lock shows only seconds later). With [quick], the same time is spent in reads from 1.5 s, 2 s
     * apart, ending at the first one not astray. Null when no list came at all.
     */
    private suspend fun settled(sim: Sim, rechecks: Int, quick: Boolean, astray: (List<RadioCell>) -> Boolean): List<RadioCell>? {
        suspend fun round(times: Int): List<RadioCell>? {
            val step = if (quick) QUICK_STEP_MS else NEXT_LOOK_MS
            val looks = if (quick) ((FIRST_LOOK_MS - QUICK_LOOK_MS + times * NEXT_LOOK_MS) / QUICK_STEP_MS).toInt() else times
            // Each look is logged with its time, so a debug archive shows how long a phone takes to follow a lock.
            val began = System.currentTimeMillis()
            var number = 0
            fun looked(cells: List<RadioCell>?) = log(
                "SIM ${sim.number}, look ${++number} at +${seconds(began)}: " + when {
                    cells == null -> "no reading came"
                    astray(cells) -> "not where the lock wants it — ${whereabouts(cells)}"
                    else -> "nothing against the lock — ${whereabouts(cells)}"
                },
            )
            log("SIM ${sim.number}: the lock is out, watching where the phone goes — first look after ${(if (quick) QUICK_LOOK_MS else FIRST_LOOK_MS) / 1000.0} s, then every ${step / 1000} s, $looks more at most")
            pause(if (quick) QUICK_LOOK_MS else FIRST_LOOK_MS)
            var cells = sight(sim, true)
            looked(cells)
            var missed = if (cells == null) 1 else 0
            repeat(looks) {
                val now = cells
                if (now != null && !astray(now) || missed >= 2) return cells
                pause(step)
                val next = sight(sim, true)
                looked(next)
                if (next == null) missed++ else {
                    missed = 0
                    cells = next
                }
            }
            return cells
        }
        if (!phone.mediatek) return round(rechecks)
        val first = round(DEFAULT_RECHECKS)
        if (first != null && !astray(first)) return first
        restartRadio(sim)?.let { log("the radio was not restarted after the lock") }
        return round(rechecks)
    }

    private fun seconds(since: Long): String = "%.1f s".format(java.util.Locale.US, (System.currentTimeMillis() - since) / 1000.0)

    /** The cells the phone is on, for the log: "LTE B8 3500", "NR n3 368910 + NR n78 628800", or none. */
    private fun whereabouts(cells: List<RadioCell>): String =
        cells.filter { it.role == CellRole.PRIMARY || it.role == CellRole.SECONDARY }.joinToString(" + ") { cell ->
            listOfNotNull(cell.rat.label, bandsOf(cell).firstOrNull()?.let { label(cell.rat, it) }, cell.arfcn?.toString()).joinToString(" ")
        }.ifEmpty { "on no cell" }

    // ── Bands ──

    /** [was] with [changes]' band locks applied (empty bands release a RAT), and those RATs' channel locks dropped. */
    private fun withBands(was: KeptSearches, changes: Map<Rat, List<Int>>, known: Map<Rat, List<Int>>, cells: List<RadioCell>, channels: Boolean): KeptSearches {
        val locks = ALL_RATS_BY_NEWNESS.mapNotNull { rat ->
            val every = known[rat] ?: return@mapNotNull null
            val bands = (changes[rat] ?: was.bands(rat).orEmpty()).distinct().sorted()
            if (bands.isEmpty() || bands.containsAll(every)) return@mapNotNull null
            val seen = if (channels && (rat == Rat.LTE || rat == Rat.NR)) {
                // An unchanged lock keeps the channels it was sent with when none is in sight now.
                channelsInSight(cells, rat, bands).ifEmpty { if (rat in changes) emptyList() else was.bandLocks.lastOrNull { it.rat == rat }?.channels.orEmpty() }
            } else {
                emptyList()
            }
            Kept(rat, bands, seen, pinned = false)
        }
        return KeptSearches(locks + was.pins.filter { it.rat !in changes })
    }

    /** Locks one RAT to [bands] ([known]: bands per RAT). Returns remarks; on a [Refusal] the previous locks remain. */
    suspend fun lockBands(sim: Sim, rat: Rat, bands: List<Int>, known: Map<Rat, List<Int>>): List<Remark> {
        if (rat == Rat.GSM && 1800 in bands && phone.qualcomm) {
            // Qualcomm's radio interface has no DCS 1800 in its GERAN mapping: the band is dropped from any list it gets.
            val rest = bands - 1800
            if (rest.isEmpty()) throw Refusal(Remark(R.string.shizuku_gsm_1800_alone))
            return listOf(Remark(R.string.shizuku_gsm_1800_left_out, rest.map { label(rat, it) })) + lockTo(sim, rat, rest, known)
        }
        if (phone.mediatek && (rat == Rat.LTE || rat == Rat.NR)) return channelLockTo(sim, rat, bands, known)
        return lockTo(sim, rat, bands, known) + listOfNotNull(gsm1800Note(sim, kept(sim), known))
    }

    private suspend fun lockTo(sim: Sim, rat: Rat, bands: List<Int>, known: Map<Rat, List<Int>>): List<Remark> {
        val was = kept(sim)
        val saved = memory[key(sim)]
        if (rat == Rat.NR && bands.size > FEW && silentQualcomm(sim)) throw Refusal(Remark(R.string.shizuku_nr_too_many, FEW))
        val cells = sight(sim, false).orEmpty()
        val registered = cells.any { it.role == CellRole.PRIMARY }
        val modern = rat == Rat.LTE || rat == Rat.NR
        // No cell on the chosen bands in sight: the lock can only name bands, and the phone has to find one.
        val unseen = modern && channelsInSight(cells, rat, bands).isEmpty()
        val needsCell = Refusal(Remark(R.string.shizuku_needs_cell, rat.label))
        if (unseen && !registered && wantsChannels) throw needsCell
        val blind = unseen && registered && !(rat == Rat.NR && cells.any { it.rat == Rat.NR && bandsOf(it).any { band -> band in bands } })
        if (blind) log("no cell is in sight on the chosen ${rat.label} bands: the lock goes out with the bands alone")

        val notes = ArrayList<Remark>()
        var kept = withBands(was, mapOf(rat to bands), known, cells, wantsChannels)
        val failures = ArrayList<Refusal>()
        var done = trySend(failures) { send(sim, kept, known) }
        if (!done && failures.last() !is Unanswered && phone.qualcomm) {
            // One band the modem doesn't know makes it refuse the whole list: retry without the newer ones.
            shorter(kept).firstOrNull { shorter -> trySend { send(sim, shorter, known) } }?.let { shorter ->
                val left = kept.bandLocks.flatMap { lock -> (lock.bands - shorter.bands(lock.rat).orEmpty().toSet()).map { label(lock.rat, it) } }
                notes += Remark(R.string.shizuku_bands_left_out, left)
                kept = shorter
                done = true
            }
        }
        if (!done) {
            val failure = failures.first()
            when {
                failure is Unanswered -> throw failure
                blind -> throw if (wantsChannels) needsCell else failure
                modern && !wantsChannels -> {
                    if (unseen) throw needsCell
                    kept = withBands(was, mapOf(rat to bands), known, cells, channels = true)
                    send(sim, kept, known)
                    wantsChannels = true
                    notes += Remark(R.string.shizuku_with_channels)
                }
                rat == Rat.GSM && bands == listOf(1800) -> throw Refusal(Remark(R.string.shizuku_no_gsm_1800))
                else -> throw failure
            }
        }

        if (!modern && !phone.qualcomm) dropped(sim, rat, was, saved, known) { it.bands.isNotEmpty() }
        if (blind) {
            // Finding a cell on the chosen bands means the radio obeys: no need to wait longer.
            val now = settled(sim, BLIND_RECHECKS, quick = true) { !it.onModern() || strayBand(kept, it) != null }
            if (now == null) {
                log("no cell list came after the lock: it stays, unchecked")
                return notes
            }
            if (!now.onModern()) revert(sim, was, saved, rat, known)
            strayBand(kept, now)?.let { notes += ignored(rat, it) }
            return notes
        }
        // Bands alone to a radio not yet known: give it time to show how it handles them. A phone on no cell is still
        // searching, or was left without one.
        val unknown = modern && !wantsChannels && !bandsAloneHold
        val now = settled(sim, DEFAULT_RECHECKS, quick = !unknown) { !it.onCell() || strayBand(kept, it) != null } ?: return notes
        if (unknown && now.onModern()) bandsAloneHold = true
        // Never left without service: back to the bands of before.
        if (modern && registered && !now.onCell()) revert(sim, was, saved, rat, known)
        if (modern && !wantsChannels && now.onCell() && !now.onModern()) {
            // Some Shannon radios read a bands-only lock as "no channel allowed" and fall back to 2G or 3G.
            if (unseen) revert(sim, was, saved, rat, known)
            wantsChannels = true
            kept = withBands(was, mapOf(rat to bands), known, cells, channels = true)
            send(sim, kept, known)
            notes += Remark(R.string.shizuku_fell_back)
            return notes
        }
        strayBand(kept, now)?.let { notes += ignored(rat, it) }
        return notes
    }

    // ── MediaTek ──

    /**
     * MediaTek's radio turns a system selection request into the modem's own channel lock (`+EMMCHLCK`: off, one entry
     * per RAT with a band mask and the channels listed, on) and takes no NR entry. An entry without channels is no band
     * lock: the phone keeps its cell, or finds none once it searches. So bands go out with their channels, those in
     * sight and those seen on the SIM's network before; with none known the lock is refused before anything is sent.
     */
    private suspend fun channelLockTo(sim: Sim, rat: Rat, bands: List<Int>, known: Map<Rat, List<Int>>): List<Remark> {
        if (ignoresLocks) throw Refusal(Remark(R.string.shizuku_mtk_ignores_locks))
        val was = kept(sim)
        val saved = memory[key(sim)]
        val cells = sight(sim, false).orEmpty()
        val inSight = channelsInSight(cells, rat, bands)
        val before = remembered(sim, rat).filter { channel -> bandsOfChannel(rat, channel).any { it in bands } }
        val channels = (inSight + before).distinct().take(MOST_CHANNELS)
        if (channels.isEmpty()) throw Refusal(Remark(R.string.shizuku_mtk_needs_channel, rat.label, bands.map { label(rat, it) }))
        val kept = KeptSearches(withBands(was, mapOf(rat to bands), known, cells, channels = true).all.map { if (!it.pinned && it.rat == rat) it.copy(channels = channels) else it })
        val failures = ArrayList<Refusal>()
        if (!trySend(failures) { send(sim, kept, known) }) {
            val failure = failures.first()
            if (rat != Rat.NR || failure !is Rejected) throw failure
            // The radio switches its lock off before reading the entries, so the locks of before go out again.
            if (!trySend { send(sim, was, known) }) log("the locks of before were not sent again after the refused NR lock")
            keep(sim, saved)
            throw Refusal(Remark(R.string.shizuku_mtk_no_nr_lock))
        }
        log("SIM ${sim.number}: ${rat.label} ${bands.joinToString(" ") { label(rat, it) }} locked by ${channelName(rat)} ${channels.joinToString(" ")}")
        val held = Remark(R.string.shizuku_mtk_channels, channelName(rat), channels)
        // The phone moves only once it searches: a radio restart if it doesn't by itself.
        val now = settled(sim, if (inSight.isEmpty()) BLIND_RECHECKS else DEFAULT_RECHECKS, quick = true) { !it.onModern() || strayBand(kept, it) != null }
        if (now == null) {
            log("no cell list came after the lock: it stays, unchecked")
            return listOf(held)
        }
        if (!now.onModern()) revert(sim, was, saved, rat, known)
        val stray = strayBand(kept, now) ?: return listOf(held)
        // The watch restarted the radio: a phone still outside the channels was never held by them.
        log("SIM ${sim.number}: still on $stray after a radio restart: the radio doesn't follow the lock; back to the locks of before")
        if (inSight.isNotEmpty()) ignoresLocks = true
        if (!trySend { send(sim, was, known) }) log("the locks of before were not sent again")
        keep(sim, saved)
        throw Refusal(Remark(R.string.shizuku_mtk_lock_ignored, rat.label, stray))
    }

    private fun bandsOfChannel(rat: Rat, channel: Int): List<Int> = when (rat) {
        Rat.LTE -> lteBandsForEarfcn(channel)
        Rat.NR -> nrBandsForArfcn(channel.toLong())
        else -> emptyList()
    }

    private fun List<RadioCell>.onCell() = any { it.role == CellRole.PRIMARY }

    private fun List<RadioCell>.onModern() = any { it.role == CellRole.PRIMARY && (it.rat == Rat.LTE || it.rat == Rat.NR) }

    private fun ignored(rat: Rat, stray: String): Remark {
        val ignored = Remark(R.string.shizuku_band_lock_ignored, rat.label, stray)
        return if (phone.samsungMenu) Remark(R.string.shizuku_two_sentences, ignored, Remark(R.string.shizuku_samsung_hint)) else ignored
    }

    /**
     * Shorter band lists for a Qualcomm radio that refused [kept]: LTE up to B88, then only bands old radios know; NR
     * only bands old radios know. First one RAT shortened at a time, then all together.
     */
    private fun shorter(kept: KeptSearches): List<KeptSearches> {
        fun steps(lock: Kept): List<List<Int>> = when (lock.rat) {
            Rat.LTE -> listOf(lock.bands.filter { it <= ANDROID_11_LAST_LTE }, lock.bands.filter { it in OLD_LTE })
            Rat.NR -> listOf(lock.bands.filter { it in OLD_NR })
            else -> emptyList()
        }.filter { it.isNotEmpty() && it.size < lock.bands.size }.distinct()
        val ladders = kept.bandLocks.associateWith(::steps).filterValues { it.isNotEmpty() }
        fun with(replaced: Map<Kept, List<Int>>) = KeptSearches(kept.all.map { entry -> replaced[entry]?.let { entry.copy(bands = it) } ?: entry })
        val single = ladders.flatMap { (lock, steps) -> steps.map { with(mapOf(lock to it)) } }
        val together = (0 until (ladders.values.maxOfOrNull { it.size } ?: 0)).map { step -> with(ladders.mapValues { (_, steps) -> steps[minOf(step, steps.size - 1)] }) }
        return (single + together).distinct()
    }

    /** Restores the previous locks when a blind lock left the phone without a cell; always throws a [Refusal]. */
    private suspend fun revert(sim: Sim, was: KeptSearches, saved: String?, rat: Rat, known: Map<Rat, List<Int>>): Nothing {
        log("the phone is on no LTE or NR cell after the lock: back to the bands of before")
        if (was.bands(rat) == null) overwriteLists(sim, setOf(rat), known)
        if (!trySend { send(sim, was, known) }) throw Refusal(Remark(R.string.shizuku_blind_stuck))
        keep(sim, saved)
        if (phone.mediatek) restartRadio(sim)
        throw Refusal(Remark(R.string.shizuku_blind_back))
    }

    /** Releases one RAT's bands (and its channel lock); other RATs' locks stay. */
    suspend fun freeBands(sim: Sim, rat: Rat, known: Map<Rat, List<Int>>): List<Remark> {
        val was = kept(sim)
        val before = reportedBefore(sim)
        overwriteLists(sim, setOf(rat), known)
        val kept = withBands(was, mapOf(rat to emptyList()), known, emptyList(), channels = false)
        try {
            send(sim, kept, known)
        } catch (failure: Refusal) {
            if (failure is Unanswered || kept.request().isEmpty()) throw failure
            log("the release was refused: once more with every ${rat.label} band named")
            withEveryBand(sim, kept.request(), setOf(rat), known)
            keep(sim, kept.text())
        }
        return afterRelease(sim, setOf(rat), was, kept, known, before)
    }

    // ── Channels ──

    /**
     * Locks the SIM to one LTE or NR [channel] ([band]: its band). The interface holds no PCI; [pciAsked] only adds a
     * remark. Forms tried: band with channel, channel alone, then the band lock alone.
     */
    suspend fun lockChannel(sim: Sim, rat: Rat, channel: Int, band: Int, pciAsked: Boolean, known: Map<Rat, List<Int>>): List<Remark> =
        channelTo(sim, rat, channel, band, pciAsked, known) + listOfNotNull(gsm1800Note(sim, kept(sim), known))

    private suspend fun channelTo(sim: Sim, rat: Rat, channel: Int, band: Int, pciAsked: Boolean, known: Map<Rat, List<Int>>): List<Remark> {
        val was = kept(sim)
        val forms = listOf(
            KeptSearches(listOf(Kept(rat, listOf(band), listOf(channel), pinned = true)) + was.bandLocks),
            KeptSearches(listOf(Kept(rat, emptyList(), listOf(channel), pinned = true)) + was.bandLocks),
        )
        for (form in forms) {
            val failures = ArrayList<Refusal>()
            if (!trySend(failures) { send(sim, form, known) }) {
                if (failures.last() is Unanswered) throw failures.last()
                continue
            }
            val now = settled(sim, DEFAULT_RECHECKS, quick = true) { strayChannel(form, it) != null }
            val stray = now?.let { strayChannel(form, it) }
            return listOfNotNull(
                when {
                    stray != null -> Remark(R.string.shizuku_channel_ignored, stray)
                    // A Qualcomm modem usually keeps only to the channel's band: say so whether or not a PCI was asked.
                    phone.qualcomm -> Remark(R.string.shizuku_cells_hint_qualcomm)
                    pciAsked -> Remark(R.string.shizuku_cells_hint)
                    else -> null
                },
            )
        }
        // Fall back to a band lock, which replaces the RAT's own.
        send(sim, KeptSearches(listOf(Kept(rat, listOf(band), emptyList(), pinned = false)) + was.bandLocks.filter { it.rat != rat }), known)
        return listOf(Remark(R.string.shizuku_band_only, label(rat, band)))
    }

    /**
     * Locks the SIM to whole [channels] of [rat] (GSM or WCDMA). They hold it only while it is on that technology, which
     * is the caller's to see to. A radio may say yes and hold nothing: what it reports, if it does, and the channel the
     * SIM is on afterwards decide. A lock not held is taken back; one the radio dropped, or ignored with a locked cell
     * in sight, isn't tried again on this firmware.
     */
    suspend fun lockOlder(sim: Sim, rat: Rat, channels: List<Int>, pcs1900: Boolean, known: Map<Rat, List<Int>>): List<Remark> {
        if (!locksOlder(rat)) throw Refusal(Remark(R.string.shizuku_older_ignored, generation(rat)))
        val was = kept(sim)
        val saved = memory[key(sim)]
        val heard = sight(sim, false).orEmpty().any { it.rat == rat && it.arfcn in channels }
        val bands = channels.flatMap { channel ->
            val own = if (rat == Rat.GSM) gsmBandsForArfcn(channel) else wcdmaBandsForUarfcn(channel)
            if (own.isEmpty()) throw Refusal(Remark(R.string.shizuku_channel_no_band, channel))
            if (rat == Rat.GSM && own.size > 1) listOf(if (pcs1900) 1900 else 1800) else own
        }.distinct().sorted()
        val others = was.all.filterNot { it.pinned && it.rat == rat }
        var failure: Refusal? = null
        for (named in listOf(bands, emptyList())) {
            val form = KeptSearches(listOf(Kept(rat, named, channels, pinned = true)) + others)
            val failures = ArrayList<Refusal>()
            if (!trySend(failures) { send(sim, form, known) }) {
                failure = failures.last()
                if (failure is Unanswered) throw failure
                continue
            }
            dropped(sim, rat, was, saved, known) { it.channels.containsAll(channels) }
            val now = settled(sim, DEFAULT_RECHECKS, quick = true) { strayChannel(form, it, listOf(rat)) != null }
            val stray = now?.let { strayChannel(form, it, listOf(rat)) } ?: return emptyList()
            log("SIM ${sim.number}: still on $stray: the radio doesn't follow the lock; back to the locks of before")
            // With no locked cell in sight, staying put proves nothing about the radio.
            if (heard) memory[ignoresOlderKey(rat)] = phone.firmware
            sendBack(sim, was, saved, known)
            throw Refusal(Remark(R.string.shizuku_channel_ignored, stray))
        }
        throw failure ?: Rejected(Remark(R.string.shizuku_search_refused))
    }

    private fun generation(rat: Rat) = if (rat == Rat.GSM) "2G" else "3G"

    private suspend fun sendBack(sim: Sim, was: KeptSearches, saved: String?, known: Map<Rat, List<Int>>) {
        if (!trySend { send(sim, was, known) }) log("the locks of before were not sent again")
        keep(sim, saved)
        if (phone.mediatek) restartRadio(sim)
    }

    /**
     * Refuses a 2G or 3G lock just taken when the radio reports its locks and none of them is it ([held]). A Shannon
     * radio does so with 3G: it says yes, holds none of it and puts an earlier list of channels back in force, LTE's too.
     */
    private suspend fun dropped(sim: Sim, rat: Rat, was: KeptSearches, saved: String?, known: Map<Rat, List<Int>>, held: (Search) -> Boolean) {
        fun List<Search>.has() = any { it.rat == rat && held(it) }
        val said = settledReport(sim) { !it.has() } ?: return
        if (said.has()) return
        log("SIM ${sim.number}: the radio took a ${rat.label} lock and holds $said")
        memory[ignoresOlderKey(rat)] = phone.firmware
        sendBack(sim, was, saved, known)
        throw Refusal(Remark(R.string.shizuku_older_ignored, generation(rat)))
    }

    /** Releases the channel locks of [rats]; band locks stay (a suspended one applies again). */
    suspend fun freeChannels(sim: Sim, known: Map<Rat, List<Int>>, rats: Set<Rat> = ALL_RATS.toSet()): List<Remark> {
        val was = kept(sim)
        val pins = was.pins.filter { it.rat in rats }
        val freed = pins.map { it.rat }.filter { was.bands(it) == null }.toSet()
        val before = reportedBefore(sim)
        overwriteLists(sim, freed, known)
        val kept = KeptSearches(was.all - pins.toSet())
        send(sim, kept, known)
        return afterRelease(sim, freed, was, kept, known, before)
    }

    /** Releases everything. */
    suspend fun freeAll(sim: Sim, known: Map<Rat, List<Int>>): List<Remark> {
        val was = kept(sim)
        val held = was.all.map { it.rat }.toSet()
        val before = reportedBefore(sim)
        overwriteLists(sim, held + Rat.LTE, known)
        send(sim, KeptSearches.NONE, known)
        return afterRelease(sim, held, was, KeptSearches.NONE, known, before)
    }

    /** What a Qualcomm radio reports before a release, to tell after it what went missing. */
    private fun reportedBefore(sim: Sim): List<Search>? = if (phone.qualcomm && !phone.mediatek) reported(sim) else null

    /** Releases everything where no lock is known to be held: sends "anything", whatever the radio says. */
    fun letGo(sim: Sim) {
        trySend { deliver(sim, emptyList()) }
        keep(sim, KeptSearches.NONE.text())
    }

    /** Sends the kept locks again (Samsung's radio stops following its locks when the RATs change). */
    fun again(sim: Sim, known: Map<Rat, List<Int>>) {
        val kept = memory[key(sim)]?.let(KeptSearches::of)?.takeIf { it.all.isNotEmpty() } ?: return
        send(sim, kept, known)
    }

    /**
     * Follow-up after a release ([freed]: RATs released, [was]: previous locks, [kept]: remaining, [before]: what the
     * radio reported before). A MediaTek radio moves only after a restart. A Qualcomm one may keep the old lock or lose
     * a RAT, and is then told every band; after "anything" its modem takes every band it has, GSM 1800 too.
     */
    private suspend fun afterRelease(sim: Sim, freed: Set<Rat>, was: KeptSearches, kept: KeptSearches, known: Map<Rat, List<Int>>, before: List<Search>?): List<Remark> {
        if (phone.mediatek) {
            val failure = restartRadio(sim)
            return listOf(if (failure == null) Remark(R.string.shizuku_radio_restarted) else Remark(R.string.shizuku_radio_not_restarted, failure))
        }
        if (!phone.qualcomm) return emptyList()
        val request = kept.request()
        // A lock stays, and every network was named beside it.
        if (request.isNotEmpty() && namesEveryNetwork) return listOfNotNull(gsm1800Note(sim, kept, known))
        val check = { now: List<Search> -> amiss(now, before, freed, was, request, known) }
        val now = settledReport(sim) { check(it) != null || request.isEmpty() && !unseen1800 && gsmOf(it).let { gsm -> gsm.isNotEmpty() && GsmBands.DCS_1800 !in gsm } }
            ?: return listOfNotNull(Remark(R.string.shizuku_old_nr_bands, FEW).takeIf { Rat.NR in freed })
        val wrong = check(now)
        if (wrong == null) {
            if (request.isEmpty()) learn1800(before, now)
            return listOfNotNull(gsm1800Note(sim, kept, known))
        }
        log("after the release the radio reports $now: every band is named to it")
        if (wrong.lostOlder && request.isNotEmpty()) namesEveryNetwork = true
        val locked = request.map { it.rat }.toSet()
        val again = wrong.rats.flatMap { if (it == Rat.GSM || it == Rat.WCDMA) listOf(Rat.GSM, Rat.WCDMA) else listOf(it) }
        val open = (if (namesEveryNetwork || wrong.lostOlder) everyRat(known) else listOf(Rat.LTE) + again).toSet() - locked
        val nrOn = try {
            withEveryBand(sim, request, open, known)
        } catch (failure: Refusal) {
            if (failure is Unanswered) throw failure
            return listOf(Remark(R.string.shizuku_kept_lock))
        }
        var stayedOff = false
        if (request.isEmpty()) {
            val named = reported(sim)
            // "Anything" once more: a radio that goes back to its last lists now finds every band in them, and one that
            // resets takes GSM 1800 back too. One that brings the old lock back is told every band again.
            if (!trySend { deliver(sim, emptyList(), cut = false) }) {
                log("the request for «anything» after the lists was refused")
            } else {
                val after = settledReport(sim) { check(it) != null }
                // Only where the lists had mended it: a RAT missing after them too is one the modem lacks.
                if (after != null && check(after) != null && (named == null || check(named) == null)) {
                    log("after «anything» the radio reports $after: every band is named once more")
                    if (!trySend { withEveryBand(sim, request, open, known) }) log("every band named once more was refused")
                }
                val gsm = after?.let(::gsmOf).orEmpty()
                if (gsm.isNotEmpty() && GsmBands.DCS_1800 !in gsm && 1800 in known[Rat.GSM].orEmpty()) {
                    // Not even "anything" after the lists gives GSM 1800 back: a list without it is no lock on this radio.
                    stayedOff = !unseen1800
                    unseen1800 = true
                } else if (after != null) {
                    learn1800(before, after)
                }
            }
        }
        return listOfNotNull(
            Remark(R.string.shizuku_named_every_band),
            Remark(R.string.shizuku_nr_limit, FEW, nrOn.map { label(Rat.NR, it) }).takeIf { nrOn.size in 1..FEW },
            if (stayedOff) Remark(R.string.shizuku_gsm_1800_stayed_off) else gsm1800Note(sim, kept, known),
        )
    }

    /** What a release left wrong: RATs it switched off ([lostOlder]: 2G and 3G), and RATs to name again ([rats]). */
    private class Amiss(val lostOlder: Boolean, val rats: List<Rat>)

    /** What [now] shows wrong after a release that left [request]; null when nothing. */
    private fun amiss(now: List<Search>, before: List<Search>?, freed: Set<Rat>, was: KeptSearches, request: List<Search>, known: Map<Rat, List<Int>>): Amiss? {
        // Nothing reported after "anything": nothing narrows the radio.
        if (now.isEmpty() && request.isEmpty()) return null
        fun bands(rat: Rat) = now.filter { it.rat == rat }.flatMap { it.bands }
        val older = listOf(Rat.GSM, Rat.WCDMA).filter { rat -> request.none { it.rat == rat } }
        val lostOlder = older.isNotEmpty() && older.all { bands(it).isEmpty() }
        val lostLte = bands(Rat.LTE).isEmpty()
        // One of the two missing, with 1800 off too: left by a list naming the other alone, and "anything" changed
        // nothing. With 1800 on, the modem has reset itself and lacks what is missing.
        val lostOne = if (lostOlder || samsung || GsmBands.DCS_1800 in bands(Rat.GSM)) emptyList() else older.filter { it in known && bands(it).isEmpty() }
        // NR counts only where the radio reported it before: some radios never list it.
        val lostNr = Rat.NR in known && bands(Rat.NR).isEmpty() && before.orEmpty().any { it.rat == Rat.NR && it.bands.isNotEmpty() }
        // Still only on the bands it was locked to.
        val stuck = freed.filter { rat ->
            val locked = was.all.filter { it.rat == rat }.flatMap { if (rat == Rat.GSM) GsmBands.numbers(it.bands) else it.bands }
            val has = bands(rat)
            has.isNotEmpty() && locked.isNotEmpty() && locked.containsAll(has)
        }
        if (!lostOlder && !lostLte && !lostNr && lostOne.isEmpty() && stuck.isEmpty()) return null
        return Amiss(lostOlder, listOfNotNull(Rat.NR.takeIf { lostNr }) + lostOne + stuck)
    }

    /**
     * What the radio reports after a request, read once more [SECOND_LOOK_MS] later while it looks [unsettled]: sent
     * without a callback, a request may not show yet. Null for a radio that can't report.
     */
    private suspend fun settledReport(sim: Sim, unsettled: (List<Search>) -> Boolean): List<Search>? {
        val now = reported(sim) ?: return null
        if (!unsettled(now)) return now
        pause(SECOND_LOOK_MS)
        return reported(sim) ?: now
    }

    /** After "anything": whether it gave GSM 1800 back ([before]: what the radio reported before the release). */
    private fun learn1800(before: List<Search>?, now: List<Search>) {
        val gsm = gsmOf(now)
        if (gsm.isEmpty()) return
        unseen1800 = GsmBands.DCS_1800 !in gsm
        if (!unseen1800 && before != null && GsmBands.DCS_1800 !in gsmOf(before)) restores1800 = true
    }

    /**
     * Said when GSM 1800 is off after a change: a Qualcomm radio told the GSM bands as a list (beside a lock, or kept
     * from before a release) has no 1800 in it. Not where GSM itself is locked, or where the radio reports 1800 held.
     */
    private fun gsm1800Note(sim: Sim, kept: KeptSearches, known: Map<Rat, List<Int>>): Remark? {
        if (!phone.qualcomm || unseen1800 || 1800 !in known[Rat.GSM].orEmpty() || kept.bands(Rat.GSM) != null) return null
        val request = kept.request()
        val gsm = reported(sim)?.let(::gsmOf)
        val off = if (gsm != null) gsm.isNotEmpty() && GsmBands.DCS_1800 !in gsm else namesEveryNetwork && request.isNotEmpty()
        if (!off) return null
        return Remark(if (request.isEmpty()) R.string.shizuku_gsm_1800_stayed_off else R.string.shizuku_gsm_1800_off)
    }

    private fun gsmOf(said: List<Search>): List<Int> = said.filter { it.rat == Rat.GSM }.flatMap { it.bands }

    private fun everyRat(known: Map<Rat, List<Int>>): List<Rat> = ALL_RATS.filter { it != Rat.NR || Rat.NR in known }

    companion object {
        /** Bands per entry an old radio accepts, and NR bands an old Qualcomm radio holds. */
        const val FEW = 8

        /** Suffix on the boot count: rebooted since, and the radio couldn't report what it holds. */
        private const val UNKNOWN = "?"

        /** The last LTE band Android 11's radio interface knows. */
        private const val ANDROID_11_LAST_LTE = 88

        /** Parses band ranges: "1-3 5 7". */
        private fun bands(written: String): Set<Int> = written.split(' ').flatMapTo(HashSet()) { part -> part.substringBefore('-').toInt()..part.substringAfter('-').toInt() }

        /** LTE bands an old Qualcomm radio accepts in a request; any other makes it refuse the whole request. */
        private val OLD_LTE = bands("1-14 17-21 23-43 46-48 66 71")

        /** The same for NR: the sub-6 GHz bands of the first NR modems. */
        private val OLD_NR = bands("1-3 5 7 8 12 20 25 28 38 40 41 48 66 71 77-79")

        /** UMTS bands by share of world 3G: 2100, 900, 850, 1900, AWS, then Japan's and the rare 1800. */
        private val WCDMA_BY_USE = listOf(1, 8, 5, 2, 4, 19, 9, 3, 6)

        private const val LISTS = 4
        private const val MOST_CHANNELS = 32

        private val ALL_RATS = listOf(Rat.GSM, Rat.WCDMA, Rat.LTE, Rat.NR)
        private val ALL_RATS_BY_NEWNESS = listOf(Rat.LTE, Rat.NR, Rat.WCDMA, Rat.GSM)

        private const val FIRST_LOOK_MS = 8_000L
        private const val NEXT_LOOK_MS = 6_000L
        private const val QUICK_LOOK_MS = 1_500L
        private const val QUICK_STEP_MS = 2_000L
        private const val DEFAULT_RECHECKS = 2

        /** A second read of what the radio holds, for a request whose answer wasn't awaited. */
        private const val SECOND_LOOK_MS = 1_000L

        /** After a lock with no cell in sight the phone must search, so it gets longer. */
        private const val BLIND_RECHECKS = 8

        fun label(rat: Rat, band: Int): String = when (rat) {
            Rat.NR -> "n$band"
            Rat.GSM -> "$band"
            else -> "B$band"
        }

        /** [lockOlder]'s locks: whole channels, up to six as over the modem's own item, on a SIM held to their RAT. */
        val OLDER_RULES = OlderLockRules(channels = mapOf(Rat.GSM to 6, Rat.WCDMA to 6), codes = emptySet(), narrows = true)

        fun channelName(rat: Rat): String = when (rat) {
            Rat.LTE -> "EARFCN"
            Rat.WCDMA -> "UARFCN"
            else -> "ARFCN"
        }
    }
}
