package com.efira.app.modem

import com.efira.app.modem.qc.DiagCarrier
import com.efira.app.modem.qc.DiagNrCarrier
import com.efira.app.modem.qc.DiagStats
import com.efira.app.modem.qc.NrLayerRates
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

/**
 * Holding carrier figures through quiet windows, as on an SM8850 (X85): vodafone.de SA n78 uplink and
 * Telekom.de SA n1 downlink, seconds without a grant or assignment, then idle after the release. Amounts in the window
 * are 0; link state is held.
 */
class LinkHoldTest {
    private fun nr(
        pci: Int = 695, arfcn: Long = 641760, pcell: Boolean = true, power: Double? = null, pucch: Double? = null, srs: Double? = null,
        bler: Double? = null, rbs: Double? = null, mbps: Double? = null, grants: Double? = null, layers: Double? = null,
        down: Int = 0, dlRbs: Double? = null, rx: Int? = null, ri: Int? = null, cqi: Int? = null,
    ) = DiagNrCarrier(
        cc = if (pcell) 0 else 1, pcell = pcell, pci = pci, arfcn = arfcn, dlArfcn = null, band = 78, bandwidthMhz = 80, scsKhz = 30,
        maxLayers = null, rsrp = null, rsrq = null, sinr = null, cqi = cqi, ri = ri, transportBlocks = down, mbps = down * 0.01, ulMbps = mbps,
        bler = dlRbs?.let { 0.0 }, mcs = dlRbs?.let { 3.4 }, rbs = dlRbs, layers = dlRbs?.let { 2.1 }, modulation = dlRbs?.let { "QPSK" },
        rxAntennas = rx, mods = dlRbs?.let { listOf(67L, 6L, 8L, 0L, 0L) }, dlGrants = dlRbs?.let { down.toDouble() },
        dlPhyMbps = down * 0.01, dlMacMbps = down * 0.01,
        ulRbs = rbs, ulMcs = rbs?.let { 9.0 }, ulModulation = rbs?.let { "16QAM" }, ulLayers = layers, ulTxMode = layers?.let { "SISO" },
        ulPower = power, ulPucch = pucch, ulSrs = srs, ulBler = bler, ulMods = rbs?.let { listOf(0L, 3L, 7L, 0L, 0L) },
        ulGrants = grants, ulPhyMbps = mbps,
    )

    private fun lte(slot: Int = 0, power: Double? = null, bler: Double? = null, rbs: Double? = null, mbps: Double? = null, dlRbs: Double? = null) = DiagCarrier(
        slot = slot, earfcn = 1300, pci = 174, band = 3, bandwidthMhz = 20.0, state = 2, rsrp = null, rsrq = null, sinr = null,
        transportBlocks = 0, mbps = 0.0, ulMbps = mbps, bler = dlRbs?.let { 4.0 }, mcs = dlRbs?.let { 20.0 }, rbs = dlRbs,
        modulation = dlRbs?.let { "64QAM" }, rank = dlRbs?.let { 2 }, transmissionMode = 3, txAntennas = 2, rxAntennas = dlRbs?.let { 4 },
        ulRbs = rbs, ulPower = power, ulBler = bler, mods = dlRbs?.let { listOf(1L, 2L, 30L, 0L, 0L) }, cwMbps = dlRbs?.let { listOf(5.0, 3.0) },
    )

    private fun snapshot(
        vararg nr: DiagNrCarrier, lte: List<DiagCarrier> = emptyList(), slot: Int = 0, diag: Boolean = true, layers: NrLayerRates? = null, apart: Boolean = true,
    ) = RadioSnapshot(SourceKind.QUALCOMM, 0L, listOf(sim(slot, if (diag) DiagStats(1000, lte, nr.toList(), nrLayers = layers, nrRatesByCarrier = apart) else null)))

    private fun sim(slot: Int, diag: DiagStats?) = SimRadio(subscriptionId = slot + 1, slot = slot, carrier = "vodafone.de", mode = NetworkMode.NR_SA, cells = emptyList(), diag = diag)

