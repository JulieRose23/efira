package com.efira.app.modem.shizuku

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** Unit tests for [ServiceModeHelper] dumpsys parsers and [ServiceModeWindow] lifecycle state machine. */
class ServiceModeWindowTest {
    @Test
    fun parsesRecentsActivitiesAndFocusDumps() {
        val recents = """
            ACTIVITY MANAGER RECENT TASKS (dumpsys activity recents)
              Recent #0: Task{abc #41 type=standard A=10200:com.efira.app U=0 visible=true}
              Recent #1: Task{def #58 type=standard A=1001:com.sec.android.RilServiceModeApp U=0 visible=false}
              Recent #2: Task{ghi #72 type=standard A=1001:com.sec.android.RilServiceModeApp U=10 visible=false}
        """.trimIndent()
        assertEquals(58, ServiceModeHelper.parseRecentTaskId(recents, 0))
        assertEquals(72, ServiceModeHelper.parseRecentTaskId(recents, 10))
        assertNull(ServiceModeHelper.parseRecentTaskId(recents, 11))

        val activities = """
            Display #0 (activities from top to bottom):
              * Task{abc #41}
                mResumedActivity: ActivityRecord{111 u0 com.efira.app/.MainActivity t41}
            Display #4 (activities from top to bottom):
              * Task{def #58}
                mResumedActivity: ActivityRecord{222 u0 com.sec.android.RilServiceModeApp/.ServiceModeApp t58}
        """.trimIndent()
        val d0 = ServiceModeHelper.parseResumedActivity(activities, 0)!!
        assertEquals(41, ServiceModeHelper.parseTaskId(d0))
        assertFalse(ServiceModeHelper.isServiceModeResumed(d0, 58))

        val d4 = ServiceModeHelper.parseResumedActivity(activities, 4)!!
        assertTrue(ServiceModeHelper.isServiceModeResumed(d4, 58))
        assertFalse(ServiceModeHelper.isServiceModeResumed(d4, 99))
        assertNull(ServiceModeHelper.parseResumedActivity(activities, 7))

        // `dumpsys window windows`: the line follows the window list, after the global configuration.
        val windowDump = """
            WINDOW MANAGER WINDOWS (dumpsys window windows)
              Window #0 Window{5f1 u0 com.efira.app/com.efira.app.MainActivity}:
                mDisplayId=0 rootTaskId=41 mSession=Session{a 123:u0a374} mClient=android.os.BinderProxy@1

              mGlobalConfiguration={1.0 ?mcc?mnc [en_US] ldltr sw411dp w411dp h914dp}
              mHasPermanentDpad=false
              mTopFocusedDisplayId=4
              mInputMethodTarget in display# 0 Window{5f1 u0 com.efira.app/com.efira.app.MainActivity}
        """.trimIndent()
        assertEquals(4, ServiceModeHelper.parseTopFocusedDisplay(windowDump))
        assertEquals(0, ServiceModeHelper.parseTopFocusedDisplay("  mTopFocusedDisplayId=0\n"))
        assertNull(ServiceModeHelper.parseTopFocusedDisplay("WINDOW MANAGER WINDOWS (dumpsys window windows)\n"))
        assertEquals(1_797_762_390_123L to "moved task 814 to display 7", ServiceModeWindow.parseStep("step|1797762390123|moved task 814 to display 7"))
        assertNull(ServiceModeWindow.parseStep("opened|7|814|SNAPDRAGON_NR|1"))

        assertEquals("1794956000.005", ServiceModeHelper.formatEpochSince(1_794_956_000_005L))
    }

