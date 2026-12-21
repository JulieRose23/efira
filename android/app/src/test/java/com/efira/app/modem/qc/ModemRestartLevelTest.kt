package com.efira.app.modem.qc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/** The modem restart goes ahead only where the kernel says it restarts the modem alone; unknown is a no. */
class ModemRestartLevelTest {
    @Test
    fun msmSubsysRelatedRestarts() {
        assertNull(ModemRestartLevel.refusal("subsys adsp RELATED\nsubsys modem RELATED\nsubsys esoc0 RELATED\nrproc"))
    }

    @Test
    fun msmSubsysSystemIsRefused() {
        assertEquals(
            "the modem's restart level is SYSTEM, so the whole phone would restart",
            ModemRestartLevel.refusal("subsys modem SYSTEM\nsubsys adsp SYSTEM\nrproc"),
        )
    }

    /** Kernels from 5.10: no msm_subsys, the modem is a remoteproc named after its node. */
    @Test
    fun remoteprocRecoveryEnabledRestarts() {
        val out = "subsys\nrproc 188101c.remoteproc-spss disabled\nrproc 3000000.remoteproc-adsp enabled\nrproc 4080000.remoteproc-mss enabled"
        assertNull(ModemRestartLevel.refusal(out))
        assertNull(ModemRestartLevel.refusal("rproc mss enabled"))
    }

    @Test
    fun remoteprocRecoveryDisabledIsRefused() {
        assertNotNull(ModemRestartLevel.refusal("subsys\nrproc 3000000.remoteproc-adsp enabled\nrproc 4080000.remoteproc-mss disabled"))
    }

    /** Nothing names the modem: an external modem under esoc, other remote processors only, or an unread root shell. */
    @Test
    fun unknownIsRefused() {
        val unknown = "the kernel doesn't say whether it restarts the modem alone, so the whole phone could restart"
        assertEquals(unknown, ModemRestartLevel.refusal("subsys esoc0 RELATED\nsubsys adsp RELATED\nrproc"))
        assertEquals(unknown, ModemRestartLevel.refusal("subsys\nrproc 9bb00000.remoteproc-wpss enabled\nrproc 4080000.remoteproc enabled"))
        assertEquals(unknown, ModemRestartLevel.refusal("subsys modem\nrproc"))
        assertEquals(unknown, ModemRestartLevel.refusal(""))
        assertEquals(unknown, ModemRestartLevel.refusal(null))
    }

    @Test
    fun checkReturnsLabelAlongsideRefusal() {
        val related = ModemRestartLevel.check("subsys modem RELATED\nrproc")
        assertNull(related.refusal)
        assertEquals("msm_subsys: RELATED", related.label)

        val system = ModemRestartLevel.check("subsys modem SYSTEM\nrproc")
        assertEquals("the modem's restart level is SYSTEM, so the whole phone would restart", system.refusal)
        assertEquals("msm_subsys: SYSTEM", system.label)

        val rprocOn = ModemRestartLevel.check("subsys\nrproc 4080000.remoteproc-mss enabled")
        assertNull(rprocOn.refusal)
        assertEquals("remoteproc-mss: enabled", rprocOn.label)

        val rprocOff = ModemRestartLevel.check("subsys\nrproc 4080000.remoteproc-mss disabled")
        assertNotNull(rprocOff.refusal)
        assertEquals("remoteproc-mss: disabled", rprocOff.label)

        val unknown = ModemRestartLevel.check("")
        assertNotNull(unknown.refusal)
        assertNull(unknown.label)
    }
}
