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
        var allowed = true
        var active = false
        var rows = 25
        var kind: String? = "SNAPDRAGON_NR"
        var nextOpen: ServiceModeWindow.OpenResult = ServiceModeWindow.OpenResult.Opened("SNAPDRAGON_NR", 1)
        val opens = ArrayList<Int>()
        var closes = 0

        /** Answers take this long on the IO pool, as the helper's do; 0: at once. */
        var openMs = 0L
        var checkMs = 0L

        @Volatile
        var inCheck = false

        override suspend fun ensureAllowed(): Boolean = allowed

        override suspend fun open(sim: Int): ServiceModeWindow.OpenResult {
            opens += sim
            if (openMs > 0) withContext(Dispatchers.IO) { Thread.sleep(openMs) }
            if (nextOpen is ServiceModeWindow.OpenResult.Opened) active = true
            return nextOpen
        }

        override suspend fun check(): ServiceModeWindow.Check {
            if (checkMs == 0L) return ServiceModeWindow.Check(active, rows, kind)
            // As the helper: the answer comes after a while, and after close() it says "not active".
            return withContext(Dispatchers.IO) {
                inCheck = true
                Thread.sleep(checkMs)
                inCheck = false
                ServiceModeWindow.Check(active, rows, kind)
            }
        }

        override fun close() {
            closes++
            active = false
        }
    }

    private fun window(
        scope: CoroutineScope,
        backend: FakeBackend,
        reading: () -> ServiceModeReading,
        clock: () -> Long = System::currentTimeMillis,
        unlocked: () -> Boolean = { true },
        sim: IntArray = intArrayOf(1),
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
        readSim = { sim[0] },
        saveSim = { sim[0] = it },
        reader = reading,
        pollMs = 25L,
        clock = clock,
        scope = scope,
    )

    @Test
    fun readingOnlyWithFreshFiguresAndRecoversAfterScreenOff() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            var isUnlocked = true
            var screenOff: (() -> Unit)? = null
            var reading = ServiceModeReading(true, 1, ServiceModeKind.SNAPDRAGON_NR, merged = true)
            val sim = intArrayOf(2)
            val backend = FakeBackend()
            val window = window(scope, backend, { reading }, unlocked = { isUnlocked }, sim = sim, onScreenOff = { screenOff = it })

            window.start()
            waitUntil { window.state.value.phase == ServiceModeWindow.Phase.READING }
            assertEquals(listOf(2), backend.opens)
            assertEquals("ServiceMode window: reading (SIM 2)", window.status)

            // Screen off: the activity pauses -> WAITING_UNLOCK; unlock re-opens.
            isUnlocked = false
            screenOff?.invoke()
            backend.active = false
            waitUntil { window.state.value.phase == ServiceModeWindow.Phase.WAITING_UNLOCK }
            isUnlocked = true
            waitUntil { window.state.value.phase == ServiceModeWindow.Phase.READING && backend.opens.size == 2 }

            // Closed while unlocked: never shown as reading.
            reading = ServiceModeReading.NONE
            backend.active = false
            waitUntil { window.state.value.phase == ServiceModeWindow.Phase.SETUP_REQUIRED }
            assertEquals(ServiceModeWindow.Reason.CLOSED, window.state.value.reason)
            assertTrue(backend.closes >= 1)

            window.stop()
            assertEquals(ServiceModeWindow.Phase.OFF, window.state.value.phase)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun noReadingsWithItsReasonAfterTenSeconds() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            var now = 1_000_000L
            var reading = ServiceModeReading(false, null, ServiceModeKind.MENU)
            val backend = FakeBackend().apply { rows = 0; kind = "MENU" }
            val window = window(scope, backend, { reading }, clock = { now })
            window.start()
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

            // Figures of the other SIM.
            reading = ServiceModeReading(true, 1, ServiceModeKind.SNAPDRAGON_NR, merged = true)
            waitUntil { window.state.value.reason == ServiceModeWindow.Reason.OTHER_SIM }

            // This SIM's page, but no SIM is on its cell: nothing reaches the readings.
            reading = ServiceModeReading(true, 0, ServiceModeKind.SNAPDRAGON_NR, merged = false)
            waitUntil { window.state.value.reason == ServiceModeWindow.Reason.NO_MATCH }

            // Figures of this SIM.
            reading = ServiceModeReading(true, 0, ServiceModeKind.SNAPDRAGON_NR, merged = true)
            waitUntil { window.state.value.phase == ServiceModeWindow.Phase.READING }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun simChosenWhileStartingReopensOnThatSim() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            var reading = ServiceModeReading(false, null, ServiceModeKind.MENU)
            val sim = intArrayOf(1)
            val backend = FakeBackend()
            val window = window(scope, backend, { reading }, sim = sim)
            window.start()
            // Open, nothing read yet: still starting.
            waitUntil { backend.opens.size == 1 }
            delay(100L)
            assertEquals(ServiceModeWindow.Phase.STARTING, window.state.value.phase)

            window.selectSim(2)
            assertEquals(2, sim[0])
            waitUntil { backend.opens == listOf(1, 2) }
            reading = ServiceModeReading(true, 1, ServiceModeKind.SNAPDRAGON_NR, merged = true)
            waitUntil { window.state.value.phase == ServiceModeWindow.Phase.READING }
            assertEquals(2, window.state.value.sim)
        } finally {
            scope.cancel()
        }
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
    fun stopDuringACheckEndsOffWithOneClose() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val backend = FakeBackend().apply { checkMs = 300L }
            val window = window(scope, backend, { ServiceModeReading(true, 0, ServiceModeKind.SNAPDRAGON_NR, merged = true) })
            window.start()
            waitUntil { window.state.value.phase == ServiceModeWindow.Phase.READING && backend.inCheck }
            window.stop()
            delay(600L)
            assertEquals(ServiceModeWindow.Phase.OFF, window.state.value.phase)
            assertEquals(1, backend.closes)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun simChangeDuringACheckNeverPassesThroughSetup() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            var reading = ServiceModeReading(true, 0, ServiceModeKind.SNAPDRAGON_NR, merged = true)
            val backend = FakeBackend().apply { checkMs = 300L }
            val window = window(scope, backend, { reading }, sim = intArrayOf(1))
            val phases = Collections.synchronizedList(ArrayList<ServiceModeWindow.Phase>())
            scope.launch { window.state.collect { phases += it.phase } }
            window.start()
            waitUntil { window.state.value.phase == ServiceModeWindow.Phase.READING && backend.inCheck }
            backend.openMs = 300L
            window.selectSim(2)
            reading = ServiceModeReading(true, 1, ServiceModeKind.SNAPDRAGON_NR, merged = true)
            waitUntil { backend.opens == listOf(1, 2) && window.state.value.phase == ServiceModeWindow.Phase.READING }
            assertEquals(2, window.state.value.sim)
            assertFalse(phases.toString(), ServiceModeWindow.Phase.SETUP_REQUIRED in phases)
            assertEquals(0, backend.closes)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun helperErrorsBecomeReasons() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val backend = FakeBackend().apply {
                nextOpen = ServiceModeWindow.parseOpen("error|no_sim_row|SIM 1 row not found|displays 0,7, ours 7: no text")
            }
            val window = window(scope, backend, { ServiceModeReading.NONE })
            window.start()
            waitUntil { window.state.value.phase == ServiceModeWindow.Phase.SETUP_REQUIRED }
            assertEquals(ServiceModeWindow.Reason.NO_SIM_ROW, window.state.value.reason)
            assertTrue(ServiceModeTrace.text()!!.contains("no_sim_row: SIM 1 row not found [displays 0,7, ours 7: no text]"))
        } finally {
            scope.cancel()
        }

        assertEquals(ServiceModeWindow.Reason.NOT_IN_RECENTS, (ServiceModeWindow.parseOpen("error|no_recent|ServiceMode task is not in Recents|") as ServiceModeWindow.OpenResult.SetupRequired).reason)
        assertEquals(ServiceModeWindow.Reason.DUMP_FAILED, (ServiceModeWindow.parseOpen("error|dump_failed|ERROR: could not get idle state.|BASIC INFORMATION") as ServiceModeWindow.OpenResult.SetupRequired).reason)
        assertEquals(ServiceModeWindow.OpenResult.Opened("SNAPDRAGON_NR", 1), ServiceModeWindow.parseOpen("opened|7|814|SNAPDRAGON_NR|1"))
        assertEquals(ServiceModeWindow.OpenResult.Opened("EXYNOS_LTE", null), ServiceModeWindow.parseOpen("opened|7|814|EXYNOS_LTE|-"))
        assertEquals(ServiceModeWindow.Check(true, 12, "MENU"), ServiceModeWindow.parseCheck("active|1|12|MENU"))
        assertEquals(ServiceModeWindow.Check(false, 0, null), ServiceModeWindow.parseCheck("active|0|0|-"))
        assertEquals(ServiceModeWindow.Check(false), ServiceModeWindow.parseCheck(null))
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
