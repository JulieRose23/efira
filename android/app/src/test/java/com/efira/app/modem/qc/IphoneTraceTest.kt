package com.efira.app.modem.qc

import com.efira.app.modem.CellRole
import com.efira.app.modem.LteCellId
import com.efira.app.modem.ModemProcessor
import com.efira.app.modem.NetworkMode
import com.efira.app.modem.Rat
import com.efira.app.modem.Reading
import com.efira.app.modem.asn1.MessageDecoder
import com.efira.app.modem.log.LogMeta
import com.efira.app.modem.log.ModemSession
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * An iPhone's baseband trace turned into a modem log. Real rounds: the first 3 s efira-qdss extracted from an iPhone
 * sysdiagnose (Telekom.de NSA, B3 + B3 + B20 with n78; signalling omitted from the file), plus its single
 * serving cell info log (B0C2), which came at the end.
 */
class IphoneTraceTest {
    private val lines = javaClass.getResourceAsStream("/modem/iphone/trace-rounds.txt")!!.bufferedReader().readLines().filter { it.isNotBlank() }
    private val decoder = MessageDecoder { File("src/main/assets", it).inputStream() }

    @Test
    fun theServingCellInfoNamesTheCellAsTheIphonesFieldTestDid() {
        val payload = hexToBytes("03ad0114050000644b00006464002d9a01da0503000000060102010000")
        val (cell, named) = IphoneTrace.servingCellInfo(payload)!!
        assertEquals(LteCellId(1300, 429), cell)
        assertEquals(26881280L, named.cellId)
        assertEquals(1498, named.tac)
        assertEquals(NasPlmn("262", "01"), named.network)
        assertEquals(20.0, named.bandwidthMhz!!, 0.0)
        // Versions 1 and 2 keep the EARFCNs in 16 bits; 1 says nothing of the MNC's digits, so no network when < 100.
        val two = IphoneTrace.servingCellInfo(hexToBytes("02ad011405644b6464002d9a01da05030000000601020100" + "00"))!!
        assertEquals(LteCellId(1300, 429), two.first)
        assertEquals(26881280L, two.second.cellId)
        assertEquals(1498, two.second.tac)
        assertEquals(NasPlmn("262", "01"), two.second.network)
        assertEquals(20.0, two.second.bandwidthMhz!!, 0.0)
        val one = IphoneTrace.servingCellInfo(hexToBytes("01ad011405644b6464002d9a01da050300000006010100" + "00"))!!
        assertEquals(LteCellId(1300, 429), one.first)
        assertEquals(26881280L, one.second.cellId)
        assertEquals(1498, one.second.tac)
        assertNull(one.second.network)
        // A version not known, or one cut short: nothing.
        assertNull(IphoneTrace.servingCellInfo(byteArrayOf(4) + payload.copyOfRange(1, payload.size)))
        assertNull(IphoneTrace.servingCellInfo(payload.copyOfRange(0, 27)))
    }

    @Test
    fun theCellsAreTheDiagnosticsOwnWithTheIdentityTheTraceNamesLater() {
        val named = IphoneTrace.identities(lines).at(1796737913000L)
        val first = lines.first { it.startsWith("S 1 ") }.split(' ', limit = 4)[3]
        val sim = IphoneTrace.sim(0, DiagStats.parse(JSONObject(first)), named)!!
        assertEquals(NetworkMode.NR_NSA, sim.mode)
        val primary = sim.primary!!
        assertEquals(Rat.LTE, primary.rat)
        assertEquals(1300, primary.arfcn)
        assertEquals(429, primary.pci)
        assertEquals(3, primary.band)
        // Identified by the B0C2 that came 14 s later: the same cell throughout.
        assertEquals(26881280L, primary.cellId)
        assertEquals(1498, primary.tac)
        assertEquals("262", primary.mcc)
        assertEquals("01", primary.mnc)
        assertEquals(20_000, primary.bandwidthKhz)
        val leg = sim.secondary.single { it.rat == Rat.NR }
        assertEquals(641760, leg.arfcn)
        assertEquals(748, leg.pci)
        // 641760 is both n77 and n78: the band is the modem's (B825).
        assertEquals(78, leg.band)
        assertEquals(90_000, leg.bandwidthKhz)
        assertTrue(sim.secondary.any { it.rat == Rat.LTE && it.arfcn == 1444 && it.pci == 386 })
        assertTrue(sim.neighbours.any { it.rat == Rat.NR })
        assertTrue(sim.neighbours.any { it.rat == Rat.LTE && it.pci == 369 })
        // SIM 2 had no carrier: no SIM.
        val second = lines.first { it.startsWith("S 2 ") }.split(' ', limit = 4)[3]
        assertNull(IphoneTrace.sim(1, DiagStats.parse(JSONObject(second)), named))
    }

