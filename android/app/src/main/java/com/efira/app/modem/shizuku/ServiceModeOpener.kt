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

    /** The display holding the top input focus; null when it could not be read. */
    fun focusedDisplay(): Int?

    /** Gives input focus to the task that was in front on the phone's display; false when that task is unknown. */
    fun focusBack(): Boolean

    /** One step of the open, for the trace. */
    fun note(step: String)

    /** `uiautomator dump --windows` as XML; throws [ServiceModeFailure] `dump_failed` when it wrote none. */
    fun dump(): String

    fun tap(x: Int, y: Int)

    fun back()
}

/**
 * After the service mode task was moved onto the virtual display at [launchedAt]: waits for a page from it and, when the
 * move brought up the SIM menu, taps SIM [sim]'s row where the menu's own layout puts it. Opened only once a page
 * logged from the display is seen; every other outcome is a [ServiceModeFailure].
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
    data class Opened(val kind: ServiceModeKind, val slot: Int?)

    fun run(): Opened {
        var deadline = device.now() + WAIT_MS
        var resumedAt: Long? = null
        var since = Long.MIN_VALUE
        var taps = 0
        var backs = 0
        // The other SIM's slot whose page Back was sent from, until a menu answers it.
        var backedFrom: Int? = null
        var last: ServiceModeScreen? = null
        while (true) {
            val now = device.now()
            if (resumedAt == null && device.resumed()) {
                resumedAt = now
                device.note("resumed on display ${device.displayId}")
                keepFocus("move")
            }
            val screen = ServiceModeLog.parse(device.log(launchedAt), now).screen?.takeIf { it.atMs >= since }
            if (screen != null) {
                last = screen
                val kind = ServiceModeParser.kind(screen.lines)
                if (kind == ServiceModeKind.MENU) backedFrom = null
                if (kind == ServiceModeKind.MENU && resumedAt != null && taps <= backs) {
                    device.note("menu")
                    chooseSim(screen)
                    taps++
                    since = device.now()
                    settleAndKeepFocus("tap")
                    deadline = since + WAIT_MS
                    continue
                }
                if (kind.page && resumedAt != null && screen.atMs >= resumedAt) {
                    val slot = ServiceModeParser.read(screen).report?.simSlot ?: slotOf(screen)
                    if (slot == null || slot == sim - 1) {
                        device.note("page ${kind.name}, slot ${slot?.let { it + 1 } ?: "-"}")
                        keepFocus("page")
                        return Opened(kind, slot)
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
            if (device.now() >= deadline) throw expired(last, resumedAt != null, taps, backedFrom)
            device.sleep(POLL_MS)
        }
    }

    private fun chooseSim(menu: ServiceModeScreen) {
        // Decided from the logged rows, without a dump: a menu that lists no SIM is another one (a sub-menu left open),
        // and a SIM that is not ready has a row of another text in its place.
        val lines = menu.lines.map { it.trim() }
        if (lines.none { SIM_MENU_ROW.containsMatchIn(it) }) {
            throw ServiceModeFailure("menu", "*#0011# shows another menu: ${lines.firstOrNull().orEmpty().take(40)}", rows(menu))
        }
        if (lines.any { it.startsWith("[$sim]") && NOT_READY.containsMatchIn(it) }) {
            throw ServiceModeFailure("no_sim_row", "SIM $sim is not ready in *#0011#", rows(menu))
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
        val row = ServiceModeParser.simRow(sim)
        val target = nodes.firstOrNull { row.containsMatchIn(it.text) }
            ?: throw ServiceModeFailure(
                "no_sim_row",
                "SIM $sim row not found",
                "displays ${displays.joinToString(",")}, ours ${device.displayId}: " +
                    nodes.joinToString(" / ") { "${it.text.take(40)} @${it.x},${it.y}" }.ifEmpty { "no text" },
            )
        device.note("dump: ${nodes.size} rows on our display; tap \"${target.text.trim().take(24)}\" at ${target.x},${target.y}")
        device.tap(target.x, target.y)
    }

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

        /** A screen completes [ServiceModeLog.QUIET_MS] after its last row; polling at half that decides soon after. */
        const val POLL_MS = ServiceModeLog.QUIET_MS / 2
        const val DUMP_RETRY_MS = 1_000L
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
