package com.efira.app.modem.shizuku

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** The helper's open after the move: SIM chosen by its row's text, success only on a page logged from the display. */
class ServiceModeOpenerTest {
    /**
     * The phone as the helper sees it: lines become visible at their log time, the task resumes on the display at
     * [resumeAt], taps and BACK add the screens [onTap] / [onBack] return. As on Android 17, a tap or key sent to our
     * display moves the top focus there; [focusMovesAfterResume] moves it there that long after the task resumed.
     */
    private class Phone(
        var now: Long,
        private var resumeAt: Long,
        val dumps: MutableList<() -> String>,
        override val displayId: Int = 7,
    ) : ServiceModeDevice {
        val lines = ArrayList<Pair<Long, String>>()
        val taps = ArrayList<Pair<Int, Int>>()
        var backs = 0
        val calls = ArrayList<String>()
        val notes = ArrayList<String>()
        var focus = 0
        var focusMovesAfterResume: Long? = null
        var frontTaskKnown = true
        var refusesFocus = false

        /** What pressing a row does and returns; null: rows can't be read this way (the dump then). */
        var onPress: ((Regex, Long) -> PressedRow?)? = null
        var onTap: (Long) -> Unit = {}
        var onBack: (Long) -> Unit = {}

        fun screen(rows: List<String>, atMs: Long) {
            ServiceModeScreens.log(rows, atMs / 1_000, (atMs % 1_000).toInt()).forEach { lines += atMs to it }
        }

        fun destroyed(atMs: Long) {
            lines += atMs to ServiceModeScreens.destroyed(atMs / 1_000, (atMs % 1_000).toInt())
        }

        override fun now(): Long = now

        override fun sleep(ms: Long) {
            now += ms
        }

        override fun log(sinceMs: Long): String =
            lines.filter { it.first in sinceMs..now }.joinToString("\n") { it.second }

        override fun resumed(): Boolean = now >= resumeAt

        /** Another start brings the task up this long after it; null: there is none. */
        var againAfter: Long? = null

        override fun startAgain() {
            calls += "again"
            againAfter?.let { resumeAt = now + it }
        }

        override fun focusedDisplay(): Int? {
            val after = focusMovesAfterResume
            if (after != null && now >= resumeAt + after) {
                focus = displayId
                focusMovesAfterResume = null
            }
            return focus
        }

        override fun focusBack(): Boolean {
            if (!frontTaskKnown) return false
            calls += "focusBack"
            if (!refusesFocus) focus = 0
            return true
        }

        override fun note(step: String) {
            notes += step
        }

        override fun press(row: Regex): PressedRow? = onPress?.let { press ->
            calls += "press"
            press(row, now)
        }

        override fun dump(): String {
            calls += "dump"
            return dumps.removeAt(0)()
        }

        override fun tap(x: Int, y: Int) {
            taps += x to y
            calls += "tap"
            focus = displayId
            onTap(now)
        }

        override fun back() {
            backs++
            calls += "back"
            focus = displayId
            onBack(now)
        }
    }

    /** `uiautomator dump --windows` in AOSP's shape: the phone's display and ours, the menu rows ~79 px apart. */
    private fun menuDump(ours: Int = 7, withRows: Boolean = true): String {
        val rows = if (withRows) MENU_ROWS else ""
        return """
        <?xml version='1.0' encoding='UTF-8' standalone='yes' ?>
        <displays><display id="0"><window index="0" title="Efira" bounds="[0,0][1080,2340]" active="true" focused="true" accessibility-focused="false" id="12" layer="1" type="TYPE_APPLICATION"><hierarchy rotation="0"><node index="0" text="[2] SIM2 INFORMATION" resource-id="" class="android.widget.TextView" package="com.efira.app" content-desc="" checkable="false" checked="false" clickable="false" enabled="true" focusable="false" focused="false" scrollable="false" long-clickable="false" password="false" selected="false" bounds="[0,1000][1080,1079]" /></hierarchy></window></display>
        <display id="$ours"><window index="0" title="ServiceMode" bounds="[0,0][1080,2340]" active="true" focused="false" accessibility-focused="false" id="40" layer="1" type="TYPE_APPLICATION"><hierarchy rotation="0"><node index="0" text="" resource-id="" class="android.widget.FrameLayout" package="com.sec.android.RilServiceModeApp" content-desc="" checkable="false" checked="false" clickable="false" enabled="true" focusable="false" focused="false" scrollable="false" long-clickable="false" password="false" selected="false" bounds="[0,0][1080,2340]">$rows</node></hierarchy></window></display></displays>
        """.trimIndent()
    }

