package com.efira.app.modem.sec

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ShannonLimitsTest {
    private fun b(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }
    private fun nv(name: String, vararg elements: ByteArray) = name to NvValue(name, elements.toList())

    @Test
    fun emptyWhenNothingRestricted() {
        val info = ShannonModemInfo(
            baseband = "g5400c",
            ril = null,
            confpack = null,
            sims = listOf(ShannonSimConfig(0, modemId = 25, simId = 25)),
            temperatures = emptyList(),
            configs = listOf(ShannonCarrierConfig(25, "de_vf", "Vodafone", listOf("26202"))),
        )
        val values = mapOf(
            nv("NR.CONFIG.MODE", b(0x11)),
            nv("DS.NR.CONFIG.MODE", b(0x11)),
            nv("NR.ENDC.MODE", b(0x01)),
            nv("PSS.GMC_NrRoamingDisableType", b(0x08)),
            nv("PSS.CARRIER_RESTRICTED_STATUS", b(0x00)),
            nv("!NRRRC.SIM_BASED_BAND_LIST_SUPPORT", b(0x00)),
            nv("!NRRRC.SUBBAND_RESTRICTION_1", b(0x00, 0x00), b(0x00, 0x00)),
            nv("OMC.BASED.DSS.PLMN.ENABLE", b(0x00)),
            nv("OEM_GFEATURE_DYNAMIC_NSA_NR_CELL_BLOCKING", b(0x00)),
            nv("OEM_GFEATURE_MMW_DISABLE_PER_CARRIER_SKU", b(0x00)),
            nv("!NRCAPA_TEST_RESTRICT_FR1_TO_MAXCC", b(0x00)),
            nv("UECAPA_REL14_OVERHEATING_IND_R14_SUPPORT", b(0x00), b(0x00)),
        )
        val limits = ShannonLimits.analyze(info, values, emptyList(), "PLATFORM", emptyList())
        assertTrue(limits.isEmpty())
    }

    @Test
    fun reportsPixel9StyleRestrictionsAndRanges() {
        val info = ShannonModemInfo(
            baseband = "g5400c",
            ril = null,
            confpack = null,
            sims = listOf(
                ShannonSimConfig(0, modemId = 0, simId = 25),
                ShannonSimConfig(1, modemId = 10014, simId = 25),
            ),
            temperatures = emptyList(),
            configs = listOf(
                ShannonCarrierConfig(0, "wildcard", "Wildcard", emptyList()),
                ShannonCarrierConfig(25, "de_vf", "Vodafone", listOf("26202")),
                ShannonCarrierConfig(10014, "us_tmo_fi", "Google Fi-TMO", emptyList()),
            ),
        )
        val values = mapOf(
            nv("NR.CONFIG.MODE", b(0x01)),
            nv("DS.NR.CONFIG.MODE", b(0x11)),
            nv("NR.ENDC.MODE", b(0x00)),
            nv("PSS.GMC_NrRoamingDisableType", b(0x0A)),
            nv("!NRRRC.SIM_BASED_BAND_LIST_SUPPORT", b(0x01)),
            nv("!NRRRC.SIM_OPERATOR_BAND_LIST", b(0x4E, 0x00), b(0x00, 0x00)),
            nv("!NRRRC.SUBBAND_RESTRICTION_1", b(0x07, 0x00), b(0x01, 0x00)),
            nv("!NRRRC.SUBBAND_RESTRICTION_1_BAND_1", b(0x4D, 0x00, 0x00, 0x00)),
            nv("!NRRRC.SUBBAND_RESTRICTION_1_BAND_2", b(0x4E, 0x00, 0x00, 0x00)),
            nv(
                "!NRRRC.SUBBAND_RESTRICTION_1_MCC_LIST",
                b(0x36, 0x01), b(0x37, 0x01), b(0x38, 0x01),
                b(0x39, 0x01), b(0x3A, 0x01), b(0x3B, 0x01), b(0x3C, 0x01),
                b(0x00, 0x00),
            ),
            nv("OMC.BASED.DSS.PLMN.ENABLE", b(0x01)),
            nv("DS.OMC.BASED.DSS.PLMN.ENABLE", b(0x01)),
            nv("OEM_GFEATURE_DYNAMIC_NSA_NR_CELL_BLOCKING", b(0x01)),
            nv("OEM_GFEATURE_MMW_DISABLE_PER_CARRIER_SKU", b(0x01)),
            nv("OEM_GFEATURE_MMW_DISABLE_PER_CARRIER_SKU_DS", b(0x01)),
            nv("!NRCAPA_TEST_RESTRICT_FR1_TO_MAXCC", b(0x04)),
            nv("UECAPA_REL14_OVERHEATING_IND_R14_SUPPORT", b(0x00), b(0x01)),
        )
        val limits = ShannonLimits.analyze(
            info = info,
            nv = values,
            mappingOwners = listOf("pxl9_uecap_platform"),
            activeCarrier = "PLATFORM",
            activeFiles = listOf("PLATFORM_11376227466629817631.binarypb"),
        )
        val byName = limits.associateBy { it.name }
        assertTrue(byName["Wildcard carrier config (SIM 1)"]!!.summary.contains("de_vf"))
        assertTrue(byName["Carrier config mismatch (SIM 2)"]!!.summary.contains("us_tmo_fi"))
        assertEquals("SIM 1: NSA only (0x01)", byName["NR mode restricted"]!!.summary)
        assertEquals("Off on SIM 1", byName["EN-DC disabled"]!!.summary)
        assertEquals("SIM 1: 0x0A", byName["NR roaming restriction"]!!.summary)
        assertEquals("SIM 1: n78", byName["SIM NR band filter"]!!.summary)
        assertEquals("n77, n78 · MCC 310–316", byName["Sub-band restriction #1"]!!.summary)
        assertEquals("DSS (SIM 1, SIM 2)", byName["OMC PLMN filter"]!!.summary)
        assertEquals("Active on SIM 1", byName["Dynamic NSA cell blocking"]!!.summary)
        assertEquals("Disabled on SIM 1, SIM 2 (0x01)", byName["mmWave disabled per SKU"]!!.summary)
        assertEquals("Limited to 4 CC", byName["FR1 max CC cap"]!!.summary)
        assertEquals("Active on SIM 2", byName["Overheating assistance"]!!.summary)
        assertTrue(byName["PLMN mapping override"]!!.summary.contains("pxl9_uecap_platform"))
    }
}
