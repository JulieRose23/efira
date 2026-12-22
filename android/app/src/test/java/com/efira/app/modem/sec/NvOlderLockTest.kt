package com.efira.app.modem.sec

import com.efira.app.modem.BandFamily
import com.efira.app.modem.CellLock
import com.efira.app.modem.Rat
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/** GSM and 3G locks in NV, values as an Exynos 5400 holds them. */
class NvOlderLockTest {
    private fun b(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }
    private val none = b(0xFF, 0xFF)
    private val names = NvOlderLock.Names.of(0)!!

    @Test
    fun theLocksHeld() {
        assertNull(NvOlderLock.gsm(b(0), none))
        // A channel left behind with the switch off holds nothing.
        assertNull(NvOlderLock.gsm(b(0), b(6, 0)))
        assertEquals(CellLock(20, -1), NvOlderLock.gsm(b(1), b(0x14, 0)))
        // ARFCN 0 is a channel of its own.
        assertEquals(CellLock(0, -1), NvOlderLock.gsm(b(1), b(0, 0)))
        assertNull(NvOlderLock.gsm(b(1), none))
        assertNull(NvOlderLock.wcdma(b(0, 0), none))
        assertEquals(CellLock(10588, -1), NvOlderLock.wcdma(b(0x5C, 0x29), none))
        assertEquals(CellLock(10588, 100), NvOlderLock.wcdma(b(0x5C, 0x29), b(0x64, 0)))
        assertFalse(NvOlderLock.Held(null, null).any)
        assertTrue(NvOlderLock.Held(null, CellLock(10588, 100)).any)
    }

    @Test
    fun theSwitchOfALockIsWrittenLast() {
        val gsm = NvOlderLock.lockWrites(names, Rat.GSM, 48, null)
        assertEquals(listOf("GL3.CellLockingFreq", "GL3.CellLocking"), gsm.map { it.name })
        assertArrayEquals(b(48, 0), gsm[0].value)
        assertArrayEquals(b(1), gsm[1].value)
        val wcdma = NvOlderLock.lockWrites(NvOlderLock.Names.of(1)!!, Rat.WCDMA, 10588, 100)
        assertEquals(listOf("ds_UL3.Etc.FixedCpich", "ds_UL3.Etc.FixedUarfcn"), wcdma.map { it.name })
        assertArrayEquals(b(0x64, 0), wcdma[0].value)
        assertArrayEquals(b(0x5C, 0x29), wcdma[1].value)
        assertArrayEquals(none, NvOlderLock.lockWrites(names, Rat.WCDMA, 10588, null)[0].value)
        assertThrows(IOException::class.java) { NvOlderLock.lockWrites(names, Rat.GSM, 1024, null) }
        assertThrows(IOException::class.java) { NvOlderLock.lockWrites(names, Rat.WCDMA, 5, null) }
        assertThrows(IOException::class.java) { NvOlderLock.lockWrites(names, Rat.WCDMA, 10588, 512) }
    }

    @Test
    fun aReleaseLeavesTheFactoryValues() {
        val gsm = NvOlderLock.releaseWrites(NvOlderLock.Names.of(1)!!, Rat.GSM)
        assertEquals(listOf("DS_GL3.CellLocking", "DS_GL3.CellLockingFreq"), gsm.map { it.name })
        assertArrayEquals(b(0), gsm[0].value)
        assertArrayEquals(none, gsm[1].value)
        val wcdma = NvOlderLock.releaseWrites(names, Rat.WCDMA)
        assertArrayEquals(b(0, 0), wcdma[0].value)
        assertArrayEquals(none, wcdma[1].value)
    }

    @Test
    fun aLockHoldsTheBandsToItsTechnology() {
        val own = mapOf(BandFamily.GSM to setOf(850, 900, 1800, 1900), BandFamily.WCDMA to setOf(1, 8), BandFamily.LTE to setOf(3), BandFamily.NR_SA to setOf(78))
        assertEquals(
            mapOf(BandFamily.NR_SA to emptySet(), BandFamily.LTE to emptySet(), BandFamily.WCDMA to emptySet(), BandFamily.GSM to setOf(850, 900, 1800, 1900)),
            NvOlderLock.onlyBands(Rat.GSM, own),
        )
        assertEquals(setOf(1, 8), NvOlderLock.onlyBands(Rat.WCDMA, own)[BandFamily.WCDMA])
    }

    /** The RIL's record after a GSM and a 3G lock, set in the menu: neither is an LTE lock, nor calls for a restart. */
    @Test
    fun theRilRecordOfAnOlderLockIsNoLteLock() {
        val off = intArrayOf(0, 255, -1, -1, -1, -1, -1)
        for (record in listOf(intArrayOf(1, 1, 65535, 65535, 20, 65535, 0), intArrayOf(1, 2, 65535, 65535, 6, 100, 10588))) {
            assertNull(ShannonForcing.lteLock(record))
            assertEquals(ShannonForcing.lteRecordText(off), ShannonForcing.lteRecordText(record))
        }
        assertEquals("1/3/477/100", ShannonForcing.lteRecordText(intArrayOf(1, 3, 477, 100, 65535, 65535, 0)))
    }
}
