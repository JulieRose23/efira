package com.efira.app.modem.unisoc

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * UNISOC only on positive evidence: the SoC maker Android names from 12 on, or the exact board platform before. Each
 * pair is what a real build reports: `ro.soc.manufacturer` (null before Android 12) and `ro.board.platform`.
 */
class UnisocDetectTest {
    @Test
    fun unisocPhonesByPlatformOrMaker() {
        assertTrue(UnisocSource.likely(null, "ums9230")) // T606, Android 11
        assertTrue(UnisocSource.likely("Spreadtrum", "ums9230")) // T606 / T616, Android 12 and 13
        assertTrue(UnisocSource.likely(null, "sp9863a")) // SC9863A, Android 9 and 11
        assertTrue(UnisocSource.likely(null, "ums512")) // T610 / T618, Android 11
        assertTrue(UnisocSource.likely(null, "ums312")) // T310, Android 11
        assertTrue(UnisocSource.likely(null, "ums9620")) // 5G, Android 11
        assertTrue(UnisocSource.likely(null, "sp9832e")) // SC9832E, Android 9
        assertTrue(UnisocSource.likely(null, "sp7731e")) // SC7731E, Android 9
        assertTrue(UnisocSource.likely(null, "ud710")) // 5G
        // The company's current name, should a build write it.
        assertTrue(UnisocSource.likely("Unisoc", null))
    }

    @Test
    fun otherPhonesAreNotUnisoc() {
        // Snapdragon 665 phones whose board is "sofia…" (Android 10, 11): once taken for another modem.
        assertFalse(UnisocSource.likely(null, "trinket"))
        // Snapdragon 855, Android 11.
        assertFalse(UnisocSource.likely(null, "msmnile"))
        // Snapdragon 730G (10), Snapdragon 845 (11), Tensor (12).
        assertFalse(UnisocSource.likely(null, "sm6150"))
        assertFalse(UnisocSource.likely(null, "sdm845"))
        assertFalse(UnisocSource.likely("Google", "gs101"))
        // Exynos 9820 on 11 and 12.
        assertFalse(UnisocSource.likely(null, "universal9820"))
        assertFalse(UnisocSource.likely("Samsung", "universal9820"))
        // Snapdragon 865 on 12; MT6739 on 10; a Dimensity naming its maker.
        assertFalse(UnisocSource.likely("QTI", "kona"))
        assertFalse(UnisocSource.likely(null, "mt6739"))
        assertFalse(UnisocSource.likely("Mediatek", null))
        assertFalse(UnisocSource.likely(null, null))
        // No substrings: platform names are matched whole.
        assertFalse(UnisocSource.likely(null, "ums9230_x"))
        assertFalse(UnisocSource.likely("Spreadtrum Communications", null))
    }

    @Test
    fun aRuledOutPhoneIsNotUnisocAnyMore() {
        assertTrue(UnisocSource.likely(ruledOut = false, maker = null, platform = "ums9230"))
        assertFalse(UnisocSource.likely(ruledOut = true, maker = null, platform = "ums9230"))
        assertFalse(UnisocSource.likely(ruledOut = true, maker = "Spreadtrum", platform = null))
    }
}
