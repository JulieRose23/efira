package com.efira.app.modem

import com.efira.app.modem.asn1.AsnNode
import com.efira.app.modem.qc.L3Layer
import com.efira.app.modem.qc.L3Message

/**
 * One TDD pattern (tdd-UL-DL-ConfigurationCommon pattern1 or pattern2): period, downlink slots at the start plus
 * downlink symbols of the next slot, uplink slots at the end plus uplink symbols of the slot before them.
 */
data class TddPattern(val periodMs: Double, val downSlots: Int, val downSymbols: Int, val upSlots: Int, val upSymbols: Int)

/**
 * An NR carrier's band and TDD patterns from RRC (none for FDD). [widthMhz] is the carrier's downlink width
 * (frequencyInfoDL scs-SpecificCarrierList): the whole carrier, not the BWP the phone is in. O2.de's n78 is 189 RBs =
 * 70 MHz with a 162-RB initial BWP, and an Exynos 5400 reports 60 MHz there in idle. An SCell's [pci] and SSB channel
 * ([ssbArfcn]) come from its sCellConfigCommon; an SpCell's are in its frame.
 */
data class NrDuplexing(
    val band: Int?,
    val patterns: List<TddPattern>,
    val widthMhz: Int? = null,
    val pci: Int? = null,
    val ssbArfcn: Long? = null,
    /**
     * An SCell's: whether RRC gave it an uplink (sCellConfigDedicated uplinkConfig or supplementaryUplink). Set when the
     * SCell is added; a change can add one (Need M), only release and add takes it away. vodafone.de SA moves the
     * uplink between its n28 and n3 SCells this way within seconds. Null for an SpCell, which always has one.
     */
    val uplink: Boolean? = null,
    /**
     * The cell's limit on transmit power, dBm: frequencyInfoUL p-Max (vodafone.de: 26 on n78, 23 on n28). Null where
     * RRC gave none: then the phone's own maximum applies.
     */
    val pMax: Int? = null,
    /** Paired MIB ssb-SubcarrierOffset for a cell's SIB1; null on dedicated configs and where no MIB was paired. */
    val ssbOffset: Int? = null,
    /**
     * Whether this dedicated config spoke for uplink frequency info (frequencyInfoUL present, or inherited from one
     * that had it): when true and [pMax] is null, p-Max was lifted and must not fall back to an older SIB1.
     */
    val ulInfo: Boolean = true,
)

/** What RRC gave for an NR frequency (keyed by SSB channel): SSB subcarrier spacing (kHz) and band, where given. */
data class SsbCarrier(val spacingKhz: Int?, val band: Int?)

/**
 * A SIM's NR serving-cell frame structure from SA RRC: the active dedicated SpCell ([pci], [ssbOffset], [pcell],
 * [ssbArfcn]) set by reconfigurations with sync, configured SCells by index, and per-cell broadcast caches ([nrSib1],
 * [nrSib1ByNci], [mibOffsets]) populated by MIB and SIB1 without overwriting the active SpCell.
 */
