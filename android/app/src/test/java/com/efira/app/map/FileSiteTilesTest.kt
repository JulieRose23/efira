package com.efira.app.map

import com.efira.app.core.CellFileParser
import com.efira.app.core.CellFiles
import com.efira.app.core.CellTech
import com.efira.app.modem.LatLon
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.atan
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.sinh
import kotlin.math.tan

class FileSiteTilesTest {
    private fun entry(id: String, text: String, enabled: Boolean = true) =
        CellFiles.Entry(id, "$id.csv", 0, 0, enabled, network = null, data = CellFileParser.parse(text))

    /** A feature as the map reads it back: its place in degrees and its values by key; of a polygon, all [corners], the place the first. */
    private class Read(val lat: Double, val lon: Double, val values: Map<String, Any>, val corners: List<LatLon>) {
        val number: (String) -> Int = { (values.getValue(it) as Long).toInt() }
    }

    /** The fields of a protobuf message: a varint as Long, bytes as ByteArray. */
    private fun fields(bytes: ByteArray): List<Pair<Int, Any>> {
        val out = ArrayList<Pair<Int, Any>>()
        val numbers = Numbers(bytes)
        while (numbers.at < bytes.size) {
            val key = numbers.next().toInt()
            out += (key ushr 3) to when (key and 7) {
                0 -> numbers.next()
                2 -> numbers.next().toInt().let { size -> bytes.copyOfRange(numbers.at, numbers.at + size).also { numbers.at += size } }
                else -> error("wire type ${key and 7}")
            }
        }
        return out
    }

    private class Numbers(val bytes: ByteArray) {
        var at = 0
        fun next(): Long {
            var value = 0L
            var shift = 0
            while (true) {
                val byte = bytes[at++].toLong()
                value = value or ((byte and 0x7F) shl shift)
                if (byte >= 0) return value
                shift += 7
            }
        }
        fun all() = generateSequence { if (at < bytes.size) next() else null }.toList()
    }

    private fun read(tile: ByteArray?, zoom: Int, x: Int, y: Int): List<Read> {
        tile ?: return emptyList()
        val layer = fields(fields(tile).single { it.first == 3 }.second as ByteArray)
        fun all(field: Int) = layer.filter { it.first == field }.map { it.second }
        assertEquals(listOf(2L), all(15))
        assertEquals("sites", String(all(1).single() as ByteArray))
        val extent = (all(5).single() as Long).toDouble()
        val keys = all(3).map { String(it as ByteArray) }
        val values = all(4).map { value -> fields(value as ByteArray).single().second.let { if (it is ByteArray) String(it) else it } }
        assertEquals("every value once", values.size, values.toSet().size)
        return all(2).map { feature ->
            val parts = fields(feature as ByteArray).toMap()
            val drawn = Numbers(parts.getValue(4) as ByteArray)
            val world = 2.0.pow(zoom)
            var dx = 0L
            var dy = 0L
            fun corner(): LatLon {
                fun step() = drawn.next().let { (it ushr 1) xor -(it and 1) }
                dx += step()
                dy += step()
                return LatLon(Math.toDegrees(atan(sinh(Math.PI * (1 - 2 * (y + dy / extent) / world)))), (x + dx / extent) / world * 360 - 180)
            }
            assertEquals("to the first corner", 9L, drawn.next())
            val corners = arrayListOf(corner())
            if (parts[3] == 3L) {
                val lines = drawn.next()
                assertEquals("lines to the others", 2L, lines and 7)
                repeat((lines ushr 3).toInt()) { corners += corner() }
                assertEquals("closed", 15L, drawn.next())
            } else assertEquals(1L, parts[3])
            assertEquals("nothing more", drawn.bytes.size, drawn.at)
            Read(corners[0].lat, corners[0].lon, Numbers(parts.getValue(2) as ByteArray).all().chunked(2).associate { (key, value) -> keys[key.toInt()] to values[value.toInt()] }, corners)
        }
    }

