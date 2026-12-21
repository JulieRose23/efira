package com.efira.app.modem

import com.efira.app.modem.asn1.AsnNode
import com.efira.app.modem.asn1.MessageDecoder
import com.efira.app.modem.qc.L3
import com.efira.app.modem.qc.L3Layer
import com.efira.app.modem.qc.L3Message
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class RanVendorTest {
    @Test
    fun eachMakersDefaultsGiveThatMaker() {
        val defaults = mapOf(
            RanVendor.HUAWEI to VendorClues(false, listOf(0, 3, 1, 2, 2), 2, -104, false, "01"),
            RanVendor.ERICSSON to VendorClues(false, listOf(0, 3, 0, 0, 0), 4, -110, false, "10"),
            RanVendor.NOKIA to VendorClues(true, listOf(0, 1, 0, 0, 0), 2, -96, true, "00"),
            RanVendor.SAMSUNG to VendorClues(false, listOf(0, 3, 2, 2, 2), 2, -108, true, "01"),
            RanVendor.ZTE to VendorClues(true, listOf(2, 3, 1, 2, 2), 2, -100, true, "01"),
            RanVendor.RAKUTEN to VendorClues(true, listOf(2, 1, 0, 0, 2), 2, -104, true, "01"),
            RanVendor.BULAT to VendorClues(false, listOf(2, 3, 0, 0, 0), 2, -108, false, "01"),
        )
        for ((vendor, clues) in defaults) assertEquals(vendor, VendorGuess.of(clues))
    }

    @Test
    fun theGermanCellsSeenOnTheTestPhones() {
        // Telekom and Vodafone: Huawei's deltaF and preamble power, SIB3 like Nokia's.
        assertEquals(RanVendor.HUAWEI, VendorGuess.of(VendorClues(false, listOf(0, 3, 1, 2, 2), 2, -104, true, "00")))
        // O2, eNB 20176: Nokia's deltaF, p-Max and SIB3, operator-specific ramping.
        assertEquals(RanVendor.NOKIA, VendorGuess.of(VendorClues(true, listOf(0, 1, 0, 0, 0), 4, -98, true, "00")))
        // 1&1, eNB 666208 (B1); ZTE is next with four points.
        assertEquals(RanVendor.RAKUTEN, VendorGuess.of(VendorClues(true, listOf(2, 1, 0, 0, 2), 2, -104, true, "01")))
        // Telekom, eNB 102933: shares -104 dBm and antenna port 1 with it, ramping 4 dB matches neither; stays Huawei.
        assertEquals(RanVendor.HUAWEI, VendorGuess.of(VendorClues(false, listOf(0, 3, 1, 2, 2), 4, -104, true, "00")))
    }

    @Test
    fun bulatIsToldByItsDeltaFAlone() {
        // All but deltaF and the target power are Huawei's too: those three decide, with a lead of four either way.
        val bulat = VendorClues(false, listOf(2, 3, 0, 0, 0), 2, -108, false, "01")
        assertEquals(8, VendorGuess.scores(bulat)[RanVendor.BULAT])
        assertEquals(4, VendorGuess.scores(bulat)[RanVendor.HUAWEI])
        // Two operators on one vendor.
        assertEquals(RanVendor.HUAWEI, VendorGuess.of(VendorClues(false, listOf(0, 3, 1, 2, 2), 2, -104, false, "01", listOf(1, 2))))
        // A third operator, on Nokia, beside them.
        assertEquals(RanVendor.NOKIA, VendorGuess.of(VendorClues(true, listOf(0, 1, 0, 0, 0), 4, -110, true, "00")))
        // No deltaF read: no name.
        assertEquals(null, VendorGuess.of(bulat.copy(deltaF = null)))
    }

    @Test
    fun thePortugueseNetworksByTheirPucchOffsetsAlone() {
        fun of(deltaF: List<Int>, r10: List<Int>?) = VendorGuess.of(VendorClues(deltaF = deltaF, deltaFR10 = r10))
        // NOS, then MEO on Nokia: MEO has Ericsson's five values, only Format1bCS differs from Digi and Vodafone.
        assertEquals(RanVendor.NOKIA, of(listOf(0, 1, 0, 0, 0), listOf(0, 1)))
        assertEquals(RanVendor.NOKIA, of(listOf(0, 3, 0, 0, 0), listOf(0, 1)))
        assertEquals(RanVendor.ERICSSON, of(listOf(0, 3, 0, 0, 0), listOf(0, 2)))
        // MEO on Huawei sends no Release 10 offsets; the random access values complete the score.
        assertEquals(RanVendor.HUAWEI, VendorGuess.of(VendorClues(deltaF = listOf(0, 3, 1, 2, 2), rampingStep = 2, targetPower = -104)))
    }

    @Test
    fun nokiaWithEricssonsDeltaFIsNokiaWhateverElseIsRead() {
        val nokia = VendorClues(true, listOf(0, 3, 0, 0, 0), 2, -96, true, "00", listOf(0, 1))
        assertEquals(RanVendor.NOKIA, VendorGuess.of(nokia))
        // An operator's Ericsson-like random access values don't turn it into Ericsson.
        assertEquals(RanVendor.NOKIA, VendorGuess.of(nokia.copy(rampingStep = 4, targetPower = -110)))
        // Without the Release 10 offsets the five values are Ericsson's.
        assertEquals(RanVendor.ERICSSON, VendorGuess.of(VendorClues(false, listOf(0, 3, 0, 0, 0), 4, -110, true, "10")))
    }

    @Test
    fun tooLittleOrMixedIsUnknown() {
        assertNull(VendorGuess.of(VendorClues(pMax = true)))
        // deltaF matches no vendor, the rest is split.
        assertNull(VendorGuess.of(VendorClues(false, listOf(1, 1, 1, 1, 1), 2, -90, true, "11")))
    }

    private fun n(name: String, value: String) = AsnNode(name, value, emptyList())
    private fun n(name: String, vararg children: AsnNode) = AsnNode(name, null, children.toList())

    private fun plmn(mcc: String, mnc: String) = n(
        "plmn-Identity",
        n("mcc", *mcc.mapIndexed { i, c -> n("[$i]", c.toString()) }.toTypedArray()),
        n("mnc", *mnc.mapIndexed { i, c -> n("[$i]", c.toString()) }.toTypedArray()),
    )

    private fun sib1(enb: Int, cell: Int, pMax: Boolean) = n(
        "BCCH-DL-SCH-Message",
        n(
            "systemInformationBlockType1",
            *listOfNotNull(
                n(
                    "cellAccessRelatedInfo",
                    n("plmn-IdentityList", n("[0]", plmn("262", "03"))),
                    n("cellIdentity", "'" + (enb.toLong() shl 8 or cell.toLong()).toString(2).padStart(28, '0') + "'B"),
                ),
                if (pMax) n("p-Max", "23") else null,
            ).toTypedArray(),
        ),
    )

    private val nokiaSi = n(
        "BCCH-DL-SCH-Message",
        n(
            "sib-TypeAndInfo",
            n(
                "[0]",
                n(
                    "sib2",
                    n("powerRampingParameters", n("powerRampingStep", "dB4"), n("preambleInitialReceivedTargetPower", "dBm-98")),
                    n(
                        "deltaFList-PUCCH",
                        n("deltaF-PUCCH-Format1", "deltaF0"), n("deltaF-PUCCH-Format1b", "deltaF1"), n("deltaF-PUCCH-Format2", "deltaF0"),
                        n("deltaF-PUCCH-Format2a", "deltaF0"), n("deltaF-PUCCH-Format2b", "deltaF0"),
                    ),
                ),
            ),
            n("[1]", n("sib3", n("intraFreqCellReselectionInfo", n("presenceAntennaPort1", "true"), n("neighCellConfig", "'00'B")))),
            // SIB5's carriers have the same two fields; they are not the serving cell's.
            n("[2]", n("sib5", n("interFreqCarrierFreqList", n("[0]", n("presenceAntennaPort1", "false"), n("neighCellConfig", "'10'B"))))),
        ),
    )

    /** SIB2 alone: Ericsson's deltaFList-PUCCH and the given Release 10 offsets, as the decoder names them. */
    private fun sib2(format3: String, format1bCs: String) = n(
        "BCCH-DL-SCH-Message",
        n(
            "sib2",
            n(
                "deltaFList-PUCCH",
                n("deltaF-PUCCH-Format1", "deltaF0"), n("deltaF-PUCCH-Format1b", "deltaF3"), n("deltaF-PUCCH-Format2", "deltaF0"),
                n("deltaF-PUCCH-Format2a", "deltaF0"), n("deltaF-PUCCH-Format2b", "deltaF0"),
            ),
            n("uplinkPowerControlCommon-v1020", n("deltaF-PUCCH-Format3-r10", format3), n("deltaF-PUCCH-Format1bCS-r10", format1bCs)),
        ),
    )

    @Test
    fun releaseTenPucchOffsetsAreReadFromSib2() {
        fun read(format3: String, format1bCs: String) = tracker(
            message("System Information Block Type 1", 1_000, sib1(20176, 26, pMax = true)),
            message("System Information", 1_300, sib2(format3, format1bCs)),
        ).snapshot().getValue(VendorTracker.key(262, 3, 20176))
        assertEquals(listOf(0, 1), read("deltaF0", "deltaF1").clues.deltaFR10)
        assertEquals(RanVendor.NOKIA, read("deltaF0", "deltaF1").vendor)
        assertEquals(RanVendor.ERICSSON, read("deltaF0", "deltaF2").vendor)
        assertEquals(listOf(-1, 2), read("deltaF-1", "deltaF2").clues.deltaFR10)
        // A spare value leaves the pair unread.
        assertNull(read("deltaF0", "spare1").clues.deltaFR10)
    }

    private fun message(name: String, at: Long, tree: AsnNode, arfcn: Int? = null, pci: Int? = null) =
        L3Message(at, at, 1, L3Layer.LTE_RRC, false, "BCCH-DL-SCH", name, null, pci, arfcn, ByteArray(0), "BCCH-DL-SCH-Message") to tree

    private fun tracker(vararg messages: Pair<L3Message, AsnNode>): VendorTracker {
        val trees = messages.associate { (message, tree) -> message to tree }
        return VendorTracker { trees[it] }.also { t -> messages.forEach { (message, _) -> t.on(message) } }
    }

    @Test
    fun systemInformationAfterSib1IsThatCells() {
        val t = tracker(
            message("System Information Block Type 1", 1_000, sib1(20176, 26, pMax = true)),
            message("System Information", 1_300, nokiaSi),
        )
        val known = t.snapshot().getValue(VendorTracker.key(262, 3, 20176))
        assertEquals(VendorClues(true, listOf(0, 1, 0, 0, 0), 4, -98, true, "00"), known.clues)
        assertEquals(RanVendor.NOKIA, known.vendor)
    }

    @Test
    fun systemInformationLongAfterOrFromAnotherCellIsLeftOut() {
        val late = tracker(
            message("System Information Block Type 1", 1_000, sib1(20176, 26, pMax = true)),
            message("System Information", 1_000 + VendorTracker.SI_AFTER_SIB1_MS + 1, nokiaSi),
        )
        val known = late.snapshot().getValue(VendorTracker.key(262, 3, 20176))
        assertFalse(known.clues.broadcastSeen)
        assertNull(known.vendor)

        val other = tracker(
            message("System Information Block Type 1", 1_000, sib1(20176, 26, pMax = true), arfcn = 1600, pci = 72),
            message("System Information", 1_200, nokiaSi, arfcn = 1600, pci = 73),
        )
        assertFalse(other.snapshot().getValue(VendorTracker.key(262, 3, 20176)).clues.broadcastSeen)
    }

    @Test
    fun eachNrMakersDefaultsGiveThatMaker() {
        assertEquals(RanVendor.HUAWEI, NrVendorGuess.of(NrVendorClues(-100, 4, 10, 0, -100, 1000, 200, 10000, 1000)))
        assertEquals(RanVendor.SAMSUNG, NrVendorGuess.of(NrVendorClues(-110, 2, 20, 46, -110, 600, 2000, 5000, 600)))
        assertEquals(RanVendor.ERICSSON, NrVendorGuess.of(NrVendorClues(-110, 4, 10, 0, -114, 1000, 400, 3000, 400)))
        // 1&1 Open RAN: NEC radios, Rakuten Symphony CU; the CU builds SIB1.
        assertEquals(RanVendor.RAKUTEN, NrVendorGuess.of(NrVendorClues(-90, 2, 10, 11, -98, 1000, 1000, 3000, 2000)))
        // O2.de, three gNBs on n78.
        assertEquals(RanVendor.NOKIA, NrVendorGuess.of(NrVendorClues(-104, 4, 20, 37, -90, 2000, 400, 3000, 400)))
        // Nokia shares the ramping and three timers with Ericsson; its random access and PUCCH power decide, even
        // with an operator's Ericsson-like t300 (1000).
        assertEquals(RanVendor.NOKIA, NrVendorGuess.of(NrVendorClues(-104, 4, 20, 37, -90, 1000, 400, 3000, 400)))
    }

    @Test
    fun ericssonAndHuaweiAreToldApartByTheValuesTheyDoNotShare() {
        // Same ramping, attempts, SSB threshold and t300: four points each before the rest.
        assertEquals(
            mapOf(RanVendor.HUAWEI to 4, RanVendor.SAMSUNG to 1, RanVendor.ERICSSON to 9, RanVendor.RAKUTEN to 3, RanVendor.NOKIA to 4),
            NrVendorGuess.scores(NrVendorClues(-110, 4, 10, 0, -114, 1000, 400, 3000, 400)),
        )
        // An operator's own preamble power on Ericsson's timers is still Ericsson…
        assertEquals(RanVendor.ERICSSON, NrVendorGuess.of(NrVendorClues(-100, 4, 10, 0, -114, 1000, 400, 3000, 400)))
        // …but a cell half one, half the other is neither.
        assertNull(NrVendorGuess.of(NrVendorClues(-100, 4, 10, 0, -100, 1000, 400, 3000, 400)))
    }

    @Test
    fun nrCellsOfOtherMakersOrTooLittleAreUnknown() {
        // An unknown vendor (made up): at most one Nokia value.
        assertNull(NrVendorGuess.of(NrVendorClues(-96, 1, 8, 20, -102, 2000, 600, 1000, 1500)))
        // Half of a maker's values is not enough.
        assertNull(NrVendorGuess.of(NrVendorClues(-110, 2, 20, 46, -110)))
        assertNull(NrVendorGuess.of(NrVendorClues()))
        // An operator's own timers on Huawei's random access still read as Huawei…
        assertEquals(RanVendor.HUAWEI, NrVendorGuess.of(NrVendorClues(-100, 4, 10, 0, -100, 1000, 600, 10000, 2000)))
        // …unless one of them is Ericsson's (t301 400): seven against five, too close to call.
        assertNull(NrVendorGuess.of(NrVendorClues(-100, 4, 10, 0, -100, 1000, 400, 10000, 2000)))
    }

    @Test
    fun aVerizonSib1ReadsAsSamsung() {
        // Verizon SA n77, PCI 522 (anonymized: the NCI is made up).
        val pdu = ("6ca921a0104c469000000020000080010220205901056808434043d20238cb710980380000620c08966bfd637040200000a080004106b4035808701460324" +
            "056809100b0b08809030f2c6b6c6bfd6370402000051080004106b4035808701460324056809100b0000000c41c0896652090098b8ed73d70002728237146e10" +
            "df80be1052e748093c0360120080c0201000014c220946e35b63a904804c5c76b9eb8000050540004050189ca08dc51b8437e036414b80204cc00013dc841" +
            "4410e000").chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        val decoder = MessageDecoder { File("src/main/assets", it).inputStream() }
        val sib1 = L3.nrRrcMessage(1, 1_000, 1, "BCCH-DL-SCH", pdu, 522, 647328)
        assertEquals("SIB1", sib1.name)
        val tracker = VendorTracker { decoder.decode(it) }
        assertTrue(tracker.on(sib1))
        val cell = RadioCell(rat = Rat.NR, role = CellRole.PRIMARY, mcc = "311", mnc = "480", cellId = 0x4000)
        val known = tracker.snapshot().getValue(VendorTracker.keyOf(cell)!!)
        assertEquals(NrVendorClues(-110, 2, 20, 46, -110, 600, 2000, 5000, 600), known.nr)
        assertEquals(RanVendor.SAMSUNG, known.vendor)
        assertTrue(known.seen)
        // A repeat changes nothing.
        assertFalse(tracker.on(sib1))
    }

    @Test
    fun aHandoversSib1CountsAndSiblingCellsShareIt() {
        // SIB1 in an RRC Reconfiguration (dedicatedSIB1-Delivery); Huawei values, gNB 0x12345 (24 bits), cell 1.
        fun nci(cell: Long) = 0x12345L shl 12 or cell
        val delivered = n(
            "DL-DCCH-Message",
            n(
                "dedicatedSIB1-Delivery",
                n(
                    "cellAccessRelatedInfo",
                    n("plmn-IdentityInfoList", n("[0]", n("plmn-IdentityList", n("[0]", n("mcc", n("[0]", "2"), n("[1]", "6"), n("[2]", "2")), n("mnc", n("[0]", "0"), n("[1]", "1")))),
                        n("cellIdentity", "%010x".format(nci(1) shl 4) + " (36 bits)"))),
                ),
                n("rach-ConfigCommon", n("setup", n("rach-ConfigGeneric", n("preambleReceivedTargetPower", "-100"), n("preambleTransMax", "n10"), n("powerRampingStep", "dB4")), n("rsrp-ThresholdSSB", "0"))),
                n("pucch-ConfigCommon", n("setup", n("p0-nominal", "-100"))),
                n("ue-TimersAndConstants", n("t300", "ms1000"), n("t301", "ms200"), n("t311", "ms10000"), n("t319", "ms1000")),
            ),
        )
        val message = L3Message(1, 1_000, 1, L3Layer.NR_RRC, false, "DL-DCCH", "RRC Reconfiguration", null, 1, 641760, ByteArray(0), "DL-DCCH-Message")
        val tracker = VendorTracker { delivered }
        assertTrue(tracker.on(message))
        // Another cell of the same gNB, with no SIB1 read.
        val sibling = RadioCell(rat = Rat.NR, role = CellRole.PRIMARY, mcc = "262", mnc = "01", cellId = nci(3))
        assertEquals(RanVendor.HUAWEI, tracker.snapshot()[VendorTracker.keyOf(sibling)]?.vendor)
        // Uplink messages and other message names are ignored.
        val sent = L3Message(2, 1_000, 1, L3Layer.NR_RRC, true, "UL-DCCH", "RRC Reconfiguration", null, 1, 641760, ByteArray(0), "UL-DCCH-Message")
        assertFalse(VendorTracker { delivered }.on(sent))
    }

    @Test
    fun theServingCellFindsItsEnb() {
        val cell = RadioCell(rat = Rat.LTE, role = CellRole.PRIMARY, mcc = "262", mnc = "03", cellId = 5165082)
        assertEquals("262-3/20176", VendorTracker.keyOf(cell))
        assertTrue(VendorTracker.keyOf(cell.copy(mnc = null)) == null)
        // An NR cell is keyed by the NCI's top 22 bits.
        assertEquals("311-480/nr/1", VendorTracker.keyOf(cell.copy(rat = Rat.NR, mcc = "311", mnc = "480", cellId = 0x4000)))
        assertNull(VendorTracker.keyOf(cell.copy(rat = Rat.WCDMA)))
    }
}