    @Test
    fun theLogReadsBackWithTheCarriersAndTheirWidths() {
        val file = File(Files.createTempDirectory("iphone").toFile().apply { deleteOnExit() }, "iphone.mlog")
        val meta = LogMeta(1796737913000L, "", "Apple iPhone 17 Pro Max", 0, "GMT+01:00", chip = "Qualcomm (M25)", baseband = "2.20.04")
        assertEquals(3, IphoneTrace.write(lines, file, meta, ModemProcessor(decoder)))
        val loaded = ModemSession.load(file, decoder)
        val reading = loaded.view(1796737914000L).reading as Reading.Cells
        val sim = reading.snapshot.sims.single()
        assertEquals(0, sim.slot)
        assertEquals(CellRole.PRIMARY, sim.cells.first().role)
        // The statistics carry the PCell's width too (the helper names none without B184), for the CA matrix.
        val pcell = sim.diag!!.carriers.first { it.slot == 0 }
        assertEquals(20.0, pcell.bandwidthMhz!!, 0.0)
        assertEquals(3, sim.diag!!.carriers.size)
    }

    @Test
    fun aTracksFixesAreTheLogsPlacesOverItsReadingsOnly() {
        // GPX fixes (P lines): the last one before the first reading and those up to the last reading become the log's
        // places; an older one, one from the morning, one off the Earth, one at 0, 0 (a tracker without a fix) and one
        // after the last reading don't.
        val file = File(Files.createTempDirectory("iphone").toFile().apply { deleteOnExit() }, "iphone.mlog")
        val meta = LogMeta(1796737913000L, "", "Apple iPhone 17 Pro Max", 0, "GMT+01:00", chip = "Qualcomm (M25)", baseband = "2.20.04")
        val fixes = listOf(
            "P 1796700000000 50.1 8.6",
            "P 1796737900000 50.110000 8.680000",
            "P 1796737912000 50.110100 8.680200",
            "P 1796737914500 50.110200 8.680400",
            "P 1796737915000 95.0 8.68",
            "P 1796737914800 0 0",
            "P 1796737930000 50.110300 8.680600",
        )
        assertEquals(null, IphoneTrace.place("P 1796737915000 95.0 8.68"))
        IphoneTrace.write(lines + fixes, file, meta, ModemProcessor(decoder))
        val places = ModemSession.load(file, decoder).placesUpTo()
        assertEquals(listOf(1796737912000L, 1796737914500L), places.map { it.at })
        assertEquals(50.1102, places.last().value.lat, 1e-9)
        assertEquals(8.6804, places.last().value.lon, 1e-9)
    }

    @Test
    fun theSystemLogsQmiNamesTheWidthsATraceOfSecondsLeavesOut() {
        // A trace with neither B0C2 nor SIB1 gives its carriers no widths. Apple's
        // 0x5556 in the system log gives them: PCell 100 RBs, the two SCells 50 each.
        val qmi = javaClass.getResourceAsStream("/modem/iphone/qmi-rounds.txt")!!.bufferedReader().readLines().filter { it.isNotBlank() }
        val named = IphoneTrace.identities(qmi).at(1796737614220L)
        assertEquals(20.0, named[LteCellId(1300, 429)]!!.bandwidthMhz!!, 0.0)
        assertEquals(26881280L, named[LteCellId(1300, 429)]!!.cellId)
        assertEquals(NasPlmn("262", "01"), named[LteCellId(1300, 429)]!!.network)
        assertEquals(10.0, named[LteCellId(1444, 386)]!!.bandwidthMhz!!, 0.0)
        assertEquals(10.0, named[LteCellId(6400, 55)]!!.bandwidthMhz!!, 0.0)
        val stats = JSONObject(IphoneTrace.withWidths(
            """{"carriers":[{"slot":0,"earfcn":1300,"pci":429},{"slot":1,"earfcn":1444,"pci":386}],"nr":[{"cc":0,"pci":748,"arfcn":641760,"bw":90}]}""",
            named,
        ))
        assertEquals(20.0, stats.getJSONArray("carriers").getJSONObject(0).getDouble("bw"), 0.0)
        assertEquals(10.0, stats.getJSONArray("carriers").getJSONObject(1).getDouble("bw"), 0.0)
        // No NR band is picked for the helper's carrier.
        assertFalse(stats.getJSONArray("nr").getJSONObject(0).has("band"))
    }