data class NrFrame(
    val pci: Int? = null,
    val ssbOffset: Int? = null,
    val pcell: NrDuplexing? = null,
    val scells: Map<Int, NrDuplexing> = emptyMap(),
    /**
     * cellGroupId and the SpCell's servCellIndex from CellGroupConfig (vodafone.de's n78 PSCell in NSA: group 1,
     * index 16). SA names no index (the PCell's is 0).
     */
    val group: Int? = null,
    val servCellIndex: Int? = null,
    /**
     * The SpCell's SSB channel from its sync (frequencyInfoDL absoluteFrequencySSB, present only for a new frequency,
     * so kept through a sync on the same one). In the SCG it identifies NR-DC's PSCell among carriers sharing its PCI.
     */
    val ssbArfcn: Long? = null,
    /**
     * NSA: whether the anchor's last SIB2 allows NR for its first PLMN (upperLayerIndication-r15; a SIB2 without it
     * means no). Kept through mobility while connected, since no SIB2 is read then.
     */
    val upperLayer: Boolean? = null,
    /**
     * EN-DC: the NR leg's SCG as the reconfigurations carry it, in the same shape: its PSCell ([pci], [pcell]) and
     * SCells. No MIB offset here (a MIB Shannon logs after the leg is added still applies to the MCG). Null while no
     * leg is configured.
     */
    val secondary: NrFrame? = null,
    /**
     * This frame is NR-DC's secondary group: it came in an NR reconfiguration's nr-SCG (mrdc-SecondaryCellGroupConfig),
     * not as EN-DC's leg. An EN-DC leg can outlive a handover from LTE to NR (MobilityFromEUTRACommand is not read).
     */
    val nrdc: Boolean = false,
    /**
     * Every NR frequency RRC named, by SSB channel, with SSB spacing and band where given: measurement objects (NR
     * MeasObjectNR, LTE MeasObjectNR-r15), SIB4 and LTE SIB24 carriers, configured cells (ServingCellConfigCommon),
     * including the SCG. A cell lock needs the SSB spacing, which in FR2 may be 120 or 240 kHz (Verizon's n261: 240); a
     * neighbour on a channel shared by two bands gets the band the network gave the frequency. Kept as long as the SIM
     * is read, since frequencies belong to the network, not a connection. Top-level frame only.
     */
    val ssbCarriers: Map<Long, SsbCarrier> = emptyMap(),
    /**
     * LTE downlink width of each cell, MHz, as RRC gave it when adding the cell as an SCell
     * (radioResourceConfigCommonSCell dl-Bandwidth-r10), by channel and PCI, for carriers the modem gives no width for
     * ([withLteBands]). Widths are per cell, so kept like the frequencies (the newest 64 cells). Top-level frame only.
     */
    val lteWidths: Map<LteCellId, Double> = emptyMap(),
    /**
     * Whether RRC gave each cell an uplink when it last added it as an SCell (radioResourceConfigCommonSCell
     * ul-Configuration-r10), by channel and PCI. Per addition, not per cell: Telekom.de added B3 1444 with one, then
     * re-added it without when NR came beside it. Kept like [lteWidths] ([withLteBands]).
     */
    val lteUplinks: Map<LteCellId, Boolean> = emptyMap(),
    /**
     * Each cell's transmit antenna ports (CRS ports: 1, 2 or 4) as RRC gave them when adding it as an SCell
     * (radioResourceConfigCommonSCell antennaInfoCommon-r10), by channel and PCI. A Dimensity decodes only its PCell's
     * PBCH, so an SCell's count comes from here. Kept like [lteWidths] ([withLteBands]).
     */
    val lteTxPorts: Map<LteCellId, Int> = emptyMap(),
    /**
     * Each SCell's downlink transmission mode (1-10) as RRC last set it (radioResourceConfigDedicatedSCell antennaInfo),
     * by channel and PCI: Shannon names its PCell's only, Qualcomm an SCell's only while it has data. Kept like
     * [lteWidths], but an SCell added without a mode loses the old one ([withLteBands]).
     */
    val lteModes: Map<LteCellId, Int> = emptyMap(),
    /** The cell under each SCell index: a later change names the index alone (mode 4, then 9 in a message of its own). */
    val lteScells: Map<Int, LteCellId> = emptyMap(),
    /**
     * The cell group's limit on the phone's total transmit power, dBm: the smaller of physicalCellGroupConfig's p-NR-FR1
     * and p-UE-FR1 (vodafone.de: 23 in SA and on the NSA leg). Both are Need R: a physicalCellGroupConfig without them
     * lifts the limit.
     */
    val groupPMax: Int? = null,
    /**
     * Each NR cell's broadcast configuration from its SIB1 (band, TDD patterns, carrier width, p-Max), by SSB channel
     * and PCI (the newest 64 cells): scanning a neighbour's SIB1 or camping back on a cell whose SIB1 was already read
     * keeps what that cell broadcast. Top-level frame only.
     */
    val nrSib1: Map<NrCellId, NrDuplexing> = emptyMap(),
    /**
     * Each NR cell's broadcast configuration from its SIB1, by its 36-bit cellIdentity (NCI; the newest 64 cells):
     * matches a SIB1 whose log names no PCI or SSB channel against the reading's own NCI. Top-level frame only.
     */
    val nrSib1ByNci: Map<Long, NrDuplexing> = emptyMap(),
    /**
     * Each NR cell's MIB ssb-SubcarrierOffset where the log names SSB channel and PCI (the newest 64 cells). Top-level
     * frame only.
     */
    val mibOffsets: Map<NrCellId, Int> = emptyMap(),
) {
    /**
     * Broadcast SIB1 configuration for the cell identified by ([ssb], [pci]) when named, else by [nci], checked
     * against [band] (including multi-band carriers sharing [ssb]).
     */
    internal fun sib1For(pci: Int?, ssb: Long?, band: Int?, nci: Long?): NrDuplexing? {
        if (pci != null && ssb != null) {
            nrSib1[NrCellId(ssb, pci)]?.takeIf { fitsNrBand(it.band, ssb, band) }?.let { return it }
        }
        if (nci != null) {
            nrSib1ByNci[nci]?.takeIf {
                fitsNrBand(it.band, ssb, band) &&
                    (it.pci == null || pci == null || it.pci == pci) &&
                    (it.ssbArfcn == null || ssb == null || it.ssbArfcn == ssb)
            }?.let { return it }
        }
        return null
    }

    /** MIB ssb-SubcarrierOffset belonging to [cell]: active sync cell, named MIB cache, or paired SIB1. */
    fun ssbOffsetOf(cell: RadioCell): Int? {
        val pci = cell.pci
        val ssb = cell.arfcn?.toLong()
        if (this.pci != null && pci != null && this.pci == pci &&
            (ssbArfcn == null || ssb == null || ssbArfcn == ssb) &&
            fitsNrBand(pcell?.band, ssb, cell.band)
        ) {
            ssbOffset?.let { return it }
        }
        if (pci != null && ssb != null) {
            mibOffsets[NrCellId(ssb, pci)]?.let { return it }
        }
        return sib1For(pci, ssb, cell.band, cell.cellId)?.ssbOffset
    }

    /** TDD configuration belonging to [cell]: active sync cell or its own SIB1. */
    fun tddOf(cell: RadioCell): NrDuplexing? {
        val pci = cell.pci
        val ssb = cell.arfcn?.toLong()
        if (this.pci != null && pci != null && this.pci == pci &&
            (ssbArfcn == null || ssb == null || ssbArfcn == ssb) &&
            fitsNrBand(pcell?.band, ssb, cell.band)
        ) {
            pcell?.takeIf { it.patterns.isNotEmpty() }?.let { return it }
        }
        return sib1For(pci, ssb, cell.band, cell.cellId)?.takeIf { it.patterns.isNotEmpty() }
    }

    /**
     * Copy of this frame with legacy top-level fields (`pci`, `ssbOffset`, `pcell`, and `secondary.pcell`) resolved
     * for [sim]'s serving NR cell via [ssbOffsetOf] and [tddOf], so JSON viewers reading the dumped frame match the
     * app's NR Config page while keeping all other fields intact.
     */
    fun forView(sim: SimRadio): NrFrame {
        val primary = sim.primary
        if (primary?.rat == Rat.NR) {
            val tdd = tddOf(primary)?.let { d ->
                if (primary.band != null && d.band != null && d.band != primary.band) d.copy(band = primary.band) else d
            }
            return copy(pci = primary.pci, ssbOffset = ssbOffsetOf(primary), pcell = tdd)
        }
        val nsa = primary?.rat == Rat.LTE && (
            sim.mode == NetworkMode.NR_NSA || !sim.diag?.nr.isNullOrEmpty() ||
                sim.cells.any { it.rat == Rat.NR && it.role == CellRole.SECONDARY }
            )
        if (nsa && secondary != null) {
            val leg = (sim.cells.firstOrNull { it.rat == Rat.NR && it.role == CellRole.SECONDARY }
                ?: sim.diag?.nr?.let { list ->
                    list.firstOrNull { it.pcell == true } ?: list.firstOrNull { it.pcell != false } ?: list.firstOrNull()
                }?.let { c ->
                    RadioCell(
                        rat = Rat.NR, role = CellRole.SECONDARY, pci = c.pci, arfcn = c.arfcn.toInt(),
                        band = c.band ?: com.efira.app.modem.qc.nrBandForArfcn(c.arfcn),
                    )
                })?.takeIf { it.pci != null || it.arfcn != null }
            if (leg != null) {
                val tdd = secondary.tddOf(leg)?.let { d ->
                    if (leg.band != null && d.band != null && d.band != leg.band) d.copy(band = leg.band) else d
                }
                return copy(secondary = secondary.copy(pcell = tdd))
            }
        }
        return this
    }

    /** Clears active dedicated connection state while retaining network and per-cell broadcast caches. */
    internal fun withoutDedicated(): NrFrame = copy(
        pci = null, ssbOffset = null, pcell = null, scells = emptyMap(), group = null, servCellIndex = null,
        ssbArfcn = null, secondary = null, groupPMax = null,
    )
}

