package com.efira.app.modem.sec

import java.io.IOException

/**
 * The NV behind the menu's "NR MODE SETTING": a SIM's mode (`NR.CONFIG.MODE`: 0x01 NSA, 0x10 SA, 0x11 both, 0 off), the
 * operator's (`NASU.NR.CONFIG.MODE`), and one item for both SIMs that keeps chosen modes ([NrSettingPage.MANUAL]): while
 * it is 0, each SIM starts with its operator's. The menu puts it to 0 with a "Reset" of one SIM's mode, and with a "Done"
 * of its bands, so a mode chosen on the other is lost at the next restart. An SA choice with LTE off then becomes NSA
 * with nothing to camp on, and an Exynos 5400 that starts so mostly finds no network for either SIM. SIM 2 has the items
 * with `DS.` in front.
 */
internal class NvNrMode(private val nv: ShannonNv) {
    /** Whether the SIM in [slot] is on its operator's mode; null where the firmware doesn't say. */
    fun own(slot: Int): Boolean? {
        val names = items(slot).ifEmpty { return null }
        val values = nv.read(names)
        val mode = values[names[0]]?.elements?.firstOrNull() ?: return null
        val operator = values[names[1]]?.elements?.firstOrNull() ?: return null
        return mode.contentEquals(operator)
    }

    /** Has the modem keep the modes over its restarts while either SIM's is not its operator's. */
    fun keep() {
        if (own(0) != false && own(1) != false) return
        val held = nv.read(listOf(NrSettingPage.MANUAL))[NrSettingPage.MANUAL]?.elements?.firstOrNull()?.takeIf { it.isNotEmpty() } ?: return
        if (ShannonNv.numberOf(held) != 0L) return
        val result = nv.write(listOf(NvWrite(NrSettingPage.MANUAL, 0, ShannonNv.bytesOf(1, held.size))))
        if (result.failed.isNotEmpty() || result.absent.isNotEmpty()) throw IOException("the chosen NR mode is not kept over a modem restart")
    }

    companion object {
        /** The mode of the SIM in [slot] (from 0) and its operator's; empty beyond SIM 2. */
        fun items(slot: Int): List<String> = when (slot) {
            0 -> listOf("NR.CONFIG.MODE", "NASU.NR.CONFIG.MODE")
            1 -> listOf("DS.NR.CONFIG.MODE", "DS.NASU.NR.CONFIG.MODE")
            else -> emptyList()
        }

        /** Everything [keep] looks at. */
        val all: List<String> = items(0) + items(1) + NrSettingPage.MANUAL
    }
}
