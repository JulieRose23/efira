package com.efira.app.modem.shizuku

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.PowerManager
import androidx.core.content.ContextCompat
import com.efira.app.modem.ModemJournal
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
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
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
 * When the screen turns off or locks, Android pauses the virtual display's activity; the watchdog switches to
 * [Phase.WAITING_UNLOCK] and re-opens the window once the phone is unlocked again.
 */
class ServiceModeWindow internal constructor(
    private val supported: () -> Boolean,
    private val unlocked: () -> Boolean,
    private val registerScreenOff: ((() -> Unit) -> () -> Unit),
    private val backend: Backend,
    private val readSim: () -> Int,
    private val saveSim: (Int) -> Unit,
    private val reader: () -> ServiceModeReading,
    private val pollMs: Long = WATCH_MS,
    private val clock: () -> Long = System::currentTimeMillis,
    scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
) {
    enum class Phase { OFF, STARTING, READING, NO_READINGS, WAITING_UNLOCK, SETUP_REQUIRED, ERROR }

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

        /** Closed, or moved back to the phone's screen. */
        CLOSED,

        /** Not in Recents. */
        NOT_IN_RECENTS,

        /** Anything else: see [State.detail]. */
        OTHER,
    }

    data class State(val phase: Phase = Phase.OFF, val sim: Int = 1, val reason: Reason? = null, val detail: String? = null)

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

    internal interface Backend {
        suspend fun ensureAllowed(): Boolean
        suspend fun open(sim: Int): OpenResult
        suspend fun check(): Check
        fun close()
    }

    internal constructor(
        context: Context,
        readSim: () -> Int,
        saveSim: (Int) -> Unit,
        reader: () -> ServiceModeReading,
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
        readSim = readSim,
        saveSim = saveSim,
        reader = reader,
        scope = scope,
    )

    private val workScope = scope
    private val _state = MutableStateFlow(State(Phase.OFF, readSim().coerceIn(1, 2)))
    val state: StateFlow<State> get() = _state

    /** What the reader has now, also without the window (the menu on screen or in a pop-up). */
    internal fun reading(): ServiceModeReading = runCatching(reader).getOrDefault(ServiceModeReading.NONE)

    /** One-line summary for checks and the debug archive; null when off. */
    val status: String?
        get() {
            val s = _state.value
            val why = s.reason?.let { it.name.lowercase() + (s.detail?.let { d -> ": $d" } ?: "") } ?: s.detail
            return when (s.phase) {
                Phase.OFF -> null
                Phase.STARTING -> "ServiceMode window: starting (SIM ${s.sim})"
                Phase.READING -> "ServiceMode window: reading (SIM ${s.sim})"
                Phase.NO_READINGS -> "ServiceMode window: no readings (SIM ${s.sim}; ${why ?: "-"})"
                Phase.WAITING_UNLOCK -> "ServiceMode window: waiting for unlock (SIM ${s.sim})"
                Phase.SETUP_REQUIRED -> "ServiceMode window: setup required (${why ?: "dial *#0011#"})"
                Phase.ERROR -> "ServiceMode window: ${why ?: "error"}"
            }
        }

    @Volatile
    private var screenOffSeen = false
    private var unregister: (() -> Unit)? = null
    private var job: Job? = null
    private var openedAt = 0L
    private var freshAt = 0L

    /** True on Android 10+ Samsung phones with Samsung's service mode app installed (or debug override). */
    fun available(): Boolean = supported()

    /** Changes the target SIM (1 or 2). Restarts the window at once if it is starting, open or waiting. */
    fun selectSim(sim: Int) {
        val chosen = sim.coerceIn(1, 2)
        if (chosen == _state.value.sim) return
        saveSim(chosen)
        val current = _state.value.phase
        _state.value = _state.value.copy(sim = chosen)
        if (current == Phase.STARTING || current == Phase.READING || current == Phase.NO_READINGS || current == Phase.WAITING_UNLOCK) {
            launch(chosen)
        }
    }

    /** Starts the background service mode window and its watchdog loop; no-op while it is starting. */
    fun start() {
        if (!supported()) return
        if (_state.value.phase == Phase.STARTING) return
        launch(readSim().coerceIn(1, 2))
    }

    /**
     * (Re)starts the session for [sim]. The new session waits for the old one to end, so an open in flight reaches the
     * helper before this one and the window ends on [sim]; the old open's result is dropped by the cancellation.
     */
    private fun launch(sim: Int) {
        if (!supported()) return
        val previous = job
        previous?.cancel()
        set(State(Phase.STARTING, sim))
        job = workScope.launch {
            previous?.join()
            runSession(sim)
        }
    }

    /** Stops the watchdog, closes the virtual display, and returns to [Phase.OFF]. */
    fun stop() {
        // Kept, cancelled: the next session waits for it.
        job?.cancel()
        detachScreenOff()
        screenOffSeen = false
        runCatching { backend.close() }
        set(State(Phase.OFF, readSim().coerceIn(1, 2)))
    }

    private suspend fun runSession(sim: Int) {
        attachScreenOff()
        try {
            if (!backend.ensureAllowed()) {
                fail(sim, Phase.ERROR, Reason.OTHER, "Shizuku permission unavailable")
                return
            }
            if (!unlocked()) {
                screenOffSeen = true
                set(State(Phase.WAITING_UNLOCK, sim))
                watch(sim)
                return
            }
            val result = backend.open(sim)
            currentCoroutineContext().ensureActive()
            if (opened(sim, result, afterUnlock = false)) watch(sim)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            fail(sim, Phase.ERROR, Reason.OTHER, failure.message ?: failure.javaClass.simpleName)
        }
    }

    /** Applies an open's result; true when the window is open. */
    private fun opened(sim: Int, result: OpenResult, afterUnlock: Boolean): Boolean {
        when (result) {
            is OpenResult.Opened -> {
                screenOffSeen = false
                openedAt = clock()
                freshAt = 0L
                ServiceModeTrace.window("opened", "SIM $sim, kind ${result.kind ?: "-"}, slot ${result.slot?.let { it + 1 } ?: "-"}")
                val now = reading()
                set(if (now.fresh && now.merged) State(Phase.READING, sim) else State(Phase.STARTING, sim))
                return true
            }
            is OpenResult.SetupRequired -> {
                if (afterUnlock && (!unlocked() || screenOffSeen)) {
                    set(State(Phase.WAITING_UNLOCK, sim))
                    return true
                }
                fail(sim, Phase.SETUP_REQUIRED, result.reason, result.message)
                return false
            }
            is OpenResult.Failed -> {
                if (afterUnlock && (!unlocked() || screenOffSeen)) {
                    set(State(Phase.WAITING_UNLOCK, sim))
                    return true
                }
                fail(sim, Phase.ERROR, Reason.OTHER, result.message)
                return false
            }
        }
    }

    private suspend fun watch(sim: Int) {
        while (currentCoroutineContext().isActive) {
            delay(pollMs)
            val isUnlocked = unlocked()
            if (!isUnlocked) {
                screenOffSeen = true
                if (_state.value.phase == Phase.WAITING_UNLOCK) continue
            }
            // A check cancelled by Stop or a SIM change is not "closed": the session ends here.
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
                    if (_state.value.phase == Phase.WAITING_UNLOCK) {
                        openedAt = clock()
                        freshAt = 0L
                    }
                    set(readingState(sim, check))
                }
                continue
            }
            ServiceModeTrace.window("gone", check.where ?: "-")
            if (!screenOffSeen) {
                // Closed by the user or moved back to the phone's screen while unlocked.
                fail(sim, Phase.SETUP_REQUIRED, Reason.CLOSED, null)
                return
            }
            if (!isUnlocked || !unlocked()) {
                set(State(Phase.WAITING_UNLOCK, sim))
                continue
            }
            // Unlocked again after screen-off: re-open on the virtual display.
            screenOffSeen = false
            set(State(Phase.STARTING, sim))
            val result = backend.open(sim)
            currentCoroutineContext().ensureActive()
            if (!opened(sim, result, afterUnlock = true)) return
        }
    }

    /** READING while the reader has fresh figures of this SIM; NO_READINGS once it has had none for a while. */
    private fun readingState(sim: Int, check: Check): State {
        val now = clock()
        val reading = reading()
        ServiceModeTrace.window("check", "rows ${check.rows ?: "-"}, kind ${check.kind ?: "-"}")
        val ours = reading.slot == null || reading.slot == sim - 1
        if (reading.fresh && reading.merged && ours) {
            freshAt = now
            return State(Phase.READING, sim)
        }
        val current = _state.value
        if (now - maxOf(openedAt, freshAt) < NO_READINGS_MS && (current.phase == Phase.READING || current.phase == Phase.STARTING)) {
            return current.copy(sim = sim)
        }
        val reason = when {
            reading.fresh && !ours -> Reason.OTHER_SIM
            reading.fresh -> Reason.NO_MATCH
            check.kind == ServiceModeKind.MENU.name || reading.kind == ServiceModeKind.MENU -> Reason.MENU
            check.rows == 0 -> Reason.SILENT
            else -> Reason.UNREAD
        }
        return State(Phase.NO_READINGS, sim, reason)
    }

    private fun fail(sim: Int, phase: Phase, reason: Reason?, detail: String?) {
        detachScreenOff()
        screenOffSeen = false
        runCatching { backend.close() }
        set(State(phase, sim, reason, detail))
    }

    /** Sets the state; each change of phase or reason is one journal line, the reason in its text. */
    private fun set(next: State) {
        val before = _state.value
        _state.value = next
        if (before.phase == next.phase && before.reason == next.reason && before.sim == next.sim) return
        val line = when (next.phase) {
            Phase.OFF -> if (before.phase != Phase.OFF) "Samsung ServiceMode window stopped" else null
            Phase.STARTING -> null
            Phase.READING -> "Samsung ServiceMode window reading (SIM ${next.sim})"
            Phase.NO_READINGS -> "Samsung ServiceMode window: no readings (SIM ${next.sim}, ${next.reason?.name?.lowercase()})"
            Phase.WAITING_UNLOCK -> "Samsung ServiceMode window waiting for unlock (SIM ${next.sim})"
            Phase.SETUP_REQUIRED -> "Samsung ServiceMode window needs setup: ${next.reason?.name?.lowercase()}${next.detail?.let { " ($it)" }.orEmpty()}"
            Phase.ERROR -> "Samsung ServiceMode window failed: ${next.detail ?: next.reason?.name?.lowercase()}"
        }
        line?.let(ModemJournal::add)
    }

    private fun attachScreenOff() {
        if (unregister != null) return
        unregister = runCatching { registerScreenOff { screenOffSeen = true } }.getOrNull()
    }

    private fun detachScreenOff() {
        unregister?.invoke()
        unregister = null
    }

    /** Real backend talking to [ServiceModeHelper] over a Shizuku `app_process` stdin/stdout session. */
    private class AppProcessBackend(private val context: Context) : Backend {
        private val lock = Any()
        @Volatile private var session: ShellSession? = null
        private var writer: BufferedWriter? = null
        private var reader: BufferedReader? = null

        /** A session [close] was asked for while a request held [lock]: no later request uses it. */
        @Volatile private var retired: ShellSession? = null

        override suspend fun ensureAllowed(): Boolean =
            if (ShizukuAccess.allowed()) true else ShizukuAccess.ask()

        override suspend fun open(sim: Int): OpenResult = withContext(Dispatchers.IO) {
            ServiceModeTrace.openStarted(sim)
            val reply = send("open $sim") ?: return@withContext OpenResult.Failed("Helper stopped unexpectedly")
            parseOpen(reply)
        }

        override suspend fun check(): Check = withContext(Dispatchers.IO) {
            parseCheck(send("check"))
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
        private const val WATCH_MS = 3_000L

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
            line.startsWith("opened|") || line.startsWith("error|") || line.startsWith("active|") || line == "closed"
    }
}
