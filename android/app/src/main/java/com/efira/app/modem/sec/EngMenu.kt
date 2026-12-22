package com.efira.app.modem.sec

import android.content.Context
import com.efira.app.modem.qc.RootHelper
import org.json.JSONObject
import java.io.IOException

/**
 * One line of the modem's engineering menu: the number that selects it and its text ("4)LTE_3[*]"; over the diagnostic
 * port the key is in brackets: "[4]LTE_3 [*]").
 */
class EngLine(val number: Int, val text: String) {
    /** The text without its key ("4)", "[4]") and its mark ("[*]", "[ ]"): "LTE_3". */
    val label: String
        get() = text.replace(KEY, "").replace(MARK, "").trim()

    /** Whether the line shows a key ("4)", "[4]"); over the diagnostic port only such a line can be picked. */
    val keyed: Boolean
        get() = KEY.containsMatchIn(text)

    /** True for "[*]", false for "[ ]" or a selectable line without a mark, null for a line that is not an item. */
    val checked: Boolean?
        get() = when {
            text.contains("[*]") -> true
            text.contains("[ ]") -> false
            KEY.containsMatchIn(text) -> false
            else -> null
        }

    override fun toString(): String = "$number:$text"

    private companion object {
        val KEY = Regex("^\\s*(\\w{1,2}\\)|\\[[\\w=]])")
        val MARK = Regex("\\[[* ]]")
    }
}

/**
 * A menu screen as the modem drew it. [stale]: the modem drew nothing new for the request; [why]: the helper's reason
 * when it got no screen at all.
 */
class EngScreen(val lines: List<EngLine>, val level: Int, val stale: Boolean, val why: String? = null) {
    val title: String get() = lines.firstOrNull { !it.text.startsWith("Notice!") }?.text.orEmpty()

    /** The item labelled exactly [label] (ignoring case), or null. */
    fun item(label: String): EngLine? = lines.firstOrNull { it.label.equals(label, ignoreCase = true) && it.checked != null }

    fun has(text: String): Boolean = lines.any { it.text.contains(text, ignoreCase = true) }

    override fun toString(): String = lines.joinToString(" | ")
}

/**
 * Thrown when the phone has no modem engineering menu, as on Samsung's Galaxy firmware (neither the AIDL nor the HIDL
 * service exists; seen on an Exynos 2200 with One UI 8). [detail]: the helper's message, for the journal.
 */
class NoMenu(val detail: String) : IOException(NO_MENU)

const val NO_MENU = "Not on this phone yet: the app sets these through the modem's engineering menu, and this firmware has none (Pixel phones do)."

/** The helper's error text for a missing HAL (modemd/eng, EngMenu.java). */
private const val NO_HAL = "no engineering HAL"

/**
 * Returns [this] answer, or throws [NoMenu] when it says the phone has no engineering HAL. Applies to every request:
 * reading the locks starts with the frequency lock request, which bypasses the menu screens.
 */
internal fun JSONObject.orNoMenu(): JSONObject {
    if (!optBoolean("ok") && NO_HAL in optString("error")) throw NoMenu(optString("error"))
    return this
}

/** The helper's answer to "lock" ([EngMenu.lock]): the record, or null for RadioError.REQUEST_NOT_SUPPORTED (6). */
internal fun JSONObject.lockRecord(): IntArray? {
    if (!optBoolean("ok")) {
        val error = optString("error", "the modem did not say what it is locked to")
        if (error == "the modem refused (6)") return null
        throw IOException(error)
    }
    val numbers = optJSONArray("lock") ?: throw IOException("the modem did not say what it is locked to")
    return IntArray(numbers.length()) { numbers.optInt(it) }
}

/**
 * Whether [said], the outcome of reading or changing the locks, means the phone has no engineering menu: [NO_MENU] or
 * the helper's raw error.
 */
fun saysNoMenu(said: String?): Boolean = said != null && (said == NO_MENU || NO_HAL in said)

/**
 * A Shannon modem's engineering menu (*#*#4412#*#*), driven through the root helper
 * modemd/eng, which talks to the vendor RIL's HAL (HIDL up to the Pixel 9, AIDL on the Pixel 10; apps may not). Each
 * step waits for the next screen the modem draws. One caller at a time; calls block, so keep them off the main thread.
 *
 * With [overPort] the menu's screens go over the modem's diagnostic port instead (modemd/efira-sdmd.c, the helper that
 * reads the modem), for phones without that HAL. There a line is chosen only by the key it shows and no number can be
 * typed ([canType]), and the RIL's lock record is not read ([lock]). Requests outside the menu stay with modemd/eng.
 */