    @Test
    fun aChannelAndPciThatComeBackAsAnotherCellAreNamedByTheNearestInTime() {
        val id = LteCellId(1300, 47)
        fun cell(cellId: Long?, mhz: Double? = null) = IphoneTrace.Named(cellId, 1496, NasPlmn("262", "01"), mhz)
        val names = IphoneTrace.Names<LteCellId>()
        names.put(id, 100_000, cell(1))
        // One identity: all through. The same cell again brings only what is missing.
        names.put(id, 130_000, cell(1, 20.0))
        assertEquals(1L, names.at(0)[id]!!.cellId)
        assertEquals(20.0, names.at(900_000)[id]!!.bandwidthMhz!!, 0.0)
        names.put(id, 1_780_000, cell(2))
        assertEquals(1L, names.at(120_000)[id]!!.cellId)
        assertEquals(1L, names.at(600_000)[id]!!.cellId)
        // A handover's reading comes before the new cell's SIB1.
        assertEquals(2L, names.at(1_779_000)[id]!!.cellId)
        assertEquals(2L, names.at(3_000_000)[id]!!.cellId)
        // A width alone (Apple's for an SCell) is the last one's, not another cell.
        names.put(id, 1_790_000, IphoneTrace.Named(null, null, null, 15.0))
        assertEquals(2L, names.at(1_790_000)[id]!!.cellId)
        assertEquals(15.0, names.at(1_790_000)[id]!!.bandwidthMhz!!, 0.0)
        assertNull(names.at(0)[LteCellId(1300, 48)])
    }

    @Test
    fun onlyTheTechnologyThatServesIsKeptFromTheHeldOnes() {
        fun json(mode: String?, rsrp: String?, pcell: Boolean = true) =
            """{"ms":1000${mode?.let { ",\"nr_mode\":\"$it\"" }.orEmpty()},"carriers":[{"slot":0,"earfcn":1300,"pci":47${rsrp?.let { ",\"rsrp\":$it" }.orEmpty()}}],""" +
                """"nr":[{"cc":0,"pcell":$pcell,"pci":820,"arfcn":641760}]}"""
        fun left(json: String) = JSONObject(IphoneTrace.served(json)).let { it.getJSONArray("carriers").length() to it.getJSONArray("nr").length() }
        assertEquals(0 to 1, left(json("SA", "-75.0")))
        assertEquals(1 to 0, left(json("left", "-95.9")))
        assertEquals(1 to 1, left(json("NSA", null)))
        // A helper that does not say: a measured LTE carrier is an anchor, one without a level is not.
        assertEquals(1 to 1, left(json(null, "-75.0")))
        assertEquals(0 to 1, left(json(null, null)))
        assertEquals(1 to 1, left(json(null, null, pcell = false)))
        // No NR carrier heard for a while: LTE as last configured does not serve in its place, LTE measured may.
        fun quiet(rsrp: String?) = left(json("SA", rsrp).replace(Regex("\"nr\":\\[.*]"), "\"nr\":[]"))
        assertEquals(0 to 0, quiet(null))
        assertEquals(1 to 0, quiet("-75.0"))
    }

    @Test
    fun lteLeftFor3gIsNotKept() {
        fun json(rsrp: String?, cells: String, nr: String = "") =
            """{"ms":1000,"carriers":[{"slot":0,"earfcn":6300,"pci":103,"state":2${rsrp?.let { ",\"rsrp\":$it" }.orEmpty()}}],"nr":[$nr],"wcdma":{"cell":{"dl":3086,"psc":322},"cells":[$cells]}}"""
        fun left(json: String) = JSONObject(IphoneTrace.served(json)).getJSONArray("carriers").length()
        assertEquals(0, left(json(null, "[3086,20,null,null,2],[3086,322,-34.0,-4.2,0]")))
        // LTE measured still, a 3G neighbour alone, a 3G cell without a level, an NR leg.
        assertEquals(1, left(json("-97.5", "[3086,322,-34.0,-4.2,0]")))
        assertEquals(1, left(json(null, "[3086,387,-55.0,-24.3,3]")))
        assertEquals(1, left(json(null, "[3086,322,null,null,0]")))
        assertEquals(1, left(json(null, "[3086,322,-34.0,-4.2,0]", """{"cc":0,"pcell":false,"pci":820,"arfcn":641760}""")))
    }

