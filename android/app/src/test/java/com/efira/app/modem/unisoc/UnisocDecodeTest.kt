package com.efira.app.modem.unisoc

import com.efira.app.modem.CellRole
import com.efira.app.modem.NetworkMode
import com.efira.app.modem.RadioCell
import com.efira.app.modem.RadioSnapshot
import com.efira.app.modem.Rat
import com.efira.app.modem.Reading
import com.efira.app.modem.SimRadio
import com.efira.app.modem.SourceKind
import com.efira.app.modem.qc.DiagStats
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `AT+SPENGMD` replies are read by fixed field positions; these replies follow them. The three LTE replies are real
 * samples, verbatim in every field read; only fields 9 to 11 (unread here; 10 and 11 are a network's eNB and cell
 * identity) are zeroed. Hand-built replies say which positions they follow.
 */
class UnisocDecodeTest {
    private val vendorLte1 = "\r\n3,0-1650,0-431,0--9077,0--482,0--12800,0-0,0-5,0-0,0-0,0-0,0-0,0\r\nOK\r\n"
    private val vendorLte2 = "\r\n40,0-38950,0-384,0--10804,0--777,0--12400,0-1,0-5,0-0,0-0,0-0,0-0,0-0,0-0,0\r\nOK\r\n"
    private val vendorLte3 = "\r\n3,0-1650,0-442,0--9542,0--736,0--12800,0-0,0-5,0-0,0-0,0-0,0-0,0-0,0-0,0\r\nOK\r\n"

    /** NR on the same positions: SINR is field 15; field 5 holds something else, field 7 a width of unknown unit. */
    private val nrReply = "78-633984-496--8600--900-1234-1-100-0-0-0-0-0-0-0-1250-0-0-0-0\r\nOK\r\n"

    /** Four LTE neighbours, one per field: EARFCN, PCI, RSRP, RSRQ, then two unread values. */
    private val neighbours = "1650,211,-9500,-800,0,0-1850,300,-10000,-1200,0,0-6300,12,-10500,-1300,0,0-1650,57,-11000,-1500,0,0\r\nOK\r\n"

    @Test
    fun splitsDashFieldsPreservingNegatives() {
        val fields = UnisocDecode.splitDashFields("41,0-39990,0-408,0--9356,0--693,0--12600,0")
        assertEquals(listOf("41,0", "39990,0", "408,0", "-9356,0", "-693,0", "-12600,0"), fields)
        assertEquals(
            listOf("3,0", "1650,0", "431,0", "-9077,0", "-482,0", "-12800,0", "0,0", "5,0", "0,0", "0,0", "0,0", "0,0"),
            UnisocDecode.splitDashFields(vendorLte1.trim().lines().first()),
        )
    }

    @Test
    fun readsTheVendorLteRepliesAtTheVendorPositions() {
        val one = UnisocDecode.parseLteServing(vendorLte1).single()
        assertEquals(UnisocDecode.LteCarrier(3, 1650, 431, -90.8, -4.8, 20.0), one)
        val two = UnisocDecode.parseLteServing(vendorLte2).single()
        assertEquals(UnisocDecode.LteCarrier(40, 38950, 384, -108.0, -7.8, 20.0), two)
        val three = UnisocDecode.parseLteServing(vendorLte3).single()
        assertEquals(-95.4, three.rsrp!!, 0.001)
        assertEquals(-7.4, three.rsrq!!, 0.001)
        assertEquals(20.0, three.bandwidthMhz!!, 0.001)

        // A five-field sample: no bandwidth.
        assertEquals(UnisocDecode.LteCarrier(1, 300, 211, -117.5, -6.5, null), UnisocDecode.parseLteServing("1-300-211--11747--654\r\nOK").single())
    }

    @Test
    fun readsCarriersAndDropsOnesWhoseBandTheChannelCannotBeOn() {
        // Hand-built on the vendor positions: PCell B3, SCell B7 at 10 MHz.
        val ca = UnisocDecode.parseLteServing("+SPENGMD: 3,7-1650,3100-431,77--9077,-9800--482,-1100--12800,0-0,0-5,3-0,0\r\nOK")
        assertEquals(listOf(UnisocDecode.LteCarrier(3, 1650, 431, -90.8, -4.8, 20.0), UnisocDecode.LteCarrier(7, 3100, 77, -98.0, -11.0, 10.0)), ca)
        // Band 20 for a band 7 channel: another layout, the carrier is dropped.
        assertEquals(listOf(1650), UnisocDecode.parseLteServing("3,20-1650,3100-431,77--9077,-9800--482,-1100--12800,0-0,0-5,3-0,0").map { it.earfcn })
        // A cell camped on as an overlapping band (B38 channel as B41) is kept.
        assertEquals(41, UnisocDecode.parseLteServing("41-38000-100--9000--900").single().band)
        // Levels outside what 3GPP reports, and a bandwidth code of none.
        val odd = UnisocDecode.parseLteServing("3-1650-431-0--9999-0-0-255").single()
        assertNull(odd.rsrp)
        assertNull(odd.rsrq)
        assertNull(odd.bandwidthMhz)
        // Fewer than five fields: nothing.
        assertTrue(UnisocDecode.parseLteServing("3-1650-431--9077").isEmpty())
    }

