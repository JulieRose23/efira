package com.efira.app.modem

import com.efira.app.modem.asn1.MessageDecoder
import com.efira.app.modem.qc.L3Message
import com.efira.app.modem.qc.QcLogRaw
import com.efira.app.modem.sec.SdmDecode
import com.efira.app.modem.sec.SdmState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File

/** CSI-RS ports from RRC logged by a Pixel 9 (Shannon) on Vodafone.de. */
class CsiPortsTest {
    /** What the Shannon decoder keeps between readings and packets: each test its own. */
    private val sdm = SdmState()

    private val decoder = MessageDecoder { File("src/main/assets", it).inputStream() }
    private fun hex(text: String) = text.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    private var number = 0L

    /** A signalling packet as the helper passes it: LTE RRC OTA (0x02 0x52) or NR RRC (0x01 0x08). */
    private fun message(group: Int, command: Int, payload: String): L3Message =
        SdmDecode.log(QcLogRaw(++number, 1_000L + number, 1, 0x6000 + group * 256 + command, hex(payload)), sdm) as L3Message

    private val saReconfiguration =
        "01013e04004302068a81463026817004817efc3141043ea80561221ef5f90020cbd8016280638c6fa0841f0b70214f1e38319200" +
        "00359103019636c918fbb8800800011141b920eb4000088a000910401029006b04228178ca57248ec5a1f6540247fc000000000c" +
        "000df8d0dc51040007d8594a3a36c80d400d4000012000c108a05e3295c923b1687d02000003f800000000000000000000000000" +
        "000000000000000000000000000000000000fc480224000007e00000000000000000000000000000000000000000000000000000" +
        "000000000180808423203fe2a80038a6427fc95000714c88ff8aa000e29d19ff254001c538424994001c0a456a800381892d5000" +
        "70442428c88534060088656300cb8db245a02608b199a8db4e006f138c49b89536026350ccd55525070004103081430727102450" +
        "b183470f2380008c8d480c08c8026a406080232212070632009090384008c89481c28c8024a40e180232292070e3200949038818" +
        "809848624620261218a1880984862c620261218c18809848634620261218e1880984863c6202612190190048480d40c404c24204" +
        "9c301c4804184673cbe92e8297410800c10ac624dc4a931ffa8c6529ea2503800043600000000000183a10a0d41aa8a008400041" +
        "48001c435121880408490003886a24310101052000710d448720302124000e21a890e438609d5000710d43820880180008101814" +
        "00e01c158001c70400000080100060a405182e001806f000142c8000a83c57ffc1f819200422304e1810c004002c0127e025d157" +
        "132192c5ad8682b9ec1ff2bffa30"

    private val nsaReconfiguration =
        "0400b7002000a4a082183202b82202ac15460011088094220104300006c10a03816c0008501c1001b04680e0db0002340708006c" +
        "12a03856c0009501c3001b04e80e1db0002740710026b30a0c4b5804c28314d501b0a0c580daac28318d501b0a0c680daac2831c" +
        "d501b0a0c780daac28350cf07ca015e26af2ee0c0011619ef5400c44304e10116971780058058010384208860000005bc04050b1" +
        "8e0a83c5fffe117fff87b26f032142c6382a0f1dffff083fc3c80010002000"

    private val nsaBeamReport =
        "0400c5002200a4a082183202f22202e435106b460011088094220104300d80010a0581003608d02c136000468160c00d82540b08" +
        "d80012a0585003609d02c3360004e8161c00d82940b10036ab0a0c4b5406c28314d60130a0c5b38212886300cd294031ad2034a0" +
        "18e0334a510c7b480d2886a59e0f9443233c4de5cc580321c011a40062218292043a0434800c4430724087810690018886124810" +
        "f840d2003110c2c90002f050a0c7074787e0584585a5c0180010022001880a30080a203092f054df0002000880"

