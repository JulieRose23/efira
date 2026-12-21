package com.efira.app.modem.unisoc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The nodes a phone declares in its vendor properties, as the helper is given them. */
class UnisocDevicesTest {
    private fun lines(support: String, diag: String, log: String, tty: String) = listOf("support=$support", "diag=$diag", "log=$log", "tty=$tty", "")

    @Test
    fun aFourGPhoneGivesItsThreeNodes() {
        val asked = mutableListOf<String>()
        val found = UnisocDevices.from(lines("1", "/dev/sdiag_lte", "/dev/slog_lte", "/dev/stty_lte")) { asked += it; true }!!
        assertEquals(UnisocDevices("/dev/sdiag_lte", "/dev/slog_lte", "/dev/stty_lte"), found)
        assertEquals("-diag /dev/sdiag_lte -log /dev/slog_lte -tty /dev/stty_lte", found.arguments())
        // The AT prefix is checked by its ring 0.
        assertEquals(listOf("/dev/sdiag_lte", "/dev/slog_lte", "/dev/stty_lte0"), asked)
    }

    @Test
    fun aFiveGPhoneGivesItsNrNodes() {
        val found = UnisocDevices.from(lines("1", "/dev/sdiag_nr", "/dev/slog_nr", "/dev/stty_nr")) { true }
        assertEquals(UnisocDevices("/dev/sdiag_nr", "/dev/slog_nr", "/dev/stty_nr"), found)
    }

    @Test
    fun aPhoneThatDeclaresNoUnisocModemGivesNothing() {
        assertNull(UnisocDevices.from(lines("", "", "", "")) { true })
        assertNull(UnisocDevices.from(emptyList()) { true })
        assertNull(UnisocDevices.from(lines("0", "/dev/sdiag_lte", "/dev/slog_lte", "/dev/stty_lte")) { true })
        // Declared, but none of the nodes exists.
        assertNull(UnisocDevices.from(lines("1", "/dev/sdiag_lte", "/dev/slog_lte", "/dev/stty_lte")) { false })
    }

    @Test
    fun onlyNodeNamesOfTheirKindPass() {
        val asked = mutableListOf<String>()
        val found = UnisocDevices.from(lines("1", "/dev/spipe_lte0", "/dev/sdiag_lte;reboot", "/dev/ttyGS0")) { asked += it; true }
        assertNull(found)
        assertEquals(emptyList<String>(), asked)
        val some = UnisocDevices.from(lines("1", "/dev/sdiag_lte", "/dev/slog_lte", "/dev/../stty_lte")) { true }
        assertEquals("-diag /dev/sdiag_lte -log /dev/slog_lte", some!!.arguments())
        assertNull(UnisocDevices.from(lines("1", "/dev/sdiag_" + "a".repeat(30), "", "")) { true })
    }

    @Test
    fun linesFromTheShellMayCarryOtherText() {
        val said = listOf("WARNING: linker: something", "support=1", "diag=/dev/sdiag_lte", "log=", "tty=/dev/stty_lte")
        assertEquals(UnisocDevices("/dev/sdiag_lte", null, "/dev/stty_lte"), UnisocDevices.from(said) { true })
    }
}