    @Test
    fun parsesRecentsWithoutInlineUserAndResumedActivityPerDisplay() {
        // Android 14 and later: no `U=` on the `Recent #N` line; the user is on the task's `userId=` line.
        val recents16 = """
            ACTIVITY MANAGER RECENT TASKS (dumpsys activity recents)
            mHiddenTasks=[Task{1e24095 #505 type=standard A=10374:com.efira.app}]
              Recent tasks:
              * Recent #0: Task{347d790 #2 type=home I=com.sec.android.app.launcher/.activities.LauncherActivity}
                userId=0 effectiveUid=u0a247
              * Recent #1: Task{9a21f10 #814 type=standard A=1001:com.sec.android.RilServiceModeApp}
                userId=0 effectiveUid=1001
                intent={cmp=com.sec.android.RilServiceModeApp/.ServiceModeApp}
                mActivityComponent=com.sec.android.RilServiceModeApp/.ServiceModeApp
              * Recent #2: Task{b77c101 #920 type=standard A=1001:com.sec.android.RilServiceModeApp}
                userId=10 effectiveUid=u10s1001
        """.trimIndent()
        assertEquals(814, ServiceModeHelper.parseRecentTaskId(recents16, 0))
        assertEquals(920, ServiceModeHelper.parseRecentTaskId(recents16, 10))
        assertNull(ServiceModeHelper.parseRecentTaskId(recents16, 11))

        // Task hidden from visible recents (`mHiddenTasks=[...]`) is still found.
        val hiddenOnly = """
            ACTIVITY MANAGER RECENT TASKS (dumpsys activity recents)
            mHiddenTasks=[Task{a1234 #612 type=standard A=1001:com.sec.android.RilServiceModeApp}]
              Recent tasks:
              * Recent #0: Task{347d790 #2 type=home I=com.sec.android.app.launcher/.Launcher}
                userId=0
        """.trimIndent()
        assertEquals(612, ServiceModeHelper.parseRecentTaskId(hiddenOnly, 0))

        // Layout of Android 12L+: displays top first, each leaf task with `topResumedActivity=`, then one
        // `ResumedActivity:` for the focused display. Focus back on display 0 puts the virtual display last.
        val focusOnPhone = """
            ACTIVITY MANAGER ACTIVITIES (dumpsys activity activities)
            Display #0 (activities from top to bottom):
              * Task{acb6d2e #1 type=undefined U=0 visible=true visibleRequested=true mode=fullscreen translucent=false sz=1}
                * Task{5c1e0aa #41 type=standard A=10374:com.efira.app U=0 rootTaskId=1 visible=true mode=fullscreen sz=1}
                  isSleeping=false
                  topResumedActivity=ActivityRecord{29418067 u0 com.efira.app/.MainActivity t41}
                  * Hist  #0: ActivityRecord{29418067 u0 com.efira.app/.MainActivity t41}

              Resumed activities in task display areas (from top to bottom):
                Resumed: ActivityRecord{29418067 u0 com.efira.app/.MainActivity t41}

            Display #5 (activities from top to bottom):
              * Task{9a21f10 #814 type=standard A=1001:com.sec.android.RilServiceModeApp U=0 visible=true mode=fullscreen sz=1}
                isSleeping=false
                topResumedActivity=ActivityRecord{88ab12 u0 com.sec.android.RilServiceModeApp/.ServiceModeApp t814}
                * Hist  #0: ActivityRecord{88ab12 u0 com.sec.android.RilServiceModeApp/.ServiceModeApp t814}
              * Task{e57e3a1 #815 type=standard A=10050:com.android.systemui U=0 visible=false mode=fullscreen sz=1}
                topResumedActivity=ActivityRecord{77f001 u0 com.android.systemui/.WallpaperActivity t815}

              Resumed activities in task display areas (from top to bottom):
                Resumed: ActivityRecord{88ab12 u0 com.sec.android.RilServiceModeApp/.ServiceModeApp t814}

              ResumedActivity: ActivityRecord{29418067 u0 com.efira.app/.MainActivity t41}

            ActivityTaskSupervisor state:
              topDisplayFocusedRootTask=Task{acb6d2e #1 type=undefined}
              Display: mDisplayId=0 (organized)
        """.trimIndent()
        assertEquals(814, ServiceModeHelper.parseActivityTaskId(focusOnPhone, 0))
        assertEquals(41, ServiceModeHelper.parseTaskId(ServiceModeHelper.parseResumedActivity(focusOnPhone, 0)!!))
        val d5 = ServiceModeHelper.parseResumedActivity(focusOnPhone, 5)!!
        assertTrue(ServiceModeHelper.isServiceModeResumed(d5, 814))
        assertFalse(ServiceModeHelper.isServiceModeResumed(d5, 999))
        assertNull(ServiceModeHelper.parseResumedActivity(focusOnPhone, 7))

        // Right after the launch the virtual display has focus and is printed first.
        val focusOnWindow = """
            Display #5 (activities from top to bottom):
              * Task{9a21f10 #814 type=standard A=1001:com.sec.android.RilServiceModeApp U=0 visible=true mode=fullscreen sz=1}
                topResumedActivity=ActivityRecord{88ab12 u0 com.sec.android.RilServiceModeApp/.ServiceModeApp t814}

            Display #0 (activities from top to bottom):
              * Task{5c1e0aa #41 type=standard A=10374:com.efira.app U=0 visible=true mode=fullscreen sz=1}
                topResumedActivity=ActivityRecord{29418067 u0 com.efira.app/.MainActivity t41}

              ResumedActivity: ActivityRecord{88ab12 u0 com.sec.android.RilServiceModeApp/.ServiceModeApp t814}
        """.trimIndent()
        assertTrue(ServiceModeHelper.isServiceModeResumed(ServiceModeHelper.parseResumedActivity(focusOnWindow, 5), 814))
        assertEquals(41, ServiceModeHelper.parseTaskId(ServiceModeHelper.parseResumedActivity(focusOnWindow, 0)!!))
    }

    private class FakeBackend : ServiceModeWindow.Backend {
        @Volatile
        var allowed = true

        @Volatile
        var active = false
        var rows = 25
        var kind: String? = "SNAPDRAGON_NR"

        /** Where the task is once it is off the display. */
        @Volatile
        var where: String? = null

        @Volatile
        var nextOpen: ServiceModeWindow.OpenResult = ServiceModeWindow.OpenResult.Opened("SNAPDRAGON_NR", 1)

        /** Everything asked of it, in order: "open 1", "dial", "hint", "front", "close". */
        val calls: MutableList<String> = Collections.synchronizedList(ArrayList())
        val opens: List<Int> get() = synchronized(calls) { calls.filter { it.startsWith("open ") }.map { it.split(' ')[1].toInt() } }
        val closes: Int get() = synchronized(calls) { calls.count { it == "close" } }

        /** Answers take this long on the IO pool, as the helper's do; 0: at once. */
        var openMs = 0L
        var checkMs = 0L

        @Volatile
        var inCheck = false

        /** The phone's own screen shows the menu. */
        @Volatile
        var onScreen = false

        /** What the dialer does with the code; false: there is no dialer. */
        var dialer: () -> Boolean = { false }
        val asks: MutableList<Boolean> = Collections.synchronizedList(ArrayList())

        override suspend fun ensureAllowed(ask: Boolean): Boolean {
            asks += ask
            return allowed
        }

