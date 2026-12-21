package com.efira.app.modem

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

/**
 * Names the band of an NR cell given none, when two bands hold its channel, only from what was said ([withNrBands]):
 * Verizon n261 neighbours never read as n257, and no band is picked by country.
 */
class NrBandsTest {
    private val pcell = RadioCell(rat = Rat.NR, role = CellRole.PRIMARY, mcc = "311", mnc = "480", pci = 522, arfcn = 647328, band = 77)

    private fun named(neighbours: List<RadioCell>, frame: NrFrame? = null, serving: RadioCell = pcell): List<Int?> {
        val sim = SimRadio(1, 0, "Verizon", NetworkMode.NR_SA, listOf(serving) + neighbours)
        val resolved = ResolvedSim(sim, null, ResolvedCell(serving, null), emptyList(), neighbours.map { ResolvedCell(it, null) })
        val after = resolved.withNrBands(frame)
        // The SIM's cells and the resolved ones agree.
        assertEquals(after.sim.neighbours.map { it.band }, after.neighbours.map { it.cell.band })
        return after.neighbours.map { it.cell.band }
    }

    private fun neighbour(arfcn: Int, pci: Int = 955) = RadioCell(rat = Rat.NR, role = CellRole.NEIGHBOUR, pci = pci, arfcn = arfcn)

    /** The SIM's NR carriers after [withPscell]: n77 PCell, three n261 of the secondary group sharing PCI 955. */
    private fun grouped(frame: NrFrame?, scg: Boolean = true, mode: NetworkMode = NetworkMode.NR_SA, serving: RadioCell = pcell): List<com.efira.app.modem.qc.DiagNrCarrier> {
        val nr = listOf("""{"cc":0,"pcell":true,"pci":522,"arfcn":647328,"band":77}""") +
            listOf(2_070_933, 2_074_267, 2_075_934).mapIndexed { index, arfcn -> """{"cc":${index + 1},"pcell":false,"pci":955,"arfcn":$arfcn,"band":261,"scg":$scg}""" }
        val diag = com.efira.app.modem.qc.DiagStats.parse(org.json.JSONObject("""{"ok":true,"ms":1000,"carriers":[],"nr":[${nr.joinToString(",")}]}"""))
        val sim = SimRadio(1, 0, "Verizon", mode, listOf(serving), diag = diag)
        return ResolvedSim(sim, null, ResolvedCell(serving, null), emptyList(), emptyList()).withPscell(frame).sim.diag!!.nr
    }

    /** Which of those [withPscell] marks as the PSCell. */
    private fun pscell(frame: NrFrame?, scg: Boolean = true): List<Boolean> = grouped(frame, scg).map { it.pscell }

    @Test
    fun thePscellIsTheCarrierTheSecondaryGroupsSyncNamed() {
        // The group's carriers share a PCI: the SSB channel picks the PSCell.
        assertEquals(listOf(false, false, true, false), pscell(NrFrame(secondary = NrFrame(pci = 955, ssbArfcn = 2_074_267, nrdc = true))))
        // No SSB channel: the group's first carrier with that PCI.
        assertEquals(listOf(false, true, false, false), pscell(NrFrame(secondary = NrFrame(pci = 955, nrdc = true))))
        // No RRC (anonymized log), another PCI, or no secondary group: none.
        assertEquals(listOf(false, false, false, false), pscell(null))
        assertEquals(listOf(false, false, false, false), pscell(NrFrame(secondary = NrFrame(pci = 896, ssbArfcn = 2_074_267, nrdc = true))))
        // An EN-DC leg left over from before a handover to NR is no secondary NR group.
        assertEquals(listOf(false, false, false, false), pscell(NrFrame(secondary = NrFrame(pci = 955, ssbArfcn = 2_074_267))))
    }

