package com.efira.app.map

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LocationHaloTest {
    /** The phases of the frames drawn in one cycle on a display of [hz]: each on the first refresh once it is due. */
    private fun frames(hz: Int): List<Long> {
        val refresh = 1_000.0 / hz
        val out = ArrayList<Long>()
        var at = 0.0
        while (at < 1_000) {
            out += at.toLong()
            val due = at + haloWait(at.toLong())
            at = kotlin.math.ceil(due / refresh - 1e-6) * refresh
        }
        return out
    }

    @Test
    fun drawsOnlyWhatIsSeen() {
        for (hz in listOf(60, 90, 120)) {
            val frames = frames(hz)
            assertTrue("$hz Hz: ${frames.size}", frames.size in 15..20)
            // The last of a cycle finds the halo gone, so nothing of it stays until the next.
            assertTrue(haloGrown(frames.last()) >= 0.995f)
            // Between two frames neither its size (14 dp more) nor its opacity (102 of 255) takes a visible step.
            for ((a, b) in frames.zipWithNext()) if (a > 300) assertTrue("$a $b", haloGrown(b) - haloGrown(a) < 0.1f)
        }
    }

    @Test
    fun goneItWaitsForItsNextCycle() {
        assertEquals(300L, haloWait(700))
        assertEquals(26L, haloWait(0))
    }
}
