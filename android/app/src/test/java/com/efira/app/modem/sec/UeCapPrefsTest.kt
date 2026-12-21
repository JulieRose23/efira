package com.efira.app.modem.sec

import com.efira.app.modem.sec.UeCapPrefs.Pref
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

/**
 * Shannon Data preferences as changes to an EN-DC / NR CA file in the Pixel 9 layout (UeCapConfig): which preferences
 * a file has and what each removes, the rest byte for byte.
 */
class UeCapPrefsTest {
    private fun varint(out: ByteArrayOutputStream, value: Long) {
        var v = value
        while (v >= 0x80) {
            out.write(((v and 0x7F) or 0x80).toInt())
            v = v ushr 7
        }
        out.write(v.toInt())
    }

    private fun number(field: Int, value: Long) = ByteArrayOutputStream().also { varint(it, field.toLong() shl 3); varint(it, value) }.toByteArray()

    private fun message(field: Int, vararg parts: ByteArray): ByteArray {
        val body = parts.fold(ByteArray(0)) { acc, part -> acc + part }
        return ByteArrayOutputStream().also { varint(it, (field.toLong() shl 3) or 2); varint(it, body.size.toLong()); it.write(body) }.toByteArray()
    }

    /** A repeated number field, packed as the files have it. */
    private fun packed(field: Int, values: List<Int>) = message(field, ByteArrayOutputStream().also { out -> values.forEach { varint(out, it.toLong()) } }.toByteArray())

    /**
     * A combination's band: number (NR + 10000), classes (1 = A, 3 = C; 0 no uplink), a feature set id per carrier
     * down and up; for NR 1 (below 6 GHz) and the uplink's layers, for LTE the modem's own sets (two layers down, one
     * up).
     */
    private fun band(number: Int, dl: Int, ul: Int, dlIds: List<Int>, ulIds: List<Int>, layers: Int = 1): ByteArray {
        val nr = number > 10000
        val parts = mutableListOf(number(1, number.toLong()), number(2, dl.toLong()), number(3, ul.toLong()))
        parts += if (nr) listOf(number(4, 1), number(5, layers.toLong())) else listOf(number(4, 2), number(5, 2))
        parts += packed(6, dlIds)
        if (ul > 0) parts += packed(7, ulIds)
        return message(1, *parts.toTypedArray())
    }

    private fun combo(vararg bands: ByteArray) = message(2, *bands)

    private fun group(vararg combos: ByteArray) = message(3, message(1, number(1, 7), number(4, 3)), *combos)

    /** A per-carrier feature set: subcarrier spacing, MIMO, bandwidth, modulation. */
    private fun set(field: Int, mimo: Int, modulation: Int) = message(field, number(1, 2), number(2, mimo.toLong()), number(3, 100), number(4, modulation.toLong()))

    // Downlink: 1 four layers 256QAM, 2 two layers 64QAM. Uplink: 1 one layer 256QAM, 2 two layers 64QAM.
    private val tables = set(6, 2, 2) + set(6, 1, 1) + set(7, 1, 2) + set(7, 2, 1)

    private val file = number(1, 42) + number(2, 7) +
        // n78 alone, two layers up.
        group(combo(band(10078, 1, 1, listOf(1), listOf(2), layers = 2))) +
        // n1 + n78, up on both: NR CA and NR UL CA.
        group(combo(band(10001, 1, 1, listOf(2), listOf(1)), band(10078, 1, 1, listOf(1), listOf(1)))) +
        // n28 + n78, up on n28: NR CA.
        group(combo(band(10028, 1, 1, listOf(2), listOf(1)), band(10078, 1, 0, listOf(1), emptyList()))) +
        // EN-DC B3 + n78, up on both: one NR carrier each way.
        group(combo(band(3, 1, 1, listOf(0), listOf(0)), band(10078, 1, 1, listOf(1), listOf(1)))) +
        // n78C (two carriers down, one up), and n1 alone, in one group.
        group(combo(band(10078, 3, 1, listOf(1, 1), listOf(1))), combo(band(10001, 1, 1, listOf(2), listOf(1)))) +
        tables + number(9, 123456)