    private fun shown(snapshot: RadioSnapshot, held: LinkHeld?): DiagStats =
        ResolvedSim(snapshot.sims[0], null, null, emptyList(), emptyList()).withHeld(held).sim.diag!!

    @Test
    fun aQuietSecondUpKeepsTheLinkAndItsAmountsAreZero() {
        val hold = LinkHold()
        // One second with grants, then one without; PUCCH and SRS still measured.
        assertNull(hold.on(snapshot(nr(power = 2.5, pucch = -18.8, srs = 14.6, bler = 3.0, rbs = 4.0, mbps = 0.1, grants = 4.0, layers = 1.0))))
        val quiet = snapshot(nr(pucch = -19.7, srs = 13.6))
        val pcell = shown(quiet, hold.on(quiet)!!).nr.single()
        // Link state: as last seen.
        assertEquals(2.5, pcell.ulPower!!, 0.0)
        assertEquals(23.5, pcell.ulPowerHeadroom!!, 1e-9)
        assertEquals(9.0, pcell.ulMcs!!, 0.0)
        assertEquals("16QAM", pcell.ulModulation)
        assertEquals(1.0, pcell.ulLayers!!, 0.0)
        assertEquals("SISO", pcell.ulTxMode)
        // Throughput per RB from the last grants: 0.1 Mbit/s over 4 grants of 4 RBs.
        assertEquals(6250.0, pcell.ulTpPrb!!, 1e-6)
        // Amounts: zero BLER, RBs, modulations and rates.
        assertEquals(0.0, pcell.ulBler!!, 0.0)
        assertEquals(0.0, pcell.ulRbs!!, 0.0)
        assertEquals(listOf(0L, 0L, 0L, 0L, 0L), pcell.ulMods)
        assertEquals(0.0, pcell.ulMbps!!, 0.0)
        assertEquals(0.0, pcell.ulPhyMbps!!, 0.0)
        assertEquals(0.0, pcell.ulGrants!!, 0.0)
        // The window's own values where present.
        assertEquals(-19.7, pcell.ulPucch!!, 0.0)
        assertEquals(13.6, pcell.ulSrs!!, 0.0)
    }

    @Test
    fun anScellThatWasThePcellHasNoUplinkOfItsOwn() {
        val hold = LinkHold()
        // PCell n28 sending, n3 beside it down only.
        hold.on(snapshot(nr(pci = 117, arfcn = 156510, power = 27.4, pucch = 12.8, srs = 27.8, bler = 3.0, rbs = 15.1, mbps = 0.7, grants = 9.0, rx = 2), nr(pci = 963, arfcn = 372750, pcell = false)))
        // The network swaps them; the window still holds the last of n28's grants as the PCell.
        val swapped = snapshot(nr(pci = 963, arfcn = 372750, power = 26.0, pucch = 11.0), nr(pci = 117, arfcn = 156510, pcell = false, pucch = 12.8, rbs = 4.0, mbps = 0.1))
        val atSwap = hold.on(swapped)!!
        val after = snapshot(nr(pci = 963, arfcn = 372750, power = 25.0, pucch = 11.0), nr(pci = 117, arfcn = 156510, pcell = false))
        val (pcell, scell) = shown(after, hold.on(after) ?: atSwap).nr
        assertEquals(true, pcell.goesUp)
        assertEquals(false, scell.goesUp)
        assertNull(scell.ulPucch)
        assertNull(scell.ulPower)
        assertNull(scell.ulMbps)
        // What it received stays.
        assertEquals(2, scell.rxAntennas)
        // Its own grants as an SCell are held again.
        hold.on(snapshot(nr(pci = 963, arfcn = 372750, pucch = 11.0), nr(pci = 117, arfcn = 156510, pcell = false, power = 20.0, rbs = 4.0, mbps = 0.1)))
        val quiet = snapshot(nr(pci = 963, arfcn = 372750, pucch = 11.0), nr(pci = 117, arfcn = 156510, pcell = false))
        assertEquals(20.0, shown(quiet, hold.on(quiet)!!).nr[1].ulPower!!, 0.0)
    }

