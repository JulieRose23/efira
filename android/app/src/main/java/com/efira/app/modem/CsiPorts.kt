package com.efira.app.modem

import com.efira.app.modem.asn1.AsnNode
import com.efira.app.modem.qc.L3Layer
import com.efira.app.modem.qc.L3Message

/**
 * Tracks the CSI-RS ports of NR serving cells from decoded RRC; no modem reports them. Also keeps each cell's band as
 * RRC names it (first of its band list): Qualcomm logs a carrier's band only when it is configured.
 *
 * RRC sends deltas: AddMod lists replace elements, Release lists remove them, releasing csi-MeasConfig clears it.
 * Ports are those of the NZP CSI-RS resources a CSI report measures the channel on (report → resource config →
 * resource sets → resources), skipping TRS sets and beam reports (L1-RSRP/SINR on one-port resources). A report may
 * measure another serving cell ("carrier"). When its resources are unknown (configured before the app listened), its
 * Type I single-panel codebook gives the count.
 *
 * The active downlink BWP is known only when no switch is possible: a reconfiguration starts on
 * firstActiveDownlinkBWP (RRC Setup on 0), and DCI or the inactivity timer can switch only to another configured BWP.
 * With a second BWP (vodafone.de n78 SA: a same-width power-saving one with PDCCH every 4th slot) or a timer it is
 * unknown here, and only the modem can tell ([com.efira.app.modem.qc.DiagNrCarrier.bwp]). BWPs, with location and SCS
 * for downlink and uplink, survive a handover.
 *
 * Uplink ports (for [nrTxMode]) come from each uplink BWP's PUSCH and SRS: a codebook PUSCH uses the most ports among
 * the codebook set's SRS resources, a non-codebook one as many as its SRS set has resources. While BWPs disagree,
 * nothing is reported (DCI can switch them).
 *
 * Groups: 0 master (NR alone), 1 secondary (EN-DC, from the NR container in LTE's reconfiguration).
 *
 * An NR RRC Release keeps the SpCell's configuration with the cell it was on, so idle on that cell still shows the
 * last connection's ports and BWPs. The next connection's reconfiguration replaces it; a reading on another cell or
 * outside SA drops it. The cell comes from the log (Qualcomm and MediaTek name it), else from signalled identity, else
 * from the SIM's last reading ([serving]): Shannon logs no cell with RRC.
 */
class CsiPortsTracker(private val decode: (L3Message) -> AsnNode?) {
    private class Cell {
        var pci: Int? = null
        var ssb: Long? = null
        var band: Int? = null
        val resources = HashMap<Int, Int>()
        val sets = HashMap<Int, Pair<Boolean, List<Int>>>()
        val configs = HashMap<Int, List<Int>>()
        val reports = HashMap<Int, Report>()
        /** Dedicated downlink BWPs (1–4), the first active one, whether an inactivity timer is set; uplink BWPs. */
        val bwps = java.util.TreeMap<Int, Part>()
        var firstBwp: Int? = null
        var bwpTimer = false
        val upBwps = java.util.TreeMap<Int, Part>()
        /** PUSCH and SRS per uplink BWP (0: the initial BWP's dedicated config). */
        val upMimo = java.util.TreeMap<Int, UpMimo>()
        /** The cell RRC Setup came on (PCI, SSB channel) where RRC itself names none. */
        var heard: Pair<Int, Long>? = null

        /** The only BWP the phone can be in; null when DCI or a timer could have switched it. */
        val bwp: Int? get() = firstBwp?.takeIf { !bwpTimer && (bwps.isEmpty() && it == 0 || bwps.keys == setOf(it)) }

        /** PCI and SSB channel as signalled, else as heard. */
        val identity: Pair<Int, Long>? get() = pci?.let { p -> ssb?.let { p to it } } ?: heard
    }

    private class Report(val config: Int, val carrier: Int, val codebook: Int, val beam: Boolean)

    /**
     * An uplink BWP's PUSCH and SRS: codebook or not (null until known), SRS resource sets (id → usage, resources) and
     * resources (id → ports).
     */
    private class UpMimo {
        var codebook: Boolean? = null
        val sets = HashMap<Int, Pair<String, List<Int>>>()
        val resources = HashMap<Int, Int>()