    private fun tileOf(lat: Double, lon: Double, zoom: Int): Pair<Int, Int> {
        val world = 2.0.pow(zoom)
        val y = (1 - ln(tan(Math.toRadians(lat)) + 1 / kotlin.math.cos(Math.toRadians(lat))) / Math.PI) / 2
        return floor((lon + 180) / 360 * world).toInt() to floor(y * world).toInt()
    }

    private fun FileSiteLayer.at(lat: Double, lon: Double, zoom: Int): List<Read> = tileOf(lat, lon, zoom).let { (x, y) -> read(tile(zoom, x, y), zoom, x, y) }
    private fun FileSiteLayer.namesAt(lat: Double, lon: Double, zoom: Int): List<Read> = tileOf(lat, lon, zoom).let { (x, y) -> read(names(zoom, x, y), zoom, x, y) }

    @Test
    fun aTileHasItsSitesWithTheirPlaceAndValues() {
        val one = entry("a", "tech;mcc;mnc;site;lat;lon\nGSM;255;03;A;50.45;-0.0015\nLTE;255;03;A;50.45;-0.0015\nUMTS;262;01;B;-33.000001;151.2")
        val off = entry("b", "tech;site;lat;lon\nNR;C;50.45;-0.0015", enabled = false)
        val two = entry("c", "tech;site;lat;lon\nNR;D;50.4501;-0.0016")
        val layer = FileSiteLayer.of(listOf(one, off, two), CellTech.ALL)!!
        val images = listOf("file-site:diamond#7A8794:255 03", "file-site:old:diamond#7A8794:262 01", "file-site:diamond#7A8794:")
        assertEquals(images.toSet(), layer.marks.keys)
        assertEquals(listOf(false, true, false), images.map { layer.marks.getValue(it).hollow })
        assertEquals(listOf(255, 262, -1), images.map { layer.marks.getValue(it).network.mcc })
        for (zoom in listOf(0, 4, 11, 14)) {
            val near = layer.at(50.45, -0.0015, zoom)
            val all = listOf("0/0 ${images[0]}", "0/1 ${images[1]}", "2/0 ${images[2]}")
            assertEquals(if (zoom == 0) all else all - all[1], near.map { read -> "${read.number("f")}/${read.number("s")} ${read.values["i"]}" })
            assertTrue("none in a row", near.all { it.number("o") == 0 })
            // A step of the tile at most, plus rounding.
            assertEquals(50.45, near[0].lat, 360 / 2.0.pow(zoom) / 8192)
            assertEquals(-0.0015, near[0].lon, 360 / 2.0.pow(zoom) / 8192)
        }
        assertEquals(listOf(1), layer.at(-33.000001, 151.2, 14).map { it.number("s") })
        assertNull(layer.tile(14, 0, 0))
        assertNull(layer.tile(15, 0, 0))
        // Only LTE: one site, with that technology alone.
        val lte = FileSiteLayer.of(listOf(one, off, two), CellTech.LTE.bit)!!
        assertEquals(setOf(images[0]), lte.marks.keys)
        assertEquals(listOf(0), read(lte.tile(0, 0, 0), 0, 0, 0).map { it.number("s") })
        assertNull(FileSiteLayer.of(listOf(off), CellTech.ALL))
        assertNull(FileSiteLayer.of(listOf(two), CellTech.LTE.bit))
    }

    @Test
    fun namesComeFromTheZoomTheyAreShownAt() {
        val rows = "tech;operator;site;lat;lon\n" + "LTE;Acme;Acme 1234;52.5;13.4\n".repeat(3) + "LTE;Acme;Berlin Alexanderplatz Turm Süd 2;52.52;13.4"
        val layer = FileSiteLayer.of(listOf(entry("a", rows)), CellTech.ALL)!!
        assertTrue(layer.namesAt(52.5, 13.4, 12).isEmpty())
        for (zoom in 13..14) {
            val short = layer.namesAt(52.5, 13.4, zoom).first()
            assertEquals("1234", short.values["n"])
            assertEquals("diamond#7A8794:acme", short.values["c"])
            assertEquals("no other sites", "", short.values["m"])
            assertNull("the same as the short one", short.values["l"])
        }
        val long = layer.namesAt(52.52, 13.4, 14).single { it.values["n"] != "1234" }
        assertEquals("Berlin…Süd 2", long.values["n"])
        assertEquals("Berlin\nAlexanderplatz\nTurm Süd 2", long.values["l"])
        // The site with more cells is named first.
        assertTrue(layer.namesAt(52.5, 13.4, 14).first().number("p") < long.number("p"))
        assertEquals(setOf("f", "s", "i", "o"), layer.at(52.5, 13.4, 14).flatMap { it.values.keys }.toSet())
    }

