package com.efira.app.modem.mtk

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Changing bit fields of a record, putting back only what the app changed, and what is never written. */
class MtkNvramWriteTest {
    private fun bitField(name: String, offset: Int, position: Int, width: Int, value: Long) =
        NvramField(name, 0, offset, (position + width + 7) / 8, "bits", "$value", bits = NvramBits.Field(name, width, position, "", emptyMap()), number = value)

    @Test
    fun aFieldChangesOnlyItsBits() {
        val bytes = byteArrayOf(0b1010_0101.toByte(), 0x7F)
        val wide = bitField("SBP_WIDE", 0, 2, 3, 0b001)
        assertArrayEquals(byteArrayOf(0b1011_1001.toByte(), 0x7F), wide.set(bytes, 0b110))
        val top = bitField("SBP_TOP", 1, 7, 1, 0)
        assertArrayEquals(byteArrayOf(0b1010_0101.toByte(), 0xFF.toByte()), top.set(bytes, 1))
        // A value wider than the field loses what does not fit.
        assertArrayEquals(byteArrayOf(0b1010_0101.toByte(), 0x7F), top.set(bytes, 2))
    }

    @Test
    fun wordsSpanBytesLittleEndian() {
        val bytes = byteArrayOf(0x78, 0x56, 0x34, 0x12, 0x00, 0x01)
        val word = NvramBits.Field("bearer_bitmask", 32, 0, "", emptyMap())
        assertEquals(0x12345678L, NvramBits.read(bytes, 0, word))
        assertArrayEquals(byteArrayOf(0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0x00, 0x01), NvramBits.write(bytes, 0, word, 0xFFFFFFFFL))
        // Bit 8 of the word at 4 is bit 0 of byte 5.
        val high = NvramBits.Field("apn_type8", 1, 8, "", emptyMap())
        assertEquals(1L, NvramBits.read(bytes, 4, high))
        assertArrayEquals(byteArrayOf(0x78, 0x56, 0x34, 0x12, 0x00, 0x00), NvramBits.write(bytes, 4, high, 0))
        val field = bitField("apn_type8", 4, 8, 1, 1)
        assertTrue(field.touches(byteArrayOf(0, 0, 0, 0, 0, 0x01)))
        assertFalse(field.touches(byteArrayOf(0, 0, 0, 0, 0x01, 0)))
    }

    @Test
    fun puttingBackRestoresOnlyTheChangedBits() {
        val before = byteArrayOf(0x00, 0x10, 0x55)
        // The app set bit 1 of byte 0 and cleared bit 4 of byte 1.
        val mask = byteArrayOf(0x02, 0x10, 0x00)
        val kept = NvramKept("NVRAM_EF_SBP_MODEM_CONFIG_LID", 0x3C0, 1, 0L, before, mask)
        // Since then the modem itself changed byte 2 and bit 7 of byte 0.
        val now = byteArrayOf(0x82.toByte(), 0x00, 0x66)
        assertFalse(kept.isBack(now))
        val restored = kept.restored(now)
        assertArrayEquals(byteArrayOf(0x80.toByte(), 0x10, 0x66), restored)
        assertTrue(kept.isBack(restored))
        assertEquals(2, kept.changedBits)
        assertEquals("SBP_MODEM_CONFIG", kept.short)
    }

    @Test
    fun guardKeepsPowerLimitsLocksAndIdentity() {
        for (name in listOf(
            "SBP_HPUE", "SBP_CA_HPUE", "SBP_NR_FULL_TX_PWR", "SBP_NA_ENDC_PWR_24DBM", "SBP_NR_PLMN_BASED_BAND_41_AMPR", "SBP_TDD_MPE_PMPR_RPT",
            "SBP_NRRC_PPOWERCLASS_CUSTOMIZATION_WITH_CORRESPONDING_BAND_FOR_S_CRITERIA", "SBP_IMEI_LOCK_SUPPORT", "SBP_OP01_SIM_LOCK",
            "SBP_ENABLE_CARRIER_RESTRICTION", "SBP_BLOCK_ILLEGAL_ME", "SBP_BLOCK_ILLEGAL_UE",
        )) assertTrue(name, NvramGuard.field(name))
        for (name in listOf(
            "SBP_DISABLE_UL_256QAM", "SBP_FORCE_DISABLE_UL_256QAM", "SBP_NR_CAP_ENABLE_AS_REL_R17_RESTRICTION", "SBP_ENABLE_R17_SPECIFIC_IE_REPORT",
            "SBP_GAS_IMPROVE_LTE_RESELECTION", "SBP_IMPROVED_PDP_ACT_DEACT_RETRY_PERFORMANCE", "supportForEDPCCHPowerBoosting", "lock_mode",
        )) assertFalse(name, NvramGuard.field(name))
        fun lid(name: String, guarded: Boolean = false) = NvramLid(name, 1, 1, null, 0, guarded)
        for (name in listOf(
            "NVRAM_EF_THERMAL_RESERVED_FOR_MD_DVFS_LID", "NVRAM_EF_CAL_FLAG_LID", "NVRAM_EF_UL1_CALIBRATION2_NOISEFACTOR_LID", "NVRAM_EF_L5_FCC_LOCK_CONFIG_LID",
            "NVRAM_EF_CORE_SECURE_INFO_LID", "NVRAM_EF_CUSTOMER_SIGNED_CRITICAL_DATA_LID", "NVRAM_EF_TMC_POWER_THROTTLE_BY_BAND_CID_LID",
            "NVRAM_EF_ERRC_CUSTOM_FEATURE_HPUE_WHITELIST_LID",
        )) assertTrue(name, NvramGuard.lid(lid(name)))
        assertTrue(NvramGuard.lid(lid("NVRAM_EF_LTE_CAP_LID", guarded = true)))
        for (name in listOf("NVRAM_EF_SBP_MODEM_CONFIG_LID", "NVRAM_EF_SBP_MODEM_DATA_CONFIG_LID", "NVRAM_EF_CH_LOCK_INFO_LID", "NVRAM_EF_UE_NR_CAP_LID", "NVRAM_EF_LTE_CAP_LID")) {
            assertFalse(name, NvramGuard.lid(lid(name)))
        }
    }

    @Test
    fun onlyChangeableBitsMayChange() {
        val fields = listOf(
            bitField("SBP_DISABLE_UL_256QAM", 1, 1, 1, 0), bitField("SBP_HPUE", 1, 2, 1, 1), bitField("SBP_WIDE", 2, 4, 4, 3), bitField("pair", 2, 6, 4, 0),
        )
        val allowed = NvramGuard.changeableBits(fields, 4)
        assertArrayEquals(byteArrayOf(0, 0x02, 0xF0.toByte(), 0x03), allowed)
        // A field that is no bit field never changes.
        assertFalse(NvramGuard.changeable(NvramField("count", 0, 0, 2, "u16", "5")))
    }
}
