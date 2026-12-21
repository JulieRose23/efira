package com.efira.app.modem.mtk

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** "NL1 Physical Configuration" (0x9014): the active DL bandwidth part, and the newest versions. */
class MtkNrConfigTest {
    /** A body of [version] with [values] by field name, then [scells] (each [MtkIcdLayouts] stride long), [raw] bit fields over them. */
    private fun body(version: Int, values: Map<String, Long>, scells: List<Map<String, Long>> = emptyList(), raw: Map<Pair<Int, Int>, Long> = emptyMap()): ByteArray {
        val layout = MtkIcdLayouts.layout(MtkIcdLayouts.NR_CONFIG, version)!!
        val start = layout.records.minOfOrNull { layout.fields.getValue(it).bit } ?: (layout.fields.values.maxOf { it.bit + it.width } + 7) / 8 * 8
        val out = ByteArray((start + scells.size * layout.stride) / 8)
        out[0] = version.toByte()
        fun put(bit: Int, width: Int, value: Long) {
            for (i in 0 until width) if ((value shr i) and 1L == 1L) out[(bit + i) / 8] = (out[(bit + i) / 8].toInt() or (1 shl ((bit + i) % 8))).toByte()
        }
        for ((name, value) in values) layout.fields.getValue(name).let { put(it.bit, it.width, value) }
        scells.forEachIndexed { k, cell -> for ((name, value) in cell) layout.fields.getValue(name).let { put(it.bit + k * layout.stride, it.width, value) } }
        for ((place, value) in raw) put(place.first, place.second, value)
        return out
    }

    @Test
    fun theActivePartIsTheDownlinksNotTheUplinks() {
        // Version 33 keeps the active UL part (from bit 1856) before the DL one (from bit 1952). Here they differ: UL part 2
        // of 52 RBs at 15 kHz, 10 MHz; DL part 1 of 106 RBs at 30 kHz, 40 MHz.
        val config = MtkNr.configs(
            body(
                33,
                mapOf("Physical Cell ID" to 248, "DL NARFCN" to 627264, "DL Frequency Band" to 78, "DL BWP Id" to 1, "DL BWP size" to 106, "DL BWP SCS" to 1, "DL BWP Bandwidth" to 6),
                raw = mapOf((1856 to 3) to 2L, (1868 to 9) to 52L, (1877 to 3) to 0L, (1880 to 5) to 1L),
            ),
        ).single()
        assertEquals(1, config.bwp)
        assertEquals(30, config.scsKhz)
        assertEquals(40, config.bandwidthMhz)
    }

    @Test
    fun versionsAfterThirtyThree() {
        for (version in 34..37) {
            val configs = MtkNr.configs(
                body(
                    version,
                    mapOf(
                        "Physical Cell ID" to 512, "DL NARFCN" to 643334, "DL Frequency Band" to 78, "UL NARFCN" to 643334, "DL BWP Id" to 1, "DL BWP size" to 273,
                        "DL BWP SCS" to 1, "DL BWP Bandwidth" to 11, "DL Carrier Bandwidth" to 11, "Max Rank" to 3, "UL Max Rank" to 1,
                        // 3 650 010 kHz in 5 kHz steps.
                        "DL Center Frequency" to 730_002, "UL Center Frequency" to 730_002,
                    ),
                    listOf(
                        mapOf(
                            "S PCI" to 99, "S NARFCN" to 627264, "S Band" to 78, "S Cell Index" to 1, "S BWP Id" to 1, "S BWP size" to 106, "S BWP SCS" to 1,
                            "S BWP Bandwidth" to 6, "S Max Rank" to 1, "S UL Max Rank" to 0,
                        ),
                    ),
                ),
            )
            assertEquals("v$version", 2, configs.size)
            val (primary, scell) = configs
            assertEquals("v$version", "0 512 643334 78 100 30 4 2 643334 643334 1", primary.let { "${it.carrier} ${it.pci} ${it.arfcn} ${it.band} ${it.bandwidthMhz} ${it.scsKhz} ${it.maxLayers} ${it.ulMaxLayers} ${it.dlMiddle} ${it.ulMiddle} ${it.bwp}" })
            assertEquals("v$version", "1 99 627264 78 40 30 2 1 1", scell.let { "${it.carrier} ${it.pci} ${it.arfcn} ${it.band} ${it.bandwidthMhz} ${it.scsKhz} ${it.maxLayers} ${it.ulMaxLayers} ${it.bwp}" })
        }
    }

    @Test
    fun everyVersionFromSixOn() {
        assertTrue((6..37).all { MtkIcdLayouts.layout(MtkIcdLayouts.NR_CONFIG, it) != null })
    }
}