/**
 * Whether [cellBand] (first entry of a SIB1 or dedicated band list) is compatible with a reading's [band] on [ssb].
 * Accepts multi-band (MFBI) overlap when [cellBand] also holds [ssb].
 */
internal fun fitsNrBand(cellBand: Int?, ssb: Long?, band: Int?): Boolean {
    if (cellBand == null) return true
    if (band != null && cellBand == band) return true
    if (ssb != null) {
        val holding = com.efira.app.modem.qc.nrBandsForArfcn(ssb)
        if (holding.isNotEmpty()) return cellBand in holding
    }
    return band == null
}

/** An LTE cell by its downlink channel and PCI. */
data class LteCellId(val earfcn: Long, val pci: Int)

/** An NR cell by its SSB channel and PCI. */
data class NrCellId(val arfcn: Long, val pci: Int)

/**
 * Builds [NrFrame] from NR signalling as it passes.
 *
 * - MIB: ssb-SubcarrierOffset (the MIB's four bits as is), keyed by (SSB channel, PCI) when named; unnamed MIBs pair
 *   only with an adjacent unnamed SIB1 or an active MCG sync awaiting its MIB.
 * - SIB1: band, TDD patterns, width, p-Max and paired MIB offset (servingCellConfigCommon), stored per (SSB channel,
 *   PCI) when named and per 36-bit cellIdentity (NCI) when present; never overwrites the active dedicated SpCell.
 * - RRC Setup, RRC Reconfiguration: the MCG's CellGroupConfig. A sync (handover) names the new PCell with its
 *   spCellConfigCommon, which lacks patterns on FDD (and the band on the same frequency). The MIB offset belongs to
 *   the old cell unless the sync keeps the PCI (the target cell's unnamed MIB follows within a second). SCells are
 *   added with sCellConfigCommon, changed without it (keeping theirs) and released by index; fullConfig resets them
 *   and NR-DC's SCG. Each SCell's uplink ([NrDuplexing.uplink]) comes from its sCellConfigDedicated.
 * - RRC Setup, RRC Release, RRC Reestablishment: clear the active dedicated SpCell, SCells and NR-DC's SCG while
 *   retaining broadcast caches.
 * - NR-DC on SA: the SCG from the nr-SCG an NR reconfiguration carries, read like EN-DC's (PSCell, SCells); released by
 *   the reconfiguration's mrdc-SecondaryCellGroupConfig (or release and add).
 * - NSA: the SCG from the NR reconfiguration inside LTE's (or logged on its own by some modems), read like the MCG
 *   (PSCell from its sync, SCells by index). LTE's nr-Config release (or release and add) ends it, as does LTE's
 *   connection ending or restarting; an NR RRC Setup means the SIM is on SA. LTE SIB2: whether NR may be added
 *   (upperLayerIndication-r15).
 * - LTE reconfigurations: the downlink width and transmit ports of each cell added as an SCell, whether it got an
 *   uplink ([NrFrame.lteWidths], [NrFrame.lteTxPorts], [NrFrame.lteUplinks]), and its transmission mode, also when
 *   changed later ([NrFrame.lteModes]).
 * - Power limits: each cell's p-Max with its band (SIB1, a sync, sCellConfigCommon; a sync without frequencyInfoUL
 *   inherits only from the active SpCell or the connection's source cell, as for the band), each group's p-NR-FR1 from
 *   its CellGroupConfig, ended by RRC Setup and Release.
 */