class EngMenu(context: Context, private val overPort: () -> Boolean = { false }) {
    private val helper = RootHelper(
        context, asset = "modem/efira-engd.dex", process = "efira-engd", socketName = "efira_eng",
        version = HELPER_VERSION, javaMain = "com.efira.modemd.EngMenu",
    )

    /** The reading helper's own connection for the menu; the helper and its version are [ShannonSource]'s. */
    private val port = RootHelper(context, asset = "modem/efira-sdmd", process = "efira-sdmd", socketName = "efira_sdm", version = ShannonSource.HELPER_VERSION)

    /** Whether the menu opened last went over the diagnostic port; chosen at each opening, kept until the next. */
    @Volatile
    private var onPort = false

    /** False while the menu goes over the diagnostic port, which takes no typed numbers (channel, PCI). */
    val canType: Boolean get() = !overPort()

    /**
     * Steps sent to the menu so far: the page a step drew stays on the screen, its lines good to select, while this
     * stands still.
     */
    @Volatile
    var steps = 0
        private set

    /**
     * Requests sent so far that may change what the modem holds, in the menu or past it: while this stands still, what
     * the pages showed holds.
     */
    @Volatile
    var changes = 0
        private set

    /** Opens the menu's "Network Setting" and selects the SIM ([slot] from 0). */
    fun open(slot: Int): EngScreen {
        val request = opening(NETWORK_SETTING).page()
        var screen = try {
            ask(request)
        } catch (failure: IOException) {
            // The helper exits after an idle minute while the connection stays open: retry from the start.
            if (failure is com.efira.app.modem.qc.RootFailure) throw failure
            menuHelper.ensure()
            ask(request)
        }
        // The first screen may be a stale one (the menu was just closed) or a late page from the step before instead
        // of the SIM choice: ask again.
        var again = 0
        while (true) {
            screen = settled(screen) { it.has("Select SIM") }
            if (screen.has("Select SIM")) {
                val sim = screen.lines.firstOrNull { it.label.equals("SIM ${slot + 1}", ignoreCase = true) }
                    ?: throw IOException("the menu has no SIM ${slot + 1}")
                screen = settled(select(sim, page = true)) { it.has("Network Setting") }
            }
            if (screen.has("Network Setting")) return screen
            if (again++ == 2) throw IOException(screen.why ?: "the menu opened on «${screen.title}»")
            Thread.sleep(150)
            screen = ask(request)
        }
    }

    /** Whether the menu answers at all (not while the modem restarts): first screen within [waitMs], then closed. */
    fun answers(waitMs: Long = 800): Boolean {
        val screen = ask(opening(NETWORK_SETTING).put("wait", waitMs))
        close()
        return !screen.stale && screen.has("Select SIM")
    }

    /**
     * Opens a part of the menu by the vendor's numbering (0 "Menu", 1 "Network Setting", 2 "Monitoring") on its first
     * screen (the SIM choice), for manual browsing. Over the diagnostic port "Monitoring" is not there.
     */
    fun openPart(part: Int): EngScreen {
        val request = opening(part)
        return try {
            ask(request)
        } catch (failure: IOException) {
            if (failure is com.efira.app.modem.qc.RootFailure) throw failure
            menuHelper.ensure()
            ask(request)
        }
    }

    /** The parts [openPart] can open now. */
    fun parts(): List<Int> = if (overPort()) listOf(0, NETWORK_SETTING) else listOf(0, NETWORK_SETTING, 2)

    /** The screen the modem drew last; changing screens such as "Monitoring" are redrawn by the modem itself. */
    fun current(): EngScreen = ask(command("screen"))

    /**
     * [screen], or the one drawn after it when it is not the page asked for ([wanted]). A page the modem still owed an
     * earlier step (it draws one up to 2 s after a "Done") comes as the answer to the next, and every answer after it is
     * then one behind: lines picked off such a page would be another page's.
     */
    fun settled(screen: EngScreen, wanted: (EngScreen) -> Boolean): EngScreen {
        var shown = screen
        repeat(REDRAWS) {
            if (wanted(shown)) return shown
            Thread.sleep(REDRAW_MS)
            shown = current()
        }
        return shown
    }

    fun select(number: Int): EngScreen {
        changes++
        return ask(command("select").put("line", number))
    }

    /**
     * Selects [line], for steps whose page comes a few hundred ms after a notice ("Done"). Returns the screen
     * containing [until], waited for up to [UNTIL_MS] after the first screen (sometimes it never comes; then the last
     * one). [quiet]: how long the modem must draw nothing more (the NR mode draws its page twice). [waitMs]: at most
     * that long for the whole answer, for a step the modem may not answer at all. [page]: the line only opens a page.
     */
    fun select(line: EngLine, until: String? = null, quiet: Long? = null, waitMs: Long? = null, page: Boolean = false): EngScreen {
        if (!page) changes++
        return ask(command("select").put("line", line.number).apply {
            if (page) page()
            if (until != null) put("until", until).put("until_ms", minOf(UNTIL_MS, waitMs ?: UNTIL_MS))
            if (quiet != null) put("quiet", quiet)
            if (waitMs != null) put("wait", waitMs)
        })
    }

