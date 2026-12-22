package com.efira.app.modem.shizuku

import android.annotation.SuppressLint
import android.app.ActivityOptions
import android.app.TaskInfo
import android.content.Context
import android.content.Intent
import android.graphics.SurfaceTexture
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.Display
import android.view.Surface
import java.io.ByteArrayOutputStream
import java.lang.reflect.InvocationTargetException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.system.exitProcess

/**
 * Shell-privileged helper run via `app_process` from the app's APK (`ServiceModeWindow` starts it through Shizuku):
 * creates an off-screen touch-enabled [VirtualDisplay] as `com.android.shell`, moves Samsung's `*#0011#` service mode
 * task onto it so the activity stays resumed while the user uses other apps on the physical display, chooses the
 * requested SIM in the menu the move brings up, and keeps the input focus on the physical display. With no such task in
 * Recents it starts the menu there itself; a firmware that lets only its own apps do that refuses, and the menu has to
 * be opened by its dialer code first.
 *
 * Line protocol on stdin / stdout:
 * - `open <1|2>[ anew]` → `opened|<displayId>|<taskId>|<kind>|<slot or ->` once a page is logged from the display, or
 *   `error|<code>|<message>|<detail>`; before it, `step|<epoch ms>|<text>` for each step of the open. `anew`: the
 *   activity is made again, so that it starts at its SIM menu
 * - `check` → `active|<1|0>|<rows logged since the last check>|<kind of the last screen or ->|<where the task is, when
 *   not active>`
 * - `place` → `place|<where the menu's task is>` ([taskPlace]), with or without a window of ours
 * - `pound <package>` → `pressed|<1|0>`: presses `#` on that dialer's pad once it is in front on the phone's display, 0
 *   if it never was
 * - `close` → `closed`
 * - `quit` or stdin EOF → closes the virtual display and exits (stdout ends then).
 */
@SuppressLint("NewApi", "PrivateApi", "SoonBlockedPrivateApi", "BlockedPrivateApi")
object ServiceModeHelper {
    private const val DISPLAY_NAME = "efira-servicemode"

    /**
     * DisplayManager.VIRTUAL_DISPLAY_FLAG_DESTROY_CONTENT_ON_REMOVAL: when the display goes (released, or its owner
     * killed) the activities on it are destroyed instead of moved to the phone's display, where they would come to the
     * front. The task stays in Recents, and the next open relaunches it from there.
     */
    private const val DESTROY_CONTENT_ON_REMOVAL = 1 shl 8

    /**
     * DisplayManager flags: PUBLIC (1) | OWN_CONTENT_ONLY (8) | SUPPORTS_TOUCH (64) | [DESTROY_CONTENT_ON_REMOVAL].
     * Accessibility skips private virtual displays, and the menu dump reads it; touch lets `input -d` tap it.
     */
    private const val DISPLAY_FLAGS = 1 or 8 or 64 or DESTROY_CONTENT_ON_REMOVAL

    /** WindowConfiguration.WINDOWING_MODE_FULLSCREEN. */
    private const val WINDOWING_MODE_FULLSCREEN = 1

    private const val PACKAGE = "com.sec.android.RilServiceModeApp"

    /** The menu's dialer code (`*#0011#`), as the activity takes it. */
    private const val CODE = "0011"
    private const val EXEC_TIMEOUT_MS = 8_000L

    /** How long [pound] waits for the dialer to come to the front, and then for it to have the number filled in. */
    private const val DIALER_WAIT_MS = 4_000L
    private const val DIALER_SETTLE_MS = 300L

    /** `uiautomator dump` waits up to 10 s for the screen to go idle. */
    private const val DUMP_TIMEOUT_MS = 20_000L
    private const val MAX_EXEC_BYTES = 2_000_000