    /** Each feature set of a table ([field] 6 down, 7 up) as its number fields. */
    private fun sets(bytes: ByteArray, field: Int): List<Map<Int, Long>> = UeCapWire.fields(bytes).filter { it.field == field && it.wire == 2 }
        .map { set -> UeCapWire.fields(bytes, set.from, set.to).filter { it.wire == 0 }.associate { it.field to it.value } }

    private fun counts(bytes: ByteArray): Pair<Int, Int> = UeCapConfig.nr(bytes)!!.let { it.nrca.size to it.endc.size }

    /** The preferences the sample EN-DC / NR CA file has (it contains EN-DC B3+n78 = TDD + FDD). */
    private val nrRows = setOf(Pref.NR_CA, Pref.NR_UL_MIMO, Pref.NR_DL_MIMO, Pref.NR_UL_CA, Pref.ENDC_TDD_FDD)

    /** Every NR band's own uplink layers (field 5), through groups and combinations. */
    private fun bandLayers(bytes: ByteArray): List<Long> = UeCapWire.fields(bytes).filter { it.field == 3 && it.wire == 2 }.flatMap { group ->
        UeCapWire.fields(bytes, group.from, group.to).filter { it.field == 2 && it.wire == 2 }.flatMap { combo ->
            UeCapWire.fields(bytes, combo.from, combo.to).filter { it.field == 1 && it.wire == 2 }.mapNotNull { band ->
                val fields = UeCapWire.fields(bytes, band.from, band.to)
                if ((fields.firstOrNull { it.field == 1 }?.value ?: 0L) > 10000) fields.firstOrNull { it.field == 5 && it.wire == 0 }?.value else null
            }
        }
    }

    @Test
    fun aFileHasTheRowsItCanSwitchOff() {
        assertEquals(nrRows, UeCapPrefs.present(file))
        // One layer up and two down everywhere, a single carrier: nothing to switch off.
        val plain = number(1, 1) + number(2, 7) + group(combo(band(10078, 1, 1, listOf(1), listOf(1)))) + set(6, 1, 1) + set(7, 1, 1)
        assertEquals(emptySet<Pref>(), UeCapPrefs.present(plain))
    }

    @Test
    fun nothingOffIsTheSameFile() {
        assertSame(file, UeCapPrefs.apply(file, emptySet()))
        // Input that isn't a file is returned as is.
        val junk = byteArrayOf(1, 2, 3)
        assertSame(junk, UeCapPrefs.apply(junk, setOf(Pref.NR_UL_MIMO)))
        assertEquals(emptySet<Pref>(), UeCapPrefs.present(junk))
    }

    @Test
    fun ulMimoOffIsOneLayerEverywhere() {
        val changed = UeCapPrefs.apply(file, setOf(Pref.NR_UL_MIMO))
        assertEquals(listOf(1L, 1L), sets(changed, 7).map { it[2] })
        // The bands' own uplink layers too; the downlink unchanged, byte for byte.
        assertTrue(2L in bandLayers(file))
        assertTrue(bandLayers(changed).all { it == 1L })
        assertTrue(UeCapConfig.nr(changed)!!.nrca.flatMap { combo -> combo.bands.flatMap { it.ulLayers } }.all { it == 1 })
        assertEquals(sets(file, 6), sets(changed, 6))
        assertEquals(counts(file), counts(changed))
        assertEquals(nrRows - Pref.NR_UL_MIMO, UeCapPrefs.present(changed))
        assertEquals(42L, UeCapConfig.header(changed)?.version)
        assertTrue(changed.copyOfRange(changed.size - 4, changed.size).contentEquals(number(9, 123456)))
    }

    @Test
    fun downlinkMimoIsTwoLayers() {
        val changed = UeCapPrefs.apply(file, setOf(Pref.NR_DL_MIMO))
        assertEquals(listOf(1L, 1L), sets(changed, 6).map { it[2] })
        // Only the layers: modulation and uplink (its own preference) stay.
        assertEquals(listOf(2L, 1L), sets(changed, 6).map { it[4] })
        assertEquals(sets(file, 7), sets(changed, 7))
        assertEquals(nrRows - Pref.NR_DL_MIMO, UeCapPrefs.present(changed))
    }

