package com.efira.app.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.cos

class CellFileParserTest {
    @Test
    fun theTemplateHasEveryTechnologyOnOneSite() {
        val data = CellFileParser.parse(CellFiles.TEMPLATE)
        assertEquals(CellFileFormat.CSV, data.format)
        assertEquals(';', data.separator)
        assertTrue(data.missing.isEmpty())
        assertEquals(listOf("SITE_0001", "SITE_0420"), data.sites.map { it.name })
        // The networks are the codes, not the sites' names.
        assertEquals(listOf(1 to 1, 1 to 2), data.sites.map { it.mcc to it.mnc })
        assertEquals("001 / 02", data.sites[1].network.title)
        val site = data.sites.first()
        assertEquals("SITE_0001", site.name)
        assertEquals("1 Sample Street, London", site.address)
        assertEquals("Rooftop, three sectors", site.description)
        assertEquals("SITE_0001_L18", site.cells[2].name)
        assertEquals(CellTech.ALL, site.techs)
        // Test network 001/01: no operator the app knows.
        assertEquals(1, site.mcc)
        assertEquals(1, site.mnc)
        assertEquals(null, site.operator)
        val (gsm, umts, lte, nr) = site.cells
        assertEquals(12345L, gsm.id)
        assertEquals("GSM 900", gsm.band)
        assertEquals(342L * 65_536 + 12345, umts.id)
        assertEquals("B1", umts.band)
        assertEquals(113931L * 256 + 32, lte.id)
        assertEquals(51, lte.code)
        assertEquals("B3", lte.band)
        assertEquals((113931L shl 12) or 801, nr.id)
        assertEquals(120, nr.azimuth)
    }

    @Test
    fun familiarHeadersCommasAndQuotes() {
        val text = """
            Technology,Latitude,Longitude,eNodeB ID,Cell ID,PCI,EARFCN,Site Name,Operator,Azimuth
            LTE,50.4501,30.5234,590058,11,413,250,"SITE_0003, roof",Vodafone,60
            4G,50.4502,30.5236,590058,12,414,250,"SITE_0003, roof",Vodafone,180
        """.trimIndent()
        val data = CellFileParser.parse(text)
        assertEquals(',', data.separator)
        val site = data.sites.single()
        assertEquals("SITE_0003, roof", site.name)
        assertEquals(Operator.VODAFONE, site.operator)
        assertEquals(listOf(590058L * 256 + 11, 590058L * 256 + 12), site.cells.map { it.id })
        assertEquals("B1", site.cells.first().band)
        assertEquals(2, site.cells.size)
    }

    @Test
    fun aFileOfOneTechnologyNeedsNoTechColumn() {
        val text = "site;lat;lon;enb;cell;pci;earfcn\nUA3931;50,4432;30,5161;113931;32;51;1500"
        val data = CellFileParser.parse(text)
        assertTrue(data.missing.isEmpty())
        assertTrue(data.noNetwork)
        val cell = data.sites.single().cells.single()
        assertEquals(CellTech.LTE, cell.tech)
        assertEquals(50.4432, data.sites.single().lat, 1e-9)
        assertEquals(-1, cell.mcc)
        // A network chosen for the whole file.
        val picked = CellFileParser.parse(text, CellFiles.networkOf(Operator.KYIVSTAR))
        assertEquals(Operator.KYIVSTAR, picked.sites.single().operator)
    }

