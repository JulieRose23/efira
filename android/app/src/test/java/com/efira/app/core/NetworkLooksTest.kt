package com.efira.app.core

import com.efira.app.modem.PlmnNames
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class NetworkLooksTest {
    private val plmn = File("src/main/assets/plmn.tsv").readLines()
    private val rows = File("src/main/assets/network_looks.tsv").readLines().filter { !it.startsWith("#") }.map { it.split('\t') }
    private val looks = NetworkLooks(PlmnNames.parse(plmn.asSequence()), File("src/main/assets/network_looks.tsv").readLines().asSequence())

    private fun look(color: SiteColor, shape: SiteShape) = SiteLook(color.rgb, shape)

    /** Every code of the names table, as its country, MCC and MNC. */
    private val codes = plmn.filter { !it.startsWith("#") }.map { it.split('\t') }.let { all ->
        val countries = all.filter { it[0].length == 3 }.associate { it[0] to it[1] }
        all.filter { it[0].length > 3 }.mapNotNull { (code) -> countries[code.take(3)]?.let { Triple(it, code.take(3).toInt(), code.drop(3).toInt()) } }
    }

    @Test
    fun aBrandLooksAlikeEverywhereAndByAnyOfItsCodes() {
        val telekom = looks.of(262, 1, null)
        assertEquals("Telekom", telekom.title)
        assertEquals(look(SiteColor.MAGENTA, SiteShape.DIAMOND), telekom.look)
        assertEquals(telekom.look, looks.of(262, 6, null).look)
        // T-Mobile in Poland, Czechia and the USA, whose MNC has three digits.
        for ((mcc, mnc) in listOf(260 to 2, 230 to 1, 310 to 260)) assertEquals(telekom.look, looks.of(mcc, mnc, null).look)
        for ((mcc, mnc) in listOf(262 to 2, 234 to 15, 222 to 10, 255 to 1)) {
            assertEquals("Vodafone", looks.of(mcc, mnc, null).title)
            assertEquals(look(SiteColor.RED, SiteShape.SQUARE), looks.of(mcc, mnc, null).look)
        }
        assertEquals("O2", looks.of(262, 7, null).title)
        assertEquals("1&1", looks.of(262, 23, null).title)
        assertEquals("Claro", looks.of(716, 10, null).title)
    }

    /** The three the app has colours for keep them. */
    @Test
    fun ukrainesOperatorsKeepTheirColours() {
        for ((mnc, operator) in listOf(3 to Operator.KYIVSTAR, 1 to Operator.VODAFONE, 6 to Operator.LIFECELL)) {
            assertEquals(operator.title, looks.of(255, mnc, null).title)
            assertEquals(operator.color.toInt() and 0xFFFFFF, looks.of(255, mnc, null).look.rgb)
        }
    }

    @Test
    fun theOperatorsOfACountryAreToldApart() {
        for ((country, operators) in rows.groupBy { it[0] }) {
            assertEquals("$country: each operator once", operators.size, operators.map { it[1] }.toSet().size)
            assertEquals("$country: no two look the same", operators.size, operators.map { it[2] to it[3] }.toSet().size)
            val first = operators.take(SiteShape.entries.size)
            assertEquals("$country: colours of the first six", first.size, first.map { it[2] }.toSet().size)
            assertEquals("$country: shapes of the first six", first.size, first.map { it[3] }.toSet().size)
        }
    }

    /** A name of the table that matches no code would never be used; one after another that covers it, neither. */
    @Test
    fun everyOperatorOfTheTableHasACode() {
        val found = codes.mapTo(HashSet()) { (country, mcc, mnc) -> country to looks.of(mcc, mnc, null).title }
        assertEquals(emptyList<String>(), rows.filter { (it[0] to it[1]) !in found }.map { "${it[0]} ${it[1]}" })
    }

    @Test
    fun aNetworkTheTableLacksTakesWhatIsLeft() {
        val german = rows.filter { it[0] == "de" }
        val railway = looks.of(262, 10, null)
        assertEquals("Deutsche Bahn", railway.title)
        assertTrue(german.none { row -> SiteColor.entries.first { it.key == row[2] }.rgb == railway.look.rgb })
        assertEquals(railway.look, looks.of(262, 10, null).look)
        // A code nobody has: no name, but a look.
        assertNull(looks.of(262, 99, null).title)
        assertNotEquals(SiteLook.UNKNOWN, looks.of(262, 99, null).look)
        assertEquals(SiteLook.UNKNOWN, looks.of(-1, -1, null).look)
        assertNull(looks.of(-1, -1, null).title)
    }

    @Test
    fun theFilesOwnNameIsTheTitle() {
        assertEquals("D1", looks.of(262, 1, "D1").title)
        assertEquals(look(SiteColor.MAGENTA, SiteShape.DIAMOND), looks.of(262, 1, "D1").look)
        // Without a code the name finds the look.
        assertEquals(look(SiteColor.RED, SiteShape.SQUARE), looks.of(-1, -1, "vodafone").look)
        assertEquals(look(SiteColor.INDIGO, SiteShape.HEXAGON), looks.of(-1, -1, "1&1").look)
        val own = looks.of(-1, -1, "Campus network")
        assertEquals("Campus network", own.title)
        assertEquals(own.look, looks.of(-1, -1, "campus  NETWORK").look)
    }

    @Test
    fun aChosenLookIsForEveryNetworkOfTheName() {
        val star = look(SiteColor.TEAL, SiteShape.STAR)
        try {
            NetworkLooks.use(looks)
            val (first, second, other) = listOf(SiteNetwork(262, 1, null), SiteNetwork(262, 6, "TELEKOM"), SiteNetwork(262, 2, null))
            assertEquals("telekom", first.key)
            NetworkLooks.choose(mapOf(first.key to star))
            assertEquals(listOf(star, star, other.ownLook), listOf(first, second, other).map { it.look })
            assertEquals(look(SiteColor.MAGENTA, SiteShape.DIAMOND), second.ownLook)
            assertEquals(listOf("Telekom" to 5, "Vodafone" to 4), NetworkShare.merge(listOf(NetworkShare(first, 3), NetworkShare(other, 4), NetworkShare(second, 2))).map { it.network.title to it.sites })
        } finally {
            NetworkLooks.choose(emptyMap())
            NetworkLooks.use(null)
        }
    }

    @Test
    fun chosenLooksAreKeptAsText() {
        val chosen = mapOf("1&1" to look(SiteColor.GOLD, SiteShape.WEDGE), "" to SiteLook(0x00000A, SiteShape.DIAMOND), "262 99" to SiteLook(0xE20074, SiteShape.HEXAGON))
        assertEquals(chosen, NetworkLooks.read(NetworkLooks.write(chosen)))
        assertEquals(emptyMap<String, SiteLook>(), NetworkLooks.read(null))
        assertEquals(setOf("o2"), NetworkLooks.read("a\t#12345\tstar\nb\t#123456\tcircle\nc\nd\t#GG3456\tstar\n\no2\t#123456\tstar").keys)
    }

    /** The shapes are equal to the eye: their areas differ by less than a quarter, none reaches far past the diamond. */
    @Test
    fun noShapeLooksLarger() {
        for (shape in SiteShape.entries) {
            val points = shape.corners.toList().chunked(2)
            val area = points.indices.sumOf { at -> points[at].let { (x, y) -> points[(at + 1) % points.size].let { (nextX, nextY) -> (x * nextY - nextX * y).toDouble() } } } / 2
            assertTrue("$shape $area", Math.abs(area) in 1.7..2.3)
            assertTrue("$shape", shape.corners.all { it in -1.17f..1.17f })
        }
    }
}
