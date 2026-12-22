package com.efira.app.ui.components

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ProgressLineTest {
    @Test
    fun aSlowLineIsRedrawnOnlyWhenItHasMoved() {
        // 360 dp over 15 s, 40 s and an hour, renewed every 250 ms.
        assertEquals(7, glideFrames(6f, 250))
        assertEquals(3, glideFrames(2.25f, 250))
        assertEquals(1, glideFrames(0.025f, 250))
        assertEquals(1, glideFrames(0f, 250))
    }

    @Test
    fun aFastOneGoesAtTheDisplaysRate() {
        assertNull(glideFrames(180f, 250))
        assertNull(glideFrames(180f, 450))
        assertNull(glideFrames(30f, 250))
    }

    @Test
    fun atOnceIsOneFrame() {
        assertEquals(1, glideFrames(2f, 0))
    }
}
