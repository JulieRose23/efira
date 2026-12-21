package com.efira.app.modem.shizuku

import com.efira.app.modem.CellRole
import com.efira.app.modem.NetworkMode
import com.efira.app.modem.RadioCell
import com.efira.app.modem.RadioSnapshot
import com.efira.app.modem.Rat
import com.efira.app.modem.Reading
import com.efira.app.modem.SimRadio
import com.efira.app.modem.SourceKind
import com.efira.app.modem.qc.DiagStats
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/** Rootless UNISOC AT polling through vendor radio tools (`OemAt`). */
class ShellUnisocTest {
    private class FakeTransport(
        override val name: String = "irit.sendAtCmd",
        override val namesSim: Boolean = true,
        private val responder: (slot: Int, command: String) -> String,
    ) : ShellUnisoc.Transport {
        val sent = ArrayList<Pair<Int, String>>()

        override fun send(slot: Int, command: String): String {
            sent += slot to command
            return responder(slot, command)
        }
    }

    private fun reading(atMs: Long, vararg sims: SimRadio) = Reading.Cells(
        RadioSnapshot(SourceKind.SHIZUKU, atMs, sims.toList()),
    )

    @Test
    fun reportsWhenNoRadioToolAnswers() {
        val reader = ShellUnisoc(transport = { null })
        runBlocking { reader.run(listOf(0)) }
        assertEquals("UNISOC AT · Not tested: needs root here, no radio tool answered", reader.status)
        assertFalse(reader.active)
        assertFalse(reader.hasFresh())
    }

    @Test
    fun pollsLteNrNsaAndNeighborsPreservingShizukuSource() {
        val now = 10_000L
        val transport = FakeTransport { _, cmd ->
            when (cmd) {
                // A sample LTE reply (unread fields 9-11 zeroed) and its neighbour layout.
                ShellUnisoc.CMD_LTE -> "3,0-1650,0-431,0--9077,0--482,0--12800,0-0,0-5,0-0,0-0,0-0,0-0,0\r\nOK"
                ShellUnisoc.CMD_NR -> "78-633984-496--8600--900-1234-1-100-0-0-0-0-0-0-0-1250\nOK"
                ShellUnisoc.CMD_LTE_NEIGHBORS -> "1650,211,-9500,-800,0,0-1850,300,-10000,-1200,0,0\r\nOK"
                else -> "ERROR"
            }
        }
        val reader = ShellUnisoc(transport = { transport }, clock = { now })
        val base = reading(
            now,
            SimRadio(1, 0, "Operator", NetworkMode.NR_NSA, listOf(RadioCell(Rat.LTE, CellRole.PRIMARY, mcc = "262", mnc = "02", tac = 100, cellId = 123456L, pci = 431, arfcn = 1650, timingAdvance = 9))),
        )
        reader.observe(base)
        assertEquals(ShellUnisoc.PollOutcome.DATA, reader.pollOnce(transport, listOf(0)))
        assertEquals(listOf(ShellUnisoc.CMD_LTE, ShellUnisoc.CMD_NR, "AT+SPENGMD=0,6,6"), transport.sent.map { it.second })
        assertTrue(reader.active)
        assertTrue(reader.hasFresh(now))
        assertEquals("UNISOC AT · Not tested (irit.sendAtCmd): LTE B3 + n78", reader.status)

        val merged = reader.apply(base)
        assertEquals(SourceKind.SHIZUKU, merged.snapshot.source)
        val sim = merged.snapshot.sims.single()
        assertEquals(NetworkMode.NR_NSA, sim.mode)
        assertEquals(20_000, sim.primary!!.bandwidthKhz)
        // The same cell: Android's timing advance stays; the modem gives none.
        assertEquals(9, sim.primary!!.timingAdvance)
        assertEquals(-90.8, sim.primary!!.rsrp!!, 0.05)
        assertNull(sim.primary!!.sinr)
        assertEquals(1, sim.secondary.size)
        assertEquals(12.5, sim.secondary.single().sinr!!, 0.05)
        assertEquals(2, sim.neighbours.size)

        val diag = DiagStats.parse(JSONObject(merged.stats[0]!!))
        assertEquals(1, diag.carriers.size)
        assertEquals(1, diag.nr.size)
        assertNull(diag.lteTimingAdvance)
        assertEquals(2, diag.lteNeighbours.size)
    }

    @Test
    fun polls5gSaWithoutQueryingLte() {
        val now = 20_000L
        val transport = FakeTransport(name = "IToolControl #3") { _, cmd ->
            when (cmd) {
                ShellUnisoc.CMD_NR -> "78-633984-496--8100--950-0-1-100-0-0-0-0-0-0-0-1450\nOK"
                else -> "ERROR"
            }
        }
        val reader = ShellUnisoc(transport = { transport }, clock = { now })
        val base = reading(
            now,
            SimRadio(1, 0, "Operator", NetworkMode.NR_SA, listOf(RadioCell(Rat.NR, CellRole.PRIMARY, pci = 496, arfcn = 633984))),
        )
        reader.observe(base)
        assertEquals(ShellUnisoc.PollOutcome.DATA, reader.pollOnce(transport, listOf(0)))
        assertEquals(listOf(0 to ShellUnisoc.CMD_NR), transport.sent)
        assertEquals("UNISOC AT · Not tested (IToolControl #3): 5G n78", reader.status)

        val merged = reader.apply(base)
        assertEquals(SourceKind.SHIZUKU, merged.snapshot.source)
        val sim = merged.snapshot.sims.single()
        assertEquals(NetworkMode.NR_SA, sim.mode)
        assertNull(sim.primary!!.bandwidthKhz)
        assertEquals(14.5, sim.primary!!.sinr!!, 0.05)
    }