    @Test
    fun lteAsLastConfiguredDoesNotServeADeregisteredModem() {
        fun left(rsrp: String, emm: Int) = JSONObject(IphoneTrace.served("""{"ms":1000,"carriers":[{"slot":0,"earfcn":6300,"pci":501,"state":2$rsrp}],"nas":{"emm":$emm}}"""))
            .getJSONArray("carriers").length()
        assertEquals(0, left("", 1))
        assertEquals(1, left("", 3))
        assertEquals(1, left(",\"rsrp\":-97.5", 1))
        // Attaching: sent on before it is measured.
        assertEquals(1, left(",\"tb\":0,\"ul_rbs\":3.0", 1))
        assertEquals(1, left(",\"tb\":2", 1))
    }

    @Test
    fun anSaTraceNamesItsCellByTheSystemLogsQmi() {
        // From the SA archive: the modem's n1 cell with its levels; network, TAC and identity from the system log.
        val sa = javaClass.getResourceAsStream("/modem/iphone/sa.txt")!!.bufferedReader().readLines().filter { it.isNotBlank() }
        val nrNamed = IphoneTrace.nrIdentities(sa).at(0)
        val round = sa.first { it.startsWith("S ") }.split(' ', limit = 4)[3]
        val sim = IphoneTrace.sim(0, DiagStats.parse(JSONObject(IphoneTrace.withWidths(round, emptyMap()))), emptyMap(), nrNamed)!!
        assertEquals(NetworkMode.NR_SA, sim.mode)
        val cell = sim.primary!!
        assertEquals(Rat.NR, cell.rat)
        assertEquals(431070, cell.arfcn)
        assertEquals(85, cell.pci)
        // 431070 is n1, n65 and n66, and the helper names no band: none.
        assertNull(cell.band)
        assertEquals(20_000, cell.bandwidthKhz)
        assertEquals(31021, cell.tac)
        assertEquals(21252260864L, cell.cellId)
        assertEquals("262", cell.mcc)
        assertEquals("01", cell.mnc)
        assertEquals(-100.5, cell.rsrp!!, 0.0)
    }

    @Test
    fun iosSipDumpIsReadAsTheModemsSipLog() {
        // A T line: an INVITE sent by iOS's IMS (dump lines joined by CRLF), as the modem's 0x156E version 1.
        val text = "INVITE sip:0800@ims.example.org;user=phone SIP/2.0\r\nCall-ID: abc@example\r\nCSeq: 1 INVITE\r\n\r\n" +
            "v=0\r\nm=audio 50000 RTP/AVP 104\r\na=rtpmap:104 AMR-WB/16000"
        val hex = text.toByteArray().joinToString("") { "%02x".format(it) }
        val raw = IphoneTrace.sip("T 1 1796760058544 1 $hex", 7L)!!
        assertEquals(L3.IMS_SIP, raw.code)
        assertEquals(1796760058544L, raw.at)
        val message = L3.parse(raw.number, raw.at, raw.sim, raw.code, raw.payload)!!
        assertEquals("INVITE", message.name)
        assertEquals(true, message.uplink)
        assertEquals(text, String(message.pdu))
        // Towards the phone, and a line that isn't a SIP message.
        assertEquals(false, L3.parse(7L, 1L, 1, L3.IMS_SIP, IphoneTrace.sip("T 1 5 0 $hex", 7L)!!.payload)!!.uplink)
        assertNull(IphoneTrace.sip("T 1 0 1 $hex", 7L))
        assertNull(IphoneTrace.sip("T 3 5 1 $hex", 7L))
    }

    @Test
    fun gluedArchivesHaveATraceWindowEachAndQmiBetweenThem() {
        // Two sysdiagnoses an hour apart: two windows. A QMI reading between them stays; one inside a window goes.
        val windows = IphoneTrace.windows(listOf(1_000L, 2_000L, 3_000L, 3_601_000L, 3_602_000L))
        assertEquals(listOf(1_000L..3_000L, 3_601_000L..3_602_000L), windows)
        assertEquals(emptyList<LongRange>(), IphoneTrace.windows(emptyList()))
    }

