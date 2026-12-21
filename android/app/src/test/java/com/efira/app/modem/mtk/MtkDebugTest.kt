package com.efira.app.modem.mtk

import com.efira.app.modem.CellRole
import com.efira.app.modem.NetworkMode
import com.efira.app.modem.RadioCell
import com.efira.app.modem.RadioSnapshot
import com.efira.app.modem.Rat
import com.efira.app.modem.Reading
import com.efira.app.modem.SimRadio
import com.efira.app.modem.SourceKind
import com.efira.app.modem.qc.DiagStats
import com.efira.app.modem.qc.ModemDebug
import com.efira.app.modem.qc.hexToBytes
import com.efira.app.modem.qc.toJson
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** MediaTek debug data from a Dimensity 8400's own records (the IMS messages are synthetic). */
class MtkDebugTest {
    private fun lines(name: String): List<String> =
        javaClass.getResourceAsStream("/mtk/$name")!!.bufferedReader().readLines().filter { it.isNotBlank() && !it.startsWith("#") }

    private fun records(name: String): List<MtkNr.Record> = lines(name).map { line -> line.split(' ').let { (age, hex) -> MtkNr.record(age.toLong(), hexToBytes(hex))!! } }

    private val nr = records("dimensity8400_nr.txt")
    private val more = records("dimensity8400_debug.txt")

    private fun debug(records: List<MtkNr.Record>): ModemDebug = ModemDebug.parse(MtkDebug.nr(records, MtkNr.statistics(records)!!.getJSONArray("nr"))!!)

    @Test
    fun carriersOfTheRecords() {
        val told = debug(nr + more)
        val (p, s) = told.carriers
        assertEquals(listOf(0, 1), told.carriers.map { it.cc })
        // Twelve PDCCHs, each in one CCE: six UL grants (0_1), six DL (1_1).
        assertEquals(listOf(12, 0, 0, 0, 0), p.levels)
        assertEquals(listOf(0, 6, 0, 6, 0, 0, 0, 0), p.formats)
        assertNull(s.levels)
        assertEquals("[7] [8]", "${p.antennas} ${s.antennas}")
        assertEquals("-231 -418", "${p.frequencyError} ${s.frequencyError}")
        assertEquals("[4, 4, 4, 4] [23, 23, 23, 24]", "${p.timingError} ${s.timingError}")
        assertEquals(listOf(0, 0, 0, 0), s.timingOffset)
        // Mean over the record's 17 slots.
        assertEquals(22.7, p.snr!![0]!!, 0.0)
        assertEquals(listOf(12.6, 11.5, 12.0, 11.8), s.snr)
        assertEquals("0 0 47", "${told.upBuffer} ${told.paMode} ${told.rfTemperature}")
    }

    @Test
    fun whatIsOldIsNotShown() {
        val old = more.map { MtkNr.Record(it.code, it.ageMs + 6_000, it.body, it.protocol, it.timeMs) }
        // Nothing fresh: no output.
        assertNull(MtkDebug.nr(nr + old, MtkNr.statistics(nr + old)!!.getJSONArray("nr")))
        assertNull(MtkDebug.nr(emptyList(), JSONArray()))
    }

    @Test
    fun anAntennaNotListenedToAndTwoToSendFrom() {
        // "NL1 PDSCH DMRS Measurement" of two slots, RX2 and RX3 off; the version without carrier index has the PCI.
        val off = ByteArray(28).also { b -> b[0] = 2; b[2] = (2 shl 2).toByte(); for (k in 0..1) { b[8 + 12 * k] = (20 + 2 * k).toByte(); b[9 + 12 * k] = -3; b[10 + 12 * k] = -128; b[11 + 12 * k] = -128 } }
        val told = MtkDebug.nr(listOf(MtkNr.Record(MtkIcdLayouts.NR_DMRS, 100, off)), null)!!
        assertEquals(listOf(21.0, -3.0, null, null), ModemDebug.parse(told).carriers.single().snr)
        val first = off.copyOf().also { it[0] = 1; it[1] = (598 and 0xFF).toByte(); it[2] = ((598 shr 8) or (2 shl 2)).toByte() }
        val named = MtkDebug.nr(listOf(MtkNr.Record(MtkIcdLayouts.NR_DMRS, 100, first)), JSONArray().put(JSONObject().put("pci", 598).put("cc", 3)))!!
        assertEquals(3, ModemDebug.parse(named).carriers.single().cc)
        // "NL1 TAS Info" v10: a second antenna where one is selectable.
        val two = more.first { it.code == MtkIcdLayouts.NR_ANTENNA }.body.copyOf()
        two[14] = 0x10
        two[5] = (two[5].toInt() or 0x20).toByte()
        assertEquals(2, ModemDebug.parse(MtkDebug.nr(listOf(MtkNr.Record(MtkIcdLayouts.NR_ANTENNA, 10, two)), null)!!).carriers.single().antennas!!.size)
    }