        /** PUSCH port count; null when the config does not tell. */
        fun ports(): Int? {
            val codebook = codebook ?: return null
            val members = sets.values.filter { it.first == if (codebook) "codebook" else "nonCodebook" }.flatMap { it.second }
            if (members.isEmpty()) return null
            return if (codebook) members.maxOf { resources[it] ?: 0 }.takeIf { it > 0 } else members.size
        }
    }

    /** A BWP's locationAndBandwidth and subcarrier spacing (kHz); null until the network sends them. */
    private class Part(val location: Int?, val scsKhz: Int?)

    private class Group {
        var spcell = -1
        val cells = HashMap<Int, Cell>()
    }

    private val sims = HashMap<Int, Array<Group>>()
    /** Per SIM: the released connection's SpCell, by the cell it was on. */
    private val kept = HashMap<Int, CsiPorts.Entry>()
    /** Per SIM: the NR primary cell of the last reading in SA. */
    private val serving = HashMap<Int, Pair<Int, Long>>()

    /** Returns true when [message] changed the state. */
    @Synchronized
    fun on(message: L3Message): Boolean {
        if (message.uplink == true || (message.layer != L3Layer.LTE_RRC && message.layer != L3Layer.NR_RRC)) return false
        if (message.name !in NAMES) return false
        val tree = decode(message) ?: return false
        val slot = message.sim - 1
        val groups = sims.getOrPut(slot) { Array(GROUPS) { Group() } }
        // The NR cell the log received the message on.
        val on = if (message.layer != L3Layer.NR_RRC) null else message.pci?.let { pci -> message.arfcn?.let { pci to it.toLong() } }
        when (message.name) {
            // New connection: earlier config is gone; RRC Setup carries the master group but not its cell.
            "RRC Setup" -> {
                groups.indices.forEach { groups[it] = Group() }
                tree.all("masterCellGroup").firstOrNull()?.let { apply(groups, it, secondary = false) }
                (on ?: serving[slot])?.let { cell ->
                    val master = groups[0]
                    if (master.spcell < 0) master.spcell = 0
                    master.cells.getOrPut(master.spcell) { Cell() }.heard = cell
                }
                return true
            }
            "RRC Release" -> {
                val master = groups[0]
                master.cells[master.spcell]?.let { cell ->
                    val at = on ?: cell.identity ?: serving[slot] ?: return@let
                    val entry = entry(0, master, master.spcell, cell)
                    // A connection released before any dedicated configuration leaves the earlier one.
                    if (entry.ports != null || entry.parts.isNotEmpty() || entry.upPorts != null) {
                        kept[slot] = CsiPorts.Entry(0, at.first, at.second, entry.ports, true, entry.band, entry.bwp, entry.parts, entry.upPorts, kept = true)
                    }
                }
                groups.indices.forEach { groups[it] = Group() }
                return true
            }
            // Releasing LTE also drops the secondary group.
            "RRC Connection Release" -> { groups[1] = Group(); return true }
            // A new LTE connection leaves no NR one, and re-establishment releases the SCG (TS 36.331 5.3.7.2).
            "RRC Connection Setup", "RRC Connection Reestablishment" -> { groups.indices.forEach { groups[it] = Group() }; return true }
        }
        // LTE connected: only EN-DC's secondary group can be NR's. An NR connection may end without an RRC Release in
        // the log (a registration rejected in SA, a handover to LTE), and its SpCell would match the SCG's cell.
        if (message.layer == L3Layer.LTE_RRC) for (g in groups.indices) if (g != 1 && groups[g].cells.isNotEmpty()) groups[g] = Group()
        // The next connection's configuration replaces the released one.
        if (message.layer == L3Layer.NR_RRC) kept.remove(slot)
        // EN-DC: NR config released, or released and added again.
        tree.all("nr-Config-r15").forEach { config ->
            if (config.child("release") != null) groups[1] = Group()
            if (config.child("setup")?.child("endc-ReleaseAndAdd-r15")?.value == "true") groups[1] = Group()
        }
        val nested = message.layer == L3Layer.LTE_RRC
        // Every NR reconfiguration, including one nested in LTE's container.
        for (ies in tree.all("rrcReconfiguration").filter { it.child("secondaryCellGroup") != null || it.child("nonCriticalExtension") != null || it.child("radioBearerConfig") != null }) {
            if (ies.all("fullConfig").isNotEmpty()) for (g in (if (nested) 1 else 0) until GROUPS) groups[g] = Group()
            ies.child("secondaryCellGroup")?.let { apply(groups, it, secondary = true) }
            ies.child("nonCriticalExtension")?.child("masterCellGroup")?.let { apply(groups, it, secondary = nested) }
        }
        return true
    }