    @Test
    fun saPrimaryCellFromItsReport() {
        // SA n28, 2 ports: report 0 → resource config 10 → set 10 → resource 28 (two ports); set 0 is TRS.
        val tracker = CsiPortsTracker(decoder::decode)
        tracker.on(message(0x01, 0x08, saReconfiguration))
        // The PCell's identity came with the earlier setup: it is the MCG SpCell.
        assertEquals(2, tracker.snapshot().of(0, 424, 156510, primary = true))
        assertNull(tracker.snapshot().of(0, 1, 1, primary = false))
    }

    @Test
    fun nsaPrimaryCellThroughABeamReport() {
        // NSA n78, 8 ports: the CQI reports' resource config predates the capture, so their codebook (four-one:
        // 2 × 4 × 1) gives the count; a beam report added later on one-port resources does not change it.
        val tracker = CsiPortsTracker(decoder::decode)
        tracker.on(message(0x02, 0x52, nsaReconfiguration))
        assertEquals(8, tracker.snapshot().of(0, 386, 631968, primary = true))
        tracker.on(message(0x02, 0x52, nsaBeamReport))
        assertEquals(8, tracker.snapshot().of(0, 386, 631968, primary = true))
    }

    @Test
    fun theCellsBandIsTheOneRrcNamesItBy() {
        // The captures carry no common cell configuration, so the tree is built by hand: an SCG cell on n78 (its band
        // list names n77 second) and an SCell on n1.
        fun node(name: String, value: String? = null, vararg children: com.efira.app.modem.asn1.AsnNode) = com.efira.app.modem.asn1.AsnNode(name, value, children.toList())
        fun common(pci: Int, ssb: Long, vararg bands: Int) = arrayOf(
            node("physCellId", "$pci"),
            node("downlinkConfigCommon", null, node("frequencyInfoDL", null, node("absoluteFrequencySSB", "$ssb"), node("frequencyBandList", null, *bands.mapIndexed { at, band -> node("[$at]", "$band") }.toTypedArray()))),
        )
        val tree = node(
            "rrcReconfiguration", null,
            node(
                "secondaryCellGroup", null, node("cellGroupId", "1"),
                node("spCellConfig", null, node("servCellIndex", "1"), node("reconfigurationWithSync", null, node("spCellConfigCommon", null, *common(386, 631968, 78, 77)))),
                node("sCellToAddModList", null, node("[0]", null, node("sCellIndex", "2"), node("sCellConfigCommon", null, *common(100, 431070, 1)))),
            ),
        )
        val tracker = CsiPortsTracker { tree }
        tracker.on(message(0x01, 0x08, saReconfiguration))
        assertEquals(78, tracker.snapshot().band(0, 386, 631968))
        assertEquals(1, tracker.snapshot().band(0, 100, 431070))
        // Another cell, or a SIM with no RRC: no band.
        assertNull(tracker.snapshot().band(0, 387, 631968))
        assertNull(tracker.snapshot().band(1, 386, 631968))
    }

    @Test
    fun saPrimaryCellsBandwidthPart() {
        // SA n28 (BWP-ID 1): one dedicated BWP, active from the start.
        val tracker = CsiPortsTracker(decoder::decode)
        tracker.on(message(0x01, 0x08, saReconfiguration))
        assertEquals(1, tracker.snapshot().bwp(0, 424, 156510, primary = true))
        assertNull(tracker.snapshot().bwp(0, 1, 1, primary = false))
    }

