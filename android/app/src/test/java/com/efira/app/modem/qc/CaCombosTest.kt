package com.efira.app.modem.qc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Combination logs from a real Snapdragon 750G (X52), as its modem wrote them on attach: three packets of
 * the LTE list (0xB0CD v40) and the two 0xB826 v7 lists (EN-DC in two packets, then an empty one). They describe the
 * hardware's capabilities, nothing about a SIM or network.
 */
class CaCombosTest {
    private fun payload(name: String): ByteArray {
        val hex = javaClass.getResourceAsStream("/modem/combos/$name.hex")!!.bufferedReader().readText().trim()
        return ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }

    private fun raw(number: Long, at: Long, code: Int, name: String) = QcLogRaw(number, at, 1, code, payload(name))

    private companion object {
        /** The X52's combinations, distinct as listed (of 284 and 185 records). */
        const val LTE_SHOWN = 284
        const val ENDC_SHOWN = 185
    }

    private fun attach(at: Long = 1_000L): List<QcLogRaw> = listOf(
        raw(1, at, CaCombos.LTE_LOG, "lte_1"),
        raw(2, at, CaCombos.LTE_LOG, "lte_2"),
        raw(3, at, CaCombos.LTE_LOG, "lte_3"),
        raw(4, at + 5, CaCombos.NR_LOG, "nr_1"),
        raw(5, at + 6, CaCombos.NR_LOG, "nr_2"),
        raw(6, at + 7, CaCombos.NR_LOG, "nr_3"),
    )

    @Test
    fun mimoCodesCountCarriersOfOneTwoAndFourLayers() {
        assertEquals(listOf(1), CaCombos.layers(1))
        assertEquals(listOf(2), CaCombos.layers(2))
        assertEquals(listOf(4), CaCombos.layers(3))
        assertEquals(listOf(1, 1), CaCombos.layers(4))
        assertEquals(listOf(2, 2), CaCombos.layers(6))
        assertEquals(listOf(4, 2), CaCombos.layers(7))
        assertEquals(listOf(4, 4), CaCombos.layers(8))
        assertEquals(listOf(2, 2, 2), CaCombos.layers(12))
        assertEquals(listOf(4, 4, 4), CaCombos.layers(15))
        assertEquals(emptyList<Int>(), CaCombos.layers(0))
    }

    @Test
    fun theLteListRunsOverThreePackets() {
        val first = CaCombos.lte(payload("lte_1"))!!
        assertEquals(40, first.version)
        assertEquals(100, first.combos.size)
        assertEquals(false, first.last)
        val combo = first.combos[0]
        assertEquals("41A", combo.notation)
        assertEquals(listOf(4), combo.bands[0].dlLayers)
        assertEquals("41A", combo.uplink)
        assertEquals(listOf(1), combo.bands[0].ulLayers)
        val third = CaCombos.lte(payload("lte_3"))!!
        assertEquals(84, third.combos.size)
        assertTrue(third.last)
    }

    @Test
    fun theSetPutsTheListsTogether() {
        val set = CaComboSet.of(attach())!!
        val lte = set.lte!!
        // 284 records; the modem wrote some combinations twice.
        assertEquals(LTE_SHOWN, lte.size)
        assertEquals(lte.size, lte.distinct().size)
        assertEquals(40, set.lteVersion)
        assertEquals(7, set.nrVersion)
        assertTrue(set.unknown.isEmpty())
        // Band 40 class D is three carriers of two layers; the uplink two carriers of one.
        val wide = lte.first { it.notation == "40D" && it.uplink == "40C" }
        assertEquals(listOf(2, 2, 2), wide.bands[0].dlLayers)
        assertEquals("40C", wide.uplink)
        assertEquals(listOf(1, 1), wide.bands[0].ulLayers)
        assertEquals(4, lte.maxOf { it.dlCarriers })
        assertEquals(12, lte.maxOf { it.dlStreams })
        assertEquals(2, lte.maxOf { it.ulCarriers })
        // The list in one order: band 1 first, its combinations together.
        assertEquals("1A", lte.first().notation)
        assertTrue(lte.zipWithNext().all { (a, b) -> CaCombo.LIST_ORDER.compare(a, b) < 0 })

        val endc = set.endc!!
        assertEquals(ENDC_SHOWN, endc.size)
        // The modem's first record, n78A-38A-20A, in 3GPP naming: LTE by number, then NR.
        val first = endc.first { it.notation == "20A-38A-n78A" && it.uplink == "38A-n78A" }
        assertEquals(listOf(4), first.bands[2].dlLayers)
        assertTrue(endc.all { it.hasLte && it.hasNr })
        assertTrue(endc.all { combo -> combo.bands == combo.ordered().bands })
        assertEquals(5, endc.maxOf { it.dlCarriers })
        assertEquals(14, endc.maxOf { it.dlStreams })
        assertEquals(listOf(1, 3, 5, 7, 8, 20, 28, 38, 41, 77, 78), endc.flatMap { it.bands }.filter { it.nr }.map { it.band }.distinct().sorted())
        // The modem's empty second list: no NR CA.
        assertEquals(emptyList<CaCombo>(), set.nrca)
        assertNull(set.nrdc)
        assertTrue(set.partial.isEmpty())
        assertEquals(1_007L, set.at)
    }

    @Test
    fun anNrCarrierSaysHowWideItIs() {
        val endc = CaComboSet.of(attach())!!.endc!!
        val widths = endc.flatMap { it.bands }.filter { it.nr }.groupBy({ it.band }, { it.dlMhz.single() }).mapValues { it.value.toSortedSet().toList() }
        // TDD bands 100 MHz (n78 also 60), n38 its 40, FDD bands 20 plus what 3GPP added later.
        assertEquals(listOf(100), widths[41])
        assertEquals(listOf(100), widths[77])
        assertEquals(listOf(60, 100), widths[78])
        assertEquals(listOf(40), widths[38])
        assertEquals(listOf(20, 30), widths[28])
        assertEquals(listOf(20), widths[20])
        // LTE carrier widths aren't given: 20 at most.
        assertTrue(endc.flatMap { it.bands }.filter { !it.nr }.all { it.dlMhz.isEmpty() })
        // Two records differing only in width are two rows.
        val wide = CaCombo(listOf(ComboBand(78, true, 'A', listOf(4), 'A', listOf(1), listOf(100))))
        val narrow = CaCombo(listOf(ComboBand(78, true, 'A', listOf(4), 'A', listOf(1), listOf(60))))
        assertEquals(2, CaComboSet.tidy(listOf(wide, narrow, wide)).size)
        assertEquals("100+60", ComboBand(78, true, 'C', listOf(4, 4), null, emptyList(), listOf(100, 60)).mhzText)
        assertEquals("100", ComboBand(78, true, 'C', listOf(4, 4), null, emptyList(), listOf(100, 100)).mhzText)
    }

    @Test
    fun theBandsOfACombinationGoByNumberLteFirst() {
        fun lte(band: Int, layers: Int = 2, up: Boolean = false) = ComboBand(band, false, 'A', listOf(layers), if (up) 'A' else null, if (up) listOf(1) else emptyList())
        fun nr(band: Int) = ComboBand(band, true, 'A', listOf(4), null, emptyList(), listOf(100))
        val down = CaCombo(listOf(lte(38), lte(32), lte(20), lte(8), lte(7, 4)))
        assertEquals("7A-8A-20A-32A-38A", down.ordered().notation)
        assertEquals("1A-3A-n78A", CaCombo(listOf(nr(78), lte(3), lte(1))).ordered().notation)
        // Carriers of one band: the one with more layers first.
        assertEquals(listOf(4, 2), CaCombo(listOf(lte(66, 2), lte(66, 4))).ordered().bands.map { it.dlLayers.single() })
        // The same combination in either band order is one row; a different uplink is another.
        val list = CaComboSet.tidy(listOf(down, down.ordered(), CaCombo(listOf(lte(7, 4), lte(8, up = true), lte(20), lte(32), lte(38))), CaCombo(listOf(lte(7, 4)))))
        assertEquals(listOf("7A", "7A-8A-20A-32A-38A", "7A-8A-20A-32A-38A"), list.map { it.notation })
        assertEquals(listOf("", "", "8A"), list.map { it.uplink })
    }

    @Test
    fun theRawKeptRebuildsTheSameSet() {
        val set = CaComboSet.of(attach() + attach(at = 9_000L))!!
        val again = CaComboSet.of(set.raw)!!
        assertEquals(set.lte!!.map { it.notation }, again.lte!!.map { it.notation })
        assertEquals(set.endc!!.size, again.endc!!.size)
        assertEquals(6, set.raw.size)
    }

    @Test
    fun aListShortOfAPacketIsKeptAsFarAsItCame() {
        // The EN-DC list's first packet lost: the rest is shown, with how much is missing.
        val set = CaComboSet.of(listOf(raw(1, 0, CaCombos.NR_LOG, "nr_2")))!!
        assertEquals(CaComboSet.tidy(CaCombos.nr(payload("nr_2"))!!.combos), set.endc)
        assertEquals(100, set.endcMissing)
        assertEquals(listOf("EN-DC" to (85 to 185)), set.partial.map { it.name to (it.got to it.total) })
        assertNull(set.nrca)
        assertEquals(0L, set.nrAt)
        assertEquals(1, set.raw.size)
    }

    @Test
    fun anotherTellingOfTheListFillsWhatWasLost() {
        // The modem reports its lists several times per attach: the first time the first packet was lost, the second
        // time the other one.
        val set = CaComboSet.of(listOf(raw(1, 1_000, CaCombos.NR_LOG, "nr_2"), raw(2, 3_000, CaCombos.NR_LOG, "nr_1")))!!
        assertEquals(CaComboSet.of(attach())!!.endc, set.endc)
        assertEquals(0, set.endcMissing)
        assertEquals(3_000L, set.nrAt)
        assertEquals(2, set.raw.size)
        // The kept packets rebuild the same list.
        assertEquals(set.endc, CaComboSet.of(set.raw)!!.endc)
    }