    private val t0 = 1_797_762_390_000L

    private fun expectFailure(code: String, block: () -> Unit): ServiceModeFailure {
        try {
            block()
        } catch (failure: ServiceModeFailure) {
            assertEquals(code, failure.code)
            return failure
        }
        fail("expected $code")
        throw AssertionError()
    }

    @Test
    fun dumpParserTakesOnlyOurDisplaysNodes() {
        val (ids, nodes) = ServiceModeHelper.dumpNodes(menuDump(), 7)
        assertEquals(listOf(0, 7), ids)
        assertEquals(listOf("BASIC INFORMATION", " [1] SIM1 INFORMATION", " [2] SIM2 INFORMATION"), nodes.map { it.text })
        val sim2 = nodes.single { ServiceModeParser.simRow(2).containsMatchIn(it.text) }
        assertEquals(540 to 369, sim2.x to sim2.y)
        assertTrue(ServiceModeHelper.dumpNodes(menuDump(), 9).second.isEmpty())
    }

    @Test
    fun menuAfterTheMoveIsAnsweredByTappingTheSimRow() {
        val phone = Phone(t0, resumeAt = t0 + 400, dumps = mutableListOf({ menuDump() }))
        // The page shown before the move, then the relaunch on our display brings up the menu.
        phone.screen(ServiceModeScreens.S26_NR_SA, t0 + 100)
        phone.destroyed(t0 + 300)
        phone.screen(ServiceModeScreens.S26_MENU, t0 + 450)
        phone.onTap = { at -> phone.screen(ServiceModeScreens.S26_NR_SA, at + 600) }
        val opened = ServiceModeOpener(phone, sim = 2, launchedAt = t0).run()
        assertEquals(ServiceModeKind.SNAPDRAGON_NR, opened.kind)
        assertEquals(1, opened.slot)
        assertEquals(listOf(540 to 369), phone.taps)
        // The tap moved the focus to our display; it was given back before the page was waited for.
        assertEquals(listOf("dump", "tap", "focusBack"), phone.calls)
        assertEquals(0, phone.focus)
        assertEquals(
            listOf(
                "resumed on display 7",
                "focus after move: display 0",
                "menu",
                "dump: 3 rows on our display; tap \"[2] SIM2 INFORMATION\" at 540,369",
                "focus after tap: display 7 -> 0 (1 try)",
                "page SNAPDRAGON_NR, slot 2",
                "focus after page: display 0",
            ),
            phone.notes,
        )
    }

    /** The row of [menu] that a press finds, as SIM 2's of [menuDump] lies. */
    private fun found(menu: List<String>, row: Regex, clicked: Boolean) = PressedRow(menu.first(row::containsMatchIn).trim(), 540, 369, clicked)

    @Test
    fun aRowClickedByItselfNeedsNoDumpAndLeavesTheFocus() {
        val phone = Phone(t0, resumeAt = t0 + 400, dumps = mutableListOf())
        phone.screen(ServiceModeScreens.MENU_STACK, t0 + 450)
        phone.onPress = { row, at -> found(ServiceModeScreens.MENU_STACK, row, clicked = true).also { phone.screen(ServiceModeScreens.E_LTE_CA, at + 100) } }
        val opened = ServiceModeOpener(phone, sim = 2, launchedAt = t0).run()
        assertEquals(ServiceModeKind.EXYNOS_LTE, opened.kind)
        assertTrue(opened.chosen)
        assertEquals(listOf("press"), phone.calls)
        assertEquals(0, phone.focus)
        assertEquals(
            listOf(
                "resumed on display 7", "focus after move: display 0", "menu", "clicked \"[2] STACK 2\"", "focus after click: display 0",
                "page EXYNOS_LTE, slot -", "focus after page: display 0",
            ),
            phone.notes,
        )
        // The whole open: the move, the menu's row, the click, the page's rows and the quiet after them.
        assertTrue("${phone.now - t0} ms", phone.now - t0 < 1_500)
    }