        override suspend fun open(sim: Int, anew: Boolean): ServiceModeWindow.OpenResult {
            calls += "open $sim${if (anew) " anew" else ""}"
            if (openMs > 0) withContext(Dispatchers.IO) { Thread.sleep(openMs) }
            if (nextOpen is ServiceModeWindow.OpenResult.Opened) active = true
            return nextOpen
        }

        @Volatile
        var checks = 0

        override suspend fun check(): ServiceModeWindow.Check {
            checks++
            if (checkMs == 0L) return ServiceModeWindow.Check(active, rows, kind, where.takeUnless { active })
            // As the helper: the answer comes after a while, and after close() it says "not active".
            return withContext(Dispatchers.IO) {
                inCheck = true
                Thread.sleep(checkMs)
                inCheck = false
                ServiceModeWindow.Check(active, rows, kind)
            }
        }

        override suspend fun onScreen(): Boolean = onScreen

        override suspend fun dial(): Boolean {
            calls += "dial"
            return dialer()
        }

        override fun hint() {
            calls += "hint"
        }

        override suspend fun front() {
            calls += "front"
        }

        override fun close() {
            calls += "close"
            active = false
        }
    }

    private class Choices(@Volatile override var on: Boolean = false, @Volatile override var sim: Int = 1) : ServiceModeWindow.Stored

    private fun window(
        scope: CoroutineScope,
        backend: FakeBackend,
        reading: () -> ServiceModeReading,
        clock: () -> Long = System::currentTimeMillis,
        unlocked: () -> Boolean = { true },
        stored: ServiceModeWindow.Stored = Choices(),
        dataSim: () -> Int? = { null },
        waits: ServiceModeWindow.Waits = WAITS,
        onScreenOff: ((() -> Unit) -> Unit) = { },
    ) = ServiceModeWindow(
        supported = { true },
        unlocked = unlocked,
        registerScreenOff = { cb ->
            onScreenOff(cb)
            val undo: () -> Unit = { }
            undo
        },
        backend = backend,
        stored = stored,
        reader = reading,
        dataSim = dataSim,
        waits = waits,
        clock = clock,
        scope = scope,
    )

    /** Fresh figures of SIM [sim] that reached a reading, from a page logging rows now. */
    private fun figures(sim: Int) = ServiceModeReading(true, sim - 1, ServiceModeKind.SNAPDRAGON_NR, merged = true, rowAt = System.currentTimeMillis())

    private fun run(test: suspend CoroutineScope.(CoroutineScope) -> Unit) = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            test(scope)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun readingOnlyWithFreshFiguresAndRecoversAfterScreenOff() = run { scope ->
        var isUnlocked = true
        var screenOff: (() -> Unit)? = null
        var reading = figures(2)
        val stored = Choices(sim = 2)
        val backend = FakeBackend()
        val window = window(scope, backend, { reading }, unlocked = { isUnlocked }, stored = stored, onScreenOff = { screenOff = it })
        assertNull(window.status)

        assertNull(window.openOn)
        window.turnOn()
        assertTrue(stored.on)
        waitUntil { window.state.value.phase == ServiceModeWindow.Phase.READING }
        assertEquals(listOf(2), backend.opens)
        assertEquals(1, window.openOn)
        assertEquals("ServiceMode window: reading (SIM 2)", window.status)

        // Rows coming in say the window is there: the helper is not asked.
        delay(100L)
        assertEquals(0, backend.checks)

        // Screen off: the activity pauses -> WAITING_UNLOCK; unlock re-opens.
        isUnlocked = false
        screenOff?.invoke()
        backend.active = false
        waitUntil { window.state.value.phase == ServiceModeWindow.Phase.WAITING_UNLOCK }
        assertEquals(1, backend.checks)
        assertNull(window.openOn)
        isUnlocked = true
        waitUntil { window.state.value.phase == ServiceModeWindow.Phase.READING && backend.opens.size == 2 }

        // Closed while unlocked: opened again, and not shown as reading without figures.
        reading = ServiceModeReading.NONE
        backend.active = false
        waitUntil { backend.opens.size == 3 }
        assertEquals(ServiceModeWindow.Phase.STARTING, window.state.value.phase)
        reading = figures(2)
        waitUntil { window.state.value.phase == ServiceModeWindow.Phase.READING }

        window.turnOff()
        assertEquals(ServiceModeWindow.State(sim = 2), window.state.value)
        assertFalse(stored.on)
        assertEquals(1, backend.closes)
    }

    @Test
    fun closedAgainAndAgainItPausesBeforeTheNextTry() = run { scope ->
        val backend = FakeBackend()
        val window = window(scope, backend, { if (backend.active) figures(1) else ServiceModeReading.NONE }, waits = ServiceModeWindow.Waits(check = 25L, quick = 5L, closed = 700L))
        window.turnOn()
        repeat(4) { time ->
            waitUntil { backend.opens.size == time + 1 && window.state.value.phase == ServiceModeWindow.Phase.READING }
            backend.active = false
        }
        waitUntil { window.state.value.phase == ServiceModeWindow.Phase.SETUP_REQUIRED }
        assertEquals(ServiceModeWindow.Reason.CLOSED, window.state.value.reason)
        assertEquals(1, backend.closes)
        assertEquals(4, backend.opens.size)
        waitUntil { backend.opens.size == 5 && window.state.value.phase == ServiceModeWindow.Phase.READING }
    }