    @Test
    fun aClfWithTechnologySuffixes() {
        val text = """
            25501;29166347;10001;00000;50.1234567;30.1234567;0;SITE_0001_L21, AZ: 0;0
            25501;29166348;10001;00000;50.1234567;30.1234567;0;SITE_0001_L21, AZ: 180;0
            25501;10011;1000;00000;50.1234567;30.1234567;0;SITE_0001_G, AZ: 90;0
            25501;10015;1000;00412;50.1234567;30.1234567;0;SITE_0001_U, AZ: 270;0
            25501;10021;1000;00000;50.2000000;30.2000000;0;SITE_0002_G, AZ: 10;0
            25501;10017;1000;00000;50.1234567;30.1234567;0;SITE_0001_D, AZ: 90;0
        """.trimIndent()
        val data = CellFileParser.parse(text)
        assertEquals(CellFileFormat.CLF, data.format)
        assertEquals(2, data.sites.size)
        val site = data.sites.first { it.name == "SITE_0001" }
        assertEquals(CellTech.ALL and CellTech.NR.bit.inv(), site.techs)
        val lte = site.cells.first { it.tech == CellTech.LTE }
        assertEquals(113931L, lte.node)
        assertEquals(11L, lte.cell)
        assertEquals("B1", lte.band)
        // `D` is DCS 1800: GSM.
        assertEquals(listOf("GSM 900", "DCS 1800"), site.cells.filter { it.tech == CellTech.GSM }.map { it.band })
        val umts = site.cells.single { it.tech == CellTech.UMTS }
        assertEquals(412L, umts.node)
        assertEquals(270, umts.azimuth)
        assertEquals(Operator.VODAFONE, site.operator)
        // A GSM-only site counts as 2G/3G-only.
        assertEquals(1, data.legacySites)
    }

    @Test
    fun rowsLeftOutSayWhy() {
        val text = "tech;lat;lon;cid\nLTE;;;1000\nWiMAX;50.1;30.1;1\nGSM;0;0;5\nGSM;50.1;30.1;7"
        val data = CellFileParser.parse(text)
        assertEquals(2, data.skipped[SkipReason.NO_PLACE])
        assertEquals(1, data.skipped[SkipReason.NO_TECH])
        assertEquals(1, data.cellCount)
    }

    @Test
    fun oneNameFarApartIsTwoSites() {
        val text = "tech;site;lat;lon\nGSM;1001;50.45;30.52\nGSM;1001;50.4502;30.5203\nGSM;1001;49.84;24.03"
        val data = CellFileParser.parse(text)
        assertEquals(listOf(2, 1), data.sites.map { it.cells.size })
    }

    @Test
    fun withoutAPlaceNothingIsRead() {
        val data = CellFileParser.parse("tech;site;cid\nGSM;A;1")
        assertEquals(listOf(CellField.LAT, CellField.LON), data.missing)
        assertTrue(data.sites.isEmpty())
    }

    @Test
    fun windows1251Headers() {
        val text = "стандарт;сайт;широта;довгота;азимут\nUMTS;Б-12;50.1;30.2;45"
        val data = CellFileParser.parse(text.toByteArray(charset("windows-1251")))
        val site = data.sites.single()
        assertEquals("Б-12", site.name)
        assertEquals(45, site.cells.single().azimuth)
        assertEquals(CellTech.UMTS.bit, site.techs)
    }

    @Test
    fun aSiteHasTheFirstAddressOfItsRows() {
        val data = CellFileParser.parse("""
            tech;mcc;mnc;site;lat;lon;cell;operator;address
            LTE;262;01;A;52.5;13.4;1;;
            LTE;262;01;A;52.5;13.4;2;D1;"Main Street 22; 10178"
            LTE;262;01;A;52.5;13.4;3;Other;Elsewhere
            LTE;262;01;B;52.6;13.4;1;;
        """.trimIndent())
        assertEquals(listOf("Main Street 22; 10178", null), data.sites.map { it.address })
        // The name belongs to the network: to the sites of rows that leave it out as well.
        assertEquals(listOf("D1", "D1"), data.sites.map { it.network.title })
        assertEquals(listOf("D1" to 2), data.networks.map { it.network.title to it.sites })
        assertTrue(listOf(CellField.OPERATOR, CellField.ADDRESS).all { field -> data.columns.any { it.field == field } })
    }

    @Test
    fun theDescriptionIsTheSitesAndTheNameTheCells() {
        val data = CellFileParser.parse("""
            tech;mcc;mnc;site;lat;lon;cell;Comments;name
            LTE;262;01;A;52.5;13.4;1;;A1
            LTE;262;01;A;52.5;13.4;2;"Rooftop; 32 m";A2
            LTE;262;01;A;52.5;13.4;3;Other;A3
            LTE;262;01;B;52.6;13.4;1;;B1
        """.trimIndent())
        assertEquals(listOf("Rooftop; 32 m", null), data.sites.map { it.description })
        assertEquals(listOf("A1", "A2", "A3"), data.sites.first().cells.map { it.name })
        assertEquals(CellField.DESCRIPTION, data.columns.single { it.header == "Comments" }.field)
        // Whichever comes first, both are read.
        val turned = CellFileParser.parse("tech;mcc;mnc;lat;lon;cell;description;name\nLTE;262;01;52.5;13.4;1;Tower;C1")
        assertEquals("Tower", turned.sites.single().description)
        assertEquals("C1", turned.sites.single().cells.single().name)
    }

