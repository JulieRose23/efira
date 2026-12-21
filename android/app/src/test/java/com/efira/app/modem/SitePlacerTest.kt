package com.efira.app.modem

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.log10

class SitePlacerTest {
    private val lat = 51.27
    private val lon = 6.52

    /** A place so many metres east and north of the site. */
    private fun at(east: Double, north: Double) = LatLon(lat + north / 111_195, lon + east / (111_195 * cos(Math.toRadians(lat))))

    /** What a phone there sees of the site's [cell]: levels by the usual law, the distance to a whole step of 78 m. */
    private fun sight(east: Double, north: Double, cell: Long = 1, timed: Boolean = true, off: Double = 0.0): Sight {
        val away = hypot(east, north)
        val step = RadioCell.LTE_TA_STEP_M
        return at(east, north).let { Sight(cell, it.lat, it.lon, -95 - 30 * log10(away / 1000), if (timed) Math.round(away / step) * step + off else null) }
    }

    private fun off(place: WorkedOutPlace) = Geo.distance(lat, lon, place.lat, place.lon)

    @Test
    fun distancesFromSeveralSidesGiveThePlace() {
        val found = SitePlacer.place(listOf(sight(800.0, 100.0), sight(-300.0, 900.0), sight(100.0, -1200.0, cell = 2)))!!
        assertTrue("${off(found)} m off", off(found) < 60)
        assertTrue("±${found.radiusM}", found.radiusM < 250)
        assertTrue(off(found) <= found.radiusM)
    }

    @Test
    fun oneWrongDistanceDoesNotPullTheRest() {
        val right = listOf(sight(800.0, 100.0), sight(700.0, 500.0), sight(-300.0, 900.0), sight(-600.0, 400.0), sight(100.0, -1200.0, cell = 2))
        val found = SitePlacer.place(right + sight(500.0, -600.0, cell = 2, off = 3_000.0))!!
        assertTrue("${off(found)} m off", off(found) < 100)
    }

    @Test
    fun onePlaceIsARingOfPlaces() {
        val found = SitePlacer.place(listOf(sight(1500.0, 0.0)))!!
        assertTrue("±${found.radiusM}", found.radiusM > SitePlacer.USABLE_M)
    }

    @Test
    fun betweenPlacesAsLikelyItIsInTheMiddle() {
        // A ring of 156 m about the phone: the site may be on any side of it.
        val found = SitePlacer.place(listOf(sight(150.0, 0.0)))!!
        val phone = at(150.0, 0.0)
        assertTrue("${Geo.distance(phone.lat, phone.lon, found.lat, found.lon)} m from the phone", Geo.distance(phone.lat, phone.lon, found.lat, found.lon) < 60)
        assertTrue("${off(found)} m off, ±${found.radiusM}", off(found) <= found.radiusM && found.radiusM < 400)
    }

    @Test
    fun underTheMastOnePlaceIsEnough() {
        val found = SitePlacer.place(listOf(Sight(1, lat, lon, -70.0, 0.0)))!!
        assertTrue(found.usable)
        assertTrue("${off(found)} m off, ±${found.radiusM}", off(found) < 100 && found.radiusM < 300)
        assertFalse("not by the level, however strong", SitePlacer.place(listOf(Sight(1, lat, lon, -70.0, null)))!!.usable)
    }

    @Test
    fun oneNumberOnTwoMastsIsNoPlace() {
        // Half of the distances are to another mast, four kilometres east.
        val other = listOf(300.0 to 200.0, -400.0 to 100.0, 100.0 to -500.0, -200.0 to -300.0).map { (east, north) -> sight(east, north, cell = 7).let { Sight(7, it.lat, it.lon + 0.0575, it.rsrp, it.distanceM) } }
        val one = listOf(sight(800.0, 100.0), sight(700.0, 500.0), sight(-300.0, 900.0), sight(-600.0, 400.0), sight(100.0, -900.0))
        assertTrue(SitePlacer.place(one)!!.usable)
        assertFalse(SitePlacer.place(one + other)!!.usable)
    }

    @Test
    fun onAStraightRoadTheRadiusHoldsTheMirrorPointToo() {
        // The site is 400 m beside the road: 400 m on the other side fits as well.
        val found = SitePlacer.place((-5..5).map { sight(it * 300.0, -400.0) })!!
        assertTrue("±${found.radiusM}", found.radiusM > 400)
        assertTrue(off(found) <= found.radiusM + 60)
        val turned = SitePlacer.place((-5..5).map { sight(it * 300.0, -400.0) } + (1..3).map { sight(900.0, -400.0 + it * 300) })!!
        assertTrue("a turn decides: ${off(turned)} m off, ±${turned.radiusM}", off(turned) < 60 && turned.radiusM < 200)
    }

    @Test
    fun levelsAloneAreNotEnough() {
        val found = SitePlacer.place((-5..5).map { sight(it * 300.0, -400.0, timed = false) })!!
        assertFalse(found.usable)
        assertNull(SitePlacer.place(emptyList()))
    }

    @Test
    fun sightsOfOneSpotAreJoinedAndTheMostTellingAreKept() {
        val twice = SitePlacer.add(listOf(Sight(1, lat, lon, -80.0, 156.24)), Sight(1, lat, lon, -84.0, null))
        assertEquals(listOf(-82.0), twice.map { it.rsrp })
        assertEquals("a reading without a distance leaves it", listOf(156.24), twice.map { it.distanceM })
        assertEquals(2, twice.single().count)
        assertEquals("another cell is another", 2, SitePlacer.add(twice, Sight(2, lat, lon, -84.0, null)).size)
        var all = emptyList<Sight>()
        for (n in 0 until 100) all = SitePlacer.add(all, sight(1000.0 + n * 60, 0.0, timed = n % 4 == 0))
        assertEquals(SitePlacer.MOST, all.size)
        assertEquals("with a distance first", 25, all.count { it.distanceM != null })
    }
}