    @Test
    fun noReadingsWithItsReasonAfterTenSeconds() = run { scope ->
        var now = 1_000_000L
        var reading = ServiceModeReading(false, null, ServiceModeKind.MENU)
        val backend = FakeBackend().apply { rows = 0; kind = "MENU" }
        val window = window(scope, backend, { reading }, clock = { now })
        window.turnOn()
        // Open but nothing read yet: still starting, not "reading".
        waitUntil { backend.opens.size == 1 }
        delay(100L)
        assertEquals(ServiceModeWindow.Phase.STARTING, window.state.value.phase)
        now += ServiceModeWindow.NO_READINGS_MS
        waitUntil { window.state.value.phase == ServiceModeWindow.Phase.NO_READINGS }
        assertEquals(ServiceModeWindow.Reason.MENU, window.state.value.reason)

        // Rows arrive but are not read.
        backend.rows = 25
        backend.kind = "UNKNOWN"
        reading = ServiceModeReading(false, null, ServiceModeKind.UNKNOWN)
        waitUntil { window.state.value.reason == ServiceModeWindow.Reason.UNREAD }

        // Silent.
        backend.rows = 0
        backend.kind = null
        reading = ServiceModeReading.NONE
        waitUntil { window.state.value.reason == ServiceModeWindow.Reason.SILENT }

        // Figures of the other SIM: the menu is opened anew once; still the other SIM's, that is said.
        reading = figures(2)
        waitUntil { backend.opens.size == 2 }
        assertEquals("open 1 anew", backend.calls.last())
        now += ServiceModeWindow.NO_READINGS_MS
        waitUntil { window.state.value.reason == ServiceModeWindow.Reason.OTHER_SIM }
        assertEquals(2, backend.opens.size)

        // This SIM's page, but no SIM is on its cell: nothing reaches the readings.
        reading = ServiceModeReading(true, 0, ServiceModeKind.SNAPDRAGON_NR, merged = false)
        waitUntil { window.state.value.reason == ServiceModeWindow.Reason.NO_MATCH }

        // Figures of this SIM.
        reading = figures(1)
        waitUntil { window.state.value.phase == ServiceModeWindow.Phase.READING }

        // Gone again: kept as reading for a while, then none.
        reading = ServiceModeReading.NONE
        delay(100L)
        assertEquals(ServiceModeWindow.Phase.READING, window.state.value.phase)
        now += ServiceModeWindow.NO_READINGS_MS
        waitUntil { window.state.value.phase == ServiceModeWindow.Phase.NO_READINGS }
    }

    @Test
    fun simChosenWhileStartingReopensOnThatSim() = run { scope ->
        var reading = ServiceModeReading(false, null, ServiceModeKind.MENU)
        val stored = Choices(sim = 1)
        val backend = FakeBackend()
        val window = window(scope, backend, { reading }, stored = stored)
        window.turnOn()
        // Open, nothing read yet: still starting.
        waitUntil { backend.opens.size == 1 }
        delay(100L)
        assertEquals(ServiceModeWindow.Phase.STARTING, window.state.value.phase)

        window.selectSim(2)
        assertEquals(2, stored.sim)
        waitUntil { backend.opens == listOf(1, 2) }
        reading = figures(2)
        waitUntil { window.state.value.phase == ServiceModeWindow.Phase.READING }
        assertEquals(2, window.state.value.sim)
    }

    @Test
    fun autoReadsTheSimOnThePages() = run { scope ->
        var data: Int? = 2
        val stored = Choices(sim = ServiceModeWindow.AUTO)
        val backend = FakeBackend()
        val window = window(scope, backend, { figures(backend.opens.lastOrNull() ?: 1) }, stored = stored, dataSim = { data })
        // Nothing on the pages yet: the data SIM.
        window.turnOn()
        waitUntil { window.state.value.phase == ServiceModeWindow.Phase.READING }
        assertEquals(listOf(2), backend.opens)
        assertTrue(window.state.value.auto)
        assertTrue(window.state.value.covers(0) && window.state.value.covers(1))

        // The same SIM comes up on the pages: nothing to do; a SIM passed on the way is not gone to.
        window.follow(1)
        window.follow(0)
        window.follow(1)
        delay(WAITS.follow * 3)
        assertEquals(listOf(2), backend.opens)

        window.follow(0)
        waitUntil { backend.opens == listOf(2, 1) && window.state.value.phase == ServiceModeWindow.Phase.READING }
        assertEquals("ServiceMode window: reading (SIM 1, auto)", window.status)

        // The user's own choice stays, whatever the pages show.
        window.selectSim(1)
        assertFalse(window.state.value.auto)
        assertFalse(window.state.value.covers(1))
        window.follow(1)
        delay(WAITS.follow * 3)
        assertEquals(listOf(2, 1), backend.opens)

        // Back to Auto: to the SIM on the pages at once.
        data = null
        window.selectSim(ServiceModeWindow.AUTO)
        waitUntil { backend.opens == listOf(2, 1, 2) }
        assertEquals(ServiceModeWindow.AUTO, stored.sim)
        assertFalse(backend.calls.toString(), "close" in backend.calls)
    }

