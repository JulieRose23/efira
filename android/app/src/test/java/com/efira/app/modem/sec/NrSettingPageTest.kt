package com.efira.app.modem.sec

import com.efira.app.modem.NrMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The NR mode on an Exynos 5123's "NR SETTING" page, a mask of deployment options. */
class NrSettingPageTest {
    private fun screen(vararg texts: String) = EngScreen(texts.mapIndexed { index, text -> EngLine(index + 1, text) }, 1, false)

    private fun page(value: String) = screen(
        "[SIM1] NR SETTING", "ENDC: $value", "NET_TYPE: COMPLIANT(0)", "NR_ROAMING: Enable(0x1)", "CDRX: Enable(0x3)",
        "===========================", "ENDC", "1)Disable", "2)Opt3(0x01)", "3)Opt4(0x02)", "4)Opt7(0x04)", "5)Opt2(0x10)",
        "---------------------------", "NET_TYPE", "6)COMPLIANT", "7)SNET_IODT", "8)ANET_IODT", "9)KNET_IODT",
        "---------------------------", "NR_ROAMING", "A)Enable", "B)Disable", "---------------------------", "CDRX", "C)Enable", "D)Disable",
    )

    private val top = screen("[SIM1] Network Setting", "1)Band Selection", "2)Band Disable", "3)NR SETTING", "4)NR TEST SETTING")

    @Test
    fun aMenuWithNrSettingIsAWholeOneWithoutTheBandPage() {
        assertEquals(true, NrSettingPage.on(top))
        assertEquals(true, ShannonForcing.noBandPage(top))
        assertEquals(listOf("Band Selection", "Band Disable"), ShannonForcing.bandPages(top))
        // "NR TEST SETTING" alone (a page drawn in part) is not it, nor a menu that has "NR MODE SETTING".
        assertEquals(false, ShannonForcing.noBandPage(screen("[SIM1] Network Setting", "4)NR TEST SETTING")))
        assertEquals(false, NrSettingPage.on(screen("[SIM1] Network Setting", "1)NR MODE SETTING", "2)NR SETTING")))
    }

    /** Sections as an Exynos 5300 draws them (keys in brackets); a title is no section. */
    @Test
    fun sectionsAreTheLinesThatOpenAPage() {
        val older = screen(
            "[SIM1] Network Setting", "[1]Band Selection", "[2]Band Disable", "[3]NR MODE SETTING", "[4]NR T-PUT", "[5]NR SILENCE MODE",
            "[6]Frequency Lock", "[7]LTE Band Forbid", "[8]LTE TAC Forbid", "[9]Frequency Forbid", "[A]LTE Cell Forbid",
        )
        assertEquals(10, ShannonForcing.sections(older).size)
        assertEquals("LTE Cell Forbid", ShannonForcing.sections(older).last())
        assertEquals(true, ShannonForcing.noBandPage(older))
        assertEquals(false, NrSettingPage.on(older))
        assertEquals(listOf("Band Selection", "Band Disable", "NR SETTING", "NR TEST SETTING"), ShannonForcing.sections(top))
        assertEquals(emptyList<String>(), ShannonForcing.sections(screen("Notice! Manual Mode is SET", "[SIM1] Network Setting")))
    }

    @Test
    fun theModeIsTheEndcMask() {
        assertEquals(NrMode.NSA, NrSettingPage.value(page("Enable(0x1)"))?.let(NrSettingPage::mode))
        assertEquals(NrMode.SA, NrSettingPage.value(page("Enable(0x10)"))?.let(NrSettingPage::mode))
        assertEquals(NrMode.BOTH, NrSettingPage.value(page("Enable(0x11)"))?.let(NrSettingPage::mode))
        for (off in listOf("Disable(0x0)", "Disable(0)", "Disable")) assertEquals(NrSettingPage.OFF, NrSettingPage.value(page(off)))
        assertNull(NrSettingPage.value(page("Enable")))
        assertNull(NrSettingPage.mode(NrSettingPage.OFF))
        assertNull(NrSettingPage.mode(0x02))
        // The other values of the page are not the mode.
        assertNull(NrSettingPage.value(screen("[SIM1] NR SETTING", "NR_ROAMING: Enable(0x1)", "CDRX: Enable(0x3)")))
        for (mode in listOf(null) + NrMode.entries) assertEquals(mode, NrSettingPage.mode(NrSettingPage.options(mode)))
    }

    @Test
    fun linesAreTakenFromTheEndcGroup() {
        val page = page("Enable(0x1)")
        assertEquals(8, NrSettingPage.line(page, NrSettingPage.OFF)?.number)
        assertEquals(9, NrSettingPage.line(page, NrSettingPage.NSA)?.number)
        assertEquals(12, NrSettingPage.line(page, NrSettingPage.SA)?.number)
        assertNull(NrSettingPage.line(page, NrSettingPage.NSA or NrSettingPage.SA))
        // Without its heading no "Disable" is taken for it.
        assertNull(NrSettingPage.line(screen("NR_ROAMING", "A)Enable", "B)Disable"), NrSettingPage.OFF))
    }

    @Test
    fun optionsAreReachedOnEitherKindOfPage() {
        fun ends(start: Int, wanted: Int, pick: (Int, Int) -> Int): Int {
            var value = start
            var picks = 0
            NrSettingPage.reach(start, wanted) { now, option ->
                check(++picks < 6) { "does not end" }
                pick(now, option).also { value = it }
            }
            return value
        }
        val replaces = { _: Int, option: Int -> option }
        val flips = { now: Int, option: Int -> if (option == NrSettingPage.OFF) 0 else now xor option }
        val all = listOf(0, 0x01, 0x10, 0x11)
        for (start in all) for (wanted in all) {
            assertEquals(wanted, ends(start, wanted, flips))
            // One at a time: two together are left to the NV item.
            if (wanted != 0x11 || start == wanted) assertEquals(wanted, ends(start, wanted, replaces))
        }
        // A page that takes nothing.
        assertEquals(0x01, ends(0x01, 0x10) { now, _ -> now })
    }
}