    /**
     * A Shannon helper before v47 kept no record of the secondary group, only its cells' MAC rates by serving-cell index
     * (docomo: n257 PSCell 8, SCells 9…11): its cells are RRC's then, levels those they have as neighbours.
     */
    @Test
    fun aGroupOnlyTheMacCountsIsRrcs() {
        val heard = RadioCell(rat = Rat.NR, role = CellRole.NEIGHBOUR, pci = 848, arfcn = 2_070_015, band = 257, rsrp = -77.5, beam = 29)
        val other = neighbour(640_608, pci = 838)
        val serving = RadioCell(rat = Rat.NR, role = CellRole.PRIMARY, pci = 103, arfcn = 640_608, band = 78)
        val pcellOnly = com.efira.app.modem.qc.DiagStats.parse(
            org.json.JSONObject("""{"ok":true,"ms":1000,"carriers":[],"nr":[{"cc":0,"pcell":true,"pci":103,"arfcn":640608,"band":78}]}"""),
        )
        fun read(frame: NrFrame?, vararg rates: Int): ResolvedSim {
            val diag = pcellOnly.copy(nrUnnamed = rates.map { com.efira.app.modem.qc.NrCellRate(it, it * 10.0, if (it == 8) 5.0 else 0.0) })
            val sim = SimRadio(1, 0, "docomo", NetworkMode.NR_SA, listOf(serving, heard, other), diag = diag)
            return ResolvedSim(sim, null, ResolvedCell(serving, null), emptyList(), listOf(heard, other).map { ResolvedCell(it, null) }).withPscell(frame)
        }
        fun cell(pci: Int, ssb: Long) = NrDuplexing(257, emptyList(), widthMhz = 100, pci = pci, ssbArfcn = ssb)
        val group = NrFrame(
            pci = 850, ssbArfcn = 2_073_327, servCellIndex = 8, pcell = NrDuplexing(257, emptyList(), widthMhz = 100), nrdc = true,
            scells = mapOf(9 to cell(848, 2_070_015), 10 to cell(849, 2_071_671)),
        )
        val sim = read(NrFrame(secondary = group), 8, 9, 10)
        val nr = sim.sim.diag!!.nr
        assertEquals(listOf(103, 850, 848, 849), nr.map { it.pci })
        assertEquals(listOf(false, true, true, true), nr.map { it.scg })
        assertEquals(listOf(false, true, false, false), nr.map { it.pscell })
        assertEquals(listOf(0, 1, 2, 3), nr.map { it.cc })
        assertEquals(listOf(80.0, 90.0, 100.0), nr.drop(1).map { it.mbps })
        assertEquals(listOf(5.0, null, null), nr.drop(1).map { it.ulMbps })
        assertEquals(listOf(null, -77.5, null), nr.drop(1).map { it.rsrp })
        assertEquals(listOf(850, 848, 849), sim.secondary.map { it.cell.pci })
        assertEquals(listOf(100_000, 100_000, 100_000), sim.secondary.map { it.cell.bandwidthKhz })
        assertEquals(listOf(838), sim.neighbours.map { it.cell.pci })
        assertEquals(sim.sim.cells, listOf(sim.primary!!.cell) + sim.secondary.map { it.cell } + sim.neighbours.map { it.cell })
        // Configured but not counted yet, counted but not configured (a released SCell), an EN-DC leg: no group.
        assertEquals(1, read(NrFrame(secondary = group)).sim.diag!!.nr.size)
        assertEquals(1, read(NrFrame(secondary = group), 1).sim.diag!!.nr.size)
        assertEquals(1, read(null, 8, 9, 10).sim.diag!!.nr.size)
        assertEquals(1, read(NrFrame(secondary = group.copy(nrdc = false)), 8, 9, 10).sim.diag!!.nr.size)
    }

    /**
     * Where the modem names only the secondary group's SpCell (MediaTek) or no group, RRC's SCG does: the carriers that
     * are its PSCell and SCells, by PCI and SSB channel.
     */
    @Test
    fun theSecondaryGroupsCarriersAsRrcConfiguredThem() {
        val scg = NrFrame(
            pci = 955, ssbArfcn = 2_074_267, nrdc = true,
            scells = mapOf(1 to NrDuplexing(261, emptyList(), pci = 955, ssbArfcn = 2_070_933)),
        )
        val told = grouped(NrFrame(secondary = scg), scg = false)
        assertEquals(listOf(false, true, true, false), told.map { it.scg })
        assertEquals(listOf(false, false, true, false), told.map { it.pscell })
        // Cells RRC gave no SSB channel: every carrier with their PCI but the PCell.
        val unnamed = grouped(NrFrame(secondary = scg.copy(ssbArfcn = null, scells = mapOf(1 to NrDuplexing(261, emptyList(), pci = 955)))), scg = false)
        assertEquals(listOf(false, true, true, true), unnamed.map { it.scg })
        // Not beside an LTE anchor, nor from an EN-DC leg.
        val anchor = RadioCell(rat = Rat.LTE, role = CellRole.PRIMARY, pci = 101, arfcn = 5230, band = 13)
        assertEquals(listOf(false, false, false, false), grouped(NrFrame(secondary = scg), scg = false, mode = NetworkMode.NR_NSA, serving = anchor).map { it.scg })
        assertEquals(listOf(false, false, false, false), grouped(NrFrame(secondary = scg.copy(nrdc = false)), scg = false).map { it.scg })
    }