    @Test
    fun startsByItselfOnceSwitchedOnAndLeavesTheMenuOnTheScreen() = run { scope ->
        val stored = Choices(on = false)
        val backend = FakeBackend().apply { onScreen = true }
        var reading = ServiceModeReading.NONE
        var now = 1_000_000L
        val window = window(scope, backend, { reading }, clock = { now }, stored = stored)
        window.wake()
        delay(100L)
        assertEquals(ServiceModeWindow.Phase.OFF, window.state.value.phase)
        assertTrue(backend.asks.isEmpty())

        // The menu is on the phone's own screen: read from there, no window.
        stored.on = true
        reading = figures(1).copy(rowAt = now)
        window.wake()
        waitUntil { window.state.value.phase == ServiceModeWindow.Phase.READING }
        assertTrue(window.state.value.onScreen)
        assertEquals("ServiceMode window: reading (SIM 1, from the screen)", window.status)
        assertEquals(emptyList<Int>(), backend.opens)
        // By itself it never asks for Shizuku.
        assertEquals(listOf(false), backend.asks.toList())
        window.wake()
        assertEquals(1, backend.asks.size)

        // The person goes on to the other SIM's page there.
        now += ServiceModeWindow.NO_READINGS_MS
        reading = figures(2).copy(rowAt = now)
        waitUntil { window.state.value.reason == ServiceModeWindow.Reason.OTHER_SIM }
        assertTrue(window.state.value.onScreen)

        // Another SIM picked in the app meanwhile: the menu still stays where it is.
        window.selectSim(2)
        waitUntil { window.state.value.phase == ServiceModeWindow.Phase.READING && window.state.value.sim == 2 }
        window.selectSim(1)
        delay(100L)
        assertEquals(emptyList<Int>(), backend.opens)

        // Left: taken into the window.
        backend.onScreen = false
        now += 3_000L
        reading = ServiceModeReading.NONE
        waitUntil { backend.opens == listOf(1) }
        reading = figures(1)
        waitUntil { window.state.value.phase == ServiceModeWindow.Phase.READING && !window.state.value.onScreen }

        // The person opens the menu again: Android moves the task to the phone's screen, its SIM menu first. Left there,
        // then taken back.
        backend.onScreen = true
        backend.where = "display 0, resumed"
        reading = ServiceModeReading(false, null, ServiceModeKind.MENU, rowAt = now)
        backend.active = false
        waitUntil { window.state.value.onScreen }
        reading = figures(1).copy(rowAt = now)
        delay(100L)
        assertEquals(1, backend.opens.size)
        backend.onScreen = false
        now += 3_000L
        waitUntil { backend.opens.size == 2 && !window.state.value.onScreen }
    }

    @Test
    fun aShortPauseInTheReadingKeepsTheWindow() = run { scope ->
        val stored = Choices(on = true)
        val backend = FakeBackend()
        val window = window(scope, backend, { figures(1) }, stored = stored, waits = ServiceModeWindow.Waits(check = 25L, quick = 5L, rest = 300L))
        // Known from the start, before the modem is read.
        assertTrue(window.state.value.on && window.state.value.covers(0) && !window.state.value.covers(1))
        window.wake()
        waitUntil { window.state.value.phase == ServiceModeWindow.Phase.READING }
        window.rest()
        delay(100L)
        window.wake()
        delay(400L)
        assertEquals(ServiceModeWindow.Phase.READING, window.state.value.phase)
        assertEquals(1, backend.opens.size)

        // Over: closed, with the switch left on, so the SIM's pages stay.
        window.rest()
        waitUntil { window.state.value.phase == ServiceModeWindow.Phase.OFF }
        assertTrue(stored.on)
        assertTrue(window.state.value.covers(0))
        assertEquals("ServiceMode window: on, not started", window.status)
        assertEquals(1, backend.closes)
        window.wake()
        waitUntil { window.state.value.phase == ServiceModeWindow.Phase.READING }
    }

    @Test
    fun theDialerOpensTheMenuWhenTheUserAsked() = run { scope ->
        val gone = ServiceModeWindow.parseOpen("error|no_recent|ServiceMode task is not in Recents|Permission Denial")
        val stored = Choices(on = true)
        val backend = FakeBackend().apply { nextOpen = gone }
        var reading = ServiceModeReading.NONE
        val window = window(scope, backend, { reading }, stored = stored)

        // By itself: no dialer, only a note of what is left to do.
        window.wake()
        waitUntil { window.state.value.reason == ServiceModeWindow.Reason.NOT_IN_RECENTS }
        assertEquals(ServiceModeWindow.Phase.SETUP_REQUIRED, window.state.value.phase)
        delay(100L)
        assertEquals(listOf("open 1", "close"), backend.calls.toList())

        // Asked: the dialer with the code; the menu comes up, the app comes back, the window opens.
        backend.dialer = {
            backend.nextOpen = ServiceModeWindow.OpenResult.Opened("EXYNOS_LTE", null)
            scope.launch {
                delay(100L)
                reading = ServiceModeReading(false, null, ServiceModeKind.MENU, rowAt = System.currentTimeMillis())
            }
            true
        }
        val phases = Collections.synchronizedList(ArrayList<ServiceModeWindow.Phase>())
        val watching = scope.launch(Dispatchers.Unconfined) { window.state.collect { phases += it.phase } }
        window.turnOn()
        waitUntil { backend.opens.size == 3 }
        reading = figures(1)
        waitUntil { window.state.value.phase == ServiceModeWindow.Phase.READING }
        watching.cancel()
        assertEquals(listOf("open 1", "close", "open 1", "dial", "front", "open 1"), backend.calls.toList())
        assertTrue(phases.toString(), ServiceModeWindow.Phase.DIALING in phases)
        assertFalse(phases.toString(), ServiceModeWindow.Phase.ERROR in phases)
    }