    @Test
    fun nrCaOffLeavesOneCarrier() {
        val changed = UeCapPrefs.apply(file, setOf(Pref.NR_CA))
        // n78 alone, n1 alone (its group keeps it, without n78C), and EN-DC with one NR carrier.
        assertEquals(2 to 1, counts(changed))
        assertEquals(listOf(listOf(78), listOf(1)), UeCapConfig.nr(changed)!!.nrca.map { combo -> combo.bands.map { it.band } })
        // Groups left without a combination go.
        assertEquals(3, UeCapWire.fields(changed).count { it.field == 3 && it.wire == 2 })
        assertEquals(setOf(Pref.NR_UL_MIMO, Pref.NR_DL_MIMO, Pref.ENDC_TDD_FDD), UeCapPrefs.present(changed))
    }

    @Test
    fun ulCaOffKeepsTheDownlinkAggregation() {
        val changed = UeCapPrefs.apply(file, setOf(Pref.NR_UL_CA))
        // Only n1 + n78 sending on both goes; EN-DC's LTE uplink beside one NR carrier stays.
        assertEquals(4 to 1, counts(changed))
        assertEquals(nrRows - Pref.NR_UL_CA, UeCapPrefs.present(changed))
        // All at once equals one after another.
        val all = Pref.entries.toSet()
        var stepwise = file
        for (pref in nrRows) stepwise = UeCapPrefs.apply(stepwise, setOf(pref))
        assertTrue(UeCapPrefs.apply(file, all).contentEquals(stepwise))
        assertEquals(emptySet<Pref>(), UeCapPrefs.present(stepwise))
    }

    /**
     * An LTE CA file's band: its number, the class as one bit of bits 8–15 (0x80 A, 0x20 C) with four layers down when
     * [four], and its uplink class (0: none).
     */
    private fun lteBand(number: Int, dlClass: Int, four: Boolean, ulClass: Int) =
        message(1, number(1, number.toLong()), number(2, (dlClass.toLong() shl 8) or if (four) 1L else 0L), number(3, ulClass.toLong() shl 8))

    private fun lteCombo(vararg bands: ByteArray) = message(2, *(bands.toList() + listOf(number(2, 0x80000000), number(3, 0xFFFF0001))).toTypedArray())

    private val lte = number(1, 676705201) +
        // 1A4 + 3A4, up on 1.
        lteCombo(lteBand(1, 0x80, true, 0x80), lteBand(3, 0x80, true, 0)) +
        // 3A4 + 7A4, up on both.
        lteCombo(lteBand(3, 0x80, true, 0x80), lteBand(7, 0x80, true, 0x80)) +
        // 3C two layers, up on one.
        lteCombo(lteBand(3, 0x20, false, 0x80)) +
        number(3, 4082165014)

    @Test
    fun lteRowsAreTheLteFiles() {
        assertEquals(setOf(Pref.LTE_CA, Pref.LTE_UL_CA, Pref.LTE_DL_MIMO_CA), UeCapPrefs.present(lte, lte = true))
        // Each file kind uses only its own preferences.
        assertSame(lte, UeCapPrefs.apply(lte, setOf(Pref.NR_UL_MIMO, Pref.NR_CA), lte = true))
        assertSame(file, UeCapPrefs.apply(file, setOf(Pref.LTE_CA, Pref.LTE_UL_CA)))
        assertTrue(UeCapPrefs.lteFile("lte_2160127815.binarypb"))
        assertTrue(!UeCapPrefs.lteFile("PLATFORM_11376227466629817631.binarypb"))
    }

    @Test
    fun lteUplinkCa() {
        // Only 3A4 + 7A4 sends up on two carriers; the rest byte for byte.
        val noUlCa = UeCapPrefs.apply(lte, setOf(Pref.LTE_UL_CA), lte = true)
        assertEquals(listOf(listOf(1, 3), listOf(3)), UeCapConfig.lte(noUlCa)!!.combos.map { combo -> combo.bands.map { it.band } })
        assertEquals(setOf(Pref.LTE_CA, Pref.LTE_DL_MIMO_CA), UeCapPrefs.present(noUlCa, lte = true))
        assertTrue(noUlCa.contentEquals(number(1, 676705201) + lteCombo(lteBand(1, 0x80, true, 0x80), lteBand(3, 0x80, true, 0)) + lteCombo(lteBand(3, 0x20, false, 0x80)) + number(3, 4082165014)))
    }

