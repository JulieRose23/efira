package com.efira.app.modem

import com.efira.app.core.CellTech
import com.efira.app.core.NodeKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SiteFinderTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val node = NodeKey(262_002, CellTech.LTE, 1000, 0)
    private val gnb = NodeKey(262_002, CellTech.NR, 46_499, 22)

    private fun sight(north: Int, distanceM: Double? = 500.0, cell: Long = 256_001) = Sight(cell, 51.0 + north / 1000.0, 6.5, -90.25, distanceM)

    @Test
    fun itGoesOnFromWhatItHasKept() {
        val finder = SiteFinder(folder.root)
        val first = finder.add(node, listOf(sight(0), sight(5)))!!
        assertNull("nothing new at a place it knows", finder.add(node, listOf(sight(5))))
        assertNotNull(finder.add(gnb, listOf(sight(3, null))))
        assertEquals(setOf("262002-enb-1000", "262002-gnb22-46499"), folder.root.list()!!.toSet())
        val later = SiteFinder(folder.root)
        val same = later.place(node)!!
        assertTrue(Geo.distance(first.lat, first.lon, same.lat, same.lon) < 1)
        assertTrue("a new place makes it surer", later.add(node, listOf(sight(0), sight(5), sight(9), Sight(256_002, 51.004, 6.52, null, 1300.0)))!!.radiusM < first.radiusM)
    }

    @Test
    fun aDistanceWhereThereWasNoneIsNew() {
        val finder = SiteFinder(folder.root)
        finder.add(node, listOf(sight(0, null), sight(5)))
        assertNotNull(finder.add(node, listOf(sight(0, 400.0))))
    }

    @Test
    fun itForgets() {
        val finder = SiteFinder(folder.root)
        for (each in listOf(node, gnb)) finder.add(each, listOf(sight(0)))
        finder.keep(setOf(gnb))
        assertNull(finder.place(node))
        assertNotNull(finder.place(gnb))
        finder.forget(gnb)
        assertEquals(0, folder.root.list()!!.size)
        assertNull(SiteFinder(folder.root).place(gnb))
    }
}