    @Test
    fun withoutTheMenuItWaitsForTheUserToOpenIt() = run { scope ->
        var now = 1_000_000L
        val backend = FakeBackend().apply { nextOpen = ServiceModeWindow.parseOpen("error|no_recent|ServiceMode task is not in Recents|") }
        var reading = ServiceModeReading.NONE
        // No dialer either.
        val window = window(scope, backend, { reading }, clock = { now })
        window.turnOn()
        waitUntil { window.state.value.phase == ServiceModeWindow.Phase.SETUP_REQUIRED }
        assertEquals("ServiceMode window: setup required (not_in_recents: ServiceMode task is not in Recents)", window.status)
        assertEquals(listOf("open 1", "dial", "close"), backend.calls.toList())

        // Dialed by hand: read from the screen while it is there, and taken once it is left.
        backend.nextOpen = ServiceModeWindow.OpenResult.Opened("EXYNOS_LTE", null)
        backend.onScreen = true
        now += 1_000L
        reading = figures(1).copy(rowAt = now)
        waitUntil { window.state.value.phase == ServiceModeWindow.Phase.READING && window.state.value.onScreen }
        assertEquals(1, backend.opens.size)
        backend.onScreen = false
        now += 3_000L
        waitUntil { backend.opens.size == 2 }
    }

    @Test
    fun aFailedOpenIsTriedAgainAFewTimes() = run { scope ->
        val backend = FakeBackend().apply { nextOpen = ServiceModeWindow.parseOpen("error|failed|DeadObjectException|") }
        val window = window(scope, backend, { ServiceModeReading.NONE }, waits = ServiceModeWindow.Waits(check = 25L, quick = 5L, retries = listOf(20L, 40L)))
        window.turnOn()
        waitUntil { backend.opens.size == 3 }
        delay(200L)
        assertEquals(3, backend.opens.size)
        assertEquals(ServiceModeWindow.Phase.ERROR, window.state.value.phase)
        assertEquals("ServiceMode window: other: DeadObjectException", window.status)

        // The user's own try starts over.
        backend.nextOpen = ServiceModeWindow.OpenResult.Opened("EXYNOS_LTE", null)
        window.turnOn()
        waitUntil { backend.opens.size == 4 && backend.active }
    }

    @Test
    fun aMenuThatStaysSilentIsMadeAgainAtOnce() = run { scope ->
        val backend = FakeBackend().apply { nextOpen = ServiceModeWindow.parseOpen("error|timeout|ServiceMode logged nothing from the virtual display|") }
        val window = window(scope, backend, { ServiceModeReading.NONE }, waits = ServiceModeWindow.Waits(check = 25L, quick = 5L, retries = listOf(200L)))
        window.turnOn()
        waitUntil { backend.opens.size == 2 }
        assertEquals("open 1 anew", backend.calls.last { it.startsWith("open") })
        waitUntil { window.state.value.reason == ServiceModeWindow.Reason.SILENT }
        delay(100L)
        assertEquals(2, backend.opens.size)
    }

    @Test
    fun withoutShizukuNothingIsOpened() = run { scope ->
        val stored = Choices()
        val backend = FakeBackend().apply { allowed = false }
        val window = window(scope, backend, { figures(1) }, stored = stored)
        window.turnOn()
        waitUntil { window.state.value.phase == ServiceModeWindow.Phase.ERROR }
        assertEquals(ServiceModeWindow.Reason.NO_SHIZUKU, window.state.value.reason)
        assertEquals(listOf(true), backend.asks.toList())
        assertTrue(backend.opens.isEmpty())

        // Allowed later, the next reading through Shizuku starts it.
        backend.allowed = true
        waitUntil { window.wake(); window.state.value.phase == ServiceModeWindow.Phase.READING }
        assertEquals(1, backend.opens.size)
    }

    @Test
    fun closingGivesFocusBackBeforeTheReleaseAndWaitsForTheHelper() {
        // The helper: the phone's display gets the focus back before ours is released.
        val calls = ArrayList<String>()
        var focus = 7
        ServiceModeHelper.leave(
            7,
            focused = { calls += "read"; focus },
            focusBack = { calls += "focusBack"; focus = 0; true },
            sleep = { },
            release = { calls += "release" },
        )
        assertEquals(listOf("read", "focusBack", "read", "release"), calls)
        calls.clear()
        ServiceModeHelper.leave(7, focused = { calls += "read"; 0 }, focusBack = { calls += "focusBack"; true }, sleep = { }, release = { calls += "release" })
        assertEquals(listOf("read", "release"), calls)

        // The app: the session is stopped only once the helper's output has ended, or after the limit.
        val helperOut = PipedOutputStream()
        val reader = PipedInputStream(helperOut).bufferedReader()
        val order = Collections.synchronizedList(ArrayList<String>())
        thread {
            Thread.sleep(200L)
            order += "helper exited"
            helperOut.close()
        }
        assertTrue(ServiceModeWindow.awaitEnd(reader, 2_000L) { order += "stop" })
        assertEquals(listOf("helper exited", "stop"), order)

        val stuckOut = PipedOutputStream()
        val stuck = PipedInputStream(stuckOut).bufferedReader()
        val started = System.currentTimeMillis()
        var stopped = false
        assertFalse(ServiceModeWindow.awaitEnd(stuck, 300L) { stopped = true; stuckOut.close() })
        assertTrue(stopped)
        assertTrue(System.currentTimeMillis() - started >= 300L)
    }