    @Test
    fun aPciOfTwoCarriersNamesNone() {
        // Real "NL1 PDSCH DMRS Measurement" v1 (T-Mobile n41 VoNR, PCI 464): it names the cell, not the carrier, and
        // there the PCell and an SCell both had PCI 464.
        val v1 = hexToBytes("01d00500e00d000024251f2791740000")
        fun carriers(vararg cc: Int) = JSONArray(cc.map { JSONObject().put("pci", 464).put("cc", it) })
        val both = MtkDebug.nr(listOf(MtkNr.Record(MtkIcdLayouts.NR_DMRS, 100, v1)), carriers(0, 1))
        assertTrue(both == null || ModemDebug.parse(both).carriers.all { it.snr == null })
        val one = ModemDebug.parse(MtkDebug.nr(listOf(MtkNr.Record(MtkIcdLayouts.NR_DMRS, 100, v1)), carriers(0))!!).carriers.single()
        assertEquals("0 [36.0, 37.0, 31.0, 39.0]", "${one.cc} ${one.snr}")
        // Version 2 names its carrier (here 1): that one gets it, whatever the PCIs.
        val v2 = v1.copyOf().also { it[0] = 2; it[6] = (1 shl 2).toByte() }
        val named = ModemDebug.parse(MtkDebug.nr(listOf(MtkNr.Record(MtkIcdLayouts.NR_DMRS, 100, v2)), carriers(0, 1))!!).carriers.single()
        assertEquals("1 [36.0, 37.0, 31.0, 39.0]", "${named.cc} ${named.snr}")
    }

    @Test
    fun drxByItsEvents() {
        val events = lines("dimensity8400_drx.txt").map { MtkNr.record(0, hexToBytes(it))!! }
        val heard = MtkNr.Heard()
        // Uses the modem clock, not the helper's: the events arrive in one batch.
        for (e in events) heard.on(e.code, e.body, 50_000, e.timeMs)
        val drx = ModemDebug.parse(JSONObject().put("drx", heard.drx(50_000)!!)).drx!!
        // Asleep from 5454; awake 5486–5496, 5566–5775, 5806–5816 and from 5886; last event at 5896: 239 of 442 ms.
        assertEquals(54.1, drx.awake!!, 0.0)
        assertEquals(true, drx.active)
        assertEquals("10.0 200 80", "${drx.onDurationMs} ${drx.inactivityMs} ${drx.longCycleMs}")
        assertNull(drx.shortCycleMs)
        // Still awake half a second later.
        assertEquals(78.5, ModemDebug.parse(JSONObject().put("drx", heard.drx(50_500)!!)).drx!!.awake!!, 0.05)
        // Much later: only the last 5 s count.
        assertEquals(100.0, ModemDebug.parse(JSONObject().put("drx", heard.drx(60_000)!!)).drx!!.awake!!, 0.0)
        // RRC release clears it.
        heard.on(MtkIcdLayouts.NR_RRC_STATE, MtkNr.record(0, hexToBytes(lines("dimensity8400_events.txt").first()))!!.body, 60_000)
        if (heard.rrc != "CONNECTED") assertNull(heard.drx(60_000))
    }

    @Test
    fun drxAcrossTheFrameCountsEnd() {
        fun event(sfn: Long, sub: Long, active: Long?) = HashMap<String, Long>().apply {
            put("SFN", sfn); put("Subframe", sub); put("Status Valid", if (active != null) 1 else 0); put("Status", active ?: 0)
        }
        val drx = MtkDebug.Drx()
        drx.on(event(1020, 0, 1), 0, 1_000)
        // 1020.0 to 6.0 wraps the SFN: 100 ms by frames, 90 by the clock.
        drx.on(event(6, 0, 0), 0, 1_090)
        drx.on(event(56, 0, 1), 0, 1_600)
        // Another cell's frame numbers: use the clock.
        drx.on(event(900, 0, 0), 0, 1_700)
        val told = drx.json(0)!!
        // Awake 100 ms, asleep 500, awake 100.
        assertEquals(28.6, told.getDouble("awake"), 0.05)
        assertEquals(false, told.getBoolean("active"))
    }

