package com.efira.app.modem.sec

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/** The band choice in NV: LTE as a bit map behind a switch, NR as u16 lists (SA counted, NSA ended by a 0). */
class NvBandsTest {
    private fun b(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }
    private fun u16(value: Int) = ShannonNv.bytesOf(value.toLong(), 2)

    /** Four elements of eight bytes: bands 1 to 256. */
    private fun map(vararg bands: Int): List<ByteArray> {
        val bytes = ByteArray(32)
        for (band in bands) bytes[(band - 1) / 8] = (bytes[(band - 1) / 8].toInt() or (1 shl ((band - 1) % 8))).toByte()
        return (0 until 4).map { bytes.copyOfRange(it * 8, it * 8 + 8) }
    }

    @Test
    fun lteIsReadFromItsMapWhileTheSwitchIsOn() {
        assertNull(NvBands.lteBands(listOf(b(0)), map(1, 3, 7)))
        assertEquals(setOf(1, 3, 7, 20, 66), NvBands.lteBands(listOf(b(1)), map(1, 3, 7, 20, 66)))
        // Band 255 alone stands for LTE off.
        assertEquals(emptySet<Int>(), NvBands.lteBands(listOf(b(1)), map(NvBands.LTE_NONE)))
    }

    @Test
    fun lteWritesPutTheMapFirstAndTheSwitchLast() {
        val writes = NvBands.lteWrites("sw", "map", listOf(b(0)), map(), setOf(3, 20))
        assertEquals(listOf("map", "map", "map", "map", "sw"), writes.map { it.name })
        assertEquals(setOf(3, 20), NvBands.lteBands(listOf(writes.last().value), writes.dropLast(1).map { it.value }))
        assertArrayEquals(b(1), writes.last().value)
        // Off: band 255 alone.
        val off = NvBands.lteWrites("sw", "map", listOf(b(1)), map(1), emptySet())
        assertEquals(emptySet<Int>(), NvBands.lteBands(listOf(off.last().value), off.dropLast(1).map { it.value }))
        // The modem's own choice: the switch off, the map kept.
        val own = NvBands.lteWrites("sw", "map", listOf(b(1)), map(1), null)
        assertEquals(1, own.size)
        assertArrayEquals(b(0), own.single().value)
    }

    @Test
    fun nrSaIsTheCountedHeadOfItsList() {
        val list = listOf(u16(78), u16(28), u16(3), u16(0))
        assertEquals(setOf(78, 28), NvBands.saBands(listOf(u16(2)), list))
        assertNull(NvBands.saBands(listOf(u16(0)), list))
        val writes = NvBands.saWrites("n", "list", listOf(u16(2)), list, setOf(1, 78))
        // Sorted bands, the stale third element cleared, the count last.
        assertEquals(listOf("list", "list", "list", "n"), writes.map { it.name })
        assertEquals(listOf(1, 78, 0, 2), writes.map { ShannonNv.numberOf(it.value).toInt() })
        assertThrowsIo { NvBands.saWrites("n", "list", listOf(u16(0)), list, emptySet()) }
    }

    @Test
    fun nrNsaRunsToItsFirstZeroWhileTheSwitchIsOn() {
        val list = listOf(u16(78), u16(3), u16(0), u16(0), u16(0))
        assertNull(NvBands.nsaBands(listOf(b(0)), list))
        assertEquals(setOf(78, 3), NvBands.nsaBands(listOf(b(1)), list))
        val writes = NvBands.nsaWrites("sw", "list", listOf(b(0)), list, setOf(78))
        assertEquals(listOf(78, 0, 0), writes.dropLast(1).map { ShannonNv.numberOf(it.value).toInt() })
        assertEquals("sw", writes.last().name)
        assertArrayEquals(b(1), writes.last().value)
        val own = NvBands.nsaWrites("sw", "list", listOf(b(1)), list, null)
        assertArrayEquals(b(0), own.single().value)
        assertThrowsIo { NvBands.nsaWrites("sw", "list", listOf(b(0)), list, emptySet()) }
    }