    @Test
    fun anApproximateSiteIsPaleAndNamedAbout() {
        val file = entry("a", "tech;operator;site;lat;lon;accuracy\nLTE;Acme;Acme 1234;52.5;13.4;140\nLTE;Acme;Acme 77;52.6;13.4;\nGSM;Acme;Acme 5;52.7;13.4;12")
        val layer = FileSiteLayer.of(listOf(file), CellTech.ALL)!!
        fun seen(lat: Double) = layer.at(lat, 13.4, 14).single().values["i"] to layer.namesAt(lat, 13.4, 14).single().values["n"]
        assertEquals("file-site:pale:diamond#7A8794:acme" to "~1234", seen(52.5))
        assertEquals("file-site:diamond#7A8794:acme" to "77", seen(52.6))
        assertEquals("off by no more than a site is wide", "file-site:old:diamond#7A8794:acme" to "5", seen(52.7))
        assertEquals(listOf(false, false, true), layer.marks.toSortedMap().values.map { it.pale })
    }

    @Test
    fun aMastIsOneMarkWithTheNamesOfItsSites() {
        val file = entry("a", """
            tech;operator;site;lat;lon
            LTE;Acme;Acme 13321;52.5;13.4
            GSM;Acme;Acme 77;52.50001;13.4
            NR;Acme;Acme NR 5516;52.5001;13.4001
        """.trimIndent())
        fun only(techs: Int) = FileSiteLayer.of(listOf(file), techs)!!.let { it.at(52.5, 13.4, 14).single() to it.namesAt(52.5, 13.4, 14).single() }
        val (mark, name) = only(CellTech.ALL)
        assertEquals("13321", name.values["n"])
        assertEquals("77\nNR 5516", name.values["m"])
        assertEquals(37, name.number("p"))
        assertEquals(listOf(0, 0), listOf("s", "o").map(mark.number))
        assertEquals("file-site:diamond#7A8794:acme", mark.values["i"])
        assertEquals(mark.lat to mark.lon, name.lat to name.lon)
        // Only its sites of the technologies shown are named; the mark stays where it was.
        val (nrMark, nrName) = only(CellTech.NR.bit)
        assertEquals("NR 5516", nrName.values["n"])
        assertEquals(0, nrMark.number("s"))
        assertEquals(mark.lat to mark.lon, nrMark.lat to nrMark.lon)
    }