    @Test
    fun bandwidthPartOnlyWhereRrcLeavesOne() {
        fun node(name: String, value: String? = null, vararg children: com.efira.app.modem.asn1.AsnNode) = com.efira.app.modem.asn1.AsnNode(name, value, children.toList())
        fun parts(vararg ids: Int) = node("downlinkBWP-ToAddModList", null, *ids.mapIndexed { at, id -> node("[$at]", null, node("bwp-Id", "$id")) }.toTypedArray())
        fun reconfiguration(vararg dedicated: com.efira.app.modem.asn1.AsnNode, sync: Boolean = false) = node(
            "rrcReconfiguration", null,
            node("nonCriticalExtension", null, node("masterCellGroup", null, node("cellGroupId", "0"), node(
                "spCellConfig", null,
                *listOfNotNull(
                    if (sync) node("reconfigurationWithSync", null, node("spCellConfigCommon", null, node("physCellId", "25"))) else null,
                    node("spCellConfigDedicated", null, *dedicated),
                ).toTypedArray(),
            ))),
        )
        var tree = node("rrcSetup", null, node("masterCellGroup", null, node("spCellConfig", null, node("spCellConfigDedicated", null, node("firstActiveDownlinkBWP-Id", "0")))))
        val tracker = CsiPortsTracker { tree }
        fun on(name: String): Int? {
            tracker.on(L3Message(++number, number, 1, com.efira.app.modem.qc.L3Layer.NR_RRC, false, "DL-DCCH", name, null, null, null, ByteArray(0)))
            return tracker.snapshot().bwp(0, 25, 0, primary = true)
        }
        // RRC Setup: the initial BWP only.
        assertEquals(0, on("RRC Setup"))
        // Two BWPs switched by DCI (vodafone.de n78): unknown, also after a handover keeps them.
        tree = reconfiguration(parts(1, 2), node("firstActiveDownlinkBWP-Id", "1"))
        assertNull(on("RRC Reconfiguration"))
        tree = reconfiguration(sync = true)
        assertNull(on("RRC Reconfiguration"))
        // The second released: only the first is left.
        tree = reconfiguration(node("downlinkBWP-ToReleaseList", null, node("[0]", "2")))
        assertEquals(1, on("RRC Reconfiguration"))
        // An inactivity timer can switch back to the default BWP: unknown.
        tree = reconfiguration(node("bwp-InactivityTimer", "ms100"))
        assertNull(on("RRC Reconfiguration"))
        tree = reconfiguration(node("csi-MeasConfig", null))
        assertEquals(1, on("RRC Reconfiguration"))
    }

    @Test
    fun saPrimaryCellsPartsAreListed() {
        // SA n28 (BWP-ID 1, SCS 15 KHz, Location 14025, 52 / 10 / 10): downlink and uplink BWP with the same id.
        val tracker = CsiPortsTracker(decoder::decode)
        tracker.on(message(0x01, 0x08, saReconfiguration))
        val parts = tracker.snapshot().parts(0, 424, 156510, primary = true)
        assertEquals(listOf(NrBwp(1, 14025, 15, 14025, 15)), parts)
        assertEquals(52, parts[0].blocks)
        assertEquals(10, com.efira.app.modem.qc.nrWidthMhz(1, 15, 52))
        assertEquals(emptyList<NrBwp>(), tracker.snapshot().parts(0, 1, 1, primary = false))
    }

    @Test
    fun partsChangeAsTheNetworkSendsThem() {
        fun node(name: String, value: String? = null, vararg children: com.efira.app.modem.asn1.AsnNode) = com.efira.app.modem.asn1.AsnNode(name, value, children.toList())
        fun part(id: Int, location: Int?) = node(
            "[0]", null, node("bwp-Id", "$id"),
            *listOfNotNull(location?.let { node("bwp-Common", null, node("genericParameters", null, node("locationAndBandwidth", "$it"), node("subcarrierSpacing", "kHz30"))) }).toTypedArray(),
        )
        fun reconfiguration(vararg dedicated: com.efira.app.modem.asn1.AsnNode, sync: Boolean = false) = node(
            "rrcReconfiguration", null,
            node("nonCriticalExtension", null, node("masterCellGroup", null, node("cellGroupId", "0"), node(
                "spCellConfig", null,
                *listOfNotNull(
                    if (sync) node("reconfigurationWithSync", null, node("spCellConfigCommon", null, node("physCellId", "25"))) else null,
                    node("spCellConfigDedicated", null, *dedicated),
                ).toTypedArray(),
            ))),
        )
        var tree = reconfiguration(node("downlinkBWP-ToAddModList", null, part(1, 1099)), node("uplinkConfig", null, node("uplinkBWP-ToAddModList", null, part(1, 28875))))
        val tracker = CsiPortsTracker { tree }
        fun on(): List<NrBwp> {
            tracker.on(L3Message(++number, number, 1, com.efira.app.modem.qc.L3Layer.NR_RRC, false, "DL-DCCH", "RRC Reconfiguration", null, null, null, ByteArray(0)))
            return tracker.snapshot().parts(0, 25, 0, primary = true)
        }
        // 100 MHz at 30 kHz down (273 blocks, the second form of the RIV), 40 MHz up (106).
        val wide = NrBwp(1, 1099, 30, 28875, 30)
        assertEquals(listOf(wide), on())
        assertEquals(273 to 106, wide.blocks to wide.upBlocks)
        assertEquals(100 to 40, com.efira.app.modem.qc.nrWidthMhz(1, 30, 273) to com.efira.app.modem.qc.nrWidthMhz(1, 30, 106))
        // A change without bwp-Common keeps it; a handover keeps the BWPs; a release removes one.
        tree = reconfiguration(node("downlinkBWP-ToAddModList", null, part(1, null)))
        assertEquals(listOf(wide), on())
        tree = reconfiguration(sync = true)
        assertEquals(listOf(wide), on())
        tree = reconfiguration(node("downlinkBWP-ToReleaseList", null, node("[0]", "1")))
        assertEquals(emptyList<NrBwp>(), on())
    }