    @Test
    fun theBandRrcGaveTheFrequency() {
        val frame = NrFrame(ssbCarriers = mapOf(2_074_267L to SsbCarrier(240, 261)))
        // The band RRC named, unless it does not contain the channel.
        assertEquals(listOf(261), named(listOf(neighbour(2_074_267)), frame))
        assertEquals(listOf<Int?>(null), named(listOf(neighbour(2_074_267)), NrFrame(ssbCarriers = mapOf(2_074_267L to SsbCarrier(240, 260)))))
    }

    @Test
    fun aServingCellsBandOnlyOnItsOwnChannel() {
        // n77 serving (Verizon C-band) on 647328: a neighbour on the same channel is the same carrier, n77.
        assertEquals(listOf(77), named(listOf(neighbour(647_328, 1))))
        // Another 3.5 GHz channel may be another band: none.
        assertEquals(listOf<Int?>(null), named(listOf(neighbour(640_000, 1))))
    }

    @Test
    fun noBandIsPickedByCountryOrUse() {
        // n257/n261, n5 inside n26, n77/n78 in Germany: nothing said, nothing named.
        assertEquals(listOf<Int?>(null), named(listOf(neighbour(2_074_267))))
        assertEquals(listOf<Int?>(null), named(listOf(neighbour(176_910, 7))))
        assertEquals(listOf<Int?>(null), named(listOf(neighbour(641_760, 7)), serving = pcell.copy(mcc = "262", band = 1, arfcn = 431_070)))
        assertEquals(null, neighbour(641_760).bandName)
        // A channel in a single band gets no band here; the channel alone determines it.
        assertEquals(listOf<Int?>(null), named(listOf(neighbour(720_000, 7))))
        assertEquals("n40", neighbour(466_090).bandName)
    }

    /** A serving NR cell QMI named no band for (Qualcomm: the NSA leg on 641760, n77 or n78) beside an LTE anchor. */
    private fun leg(frame: NrFrame?, carrierBand: Int?): Int? {
        val anchor = RadioCell(rat = Rat.LTE, role = CellRole.PRIMARY, mcc = "262", mnc = "01", pci = 429, arfcn = 1300, band = 3)
        val leg = RadioCell(rat = Rat.NR, role = CellRole.SECONDARY, pci = 748, arfcn = 641_760)
        val band = carrierBand?.let { ",\"band\":$it" }.orEmpty()
        val diag = com.efira.app.modem.qc.DiagStats.parse(org.json.JSONObject("""{"ok":true,"ms":1000,"carriers":[],"nr":[{"cc":0,"pcell":null,"pci":748,"arfcn":641760$band}]}"""))
        val sim = SimRadio(1, 0, "Telekom.de", NetworkMode.NR_NSA, listOf(anchor, leg), diag = diag)
        return ResolvedSim(sim, null, ResolvedCell(anchor, null), listOf(ResolvedCell(leg, null)), emptyList()).withNrBands(frame).secondary.single().cell.band
    }

    @Test
    fun aServingCellsBandIsTheModemsOrRrcs() {
        assertEquals(78, leg(null, carrierBand = 78))
        // The SCG's sync (EN-DC): the PSCell's band as RRC configured it.
        assertEquals(78, leg(NrFrame(secondary = NrFrame(pci = 748, ssbArfcn = 641_760, pcell = NrDuplexing(78, emptyList()))), carrierBand = null))
        // Another cell's configuration says nothing of this one.
        assertEquals(null, leg(NrFrame(secondary = NrFrame(pci = 749, ssbArfcn = 641_760, pcell = NrDuplexing(78, emptyList()))), carrierBand = null))
        assertEquals(null, leg(null, carrierBand = null))
    }

    @Test
    fun nothingToNameLeavesTheSimAsItWas() {
        val sim = SimRadio(1, 0, "Verizon", NetworkMode.NR_SA, listOf(pcell))
        val resolved = ResolvedSim(sim, null, ResolvedCell(pcell, null), emptyList(), emptyList())
        assertSame(resolved, resolved.withNrBands(null))
        assertNull(pcell.copy(band = null).band)
    }
    /**
     * Which NR carriers go up after [withNrUplinks]: vodafone.de SA, n78 PCell with n3 and n28 SCells, each with uplink
     * figures (a window holding both SCells' grants as RRC moved the uplink, or held ones).
     */
    private fun up(frame: NrFrame?, n3Sent: Boolean = true): List<Boolean> {
        val sent = """"ul_mbps":0.2,"ul_rbs":20.0,"ul_pwr":24.0"""
        val nr = listOf(
            """{"cc":0,"pcell":true,"pci":625,"arfcn":628800,"band":78,$sent}""",
            """{"cc":1,"pcell":false,"pci":598,"arfcn":372750,"band":3${if (n3Sent) ",$sent" else ""}}""",
            """{"cc":2,"pcell":false,"pci":668,"arfcn":156510,"band":28,$sent}""",
        )
        val diag = com.efira.app.modem.qc.DiagStats.parse(org.json.JSONObject("""{"ok":true,"ms":1000,"carriers":[],"nr":[${nr.joinToString(",")}]}"""))
        val primary = RadioCell(rat = Rat.NR, role = CellRole.PRIMARY, mcc = "262", mnc = "02", pci = 625, arfcn = 628800, band = 78)
        val sim = SimRadio(1, 0, "vodafone.de", NetworkMode.NR_SA, listOf(primary), diag = diag)
        return ResolvedSim(sim, null, ResolvedCell(primary, null), emptyList(), emptyList()).withNrUplinks(frame).sim.diag!!.nr.map { it.goesUp }
    }

