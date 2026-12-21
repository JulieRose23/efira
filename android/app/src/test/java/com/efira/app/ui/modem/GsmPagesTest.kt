package com.efira.app.ui.modem

import com.efira.app.modem.GprsLink
import com.efira.app.modem.qc.DiagGprs
import org.junit.Assert.assertEquals
import org.junit.Test

class GsmPagesTest {
    private fun gprs(gmskMean: Int? = null, gmskCv: Int? = null, psk8Mean: Int? = null, psk8Cv: Int? = null) = DiagGprs(
        dlTimeslots = 4, ulTimeslots = 1, rxDbm = -70, txDbm = null, timingAdvance = null,
        dlKbps = null, ulKbps = null, dlBlocks = null, ulBlocks = null, rlcRetx = null, llcRetx = null, llcBler = null,
        ulCodingScheme = null, dlTbf = null, ulTbf = null,
        gmskMeanBep = gmskMean, psk8MeanBep = psk8Mean, gmskCvBep = gmskCv, psk8CvBep = psk8Cv,
    )

    @Test
    fun bepPrefersSignallingAndFallsBackToModemReport() {
        val modem = gprs(gmskMean = 20, gmskCv = 3, psk8Mean = 24, psk8Cv = 0)
        // Signalling wins when both signalling and modem link quality are present.
        val linkBoth = GprsLink(gmskMeanBep = 29, gmskCvBep = 6, pskMeanBep = 31, pskCvBep = 7)
        assertEquals(31 to 7, psk8Bep(linkBoth, modem))
        assertEquals(29 to 6, gmskBep(linkBoth, modem))

        // Modem fallback supplies both Mean and CV when signalling is absent.
        assertEquals(24 to 0, psk8Bep(null, modem))
        assertEquals(20 to 3, gmskBep(null, modem))

        // Per-column fallback: signalling Mean kept, modem CV fills missing CV (and vice versa).
        val linkMeanOnly = GprsLink(gmskMeanBep = 18, pskMeanBep = 26)
        assertEquals(26 to 0, psk8Bep(linkMeanOnly, modem))
        assertEquals(18 to 3, gmskBep(linkMeanOnly, modem))

        // Both absent -> nulls.
        assertEquals(null to null, psk8Bep(null, null))
        assertEquals(null to null, gmskBep(null, null))
    }
}
