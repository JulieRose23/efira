package com.efira.app.modem

import com.efira.app.modem.qc.AndroidNetLog
import com.efira.app.modem.qc.AndroidRatesLog
import com.efira.app.modem.qc.ShellLinks
import com.efira.app.modem.qc.ShellLogs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Android's network extras: the log round trip and the events derived from them. */
class AndroidExtrasTest {
    // Pixel 9 on Telekom.de: NSA with NR connected, VoPS, anchor aggregated with B7 and B20.
    private val telekom = AndroidNetwork(
        voice = Registration("Home", "LTE", plmn = "26201", services = listOf("Voice", "SMS", "Video")),
        data = Registration("Home", "LTE", plmn = "26201", services = listOf("Data", "MMS"), rat = 13),
        nrState = "Connected", nrRange = "High", endc = true, nrAvailable = true, dcnrRestricted = false, vops = true, emergencyBearer = true,
        emergencyOnly = false, satellite = false, caBands = listOf(3, 7, 20), bandwidthsKhz = listOf(20000, 20000, 20000, 90000, 10000, 20000), manual = false,
        icon = "NR NSA", ims = true, imsVoice = true, config = CarrierFacts(nsa = true, sa = false, volte = true, vonr = false, vowifi = true),
    )

    @Test
    fun theNetworkGoesIntoTheLogAndComesBackWhole() {
        val raw = ShellLogs.network(7, 1_000, 2, telekom)
        val back = ShellLogs.log(raw) as AndroidNetLog
        assertEquals(2, back.sim)
        assertEquals(telekom, back.network)
        // An empty network round-trips as empty.
        assertEquals(AndroidNetwork(), (ShellLogs.log(ShellLogs.network(8, 1_000, 1, AndroidNetwork())) as AndroidNetLog).network)
    }

    @Test
    fun aRefusalKeepsItsCause() {
        val denied = AndroidNetwork(data = Registration("Denied", "LTE", reject = 15))
        val back = (ShellLogs.log(ShellLogs.network(1, 0, 1, denied)) as AndroidNetLog).network
        assertEquals("Denied, cause 15 (no suitable cells in tracking area)", back.data!!.text)
    }

    @Test
    fun theLinkGoesIntoTheLogAndComesBack() {
        val rates = AndroidRates(downKbps = 1840, upKbps = 210, estimateDownKbps = 180878, estimateUpKbps = 48241)
        assertEquals(rates, (ShellLogs.log(ShellLogs.rates(3, 0, 2, rates)) as AndroidRatesLog).rates)
        assertEquals(AndroidRates(), (ShellLogs.log(ShellLogs.rates(4, 0, 1, AndroidRates())) as AndroidRatesLog).rates)
    }

    @Test
    fun theConnectionsAsAnyAppSeesThemReadBackLikeTheShellUsers() {
        val links = listOf(
            DataLink(332, "CONNECTED", null, null, listOf("ims", "mmtel"), "LTE", "rmnet17", ipv6 = "2a01:598::1", pcscf = listOf("2a01:598:403:3008::7"), mtu = 1500),
            DataLink(334, "CONNECTED", null, null, listOf("default", "supl"), "LTE", "rmnet16", ipv4 = "10.1.2.3", dns = listOf("10.74.210.210")),
        )
        assertEquals(links, (ShellLogs.log(ShellLogs.links(5, 0, 2, links)) as ShellLinks).links)
    }

    @Test
    fun theFirstReadingOnlySetsWhatIsKnown() {
        val events = AndroidEvents()
        assertTrue(events.on(1, telekom, radioOff = false, links = emptyList()).isEmpty())
        assertTrue(events.on(1, telekom, radioOff = false, links = emptyList()).isEmpty())
    }