    @Test
    fun anScellsUplinkIsTheOneRrcGaveIt() {
        val n3 = NrDuplexing(3, emptyList(), pci = 598, ssbArfcn = 372750)
        val n28 = NrDuplexing(28, emptyList(), pci = 668, ssbArfcn = 156510)
        // RRC moved the uplink to n3: n28's grants from earlier in the window don't list it.
        val toN3 = NrFrame(pci = 625, scells = mapOf(1 to n3.copy(uplink = true), 2 to n28.copy(uplink = false)))
        assertEquals(listOf(true, true, false), up(toN3))
        // Configured but nothing sent yet: listed.
        assertEquals(listOf(true, true, false), up(toN3, n3Sent = false))
        // Another SSB channel under the same PCI is another cell: no word from RRC, so sending decides.
        assertEquals(listOf(true, true, true), up(NrFrame(scells = mapOf(1 to n3.copy(ssbArfcn = 368500, uplink = false)))))
        // No RRC (a log started mid-connection): an SCell goes up if it sent.
        assertEquals(listOf(true, true, true), up(null))
        assertEquals(listOf(true, false, true), up(null, n3Sent = false))
    }

    /**
     * Power headroom of the vodafone.de n78 + n3 + n28 carriers after [withNrMaxPower] and [withNrPowerLimit], each
     * sending at [dbm].
     */
    private fun headroom(bands: CapabilityBands?, dbm: Double = 20.0, frame: NrFrame? = null): List<Double?> {
        val sent = """"ul_mbps":0.2,"ul_rbs":20.0,"ul_pwr":$dbm"""
        val nr = listOf(
            """{"cc":0,"pcell":true,"pci":625,"arfcn":628800,"band":78,$sent}""",
            """{"cc":1,"pcell":false,"pci":598,"arfcn":372750,"band":3,$sent}""",
            """{"cc":2,"pcell":false,"pci":668,"arfcn":156510,"band":28,$sent}""",
        )
        val diag = com.efira.app.modem.qc.DiagStats.parse(org.json.JSONObject("""{"ok":true,"ms":1000,"carriers":[],"nr":[${nr.joinToString(",")}]}"""))
        val primary = RadioCell(rat = Rat.NR, role = CellRole.PRIMARY, mcc = "262", mnc = "02", pci = 625, arfcn = 628800, band = 78)
        val sim = SimRadio(1, 0, "vodafone.de", NetworkMode.NR_SA, listOf(primary), diag = diag)
        return ResolvedSim(sim, null, ResolvedCell(primary, null), emptyList(), emptyList()).withNrMaxPower(bands).withNrPowerLimit(frame).sim.diag!!.nr.map { it.ulPowerHeadroom }
    }

    @Test
    fun headroomIsCountedFromThePhonesMaximumOnTheBand() {
        // No UE Capability: 26 dBm (class 2) on TDD n78, 23 dBm (class 3) on FDD n3 and n28.
        assertEquals(listOf<Double?>(6.0, 3.0, 3.0), headroom(null))
        // Class 3 on n78, class 2 on n3: as the phone said.
        assertEquals(listOf<Double?>(3.0, 6.0, 3.0), headroom(CapabilityBands(nrMaxPower = mapOf(78 to 23.0, 3 to 26.0))))
        // Bands the capability left out keep their own.
        assertEquals(listOf<Double?>(6.0, 3.0, 3.0), headroom(CapabilityBands(nrMaxPower = mapOf(1 to 26.0))))
        // Above the maximum assumed: 0, not below.
        assertEquals(listOf<Double?>(0.0, 0.0, 0.0), headroom(null, dbm = 26.5))
    }

