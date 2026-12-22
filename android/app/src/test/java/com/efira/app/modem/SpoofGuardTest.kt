package com.efira.app.modem

import com.efira.app.core.TaStep
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SpoofGuardTest {
    private val said = ArrayList<String>()
    private val guard = SpoofGuard(clock = { 42L }, say = { said += it })
    private var now = 1_000_000L

    private val kyiv = LatLon(50.4501, 30.5234)
    private val lima = LatLon(-12.0219, -77.1143)

    /** A point [northM] metres north and [eastM] east of [from]. */
    private fun off(from: LatLon, northM: Double, eastM: Double = 0.0) =
        LatLon(from.lat + northM / 111_320, from.lon + eastM / (111_320 * Math.cos(Math.toRadians(from.lat))))

    private fun sky(at: LatLon, accuracy: Double = 10.0): Boolean = guard.satellites(Fix(at.lat, at.lon, accuracy, now))
    private fun net(at: LatLon, accuracy: Double = 30.0): Boolean = guard.network(Fix(at.lat, at.lon, accuracy, now))

    /** Feeds [seconds] fixes, one per second, at [place]; returns how many were accepted. */
    private fun run(seconds: Int, hear: String? = "255", station: LatLon? = null, stations: List<Station> = emptyList(), cell: String? = null, network: ((Int) -> LatLon)? = null, time: ((Int) -> SkyClock.Gap?)? = null, place: (Int) -> LatLon): Int {
        var taken = 0
        for (i in 0 until seconds) {
            guard.heard(setOfNotNull(hear), setOfNotNull(cell), now)
            guard.served(stations + listOfNotNull(station?.let { Station("${it.lat} ${it.lon}", it.lat, it.lon, 40_000.0, 40_000.0) }), now)
            if (network != null && i % 20 == 0) net(network(i))
            if (time != null) guard.timed(time(i), now)
            if (sky(off(place(i), (i % 3).toDouble()))) taken++
            now += 1_000
        }
        return taken
    }

    @Test
    fun ordinaryDriveIsBelieved() {
        // 30 m/s along a road, network location 400 m behind, cells changing.
        val taken = run(300, network = { off(kyiv, it * 30.0 - 400) }, station = off(kyiv, 2_000.0)) { off(kyiv, it * 30.0) }
        assertEquals(300, taken)
        assertNull(guard.spoofing.value)
    }

    @Test
    fun limaOverUkraine() {
        run(30, network = { kyiv }) { kyiv }
        // No Lima fix is accepted, and the spoof is detected within seconds.
        assertEquals(0, run(5) { lima })
        val found = guard.spoofing.value
        assertNotNull(found)
        assertTrue(SpoofGuard.Sign.COUNTRY in found!!.signs)
        assertEquals(lima.lat, found.lat, 0.1)
        assertEquals(42L, found.since)
        // Network locations are accepted throughout.
        assertTrue(net(off(kyiv, 50.0)))
        assertEquals(0, run(600) { lima })
        assertNotNull(guard.spoofing.value)
    }

    @Test
    fun startedDuringTheAlert() {
        // The very first fix is Lima: only the heard network contradicts it.
        assertEquals(0, run(5) { lima })
        assertNotNull(guard.spoofing.value)
        assertFalse(guard.plausible(Fix(lima.lat, lima.lon, 5.0, now)))
    }

    @Test
    fun lastFixOfLimaIsNotShown() {
        guard.heard(setOf("255"), emptySet(), now)
        assertFalse(guard.plausible(Fix(lima.lat, lima.lon, 5.0, now)))
        assertTrue(guard.plausible(Fix(kyiv.lat, kyiv.lon, 5.0, now)))
        // Network locations can be spoofed too: Wi-Fi access points learnt by spoofed phones.
        assertFalse(net(lima))
        assertTrue(net(kyiv))
    }

    @Test
    fun lastFixFarFromTheNetworksPlaceIsNotShown() {
        // No cells known yet; the network location is Kyiv.
        net(kyiv)
        assertFalse(guard.plausible(Fix(lima.lat, lima.lon, 5.0, now)))
        assertTrue(guard.plausible(Fix(kyiv.lat, kyiv.lon, 5.0, now)))
        // Later fixes are rejected too, and the spoof is reported with only the network location as evidence.
        assertEquals(0, run(30, hear = null, network = { kyiv }) { lima })
        assertEquals(setOf(SpoofGuard.Sign.NETWORK), guard.spoofing.value!!.signs)
    }

    @Test
    fun realGpsComesBack() {
        run(30, network = { kyiv }) { kyiv }
        run(60, network = { kyiv }) { lima }
        // The first true fixes are held back; then GNSS is trusted again and stays trusted.
        val taken = run(40, network = { off(kyiv, 100.0) }) { off(kyiv, 120.0) }
        assertNull(guard.spoofing.value)
        assertTrue("$taken", taken in 20..30)
        assertEquals(120, run(120, network = { kyiv }) { kyiv })
        assertEquals(2, said.size)
    }

    @Test
    fun flickerIsNotAReturn() {
        run(30, network = { kyiv }) { kyiv }
        run(20, network = { kyiv }) { lima }
        // Ten true fixes, then a false one, repeated: never trusted again.
        assertEquals(0, run(200, network = { kyiv }) { if (it % 11 == 10) lima else kyiv })
        assertNotNull(guard.spoofing.value)
    }

    @Test
    fun relapseIsWaitedOutLonger() {
        run(30, network = { kyiv }) { kyiv }
        run(10, network = { kyiv }) { lima }
        var waited = run(60, network = { kyiv }) { kyiv }
        assertTrue("$waited", waited >= 40)
        run(10, network = { kyiv }) { lima }
        waited = run(60, network = { kyiv }) { kyiv }
        assertTrue("$waited", waited in 25..35)
    }

    @Test
    fun mixOfTrueAndFalse() {
        // Android's fused location alternates between GNSS (Lima) and Wi-Fi (Kyiv).
        run(30, network = { kyiv }) { kyiv }
        val taken = run(10, network = { kyiv }) { if (it % 2 == 0) lima else kyiv }
        assertTrue("$taken", taken <= 2)
        assertNotNull(guard.spoofing.value)
    }

    @Test
    fun nearSpoofByNetworkAndStation() {
        // Spoofed to an airport in the same country: the MCC can't tell, the network location and the station can.
        val airport = LatLon(49.8125, 23.9561)
        run(30, network = { kyiv }, station = kyiv) { kyiv }
        assertEquals(0, run(5, network = { kyiv }, station = kyiv) { airport })
        val signs = guard.spoofing.value!!.signs
        assertFalse(SpoofGuard.Sign.COUNTRY in signs)
        assertTrue(signs.containsAll(setOf(SpoofGuard.Sign.NETWORK, SpoofGuard.Sign.STATION, SpoofGuard.Sign.JUMP)))
        run(60, network = { kyiv }, station = kyiv) { airport }
        run(30, network = { kyiv }, station = kyiv) { kyiv }
        assertNull(guard.spoofing.value)
    }

    @Test
    fun slowPullAway() {
        // The location drifts away at 60 m/s: no jump, but it leaves the network location and the station behind.
        run(30, network = { kyiv }, station = kyiv) { kyiv }
        run(1_200, network = { kyiv }, station = kyiv) { off(kyiv, it * 60.0) }
        assertNotNull(guard.spoofing.value)
    }

    @Test
    fun leapFromASurePlaceWithoutWitnesses() {
        // No network location, no known cells: after a settled position the phone jumps to another continent.
        run(120, hear = null) { LatLon(25.2048, 55.2708) }
        assertEquals(0, run(5, hear = null) { lima })
        assertEquals(setOf(SpoofGuard.Sign.JUMP), guard.spoofing.value!!.signs)
        // Back near the original location.
        run(300, hear = null) { lima }
        assertNotNull(guard.spoofing.value)
        run(30, hear = null) { LatLon(25.2050, 55.2710) }
        assertNull(guard.spoofing.value)
    }

    @Test
    fun firstPlaceWasWrong() {
        // A few fixes at a wrong location (8 km off), then the true one: accepted after a few seconds.
        run(4, hear = null) { off(kyiv, 8_000.0) }
        val taken = run(15, hear = null) { kyiv }
        assertNull(guard.spoofing.value)
        assertTrue("$taken", taken >= 9)
    }

    @Test
    fun wifiOfATrainIsNotBelieved() {
        // The network location stays where the train's Wi-Fi was learnt, 300 km away: GNSS is still trusted.
        val lviv = LatLon(49.8397, 24.0297)
        assertEquals(60, run(60, station = kyiv) { off(kyiv, it * 40.0) })
        assertEquals(120, run(120, station = off(kyiv, 4_000.0), network = { lviv }) { off(kyiv, 2_400 + it * 40.0) })
        assertNull(guard.spoofing.value)
    }

    @Test
    fun wrongStationAloneIsNothing() {
        // The cell's station is 80 km off in the database; the network location agrees with GNSS.
        assertEquals(120, run(120, station = off(kyiv, 80_000.0), network = { kyiv }) { kyiv })
        assertNull(guard.spoofing.value)
    }

    @Test
    fun flightAndLanding() {
        // Took off from Warsaw in flight mode, landed in Chișinău two hours later: no jump, the network is Moldovan.
        run(60, hear = "260", network = { LatLon(52.1657, 20.9671) }) { LatLon(52.1657, 20.9671) }
        now += 2 * 3_600_000L
        assertEquals(60, run(60, hear = "259", network = { LatLon(46.9277, 28.9310) }) { LatLon(46.9277, 28.9310) })
        assertNull(guard.spoofing.value)
        // Also in flight, at 250 m/s.
        assertEquals(300, run(300, hear = null) { off(LatLon(46.9277, 28.9310), it * 250.0) })
    }

    @Test
    fun atTheBorder() {
        // Two SIMs on Polish and Ukrainian networks: anywhere either can be heard is plausible.
        guard.heard(setOf("255", "260"), emptySet(), now)
        assertTrue(sky(LatLon(49.7939, 22.7678)))
        // A Ukrainian cell heard 60 km inside Poland.
        run(10) { LatLon(50.0413, 22.1990) }
        assertNull(guard.spoofing.value)
    }

    @Test
    fun abroadNothingIsAssumed() {
        assertEquals(60, run(60, hear = "716") { lima })
        assertNull(guard.spoofing.value)
    }

    @Test
    fun jammedAfterSpoofing() {
        // The receiver goes silent: the network location is used until true fixes return.
        run(30, network = { kyiv }) { kyiv }
        run(10, network = { kyiv }) { lima }
        for (i in 0 until 60) {
            guard.heard(setOf("255"), emptySet(), now)
            assertTrue(net(off(kyiv, i * 20.0)))
            now += 20_000
        }
        assertNotNull(guard.spoofing.value)
        run(40, network = { off(kyiv, 1_200.0) }) { off(kyiv, 1_250.0) }
        assertNull(guard.spoofing.value)
    }

    @Test
    fun twoListenersTellTheSameFix() {
        guard.heard(setOf("255"), emptySet(), now)
        val fix = Fix(lima.lat, lima.lon, 10.0, now)
        assertFalse(guard.satellites(fix))
        assertFalse(guard.satellites(Fix(lima.lat, lima.lon, 10.0, now + 3)))
        assertNull(guard.spoofing.value)
    }

    @Test
    fun forgotten() {
        run(30, network = { kyiv }) { kyiv }
        run(10) { lima }
        assertNotNull(guard.spoofing.value)
        guard.forget()
        assertNull(guard.spoofing.value)
        assertEquals(0, run(5) { lima })
        assertNotNull(guard.spoofing.value)
    }

    @Test
    fun limaOverAnyCountry() {
        // Berlin, Vilnius, Tel Aviv, Delhi, Tokyo, Los Angeles, São Paulo, Santiago, Sydney, Lagos: all far from Lima.
        for (mcc in listOf("262", "246", "425", "404", "440", "310", "724", "730", "505", "621")) {
            guard.forget(everything = true)
            assertEquals(mcc, 0, run(5, hear = mcc) { lima })
            assertEquals(mcc, setOf(SpoofGuard.Sign.COUNTRY), guard.spoofing.value!!.signs)
            now += 600_000
        }
    }

    @Test
    fun nearCountryWithNothingToAsk() {
        // Haifa spoofed to Beirut airport (130 km): within Israeli networks' reach, no network location, no files.
        val haifa = LatLon(32.7940, 34.9896)
        val beirut = LatLon(33.8209, 35.4884)
        run(90, hear = "425") { haifa }
        assertEquals(0, run(5, hear = "425") { beirut })
        assertEquals(setOf(SpoofGuard.Sign.JUMP), guard.spoofing.value!!.signs)
        assertEquals(0, run(1_200, hear = "425") { beirut })
        assertNotNull(guard.spoofing.value)
        run(30, hear = "425") { haifa }
        assertNull(guard.spoofing.value)
    }

    @Test
    fun suddenLeapOnTheSameCell() {
        // Seconds after the start nothing is settled, but the current cell can't be heard 200 km away.
        run(12, hear = "901", cell = "901-01-7") { kyiv }
        assertEquals(0, run(5, hear = "901", cell = "901-01-7") { off(kyiv, 200_000.0) })
        assertEquals(setOf(SpoofGuard.Sign.JUMP, SpoofGuard.Sign.CELL), guard.spoofing.value!!.signs)
        run(120, hear = "901", cell = "901-01-7") { off(kyiv, 200_000.0) }
        assertNotNull(guard.spoofing.value)
        run(30, hear = "901", cell = "901-01-7") { kyiv }
        assertNull(guard.spoofing.value)
    }

    @Test
    fun airportOfTheSameCity() {
        // 28 km off: the cell and its station reach both locations, and there is no network location to check.
        val centre = LatLon(55.7520, 37.6175)
        val airport = LatLon(55.5961, 37.2675)
        run(90, hear = "250", station = centre, cell = "250-01-5") { centre }
        assertEquals(0, run(5, hear = "250", station = centre, cell = "250-01-5") { airport })
        assertEquals(0, run(1_200, hear = "250", station = centre, cell = "250-01-5") { airport })
        assertNotNull(guard.spoofing.value)
        run(30, hear = "250", station = centre, cell = "250-01-5") { centre }
        assertNull(guard.spoofing.value)
    }

    @Test
    fun lieIsGivenUpOn() {
        // Only the jump contradicts it: after half an hour the new location is accepted.
        run(90, hear = "250") { LatLon(55.7520, 37.6175) }
        run(1_700, hear = "250") { LatLon(55.5961, 37.2675) }
        assertNotNull(guard.spoofing.value)
        run(200, hear = "250") { LatLon(55.5961, 37.2675) }
        assertNull(guard.spoofing.value)
    }

    @Test
    fun wifiOfAnotherTownThenTheTruth() {
        // Indoors near a router brought from Lviv: fused and network locations say Lviv; the cell is learnt there.
        val lviv = LatLon(49.8397, 24.0297)
        run(90, cell = "255-03-9", network = { lviv }) { lviv }
        // Outdoors GNSS is right at once, the network location later; then the true location is accepted for good.
        run(40, cell = "255-03-9", network = { lviv }) { kyiv }
        run(60, cell = "255-03-9", network = { kyiv }) { kyiv }
        assertNull(guard.spoofing.value)
        assertEquals(60, run(60, cell = "255-03-9", network = { kyiv }) { kyiv })
        assertEquals(60, run(60, cell = "255-03-9") { kyiv })
    }

    @Test
    fun slowPullAwayOnOneCell() {
        // No cell files: the drift leaves both the network location and the first-heard cell behind.
        run(30, cell = "255-03-9", network = { kyiv }) { kyiv }
        run(1_200, cell = "255-03-9", network = { kyiv }) { off(kyiv, it * 60.0) }
        assertNotNull(guard.spoofing.value)
    }

    @Test
    fun driveAcrossCells() {
        // 250 km/h by rail for 30 min, a new cell every 3 km; an hour later back on the first cells, from the far side.
        assertEquals(1_800, run(1_800, hear = "262", cell = null) { i ->
            guard.heard(setOf("262"), setOf("262-01-${i / 43}"), now)
            off(kyiv.let { LatLon(52.5, 13.4) }, 0.0, i * 70.0)
        })
        assertNull(guard.spoofing.value)
        now += 3_600_000
        assertEquals(100, run(100, hear = "262", cell = "262-01-2") { LatLon(52.5, 13.5) })
    }

    // ── Started while spoofed nearby, stations known from cell files ──

    private val b3 = RadioCell(Rat.LTE, CellRole.PRIMARY, mcc = "255", mnc = "03", arfcn = 1500)
    private val b20 = RadioCell(Rat.LTE, CellRole.PRIMARY, mcc = "255", mnc = "01", arfcn = 6300)
    private fun at(id: String, place: LatLon, cell: RadioCell) = listOf(Station.of(id, place.lat, place.lon, cell))

    @Test
    fun reachOfCells() {
        fun near(cell: RadioCell) = Station.of("s", 0.0, 0.0, cell).nearM
        assertEquals(12_000.0, near(b3), 1.0)
        assertEquals(25_000.0, near(b20), 1.0)
        assertEquals(6_000.0, near(RadioCell(Rat.NR, CellRole.PRIMARY, arfcn = 640_000)), 1.0)
        assertEquals(12_000.0, near(RadioCell(Rat.WCDMA, CellRole.PRIMARY, arfcn = 10_700)), 1.0)
        assertEquals(25_000.0, near(RadioCell(Rat.WCDMA, CellRole.PRIMARY, arfcn = 3_000)), 1.0)
        assertEquals(35_000.0, near(RadioCell(Rat.GSM, CellRole.PRIMARY, arfcn = 60)), 1.0)
        // A timing advance overrides the band's reach, nearer or farther.
        assertEquals(3_390.6, near(b3.copy(timingAdvance = 5)), 1.0)
        val far = Station.of("s", 0.0, 0.0, b3.copy(timingAdvance = 400))
        assertEquals(34_248.0, far.nearM, 1.0)
        assertEquals(34_248.0, far.farM, 1.0)
        assertEquals(19_000.0, Station.of("s", 0.0, 0.0, b3, spreadM = 7_000.0).nearM, 1.0)
        assertEquals(60_600.0, Station.of("s", 0.0, 0.0, b3.copy(timingAdvance = 400), taStepM = 144.0).nearM, 1.0)
    }

    @Test
    fun timingAdvanceStep() {
        val served = b3.copy(timingAdvance = 10)
        assertEquals(781.2, served.timingAdvanceMetres(SourceKind.ANDROID.taStepM(TaStep.STANDARD))!!, 0.01)
        assertEquals(1_440.0, served.timingAdvanceMetres(SourceKind.ANDROID.taStepM(TaStep.LONG))!!, 0.01)
        assertEquals(1_440.0, served.timingAdvanceMetres(SourceKind.SHIZUKU.taStepM(TaStep.LONG))!!, 0.01)
        // The modem's own values are always in 16 Ts.
        for (source in SourceKind.entries.filter { it.rooted }) assertEquals(781.2, served.timingAdvanceMetres(source.taStepM(TaStep.LONG))!!, 0.01)
        assertNull(served.copy(rat = Rat.NR).timingAdvanceMetres(TaStep.LONG.metres))
    }

    @Test
    fun startedSpoofedTwentyKilometresOff() {
        guard.begin(now)
        assertEquals(0, run(5, stations = at("kyiv", off(kyiv, 800.0), b3), network = { off(kyiv, 60.0) }) { off(kyiv, 20_000.0) })
        assertEquals(setOf(SpoofGuard.Sign.STATION, SpoofGuard.Sign.NETWORK), guard.spoofing.value!!.signs)
        assertEquals(0, run(600, stations = at("kyiv", off(kyiv, 800.0), b3), network = { off(kyiv, 60.0) }) { off(kyiv, 20_000.0) })
        run(30, stations = at("kyiv", off(kyiv, 800.0), b3), network = { off(kyiv, 60.0) }) { kyiv }
        assertNull(guard.spoofing.value)
    }

    @Test
    fun startedSpoofedSevenKilometresOff() {
        // The timing advance says 400 m; the network location is from Wi-Fi.
        guard.begin(now)
        val near = at("kyiv", off(kyiv, 500.0), b3.copy(timingAdvance = 5))
        assertEquals(0, run(5, stations = near, network = { off(kyiv, 60.0) }) { off(kyiv, 7_000.0) })
        assertNotNull(guard.spoofing.value)
    }

    @Test
    fun stationKnownLater() {
        // The station database loads seconds after the start: fixes the network location doubts wait for it.
        guard.begin(now)
        net(kyiv)
        assertEquals(0, run(6, network = { kyiv }) { off(kyiv, 20_000.0) })
        assertNull(guard.spoofing.value)
        assertEquals(0, run(3, stations = at("kyiv", kyiv, b3), network = { kyiv }) { off(kyiv, 20_000.0) })
        assertNotNull(guard.spoofing.value)
    }

    @Test
    fun startedSpoofedWithTwoSims() {
        // No network location: two operators' stations agree on the spoof.
        guard.begin(now)
        val both = at("ks", off(kyiv, 800.0), b3) + at("vf", off(kyiv, -600.0), b3)
        assertEquals(0, run(5, stations = both) { off(kyiv, 45_000.0) })
        assertEquals(setOf(SpoofGuard.Sign.STATION), guard.spoofing.value!!.signs)
        assertEquals(0, run(300, stations = both) { off(kyiv, 45_000.0) })
        run(30, stations = both) { kyiv }
        assertNull(guard.spoofing.value)
    }

    @Test
    fun startedSpoofedAndHandedOver() {
        // One SIM, no network location: the station before the handover counts as the second.
        guard.begin(now)
        assertEquals(0, run(4, stations = at("a", kyiv, b3)) { off(kyiv, 45_000.0) })
        assertNull(guard.spoofing.value)
        assertEquals(0, run(3, stations = at("b", off(kyiv, 0.0, 1_500.0), b3)) { off(kyiv, 45_000.0) })
        assertNotNull(guard.spoofing.value)
    }

    @Test
    fun startedSpoofedWithOneStation() {
        guard.begin(now)
        assertEquals(0, run(30, stations = at("a", kyiv, b3)) { off(kyiv, 45_000.0) })
        assertNotNull(guard.spoofing.value)
    }

    @Test
    fun startedSpoofedWithOneStationByItsAdvance() {
        // 20 km is within B3's reach, but the timing advance says 400 m; a stale advance of a few km proves nothing.
        guard.begin(now)
        assertEquals(0, run(30, stations = at("a", kyiv, b3.copy(timingAdvance = 5))) { off(kyiv, 20_000.0) })
        assertNotNull(guard.spoofing.value)
        guard.forget(everything = true)
        now += 600_000
        guard.begin(now)
        run(60, stations = at("a", kyiv, b3.copy(timingAdvance = 0))) { off(kyiv, 8_000.0) }
        assertNull(guard.spoofing.value)
    }

    @Test
    fun stationInTheWrongPlace() {
        // The only station is 80 km off in the database, with no network location: true fixes are flagged at first,
        // then accepted once the phone is on other cells.
        guard.begin(now)
        run(30, stations = at("wrong", off(kyiv, 80_000.0), b3)) { kyiv }
        assertNotNull(guard.spoofing.value)
        run(260, stations = at("right", off(kyiv, 900.0), b3)) { kyiv }
        assertNull(guard.spoofing.value)
        assertEquals(60, run(60, stations = at("right", off(kyiv, 900.0), b3)) { kyiv })
        // With a network location the wrong station is ignored from the start.
        guard.forget(everything = true)
        now += 600_000
        assertEquals(60, run(60, stations = at("wrong", off(kyiv, 80_000.0), b3), network = { kyiv }) { kyiv })
    }

    @Test
    fun farCellIsNotALie() {
        // B3 over water, 22 km from its station, no network location: accepted after a moment; B20 at 20 km at once.
        guard.begin(now)
        val taken = run(60, stations = at("sea", off(kyiv, 22_000.0), b3)) { kyiv }
        assertTrue("$taken", taken in 45..51)
        assertNull(guard.spoofing.value)
        guard.forget(everything = true)
        now += 600_000
        assertEquals(60, run(60, stations = at("steppe", off(kyiv, 20_000.0), b20)) { kyiv })
    }

    @Test
    fun firstFixWaitsForAWitness() {
        guard.begin(now)
        assertEquals(0, run(3) { kyiv })
        assertEquals(10, run(10) { kyiv })
        // With a network location they don't wait.
        guard.forget(everything = true)
        now += 600_000
        guard.begin(now)
        assertEquals(10, run(10, network = { kyiv }) { kyiv })
    }

    @Test
    fun cellIsTheSameWhicheverReads() {
        assertEquals("255-03-28595743", SpoofGuard.cellKey("255", "03", 26768, 28595743, wide = true))
        assertEquals("255-03-1205-40123", SpoofGuard.cellKey("255", "03", 1205, 40123, wide = false))
        assertNull(SpoofGuard.cellKey("255", "03", 1, null, wide = true))
    }

    @Test
    fun reachOfNetworks() {
        // Each country's own territory, remote islands included.
        val own = mapOf(
            "310" to listOf(21.31 to -157.86, 64.84 to -147.72, 13.44 to 144.79, 18.47 to -66.11, 51.88 to -176.65, 52.8 to 173.2),
            "208" to listOf(48.85 to 2.35, 41.93 to 8.74, 14.6 to -61.07, -20.88 to 55.45), "214" to listOf(28.12 to -15.43, 35.29 to -2.94),
            "268" to listOf(37.74 to -25.67, 32.65 to -16.91), "242" to listOf(78.22 to 15.65, 69.65 to 18.96), "290" to listOf(64.18 to -51.69),
            "530" to listOf(-36.85 to 174.76, -43.95 to -176.55), "542" to listOf(-18.14 to 178.44, -16.5 to -179.9), "505" to listOf(-10.42 to 105.68, -29.03 to 167.95, -12.19 to 96.83),
            "730" to listOf(-27.15 to -109.43, -53.16 to -70.91, -62.2 to -58.96), "740" to listOf(-0.74 to -90.31), "724" to listOf(-3.85 to -32.42),
            "405" to listOf(11.62 to 92.73), "510" to listOf(-2.53 to 140.72), "440" to listOf(26.21 to 127.68, 43.06 to 141.35), "250" to listOf(43.1 to 131.9, 54.7 to 20.5, 66.0 to -171.0),
            "286" to listOf(35.18 to 33.36), "338" to listOf(13.1 to -59.6, 17.97 to -76.79), "658" to listOf(-15.92 to -5.71, -7.93 to -14.41, -37.07 to -12.31),
        )
        for ((mcc, places) in own) for ((lat, lon) in places) assertFalse("$mcc $lat $lon", NetworkReach.beyond(mcc, lat, lon))
        for ((lat, lon) in listOf(48.44 to 22.72, 52.36 to 33.2, 44.39 to 33.8, 49.3 to 40.2, 45.2 to 28.3, 46.35 to 30.7)) {
            assertFalse(NetworkReach.beyond("255", lat, lon))
        }
        assertFalse(NetworkReach.beyond("716", lima.lat, lima.lon))
        assertFalse(NetworkReach.beyond("901", lima.lat, lima.lon))
        val others = NetworkReach.codes - setOf("716")
        assertEquals(240, others.size)
        assertEquals(emptyList<String>(), others.filterNot { NetworkReach.beyond(it, lima.lat, lima.lon) }.sorted())
        // Where phones in the Middle East and the Baltic region get spoofed to.
        assertTrue(NetworkReach.beyond("425", 30.1219, 31.4056))
        assertTrue(NetworkReach.beyond("255", 55.5961, 37.2675))
        assertTrue(NetworkReach.beyond("415", 41.2753, 28.7519))
    }

    // ── The satellites' time ──

    private fun gap(seconds: Double, exact: Boolean = true) = SkyClock.Gap((seconds * 1000).toLong(), exact)
    private val right = { _: Int -> gap(-0.4) }

    @Test
    fun falseTimeWithNothingElseToAsk() {
        // Started while spoofed two kilometres off: no network location, no stations; only the time is an hour and a bit off.
        run(5, hear = null, time = right) { kyiv }
        now += 600_000
        guard.begin(now)
        assertEquals(0, run(30, hear = null, time = { gap(-4_123.0) }) { off(kyiv, 2_000.0) })
        assertEquals(setOf(SpoofGuard.Sign.CLOCK), guard.spoofing.value!!.signs)
        assertTrue(said.last(), "its time -4123 s off" in said.last())
        // Never back while the time is false; back soon after it is right.
        assertEquals(0, run(2_400, hear = null, time = { gap(-4_123.0) }) { off(kyiv, 2_000.0) })
        run(40, hear = null, time = right) { kyiv }
        assertNull(guard.spoofing.value)
    }

    @Test
    fun rightTimeEndsANearSpoof() {
        // The spoof was 400 m off, and nothing else tells the places apart: true fixes must not wait half an hour.
        for (settled in listOf(true, false)) {
            guard.forget(everything = true)
            now += 600_000
            guard.begin(now)
            if (settled) run(120, hear = null, time = right) { kyiv } else run(1, hear = null, time = right) { kyiv }
            if (!settled) now += 600_000
            run(60, hear = null, time = { gap(-4_123.0) }) { off(kyiv, 400.0) }
            assertNotNull("$settled", guard.spoofing.value)
            val taken = run(60, hear = null, time = right) { kyiv }
            assertNull("$settled", guard.spoofing.value)
            assertTrue("$settled $taken", taken in 40..50)
        }
        // Right time alone does not bring back a place the network denies.
        run(30, network = { kyiv }, time = right) { kyiv }
        run(20, network = { kyiv }, time = { gap(-4_123.0) }) { lima }
        assertEquals(0, run(120, network = { kyiv }, time = right) { lima })
    }

    @Test
    fun falseTimeWhilePulledAwaySlowly() {
        // No jump and no witness: from a settled location the spoof takes over in place.
        run(120, hear = null, time = right) { kyiv }
        val taken = run(60, hear = null, time = { gap(95.0) }) { off(kyiv, it * 15.0) }
        assertTrue("$taken", taken <= 5)
        assertEquals(setOf(SpoofGuard.Sign.CLOCK), guard.spoofing.value!!.signs)
    }

    @Test
    fun receiverThatNeverToldTheTime() {
        // A faulty driver: the time is always false, the place true.
        assertEquals(300, run(300, hear = null, time = { gap(4_123.0) }) { off(kyiv, it * 20.0) })
        assertNull(guard.spoofing.value)
        assertFalse(guard.clockProven)
    }

    @Test
    fun oneFalseReadingIsNothing() {
        assertEquals(600, run(600, hear = null, time = { if (it > 90 && it % 7 == 0) gap(500.0) else gap(0.0) }) { off(kyiv, it * 20.0) })
        assertNull(guard.spoofing.value)
    }

    @Test
    fun falseTimeAtTheRightPlace() {
        // An exact network location is right there too: nothing to protect from.
        run(5, time = right, network = { kyiv }) { kyiv }
        assertEquals(300, run(300, time = { gap(4_123.0) }, network = { kyiv }) { off(kyiv, 20.0) })
        assertNull(guard.spoofing.value)
        // It leaves that place: spoofed.
        run(300, time = { gap(4_123.0) }, network = { kyiv }) { off(kyiv, it * 30.0) }
        assertNotNull(guard.spoofing.value)
    }

    @Test
    fun phoneClockIsNoProofByItself() {
        // Before Android 13 only the phone's own clock is known, and it may be wrong after a start without internet.
        run(5, hear = null, time = { gap(0.0, exact = false) }) { kyiv }
        // Unsettled yet, it only waits ten seconds for other evidence.
        val taken = run(300, hear = null, time = { gap(4_123.0, exact = false) }) { off(kyiv, it * 20.0) }
        assertTrue("$taken", taken in 285..299)
        assertNull(guard.spoofing.value)
        // With the network location against the fix as well, it is.
        guard.forget(everything = true)
        now += 600_000
        guard.begin(now)
        assertEquals(0, run(5, network = { kyiv }, time = { gap(4_123.0, exact = false) }) { off(kyiv, 20_000.0) })
        assertEquals(setOf(SpoofGuard.Sign.NETWORK, SpoofGuard.Sign.CLOCK), guard.spoofing.value!!.signs)
        // True fixes come back although the phone's clock stays wrong.
        run(40, network = { kyiv }, time = { gap(4_123.0, exact = false) }) { kyiv }
        assertNull(guard.spoofing.value)
    }

    @Test
    fun weekNumberStuckAfterSpoofing() {
        // The place and the time of the week are true again, the date is 1024 weeks back: not held against the fix.
        run(30, network = { kyiv }, time = right) { kyiv }
        run(60, network = { kyiv }, time = { gap(-4_123.0) }) { lima }
        run(40, network = { kyiv }, time = { gap(-619_315_200.0 + 3) }) { kyiv }
        assertNull(guard.spoofing.value)
        assertEquals(300, run(300, time = { gap(-619_315_200.0 + 3) }) { off(kyiv, it * 20.0) })
    }
}
