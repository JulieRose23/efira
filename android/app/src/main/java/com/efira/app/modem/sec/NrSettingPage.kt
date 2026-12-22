package com.efira.app.modem.sec

import com.efira.app.modem.NrMode

/**
 * The NR mode on an Exynos 5123's menu, whose "Network Setting" has "NR SETTING" instead of "NR MODE SETTING". The page
 * holds it as "ENDC", a mask of 3GPP deployment options: "ENDC: Enable(0x1)", 0x01 option 3 (EN-DC), 0x10 option 2
 * (SA), 0 NR off. The lines under its "ENDC" heading set it: "Disable", "Opt3(0x01)", "Opt4(0x02)", "Opt7(0x04)",
 * "Opt2(0x10)"; none names SA and NSA together, and none resets it. Other groups of the page have a "Disable" too.
 */
internal object NrSettingPage {
    const val SECTION = "NR SETTING"

    const val OFF = 0
    const val NSA = 0x01
    const val SA = 0x10

    /** Whether [top] ("Network Setting") sets the NR mode through this page. */
    fun on(top: EngScreen): Boolean = top.item("NR MODE SETTING") == null && top.item(SECTION) != null

    /** The options in force ("ENDC: Enable(0x1)", hexadecimal with or without its prefix); null when the page doesn't say. */
    fun value(page: EngScreen): Int? {
        val (name, mask) = page.lines.firstNotNullOfOrNull { VALUE.find(it.text) }?.destructured ?: return null
        return mask.toIntOrNull(16) ?: OFF.takeIf { name.equals("Disable", ignoreCase = true) }
    }

    fun mode(value: Int): NrMode? = when (value) {
        NSA -> NrMode.NSA
        SA -> NrMode.SA
        NSA or SA -> NrMode.BOTH
        else -> null
    }

    /** The options of [mode]; null: NR off. */
    fun options(mode: NrMode?): Int = when (mode) {
        null -> OFF
        NrMode.NSA -> NSA
        NrMode.SA -> SA
        NrMode.BOTH -> NSA or SA
    }

    /** The line of the "ENDC" group that sets [option] (one bit, or [OFF]). */
    fun line(page: EngScreen, option: Int): EngLine? {
        val group = page.lines.dropWhile { it.text.trim() != "ENDC" }.drop(1).takeWhile { it.checked != null }
        return group.firstOrNull { line ->
            if (option == OFF) line.label.equals("Disable", ignoreCase = true)
            else OPTION.find(line.label)?.groupValues?.get(1)?.toIntOrNull(16) == option
        }
    }

    /**
     * Picks options with [pick] (the options now, the option; returns those after it) from [start] on, until [wanted] or
     * until a pick leads back to where it was. Gets there whether a pick replaces the options or flips its own; only a
     * page that replaces them never holds two.
     */
    inline fun reach(start: Int, wanted: Int, pick: (Int, Int) -> Int) {
        val seen = hashSetOf(start)
        var value = start
        while (value != wanted) {
            value = pick(value, next(value, wanted))
            if (!seen.add(value)) return
        }
    }

    /** The option to pick on the way from [value] to [wanted]: a missing one first, else one too many. */
    fun next(value: Int, wanted: Int): Int {
        if (wanted == OFF) return OFF
        val missing = wanted and value.inv()
        return Integer.lowestOneBit(if (missing != 0) missing else value and wanted.inv())
    }

    /**
     * The NV item that lets the modem start with [item]'s options: while it is 0, the modem starts with the operator's
     * mode and writes that over them (seen on an Exynos 5400, whose menu sets it with every mode). One for both SIMs.
     */
    const val MANUAL = "NR.MANUAL.MODE.ENABLE"

    /** The NV item behind the options of the SIM in [slot] (from 0), read by the modem at its start; null beyond SIM 2. */
    fun item(slot: Int): String? = when (slot) {
        0 -> "NR.CONFIG.MODE"
        1 -> "DS.NR.CONFIG.MODE"
        else -> null
    }

    private val VALUE = Regex("^\\s*ENDC\\s*:\\s*(\\w+)\\s*(?:\\((?:0x)?([0-9A-Fa-f]{1,4})\\))?")
    private val OPTION = Regex("\\(0x([0-9A-Fa-f]{1,4})\\)$")
}
