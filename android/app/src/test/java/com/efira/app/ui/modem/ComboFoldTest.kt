package com.efira.app.ui.modem

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ComboFoldTest {
    @Test
    fun foldsAndUnfoldsNormallyWhenNotFrozen() {
        val fold = ComboFold(turnPx = 48f)
        assertFalse(fold.folded)
        fold.connection.onPostScroll(Offset(0f, -60f), Offset.Zero, NestedScrollSource.UserInput)
        assertTrue(fold.folded)
        fold.connection.onPostScroll(Offset(0f, 60f), Offset.Zero, NestedScrollSource.UserInput)
        assertFalse(fold.folded)
    }

    @Test
    fun frozenIgnoresDownwardScrollAndPreservesRun() {
        val fold = ComboFold(turnPx = 48f)
        fold.frozen = true
        fold.connection.onPostScroll(Offset(0f, -800f), Offset.Zero, NestedScrollSource.UserInput)
        fold.connection.onPostScroll(Offset(0f, -800f), Offset.Zero, NestedScrollSource.UserInput)
        assertFalse(fold.folded)
        // Unfreezing must not carry over run accumulated during the capture.
        fold.frozen = false
        fold.connection.onPostScroll(Offset(0f, -10f), Offset.Zero, NestedScrollSource.UserInput)
        assertFalse(fold.folded)
        fold.connection.onPostScroll(Offset(0f, -40f), Offset.Zero, NestedScrollSource.UserInput)
        assertTrue(fold.folded)
    }

    @Test
    fun frozenIgnoresUpwardScrollAndTopOverscrollWhenAlreadyFolded() {
        val fold = ComboFold(turnPx = 48f)
        fold.connection.onPostScroll(Offset(0f, -60f), Offset.Zero, NestedScrollSource.UserInput)
        assertTrue(fold.folded)
        fold.frozen = true
        fold.connection.onPostScroll(Offset(0f, 800f), Offset.Zero, NestedScrollSource.UserInput)
        fold.connection.onPostScroll(Offset.Zero, Offset(0f, 200f), NestedScrollSource.UserInput)
        assertTrue(fold.folded)
    }
}