    @Test
    fun theNetworksLimitCapsThePhonesMaximum() {
        val classes = CapabilityBands(nrMaxPower = mapOf(78 to 26.0, 3 to 23.0, 28 to 23.0))
        // vodafone.de: p-Max 26 on the n78 PCell, 23 on the n28 SCell with the uplink, none on n3.
        val cells = NrFrame(
            pci = 625, pcell = NrDuplexing(78, emptyList(), pMax = 26),
            scells = mapOf(1 to NrDuplexing(3, emptyList(), pci = 598, ssbArfcn = 372_750), 2 to NrDuplexing(28, emptyList(), pci = 668, ssbArfcn = 156_510, pMax = 23)),
        )
        assertEquals(listOf<Double?>(6.0, 3.0, 3.0), headroom(classes, frame = cells))
        // The group's p-NR-FR1 of 23 dBm: no more than that on n78 either.
        assertEquals(listOf<Double?>(3.0, 3.0, 3.0), headroom(classes, frame = cells.copy(groupPMax = 23)))
        // A limit above the phone's own changes nothing.
        assertEquals(listOf<Double?>(6.0, 3.0, 3.0), headroom(classes, frame = cells.copy(pcell = NrDuplexing(78, emptyList(), pMax = 33))))
        // An active connected PCell that lifted p-Max to null never resurrects an older SIB1 p-Max.
        val lifted = cells.copy(
            pcell = NrDuplexing(78, emptyList(), pMax = null),
            nrSib1 = mapOf(NrCellId(628_800, 625) to NrDuplexing(78, emptyList(), pMax = 21)),
        )
        assertEquals(listOf<Double?>(6.0, 3.0, 3.0), headroom(classes, frame = lifted))
    }

    /**
     * Carrier and cell widths after [withNrWidths]: O2.de n78 PCell (PCI 408, 60 MHz per the modem) with an n3 SCell
     * (PCI 7, 20 MHz).
     */
    private fun widths(frame: NrFrame?, nci: Long? = null): Pair<List<Int?>, List<Int?>> {
        val nr = listOf(
            """{"cc":0,"pcell":true,"pci":408,"arfcn":636768,"band":78,"bw":60}""",
            """{"cc":1,"pcell":false,"pci":7,"arfcn":367530,"band":3,"bw":20}""",
        )
        val diag = com.efira.app.modem.qc.DiagStats.parse(org.json.JSONObject("""{"ok":true,"ms":1000,"carriers":[],"nr":[${nr.joinToString(",")}]}"""))
        val primary = RadioCell(rat = Rat.NR, role = CellRole.PRIMARY, mcc = "262", mnc = "03", cellId = nci, pci = 408, arfcn = 636768, band = 78, bandwidthKhz = 60_000)
        val scell = RadioCell(rat = Rat.NR, role = CellRole.SECONDARY, pci = 7, arfcn = 367530, band = 3, bandwidthKhz = 20_000)
        val sim = SimRadio(1, 0, "O2", NetworkMode.NR_SA, listOf(primary, scell), diag = diag)
        val after = ResolvedSim(sim, null, ResolvedCell(primary, null), listOf(ResolvedCell(scell, null)), emptyList()).withNrWidths(frame)
        // The resolved cells and the SIM's agree.
        assertEquals(after.sim.cells.first { it.role == CellRole.PRIMARY }.bandwidthKhz, after.primary?.cell?.bandwidthKhz)
        return after.sim.diag!!.nr.map { it.bandwidthMhz } to after.sim.cells.map { it.bandwidthKhz }
    }

    @Test
    fun theCarriersWidthAsRrcGaveIt() {
        val nci = 0x001122334L
        val otherNci = 0x002233445L
        // Unnamed SIB1 matches the PCell only by its own NCI: 70 MHz, not the modem's 60 (initial part).
        val sib1 = NrFrame(nrSib1ByNci = mapOf(nci to NrDuplexing(78, emptyList(), widthMhz = 70)))
        assertEquals(listOf<Int?>(70, 20) to listOf<Int?>(70_000, 20_000), widths(sib1, nci))
        assertEquals(listOf<Int?>(60, 20) to listOf<Int?>(60_000, 20_000), widths(sib1, otherNci))
        assertEquals(listOf<Int?>(60, 20) to listOf<Int?>(60_000, 20_000), widths(sib1, null))
        // SCells match by PCI and SSB channel; the same PCI on another channel is another cell.
        val scell = NrDuplexing(3, emptyList(), widthMhz = 25, pci = 7, ssbArfcn = 367530)
        assertEquals(listOf<Int?>(70, 25) to listOf<Int?>(70_000, 25_000), widths(sib1.copy(scells = mapOf(1 to scell)), nci))
        assertEquals(listOf<Int?>(70, 20) to listOf<Int?>(70_000, 20_000), widths(sib1.copy(scells = mapOf(1 to scell.copy(ssbArfcn = 368500))), nci))
        // SIB1 of another band or of another PCI: the modem's width stays.
        assertEquals(listOf<Int?>(60, 20) to listOf<Int?>(60_000, 20_000), widths(NrFrame(nrSib1ByNci = mapOf(nci to NrDuplexing(28, emptyList(), widthMhz = 10))), nci))
        assertEquals(listOf<Int?>(60, 20) to listOf<Int?>(60_000, 20_000), widths(NrFrame(pci = 409, pcell = NrDuplexing(78, emptyList(), widthMhz = 70))))
        // No RRC, or no width in it: the modem's width.
        assertEquals(listOf<Int?>(60, 20) to listOf<Int?>(60_000, 20_000), widths(null, nci))
        assertEquals(listOf<Int?>(60, 20) to listOf<Int?>(60_000, 20_000), widths(NrFrame(nrSib1ByNci = mapOf(nci to NrDuplexing(78, emptyList()))), nci))
    }

