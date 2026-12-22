package com.efira.app.modem.shizuku

/** A failed open: [code] for the app, [message] for people, [detail] what the helper saw (for the debug archive). */
internal class ServiceModeFailure(val code: String, message: String, val detail: String = "") : Exception(message)

/** What [ServiceModeOpener] needs of the phone; the helper's shell implements it, tests script it. */
internal interface ServiceModeDevice {
    val displayId: Int

    /** Wall clock, ms: the clock of logcat's `-v epoch`. */
    fun now(): Long

    fun sleep(ms: Long)

    /** `ModemServiceMode` lines logged since [sinceMs]. */
    fun log(sinceMs: Long): String

    /** The service mode task is resumed on the virtual display. */
    fun resumed(): Boolean

    /** The moved task has not come up for [ServiceModeOpener.RESUME_WAIT_MS]: starts it there another way, if there is one. */
    fun startAgain() {}

    /** The display holding the top input focus; null when it could not be read. */
    fun focusedDisplay(): Int?

    /** Gives input focus to the task that was in front on the phone's display; false when that task is unknown. */
    fun focusBack(): Boolean

    /** One step of the open, for the trace. */
    fun note(step: String)

    /**
     * Finds the row of our display whose text [row] matches and clicks it by itself where it takes that: no input event,
     * so the focus stays. Null where the rows can't be read this way ([dump] then).
     */
    fun press(row: Regex): PressedRow? = null

    /** `uiautomator dump --windows` as XML; throws [ServiceModeFailure] `dump_failed` when it wrote none. */
    fun dump(): String

    fun tap(x: Int, y: Int)

    fun back()
}

/**
 * After the service mode task was moved onto the virtual display at [launchedAt]: waits for a page from it and, when the
 * move brought up the SIM menu, clicks SIM [sim]'s row; where the row takes no click, or nothing follows one, it is
 * tapped. Opened only once a page logged from the display is seen; every other outcome is a [ServiceModeFailure].
 *
 * Only complete screens logged after the last `onDestroy` count. A page decides only from a screen that started
 * after the task was seen resumed on the display (one logged before the move would otherwise pass); pages refresh
 * every second, so this costs at most a second. A menu decides at once: it never refreshes.
 *
 * The top input focus is given back to the phone's display after the move, after each tap and Back, and before the
 * answer: it can reach the virtual display after the task is already resumed there (once its window is laid out), and
 * an `input -d` tap or key moves it there and leaves it.
 */