    @Test
    fun theMenuIsTakenOnceItHasOurRowAndNotBefore() {
        // Its rows come one by one, 100 ms apart.
        val phone = Phone(t0, resumeAt = t0, dumps = mutableListOf())
        ServiceModeScreens.log(ServiceModeScreens.MENU_STACK, t0 / 1_000, 0).forEachIndexed { row, line -> phone.lines += (t0 + row * 100) to line.replaceFirst(".000 ", ".${row}00 ") }
        phone.onPress = { row, at -> found(ServiceModeScreens.MENU_STACK, row, clicked = true).also { assertTrue("${at - t0} ms", at - t0 in 200..400); phone.screen(ServiceModeScreens.E_LTE_CA, at + 100) } }
        assertEquals(ServiceModeKind.EXYNOS_LTE, ServiceModeOpener(phone, sim = 2, launchedAt = t0).run().kind)
        assertEquals(listOf("press"), phone.calls)
    }

    @Test
    fun aRowThatTakesNoClickIsTappedWhereItIs() {
        val phone = Phone(t0, resumeAt = t0 + 400, dumps = mutableListOf())
        phone.screen(ServiceModeScreens.S26_MENU, t0 + 450)
        phone.onPress = { row, _ -> found(ServiceModeScreens.S26_MENU, row, clicked = false) }
        phone.onTap = { at -> phone.screen(ServiceModeScreens.S26_NR_SA, at + 600) }
        assertEquals(1, ServiceModeOpener(phone, sim = 2, launchedAt = t0).run().slot)
        assertEquals(listOf("press", "tap", "focusBack"), phone.calls)
        assertEquals(listOf(540 to 369), phone.taps)
        assertTrue("tap \"[2] SIM2 INFORMATION\" at 540,369" in phone.notes)
    }

    @Test
    fun aClickNothingFollowsIsMadeWithATap() {
        val phone = Phone(t0, resumeAt = t0 + 400, dumps = mutableListOf())
        phone.screen(ServiceModeScreens.S26_MENU, t0 + 450)
        phone.onPress = { row, _ -> found(ServiceModeScreens.S26_MENU, row, clicked = true) }
        phone.onTap = { at -> phone.screen(ServiceModeScreens.S26_NR_SA, at + 600) }
        assertEquals(1, ServiceModeOpener(phone, sim = 2, launchedAt = t0).run().slot)
        assertEquals(listOf("press", "tap", "focusBack"), phone.calls)
        assertTrue("the click brought nothing; tap at 540,369" in phone.notes)

        // Rows of the page that come before the click is given up are waited for.
        val slow = Phone(t0, resumeAt = t0 + 400, dumps = mutableListOf())
        slow.screen(ServiceModeScreens.S26_MENU, t0 + 450)
        slow.onPress = { row, at -> found(ServiceModeScreens.S26_MENU, row, clicked = true).also { slow.screen(ServiceModeScreens.S26_NR_SA, at + ServiceModeOpener.CLICK_WAIT_MS - 100) } }
        assertEquals(1, ServiceModeOpener(slow, sim = 2, launchedAt = t0).run().slot)
        assertEquals(listOf("press"), slow.calls)
    }

    @Test
    fun aMovedTaskThatDoesNotComeUpIsStartedOnceMore() {
        val phone = Phone(t0, resumeAt = Long.MAX_VALUE, dumps = mutableListOf())
        phone.againAfter = 300
        phone.screen(ServiceModeScreens.S26_NR_SA, t0 + ServiceModeOpener.RESUME_WAIT_MS + 1_100)
        assertEquals(1, ServiceModeOpener(phone, sim = 2, launchedAt = t0).run().slot)
        assertEquals(listOf("again"), phone.calls)

        // Not even then: said so, without trying on and on.
        val dead = Phone(t0, resumeAt = Long.MAX_VALUE, dumps = mutableListOf())
        assertEquals("ServiceMode did not resume on the virtual display", expectFailure("timeout") { ServiceModeOpener(dead, sim = 2, launchedAt = t0).run() }.message)
        assertEquals(listOf("again"), dead.calls)
    }