    @Test
    fun aChangeIsAnEvent() {
        val events = AndroidEvents()
        val ims = DataLink(332, "CONNECTED", null, null, listOf("ims", "mmtel"), "LTE", "rmnet17")
        val internet = DataLink(334, "CONNECTED", null, null, listOf("default"), "LTE", "rmnet16")
        events.on(1, telekom, radioOff = false, links = listOf(ims))
        val denied = telekom.copy(data = Registration("Denied", "LTE", reject = 11), ims = false)
        assertEquals(
            listOf(
                "PS_Registration" to "Denied, cause 11 (PLMN not allowed)",
                "IMS_Deregistered" to null,
                "Data_Call_Setup" to "default, rmnet16",
                "Data_Call_Deactivation" to "ims, rmnet17",
            ),
            events.on(1, denied, radioOff = false, links = listOf(internet)),
        )
        assertEquals(listOf("Radio_Off" to null), events.on(1, denied, radioOff = true, links = listOf(internet)))
        // SIMs are tracked separately.
        assertTrue(events.on(0, denied, radioOff = true, links = emptyList()).isEmpty())
    }

    @Test
    fun theStatusBarIconAndTechnologies() {
        assertEquals("NR NSA", AndroidExtras.icon(13, 3))
        assertEquals("LTE CA", AndroidExtras.icon(13, 1))
        assertEquals("LTE", AndroidExtras.icon(13, 0))
        assertEquals("NR", AndroidExtras.technology(20))
        assertEquals("UMTS", AndroidExtras.technology(15))
        assertEquals(null, AndroidExtras.technology(0))
        assertEquals("EDGE", AndroidExtras.typeName(2))
        assertEquals("LTE_CA", AndroidExtras.typeName(19))
        assertEquals(null, AndroidExtras.typeName(0))
    }

    @Test
    fun androidsTableIsNoEstimateOfTheLink() {
        val table = AndroidExtras.bandwidthTable(AndroidExtras.DEFAULT_BANDWIDTHS)
        assertEquals(30000 to 15000, table[13])
        // Snapdragon 750G on any LTE cell: Android's LTE table row, not a link estimate.
        assertTrue(AndroidExtras.isTableEstimate(30000, 15000, table))
        // With NR, the uplink may be the LTE row's.
        assertTrue(AndroidExtras.isTableEstimate(47000, 15000, table))
        // Pixel 9 during a speed test: a real estimate.
        assertEquals(false, AndroidExtras.isTableEstimate(67880, 6200, table))
        assertEquals(false, AndroidExtras.isTableEstimate(null, null, table))
        assertEquals(emptyList<Pair<Int, Int>>(), AndroidExtras.bandwidthTable(arrayOf("LTE", "NR:x,1")))
    }

    @Test
    fun aModemThatAccountsForItsBusyTimeAloneIsReadAgainstTheClock() {
        // Snapdragon 750G: no idle or sleep time, 5 s between queries.
        val qualcomm = ShellStats(txMs = listOf(10, 200, 30, 0, 0), rxMs = 2_900, idleMs = 0, sleepMs = 0, wallMs = 5_000)
        assertEquals(false, qualcomm.restAccounted)
        assertEquals(5_000, qualcomm.spanMs)
        // A modem reporting all states: its own total, regardless of the wall clock.
        val full = ShellStats(txMs = listOf(0, 100, 0, 0, 0), rxMs = 400, idleMs = 1_500, sleepMs = 3_000, wallMs = 5_200)
        assertTrue(full.restAccounted)
        assertEquals(5_000, full.spanMs)
        // Older log without wall time: the busy time.
        assertEquals(3_140, qualcomm.copy(wallMs = null).spanMs)
        // Receiving the whole time while also sending (FDD): still the wall time.
        assertEquals(5_000, qualcomm.copy(rxMs = 5_000).spanMs)
        val back = ShellLogs.log(ShellLogs.stats(9, 0, 1, qualcomm)) as com.efira.app.modem.qc.ShellStatsLog
        assertEquals(qualcomm, back.stats)
    }

    @Test
    fun aConnectionRunsOverTheTechnologyTheSimIsOnNow() {
        // Snapdragon 750G back on LTE from 2G: the registry still reports EDGE for the internet connection.
        val internet = DataLink(id = 0, state = "CONNECTED", apn = "internet", name = null, types = listOf("default"), network = "EDGE")
        assertEquals("LTE", internet.ratNow(13))
        assertEquals("EDGE", internet.ratNow(null))
        // Over Wi-Fi the connection's own type is kept.
        assertEquals("IWLAN", internet.copy(network = "IWLAN").ratNow(13))
    }
}
