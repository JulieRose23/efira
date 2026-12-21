package com.efira.app.modem

import com.efira.app.modem.asn1.AsnNode
import com.efira.app.modem.asn1.MessageDecoder
import com.efira.app.modem.mtk.MtkSignal
import com.efira.app.modem.qc.L3Layer
import com.efira.app.modem.qc.L3Message
import com.efira.app.modem.qc.QcLogRaw
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * NR serving-cell frame structure from a Pixel 9's real messages (vodafone.de SA): the n28 PCell's MIB and SIB1, the
 * reconfiguration adding n3 and n78 SCells, and one changing them. SSB offset 6; n78 pattern 2.5 ms, 3 / 1, 10 / 2.
 */
class NrFrameTest {
    private val decoder = MessageDecoder { File("src/main/assets", it).inputStream() }

    private fun hex(text: String) = ByteArray(text.length / 2) { text.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    private fun message(name: String, channel: String, hex: String, pci: Int? = null, arfcn: Int? = null) =
        L3Message(1, 0, 1, L3Layer.NR_RRC, false, channel, name, null, pci, arfcn, hex(hex), "$channel-Message")

    private val mib = message("MIB", "BCCH-BCH", "6c6855c0")
    private val sib1 = message(
        "SIB1", "BCCH-DL-SCH",
        "7c80160209310080303e401a05034f00804c30010806086a45040d8068000019b1b648afc29dc1004000088a0dc8075a00004450004020d821140bc652b924762d" +
            "0f84388037881b08d46000000cf571b648b404c11633351b69c00de271893712a6c05f06a19b2105394dcc5000000000000000000000000000000000000" +
            "00000000000000000000000000000",
    )
    private val added = message(
        "RRC Reconfiguration", "DL-DCCH",
        javaClass.getResourceAsStream("/modem/frame/vodafone_sa_scells_reconfiguration.hex")!!.bufferedReader().readText().trim(),
    )
    private val changed = message("RRC Reconfiguration", "DL-DCCH", "020c0060200804022024890070700000")

    @Test
    fun anFddPcellWithATddScell() {
        val tracker = NrFrameTracker(decoder::decode)
        assertFalse(tracker.on(mib))
        assertTrue(tracker.on(sib1))
        var frame = tracker.snapshot().getValue(0)
        val nci = frame.nrSib1ByNci.keys.single()
        val cell = RadioCell(rat = Rat.NR, role = CellRole.PRIMARY, cellId = nci, pci = 10, arfcn = 156_510, band = 28)
        assertNull(frame.pci)
        assertEquals(6, frame.ssbOffsetOf(cell))
        assertNull(frame.ssbOffsetOf(cell.copy(cellId = null)))
        assertNull(frame.ssbOffsetOf(cell.copy(cellId = 0x009999999L)))
        assertEquals(NrDuplexing(28, emptyList(), widthMhz = 10, pMax = 23, ssbOffset = 6), frame.nrSib1ByNci[nci])

        assertTrue(tracker.on(added))
        frame = tracker.snapshot().getValue(0)
        assertEquals(NrDuplexing(3, emptyList(), widthMhz = 25, pci = 586, ssbArfcn = 372_750, uplink = false), frame.scells[1])
        assertEquals(NrDuplexing(78, listOf(TddPattern(2.5, 3, 10, 1, 2)), widthMhz = 80, pci = 386, ssbArfcn = 631_968, uplink = false), frame.scells[2])
        // No handover: the SIB1 cache and its paired MIB offset stay.
        assertEquals(6, frame.ssbOffsetOf(cell))
        assertEquals(28, frame.nrSib1ByNci[nci]?.band)
        assertEquals(23, frame.groupPMax)

        // SCells changed without their common part keep it.
        assertFalse(tracker.on(changed))

        assertTrue(tracker.on(L3Message(2, 0, 1, L3Layer.NR_RRC, false, "DL-DCCH", "RRC Release", null, null, null, ByteArray(0))))
        frame = tracker.snapshot().getValue(0)
        assertTrue(frame.scells.isEmpty())
        assertEquals(6, frame.ssbOffsetOf(cell))
        assertNull(frame.groupPMax)
    }

    /**
     * p-NR-FR1 is Need R: vodafone.de's handover to n78 carries a physicalCellGroupConfig without it,
     * lifting the 23 dBm an earlier SCell addition set. Cells keep their own p-Max: 26 dBm on the n78 PCell,
     * 23 on whichever SCell has the uplink, none on the other.
     */
    @Test
    fun powerLimitsOfTheGroupAndItsCells() {
        val tracker = NrFrameTracker(decoder::decode)
        assertTrue(tracker.on(added))
        assertEquals(23, tracker.snapshot().getValue(0).groupPMax)
        assertTrue(tracker.on(message("RRC Reconfiguration", "DL-DCCH", resource("vodafone_sa_uplink_n28"), pci = 668)))
        var frame = tracker.snapshot().getValue(0)
        assertNull(frame.groupPMax)
        assertEquals(26, frame.pcell?.pMax)
        assertEquals(mapOf(1 to null, 2 to 23), frame.scells.mapValues { (_, cell) -> cell.pMax })
        assertTrue(tracker.on(message("RRC Reconfiguration", "DL-DCCH", resource("vodafone_sa_uplink_n3"), pci = 625)))
        frame = tracker.snapshot().getValue(0)
        assertEquals(mapOf(1 to 23, 2 to null), frame.scells.mapValues { (_, cell) -> cell.pMax })
        assertEquals(26, frame.pcell?.pMax)
    }

    /**
     * vodafone.de SA on an SM8975, real messages: a handover to the n78 PCell (PCI 625) re-adds the n3 (PCI
     * 598) and n28 (PCI 668) SCells with the uplink on n28; four seconds later a reconfiguration releases both and adds
     * them again with the uplink on n3.
     */
    @Test
    fun theUplinkMovesBetweenScells() {
        val tracker = NrFrameTracker(decoder::decode)
        assertTrue(tracker.on(message("RRC Reconfiguration", "DL-DCCH", resource("vodafone_sa_uplink_n28"), pci = 668)))
        var frame = tracker.snapshot().getValue(0)
        assertEquals(625, frame.pci)
        assertEquals(mapOf(1 to (598 to false), 2 to (668 to true)), frame.scells.mapValues { (_, cell) -> cell.pci to cell.uplink })

        assertTrue(tracker.on(message("RRC Reconfiguration", "DL-DCCH", resource("vodafone_sa_uplink_n3"), pci = 625)))
        frame = tracker.snapshot().getValue(0)
        assertEquals(mapOf(1 to (598 to true), 2 to (668 to false)), frame.scells.mapValues { (_, cell) -> cell.pci to cell.uplink })
        assertEquals(156_510L, frame.scells[2]?.ssbArfcn)
    }

    private fun lte(name: String, hex: String, channel: String = "DL-DCCH") =
        L3Message(3, 0, 1, L3Layer.LTE_RRC, false, channel, name, null, null, null, hex(hex), "$channel-Message")

    private fun resource(name: String) = javaClass.getResourceAsStream("/modem/frame/$name.hex")!!.bufferedReader().readText().trim()

    /**
     * NSA on the same Pixel 9 (vodafone.de): the B1 anchor's reconfiguration adds the n78 PSCell (PCI 386,
     * servCellIndex 16) with its pattern, a handover adds the leg's n28 and n3 SCells, and LTE's release ends the leg.
     * The anchor's SIB2 has upperLayerIndication set.
     */
    @Test
    fun theNrLegBesideLte() {
        val tracker = NrFrameTracker(decoder::decode)
        assertFalse(tracker.on(mib))
        assertTrue(tracker.on(sib1))

        val sib2 = "00825c31186fe2146036079662d0000a01b4c6772cb550220300a77635eec60c2421018001880e841bffe16a3761e0282774bf24" +
            "000000000000000000"
        assertTrue(tracker.on(lte("System Information", sib2, "BCCH-DL-SCH")))
        assertEquals(true, tracker.snapshot().getValue(0).upperLayer)

        assertTrue(tracker.on(lte("RRC Connection Reconfiguration", resource("vodafone_nsa_leg_added"))))
        var frame = tracker.snapshot().getValue(0)
        assertEquals(
            NrFrame(
                pci = 386, pcell = NrDuplexing(78, listOf(TddPattern(2.5, 3, 10, 1, 2)), widthMhz = 80, pMax = 26), group = 1, servCellIndex = 16,
                ssbArfcn = 631_968, groupPMax = 23,
            ),
            frame.secondary,
        )
        // The SA SIB1 cache belongs to another cell group: it stays.
        assertEquals(6, frame.nrSib1ByNci.values.single().ssbOffset)
        assertEquals(28, frame.nrSib1ByNci.values.single().band)

        assertTrue(tracker.on(lte("RRC Connection Reconfiguration", resource("vodafone_nsa_handover_scells"))))
        frame = tracker.snapshot().getValue(0)
        assertEquals(
            mapOf(17 to NrDuplexing(28, emptyList(), 10, 424, 156_510, uplink = false), 18 to NrDuplexing(3, emptyList(), 25, 586, 372_750, uplink = false)),
            frame.secondary?.scells,
        )
        assertEquals(386, frame.secondary?.pci)
        assertNull(frame.secondary?.ssbOffset)

        assertTrue(tracker.on(lte("RRC Connection Release", "")))
        frame = tracker.snapshot().getValue(0)
        assertNull(frame.secondary)
        assertEquals(28, frame.nrSib1ByNci.values.single().band)
        // The SIB2 flag belongs to the cell and stays.
        assertEquals(true, frame.upperLayer)

        // An NR RRC Setup (SA connection) clears the NSA leg.
        assertTrue(tracker.on(lte("RRC Connection Reconfiguration", resource("vodafone_nsa_leg_added"))))
        val setup = "204020c6e4b80160021ef5f90020cbd800f84460820d380841ac597024981950011ff000000000371ed8ee1002000044506e2882000248ac8408096406a" +
            "006a1c108a05e3295c923b1687c0266220920320320090900301c8804184671c88a4d052682100182158c49b8953ffd463294f5021158000980"
        assertTrue(tracker.on(message("RRC Setup", "DL-CCCH", setup)))
        assertNull(tracker.snapshot().getValue(0).secondary)
    }

    /**
     * NR-DC on SA: the SCG comes in nr-SCG of an NR reconfiguration's mrdc-SecondaryCellGroupConfig, its PSCell
     * named by the group's sync. No real capture exists (the Verizon log is anonymized, its SCG zeroed), so the
     * vodafone.de leg's NR reconfiguration (n78 PSCell, PCI 386, SSB 631968, cellGroupId 1) was extracted bit for bit
     * from the LTE one and wrapped by hand in that IE (UPER, 38.331 RRCReconfiguration-v1560-IEs), plus its release.
     */
    @Test
    fun nrDcsSecondaryGroupOnNrAlone() {
        val tracker = NrFrameTracker(decoder::decode)
        val added = message("RRC Reconfiguration", "DL-DCCH", resource("nrdc_scg_added"), pci = 522)
        assertTrue(tracker.on(added))
        var group = tracker.snapshot().getValue(0).secondary
        assertEquals(386, group?.pci)
        assertEquals(631_968L, group?.ssbArfcn)
        assertEquals(1, group?.group)
        // NR-DC's, not an EN-DC leg.
        assertEquals(true, group?.nrdc)
        assertEquals(78, group?.pcell?.band)
        assertEquals(26, group?.pcell?.pMax)
        assertEquals(23, group?.groupPMax)

        assertTrue(tracker.on(message("RRC Reconfiguration", "DL-DCCH", "00080b00")))
        assertNull(tracker.snapshot().getValue(0).secondary)

        // An EN-DC leg left over from LTE (a handover to NR is not read) is not built upon.
        val stale = NrFrameTracker(decoder::decode)
        assertTrue(stale.on(mediatek(resource("telekom_mtk_nsa_leg_added"))))
        assertEquals(false, stale.snapshot().getValue(0).secondary?.nrdc)
        assertTrue(stale.on(added))
        assertEquals(true to 386, stale.snapshot().getValue(0).secondary.let { it?.nrdc to it?.pci })

        // RRC Release ends it too.
        assertTrue(tracker.on(added))
        assertTrue(tracker.on(L3Message(2, 0, 1, L3Layer.NR_RRC, false, "DL-DCCH", "RRC Release", null, null, null, ByteArray(0))))
        group = tracker.snapshot().getValue(0).secondary
        assertNull(group)
    }

    /**
     * A handover with fullConfig and no word of the SCG ends NR-DC (docomo, n78 + n257: the modem dropped the group in
     * the same moment); one inside the SCG's own reconfiguration resets only that group's SCells.
     */
    @Test
    fun aFullConfigurationEndsNrDc() {
        fun scell(index: Int, pci: Int) = node("sCellToAddModList", node("[0]", leaf("sCellIndex", "$index"), node("sCellConfigCommon", leaf("physCellId", "$pci"))))
        fun sync(pci: Int) = node("spCellConfig", node("reconfigurationWithSync", node("spCellConfigCommon", leaf("physCellId", "$pci"))))
        fun scg(vararg inside: AsnNode) = node(
            "mrdc-SecondaryCellGroupConfig", node("setup", node("mrdc-SecondaryCellGroup", node("nr-SCG", node("rrcReconfiguration", *inside)))),
        )
        var tree = node("rrcReconfiguration")
        var number = 0L
        val tracker = NrFrameTracker { tree }
        fun on(vararg parts: AsnNode): NrFrame {
            tree = node("rrcReconfiguration", *parts)
            tracker.on(L3Message(++number, 0, 1, L3Layer.NR_RRC, false, "DL-DCCH", "RRC Reconfiguration", null, null, null, ByteArray(0)))
            return tracker.snapshot().getValue(0)
        }
        on(node("masterCellGroup", sync(103), scell(1, 32)))
        var frame = on(scg(node("secondaryCellGroup", sync(850), scell(9, 848))))
        assertEquals(850 to setOf(9), frame.secondary?.pci to frame.secondary?.scells?.keys)
        frame = on(node("masterCellGroup"), scg(node("secondaryCellGroup", sync(849), scell(10, 850)), leaf("fullConfig", "true")))
        assertEquals(setOf(1), frame.scells.keys)
        assertEquals(849 to setOf(10), frame.secondary?.pci to frame.secondary?.scells?.keys)
        frame = on(node("masterCellGroup", sync(838)), leaf("fullConfig", "true"))
        assertEquals(838, frame.pci)
        assertTrue(frame.scells.isEmpty())
        assertNull(frame.secondary)
    }

    /** A MediaTek OTA record (helper payload, MtkSignal.OTA) as the app reads it. */
    private fun mediatek(hex: String) = MtkSignal.log(QcLogRaw(1, 0, 1, MtkSignal.OTA, hex(hex))) as L3Message

    /**
     * The same on MediaTek (Dimensity 8400 with root, Telekom.de mdlog): the LTE handover adding the leg with an n3
     * PSCell (PCI 598, servCellIndex 7), the PSCell's change to n78 (PCI 625) with its pattern; the B20 anchor's SIB2
     * allows NR, a later B28 cell's SIB2 has no indication.
     */
    @Test
    fun theNrLegOnMediatek() {
        val tracker = NrFrameTracker(decoder::decode)
        assertTrue(tracker.on(mediatek("01bd029c180000810000824c95bf6050e15812580060002001017ea55784d0003280300b7740071810801800188089f89b0dd78800000000")))
        assertEquals(true, tracker.snapshot().getValue(0).upperLayer)

        assertTrue(tracker.on(mediatek(resource("telekom_mtk_nsa_leg_added"))))
        assertEquals(
            NrFrame(pci = 598, pcell = NrDuplexing(3, emptyList(), widthMhz = 20, pMax = 23), group = 1, servCellIndex = 7, ssbArfcn = 372_750, groupPMax = 23),
            tracker.snapshot().getValue(0).secondary,
        )

        assertTrue(tracker.on(mediatek(resource("telekom_mtk_nsa_pscell_n78"))))
        assertEquals(
            // Telekom.de allows 26 dBm on the n78 leg, the n3 one 23.
            NrFrame(
                pci = 625, pcell = NrDuplexing(78, listOf(TddPattern(2.5, 3, 10, 1, 2)), widthMhz = 80, pMax = 26), group = 1, servCellIndex = 7,
                ssbArfcn = 628_800, groupPMax = 26,
            ),
            tracker.snapshot().getValue(0).secondary,
        )

        assertTrue(tracker.on(lte("RRC Connection Release", "")))
        assertNull(tracker.snapshot().getValue(0).secondary)
        assertTrue(tracker.on(mediatek("01bd02f42400003e010082cc95bf605b80d826580060004001017ea55784d0003280300b77400043201a01c604000600227e26c375e20000")))
        assertEquals(false, tracker.snapshot().getValue(0).upperLayer)
    }

    /**
     * SSB spacing and band per frequency from RRC (Verizon SA): the n77 PCell's reconfiguration
     * measuring n261 on 2074267 with a 240 kHz SSB (the measurement object names the band), then the cell's SIB4 with
     * n5 and n77. Kept across a release: frequencies are the network's.
     */
    @Test
    fun theFrequenciesRrcNames() {
        val tracker = NrFrameTracker(decoder::decode)
        assertTrue(tracker.on(message("RRC Reconfiguration", "DL-DCCH", resource("verizon_n261_measobject"), pci = 522)))
        assertEquals(SsbCarrier(240, 261), tracker.snapshot().getValue(0).ssbCarriers[2_074_267L])
        assertFalse(tracker.on(message("RRC Reconfiguration", "DL-DCCH", resource("verizon_n261_measobject"), pci = 522)))

        // Qualcomm logs a SIB on its own (type "SIB4"), not inside a BCCH-DL-SCH message.
        assertTrue(tracker.on(L3Message(4, 0, 1, L3Layer.NR_RRC, false, "BCCH-DL-SCH", "SIB4", null, 522, 647328, hex(resource("verizon_sib4")), "SIB4")))
        val told = tracker.snapshot().getValue(0).ssbCarriers
        assertEquals(SsbCarrier(240, 261), told[2_074_267L])
        assertTrue(told.values.any { it == SsbCarrier(15, 5) })
        assertTrue(told.values.any { it == SsbCarrier(30, 77) })

        tracker.on(L3Message(5, 0, 1, L3Layer.NR_RRC, false, "DL-DCCH", "RRC Release", null, null, null, ByteArray(0)))
        assertEquals(told, tracker.snapshot().getValue(0).ssbCarriers)
        // Kept per SIM.
        assertNull(tracker.snapshot()[1])
    }

    /**
     * NSA (vodafone.de, Pixel 9): the anchor's reconfigurations name the leg's cells (n78 PSCell, n28 and n3 SCells)
     * with their SSB spacing and band in ServingCellConfigCommon.
     */
    @Test
    fun theFrequenciesLteNames() {
        val tracker = NrFrameTracker(decoder::decode)
        assertTrue(tracker.on(lte("RRC Connection Reconfiguration", resource("vodafone_nsa_leg_added"))))
        tracker.on(lte("RRC Connection Reconfiguration", resource("vodafone_nsa_handover_scells")))
        assertEquals(
            mapOf(156_510L to SsbCarrier(15, 28), 372_750L to SsbCarrier(15, 3), 631_968L to SsbCarrier(30, 78)),
            tracker.snapshot().getValue(0).ssbCarriers,
        )
    }

    @Test
    fun aMibNamesItsCellWhereTheLogDoes() {
        val tracker = NrFrameTracker(decoder::decode)
        assertTrue(tracker.on(message("MIB", "BCCH-BCH", "6c6855c0", pci = 424)))
        assertEquals(424, tracker.snapshot().getValue(0).pci)
        // Kept per SIM.
        assertNull(tracker.snapshot()[1])
    }
    @Test
    fun theCarriersWidthIsSib1sNotItsInitialParts() {
        // O2.de n78 (Pixel 9 locked to the channel): 189 RBs at 30 kHz = 70 MHz, with a 162-RB initial BWP.
        val tracker = NrFrameTracker(decoder::decode)
        assertTrue(tracker.on(message("SIB1", "BCCH-DL-SCH", resource("o2_sa_sib1_70mhz"))))
        val pcell = tracker.snapshot().getValue(0).nrSib1ByNci.values.single()
        assertEquals(78, pcell.band)
        assertEquals(70, pcell.widthMhz)
    }

    /**
     * Real 0xB821 PDUs from an X65 in NR SA idle, their cell identities replaced: SIB1 on n78 (634080, PCI 1000, 273
     * RBs @ 30 kHz = 100 MHz) followed in the same millisecond by neighbour MIBs on PCI 426 and PCI 212; later, SIB1 on
     * n28 (154570, PCI 18, 52 RBs @ 15 kHz = 10 MHz) followed by a scanned neighbour SIB1 on PCI 456. Neither the
     * neighbour MIBs nor the neighbour SIB1 may strip the camped cell's width.
     */
    @Test
    fun neighbourMibsAndScannedSib1KeepCampedCellWidth() {
        val n78Sib1 = "6c800c000923004000400006003140042043012c21340900000c418112cc3e6e080400000210000820d28051018202a861100820000310d5c08966d49f0080b8d54199015825ed046e10dc31b8837146e30dc71bec57c7e856e9010540740129caf7218000"
        val mib426 = "372624a4"
        val mib212 = "4b262484"
        val n28Sib1Pci18 = "6c848c0000248c01000200012800c50010810c0aa081b00f0000033636c910f9b820040000084000208342021061001de206c22d480000033d5c6d922d02c013ab8d44199002c0bce08dc21b8637106fb65f10495b8205455ee43000"
        val n28Sib1Pci456 = "6c848c0000248c01000300013800c50010810c0aa081b00f0000033636c910f9b820040000084000208342021061001de206c22d480000033d5c6d922d01201d8b8d4419900948bce08dc21b8637106fb65f17215b8205455ee43000"

        fun camped(band: Int, arfcn: Int, pci: Int, frame: NrFrame?): Pair<Int?, Int?> {
            val diag = com.efira.app.modem.qc.DiagStats.parse(
                org.json.JSONObject("""{"ok":true,"ms":1000,"carriers":[],"nr":[{"cc":0,"pci":$pci,"arfcn":$arfcn,"band":$band}]}"""),
            )
            val primary = RadioCell(rat = Rat.NR, role = CellRole.PRIMARY, mcc = "246", mnc = "01", pci = pci, arfcn = arfcn, band = band)
            val sim = SimRadio(1, 0, "Telia", NetworkMode.NR_SA, listOf(primary), diag = diag)
            val after = ResolvedSim(sim, null, ResolvedCell(primary, null), emptyList(), emptyList()).withNrWidths(frame)
            return after.sim.diag!!.nr.single().bandwidthMhz to after.primary!!.cell.bandwidthKhz
        }

        val tracker = NrFrameTracker(decoder::decode)
        assertTrue(tracker.on(message("SIB1", "BCCH-DL-SCH", n78Sib1, pci = 1000, arfcn = 634080)))
        tracker.on(message("MIB", "BCCH-BCH", mib426, pci = 426, arfcn = 634080))
        tracker.on(message("MIB", "BCCH-BCH", mib212, pci = 212, arfcn = 634080))
        val afterMibs = tracker.snapshot().getValue(0)
        // Neighbour MIBs must not detach the camped cell's SIB1 width.
        assertNull(afterMibs.pci)
        assertEquals(100 to 100_000, camped(78, 634080, 1000, afterMibs))

        // After scanning another cell's SIB1 (PCI 456), the camped cell (PCI 18) keeps its remembered SIB1 width.
        assertTrue(tracker.on(message("SIB1", "BCCH-DL-SCH", n28Sib1Pci18, pci = 18, arfcn = 154570)))
        assertTrue(tracker.on(message("SIB1", "BCCH-DL-SCH", n28Sib1Pci456, pci = 456, arfcn = 154570)))
        val afterScan = tracker.snapshot().getValue(0)
        assertEquals(10 to 10_000, camped(28, 154570, 18, afterScan))
        assertEquals(100 to 100_000, camped(78, 634080, 1000, afterScan))

        // A MIB heard for another cell (PCI 18) attaches only to PCI 18, never to PCI 456.
        assertTrue(tracker.on(message("MIB", "BCCH-BCH", "6c6855c0", pci = 18, arfcn = 154570)))
        val cell18 = RadioCell(rat = Rat.NR, role = CellRole.PRIMARY, pci = 18, arfcn = 154570, band = 28)
        val cell456 = RadioCell(rat = Rat.NR, role = CellRole.PRIMARY, pci = 456, arfcn = 154570, band = 28)
        assertNull(tracker.snapshot().getValue(0).ssbOffsetOf(cell456))
        assertEquals(6, tracker.snapshot().getValue(0).ssbOffsetOf(cell18))
        assertTrue(tracker.on(message("SIB1", "BCCH-DL-SCH", n28Sib1Pci18, pci = 18, arfcn = 154570)))
        assertEquals(6, tracker.snapshot().getValue(0).ssbOffsetOf(cell18))
        assertNull(tracker.snapshot().getValue(0).ssbOffsetOf(cell456))
    }

    /** A hand-built NR RRC log: trees by message number, one tracker, with synthetic PCIs and NCIs. */
    private class HandLog {
        private var number = 0L
        private val trees = HashMap<Long, AsnNode>()
        private val tracker = NrFrameTracker { trees[it.number] }

        fun on(name: String, channel: String, tree: AsnNode, pci: Int? = null, arfcn: Int? = null, at: Long = 0L): NrFrame {
            trees[++number] = tree
            tracker.on(L3Message(number, at, 1, L3Layer.NR_RRC, false, channel, name, null, pci, arfcn, ByteArray(0)))
            return tracker.snapshot()[0] ?: NrFrame()
        }

        fun serving(cell: RadioCell?) {
            tracker.serving(0, cell)
        }
    }

    private fun node(name: String, vararg children: AsnNode) = AsnNode(name, null, children.toList())
    private fun leaf(name: String, value: String) = AsnNode(name, value, emptyList())

    /** downlinkConfigCommon: [band] (SIB1's list holds NR-MultiBandInfo, RRC's the band), [rbs] at [scs] kHz. */
    private fun down(band: Int, rbs: Int, scs: Int, sib: Boolean, ssb: Long? = null) = node(
        "downlinkConfigCommon",
        node(
            "frequencyInfoDL",
            *listOfNotNull(
                ssb?.let { leaf("absoluteFrequencySSB", "$it") },
                node("frequencyBandList", if (sib) node("[0]", leaf("freqBandIndicatorNR", "$band")) else leaf("[0]", "$band")),
                node("scs-SpecificCarrierList", node("[0]", leaf("subcarrierSpacing", "kHz$scs"), leaf("carrierBandwidth", "$rbs"))),
            ).toTypedArray(),
        ),
        node("initialDownlinkBWP", node("genericParameters", leaf("subcarrierSpacing", "kHz$scs"))),
    )
    private fun up(pMax: Int) = node("uplinkConfigCommon", node("frequencyInfoUL", leaf("p-Max", "$pMax")))
    private fun nciBits(nci: Long): String = "%010x (36 bits)".format(nci shl 4)
    private fun tddCommon(period: String = "ms3", dlSlots: Int = 3, dlSym: Int = 6, ulSlots: Int = 2, ulSym: Int = 4) = node(
        "tdd-UL-DL-ConfigurationCommon",
        node(
            "pattern1",
            leaf("dl-UL-TransmissionPeriodicity-v1530", period),
            leaf("nrofDownlinkSlots", "$dlSlots"),
            leaf("nrofDownlinkSymbols", "$dlSym"),
            leaf("nrofUplinkSlots", "$ulSlots"),
            leaf("nrofUplinkSymbols", "$ulSym"),
        ),
    )
    private fun sib1(
        band: Int, rbs: Int, scs: Int, pMax: Int, nci: Long = DEFAULT_NCI,
        bands: List<Int> = listOf(band), tdd: AsnNode? = null,
    ) = node(
        "systemInformationBlockType1",
        node("cellAccessRelatedInfo", node("plmn-IdentityInfoList", node("[0]", leaf("cellIdentity", nciBits(nci))))),
        node(
            "servingCellConfigCommon",
            *listOfNotNull(
                node(
                    "downlinkConfigCommon",
                    node(
                        "frequencyInfoDL",
                        node("frequencyBandList", *bands.mapIndexed { i, b -> node("[$i]", leaf("freqBandIndicatorNR", "$b")) }.toTypedArray()),
                        node("scs-SpecificCarrierList", node("[0]", leaf("subcarrierSpacing", "kHz$scs"), leaf("carrierBandwidth", "$rbs"))),
                    ),
                    node("initialDownlinkBWP", node("genericParameters", leaf("subcarrierSpacing", "kHz$scs"))),
                ),
                up(pMax),
                tdd,
            ).toTypedArray(),
        ),
    )
    private fun mibTree(offset: Int, barred: Boolean = false) =
        node("mib", leaf("ssb-SubcarrierOffset", "$offset"), *if (barred) arrayOf(leaf("cellBarred", "barred")) else emptyArray())
    private fun syncTree(pci: Int, common: List<AsnNode>) = node(
        "rrcReconfiguration",
        node("masterCellGroup", node("spCellConfig", node("reconfigurationWithSync", node("spCellConfigCommon", leaf("physCellId", "$pci"), *common.toTypedArray())))),
    )
    private fun scgSyncTree(pci: Int, ssb: Long) = node(
        "rrcReconfiguration",
        node(
            "mrdc-SecondaryCellGroupConfig",
            node("setup", node("mrdc-SecondaryCellGroup", node("nr-SCG", node("rrcReconfiguration", node("secondaryCellGroup", node("spCellConfig", node("reconfigurationWithSync", node("spCellConfigCommon", leaf("physCellId", "$pci"), down(257, 66, 120, sib = false, ssb = ssb))))))))),
        ),
    )
    private fun scellAddTree(index: Int, pci: Int, band: Int, rbs: Int, scs: Int, ssb: Long) = node(
        "rrcReconfiguration",
        node(
            "masterCellGroup",
            node("sCellToAddModList", node("[0]", leaf("sCellIndex", "$index"), node("sCellConfigCommon", leaf("physCellId", "$pci"), down(band, rbs, scs, sib = false, ssb = ssb)))),
        ),
    )
    private val setupTree = node("rrcSetup", node("masterCellGroup", leaf("cellGroupId", "0")))

    /** A connection on n28 PCI 101 (52 RBs at 15 kHz, p-Max 23) from its sync. */
    private fun HandLog.onN28() = on("RRC Reconfiguration", "DL-DCCH", syncTree(101, listOf(down(28, 52, 15, sib = false, ssb = 156_510), up(23))))

    /**
     * The SA PCell [pci] on [arfcn] as the pages get it from [frame], with the modem reporting [modemMhz]: (cell width
     * kHz, carrier width MHz, carrier power limit dBm).
     */
    private fun shown(frame: NrFrame, pci: Int, arfcn: Int, band: Int, modemMhz: Int?, nci: Long? = null): Triple<Int?, Int?, Double?> {
        val bw = modemMhz?.let { ""","bw":$it""" }.orEmpty()
        val diag = com.efira.app.modem.qc.DiagStats.parse(
            org.json.JSONObject("""{"ok":true,"ms":1000,"carriers":[],"nr":[{"cc":0,"pcell":true,"pci":$pci,"arfcn":$arfcn,"band":$band$bw}]}"""),
        )
        val primary = RadioCell(rat = Rat.NR, role = CellRole.PRIMARY, cellId = nci, pci = pci, arfcn = arfcn, band = band, bandwidthKhz = modemMhz?.let { it * 1000 })
        val sim = SimRadio(1, 0, "Net", NetworkMode.NR_SA, listOf(primary), diag = diag)
        val after = ResolvedSim(sim, null, ResolvedCell(primary, null), emptyList(), emptyList()).withNrWidths(frame).withNrPowerLimit(frame)
        val carrier = after.sim.diag!!.nr.single()
        return Triple(after.primary!!.cell.bandwidthKhz, carrier.bandwidthMhz, carrier.ulPowerLimit)
    }

    /**
     * A log naming no cell on MIB and SIB1: a connection on n28 PCI 101, released; the phone camps on n3 PCI 202 and
     * reads its MIB and SIB1 (133 RBs at 15 kHz = 25 MHz, p-Max 23) while the modem reports the 106-RB initial BWP
     * (20 MHz). The SIB1 matches PCI 202 by its cellIdentity, never another cell.
     */
    @Test
    fun aSib1NamingNoCellIsTheCampedCells() {
        val log = HandLog()
        val nciA = 0x001122334L
        val nciB = 0x002233445L
        log.onN28()
        log.on("RRC Release", "DL-DCCH", node("rrcRelease"))
        log.on("MIB", "BCCH-BCH", mibTree(8), at = 100)
        val frame = log.on("SIB1", "BCCH-DL-SCH", sib1(3, 133, 15, 23, nciA), at = 150)
        val cellA = RadioCell(rat = Rat.NR, role = CellRole.PRIMARY, cellId = nciA, pci = 202, arfcn = 372_750, band = 3)
        assertNull(frame.pci)
        assertEquals(Triple(25_000, 25, 23.0), shown(frame, 202, 372_750, 3, 20, nciA))
        assertEquals(8, frame.ssbOffsetOf(cellA))
        assertEquals(Triple(20_000, 20, null), shown(frame, 202, 372_750, 3, 20, nciB))
        assertNull(frame.ssbOffsetOf(cellA.copy(cellId = nciB)))
    }

    /**
     * A radio link failure with no Release: after the sync to PCI 101 the phone reads another cell's SIB1 and then its
     * MIB (both in the same millisecond) and sets up a connection there.
     */
    @Test
    fun aSib1AfterARadioLinkFailureIsTheNewCells() {
        val log = HandLog()
        val nciA = 0x001122334L
        log.onN28()
        log.on("SIB1", "BCCH-DL-SCH", sib1(3, 133, 15, 23, nciA), at = 100)
        val withMib = log.on("MIB", "BCCH-BCH", mibTree(8), at = 100)
        val cellA = RadioCell(rat = Rat.NR, role = CellRole.PRIMARY, cellId = nciA, pci = 202, arfcn = 372_750, band = 3)
        assertEquals(8, withMib.ssbOffsetOf(cellA))
        val frame = log.on("RRC Setup", "DL-CCCH", setupTree, at = 200)
        assertNull(frame.pci)
        assertEquals(Triple(25_000, 25, 23.0), shown(frame, 202, 372_750, 3, 20, nciA))
        assertEquals(8, frame.ssbOffsetOf(cellA))
    }

    /**
     * A MIB naming no cell carries no configuration: after a sync to PCI 101 it keeps that PCI, so the sync's config is
     * not lent by band to another PCell on the same channel (a cell the log's RRC never moved to).
     */
    @Test
    fun aMibNamingNoCellKeepsTheSyncsCell() {
        val log = HandLog()
        log.on("RRC Reconfiguration", "DL-DCCH", syncTree(101, listOf(down(78, 273, 30, sib = false, ssb = 628_800), up(26))))
        val frame = log.on("MIB", "BCCH-BCH", mibTree(12))
        assertEquals(101 to 12, frame.pci to frame.ssbOffset)
        assertEquals(Triple(100_000, 100, 26.0), shown(frame, 101, 628_800, 78, 20))
        assertEquals(Triple(80_000, 80, null), shown(frame, 303, 628_800, 78, 80))
    }

    /**
     * Connected on the camped cell: RRC Setup, then a sync to it without frequencyInfoDL or frequencyInfoUL, keep the
     * width, p-Max and offset of its own SIB1 (matched by NCI), without lending them to another cell.
     */
    @Test
    fun aDedicatedConfigurationWithoutAWidthKeepsTheSib1s() {
        val log = HandLog()
        val nciA = 0x001122334L
        val nciB = 0x002233445L
        log.onN28()
        log.on("RRC Release", "DL-DCCH", node("rrcRelease"))
        log.on("MIB", "BCCH-BCH", mibTree(8))
        log.on("SIB1", "BCCH-DL-SCH", sib1(3, 133, 15, 23, nciA))
        var frame = log.on("RRC Setup", "DL-CCCH", setupTree)
        val cellA = RadioCell(rat = Rat.NR, role = CellRole.PRIMARY, cellId = nciA, pci = 202, arfcn = 372_750, band = 3)
        assertEquals(Triple(25_000, 25, 23.0), shown(frame, 202, 372_750, 3, 20, nciA))
        assertEquals(8, frame.ssbOffsetOf(cellA))
        frame = log.on("RRC Reconfiguration", "DL-DCCH", syncTree(202, emptyList()))
        assertEquals(202, frame.pci)
        assertEquals(Triple(25_000, 25, 23.0), shown(frame, 202, 372_750, 3, 20, nciA))
        assertEquals(8, frame.ssbOffsetOf(cellA))
        assertEquals(Triple(20_000, 20, null), shown(frame, 202, 372_750, 3, 20, nciB))
        assertEquals(Triple(20_000, 20, null), shown(frame, 202, 372_750, 3, 20, null))
        assertNull(frame.ssbOffsetOf(cellA.copy(cellId = nciB)))
    }

    /** Where the log names cells, a neighbour's MIB and SIB1 after the camped cell's change nothing it shows. */
    @Test
    fun aNamedNeighboursSib1AfterwardsChangesNothing() {
        val log = HandLog()
        log.on("SIB1", "BCCH-DL-SCH", sib1(3, 133, 15, 23, 0x001122334L), pci = 202, arfcn = 372_750)
        log.on("MIB", "BCCH-BCH", mibTree(4), pci = 404, arfcn = 156_510)
        val frame = log.on("SIB1", "BCCH-DL-SCH", sib1(28, 52, 15, 21, 0x002233445L), pci = 404, arfcn = 156_510)
        assertEquals(Triple(25_000, 25, 23.0), shown(frame, 202, 372_750, 3, 20))
    }

    /**
     * Without PCIs a later SIB1 of another cell does not replace the camped cell's config, and an n28 cell's SIB1
     * is never lent to n3.
     */
    @Test
    fun anUnnamedSib1OfAnotherBandIsNotLent() {
        val log = HandLog()
        val nciN3 = 0x001122334L
        val nciN28 = 0x002233445L
        log.on("MIB", "BCCH-BCH", mibTree(8))
        log.on("SIB1", "BCCH-DL-SCH", sib1(3, 133, 15, 23, nciN3))
        val frame = log.on("SIB1", "BCCH-DL-SCH", sib1(28, 52, 15, 21, nciN28))
        assertEquals(Triple(20_000, 20, null), shown(frame, 202, 372_750, 3, 20, nciN28))
        assertEquals(Triple(20_000, 20, null), shown(frame, 202, 372_750, 3, 20, null))
        assertEquals(Triple(25_000, 25, 23.0), shown(frame, 202, 372_750, 3, 20, nciN3))
    }

    @Test
    fun anUnnamedSib1IsNotLentToAnotherCellOnTheSameBand() {
        val log = HandLog()
        val nciA = 0x001122334L
        val nciB = 0x002233445L
        log.on("MIB", "BCCH-BCH", mibTree(8), at = 100)
        val frame = log.on("SIB1", "BCCH-DL-SCH", sib1(78, 273, 30, 26, nciA, tdd = tddCommon()), at = 150)
        val cellA = RadioCell(rat = Rat.NR, role = CellRole.PRIMARY, cellId = nciA, pci = 303, arfcn = 628_800, band = 78)
        val cellB = cellA.copy(cellId = nciB)
        assertEquals(Triple(100_000, 100, 26.0), shown(frame, 303, 628_800, 78, 60, nciA))
        assertEquals(8, frame.ssbOffsetOf(cellA))
        assertEquals(1, frame.tddOf(cellA)?.patterns?.size)
        assertEquals(Triple(60_000, 60, null), shown(frame, 303, 628_800, 78, 60, nciB))
        assertNull(frame.ssbOffsetOf(cellB))
        assertNull(frame.tddOf(cellB))
        assertEquals(Triple(60_000, 60, null), shown(frame, 303, 628_800, 78, 60, null))
        assertNull(frame.ssbOffsetOf(cellA.copy(cellId = null)))
        assertNull(frame.tddOf(cellA.copy(cellId = null)))
    }

    @Test
    fun anNsaLegDoesNotTakeAnSaCellsSib1Values() {
        val log = HandLog()
        val nciA = 0x001122334L
        val frame = log.on("SIB1", "BCCH-DL-SCH", sib1(79, 273, 30, 26, nciA))
        val diag = com.efira.app.modem.qc.DiagStats.parse(
            org.json.JSONObject("""{"ok":true,"ms":1000,"carriers":[],"nr":[{"cc":0,"pcell":true,"scg":false,"pci":901,"arfcn":700320,"band":79,"bw":80}]}"""),
        )
        val anchor = RadioCell(rat = Rat.LTE, role = CellRole.PRIMARY, pci = 10, arfcn = 1300, band = 3)
        val leg = RadioCell(rat = Rat.NR, role = CellRole.SECONDARY, pci = 901, arfcn = 700_320, band = 79, bandwidthKhz = 80_000)
        val sim = SimRadio(1, 0, "Net", NetworkMode.NR_NSA, listOf(anchor, leg), diag = diag)
        val after = ResolvedSim(sim, null, ResolvedCell(anchor, null), listOf(ResolvedCell(leg, null)), emptyList()).withNrWidths(frame).withNrPowerLimit(frame)
        val carrier = after.sim.diag!!.nr.single()
        assertEquals(80, carrier.bandwidthMhz)
        assertNull(carrier.ulPowerLimit)
    }

    @Test
    fun aSyncWithoutFrequencyInfoDoesNotInheritANeighboursSib1() {
        val nciA = 0x001122334L
        val connected = HandLog()
        connected.on("RRC Reconfiguration", "DL-DCCH", syncTree(222, listOf(down(78, 273, 30, sib = false, ssb = 628_800), up(26))))
        connected.on("SIB1", "BCCH-DL-SCH", sib1(78, 106, 30, 21, 0x003344556L), pci = 333, arfcn = 628_800)
        val afterSync = connected.on("RRC Reconfiguration", "DL-DCCH", syncTree(444, emptyList()))
        assertEquals(Triple(100_000, 100, 26.0), shown(afterSync, 444, 628_800, 78, 60, null))

        val idle = HandLog()
        idle.on("RRC Release", "DL-DCCH", node("rrcRelease"))
        idle.on("SIB1", "BCCH-DL-SCH", sib1(3, 133, 15, 23, nciA))
        idle.on("RRC Setup", "DL-CCCH", setupTree)
        val afterIdleSync = idle.on("RRC Reconfiguration", "DL-DCCH", syncTree(555, emptyList()))
        assertEquals(Triple(20_000, 20, null), shown(afterIdleSync, 555, 372_750, 3, 20, null))
    }

    @Test
    fun anIntraFrequencySyncAfterSetupInheritsTheConnectionsServingSib1() {
        val log = HandLog()
        val nciA = 0x001122334L
        val nciB = 0x002233445L
        val nciUnknown = 0x004455667L
        log.on("SIB1", "BCCH-DL-SCH", sib1(3, 133, 15, 23, nciA), at = 100)
        log.on("SIB1", "BCCH-DL-SCH", sib1(3, 52, 15, 21, nciB), at = 200)
        log.on("RRC Setup", "DL-CCCH", setupTree, at = 300)
        log.serving(RadioCell(rat = Rat.NR, role = CellRole.PRIMARY, cellId = nciA, pci = 444, arfcn = 372_750, band = 3))
        val afterHo = log.on("RRC Reconfiguration", "DL-DCCH", syncTree(555, listOf(up(23))), at = 400)
        assertEquals(Triple(25_000, 25, 23.0), shown(afterHo, 555, 372_750, 3, 20, null))

        // Serving cell with an unknown NCI must not inherit any neighbour's SIB1.
        log.on("RRC Setup", "DL-CCCH", setupTree, at = 500)
        log.serving(RadioCell(rat = Rat.NR, role = CellRole.PRIMARY, cellId = nciUnknown, pci = 666, arfcn = 372_750, band = 3))
        val afterUnknownHo = log.on("RRC Reconfiguration", "DL-DCCH", syncTree(888, listOf(up(23))), at = 600)
        assertEquals(Triple(20_000, 20, 23.0), shown(afterUnknownHo, 888, 372_750, 3, 20, null))
    }

    @Test
    fun aSyncLiftingPMaxDoesNotResurrectSib1PMax() {
        val log = HandLog()
        val nciA = 0x001122334L
        log.on("SIB1", "BCCH-DL-SCH", sib1(78, 273, 30, 23, nciA))
        val ulWithoutPMax = node("uplinkConfigCommon", node("frequencyInfoUL"))
        val frame = log.on("RRC Reconfiguration", "DL-DCCH", syncTree(222, listOf(down(78, 273, 30, sib = false, ssb = 628_800), ulWithoutPMax)))
        assertEquals(Triple(100_000, 100, null), shown(frame, 222, 628_800, 78, 60, nciA))
    }

    @Test
    fun aStaleScellDoesNotBlockThePcellsOwnSib1PMax() {
        val log = HandLog()
        val nciA = 0x001122334L
        log.on("RRC Reconfiguration", "DL-DCCH", scellAddTree(1, 333, 3, 106, 15, 372_750), at = 100)
        // Release was missed; phone camps on the former SCell and reads its SIB1 with p-Max 23.
        val frame = log.on("SIB1", "BCCH-DL-SCH", sib1(3, 106, 15, 23, nciA), at = 200)
        assertEquals(Triple(20_000, 20, 23.0), shown(frame, 333, 372_750, 3, 20, nciA))
    }

    @Test
    fun anScgSyncMibDoesNotOverwriteMcgScOffset() {
        val log = HandLog()
        // MCG sync leaves ssbOffset null (awaiting MCG MIB), then SCG sync arrives before any MCG MIB or SIB1.
        log.on("RRC Reconfiguration", "DL-DCCH", syncTree(222, listOf(down(78, 273, 30, sib = false, ssb = 640_608), up(26))), at = 100)
        log.on("RRC Reconfiguration", "DL-DCCH", scgSyncTree(333, 2_070_015), at = 300)
        val frame = log.on("MIB", "BCCH-BCH", mibTree(0), at = 400)
        val cell = RadioCell(rat = Rat.NR, role = CellRole.PRIMARY, pci = 222, arfcn = 640_608, band = 78)
        assertNull(frame.ssbOffset)
        assertNull(frame.ssbOffsetOf(cell))
    }

    @Test
    fun aBarredMibAfterSyncIsNotUsedForMcgScOffset() {
        val log = HandLog()
        log.on("RRC Reconfiguration", "DL-DCCH", syncTree(222, listOf(down(78, 273, 30, sib = false, ssb = 640_608), up(26))), at = 100)
        val barred = log.on("MIB", "BCCH-BCH", mibTree(15, barred = true), at = 150)
        assertNull(barred.ssbOffset)
        val unbarred = log.on("MIB", "BCCH-BCH", mibTree(6, barred = false), at = 200)
        assertEquals(6, unbarred.ssbOffset)
    }

    @Test
    fun anUnnamedMibOlderThanWindowDoesNotPairWithSib1() {
        val log = HandLog()
        val nciA = 0x001122334L
        log.on("MIB", "BCCH-BCH", mibTree(8), at = 1_000)
        val frame = log.on("SIB1", "BCCH-DL-SCH", sib1(78, 273, 30, 26, nciA), at = 2_001)
        val cellA = RadioCell(rat = Rat.NR, role = CellRole.PRIMARY, cellId = nciA, pci = 333, arfcn = 628_800, band = 78)
        assertNull(frame.ssbOffsetOf(cellA))
    }

    @Test
    fun anUnnamedMibLaterThanSyncWindowDoesNotSetMcgScOffset() {
        val log = HandLog()
        log.on("RRC Reconfiguration", "DL-DCCH", syncTree(222, listOf(down(78, 273, 30, sib = false, ssb = 640_608), up(26))), at = 1_000)
        val frame = log.on("MIB", "BCCH-BCH", mibTree(6), at = 2_001)
        val cell = RadioCell(rat = Rat.NR, role = CellRole.PRIMARY, pci = 222, arfcn = 640_608, band = 78)
        assertNull(frame.ssbOffset)
        assertNull(frame.ssbOffsetOf(cell))
    }

    @Test
    fun aNamedSib1IsNotLentToACarrierWithDifferentSsbAndPci() {
        val log = HandLog()
        val nciA = 0x001122334L
        log.on("MIB", "BCCH-BCH", mibTree(12), pci = 444, arfcn = 628_800, at = 100)
        val frame = log.on("SIB1", "BCCH-DL-SCH", sib1(78, 217, 30, 26, nciA, tdd = tddCommon()), pci = 444, arfcn = 628_800, at = 150)

        // Android primary has NCI only (no PCI/channel) while the modem carrier belongs to another cell (641760/555).
        val diag = com.efira.app.modem.qc.DiagStats.parse(
            org.json.JSONObject("""{"ok":true,"ms":1000,"carriers":[],"nr":[{"cc":0,"pcell":true,"pci":555,"arfcn":641760,"band":78}]}"""),
        )
        val primaryNoRadio = RadioCell(rat = Rat.NR, role = CellRole.PRIMARY, cellId = nciA)
        val sim = SimRadio(1, 0, "Net", NetworkMode.NR_SA, listOf(primaryNoRadio), diag = diag)
        val after = ResolvedSim(sim, null, ResolvedCell(primaryNoRadio, null), emptyList(), emptyList()).withNrWidths(frame).withNrPowerLimit(frame)
        val carrier = after.sim.diag!!.nr.single()
        assertNull(carrier.bandwidthMhz)
        assertNull(carrier.ulPowerLimit)
        assertEquals(80_000, after.primary!!.cell.bandwidthKhz)

        // Direct lookup with mismatched (SSB, PCI) and the same NCI must also reject the named SIB1 entry.
        val otherCell = RadioCell(rat = Rat.NR, role = CellRole.PRIMARY, cellId = nciA, pci = 555, arfcn = 641_760, band = 78)
        assertNull(frame.sib1For(555, 641_760L, 78, nciA))
        assertNull(frame.ssbOffsetOf(otherCell))
        assertNull(frame.tddOf(otherCell))
    }

    @Test
    fun forViewResolvesLegacyFieldsForSaAndNsaViewers() {
        val log = HandLog()
        val nciA = 0x001122334L
        val nciB = 0x002233445L
        log.on("MIB", "BCCH-BCH", mibTree(4), at = 100)
        val saFrame = log.on("SIB1", "BCCH-DL-SCH", sib1(77, 273, 30, 23, nciA, bands = listOf(77, 78), tdd = tddCommon()), at = 150)

        // SA idle with MFBI [77, 78] on n78: forView populates pci, ssbOffset and pcell (band matched to cell.band).
        val cellA = RadioCell(rat = Rat.NR, role = CellRole.PRIMARY, cellId = nciA, pci = 666, arfcn = 647_328, band = 78)
        val viewA = saFrame.forView(SimRadio(1, 0, "Net", NetworkMode.NR_SA, listOf(cellA)))
        assertEquals(666, viewA.pci)
        assertEquals(4, viewA.ssbOffset)
        assertEquals(1, viewA.pcell?.patterns?.size)
        assertEquals(78, viewA.pcell?.band)
        assertTrue(viewA.nrSib1ByNci.containsKey(nciA))

        // SA idle with unmatched NCI: legacy fields stay null so viewers do not show another cell's values.
        val cellB = cellA.copy(cellId = nciB)
        val viewB = saFrame.forView(SimRadio(1, 0, "Net", NetworkMode.NR_SA, listOf(cellB)))
        assertEquals(666, viewB.pci)
        assertNull(viewB.ssbOffset)
        assertNull(viewB.pcell)

        // NSA leg: preserves secondary.pci / group / servCellIndex / upperLayer while resolving MFBI or mismatched ssbArfcn TDD.
        val tdd = listOf(TddPattern(3.0, 3, 6, 2, 4))
        val nsaFrame = NrFrame(
            upperLayer = true,
            secondary = NrFrame(pci = 888, ssbArfcn = 647_328L, group = 1, servCellIndex = 16, pcell = NrDuplexing(77, tdd)),
        )
        val anchor = RadioCell(rat = Rat.LTE, role = CellRole.PRIMARY, pci = 10, arfcn = 1300, band = 3)
        val mfbiLeg = RadioCell(rat = Rat.NR, role = CellRole.SECONDARY, pci = 888, arfcn = 647_328, band = 78)
        val nsaView = nsaFrame.forView(SimRadio(1, 0, "Net", NetworkMode.NR_NSA, listOf(anchor, mfbiLeg)))
        assertEquals(true, nsaView.upperLayer)
        assertEquals(888, nsaView.secondary?.pci)
        assertEquals(1, nsaView.secondary?.group)
        assertEquals(16, nsaView.secondary?.servCellIndex)
        assertEquals(78, nsaView.secondary?.pcell?.band)
        assertEquals(tdd, nsaView.secondary?.pcell?.patterns)

        val wrongSsbLeg = mfbiLeg.copy(arfcn = 653_952)
        val nsaMismatch = nsaFrame.forView(SimRadio(1, 0, "Net", NetworkMode.NR_NSA, listOf(anchor, wrongSsbLeg)))
        assertNull(nsaMismatch.secondary?.pcell)
        assertEquals(16, nsaMismatch.secondary?.servCellIndex)
    }

    @Test
    fun anotherCellsSib1AndOrphanMibsDoNotStealCampedCellsScOffsetAndTdd() {
        val log = HandLog()
        val nciN28 = 0x001122334L
        val nciN3 = 0x002233445L
        log.on("MIB", "BCCH-BCH", mibTree(6), at = 100)
        log.on("SIB1", "BCCH-DL-SCH", sib1(28, 52, 15, 23, nciN28), at = 150)
        // Orphan neighbour MIB in idle and another cell's MIB+SIB1 must not overwrite n28's offset.
        log.on("MIB", "BCCH-BCH", mibTree(12), at = 5000)
        log.on("MIB", "BCCH-BCH", mibTree(8), at = 9000)
        val frame = log.on("SIB1", "BCCH-DL-SCH", sib1(3, 133, 15, 23, nciN3, tdd = tddCommon()), at = 9050)
        val n28 = RadioCell(rat = Rat.NR, role = CellRole.PRIMARY, cellId = nciN28, pci = 902, arfcn = 156_510, band = 28)
        val n3 = RadioCell(rat = Rat.NR, role = CellRole.PRIMARY, cellId = nciN3, pci = 903, arfcn = 372_750, band = 3)
        assertEquals(6, frame.ssbOffsetOf(n28))
        assertNull(frame.tddOf(n28))
        assertEquals(8, frame.ssbOffsetOf(n3))
        assertEquals(1, frame.tddOf(n3)?.patterns?.size)
        assertNull(frame.ssbOffsetOf(n28.copy(cellId = null)))
    }

    @Test
    fun aMultiBandSib1MatchesItsOwnCellByNci() {
        val log = HandLog()
        val nciA = 0x001122334L
        log.on("MIB", "BCCH-BCH", mibTree(4), at = 100)
        val frame = log.on("SIB1", "BCCH-DL-SCH", sib1(77, 273, 30, 23, nciA, bands = listOf(77, 78), tdd = tddCommon()), at = 150)
        val cellA = RadioCell(rat = Rat.NR, role = CellRole.PRIMARY, cellId = nciA, pci = 904, arfcn = 647_328, band = 78)
        assertEquals(Triple(100_000, 100, 23.0), shown(frame, 904, 647_328, 78, 80, nciA))
        assertEquals(4, frame.ssbOffsetOf(cellA))
        assertEquals(1, frame.tddOf(cellA)?.patterns?.size)
    }

    @Test
    fun withNrBandsMatchesUnnamedSib1OnlyByNci() {
        val log = HandLog()
        val nciA = 0x001122334L
        val nciB = 0x002233445L
        val frame = log.on("SIB1", "BCCH-DL-SCH", sib1(78, 273, 30, 26, nciA))
        fun bandOf(nci: Long?): Int? {
            val primary = RadioCell(rat = Rat.NR, role = CellRole.PRIMARY, cellId = nci, pci = 888, arfcn = 641_760)
            val sim = SimRadio(1, 0, "Net", NetworkMode.NR_SA, listOf(primary))
            return ResolvedSim(sim, null, ResolvedCell(primary, null), emptyList(), emptyList()).withNrBands(frame).primary?.cell?.band
        }
        assertEquals(78, bandOf(nciA))
        assertNull(bandOf(nciB))
        assertNull(bandOf(null))
    }

    private companion object {
        const val DEFAULT_NCI = 0x001122334L
    }
}