    @Test
    fun focusReachingOurDisplayAfterTheTaskResumedIsGivenBackBeforeTheAnswer() {
        // The task is resumed at once, but its window takes the top focus only later: the first check sees none.
        val phone = Phone(t0, resumeAt = t0 + 100, dumps = mutableListOf())
        phone.focusMovesAfterResume = 250
        phone.screen(ServiceModeScreens.S26_NR_SA, t0 + 1_100)
        ServiceModeOpener(phone, sim = 2, launchedAt = t0).run()
        assertEquals(listOf("focusBack"), phone.calls)
        assertEquals(0, phone.focus)
        assertTrue("focus after move: display 0" in phone.notes)
        assertEquals("focus after page: display 7 -> 0 (1 try)", phone.notes.last())
    }

    @Test
    fun focusThatWillNotComeBackIsTriedABoundedNumberOfTimesAndDoesNotFailTheOpen() {
        val phone = Phone(t0, resumeAt = t0 + 400, dumps = mutableListOf({ menuDump() }))
        phone.refusesFocus = true
        phone.screen(ServiceModeScreens.S26_MENU, t0 + 450)
        phone.onTap = { at -> phone.screen(ServiceModeScreens.S26_NR_SA, at + 600) }
        ServiceModeOpener(phone, sim = 2, launchedAt = t0).run()
        // After the tap and again before the answer.
        assertEquals(listOf("dump", "tap") + List(2 * FocusKeeper.TRIES) { "focusBack" }, phone.calls)
        assertTrue("focus after tap: display 7 -> 7 (3 tries)" in phone.notes)

        // No task in front known: nothing to give focus to, said so.
        val unknown = Phone(t0, resumeAt = t0 + 400, dumps = mutableListOf({ menuDump() }))
        unknown.frontTaskKnown = false
        unknown.screen(ServiceModeScreens.S26_MENU, t0 + 450)
        unknown.onTap = { at -> unknown.screen(ServiceModeScreens.S26_NR_SA, at + 600) }
        ServiceModeOpener(unknown, sim = 2, launchedAt = t0).run()
        assertTrue("focus after tap: display 7, no task in front known" in unknown.notes)
    }

    @Test
    fun aPageLoggedBeforeTheMoveDoesNotPass() {
        // The page refreshes on the phone's screen until the move; the move relaunches it at the menu.
        val phone = Phone(t0, resumeAt = t0 + 1_400, dumps = mutableListOf({ menuDump() }))
        phone.screen(ServiceModeScreens.S26_NR_SA, t0 + 100)
        phone.screen(ServiceModeScreens.S26_NR_SA, t0 + 1_100)
        phone.destroyed(t0 + 1_300)
        phone.screen(ServiceModeScreens.S26_MENU, t0 + 1_450)
        phone.onTap = { at -> phone.screen(ServiceModeScreens.S26_NR_SA, at + 600) }
        ServiceModeOpener(phone, sim = 2, launchedAt = t0).run()
        assertEquals(1, phone.taps.size)
    }

    @Test
    fun aPartialFrameDoesNotFailTheOpen() {
        val phone = Phone(t0, resumeAt = t0, dumps = mutableListOf())
        // The first poll sees two rows only; the rest of the page follows.
        val log = ServiceModeScreens.log(ServiceModeScreens.S26_NR_SA, (t0 + 200) / 1_000, 200)
        phone.lines += (t0 + 200) to log[0]
        phone.lines += (t0 + 200) to log[1]
        log.drop(2).forEach { phone.lines += (t0 + 520) to it.replaceFirst(".200 ", ".520 ") }
        val opened = ServiceModeOpener(phone, sim = 2, launchedAt = t0).run()
        assertEquals(ServiceModeKind.SNAPDRAGON_NR, opened.kind)
        assertTrue(phone.taps.isEmpty())
    }