    @Test
    fun pollsGsmPerSimAndNoWcdma() {
        val now = 30_000L
        val transport = FakeTransport(namesSim = true) { slot, cmd ->
            when {
                slot == 1 && cmd == ShellUnisoc.CMD_GSM -> "62-21-12345-3-35\nOK"
                else -> "ERROR"
            }
        }
        val reader = ShellUnisoc(transport = { transport }, clock = { now })
        val base = reading(
            now,
            SimRadio(1, 0, "SIM1", NetworkMode.WCDMA, listOf(RadioCell(Rat.WCDMA, CellRole.PRIMARY, pci = 215, arfcn = 10712))),
            SimRadio(2, 1, "SIM2", NetworkMode.GSM, listOf(RadioCell(Rat.GSM, CellRole.PRIMARY, pci = 21, arfcn = 62))),
        )
        reader.observe(base)
        assertEquals(ShellUnisoc.PollOutcome.DATA, reader.pollOnce(transport, listOf(0, 1)))
        assertTrue(transport.sent.none { "0,3," in it.second || it.second == "AT+SPENGMD=0,6,1" })
        assertEquals("UNISOC AT · Not tested (irit.sendAtCmd): 2G 900", reader.status)

        val merged = reader.apply(base)
        assertEquals(SourceKind.SHIZUKU, merged.snapshot.source)
        assertEquals(base.snapshot.sims[0], merged.snapshot.sims[0])
        assertEquals(-75.0, merged.snapshot.sims[1].primary!!.rssi!!, 0.05)
        assertNull(merged.snapshot.sims[1].primary!!.timingAdvance)
    }

    @Test
    fun respectsSingleSlotWhenTransportDoesNotNameSim() {
        val now = 40_000L
        val transport = FakeTransport(namesSim = false) { _, cmd ->
            if (cmd == ShellUnisoc.CMD_LTE) "3-1850-120--8800--900-1200-5\nOK" else "ERROR"
        }
        val reader = ShellUnisoc(transport = { transport }, clock = { now })
        val base = reading(
            now,
            SimRadio(1, 0, "SIM1", NetworkMode.LTE, listOf(RadioCell(Rat.LTE, CellRole.PRIMARY, pci = 120, arfcn = 1850))),
            SimRadio(2, 1, "SIM2", NetworkMode.LTE, listOf(RadioCell(Rat.LTE, CellRole.PRIMARY, pci = 300, arfcn = 3350))),
        )
        reader.observe(base)
        reader.pollOnce(transport, listOf(0, 1))
        assertTrue(transport.sent.all { it.first == 0 })

        val merged = reader.apply(base)
        assertEquals(-88.0, merged.snapshot.sims[0].primary!!.rsrp!!, 0.05)
        assertEquals(null, merged.snapshot.sims[1].primary!!.rsrp)
    }

    @Test
    fun backsOffUnsupportedNrCommandAndClearsOnModeChange() {
        var now = 50_000L
        var nrEnabled = false
        val transport = FakeTransport { _, cmd ->
            when (cmd) {
                ShellUnisoc.CMD_LTE -> "3-1850-120--8800--900-1200-5\nOK"
                ShellUnisoc.CMD_LTE_NEIGHBORS -> "OK"
                ShellUnisoc.CMD_NR -> if (nrEnabled) "78-633984-496--8600--900-900-100\nOK" else "+CME ERROR: 4"
                else -> "ERROR"
            }
        }
        val reader = ShellUnisoc(transport = { transport }, clock = { now })
        val lteReading = reading(now, SimRadio(1, 0, "Op", NetworkMode.LTE, listOf(RadioCell(Rat.LTE, CellRole.PRIMARY, pci = 120, arfcn = 1850))))
        reader.observe(lteReading)

        // Poll 1: NR fails and enters 15s cooldown.
        reader.pollOnce(transport, listOf(0))
        assertEquals(1, transport.sent.count { it.second == ShellUnisoc.CMD_NR })

        // Poll 2 at +2s: NR is skipped while LTE keeps polling.
        now += 2_000L
        reader.pollOnce(transport, listOf(0))
        assertEquals(1, transport.sent.count { it.second == ShellUnisoc.CMD_NR })

        // Poll 3 at +16s: cooldown expired, NR probed again and enters 30s cooldown.
        now += 14_000L
        reader.pollOnce(transport, listOf(0))
        assertEquals(2, transport.sent.count { it.second == ShellUnisoc.CMD_NR })

        // Android reports NR_NSA: cooldown clears immediately without waiting 30s.
        nrEnabled = true
        now += 2_000L
        val nsaReading = reading(now, SimRadio(1, 0, "Op", NetworkMode.NR_NSA, listOf(RadioCell(Rat.LTE, CellRole.PRIMARY, pci = 120, arfcn = 1850))))
        reader.observe(nsaReading)
        reader.pollOnce(transport, listOf(0))
        assertEquals(3, transport.sent.count { it.second == ShellUnisoc.CMD_NR })
        assertEquals("UNISOC AT · Not tested (irit.sendAtCmd): LTE B3 + n78", reader.status)
    }

