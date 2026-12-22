package com.efira.app.modem

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SearchWordsTest {
    @Test
    fun aLabelKeepsItsNumber() {
        assertEquals(listOf("nr", "reconf"), SearchWords.of("  nr \t RECONF "))
        assertEquals(listOf("pci 245", "arfcn 1300", "release"), SearchWords.of("PCI 245 EARFCN:1300 release"))
        assertEquals(listOf("arfcn 627264"), SearchWords.of("nr-arfcn 627264"))
        assertEquals(listOf("pci", "arfcn", "setup"), SearchWords.of("pci earfcn setup"))
        assertEquals(listOf("psc 12", "81/2"), SearchWords.of("psc12 81/2"))
        assertEquals(emptyList<String>(), SearchWords.of(" "))
    }

    @Test
    fun wordsInAnyOrderAndPlace() {
        assertTrue(SearchWords.inAny("band list", "!NRRRC.MANUAL_NR_BAND_LIST"))
        assertTrue(SearchWords.inAny("eu common", "EU_COMMON"))
        assertTrue(SearchWords.inAny("EU_COMMON", "EU_COMMON"))
        assertFalse(SearchWords.inAny("eu common", "EU_OPEN"))
        assertTrue(SearchWords.inAny("germany frankfurt", "Frankfurt", null, "Germany"))
        assertFalse(SearchWords.inAny("france frankfurt", "Frankfurt", null, "Germany"))
        assertTrue(SearchWords.inAny("", "anything"))
    }
}