    /** Marks a step that only opens a page ([PAGE_QUIET_MS]); over the diagnostic port the helper's wait stays. */
    private fun JSONObject.page(): JSONObject = if (onPort) this else put("quiet", PAGE_QUIET_MS)

    /**
     * The frequency lock of a SIM ([slot] from 0) as the vendor RIL reports it (the menu does not show it): mode (1
     * locked), technology (3 LTE), LTE PCI and EARFCN, GSM ARFCN, WCDMA PSC and UARFCN. NR SA locks are not included.
     * Null when the RIL has no such request (an Exynos 5123 answers REQUEST_NOT_SUPPORTED).
     */
    fun lock(slot: Int, waitMs: Long? = null): IntArray? {
        // Over the diagnostic port the phone is taken to have no such HAL: the record is unknown, as on an Exynos 5123.
        if (overPort()) return null
        return reach(JSONObject().put("cmd", "lock").put("phone", slot).apply { if (waitMs != null) put("wait", waitMs) }).lockRecord()
    }

    /**
     * Releases the lock [lock] reads (LTE, GSM, WCDMA). The menu's "Freq Lock Reset" does not: it keeps the mode,
     * channel and PCI, and the modem returns to them after a reboot.
     */
    fun unlock(slot: Int) {
        val reply = reach(JSONObject().put("cmd", "unlock").put("phone", slot))
        if (!reply.optBoolean("ok")) throw IOException(reply.optString("error", "the modem did not let go of the lock"))
        if (reply.optInt("result", -1) != 0) throw IOException("the modem did not let go of the lock")
    }

    /**
     * The network a subscription is held to by Android's manual network selection (the menu has none; telephony lets
     * the root helper ask): whether one is chosen, and its code ("26201"; empty when automatic or not reported).
     */
    fun network(subscription: Int): Pair<Boolean, String> {
        val reply = reach(JSONObject().put("cmd", "plmn").put("sub", subscription))
        if (!reply.optBoolean("ok")) throw IOException(reply.optString("error", "telephony did not say which network is chosen"))
        return (reply.optInt("mode") == MANUAL) to reply.optString("plmn")
    }

    /**
     * Holds the subscription to network [code] (MCC and MNC together), or with null returns to automatic selection.
     * False when the phone did not register in [code] (rejected or not found); Android keeps the choice even then. True
     * as well while it is still at it: the registration takes seconds, the choice shows in [network] sooner.
     */
    fun chooseNetwork(subscription: Int, code: String?): Boolean {
        val request = if (code != null) JSONObject().put("cmd", "plmn_set").put("sub", subscription).put("plmn", code).put("wait", NETWORK_ANSWER_MS) else JSONObject().put("cmd", "plmn_auto").put("sub", subscription).put("wait", NETWORK_ANSWER_MS)
        val reply = reach(request)
        if (!reply.optBoolean("ok")) throw IOException(reply.optString("error", "telephony refused the network selection"))
        // Still searching (an absent network is searched for a while); the choice is set anyway.
        if (reply.optBoolean("pending") || reply.optBoolean("result")) return true
        if (code == null) throw IOException("the modem did not go back to its own choice")
        return false
    }

    /** Has Android store the subscription's usage setting and pass it to the modem (AndroidUsage reads it). */
    fun chooseUsage(subscription: Int, usage: com.efira.app.modem.UsageSetting) {
        val reply = reach(JSONObject().put("cmd", "usage_set").put("sub", subscription).put("usage", com.efira.app.modem.AndroidUsage.number(usage)))
        if (!reply.optBoolean("ok")) throw IOException(reply.optString("error", "telephony refused the usage setting"))
        if (!reply.optBoolean("result")) throw IOException("Android did not keep the usage setting")
    }

    /**
     * Restarts the modem alone (telephony's rebootModem; the phone stays up, a few seconds without service), which is
     * when the modem applies or drops a lock. False when telephony refuses.
     */
    fun restartModem(slot: Int): Boolean {
        val reply = reach(JSONObject().put("cmd", "restart").put("phone", slot))
        return reply.optBoolean("ok") && (reply.optBoolean("pending") || reply.optBoolean("result"))
    }

