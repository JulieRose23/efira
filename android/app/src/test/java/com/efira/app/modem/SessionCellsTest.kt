package com.efira.app.modem

import com.efira.app.modem.asn1.MessageDecoder
import com.efira.app.modem.log.CellsRecord
import com.efira.app.modem.log.LogMeta
import com.efira.app.modem.log.ModemSession
import com.efira.app.modem.sec.SdmState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt

/** A made-up drive past a site, live and read back from its log. */
class SessionCellsTest {
    @get:Rule
    val folder = TemporaryFolder()
    private val decoder = MessageDecoder { File("src/main/assets", it).inputStream() }
    private val lat = 52.4745
    private val lon = 13.4010

    /** Metres east and north of the site after so many seconds: east along a road, then north. */
    private fun at(second: Int): Pair<Double, Double> = if (second < 100) -900.0 + second * 18 to -600.0 else 900.0 to -600.0 + (second - 100) * 18

    private fun drive(file: File): ModemSession {
        val session = ModemSession.live(file, LogMeta(START, "test", "Maker Model", 31, "Europe/Berlin"), ModemProcessor(decoder), SdmState())
        for (second in 0 until 200) {
            val (east, north) = at(second)
            // Five seconds on another site's cell first: too short to be certain.
            val (id, pci) = if (second < 5) 2000L * 256 + 1 to 9 else if (second < 90) 1000L * 256 + 1 to 11 else 1000L * 256 + 2 to 12
            val cell = RadioCell(
                Rat.LTE, CellRole.PRIMARY, "262", "01", tac = 7, cellId = id, pci = pci, arfcn = 1300, rsrp = -95.0, timingAdvance = (hypot(east, north) / 78.12).roundToInt(),
            )
            val shot = RadioSnapshot(SourceKind.QUALCOMM, START + second * 1000L, listOf(SimRadio(1, 0, "", NetworkMode.LTE, listOf(cell))))
            session.addPlace(START + second * 1000L, LatLon(lat + north / 111_195, lon + east / (111_195 * cos(Math.toRadians(lat)))))
            session.addReading(CellsRecord(shot), Reading.Cells(shot))
        }
        return session
    }

    @Test
    fun aLogGivesTheCellsAndWhereTheyWereSeen() {
        val file = File(folder.root, "drive.mlog")
        val live = drive(file).also { it.close() }
        for (session in listOf(live, ModemSession.load(file, decoder))) {
            val shares = ArrayList<Float>()
            val found = SessionCells.of(session, RadioCell.LTE_TA_STEP_M, shares::add)
            assertEquals(listOf(1L to 11, 2L to 12), found.met.map { (it.cell.cellId!! and 0xFF) to it.cell.pci })
            assertEquals(found.met.map { it.cell.cellId }, found.seen.map { it.cell.cellId })
            assertTrue(found.seen.all { it.sights.size in 10..SitePlacer.MOST })
            val place = SitePlacer.place(found.seen.flatMap { it.sights }.fold(emptyList(), SitePlacer::add))!!
            assertTrue(place.usable)
            assertTrue("${Geo.distance(lat, lon, place.lat, place.lon)} m off", Geo.distance(lat, lon, place.lat, place.lon) < 60)
            assertTrue(shares.all { it in 0f..1f })
        }
    }

    private companion object {
        const val START = 1_780_000_000_000L
    }
}
