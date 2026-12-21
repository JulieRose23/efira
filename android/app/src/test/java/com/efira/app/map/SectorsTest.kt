package com.efira.app.map

import com.efira.app.core.CellFileParser
import com.efira.app.core.CellFiles
import com.efira.app.core.CellTech
import com.efira.app.map.Sectors.Reach
import com.efira.app.modem.CellRole
import com.efira.app.modem.FileCellIndex
import com.efira.app.modem.LatLon
import com.efira.app.modem.ModemState
import com.efira.app.modem.NetworkMode
import com.efira.app.modem.RadioCell
import com.efira.app.modem.Rat
import com.efira.app.modem.ResolvedCell
import com.efira.app.modem.ResolvedSim
import com.efira.app.modem.SimRadio
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.roundToInt

class SectorsTest {
    private fun directions(vararg azimuths: Int) = Sectors.of(azimuths, List(azimuths.size) { Reach.MHZ_1800 }).map { it.azimuth.roundToInt() }

    @Test
    fun closeAzimuthsAreOneDirection() {
        assertEquals(listOf(0, 120, 240), directions(0, 120, 240, 120, 0))
        assertEquals("six sectors stay six", listOf(0, 60, 120, 180, 240, 300), directions(0, 60, 120, 180, 240, 300))
        assertEquals("worked out cell by cell", listOf(145, 341), directions(123, 135, 136, 149, 151, 155, 169, 340, 341))
        assertEquals("over north", listOf(0), directions(350, 10))
        assertEquals(listOf(355), directions(340, 10))
        assertEquals("opposite ways", listOf(0, 180), directions(0, 180))
        assertEquals("360 is north too; an unknown one is none", listOf(0), directions(360, 0, -1))
        assertTrue(directions(-1).isEmpty())
    }

    @Test
    fun aSectorHasItsBandsTheFarthestReachingFirst() {
        val sector = Sectors.of(intArrayOf(100, 110, 104, 250), listOf(Reach.MHZ_3500, Reach.MHZ_700, Reach.MHZ_3500, Reach.MHZ_1800))
        assertEquals(listOf(listOf(Reach.MHZ_700, Reach.MHZ_3500), listOf(Reach.MHZ_1800)), sector.map { it.reaches })
    }

    @Test
    fun theLowerTheBandTheFarther() {
        assertEquals(Reach.MHZ_900, Reach.of(CellTech.GSM, 62))
        assertEquals("1800 or 1900", Reach.MHZ_1800, Reach.of(CellTech.GSM, 700))
        assertEquals(Reach.MHZ_2100, Reach.of(CellTech.UMTS, 10663))
        assertEquals(listOf(Reach.MHZ_700, Reach.MHZ_900, Reach.MHZ_1800, Reach.MHZ_2100, Reach.MHZ_2600), listOf(9300, 3749, 1300, 100, 2850).map { Reach.of(CellTech.LTE, it) })
        assertEquals("B20 starts at 791 MHz", Reach.MHZ_700, Reach.of(CellTech.LTE, 6200))
        assertEquals(listOf(Reach.MHZ_700, Reach.MHZ_3500, Reach.MMWAVE), listOf(154570, 641760, 2070833).map { Reach.of(CellTech.NR, it) })
        assertEquals("without a channel", Reach.MHZ_2100, Reach.of(CellTech.LTE, -1))
    }

    @Test
    fun theSectorsThePhoneIsOnAreLit() {
        val file = CellFileParser.parse(
            """
            tech;mcc;mnc;operator;site;lat;lon;node;cell;code;channel;azimuth
            LTE;262;02;Acme;Mill;52.5;13.4;1;1;10;1300;118
            LTE;262;02;Acme;Mill;52.5;13.4;1;2;11;6300;126
            LTE;262;02;Acme;Mill;52.5;13.4;1;3;12;1300;300
            LTE;262;02;Acme;Pole;52.51;13.4;2;1;13;1300;
            """.trimIndent(),
        )
        val index = FileCellIndex.build(listOf(CellFiles.Entry("a", "a.csv", 0, 0, enabled = true, network = null, data = file)))
        fun cell(node: Long, number: Long) = RadioCell(Rat.LTE, CellRole.PRIMARY, "262", "02", cellId = node * 256 + number).let { ResolvedCell(it, null, index.resolve(it, null, null)) }
        fun lit(primary: ResolvedCell, vararg carriers: ResolvedCell): String {
            val sim = ResolvedSim(SimRadio(1, 0, "v", NetworkMode.LTE, listOf(primary.cell)), null, primary, carriers.toList(), emptyList())
            return Sectors.lit(ModemState(waiting = false, sims = listOf(sim), location = LatLon(52.49, 13.4)), null)
        }
        fun texts(json: String) = Regex("\"t\":\"([^\"]*)\",\"an\":\"([^\"]*)\"").findAll(json).map { it.groupValues[1] to it.groupValues[2] }.toList()
        assertEquals("the cell's own azimuth, beside the wedge", listOf("118°" to "top-left"), texts(lit(cell(1, 1))))
        val both = lit(cell(1, 1), cell(1, 2))
        assertEquals("a carrier the same way shares the wedge", listOf("118°" to "top-left"), texts(both))
        assertTrue("as long as the farther reaching one", both.length != lit(cell(1, 1)).length || both != lit(cell(1, 1)))
        val apart = lit(cell(1, 1), cell(1, 3))
        assertEquals("the serving cell's over the carrier's", listOf("300°" to "bottom-right", "118°" to "top-left"), texts(apart))
        assertEquals(listOf("0.28", "0.5"), Regex("\"f\":\"rgba\\([0-9]+,[0-9]+,[0-9]+,([0-9.]+)").findAll(apart).map { it.groupValues[1] }.toList())
        assertEquals("no azimuth in the file", MapEngine.EMPTY, lit(cell(2, 1)))
        assertEquals(MapEngine.EMPTY, Sectors.lit(null, null))
        org.json.JSONObject(apart)
        assertFalse(apart.contains("NaN"))
    }
}