internal class ServiceModeOpener(
    private val device: ServiceModeDevice,
    private val sim: Int,
    private val launchedAt: Long,
) {
    /** [slot]: as the page names it (Exynos pages don't); [chosen]: opened by the SIM's own row. */
    data class Opened(val kind: ServiceModeKind, val slot: Int?, val chosen: Boolean)

    fun run(): Opened {
        var deadline = device.now() + WAIT_MS
        var resumedAt: Long? = null
        var startedAgain = false
        var since = Long.MIN_VALUE
        var taps = 0
        var backs = 0
        // The other SIM's slot whose page Back was sent from, until a menu answers it.
        var backedFrom: Int? = null
        var last: ServiceModeScreen? = null
        // The row clicked, and when, until the menu logs one after it.
        var clicked: Pair<PressedRow, Long>? = null
        while (true) {
            val now = device.now()
            if (resumedAt == null && device.resumed()) {
                resumedAt = now
                device.note("resumed on display ${device.displayId}")
                keepFocus("move")
            }
            if (resumedAt == null && !startedAgain && now - launchedAt >= RESUME_WAIT_MS) {
                startedAgain = true
                device.startAgain()
            }
            val log = ServiceModeLog.parse(device.log(launchedAt), now)
            if (clicked?.let { log.rowAtMs > it.second } == true) clicked = null
            // The SIM menu is taken as soon as it has our SIM's row; anything else once it is complete.
            val screen = log.partial?.takeIf { it.atMs >= since && it.lines.any(::ofOurSim) } ?: log.screen?.takeIf { it.atMs >= since }
            if (screen != null) {
                last = screen
                val kind = ServiceModeParser.kind(screen.lines)
                if (kind == ServiceModeKind.MENU) backedFrom = null
                if (kind == ServiceModeKind.MENU && resumedAt != null && taps <= backs) {
                    device.note("menu")
                    val row = chooseSim(screen)
                    taps++
                    // Not this menu again.
                    since = maxOf(device.now(), screen.atMs + 1)
                    if (row != null) clicked = row to since
                    settleAndKeepFocus(if (row != null) "click" else "tap")
                    deadline = since + WAIT_MS
                    continue
                }
                if (kind.page && resumedAt != null && screen.atMs >= resumedAt) {
                    val slot = ServiceModeParser.read(screen).report?.simSlot ?: slotOf(screen)
                    if (slot == null || slot == sim - 1) {
                        device.note("page ${kind.name}, slot ${slot?.let { it + 1 } ?: "-"}")
                        keepFocus("page")
                        return Opened(kind, slot, chosen = taps > 0)
                    }
                    if (backs > 0) {
                        throw ServiceModeFailure("other_sim", "*#0011# shows SIM ${slot + 1}", rows(screen))
                    }
                    // Back leads from a SIM's page to the SIM menu.
                    device.note("page of SIM ${slot + 1}: Back")
                    device.back()
                    since = device.now()
                    settleAndKeepFocus("Back")
                    backs++
                    backedFrom = slot
                    deadline = since + WAIT_MS
                    continue
                }
            }
            val waiting = clicked
            if (waiting != null && device.now() - waiting.second >= CLICK_WAIT_MS) {
                clicked = null
                val (row) = waiting
                device.note("the click brought nothing; tap at ${row.x},${row.y}")
                device.tap(row.x, row.y)
                since = device.now()
                settleAndKeepFocus("tap")
                deadline = since + WAIT_MS
                continue
            }
            val silent = last == null && resumedAt != null && device.now() - resumedAt >= SILENT_MS
            if (silent || device.now() >= deadline) throw expired(last, resumedAt != null, taps, backedFrom)
            device.sleep(POLL_MS)
        }
    }

    /** The SIM's row, clicked by itself; null when it was tapped. */
    private fun chooseSim(menu: ServiceModeScreen): PressedRow? {
        // Decided from the logged rows, without a dump: a menu that lists no SIM is another one (a sub-menu left open),
        // and a SIM that is not ready has a row of another text in its place.
        val lines = menu.lines.map { it.trim() }
        if (lines.none { SIM_MENU_ROW.containsMatchIn(it) }) {
            throw ServiceModeFailure("menu", "*#0011# shows another menu: ${lines.firstOrNull().orEmpty().take(40)}", rows(menu))
        }
        if (lines.any { ofOurSim(it) && NOT_READY.containsMatchIn(it) }) {
            throw ServiceModeFailure("no_sim_row", "SIM $sim is not ready in *#0011#", rows(menu))
        }
        val row = ServiceModeParser.simRow(sim)
        device.press(row)?.let { found ->
            val name = "\"${found.text.take(24)}\""
            if (found.clicked) {
                device.note("clicked $name")
                return found
            }
            device.note("tap $name at ${found.x},${found.y}")
            device.tap(found.x, found.y)
            return null
        }
        val xml = try {
            device.dump()
        } catch (first: ServiceModeFailure) {
            device.sleep(DUMP_RETRY_MS)
            try {
                device.dump()
            } catch (second: ServiceModeFailure) {
                throw ServiceModeFailure("dump_failed", second.message ?: "dump failed", rows(menu))
            }
        }
        val (displays, nodes) = ServiceModeHelper.dumpNodes(xml, device.displayId)
        val target = nodes.firstOrNull { row.containsMatchIn(it.text) }
            ?: throw ServiceModeFailure(
                "no_sim_row",
                "SIM $sim row not found",
                "displays ${displays.joinToString(",")}, ours ${device.displayId}: " +
                    nodes.joinToString(" / ") { "${it.text.take(40)} @${it.x},${it.y}" }.ifEmpty { "no text" },
            )
        device.note("dump: ${nodes.size} rows on our display; tap \"${target.text.trim().take(24)}\" at ${target.x},${target.y}")
        device.tap(target.x, target.y)
        return null
    }

    /** The SIM menu's row of our SIM, ready or not. */
    private fun ofOurSim(line: String): Boolean = ServiceModeParser.simRow(sim).containsMatchIn(line) || line.trim().startsWith("[$sim]") && NOT_READY.containsMatchIn(line)

    /** A tap or key sent with `input -d` moves the top focus to that display a moment later (Android 17). */
    private fun settleAndKeepFocus(step: String) {
        device.sleep(FOCUS_SETTLE_MS)
        keepFocus(step)
    }

    private fun keepFocus(step: String) {
        device.note("focus after $step: " + FocusKeeper.keep(device.displayId, device::focusedDisplay, device::focusBack, device::sleep))
    }

    private fun expired(last: ServiceModeScreen?, resumed: Boolean, taps: Int, backedFrom: Int?): ServiceModeFailure {
        if (backedFrom != null) {
            return ServiceModeFailure(
                "other_sim",
                "*#0011# shows SIM ${backedFrom + 1}; Back did not bring its menu",
                last?.let(::rows).orEmpty(),
            )
        }
        if (!resumed) return ServiceModeFailure("timeout", "ServiceMode did not resume on the virtual display", last?.let(::rows).orEmpty())
        if (last == null) return ServiceModeFailure("timeout", "ServiceMode logged nothing from the virtual display")
        val kind = ServiceModeParser.kind(last.lines)
        if (kind == ServiceModeKind.MENU) {
            return ServiceModeFailure("menu", if (taps > 0) "SIM $sim's page did not open" else "*#0011# stayed on its menu", rows(last))
        }
        return ServiceModeFailure("unrecognised", "${last.lines.size} rows, first: ${last.lines.firstOrNull().orEmpty().take(40)}", rows(last))
    }

    private fun slotOf(screen: ServiceModeScreen): Int? =
        screen.lines.firstNotNullOfOrNull { SLOT.find(it.trim()) }?.groupValues?.get(1)?.toIntOrNull()?.minus(1)

    private fun rows(screen: ServiceModeScreen): String = screen.lines.take(8).joinToString(" / ") { it.take(40) }

    companion object {
        /**
         * For each step (the move, a tap, Back): the activity's start on a new display plus several of a page's
         * one-second refreshes.
         */
        const val WAIT_MS = 8_000L

        /** Resumed this long without a row: a page logs one every second, a menu as it is made. */
        const val SILENT_MS = 4_000L

        /** A moved activity is resumed within half a second (Android 12, 17). */
        const val RESUME_WAIT_MS = 2_000L

        /** A screen completes [ServiceModeLog.QUIET_MS] after its last row; polling at half that decides soon after. */
        const val POLL_MS = ServiceModeLog.QUIET_MS / 2
        const val DUMP_RETRY_MS = 1_000L

        /** A page logs its first screen some 0.1 s after its row is chosen (Android 17); no row this long after a click: none came. */
        const val CLICK_WAIT_MS = 1_500L
        const val FOCUS_SETTLE_MS = 100L
        private val SLOT = Regex("""^Slot\s+([1-9])\b""", RegexOption.IGNORE_CASE)

        /** A row of the SIM menu: `[2] SIM2 INFORMATION`, `[1] SIM state is not Ready`, or a stack menu's. */
        private val SIM_MENU_ROW = Regex("""^\[\d]\s*SIM(?:\d\s+INFORMATION|\s+state\b)|\bSTACK\b""", RegexOption.IGNORE_CASE)
        private val NOT_READY = Regex("""\bSIM state is not Ready\b""", RegexOption.IGNORE_CASE)
    }
}

/**
 * Gives the top input focus back to the phone's display while [ours] holds it: a few tries, each read back after
 * [RETRY_MS]. Returns what happened for the trace, e.g. "display 7 -> 0 (1 try)".
 */
internal object FocusKeeper {
    const val TRIES = 3
    const val RETRY_MS = 100L

    fun keep(ours: Int, focused: () -> Int?, focusBack: () -> Boolean, sleep: (Long) -> Unit): String {
        val before = focused()
        if (before != ours) return "display ${before ?: "?"}"
        var now: Int? = before
        var tries = 0
        while (now == ours && tries < TRIES) {
            if (!focusBack()) return "display $ours, no task in front known"
            tries++
            sleep(RETRY_MS)
            now = focused()
        }
        return "display $ours -> ${now ?: "?"} ($tries ${if (tries == 1) "try" else "tries"})"
    }
}