class NrFrameTracker(private val decode: (L3Message) -> AsnNode?) {
    private class PendingMib(val at: Long, val offset: Int)
    private class PendingSib1(val at: Long, val ncis: List<Long>)

    private val sims = HashMap<Int, NrFrame>()
    /** Last unnamed MIB per SIM, waiting for an unnamed SIB1 that immediately follows it. */
    private val pendingMib = HashMap<Int, PendingMib>()
    /** Last unnamed SIB1 without a preceding MIB, waiting for a same-ms unnamed MIB right after it. */
    private val pendingSib1 = HashMap<Int, PendingSib1>()
    /** Time of the last MCG sync that left ssbOffset null; cleared on SCG sync, SIB1, or connection end. */
    private val awaitingMcgMib = HashMap<Int, Long>()
    /** Serving NR PCell reported by a reading during the current connection, for intra-frequency HO after RRC Setup. */
    private val connServing = HashMap<Int, RadioCell>()

    /** Records the SIM's serving NR PCell from a reading so an intra-frequency sync after RRC Setup can name its source. */
    @Synchronized
    fun serving(slot: Int, cell: RadioCell?) {
        if (cell == null) connServing.remove(slot) else connServing[slot] = cell
    }

    /** True if [message] changed anything. */
    @Synchronized
    fun on(message: L3Message): Boolean {
        if (message.uplink == true) return false
        val lte = message.layer == L3Layer.LTE_RRC
        val slot = message.sim - 1
        val learned = learn(message, slot) or learnLteScells(message, slot)
        if (if (lte) message.name !in LTE_NAMES else message.layer != L3Layer.NR_RRC || message.name !in NAMES) return learned
        val before = sims[slot] ?: NrFrame()
        val after = when (message.name) {
            // Also NR-DC's SCG (38.331 5.3.7.2: reestablishment releases it; RRC Release ends the connection).
            "RRC Release", "RRC Reestablishment" -> {
                pendingMib.remove(slot)
                pendingSib1.remove(slot)
                awaitingMcgMib.remove(slot)
                connServing.remove(slot)
                before.withoutDedicated()
            }
            // LTE connection ends or restarts: the NR leg goes too (reestablishment releases it, 36.331 5.3.7.2).
            "RRC Connection Release", "RRC Connection Setup", "RRC Connection Reestablishment" -> before.copy(secondary = null)
            else -> {
                val tree = decode(message) ?: return false
                when (message.name) {
                    "MIB" -> onMib(slot, before, message, tree)
                    "SIB1" -> onSib1(slot, before, message, tree)
                    "RRC Connection Reconfiguration" -> leg(slot, before, tree)
                    // LTE SIB2: the first PLMN's entry (36.331: one per SIB1 PLMN, same order).
                    "System Information" -> tree.all("sib2").firstOrNull()?.let { sib2 ->
                        before.copy(upperLayer = sib2.child("plmn-InfoList-r15")?.children?.firstOrNull()?.child("upperLayerIndication-r15")?.value == "true")
                    } ?: before
                    else -> {
                        val base = if (message.name == "RRC Setup") {
                            pendingMib.remove(slot)
                            pendingSib1.remove(slot)
                            awaitingMcgMib.remove(slot)
                            connServing.remove(slot)
                            before.withoutDedicated()
                        } else {
                            before
                        }
                        leg(slot, configured(slot, base, message, tree), tree)
                    }
                }
            }
        }
        if (after == before) return learned
        sims[slot] = after
        return true
    }

    /**
     * Records a MIB's ssb-SubcarrierOffset. Named MIBs are stored in [NrFrame.mibOffsets] and update the active sync
     * cell's offset only when PCI and SSB channel match. Unnamed MIBs pair with an adjacent unnamed SIB1 or an active
     * MCG sync awaiting its MIB; orphan neighbour MIBs and post-SCG-sync MIBs are ignored.
     */
    private fun onMib(slot: Int, before: NrFrame, message: L3Message, tree: AsnNode): NrFrame {
        val offset = tree.find("ssb-SubcarrierOffset")?.value?.toIntOrNull() ?: return before
        val pci = message.pci
        if (pci != null) {
            val arfcn = message.arfcn?.toLong()
            if (arfcn != null) {
                val key = NrCellId(arfcn, pci)
                val mibOffsets = newest(before.mibOffsets, mapOf(key to offset), MAX_NR_CELLS)
                val updateSync = before.pci == pci && (before.ssbArfcn == null || before.ssbArfcn == arfcn)
                return before.copy(mibOffsets = mibOffsets, ssbOffset = if (updateSync) offset else before.ssbOffset)
            }
            if (before.pcell != null && before.pci != null && before.pci != pci) return before
            return before.copy(pci = pci, ssbOffset = offset)
        }
        val waiting = pendingSib1.remove(slot)
        if (waiting != null && message.at == waiting.at) {
            val updates = waiting.ncis.mapNotNull { nci -> before.nrSib1ByNci[nci]?.let { nci to it.copy(ssbOffset = offset) } }.toMap()
            if (updates.isNotEmpty()) {
                return before.copy(nrSib1ByNci = newest(before.nrSib1ByNci, updates, MAX_NR_CELLS))
            }
        }
        pendingMib[slot] = PendingMib(message.at, offset)
        val syncAt = awaitingMcgMib[slot]
        if (tree.find("cellBarred")?.value != "barred" && syncAt != null && before.pci != null && before.ssbOffset == null && message.at - syncAt in 0L..SYNC_MIB_MS) {
            awaitingMcgMib.remove(slot)
            return before.copy(ssbOffset = offset)
        }
        return before
    }