    @Test
    fun petalsPointWhereTheAntennasLook() {
        val file = entry(
            "a",
            """
            tech;operator;site;lat;lon;channel;azimuth
            LTE;Acme;1;52.5;13.4;1300;90
            LTE;Acme;1;52.5;13.4;9300;94
            LTE;Acme;1;52.5;13.4;6300;270
            NR;Big;2;52.6;13.4;641760;0
            LTE;Big;3;52.7;13.4;1300;
            """.trimIndent(),
        )
        val layer = FileSiteLayer.of(listOf(file), CellTech.ALL)!!
        fun at(zoom: Int, lat: Double, lon: Double) = tileOf(lat, lon, zoom).let { (x, y) -> read(layer.petals(zoom, x, y), zoom, x, y) }
        val east = at(14, 52.5, 13.4)
        assertEquals("the longest first, and its edge the sector's", listOf(null, 1L, null), east.map { it.values["s"] })
        assertEquals(setOf("diamond#7A8794:acme"), east.map { it.values["c"] }.toSet())
        fun longest(read: Read) = read.corners.maxOf { com.efira.app.modem.Geo.distance(read.lat, read.lon, it.lat, it.lon) }
        assertEquals(listOf(145.0, 110.0, 127.0), east.map { longest(it) }.map { Math.round(it).toDouble() })
        for (read in east) assertEquals(52.5 to 13.4, Math.round(read.lat * 1e4) / 1e4 to Math.round(read.lon * 1e4) / 1e4)
        assertTrue("to the east", east[0].corners.drop(1).all { it.lon > 13.4 } && east[0].corners.minOf { it.lat } < 52.5 && east[0].corners.maxOf { it.lat } > 52.5)
        assertTrue("to the west", east[2].corners.drop(1).all { it.lon < 13.4 })
        // Clockwise, as the map tells an outline from a hole.
        for (read in east) assertTrue(read.corners.indices.sumOf { i -> val a = read.corners[i]; val b = read.corners[(i + 1) % read.corners.size]; (b.lon - a.lon) * (b.lat + a.lat) } > 0)
        val north = at(14, 52.6, 13.4).single()
        assertTrue(north.corners.drop(1).all { it.lat > 52.6 })
        assertEquals("from afar the longest alone", 2, at(13, 52.5, 13.4).size)
        assertTrue("no azimuth, no petal", at(14, 52.7, 13.4).isEmpty())
        val (x, y) = tileOf(52.5, 13.4, 12)
        assertNull(layer.petals(12, x, y))
        // A mast near its tile's edge reaches into the next.
        val (column, row) = tileOf(52.5, 13.4, 14)
        val border = (column + 1) / 16384.0 * 360 - 180 - 0.0005
        val edge = FileSiteLayer.of(listOf(entry("b", "tech;site;lat;lon;channel;azimuth\nLTE;E;52.5;$border;9300;90")), CellTech.ALL)!!
        assertEquals(1, read(edge.petals(14, column, row), 14, column, row).size)
        assertEquals(1, read(edge.petals(14, column + 1, row), 14, column + 1, row).size)
        assertNull(edge.petals(14, column + 2, row))
        assertEquals(listOf("Acme", "Big").size, layer.networks.size)
        assertEquals("the most masts first", "Big", layer.networks[0].title)
    }

    @Test
    fun aHiddenNetworkLeavesTheMap() {
        val file = entry("a", "tech;operator;site;lat;lon\nLTE;Acme;1;52.5;13.4\nLTE;Big;2;52.5;13.4\nNR;Next One;3;52.5;13.4")
        val all = FileSiteLayer.of(listOf(file), CellTech.ALL)!!
        fun of(hidden: Set<String>) = FileSiteLayer.of(listOf(file), CellTech.ALL, hidden, all)
        val some = of(setOf("big", "nobody"))!!
        val shown = some.at(52.5, 13.4, 14).associateBy { it.number("s") }
        assertEquals(setOf(0, 2), shown.keys)
        // The two left close up.
        assertEquals(listOf(-1, 1), listOf(0, 2).map { FileSiteLayer.InRow.ofCode(shown.getValue(it).number("o")).shift })
        assertNull(of(setOf("big", "acme", "next one")))
        assertEquals(some.key, of(setOf("nobody", "big"))!!.key)
        // The names are of all the networks, the same whatever is hidden; with nothing hidden the layer is the same too.
        assertSame(all, some.all)
        assertSame(all, all.all)
        assertSame(all, of(emptySet()))
        assertSame(all, of(setOf("nobody")))
        assertSame(all, FileSiteLayer.of(listOf(file), CellTech.ALL, setOf("acme"), some)!!.all)
        assertNotEquals(some.key, all.key)
        assertEquals(3, some.all.namesAt(52.5, 13.4, 14).size)
        // Other technologies: other names.
        assertNotEquals(all.key, FileSiteLayer.of(listOf(file), CellTech.NR.bit, setOf("big"), some)!!.all.key)
    }