    /**
     * Uplink ports (vodafone.de SA): an n3-only uplink uses a codebook PUSCH with the codebook SRS set on a two-port
     * resource; with uplink CA it drops to one port. Antenna-switching sets do not count; BWPs that disagree give none.
     */
    @Test
    fun uplinkPortsAndTxMode() {
        fun node(name: String, value: String? = null, vararg children: com.efira.app.modem.asn1.AsnNode) = com.efira.app.modem.asn1.AsnNode(name, value, children.toList())
        fun list(name: String, vararg items: com.efira.app.modem.asn1.AsnNode) = node(name, null, *items.mapIndexed { at, it -> node("[$at]", null, *it.children.toTypedArray()) }.toTypedArray())
        fun ids(name: String, vararg values: Int) = node(name, null, *values.mapIndexed { at, v -> node("[$at]", "$v") }.toTypedArray())
        fun dedicated(ports: String) = node(
            "bwp-Dedicated", null,
            node("pusch-Config", null, node("setup", null, node("txConfig", "codebook"), node("maxRank", if (ports == "ports2") "2" else "1"))),
            node("srs-Config", null, node("setup", null,
                list("srs-ResourceSetToAddModList",
                    node("s", null, node("srs-ResourceSetId", "0"), ids("srs-ResourceIdList", 0), node("usage", "codebook")),
                    node("s", null, node("srs-ResourceSetId", "1"), ids("srs-ResourceIdList", 1, 2), node("usage", "antennaSwitching")),
                ),
                list("srs-ResourceToAddModList",
                    node("r", null, node("srs-ResourceId", "0"), node("nrofSRS-Ports", ports)),
                    node("r", null, node("srs-ResourceId", "1"), node("nrofSRS-Ports", "ports4")),
                    node("r", null, node("srs-ResourceId", "2"), node("nrofSRS-Ports", "ports4")),
                ),
            )),
        )
        fun part(id: Int, ports: String) = node("p", null, node("bwp-Id", "$id"), dedicated(ports))
        fun reconfiguration(vararg parts: com.efira.app.modem.asn1.AsnNode) = node(
            "rrcReconfiguration", null,
            node("nonCriticalExtension", null, node("masterCellGroup", null, node("cellGroupId", "0"), node(
                "spCellConfig", null,
                node("reconfigurationWithSync", null, node("spCellConfigCommon", null, node("physCellId", "409"))),
                node("spCellConfigDedicated", null, node("uplinkConfig", null, list("uplinkBWP-ToAddModList", *parts))),
            ))),
        )
        var tree = reconfiguration(part(1, "ports2"))
        val tracker = CsiPortsTracker { tree }
        fun on(): Int? {
            tracker.on(L3Message(++number, number, 1, com.efira.app.modem.qc.L3Layer.NR_RRC, false, "DL-DCCH", "RRC Reconfiguration", null, null, null, ByteArray(0)))
            return tracker.snapshot().upPorts(0, 409, 0, primary = true)
        }
        assertEquals(2, on())
        assertEquals("SMSL", nrTxMode(1.0, 2))
        assertEquals("SMDL", nrTxMode(2.0, 2))
        tree = reconfiguration(part(1, "port1"))
        assertEquals(1, on())
        assertEquals("SISO", nrTxMode(1.0, 1))
        // Two BWPs that disagree: DCI can switch between them.
        tree = reconfiguration(part(1, "port1"), part(2, "ports2"))
        assertNull(on())
        // No uplink layers (nothing sent) or unknown ports: none.
        assertNull(nrTxMode(null, 2))
        assertNull(nrTxMode(1.0, null))
    }