    /**
     * Takes the SIM's reading at [slot]: its [mode] and NR primary cell ([pcell]: PCI, SSB channel; null when the
     * reading lists none). Returns true when the released connection's configuration was dropped.
     */
    @Synchronized
    fun serving(slot: Int, mode: com.efira.app.modem.NetworkMode, pcell: Pair<Int, Long>?): Boolean {
        val sa = mode == com.efira.app.modem.NetworkMode.NR_SA
        if (!sa) serving.remove(slot) else if (pcell != null) serving[slot] = pcell
        val held = kept[slot] ?: return false
        // A reading without NR carriers (none read this round) moves nothing.
        if (sa && (pcell == null || pcell == held.pci to held.ssbArfcn)) return false
        kept.remove(slot)
        return true
    }

    @Synchronized
    fun snapshot(): CsiPorts = CsiPorts(
        (sims.keys + kept.keys).associateWith { slot ->
            sims[slot].orEmpty().flatMapIndexed { g, group -> group.cells.map { (index, cell) -> entry(g, group, index, cell) } } + listOfNotNull(kept[slot])
        },
    )

    private fun entry(g: Int, group: Group, index: Int, cell: Cell): CsiPorts.Entry {
        val up = cell.upMimo.values.mapNotNull { it.ports() }.distinct().singleOrNull()
        return CsiPorts.Entry(g, cell.pci, cell.ssb, ports(group, index), index == group.spcell, cell.band, cell.bwp, parts(cell), up, cell.heard.takeIf { cell.pci == null })
    }

    private fun apply(groups: Array<Group>, config: AsnNode, secondary: Boolean) {
        val id = config.child("cellGroupId")?.value?.toIntOrNull() ?: 0
        if (id !in 0 until GROUPS) return
        // A secondary configuration delivered on its own may still say group 0.
        val group = groups[if (secondary && id == 0) 1 else id]
        config.child("spCellConfig")?.let { sp ->
            val index = sp.child("servCellIndex")?.value?.toIntOrNull() ?: 0
            // With sync = a new SpCell (handover, PSCell change): start over, but keep the BWPs.
            sp.child("reconfigurationWithSync")?.let { sync ->
                val before = group.cells[index]
                group.cells[index] = Cell().also { cell ->
                    if (before != null) {
                        cell.bwps += before.bwps
                        cell.firstBwp = before.firstBwp
                        cell.bwpTimer = before.bwpTimer
                        cell.upBwps += before.upBwps
                        cell.upMimo += before.upMimo
                    }
                }
                sync.child("spCellConfigCommon")?.let { common(group, index, it) }
            }
            group.spcell = index
            sp.child("spCellConfigDedicated")?.let { dedicated(group, index, it) }
        }
        config.child("sCellToReleaseList")?.children?.forEach { item -> item.value?.toIntOrNull()?.let { group.cells.remove(it) } }
        config.child("sCellToAddModList")?.children?.forEach { scell ->
            val index = scell.child("sCellIndex")?.value?.toIntOrNull() ?: return@forEach
            scell.child("sCellConfigCommon")?.let { common(group, index, it) }
            scell.child("sCellConfigDedicated")?.let { dedicated(group, index, it) }
        }
    }