    /** The manual mode's codes as read off an Exynos 5400 after each set of technologies was chosen in its menu. */
    @Test
    fun theManualModeNamesTheTechnologiesWithNr() {
        val lte = com.efira.app.modem.BandFamily.LTE
        val wcdma = com.efira.app.modem.BandFamily.WCDMA
        val gsm = com.efira.app.modem.BandFamily.GSM
        assertEquals(
            listOf(0x0CL, 0x0DL, 0x0EL, 0x0FL, 0x10L, 0x11L, 0x12L, 0x13L),
            listOf(emptySet(), setOf(lte), setOf(lte, wcdma, gsm), setOf(lte, gsm), setOf(lte, wcdma), setOf(gsm), setOf(wcdma), setOf(wcdma, gsm)).map(NvBands::manualCode),
        )
        assertEquals(0x0DL, NvBands.manualCode(setOf(lte, com.efira.app.modem.BandFamily.NR_NSA)))
        // Read back: what each leaves out. 02 is LTE alone, as an LTE cell lock leaves it.
        assertEquals(emptySet<Any>(), NvBands.barred(listOf(b(0x0E))))
        assertEquals(setOf(gsm, wcdma), NvBands.barred(listOf(b(0x0D))))
        assertEquals(setOf(lte, wcdma, gsm), NvBands.barred(listOf(b(0x0C))))
        assertEquals(setOf(lte), NvBands.barred(listOf(b(0x13))))
        assertEquals(setOf(com.efira.app.modem.BandFamily.NR_SA, com.efira.app.modem.BandFamily.NR_NSA, wcdma, gsm), NvBands.barred(listOf(b(0x02))))
        assertEquals(emptySet<Any>(), NvBands.barred(listOf(b(0x55))))
        assertEquals(emptySet<Any>(), NvBands.barred(emptyList()))
    }

    /** Two switch elements: the second SIM has the second, and the second half of the list. */
    @Test
    fun theSecondSimHasTheSecondHalfOfTheNsaList() {
        val switch = listOf(b(0), b(1))
        val list = listOf(u16(3), u16(0), u16(0), u16(0), u16(1), u16(28), u16(78), u16(0))
        assertEquals(0..3, NvBands.nsaPart(0, switch, list))
        assertEquals(4..7, NvBands.nsaPart(1, switch, list))
        assertNull(NvBands.nsaPart(1, listOf(b(1)), list))
        assertNull(NvBands.nsaPart(0, emptyList(), list))
        val writes = NvBands.nsaWrites("sw", "list", switch, list, setOf(78), slot = 1)
        assertEquals(listOf(4 to 78, 5 to 0, 6 to 0, 7 to 0), writes.dropLast(1).map { it.index to ShannonNv.numberOf(it.value).toInt() })
        assertEquals("sw" to 1, writes.last().let { it.name to it.index })
        assertEquals(1, NvBands.nsaWrites("sw", "list", switch, list, null, slot = 1).single().index)
        // Four elements each: three bands and the 0.
        assertThrowsIo { NvBands.nsaWrites("sw", "list", switch, list, setOf(1, 3, 28, 78), slot = 1) }
        assertThrowsIo { NvBands.nsaWrites("sw", "list", listOf(b(1)), list, setOf(78), slot = 1) }
    }

    @Test
    fun gsmIsFourBitsCopiedToTheOperatorsItem() {
        assertEquals(setOf(850, 900, 1800, 1900), NvBands.gsmBands(listOf(b(0x0F))))
        assertEquals(setOf(900, 1800), NvBands.gsmBands(listOf(b(0x06))))
        val writes = NvBands.gsmWrites("g", listOf(b(0x0F)), "op" to listOf(b(0x0F)), setOf(900, 1800))
        assertEquals(listOf("g", "op"), writes.map { it.name })
        assertTrue(writes.all { it.value.contentEquals(b(0x06)) })
        // Off: no bit; without the operator's item only the one write.
        assertArrayEquals(b(0), NvBands.gsmWrites("g", listOf(b(0x0F)), null, emptySet()).single().value)
    }

