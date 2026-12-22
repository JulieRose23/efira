package com.efira.app.map

import com.efira.app.core.TrackMetric
import com.efira.app.modem.LatLon
import com.efira.app.modem.Rat
import com.efira.app.modem.Sample
import com.efira.app.modem.log.Timed
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ModemTrackTest {
    private val green = 0xFF20A040.toInt()
    private val red = 0xFFC03030.toInt()
    private val grey = 0xFF808080.toInt()
    private val level = { value: Double, _: Rat -> if (value >= -95) green else red }

    /** One fix per second, about 11 m apart heading north. */
    private fun walk(count: Int, from: Long = 0, lat: Double = 50.44): List<Timed<LatLon>> =
        List(count) { Timed(from + it * 1_000L, LatLon(lat + it * 0.0001, 8.52)) }

    private fun sample(at: Long, cell: Long?, rsrp: Double?) = Sample(
        at = at, cellId = cell, rsrp = rsrp, rsrq = null, sinr = null, rssi = null, s1Rsrp = null, s1Sinr = null, s1Rssi = null,
        pusch = null, down = null, up = null, rbs = null, mods = null, ulMods = null, ranks = null,
    )

    private fun runs(view: ModemTrackView) = JSONObject(view.dots).getJSONArray("features")

    private fun dots(view: ModemTrackView) =
        (0 until runs(view).length()).sumOf { runs(view).getJSONObject(it).getJSONObject("geometry").getJSONArray("coordinates").length() }

    @Test
    fun everyReadingIsADotAndARunOfOneColourIsOneFeature() {
        val places = walk(10)
        // Good for the first five seconds, then bad: two runs of dots, five each.
        val samples = List(10) { sample(it * 1_000L, 1_000_001L, if (it < 5) -85.0 else -110.0) }
        val view = ModemTrack.build(places, samples, TrackMetric.RSRP, level, grey)
        val features = runs(view)
        assertEquals(2, features.length())
        for (index in 0 until 2) assertEquals("MultiPoint", features.getJSONObject(index).getJSONObject("geometry").getString("type"))
        assertEquals("#20A040", features.getJSONObject(0).getJSONObject("properties").getString("c"))
        assertEquals("#C03030", features.getJSONObject(1).getJSONObject("properties").getString("c"))
        assertEquals(5, features.getJSONObject(0).getJSONObject("geometry").getJSONArray("coordinates").length())
        assertEquals(5, features.getJSONObject(1).getJSONObject("geometry").getJSONArray("coordinates").length())
    }

    @Test
    fun aRateColoursOnlyWhileDataMoves() {
        val places = walk(4)
        // 250 Mbps, idle background traffic, no rate, 5 Mbps.
        val rates = listOf(250.0, 0.05, null, 5.0)
        val samples = rates.mapIndexed { index, rate ->
            Sample(
                at = index * 1_000L, cellId = 1L, rsrp = -80.0, rsrq = null, sinr = null, rssi = null, s1Rsrp = null, s1Sinr = null,
                s1Rssi = null, pusch = null, down = rate, up = null, rbs = null, mods = null, ulMods = null, ranks = null,
            )
        }
        val fast = { value: Double, _: Rat -> if (value >= 100) green else red }
        val view = ModemTrack.build(places, samples, TrackMetric.DOWN, fast, grey)
        val features = runs(view)
        assertEquals(listOf("#20A040", "#808080", "#C03030"), List(features.length()) { features.getJSONObject(it).getJSONObject("properties").getString("c") })
        // Idle time is no data, not a slow link.
        assertEquals(null, ModemTrack.valueOf(samples[1], TrackMetric.DOWN))
        assertEquals(250.0, ModemTrack.valueOf(samples[0], TrackMetric.DOWN)!!.first, 0.0)
        assertEquals(null, ModemTrack.valueOf(samples[0], TrackMetric.UP))
    }

    @Test
    fun aGapInTimeIsNotWalked() {
        val places = walk(4) + walk(4, from = 120_000, lat = 50.4405)
        val samples = (places.map { sample(it.at, 1L, -80.0) })
        val view = ModemTrack.build(places, samples, TrackMetric.RSRP, level, grey)
        assertEquals(8, dots(view))
        // Only the walked stretches count: three of about 11 m on each side.
        assertTrue(view.stats.metres in 60.0..70.0)
    }

    @Test
    fun aJumpIsNotWalked() {
        // A stale fix 900 m away, a second before the walk: it gets a dot but adds no distance.
        val places = listOf(Timed(0L, LatLon(50.432, 8.52))) + walk(4, from = 1_000)
        val view = ModemTrack.build(places, places.map { sample(it.at, 1L, -80.0) }, TrackMetric.RSRP, level, grey)
        assertEquals(5, dots(view))
        assertTrue(view.stats.metres in 30.0..35.0)
    }

    @Test
    fun handoversAreCountedAndMarkedOnTheReadingsDot() {
        val places = walk(10)
        val samples = List(10) { sample(it * 1_000L + 200, if (it < 4) 256L * 110_000 + 1 else if (it < 8) 256L * 110_001 + 2 else 256L * 110_002 + 3, -90.0) }
        val view = ModemTrack.build(places, samples, TrackMetric.CELL, level, grey)
        assertEquals(2, view.stats.handovers)
        assertEquals(3, view.cells.size)
        val marks = JSONObject(view.marks).getJSONArray("features")
        assertEquals(2, marks.length())
        // The second handover at 8.2 s sits on the 8 s fix, the last before it.
        val at = marks.getJSONObject(1).getJSONObject("geometry").getJSONArray("coordinates")
        assertEquals(50.44 + 8 * 0.0001, at.getDouble(1), 1e-9)
        assertEquals(8_200L, marks.getJSONObject(1).getJSONObject("properties").getLong("t"))
        // Each cell in its own colour, in the order they served.
        val colors = (0 until runs(view).length()).map { runs(view).getJSONObject(it).getJSONObject("properties").getString("c") }
        assertEquals(listOf(0, 1, 2).map { ModemTrack.hex(ModemTrack.cellColor(it)) }, colors)
    }

    @Test
    fun aStandingPhoneGetsADotForEveryReading() {
        // One fix, then readings 250 ms apart, alternating good and bad: each is drawn over the previous, as
        // one-dot runs.
        val places = listOf(Timed(0L, LatLon(50.44, 8.52)))
        val samples = List(8) { sample(it * 250L, 1L, if (it % 2 == 0) -85.0 else -110.0) }
        val view = ModemTrack.build(places, samples, TrackMetric.RSRP, level, grey)
        assertEquals(8, view.size)
        assertEquals(8, runs(view).length())
        assertEquals("#C03030", runs(view).getJSONObject(7).getJSONObject("properties").getString("c"))
    }

    @Test
    fun readingsFasterThanTheFixesTakeTheLastFix() {
        // One fix per second, four readings per second: each reading sits on the fix before it; the same colour on
        // the same place is one dot.
        val places = walk(3)
        val samples = List(12) { sample(it * 250L, 1L, if (it == 5) -110.0 else -85.0) }
        val view = ModemTrack.build(places, samples, TrackMetric.RSRP, level, grey)
        // Fix 0: one green; fix 1: green, red, green; fix 2: one green.
        assertEquals(5, view.size)
        val second = runs(view).getJSONObject(1).getJSONObject("geometry").getJSONArray("coordinates").getJSONArray(0)
        assertEquals(50.44 + 0.0001, second.getDouble(1), 1e-9)
    }

    @Test
    fun aFixOlderThanAMinuteIsNoPlace() {
        // Location lost after the first fix: readings more than a minute later get no dot.
        val places = listOf(Timed(0L, LatLon(50.44, 8.52)))
        val samples = List(5) { sample(it * 30_000L, 1L, if (it % 2 == 0) -85.0 else -110.0) }
        val view = ModemTrack.build(places, samples, TrackMetric.RSRP, level, grey)
        assertEquals(3, view.size)
    }

    @Test
    fun aReadingBeforeTheFirstFixTakesTheNextOne() {
        val places = walk(2, from = 3_000)
        val samples = listOf(sample(0, 1L, -110.0), sample(3_000, 1L, -85.0), sample(4_000, 1L, -85.0))
        val view = ModemTrack.build(places, samples, TrackMetric.RSRP, level, grey)
        assertEquals(3, view.size)
        assertEquals("#C03030", runs(view).getJSONObject(0).getJSONObject("properties").getString("c"))
    }

    @Test
    fun noReadingNearAFixIsNoData() {
        val places = walk(5)
        val view = ModemTrack.build(places, listOf(sample(-60_000, 1L, -80.0)), TrackMetric.RSRP, level, grey)
        assertEquals("#808080", runs(view).getJSONObject(0).getJSONObject("properties").getString("c"))
        assertNotNull(view.bounds)
    }

    @Test
    fun nsaColoursByTheNrLegOnItsOwnScaleUnlessTurnedOff() {
        val places = walk(3)
        fun reading(at: Long, nr: Double?) = Sample(
            at = at, cellId = 1L, rsrp = -99.0, rsrq = -8.0, sinr = 14.0, rssi = null, s1Rsrp = null, s1Sinr = null, s1Rssi = null,
            pusch = null, down = null, up = null, rbs = null, mods = null, ulMods = null, ranks = null,
            nrRsrp = nr, nrSinr = nr?.let { 9.0 }, rat = Rat.LTE,
        )
        // NSA, NSA, then no leg: two dots on the NR scale (blue here), the last on LTE's.
        val samples = listOf(reading(0, -109.6), reading(1_000, -112.0), reading(2_000, null))
        val blue = 0xFF2060C0.toInt()
        val byRat = { value: Double, rat: Rat -> if (rat == Rat.NR) blue else if (value >= -100) green else red }
        fun colours(view: ModemTrackView) = (0 until runs(view).length()).map { runs(view).getJSONObject(it).getJSONObject("properties").getString("c") }
        assertEquals(listOf("#2060C0", "#20A040"), colours(ModemTrack.build(places, samples, TrackMetric.RSRP, byRat, grey)))
        // SINR also comes from the leg; the leg has no RSRQ, so the anchor's is used.
        assertEquals(listOf("#2060C0", "#20A040"), colours(ModemTrack.build(places, samples, TrackMetric.SINR, byRat, grey)))
        assertEquals(listOf("#20A040"), colours(ModemTrack.build(places, samples, TrackMetric.RSRQ, { _, rat -> if (rat == Rat.NR) blue else green }, grey)))
        // With nsaLeg off: the LTE anchor throughout.
        assertEquals(listOf("#20A040"), colours(ModemTrack.build(places, samples, TrackMetric.RSRP, byRat, grey, nsaLeg = false)))
    }

    @Test
    fun nrOnlyDrawsReadingsWithNrAndKeepsEveryCell() {
        // Plus a fix with no reading near it, which is a no-data dot only with every reading shown.
        val places = walk(6) + Timed(20_000L, LatLon(50.45, 8.52))
        fun reading(at: Long, cell: Long, rat: Rat, rsrp: Double?, nr: Double? = null) = Sample(
            at = at, cellId = cell, rsrp = rsrp, rsrq = null, sinr = null, rssi = null, s1Rsrp = null, s1Sinr = null, s1Rssi = null,
            pusch = null, down = null, up = null, rbs = null, mods = null, ulMods = null, ranks = null, nrRsrp = nr, rat = rat,
        )
        // LTE alone, NSA, NSA on the next cell, LTE alone again, SA, then UMTS.
        val samples = listOf(
            reading(0, 1L, Rat.LTE, -99.0), reading(1_000, 1L, Rat.LTE, -99.0, -110.0), reading(2_000, 2L, Rat.LTE, -90.0, -95.0),
            reading(3_000, 3L, Rat.LTE, -85.0), reading(4_000, 4L, Rat.NR, -80.0), reading(5_000, 5L, Rat.WCDMA, -70.0),
        )
        assertEquals(7, ModemTrack.build(places, samples, TrackMetric.RSRP, level, grey).size)
        val view = ModemTrack.build(places, samples, TrackMetric.RSRP, level, grey, nrOnly = true)
        assertEquals(listOf(1_000L, 2_000L, 4_000L), view.points.at.toList())
        // Handovers marked only onto a shown dot (to cells 2 and 4), yet all four counted.
        assertEquals(2, JSONObject(view.marks).getJSONArray("features").length())
        assertEquals(4, view.stats.handovers)
        assertEquals(listOf(1L, 2L, 3L, 4L, 5L), view.cells)
        assertEquals(listOf(1L, 2L, 4L), view.runs.map { it.cell })
    }

    @Test
    fun rssiRsrqAndTxPowerColourByTheirOwnNumbers() {
        val places = walk(3)
        fun reading(at: Long, rsrq: Double?, rssi: Double?, pusch: Double?) = Sample(
            at = at, cellId = 1L, rsrp = -80.0, rsrq = rsrq, sinr = null, rssi = rssi, s1Rsrp = null, s1Sinr = null, s1Rssi = null,
            pusch = pusch, down = null, up = null, rbs = null, mods = null, ulMods = null, ranks = null,
        )
        val samples = listOf(reading(0, -8.0, -70.0, 3.0), reading(1_000, -18.0, -100.0, null), reading(2_000, null, null, 21.0))
        fun colours(metric: TrackMetric, good: (Double) -> Boolean) =
            ModemTrack.build(places, samples, metric, { value, _ -> if (good(value)) green else red }, grey).let { view ->
                (0 until runs(view).length()).map { runs(view).getJSONObject(it).getJSONObject("properties").getString("c") }
            }
        assertEquals(listOf("#20A040", "#C03030", "#808080"), colours(TrackMetric.RSSI) { it > -90 })
        assertEquals(listOf("#20A040", "#C03030", "#808080"), colours(TrackMetric.RSRQ) { it > -12 })
        assertEquals(listOf("#20A040", "#808080", "#C03030"), colours(TrackMetric.TX_POWER) { it < 10 })
    }

    @Test
    fun everyDotKeepsItsMomentForATap() {
        // A reading 0.5 s after the first, same colour and fix, gets no dot or moment of its own. A fix with no
        // reading near it is a no-data dot at the fix's moment.
        val places = walk(3) + Timed(20_000L, LatLon(50.45, 8.52))
        val samples = listOf(sample(0, 1L, -80.0), sample(500, 1L, -80.0), sample(1_000, 1L, -80.0), sample(2_000, 1L, -110.0))
        val view = ModemTrack.build(places, samples, TrackMetric.RSRP, level, grey)
        assertEquals(view.size, view.points.size)
        assertEquals(listOf(0L, 1_000L, 2_000L, 20_000L), view.points.at.toList())
        assertEquals(50.45, view.points.lat[3], 1e-9)
        assertEquals(8.52, view.points.lon[3], 1e-9)
        // A long walk: every dot is kept.
        val long = walk(200)
        val walked = ModemTrack.build(long, long.map { sample(it.at, 1L, -80.0) }, TrackMetric.RSRP, level, grey)
        assertEquals(200, walked.points.size)
        assertEquals(199_000L, walked.points.at[199])
        assertEquals(long[199].value.lat, walked.points.lat[199], 1e-9)
    }

    @Test
    fun theTrackIsCutAtAMomentByWholeFeaturesAndTheHeadOfOne() {
        // A long walk of one colour, then another: features of 64 dots at most, each with the moment of its last dot.
        val places = walk(200)
        val samples = places.map { sample(it.at, 1L, if (it.at < 150_000) -80.0 else -110.0) }
        val view = ModemTrack.build(places, samples, TrackMetric.RSRP, level, grey)
        val features = List(runs(view).length()) { runs(view).getJSONObject(it) }
        assertEquals(listOf(64, 64, 22, 50), features.map { it.getJSONObject("geometry").getJSONArray("coordinates").length() })
        assertEquals(listOf(63_000L, 127_000L, 149_000L, 199_000L), features.map { it.getJSONObject("properties").getLong("e") })
        val points = view.points
        fun head(moment: Long): JSONObject? = JSONObject(points.head(points.upTo(moment))).getJSONArray("features").let { if (it.length() == 0) null else it.getJSONObject(0) }
        // At every moment, the features ended by it plus the head are exactly the dots passed by it.
        for (moment in -500L..200_000L step 500L) {
            val whole = features.filter { it.getJSONObject("properties").getLong("e") <= moment }.sumOf { it.getJSONObject("geometry").getJSONArray("coordinates").length() }
            val rest = head(moment)?.getJSONObject("geometry")?.getJSONArray("coordinates")?.length() ?: 0
            assertEquals(places.count { it.at <= moment }, whole + rest)
        }
        // The head's dots begin where its feature does, in its colour.
        val head = head(152_000L)!!
        assertEquals("#C03030", head.getJSONObject("properties").getString("c"))
        assertEquals(3, head.getJSONObject("geometry").getJSONArray("coordinates").length())
        assertEquals(places[150].value.lat, head.getJSONObject("geometry").getJSONArray("coordinates").getJSONArray(0).getDouble(1), 1e-9)
        // Nothing to cut: before the first dot, at a feature's end, at the last dot.
        for (moment in listOf(-1L, 63_000L, 149_000L, 199_000L)) assertEquals(null, head(moment))
        assertEquals(MapEngine.EMPTY, TrackPoints.NONE.head(TrackPoints.NONE.upTo(5L)))
    }

    @Test
    fun aReadingOutOfOrderDoesNotLeaveItsFeatureBehind() {
        // The modem clock ran ahead for one reading: a feature is passed only when all its dots are.
        val places = walk(5)
        val samples = listOf(0L, 1_000L, 3_500L, 3_000L, 4_000L).map { sample(it, 1L, -80.0) }
        val view = ModemTrack.build(places, samples, TrackMetric.RSRP, level, grey)
        assertEquals(4_000L, runs(view).getJSONObject(0).getJSONObject("properties").getLong("e"))
        assertEquals(2, view.points.upTo(3_200L))
        assertEquals(setOf(0), view.points.cellsWithin(doubleArrayOf(8.0, 50.0, 9.0, 51.0), 1))
        assertEquals(emptySet<Int>(), view.points.cellsWithin(doubleArrayOf(8.0, 50.0, 9.0, 51.0), 0))
    }

    @Test
    fun eachServingCellKeepsHowItServed() {
        // A for 3 s, B for 2 s (its last reading counts no longer than the reach across the gap), A again later.
        val samples = listOf(
            sample(0, 1L, -80.0), sample(1_000, 1L, -80.0), sample(2_000, 1L, -80.0),
            sample(3_000, 2L, -90.0), sample(4_000, 2L, -90.0),
            sample(4_500, null, null),
            sample(30_000, 1L, -85.0), sample(31_000, 1L, -85.0),
        )
        val view = ModemTrack.build(walk(2), samples, TrackMetric.RSRP, level, grey)
        assertEquals(listOf(1L, 2L), view.served.map { it.id })
        val a = view.served[0]
        val b = view.served[1]
        assertEquals(listOf(0, 1), view.served.map { it.index })
        assertEquals(0L, a.firstAt)
        assertEquals(31_000L, a.lastAt)
        assertEquals(4_000L, a.servedMs)
        assertEquals(2, a.times)
        assertEquals(3_000L, b.firstAt)
        assertEquals(4_000L, b.lastAt)
        assertEquals(1_500L, b.servedMs)
        assertEquals(1, b.times)
    }

    @Test
    fun aMomentIsPlacedWhereTheTrackDrawsItsReading() {
        // Fixes for 5 s, a gap, one more at 120 s.
        val places = walk(5) + Timed(120_000L, LatLon(50.5, 8.6))
        val reading = ModemTrack.build(places, listOf(sample(2_500, 1L, -80.0)), TrackMetric.RSRP, level, grey).points
        val placed = ModemTrack.placeAt(places, 2_500)
        assertEquals(reading.lat[0], placed?.lat)
        assertEquals(reading.lon[0], placed?.lon)
        // Before the first fix: the next one within reach; the last fix too old and the next too far: nowhere.
        assertEquals(50.44, ModemTrack.placeAt(places, -3_000)?.lat)
        assertEquals(null, ModemTrack.placeAt(places, -6_000))
        assertEquals(null, ModemTrack.placeAt(places, 70_000))
        assertEquals(50.5, ModemTrack.placeAt(places, 116_000)?.lat)
    }

    @Test
    fun nothingToDraw() {
        val view = ModemTrack.build(emptyList(), emptyList(), TrackMetric.SINR, level, grey)
        assertEquals(MapEngine.EMPTY, view.dots)
        assertEquals(MapEngine.EMPTY, view.marks)
        assertEquals(null, view.bounds)
    }

    @Test
    fun `the track ahead keeps its hue, less bright and saturated`() {
        val darkMap = 0xFF4C5256.toInt()
        val muted = ModemTrack.ahead(green, darkMap)
        val (r, g, b) = listOf(16, 8, 0).map { (muted shr it) and 0xFF }
        // 0x20A040 0.45 of the way, the map's grey 0.55: (32, 160, 64) → (56, 117, 76).
        assertEquals(listOf(56, 117, 76), listOf(r, g, b))
        assertEquals(0xFF, muted ushr 24)
        // Still green, but closer to grey: less spread between channels, a lower maximum.
        assertTrue(g > r && g > b)
        assertTrue(maxOf(r, g, b) - minOf(r, g, b) < 160 - 32)
        assertEquals(grey, ModemTrack.ahead(grey, grey))
    }

    @Test
    fun coloursAsTheMapReadsThem() {
        for (color in listOf(0, 0xFF000000.toInt(), 0xFF4E79A7.toInt(), 0x00FFFFFF, 0x12ABCDEF, -1)) {
            assertEquals(String.format("#%06X", color and 0xFFFFFF), ModemTrack.hex(color))
        }
    }
}
