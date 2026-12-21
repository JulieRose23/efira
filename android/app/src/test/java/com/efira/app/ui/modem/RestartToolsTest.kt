package com.efira.app.ui.modem

import com.efira.app.modem.SourceKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Radio off / on, EFS sync and the platform reload are offered only to their own modem family. */
class RestartToolsTest {
    @Test
    fun onlyQualcommAndShannonGetTheirTools() {
        assertEquals(SourceKind.QUALCOMM, restartTools(rooted = true, family = SourceKind.QUALCOMM, viaAndroid = false))
        assertEquals(SourceKind.SHANNON, restartTools(rooted = true, family = SourceKind.SHANNON, viaAndroid = false))
        assertNull(restartTools(rooted = true, family = SourceKind.UNISOC, viaAndroid = false))
        assertNull(restartTools(rooted = true, family = SourceKind.MEDIATEK, viaAndroid = false))
    }

    @Test
    fun noToolsWithoutRootOrThroughAndroid() {
        assertNull(restartTools(rooted = false, family = SourceKind.QUALCOMM, viaAndroid = false))
        assertNull(restartTools(rooted = true, family = SourceKind.QUALCOMM, viaAndroid = true))
        assertNull(restartTools(rooted = true, family = SourceKind.SHANNON, viaAndroid = true))
    }
}