    @Test
    fun theNetworksOfOneMastStandInARow() {
        val far = (1..3).joinToString("\n") { "LTE;Big;${100 + it};53.$it;13.4" }
        val one = entry("a", "tech;operator;site;lat;lon\nLTE;Acme;1;52.5;13.4\nLTE;Big;2;52.50001;13.40001\n$far\nLTE;Acme;3;52.4;13.4\nNR;Next;5;52.5;13.4005")
        val two = entry("b", "tech;operator;site;lat;lon\nNR;Small;4;52.5;13.40002")
        val layer = FileSiteLayer.of(listOf(one, two), CellTech.ALL)!!
        val row = layer.namesAt(52.5, 13.4, 14).associateBy { it.values["n"] }
        fun placed(reads: List<Read>) = reads.map { Triple(it.lat, it.lon, it.number("o")) }.toSet()
        assertEquals("marks and names alike", placed(layer.at(52.5, 13.4, 14)), placed(row.values.toList()))
        val places = listOf("2", "1", "4").map { FileSiteLayer.InRow.ofCode(row.getValue(it).number("o")) }
        assertEquals("the largest first", listOf(-2, 0, 2), places.map { it.shift })
        assertEquals(listOf(FileSiteLayer.InRow.End.LEFT, FileSiteLayer.InRow.End.MIDDLE, FileSiteLayer.InRow.End.RIGHT), places.map { it.end })
        assertEquals("at one place", 1, listOf("2", "1", "4").map { row.getValue(it).lat to row.getValue(it).lon }.toSet().size)
        // 34 m aside: room enough for a mark of its own close up.
        assertEquals(0, row.getValue("5").number("o"))
        assertEquals(0, layer.at(52.4, 13.4, 14).single().number("o"))
        val site = two.data!!.sites.single()
        val spot = layer.spot(site)!!
        assertEquals(row.getValue("4").number("o"), spot.inRow)
        assertEquals(52.5, spot.lat, 1e-6)
        assertEquals(13.4, spot.lon, 1e-6)
        assertNull(layer.spot(entry("c", "tech;site;lat;lon\nNR;D;1;2").data!!.sites.single()))
    }

    @Test
    fun everyPlaceInARowHasItsNumber() {
        val all = FileSiteLayer.InRow.ALL
        assertEquals(all.size, all.map { it.code }.toSet().size)
        for (place in all) {
            assertTrue(place.code in 1..127)
            assertEquals(place.shift to place.end, FileSiteLayer.InRow.ofCode(place.code).run { shift to end })
        }
        assertEquals(0 to FileSiteLayer.InRow.End.ALONE, FileSiteLayer.InRow.ofCode(0).run { shift to end })
        for (size in 2..12) assertEquals(0, FileSiteLayer.InRow.of(0, size).shift + FileSiteLayer.InRow.of(size - 1, size).shift)
    }

    @Test
    fun theKeyFollowsWhatIsShown() {
        val one = entry("a", "tech;site;lat;lon\nNR;D;1;2")
        val two = entry("b", "tech;site;lat;lon\nNR;D;1;2")
        val key = FileSiteLayer.of(listOf(one, two), CellTech.ALL)!!.key
        assertEquals(key, FileSiteLayer.of(listOf(one, two), CellTech.ALL)!!.key)
        assertNotEquals(key, FileSiteLayer.of(listOf(two, one), CellTech.ALL)!!.key)
        assertNotEquals(key, FileSiteLayer.of(listOf(one), CellTech.ALL)!!.key)
        assertNotEquals(key, FileSiteLayer.of(listOf(one, two), CellTech.NR.bit)!!.key)
        assertNotEquals("a file read again", key, FileSiteLayer.of(listOf(entry("a", "tech;site;lat;lon\nNR;D;1;2"), two), CellTech.ALL)!!.key)
    }