    @Test
    fun aQuietSecondDownTheSame() {
        val hold = LinkHold()
        // SIM 2 (n1, PCI 517): 34 assignments, 2 layers, 4 Rx chains; then a second without, CSI report still present.
        hold.on(snapshot(nr(pci = 517, arfcn = 431070, down = 34, dlRbs = 9.4, rx = 4, ri = 2, cqi = 13)))
        val quiet = snapshot(nr(pci = 517, arfcn = 431070, ri = 2, cqi = 15))
        val pcell = shown(quiet, hold.on(quiet)!!).nr.single()
        assertEquals(4, pcell.rxAntennas)
        assertEquals(3.4, pcell.mcs!!, 0.0)
        assertEquals("QPSK", pcell.modulation)
        assertEquals(2.1, pcell.layers!!, 0.0)
        assertEquals(15, pcell.cqi)
        // 0.34 Mbit/s over 34 assignments of 9.4 RBs.
        assertEquals(1063.8, pcell.dlTpPrb!!, 0.1)
        assertEquals(0.0, pcell.bler!!, 0.0)
        assertEquals(0.0, pcell.rbs!!, 0.0)
        assertEquals(listOf(0L, 0L, 0L, 0L, 0L), pcell.mods)
        assertEquals(0.0, pcell.dlGrants!!, 0.0)
        assertEquals(0.0, pcell.dlPhyMbps!!, 0.0)
        // Idle: no CSI report either; the last rank and CQI stay.
        val idle = snapshot(nr(pci = 517, arfcn = 431070))
        val camped = shown(idle, hold.on(idle)!!).nr.single()
        assertEquals(2, camped.ri)
        assertEquals(15, camped.cqi)
        assertEquals(0.0, camped.bler!!, 0.0)
    }

    @Test
    fun theGroupsRatesByLayerAreZeroOnceTheModemGaveThem() {
        val hold = LinkHold()
        // A modem that never counted PDCP / RLC / MAC: no values invented.
        val never = snapshot(nr(pci = 517, arfcn = 431070))
        hold.on(never)
        assertNull(shown(never, hold.on(never)).nrLayers)
        // Every layer counted, then idle with none: each 0.
        hold.on(snapshot(nr(pci = 517, arfcn = 431070, down = 81, dlRbs = 9.2), layers = NrLayerRates(0.3, 0.7, 0.1, 0.1, 0.1, 0.1)))
        val idle = snapshot(nr(pci = 517, arfcn = 431070))
        val layers = shown(idle, hold.on(idle)).nrLayers!!
        assertEquals(listOf(0.0, 0.0, 0.0, 0.0, 0.0, 0.0), listOf(layers.macDown, layers.macUp, layers.rlcDown, layers.rlcUp, layers.pdcpDown, layers.pdcpUp))
        // A window missing one (no PDCP down, as seen on SIM 1): the rest as counted, the missing one 0.
        val some = snapshot(nr(pci = 517, arfcn = 431070), layers = NrLayerRates(0.0, 0.0, 0.0, 0.0, null, 0.0))
        assertEquals(0.0, shown(some, hold.on(some)).nrLayers!!.pdcpDown!!, 0.0)
    }

    @Test
    fun idleAfterTheReleaseIsOneChange() {
        val hold = LinkHold()
        hold.on(snapshot(nr(power = -0.2, pucch = -10.7, srs = 11.9, bler = 0.0, rbs = 4.0, mbps = 0.0, grants = 1.0)))
        // PUCCH and SRS held by the helper for a few seconds, then nothing; the camped cell stays listed.
        val first = hold.on(snapshot(nr(pucch = -10.7, srs = 11.9)))!!
        val idle = hold.on(snapshot(nr()))!!
        assertEquals(-10.7, shown(snapshot(nr()), idle).nr.single().ulPucch!!, 0.0)
        assertEquals(-0.2, shown(snapshot(nr()), idle).nr.single().ulPower!!, 0.0)
        assertNull(first.bySim[0]!!.values.single()[HeldFigure.UL_PUCCH])
        // Further idle seconds change nothing.
        repeat(20) { assertNull(hold.on(snapshot(nr()))) }
        // A new grant has its own figures: nothing to fill.
        assertEquals(LinkHeld.NONE, hold.on(snapshot(nr(power = 14.3, pucch = 1.0, srs = 23.7, bler = 0.6, rbs = 6.4, mbps = 0.4, grants = 5.0, layers = 1.0))))
    }

