package com.efira.app.ui.modem

import com.efira.app.modem.NrQosFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** A QoS flow's name and bit-rate pairs as the SA session card writes them. */
class QosFlowTextTest {
    @Test
    fun theDefaultFlowSaysSoOnASecondLine() {
        assertEquals("QFI 5\nDefault", qosFlowName(NrQosFlow(qfi = 5, fiveQi = 5, default = true)))
        assertEquals("QFI 1", qosFlowName(NrQosFlow(qfi = 1, fiveQi = 1)))
    }

    @Test
    fun aPairWrapsOnlyAtItsSlash() {
        assertEquals("128\u00A0Kbps / 64\u00A0Kbps", bitRates("128 Kbps", "64 Kbps"))
        assertEquals("– / 64\u00A0Kbps", bitRates(null, "64 Kbps"))
        assertEquals("128\u00A0Kbps / –", bitRates("128 Kbps", null))
        assertNull(bitRates(null, null))
    }

    @Test
    fun aLoneDefaultFlowRepeatingTheSessionIsNotShown() {
        val plain = NrQosFlow(qfi = 1, fiveQi = 9, default = true)
        assertFalse(qosFlowsAddToSession(emptyList(), 9))
        assertFalse(qosFlowsAddToSession(listOf(plain), 9))
        assertTrue(qosFlowsAddToSession(listOf(plain), 8))
        assertTrue(qosFlowsAddToSession(listOf(plain.copy(mfbrDown = "100 Mbps")), 9))
        assertTrue(qosFlowsAddToSession(listOf(plain.copy(gfbrUp = "64 Kbps")), 9))
        assertTrue(qosFlowsAddToSession(listOf(plain.copy(default = false)), 9))
        assertTrue(qosFlowsAddToSession(listOf(plain, NrQosFlow(qfi = 2, fiveQi = 1)), 9))
    }
}