    @Test
    fun lteTwoLayersInCa() {
        // Every band of every combination two layers down; classes, uplinks and the rest as they were.
        val twoLayers = UeCapPrefs.apply(lte, setOf(Pref.LTE_DL_MIMO_CA), lte = true)
        val combos = UeCapConfig.lte(twoLayers)!!.combos
        assertEquals(3, combos.size)
        assertTrue(combos.all { combo -> combo.bands.all { band -> band.dlLayers.all { it == 2 } } })
        assertEquals(listOf("1A+3A", "3A+7A", "3C"), combos.map { combo -> combo.bands.joinToString("+") { "${it.band}${it.dlClass}" } })
        assertEquals(listOf(1, 2, 1), combos.map { combo -> combo.bands.count { it.ulClass != null } })
        assertEquals(setOf(Pref.LTE_CA, Pref.LTE_UL_CA), UeCapPrefs.present(twoLayers, lte = true))
        assertEquals(lte.size, twoLayers.size)
    }

    @Test
    fun lteCaOffLeavesNoCombination() {
        val none = UeCapPrefs.apply(lte, setOf(Pref.LTE_CA), lte = true)
        val read = UeCapConfig.lte(none)!!
        assertEquals(0, read.combos.size)
        // The file's own numbers stay.
        assertEquals(676705201L, read.version)
        assertTrue(none.copyOfRange(none.size - 6, none.size).contentEquals(number(3, 4082165014)))
        assertEquals(emptySet<Pref>(), UeCapPrefs.present(none, lte = true))
    }

    @Test
    fun keysAreKept() {
        val off = setOf(Pref.NR_UL_MIMO, Pref.NR_CA, Pref.LTE_UL_CA)
        assertEquals("lte_ul_ca\nnr_ca\nnr_ul_mimo", UeCapPrefs.keys(off))
        assertEquals(off, UeCapPrefs.parse(UeCapPrefs.keys(off) + "\nsomething_else\n"))
    }

    @Test
    fun endcDuplexAndIntraFiltersWork() {
        val endcFdd = group(combo(band(3, 1, 1, listOf(0), listOf(0)), band(10001, 1, 1, listOf(1), listOf(1))))
        val endcMixed = group(combo(band(3, 1, 1, listOf(0), listOf(0)), band(10078, 1, 1, listOf(1), listOf(1))))
        val endcTdd = group(combo(band(41, 1, 1, listOf(0), listOf(0)), band(10078, 1, 1, listOf(1), listOf(1))))
        val intra = message(3, message(1, number(1, 7), number(5, 1)), combo(band(3, 1, 1, listOf(0), listOf(0)), band(10003, 1, 1, listOf(1), listOf(1))))
        val sample = number(1, 42) + number(2, 0) + endcFdd + endcMixed + endcTdd + intra + tables + number(9, 777)

        val present = UeCapPrefs.present(sample)
        assertTrue(Pref.ENDC_FDD_FDD in present)
        assertTrue(Pref.ENDC_TDD_FDD in present)
        assertTrue(Pref.ENDC_TDD_TDD in present)
        assertTrue(Pref.INTRA_ENDC in present)

        val noMixed = UeCapPrefs.apply(sample, setOf(Pref.ENDC_TDD_FDD))
        assertEquals(3, UeCapConfig.nr(noMixed)!!.endc.size)
        val noIntra = UeCapPrefs.apply(sample, setOf(Pref.INTRA_ENDC))
        assertEquals(3, UeCapConfig.nr(noIntra)!!.endc.size)
        val onlyNrCa = UeCapPrefs.apply(sample, setOf(Pref.ENDC_FDD_FDD, Pref.ENDC_TDD_FDD, Pref.ENDC_TDD_TDD, Pref.INTRA_ENDC))
        assertEquals(0, UeCapConfig.nr(onlyNrCa)!!.endc.size)
    }