    /**
     * Records a SIB1's servingCellConfigCommon in [NrFrame.nrSib1] (when SSB channel and PCI are named) and in
     * [NrFrame.nrSib1ByNci] (for each 36-bit cellIdentity present), without overwriting the active dedicated SpCell.
     */
    private fun onSib1(slot: Int, before: NrFrame, message: L3Message, tree: AsnNode): NrFrame {
        val common = tree.find("servingCellConfigCommon") ?: return before
        val pci = message.pci
        val arfcn = message.arfcn?.toLong()
        val ncis = sib1Ncis(tree)
        if ((pci == null || arfcn == null) && ncis.isEmpty()) return before
        awaitingMcgMib.remove(slot)
        val pairedOffset = if (pci != null && arfcn != null) {
            before.mibOffsets[NrCellId(arfcn, pci)]
        } else {
            pendingMib.remove(slot)?.takeIf { message.at - it.at in 0L..MIB_SIB1_MS }?.offset
        }
        val cell = duplexing(common, sib = true).copy(pci = pci, ssbArfcn = arfcn, ssbOffset = pairedOffset)
        val nrSib1 = if (pci != null && arfcn != null) {
            newest(before.nrSib1, mapOf(NrCellId(arfcn, pci) to cell), MAX_NR_CELLS)
        } else {
            before.nrSib1
        }
        val nrSib1ByNci = if (ncis.isNotEmpty()) {
            val updates = ncis.associateWith { nci ->
                if (pairedOffset != null) cell else cell.copy(ssbOffset = before.nrSib1ByNci[nci]?.ssbOffset)
            }
            newest(before.nrSib1ByNci, updates, MAX_NR_CELLS)
        } else {
            before.nrSib1ByNci
        }
        if (pci == null && pairedOffset == null && ncis.isNotEmpty()) {
            pendingSib1[slot] = PendingSib1(message.at, ncis)
        } else {
            pendingSib1.remove(slot)
        }
        return before.copy(nrSib1 = nrSib1, nrSib1ByNci = nrSib1ByNci)
    }

    /** Distinct 36-bit cellIdentity values from a SIB1's cellAccessRelatedInfo. */
    private fun sib1Ncis(tree: AsnNode): List<Long> {
        val list = tree.find("cellAccessRelatedInfo")?.child("plmn-IdentityInfoList") ?: return emptyList()
        return list.children.mapNotNull { entry ->
            entry.child("cellIdentity")?.value?.let(com.efira.app.modem.asn1.ReadableTree::bits)?.takeIf { it.second == 36 }?.first
        }.distinct()
    }

    /** Adds the NR frequencies [message] names to its SIM's [NrFrame.ssbCarriers]; true if anything was new. */
    private fun learn(message: L3Message, slot: Int): Boolean {
        val names = if (message.layer == L3Layer.LTE_RRC) LTE_TELLING else if (message.layer == L3Layer.NR_RRC) NR_TELLING else return false
        if (message.name !in names) return false
        val told = ssbCarriers(decode(message) ?: return false)
        if (told.isEmpty()) return false
        val before = sims[slot] ?: NrFrame()
        val merged = LinkedHashMap(before.ssbCarriers)
        for ((channel, carrier) in told) {
            val was = merged.remove(channel)
            merged[channel] = SsbCarrier(carrier.spacingKhz ?: was?.spacingKhz, carrier.band ?: was?.band)
        }
        while (merged.size > MAX_FREQUENCIES) merged.remove(merged.keys.first())
        if (merged == before.ssbCarriers) return false
        sims[slot] = before.copy(ssbCarriers = merged)
        return true
    }

    /**
     * Adds widths, transmit ports and uplinks of LTE cells an RRC Connection Reconfiguration adds as SCells
     * ([NrFrame.lteWidths], [NrFrame.lteTxPorts], [NrFrame.lteUplinks]): each sCellToAddModList-r10 (and -Ext-r13)
     * entry with its cell (cellIdentification: PCI and channel; channels above 65535 in dl-CarrierFreq-v1090) and common
     * part. A cell changed without them keeps them. An entry without a cell changes the SCell of its index: its
     * transmission mode ([NrFrame.lteModes]). True if any is new.
     */
    private fun learnLteScells(message: L3Message, slot: Int): Boolean {
        if (message.layer != L3Layer.LTE_RRC || message.name != "RRC Connection Reconfiguration") return false
        val tree = decode(message) ?: return false
        val widths = LinkedHashMap<LteCellId, Double>()
        val uplinks = LinkedHashMap<LteCellId, Boolean>()
        val ports = LinkedHashMap<LteCellId, Int>()
        val before = sims[slot] ?: NrFrame()
        val scells = HashMap(before.lteScells)
        var modes = before.lteModes
        for (item in tree.all("sCellToAddModList-r10").flatMap { it.children } + tree.all("sCellToAddModListExt-r13").flatMap { it.children }) {
            val index = (item.child("sCellIndex-r10") ?: item.child("sCellIndex-r13"))?.value?.toIntOrNull()
            val mode = item.find("transmissionMode-r10")?.value?.let(::transmissionMode)
            val identity = item.child("cellIdentification-r10") ?: item.child("cellIdentification-r13")
            if (identity == null) {
                val cell = scells[index ?: continue] ?: continue
                if (mode != null) modes = newest(modes, mapOf(cell to mode))
                continue
            }
            val earfcn = (item.child("dl-CarrierFreq-v1090") ?: identity.child("dl-CarrierFreq-r10") ?: identity.child("dl-CarrierFreq-r13"))
                ?.value?.toLongOrNull() ?: continue
            val pci = (identity.child("physCellId-r10") ?: identity.child("physCellId-r13"))?.value?.toIntOrNull() ?: continue
            val cell = LteCellId(earfcn, pci)
            if (index != null) scells[index] = cell
            modes = if (mode != null) newest(modes, mapOf(cell to mode)) else modes - cell
            val common = item.child("radioResourceConfigCommonSCell-r10") ?: item.child("radioResourceConfigCommonSCell-r13") ?: continue
            uplinks[cell] = common.child("ul-Configuration-r10") != null
            val down = common.child("nonUL-Configuration-r10")
            LTE_WIDTHS[down?.child("dl-Bandwidth-r10")?.value]?.let { widths[cell] = it }
            LTE_TX_PORTS[down?.child("antennaInfoCommon-r10")?.child("antennaPortsCount")?.value]?.let { ports[cell] = it }
        }
        val after = before.copy(
            lteWidths = newest(before.lteWidths, widths), lteUplinks = newest(before.lteUplinks, uplinks), lteTxPorts = newest(before.lteTxPorts, ports),
            lteModes = modes, lteScells = scells,
        )
        if (after == before) return false
        sims[slot] = after
        return true
    }

