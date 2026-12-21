package com.efira.app.ui.shot

import androidx.compose.ui.geometry.Rect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class StitchTrackTest {
    @Test
    fun viewBoundsRoundsInwardAndClamps() {
        assertEquals(100 to 2400, viewBounds(Rect(0f, 100f, 1080f, 2400f), 2400))
        assertEquals(101 to 2399, viewBounds(Rect(0f, 100.2f, 1080f, 2399.8f), 2400))
        assertEquals(0 to 2400, viewBounds(Rect(0f, -5f, 1080f, 2410f), 2400))
    }

    @Test
    fun lazyFixedViewportCoversEveryRowExactlyOnce() {
        val contentHeight = 3500
        val from = 1400
        val to = 2400
        val covered = 66
        val stitched = ArrayList<Int>()
        var scrollPos = 0
        val track = StitchTrack(exact = false, initialFrom = from, initialTo = to, initialAt = 0f)
        for (y in from until to) stitched += scrollPos + (y - from)
        while (true) {
            val span = to - from
            val step = span - covered
            val maxScroll = contentHeight - span
            val moved = (maxScroll - scrollPos).coerceIn(0, step)
            if (moved == 0) break
            scrollPos += moved
            val (seam, fresh) = track.next(moved.toFloat(), step, span, from, to, 0f)!!
            for (y in seam until seam + fresh) stitched += scrollPos + (y - from)
            track.took(fresh)
        }
        assertEquals((0 until contentHeight).toList(), stitched)
    }

    @Test
    fun lazyFractionalMovesDoNotDrift() {
        val track = StitchTrack(exact = false, initialFrom = 100, initialTo = 1000, initialAt = 0f)
        var total = 0
        repeat(5) {
            val (_, fresh) = track.next(800.4f, 834, 900, 100, 1000, 0f)!!
            total += fresh
            track.took(fresh)
        }
        // 5 * 800.4 = 4002.0 exact
        assertEquals(4002, total)
    }

    @Test
    fun lazyViewportGrowthMidCaptureStitchesCleanly() {
        val contentHeight = 4000
        var from = 1400
        val to = 2400
        val covered = 66
        var scrollPos = 0
        val stitched = ArrayList<Int>()
        val track = StitchTrack(exact = false, initialFrom = from, initialTo = to, initialAt = 0f)
        for (y in from until to) stitched += scrollPos + (y - from)

        // Step 1: full scroll while header shrinks by 130 px before the frame records.
        val beforeSpan1 = to - from
        val step1 = beforeSpan1 - covered
        scrollPos += step1
        from -= 130
        val (seam1, fresh1) = track.next(step1.toFloat(), step1, beforeSpan1, from, to, 0f)!!
        for (y in seam1 until seam1 + fresh1) stitched += scrollPos + (y - from)
        track.took(fresh1)

        // Step 2: another full scroll while header shrinks by 120 px more.
        val beforeSpan2 = to - from
        val step2 = beforeSpan2 - covered
        scrollPos += step2
        from -= 120
        val (seam2, fresh2) = track.next(step2.toFloat(), step2, beforeSpan2, from, to, 0f)!!
        for (y in seam2 until seam2 + fresh2) stitched += scrollPos + (y - from)
        track.took(fresh2)

        // Step 3: hits bottom, then header shrinks 80 px after the scroll (lazy list clamps to bottom).
        val beforeSpan3 = to - from
        val step3 = beforeSpan3 - covered
        val moved3 = (contentHeight - beforeSpan3 - scrollPos).coerceIn(0, step3)
        scrollPos += moved3
        from -= 80
        scrollPos = (scrollPos - 80).coerceAtLeast(0)
        val (seam3, fresh3) = track.next(moved3.toFloat(), step3, beforeSpan3, from, to, 0f)!!
        for (y in seam3 until seam3 + fresh3) stitched += scrollPos + (y - from)
        track.took(fresh3)

        assertEquals((0 until contentHeight).toList(), stitched)
    }

    @Test
    fun plainScrollHandlesShrinkGrowthAndBottomClamp() {
        val contentHeight = 2500
        var from = 200
        val to = 1200
        var scrollPos = 0
        val stitched = ArrayList<Int>()
        val track = StitchTrack(exact = true, initialFrom = from, initialTo = to, initialAt = 0f)
        for (y in from until to) stitched += scrollPos + (y - from)

        // Step 1: header grows by 500 px while scrolling 300 px -> no new rows exposed past end=1000.
        scrollPos = 300
        from = 700
        assertNull(track.next(300f, 934, 1000, from, to, scrollPos.toFloat()))

        // Step 2: scroll 434 px with shrunk viewport (height 500) -> exposes rows 1000..1234.
        scrollPos = 734
        val (seam2, fresh2) = track.next(434f, 434, 500, from, to, scrollPos.toFloat())!!
        for (y in seam2 until seam2 + fresh2) stitched += scrollPos + (y - from)
        track.took(fresh2)

        // Step 3: scroll 434 px more -> scrollPos=1168, exposes rows 1234..1668.
        scrollPos = 1168
        val (seam3, fresh3) = track.next(434f, 434, 500, from, to, scrollPos.toFloat())!!
        for (y in seam3 until seam3 + fresh3) stitched += scrollPos + (y - from)
        track.took(fresh3)

        // Step 4: scroll 434 px more -> scrollPos=1602, exposes rows 1668..2102.
        scrollPos = 1602
        val (seam4, fresh4) = track.next(434f, 434, 500, from, to, scrollPos.toFloat())!!
        for (y in seam4 until seam4 + fresh4) stitched += scrollPos + (y - from)
        track.took(fresh4)

        // Step 5: scroll to bottom (398 px -> 2000), then header shrinks by 500 px -> ScrollState clamps to 1500.
        from = 200
        scrollPos = 1500
        val (seam5, fresh5) = track.next(398f, 434, 500, from, to, scrollPos.toFloat())!!
        for (y in seam5 until seam5 + fresh5) stitched += scrollPos + (y - from)
        track.took(fresh5)

        assertEquals((0 until contentHeight).toList(), stitched)
    }
}