    @Test
    fun nsaLegMarkedPcellNeverReadsMcgSib1OrPcell() {
        val nci = 0x001122334L
        val frame = NrFrame(
            pci = 167, pcell = NrDuplexing(79, emptyList(), widthMhz = 100, pMax = 26),
            nrSib1ByNci = mapOf(nci to NrDuplexing(79, emptyList(), widthMhz = 100, pMax = 26)),
        )
        val diag = com.efira.app.modem.qc.DiagStats.parse(
            org.json.JSONObject("""{"ok":true,"ms":1000,"carriers":[],"nr":[{"cc":0,"pcell":true,"scg":false,"pci":167,"arfcn":700320,"band":79,"bw":80}]}"""),
        )
        val anchor = RadioCell(rat = Rat.LTE, role = CellRole.PRIMARY, cellId = nci, pci = 10, arfcn = 1300, band = 3)
        val leg = RadioCell(rat = Rat.NR, role = CellRole.SECONDARY, cellId = nci, pci = 167, arfcn = 700_320, band = 79, bandwidthKhz = 80_000)
        val sim = SimRadio(1, 0, "Operator", NetworkMode.NR_NSA, listOf(anchor, leg), diag = diag)
        val after = ResolvedSim(sim, null, ResolvedCell(anchor, null), listOf(ResolvedCell(leg, null)), emptyList()).withNrWidths(frame).withNrPowerLimit(frame)
        val carrier = after.sim.diag!!.nr.single()
        assertEquals(80, carrier.bandwidthMhz)
        assertNull(carrier.ulPowerLimit)
    }

    /** The width [withNrWidths] gives an idle n41 PCell (PCI 66 on SSB 505950) the modem gave none, carrier and cell. */
    private fun idleWidth(frame: NrFrame): Pair<Int?, Int?> {
        val diag = com.efira.app.modem.qc.DiagStats.parse(
            org.json.JSONObject("""{"ok":true,"ms":1000,"carriers":[],"nr":[{"cc":0,"pcell":true,"pci":66,"arfcn":505950,"band":41}]}"""),
        )
        val primary = RadioCell(rat = Rat.NR, role = CellRole.PRIMARY, pci = 66, arfcn = 505950, band = 41)
        val sim = SimRadio(1, 0, "Operator", NetworkMode.NR_SA, listOf(primary), diag = diag)
        val after = ResolvedSim(sim, null, ResolvedCell(primary, null), emptyList(), emptyList()).withNrWidths(frame)
        return after.sim.diag!!.nr.single().bandwidthMhz to after.primary?.cell?.bandwidthKhz
    }

    @Test
    fun afterAReselectionOnlyTheCellsOwnSib1GivesItsWidth() {
        // Camped on PCI 686 (SSB 506670, 60 MHz) before; the MIB of the new cell 66 does not take the frame's PCI. Its
        // own SIB1 not read yet: no width, neither the old cell's nor that of another cell on its SSB channel (one n41
        // channel carries 40 and 60 MHz cells).
        val before = NrFrame(
            pci = 686, pcell = NrDuplexing(41, emptyList(), widthMhz = 60),
            nrSib1 = mapOf(NrCellId(506_670, 686) to NrDuplexing(41, emptyList(), widthMhz = 60), NrCellId(505_950, 75) to NrDuplexing(41, emptyList(), widthMhz = 40)),
        )
        assertEquals(null to null, idleWidth(before))
        // Its own SIB1 read: its width.
        val own = before.copy(nrSib1 = before.nrSib1 + (NrCellId(505_950, 66) to NrDuplexing(41, emptyList(), widthMhz = 60)))
        assertEquals(60 to 60_000, idleWidth(own))
    }

