package com.efira.app.modem

import com.efira.app.modem.qc.DiagNrCarrier
import com.efira.app.modem.qc.DiagStats
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ValuePoolTest {
    @Test
    fun equalValuesComeBackAsOneInstance() {
        val pool = ValuePool()
        val first = pool.of(-95.5)
        assertSame(first, pool.of(-95.5))
        val list = pool.of(listOf(1L, 2L, 300L))
        assertSame(list, pool.of(mutableListOf(1L, 2L, 300L)))
        assertNull(pool.of<Double>(null))
        // Different boxes of the same number stay apart.
        assertNotSame(pool.of(0.0), pool.of(-0.0))
        assertNotSame(pool.of(1L) as Any, pool.of(1.0) as Any)
    }

    @Test
    fun aFullPoolStartsOver() {
        val pool = ValuePool(most = 3)
        val kept = pool.of(1000.0)
        pool.of(2000.0)
        pool.of(3000.0)
        pool.of(4000.0)
        assertEquals(1, pool.size)
        assertEquals(kept, pool.of(1000.0))
    }

    @Test
    fun anArrayMapEqualsAnyMapWithTheSameEntries() {
        val pool = ValuePool()
        val plain = linkedMapOf(HeldFigure.CQI to 12, HeldFigure.DL_BLER to 0.0, HeldFigure.DL_MODS to listOf(0L, 0L))
        val compact = ArrayMap.of(plain, pool)
        assertEquals(plain, compact)
        assertEquals(compact, plain)
        assertEquals(plain.hashCode(), compact.hashCode())
        assertEquals(12, compact[HeldFigure.CQI])
        assertTrue(HeldFigure.DL_BLER in compact)
        assertNull(compact[HeldFigure.UL_POWER])
        assertEquals(plain.entries.toList(), compact.entries.toList())
        assertEquals(hashMapOf(HeldFigure.DL_BLER to 0.0, HeldFigure.DL_MODS to listOf(0L, 0L), HeldFigure.CQI to 12), compact)
    }

    @Test
    fun aPooledSampleKeepsEveryField() {
        val sample = Sample(
            at = 5_000, cellId = 1234567L, rsrp = -95.0, rsrq = -11.5, sinr = 13.0, rssi = -64.0, s1Rsrp = -99.0, s1Sinr = 7.0, s1Rssi = -70.0,
            pusch = 12.0, down = 85.3, up = 4.2, rbs = 88.0, mods = listOf(1L, 2L, 3L, 4L, 5L), ulMods = listOf(5L, 4L, 3L, 2L, 1L), ranks = listOf(10L, 90L),
            nrDown = 60.0, nrUp = 2.0, nrRsrp = -88.0, nrSinr = 20.0, nrRsrq = -10.5, nrRssi = -60.0, nrPusch = 18.0, rat = Rat.LTE,
            rxDifferences = listOf(-1.5, null), rxQual = 3.0, ta = 300, band = 3, nrBand = 78,
        )
        val pooled = sample.pooled(ValuePool())
        // Declared fields, so a field added to Sample but not to pooled() fails here.
        for (field in Sample::class.java.declaredFields) {
            if (java.lang.reflect.Modifier.isStatic(field.modifiers)) continue
            field.isAccessible = true
            assertNotNull(field.name, field.get(sample))
            assertEquals(field.name, field.get(sample), field.get(pooled))
        }
    }

    @Test
    fun heldFiguresThatRepeatShareOneMap() {
        val quiet = RadioSnapshot(
            SourceKind.QUALCOMM, 0L,
            listOf(SimRadio(subscriptionId = 1, slot = 0, carrier = "x", mode = NetworkMode.NR_SA, cells = emptyList(), diag = DiagStats(1000, emptyList(), listOf(nr(null))))),
        )
        val hold = LinkHold()
        hold.on(sent(10.0))
        val first = hold.on(quiet)!!
        hold.on(sent(11.0))
        hold.on(sent(10.0))
        val again = hold.on(quiet)!!
        assertEquals(first, again)
        assertSame(first.bySim[0], again.bySim[0])
    }

    private fun nr(power: Double?, rbs: Double? = null) = DiagNrCarrier(
        cc = 0, pcell = true, pci = 695, arfcn = 641760, dlArfcn = null, band = 78, bandwidthMhz = 80, scsKhz = 30,
        maxLayers = null, rsrp = null, rsrq = null, sinr = null, cqi = null, ri = null, transportBlocks = 0, mbps = 0.0, ulMbps = rbs?.let { 1.0 },
        bler = null, mcs = null, rbs = null, layers = null, modulation = null, rxAntennas = null, mods = null, dlGrants = null,
        dlPhyMbps = 0.0, dlMacMbps = 0.0, ulRbs = rbs, ulMcs = null, ulModulation = null, ulLayers = null, ulTxMode = null,
        ulPower = if (rbs != null) power else null, ulPucch = null, ulSrs = null, ulBler = null, ulMods = null, ulGrants = null, ulPhyMbps = null,
    )

    private fun sent(power: Double) = RadioSnapshot(
        SourceKind.QUALCOMM, 0L,
        listOf(SimRadio(subscriptionId = 1, slot = 0, carrier = "x", mode = NetworkMode.NR_SA, cells = emptyList(), diag = DiagStats(1000, emptyList(), listOf(nr(power, rbs = 20.0))))),
    )
}