    @Test
    fun siteNamesInTheOperatorColumnNameNoNetwork() {
        // With codes, the network stays one; a name only half of its rows give or more is its name.
        val coded = CellFileParser.parse("""
            tech;mcc;mnc;operator;lat;lon;cell
            LTE;262;01;Mill;52.50;13.4;1
            LTE;262;01;Harbour;52.52;13.4;2
            LTE;262;01;Tower;52.54;13.4;3
            LTE;262;02;Red;52.50;13.5;1
            LTE;262;02;;52.52;13.5;2
            LTE;262;02;Red;52.54;13.5;3
            LTE;262;02;Blue;52.56;13.5;4
        """.trimIndent())
        assertEquals(listOf(4, 3), coded.networks.map { it.sites })
        assertEquals("Red", coded.networks.first().network.title)
        assertTrue(coded.networks.last().network.title !in setOf("Mill", "Harbour", "Tower"))
        // Without codes each name is a network of its own.
        val named = CellFileParser.parse("tech;operator;lat;lon;cell\nLTE;Mill;52.50;13.4;1\nLTE;Harbour;52.52;13.4;2")
        assertEquals(listOf("Harbour", "Mill"), named.networks.map { it.network.title }.sortedBy { it })
    }

    /** Files name the 4G and the 5G node of a mast each; positions are a few metres apart. */
    @Test
    fun sitesOfANetworkWithinReachAreOnOneMast() {
        val data = CellFileParser.parse("""
            tech;mcc;mnc;site;lat;lon;cell;operator
            GSM;262;02;old;52.571844;13.394912;1;Vodafone
            LTE;262;02;13321;52.571844;13.394960;1;Vodafone
            NR;262;02;5516;52.571900;13.395100;1;Vodafone
            NR;262;01;7;52.571844;13.394912;1;Telekom
            LTE;262;06;8;52.571844;13.394912;1;Telekom
            UMTS;262;02;next;52.572144;13.394912;1;Vodafone
            NR;262;02;9;52.572100;13.394912;1;Vodafone
        """.trimIndent())
        val names = data.sites.map { site -> site.onMast.map { it.name } }
        assertEquals(listOf("old", "13321", "5516"), names[0])
        assertEquals("two codes of one operator", listOf("7", "8"), names[3])
        // 28 m from the first mast, 5 m from the other.
        assertEquals(listOf("next", "9"), names[5])
        for (site in data.sites) {
            assertEquals(names[site.mast.index], names[site.index])
            assertEquals(site.mast, site.onMast.first())
        }
        assertEquals(listOf(true, false, false, false, false, true, false), data.sites.map { it.legacy })
        assertEquals("hollow only if all of the mast are old", List(7) { false }, data.sites.map { it.hollow })
    }

    @Test
    fun mastsAreTheNearestWithinReachAnywhereOnEarth() {
        val random = java.util.Random(7)
        val step = 30.0 / 111_195
        for (lat in listOf(-54.8, -0.0001, 0.0, 52.5, 69.6, 84.9)) {
            val lats = DoubleArray(1_500) { lat + random.nextDouble() * step * 25 }
            val lons = DoubleArray(1_500) { listOf(-179.999, 0.0, 13.4)[it % 3] + random.nextDouble() * step * 25 / cos(Math.toRadians(lat)) }
            val networks = List(2) { SiteNetwork(262, it + 1, null) }
            val masts = Masts.of(lats, lons) { networks[it % 2] }
            val found = ArrayList<Int>()
            for (site in lats.indices) {
                fun away(mast: Int): Pair<Double, Double> = Math.abs(lats[mast] - lats[site]) to Math.abs(lons[mast] - lons[site]) * cos(Math.toRadians(lats[mast]))
                val near = found.filter { it % 2 == site % 2 && away(it).let { (north, east) -> north < step && east < step } }
                val mast = near.minByOrNull { away(it).let { (north, east) -> north * north + east * east } }
                // At the very edge of the reach the width of a degree decides, which is rounded to a row's.
                val edge = found.any { it % 2 == site % 2 && away(it).let { (north, east) -> Math.abs(north - step) < step / 1000 || Math.abs(east - step) < step / 1000 } }
                if (!edge) assertEquals("$lat: $site", mast ?: site, masts.of[site])
                if (masts.of[site] == site) found += site
            }
            assertTrue(found.size in 300..1_400)
            // Every site once, on its own mast.
            val seen = found.flatMap { mast -> generateSequence(mast) { masts.next[it].takeIf { next -> next >= 0 } }.onEach { assertEquals(mast, masts.of[it]) }.toList() }
            assertEquals(lats.indices.toList(), seen.sorted())
        }
    }