    @Test
    fun aCellLetGoTakesItsFiguresAlongAndANewCellStartsWithNone() {
        val hold = LinkHold()
        hold.on(snapshot(nr(power = 10.1, bler = 15.2, rbs = 191.1, mbps = 65.9, grants = 397.0), nr(pci = 706, arfcn = 354020, pcell = false, power = 20.9, bler = 8.7, rbs = 84.2, mbps = 82.2, grants = 595.0)))
        // The SCell stays configured but idle: link state held, amounts 0.
        val quiet = snapshot(nr(), nr(pci = 706, arfcn = 354020, pcell = false))
        val scell = shown(quiet, hold.on(quiet)).nr[1]
        assertEquals(20.9, scell.ulPower!!, 0.0)
        assertEquals(0.0, scell.ulBler!!, 0.0)
        assertEquals(true, scell.hasUplink)
        // Released and added back later: nothing held from before.
        hold.on(snapshot(nr()))
        val back = snapshot(nr(), nr(pci = 706, arfcn = 354020, pcell = false))
        assertNull(shown(back, hold.on(back)).nr[1].ulPower)
        // Handover: the old cell's link state is not carried over. Uplink amounts are 0 (the modem counts them); the
        // downlink, never counted on this SIM, stays null.
        val other = snapshot(nr(pci = 12, arfcn = 643296))
        val pcell = shown(other, hold.on(other)).nr.single()
        assertNull(pcell.ulPower)
        assertNull(pcell.ulMcs)
        assertEquals(0.0, pcell.ulBler!!, 0.0)
        assertEquals(0.0, pcell.ulMbps!!, 0.0)
        assertNull(pcell.bler)
    }

    @Test
    fun anScellNotScheduledYetHasZeroBlerOnceTheModemCountsCarriersApart() {
        // An unscheduled SCell gets BLER 0 too: the PCell got data, the newly added SCell nothing.
        val hold = LinkHold()
        val pcellOnly = snapshot(nr(pci = 517, arfcn = 431070, down = 34, dlRbs = 9.4, rx = 4), nr(pci = 711, arfcn = 154570, pcell = false))
        val scell = shown(pcellOnly, hold.on(pcellOnly)).nr[1]
        assertEquals(0.0, scell.bler!!, 0.0)
        assertEquals(0.0, scell.rbs!!, 0.0)
        assertEquals(listOf(0L, 0L, 0L, 0L, 0L), scell.mods)
        assertEquals(0.0, scell.dlGrants!!, 0.0)
        // No link state is invented, and no uplink for a downlink-only carrier.
        assertNull(scell.mcs)
        assertNull(scell.rxAntennas)
        assertNull(scell.ulBler)
        assertEquals(false, scell.hasUplink)
        // A modem counting the group as one (on the PCell): the SCell has no value of its own.
        val group = LinkHold()
        val counted = snapshot(nr(pci = 517, arfcn = 431070, down = 34, dlRbs = 9.4), nr(pci = 711, arfcn = 154570, pcell = false), apart = false)
        assertNull(shown(counted, group.on(counted)).nr[1].bler)
        // Data arrived but without a per-carrier BLER: null, not 0.
        val busy = snapshot(nr(pci = 517, arfcn = 431070, down = 34, dlRbs = 9.4), nr(pci = 711, arfcn = 154570, pcell = false, down = 50))
        assertNull(shown(busy, hold.on(busy)).nr[1].bler)
    }

