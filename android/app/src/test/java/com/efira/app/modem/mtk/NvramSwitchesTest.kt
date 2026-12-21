package com.efira.app.modem.mtk

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Switches as a Dimensity 8500's database places their fields (offsets and bits from it, values made up). */
class NvramSwitchesTest {
    private fun field(name: String, width: Int, position: Int = 0, labels: Map<Int, String> = emptyMap()) = NvramBits.Field(name, width, position, "", labels)

    private val config = NvramLid(
        "NVRAM_EF_SBP_MODEM_CONFIG_LID", 0x3C0, 2, null, 1, false,
        listOf(
            NvramBits(140, listOf(field("SBP_R16_WUS", 1, 1))),
            NvramBits(169, listOf(field("SBP_SOMETHING_ELSE", 1, 0), field("SBP_DISABLE_UL_256QAM", 1, 1))),
        ),
    )
    private val data = NvramLid(
        "NVRAM_EF_SBP_MODEM_DATA_CONFIG_LID", 0x3C1, 2, null, 1, false,
        listOf(
            NvramBits(75, listOf(field("SBP_NR_CA_MAX_CC_NUM", 8))),
            NvramBits(190, listOf(field("SBP_CONFIG_INTER_INTRA_UL_CA_DISABLE", 8, labels = mapOf(1 to "1:1: Disable intra Band UL CA", 255 to "255:255: Disable this SBP by default")))),
            NvramBits(329, listOf(field("SBP_SRS_AS_CAP_N78_SA", 8, labels = mapOf(0 to "0:Setting unchanged", 1 to "1:1T2R", 5 to "5:Not supported")))),
        ),
    )

    @Test
    fun foundInTheCatalogueOrder() {
        val found = NvramSwitches.found(MtkDatabase(listOf(data, config), null))
        assertEquals(
            listOf("SBP_DISABLE_UL_256QAM", "SBP_CONFIG_INTER_INTRA_UL_CA_DISABLE", "SBP_NR_CA_MAX_CC_NUM", "SBP_R16_WUS", "SBP_SRS_AS_CAP_N78_SA"),
            found.map { it.switch.field },
        )
        val ul256 = found.first()
        assertEquals(config, ul256.lid)
        assertEquals(169, ul256.offset)
        assertEquals(1, ul256.bits.position)
    }

    @Test
    fun guardedRecordsHoldNoSwitch() {
        val marked = NvramLid(config.name, config.number, config.records, null, 1, true, config.bits)
        assertTrue(NvramSwitches.found(MtkDatabase(listOf(marked), null)).isEmpty())
    }

    @Test
    fun noSwitchIsAFieldTheGuardKeeps() {
        for (switch in NvramSwitches.all) assertFalse(switch.field, NvramGuard.field(switch.field))
        assertEquals(NvramSwitches.all.size, NvramSwitches.all.map { it.field }.toSet().size)
    }

    @Test
    fun aSwitchChangesOnlyItsOwnBits() {
        val ul256 = NvramSwitches.found(MtkDatabase(listOf(config), null)).single { it.switch.field == "SBP_DISABLE_UL_256QAM" }
        val record = ByteArray(332).also { it[169] = 0x01 }
        assertEquals(0L, ul256.value(record))
        val written = ul256.set(record, 1)
        assertEquals(1L, ul256.value(written))
        assertEquals(0x03, written[169].toInt())
        assertArrayEquals(record.copyOfRange(0, 169), written.copyOfRange(0, 169))
        // A record too short for the field has no value for it.
        assertEquals(null, ul256.value(ByteArray(100)))
    }

    @Test
    fun keptRecordsMarkTheSwitchesTheAppChanged() {
        val found = NvramSwitches.found(MtkDatabase(listOf(config), null))
        val ul256 = found.single { it.switch.field == "SBP_DISABLE_UL_256QAM" }
        val wus = found.single { it.switch.field == "SBP_R16_WUS" }
        val mask = ByteArray(332).also { it[169] = 0x02 }
        val kept = NvramKept(config.name, config.number, 1, 0L, ByteArray(332), mask)
        assertTrue(ul256.touched(kept))
        assertFalse(wus.touched(kept))
    }

    @Test
    fun choicesKeepAValueTheListLeavesOut() {
        val found = NvramSwitches.found(MtkDatabase(listOf(config, data), null)).associateBy { it.switch.field }
        assertEquals(listOf(0L, 1L), found.getValue("SBP_DISABLE_UL_256QAM").choices(0))
        assertEquals((1L..8L).toList() + 12L, found.getValue("SBP_NR_CA_MAX_CC_NUM").choices(12))
        assertEquals(listOf(255L, 1L, 2L, 3L), found.getValue("SBP_CONFIG_INTER_INTRA_UL_CA_DISABLE").choices(255))
        // Without a list of its own: the database's named values.
        assertEquals(listOf(0L, 1L, 5L), found.getValue("SBP_SRS_AS_CAP_N78_SA").choices(1))
    }

    @Test
    fun labelsLoseTheNumbersTheyRepeat() {
        assertEquals("Disable all UL CA", NvramSwitches.cleanLabel("3:3: Disable all UL CA"))
        assertEquals("1T2R", NvramSwitches.cleanLabel("1:1T2R"))
        assertEquals("Setting unchanged", NvramSwitches.cleanLabel("0:Setting unchanged"))
    }
}