    /**
     * Carrier and cell widths after [withNrWidths] where the PCell and its SCell share a PCI: Jio n78, PCell 634080
     * (100 MHz) and SCell 632736 (30 MHz), both PCI 302, as the modem gave them. [pcellNamed]: whether the modem named the
     * PCell (B823); without it the carriers' "pcell" is null.
     */
    private fun samePci(frame: NrFrame, pcellNamed: Boolean = true): Pair<List<Int?>, List<Int?>> {
        val nr = listOf(
            """{"cc":0,"pcell":${if (pcellNamed) true else null},"pci":302,"arfcn":634080,"band":78,"bw":100}""",
            """{"cc":1,"pcell":${if (pcellNamed) false else null},"pci":302,"arfcn":632736,"band":78,"bw":30}""",
        )
        val diag = com.efira.app.modem.qc.DiagStats.parse(org.json.JSONObject("""{"ok":true,"ms":1000,"carriers":[],"nr":[${nr.joinToString(",")}]}"""))
        val primary = RadioCell(rat = Rat.NR, role = CellRole.PRIMARY, mcc = "405", mnc = "862", pci = 302, arfcn = 634080, band = 78, bandwidthKhz = 100_000)
        val scell = RadioCell(rat = Rat.NR, role = CellRole.SECONDARY, pci = 302, arfcn = 632736, band = 78, bandwidthKhz = 30_000)
        val sim = SimRadio(1, 0, "Jio", NetworkMode.NR_SA, listOf(primary, scell), diag = diag)
        val after = ResolvedSim(sim, null, ResolvedCell(primary, null), listOf(ResolvedCell(scell, null)), emptyList()).withNrWidths(frame)
        assertEquals(after.sim.cells.first { it.role == CellRole.SECONDARY }.bandwidthKhz, after.secondary.single().cell.bandwidthKhz)
        return after.sim.diag!!.nr.map { it.bandwidthMhz } to after.sim.cells.map { it.bandwidthKhz }
    }

    @Test
    fun anScellSharingThePcellsPciKeepsItsOwnWidth() {
        val sib1 = NrFrame(pci = 302, pcell = NrDuplexing(78, emptyList(), widthMhz = 100))
        val scell = NrDuplexing(78, emptyList(), widthMhz = 30, pci = 302, ssbArfcn = 632736)
        val both = listOf<Int?>(100, 30) to listOf<Int?>(100_000, 30_000)
        // The SCell's own width from its sCellConfigCommon, not the PCell's from SIB1.
        assertEquals(both, samePci(sib1.copy(scells = mapOf(1 to scell))))
        // Also where the modem named no PCell: the SSB channel tells the cells apart.
        assertEquals(both, samePci(sib1.copy(scells = mapOf(1 to scell)), pcellNamed = false))
        // An SCell configured without an SSB channel is still not the PCell.
        assertEquals(both, samePci(sib1.copy(scells = mapOf(1 to scell.copy(ssbArfcn = null)))))
        // RRC told only the PCell's width: the SCell keeps the modem's.
        assertEquals(both, samePci(sib1))
        assertEquals(listOf<Int?>(90, 30) to listOf<Int?>(90_000, 30_000), samePci(sib1.copy(pcell = NrDuplexing(78, emptyList(), widthMhz = 90))))
    }

    /**
     * Band and width of an NSA leg after [withNrWidths] where the modem gave the carrier no band (Qualcomm without B825:
     * a recording begun with the leg up): n40, PCI 701 on 466090, 20 MHz by its blocks. [cellKhz]: the leg's
     * cell's width as the source gave it.
     */
    private fun leg(carrier: String, frame: NrFrame? = null, cellKhz: Int? = null): Pair<Int?, Int?> {
        val diag = com.efira.app.modem.qc.DiagStats.parse(org.json.JSONObject("""{"ok":true,"ms":1000,"carriers":[],"nr":[$carrier]}"""))
        val pci = diag.nr.single().pci
        val arfcn = diag.nr.single().arfcn.toInt()
        val anchor = RadioCell(rat = Rat.LTE, role = CellRole.PRIMARY, mcc = "250", mnc = "20", pci = 220, arfcn = 3400, band = 7)
        val cell = RadioCell(rat = Rat.NR, role = CellRole.SECONDARY, pci = pci, arfcn = arfcn, bandwidthKhz = cellKhz)
        val sim = SimRadio(1, 0, "t2", NetworkMode.NR_NSA, listOf(anchor, cell), diag = diag)
        val after = ResolvedSim(sim, null, ResolvedCell(anchor, null), listOf(ResolvedCell(cell, null)), emptyList()).withNrWidths(frame)
        return after.sim.diag!!.nr.single().let { it.band to it.bandwidthMhz }
    }