    @Test
    fun aCarrierWithSrsAloneGetsNoRates() {
        // A downlink SCell with SRS carrier switching but no PUSCH: SRS stays, no uplink rates.
        val hold = LinkHold()
        hold.on(snapshot(nr(), nr(pci = 470, arfcn = 154570, pcell = false, srs = 12.0)))
        val quiet = snapshot(nr(), nr(pci = 470, arfcn = 154570, pcell = false))
        val scell = shown(quiet, hold.on(quiet)).nr[1]
        assertEquals(12.0, scell.ulSrs!!, 0.0)
        assertNull(scell.ulMbps)
        assertNull(scell.ulGrants)
        assertNull(scell.ulBler)
    }

    @Test
    fun aReadingWithoutTheModemsFiguresLetsGoOfNothing() {
        val hold = LinkHold()
        hold.on(snapshot(nr(power = 5.0, rbs = 4.0, mbps = 0.2, grants = 3.0)))
        val held = hold.on(snapshot(nr()))!!
        assertNull(hold.on(snapshot(diag = false)))
        assertNull(hold.on(snapshot(nr())))
        assertEquals(5.0, shown(snapshot(nr()), held).nr.single().ulPower!!, 0.0)
    }

    @Test
    fun anotherSimsFiguresAreNotThisOnes() {
        val hold = LinkHold()
        hold.on(snapshot(nr(power = 5.0, rbs = 4.0, mbps = 0.2), slot = 1))
        val held = hold.on(snapshot(nr(), slot = 1))!!
        val first = snapshot(nr())
        assertSame(first.sims[0].diag, shown(first, held))
    }

    @Test
    fun lteCarriersTooByTheirPlace() {
        val hold = LinkHold()
        hold.on(snapshot(lte = listOf(lte(power = 21.0, bler = 3.0, rbs = 12.0, mbps = 5.0, dlRbs = 40.0))))
        val quiet = snapshot(lte = listOf(lte()))
        val pcell = shown(quiet, hold.on(quiet)).carriers.single()
        assertEquals(21.0, pcell.ulPower!!, 0.0)
        assertEquals(0.0, pcell.ulBler!!, 0.0)
        assertEquals(0.0, pcell.ulMbps!!, 0.0)
        assertEquals(2, pcell.rank)
        assertEquals(4, pcell.rxAntennas)
        assertEquals(20.0, pcell.mcs!!, 0.0)
        assertEquals(0.0, pcell.bler!!, 0.0)
        assertEquals(0.0, pcell.rbs!!, 0.0)
        assertEquals(listOf(0.0, 0.0), pcell.cwMbps)
        // The same cell in an SCell slot is another carrier.
        val moved = snapshot(lte = listOf(lte(slot = 1)))
        assertNull(shown(moved, hold.on(moved)).carriers.single().ulPower)
    }

    @Test
    fun anUplinkCountedWithoutItsBlocksHasNoneOfTheirFigures() {
        val hold = LinkHold()
        val whole = lte(power = 21.0, bler = 3.0, rbs = 12.0, mbps = 5.0).copy(ulMcs = 14.0, ulModulation = "16QAM", ulMods = listOf(0L, 1L, 9L, 0L, 0L))
        hold.on(snapshot(lte = listOf(whole)))
        // The next second's rate is the MAC's: what its blocks were is unknown, neither the last ones nor 0.
        val counted = RadioSnapshot(SourceKind.QUALCOMM, 0L, listOf(sim(0, DiagStats(1000, listOf(lte(mbps = 4.0)), lteUpPartial = true))))
        val partial = shown(counted, hold.on(counted)).carriers.single()
        assertEquals(4.0, partial.ulMbps!!, 0.0)
        assertEquals(21.0, partial.ulPower!!, 0.0)
        assertNull(partial.ulRbs)
        assertNull(partial.ulMods)
        assertNull(partial.ulBler)
        assertNull(partial.ulMcs)
        assertNull(partial.ulModulation)
        // A quiet second after it: nothing sent is 0 again, and the link as it was before the unknown blocks is not told.
        val quiet = snapshot(lte = listOf(lte()))
        val after = shown(quiet, hold.on(quiet)).carriers.single()
        assertEquals(0.0, after.ulRbs!!, 0.0)
        assertEquals(0.0, after.ulBler!!, 0.0)
        assertEquals(0.0, after.ulMbps!!, 0.0)
        assertNull(after.ulMcs)
        assertNull(after.ulModulation)
    }

