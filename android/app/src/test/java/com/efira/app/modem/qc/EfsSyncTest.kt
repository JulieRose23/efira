package com.efira.app.modem.qc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Waiting for the modem's flash sync: done, not yet, and a modem that doesn't say are three answers. */
class EfsSyncTest {
    private var clock = 0L
    private var asked = 0

    /** Waits up to a second on a clock that only the pauses move; [answers] in turn, the last one repeated. */
    private fun EfsSync.told(vararg answers: Boolean?): Boolean? =
        await(1_000, pause = { clock += it }, ask = { token ->
            assertEquals(77L, token)
            answers[minOf(asked++, answers.lastIndex)]
        }, now = { clock })

    @Test
    fun nothingLeftToSyncIsDoneUnasked() {
        assertEquals(true, EfsSync(done = true, token = null).told(false))
        assertEquals(0, asked)
    }

    @Test
    fun noTokenIsUnknownUnasked() {
        assertNull(EfsSync(done = false, token = null).told(true))
        assertEquals(0, asked)
    }

    @Test
    fun askedUntilDone() {
        assertEquals(true, EfsSync(done = false, token = 77).told(false, null, true))
        assertEquals(3, asked)
        assertEquals(800L, clock)
    }

    /** The time runs out: asked once more at its end, then "not yet". */
    @Test
    fun stillWritingIsFalse() {
        assertEquals(false, EfsSync(done = false, token = 77).told(false))
        assertEquals(4, asked)
        assertEquals(1_200L, clock)
    }

    /** One "not yet" counts even when later questions go unanswered; no answer at all is unknown. */
    @Test
    fun silenceIsUnknown() {
        assertEquals(false, EfsSync(done = false, token = 77).told(false, null))
        asked = 0
        assertNull(EfsSync(done = false, token = 77).told(null))
    }
}
