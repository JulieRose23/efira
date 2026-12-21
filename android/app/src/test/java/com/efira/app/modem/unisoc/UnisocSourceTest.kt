package com.efira.app.modem.unisoc

import com.efira.app.modem.AfterRootFailure
import com.efira.app.modem.CellRole
import com.efira.app.modem.NetworkMode
import com.efira.app.modem.RadioCell
import com.efira.app.modem.RadioSnapshot
import com.efira.app.modem.Rat
import com.efira.app.modem.Reading
import com.efira.app.modem.SimRadio
import com.efira.app.modem.SourceKind
import com.efira.app.modem.afterRootFailure
import com.efira.app.modem.familyOf
import com.efira.app.modem.qc.RootAccess
import com.efira.app.modem.qc.RootFailure
import com.efira.app.modem.qc.RootShell
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * How the root source reads the phone's declared modem nodes, rules UNISOC out where there are none, and which AT queries
 * it asks for which SIM.
 */
class UnisocSourceTest {
    /** A root shell: [answer] to the property query, [nodes] that `test -c` finds (code -1 for [broken]). */
    private class Shell(val answer: String?, val nodes: Set<String> = emptySet(), val broken: Boolean = false) {
        val asked = ArrayList<String>()
        fun run(command: String, @Suppress("UNUSED_PARAMETER") timeoutMs: Long): RootShell.Result? {
            asked += command
            if (command == UnisocDevices.QUERY) return answer?.let { RootShell.Result(0, it) }
            val path = command.removePrefix("test -c ")
            return RootShell.Result(if (broken) -1 else if (path in nodes) 0 else 1, "")
        }
    }

    private fun failureOf(block: () -> Unit): RootFailure = runCatching(block).exceptionOrNull() as RootFailure

    @Test
    fun aPhoneThatDeclaresNoModemIsRuledOutOnce() {
        var ruledOut = 0
        val shell = Shell("support=\ndiag=\nlog=\ntty=\n")
        val failure = failureOf { UnisocSource.declared({ RootAccess.GRANTED }, shell::run) { ruledOut++ } }
        assertEquals(RootFailure.Reason.NO_HELPER, failure.reason)
        assertEquals(1, ruledOut)
        assertEquals(listOf(UnisocDevices.QUERY), shell.asked)

        // The loop then moves on: the family is Qualcomm, and the failure is the next family's turn.
        val flag = ruledOut > 0
        assertEquals(SourceKind.QUALCOMM, familyOf({ false }, { false }, { UnisocSource.likely(flag, null, "ums9230") }))
        assertEquals(AfterRootFailure.OTHER_FAMILY, afterRootFailure(SourceKind.UNISOC, flag, failure.reason))
    }

    @Test
    fun aShellThatFailsIsNoRuleOut() {
        var ruledOut = 0
        val silent = failureOf { UnisocSource.declared({ RootAccess.GRANTED }, Shell(null)::run) { ruledOut++ } }
        assertEquals(RootFailure.Reason.LOST, silent.reason)
        val broken = Shell("support=1\ndiag=/dev/sdiag_lte\nlog=/dev/slog_lte\ntty=/dev/stty_lte\n", broken = true)
        assertEquals(RootFailure.Reason.LOST, failureOf { UnisocSource.declared({ RootAccess.GRANTED }, broken::run) { ruledOut++ } }.reason)
        assertEquals(0, ruledOut)
        assertEquals(AfterRootFailure.RETRY, afterRootFailure(SourceKind.UNISOC, false, RootFailure.Reason.LOST))
    }

    @Test
    fun realPhonesNodesAreTaken() {
        // ro.vendor.modem.* of a 4G phone (ums9230) and a 5G one (ums9620), from their published vendor properties.
        val lte = Shell("support=1\ndiag=/dev/sdiag_lte\nlog=/dev/slog_lte\ntty=/dev/stty_lte\n", setOf("/dev/sdiag_lte", "/dev/slog_lte", "/dev/stty_lte0"))
        var ruledOut = 0
        val found = UnisocSource.declared({ RootAccess.GRANTED }, lte::run) { ruledOut++ }
        assertEquals("-diag /dev/sdiag_lte -log /dev/slog_lte -tty /dev/stty_lte", found.arguments())
        val nr = Shell("support=1\ndiag=/dev/sdiag_nr\nlog=/dev/slog_nr\ntty=/dev/stty_nr\n", setOf("/dev/sdiag_nr", "/dev/slog_nr", "/dev/stty_nr0"))
        assertEquals("-diag /dev/sdiag_nr -log /dev/slog_nr -tty /dev/stty_nr", UnisocSource.declared({ RootAccess.GRANTED }, nr::run) { ruledOut++ }.arguments())
        assertEquals(0, ruledOut)
        assertTrue(lte.asked.all { it == UnisocDevices.QUERY || it.startsWith("test -c /dev/s") })
    }

    @Test
    fun withoutRootNothingIsAsked() {
        val shell = Shell("support=1\n")
        assertEquals(RootFailure.Reason.NO_ROOT, failureOf { UnisocSource.declared({ RootAccess.DENIED }, shell::run) { error("ruled out") } }.reason)
        assertEquals(RootFailure.Reason.NO_ROOT, failureOf { UnisocSource.declared({ RootAccess.NO_SU }, shell::run) { error("ruled out") } }.reason)
        assertTrue(shell.asked.isEmpty())
    }

    /** The modem's ring: [replies] by AT line (a line not there gets no OK); every line asked, in order. */
    private class Ring(val replies: Map<String, String>) {
        val asked = ArrayList<String>()
        fun at(line: String): String? {
            asked += line
            return replies[line]
        }
    }

