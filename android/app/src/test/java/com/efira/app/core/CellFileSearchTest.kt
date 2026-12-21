package com.efira.app.core

import com.efira.app.modem.LatLon
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CellFileSearchTest {
    private val text = """
        tech;mcc;mnc;site;lat;lon;area;node;cell;code;channel;azimuth;name
        GSM;262;02;Main Street 22;50.4501;30.5234;1203;;12345;35;62;120;MainSt_G1
        UMTS;262;02;Main Street 22;50.4501;30.5234;1203;342;777;210;10663;120;MainSt_U1
        LTE;262;02;Main Street 22;50.4501;30.5234;26768;113931;32;51;1500;120;MainSt_L18_1
        LTE;262;02;Main Street 22;50.4501;30.5234;26768;113931;33;52;1500;240;MainSt_L18_2
        NR;262;02;Main Street 22;50.4501;30.5234;26768;113931;801;51;643296;120;MainSt_N35
        LTE;262;02;Main Street 2;50.5000;30.5234;26768;113932;32;51;6300;120;
        LTE;262;02;Harbour;50.6000;30.5234;26769;20113;1;100;1500;0;
        GSM;262;02;Old Mill;50.7000;30.5234;1204;;32;12;700;0;
    """.trimIndent()
    private val entry = CellFiles.Entry("f1", "test.csv", 0, 0, enabled = true, network = null, data = CellFileParser.parse(text))
    private val here = LatLon(50.4400, 30.5234)

    private fun find(query: String, techs: Int = CellTech.ALL, from: LatLon? = here) = CellFileSearch.find(listOf(entry), techs, query, from)
    private fun names(query: String, techs: Int = CellTech.ALL) = find(query, techs).found.map { it.site.name }

    @Test
    fun nothingTypedIsTheNearest() {
        assertEquals(listOf("Main Street 22", "Main Street 2", "Harbour", "Old Mill"), names(" "))
        val nearest = find("").found.first()
        assertEquals(1_123.0, nearest.distanceM!!, 5.0)
        assertTrue(nearest.cells.isEmpty())
        assertEquals(null, find("", from = null).found.first().distanceM)
    }

    @Test
    fun byTheNameTheWholeOneFirst() {
        // The nearer site's name only starts with the query, so the exact match ranks first.
        assertEquals(listOf("Main Street 2", "Main Street 22"), names("main street 2"))
        assertEquals(listOf("Main Street 22", "Main Street 2"), names("STREET"))
        assertEquals(listOf("Main Street 22", "Main Street 2"), names("street main"))
        assertTrue(find("harb").found.single().cells.isEmpty())
    }

    @Test
    fun byTheNodeFromItsBeginning() {
        assertEquals(listOf("Main Street 22", "Main Street 2"), names("11393"))
        val found = find("113931").found.single()
        assertTrue(found.byNode)
        assertEquals(listOf(CellTech.LTE, CellTech.LTE, CellTech.NR), found.cells.map { it.tech })
        assertEquals(listOf("Main Street 22"), names("eNB 113931"))
        assertEquals(listOf("Main Street 22"), names("enb113931"))
        assertEquals(listOf(CellTech.LTE, CellTech.LTE), find("enb 113931").found.single().cells.map { it.tech })
        assertEquals(listOf(CellTech.NR), find("gnb 113931").found.single().cells.map { it.tech })
        assertEquals(listOf("Main Street 22"), names("RNC 342"))
        assertTrue(names("PCI 113931").isEmpty())
        // A single digit matches names, not node prefixes.
        val one = find("1").found.single { it.site.name == "Main Street 22" }
        assertFalse(one.byNode)
        assertEquals(listOf("MainSt_G1", "MainSt_U1", "MainSt_L18_1", "MainSt_L18_2"), one.cells.map { it.name })
        // Node numbers match only from their start.
        assertTrue(names("13931").isEmpty())
    }

    @Test
    fun byTheWholeIdentityAndTheNodeWithItsCell() {
        val eci = 113931L * 256 + 33
        assertEquals(listOf(33L), find(eci.toString()).found.single().cells.map { it.cell })
        assertEquals(listOf(33L), find("113931/33").found.single().cells.map { it.cell })
        assertEquals(listOf(33L), find("113931 / 33").found.single().cells.map { it.cell })
        assertEquals(listOf(33L), find("113931-33").found.single().cells.map { it.cell })
        assertEquals(listOf(32L, 33L), find("113931/3").found.single().cells.map { it.cell })
        assertEquals(3, find("113931/").found.single().cells.size)
        assertEquals(listOf(801L), find("${(113931L shl 12) or 801}").found.single().cells.map { it.cell })
        assertEquals(listOf(CellTech.GSM), find("12345").found.single().cells.map { it.tech })
        // A bare number matches a GSM CI, but not an LTE local cell ID (32) without a label.
        assertEquals(listOf("Old Mill"), names("32"))
        assertEquals(listOf("Old Mill", "Main Street 22", "Main Street 2").sorted(), names("ci 32").sorted())
    }

    @Test
    fun byPciChannelAndArea() {
        assertEquals(listOf("Main Street 22", "Main Street 2"), names("PCI 51"))
        assertEquals(listOf("Main Street 22", "Main Street 2"), names("pci51"))
        assertEquals(listOf(CellTech.LTE, CellTech.NR), find("51").found.first().cells.map { it.tech })
        assertEquals(listOf("Main Street 22", "Harbour"), names("1500"))
        assertEquals(listOf("Main Street 22", "Main Street 2"), names("TAC 26768"))
        assertEquals(listOf("Main Street 22"), names("LAC: 1203"))
        assertTrue(names("TAC 51").isEmpty())
        // Labels apply only to the technologies that use them.
        assertEquals(listOf("Main Street 22"), names("BSIC 35"))
        assertTrue(names("PCI 35").isEmpty())
        assertTrue(names("LAC 26768").isEmpty())
        assertEquals(listOf("Main Street 22"), names("nr-arfcn 643296"))
        assertTrue(names("EARFCN 643296").isEmpty())
    }

    @Test
    fun theWordsAreOneCells() {
        assertEquals(listOf(32L), find("51 1500").found.single().cells.map { it.cell })
        // All words must match one cell: 52 and 6300 are on two sites; 52 and 643296 on one site but different cells.
        assertTrue(names("52 6300").isEmpty())
        assertTrue(names("52 643296").isEmpty())
        assertEquals(listOf("Main Street 2"), names("main 6300"))
        assertEquals(listOf(52), find("B3 pci 52").found.single().cells.map { it.code })
        assertEquals(listOf("Main Street 22"), names("5g"))
        assertEquals(listOf("Main Street 22"), names("mainst_l18"))
    }

    @Test
    fun byTheAddressAndTheOperator() {
        val text = """
            tech;mcc;mnc;operator;site;lat;lon;cell;address
            LTE;262;01;Blue Net;S1;50.45;30.52;1;Main Street 22, 10178 Berlin
            LTE;262;01;;S2;50.46;30.52;7;Harbour 1
            LTE;262;02;Red;S3;50.47;30.52;7;
        """.trimIndent()
        val files = listOf(CellFiles.Entry("a", "a.csv", 0, 0, enabled = true, network = null, data = CellFileParser.parse(text)))
        fun names(query: String) = CellFileSearch.find(files, CellTech.ALL, query, here).found.map { it.site.name }
        assertEquals(listOf("S1"), names("main street"))
        assertEquals(listOf("S1"), names("berlin main"))
        assertEquals(listOf("S1"), names("10178"))
        // Part of a number is not it.
        assertTrue(names("101").isEmpty())
        assertEquals(listOf("S1", "S2"), names("blue"))
        assertEquals(listOf("S3"), names("red"))
        // The rest of the words are a cell's.
        assertEquals(listOf("S2"), names("blue ci 7"))
        assertTrue(names("b").none { it == "S2" && CellFileSearch.find(files, CellTech.ALL, "b", here).total == 3 })
    }

    @Test
    fun byTheDescription() {
        val text = """
            tech;mcc;mnc;site;lat;lon;cell;description
            LTE;262;01;S1;50.45;30.52;1;Rooftop, 32 m
            LTE;262;01;S2;50.46;30.52;7;Mast in the park
        """.trimIndent()
        val files = listOf(CellFiles.Entry("a", "a.csv", 0, 0, enabled = true, network = null, data = CellFileParser.parse(text)))
        fun names(query: String) = CellFileSearch.find(files, CellTech.ALL, query, here).found.map { it.site.name }
        assertEquals(listOf("S1"), names("rooftop"))
        assertEquals(listOf("S2"), names("park mast"))
        assertEquals(listOf("S1"), names("32"))
        assertTrue(names("3").isEmpty())
    }

    @Test
    fun onlyWhatIsOnTheMap() {
        assertEquals(listOf("Main Street 22", "Main Street 2", "Harbour"), names("", techs = CellTech.LTE.bit))
        val off = CellFiles.Entry("f1", "test.csv", 0, 0, enabled = false, network = null, data = entry.data)
        assertEquals(0, CellFileSearch.find(listOf(off), CellTech.ALL, "", here).total)
        val unread = CellFiles.Entry("f2", "test.csv", 0, 0, enabled = true, network = null, data = null)
        assertEquals(0, CellFileSearch.find(listOf(unread), CellTech.ALL, "", here).total)
    }

    @Test
    fun theRestAreCounted() {
        val result = CellFileSearch.find(listOf(entry), CellTech.ALL, "", here, shown = 3)
        assertEquals(3, result.found.size)
        assertEquals(4, result.total)
    }

    @Test
    fun oddThingsFindNothing() {
        for (query in listOf("/", "-", "99999999999999999999", "011393", "zzz", "pci", "0")) assertFalse(query, find(query).total > 0)
        // Leading zeros still give an exact number match.
        assertEquals(1, find("0012345").total)
        assertEquals(4, find(",;").total)
    }

    @Test
    fun aWholeCountryIsQuick() {
        val rows = StringBuilder("tech;mcc;mnc;site;lat;lon;area;node;cell;code;channel;name\n")
        for (site in 0 until 15_000) for (cell in 0 until 10) {
            rows.append("LTE;262;02;SITE_").append(site).append(';').append(45 + site % 700 * 0.01).append(';').append(25 + site / 700 * 0.1)
                .append(";1;").append(100_000 + site).append(';').append(cell).append(';').append((site * 7 + cell) % 504).append(";1500;SITE_").append(site).append("_L").append(cell).append('\n')
        }
        val big = CellFiles.Entry("big", "big.csv", 0, 0, enabled = true, network = null, data = CellFileParser.parse(rows.toString()))
        for (query in listOf("", "site_14", "114999", "pci 51", "zzz", "l5 1500")) {
            CellFileSearch.find(listOf(big), CellTech.ALL, query, here)
            val start = System.nanoTime()
            val result = CellFileSearch.find(listOf(big), CellTech.ALL, query, here)
            println("search «$query»: ${result.total} in ${(System.nanoTime() - start) / 1_000_000} ms")
        }
        assertEquals("SITE_14999", CellFileSearch.find(listOf(big), CellTech.ALL, "114999", here).found.single().site.name)
    }

    @Test
    fun aNetworkOffTheMapIsNotLookedIn() {
        val two = CellFiles.Entry("f2", "two.csv", 0, 0, enabled = true, network = null, data = CellFileParser.parse("tech;operator;site;lat;lon\nLTE;Acme;Mill A;50.45;30.5\nLTE;Big;Mill B;50.46;30.5"))
        fun names(hidden: Set<String>) = CellFileSearch.find(listOf(two), CellTech.ALL, "mill", here, hidden).found.map { it.site.name }
        assertEquals(listOf("Mill A", "Mill B"), names(emptySet()))
        assertEquals(listOf("Mill A"), names(setOf("big")))
    }
}