    @Test
    fun readsNrSinrFromField15Only() {
        val nr = UnisocDecode.parseNrServing(nrReply)!!
        assertEquals(UnisocDecode.NrCarrier(78, 633984, 496, -86.0, -9.0, 12.5), nr)
        // Without field 15, no SINR.
        assertNull(UnisocDecode.parseNrServing("78-633984-496--8600--900-1234-1-100")!!.sinr)
        assertNull(UnisocDecode.parseNrServing("0-0-0-0-0-0-0-0-0-0-0-0-0-0-0-0\r\nOK"))
        assertNull(UnisocDecode.parseNrServing("41-633984-496--8600--900-1234-1-100-0-0-0-0-0-0-0-1250"))
    }

    @Test
    fun readsOneNeighbourPerField() {
        val cells = UnisocDecode.parseLteNeighbors(neighbours)
        assertEquals(listOf(1650 to 211, 1850 to 300, 6300 to 12, 1650 to 57), cells.map { it.arfcn to it.pci })
        assertEquals(listOf(3, 3, 20, 3), cells.map { it.band })
        assertEquals(listOf(-95.0, -100.0, -105.0, -110.0), cells.map { it.rsrp })
        assertEquals(listOf(-8.0, -12.0, -13.0, -15.0), cells.map { it.rsrq })
        assertTrue(cells.all { it.role == CellRole.NEIGHBOUR && it.rat == Rat.LTE })
        assertTrue(UnisocDecode.parseLteNeighbors("OK").isEmpty())
    }

    @Test
    fun readsGsmRxLevelFromField4() {
        // Vendor positions: ARFCN, BSIC, cell identity, interference, RX level.
        assertEquals(UnisocDecode.GsmServing(62, 21, -75.0), UnisocDecode.parseGsmServing("62-21-12345-3-35\r\nOK"))
        assertEquals(-75.0, UnisocDecode.parseGsmServing("62-21-40-3-35")!!.rxDbm!!, 0.001)
        assertEquals(UnisocDecode.GsmServing(62, 21, null), UnisocDecode.parseGsmServing("62-21-40"))
    }

    private fun androidLte(pci: Int, arfcn: Int, vararg more: SimRadio, mode: NetworkMode = NetworkMode.LTE) = Reading.Cells(
        RadioSnapshot(
            SourceKind.ANDROID, 1_000L,
            listOf(
                SimRadio(
                    1, 0, "Operator", mode,
                    listOf(RadioCell(Rat.LTE, CellRole.PRIMARY, mcc = "255", mnc = "03", tac = 1234, cellId = 556677L, pci = pci, arfcn = arfcn, timingAdvance = 5)),
                ),
            ) + more,
        ),
    )

    @Test
    fun overlaysTheModemsCellWhereItIsAndroidsAndRoundTripsDiagStats() {
        val lte = UnisocDecode.parseLteServing("3,7-1650,3100-431,77--9077,-9800--482,-1100--12800,0-0,0-5,3-0,0")
        // Android says NSA but names no leg yet: the modem's is added.
        val merged = UnisocDecode.merge(androidLte(431, 1650, mode = NetworkMode.NR_NSA), lte = lte, nr = UnisocDecode.parseNrServing(nrReply), lteNeighbors = UnisocDecode.parseLteNeighbors(neighbours), slot = 0)
        assertEquals(SourceKind.UNISOC, merged.snapshot.source)
        val sim = merged.snapshot.sims.single()
        assertEquals(NetworkMode.NR_NSA, sim.mode)
        val pcell = sim.primary!!
        assertEquals(20_000, pcell.bandwidthKhz)
        assertEquals(-90.8, pcell.rsrp!!, 0.001)
        // The same cell: Android's identity and timing advance stay.
        assertEquals(556677L, pcell.cellId)
        assertEquals(1234, pcell.tac)
        assertEquals(5, pcell.timingAdvance)
        assertNull(pcell.sinr)
        assertEquals(2, sim.secondary.size)
        assertEquals(12.5, sim.secondary.single { it.rat == Rat.NR }.sinr!!, 0.001)
        // None of the four is a serving cell.
        assertEquals(4, sim.neighbours.size)

        val parsed = DiagStats.parse(JSONObject(merged.stats[0]!!))
        assertEquals(listOf(1650L, 3100L), parsed.carriers.map { it.earfcn })
        assertTrue(parsed.carriers.all { it.sinr == null })
        assertEquals(633984L, parsed.nr.single().arfcn)
        assertEquals(12.5, parsed.nr.single().sinr!!, 0.001)
        assertEquals(4, parsed.lteNeighbours.size)
        assertNull(parsed.lteTimingAdvance)
        assertNull(parsed.wcdma)
        assertNull(parsed.gsm)
    }