    @Test
    fun theSystemLogsQmiReadsBeforeTheTraceWithoutTheModemsFigures() {
        // The QMI of 14:46:54 and 14:47:00 (IphoneQmiTest's), then the trace of 14:51:53: five readings in time order.
        val qmi = javaClass.getResourceAsStream("/modem/iphone/qmi-rounds.txt")!!.bufferedReader().readLines().filter { it.isNotBlank() }
        val file = File(Files.createTempDirectory("iphone").toFile().apply { deleteOnExit() }, "both.mlog")
        val meta = LogMeta(1796737614220L, "", "Apple iPhone 17 Pro Max", 0, "GMT+01:00")
        assertEquals(5, IphoneTrace.write(qmi + lines, file, meta, ModemProcessor(decoder)))
        val loaded = ModemSession.load(file, decoder)
        val early = (loaded.view(1796737614999L).reading as Reading.Cells).snapshot.sims.single()
        assertEquals(1300, early.primary!!.arfcn)
        assertEquals(26881280L, early.primary!!.cellId)
        assertNull(early.diag)
        val traced = (loaded.view(1796737914000L).reading as Reading.Cells).snapshot.sims.single()
        assertEquals(3, traced.diag!!.carriers.size)
    }

    @Test
    fun aGsmSimIsTheCellTheModemSelectedWithTheCellsAroundIt() {
        val stats = DiagStats.parse(
            JSONObject(
                """{"ms":1000,"carriers":[],"nr":[],"gsm":{"v":1,"ci":12.5,"resel":[[17,40,30,30],[20,30,20,20]],""" +
                    """"cell":[17,29,"262","01",4660,22136,900],"around":[[20,-80.5,44,900],[700,-101.0,-1,1800],[17,-70.0,29,900]]}}""",
            ),
        )
        val sim = IphoneTrace.sim(0, stats, emptyMap())!!
        assertEquals(NetworkMode.GSM, sim.mode)
        val serving = sim.primary!!
        assertEquals(Rat.GSM, serving.rat)
        assertEquals(17, serving.arfcn)
        assertEquals(29, serving.pci)
        assertEquals("262", serving.mcc)
        assertEquals("01", serving.mnc)
        assertEquals(4660, serving.tac)
        assertEquals(22136L, serving.cellId)
        assertEquals(900, serving.band)
        // RxLev 40 of the reselection values.
        assertEquals(-70.0, serving.rssi!!, 1e-9)
        assertEquals(listOf(20, 700), sim.neighbours.map { it.arfcn })
        assertEquals(listOf(44, null), sim.neighbours.map { it.pci })
        assertEquals(listOf(-80.5, -101.0), sim.neighbours.map { it.rssi })
        assertEquals(listOf(900, 1800), sim.neighbours.map { it.band })
    }

    @Test
    fun aGsmCellOnAnotherArfcnDoesNotNameTheServingOne() {
        // The modem's last selected cell is from before a reselection to ARFCN 20: that cell stays unnamed.
        val stats = DiagStats.parse(
            JSONObject("""{"ms":1000,"carriers":[],"nr":[],"gsm":{"v":1,"resel":[[20,33,20,20],[17,30,15,15]],"cell":[17,29,"262","01",4660,22136,900]}}"""),
        )
        val sim = IphoneTrace.sim(0, stats, emptyMap())!!
        assertEquals(20, sim.primary!!.arfcn)
        assertNull(sim.primary!!.cellId)
        assertNull(sim.primary!!.pci)
        assertEquals(-77.0, sim.primary!!.rssi!!, 1e-9)
        assertEquals(17, sim.neighbours.single().arfcn)
        assertEquals(-80.0, sim.neighbours.single().rssi!!, 1e-9)
    }

