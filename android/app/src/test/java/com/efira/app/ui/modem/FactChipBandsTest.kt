package com.efira.app.ui.modem

import org.junit.Assert.assertEquals
import org.junit.Test

class FactChipBandsTest {
    @Test
    fun shorterSecondLineKeepsItsOwnRightEdge() {
        val bands = listOf(
            LineBand(0f, 0f, 316f, 16f),
            LineBand(0f, 16f, 62f, 32f),
        )
        assertEquals(bands, snapLineBands(bands, radius = 5f))
    }

    @Test
    fun widerSecondLineKeepsStep() {
        val bands = listOf(
            LineBand(0f, 0f, 180f, 16f),
            LineBand(0f, 16f, 316f, 32f),
        )
        assertEquals(bands, snapLineBands(bands, radius = 5f))
    }

    @Test
    fun nearlyEqualRightEdgesSnapToWiderLine() {
        val bands = listOf(
            LineBand(0f, 0f, 316f, 16f),
            LineBand(0f, 16f, 310f, 32f),
        )
        assertEquals(
            listOf(LineBand(0f, 0f, 316f, 16f), LineBand(0f, 16f, 316f, 32f)),
            snapLineBands(bands, radius = 5f),
        )
    }

    @Test
    fun exactDoubleRadiusDifferenceDoesNotSnap() {
        val bands = listOf(
            LineBand(0f, 0f, 200f, 16f),
            LineBand(0f, 16f, 190f, 32f),
        )
        assertEquals(bands, snapLineBands(bands, radius = 5f))
    }

    @Test
    fun rtlNearEqualLeftEdgesSnapToLeftmost() {
        val bands = listOf(
            LineBand(4f, 0f, 300f, 16f),
            LineBand(0f, 16f, 300f, 32f),
        )
        assertEquals(
            listOf(LineBand(0f, 0f, 300f, 16f), LineBand(0f, 16f, 300f, 32f)),
            snapLineBands(bands, radius = 5f),
        )
    }

    @Test
    fun singleLinePassesThroughUnchanged() {
        val bands = listOf(LineBand(0f, 0f, 120f, 16f))
        assertEquals(bands, snapLineBands(bands, radius = 5f))
    }
}