    @Test
    fun perBandLimitsRemapAndAppendWhilePreservingIntegrityField() {
        val sample = number(1, 42) + number(2, 0) +
            // n78 uses DL[1] (4L, 100 MHz) and UL[2] (2L, 100 MHz); n1 uses DL[1] too so we verify isolation.
            group(combo(band(10078, 1, 1, listOf(1), listOf(2), layers = 2))) +
            group(combo(band(10001, 1, 1, listOf(1), listOf(2), layers = 2))) +
            tables + number(9, 123456)
        val capped = UeCapPrefs.apply(
            sample,
            emptySet(),
            lte = false,
            bandLimits = listOf(UeCapPrefs.BandLimit(78, dlMimo = 2, ulMimo = 1, maxBw = 40)),
        )
        // Integrity field (9) stays byte-for-byte at the end.
        assertTrue(capped.copyOfRange(capped.size - 4, capped.size).contentEquals(number(9, 123456)))
        val dlSets = sets(capped, 6)
        val ulSets = sets(capped, 7)
        // Appended new DL (2L, 40 MHz) and UL (1L, 40 MHz) sets; original tables untouched.
        assertEquals(3, dlSets.size)
        assertEquals(1L, dlSets[2][2])
        assertEquals(40L, dlSets[2][3])
        assertEquals(3, ulSets.size)
        assertEquals(1L, ulSets[2][2])
        assertEquals(40L, ulSets[2][3])
        // n78 capped to 2L/1L; n1 still 4L/2L.
        val parsed = UeCapConfig.nr(capped)!!
        val n78 = parsed.nrca.first { it.bands.first().band == 78 }.bands.first()
        val n1 = parsed.nrca.first { it.bands.first().band == 1 }.bands.first()
        assertEquals(listOf(2), n78.dlLayers)
        assertEquals(listOf(1), n78.ulLayers)
        assertEquals(listOf(4), n1.dlLayers)
        assertEquals(listOf(2), n1.ulLayers)
        assertEquals(listOf(1, 78), UeCapPrefs.nrBands(sample))

        val formatted = UeCapPrefs.format(setOf(Pref.INTRA_ENDC), listOf(UeCapPrefs.BandLimit(78, 2, 1, 40)))
        assertEquals("intra_endc\nband:78:2:1:40", formatted)
        assertEquals(setOf(Pref.INTRA_ENDC), UeCapPrefs.parse(formatted))
        assertEquals(listOf(UeCapPrefs.BandLimit(78, 2, 1, 40)), UeCapPrefs.parseBandLimits(formatted))
    }

    @Test
    fun fr2MmWaveCountsAsTddAndSnapsBandwidthToValidFr2Steps() {
        val fr2Dl = message(6, number(1, 4), number(2, 1), number(3, 100), number(4, 1), number(5, 0))
        val fr2Ul = message(7, number(1, 4), number(2, 2), number(3, 100), number(4, 1), number(5, 0), number(6, 2))
        val b2n260 = group(combo(band(2, 1, 1, listOf(0), listOf(0)), band(10260, 1, 1, listOf(1), listOf(1), layers = 2)))
        val b41n260 = group(combo(band(41, 1, 1, listOf(0), listOf(0)), band(10260, 1, 1, listOf(1), listOf(1), layers = 2)))
        val sample = number(1, 42) + number(2, 0) + b2n260 + b41n260 + fr2Dl + fr2Ul + number(9, 999)

        val present = UeCapPrefs.present(sample)
        assertTrue(Pref.ENDC_TDD_FDD in present)
        assertTrue(Pref.ENDC_TDD_TDD in present)
        assertTrue(Pref.ENDC_FDD_FDD !in present)

        // FR2 (120 kHz SCS) must clamp 40/80 MHz requests to 50 MHz (smallest valid 3GPP FR2 channel BW).
        val capped = UeCapPrefs.apply(sample, emptySet(), lte = false, bandLimits = listOf(UeCapPrefs.BandLimit(260, maxBw = 40)))
        val dlSets = sets(capped, 6)
        val ulSets = sets(capped, 7)
        assertEquals(2, dlSets.size)
        assertEquals(50L, dlSets[1][3])
        assertEquals(2, ulSets.size)
        assertEquals(50L, ulSets[1][3])

        // Hardware variant -> carrier filename derivation matches Pixel 9 files.
        val variant = UeCapConfig.variant("PLATFORM_11376227466629817631.binarypb")!!
        assertEquals("EU_COMMON_10089209455661602852.binarypb", UeCapConfig.fileName("EU_COMMON", variant))
    }
}