    /** "tm4" → 4, "tm9-v1020" → 9. */
    private fun transmissionMode(name: String): Int? = name.removePrefix("tm").substringBefore('-').toIntOrNull()?.takeIf { it in 1..10 }

    /** [kept] with [told] put last (the newest), at most [limit]. */
    private fun <K, V> newest(kept: Map<K, V>, told: Map<K, V>, limit: Int = MAX_LTE_CELLS): Map<K, V> {
        if (told.isEmpty()) return kept
        val merged = LinkedHashMap(kept)
        for ((cell, value) in told) {
            merged.remove(cell)
            merged[cell] = value
        }
        while (merged.size > limit) merged.remove(merged.keys.first())
        return merged
    }

    /**
     * Frequencies a decoded message names with SSB spacing or band, anywhere in it, including an SCG inside an NR or
     * LTE reconfiguration: NR MeasObjectNR (ssbFrequency, ssbSubcarrierSpacing, freqBandIndicatorNR), SIB4
     * InterFreqCarrierFreqInfo (dl-CarrierFreq, first band), ServingCellConfigCommon (frequencyInfoDL
     * absoluteFrequencySSB and first band, ssbSubcarrierSpacing), LTE MeasObjectNR-r15 and SIB24 CarrierFreqNR-r15
     * (carrierFreq-r15, subcarrierSpacingSSB-r15, bandNR-r15 / multiBandInfoList-r15).
     */
    private fun ssbCarriers(tree: AsnNode): Map<Long, SsbCarrier> {
        val found = LinkedHashMap<Long, SsbCarrier>()
        fun note(channel: Long?, spacing: Int?, band: Int?) {
            if (channel == null || (spacing == null && band == null)) return
            val was = found[channel]
            found[channel] = SsbCarrier(spacing ?: was?.spacingKhz, band ?: was?.band)
        }
        fun firstBand(list: AsnNode?): Int? = list?.children?.firstOrNull()?.let { it.value ?: it.child("freqBandIndicatorNR")?.value }?.toIntOrNull()
        fun walk(node: AsnNode) {
            node.child("ssbFrequency")?.value?.toLongOrNull()?.let { channel ->
                note(channel, khz(node.child("ssbSubcarrierSpacing")), node.find("freqBandIndicatorNR")?.value?.toIntOrNull())
            }
            node.child("dl-CarrierFreq")?.value?.toLongOrNull()?.let { channel ->
                note(channel, khz(node.child("ssbSubcarrierSpacing")), firstBand(node.child("frequencyBandList")))
            }
            node.child("downlinkConfigCommon")?.child("frequencyInfoDL")?.let { info ->
                note(info.child("absoluteFrequencySSB")?.value?.toLongOrNull(), khz(node.child("ssbSubcarrierSpacing")), firstBand(info.child("frequencyBandList")))
            }
            node.child("carrierFreq-r15")?.value?.toLongOrNull()?.let { channel ->
                val spacing = khz(node.child("subcarrierSpacingSSB-r15"))
                val band = node.find("bandNR-r15")?.let { it.value ?: it.child("setup")?.value }?.toIntOrNull()
                    ?: node.child("multiBandInfoList-r15")?.children?.firstOrNull()?.value?.toIntOrNull()
                if (spacing != null) note(channel, spacing, band)
            }
            node.children.forEach(::walk)
        }
        walk(tree)
        return found
    }

    /** "kHz240" → 240. */
    private fun khz(node: AsnNode?): Int? = node?.value?.removePrefix("kHz")?.toIntOrNull()

    @Synchronized
    fun snapshot(): Map<Int, NrFrame> = HashMap(sims)

    private fun configured(slot: Int, before: NrFrame, message: L3Message, tree: AsnNode): NrFrame {
        val group = tree.find("masterCellGroup") ?: return before
        val base = if (fullConfig(tree)) before.copy(scells = emptyMap(), secondary = null) else before
        val source = if (message.pci != null && message.arfcn != null) NrCellId(message.arfcn.toLong(), message.pci) else null
        val serving = if (source == null) connServing[slot] else null
        val (after, synced) = grouped(base, group, source, serving)
        if (synced) {
            pendingMib.remove(slot)
            pendingSib1.remove(slot)
            connServing.remove(slot)
            if (after.ssbOffset == null && after.pci != null) awaitingMcgMib[slot] = message.at else awaitingMcgMib.remove(slot)
        }
        return after
    }