    /** The common config identifies the cell; a different cell at the same index replaces the old state. */
    private fun common(group: Group, index: Int, common: AsnNode) {
        val pci = common.child("physCellId")?.value?.toIntOrNull()
        val frequency = common.child("downlinkConfigCommon")?.child("frequencyInfoDL")
        val ssb = frequency?.child("absoluteFrequencySSB")?.value?.toLongOrNull()
        val band = frequency?.ids("frequencyBandList")?.firstOrNull()
        var cell = group.cells.getOrPut(index) { Cell() }
        if ((pci != null && cell.pci != null && pci != cell.pci) || (ssb != null && cell.ssb != null && ssb != cell.ssb)) {
            cell = Cell().also { group.cells[index] = it }
        }
        if (pci != null) cell.pci = pci
        if (ssb != null) cell.ssb = ssb
        if (band != null) cell.band = band
    }

    private fun dedicated(group: Group, index: Int, dedicated: AsnNode) {
        val cell = group.cells.getOrPut(index) { Cell() }
        changeParts(cell.bwps, dedicated, "downlinkBWP")
        dedicated.child("uplinkConfig")?.let { up ->
            changeParts(cell.upBwps, up, "uplinkBWP")
            up.ids("uplinkBWP-ToReleaseList").forEach(cell.upMimo::remove)
            up.child("initialUplinkBWP")?.let { changeMimo(cell.upMimo.getOrPut(0) { UpMimo() }, it) }
            up.child("uplinkBWP-ToAddModList")?.children?.forEach { part ->
                val id = part.child("bwp-Id")?.value?.toIntOrNull() ?: return@forEach
                part.child("bwp-Dedicated")?.let { changeMimo(cell.upMimo.getOrPut(id) { UpMimo() }, it) }
            }
        }
        dedicated.child("firstActiveDownlinkBWP-Id")?.value?.toIntOrNull()?.let { cell.firstBwp = it }
        // Need R: a configuration without the timer releases it.
        cell.bwpTimer = dedicated.child("bwp-InactivityTimer") != null
        val csi = dedicated.child("csi-MeasConfig") ?: return
        if (csi.child("release") != null) {
            cell.resources.clear(); cell.sets.clear(); cell.configs.clear(); cell.reports.clear()
            return
        }
        val setup = csi.child("setup") ?: return
        setup.ids("nzp-CSI-RS-ResourceToReleaseList").forEach(cell.resources::remove)
        setup.child("nzp-CSI-RS-ResourceToAddModList")?.children?.forEach { resource ->
            val id = resource.child("nzp-CSI-RS-ResourceId")?.value?.toIntOrNull() ?: return@forEach
            val ports = resource.child("resourceMapping")?.child("nrofPorts")?.value?.removePrefix("p")?.toIntOrNull() ?: return@forEach
            cell.resources[id] = ports
        }
        setup.ids("nzp-CSI-RS-ResourceSetToReleaseList").forEach(cell.sets::remove)
        setup.child("nzp-CSI-RS-ResourceSetToAddModList")?.children?.forEach { set ->
            val id = set.child("nzp-CSI-ResourceSetId")?.value?.toIntOrNull() ?: return@forEach
            cell.sets[id] = (set.child("trs-Info") != null) to set.ids("nzp-CSI-RS-Resources")
        }
        setup.ids("csi-ResourceConfigToReleaseList").forEach(cell.configs::remove)
        setup.child("csi-ResourceConfigToAddModList")?.children?.forEach { config ->
            val id = config.child("csi-ResourceConfigId")?.value?.toIntOrNull() ?: return@forEach
            cell.configs[id] = config.child("csi-RS-ResourceSetList")?.child("nzp-CSI-RS-SSB")?.ids("nzp-CSI-RS-ResourceSetList").orEmpty()
        }
        setup.ids("csi-ReportConfigToReleaseList").forEach(cell.reports::remove)
        setup.child("csi-ReportConfigToAddModList")?.children?.forEach { report ->
            val id = report.child("reportConfigId")?.value?.toIntOrNull() ?: return@forEach
            val config = report.child("resourcesForChannelMeasurement")?.value?.toIntOrNull() ?: return@forEach
            // Without "carrier" the report measures its own cell.
            val carrier = report.child("carrier")?.value?.toIntOrNull() ?: index
            // What it reports: CSI (CQI, PMI, RI) or a beam's L1-RSRP / SINR.
            val quantity = report.child("reportQuantity")?.children?.firstOrNull()?.name.orEmpty()
            val beam = quantity == "none" || "RSRP" in quantity || "SINR" in quantity
            cell.reports[id] = Report(config, carrier, singlePanelPorts(report.child("codebookConfig")), beam)
        }
    }

