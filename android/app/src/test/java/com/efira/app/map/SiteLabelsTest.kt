package com.efira.app.map

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SiteLabelsTest {
    @Test
    fun theOperatorInFrontGoes() {
        assertEquals("11134", SiteLabels.plain("Vodafone 11134", "Vodafone"))
        assertEquals("NR 83010662", SiteLabels.plain("Telekom NR 83010662", "Telekom"))
        assertEquals("54352", SiteLabels.plain("o2 54352", "O2"))
        assertEquals("2180884", SiteLabels.plain("1&1 2180884", "1&1"))
        // Nothing else would be left, or it is another word.
        assertEquals("Vodafone", SiteLabels.plain("Vodafone", "Vodafone"))
        assertEquals("O2World", SiteLabels.plain("O2World", "O2"))
        assertEquals("SITE_0001", SiteLabels.plain("  SITE_0001 ", null))
    }

    @Test
    fun fromAfarALineWithTheBeginningAndTheEnd() {
        for (name in listOf("A", "SITE_0001", "KIE_0001_L21", "Main Street 22")) assertEquals(name, SiteLabels.short(listOf(name)))
        assertEquals("Berlin…Süd 2", SiteLabels.short(listOf("Berlin Alexanderplatz Fernsehturm Süd 2")))
        assertEquals("Alexande…tion", SiteLabels.short(listOf("Alexanderplatzstation")))
        assertEquals("KIE…0001", SiteLabels.short(listOf("KIE_ADJACENT_STREET_0001")))
        // The last word does not fit: its ending would say nothing.
        assertEquals("North Hill…", SiteLabels.short(listOf("North Hill Communications")))
    }

    @Test
    fun closeUpTheWholeNameInLines() {
        assertEquals("Berlin\nAlexanderplatz\nFernsehturm Süd 2", SiteLabels.whole(listOf("Berlin Alexanderplatz Fernsehturm Süd 2")))
        assertEquals("North Hill\nCommunications", SiteLabels.whole(listOf("North Hill Communications")))
        // A little over a line is left whole; far over it is cut.
        assertEquals("Alexanderplatzstation", SiteLabels.whole(listOf("Alexanderplatzstation")))
        assertEquals("x".repeat(18) + "\n" + "x".repeat(12), SiteLabels.whole(listOf("x".repeat(30))))
        // Too long for three lines: the last one has the end.
        assertEquals("Frankfurt Main\nAirport Terminal 1\n…Level 4 Room 12", SiteLabels.whole(listOf("Frankfurt Main Airport Terminal 1 Concourse B North Wing Level 4 Room 12")))
    }

    @Test
    fun theSitesOfAMastHaveALineEach() {
        assertEquals("13321\nNR 5516", SiteLabels.short(listOf("13321", "NR 5516")))
        assertEquals("13321\nNR 5516", SiteLabels.whole(listOf("13321", "NR 5516")))
        val names = listOf("Berlin Alexanderplatz Fernsehturm Süd 2", "B", "C")
        assertEquals("Berlin…Süd 2\nB\nC", SiteLabels.short(names))
        assertEquals("Berlin…Süd 2\nB\nC", SiteLabels.whole(names))
        assertEquals("Berlin…Süd 2\nB\n+3", SiteLabels.short(names + listOf("D", "E")))
    }

    @Test
    fun anyNameFits() {
        val signs = "ab 1_-/.Ü東😀"
        val random = java.util.Random(4)
        repeat(3_000) {
            val name = buildString { repeat(1 + random.nextInt(70)) { val at = random.nextInt(signs.length - 1); if (at == signs.length - 2) append("😀") else append(signs[at]) } }
            val plain = SiteLabels.plain(name, null)
            if (plain.isEmpty()) return@repeat
            val short = SiteLabels.short(listOf(plain))
            assertTrue("«$plain» «$short»", short.isNotEmpty() && short.length <= 16 && '\n' !in short)
            val lines = SiteLabels.whole(listOf(plain)).split('\n')
            assertTrue("«$plain» $lines", lines.size <= 3 && lines.all { it.length <= 22 })
        }
    }
}