    @Test
    fun wcdmaIsTheCountedListLessDisabledBands() {
        val list = listOf(b(1), b(8), b(5), b(0))
        val none = listOf(b(0, 0, 0, 0))
        assertEquals(setOf(1, 8), NvBands.wcdmaBands(none, listOf(b(2)), list))
        // 0 and 0xFF: all of them.
        assertNull(NvBands.wcdmaBands(none, listOf(b(0)), list))
        assertNull(NvBands.wcdmaBands(none, listOf(b(0xFF)), list))
        // Band 8 disabled; every bit set is WCDMA off.
        assertEquals(setOf(1, 5), NvBands.wcdmaBands(listOf(b(0x80, 0, 0, 0)), listOf(b(3)), list))
        assertEquals(emptySet<Int>(), NvBands.wcdmaBands(listOf(b(0xFF, 0xFF, 0xFF, 0xFF)), listOf(b(3)), list))

        val writes = NvBands.wcdmaWrites("off", "n", "list", listOf(b(0xFF, 0xFF, 0xFF, 0xFF)), listOf(b(3)), list, setOf(8, 1))
        assertEquals(listOf("list", "list", "n", "off"), writes.map { it.name })
        assertEquals(listOf(1, 8, 2), writes.dropLast(1).map { ShannonNv.numberOf(it.value).toInt() })
        assertArrayEquals(b(0, 0, 0, 0), writes.last().value)
        val off = NvBands.wcdmaWrites("off", "n", "list", none, listOf(b(3)), list, emptySet())
        assertArrayEquals(b(0xFF, 0xFF, 0xFF, 0xFF), off.single().value)
        assertThrowsIo { NvBands.wcdmaWrites("off", "n", "list", none, listOf(b(3)), list, setOf(25)) }
    }

    /** NR bands off a band page that lists NR, then LTE ("[SIM1] NR/LTE" on an Exynos 5300). */
    @Test
    fun nrLinesOfABandPageAreToldFromLteOnes() {
        assertEquals(78, NvBands.nrBand("NR_SA_78"))
        assertEquals(257, NvBands.nrBand("NR_SA_257"))
        assertEquals(78, NvBands.nrBand("NR_78"))
        assertEquals(28, NvBands.nrBand("N28"))
        assertEquals(1, NvBands.nrBand("NR 1"))
        assertNull(NvBands.nrBand("LTE_18"))
        assertNull(NvBands.nrBand("LTE_ALL"))
        assertNull(NvBands.nrBand("NR SA"))
        assertNull(NvBands.nrBand("RESET"))
        assertEquals(18, NvBands.lteBand("LTE_18"))
        assertEquals(3, NvBands.lteBand("LTE_B3"))
        assertNull(NvBands.lteBand("LTE_ALL"))
        assertNull(NvBands.lteBand("NR_SA_78"))
    }

    /** SIM 2's item names on Exynos 5123, 5300 and 5400; those of NR NSA are the same for both. */
    @Test
    fun theSecondSimHasNamesOfItsOwn() {
        val first = NvBands.names(0)!!
        assertEquals("!SAEL3.Manual.Band.Select Enb/ Dis", first.lteSwitch)
        val nsa = listOf("!LTE.NR Manual Band Enable/Disable", "!LTE.NR Manual Band List")
        assertEquals(nsa, first.optional.take(2))
        val second = NvBands.names(1)!!
        assertEquals(
            listOf(
                "!DS_SAEL3.Manual.Band.Select Enb/ Dis", "!DS_SAEL3.Manual.Enabled.RFBands.BitMap",
                "!NRRRC.NUM_MANUAL_NR_BAND_LIST_DS", "!NRRRC.MANUAL_NR_BAND_LIST_DS",
            ),
            second.all,
        )
        assertEquals(
            nsa + listOf(
                "DS_GL3.Edge_Band_Config", "DS_GL3.Operator Specific Band",
                "ds_UL3.Etc.disabled_band", "ds_UL3.Etc.max_band", "ds_UL3.Etc.Storing Last Camped Bands",
                "DS_NASU.SIPC.NetworkMode.ManualEnable", "DS_NASU.SIPC.NetworkMode.ManualMode",
            ),
            second.optional,
        )
        assertNull(NvBands.names(2))
    }

    private fun assertThrowsIo(block: () -> Unit) {
        val thrown = runCatching(block).exceptionOrNull()
        assertTrue("expected an IOException, got $thrown", thrown is IOException)
    }
}