    /** «Vodafone» is 255 01 only in Ukraine. Elsewhere a name without a code is a network of any code. */
    @Test
    fun anOperatorsNameIsANetworkAnywhere() {
        val data = CellFileParser.parse("""
            tech;site;lat;lon;cell;operator
            LTE;1;52.5;13.4;1;Vodafone
            LTE;1;52.5;13.4;1;Telekom
            LTE;1;50.45;30.5;1;Vodafone
            LTE;1;50.45;30.5;1;Київстар
            LTE;2;52.5;13.4;1;
        """.trimIndent())
        assertEquals(listOf(-1, -1, 255, 255, -1), data.sites.map { it.mcc })
        assertEquals(listOf("Vodafone", "Telekom", "Vodafone", "Київстар", null), data.sites.map { it.network.operator })
        assertEquals(listOf(null, null, Operator.VODAFONE, Operator.KYIVSTAR, null), data.sites.map { it.operator })
    }

    @Test
    fun anAzimuthThatIsNoDirectionIsUnknown() {
        fun azimuths(separator: Char, vararg written: String) =
            CellFileParser.parse("tech;lat;lon;cell;azimuth\n".replace(';', separator) + written.withIndex().joinToString("\n") { (at, text) -> "LTE;50.1;30.1;$at;$text".replace(';', separator) })
                .sites.single().cells.map { it.azimuth }
        assertEquals(listOf(0, 350, 120, 0, -1, -1, -1), azimuths(';', "0", "-10", "120,5", "360", "999", "", "north"))
        val clf = CellFileParser.parse("25501;5;1;0;50.1;30.1;0;A_G, AZ: 999;0\n25501;6;1;0;50.1;30.1;0;A_G, az:  45;0").sites.single()
        assertEquals(listOf(-1, 45), clf.cells.map { it.azimuth })
    }

    @Test
    fun everyLineEndAndAByteOrderMark() {
        for (end in listOf("\n", "\r\n", "\r", "\n\n")) {
            val data = CellFileParser.parse("\uFEFF  # note" + end + "tech;site;lat;lon" + end + " " + end + "LTE;A;50.1;30.1" + end + "#LTE;B;50.2;30.1" + end + "NR;C;50.3;30.1")
            assertEquals(2, data.rows)
            assertEquals(listOf("A", "C"), data.sites.map { it.name })
        }
    }

    /** The file is read in blocks of 64 KB: rows, letters of several bytes and quotes fall across their borders. */
    @Test
    fun aFileLongerThanABlock() {
        val text = buildString {
            append("tech;site;lat;lon;cid;name\n")
            for (n in 0 until 9_000) append("LTE;\"Дах ${n / 3}; 😀\";50.${10_000 + n / 3};30.5;${256L * (n / 3) + n % 3};сота «$n»\n")
        }
        assertTrue(text.toByteArray().size > 8 * 65_536)
        val data = CellFileParser.parse(text)
        assertEquals(9_000, data.cellCount)
        assertEquals(3_000, data.sites.size)
        data.sites.forEachIndexed { at, site ->
            assertEquals("Дах $at; 😀", site.name)
            assertEquals(listOf(0L, 1L, 2L), site.cells.map { it.cell })
            assertEquals("сота «${at * 3 + 1}»", site.cells[1].name)
        }
    }

