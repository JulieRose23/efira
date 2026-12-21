package com.efira.app.ui.modem

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.unit.Velocity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PopupStashTest {
    // In its place on a phone the bar is its room's width: how far it is past an edge is how far it was pulled.

    @Test
    fun letGoOfInsideItDoesNotTuck() {
        assertEquals(0, tuckSide(0f, 0f, 0f, 0))
        assertEquals(0, tuckSide(0.4f, -1.4f, 0f, 0))
        assertEquals(0, tuckSide(-1.4f, 0.4f, 0f, 0))
    }

    @Test
    fun pastHalfOrThrownItGoesOverTheEdge() {
        assertEquals(1, tuckSide(0.5f, -1.5f, 0f, 0))
        assertEquals(-1, tuckSide(-1.5f, 0.5f, 0f, 0))
        assertEquals(1, tuckSide(0.2f, -1.2f, 2f, 0))
        assertEquals(-1, tuckSide(-1.2f, 0.2f, -2f, 0))
        // Dragged far, but thrown back.
        assertEquals(0, tuckSide(0.6f, -1.6f, -2f, 0))
    }

    @Test
    fun aThrowFromFarInsideDoesNotTuck() {
        // Standing in the middle of a wide window: it lands at the edge instead.
        assertEquals(0, tuckSide(-0.8f, -0.8f, 9f, 0))
        assertEquals(0, tuckSide(0.3f, -1.3f, -9f, 0))
        assertEquals(0, tuckSide(0.8f, -1.8f, -20f, 1))
        assertEquals(0, tuckSide(-1.8f, 0.8f, 20f, -1))
    }

    @Test
    fun inANarrowWindowAThrowTucksFromItsPlaceButNotAcross() {
        // Its place 0.8 of its width from either edge; a wide window would let these throws land at the edge.
        assertEquals(1, tuckSide(-0.6f, -1.0f, 6f, 0, 0.8f, 0.8f))
        assertEquals(-1, tuckSide(-1.0f, -0.6f, -6f, 0, 0.8f, 0.8f))
        assertEquals(0, tuckSide(-0.6f, -1.0f, -6f, 0, 0.8f, 0.8f))
        // Full width: pulled out of the right tab and thrown left, it goes back into its place.
        assertEquals(0, tuckSide(0.3f, -1.3f, -9f, 1, 0f, 0f))
    }

    @Test
    fun outOfTheTabAShortPullIsEnough() {
        assertEquals(1, tuckSide(0.97f, -1.97f, 0f, 1))
        assertEquals(0, tuckSide(0.8f, -1.8f, 0f, 1))
        assertEquals(0, tuckSide(0.95f, -1.95f, -1f, 1))
        assertEquals(-1, tuckSide(-1.97f, 0.97f, 0f, -1))
        assertEquals(0, tuckSide(-1.8f, 0.8f, 0f, -1))
    }

    private val room = Rect(300f, 400f, 1300f, 1600f)
    private val home = Offset(800f, 1700f)

    @Test
    fun letGoOfItStaysThere() {
        assertEquals(Offset(600f, 900f), landing(Offset(600f, 900f), Velocity.Zero, home, room, 1f))
    }

    @Test
    fun nearItsPlaceItGoesBack() {
        assertNull(landing(Offset(820f, 1650f), Velocity.Zero, home, room, 1f))
        // Thrown towards its place from afar.
        assertNull(landing(Offset(800f, 1300f), Velocity(0f, 1600f), home, room, 1f))
    }

    @Test
    fun aThrowCarriesItOnWithinItsRoom() {
        assertEquals(Offset(700f, 900f), landing(Offset(600f, 900f), Velocity(400f, 0f), home, room, 1f))
        assertEquals(Offset(1300f, 400f), landing(Offset(900f, 700f), Velocity(4000f, -4000f), home, room, 1f))
    }

    @Test
    fun theSidesAndTheMiddleDrawItNear() {
        assertEquals(Offset(300f, 400f), landing(Offset(320f, 420f), Velocity.Zero, home, room, 1f))
        assertEquals(Offset(800f, 900f), landing(Offset(815f, 900f), Velocity.Zero, home, room, 1f))
        assertEquals(Offset(1300f, 1600f), landing(Offset(1280f, 1580f), Velocity.Zero, home, room, 1f))
        // Further: where it was let go.
        assertEquals(Offset(345f, 900f), landing(Offset(345f, 900f), Velocity.Zero, home, room, 1f))
        // Pulls are in dp.
        assertEquals(Offset(300f, 900f), landing(Offset(345f, 900f), Velocity.Zero, home, room, 2f))
    }

    @Test
    fun aBarWiderThanItsRoomStaysInTheMiddle() {
        val room = centreRoom(12f, 100f, 1068f, 2000f, 1056f, 200f)
        assertEquals(540f, room.left, 0f)
        assertEquals(540f, room.right, 0f)
        assertEquals(200f, room.top, 0f)
        assertEquals(1900f, room.bottom, 0f)
        assertEquals(500f, centreRoom(0f, 0f, 1000f, 100f, 1200f, 200f).center.x, 0f)
    }

    @Test
    fun theTabStaysOnThePage() {
        assertEquals(500f, tabMiddle(500f, emptyList(), 200f, 900f), 0f)
        assertEquals(200f, tabMiddle(20f, emptyList(), 200f, 900f), 0f)
        assertEquals(900f, tabMiddle(1500f, emptyList(), 200f, 900f), 0f)
        // A screen too short for both limits.
        assertEquals(200f, tabMiddle(150f, emptyList(), 200f, 120f), 0f)
    }

    @Test
    fun twoTabsStandApart() {
        assertEquals(400f, tabMiddle(480f, listOf(500f to 100f), 200f, 900f), 0f)
        assertEquals(600f, tabMiddle(520f, listOf(500f to 100f), 200f, 900f), 0f)
        // No room below the other tab: goes above it.
        assertEquals(780f, tabMiddle(900f, listOf(880f to 100f), 200f, 900f), 0f)
        assertEquals(300f, tabMiddle(300f, listOf(500f to 100f), 200f, 900f), 0f)
    }

    @Test
    fun theContentGoesIntoTheGlassOverTheEdge() {
        assertEquals(0f, veil(0f), 0f)
        assertEquals(0f, veil(0.18f), 0f)
        assertEquals(0.5f, veil(0.53f), 0.001f)
        assertEquals(1f, veil(0.9f), 0f)
        // Blur starts before the fade.
        assertEquals(0f, haze(0.1f), 0f)
        assertTrue(haze(0.15f) > 0f)
        assertEquals(1f, haze(1f), 0f)
    }

    @Test
    fun pastItsEndAHardThrowIsSlowedDown() {
        assertEquals(4f, pastEnd(4f, 6f, 13f), 0f)
        assertEquals(6f, pastEnd(6f, 6f, 13f), 0f)
        // Continuous where the slowdown starts, and never past the maximum.
        assertEquals(1f, pastEnd(6.01f, 6f, 13f) / 6.01f, 0.001f)
        assertTrue(pastEnd(20f, 6f, 13f) in 11f..13f)
        assertTrue(pastEnd(500f, 6f, 13f) <= 13f)
    }
}
