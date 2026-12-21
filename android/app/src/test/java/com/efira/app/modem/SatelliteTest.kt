package com.efira.app.modem

import com.efira.app.modem.qc.AndroidNetLog
import com.efira.app.modem.qc.ShellLogs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Whether a SIM is served from a satellite: by the cell's network, an NTN band, or Android's flag. */
class SatelliteTest {
    private fun lte(mcc: String?, mnc: String?, band: Int? = 25) = RadioCell(Rat.LTE, CellRole.PRIMARY, mcc = mcc, mnc = mnc, band = band)

    @Test
    fun directToCellIsToldByItsNetworkCode() {
        // T-Mobile US: the satellites' cells on band 25 broadcast 310-830, its towers 310-260.
        assertTrue(Satellite.serves(lte("310", "830"), null))
        assertFalse(Satellite.serves(lte("310", "260"), null))
        // Kyivstar's code for its satellite network, beside its towers' 255-03.
        assertTrue(Satellite.serves(lte("255", "707", band = 1), null))
        assertFalse(Satellite.serves(lte("255", "03", band = 1), null))
        // Two-digit codes as broadcast: One NZ's satellites, not its towers' 530-01.
        assertTrue(Satellite.serves(lte("530", "13", band = 7), null))
        assertFalse(Satellite.serves(lte("530", "01", band = 7), null))
        // O2 UK's satellites on 234-02, its towers on 234-10.
        assertTrue(Satellite.serves(lte("234", "02", band = 3), null))
        assertFalse(Satellite.serves(lte("234", "10", band = 3), null))
    }

    @Test
    fun aStarlinkCellNamesItsSatelliteAndBeam() {
        // T-Mobile's satellite cell: ECI 2914064 = eNB 11383, cell 16, i.e. STARLINK-11383, beam 16.
        val beam = Satellite.starlink(RadioCell(Rat.LTE, CellRole.PRIMARY, mcc = "310", mnc = "830", cellId = 2914064, band = 25))
        assertEquals(Satellite.StarlinkBeam(11383, 16), beam)
        assertEquals("STARLINK-11383", beam?.name)
        // Orange's satellites in Spain: ECI 2898201 = STARLINK-11321, beam 25.
        assertEquals(Satellite.StarlinkBeam(11321, 25), Satellite.starlink(RadioCell(Rat.LTE, CellRole.PRIMARY, mcc = "214", mnc = "16", cellId = 2898201)))
        // Vivo's satellites in Brazil (band 7): a satellite's eNB ID as in other countries' networks.
        assertEquals(Satellite.StarlinkBeam(11389, 7), Satellite.starlink(RadioCell(Rat.LTE, CellRole.PRIMARY, mcc = "724", mnc = "35", cellId = 11389L * 256 + 7)))
        // A tower of the same operator, another operator's satellites (Lynk) and a cell without an identity: none.
        assertNull(Satellite.starlink(RadioCell(Rat.LTE, CellRole.PRIMARY, mcc = "310", mnc = "260", cellId = 2914064)))
        assertNull(Satellite.starlink(RadioCell(Rat.LTE, CellRole.PRIMARY, mcc = "530", mnc = "14", cellId = 2914064)))
        assertNull(Satellite.starlink(RadioCell(Rat.LTE, CellRole.PRIMARY, mcc = "310", mnc = "830")))
    }

    @Test
    fun satelliteNetworksHaveTheNamesPhonesShow() {
        val names = PlmnNames.parse(File("src/main/assets/plmn.tsv").readLines().asSequence())
        assertEquals("T-Mobile SpaceX", names.network("310", "830"))
        assertEquals("Kyivstar-SpaceX", names.network("255", "707"))
        assertEquals("O2 Satellite", names.network("234", "02"))
        // The towers keep their own.
        assertEquals("T-Mobile", names.network("310", "260"))
        assertEquals("Kyivstar", names.network("255", "03"))
        // Every named satellite network is one the title marks.
        for (line in File("../tools/plmn_satellite.tsv").readLines().filter { it.isNotBlank() && !it.startsWith("#") }) {
            val code = line.substringBefore('\t')
            assertTrue(code, code in Satellite.NETWORKS)
            assertEquals(code, line.substringAfter('\t'), names.network(code.take(3), code.drop(3)))
        }
    }

    @Test
    fun ntnBandsAreSatellitesWhateverTheNetwork() {
        assertTrue(Satellite.serves(RadioCell(Rat.NR, CellRole.PRIMARY, mcc = "262", mnc = "01", band = 256), null))
        assertTrue(Satellite.serves(lte("262", "01", band = 255), null))
        assertFalse(Satellite.serves(RadioCell(Rat.NR, CellRole.PRIMARY, mcc = "262", mnc = "01", band = 78), null))
        // A cell with neither network nor band says nothing.
        assertFalse(Satellite.serves(lte(null, null, band = null), null))
    }

    @Test
    fun androidsFlagCountsAloneAndIsLogged() {
        assertTrue(Satellite.serves(lte("310", "260"), AndroidNetwork(satellite = true)))
        assertTrue(Satellite.serves(null, AndroidNetwork(satellite = true)))
        assertFalse(Satellite.serves(lte("310", "260"), AndroidNetwork(satellite = false)))
        assertFalse(Satellite.serves(null, null))
        val sent = AndroidNetwork(data = Registration("Home", "LTE", plmn = "310830"), satellite = true)
        assertEquals(sent, (ShellLogs.log(ShellLogs.network(3, 1_000, 1, sent)) as AndroidNetLog).network)
    }
}