    /**
     * Applies BWP list changes ([prefix] "downlinkBWP" or "uplinkBWP"): releases, then additions and changes. A change
     * without bwp-Common keeps the old one (Need M).
     */
    private fun changeParts(into: MutableMap<Int, Part>, config: AsnNode, prefix: String) {
        config.ids("$prefix-ToReleaseList").forEach(into::remove)
        config.child("$prefix-ToAddModList")?.children?.forEach { part ->
            val id = part.child("bwp-Id")?.value?.toIntOrNull() ?: return@forEach
            val generic = part.child("bwp-Common")?.child("genericParameters")
            into[id] = if (generic == null) into[id] ?: Part(null, null) else Part(
                generic.child("locationAndBandwidth")?.value?.toIntOrNull(),
                generic.child("subcarrierSpacing")?.value?.removePrefix("kHz")?.toIntOrNull(),
            )
        }
    }

    /** Applies an uplink BWP's dedicated config [part] to its PUSCH and SRS (SetupRelease, lists by id). */
    private fun changeMimo(into: UpMimo, part: AsnNode) {
        part.child("pusch-Config")?.let { pusch ->
            if (pusch.child("release") != null) into.codebook = null
            pusch.child("setup")?.child("txConfig")?.value?.let { into.codebook = it == "codebook" }
        }
        val srs = part.child("srs-Config") ?: return
        if (srs.child("release") != null) { into.sets.clear(); into.resources.clear() }
        val setup = srs.child("setup") ?: return
        setup.ids("srs-ResourceSetToReleaseList").forEach(into.sets::remove)
        setup.child("srs-ResourceSetToAddModList")?.children?.forEach { set ->
            val id = set.child("srs-ResourceSetId")?.value?.toIntOrNull() ?: return@forEach
            into.sets[id] = set.child("usage")?.value.orEmpty() to set.ids("srs-ResourceIdList")
        }
        setup.ids("srs-ResourceToReleaseList").forEach(into.resources::remove)
        setup.child("srs-ResourceToAddModList")?.children?.forEach { resource ->
            val id = resource.child("srs-ResourceId")?.value?.toIntOrNull() ?: return@forEach
            into.resources[id] = SRS_PORTS[resource.child("nrofSRS-Ports")?.value] ?: return@forEach
        }
    }

    /** Dedicated downlink BWPs by id, each paired with the uplink BWP of the same id. */
    private fun parts(cell: Cell): List<NrBwp> = cell.bwps.map { (id, down) ->
        val up = cell.upBwps[id]
        NrBwp(id, down.location, down.scsKhz, up?.location, up?.scsKhz)
    }

    /** Ports of the cell at [index]: the maximum over CSI reports measuring it, from resources or else the codebook. */
    private fun ports(group: Group, index: Int): Int? {
        val cell = group.cells[index] ?: return null
        var most = 0
        for (owner in group.cells.values) {
            for (report in owner.reports.values) {
                if (report.carrier != index || report.beam) continue
                var ports = 0
                for (set in cell.configs[report.config].orEmpty()) {
                    val (trs, members) = cell.sets[set] ?: continue
                    if (trs) continue
                    for (member in members) ports = maxOf(ports, cell.resources[member] ?: 0)
                }
                most = maxOf(most, if (ports > 0) ports else report.codebook)
            }
        }
        return most.takeIf { it > 0 }
    }

    private fun AsnNode.child(name: String): AsnNode? = children.firstOrNull { it.name == name }

    /** Every node named [name] in the tree, depth first. */
    private fun AsnNode.all(name: String): List<AsnNode> = buildList {
        fun walk(node: AsnNode) {
            if (node.name == name) add(node)
            node.children.forEach(::walk)
        }
        walk(this@all)
    }