    @Test
    fun fallsBackToCesqAndReportsFullRefusal() {
        val now = 60_000L
        val cesqOnly = FakeTransport { _, cmd ->
            if (cmd == ShellUnisoc.CMD_CESQ) "+CESQ: 99,99,255,255,24,49\nOK" else "ERROR"
        }
        val reader = ShellUnisoc(transport = { cesqOnly }, clock = { now })
        val base = reading(now, SimRadio(1, 0, "Op", NetworkMode.LTE, listOf(RadioCell(Rat.LTE, CellRole.PRIMARY, pci = 12, arfcn = 1850))))
        reader.observe(base)
        assertEquals(ShellUnisoc.PollOutcome.DATA, reader.pollOnce(cesqOnly, listOf(0)))
        assertFalse(reader.active)
        assertTrue(reader.hasFresh(now))
        assertEquals("UNISOC AT · Not tested (irit.sendAtCmd): +CESQ", reader.status)

        val merged = reader.apply(base)
        assertEquals(-92.0, merged.snapshot.sims.single().primary!!.rsrp!!, 0.05)
        assertEquals(-8.0, merged.snapshot.sims.single().primary!!.rsrq!!, 0.05)

        val allRefused = FakeTransport { _, _ -> "+CME ERROR: 3" }
        val refusedReader = ShellUnisoc(transport = { allRefused }, clock = { now })
        refusedReader.observe(base)
        assertEquals(ShellUnisoc.PollOutcome.REFUSED, refusedReader.pollOnce(allRefused, listOf(0)))
        assertEquals("UNISOC AT · Not tested (irit.sendAtCmd): modem refused +SPENGMD", refusedReader.status)
    }

    @Test
    fun expiresStaleDataAndDropsOldRatOnHandover() {
        var now = 70_000L
        val transport = FakeTransport { _, cmd ->
            when (cmd) {
                ShellUnisoc.CMD_LTE -> "3,7-1850,3350-120,256--8500,-9200--850,-1100-1850,1200-5,3\nOK"
                ShellUnisoc.CMD_NR -> "78-633984-496--8600--900-900-100\nOK"
                ShellUnisoc.CMD_LTE_NEIGHBORS -> "OK"
                else -> "ERROR"
            }
        }
        val reader = ShellUnisoc(transport = { transport }, clock = { now })
        val lteReading = reading(now, SimRadio(1, 0, "Op", NetworkMode.LTE, listOf(RadioCell(Rat.LTE, CellRole.PRIMARY, pci = 120, arfcn = 1850))))
        reader.observe(lteReading)
        reader.pollOnce(transport, listOf(0))
        assertTrue(reader.hasFresh(now))

        // Handover to 3G immediately drops stale LTE+NR snapshot.
        now += 1_000L
        val wcdmaReading = reading(now, SimRadio(1, 0, "Op", NetworkMode.WCDMA, listOf(RadioCell(Rat.WCDMA, CellRole.PRIMARY, pci = 215, arfcn = 10712))))
        reader.observe(wcdmaReading)
        assertFalse(reader.hasFresh(now))
        assertEquals(wcdmaReading, reader.apply(wcdmaReading))

        // Re-poll on LTE then advance past FRESH_MS.
        reader.observe(lteReading)
        reader.pollOnce(transport, listOf(0))
        assertTrue(reader.hasFresh(now))
        now += ShellUnisoc.FRESH_MS + 1_000L
        assertFalse(reader.hasFresh(now))
        val later = reading(now, SimRadio(1, 0, "Op", NetworkMode.LTE, listOf(RadioCell(Rat.LTE, CellRole.PRIMARY, pci = 120, arfcn = 1850))))
        assertEquals(later, reader.apply(later))
    }

    @Test
    fun stopsAfterRepeatedTransportFailures() {
        val now = 80_000L
        val broken = FakeTransport(name = "ILogControl #1") { _, _ -> throw IOException("binder dead") }
        val reader = ShellUnisoc(transport = { broken }, clock = { now })
        assertEquals(ShellUnisoc.PollOutcome.EMPTY, reader.pollOnce(broken, listOf(0)))
        assertEquals(ShellUnisoc.PollOutcome.EMPTY, reader.pollOnce(broken, listOf(0)))
        assertEquals(ShellUnisoc.PollOutcome.STOP, reader.pollOnce(broken, listOf(0)))
        assertEquals("UNISOC AT · Not tested (ILogControl #1): stopped (binder dead)", reader.status)
    }
}