    @Test
    fun cdmaAndEvdoServeTogetherInHybridMode() {
        val stats = DiagStats.parse(
            JSONObject(
                """{"ms":1000,"carriers":[],"nr":[],"cdma":{"band":0,"ch":283,"pn":168,"rssi":-79.5,"ecio":-6.5,""" +
                    """"pilots":[[168,-6.5,0],[72,-9.0,0],[300,-14.0,2]]},""" +
                    """"evdo":{"band":0,"ch":283,"pn":168,"rssi":-80.0,"ecio":-5.0,"sinr":7.5,"pilots":[[168,-5.0,0]]}}""",
            ),
        )
        val sim = IphoneTrace.sim(0, stats, emptyMap())!!
        assertEquals(NetworkMode.EVDO, sim.mode)
        val oneX = sim.cells.single { it.rat == Rat.CDMA && it.role == CellRole.PRIMARY }
        assertEquals(168, oneX.pci)
        assertEquals(283, oneX.arfcn)
        assertEquals(0, oneX.band)
        assertEquals(-79.5, oneX.rssi!!, 1e-9)
        assertEquals(-6.5, oneX.rsrq!!, 1e-9)
        assertEquals(72, sim.cells.single { it.rat == Rat.CDMA && it.role == CellRole.SECONDARY }.pci)
        assertEquals(300, sim.cells.single { it.rat == Rat.CDMA && it.role == CellRole.NEIGHBOUR }.pci)
        val evdo = sim.cells.single { it.rat == Rat.EVDO }
        assertEquals(CellRole.PRIMARY, evdo.role)
        assertEquals(7.5, evdo.sinr!!, 1e-9)
        // 1x alone.
        val oneXOnly = IphoneTrace.sim(0, DiagStats.parse(JSONObject("""{"ms":1000,"carriers":[],"cdma":{"ch":283,"pilots":[[168,-6.5,0]]}}""")), emptyMap())!!
        assertEquals(NetworkMode.CDMA, oneXOnly.mode)
        assertEquals(168, oneXOnly.primary!!.pci)
    }

    @Test
    fun anOlderTdscdmaObjectMakesNoSim() {
        val stats = DiagStats.parse(
            JSONObject(
                """{"ms":1000,"carriers":[],"nr":[],"tdscdma":{"uarfcn":10088,"cpi":45,"cid":123456,"rscp":-78.0,""" +
                    """"cells":[[10088,45,-78.0,0],[10088,46,-90.0,1],[10055,12,-95.0,2]]}}""",
            ),
        )
        assertEquals(DiagStats.parse(JSONObject("""{"ms":1000,"carriers":[],"nr":[]}""")), stats)
        assertNull(IphoneTrace.sim(0, stats, emptyMap()))
    }

    @Test
    fun aSimWithoutAnyCellIsNoReading() {
        assertNull(IphoneTrace.sim(0, DiagStats.parse(JSONObject("""{"ms":1000,"carriers":[],"nr":[]}""")), emptyMap()))
    }

    @Test
    fun buildsWcdmaSimFromDiagnostics() {
        val stats = DiagStats.parse(
            JSONObject(
                """{"ms":1000,"carriers":[],"nr":[],"wcdma":{"rrc":"CELL_DCH","rssi":-85.8,"rssi_c1":-83.1,""" +
                    """"cell":{"dl":10687,"ul":9737,"psc":34,"cid":1048577,"lac":4098,"rac":3,"mcc":"424","mnc":"03"},""" +
                    """"cells":[[10687,34,-91.2,-7.3,0],[10662,34,-86.4,-5.7,1],[10687,227,-110.0,-25.8,2]],""" +
                    """"hsdpa":{"mbps":12.3,"mbps_sched":13.1,"cqi":23.4,"dc":true,"cat":24}}}""",
            ),
        )
        val sim = IphoneTrace.sim(0, stats, emptyMap())!!
        assertEquals(com.efira.app.modem.NetworkMode.WCDMA, sim.mode)
        assertEquals(10687, sim.primary!!.arfcn)
        assertEquals(34, sim.primary!!.pci)
        assertEquals(1048577L, sim.primary!!.cellId)
        assertEquals(4098, sim.primary!!.tac)
        assertEquals("424", sim.primary!!.mcc)
        assertEquals("03", sim.primary!!.mnc)
        assertEquals(-91.2, sim.primary!!.rsrp!!, 1e-9)
        assertEquals(-7.3, sim.primary!!.rsrq!!, 1e-9)
        assertEquals(-85.8, sim.primary!!.rssi!!, 1e-9)
        assertEquals(23, sim.primary!!.cqi)
        assertEquals(1, sim.secondary.size)
        assertEquals(10662, sim.secondary.single().arfcn)
        assertEquals(-83.1, sim.secondary.single().rssi!!, 1e-9)
        assertEquals(1, sim.neighbours.size)
        assertEquals(227, sim.neighbours.single().pci)
    }
}