    /** Far out one site to a square of 5 dp, from zoom 12 all; none twice, none lost. */
    @Test
    fun aCountryIsThinnedOutFarAway() {
        val text = buildString {
            append("tech;site;lat;lon\n")
            for (n in 0 until 40_000) append("LTE;S$n;").append(48 + n % 200 * 0.03).append(';').append(7 + n / 200 * 0.04).append('\n')
        }
        val layer = FileSiteLayer.of(listOf(entry("a", text)), CellTech.ALL)!!
        var before = emptySet<Int>()
        for (zoom in 0..12) {
            val (west, north) = tileOf(53.98, 7.0, zoom)
            val (east, south) = tileOf(48.0, 14.96, zoom)
            val sites = (west..east).flatMap { x -> (north..south).flatMap { y -> read(layer.tile(zoom, x, y), zoom, x, y) } }
            val shown = sites.map { it.number("s") }
            assertEquals(shown.size, shown.toSet().size)
            assertTrue(shown.containsAll(before))
            before = shown.toSet()
            if (zoom == 5) assertTrue("${shown.size}", shown.size in 1_000..10_000)
            if (zoom in 3..8) {
                val step = 5.0 / 512 / 2.0.pow(zoom)
                val squares = sites.map { read ->
                    val site = layer.run { entryPlace(read.number("s")) }
                    floor((site.second + 180) / 360 / step) to floor(southward(site.first) / step)
                }
                assertEquals(squares.size, squares.toSet().size)
            }
        }
        assertEquals(40_000, before.size)
    }

    /** The file lists one network after the other; far out each has its share of the marks all the same. */
    @Test
    fun noNetworkHidesAnotherFarAway() {
        val text = buildString {
            append("tech;mcc;mnc;site;lat;lon\n")
            for (network in 1..3) for (n in 0 until 12_000) append("LTE;262;0$network;S$n;").append(48 + n % 120 * 0.05 + network * 0.002).append(';').append(7 + n / 120 * 0.07).append('\n')
        }
        val layer = FileSiteLayer.of(listOf(entry("a", text)), CellTech.ALL)!!
        val (west, north) = tileOf(53.99, 7.0, 5)
        val (east, south) = tileOf(48.0, 13.95, 5)
        val shown = (west..east).flatMap { x -> (north..south).flatMap { y -> read(layer.tile(5, x, y), 5, x, y) } }.groupingBy { it.number("s") / 12_000 }.eachCount()
        val all = shown.values.sum()
        assertTrue("$shown", shown.size == 3 && shown.values.all { it > all / 4 })
    }

    private fun entryPlace(n: Int) = (48 + n % 200 * 0.03) to (7 + n / 200 * 0.04)
    private fun southward(lat: Double) = (1 - ln(tan(Math.toRadians(lat)) + 1 / kotlin.math.cos(Math.toRadians(lat))) / Math.PI) / 2

    @Test
    fun requestsAreAnsweredWithoutTheNetwork() {
        val layer = FileSiteLayer.of(listOf(entry("a", "tech;site;lat;lon\nNR;D;1;2")), CellTech.ALL)!!
        val client = OkHttpClient.Builder().addInterceptor(FileSiteTiles).build()
        fun ask(zoom: Int, x: Int, y: Int, template: String = FileSiteTiles.template(layer)) = client.newCall(
            Request.Builder().url(template.replace("{z}", "$zoom").replace("{x}", "$x").replace("{y}", "$y")).build(),
        ).execute().use { it.code to it.body.bytes() }
        FileSiteTiles.layers = listOf(FileSiteLayer.of(listOf(entry("b", "tech;site;lat;lon\nNR;D;1;2")), CellTech.ALL)!!, layer)
        val (code, body) = ask(0, 0, 0)
        assertEquals(200, code)
        assertEquals(1, read(body, 0, 0, 0).size)
        assertEquals(204, ask(3, 0, 0).first)
        val (x, y) = tileOf(1.0, 2.0, 13)
        assertEquals("D", read(ask(13, x, y, FileSiteTiles.namesTemplate(layer)).second, 13, x, y).single().values["n"])
        // A layer that is no longer shown.
        FileSiteTiles.layers = emptyList()
        assertEquals(204, ask(0, 0, 0).first)
    }
}