    /**
     * Whether the message itself asks for the full configuration (38.331 5.3.5.11: whatever was configured before goes,
     * NR-DC's SCG too), not only the SCG's reconfiguration inside it.
     */
    private fun fullConfig(node: AsnNode): Boolean =
        node.name == "fullConfig" || (node.name != "mrdc-SecondaryCellGroupConfig" && node.children.any(::fullConfig))

    /**
     * The NSA leg: released (or released for re-adding) by LTE's nr-Config, then updated from each SCG in an NR
     * reconfiguration in the message: the one inside LTE's, or the message itself.
     */
    private fun leg(slot: Int, before: NrFrame, tree: AsnNode): NrFrame {
        var secondary = before.secondary
        for (config in tree.all("nr-Config-r15")) {
            if (config.child("release") != null || config.child("setup")?.child("endc-ReleaseAndAdd-r15")?.value == "true") secondary = null
        }
        // NR-DC: the NR reconfiguration's own SCG release (or release and add).
        for (config in tree.all("mrdc-SecondaryCellGroupConfig")) {
            if (config.child("release") != null || config.child("setup")?.child("mrdc-ReleaseAndAdd")?.value == "true") secondary = null
        }
        val nrdcIes = tree.all("nr-SCG").flatMap { it.all("rrcReconfiguration") }
        var anySync = false
        for (ies in tree.all("rrcReconfiguration")) {
            val group = ies.child("secondaryCellGroup") ?: continue
            val nrdc = nrdcIes.any { it === ies }
            // A group of the other kind is not built upon.
            val frame = secondary?.takeIf { it.nrdc == nrdc } ?: NrFrame(nrdc = nrdc)
            val (updated, synced) = grouped(if (ies.all("fullConfig").isNotEmpty()) frame.copy(scells = emptyMap()) else frame, group)
            secondary = updated
            if (synced) anySync = true
        }
        if (anySync) {
            awaitingMcgMib.remove(slot)
            pendingMib.remove(slot)
            pendingSib1.remove(slot)
        }
        return if (secondary == before.secondary) before else before.copy(secondary = secondary)
    }

    /**
     * Applies a CellGroupConfig: a sync names a new SpCell; SCells are released and added by index. Returns the new
     * frame and whether a reconfigurationWithSync was applied.
     */
    private fun grouped(before: NrFrame, group: AsnNode, source: NrCellId? = null, serving: RadioCell? = null): Pair<NrFrame, Boolean> {
        var frame = before
        var synced = false
        group.child("cellGroupId")?.value?.toIntOrNull()?.let { frame = frame.copy(group = it) }
        group.child("spCellConfig")?.child("servCellIndex")?.value?.toIntOrNull()?.let { frame = frame.copy(servCellIndex = it) }
        group.child("physicalCellGroupConfig")?.let { physical ->
            frame = frame.copy(groupPMax = listOfNotNull(physical.child("p-NR-FR1"), physical.child("p-UE-FR1")).mapNotNull { it.value?.toIntOrNull() }.minOrNull())
        }
        group.child("spCellConfig")?.child("reconfigurationWithSync")?.child("spCellConfigCommon")?.let { common ->
            synced = true
            val pci = common.child("physCellId")?.value?.toIntOrNull()
            val same = pci != null && pci == frame.pci
            val hasUl = common.child("uplinkConfigCommon")?.child("frequencyInfoUL") != null
            // An intra-frequency handover omits frequencyInfoDL/UL: inherit only from the active SpCell, named source
            // cell, or the current connection's serving cell matched by its own SIB1, never from a neighbour's SIB1.
            val inherited = frame.pcell
                ?: source?.let { frame.nrSib1[it] }
                ?: serving?.let { frame.sib1For(it.pci, it.arfcn?.toLong(), it.band, it.cellId) }
            val pcell = duplexing(common, sib = false).let { told ->
                if (told.band != null) told else told.copy(band = inherited?.band, widthMhz = told.widthMhz ?: inherited?.widthMhz)
            }.let { told ->
                if (hasUl) told.copy(ulInfo = true)
                else if (told.band == null || inherited?.band == null || told.band == inherited.band) {
                    told.copy(pMax = inherited?.pMax, ulInfo = inherited?.ulInfo == true)
                } else {
                    told.copy(ulInfo = false)
                }
            }
            val ssb = common.child("downlinkConfigCommon")?.child("frequencyInfoDL")?.child("absoluteFrequencySSB")?.value?.toLongOrNull()
                ?: frame.ssbArfcn ?: source?.arfcn ?: serving?.arfcn?.toLong()
            val offset = if (same) frame.ssbOffset else if (pci != null && ssb != null) frame.mibOffsets[NrCellId(ssb, pci)] else null
            frame = frame.copy(pci = pci, ssbOffset = offset, pcell = pcell, ssbArfcn = ssb)
        }
        val scells = frame.scells.toMutableMap()
        group.child("sCellToReleaseList")?.children?.forEach { item -> item.value?.toIntOrNull()?.let(scells::remove) }
        group.child("sCellToAddModList")?.children?.forEach { entry ->
            val index = entry.child("sCellIndex")?.value?.toIntOrNull() ?: return@forEach
            val dedicated = entry.child("sCellConfigDedicated")
            val uplink = dedicated != null && (dedicated.child("uplinkConfig") != null || dedicated.child("supplementaryUplink") != null)
            val common = entry.child("sCellConfigCommon")
            if (common != null) {
                scells[index] = duplexing(common, sib = false).copy(
                    pci = common.child("physCellId")?.value?.toIntOrNull(),
                    ssbArfcn = common.child("downlinkConfigCommon")?.child("frequencyInfoDL")?.child("absoluteFrequencySSB")?.value?.toLongOrNull(),
                    uplink = uplink,
                )
            } else if (uplink) {
                scells[index]?.let { scells[index] = it.copy(uplink = true) }
            }
        }
        return frame.copy(scells = scells) to synced
    }