    @Test
    fun anotherCellThanAndroidsIsLeftOut() {
        val said = ArrayList<String>()
        val base = androidLte(12, 1650)
        val merged = UnisocDecode.merge(
            base, lte = UnisocDecode.parseLteServing(vendorLte1), nr = UnisocDecode.parseNrServing(nrReply),
            lteNeighbors = UnisocDecode.parseLteNeighbors(neighbours), slot = 0, mismatch = { said += it },
        )
        val sim = merged.snapshot.sims.single()
        assertEquals(base.snapshot.sims.single().cells, sim.cells)
        assertEquals(NetworkMode.LTE, sim.mode)
        assertNull(merged.stats[0])
        assertEquals(listOf("modem LTE 1650/431, Android 1650/12"), said)

        // No serving cell from Android: added with one SIM, not with two (the ring may speak for the other).
        val empty = SimRadio(1, 0, "Op", NetworkMode.NONE, emptyList())
        val one = UnisocDecode.merge(Reading.Cells(RadioSnapshot(SourceKind.ANDROID, 1L, listOf(empty))), lte = UnisocDecode.parseLteServing(vendorLte1), slot = 0)
        assertEquals(1650 to 431, one.snapshot.sims.single().primary!!.let { it.arfcn to it.pci })
        assertEquals(NetworkMode.LTE, one.snapshot.sims.single().mode)
        val two = Reading.Cells(RadioSnapshot(SourceKind.ANDROID, 1L, listOf(empty, SimRadio(2, 1, "Op2", NetworkMode.LTE, emptyList()))))
        assertEquals(two.snapshot.sims, UnisocDecode.merge(two, lte = UnisocDecode.parseLteServing(vendorLte1), slot = 0).snapshot.sims)
    }

    @Test
    fun theModemsNsaLegReplacesALaggingOneOfAndroids() {
        // Android still names the previous leg (PCI 497); the modem's LTE PCell is Android's, its leg PCI 496.
        val lagging = androidLte(431, 1650).let { r ->
            val sim = r.snapshot.sims.single()
            r.copy(snapshot = r.snapshot.copy(sims = listOf(sim.copy(mode = NetworkMode.NR_NSA, cells = sim.cells + RadioCell(Rat.NR, CellRole.SECONDARY, pci = 497, arfcn = 633984)))))
        }
        val sim = UnisocDecode.merge(lagging, lte = UnisocDecode.parseLteServing(vendorLte1), nr = UnisocDecode.parseNrServing(nrReply), slot = 0).snapshot.sims.single()
        val leg = sim.secondary.single { it.rat == Rat.NR }
        assertEquals(633984 to 496, leg.arfcn to leg.pci)
        assertEquals(-86.0, leg.rsrp!!, 0.001)
        assertEquals(12.5, leg.sinr!!, 0.001)
        assertEquals(NetworkMode.NR_NSA, sim.mode)
    }

    @Test
    fun theLegOnTheModemsChannelIsReplacedNotAnothers() {
        // Android: two NR legs, 640000/12 and a lagging 633984/497; the modem's leg is 633984/496.
        val two = androidLte(431, 1650, mode = NetworkMode.NR_NSA).let { r ->
            val sim = r.snapshot.sims.single()
            val legs = listOf(
                RadioCell(Rat.NR, CellRole.SECONDARY, pci = 12, arfcn = 640000, bandwidthKhz = 40_000),
                RadioCell(Rat.NR, CellRole.SECONDARY, pci = 497, arfcn = 633984, bandwidthKhz = 100_000),
            )
            r.copy(snapshot = r.snapshot.copy(sims = listOf(sim.copy(cells = sim.cells + legs))))
        }
        val sim = UnisocDecode.merge(two, lte = UnisocDecode.parseLteServing(vendorLte1), nr = UnisocDecode.parseNrServing(nrReply), slot = 0).snapshot.sims.single()
        val legs = sim.secondary.filter { it.rat == Rat.NR }
        assertEquals(setOf(640000 to 12, 633984 to 496), legs.map { it.arfcn to it.pci }.toSet())
        assertEquals(40_000, legs.single { it.pci == 12 }.bandwidthKhz)
        // The width Android gave belonged to PCI 497.
        assertNull(legs.single { it.pci == 496 }.bandwidthKhz)
    }

