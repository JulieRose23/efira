package com.efira.app.modem.shizuku

import com.efira.app.modem.CellRole
import com.efira.app.modem.NetworkMode
import com.efira.app.modem.RadioCell
import com.efira.app.modem.RadioSnapshot
import com.efira.app.modem.Rat
import com.efira.app.modem.Reading
import com.efira.app.modem.SimRadio
import com.efira.app.modem.SourceKind
import com.efira.app.modem.qc.DiagNrCarrier
import com.efira.app.modem.qc.DiagStats
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ShellRilNrTest {

    @Test
    fun parsesQualcommRilNrPropertiesAcrossSlotsAndUnits() {
        val output = """
            [ril.5ginfo_0.nr_arfcn]: [641760]
            [ril.5ginfo_0.nr_pci]: [748]
            [ril.5ginfo_0.bandwidth]: [100]
            [ril.5ginfo_0.band]: [n78]
            [ril.5ginfo_0.nr_scs]: [1]
            [ril.5ginfo_0.endc_available]: [1]
            [ril.5ginfo_0.restrict_dcnr]: [0]
            [ril.5ginfo_0.r15]: [1]
            [ril.5ginfo_1.nr_arfcn]: [431070]
            [ril.5ginfo_1.nr_pci]: [85]
            [ril.5ginfo_1.bandwidth]: [20000]
            [ril.5ginfo_1.band]: [1]
            [ril.5ginfo_1.nr_scs]: [15]
            [ril.5ginfo_2.nr_arfcn]: [n/a]
            [ril.5ginfo_2.nr_pci]: [2147483647]
            [ril.5ginfo_2.bandwidth]: [0]
            [ril.5ginfo_2.band]: [999]
            [ril.5ginfo_2.nr_scs]: [99]
        """.trimIndent()

        val parsed = ShellRilNr.parse(output)
        assertEquals(setOf(0, 1), parsed.keys)

        val sim0 = parsed[0]!!
        assertEquals(641_760, sim0.arfcn)
        assertEquals(748, sim0.pci)
        assertEquals(78, sim0.band)
        assertEquals(30, sim0.scsKhz)
        assertEquals(true, sim0.endcAvailable)
        assertEquals(false, sim0.restrictDcnr)
        assertEquals(true, sim0.release15)

        val sim1 = parsed[1]!!
        assertEquals(431_070, sim1.arfcn)
        assertEquals(85, sim1.pci)
        assertEquals(1, sim1.band)
        assertEquals(15, sim1.scsKhz)
        assertNull(sim1.endcAvailable)

        assertEquals("RIL 5G: n78 30 kHz, n1 15 kHz", ShellRilNr.describe(parsed))
    }

    @Test
    fun readsTheOnlyRealSampleAndDropsUnprovenFields() {
        // Rooted ASUS with DIAG at the same time: SIM 1's NSA leg PCI 253 on SSB channel 154570, SSB SCS 15 kHz.
        val asus = ShellRilNr.parse(
            """
            [ril.5ginfo_0.nr_arfcn]: [154570]
            [ril.5ginfo_0.nr_pci]: [253]
            [ril.5ginfo_0.nr_scs]: [0]
            [ril.5ginfo_0.band]: [n/a]
            [ril.5ginfo_0.bandwidth]: [n/a]
            [ril.5ginfo_0.endc_available]: [1]
            [ril.5ginfo_0.r15]: [1]
            [ril.5ginfo_0.restrict_dcnr]: [0]
            [ril.5ginfo_1.nr_arfcn]: [n/a]
            [ril.5ginfo_1.nr_pci]: [n/a]
            [ril.5ginfo_1.nr_scs]: [n/a]
            [ril.5ginfo_1.band]: [n/a]
            [ril.5ginfo_1.bandwidth]: [n/a]
            """.trimIndent(),
        )
        assertEquals(setOf(0), asus.keys)
        val slot0 = asus[0]!!
        assertEquals(154_570, slot0.arfcn)
        assertEquals(253, slot0.pci)
        assertEquals(15, slot0.scsKhz)
        assertNull(slot0.band)

        // A band the channel is not in, an FR1 channel with an FR2-only spacing, a width of any form: not read.
        val odd = ShellRilNr.parse(
            """
            [ril.5ginfo_0.nr_arfcn]: [372750]
            [ril.5ginfo_0.nr_pci]: [586]
            [ril.5ginfo_0.band]: [n78]
            [ril.5ginfo_0.nr_scs]: [4]
            [ril.5ginfo_0.bandwidth]: [100]
            """.trimIndent(),
        )[0]!!
        assertNull(odd.band)
        assertNull(odd.scsKhz)

        // n78 (and n77, the other band holding the channel) sends its SSB at 30 kHz only: 15 kHz is not that cell's.
        val n78 = ShellRilNr.parse("[ril.5ginfo_0.nr_arfcn]: [641760]\n[ril.5ginfo_0.nr_scs]: [0]")[0]!!
        assertEquals(641_760, n78.arfcn)
        assertNull(n78.scsKhz)

        // Without a channel there is nothing to check a band against.
        assertNull(ShellRilNr.parse("[ril.5ginfo_0.nr_pci]: [12]\n[ril.5ginfo_0.band]: [n78]")[0]!!.band)
    }

    @Test
    fun enrichesActiveNrNsaAndPromotesMissingOrNeighbourLeg() {
        val info = ShellRilNr.parse(
            """
            [ril.5ginfo_0.nr_arfcn]: [641760]
            [ril.5ginfo_0.nr_pci]: [748]
            [ril.5ginfo_0.bandwidth]: [90]
            [ril.5ginfo_0.band]: [N78]
            [ril.5ginfo_0.nr_scs]: [1]
            """.trimIndent(),
        )

        // Existing NR secondary cell with missing ARFCN/band gets filled; the width stays unknown.
        val partialLeg = RadioCell(Rat.NR, CellRole.SECONDARY, pci = 748, rsrp = -96.0, sinr = 12.0)
        val anchor = RadioCell(Rat.LTE, CellRole.PRIMARY, mcc = "262", mnc = "01", pci = 429, arfcn = 1300, band = 3)
        val reading = readingOf(SimRadio(1, 0, "Test", NetworkMode.NR_NSA, listOf(anchor, partialLeg)))

        val merged = ShellRilNr.mergeInto(reading, info)
        val nr = merged.snapshot.sims.single().secondary.single()
        assertEquals(641_760, nr.arfcn)
        assertEquals(748, nr.pci)
        assertEquals(78, nr.band)
        assertNull(nr.bandwidthKhz)
        assertEquals(-96.0, nr.rsrp!!, 0.01)

        // Connected NSA without any NR secondary cell in getAllCellInfo(): adds the NR leg from RIL properties.
        val missingLeg = readingOf(SimRadio(1, 0, "Test", NetworkMode.NR_NSA, listOf(anchor)))
        val synthesized = ShellRilNr.mergeInto(missingLeg, info)
        val added = synthesized.snapshot.sims.single().secondary.single()
        assertEquals(Rat.NR, added.rat)
        assertEquals(641_760, added.arfcn)
        assertEquals(748, added.pci)
        assertEquals(78, added.band)
        assertNull(added.bandwidthKhz)

        // Without both channel and PCI no leg is added.
        val pciOnly = ShellRilNr.parse("[ril.5ginfo_0.nr_pci]: [748]")
        assertEquals(missingLeg, ShellRilNr.mergeInto(missingLeg, pciOnly))

        // Connected NSA with NR leg only present as a neighbour: promotes it and keeps its signal levels.
        val asNeighbour = RadioCell(Rat.NR, CellRole.NEIGHBOUR, pci = 748, arfcn = 641_760, rsrp = -101.0)
        val promoted = ShellRilNr.mergeInto(readingOf(SimRadio(1, 0, "Test", NetworkMode.NR_NSA, listOf(anchor, asNeighbour))), info)
        val sim = promoted.snapshot.sims.single()
        assertTrue(sim.neighbours.isEmpty())
        assertEquals(RadioCell(Rat.NR, CellRole.SECONDARY, pci = 748, arfcn = 641_760, band = 78, rsrp = -101.0), sim.secondary.single())
    }

    @Test
    fun ignoresStalePropertiesOnPureLteAndMismatchedPci() {
        val info = ShellRilNr.parse(
            """
            [ril.5ginfo_0.nr_arfcn]: [641760]
            [ril.5ginfo_0.nr_pci]: [748]
            [ril.5ginfo_0.bandwidth]: [100]
            [ril.5ginfo_0.band]: [n78]
            """.trimIndent(),
        )

        // Pure LTE: stale RIL 5G properties must not invent a 5G NSA leg.
        val lteOnly = readingOf(SimRadio(1, 0, "Test", NetworkMode.LTE, listOf(RadioCell(Rat.LTE, CellRole.PRIMARY, mcc = "262", mnc = "01", pci = 429, arfcn = 1300))))
        assertEquals(lteOnly, ShellRilNr.mergeInto(lteOnly, info))

        // Active NSA with a different NR PCI: do not overwrite its bandwidth or band.
        val otherPci = RadioCell(Rat.NR, CellRole.SECONDARY, pci = 12, arfcn = 431_070)
        val mismatch = readingOf(SimRadio(1, 0, "Test", NetworkMode.NR_NSA, listOf(RadioCell(Rat.LTE, CellRole.PRIMARY, mcc = "262", mnc = "01", pci = 429, arfcn = 1300), otherPci)))
        assertEquals(mismatch, ShellRilNr.mergeInto(mismatch, info))
    }

    @Test
    fun enrichesExistingDiagNrCarrierWithScsAndBand() {
        val info = ShellRilNr.parse(
            """
            [ril.5ginfo_0.nr_arfcn]: [641760]
            [ril.5ginfo_0.nr_pci]: [748]
            [ril.5ginfo_0.bandwidth]: [90]
            [ril.5ginfo_0.band]: [78]
            [ril.5ginfo_0.nr_scs]: [1]
            """.trimIndent(),
        )
        val saCell = RadioCell(Rat.NR, CellRole.PRIMARY, pci = 748, arfcn = 641_760)
        val diag = DiagStats(
            windowMs = 1_000L,
            carriers = emptyList(),
            nr = listOf(
                DiagNrCarrier(
                    cc = 0, pcell = true, pci = 748, arfcn = 641_760L, dlArfcn = null,
                    band = null, bandwidthMhz = null, scsKhz = null, maxLayers = null,
                    rsrp = -90.0, rsrq = -11.0, sinr = 15.0, cqi = null, ri = null,
                    transportBlocks = 0, mbps = 0.0, ulMbps = null, bler = 2.0, mcs = null,
                    rbs = null, layers = null, modulation = null, rxAntennas = null,
                ),
            ),
        )
        val reading = readingOf(SimRadio(1, 0, "Test", NetworkMode.NR_SA, listOf(saCell), diag = diag))
        val merged = ShellRilNr.mergeInto(reading, info)
        val sim = merged.snapshot.sims.single()
        assertEquals(641_760, sim.primary!!.arfcn)
        assertEquals(78, sim.primary!!.band)
        assertNull(sim.primary!!.bandwidthKhz)
        // Enriches the existing DiagNrCarrier with SCS and band and updates the JSON stats.
        val nrDiag = sim.diag!!.nr.single()
        assertEquals(30, nrDiag.scsKhz)
        assertEquals(78, nrDiag.band)
        assertNull(nrDiag.bandwidthMhz)
        assertTrue(merged.stats[0]!!.contains("\"scs\":30"))
        assertFalse(merged.stats[0]!!.contains("\"scs\":null"))
    }

    private fun readingOf(vararg sims: SimRadio) = Reading.Cells(
        snapshot = RadioSnapshot(SourceKind.SHIZUKU, takenAt = 1_700_000_000_000L, sims = sims.toList()),
    )
}