    @Test
    fun aLegWithoutABandGetsTheOnlyBandHoldingItsChannel() {
        // 466090 = 2330.45 MHz: only n40 holds it.
        assertEquals(40 to 20, leg("""{"cc":0,"pcell":null,"pci":701,"arfcn":466090,"bw":20}"""))
        // A configured carrier the helper gave band 0.
        assertEquals(40 to 20, leg("""{"cc":0,"pcell":null,"pci":701,"arfcn":466090,"band":0,"bw":20}"""))
        // The modem's band stays.
        assertEquals(40 to 20, leg("""{"cc":0,"pcell":null,"pci":701,"arfcn":466090,"band":40,"bw":20}"""))
    }

    @Test
    fun aChannelTwoBandsHoldGetsOnlyTheBandRrcGaveIt() {
        // 645024 = 3675.36 MHz, held by n77, n78 and n48: no band is guessed.
        val carrier = """{"cc":0,"pcell":null,"pci":511,"arfcn":645024,"bw":70}"""
        assertEquals(null to 70, leg(carrier))
        // RRC named the frequency's band (LTE MeasObjectNR-r15, the SCG's configuration).
        assertEquals(78 to 70, leg(carrier, NrFrame(ssbCarriers = mapOf(645_024L to SsbCarrier(30, 78)))))
        // A band that does not hold the channel is not taken.
        assertEquals(null to 70, leg(carrier, NrFrame(ssbCarriers = mapOf(645_024L to SsbCarrier(30, 41)))))
    }

    @Test
    fun aLegWithoutAWidthTakesItsCellsWidth() {
        assertEquals(40 to 20, leg("""{"cc":0,"pcell":null,"pci":701,"arfcn":466090}""", cellKhz = 20_000))
        // No cell width either: none.
        assertEquals(40 to null, leg("""{"cc":0,"pcell":null,"pci":701,"arfcn":466090}"""))
        // RRC's width beats the cell's.
        val frame = NrFrame(secondary = NrFrame(pci = 701, ssbArfcn = 466_090, pcell = NrDuplexing(40, emptyList(), widthMhz = 30)))
        assertEquals(40 to 30, leg("""{"cc":0,"pcell":null,"pci":701,"arfcn":466090}""", frame, cellKhz = 20_000))
    }

    @Test
    fun nothingToFillInLeavesTheSimAsItIs() {
        val diag = com.efira.app.modem.qc.DiagStats.parse(
            org.json.JSONObject("""{"ok":true,"ms":1000,"carriers":[],"nr":[{"cc":0,"pcell":null,"pci":701,"arfcn":466090,"band":40,"bw":20}]}"""),
        )
        val resolved = ResolvedSim(SimRadio(1, 0, "t2", NetworkMode.NR_NSA, emptyList(), diag = diag), null, null, emptyList(), emptyList())
        assertSame(resolved, resolved.withNrWidths(null))
    }

    @Test
    fun noneModeReadingStillUsesMcgScellsAndOwnNamedSib1() {
        val frame = NrFrame(
            scells = mapOf(1 to NrDuplexing(1, emptyList(), widthMhz = 20, pci = 555, ssbArfcn = 431_070L, pMax = 23, ulInfo = false)),
            nrSib1 = mapOf(NrCellId(372_750L, 444) to NrDuplexing(3, emptyList(), widthMhz = 20, pci = 444, ssbArfcn = 372_750L, pMax = 23)),
        )
        val diag = com.efira.app.modem.qc.DiagStats.parse(
            org.json.JSONObject("""{"ok":true,"ms":1000,"carriers":[],"nr":[{"cc":0,"pcell":true,"pci":444,"arfcn":372750,"band":3,"bw":20},{"cc":1,"pcell":null,"pci":555,"arfcn":431070,"band":1}]}"""),
        )
        val noneSim = ResolvedSim(SimRadio(1, 0, "Net", NetworkMode.NONE, emptyList(), diag = diag), null, null, emptyList(), emptyList())
            .withNrWidths(frame).withNrPowerLimit(frame)
        val noneNr = noneSim.sim.diag!!.nr
        assertEquals(23.0, noneNr[0].ulPowerLimit)
        assertEquals(20, noneNr[1].bandwidthMhz)
        assertEquals(23.0, noneNr[1].ulPowerLimit)

        // In NR_NSA without an LTE primary cell, MCG SCells and SA SIB1 must still stay blocked.
        val nsaSim = ResolvedSim(SimRadio(1, 0, "Net", NetworkMode.NR_NSA, emptyList(), diag = diag), null, null, emptyList(), emptyList())
            .withNrWidths(frame).withNrPowerLimit(frame)
        val nsaNr = nsaSim.sim.diag!!.nr
        assertNull(nsaNr[0].ulPowerLimit)
        assertNull(nsaNr[1].bandwidthMhz)
        assertNull(nsaNr[1].ulPowerLimit)
    }
}