    /** The integers in the list under [name] ("[0] : 28"). */
    private fun AsnNode.ids(name: String): List<Int> = child(name)?.children?.mapNotNull { it.value?.toIntOrNull() }.orEmpty()

    private companion object {
        const val GROUPS = 4
        val NAMES = setOf(
            "RRC Connection Reconfiguration", "RRC Connection Release", "RRC Connection Setup", "RRC Connection Reestablishment",
            "RRC Reconfiguration", "RRC Setup", "RRC Release",
        )
        val SRS_PORTS = mapOf("port1" to 1, "ports2" to 2, "ports4" to 4)
    }
}

/**
 * Port count of a CSI report's Type I single-panel codebook (0 without one): two, or 2 × N1 × N2 cross-polarised,
 * where the n1-n2 choice names the layout ("four-two-TypeI-SinglePanel-Restriction" = 2 × 4 × 2 = 16).
 */
internal fun singlePanelPorts(codebook: AsnNode?): Int {
    fun AsnNode.child(name: String): AsnNode? = children.firstOrNull { it.name == name }
    val panel = codebook?.find("typeI-SinglePanel")?.child("nrOfAntennaPorts") ?: return 0
    if (panel.child("two") != null) return 2
    val layout = panel.child("moreThanTwo")?.child("n1-n2")?.children?.firstOrNull()?.name ?: return 0
    val parts = layout.split("-").take(2).map { PANEL_WORDS[it] ?: return 0 }
    return 2 * parts[0] * parts[1]
}

private val PANEL_WORDS = mapOf("one" to 1, "two" to 2, "three" to 3, "four" to 4, "six" to 6, "eight" to 8, "twelve" to 12, "sixteen" to 16)

/** RRC-configured CSI-RS ports, band and BWPs per cell, by SIM slot (from 0). */
class CsiPorts(private val sims: Map<Int, List<Entry>>) {
    class Entry(
        val group: Int, val pci: Int?, val ssbArfcn: Long?, val ports: Int?, val spcell: Boolean, val band: Int? = null, val bwp: Int? = null,
        val parts: List<NrBwp> = emptyList(),
        /** PUSCH port count, where RRC tells. */
        val upPorts: Int? = null,
        /** For an SpCell without a signalled PCI: the cell its RRC Setup came on (PCI, SSB channel), where known. */
        val heard: Pair<Int, Long>? = null,
        /** The released connection's SpCell, on the cell [pci] / [ssbArfcn] it was on (both known). */
        val kept: Boolean = false,
    )

    /** The band RRC gave the cell [pci] on SSB channel [arfcn]; null when its config was not seen. */
    fun band(slot: Int, pci: Int, arfcn: Long): Int? = sims[slot]?.firstOrNull { it.pci == pci && it.ssbArfcn == arfcn }?.band

    /** CSI-RS ports of the cell [pci] on SSB channel [arfcn] (see [candidates]). */
    fun of(slot: Int, pci: Int, arfcn: Long, primary: Boolean, idle: Boolean = false): Int? = candidates(slot, pci, arfcn, primary, idle).firstNotNullOfOrNull { it.ports }

    /** Active downlink BWP of the cell [pci] on [arfcn] (see [candidates]); null when RRC cannot tell. */
    fun bwp(slot: Int, pci: Int, arfcn: Long, primary: Boolean, idle: Boolean = false): Int? = candidates(slot, pci, arfcn, primary, idle).firstNotNullOfOrNull { it.bwp }

    /** Dedicated BWPs RRC gave the cell [pci] on [arfcn] (see [candidates]); empty until seen. */
    fun parts(slot: Int, pci: Int, arfcn: Long, primary: Boolean, idle: Boolean = false): List<NrBwp> =
        candidates(slot, pci, arfcn, primary, idle).firstOrNull { it.parts.isNotEmpty() }?.parts.orEmpty()

    /** PUSCH ports of the cell [pci] on [arfcn] (see [candidates]); null when RRC does not tell. */
    fun upPorts(slot: Int, pci: Int, arfcn: Long, primary: Boolean, idle: Boolean = false): Int? =
        candidates(slot, pci, arfcn, primary, idle).firstNotNullOfOrNull { it.upPorts }