    @Test
    fun aSourceThatReadsItsSchedulerHasZerosFromTheFirstQuietSecond() {
        // Pixel 9 on Telekom.de 4xCA, quiet from the start: no grant in the whole session, while the modem's scheduler
        // items came every second. The SCell on 1444 has its own uplink, 3749 does not.
        val pcell = lte(power = 12.0)
        val withUp = lte(slot = 1).copy(earfcn = 1444, pci = 386, state = 1, ulConfigured = true)
        val downOnly = lte(slot = 2).copy(earfcn = 3749, pci = 140, state = 1, ulConfigured = false)
        fun quiet(counted: Boolean) = RadioSnapshot(
            SourceKind.SHANNON, 0L,
            listOf(sim(1, DiagStats(1000, listOf(pcell, withUp, downOnly), lteDownCounted = counted, lteDownModsCounted = counted, lteUpCounted = counted, lteUpModsCounted = counted))),
        )
        val hold = LinkHold()
        val told = quiet(true)
        val shown = ResolvedSim(told.sims[0], null, null, emptyList(), emptyList()).withHeld(hold.on(told)).sim.diag!!.carriers
        // Downlink, every carrier: zero BLER, RBs, modulations and rates.
        assertEquals(listOf(0.0, 0.0, 0.0), shown.map { it.bler })
        assertEquals(listOf(0.0, 0.0, 0.0), shown.map { it.rbs })
        assertEquals(List(3) { List(5) { 0L } }, shown.map { it.mods })
        assertEquals(List(3) { listOf(0.0, 0.0) }, shown.map { it.cwMbps })
        // Uplink only where configured: the PCell and the SCell with an uplink.
        assertEquals(listOf(0.0, 0.0, null), shown.map { it.ulBler })
        assertEquals(listOf(0.0, 0.0, null), shown.map { it.ulRbs })
        assertEquals(listOf(0.0, 0.0, null), shown.map { it.ulMbps })
        // Uplink modulations where the helper counts them (v35): all 0.
        assertEquals(listOf(List(5) { 0L }, List(5) { 0L }, null), shown.map { it.ulMods })
        // No link state is invented before the first grant.
        assertNull(shown[0].ulMcs)
        assertNull(shown[0].ulModulation)

        // A text screen (Samsung's service mode) gives the RBs of the PCell only and no rate by carrier: a quiet second
        // makes the PCell's RBs 0, but not an SCell's, and no rate; what the link was like is held.
        fun screen(dlRbs: Double?) = RadioSnapshot(SourceKind.SHIZUKU, 0L, listOf(sim(1, DiagStats(1000, listOf(lte(dlRbs = dlRbs), lte(slot = 1).copy(earfcn = 1444, pci = 386)), ratesMeasured = false))))
        val text = LinkHold()
        text.on(screen(75.0))
        val still = screen(null)
        val held = ResolvedSim(still.sims[0], null, null, emptyList(), emptyList()).withHeld(text.on(still)).sim.diag!!.carriers
        assertEquals(listOf(0.0, null), held.map { it.rbs })
        assertEquals(listOf(null, null), held.map { it.cwMbps })
        assertEquals(listOf(null, null), held.map { it.ulMbps })
        assertEquals(listOf("64QAM", null), held.map { it.modulation })

        // A source that does not report counting: null until the modem gives the figure.
        val untold = quiet(false)
        val plain = ResolvedSim(untold.sims[0], null, null, emptyList(), emptyList()).withHeld(LinkHold().on(untold)).sim.diag!!.carriers
        assertEquals(listOf(null, null, null), plain.map { it.bler })
        assertEquals(listOf(null, null, null), plain.map { it.ulBler })
    }
}