    @Test
    fun locationsWidths() {
        // TS 38.214 5.1.2.2.2 with N = 275: the first form up to 138 blocks, the second above; out of range: none.
        assertEquals(52, bwpBlocks(14025))
        assertEquals(106, bwpBlocks(28875))
        assertEquals(273, bwpBlocks(1099))
        assertEquals(139, bwpBlocks(37949))
        assertNull(bwpBlocks(37950))
        // A BWP narrower than any carrier gets the narrowest width that fits it.
        assertEquals(5, com.efira.app.modem.qc.nrWidthMhz(1, 15, 24))
    }
    /** CSI-RS ports and BWP reported for an SA PCell [pci] on [arfcn] in NR RRC [state]. */
    private fun shown(ports: CsiPorts, state: String, pci: Int = 408, arfcn: Long = 636768, mode: NetworkMode = NetworkMode.NR_SA, bwp: Int? = null): Pair<Int?, Int?> {
        val told = bwp?.let { ""","bwp":$it""" }.orEmpty()
        val diag = com.efira.app.modem.qc.DiagStats.parse(
            org.json.JSONObject("""{"ok":true,"ms":1000,"carriers":[],"nr":[{"cc":0,"pcell":true,"pci":$pci,"arfcn":$arfcn,"band":78$told}],"nr_rrc":"$state"}"""),
        )
        val cell = com.efira.app.modem.RadioCell(rat = Rat.NR, role = CellRole.PRIMARY, pci = pci, arfcn = arfcn.toInt(), band = 78)
        val sim = com.efira.app.modem.SimRadio(1, 0, "telekom.de", mode, listOf(cell), diag = diag)
        val after = com.efira.app.modem.ResolvedSim(sim, null, com.efira.app.modem.ResolvedCell(cell, null), emptyList(), emptyList()).withPorts(ports)
        return after.sim.diag!!.nr[0].let { it.csiPorts to it.bwp }
    }

    @Test
    fun theModemsActiveBandwidthPart() {
        // vodafone.de n78 SA: two BWPs, which RRC leaves open. The modem's own word fills it, and wins over RRC's.
        val two = CsiPorts(mapOf(0 to listOf(CsiPorts.Entry(0, 625, 628800, 4, spcell = true, bwp = null))))
        assertEquals(4 to null, shown(two, "CONNECTED", 625, 628800))
        assertEquals(4 to 2, shown(two, "CONNECTED", 625, 628800, bwp = 2))
        val one = CsiPorts(mapOf(0 to listOf(CsiPorts.Entry(0, 625, 628800, 4, spcell = true, bwp = 1))))
        assertEquals(4 to 0, shown(one, "CONNECTED", 625, 628800, bwp = 0))
        assertEquals(4 to 1, shown(one, "CONNECTED", 625, 628800))
    }

    @Test
    fun noConnectionsPortsInIdle() {
        // A connection that ended without an RRC Release: PCell configured without a PCI, 8 ports, BWP 1.
        val ports = CsiPorts(mapOf(0 to listOf(CsiPorts.Entry(0, null, null, 8, spcell = true, bwp = 1))))
        // O2.de n78 out of service, modem reports IDLE: the old connection's values are dropped.
        assertEquals(null to null, shown(ports, "IDLE"))
        // Connected, or NSA (the NR state is SA's): values kept.
        assertEquals(8 to 1, shown(ports, "CONNECTED"))
        assertEquals(8 to 1, shown(ports, "IDLE", mode = NetworkMode.NR_NSA))
    }