    /**
     * Band, patterns, width and p-Max from a ServingCellConfigCommon (SIB1's band list holds NR-MultiBandInfo, RRC's the
     * band).
     */
    private fun duplexing(common: AsnNode, sib: Boolean): NrDuplexing {
        val first = common.child("downlinkConfigCommon")?.child("frequencyInfoDL")?.child("frequencyBandList")?.children?.firstOrNull()
        val band = (if (sib) first?.child("freqBandIndicatorNR")?.value else first?.value ?: first?.child("freqBandIndicatorNR")?.value)?.toIntOrNull()
        val pMax = common.child("uplinkConfigCommon")?.child("frequencyInfoUL")?.child("p-Max")?.value?.toIntOrNull()
        return NrDuplexing(band, patterns(common.child("tdd-UL-DL-ConfigurationCommon")), widthMhz(common, band), pMax = pMax)
    }

    /**
     * Carrier downlink width, MHz, from its RBs at the initial downlink BWP's spacing (TS 38.101-1 / -2 table
     * 5.3.2-1); null without frequencyInfoDL or if the RB count matches no width.
     */
    private fun widthMhz(common: AsnNode, band: Int?): Int? {
        val down = common.child("downlinkConfigCommon") ?: return null
        val carriers = down.child("frequencyInfoDL")?.child("scs-SpecificCarrierList")?.children.orEmpty()
        val spacing = khz(down.child("initialDownlinkBWP")?.child("genericParameters")?.child("subcarrierSpacing"))
        val carrier = carriers.firstOrNull { khz(it.child("subcarrierSpacing")) == spacing } ?: carriers.firstOrNull() ?: return null
        val blocks = carrier.child("carrierBandwidth")?.value?.toIntOrNull() ?: return null
        val scs = khz(carrier.child("subcarrierSpacing")) ?: return null
        val range = if (band != null && band >= 257) 2 else 1
        return NR_WIDTHS.firstOrNull { com.efira.app.modem.qc.nrMaxResourceBlocks(range, scs, it) == blocks }
    }

    private fun patterns(tdd: AsnNode?): List<TddPattern> =
        listOfNotNull(tdd?.child("pattern1"), tdd?.child("pattern2")).mapNotNull { pattern ->
            // Rel-15's 3 ms and 4 ms periods come in an extension next to the original field.
            val period = (pattern.child("dl-UL-TransmissionPeriodicity-v1530") ?: pattern.child("dl-UL-TransmissionPeriodicity"))
                ?.value?.removePrefix("ms")?.replace('p', '.')?.toDoubleOrNull() ?: return@mapNotNull null
            fun count(name: String) = pattern.child(name)?.value?.toIntOrNull()
            TddPattern(
                period, count("nrofDownlinkSlots") ?: return@mapNotNull null, count("nrofDownlinkSymbols") ?: 0,
                count("nrofUplinkSlots") ?: return@mapNotNull null, count("nrofUplinkSymbols") ?: 0,
            )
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

    private companion object {
        /** Allowed NR carrier widths, MHz (TS 38.101-1, -2). */
        private val NR_WIDTHS = listOf(5, 10, 15, 20, 25, 30, 35, 40, 45, 50, 60, 70, 80, 90, 100, 200, 400)

        val NAMES = setOf("MIB", "SIB1", "RRC Setup", "RRC Reconfiguration", "RRC Release", "RRC Reestablishment")
        /** Messages that may name frequencies with SSB spacing or band ([learn]). */
        val NR_TELLING = setOf("RRC Setup", "RRC Reconfiguration", "RRC Resume", "SIB4", "System Information")
        val LTE_TELLING = setOf("RRC Connection Reconfiguration", "RRC Connection Resume", "System Information")
        /** Max frequencies kept per SIM; the oldest is dropped first. */
        const val MAX_FREQUENCIES = 64
        /** Max LTE cell widths kept per SIM; the oldest is dropped first. */
        const val MAX_LTE_CELLS = 64
        /** Max NR cells' SIB1 configs / MIB offsets kept per SIM; the oldest is dropped first. */
        const val MAX_NR_CELLS = 64
        /** Max delay, ms, from an unnamed MIB to its paired unnamed SIB1: measured pairs arrive within 450 ms (most within 100 ms). */
        const val MIB_SIB1_MS = 1_000L
        /** Max delay, ms, from an MCG sync without an offset to its target cell's unnamed MIB: measured sync-to-MIB arrivals are 0–100 ms. */
        const val SYNC_MIB_MS = 1_000L
        /** LTE downlink widths, MHz, by dl-Bandwidth value (RB count). */
        val LTE_WIDTHS = mapOf("n6" to 1.4, "n15" to 3.0, "n25" to 5.0, "n50" to 10.0, "n75" to 15.0, "n100" to 20.0)
        /** LTE transmit antenna ports by antennaPortsCount value (36.331 AntennaInfoCommon). */
        val LTE_TX_PORTS = mapOf("an1" to 1, "an2" to 2, "an4" to 4)
        val LTE_NAMES = setOf(
            "RRC Connection Reconfiguration", "RRC Connection Release", "RRC Connection Setup", "RRC Connection Reestablishment", "System Information",
        )
    }
}