    @Test
    fun noNrLegWhereAndroidSaysLte() {
        // Android: LTE, no NR leg. What the NR query answers on LTE alone is not known, so its reply adds no leg.
        val sim = UnisocDecode.merge(androidLte(431, 1650), lte = UnisocDecode.parseLteServing(vendorLte1), nr = UnisocDecode.parseNrServing(nrReply), slot = 0)
            .let { merged ->
                assertTrue(DiagStats.parse(JSONObject(merged.stats[0]!!)).nr.isEmpty())
                merged.snapshot.sims.single()
            }
        assertEquals(NetworkMode.LTE, sim.mode)
        assertTrue(sim.cells.none { it.rat == Rat.NR })
        assertEquals(-90.8, sim.primary!!.rsrp!!, 0.001)
    }

    @Test
    fun anNrPrimaryInNsaStaysNsa() {
        // Android names the NR cell as primary but says NSA: its figures are overlaid, the mode stays.
        val nsa = Reading.Cells(RadioSnapshot(SourceKind.ANDROID, 1L, listOf(SimRadio(1, 0, "Op", NetworkMode.NR_NSA, listOf(RadioCell(Rat.NR, CellRole.PRIMARY, pci = 496, arfcn = 633984))))))
        for (lte in listOf(emptyList<UnisocDecode.LteCarrier>(), UnisocDecode.parseLteServing(vendorLte1))) {
            val sim = UnisocDecode.merge(nsa, lte = lte, nr = UnisocDecode.parseNrServing(nrReply), slot = 0).snapshot.sims.single()
            assertEquals(NetworkMode.NR_NSA, sim.mode)
            assertEquals(-86.0, sim.primary!!.rsrp!!, 0.001)
            assertEquals(12.5, sim.primary!!.sinr!!, 0.001)
        }
        // No mode from Android, one SIM, no cell: the NR reply is the SA cell.
        val none = Reading.Cells(RadioSnapshot(SourceKind.ANDROID, 1L, listOf(SimRadio(1, 0, "Op", NetworkMode.NONE, emptyList()))))
        assertEquals(NetworkMode.NR_SA, UnisocDecode.merge(none, nr = UnisocDecode.parseNrServing(nrReply), slot = 0).snapshot.sims.single().mode)
    }

    @Test
    fun anLteReplyNotTakenDoesNotBlockNrSa() {
        // NR SA on Android; the ring still answers the LTE query with a line of its own.
        val sa = Reading.Cells(RadioSnapshot(SourceKind.ANDROID, 1L, listOf(SimRadio(1, 0, "Op", NetworkMode.NR_SA, listOf(RadioCell(Rat.NR, CellRole.PRIMARY, pci = 496, arfcn = 633984))))))
        val sim = UnisocDecode.merge(sa, lte = UnisocDecode.parseLteServing(vendorLte1), nr = UnisocDecode.parseNrServing(nrReply), slot = 0).snapshot.sims.single()
        assertEquals(NetworkMode.NR_SA, sim.mode)
        assertEquals(-86.0, sim.primary!!.rsrp!!, 0.001)
        assertEquals(12.5, sim.primary!!.sinr!!, 0.001)
        assertTrue(sim.cells.none { it.rat == Rat.LTE })
    }