    private fun node(name: String, value: String? = null, vararg children: com.efira.app.modem.asn1.AsnNode) = com.efira.app.modem.asn1.AsnNode(name, value, children.toList())

    private val setup = node("rrcSetup", null, node("masterCellGroup", null, node("spCellConfig", null, node("spCellConfigDedicated", null, node("firstActiveDownlinkBWP-Id", "0")))))

    /** The SA PCell's dedicated config: BWPs [ids], the first active, [fourPortReport]. */
    private fun reconfiguration(vararg ids: Int) = node(
        "rrcReconfiguration", null,
        node("nonCriticalExtension", null, node("masterCellGroup", null, node("cellGroupId", "0"), node(
            "spCellConfig", null, node(
                "spCellConfigDedicated", null,
                node("downlinkBWP-ToAddModList", null, *ids.mapIndexed { at, id -> node("[$at]", null, node("bwp-Id", "$id")) }.toTypedArray()),
                node("firstActiveDownlinkBWP-Id", "${ids.first()}"),
                fourPortReport(),
            ),
        ))),
    )

    /** A CQI report on a 4-port codebook (2 × 2 × 1). */
    private fun fourPortReport() = node("csi-MeasConfig", null, node("setup", null, node("csi-ReportConfigToAddModList", null, node(
        "[0]", null, node("reportConfigId", "0"), node("resourcesForChannelMeasurement", "0"), node("reportQuantity", null, node("cri-RI-PMI-CQI", "")),
        node("codebookConfig", null, node("typeI-SinglePanel", null, node("nrOfAntennaPorts", null, node("moreThanTwo", null, node("n1-n2", null, node("two-one-TypeI-SinglePanel-Restriction", "")))))),
    ))))

    /** LTE's reconfiguration adding the SCG on [pci] / [ssb] with [fourPortReport], as EN-DC does. */
    private fun scgAdded(pci: Int, ssb: Long) = node(
        "rrcConnectionReconfiguration", null, node("nr-SecondaryCellGroupConfig-r15", null, node(
            "rrcReconfiguration", null, node(
                "secondaryCellGroup", null, node("cellGroupId", "1"), node(
                    "spCellConfig", null, node("servCellIndex", "1"),
                    node("reconfigurationWithSync", null, node("spCellConfigCommon", null, node("physCellId", "$pci"),
                        node("downlinkConfigCommon", null, node("frequencyInfoDL", null, node("absoluteFrequencySSB", "$ssb"))))),
                    node("spCellConfigDedicated", null, fourPortReport()),
                ),
            ),
        )),
    )

    private fun lte(name: String) =
        L3Message(++number, number, 1, com.efira.app.modem.qc.L3Layer.LTE_RRC, false, "DL-DCCH", name, null, 453, 1300, ByteArray(0))

    private fun nr(name: String, pci: Int? = null, arfcn: Int? = null) =
        L3Message(++number, number, 1, com.efira.app.modem.qc.L3Layer.NR_RRC, false, "DL-DCCH", name, null, pci, arfcn, ByteArray(0))

    @Test
    fun releasedConnectionStaysOnItsCell() {
        // Telekom.de n1 SA, Qualcomm: the log names the cell of each message.
        var tree = setup
        val tracker = CsiPortsTracker { tree }
        tracker.on(nr("RRC Setup", 517, 431070))
        tree = reconfiguration(1)
        tracker.on(nr("RRC Reconfiguration", 517, 431070))
        assertEquals(4 to 1, shown(tracker.snapshot(), "CONNECTED", 517, 431070))
        // The reading still says idle right after the connection started: its own cell counts.
        assertEquals(4 to 1, shown(tracker.snapshot(), "IDLE", 517, 431070))
        tree = node("rrcRelease")
        tracker.on(nr("RRC Release", 517, 431070))
        // Released: kept on that cell, also before the reading turns idle; another cell gets nothing.
        assertEquals(4 to 1, shown(tracker.snapshot(), "IDLE", 517, 431070))
        assertEquals(4 to 1, shown(tracker.snapshot(), "CONNECTED", 517, 431070))
        assertEquals(null to null, shown(tracker.snapshot(), "IDLE", 518, 431070))
        // A new connection starts on the initial BWP, ports still the released ones until its reconfiguration.
        tree = setup
        tracker.on(nr("RRC Setup", 517, 431070))
        assertEquals(4 to 0, shown(tracker.snapshot(), "CONNECTED", 517, 431070))
        // Its reconfiguration replaces them: two BWPs switched by DCI leave the BWP unknown, not the released 1.
        tree = reconfiguration(1, 2)
        tracker.on(nr("RRC Reconfiguration", 517, 431070))
        assertEquals(4 to null, shown(tracker.snapshot(), "CONNECTED", 517, 431070))
    }