    @Test
    fun aWholeListStaysWholeWhenTheNextTellingLosesAPacket() {
        val set = CaComboSet.of(attach() + raw(7, 9_000, CaCombos.NR_LOG, "nr_1"))!!
        assertEquals(ENDC_SHOWN, set.endc!!.size)
        assertEquals(0, set.endcMissing)
        assertEquals(emptyList<CaCombo>(), set.nrca)
    }

    @Test
    fun anotherLayoutIsNamedNotGuessed() {
        val bytes = payload("lte_1").copyOf()
        bytes[0] = 42
        // A version in no table whose bytes still fit the v40 layout is read…
        assertNotNull(CaCombos.lte(bytes))
        // …one that doesn't is reported by its version.
        val broken = bytes.copyOf()
        broken[3 + 2] = 9
        val set = CaComboSet.of(listOf(QcLogRaw(1, 5, 1, CaCombos.LTE_LOG, broken)))!!
        assertEquals(setOf("0xB0CD v42"), set.unknown)
        assertNull(set.lte)
        assertEquals(1, set.raw.size)
    }

    /** The fields of a v40 packet's records: band, DL class and code, UL class and code, the last byte. */
    private fun lteFields(bytes: ByteArray): List<List<IntArray>> {
        val count = (bytes[1].toInt() and 0xFF) or ((bytes[2].toInt() and 0xFF) shl 8)
        return List(count) { index ->
            (0 until 6).map { slot -> 3 + index * 42 + slot * 7 }
                .filter { (bytes[it].toInt() and 0xFF) or (bytes[it + 1].toInt() and 0xFF) != 0 }
                .map { o -> IntArray(6) { if (it == 0) (bytes[o].toInt() and 0xFF) or ((bytes[o + 1].toInt() and 0xFF) shl 8) else bytes[o + 1 + it].toInt() and 0xFF } }
        }
    }