    @Test
    fun otherSimsPageGoesBackToTheMenuOnce() {
        val phone = Phone(t0, resumeAt = t0 + 100, dumps = mutableListOf({ menuDump() }))
        val slot1 = ServiceModeScreens.S26_NR_SA.map { if (it.startsWith("Slot")) "Slot 1 with DDS" else it }
        phone.screen(slot1, t0 + 300)
        phone.onBack = { at -> phone.screen(ServiceModeScreens.S26_MENU, at + 200) }
        phone.onTap = { at -> phone.screen(ServiceModeScreens.S26_NR_SA, at + 600) }
        val opened = ServiceModeOpener(phone, sim = 2, launchedAt = t0).run()
        assertEquals(1, phone.backs)
        assertEquals(1, opened.slot)
        // Back and the tap each moved the focus to our display; each was followed by giving it back.
        assertEquals(listOf("back", "focusBack", "dump", "tap", "focusBack"), phone.calls)
        assertEquals(0, phone.focus)
        assertTrue("page of SIM 1: Back" in phone.notes)

        // A second wrong page is an error, not a loop.
        val stubborn = Phone(t0, resumeAt = t0 + 100, dumps = mutableListOf({ menuDump() }))
        stubborn.screen(slot1, t0 + 300)
        stubborn.onBack = { at -> stubborn.screen(ServiceModeScreens.S26_MENU, at + 200) }
        stubborn.onTap = { at -> stubborn.screen(slot1, at + 600) }
        expectFailure("other_sim") { ServiceModeOpener(stubborn, sim = 2, launchedAt = t0).run() }
        assertEquals(1, stubborn.backs)

        // Back closes the activity instead of showing the menu: still the other SIM's page, not an unread one.
        val closing = Phone(t0, resumeAt = t0 + 100, dumps = mutableListOf())
        closing.screen(slot1, t0 + 300)
        closing.onBack = { at -> closing.destroyed(at + 100) }
        val f = expectFailure("other_sim") { ServiceModeOpener(closing, sim = 2, launchedAt = t0).run() }
        assertEquals("*#0011# shows SIM 1; Back did not bring its menu", f.message)
        assertTrue(closing.taps.isEmpty())
    }

    @Test
    fun exynosPageWithoutSlotOpens() {
        val phone = Phone(t0, resumeAt = t0 + 100, dumps = mutableListOf())
        phone.screen(ServiceModeScreens.E_LTE_CA, t0 + 300)
        val opened = ServiceModeOpener(phone, sim = 1, launchedAt = t0).run()
        assertEquals(ServiceModeKind.EXYNOS_LTE, opened.kind)
        assertEquals(null, opened.slot)
        // Not known whose page it is: no row was chosen for it.
        assertEquals(false, opened.chosen)
    }

    @Test
    fun failuresNameTheirCause() {
        // No SIM row on our display: the detail lists the displays and what our display showed.
        val noRow = Phone(t0, resumeAt = t0 + 100, dumps = mutableListOf({ menuDump(withRows = false) }))
        noRow.screen(ServiceModeScreens.S26_MENU, t0 + 200)
        val f = expectFailure("no_sim_row") { ServiceModeOpener(noRow, sim = 2, launchedAt = t0).run() }
        assertTrue(f.detail.startsWith("displays 0,7, ours 7"))

        // The dump never gets an idle screen: retried once, then dump_failed (not "no SIM row").
        var dumpsTried = 0
        val idle: () -> String = {
            dumpsTried++
            throw ServiceModeFailure("dump_failed", "ERROR: could not get idle state.")
        }
        val busy = Phone(t0, resumeAt = t0 + 100, dumps = mutableListOf(idle, idle))
        busy.screen(ServiceModeScreens.S26_MENU, t0 + 200)
        val d = expectFailure("dump_failed") { ServiceModeOpener(busy, sim = 2, launchedAt = t0).run() }
        assertEquals("ERROR: could not get idle state.", d.message)
        assertEquals(2, dumpsTried)

        // A screen of a layout not read: polled until the deadline, then named.
        val odd = Phone(t0, resumeAt = t0 + 100, dumps = mutableListOf())
        odd.screen(ServiceModeScreens.OLD_GSM, t0 + 200)
        val u = expectFailure("unrecognised") { ServiceModeOpener(odd, sim = 1, launchedAt = t0).run() }
        assertTrue(u.message!!.startsWith("7 rows, first: GSM : HOME(CS+PS)"))

        // The tap leaves the menu as it was.
        val stuck = Phone(t0, resumeAt = t0 + 100, dumps = mutableListOf({ menuDump() }))
        stuck.screen(ServiceModeScreens.S26_MENU, t0 + 200)
        expectFailure("menu") { ServiceModeOpener(stuck, sim = 2, launchedAt = t0).run() }
        assertEquals(1, stuck.taps.size)

        // Nothing at all: said sooner than a page would be waited for.
        val mute = Phone(t0, resumeAt = t0 + 100, dumps = mutableListOf())
        assertEquals("ServiceMode logged nothing from the virtual display", expectFailure("timeout") { ServiceModeOpener(mute, sim = 1, launchedAt = t0).run() }.message)
        assertTrue("${mute.now - t0} ms", mute.now - t0 < ServiceModeOpener.WAIT_MS)
    }

