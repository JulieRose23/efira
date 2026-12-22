package com.efira.app.modem.shizuku

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.PowerManager
import android.telecom.TelecomManager
import android.telephony.SubscriptionManager
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.efira.app.R
import com.efira.app.modem.AppFront
import com.efira.app.modem.ModemJournal
import com.efira.app.modem.SimSlots
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Keeps Samsung's `*#0011#` service mode resumed on an off-screen virtual display through Shizuku
 * ([ServiceModeHelper]), so [ShellSamsung] keeps receiving `ModemServiceMode:I` screens while other apps are in the
 * foreground. The state says what the reader gets, not only that the window is open: [Phase.READING] while it has fresh
 * figures, [Phase.NO_READINGS] with a [Reason] when it has had none for [NO_READINGS_MS].
 *
 * Switched on once ([turnOn]), it stays on: a session runs whenever the modem is read without root ([wake]) and opens
 * the window again after an unlock, after the user had the menu on the phone's own screen, or when the task went some
 * other way. While the menu is on the phone's screen it is left there: it reports from there as well. Its code dialed
 * while the window has it brings it there too ([ServiceModeHelper]).
 *
 * Where the shell may not start the menu, only its dialer code does, so after a restart of the phone (or once swiped out
 * of Recents) the code has to be dialed again. When the user asked for the start, the dialer is opened with it
 * ([Backend.dial]) and the window takes the menu as soon as it is heard; otherwise the session waits in
 * [Phase.SETUP_REQUIRED] until the menu has been opened and left.
 */