    @Test
    fun aCheckThatFindsTheTaskGoneSaysWhereItIs() {
        val back = """
            Display #0 (activities from top to bottom):
              * Task{9a21f10 #814 type=standard A=1001:com.sec.android.RilServiceModeApp U=0 visible=true mode=fullscreen sz=1}
                topResumedActivity=ActivityRecord{88ab12 u0 com.sec.android.RilServiceModeApp/.ServiceModeApp t814}
              * Task{5c1e0aa #41 type=standard A=10374:com.efira.app U=0 visible=false mode=fullscreen sz=1}

              ResumedActivity: ActivityRecord{88ab12 u0 com.sec.android.RilServiceModeApp/.ServiceModeApp t814}
        """.trimIndent()
        assertEquals("display 0, resumed", ServiceModeHelper.taskPlace(back, 814))
        assertEquals("display 0, not resumed", ServiceModeHelper.taskPlace(back, 41))
        assertEquals("not running", ServiceModeHelper.taskPlace(back, 815))
        assertEquals(ServiceModeWindow.Check(false, 3, "SNAPDRAGON_NR", "display 0, resumed"), ServiceModeWindow.parseCheck("active|0|3|SNAPDRAGON_NR|display 0, resumed"))
        assertEquals(ServiceModeWindow.Check(true, 3, "SNAPDRAGON_NR"), ServiceModeWindow.parseCheck("active|1|3|SNAPDRAGON_NR|"))
    }

    @Test
    fun traceKeepsTheStepsOfTheOpenAndNotTheBlankRowsAtTheEnd() {
        ServiceModeTrace.reset()
        try {
            val screen = ServiceModeScreen(1_797_762_390_000L, ServiceModeScreens.S26_NR_SA_CA)
            ServiceModeTrace.frame(screen, ServiceModeParser.read(screen), null)
            ServiceModeTrace.openStarted(2)
            ServiceModeTrace.step(1_797_762_390_123L, "moved task 814 to display 7")
            val text = ServiceModeTrace.text()!!
            assertTrue(text, text.contains("rows: ${ServiceModeScreens.S26_NR_SA_CA.size - 3} and 3 blank\n"))
            assertTrue(text, text.contains("| [<] BACK\n| -------------------------------\n\nread:"))
            assertTrue(text, Regex("""== last open ==\n\d\d:\d\d:\d\d\.\d{3} open SIM 2\n\d\d:\d\d:\d\d\.123 moved task 814 to display 7\n""").containsMatchIn(text))
        } finally {
            ServiceModeTrace.reset()
        }
    }

    @Test
    fun stopDuringACheckEndsOffWithOneClose() = run { scope ->
        val backend = FakeBackend().apply { checkMs = 300L }
        val window = window(scope, backend, { figures(1).copy(rowAt = 0L) })
        window.turnOn()
        waitUntil { window.state.value.phase == ServiceModeWindow.Phase.READING && backend.inCheck }
        window.stop()
        delay(600L)
        assertEquals(ServiceModeWindow.Phase.OFF, window.state.value.phase)
        assertEquals(1, backend.closes)
    }

    @Test
    fun simChangeDuringACheckNeverPassesThroughSetup() = run { scope ->
        var reading = figures(1).copy(rowAt = 0L)
        val backend = FakeBackend().apply { checkMs = 300L }
        val window = window(scope, backend, { reading })
        val phases = Collections.synchronizedList(ArrayList<ServiceModeWindow.Phase>())
        scope.launch { window.state.collect { phases += it.phase } }
        window.turnOn()
        waitUntil { window.state.value.phase == ServiceModeWindow.Phase.READING && backend.inCheck }
        backend.openMs = 300L
        window.selectSim(2)
        reading = figures(2).copy(rowAt = 0L)
        waitUntil { backend.opens == listOf(1, 2) && window.state.value.phase == ServiceModeWindow.Phase.READING }
        assertEquals(2, window.state.value.sim)
        assertFalse(phases.toString(), ServiceModeWindow.Phase.SETUP_REQUIRED in phases)
        assertEquals(0, backend.closes)
    }

    @Test
    fun helperErrorsBecomeReasons() = run { scope ->
        val backend = FakeBackend().apply {
            nextOpen = ServiceModeWindow.parseOpen("error|no_sim_row|SIM 1 row not found|displays 0,7, ours 7: no text")
        }
        val window = window(scope, backend, { ServiceModeReading.NONE })
        window.turnOn()
        waitUntil { window.state.value.phase == ServiceModeWindow.Phase.SETUP_REQUIRED }
        assertEquals(ServiceModeWindow.Reason.NO_SIM_ROW, window.state.value.reason)
        assertTrue(ServiceModeTrace.text()!!.contains("no_sim_row: SIM 1 row not found [displays 0,7, ours 7: no text]"))

        assertEquals(ServiceModeWindow.Reason.NOT_IN_RECENTS, (ServiceModeWindow.parseOpen("error|no_recent|ServiceMode task is not in Recents|") as ServiceModeWindow.OpenResult.SetupRequired).reason)
        assertEquals(ServiceModeWindow.Reason.DUMP_FAILED, (ServiceModeWindow.parseOpen("error|dump_failed|ERROR: could not get idle state.|BASIC INFORMATION") as ServiceModeWindow.OpenResult.SetupRequired).reason)
        assertEquals(ServiceModeWindow.OpenResult.Opened("SNAPDRAGON_NR", 1), ServiceModeWindow.parseOpen("opened|7|814|SNAPDRAGON_NR|1"))
        assertEquals(ServiceModeWindow.OpenResult.Opened("EXYNOS_LTE", null), ServiceModeWindow.parseOpen("opened|7|814|EXYNOS_LTE|-"))
        assertEquals(ServiceModeWindow.Check(true, 12, "MENU"), ServiceModeWindow.parseCheck("active|1|12|MENU"))
        assertEquals(ServiceModeWindow.Check(false, 0, null), ServiceModeWindow.parseCheck("active|0|0|-"))
        assertEquals(ServiceModeWindow.Check(false), ServiceModeWindow.parseCheck(null))
        for (reply in listOf("opened|7|814|EXYNOS_LTE|-", "error|no_recent|x|", "active|1|2|-|", "place|not running", "pressed|1", "closed")) assertTrue(reply, ServiceModeWindow.isReplyLine(reply))
        assertFalse(ServiceModeWindow.isReplyLine("step|1797762390123|menu"))
    }