    /**
     * Finds the cell [pci] on SSB channel [arfcn]: the live configuration first, then the released connection's on that
     * cell. An SpCell ([primary]) whose identity was never signalled (configured before the app listened) falls back to
     * the SpCells without a PCI, master group first. In NR idle ([idle]) the live configuration counts only for the
     * cell its RRC Setup came on (the reading lags behind a new connection): anything else may be a connection that
     * ended without an RRC Release.
     */
    private fun candidates(slot: Int, pci: Int, arfcn: Long, primary: Boolean, idle: Boolean): List<Entry> {
        val cells = sims[slot] ?: return emptyList()
        val kept = cells.filter { it.kept && it.pci == pci && it.ssbArfcn == arfcn }
        val live = cells.firstOrNull {
            !it.kept && (it.pci == null && it.heard == pci to arfcn || !idle && it.pci == pci && (it.ssbArfcn == null || it.ssbArfcn == arfcn))
        }
        if (live != null) return listOf(live) + kept
        if (!primary || idle) return kept
        return cells.filter { !it.kept && it.spcell && it.pci == null }.sortedBy { it.group } + kept
    }

    companion object {
        val NONE = CsiPorts(emptyMap())
    }
}

/**
 * Derives an NR carrier's uplink Tx mode in Qualcomm's terms (SISO, SMSL, SMDL) for modems that do not report it
 * (Shannon), from the most layers sent ([layers]; null if nothing was sent) and the PUSCH ports from RRC ([ports]):
 * two layers = SMDL, one layer on 2+ ports = SMSL, one port = SISO.
 */
fun nrTxMode(layers: Double?, ports: Int?): String? = when {
    layers == null || layers <= 0 -> null
    layers >= 2 -> "SMDL"
    ports == null -> null
    ports >= 2 -> "SMSL"
    else -> "SISO"
}

/**
 * Fills NR carriers from [CsiPorts]: CSI-RS ports; the band when the modem gave none (Qualcomm logs it only when the
 * carrier is configured); the active BWP when the modem does not report it (Shannon, and Qualcomm whose 0xB887 is
 * before 3.11); the BWP list; and an uplink Tx mode from layers and PUSCH ports ([nrTxMode]) when the modem gives
 * none (Shannon).
 *
 * In SA with NR RRC idle only a configuration matched by its cell counts (the released connection's, or a new one
 * whose RRC Setup named it before the reading caught up): a connection left without RRC Release (e.g. under a lock to
 * another network's channel) leaves an SpCell without a PCI that would match any cell.
 */
fun ResolvedSim.withPorts(ports: CsiPorts?): ResolvedSim {
    val diag = sim.diag ?: return this
    fun com.efira.app.modem.qc.DiagNrCarrier.unnamed() = (band ?: 0) == 0
    if (ports == null || diag.nr.isEmpty()) return this
    val idle = sim.mode == NetworkMode.NR_SA && diag.nrRrcState == "IDLE"
    val nr = diag.nr.map { c ->
        val primary = c.pcell != false
        val counted = c.csiPorts ?: ports.of(sim.slot, c.pci, c.arfcn, primary, idle)
        val band = if (c.unnamed()) ports.band(sim.slot, c.pci, c.arfcn) ?: c.band else c.band
        val bwp = c.bwp ?: ports.bwp(sim.slot, c.pci, c.arfcn, primary, idle)
        val parts = ports.parts(sim.slot, c.pci, c.arfcn, primary, idle).ifEmpty { null }
        val txMode = c.ulTxMode ?: nrTxMode(c.ulLayers, ports.upPorts(sim.slot, c.pci, c.arfcn, primary, idle))
        if (counted == c.csiPorts && band == c.band && bwp == c.bwp && parts == c.bwps && txMode == c.ulTxMode) c
        else c.copy(csiPorts = counted, band = band, bwp = bwp, bwps = parts, ulTxMode = txMode)
    }
    if (nr.indices.all { nr[it] === diag.nr[it] }) return this
    return ResolvedSim(sim.copy(diag = diag.copy(nr = nr)), operator, primary, secondary, neighbours)
}