    /**
     * Turns one SIM's radio ([subscription]) off as in airplane mode, or back on; the other SIM stays up. Unless the
     * app turns it back on, it comes on by itself after 20 seconds.
     */
    fun radio(on: Boolean, subscription: Int) {
        val reply = reach(JSONObject().put("cmd", "radio").put("on", on).put("sub", subscription))
        if (!reply.optBoolean("ok")) throw IOException(reply.optString("error", "telephony refused to switch the radio"))
    }

    /** A request outside the menu; retried from the start if the helper exited after an idle minute. */
    private fun reach(request: JSONObject): JSONObject {
        if (request.optString("cmd") !in READS) changes++
        helper.ensure()
        val reply = try {
            helper.request(request)
        } catch (failure: IOException) {
            if (failure is com.efira.app.modem.qc.RootFailure) throw failure
            helper.ensure()
            helper.request(request)
        }
        // Outside the try so a phone without the menu is not asked twice.
        return reply.orNoMenu()
    }

    /**
     * Selects the item [label] of [screen]; fails when there is none, journaling the screen (menus differ between
     * firmwares). [until], [quiet], [waitMs], [page]: as for [select].
     */
    fun pick(screen: EngScreen, label: String, until: String? = null, quiet: Long? = null, waitMs: Long? = null, page: Boolean = false): EngScreen {
        val line = settled(screen) { it.item(label) != null }.item(label) ?: run {
            com.efira.app.modem.ModemJournal.add("Engineering menu: no «$label» on $screen")
            throw IOException("no «$label» in «${screen.title}»")
        }
        return select(line, until, quiet, waitMs, page)
    }

    fun back(): EngScreen = ask(command("back").page())

    fun type(text: String): EngScreen {
        changes++
        return ask(command("text").put("text", text))
    }

    fun close() {
        steps++
        runCatching { menuHelper.request(command("close")) }
    }

    /** Stops the menu's own helper; the reading helper's connection is only closed (the reading owns that helper). */
    fun shutdown() {
        port.close()
        Thread { runCatching { helper.stop() } }.start()
    }

    /** The helper the open menu goes through. */
    private val menuHelper: RootHelper get() = if (onPort) port else helper

    /** A menu request by modemd/eng's name; the reading helper's are "menu_" and that name. */
    private fun command(name: String): JSONObject = JSONObject().put("cmd", if (onPort) "menu_$name" else name)

    /** Chooses the way for a new opening of [part] and makes sure its helper runs. */
    private fun opening(part: Int): JSONObject {
        val viaPort = overPort()
        if (viaPort != onPort) {
            // The other way's menu may still be open: the modem keeps one menu.
            close()
            if (viaPort) com.efira.app.modem.ModemJournal.add("Engineering menu: over the modem's diagnostic port")
        }
        onPort = viaPort
        menuHelper.ensure()
        return command("open").put("part", part)
    }

    private fun ask(request: JSONObject): EngScreen {
        // Galaxy firmware (Samsung's RIL, not the Pixel one) has no menu: reported as NoMenu, the HAL's name kept for
        // the journal.
        if (!request.optString("cmd").endsWith("screen")) steps++
        val reply = if (onPort) port.request(request) else helper.request(request).orNoMenu()
        if (!reply.optBoolean("ok")) throw IOException(reply.optString("error", "the menu refused"))
        val raw = reply.optJSONArray("lines")
        val lines = ArrayList<EngLine>()
        if (raw != null) for (index in 0 until raw.length()) {
            val pair = raw.optJSONArray(index) ?: continue
            lines += EngLine(pair.optInt(0), pair.optString(1))
        }
        return EngScreen(lines, reply.optInt("level", -1), reply.optBoolean("stale"), reply.optString("why").ifEmpty { null })
    }

    companion object {
        /**
         * How long the modem must draw nothing more after a step that only opens a page: it draws one whole, once, 5–30 ms
         * after the step, and the caller knows it by its title. Settings are given the helper's default.
         */
        const val PAGE_QUIET_MS = 8L

        /** [reach]'s requests that change nothing. */
        private val READS = setOf("lock", "plmn")

        /** How long [chooseNetwork] waits for a registration. */
        private const val NETWORK_ANSWER_MS = 400L

        /** modemd/eng's VERSION. */
        private const val HELPER_VERSION = "9"

        /** How long to wait for a page behind a notice (it comes 0.4–1.2 s after the step on an Exynos 5400). */
        private const val UNTIL_MS = 1_500L

        /** How often, and how far apart, the screen is read again for the page asked for ([settled]). */
        private const val REDRAWS = 4
        private const val REDRAW_MS = 60L
        private const val NETWORK_SETTING = 1

        /** TelephonyManager.NETWORK_SELECTION_MODE_MANUAL. */
        private const val MANUAL = 2
    }
}