    private val layout = MtkLayout.parse(
        """
        #OTA_INFO
        #MSG_INFO
        MSG_ID_EM_IMC_REG_INFO_IND(17472), is_emergency_type_valid, 68, 1
        MSG_ID_EM_IMC_REG_INFO_IND(17472), emergency_type, 72, 4
        MSG_ID_EM_IMC_REG_INFO_IND(17472), is_reg_state_valid, 76, 1
        MSG_ID_EM_IMC_REG_INFO_IND(17472), reg_state, 80, 4
        MSG_ID_EM_IMC_REG_INFO_IND(17472), private_uid[0], 85, 1
        MSG_ID_EM_IMC_REG_INFO_IND(17472), is_reg_expires_valid, 1144, 1
        MSG_ID_EM_IMC_REG_INFO_IND(17472), reg_expires, 1148, 4
        MSG_ID_EM_IMC_PCSCF_INFO_IND(17477), is_pcscf_ip_addr_valid, 76, 1
        MSG_ID_EM_IMC_PCSCF_INFO_IND(17477), pcscf_ip_addr[0], 77, 1
        """.trimIndent().lineSequence(),
    )

    private fun registration(state: Int, expires: Int? = null) = ByteArray(1564).also { b ->
        b[0] = 0x13; b[76] = 1; b[80] = state.toByte()
        "someone@example.org".toByteArray().copyInto(b, 85)
        if (expires != null) { b[1144] = 1; b[1148] = expires.toByte(); b[1149] = (expires shr 8).toByte() }
    }

    @Test
    fun imsRegistration() {
        val message = layout.message(17472)!!
        val ims = MtkDebug.Ims()
        assertNull(ims.json(0))
        ims.on(message, registration(3), 1_000)
        assertEquals("Registering", ims.json(1_000)!!.getString("state"))
        ims.on(message, registration(6), 2_000)
        ims.on(message, registration(1, 7150), 3_000)
        val proxy = ByteArray(148).also { b -> b[0] = 0x13; b[76] = 1; "2001:db8:0:1:0:0:0:1c".toByteArray().copyInto(b, 77) }
        ims.on(layout.message(17477)!!, proxy, 3_000)
        val told = ModemDebug.parse(JSONObject().put("ims", ims.json(63_000)!!)).ims!!
        assertEquals("Registered 7090 2001:db8:0:1:0:0:0:1c", "${told.state} ${told.leftSeconds} ${told.proxy}")
        // An older message read later changes nothing; an emergency registration is tracked separately.
        ims.on(message, registration(5), 2_500)
        ims.on(message, registration(5).also { it[68] = 1; it[72] = 1 }, 9_000)
        assertEquals("Registered", ims.json(9_000)!!.getString("state"))
        ims.on(message, registration(4), 10_000)
        // State and proxy, but not the user identity.
        val last = ims.json(10_000)!!
        assertEquals("Deregistering", last.getString("state"))
        assertEquals(false, last.has("left"))
        assertEquals(false, "someone" in last.toString())
    }

    @Test
    fun inTheReadingAndInALog() {
        val cell = RadioCell(rat = Rat.NR, role = CellRole.PRIMARY, pci = 598, arfcn = 372750)
        val reading = Reading.Cells(RadioSnapshot(SourceKind.MEDIATEK, 0, listOf(SimRadio(1, 0, "SIM", NetworkMode.entries.first(), listOf(cell)))))
        val heard = MtkNr.Heard().also { h -> for (e in lines("dimensity8400_drx.txt")) MtkNr.record(0, hexToBytes(e))!!.let { h.on(it.code, it.body, 1_000, it.timeMs) } }
        val ims = MtkDebug.Ims().also { it.on(layout.message(17472)!!, registration(1, 3600), 1_000) }
        val proxy = ByteArray(148).also { b -> b[76] = 1; "192.0.2.1".toByteArray().copyInto(b, 77) }
        ims.on(layout.message(17477)!!, proxy, 1_000)
        val told = MediatekSource.withRecords(reading, nr + more, heard = mapOf(1 to heard), ims = mapOf(1 to ims), now = 1_000)
        val diag = told.snapshot.sims.single().diag!!
        val debug = diag.debug!!
        assertEquals(2, debug.carriers.size)
        assertNotNull(debug.drx!!.awake)
        assertEquals("Registered", debug.ims!!.state)
        assertEquals("192.0.2.1", debug.ims!!.proxy)
        // A log keeps everything; an anonymous one drops the proxy address.
        assertEquals(diag, DiagStats.parse(JSONObject(told.stats.values.single())))
        val nameless = DiagStats.parse(diag.toJson()).debug!!
        assertEquals(debug.copy(ims = debug.ims!!.copy(proxy = null)), nameless)
        // In idle, with nothing reported, debug is an empty ModemDebug rather than null.
        val quiet = MediatekSource.withRecords(reading, nr.filter { it.code == MtkNrLayouts.SERVING }, now = 1_000).snapshot.sims.single().diag!!
        assertEquals(ModemDebug(), quiet.debug)
        assertEquals(quiet, DiagStats.parse(quiet.toJson()))
    }
}