    @Test
    fun menusOfTheCorpusWithoutTheSimsRowAreNotDumped() {
        // A sub-menu left open: no dump (it would find no SIM row), no tap.
        for (menu in listOf(ServiceModeScreens.HW_TEST_MENU, ServiceModeScreens.AS_CONFIG_MENU)) {
            assertEquals(ServiceModeKind.MENU, ServiceModeParser.kind(menu))
            val phone = Phone(t0, resumeAt = t0 + 100, dumps = mutableListOf())
            phone.screen(menu, t0 + 200)
            val f = expectFailure("menu") { ServiceModeOpener(phone, sim = 1, launchedAt = t0).run() }
            assertTrue(f.message!!.startsWith("*#0011# shows another menu: ${menu.first()}"))
            assertTrue(phone.taps.isEmpty())
        }
        // SIM 1 is not ready: its row has another text; said so without a dump.
        val notReady = Phone(t0, resumeAt = t0 + 100, dumps = mutableListOf())
        notReady.screen(ServiceModeScreens.MENU_SIM1_NOT_READY, t0 + 200)
        val n = expectFailure("no_sim_row") { ServiceModeOpener(notReady, sim = 1, launchedAt = t0).run() }
        assertEquals("SIM 1 is not ready in *#0011#", n.message)
        // SIM 2 of the same menu is chosen as usual.
        val second = Phone(t0, resumeAt = t0 + 100, dumps = mutableListOf({ menuDump() }))
        second.screen(ServiceModeScreens.MENU_SIM1_NOT_READY, t0 + 200)
        second.onTap = { at -> second.screen(ServiceModeScreens.S26_NR_SA, at + 600) }
        assertEquals(1, ServiceModeOpener(second, sim = 2, launchedAt = t0).run().slot)
        assertEquals(listOf(540 to 369), second.taps)
    }

    private companion object {
        const val MENU_ROWS = """<node index="0" text="BASIC INFORMATION" resource-id="" class="android.widget.TextView" package="com.sec.android.RilServiceModeApp" content-desc="" checkable="false" checked="false" clickable="true" enabled="true" focusable="true" focused="false" scrollable="false" long-clickable="false" password="false" selected="false" bounds="[0,172][1080,251]" /><node index="1" text=" [1] SIM1 INFORMATION" resource-id="" class="android.widget.TextView" package="com.sec.android.RilServiceModeApp" content-desc="" checkable="false" checked="false" clickable="true" enabled="true" focusable="true" focused="false" scrollable="false" long-clickable="false" password="false" selected="false" bounds="[0,251][1080,330]" /><node index="2" text=" [2] SIM2 INFORMATION" resource-id="" class="android.widget.TextView" package="com.sec.android.RilServiceModeApp" content-desc="" checkable="false" checked="false" clickable="true" enabled="true" focusable="true" focused="false" scrollable="false" long-clickable="false" password="false" selected="false" bounds="[0,330][1080,409]" />"""
    }
}