    @Test
    fun aStartWithoutTheCodeIsToldFromARefusedOne() {
        assertNull(ServiceModeHelper.refusal("Starting: Intent { cmp=com.sec.android.RilServiceModeApp/.ServiceModeApp (has extras) }\n"))
        val denied = """
            Starting: Intent { cmp=com.sec.android.RilServiceModeApp/.ServiceModeApp (has extras) }

            Exception occurred while executing 'start':
            java.lang.SecurityException: Permission Denial: starting Intent { flg=0x10000000 cmp=com.sec.android.RilServiceModeApp/.ServiceModeApp (has extras) } from null (pid=9120, uid=2000) requires a permission
        """.trimIndent()
        assertTrue(ServiceModeHelper.refusal(denied)!!.startsWith("java.lang.SecurityException: Permission Denial: starting Intent"))
        val missing = """
            Starting: Intent { cmp=com.sec.android.RilServiceModeApp/.ServiceModeApp }
            Error type 3
            Error: Activity class {com.sec.android.RilServiceModeApp/com.sec.android.RilServiceModeApp.ServiceModeApp} does not exist.
        """.trimIndent()
        assertEquals("Error: Activity class {com.sec.android.RilServiceModeApp/com.sec.android.RilServiceModeApp.ServiceModeApp} does not exist.", ServiceModeHelper.refusal(missing))
        assertEquals("no answer from am", ServiceModeHelper.refusal(""))

        assertEquals("com.samsung.android.dialer", ServiceModeHelper.parsePackage("topResumedActivity=ActivityRecord{29418067 u0 com.samsung.android.dialer/.DialtactsActivity t52}"))
        assertEquals("com.efira.app", ServiceModeHelper.parsePackage("mResumedActivity: ActivityRecord{111 u10 com.efira.app/.MainActivity t41}"))
        assertNull(ServiceModeHelper.parsePackage("mResumedActivity: null"))

        // The code dialed on the phone starts the menu; Recents, and we from there, start it with a flag of theirs.
        val start = "1797940786.044  2237  3526 I ActivityTaskManager: START u0 {flg=0x10000000 cmp=com.sec.android.RilServiceModeApp/.ServiceModeApp (has extras)} from uid 1001"
        assertTrue(ServiceModeHelper.isDialed(start))
        assertTrue(ServiceModeHelper.isDialed(start.replace("flg=0x10000000 ", "").replace("from uid 1001", "with LAUNCH_MULTIPLE from uid 1001 (rr=null) (BAL_ALLOW_VISIBLE_WINDOW) result code=0")))
        assertFalse(ServiceModeHelper.isDialed(start.replace("0x10000000", "0x10100000")))
        assertFalse(ServiceModeHelper.isDialed(start.replace("com.sec.android.RilServiceModeApp/.ServiceModeApp", "com.samsung.android.dialer/.DialtactsActivity")))
        assertFalse(ServiceModeHelper.isDialed("1797940786.044  2237  3526 I ActivityTaskManager: Displayed com.sec.android.RilServiceModeApp/.ServiceModeApp: +210ms"))
    }

    private companion object {
        val WAITS = ServiceModeWindow.Waits(check = 25L, quick = 5L, follow = 60L)
    }

    private suspend fun waitUntil(timeoutMs: Long = 2_000L, check: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (check()) return
            delay(10L)
        }
        assertTrue("Condition did not hold within $timeoutMs ms", check())
    }

    @Test
    fun closeNeverWaitsForTheLockAnOpenHolds() {
        val lock = Any()
        val held = CountDownLatch(1)
        val release = CountDownLatch(1)
        thread { synchronized(lock) { held.countDown(); release.await() } }
        held.await()
        val closed = CountDownLatch(1)
        val started = System.nanoTime()
        ServiceModeWindow.closeWhenFree(lock, isCurrent = { true }) { closed.countDown() }
        assertTrue(System.nanoTime() - started < TimeUnit.MILLISECONDS.toNanos(200))
        assertEquals(1L, closed.count)
        release.countDown()
        assertTrue(closed.await(2, TimeUnit.SECONDS))

        // Replaced by a later request meanwhile: not closed.
        val asked = CountDownLatch(1)
        var ran = false
        ServiceModeWindow.closeWhenFree(lock, isCurrent = { asked.countDown(); false }) { ran = true }
        assertTrue(asked.await(2, TimeUnit.SECONDS))
        assertFalse(ran)
        // With the lock held by the caller itself: at once.
        var now = false
        synchronized(lock) { ServiceModeWindow.closeWhenFree(lock, isCurrent = { false }) { now = true } }
        assertTrue(now)
    }
}