    @Test
    fun overlaysNrSaAndGsmOnTheSameCellOnly() {
        val sa = Reading.Cells(RadioSnapshot(SourceKind.ANDROID, 1L, listOf(SimRadio(1, 0, "Op", NetworkMode.NR_SA, listOf(RadioCell(Rat.NR, CellRole.PRIMARY, pci = 496, arfcn = 633984))))))
        val withNr = UnisocDecode.merge(sa, nr = UnisocDecode.parseNrServing(nrReply), slot = 0).snapshot.sims.single()
        assertEquals(NetworkMode.NR_SA, withNr.mode)
        assertEquals(12.5, withNr.primary!!.sinr!!, 0.001)
        assertTrue(withNr.primary!!.sinrReported)
        assertNull(withNr.primary!!.bandwidthKhz)
        val otherNr = Reading.Cells(RadioSnapshot(SourceKind.ANDROID, 1L, listOf(SimRadio(1, 0, "Op", NetworkMode.NR_SA, listOf(RadioCell(Rat.NR, CellRole.PRIMARY, pci = 1, arfcn = 633984))))))
        assertNull(UnisocDecode.merge(otherNr, nr = UnisocDecode.parseNrServing(nrReply), slot = 0).snapshot.sims.single().primary!!.rsrp)

        val gsm = Reading.Cells(RadioSnapshot(SourceKind.ANDROID, 1L, listOf(SimRadio(1, 0, "Op", NetworkMode.GSM, listOf(RadioCell(Rat.GSM, CellRole.PRIMARY, arfcn = 62))))))
        val withGsm = UnisocDecode.merge(gsm, gsm = UnisocDecode.parseGsmServing("62-21-12345-3-35"), slot = 0).snapshot.sims.single().primary!!
        assertEquals(-75.0, withGsm.rssi!!, 0.001)
        assertEquals(21, withGsm.pci)
        assertNull(withGsm.timingAdvance)
        assertNull(UnisocDecode.merge(gsm, gsm = UnisocDecode.parseGsmServing("70-21-12345-3-35"), slot = 0).snapshot.sims.single().primary!!.rssi)
    }

    @Test
    fun parsesCesqAndMergesFallback() {
        val cesq = UnisocDecode.parseCesq("\r\n+CESQ: 99,99,255,255,24,49\r\nOK\r\n")!!
        assertNull(cesq.rxDbm)
        assertNull(cesq.rscp)
        assertEquals(-8.0, cesq.rsrq!!, 0.01)
        assertEquals(-92.0, cesq.rsrp!!, 0.01)

        val base = Reading.Cells(
            RadioSnapshot(
                SourceKind.ANDROID, 1_000L,
                listOf(SimRadio(1, 0, "Op", NetworkMode.LTE, listOf(RadioCell(Rat.LTE, CellRole.PRIMARY, pci = 12, arfcn = 1850)))),
            ),
        )
        val merged = UnisocDecode.merge(base, cesq = cesq, slot = 0)
        assertEquals(-92.0, merged.snapshot.sims.single().primary!!.rsrp!!, 0.01)
        assertEquals(-8.0, merged.snapshot.sims.single().primary!!.rsrq!!, 0.01)
    }

    @Test
    fun keepsTheCallersSourceAndAndroidsScellWidth() {
        val base = Reading.Cells(
            RadioSnapshot(
                SourceKind.SHIZUKU, 1_000L,
                listOf(
                    SimRadio(
                        1, 0, "Operator", NetworkMode.LTE_CA,
                        listOf(
                            RadioCell(Rat.LTE, CellRole.PRIMARY, pci = 431, arfcn = 1650, band = 3, bandwidthKhz = 20_000),
                            RadioCell(Rat.LTE, CellRole.SECONDARY, pci = 77, arfcn = 3100, band = 7, bandwidthKhz = 15_000),
                        ),
                    ),
                ),
            ),
        )
        // The SCell's bandwidth code is none (255): Android's width stays.
        val lte = UnisocDecode.parseLteServing("3,7-1650,3100-431,77--9077,-9800--482,-1100--12800,0-0,0-5,255")
        val merged = UnisocDecode.merge(base, lte = lte, slot = 0, source = SourceKind.SHIZUKU)
        assertEquals(SourceKind.SHIZUKU, merged.snapshot.source)
        val scell = merged.snapshot.sims.single().secondary.single()
        assertEquals(15_000, scell.bandwidthKhz)
        assertEquals(-98.0, scell.rsrp!!, 0.001)
    }

    @Test
    fun unisocStatsMarkRatesUnmeasured() {
        val base = Reading.Cells(
            RadioSnapshot(
                SourceKind.ANDROID, 1_000L,
                listOf(SimRadio(1, 0, "Op", NetworkMode.LTE, listOf(RadioCell(Rat.LTE, CellRole.PRIMARY, pci = 431, arfcn = 1650)))),
            ),
        )
        val merged = UnisocDecode.merge(base, lte = UnisocDecode.parseLteServing(vendorLte1), slot = 0)
        val diag = merged.snapshot.sims.single().diag!!
        assertFalse(diag.ratesMeasured)
        val parsed = JSONObject(merged.stats[0]!!)
        assertEquals(1, parsed.optInt("no_rates"))
        assertFalse(DiagStats.parse(parsed).ratesMeasured)
    }
}