    private val lteLine = "\r\n3,0-1650,0-431,0--9077,0--482,0--12800,0-0,0-5,0-0,0-0,0-0,0\r\nOK\r\n"
    private val nrLine = "78-633984-496--8600--900-1234-1-100-0-0-0-0-0-0-0-1250-0-0-0-0\r\nOK\r\n"
    private val cesqLine = "\r\n+CESQ: 99,99,255,255,24,49\r\nOK\r\n"

    private fun cells(vararg sims: SimRadio) = Reading.Cells(RadioSnapshot(SourceKind.ANDROID, 1L, sims.toList()))

    private fun sim(slot: Int, mode: NetworkMode, vararg cells: RadioCell) = SimRadio(slot + 1, slot, "Op", mode, cells.toList())

    @Test
    fun cesqOnlyWithOneSim() {
        val ring = Ring(mapOf("AT+CESQ" to cesqLine))
        val one = UnisocSource.enrich(cells(sim(0, NetworkMode.NONE)), true, { ring.at(it) }) { error("mismatch") }
        assertEquals(listOf("AT+SPENGMD=0,6,0", "AT+SPENGMD=0,14,1", "AT+CESQ"), ring.asked)
        assertEquals(SourceKind.UNISOC, one.snapshot.source)

        ring.asked.clear()
        val lte = RadioCell(Rat.LTE, CellRole.PRIMARY, pci = 12, arfcn = 1850)
        val two = UnisocSource.enrich(cells(sim(0, NetworkMode.LTE, lte), sim(1, NetworkMode.LTE)), true, { ring.at(it) }) { error("mismatch") }
        // Its levels name no cell: with two SIMs they could be the other SIM's.
        assertTrue("AT+CESQ" !in ring.asked)
        assertNull(two.snapshot.sims.first { it.slot == 0 }.primary!!.rsrp)
    }

    @Test
    fun theModemsCellsGoToSlotZero() {
        val ring = Ring(mapOf("AT+SPENGMD=0,6,0" to lteLine))
        val lte = RadioCell(Rat.LTE, CellRole.PRIMARY, pci = 431, arfcn = 1650)
        val merged = UnisocSource.enrich(cells(sim(1, NetworkMode.LTE, lte), sim(0, NetworkMode.LTE, lte)), true, { ring.at(it) }) { error("mismatch") }
        assertEquals(-90.8, merged.snapshot.sims.single { it.slot == 0 }.primary!!.rsrp!!, 0.001)
        assertNull(merged.snapshot.sims.single { it.slot == 1 }.primary!!.rsrp)
    }

    @Test
    fun eachRatAsksItsOwnQueries() {
        val sa = Ring(mapOf("AT+SPENGMD=0,6,0" to lteLine, "AT+SPENGMD=0,14,1" to nrLine))
        val nr = UnisocSource.enrich(cells(sim(0, NetworkMode.NR_SA, RadioCell(Rat.NR, CellRole.PRIMARY, pci = 496, arfcn = 633984))), true, { sa.at(it) }) { error("mismatch") }
        assertEquals(listOf("AT+SPENGMD=0,14,1"), sa.asked)
        assertEquals(12.5, nr.snapshot.sims.single().primary!!.sinr!!, 0.001)

        // NR primary in NSA: the NR query only, and the mode stays NSA.
        val nsaNr = Ring(mapOf("AT+SPENGMD=0,6,0" to lteLine, "AT+SPENGMD=0,14,1" to nrLine))
        val keptNsa = UnisocSource.enrich(cells(sim(0, NetworkMode.NR_NSA, RadioCell(Rat.NR, CellRole.PRIMARY, pci = 496, arfcn = 633984))), true, { nsaNr.at(it) }) { error("mismatch") }
        assertEquals(listOf("AT+SPENGMD=0,14,1"), nsaNr.asked)
        assertEquals(NetworkMode.NR_NSA, keptNsa.snapshot.sims.single().mode)

        // LTE primary: the NR leg is asked for only where Android says NSA.
        val lteCell = RadioCell(Rat.LTE, CellRole.PRIMARY, pci = 431, arfcn = 1650)
        val onLte = Ring(mapOf("AT+SPENGMD=0,6,0" to lteLine, "AT+SPENGMD=0,14,1" to nrLine))
        UnisocSource.enrich(cells(sim(0, NetworkMode.LTE, lteCell)), true, { onLte.at(it) }) { error("mismatch") }
        assertEquals(listOf("AT+SPENGMD=0,6,0", "AT+SPENGMD=0,6,6"), onLte.asked)
        val onNsa = Ring(mapOf("AT+SPENGMD=0,6,0" to lteLine, "AT+SPENGMD=0,14,1" to nrLine))
        val leg = UnisocSource.enrich(cells(sim(0, NetworkMode.NR_NSA, lteCell)), true, { onNsa.at(it) }) { error("mismatch") }
        assertEquals(listOf("AT+SPENGMD=0,6,0", "AT+SPENGMD=0,14,1", "AT+SPENGMD=0,6,6"), onNsa.asked)
        assertEquals(633984 to 496, leg.snapshot.sims.single().secondary.single { it.rat == Rat.NR }.let { it.arfcn to it.pci })

        val gsm = Ring(emptyMap())
        UnisocSource.enrich(cells(sim(0, NetworkMode.GSM, RadioCell(Rat.GSM, CellRole.PRIMARY, arfcn = 62))), true, { gsm.at(it) }) { error("mismatch") }
        assertEquals(listOf("AT+SPENGMD=0,0,0", "AT+CESQ"), gsm.asked)

        val none = Ring(emptyMap())
        val plain = cells(sim(0, NetworkMode.LTE))
        assertEquals(plain.snapshot.sims, UnisocSource.enrich(plain, false, { none.at(it) }) { error("mismatch") }.snapshot.sims)
        assertTrue(none.asked.isEmpty())
    }
}