    @Test
    fun oneBadByteMakesItWindows1251() {
        val rows = "tech;site;lat;lon\n" + "LTE;Київ;50.1;30.1\n".repeat(5_000)
        assertEquals("Київ", CellFileParser.parse(rows).sites.single().name)
        assertEquals("Київ", CellFileParser.parse(rows.toByteArray(charset("windows-1251"))).sites.single().name)
        // Valid but for its last byte, cut within a letter.
        val cut = (rows + "LTE;К").toByteArray().dropLast(1).toByteArray()
        assertEquals(String("Київ".toByteArray(), charset("windows-1251")), CellFileParser.parse(cut).sites.single().name)
    }

    /** A placeholder in every row's site column must not be looked for at each of its places. */
    @Test
    fun aNameOfThousandsOfPlacesIsASitePerPlace() {
        val places = 20_000
        val text = buildString {
            append("tech;site;lat;lon;cell\n")
            for (cell in 0 until 2) for (place in 0 until places) append("LTE;n/a;").append(40 + place / 200 * 0.05).append(';').append(5 + place % 200 * 0.05).append(';').append(cell).append('\n')
        }
        val data = CellFileParser.parse(text)
        assertEquals(places, data.sites.size)
        assertTrue(data.sites.all { it.name == "n/a" && it.cells.size == 2 })
    }

    /** [header], then [rows] rows of one letter, made as they are read. */
    private class Rows(header: String, rows: Int) : java.io.InputStream() {
        private val head = header.toByteArray()
        private val size = head.size + rows * 2L
        private var at = 0L
        override fun read(): Int = throw UnsupportedOperationException()
        override fun read(into: ByteArray, from: Int, size: Int): Int {
            if (at == this.size) return -1
            val count = minOf(size.toLong(), this.size - at).toInt()
            for (n in 0 until count) {
                into[from + n] = if (at < head.size) head[at.toInt()] else if ((at - head.size) % 2 == 0L) 'a'.code.toByte() else '\n'.code.toByte()
                at++
            }
            return count
        }
    }

    @Test
    fun moreRowsThanCanBeKeptAreRefused() {
        val rows = RowsByKey.MOST_ROWS
        val refused = runCatching { CellFileParser.parse({ Rows("tech;lat;lon\n", rows) }) }.exceptionOrNull()
        assertEquals(rows + 1, (refused as TooManyRows).rows)
        // Not a cell file at all, however long: said by its columns.
        assertEquals(listOf(CellField.LAT, CellField.LON, CellField.TECH), CellFileParser.parse({ Rows("", rows) }).missing)
    }

    @Test
    fun theExtentLeavesOutAMistypedPlace() {
        val text = buildString {
            append("tech;site;lat;lon\n")
            for (n in 0 until 1_000) append("LTE;S$n;${48 + n % 100 * 0.05};${8 + n / 100 * 0.5}\n")
            append("LTE;WRONG;-50;-50\nLTE;FAR;84.7;12\n")
        }
        val extent = CellFileParser.parse(text).extent!!
        assertEquals(listOf(48.0, 8.0, 52.95, 12.5), listOf(extent.south, extent.west, extent.north, extent.east).map { Math.round(it * 100) / 100.0 })
        // With few sites each of them counts.
        val few = CellFileParser.parse("tech;site;lat;lon\nLTE;A;50;10\nLTE;B;10;-20").extent!!
        assertEquals(listOf(10.0, -20.0, 50.0, 10.0), listOf(few.south, few.west, few.north, few.east))
        assertEquals(null, CellFileParser.parse("tech;site;lat;lon\n").extent)
    }

    @Test
    fun readingTellsItsProgressAndCanBeStopped() {
        val bytes = ("tech;site;lat;lon\n" + "LTE;A;50.1;30.1\n".repeat(50_000)).toByteArray()
        val shares = ArrayList<Float>()
        CellFileParser.parse({ bytes.inputStream() }) { shares += it }
        assertTrue(shares.size > 5 && shares == shares.sorted() && shares.last() == 1f)
        var calls = 0
        val stopped = runCatching { CellFileParser.parse({ bytes.inputStream() }) { if (++calls == 3) throw IllegalStateException("stop") } }
        assertEquals("stop", stopped.exceptionOrNull()?.message)
        assertEquals(3, calls)
    }
}