    /** The same records in v41 layout: band count, then band, DL class, UL class, DL code, UL code, byte. */
    private fun lte41(bytes: ByteArray): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val records = lteFields(bytes)
        out.write(41)
        out.write(records.size)
        for (bands in records) {
            out.write(bands.size)
            for (b in bands) for (value in listOf(b[0] and 0xFF, b[0] shr 8, b[1], b[3], b[2], b[4], b[5])) out.write(value)
        }
        return out.toByteArray()
    }

    @Test
    fun theUplinkModulationIsTheModemsOwn() {
        // The X52 writes 2 for every single UL carrier and 5 for its 3C uplink: all 256-QAM.
        val set = CaComboSet.of(attach())!!
        val lteUp = set.lte!!.flatMap { it.bands }.filter { it.ulClass != null }
        assertTrue(lteUp.isNotEmpty())
        assertTrue(lteUp.all { band -> band.ulQam == List(band.ulLayers.size) { 256 } })
        assertTrue(lteUp.any { it.ulClass == 'C' && it.ulQam == listOf(256, 256) })
        assertTrue(set.lte!!.flatMap { it.bands }.filter { it.ulClass == null }.all { it.ulQam.isEmpty() })
        val endcUp = set.endc!!.flatMap { it.bands }.filter { it.ulClass != null }
        assertTrue(endcUp.any { it.nr } && endcUp.all { it.ulQam == listOf(256) })
    }

    @Test
    fun aVersion8ModulationBitIsOneLessThanTheCode() {
        // The Snapdragon 888's bit is 1 for every UL carrier, mmWave too: 256-QAM.
        val up = CaCombos.nr(payload("asus_endc_0"))!!.combos.flatMap { it.bands }.filter { it.ulClass != null }
        assertTrue(up.any { it.band >= 257 })
        assertTrue(up.all { band -> band.ulQam == List(band.ulLayers.size) { 256 } })
    }

    @Test
    fun aModulationCodeCountsTheCarriersAt256() {
        assertEquals(listOf(64), CaCombos.qams(1, 1))
        assertEquals(listOf(256), CaCombos.qams(2, 1))
        assertEquals(listOf(64, 64), CaCombos.qams(3, 2))
        assertEquals(listOf(256, 64), CaCombos.qams(4, 2))
        assertEquals(listOf(256, 256, 64), CaCombos.qams(8, 3))
        // One carrier's code for a two-carrier band (a one-bit version): both.
        assertEquals(listOf(256, 256), CaCombos.qams(2, 2))
        assertEquals(emptyList<Int>(), CaCombos.qams(0, 1))
        assertEquals(emptyList<Int>(), CaCombos.qams(2, 0))
    }

    @Test
    fun version41NamesItsBandsAndPutsTheUplinkClassFirst() {
        for (name in listOf("lte_1", "lte_2", "lte_3")) {
            val old = CaCombos.lte(payload(name))!!
            val new = CaCombos.lte(lte41(payload(name)))!!
            assertEquals(41, new.version)
            assertEquals(old.combos, new.combos)
            assertEquals(false, new.last)
        }
    }

    @Test
    fun aVersion41ListEndsWhereTheSameOneStartsAgain() {
        fun burst(at: Long) = listOf("lte_1", "lte_2", "lte_3").mapIndexed { index, name -> QcLogRaw(index.toLong(), at + index, 1, CaCombos.LTE_LOG, lte41(payload(name))) }
        // Detach and attach 2 s apart: the same list twice, nothing marks where the first ends.
        val set = CaComboSet.of(burst(1_000L) + burst(3_000L))!!
        assertEquals(LTE_SHOWN, set.lte!!.size)
        assertEquals(41, set.lteVersion)
        assertTrue(set.unknown.isEmpty())
        assertEquals(CaComboSet.of(attach())!!.lte, set.lte)
    }

    @Test
    fun twoTellingsOfAVersion41ListRunTogetherCountEachCombinationOnce() {
        fun burst(at: Long) = listOf("lte_1", "lte_2", "lte_3").mapIndexed { index, name -> QcLogRaw(index.toLong(), at + index, 1, CaCombos.LTE_LOG, lte41(payload(name))) }
        // The second report lost its first packet: nothing says a new list began.
        val set = CaComboSet.of(burst(1_000L) + burst(3_000L).drop(1))!!
        assertEquals(CaComboSet.of(attach())!!.lte, set.lte)
    }

    /** Bits written LSB first within each byte, as the modem packs 0xB826. */
    private class Bits {
        private val bits = ArrayList<Boolean>()
        fun put(value: Int, width: Int) = repeat(width) { bits += (value ushr it) and 1 == 1 }
        fun pad(width: Int) = put(0, width)
        val size: Int get() = bits.size
        fun bytes(): ByteArray = ByteArray((bits.size + 7) / 8) { byte -> (0 until 8).sumOf { bit -> if (bits.getOrElse(byte * 8 + bit) { false }) 1 shl bit else 0 }.toByte() }
    }

    /** A v7 packet's records rewritten as v14 (29 bytes before the bands, count in bits 27–30, 8 bytes per band). */
    private fun nr14(bytes: ByteArray): ByteArray {
        val count = (bytes[8].toInt() and 0xFF) or ((bytes[9].toInt() and 0xFF) shl 8)
        val bits = Bits()
        var o = 11
        repeat(count) {
            val many = (bytes[o].toInt() and 0xFF) shr 1
            bits.pad(27)
            bits.put(many, 4)
            bits.pad(232 - 31)
            o += 4
            repeat(many) {
                fun u(i: Int) = bytes[o + i].toInt() and 0xFF
                val start = bits.size
                bits.put(u(0) or (u(1) shl 8), 9)
                bits.put(u(2) and 1, 1)
                bits.put(u(2) shr 1, 5)
                bits.put(u(3), 7)
                bits.put(u(4) shr 1, 5)
                bits.put(u(5), 7)
                // Modulation: one bit from version 8, one less than version 7's code.
                bits.put(maxOf(u(6) - 1, 0), 1)
                bits.pad(64 - (bits.size - start))
                o += 10
            }
        }
        return bytes.copyOfRange(0, 11).also { it[0] = 14 } + bits.bytes()
    }

    @Test
    fun version14PacksTheSameFieldsInBits() {
        for (name in listOf("nr_1", "nr_2", "nr_3")) {
            val old = CaCombos.nr(payload(name))!!
            val new = CaCombos.nr(nr14(payload(name)))!!
            assertEquals(14, new.version)
            assertEquals(old.total, new.total)
            assertEquals(old.start, new.start)
            assertEquals(old.count, new.count)
            // Widths and spacing aren't copied (DL or UL).
            assertEquals(old.combos.map { combo -> CaCombo(combo.bands.map { it.copy(dlMhz = emptyList(), ulMhz = emptyList(), scs = 0) }) }, new.combos)
        }
        val set = CaComboSet.of(listOf("nr_1", "nr_2", "nr_3").mapIndexed { index, name -> QcLogRaw(index.toLong(), 1_000L + index, 1, CaCombos.NR_LOG, nr14(payload(name))) })!!
        // Widths and spacing aren't copied: records differing only in them merge.
        assertEquals(CaComboSet.of(attach())!!.endc!!.map { combo -> CaCombo(combo.bands.map { it.copy(dlMhz = emptyList(), ulMhz = emptyList(), scs = 0) }) }.distinct(), set.endc)
        assertEquals(emptyList<CaCombo>(), set.nrca)
        assertEquals(14, set.nrVersion)
    }

    @Test
    fun version14TellsTheSpacingAndTheUplinkWidth() {
        // n78 with one carrier DL and UL, 30 kHz (code 2), 100 MHz DL (21) and 40 UL (11); LTE band 3 gives none.
        val bits = Bits()
        bits.pad(27); bits.put(2, 4); bits.pad(232 - 31)
        fun band(number: Int, nr: Boolean, scs: Int, down: Int, up: Int) {
            val from = bits.size
            bits.put(number, 9); bits.put(if (nr) 1 else 0, 1); bits.put(1, 5); bits.put(3, 7); bits.put(1, 5); bits.put(1, 7)
            bits.put(1, 1); bits.put(0, 4); bits.put(scs, 3); bits.put(down, 6); bits.put(up, 6)
            bits.pad(64 - (bits.size - from))
        }
        band(78, true, 2, 21, 11)
        band(3, false, 1, 4, 4)
        val header = java.nio.ByteBuffer.allocate(11).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        header.putInt(14).putShort(1).putShort(0).putShort(1).put(3)
        val part = CaCombos.nr(header.array() + bits.bytes())!!
        val (n78, b3) = part.combos.single().bands
        assertEquals(30, n78.scs)
        assertEquals(listOf(100), n78.dlMhz)
        assertEquals(listOf(40), n78.ulMhz)
        assertEquals(0, b3.scs)
        assertEquals(emptyList<Int>(), b3.ulMhz)
    }

    /** A v14 record's band: number, NR flag, DL class and code, UL class and code, width code. */
    private class Band14(val band: Int, val nr: Boolean, val dlClass: Int, val dlCode: Int, val ulClass: Int = 0, val ulCode: Int = 0, val width: Int = 0)

    /** A v14 packet: [records] from number [start] of a list of [total], kind byte [kind]. */
    private fun packet14(total: Int, start: Int, kind: Int, records: List<List<Band14>>): ByteArray {
        val header = java.nio.ByteBuffer.allocate(11).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        header.putInt(14).putShort(total.toShort()).putShort(start.toShort()).putShort(records.size.toShort()).put(kind.toByte())
        val bits = Bits()
        for (record in records) {
            bits.pad(27)
            bits.put(record.size, 4)
            bits.pad(232 - 31)
            for (band in record) {
                val from = bits.size
                bits.put(band.band, 9)
                bits.put(if (band.nr) 1 else 0, 1)
                bits.put(band.dlClass, 5)
                bits.put(band.dlCode, 7)
                bits.put(band.ulClass, 5)
                bits.put(band.ulCode, 7)
                bits.pad(1 + 4 + 3)
                bits.put(band.width, 6)
                bits.put(band.width, 6)
                bits.pad(64 - (bits.size - from))
            }
        }
        return header.array() + bits.bytes()
    }

    private fun nrLog(number: Long, bytes: ByteArray) = QcLogRaw(number, 1_000L + number, 1, CaCombos.NR_LOG, bytes)

    private fun n(band: Int, width: Int = 21, up: Boolean = false) = Band14(band, true, 1, 3, if (up) 1 else 0, if (up) 1 else 0, width)

    @Test
    fun aRecordOfMoreBandsThanTenIsRead() {
        // A flagship's mmWave rows: eight separate n261 carriers, each an entry, beside four LTE bands.
        val record = List(8) { Band14(261, true, 1, 2, width = 21) } + listOf(1, 3, 7, 20).map { Band14(it, false, 1, 3, 1, 1) }
        val combo = CaCombos.nr(packet14(1, 0, 0, listOf(record)))!!.combos.single()
        assertEquals(12, combo.bands.size)
        assertEquals(12, combo.dlCarriers)
        assertEquals("1A-3A-7A-20A-n261A-n261A-n261A-n261A-n261A-n261A-n261A-n261A", combo.ordered().notation)
    }

    @Test
    fun aBandTheModemLeftHalfSaidDoesNotLoseThePacket() {
        // A UL-only band, one with no class, an empty record: whatever is there is shown.
        val part = CaCombos.nr(
            packet14(3, 0, 0, listOf(listOf(n(78, up = true), Band14(80, true, 0, 0, 1, 1)), listOf(Band14(78, true, 0, 8)), emptyList())),
        )!!
        assertEquals(3, part.count)
        assertEquals(2, part.combos.size)
        val sul = part.combos[0]
        assertEquals("n78A", sul.notation)
        assertEquals("n78A-n80A", sul.uplink)
        assertEquals(1, sul.dlCarriers)
        // Two carriers of four layers and no class: what two contiguous carriers make.
        assertEquals("n78C", part.combos[1].notation)
        assertEquals(listOf(4, 4), part.combos[1].bands[0].dlLayers)
        // The list is complete even though one record shows nothing.
        val set = CaComboSet.of(listOf(nrLog(1, packet14(3, 0, 0, listOf(listOf(n(78, up = true)), emptyList(), listOf(n(41, up = true)))))))!!
        assertEquals(2, set.nrca!!.size)
        assertTrue(set.partial.isEmpty())
    }

    @Test
    fun theWidthOfAVersion14CarrierIsReadByItsCode() {
        val combo = CaCombos.nr(packet14(1, 0, 0, listOf(listOf(n(78, 21), Band14(77, true, 3, 8, width = 22), n(1, 11), Band14(3, false, 1, 3, width = 4)))))!!.combos.single()
        assertEquals(listOf(listOf(100), listOf(100, 60), listOf(40), emptyList()), combo.bands.map { it.dlMhz })
    }

    @Test
    fun nrDcIsAListOfItsOwn() {
        val ca = listOf(listOf(n(41, up = true), n(41)), listOf(n(78, up = true), n(77)))
        val dc = listOf(listOf(n(78, up = true), Band14(261, true, 1, 2, 1, 1, 21)))
        // The modem counts both as one list, NR-DC packets after the NR CA ones.
        val shared = CaComboSet.of(listOf(nrLog(1, packet14(3, 0, 0, ca)), nrLog(2, packet14(3, 2, CaCombos.KIND_NRDC, dc))))!!
        assertEquals(listOf("n41A-n41A", "n77A-n78A"), shared.nrca!!.map { it.notation })
        assertEquals(listOf("n78A-n261A"), shared.nrdc!!.map { it.notation })
        assertNull(shared.endc)
        assertTrue(shared.partial.isEmpty())
        assertEquals(2, shared.raw.size)
        // Its packet lost: the NR CA list alone can't tell it is complete.
        val lost = CaComboSet.of(listOf(nrLog(1, packet14(3, 0, 0, ca))))!!
        assertNull(lost.nrdc)
        assertEquals(listOf("NR CA" to (2 to 3)), lost.partial.map { it.name to (it.got to it.total) })
        // The next report brings it: both complete, the earlier NR CA packet kept.
        val filled = CaComboSet.of(lost.raw + nrLog(9, packet14(3, 2, CaCombos.KIND_NRDC, dc)))!!
        assertEquals(2, filled.nrca!!.size)
        assertEquals(1, filled.nrdc!!.size)
        assertTrue(filled.partial.isEmpty())
        // Or each counts on its own.
        val apart = CaComboSet.of(listOf(nrLog(1, packet14(2, 0, 0, ca)), nrLog(2, packet14(1, 0, CaCombos.KIND_NRDC, dc))))!!
        assertEquals(2, apart.nrca!!.size)
        assertEquals(1, apart.nrdc!!.size)
        assertTrue(apart.partial.isEmpty())
        // A list missing a packet identifies itself.
        val short = CaComboSet.of(listOf(nrLog(1, packet14(2, 0, 0, ca)), nrLog(2, packet14(4, 3, CaCombos.KIND_NRDC, dc))))!!
        assertEquals(listOf("NR-DC" to (1 to 4)), short.partial.map { it.name to (it.got to it.total) })
    }

    @Test
    fun anEmptyNrDcListSaysTheModemHasNone() {
        val ca = listOf(listOf(n(41, up = true), n(41)))
        val dc = listOf(listOf(n(78, up = true), Band14(261, true, 1, 2, 1, 1, 21)))
        fun empty(number: Long, kind: Int) = nrLog(number, packet14(0, 0, kind, emptyList()))
        // A modem that names its lists: NR CA with one combination, NR-DC with none.
        val none = CaComboSet.of(listOf(nrLog(1, packet14(1, 0, CaCombos.KIND_NRCA, ca)), empty(2, CaCombos.KIND_NRDC)))!!
        assertEquals(listOf("n41A-n41A"), none.nrca!!.map { it.notation })
        assertEquals(emptyList<CaCombo>(), none.nrdc)
        assertEquals(2, none.raw.size)
        assertEquals(emptyList<CaCombo>(), CaComboSet.of(none.raw)!!.nrdc)
        // An empty NR-DC list alone says nothing about NR CA; an empty EN-DC one says nothing at all.
        assertNull(CaComboSet.of(listOf(empty(1, CaCombos.KIND_NRDC)))!!.nrca)
        assertNull(CaComboSet.of(listOf(empty(1, CaCombos.KIND_ENDC))))
        // The latest report wins: a list where there was none, none where there was a list.
        val came = CaComboSet.of(none.raw + nrLog(9, packet14(1, 0, CaCombos.KIND_NRDC, dc)))!!
        assertEquals(listOf("n78A-n261A"), came.nrdc!!.map { it.notation })
        val gone = CaComboSet.of(came.raw + empty(12, CaCombos.KIND_NRDC))!!
        assertEquals(emptyList<CaCombo>(), gone.nrdc)
        assertEquals(1, gone.nrca!!.size)
    }

    /**
     * Four packets from a real Snapdragon 888 (X60, with mmWave) written on attach: the first of the 52
     * in its LTE list (0xB0CD v41), the first and sixth of the 40 in its EN-DC list, and its whole NR CA list (0xB826
     * v8).
     */
    @Test
    fun aRealVersion41PacketIsRead() {
        val part = CaCombos.lte(payload("asus_lte_1"))!!
        assertEquals(41, part.version)
        assertEquals(100, part.combos.size)
        assertEquals(100, part.combos.map { it.ordered() }.distinct().size)
        val first = part.combos[0].ordered()
        assertEquals("2A-66A-66A-71A", first.notation)
        assertEquals(listOf(listOf(4), listOf(4), listOf(4), listOf(2)), first.bands.map { it.dlLayers })
        assertEquals("71A", first.uplink)
        assertEquals(6, part.combos.maxOf { it.dlCarriers })
        assertEquals(20, part.combos.maxOf { it.dlStreams })
    }

    /**
     * Two consecutive records in an SM8550's LTE list (0xB0CD v41): 66A-66A-30A-29A with UL on the first
     * 66A, then the same with band 30's UL class 0 but MIMO code 1 and modulation 2 and no other UL band: the variant
     * with UL on band 30.
     */
    @Test
    fun band30SendsWhereItsUplinkClassIsZeroButItsLayersAreSaid() {
        val bytes = "29" + "02" +
            "04" + "42000101030101" + "42000100030000" + "1e000100020000" + "1d000100020000" +
            "04" + "42000100030000" + "42000100030000" + "1e000100020102" + "1d000100020000"
        val part = CaCombos.lte(bytes.chunked(2).map { it.toInt(16).toByte() }.toByteArray())!!
        val (first, second) = part.combos.map { it.ordered() }
        assertEquals("29A-30A-66A-66A", second.notation)
        assertEquals("66A", first.uplink)
        assertEquals("30A", second.uplink)
        val b30 = second.bands.single { it.band == 30 }
        assertEquals(listOf(1), b30.ulLayers)
        assertEquals(listOf(256), b30.ulQam)
        assertEquals(listOf(2), b30.dlLayers)
        assertNull(first.bands.single { it.band == 30 }.ulClass)
    }

    @Test
    fun aRealVersion8ListIsRead() {
        val nrca = CaCombos.nr(payload("asus_nrca"))!!
        assertEquals(listOf(8, 41, 0, 41, 0), listOf(nrca.version, nrca.total, nrca.start, nrca.count, nrca.kind))
        assertEquals(41, nrca.combos.size)
        val first = nrca.combos[0].ordered()
        assertEquals("n78A-n79A", first.notation)
        assertEquals("n79A", first.uplink)
        assertEquals(listOf(listOf(4), listOf(4)), first.bands.map { it.dlLayers })
        assertEquals(listOf(listOf(100), listOf(100)), first.bands.map { it.dlMhz })
        // Two contiguous n78 carriers, 100 MHz and four layers each; UL one carrier of two.
        val wide = nrca.combos.single { it.notation == "n78C" }.bands.single()
        assertEquals(listOf(4, 4), wide.dlLayers)
        assertEquals(listOf(100, 100), wide.dlMhz)
        assertEquals('A', wide.ulClass)
        assertEquals(listOf(2), wide.ulLayers)
        assertEquals(listOf(50), nrca.combos.single { it.notation == "n1A" }.bands.single().dlMhz)
        // This modem aggregates no mmWave band without LTE: no NR CA or NR-DC with one.
        assertEquals(24, nrca.combos.flatMap { it.bands }.map { it.band }.distinct().size)
        assertTrue(nrca.combos.flatMap { it.bands }.all { it.nr && it.band < 257 })

        val head = CaCombos.nr(payload("asus_endc_0"))!!
        assertEquals(listOf(8, 3894, 0, 100, 0), listOf(head.version, head.total, head.start, head.count, head.kind))
        // Its first record: two contiguous n261 carriers and three separate ones, beside three LTE ones.
        val mm = head.combos[0].ordered()
        assertEquals("13A-66A-66A-n261G-n261A-n261A-n261A", mm.notation)
        assertEquals("66A-n261G", mm.uplink)
        assertEquals(listOf(listOf(2), listOf(4), listOf(2), listOf(2, 2), listOf(2), listOf(2), listOf(2)), mm.bands.map { it.dlLayers })
        assertEquals(listOf(emptyList(), emptyList(), emptyList(), listOf(100, 100), listOf(100), listOf(100), listOf(100)), mm.bands.map { it.dlMhz })
        assertEquals(10, head.combos.maxOf { it.dlCarriers })
        assertEquals(22, head.combos.maxOf { it.dlStreams })

        // The sixth packet: rows of 12 bands (eight mmWave carriers, each an entry), 9407 bytes.
        val long = CaCombos.nr(payload("asus_endc_500"))!!
        assertEquals(listOf(500, 100), listOf(long.start, long.count))
        assertEquals(100, long.combos.size)
        assertEquals(12, long.combos.maxOf { it.bands.size })
        assertEquals(12, long.combos.maxOf { it.dlCarriers })
        assertEquals(24, long.combos.maxOf { it.dlStreams })
        assertEquals("5A-66A-66A" + "-n260A".repeat(8), long.combos[0].ordered().notation)
    }

    @Test
    fun aModemThatNamesNoListsTellsThemByTheirBands() {
        val set = CaComboSet.of(listOf(raw(1, 1_000, CaCombos.NR_LOG, "asus_endc_0"), raw(2, 1_001, CaCombos.NR_LOG, "asus_endc_500"), raw(3, 1_002, CaCombos.NR_LOG, "asus_nrca")))!!
        assertEquals(200, set.endc!!.size)
        assertTrue(set.endc!!.all { it.hasLte && it.hasNr })
        assertEquals(listOf("EN-DC" to (200 to 3894)), set.partial.map { it.name to (it.got to it.total) })
        assertEquals(41, set.nrca!!.size)
        assertTrue(set.nrca!!.none { it.hasLte })
        // Nothing in version 8 marks NR-DC, and nothing of this modem's could be it.
        assertNull(set.nrdc)
        assertTrue(set.unknown.isEmpty())
        assertEquals(8, set.nrVersion)
    }

    /**
     * Two packets from a Snapdragon 8 Elite (SM8750): the EN-DC list from record 500 and the NR CA
     * list's last packet.
     */
    @Test
    fun aRealVersion23ListIsRead() {
        val endc = CaCombos.nr(payload("xiaomi15u_endc_500"))!!
        assertEquals(listOf(23, 1552, 500, 100, CaCombos.KIND_ENDC), listOf(endc.version, endc.total, endc.start, endc.count, endc.kind))
        assertEquals(100, endc.combos.size)
        assertTrue(endc.combos.all { it.hasLte && it.hasNr })
        val first = endc.combos[0].ordered()
        assertEquals("1A-7A-20A-n28A-n78A", first.notation)
        assertEquals("20A-n28A", first.uplink)
        assertEquals(listOf(listOf(4), listOf(2), listOf(2), listOf(2), listOf(4)), first.bands.map { it.dlLayers })
        assertEquals(listOf(emptyList(), emptyList(), emptyList(), listOf(30), listOf(100)), first.bands.map { it.dlMhz })
        assertEquals(listOf(emptyList(), emptyList(), emptyList(), listOf(30), emptyList()), first.bands.map { it.ulMhz })
        assertEquals(listOf(emptyList(), emptyList(), listOf(256), listOf(256), emptyList()), first.bands.map { it.ulQam })
        // The next record differs only in UL: n78 instead of n28.
        assertEquals("20A-n78A", endc.combos[1].ordered().uplink)
        assertEquals(setOf(listOf(100), listOf(50), listOf(20), listOf(100, 100)), endc.combos.flatMap { it.bands }.filter { it.nr && it.band == 78 }.map { it.dlMhz }.toSet())
        assertEquals(5, endc.combos.maxOf { it.dlCarriers })
        assertEquals(20, endc.combos.maxOf { it.dlStreams })
        // The version has no spacing.
        assertTrue(endc.combos.flatMap { it.bands }.all { it.scs == 0 })

        val nrca = CaCombos.nr(payload("xiaomi15u_nrca_1500"))!!
        assertEquals(listOf(23, 1555, 1500, 55, CaCombos.KIND_NRCA), listOf(nrca.version, nrca.total, nrca.start, nrca.count, nrca.kind))
        assertEquals(55, nrca.combos.size)
        assertTrue(nrca.combos.none { it.hasLte })
        val two = nrca.combos[0].ordered()
        assertEquals("n66A-n71A", two.notation)
        assertEquals("n71A", two.uplink)
        assertEquals(listOf(listOf(4), listOf(2)), two.bands.map { it.dlLayers })
        assertEquals(listOf(listOf(45), listOf(30)), two.bands.map { it.dlMhz })
        assertEquals(listOf(emptyList(), listOf(30)), two.bands.map { it.ulMhz })
        assertEquals("n66A-n77A-n77A", nrca.combos[1].ordered().notation)
        // Two contiguous carriers: n66 at 40 MHz each, n77 at 100.
        val n66 = nrca.combos.single { it.notation == "n66B" }.bands.single()
        assertEquals(listOf(4, 4), n66.dlLayers)
        assertEquals(listOf(40, 40), n66.dlMhz)
        assertEquals('A', n66.ulClass)
        assertEquals(listOf(40), n66.ulMhz)
        val n77 = nrca.combos.single { it.notation == "n77C" }.bands.single()
        assertEquals(listOf(100, 100), n77.dlMhz)
        assertEquals(listOf(100), n77.ulMhz)

        val set = CaComboSet.of(listOf(raw(1, 1_000, CaCombos.NR_LOG, "xiaomi15u_endc_500"), raw(2, 1_001, CaCombos.NR_LOG, "xiaomi15u_nrca_1500")))!!
        assertEquals(100, set.endc!!.size)
        assertEquals(55, set.nrca!!.size)
        assertTrue(set.unknown.isEmpty())
        assertEquals(23, set.nrVersion)
        assertEquals(listOf("EN-DC" to (100 to 1552), "NR CA" to (55 to 1555)), set.partial.map { it.name to (it.got to it.total) })
    }

    /**
     * Version 24, laid out as 23: two packets from a Snapdragon 8 Elite Gen 5 (SM8850), the EN-DC
     * list's last and the NR CA list from record 500.
     */
    @Test
    fun aRealVersion24ListIsRead() {
        val endc = CaCombos.nr(payload("xiaomi17u_endc_2000"))!!
        assertEquals(listOf(24, 2045, 2000, 45, CaCombos.KIND_ENDC), listOf(endc.version, endc.total, endc.start, endc.count, endc.kind))
        assertEquals(45, endc.combos.size)
        assertTrue(endc.combos.all { it.hasLte && it.hasNr })
        val first = endc.combos[0].ordered()
        assertEquals("1A-3A-8A-n28A-n78A", first.notation)
        assertEquals("1A-n78A", first.uplink)
        assertEquals(listOf(listOf(2), listOf(4), listOf(2), listOf(2), listOf(4)), first.bands.map { it.dlLayers })
        assertEquals(listOf(emptyList(), emptyList(), emptyList(), listOf(30), listOf(100)), first.bands.map { it.dlMhz })
        assertEquals(listOf(emptyList(), emptyList(), emptyList(), emptyList(), listOf(100)), first.bands.map { it.ulMhz })
        assertEquals(listOf(listOf(256), emptyList(), emptyList(), emptyList(), listOf(256)), first.bands.map { it.ulQam })
        // The next one: same bands, four layers on band 1 instead of 3, UL on 3 and n28.
        val second = endc.combos[1].ordered()
        assertEquals("1A-3A-8A-n28A-n78A", second.notation)
        assertEquals("3A-n28A", second.uplink)
        assertEquals(listOf(listOf(4), listOf(2), listOf(2), listOf(2), listOf(4)), second.bands.map { it.dlLayers })
        assertEquals(5, endc.combos.maxOf { it.dlCarriers })
        assertEquals(16, endc.combos.maxOf { it.dlStreams })
        assertTrue(endc.combos.flatMap { it.bands }.all { it.scs == 0 })

        val nrca = CaCombos.nr(payload("xiaomi17u_nrca_500"))!!
        assertEquals(listOf(24, 1201, 500, 100, CaCombos.KIND_NRCA), listOf(nrca.version, nrca.total, nrca.start, nrca.count, nrca.kind))
        assertEquals(100, nrca.combos.size)
        assertTrue(nrca.combos.none { it.hasLte })
        val three = nrca.combos[0].ordered()
        assertEquals("n1A-n28A-n75A", three.notation)
        assertEquals("n28A", three.uplink)
        assertEquals(listOf(listOf(4), listOf(4), listOf(2)), three.bands.map { it.dlLayers })
        assertEquals(listOf(listOf(45), listOf(30), listOf(50)), three.bands.map { it.dlMhz })
        assertEquals(listOf(emptyList(), listOf(30), emptyList()), three.bands.map { it.ulMhz })
        assertEquals("n1A-n28A-n77A-n77A", nrca.combos[2].ordered().notation)
        // Two contiguous n78 carriers, UL on two bands.
        val wide = nrca.combos[15].ordered()
        assertEquals("n1A-n28A-n78C", wide.notation)
        assertEquals("n1A-n28A", wide.uplink)
        assertEquals(listOf(listOf(50), listOf(30), listOf(100, 100)), wide.bands.map { it.dlMhz })
        assertEquals(listOf(listOf(50), listOf(30), emptyList()), wide.bands.map { it.ulMhz })
        assertEquals(listOf(listOf(256), listOf(256), emptyList()), wide.bands.map { it.ulQam })
        // UL Tx switching: record 564 with two transmitters on either band (2T2T), 565 one on n1 and two on n78
        // (2T1T); the one-plus-one combination beside them isn't switched.
        val twoTwo = nrca.combos[64].ordered()
        assertEquals("n1A-n78A", twoTwo.notation)
        assertEquals(listOf(listOf(2), listOf(2)), twoTwo.bands.map { it.ulLayers })
        assertTrue(twoTwo.ulSwitched)
        val oneTwo = nrca.combos[65].ordered()
        assertEquals(listOf(listOf(1), listOf(2)), oneTwo.bands.map { it.ulLayers })
        assertTrue(oneTwo.ulSwitched)
        assertEquals(listOf(64, 65), nrca.combos.indices.filter { nrca.combos[it].ulSwitched })
        assertTrue(nrca.combos.filter { combo -> combo.bands.count { it.ulLayers.isNotEmpty() } >= 2 }.size > 2)
        assertTrue(endc.combos.none { it.ulSwitched })
        val n2 = nrca.combos[80].bands.single()
        assertEquals(listOf("n2", "A", "A"), listOf(n2.name, n2.dlClass.toString(), n2.ulClass.toString()))
        assertEquals(listOf(40), n2.dlMhz)
        assertEquals(5, nrca.combos.maxOf { it.dlCarriers })
        assertEquals(20, nrca.combos.maxOf { it.dlStreams })

        val set = CaComboSet.of(listOf(raw(1, 1_000, CaCombos.NR_LOG, "xiaomi17u_endc_2000"), raw(2, 1_001, CaCombos.NR_LOG, "xiaomi17u_nrca_500")))!!
        assertTrue(set.unknown.isEmpty())
        assertEquals(24, set.nrVersion)
        assertEquals(listOf("EN-DC" to 2045, "NR CA" to 1201), set.partial.map { it.name to it.total })
    }

    @Test
    fun sixReceiveAntennasCarryFourLayers() {
        assertEquals(listOf(4), CaCombos.layers(85))
        assertEquals(listOf(6), CaCombos.antennas(85))
        assertEquals(listOf(4, 4), CaCombos.layers(87))
        assertEquals(listOf(6, 4), CaCombos.antennas(87))
        assertEquals(listOf(4, 4), CaCombos.layers(89))
        assertEquals(listOf(6, 6), CaCombos.antennas(89))
        // Every code for eight carriers or fewer (up to 80) has as many antennas as layers; 81 is one carrier of eight.
        assertTrue((0..80).all { CaCombos.antennas(it).isEmpty() })
        assertEquals(listOf(4), CaCombos.layers(81))
        assertEquals(listOf(8), CaCombos.antennas(81))
        val band = ComboBand(78, true, 'C', listOf(4, 4), null, emptyList(), dlRx = listOf(6, 4))
        assertEquals("4×6+4", band.dlLayersText)
        assertEquals("44", band.copy(dlRx = emptyList()).dlLayersText)
    }

    /**
     * An SM8975's lists (X105), version 26: the EN-DC list's last packet and one NR CA packet,
     * decrypted from its own modem log (the modem writes the log enciphered).
     */
    @Test
    fun aRealVersion26ListIsRead() {
        val endc = CaCombos.nr(payload("motosig27_endc_2600"))!!
        assertEquals(listOf(26, 2648, 2600, 48, CaCombos.KIND_ENDC), listOf(endc.version, endc.total, endc.start, endc.count, endc.kind))
        assertEquals(48, endc.combos.size)
        assertTrue(endc.combos.all { it.hasLte && it.hasNr })
        val first = endc.combos[0]
        assertEquals("38A-n3A", first.notation)
        assertEquals("38A-n3A", first.uplink)
        assertEquals(listOf(listOf(4), listOf(4)), first.bands.map { it.dlLayers })
        assertEquals(listOf(emptyList(), listOf(50)), first.bands.map { it.dlMhz })
        assertEquals(listOf(emptyList(), listOf(50)), first.bands.map { it.ulMhz })
        assertEquals(listOf(listOf(256), listOf(256)), first.bands.map { it.ulQam })
        val n8 = endc.combos[1].bands[1]
        assertEquals(listOf("n8", "2", "35", "20"), listOf(n8.name, n8.dlLayersText, n8.mhzText, n8.ulMhzText))

        val nrca = CaCombos.nr(payload("motosig27_nrca_19100"))!!
        assertEquals(listOf(26, 19267, 19100, 100, CaCombos.KIND_NRCA), listOf(nrca.version, nrca.total, nrca.start, nrca.count, nrca.kind))
        assertEquals(100, nrca.combos.size)
        assertTrue(nrca.combos.none { it.hasLte })
        // Six RX antennas, four layers: n41 with six, n78 with four and n78 with six beside it.
        val six = nrca.combos[0]
        assertEquals(listOf(41, 78, 78), six.bands.map { it.band })
        assertEquals(listOf(listOf(4), listOf(4), listOf(4)), six.bands.map { it.dlLayers })
        assertEquals(listOf(listOf(6), emptyList(), listOf(6)), six.bands.map { it.dlRx })
        assertEquals(listOf("4×6", "4", "4×6"), six.bands.map { it.dlLayersText })
        assertEquals(listOf(listOf(100), listOf(100), listOf(60)), six.bands.map { it.dlMhz })
        assertEquals(listOf(listOf(2), emptyList(), emptyList()), six.bands.map { it.ulLayers })
        assertEquals(12, six.dlStreams)
        // Two n41 carriers with six antennas each (ANTENNA_6_6), and six and four (ANTENNA_6_4).
        val both = nrca.combos[19].bands[0]
        assertEquals(listOf("n41", "C", "4×6+4×6", "100+60"), listOf(both.name, both.dlClass.toString(), both.dlLayersText, both.mhzText))
        assertEquals(listOf(4, 4), both.dlLayers)
        val mixed = nrca.combos[38].bands.single()
        assertEquals(listOf(6, 4), mixed.dlRx)
        assertEquals("4×6+4", mixed.dlLayersText)
        assertEquals(listOf(100, 90), mixed.dlMhz)
        assertEquals(43, nrca.combos.flatMap { it.bands }.count { it.dlRx.isNotEmpty() })
        // n83 is present for UL only.
        val sul = nrca.combos[33]
        assertEquals("n41A", sul.notation)
        assertEquals("n41A-n83A", sul.uplink)
        assertEquals(listOf(30), sul.bands[1].ulMhz)
        // UL Tx switching on four records, read as in version 24.
        assertEquals(listOf(57, 58, 64, 98), nrca.combos.indices.filter { nrca.combos[it].ulSwitched })
        assertEquals("n48A-n66A", nrca.combos[57].uplink)

        val set = CaComboSet.of(listOf(raw(1, 1_000, CaCombos.NR_LOG, "motosig27_endc_2600"), raw(2, 1_001, CaCombos.NR_LOG, "motosig27_nrca_19100")))!!
        assertTrue(set.unknown.isEmpty())
        assertEquals(26, set.nrVersion)
    }

    /**
     * 0xB0CD version 32: two packets of third-party test data (MIT, LICENSE beside the resources). The MIMO fields are
     * per-carrier layers, so a 2 on 41C is two carriers of two.
     */
    @Test
    fun anLteVersion32ListIsRead() {
        val first = CaCombos.lte(payload("samples/0xB0CD-v32"))!!
        assertEquals(32, first.version)
        assertEquals(46, first.combos.size)
        assertTrue(first.last)
        assertEquals("41A-39A", first.combos[0].notation)
        assertEquals("41A", first.combos[0].uplink)
        assertEquals(listOf(listOf(2), listOf(2)), first.combos[0].bands.map { it.dlLayers })
        assertEquals(listOf(listOf(1), emptyList()), first.combos[0].bands.map { it.ulLayers })
        val c = first.combos.first { combo -> combo.bands.any { it.dlClass == 'C' } }.bands.single()
        assertEquals(listOf("41", "C", "C"), listOf(c.name, c.dlClass.toString(), c.ulClass.toString()))
        assertEquals(listOf(2, 2), c.dlLayers)
        assertEquals(listOf(1, 1), c.ulLayers)
        // No modulation in this version.
        assertTrue(first.combos.flatMap { it.bands }.all { it.ulQam.isEmpty() })

        val four = CaCombos.lte(payload("samples/0xB0CD-v32-4rx"))!!
        assertEquals(100, four.combos.size)
        assertEquals("46C-7A-1A", four.combos[0].notation)
        assertEquals(listOf(listOf(2, 2), listOf(2), listOf(2)), four.combos[0].bands.map { it.dlLayers })
        assertEquals(23, four.combos.count { combo -> combo.bands.any { it.dlLayers == listOf(4) } })
        assertEquals(listOf(listOf(2), listOf(4), listOf(2)), four.combos.first { combo -> combo.bands.any { it.dlLayers == listOf(4) } }.bands.map { it.dlLayers })

        val set = CaComboSet.of(listOf(raw(1, 1_000, CaCombos.LTE_LOG, "samples/0xB0CD-v32")))!!
        assertTrue(set.unknown.isEmpty())
        assertEquals(32, set.lteVersion)
    }

    /**
     * 0xB0CD version 24 (a packet of the same test data as [anLteVersion32ListIsRead]): four bytes per band, no MIMO.
     * The carriers are there but not their layers, so no layers, capacity or rate.
     */
    @Test
    fun anLteVersion24ListSaysNoLayers() {
        val part = CaCombos.lte(payload("samples/0xB0CD-v24"))!!
        assertEquals(24, part.version)
        assertEquals(82, part.combos.size)
        val first = part.combos[0]
        assertEquals("41A-41A", first.notation)
        assertEquals("41A", first.uplink)
        assertEquals(listOf(listOf(0), listOf(0)), first.bands.map { it.dlLayers })
        assertFalse(first.layersSaid)
        assertEquals("", first.bands[0].dlLayersText)
        assertEquals("41A-28A", part.combos[1].notation)
        assertEquals("28A", part.combos[1].uplink)
        val c = part.combos[6].bands.single()
        assertEquals(listOf("41", "C", "C", "2", "2"), listOf(c.name, c.dlClass.toString(), c.ulClass.toString(), "${c.dlLayers.size}", "${c.ulLayers.size}"))
        assertEquals("1B", part.combos[81].notation)
        assertEquals("1A", part.combos[81].uplink)
        assertTrue(part.combos.none { it.layersSaid })
        assertEquals(0.0, ComboRate.dlMbps(first), 0.0)
        assertEquals("—", com.efira.app.ui.modem.ComboShareText.streams(first))
        assertEquals("—", com.efira.app.ui.modem.ComboShareText.peak(first))
    }

    /**
     * 0xB0CD packets whose header names a newer version than their records (same test data as
     * [anLteVersion32ListIsRead]): each is read in its records' version and keeps the version the modem wrote.
     */
    @Test
    fun anLteListUnderANewerVersionIsReadInItsOwn() {
        val v40 = CaCombos.lte(payload("samples/0xB0CD-v41fake"))!!
        assertEquals(41, v40.version)
        assertEquals(100, v40.combos.size)
        assertEquals("66A-66A-13A", v40.combos[0].notation)
        assertEquals("66A", v40.combos[0].uplink)
        assertEquals(listOf(listOf(2), listOf(2), listOf(2)), v40.combos[0].bands.map { it.dlLayers })
        assertEquals(listOf(256), v40.combos[0].bands[0].ulQam)
        assertEquals("40A-7A-1A", v40.combos[99].notation)
        assertEquals(listOf(4), v40.combos[99].bands[2].dlLayers)

        // v32 records under a v40 header: exactly the 0xB0CD-v32 list.
        val v32 = CaCombos.lte(payload("samples/0xB0CD-v40fake"))!!
        assertEquals(40, v32.version)
        assertEquals(CaCombos.lte(payload("samples/0xB0CD-v32"))!!.combos, v32.combos)

        val v24 = CaCombos.lte(payload("samples/0xB0CD-v32fake"))!!
        assertEquals(76, v24.combos.size)
        assertEquals("41A-41A", v24.combos[0].notation)
        assertFalse(v24.combos[0].layersSaid)
        assertEquals("1B", v24.combos[75].notation)
        assertEquals("1A", v24.combos[75].uplink)

        // Records of the pre-24 version (two extra bytes each) under 24.
        val older = CaCombos.lte(payload("samples/0xB0CD-v24fake"))!!
        assertEquals(24, older.version)
        assertEquals(10, older.combos.size)
        assertEquals("41C", older.combos[0].notation)
        assertEquals("41A", older.combos[0].uplink)
        assertEquals("3B", older.combos[9].notation)

        // A genuine version 41 packet still reads as 41 (the Snapdragon 888's first).
        assertEquals(41, CaCombos.lte(payload("asus_lte_1"))!!.version)
    }

    /**
     * Versions 6 and 7 encode widths by one of two tables, and a list's codes tell which. The SA lists of the same
     * test data (as [anLteVersion32ListIsRead]) use the one without 10 MHz: every band at its 3GPP maximum (n79 100,
     * n71 20, n66 40, n40 80, n28 30, n12 15). The v7-NSA lists and the X52's use the one with 10 MHz: with the other,
     * their n20 and n5 would be 25 MHz and n28 40, more than those bands allow.
     */
    @Test
    fun versions6And7ReadByTheirOwnWidthTable() {
        assertEquals(CaCombos.OldWidths.WITHOUT_TEN, CaCombos.oldTableOf(payload("samples/0xB826-v7-SA2")))
        assertEquals(CaCombos.OldWidths.WITHOUT_TEN, CaCombos.oldTableOf(payload("samples/0xB826-v6-SA")))
        assertEquals(CaCombos.OldWidths.TEN, CaCombos.oldTableOf(payload("samples/0xB826-v7-NSA")))
        assertEquals(CaCombos.OldWidths.TEN, CaCombos.oldTableOf(payload("samples/0xB826-v7-NSA-invalidBw")))
        assertEquals(CaCombos.OldWidths.TEN, CaCombos.oldTableOf(payload("nr_1")))
        assertEquals(CaCombos.OldWidths.TEN, CaCombos.oldTableOf(payload("nr_2")))
        assertNull(CaCombos.oldTableOf(payload("xiaomi15u_nrca_1500")))

        val sa2 = CaCombos.nr(payload("samples/0xB826-v7-SA2"))!!
        assertEquals(listOf(79, 78, 77, 71, 66, 41, 40, 28, 25, 20, 12, 8, 7, 5, 3, 2, 1), sa2.combos.map { it.bands.single().band })
        assertEquals(
            listOf(100, 100, 100, 20, 40, 100, 80, 30, 20, 20, 15, 20, 20, 20, 30, 20, 40),
            sa2.combos.map { it.bands.single().dlMhz.single() },
        )
        assertEquals(sa2.combos.map { it.bands.single().dlMhz }, sa2.combos.map { it.bands.single().ulMhz })
        // The packet's own codes take precedence over a table set for the list.
        assertEquals(sa2.combos, CaCombos.nr(payload("samples/0xB826-v7-SA2"), CaCombos.OldWidths.TEN)!!.combos)
        val sa6 = CaCombos.nr(payload("samples/0xB826-v6-SA"))!!
        assertEquals(listOf(100, 100, 100, 100, 20, 20), sa6.combos.map { it.bands.single().dlMhz.single() })

        val nsa = CaCombos.nr(payload("samples/0xB826-v7-NSA"))!!
        val widths = nsa.combos.flatMap { it.bands }.filter { it.nr && it.dlMhz.size == 1 }.groupBy { it.band }.mapValues { (_, b) -> b.map { it.dlMhz.single() }.toSet() }
        assertEquals(setOf(20), widths[20])
        assertEquals(setOf(20), widths[5])
        assertEquals(setOf(30), widths[28])
        assertEquals(setOf(100), widths[78])
    }

    /** Version 4 writes the width in MHz (lists of the same test data as [anLteVersion32ListIsRead]), UL too. */
    @Test
    fun version4WidthsAreMegahertz() {
        val sa = CaCombos.nr(payload("samples/0xB826-v4-SA"))!!
        assertEquals(listOf(79, 78, 41), sa.combos.map { it.bands.single().band })
        assertEquals(listOf(listOf(100), listOf(100), listOf(100)), sa.combos.map { it.bands.single().dlMhz })
        assertEquals(listOf(listOf(100), listOf(100), listOf(100)), sa.combos.map { it.bands.single().ulMhz })

        val nsa = CaCombos.nr(payload("samples/0xB826-v4-NSA"))!!
        assertEquals(81, nsa.combos.size)
        val widths = nsa.combos.flatMap { it.bands }.filter { it.nr }.groupBy { it.band }.mapValues { (_, b) -> b.flatMap { it.dlMhz }.toSet() }
        assertEquals(setOf(100), widths[77])
        assertEquals(setOf(100), widths[41])
        assertEquals(setOf(15), widths[12])
        assertEquals(setOf(20), widths[1])
        assertEquals(setOf(20), widths[28])
    }

    /** Versions 4–7 include the spacing (the low 4 bits of their 6-bit field). */
    @Test
    fun versions4To7SayTheSpacing() {
        val sa2 = CaCombos.nr(payload("samples/0xB826-v7-SA2"))!!
        assertEquals(listOf(30, 30, 30, 15, 15, 30, 30, 15, 15, 15, 15, 15, 15, 15, 15, 15, 15), sa2.combos.map { it.bands.single().scs })
        assertEquals(listOf(30, 30, 30), CaCombos.nr(payload("samples/0xB826-v4-SA"))!!.combos.map { it.bands.single().scs })
        // mmWave at 120 kHz; LTE bands none.
        val mm = CaCombos.nr(payload("samples/0xB826-v7-NSA-invalidBw"))!!.combos.flatMap { it.bands }
        assertEquals(setOf(120), mm.filter { it.nr }.map { it.scs }.toSet())
        assertEquals(setOf(0), mm.filter { !it.nr }.map { it.scs }.toSet())
        // The X52's own: n38, n41, n77, n78 at 30.
        assertEquals(setOf(30), CaCombos.nr(payload("nr_1"))!!.combos.flatMap { it.bands }.filter { it.nr }.map { it.scs }.toSet())
    }

    /**
     * MIMO code 81 is one carrier with eight RX antennas (a version 17 list of the same test data as
     * [anLteVersion32ListIsRead]; 85 there is one of six), not nine single-layer carriers.
     */
    @Test
    fun code81IsEightReceiveAntennas() {
        val part = CaCombos.nr(payload("samples/0xB826-v17-SA-6rx8rx"))!!
        assertEquals(38, part.combos.size)
        val eight = listOf(22, 27, 31).map { part.combos[it].bands.single() }
        assertEquals(listOf("n41", "n77", "n78"), eight.map { it.name })
        assertTrue(eight.all { it.dlClass == 'A' && it.dlLayers == listOf(4) && it.dlRx == listOf(8) && it.dlLayersText == "4×8" })
        assertEquals(listOf("n75A", "n78A"), part.combos[25].bands.map { it.name + it.dlClass })
        assertEquals(listOf(8), part.combos[25].bands[1].dlRx)
        assertEquals(listOf(6), part.combos[28].bands.single().dlRx)
        val set = CaComboSet.of(listOf(raw(1, 1_000, CaCombos.NR_LOG, "samples/0xB826-v17-SA-6rx8rx")))!!
        assertEquals(mapOf(6 to listOf("n77", "n78"), 8 to listOf("n41", "n77", "n78")), com.efira.app.ui.modem.ComboShareText.manyRx(set))
    }

    /**
     * Width codes 64 (100 and 50 MHz) and 65 (100 and 80) from versions 17 and 22 on (same test data as
     * [anLteVersion32ListIsRead]): every version 17 row of n78C beside n40A totals 200 MHz.
     */
    @Test
    fun widthCodes64And65OfVersions17And22() {
        val v17 = CaCombos.nr(payload("samples/0xB826-v17-SA"))!!
        fun n78(index: Int) = v17.combos[index].bands.single { it.band == 78 }
        fun n40(index: Int) = v17.combos[index].bands.single { it.band == 40 }
        assertEquals(listOf(100, 50), n78(0).dlMhz)
        assertEquals(listOf(100, 80), n78(7).dlMhz)
        assertEquals(listOf(100), n78(7).ulMhz)
        assertEquals(listOf(100, 50), n78(9).dlMhz)
        // 200 MHz total on every n78C + n40A row.
        assertTrue((0..14).filter { n78(it).dlClass == 'C' }.all { n78(it).dlMhz.sum() + n40(it).dlMhz.single() == 200 })
        val v22 = CaCombos.nr(payload("samples/0xB826-v22-SA"))!!
        assertEquals(listOf(100, 80), v22.combos[82].bands.single().dlMhz)
        assertEquals(listOf(100), v22.combos[82].bands.single().ulMhz)
    }

    /**
     * A version 17 packet's records under another version. 15, 16 and 25 are laid out alike. 18–20 start a record with
     * 19 bytes (the band count at bit 6, the uplink's switching at 13) and take 11 bytes per band: the 47 bits from the
     * NR bit to the widths unchanged, with a 16-bit band group before them (18) or after them (19, 20).
     */
    private fun underVersion(bytes: ByteArray, version: Int): ByteArray {
        val head = bytes.copyOfRange(0, 11).also { it[0] = version.toByte() }
        if (version !in 18..20) return head + bytes.copyOfRange(11, bytes.size)
        fun read(at: Int, width: Int) = (0 until width).sumOf { ((bytes[(at + it) shr 3].toInt() shr ((at + it) and 7)) and 1) shl it }
        val bits = Bits()
        fun copy(at: Int, width: Int) = (0 until width).forEach { bits.put(read(at + it, 1), 1) }
        var at = 11 * 8
        repeat((bytes[8].toInt() and 0xFF) or ((bytes[9].toInt() and 0xFF) shl 8)) {
            val start = bits.size
            val many = read(at + 27, 4)
            bits.put(0x3F, 6)
            bits.put(many, 4)
            bits.put(7, 3)
            copy(at + 34, 2)
            while (bits.size < start + 152) bits.put(1, 1)
            at += 232
            repeat(many) {
                copy(at, 9)
                if (version == 18) bits.put(0x5555, 16)
                copy(at + 9, 47)
                bits.put(if (version == 18) 0xFFFF else 0x5555, 16)
                if (version != 18) bits.put(0xFFFF, 16)
                at += 72
            }
        }
        return head + bits.bytes()
    }

    @Test
    fun versions15To20And25KeepTheSameFields() {
        val unread = setOf(listOf(100, 50), listOf(100, 80))
        for (name in listOf("samples/0xB826-v17-SA", "samples/0xB826-v17-SA-6rx8rx")) {
            val v17 = CaCombos.nr(payload(name))!!
            for (version in listOf(18, 20)) {
                val part = CaCombos.nr(underVersion(payload(name), version))!!
                assertEquals(listOf(version, v17.total, v17.start, v17.count), listOf(part.version, part.total, part.start, part.count))
                assertEquals("version $version of $name", v17.combos, part.combos)
            }
            // Their width tables end before codes 64 and 65.
            val without = v17.combos.map { combo ->
                combo.copy(bands = combo.bands.map { it.copy(dlMhz = it.dlMhz.takeIf { mhz -> mhz !in unread }.orEmpty(), ulMhz = it.ulMhz.takeIf { mhz -> mhz !in unread }.orEmpty()) })
            }
            for (version in listOf(15, 16, 25)) assertEquals("version $version of $name", without, CaCombos.nr(underVersion(payload(name), version))!!.combos)
        }
        val v17 = CaCombos.nr(payload("samples/0xB826-v17-SA"))!!
        assertTrue(v17.combos.any { combo -> combo.bands.any { it.dlMhz in unread } })
        assertEquals(v17.combos, CaCombos.nr(underVersion(payload("samples/0xB826-v17-SA"), 19))!!.combos)
    }

    /** Version 19 numbers the codes for more than four receive antennas on its own way: 84 one carrier of six. */
    @Test
    fun version19HasItsOwnCodesForManyAntennas() {
        assertEquals(listOf(listOf(8), listOf(8, 4), listOf(8, 4, 4), listOf(6), listOf(6, 4), listOf(8, 8)), (81..86).map { CaCombos.antennas(it, 19) })
        assertEquals(listOf(listOf(8), listOf(8, 4), listOf(8, 4, 4), listOf(8, 8), listOf(6), listOf(8, 4)), (81..86).map { CaCombos.antennas(it) })
        assertEquals(listOf(4), CaCombos.layers(84, 19))
        assertEquals(listOf(4, 4), CaCombos.layers(84))
        // The six-antenna rows of a version 17 list (code 85) under version 19: two carriers, six antennas and four.
        val part = CaCombos.nr(underVersion(payload("samples/0xB826-v17-SA-6rx8rx"), 19))!!
        assertEquals(listOf(6, 4), part.combos[28].bands.single().dlRx)
        assertEquals(listOf(4, 4), part.combos[28].bands.single().dlLayers)
    }

    /**
     * Version 21, laid out as 17: two packets from a Snapdragon 7s Gen 3 (SM7635), the EN-DC list from
     * its first record and the NR CA list's last packet.
     */
    @Test
    fun aRealVersion21ListIsRead() {
        val endc = CaCombos.nr(payload("fairphone6_endc_0"))!!
        assertEquals(listOf(21, 461, 0, 100, CaCombos.KIND_ENDC), listOf(endc.version, endc.total, endc.start, endc.count, endc.kind))
        assertEquals(100, endc.combos.size)
        assertTrue(endc.combos.all { it.hasLte && it.hasNr })
        val first = endc.combos[0].ordered()
        assertEquals("1A-1A-3A-n7A", first.notation)
        assertEquals("1A-n7A", first.uplink)
        assertEquals(listOf(listOf(2), listOf(2), listOf(2), listOf(2)), first.bands.map { it.dlLayers })
        assertEquals(listOf(emptyList(), emptyList(), emptyList(), listOf(40)), first.bands.map { it.dlMhz })
        assertEquals(listOf(emptyList(), emptyList(), emptyList(), listOf(40)), first.bands.map { it.ulMhz })
        assertEquals(listOf(listOf(256), emptyList(), emptyList(), listOf(256)), first.bands.map { it.ulQam })
        assertEquals(15, first.bands.last().scs)
        val n28 = endc.combos[2].ordered()
        assertEquals("1A-1A-3A-n28A", n28.notation)
        assertEquals(listOf(listOf(2), listOf(2), listOf(4), listOf(2)), n28.bands.map { it.dlLayers })
        assertEquals(listOf(30), n28.bands.last().dlMhz)
        // LTE bands have no spacing.
        assertTrue(endc.combos.flatMap { it.bands }.filter { !it.nr }.all { it.scs == 0 })
        assertTrue(endc.combos.none { it.ulSwitched })

        val nrca = CaCombos.nr(payload("fairphone6_nrca_900"))!!
        assertEquals(listOf(21, 918, 900, 18, CaCombos.KIND_NRCA), listOf(nrca.version, nrca.total, nrca.start, nrca.count, nrca.kind))
        assertEquals(18, nrca.combos.size)
        assertTrue(nrca.combos.none { it.hasLte })
        val n41 = nrca.combos[0].bands.single()
        assertEquals(listOf("n41", "C", "100+40", "100"), listOf(n41.name, n41.dlClass.toString(), n41.mhzText, n41.ulMhzText))
        assertEquals(listOf(4, 4), n41.dlLayers)
        assertEquals(30, n41.scs)
        // Width codes 65, 64 and 66 are in no table: carrier widths stay unread, but UL ones (90, 80, 70) are read.
        assertEquals(listOf(emptyList<Int>(), emptyList(), emptyList()), (1..3).map { nrca.combos[it].bands.single().dlMhz })
        assertEquals(listOf(listOf(90), listOf(80), listOf(70)), (1..3).map { nrca.combos[it].bands.single().ulMhz })
        val n71 = nrca.combos[6].bands.single()
        assertEquals(listOf(listOf(2), listOf(30), listOf(30)), listOf(n71.dlLayers, n71.dlMhz, n71.ulMhz))
        assertEquals(15, n71.scs)
        // Two separate n78 carriers: the same 140 MHz split 100+40, 90+50, 80+60, 70+70, UL on the first.
        val apart = (8..11).map { nrca.combos[it].ordered() }
        assertTrue(apart.all { it.notation == "n78A-n78A" && it.uplink == "n78A" })
        assertEquals(listOf(100, 40, 90, 50, 80, 60, 70, 70), apart.flatMap { combo -> combo.bands.flatMap { it.dlMhz } })
        assertEquals("n78C", nrca.combos[13].notation)
        assertEquals(listOf(100, 40), nrca.combos[13].bands.single().dlMhz)

        val set = CaComboSet.of(listOf(raw(1, 1_000, CaCombos.NR_LOG, "fairphone6_endc_0"), raw(2, 1_001, CaCombos.NR_LOG, "fairphone6_nrca_900")))!!
        // Two pairs of records (1A-3A-n3A and 1A-7A-n7A, 28–29 and 76–77) differ only in unread bits: one row each.
        assertEquals(endc.combos[28].ordered(), endc.combos[29].ordered())
        assertEquals("1A-3A-n3A", endc.combos[28].ordered().notation)
        assertEquals(98, set.endc!!.size)
        assertEquals(18, set.nrca!!.size)
        assertTrue(set.unknown.isEmpty())
        assertEquals(21, set.nrVersion)
    }

    /**
     * The X105 sends 0xB826 enciphered: the first bytes of one of its packets (SM8975, from its own modem log)
     * look like "0xB826 v792448664". An unknown version yields no list.
     */
    @Test
    fun anEncipheredNrPacketIsNoVersionNotKnown() {
        val hex = "98ce3b2fb82d7f0241e74fe34364bbfffb9f64e89edfe7e8dcbc44549578e7c4387821ef1e7b7996b2edfb4cfe77d653"
        val enciphered = ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        assertFalse(CaCombos.hasNrVersion(enciphered))
        val set = CaComboSet.of(listOf(raw(1, 1_000, CaCombos.LTE_LOG, "lte_1"), QcLogRaw(2, 1_010, 1, CaCombos.NR_LOG, enciphered)))!!
        assertTrue(set.unknown.isEmpty())
        assertTrue(set.raw.none { it.code == CaCombos.NR_LOG })
        // An unknown version is still reported.
        val later = payload("motosig27_nrca_19100").copyOf().also { it[0] = 27 }
        assertTrue(CaCombos.hasNrVersion(later))
        assertEquals(setOf("0xB826 v27"), CaComboSet.of(listOf(QcLogRaw(3, 1_020, 1, CaCombos.NR_LOG, later)))!!.unknown)
    }

    @Test
    fun aPacketCutShortIsForgottenOnceItsPartCameWhole() {
        // What an older helper passed on of the sixth EN-DC packet: its first 8192 bytes.
        val cut = payload("asus_endc_500").copyOf(8192)
        fun cutAt(at: Long) = QcLogRaw(9, at, 1, CaCombos.NR_LOG, cut)
        assertNull(CaCombos.nr(cut))
        assertEquals(listOf(3894, 500, 100), CaCombos.nrHead(cut)!!.let { listOf(it.total, it.start, it.count) })
        // Alone, or beside another part of its report, it is an unread log.
        assertEquals(setOf("0xB826 v8"), CaComboSet.of(listOf(cutAt(1_000)))!!.unknown)
        val beside = CaComboSet.of(listOf(raw(1, 1_000, CaCombos.NR_LOG, "asus_endc_0"), cutAt(1_001)))!!
        assertEquals(setOf("0xB826 v8"), beside.unknown)
        assertEquals(2, beside.raw.size)
        // The next report brings the part whole: nothing is missing any more.
        val whole = CaComboSet.of(listOf(cutAt(1_000), raw(2, 3_000, CaCombos.NR_LOG, "asus_endc_500")))!!
        assertTrue(whole.unknown.isEmpty())
        assertEquals(100, whole.endc!!.size)
        assertEquals(1, whole.raw.size)
        assertEquals(3_000L, whole.at)
        // As in the phone's file: today's lists first, the truncated packet from four days earlier after them.
        val day = 86_400_000L
        val file = CaComboSet.of(listOf(raw(1, 4 * day, CaCombos.NR_LOG, "asus_endc_500"), raw(2, 4 * day, CaCombos.NR_LOG, "asus_nrca"), cutAt(1_000)))!!
        assertTrue(file.unknown.isEmpty())
        assertEquals(2, file.raw.size)
        // Lists read long after it make up for it even when its own part isn't among them.
        assertTrue(CaComboSet.of(listOf(cutAt(1_000), raw(2, 4 * day, CaCombos.NR_LOG, "asus_endc_0")))!!.unknown.isEmpty())
    }

    @Test
    fun anLteLogNotReadIsForgottenOnceTheListWasReadLongAfter() {
        val broken = payload("lte_1").copyOf().also { it[0] = 42; it[3 + 2] = 9 }
        val old = QcLogRaw(0, 5, 1, CaCombos.LTE_LOG, broken)
        // In the same attach it is an unread log…
        assertEquals(setOf("0xB0CD v42"), CaComboSet.of(listOf(old) + attach(at = 1_000L))!!.unknown)
        // …minutes before a list that was read, an attach long over. The NR lists say nothing about an LTE log.
        val later = CaComboSet.of(listOf(old) + attach(at = 200_000L))!!
        assertTrue(later.unknown.isEmpty())
        assertEquals(LTE_SHOWN, later.lte!!.size)
        assertEquals(6, later.raw.size)
        assertEquals(setOf("0xB0CD v42"), CaComboSet.of(listOf(old) + attach(at = 200_000L).drop(3))!!.unknown)
    }

    @Test
    fun aVersion14RecordByHand() {
        // One combination of one band, n78A with four layers and UL of one, worked out bit by bit:
        // band 78 in bits 0–8, NR in 9, class A (1) in 10–14, code 3 in 15–21, class A in 22–26, code 1 in 27–33.
        val header = byteArrayOf(14, 0, 0, 0, 1, 0, 0, 0, 1, 0, 0)
        val record = ByteArray(29).also { it[3] = 0x08 } + byteArrayOf(0x4E, 0x86.toByte(), 0x41, 0x08, 0, 0, 0, 0)
        val combo = CaCombos.nr(header + record)!!.combos.single()
        assertEquals("n78A", combo.notation)
        assertEquals(listOf(4), combo.bands[0].dlLayers)
        assertEquals("n78A", combo.uplink)
        assertEquals(listOf(1), combo.bands[0].ulLayers)
    }
}
