package com.efira.app.modem.qc

import com.efira.app.modem.BandFamily
import com.efira.app.modem.forcingFailures

/**
 * Sequences what the app does to a Qualcomm modem over the QMI pipe: reading what a SIM is locked to, changing it
 * (Forcing), and the two procedures that make the modem rebuild its capabilities. The requests are [QmiForcing]'s;
 * this class handles their order, waits and answers. [pause] sleeps (tests don't); [journal] gets the app log's text
 * for a SIM (1, 2).
 */
internal class QmiControl(
    private val pipe: QmiPipe,
    private val pause: (Long) -> Unit = { Thread.sleep(it) },
    private val journal: (sim: Int, text: String) -> Unit = { _, _ -> },
    /** The NR band list answer saved from earlier starts ([NrListsMemory]); null if not asked yet. */
    known: QmiNrLists? = null,
    /** Saves an NR band list answer that is permanent for this modem ([QmiForcing.lasting]). */
    private val keep: (QmiNrLists) -> Unit = {},
) {
    /** The modem hardware's bands, in the modem's naming (read once). */
    @Volatile
    var hardware: QmiHardware? = null
        private set

    /** Whether the modem keeps separate NSA and SA band lists, once asked ([probe]); per modem, not per SIM. */
    @Volatile
    var nrLists: QmiNrLists? = known
        private set

    /** Reads the hardware's bands (DMS band capability) on a dedicated client. */
    fun readHardware(): QmiHardware? {
        if (hardware == null) hardware = pipe.ask(QmiService.DMS, QmiHardware.REQUEST, waitMs = CONTROL_WAIT_MS, close = true).done?.let(QmiHardware::of)
        return hardware
    }

    /** Reads what the modem holds a SIM (1, 2) to now: its selection preference and both cell locks. */
    private fun held(sim: Int, sure: Boolean): QmiHeld {
        val answers = pipe.ask(QmiService.NAS, listOf(QmiSelection.REQUEST, QmiForcing.LTE_CELLS, QmiNrLock.REQUEST), simClient(sim, sure), waitMs = CONTROL_WAIT_MS)
        runCatching { readHardware() }
        val selection = answers[0].reply?.let(QmiSelection::of)
        return QmiHeld(
            selection, hardware, answers[1].reply?.let(QmiForcing::lteCells), answers[2].reply?.let(QmiNrLock::of), nrLists,
            failure = if (selection == null) "the modem does not tell what it holds: " + (QmiForcing.failure(answers[0]) ?: "an answer that does not read") else null,
        )
    }

    /**
     * Asks whether the modem keeps separate NSA and SA band lists ([QmiForcing.probe]) and takes an NR mode, with
     * no-op writes. A permanent answer goes to [keep], so the next app start does not ask again.
     */
    private fun probe(sim: Int, selection: QmiSelection) {
        fun ask(request: QmiRequest?) = request?.let { pipe.ask(QmiService.NAS, it, simClient(sim), write = true, waitMs = CONTROL_WAIT_MS) }
        val (sa, nsa) = QmiForcing.probe(selection).toList().map(::ask)
        val mode = ask(selection.nrMode?.let(QmiForcing::mode))
        val lists = QmiNrLists(QmiForcing.listTaken(sa), QmiForcing.listTaken(nsa), QmiForcing.valueTaken(mode))
        nrLists = lists
        if (QmiForcing.lasting(sa) && QmiForcing.lasting(nsa) && (mode == null || QmiForcing.lasting(mode))) keep(lists)
        fun said(answer: QmiPipe.Answer?) = if (answer == null) "not reported" else QmiForcing.failure(answer)?.takeUnless { QmiForcing.noEffect(answer) } ?: "taken"
        journal(sim, "NR band lists: " + when (lists.separate) {
            true -> "SA and NSA apart"
            false -> "one for both — SA: ${said(sa)}, NSA: ${said(nsa)}"
            null -> "not known — SA: ${said(sa)}, NSA: ${said(nsa)}"
        } + if (lists.mode == false) "; it takes no NR mode" else "")
    }

    /**
     * Forcing for a SIM (1, 2): reads what the modem holds, sends the requests [change] derives from it one by one
     * (none for a plain read), then reads until the modem shows them ([settled]), as it may acknowledge a change before
     * applying it.
     * A [change] this modem cannot take (throws IllegalArgumentException) is reported as the failure. The second value
     * is the error, null if none. A read writes nothing, except the first read on a modem whose NR band lists are not
     * known yet ([probe]), which writes each back unchanged.
     *
     * The requests are separate changes: one the modem refuses is reported (by name when there are several) and the
     * rest still go. "No effect" counts as taken; a request refused for what it is is not retried. With no answer at
     * all the rest are not sent, and are named.
     */
    fun control(sim: Int, change: ((QmiHeld) -> List<QmiRequest>)? = null): Pair<QmiHeld, String?> {
        var before = held(sim, sure = true)
        before.failure?.let { return before to it }
        // On the first read, probe which NR band lists the modem keeps; restoring all bands relies on it.
        if (before.unprobed) {
            before.selection?.let { probe(sim, it) }
            before = QmiHeld(before.selection, before.hardware, before.lteCells, before.nrLock, nrLists)
        }
        val requests = try {
            change?.invoke(before).orEmpty()
        } catch (unfit: IllegalArgumentException) {
            return before to (unfit.message ?: "the command does not fit this modem")
        }
        val several = requests.size > 1
        // Each failure under its request's name, then what was not sent.
        val failures = ArrayList<Pair<String, String>>()
        var unsent = emptyList<QmiRequest>()
        val taken = ArrayList<QmiRequest>()
        var silent = false
        for ((index, request) in requests.withIndex()) {
            var answer: QmiPipe.Answer? = null
            var failure: String? = null
            var off: RadioOff? = null
            // A modem busy searching (e.g. pushed off LTE by a lock it cannot keep) refuses a change it accepts a
            // moment later, so retry before giving up.
            for (attempt in 1..ATTEMPTS) {
                val got = pipe.ask(QmiService.NAS, request, simClient(sim), write = true, waitMs = CONTROL_WAIT_MS)
                answer = got
                failure = QmiForcing.failure(got)?.takeUnless { QmiForcing.noEffect(got) }
                if (failure == null) break
                // Refused with the radio on: retrying won't help, turning the radio off does.
                if (QmiForcing.notNow(got)) {
                    off = radioOff(sim, request, got)
                    failure = off.failure
                    break
                }
                if (QmiForcing.refusedForGood(got)) break
                if (attempt < ATTEMPTS) pause(RETRY_MS)
            }
            if (failure == null) {
                taken += request
                continue
            }
            // A separate NR list written blind (the modem never said whether it keeps one) and refused with 17: the
            // modem keeps one list for both, which the NR request before it has reset.
            val blind = if (several && answer?.reply?.error == QMI_MISSING_ARGUMENT) QmiForcing.blindList(request, before) else null
            if (blind != null) {
                journal(sim, "${QmiForcing.name(request)}: QMI error $QMI_MISSING_ARGUMENT, so the modem keeps one NR list for both")
                nrLists = QmiNrLists(if (blind == BandFamily.NR_SA) false else nrLists?.sa, if (blind == BandFamily.NR_NSA) false else nrLists?.nsa, nrLists?.mode)
                continue
            }
            failures += QmiForcing.name(request) to failure
            // No answer at all, with the radio on or off: the modem or the helper is away, and the rest would wait out
            // the same timeout.
            if (answer?.reply == null || off?.silent == true) {
                silent = true
                unsent = requests.drop(index + 1)
                break
            }
        }
        val failure = forcingFailures(failures, unsent.map(QmiForcing::name), several)
        // What went unanswered may still be applied, unseen until then.
        if (silent) pause(SETTLE_MS)
        var now = if (silent) held(sim, sure = false) else settled(sim, taken)
        // Reading the NR lock may fail briefly after changing it: retry until it answers.
        if (now.nrLock == null && taken.any(QmiForcing::changesNrLock)) {
            for (attempt in 2..ATTEMPTS) {
                pause(RETRY_MS)
                if (pipe.ask(QmiService.NAS, QmiNrLock.REQUEST, simClient(sim), waitMs = CONTROL_WAIT_MS).reply?.ok == true) break
            }
            now = held(sim, sure = false)
        }
        return now to (failure ?: now.failure)
    }

    /**
     * What the SIM is held to once it reads as [taken] asked ([QmiForcing.shownBy]), or after [SETTLE_MS] where it does
     * not (an X52 reads so at once).
     */
    private fun settled(sim: Int, taken: List<QmiRequest>): QmiHeld {
        var waited = 0L
        while (true) {
            val now = held(sim, sure = false)
            if (waited >= SETTLE_MS || taken.all { QmiForcing.shownBy(it, now) }) return now
            pause(SETTLE_STEP_MS)
            waited += SETTLE_STEP_MS
        }
    }

    /**
     * Resends [request], refused with the radio on ([refused]: "incompatible state"), with the radio off: modem to low
     * power, a pause, the request (retried while the modem settles), then the modem back online, always, even if the
     * request failed. This is airplane mode for the modem alone (Wi-Fi stays): both SIMs' radios are off for about two
     * seconds and the SIMs re-register. The X52 takes the LTE cell lock with the radio on; an SM8150
     * refused it every time. A modem that is not online (airplane mode, starting up) is left alone and the refusal
     * stands. The failure is null if the modem took the request, else the error; silent: the modem stopped answering
     * (the mode read, low power, the last resend or the last online request got no reply at all).
     */
    private fun radioOff(sim: Int, request: QmiRequest, refused: QmiPipe.Answer): RadioOff {
        val refusal = QmiForcing.failure(refused) ?: "refused"
        fun mode(mode: Int) = pipe.ask(QmiService.DMS, QmiModemMode.set(mode), write = true, waitMs = CONTROL_WAIT_MS, close = true)
        val read = pipe.ask(QmiService.DMS, QmiModemMode.READ, waitMs = CONTROL_WAIT_MS, close = true)
        val was = read.reply?.let(QmiModemMode::of)
        if (was == null) {
            val why = QmiForcing.failure(read) ?: "an answer that does not read"
            return RadioOff("$refusal, and reading the modem's mode for it: $why", silent = read.reply == null)
        }
        if (was != QmiModemMode.ONLINE) return RadioOff("$refusal, and the modem is not online to be put in low power for it", silent = false)
        val low = mode(QmiModemMode.LOW_POWER)
        QmiForcing.failure(low)?.let { return RadioOff("$refusal, and low power for it: $it", silent = low.reply == null) }
        var failure: String? = "not sent"
        var silent = false
        var online: String? = null
        var onlineSilent = false
        try {
            pause(LOW_POWER_SETTLE_MS)
            for (attempt in 1..ATTEMPTS) {
                val answer = pipe.ask(QmiService.NAS, request, simClient(sim, sure = true), write = true, waitMs = CONTROL_WAIT_MS)
                silent = answer.reply == null
                failure = QmiForcing.failure(answer)?.takeUnless { QmiForcing.noEffect(answer) }
                if (failure == null || QmiForcing.refusedForGood(answer)) break
                if (attempt < ATTEMPTS) pause(LOW_POWER_RETRY_MS)
            }
        } finally {
            // Back online, retried until the modem confirms (or says it already is).
            for (attempt in 1..ATTEMPTS) {
                val answer = mode(QmiModemMode.ONLINE)
                onlineSilent = answer.reply == null
                online = QmiForcing.failure(answer)?.takeUnless { QmiForcing.noEffect(answer) }
                if (online == null) break
                if (attempt < ATTEMPTS) pause(LOW_POWER_RETRY_MS)
            }
        }
        val what = QmiForcing.name(request)
        journal(sim, "$what: QMI error ${refused.reply?.error} with the radio on; sent with the radio off for a moment — " + (failure ?: "taken") + (online?.let { "; online again: $it" } ?: ""))
        val stranded = online?.let { "the modem did not go online again ($it): airplane mode on and off brings the radio back" }
        return RadioOff(
            when {
                failure != null && stranded != null -> "$failure with the radio off too; $stranded"
                failure != null -> "$failure with the radio off too"
                else -> stranded
            },
            silent || onlineSilent,
        )
    }

    private class RadioOff(val failure: String?, val silent: Boolean)

    /**
     * Detaches the SIM from the packet network and reattaches: detach, two seconds, attach. Null if the modem took both
     * steps, else the error. "No effect" means the state was already there: some modems (SM8550) reattach on
     * their own during the pause, so the attach does nothing; it is then sent once more so the SIM is not left
     * detached.
     */
    fun reattach(sim: Int): String? {
        val client = simClient(sim, sure = true)
        fun ask(attach: Boolean) = pipe.ask(QmiService.NAS, QmiForcing.attach(attach), client, write = true, waitMs = CONTROL_WAIT_MS)
        val detach = ask(false)
        if (QmiForcing.failure(detach) == null) {
            pause(REATTACH_PAUSE_MS)
            val attach = ask(true)
            if (!QmiForcing.noEffect(attach)) return QmiForcing.failure(attach)?.let { "detached, but the attach after it: $it" }
        } else if (!QmiForcing.noEffect(detach)) {
            return QmiForcing.failure(detach)?.let { "the detach: $it" }
        }
        // After a "no effect" answer, attach once more so the SIM is not left detached.
        val again = ask(true)
        return if (QmiForcing.noEffect(again)) null else QmiForcing.failure(again)
    }

    /**
     * Bars NR on the SIM's network ([mcc], [mnc]), so the SIM detaches from LTE and reattaches by itself, then lifts
     * the bar; the modem rebuilds its NR capabilities. Null if the modem took it, else the error.
     */
    fun nrCycle(sim: Int, mcc: Int, mnc: Int, threeDigits: Boolean): String? {
        val client = simClient(sim, sure = true)
        fun ask(request: QmiRequest) = pipe.ask(QmiService.NAS, request, client, write = true, waitMs = CONTROL_WAIT_MS)
        // The bar expires by itself after NR_BAR_MS in case lifting it below fails.
        QmiForcing.failure(ask(QmiForcing.barNr(mcc, mnc, threeDigits, NR_BAR_MS)))?.let { return "the modem did not take the NR bar: $it" }
        pause(1_000)
        val detached = ask(QmiForcing.LTE_DETACH)
        var lifted: String? = null
        for (attempt in 1..3) {
            if (attempt > 1) pause(500)
            lifted = QmiForcing.failure(ask(QmiForcing.LIFT_BARS))
            if (lifted == null) break
        }
        lifted?.let { return "the NR bar was not lifted ($it): it ends by itself within ${NR_BAR_MS / 1000} s" }
        return QmiForcing.failure(detached)?.let { "the detach from LTE: $it" }
    }

    companion object {
        /**
         * A SIM's own NAS client (SIM 1 or 2). Every client starts bound to SIM 1, so it is bound when the helper opens
         * it, and again every few seconds or before any write ([sure]): a restarted modem forgets its clients and keeps
         * answering a forgotten one for SIM 1 (an SM8550 reported SIM 1's cells under SIM 2 for minutes).
         */
        fun simClient(sim: Int, sure: Boolean = false) = QmiPipe.Client(sim, listOf(QmiForcing.bind(sim)), if (sure) 1 else REBIND_MS)

        /** A SIM's client is rebound after this long. */
        const val REBIND_MS = 5_000

        /** How long to wait for the answer to a change, or to a read alongside it. */
        const val CONTROL_WAIT_MS = 3_000

        /**
         * Tries per change and their spacing; [SETTLE_MS] is the longest the modem gets to show changes, read every
         * [SETTLE_STEP_MS].
         */
        const val ATTEMPTS = 4
        const val RETRY_MS = 1_500L
        const val SETTLE_MS = 1_200L
        const val SETTLE_STEP_MS = 100L

        /**
         * For [radioOff]: the wait after entering low power (an X52 refuses a request sent at once), and
         * between tries.
         */
        const val LOW_POWER_SETTLE_MS = 1_000L
        const val LOW_POWER_RETRY_MS = 500L

        /** Pause between detach and attach in [reattach]. */
        const val REATTACH_PAUSE_MS = 2_000L

        /** Longest NR bar [nrCycle] sets. */
        const val NR_BAR_MS = 30_000L
    }
}
