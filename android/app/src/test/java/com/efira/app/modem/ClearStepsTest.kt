package com.efira.app.modem

import com.efira.app.modem.qc.RootFailure
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.IOException

/** "Clear all": every step tried, every refusal reported once, in one wording on every modem. */
class ClearStepsTest {
    @Test
    fun everyStepRunsAndCausesAreGrouped() {
        val ran = ArrayList<String>()
        val steps = ClearSteps()
        steps.run("Cell lock") { ran += "lock"; throw IOException("not now") }
        steps.run("Network type") { ran += "type"; throw IllegalArgumentException("no technology left") }
        steps.run("Bands") { ran += "bands"; throw IOException("not now") }
        steps.run("NR mode") { ran += "mode" }
        assertEquals(listOf("lock", "type", "bands", "mode"), ran)
        assertEquals("Cell lock, Bands: not now; Network type: no technology left", steps.failure())
    }

    @Test
    fun noRootStopsTheRest() {
        val ran = ArrayList<String>()
        val steps = ClearSteps()
        steps.run("Cell lock") { ran += "lock" }
        steps.run("Bands") { ran += "bands"; throw RootFailure(RootFailure.Reason.NO_HELPER, "the helper does not answer") }
        steps.run("NR mode") { ran += "mode" }
        steps.run("PLMN lock") { ran += "plmn" }
        assertEquals(listOf("lock", "bands"), ran)
        assertEquals("Bands: the helper does not answer; not sent: NR mode, PLMN lock", steps.failure())
    }

    @Test
    fun oneStepReadsAsItsCauseAlone() {
        val steps = ClearSteps()
        steps.run("Bands") { throw IOException("refused") }
        assertEquals("refused", steps.failure())
        val quiet = ClearSteps()
        quiet.run("Bands") {}
        assertNull(quiet.failure())
        // Without a message: the failure's kind.
        val bare = ClearSteps()
        bare.run("Bands") { throw IllegalStateException() }
        assertEquals("IllegalStateException", bare.failure())
    }

    @Test
    fun theSameTextAsQmis() {
        // QMI requests read the same: causes in first order, the requests each refused, then what was not sent.
        assertEquals(
            "Network type, LTE bands: QMI error 48; NR bands: QMI error 94; not sent: NR SA bands",
            forcingFailures(listOf("Network type" to "QMI error 48", "NR bands" to "QMI error 94", "LTE bands" to "QMI error 48"), listOf("NR SA bands"), several = true),
        )
        assertEquals("QMI error 48", forcingFailures(listOf("Network type" to "QMI error 48"), emptyList(), several = false))
        assertNull(forcingFailures(emptyList(), listOf("Bands"), several = true))
    }
}