class ServiceModeWindow internal constructor(
    private val supported: () -> Boolean,
    private val unlocked: () -> Boolean,
    private val registerScreenOff: ((() -> Unit) -> () -> Unit),
    private val backend: Backend,
    private val stored: Stored,
    private val reader: () -> ServiceModeReading,
    private val dataSim: () -> Int? = { null },
    /** The menu is on the SIM's page: a reading now has its figures. */
    private val onOpened: () -> Unit = {},
    private val waits: Waits = Waits(),
    private val clock: () -> Long = System::currentTimeMillis,
    scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
) {
    enum class Phase { OFF, STARTING, DIALING, READING, NO_READINGS, WAITING_UNLOCK, SETUP_REQUIRED, ERROR }

    /** Why there are no readings, or why the window needs setup. */
    enum class Reason {
        /** The menu logs no rows. */
        SILENT,

        /** The menu shows a menu, not a SIM's page. */
        MENU,

        /** The page is of a kind not read. */
        UNREAD,

        /** The page is the other SIM's. */
        OTHER_SIM,

        /** The page's cell is not the serving cell of any SIM Android reports. */
        NO_MATCH,

        /** The SIM menu has no row for the chosen SIM. */
        NO_SIM_ROW,

        /** The menu's layout could not be read. */
        DUMP_FAILED,

        /** Closed again and again. */
        CLOSED,

        /** Not in Recents. */
        NOT_IN_RECENTS,

        /** Shizuku is not running or has not let the app in. */
        NO_SHIZUKU,

        /** Anything else: see [State.detail]. */
        OTHER,
    }

    /**
     * [sim]: the SIM (1 or 2) the menu is on or goes to next. [auto]: it follows the SIM the pages show. [onScreen]: the
     * figures come from the menu on the phone's own screen. [on]: switched on; with [Phase.OFF] a session starts once the
     * modem is read through Shizuku.
     */
    data class State(
        val phase: Phase = Phase.OFF,
        val sim: Int = 1,
        val reason: Reason? = null,
        val detail: String? = null,
        val auto: Boolean = false,
        val onScreen: Boolean = false,
        val on: Boolean = false,
    ) {
        /** Whether SIM [slot] (0-based) gets its figures from here, now or once they come. */
        fun covers(slot: Int): Boolean = on && (auto || sim - 1 == slot)
    }

    /** The user's choices, kept between runs. */
    interface Stored {
        /** Switched on. */
        var on: Boolean

        /** The SIM to read: 1, 2, or [AUTO]. */
        var sim: Int
    }

    internal sealed interface OpenResult {
        data class Opened(val kind: String?, val slot: Int?) : OpenResult
        data class SetupRequired(val reason: Reason, val message: String) : OpenResult
        data class Failed(val message: String) : OpenResult
    }

    /**
     * The helper's answer to `check`: open on the display, rows logged since the last check, the last screen's kind,
     * and where the task is when it is no longer on the display.
     */
    internal data class Check(val active: Boolean, val rows: Int? = null, val kind: String? = null, val where: String? = null)

    /** Waits of the sessions, ms. */
    internal class Waits(
        /** Between two checks of the open window. */
        val check: Long = 3_000L,
        /** Between two looks for the first figures after an open, and for the menu after its code. */
        val quick: Long = QUICK_MS,
        /** Before an open is tried again. */
        val retries: List<Long> = listOf(3_000L, 10_000L, 30_000L),
        /** A SIM shown this long is the one to read, not one shown in passing. */
        val follow: Long = 300L,
        /** Longer than another try for root takes, which stops and restarts the reading. */
        val rest: Long = 20_000L,
        /** Closed again and again ([CLOSINGS]), the window stays closed this long. */
        val closed: Long = 60_000L,
    )

    internal interface Backend {
        /** Whether Shizuku lets the app in; with [ask], after asking for it. */
        suspend fun ensureAllowed(ask: Boolean): Boolean

        /** Opens the menu on [sim]'s page; [anew]: from its SIM menu, whatever page it is on. */
        suspend fun open(sim: Int, anew: Boolean): OpenResult
        suspend fun check(): Check

        /** The menu is what the phone's own screen shows. */
        suspend fun onScreen(): Boolean

        /** Opens the dialer with the menu's code and presses its last key; false when there is no dialer. */
        suspend fun dial(): Boolean

        /** Tells the person in the dialer which key is left to press. */
        fun hint()

        /** Brings the app back to the front. */
        suspend fun front()
        fun close()
    }

    internal constructor(
        context: Context,
        stored: Stored,
        reader: () -> ServiceModeReading,
        onOpened: () -> Unit,
        scope: CoroutineScope,
    ) : this(
        supported = { ShellSamsung.windowSupported(context) },
        unlocked = {
            val pm = context.getSystemService(PowerManager::class.java)
            val km = context.getSystemService(KeyguardManager::class.java)
            (pm?.isInteractive != false) && (km?.isKeyguardLocked != true)
        },
        registerScreenOff = { onOff ->
            val app = context.applicationContext
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(c: Context, intent: Intent) {
                    if (intent.action == Intent.ACTION_SCREEN_OFF) onOff()
                }
            }
            ContextCompat.registerReceiver(app, receiver, IntentFilter(Intent.ACTION_SCREEN_OFF), ContextCompat.RECEIVER_NOT_EXPORTED)
            val undo: () -> Unit = { runCatching { app.unregisterReceiver(receiver) } }
            undo
        },
        backend = AppProcessBackend(context.applicationContext),
        stored = stored,
        reader = reader,
        dataSim = { SimSlots.slot(context, SubscriptionManager.getDefaultDataSubscriptionId()).takeIf { it in 0..1 }?.plus(1) },
        onOpened = onOpened,
        scope = scope,
    )

    private val workScope = scope

    /** The SIM the pages show (1 or 2); null until they said. */
    private var viewed: Int? = null

    /** The SIM the menu is on or goes to next. It changes only where the session is told ([aim], [launch]). */
    @Volatile
    private var aimed = stored.sim.coerceIn(1, 2)
    private val _state = MutableStateFlow(at(Phase.OFF))
    val state: StateFlow<State> get() = _state

    /** The SIM to read now: the chosen one, else the one on the pages, else the data SIM. */
    private fun target(): Int = stored.sim.takeIf { it == 1 || it == 2 } ?: viewed ?: runCatching(dataSim).getOrNull() ?: 1

    private fun at(phase: Phase, reason: Reason? = null, detail: String? = null, onScreen: Boolean = false) =
        State(phase, aimed, reason, detail, auto = stored.sim == AUTO, onScreen = onScreen, on = stored.on)

    /** The SIM slot (0-based) whose page the window has open; null while it has none. */
    @Volatile
    internal var openOn: Int? = null
        private set

    /** What the reader has now, also without the window (the menu on screen or in a pop-up). */
    internal fun reading(): ServiceModeReading = runCatching(reader).getOrDefault(ServiceModeReading.NONE)

    /** One-line summary for checks and the debug archive; null when switched off. */
    val status: String?
        get() {
            val s = _state.value
            val why = s.reason?.let { it.name.lowercase() + (s.detail?.let { d -> ": $d" } ?: "") } ?: s.detail
            val sim = "SIM ${s.sim}${if (s.auto) ", auto" else ""}"
            return when (s.phase) {
                Phase.OFF -> if (s.on) "ServiceMode window: on, not started" else null
                Phase.STARTING -> "ServiceMode window: starting ($sim)"
                Phase.DIALING -> "ServiceMode window: waiting for *#0011# in the dialer ($sim)"
                Phase.READING -> "ServiceMode window: reading ($sim${if (s.onScreen) ", from the screen" else ""})"
                Phase.NO_READINGS -> "ServiceMode window: no readings ($sim; ${why ?: "-"})"
                Phase.WAITING_UNLOCK -> "ServiceMode window: waiting for unlock ($sim)"
                Phase.SETUP_REQUIRED -> "ServiceMode window: setup required (${why ?: "dial *#0011#"})"
                Phase.ERROR -> "ServiceMode window: ${why ?: "error"}"
            }
        }

    /** The session the state speaks for; null when off. */
    private var session: Session? = null
    private var job: Job? = null
    private var following: Job? = null
    private var resting: Job? = null

    /** True on Android 10+ Samsung phones with Samsung's service mode app installed (or debug override). */
    fun available(): Boolean = supported()

    /** Switches the service mode on, or starts it over: the user asked, so Shizuku's prompt and the dialer may come up. */
    @Synchronized
    fun turnOn() {
        if (!supported()) return
        stored.on = true
        launch(asked = true)
    }

    /** Switches it off and closes the window. */
    @Synchronized
    fun turnOff() {
        stored.on = false
        stop()
    }

    /** The modem is read without root through Shizuku: a session runs from now on if the service mode is on. */
    @Synchronized
    fun wake() {
        resting?.cancel()
        resting = null
        if (stored.on && job?.isActive != true && supported()) launch(asked = false, polite = true)
    }

    /** That reading ended: the session goes too, unless it is back within [Waits.rest]. */
    @Synchronized
    fun rest() {
        if (_state.value.phase == Phase.OFF || resting?.isActive == true) return
        resting = workScope.launch {
            delay(waits.rest)
            stop()
        }
    }

    /** Changes the SIM to read (1, 2 or [AUTO]); a running session goes to it at once. */
    @Synchronized
    fun selectSim(sim: Int) {
        val chosen = if (sim == 1 || sim == 2) sim else AUTO
        if (chosen == stored.sim) return
        stored.sim = chosen
        following?.cancel()
        aim()
    }

    /** The pages show SIM [slot] (0-based) now: with [AUTO] the menu goes to it, once the choice has settled. */
    @Synchronized
    fun follow(slot: Int) {
        if (slot !in 0..1 || viewed == slot + 1) return
        viewed = slot + 1
        following?.cancel()
        if (stored.sim != AUTO) return
        following = workScope.launch {
            delay(waits.follow)
            aim()
        }
    }

    /** Points the session at [target]: over again if it is on another SIM's page or on its way to one. */
    @Synchronized
    private fun aim() {
        val sim = target()
        val now = _state.value
        val moved = aimed != sim
        aimed = sim
        _state.value = now.copy(sim = sim, auto = stored.sim == AUTO)
        if (!moved) return
        // Dialing, or with no menu to move, the session takes the new SIM along when it gets there.
        val waits = now.phase == Phase.OFF || now.phase == Phase.DIALING || now.reason == Reason.NOT_IN_RECENTS
        if (!waits) launch(asked = false, polite = now.onScreen)
    }

    /**
     * (Re)starts the session. The new session waits for the old one to end, so an open in flight reaches the helper
     * before this one and the window ends on the SIM chosen last; the old open's result is dropped by the cancellation.
     */
    private fun launch(asked: Boolean, polite: Boolean = false) {
        aimed = target()
        val previous = job
        previous?.cancel()
        val next = Session(asked, polite)
        session = next
        set(at(Phase.STARTING))
        job = workScope.launch {
            previous?.join()
            next.run()
        }
    }

    /** Ends the session and closes the virtual display, leaving the switch as it is. */
    @Synchronized
    fun stop() {
        // Kept, cancelled: the next session waits for it.
        job?.cancel()
        session = null
        following?.cancel()
        resting?.cancel()
        resting = null
        runCatching { backend.close() }
        set(at(Phase.OFF))
    }

    /**
     * One run of the window, from its start until it is stopped or started over. [asked]: the user started it just now, so
     * prompts and the dialer may come up. [polite]: the app started it, so a menu the phone's screen shows is left there.
     */
    private inner class Session(private val asked: Boolean, private val polite: Boolean) {
        /** The screen went off since the last open: Android then takes the task off the display. */
        @Volatile
        private var screenOffSeen = false
        private var openedAt = 0L
        private var freshAt = 0L

        /** The page was the other SIM's and the menu was opened anew for it; until this SIM's figures come. */
        private var renewed = false

        /** The state, unless this session is over: a stop may come between two of its steps. */
        private fun say(next: State) = synchronized(this@ServiceModeWindow) { if (session === this) set(next) }

        /** The window is closed and stays so for now. */
        private fun settle(phase: Phase, reason: Reason?, detail: String?) = synchronized(this@ServiceModeWindow) {
            if (session !== this) return@synchronized
            runCatching { backend.close() }
            set(at(phase, reason = reason, detail = detail))
        }

        suspend fun run() {
            var undo: (() -> Unit)? = null
            try {
                if (!backend.ensureAllowed(ask = asked)) {
                    // The next reading through Shizuku starts a session again.
                    settle(Phase.ERROR, Reason.NO_SHIZUKU, null)
                    return
                }
                undo = runCatching { registerScreenOff { screenOffSeen = true } }.getOrNull()
                if (polite && unlocked() && backend.onScreen()) awaitMenuLeft()
                keepOpen()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                settle(Phase.ERROR, Reason.OTHER, failure.message ?: failure.javaClass.simpleName)
            } finally {
                undo?.invoke()
            }
        }

        private suspend fun keepOpen() {
            var mayDial = asked
            var anew = false
            var failures = 0
            val closings = ArrayDeque<Long>()
            while (true) {
                awaitUnlocked()
                say(at(Phase.STARTING))
                val result = backend.open(aimed, anew)
                anew = false
                currentCoroutineContext().ensureActive()
                // Locked while it opened: Android paused the window.
                if (result !is OpenResult.Opened && (screenOffSeen || !unlocked())) continue
                if (result is OpenResult.Opened) {
                    failures = 0
                    mayDial = false
                    val left = try {
                        openOn = aimed - 1
                        opened(result)
                        watch()
                    } finally {
                        openOn = null
                    }
                    when (left) {
                        Left.LOCKED -> Unit
                        Left.OTHER_SIM -> anew = true
                        Left.ON_SCREEN -> awaitMenuLeft()
                        Left.CLOSED -> {
                            val now = clock()
                            closings += now
                            while (now - closings.first() > waits.closed) closings.removeFirst()
                            // Over and over: something wants it closed. Not fought, only tried again later.
                            if (closings.size > CLOSINGS) {
                                closings.clear()
                                settle(Phase.SETUP_REQUIRED, Reason.CLOSED, null)
                                delay(waits.closed)
                            }
                        }
                    }
                    continue
                }
                val reason = (result as? OpenResult.SetupRequired)?.reason
                if (reason == Reason.NOT_IN_RECENTS && mayDial) {
                    mayDial = false
                    if (dialed()) continue
                }
                // Moved as it was, a menu may log nothing: made again, it does.
                if (reason == Reason.SILENT && failures == 0) {
                    failures = 1
                    anew = true
                    continue
                }
                when (result) {
                    is OpenResult.SetupRequired -> settle(Phase.SETUP_REQUIRED, result.reason, result.message)
                    is OpenResult.Failed -> settle(Phase.ERROR, Reason.OTHER, result.message)
                }
                // Without the menu there is nothing to try. Else a SIM not ready yet, a slow start or a helper gone for a
                // moment passes: tried again a few times, each later than the last.
                val again = if (reason == Reason.NOT_IN_RECENTS) null else waits.retries.getOrNull(failures++)
                if (again != null) {
                    delay(again)
                } else {
                    awaitMenu()
                    failures = 0
                }
            }
        }

        /** While the phone is locked Android pauses the window's activity: no open until it is unlocked. */
        private suspend fun awaitUnlocked() {
            while (!unlocked()) {
                say(at(Phase.WAITING_UNLOCK))
                delay(waits.check)
            }
            screenOffSeen = false
        }

        private suspend fun opened(result: OpenResult.Opened) {
            openedAt = clock()
            freshAt = 0L
            runCatching(onOpened)
            ServiceModeTrace.window("opened", "SIM $aimed, kind ${result.kind ?: "-"}, slot ${result.slot?.let { it + 1 } ?: "-"}")
            // The figures reach a reading within one or two of them; said at once, not at the next check.
            val until = openedAt + FIRST_READING_MS
            while (clock() < until && !screenOffSeen) {
                if (ours(reading())) {
                    freshAt = clock()
                    say(at(Phase.READING))
                    return
                }
                delay(waits.quick)
            }
        }

        private fun ours(reading: ServiceModeReading): Boolean = reading.fresh && reading.merged && (reading.slot == null || reading.slot == aimed - 1)

        /** Follows the open window until its task is off the display, or is on the other SIM's page. */
        private suspend fun watch(): Left {
            var others = 0
            while (true) {
                delay(waits.check)
                val isUnlocked = unlocked()
                if (!isUnlocked) screenOffSeen = true
                // Rows of this SIM's page coming in say the window is there; a check costs two shell commands.
                var reading = reading()
                if (isUnlocked && ours(reading) && clock() - reading.rowAt < MENU_LEFT_MS) {
                    others = 0
                    renewed = false
                    say(readingState(reading, silent = false))
                    continue
                }
                // A check cancelled by a stop or a SIM change is not "closed": the session ends here.
                val check = try {
                    backend.check()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    Check(false)
                }
                currentCoroutineContext().ensureActive()
                if (check.active) {
                    if (isUnlocked && unlocked()) {
                        screenOffSeen = false
                        ServiceModeTrace.window("check", "rows ${check.rows ?: "-"}, kind ${check.kind ?: "-"}")
                        reading = reading()
                        // Exynos pages don't name their SIM, so only the readings tell. Looked at twice: around a handover
                        // the menu and Android may be on different cells for a moment.
                        others = if (!renewed && reading.fresh && reading.merged && reading.slot == 2 - aimed) others + 1 else 0
                        if (others == OTHERS) {
                            renewed = true
                            return Left.OTHER_SIM
                        }
                        say(readingState(reading, silent = check.rows == 0, kind = check.kind))
                    }
                    continue
                }
                ServiceModeTrace.window("gone", check.where ?: "-")
                return when {
                    screenOffSeen -> Left.LOCKED
                    check.where == ON_PHONES_SCREEN -> Left.ON_SCREEN
                    else -> Left.CLOSED
                }
            }
        }

        /**
         * READING while the reader has fresh figures of this SIM; NO_READINGS once it has had none for a while. [silent]:
         * the menu logged no row since the last look; [kind]: of its last screen, where the helper saw it.
         */
        private fun readingState(reading: ServiceModeReading, silent: Boolean, kind: String? = null, onScreen: Boolean = false): State {
            val now = clock()
            if (ours(reading)) {
                freshAt = now
                return at(Phase.READING, onScreen = onScreen)
            }
            val current = _state.value
            if (now - maxOf(openedAt, freshAt) < NO_READINGS_MS && (current.phase == Phase.READING || current.phase == Phase.STARTING)) {
                return at(current.phase, onScreen = onScreen)
            }
            val reason = when {
                reading.fresh && reading.slot != null && reading.slot != aimed - 1 -> Reason.OTHER_SIM
                reading.fresh -> Reason.NO_MATCH
                kind == ServiceModeKind.MENU.name || reading.kind == ServiceModeKind.MENU -> Reason.MENU
                silent -> Reason.SILENT
                else -> Reason.UNREAD
            }
            return at(Phase.NO_READINGS, reason = reason, onScreen = onScreen)
        }

        /** The menu is on the phone's own screen: it reports from there, and is taken back once it has left it. */
        private suspend fun awaitMenuLeft() {
            val since = clock()
            openedAt = since
            while (true) {
                val reading = reading()
                val quiet = clock() - maxOf(reading.rowAt, since)
                // A page logs rows about once a second while it is shown; a menu logs them once, so when silent it is looked for.
                if (quiet >= MENU_LEFT_MS && !backend.onScreen()) return
                say(readingState(reading, silent = quiet >= MENU_LEFT_MS, onScreen = true))
                delay(minOf(waits.check, MENU_POLL_MS))
            }
        }

        /** Waits until the menu has been opened on the phone's screen and has left it. */
        private suspend fun awaitMenu() {
            val since = clock()
            while (reading().rowAt < since) delay(minOf(waits.check, MENU_POLL_MS))
            awaitMenuLeft()
        }

        /** Has the menu opened by its code in the dialer; true once it is heard, with the app back in front. */
        private suspend fun dialed(): Boolean {
            say(at(Phase.DIALING))
            val since = clock()
            if (!backend.dial()) return false
            // The helper presses the last key; where that does not take, it is left to the person in the dialer.
            var heard = heard(since, DIAL_HINT_MS)
            if (!heard) {
                backend.hint()
                heard = heard(since, DIAL_WAIT_MS)
            }
            ServiceModeTrace.window("dial", if (heard) "menu heard after ${clock() - since} ms" else "no menu heard")
            if (heard) backend.front()
            return heard
        }

        /** True once the menu has logged a row after [since], within [limitMs] from now. */
        private suspend fun heard(since: Long, limitMs: Long): Boolean {
            val until = clock() + limitMs
            while (reading().rowAt < since) {
                if (clock() >= until) return false
                delay(waits.quick)
            }
            return true
        }
    }

    /**
     * Why the task is off the display: the phone was locked, its own screen shows the menu, or it was closed; or why it is
     * to be opened again though there: it is on the other SIM's page.
     */
    private enum class Left { LOCKED, ON_SCREEN, CLOSED, OTHER_SIM }

    /** Sets the state; each change of phase or reason is one journal line, the reason in its text. */
    private fun set(next: State) {
        val before = _state.value
        _state.value = next
        if (before.phase == next.phase && before.reason == next.reason && before.sim == next.sim) return
        val line = when (next.phase) {
            Phase.OFF -> if (before.phase != Phase.OFF) "Samsung ServiceMode window stopped" else null
            Phase.STARTING -> null
            Phase.DIALING -> "Samsung ServiceMode window: *#0011# in the dialer"
            Phase.READING -> "Samsung ServiceMode window reading (SIM ${next.sim})"
            Phase.NO_READINGS -> "Samsung ServiceMode window: no readings (SIM ${next.sim}, ${next.reason?.name?.lowercase()})"
            Phase.WAITING_UNLOCK -> null
            Phase.SETUP_REQUIRED -> "Samsung ServiceMode window needs setup: ${next.reason?.name?.lowercase()}${next.detail?.let { " ($it)" }.orEmpty()}"
            Phase.ERROR -> "Samsung ServiceMode window failed: ${next.detail ?: next.reason?.name?.lowercase()}"
        }
        line?.let(ModemJournal::add)
    }

    /** Real backend talking to [ServiceModeHelper] over a Shizuku `app_process` stdin/stdout session. */
    private class AppProcessBackend(private val context: Context) : Backend {
        private val lock = Any()
        @Volatile private var session: ShellSession? = null
        private var writer: BufferedWriter? = null
        private var reader: BufferedReader? = null

        /** A session [close] was asked for while a request held [lock]: no later request uses it. */
        @Volatile private var retired: ShellSession? = null

        override suspend fun ensureAllowed(ask: Boolean): Boolean =
            ShizukuAccess.allowed() || (ask && ShizukuAccess.ask())

        override suspend fun open(sim: Int, anew: Boolean): OpenResult = withContext(Dispatchers.IO) {
            ServiceModeTrace.openStarted(sim)
            val reply = send("open $sim${if (anew) " anew" else ""}") ?: return@withContext OpenResult.Failed("Helper stopped unexpectedly")
            parseOpen(reply)
        }

        override suspend fun check(): Check = withContext(Dispatchers.IO) {
            parseCheck(send("check"))
        }

        override suspend fun onScreen(): Boolean = withContext(Dispatchers.IO) {
            send("place")?.removePrefix("place|") == ON_PHONES_SCREEN
        }

        override suspend fun dial(): Boolean {
            // Samsung's own dialer runs its codes, whichever one the phone uses otherwise.
            val dialer = SAMSUNG_DIALER.takeIf { runCatching { context.packageManager.getPackageInfo(it, 0) }.isSuccess }
                ?: context.getSystemService(TelecomManager::class.java)?.defaultDialerPackage ?: return false
            // A dialer runs a code when its last key is pressed, not when an app fills the whole of it in.
            val intent = Intent(Intent.ACTION_DIAL, Uri.parse("tel:" + Uri.encode(CODE_BUT_LAST))).setPackage(dialer).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val opened = withContext(Dispatchers.Main) { runCatching { context.startActivity(intent) }.isSuccess }
            if (opened) withContext(Dispatchers.IO) { send("pound $dialer") }
            return opened
        }

        override fun hint() {
            ContextCompat.getMainExecutor(context).execute { Toast.makeText(context, R.string.shizuku_samsung_sm_press, Toast.LENGTH_LONG).show() }
        }

        override suspend fun front() {
            // From the background only the shell may start an activity.
            val main = context.packageManager.getLaunchIntentForPackage(context.packageName)?.component ?: return
            runCatching { ShizukuShell.run("am start -n ${main.flattenToString().asShellWord()} -a ${Intent.ACTION_MAIN} -c ${Intent.CATEGORY_LAUNCHER}") }
            withTimeoutOrNull(FRONT_WAIT_MS) { while (!AppFront.focused) delay(QUICK_MS) }
        }

        /**
         * Asks the helper to quit and lets it close its display before the session is stopped. Never waits on the
         * caller's thread (it may be the main thread, while an open holds [lock] for its whole run): the session is
         * retired at once and closed when the lock is free, unless a later request has replaced it by then.
         */
        override fun close() {
            val current = session ?: return
            retired = current
            closeWhenFree(lock, isCurrent = { session === current }) { closeHeld() }
        }

        /** [close] with [lock] held: the lock stays held until the helper has ended, so the next open waits for it. */
        private fun closeHeld() {
            val current = session ?: return
            val output = reader
            runCatching {
                writer?.apply {
                    write("quit\n")
                    flush()
                }
            }
            session = null
            writer = null
            reader = null
            if (retired === current) retired = null
            thread(name = "efira-sm-close", isDaemon = true) {
                synchronized(lock) {
                    if (output != null) awaitEnd(output, QUIT_WAIT_MS) { current.stop() } else current.stop()
                }
            }
        }

        private fun send(command: String): String? = synchronized(lock) {
            if (!ShizukuAccess.allowed()) return null
            val current = ensureSession() ?: return null
            try {
                current.first.write(command)
                current.first.newLine()
                current.first.flush()
                var reply: String? = null
                while (true) {
                    val line = current.second.readLine()
                    if (line == null) {
                        closeHeld()
                        break
                    }
                    if (isReplyLine(line)) {
                        reply = line
                        break
                    }
                    parseStep(line)?.let { (at, text) -> ServiceModeTrace.step(at, text) }
                }
                reply
            } catch (_: IOException) {
                closeHeld()
                null
            }
        }

        private fun ensureSession(): Pair<BufferedWriter, BufferedReader>? {
            val existing = session
            val w = writer
            val r = reader
            if (existing != null && existing !== retired && existing.alive && w != null && r != null) return w to r
            closeHeld()
            val apk = context.applicationInfo.sourceDir.asShellWord()
            val cmd = arrayOf(
                "/system/bin/sh",
                "-c",
                "CLASSPATH=$apk exec app_process /system/bin ${ServiceModeHelper::class.java.name} 2>/dev/null",
            )
            val started = runCatching { ShizukuShell.open(cmd) }.getOrNull() ?: return null
            val bw = started.input.bufferedWriter()
            val br = started.output.bufferedReader()
            session = started
            writer = bw
            reader = br
            return bw to br
        }
    }

    companion object {
        /** [Stored.sim]: the SIM on the pages. */
        const val AUTO = 0

        private const val SAMSUNG_DIALER = "com.samsung.android.dialer"
        private const val CODE_BUT_LAST = "*#0011"

        /** Where the helper finds the task when the phone's own screen shows it ([ServiceModeHelper.taskPlace]). */
        internal const val ON_PHONES_SCREEN = "display 0, resumed"

        private const val QUICK_MS = 100L

        /** After an open the figures are looked for this often, this long: a reading takes them in every 1.5 s. */
        private const val FIRST_READING_MS = 5_000L

        /** Looks at the page that find it the other SIM's before it is opened anew. */
        private const val OTHERS = 2

        /** More closings than this within [Waits.closed] and the window stays closed for as long. */
        private const val CLOSINGS = 3

        /** No row for this long: the page is not shown any more. */
        private const val MENU_LEFT_MS = 2_500L
        private const val MENU_POLL_MS = 2_000L

        /** When the person is told the key to press, and how long the code is waited for then. */
        private const val DIAL_HINT_MS = 2_500L
        private const val DIAL_WAIT_MS = 60_000L
        private const val FRONT_WAIT_MS = 2_000L

        /**
         * Runs [close] holding [lock]: at once when this thread holds it, else on a new thread once it is free, and
         * then only if [isCurrent] still says so. Returns without waiting for the lock.
         */
        internal fun closeWhenFree(lock: Any, isCurrent: () -> Boolean, close: () -> Unit) {
            if (Thread.holdsLock(lock)) {
                close()
                return
            }
            thread(name = "efira-sm-close", isDaemon = true) {
                synchronized(lock) { if (isCurrent()) close() }
            }
        }

        /** The helper's close: a `dumpsys window windows`, maybe a focus change, the display's release. */
        internal const val QUIT_WAIT_MS = 3_000L

        /**
         * Reads the helper's output until it ends (the helper has closed its display and exited) or [limitMs] passes,
         * then [stop]s the session. True when it ended in time.
         */
        internal fun awaitEnd(output: BufferedReader, limitMs: Long, stop: () -> Unit): Boolean {
            val ended = CountDownLatch(1)
            // A read can't be interrupted; stopping the session ends it if the helper does not.
            thread(name = "efira-sm-drain", isDaemon = true) {
                runCatching { while (output.readLine() != null) Unit }
                ended.countDown()
            }
            val inTime = ended.await(limitMs, TimeUnit.MILLISECONDS)
            stop()
            return inTime
        }

        /** No fresh report for this long, with the window open, is "no readings" (the menu refreshes every second). */
        internal const val NO_READINGS_MS = 10_000L

        /** Parses the helper's answer to `open`; an error's detail goes to [ServiceModeTrace]. */
        internal fun parseOpen(reply: String): OpenResult {
            val parts = reply.split('|', limit = 5)
            return when (parts.getOrNull(0)) {
                "opened" -> OpenResult.Opened(
                    kind = parts.getOrNull(3)?.takeIf { it.isNotEmpty() && it != "-" },
                    slot = parts.getOrNull(4)?.toIntOrNull(),
                )
                "error" -> {
                    val code = parts.getOrNull(1).orEmpty()
                    val errorParts = reply.split('|', limit = 4)
                    val msg = errorParts.getOrNull(2).orEmpty().ifEmpty { code }
                    val detail = errorParts.getOrNull(3).orEmpty()
                    ServiceModeTrace.window("error", "$code: $msg${if (detail.isNotEmpty()) " [$detail]" else ""}")
                    when (code) {
                        "no_recent" -> OpenResult.SetupRequired(Reason.NOT_IN_RECENTS, msg)
                        "no_sim_row" -> OpenResult.SetupRequired(Reason.NO_SIM_ROW, msg)
                        "dump_failed" -> OpenResult.SetupRequired(Reason.DUMP_FAILED, msg)
                        "menu" -> OpenResult.SetupRequired(Reason.MENU, msg)
                        "other_sim" -> OpenResult.SetupRequired(Reason.OTHER_SIM, msg)
                        "unrecognised" -> OpenResult.SetupRequired(Reason.UNREAD, msg)
                        "timeout" -> OpenResult.SetupRequired(Reason.SILENT, msg)
                        else -> OpenResult.Failed(msg)
                    }
                }
                else -> OpenResult.Failed("Unexpected helper reply: $reply")
            }
        }

        /** Parses `active|<1|0>|<rows>|<kind>|<where>`; shorter answers too. */
        internal fun parseCheck(reply: String?): Check {
            val parts = reply?.split('|') ?: return Check(false)
            if (parts.getOrNull(0) != "active") return Check(false)
            return Check(
                active = parts.getOrNull(1) == "1",
                rows = parts.getOrNull(2)?.toIntOrNull(),
                kind = parts.getOrNull(3)?.takeIf { it.isNotEmpty() && it != "-" },
                where = parts.getOrNull(4)?.takeIf { it.isNotEmpty() },
            )
        }

        /** `step|<epoch ms>|<text>`: one step of an open, as the helper wrote it. */
        internal fun parseStep(line: String): Pair<Long, String>? {
            if (!line.startsWith("step|")) return null
            val parts = line.split('|', limit = 3)
            val at = parts.getOrNull(1)?.toLongOrNull() ?: return null
            return at to parts.getOrNull(2).orEmpty()
        }

        /** Filters out stray framework stdout chatter on OEM ROMs when reading helper protocol replies. */
        internal fun isReplyLine(line: String): Boolean =
            line == "closed" || REPLIES.any(line::startsWith)

        private val REPLIES = listOf("opened|", "error|", "active|", "place|", "pressed|")
    }
}