    @Test
    fun releasedConnectionsCellFromTheReading() {
        // Shannon logs RRC without a cell: the SIM's reading names it.
        var tree = setup
        val tracker = CsiPortsTracker { tree }
        tracker.serving(0, NetworkMode.NR_SA, 220 to 154570L)
        tracker.on(nr("RRC Setup"))
        tree = reconfiguration(1)
        tracker.on(nr("RRC Reconfiguration"))
        tree = node("rrcRelease")
        tracker.on(nr("RRC Release"))
        assertEquals(4 to 1, shown(tracker.snapshot(), "IDLE", 220, 154570))
        // A reading without NR carriers moves nothing; reselecting to another cell drops them, also for the return.
        assertEquals(false, tracker.serving(0, NetworkMode.NR_SA, null))
        assertEquals(false, tracker.serving(0, NetworkMode.NR_SA, 220 to 154570L))
        assertEquals(4 to 1, shown(tracker.snapshot(), "IDLE", 220, 154570))
        assertEquals(true, tracker.serving(0, NetworkMode.NR_SA, 221 to 154570L))
        assertEquals(null to null, shown(tracker.snapshot(), "IDLE", 220, 154570))
        // Leaving SA drops them too.
        tree = setup
        tracker.on(nr("RRC Setup"))
        tree = reconfiguration(1)
        tracker.on(nr("RRC Reconfiguration"))
        tree = node("rrcRelease")
        tracker.on(nr("RRC Release"))
        assertEquals(4 to 1, shown(tracker.snapshot(), "IDLE", 221, 154570))
        assertEquals(true, tracker.serving(0, NetworkMode.LTE, null))
        assertEquals(null to null, shown(tracker.snapshot(), "IDLE", 221, 154570))
    }

    @Test
    fun endedSaConnectionLeavesTheScgAlone() {
        // Telekom.de, MediaTek: SA rejected (N1 mode not allowed) with no RRC Release logged, then EN-DC on LTE with its
        // SCG on the same n1 cell. The SA SpCell, known only by the cell its setup came on, must not hide the SCG's ports.
        var tree = setup
        val tracker = CsiPortsTracker { tree }
        tracker.on(nr("RRC Setup", 517, 431070))
        tree = node("rrcConnectionSetup")
        tracker.on(lte("RRC Connection Setup"))
        tree = scgAdded(517, 431070)
        tracker.on(lte("RRC Connection Reconfiguration"))
        assertEquals(4, shown(tracker.snapshot(), "CONNECTED", 517, 431070, NetworkMode.NR_NSA).first)
        // A handover from NR to LTE has no setup: LTE's reconfiguration alone ends the SA one.
        tree = setup
        tracker.on(nr("RRC Setup", 517, 431070))
        tree = scgAdded(517, 431070)
        tracker.on(lte("RRC Connection Reconfiguration"))
        assertEquals(4, shown(tracker.snapshot(), "CONNECTED", 517, 431070, NetworkMode.NR_NSA).first)
        // Re-establishment releases the SCG.
        tree = node("rrcConnectionReestablishment")
        tracker.on(lte("RRC Connection Reestablishment"))
        assertNull(shown(tracker.snapshot(), "CONNECTED", 517, 431070, NetworkMode.NR_NSA).first)
    }
}