    private val TASK_ID_RE = Regex("""\bt(\d+)[}\s]""")
    private val PACKAGE_RE = Regex("""\bu\d+ ([\w.]+)/""")
    private val FLAGS_RE = Regex("""\bflg=0x([0-9a-fA-F]+)""")
    private val RECENT_HEADER_RE = Regex("""Recent #\d+:\s*Task\{[^ ]+ #(\d+)\b""")
    private val TASK_TOKEN_RE = Regex("""Task\{[^ ]+ #(\d+)[^}]*\}""")
    private val ACTIVITY_RECORD_RE = Regex("""ActivityRecord\{[^ ]+ u(\d+) [^\n]*ServiceModeApp[^\n]*\bt(\d+)[}\s]""")
    private val INLINE_USER_RE = Regex("""\bU=(\d+)\b""")
    private val BLOCK_USER_RE = Regex("""\buserId=(\d+)\b""")
    private val DISPLAY_RE = Regex("""<display\b[^>]*\bid="(-?\d+)"[^>]*>(.*?)</display>""", RegexOption.DOT_MATCHES_ALL)
    private val NODE_RE = Regex("""<node\b[^>]*>""")
    private val TEXT_ATTR_RE = Regex("""\btext="([^"]*)"""")
    private val BOUNDS_ATTR_RE = Regex("""\bbounds="\[(-?\d+),(-?\d+)]\[(-?\d+),(-?\d+)]"""")
    private val TOP_FOCUS_RE = Regex("""^\s*mTopFocusedDisplayId=(-?\d+)\s*$""", RegexOption.MULTILINE)

    /**
     * Up to Android 15 `startActivityFromRecents` brings the launcher to the front of the phone's display on its way;
     * later only when Recents itself calls it. See [ways].
     */
    private const val LAUNCHER_COMES_UNTIL = Build.VERSION_CODES.VANILLA_ICE_CREAM

    private var display: VirtualDisplay? = null
    private var surface: Surface? = null
    private var texture: SurfaceTexture? = null
    private var taskId: Int? = null

    /** Reads and clicks the menu's rows and the dialer's key; there while a command runs that needs it. */
    private var screenRows: ScreenRows? = null

    private fun rows(): ScreenRows = screenRows ?: ScreenRows().also { screenRows = it }

    private fun closeRows() {
        screenRows?.close()
        screenRows = null
    }

    /** The menu's task after [handOver], while it is the phone's display that has it. */
    private var handedOver: Int? = null
    private var starts: Starts? = null

    /** The task in front on the phone's display when the open began: input focus goes back to it. */
    private var frontTask: Int? = null
    private var lastCheckAt: Long = 0L
    private var lastKind: ServiceModeKind? = null

    @Suppress("DEPRECATION")
    @JvmStatic
    fun main(args: Array<String>) {
        runCatching { Hidden.lift() }
        if (Looper.getMainLooper() == null) Looper.prepareMainLooper()
        val ready = CountDownLatch(1)
        Handler(Looper.getMainLooper()).post { ready.countDown() }
        thread(name = "efira-sm-helper", isDaemon = false) {
            ready.await(3, TimeUnit.SECONDS)
            try {
                commandLoop()
            } finally {
                closeDisplay()
                exitProcess(0)
            }
        }
        Looper.loop()
    }

    private fun commandLoop() {
        val reader = System.`in`.bufferedReader()
        while (true) {
            val line = reader.readLine()?.trim() ?: break
            if (line.isEmpty()) continue
            val answer = try {
                when {
                    line == "quit" -> break
                    line == "close" -> {
                        closeDisplay()
                        "closed"
                    }
                    line == "check" -> check()
                    line == "place" -> place()
                    line.startsWith("pound ") -> pound(line.removePrefix("pound ").trim())
                    line.startsWith("open ") -> {
                        val words = line.removePrefix("open ").trim().split(' ')
                        val sim = words[0].toIntOrNull()
                        if (sim !in 1..2) "error|bad_sim|SIM must be 1 or 2|" else open(sim!!, anew = "anew" in words)
                    }
                    else -> "error|bad_cmd|unknown command|"
                }
            } catch (failure: ServiceModeFailure) {
                "error|${failure.code}|${clean(failure.message)}|${clean(failure.detail)}"
            } catch (failure: Throwable) {
                val cause = (failure as? InvocationTargetException)?.targetException ?: failure
                "error|failed|${clean(cause.message ?: cause.javaClass.simpleName)}|"
            }
            println(answer)
            System.out.flush()
        }
    }

    private fun clean(text: String?): String = text.orEmpty().replace('|', '/').replace('\n', ' ').trim()

    @Synchronized
    private fun open(sim: Int, anew: Boolean): String = openOnce(sim, anew) ?: openOnce(sim, anew = true)!!

    /** Null when the menu came as it was left, on a page that does not say whether it is [sim]'s. */
    private fun openOnce(sim: Int, anew: Boolean): String? {
        // Three commands of about 0.2 s each, none waiting for another.
        val (activities, recents, user) = together("dumpsys activity activities", "dumpsys activity recents", "am get-current-user")
        val front = parseResumedActivity(activities, 0)?.let(::parseTaskId)
        var ok = false
        // Our display with the menu on it, closed once the menu has left it for the new one.
        var left: (() -> Unit)? = null
        try {
            val userId = user.trim().toIntOrNull() ?: 0
            val recentId = parseRecentTaskId(recents, userId) ?: parseActivityTaskId(activities, userId)
            // With its activity the menu comes as it was left; made again, it starts at its SIM menu.
            val kept = !anew && ACTIVITY_RECORD_RE.containsMatchIn(activities) && (Build.VERSION.SDK_INT <= LAUNCHER_COMES_UNTIL || !activeIn(activities))
            val density = display?.display?.let { DisplayMetrics().also(it::getRealMetrics).densityDpi }
            if (!anew && recentId != null && recentId == taskId && Build.VERSION.SDK_INT <= LAUNCHER_COMES_UNTIL) left = detachDisplay()
            closeDisplay()
            // The menu itself in front (opened by its code a moment ago) is no task to give the focus back to.
            frontTask = front.takeIf { it != recentId }
            // From one display of ours to the next, another density has the activity made again, at its SIM menu.
            val (displayId, size) = createDisplay(not = density.takeIf { left != null })
            // Before the menu makes its rows. Not to be had, the menu's layout is dumped.
            runCatching { rows() }
            val launchedAt = System.currentTimeMillis()
            val ways = if (recentId != null) ways(recentId, displayId, anew) else emptyList<Way>().iterator()
            if (recentId != null) {
                taskId = recentId
                step("task $recentId to display $displayId ($size) ${bring(ways)}; front task ${frontTask ?: "-"}")
            } else {
                startHere(displayId, userId)
                step("not in Recents: started on display $displayId ($size); front task ${frontTask ?: "-"}")
            }
            val again = { if (ways.hasNext()) step("not resumed: ${bring(ways)}") }
            val opened = try {
                ServiceModeOpener(ShellDevice(displayId, again), sim, launchedAt).run()
            } catch (failure: ServiceModeFailure) {
                // Started without its dialer code, a menu that shows nothing is no menu.
                if (recentId == null && failure.code == "timeout") throw notInRecents(failure.message.orEmpty())
                throw failure
            }
            if (kept && opened.slot == null && !opened.chosen) {
                step("a page of no named SIM, as it was left: made again")
                return null
            }
            if (taskId == null) taskId = parseResumedActivity(exec("dumpsys activity activities"), displayId)?.let(::parseTaskId)
            lastKind = opened.kind
            lastCheckAt = System.currentTimeMillis()
            starts = runCatching { Starts() }.getOrNull()
            ok = true
            return "opened|$displayId|${taskId ?: "-"}|${opened.kind.name}|${opened.slot ?: "-"}"
        } finally {
            left?.invoke()
            closeRows()
            if (!ok) closeDisplay()
        }
    }

    private fun notInRecents(why: String) = ServiceModeFailure("no_recent", "ServiceMode task is not in Recents", why)

    /** Starts the menu on [displayId] by its dialer code, as the shell user. */
    private fun startHere(displayId: Int, userId: Int) {
        val said = exec("am start --user $userId --display $displayId -n $PACKAGE/.ServiceModeApp --es keyString $CODE 2>&1")
        refusal(said)?.let { throw notInRecents(it) }
    }

    /** The line of `am start`'s answer that says why it started nothing, or null when it did. */
    internal fun refusal(said: String): String? {
        val lines = said.lines().map(String::trim)
        val why = lines.firstOrNull { "Permission Denial" in it } ?: lines.firstOrNull { it.startsWith("Error:") } ?: lines.firstOrNull { "Exception" in it || it.startsWith("Error") }
        return why?.take(200) ?: if (lines.any { it.startsWith("Starting:") }) null else "no answer from am"
    }

    /**
     * Presses the last `#` of the code on [dialer]'s pad, opened with the rest of it: a dialer runs a code when it is
     * typed, not when an app fills it in. A touch on the key, as the number field need not take keys of a keyboard.
     */
    private fun pound(dialer: String): String {
        val until = SystemClock.elapsedRealtime() + DIALER_WAIT_MS
        while (parseResumedActivity(exec("dumpsys activity activities"), 0)?.let(::parsePackage) != dialer) {
            if (SystemClock.elapsedRealtime() >= until) return "pressed|0"
            Thread.sleep(100L)
        }
        val key = try {
            runCatching { rows().poundKey(0, dialer) }.getOrNull()
        } finally {
            closeRows()
        }
        Thread.sleep(DIALER_SETTLE_MS)
        exec(if (key != null) "input -d 0 tap ${key.first} ${key.second}" else "input -d 0 keyevent KEYCODE_POUND")
        return "pressed|1"
    }

    private fun place(): String {
        val (activities, user) = together("dumpsys activity activities", "am get-current-user")
        val task = parseActivityTaskId(activities, user.trim().toIntOrNull() ?: 0)
        return "place|" + (task?.let { taskPlace(activities, it) } ?: "not running")
    }

    @Synchronized
    private fun check(): String {
        val activities = exec("dumpsys activity activities")
        val active = activeIn(activities)
        val now = System.currentTimeMillis()
        val since = lastCheckAt.takeIf { it > 0L } ?: (now - 3_000L)
        val log = runCatching { exec("logcat -b main -d -v epoch -t '${formatEpochSince(since)}' -s ModemServiceMode:I") }.getOrDefault("")
        val snapshot = ServiceModeLog.parse(log, now)
        snapshot.screen?.let { lastKind = ServiceModeParser.kind(it.lines) }
        lastCheckAt = now
        val where = if (active) "" else (taskId ?: handedOver)?.let { taskPlace(activities, it) }.orEmpty()
        return "active|${if (active) 1 else 0}|${snapshot.rows}|${lastKind?.name ?: "-"}|${clean(where)}"
    }

    /** Hands the menu over to the phone's display, in front, and closes ours. */
    @Synchronized
    private fun handOver() {
        val task = taskId ?: return
        // Whatever is in front there is to be behind the menu.
        frontTask = null
        val shown = runCatching {
            Build.VERSION.SDK_INT in Build.VERSION_CODES.R..LAUNCHER_COMES_UNTIL && moveAlive(task, Display.DEFAULT_DISPLAY) ||
                startFromRecents(task, Display.DEFAULT_DISPLAY)
        }.getOrDefault(false)
        if (!shown) return
        closeDisplay()
        handedOver = task
    }

    /**
     * Follows the starts of activities while our display has the menu. Its code dialed on the phone starts it again, and
     * Android answers with the one it has: on our display, where nobody sees it. So it is handed over ([handOver]).
     */
    private class Starts {
        private val log = ProcessBuilder("logcat", "-b", "system", "-v", "epoch", "-T", formatEpochSince(System.currentTimeMillis()), "-s", "ActivityTaskManager:I")
            .redirectErrorStream(true).start()

        init {
            thread(name = "efira-sm-starts", isDaemon = true) {
                runCatching { log.inputStream.bufferedReader().useLines { lines -> if (lines.any(::isDialed)) handOver() } }
            }
        }

        fun stop() = log.destroy()
    }

    /** A start of the menu as its code makes it; a start from Recents, as ours are, has a flag for it. */
    internal fun isDialed(line: String): Boolean {
        if ("START u" !in line || "cmp=$PACKAGE/" !in line) return false
        val flags = FLAGS_RE.find(line)?.groupValues?.get(1)?.toLongOrNull(16) ?: 0L
        return flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY.toLong() == 0L
    }

    /** One step of an open for the app's trace; written before the open's answer. */
    private fun step(text: String) {
        println("step|${System.currentTimeMillis()}|${clean(text)}")
        System.out.flush()
    }

    /** The shell side of [ServiceModeOpener] on the real virtual display; [again]: see [ServiceModeDevice.startAgain]. */
    private class ShellDevice(override val displayId: Int, private val again: () -> Unit) : ServiceModeDevice {
        override fun now(): Long = System.currentTimeMillis()

        override fun sleep(ms: Long) = Thread.sleep(ms)

        override fun log(sinceMs: Long): String =
            runCatching { exec("logcat -b main -d -v epoch -t '${formatEpochSince(sinceMs)}' -s ModemServiceMode:I") }.getOrDefault("")

        override fun resumed(): Boolean = isActive()

        override fun startAgain() = again()

        override fun focusedDisplay(): Int? = topFocusedDisplay()

        override fun focusBack(): Boolean = focusFrontTask()

        override fun note(step: String) = ServiceModeHelper.step(step)

        override fun press(row: Regex): PressedRow? = try {
            rows().press(displayId, row)
        } catch (failure: Throwable) {
            val cause = (failure as? InvocationTargetException)?.targetException ?: failure
            note("rows not read here: ${cause.message ?: cause.javaClass.simpleName}")
            null
        }

        override fun dump(): String {
            // One reader of the screen at a time: `uiautomator` could not start beside ours.
            closeRows()
            val file = java.io.File("/data/local/tmp/efira-sm-${android.os.Process.myPid()}.xml")
            try {
                file.delete()
                val out = exec("uiautomator dump --windows ${file.path}", DUMP_TIMEOUT_MS)
                // AOSP's DumpCommand prints this line (spelling included) only after writing the file.
                if (!out.contains("UI hierchary dumped to:") && !out.contains("UI hierarchy dumped to:")) {
                    throw ServiceModeFailure("dump_failed", out.lineSequence().firstOrNull { it.isNotBlank() }?.trim() ?: "no answer")
                }
                val xml = runCatching { file.readText() }.getOrDefault("")
                if (xml.isBlank()) throw ServiceModeFailure("dump_failed", "empty dump")
                return xml
            } finally {
                runCatching { file.delete() }
            }
        }

        override fun tap(x: Int, y: Int) {
            exec("input -d $displayId tap $x $y")
        }

        override fun back() {
            exec("input -d $displayId keyevent KEYCODE_BACK")
        }
    }

    @Synchronized
    private fun isActive(): Boolean = display != null && activeIn(exec("dumpsys activity activities"))

    private fun activeIn(activities: String): Boolean {
        val id = display?.display?.displayId ?: return false
        return isServiceModeResumed(parseResumedActivity(activities, id), taskId)
    }

    /** Forgets our display without closing it; returns what closes it, null when there is none. */
    private fun detachDisplay(): (() -> Unit)? {
        starts?.stop()
        starts = null
        val current = display ?: return null
        val (ownSurface, ownTexture) = surface to texture
        display = null
        surface = null
        texture = null
        return {
            leave(current.display.displayId, ::topFocusedDisplay, ::focusFrontTask, Thread::sleep) { current.release() }
            runCatching { ownSurface?.release() }
            runCatching { ownTexture?.release() }
        }
    }

    @Synchronized
    private fun closeDisplay() {
        detachDisplay()?.invoke()
        taskId = null
        handedOver = null
        frontTask = null
        lastCheckAt = 0L
        lastKind = null
    }

    /**
     * A display of the phone's own size and density ([not]: any but this one), portrait (short side across), so the menu
     * lays out as on the phone. Returns its id and "<w>x<h>@<dpi>".
     */
    @Suppress("DEPRECATION")
    private fun createDisplay(not: Int?): Pair<Int, String> {
        val task = FutureTask<Context> {
            val threadClass = Class.forName("android.app.ActivityThread")
            val current = threadClass.getMethod("currentActivityThread").invoke(null)
                ?: threadClass.getMethod("systemMain").invoke(null)
            val system = threadClass.getMethod("getSystemContext").invoke(current) as Context
            system.createPackageContext("com.android.shell", 0)
        }
        Handler(Looper.getMainLooper()).post(task)
        val shellContext = task.get(3, TimeUnit.SECONDS)
        val dm = shellContext.getSystemService(DisplayManager::class.java)
            ?: throw ServiceModeFailure("no_display_mgr", "DisplayManager unavailable")
        val metrics = DisplayMetrics()
        dm.getDisplay(Display.DEFAULT_DISPLAY)?.getRealMetrics(metrics)
            ?: throw ServiceModeFailure("no_display", "No default display")
        val width = minOf(metrics.widthPixels, metrics.heightPixels)
        val height = maxOf(metrics.widthPixels, metrics.heightPixels)
        val dpi = metrics.densityDpi.let { if (it == not) it + 1 else it }
        if (width <= 0 || height <= 0 || dpi <= 0) throw ServiceModeFailure("no_display", "Display size unknown")
        val tex = SurfaceTexture(false).apply { setDefaultBufferSize(width, height) }
        val surf = Surface(tex)
        val vd = dm.createVirtualDisplay(DISPLAY_NAME, width, height, dpi, surf, DISPLAY_FLAGS)
            ?: throw ServiceModeFailure("no_display", "VirtualDisplay creation returned null")
        texture = tex
        surface = surf
        display = vd
        return vd.display.displayId to "${width}x$height@$dpi"
    }

    private fun activityTaskManager(): Any =
        Class.forName("android.app.ActivityTaskManager").getMethod("getService").invoke(null)
            ?: throw ServiceModeFailure("no_atm", "ActivityTaskManager unavailable")

    /** Moves [task] with its activity onto [displayId]; false for a task without one, or where the platform won't. */
    private fun moveAlive(task: Int, displayId: Int): Boolean = runCatching {
        // A root task's id is its task's on these versions.
        val name = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) "moveRootTaskToDisplay" else "moveStackToDisplay"
        Class.forName("android.app.IActivityTaskManager")
            .getMethod(name, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
            .invoke(activityTaskManager(), task, displayId)
    }.isSuccess

    /**
     * Starts [task] from Recents on [displayId] and puts the task in front on the phone's display back on top there, both
     * in one transaction, so the launcher that comes forward in between is never drawn.
     */
    private fun startUnderFront(task: Int, displayId: Int): Boolean = runCatching {
        val front = frontTask!!
        val tasks = Class.forName("android.app.IActivityTaskManager")
        val roots = tasks.getMethod("getAllRootTaskInfosOnDisplay", Int::class.javaPrimitiveType)
            .invoke(activityTaskManager(), Display.DEFAULT_DISPLAY) as List<*>
        val root = roots.filterIsInstance<TaskInfo>().first { info ->
            info.taskId == front || (info.javaClass.getField("childTaskIds").get(info) as? IntArray)?.contains(front) == true
        }
        val transaction = Class.forName("android.window.WindowContainerTransaction")
        val both = transaction.getDeclaredConstructor().newInstance()
        transaction.getMethod("startTask", Int::class.javaPrimitiveType, Bundle::class.java).invoke(both, task, on(displayId))
        transaction.getMethod("reorder", Class.forName("android.window.WindowContainerToken"), Boolean::class.javaPrimitiveType)
            .invoke(both, TaskInfo::class.java.getField("token").get(root), true)
        Class.forName("android.window.IWindowOrganizerController").getMethod("applyTransaction", transaction)
            .invoke(tasks.getMethod("getWindowOrganizerController").invoke(activityTaskManager()), both)
    }.isSuccess

    private fun startFromRecents(task: Int, displayId: Int): Boolean {
        val started = Class.forName("android.app.IActivityTaskManager")
            .getMethod("startActivityFromRecents", Int::class.javaPrimitiveType, Bundle::class.java)
            .invoke(activityTaskManager(), task, on(displayId)) as Int
        // The launcher is seen for a moment then.
        if (Build.VERSION.SDK_INT <= LAUNCHER_COMES_UNTIL) focusFrontTask()
        return started >= 0
    }

    /** Launch options: full screen on [displayId]. */
    private fun on(displayId: Int): Bundle {
        val options = ActivityOptions.makeBasic().setLaunchDisplayId(displayId)
        runCatching {
            ActivityOptions::class.java.getMethod("setLaunchWindowingMode", Int::class.javaPrimitiveType)
                .invoke(options, WINDOWING_MODE_FULLSCREEN)
        }
        return options.toBundle()
    }

    /** A way onto our display: its name, and the try, true when the platform took it. */
    private class Way(val name: String, val go: () -> Boolean)

    /**
     * The ways for [task] onto [displayId], those that leave the phone's display alone first. A task with its activity is
     * moved as it is, unless wanted [anew]; one that Recents only remembers has to be started from there.
     */
    private fun ways(task: Int, displayId: Int, anew: Boolean): Iterator<Way> = sequence {
        if (Build.VERSION.SDK_INT <= LAUNCHER_COMES_UNTIL) {
            if (!anew && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) yield(Way("as it is") { moveAlive(task, displayId) })
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && frontTask != null) yield(Way("from Recents, under the front task") { startUnderFront(task, displayId) })
        }
        yield(Way("from Recents") { startFromRecents(task, displayId) })
    }.iterator()

    /** Takes the first of [ways] left that the platform takes; its name. */
    private fun bring(ways: Iterator<Way>): String {
        for (way in ways) if (way.go()) return way.name
        throw ServiceModeFailure("start_failed", "Could not move ServiceMode onto the virtual display")
    }

    /**
     * The top focused display. `dumpsys window windows` prints the line in the one section it dumps; a plain
     * `dumpsys window` prints it near its end, past [MAX_EXEC_BYTES] on a large dump.
     */
    private fun topFocusedDisplay(): Int? =
        runCatching { parseTopFocusedDisplay(exec("dumpsys window windows")) }.getOrNull()

    /** `setFocusedTask` on [frontTask]: top focus returns to its display, and the task on ours stays resumed. */
    private fun focusFrontTask(): Boolean {
        val task = frontTask ?: return false
        runCatching {
            Class.forName("android.app.IActivityTaskManager")
                .getMethod("setFocusedTask", Int::class.javaPrimitiveType)
                .invoke(activityTaskManager(), task)
        }
        return true
    }

    /** Runs [commands] at the same time; their outputs in order. */
    private fun together(vararg commands: String): List<String> =
        commands.map { command -> FutureTask { exec(command) }.also { thread(isDaemon = true) { it.run() } } }.map { it.get() }

    private fun exec(command: String, timeoutMs: Long = EXEC_TIMEOUT_MS): String {
        val process = ProcessBuilder("/system/bin/sh", "-c", command).redirectErrorStream(true).start()
        try {
            runCatching { process.outputStream.close() }
            val input = process.inputStream
            val out = ByteArrayOutputStream()
            val buf = ByteArray(8192)
            val deadline = SystemClock.elapsedRealtime() + timeoutMs
            while (SystemClock.elapsedRealtime() < deadline && out.size() < MAX_EXEC_BYTES) {
                while (input.available() > 0 && out.size() < MAX_EXEC_BYTES) {
                    val read = input.read(buf)
                    if (read < 0) return out.toString(Charsets.UTF_8.name())
                    out.write(buf, 0, minOf(read, MAX_EXEC_BYTES - out.size()))
                }
                if (!process.isAlive) {
                    while (out.size() < MAX_EXEC_BYTES) {
                        val read = input.read(buf)
                        if (read < 0) break
                        out.write(buf, 0, minOf(read, MAX_EXEC_BYTES - out.size()))
                    }
                    return out.toString(Charsets.UTF_8.name())
                }
                Thread.sleep(15L)
            }
            return out.toString(Charsets.UTF_8.name())
        } finally {
            process.destroy()
        }
    }

    // ── Pure parsers (unit-tested on JVM) ─────────────────────────────────

    /**
     * Finds the `RilServiceModeApp` task ID for [userId] in `dumpsys activity recents`, or null. In Android 13
     * `U=<user>` is on the `Recent #N: Task{…}` line; in Android 14 and later `Task.toString()` has no `U=`, and only
     * the task's `userId=` line below names the user.
     */
    internal fun parseRecentTaskId(recentsDump: String, userId: Int): Int? {
        var currentId: Int? = null
        var currentUser: Int? = null
        var currentMatched = false
        fun finishBlock(): Int? =
            if (currentMatched && currentId != null && (currentUser == null || currentUser == userId)) currentId else null

        for (line in recentsDump.lineSequence()) {
            val header = RECENT_HEADER_RE.find(line)
            if (header != null) {
                finishBlock()?.let { return it }
                currentId = header.groupValues[1].toIntOrNull()
                currentUser = INLINE_USER_RE.find(line)?.groupValues?.get(1)?.toIntOrNull()
                currentMatched = isServiceModeMentioned(line)
                continue
            }
            if (currentId != null) {
                if (currentUser == null) {
                    BLOCK_USER_RE.find(line)?.groupValues?.get(1)?.toIntOrNull()?.let { currentUser = it }
                }
                if (!currentMatched && isServiceModeMentioned(line)) currentMatched = true
            }
        }
        finishBlock()?.let { return it }

        // A live task replaced in recents by a newer one of the same affinity is listed only in `mHiddenTasks=[…]`.
        for (line in recentsDump.lineSequence()) {
            if (!line.trimStart().startsWith("mHiddenTasks=")) continue
            for (task in TASK_TOKEN_RE.findAll(line)) {
                if (!isServiceModeMentioned(task.value)) continue
                val inlineUser = INLINE_USER_RE.find(task.value)?.groupValues?.get(1)?.toIntOrNull()
                if (inlineUser == null || inlineUser == userId) {
                    return task.groupValues[1].toIntOrNull()
                }
            }
        }
        return null
    }

    /** Fallback lookup in `dumpsys activity activities` when ServiceMode is excluded from visible recents. */
    internal fun parseActivityTaskId(activitiesDump: String, userId: Int): Int? {
        for (line in activitiesDump.lineSequence()) {
            if (!isServiceModeMentioned(line)) continue
            ACTIVITY_RECORD_RE.find(line)?.let { match ->
                if (match.groupValues[1].toIntOrNull() == userId) {
                    return match.groupValues[2].toIntOrNull()
                }
            }
            TASK_TOKEN_RE.find(line)?.let { task ->
                val inlineUser = INLINE_USER_RE.find(task.value)?.groupValues?.get(1)?.toIntOrNull()
                if (inlineUser == null || inlineUser == userId) {
                    return task.groupValues[1].toIntOrNull()
                }
            }
        }
        return null
    }

    private fun isServiceModeMentioned(line: String): Boolean =
        PACKAGE in line || "/.ServiceModeApp" in line

    /**
     * Extracts the resumed activity line of `Display #[displayId]` from `dumpsys activity activities`: the first
     * `mResumedActivity:` (up to Android 12) or `topResumedActivity=` (from 12L); root tasks are listed top first.
     * The `ResumedActivity:` printed once after all displays is the focused display's, so it ends the search.
     */
    internal fun parseResumedActivity(activitiesDump: String, displayId: Int): String? {
        val marker = "Display #$displayId ("
        var inside = false
        for (line in activitiesDump.lineSequence()) {
            val trimmed = line.trimStart()
            if (!inside) {
                if (trimmed.startsWith(marker)) inside = true
                continue
            }
            if (trimmed.startsWith("Display #") || trimmed.startsWith("ResumedActivity:")) break
            if (trimmed.startsWith("mResumedActivity:") || trimmed.startsWith("topResumedActivity=")) return trimmed
        }
        return null
    }

    /** Extracts the numeric task ID from a resumed activity line (`... t123}`). */
    internal fun parseTaskId(resumedLine: String): Int? =
        TASK_ID_RE.find(resumedLine)?.groupValues?.get(1)?.toIntOrNull()

    /** The package of a resumed activity line (`… u0 com.example/.Main t123}`). */
    internal fun parsePackage(resumedLine: String): String? = PACKAGE_RE.find(resumedLine)?.groupValues?.get(1)

    /** True when [resumedLine] shows `ServiceModeApp` (and matches [expectedTaskId] when set). */
    internal fun isServiceModeResumed(resumedLine: String?, expectedTaskId: Int?): Boolean {
        if (resumedLine == null || !isServiceModeMentioned(resumedLine)) return false
        return expectedTaskId == null || parseTaskId(resumedLine) == expectedTaskId
    }

    /**
     * Gives the top focus back to the phone's display, then [release]s ours: where the platform does not destroy a
     * display's content on removal, a display released while it holds the focus has its task moved to the phone's
     * display in front.
     */
    internal fun leave(ours: Int, focused: () -> Int?, focusBack: () -> Boolean, sleep: (Long) -> Unit, release: () -> Unit) {
        runCatching { FocusKeeper.keep(ours, focused, focusBack, sleep) }
        runCatching(release)
    }

    /**
     * Where task [taskId] is in `dumpsys activity activities`: "display <n>, resumed", "display <n>, not resumed", or
     * "not running".
     */
    internal fun taskPlace(activitiesDump: String, taskId: Int): String {
        var display: Int? = null
        val token = Regex("""(?:Task\{\S+ #$taskId\b|\bt$taskId[}\s])""")
        for (line in activitiesDump.lineSequence()) {
            val trimmed = line.trimStart()
            if (trimmed.startsWith("Display #")) {
                display = trimmed.removePrefix("Display #").takeWhile { it.isDigit() || it == '-' }.toIntOrNull()
                continue
            }
            if (trimmed.startsWith("ResumedActivity:")) break
            val on = display ?: continue
            if (!token.containsMatchIn(line)) continue
            val resumed = parseResumedActivity(activitiesDump, on)?.let { parseTaskId(it) == taskId } == true
            return "display $on, ${if (resumed) "resumed" else "not resumed"}"
        }
        return "not running"
    }

    /** The display `dumpsys window windows` names as holding the top input focus, or null. */
    internal fun parseTopFocusedDisplay(windowDump: String): Int? =
        TOP_FOCUS_RE.find(windowDump)?.groupValues?.get(1)?.toIntOrNull()

    /** A node of `uiautomator dump --windows`: its text and the centre of its bounds, in its display's pixels. */
    internal data class DumpNode(val text: String, val x: Int, val y: Int)

    /** The display ids a `uiautomator dump --windows` file lists, and the nodes with text on [displayId]. */
    internal fun dumpNodes(xml: String, displayId: Int): Pair<List<Int>, List<DumpNode>> {
        val ids = ArrayList<Int>()
        val nodes = ArrayList<DumpNode>()
        for (section in DISPLAY_RE.findAll(xml)) {
            val id = section.groupValues[1].toIntOrNull() ?: continue
            ids += id
            if (id != displayId) continue
            for (node in NODE_RE.findAll(section.groupValues[2])) {
                val text = TEXT_ATTR_RE.find(node.value)?.groupValues?.get(1)?.let(::unescape)?.takeIf { it.isNotBlank() } ?: continue
                val b = BOUNDS_ATTR_RE.find(node.value)?.groupValues?.drop(1)?.map { it.toInt() } ?: continue
                if (b[2] <= b[0] || b[3] <= b[1]) continue
                nodes += DumpNode(text, (b[0] + b[2]) / 2, (b[1] + b[3]) / 2)
            }
        }
        return ids to nodes
    }

    private fun unescape(text: String): String =
        text.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'").replace("&amp;", "&")

    /** Formats [ms] as `seconds.millis` for `logcat -v epoch -t`. */
    internal fun formatEpochSince(ms: Long): String {
        val secs = ms / 1_000L
        val rem = (ms % 1_000L).coerceAtLeast(0L).toString().padStart(3, '0')
        return "$secs.$rem"
    }
}
