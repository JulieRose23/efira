package com.efira.app.modem

import com.efira.app.modem.qc.DiagCarrier
import com.efira.app.modem.qc.DiagNrCarrier
import com.efira.app.modem.qc.NrLayerRates

/*
 * Holds carrier figures through reading windows that carry none (also in RRC idle). The modem reports scheduling per
 * window, so a second without a grant or assignment has no power, BLER, RB, MCS or modulation, and the figures would
 * flicker to dashes whenever a connection goes quiet.
 *
 * Per-window amounts read 0 when nothing was sent: rates, grants, RBs, BLER (no failed block), modulation shares. Link
 * state (powers and headroom, MIMO and rank, MCS and modulation, CQI, bits per block) keeps its last value. A carrier
 * keeps its figures while it stays the same cell in the modem's list: one that leaves the list (SCell released, NR leg
 * dropped) takes them along, and a new cell (handover, reselection) starts empty. A figure the SIM's modem never
 * reported is not invented.
 */

/** A held carrier: NR by SSB channel and PCI, LTE by position in the modem's list, channel and PCI. */
data class HeldCarrier(val nr: Boolean, val place: Int, val channel: Long?, val pci: Int?) {
    companion object {
        fun of(carrier: DiagNrCarrier) = HeldCarrier(true, 0, carrier.arfcn, carrier.pci)
        fun of(carrier: DiagCarrier) = HeldCarrier(false, carrier.slot, carrier.earfcn, carrier.pci)

        /** The NR cell group's per-layer rates (PDCP, RLC, MAC), held while the SIM has an NR carrier. */
        val NR_LAYERS = HeldCarrier(true, -1, null, null)
    }
}

/** A held figure. [zero]: a per-window amount, 0 when nothing was sent; otherwise the last value is kept. */
enum class HeldFigure(val zero: Boolean = false) {
    UL_POWER, UL_PUCCH, UL_SRS, UL_MCS, UL_MODULATION, UL_LAYERS, UL_TX_MODE, UL_HEADROOM, UL_TP_PRB, UL_ANTENNAS, UL_HOPPING,
    UL_BLER(true), UL_RBS(true), UL_MODS(true),
    RX_ANTENNAS, TX_ANTENNAS, TRANSMISSION_MODE, DL_MCS, DL_MODULATION, DL_LAYERS, DL_RANK, CQI, CQI_1, PMI, REPORTED_RANK,
    CW_MCS, CW_MODULATION, DL_TP_PRB,
    DL_BLER(true), DL_RBS(true), DL_MODS(true), DL_RANKS(true),
    PDCP_DOWN(true), PDCP_UP(true), RLC_DOWN(true), RLC_UP(true), MAC_DOWN(true), MAC_UP(true),
}

/** A carrier's figures by kind: the window's own, or the last held. */
typealias Figures = Map<HeldFigure, Any>

private fun MutableMap<HeldFigure, Any>.putIf(figure: HeldFigure, value: Any?) {
    if (value != null) this[figure] = value
}

private fun figuresOf(c: DiagNrCarrier): Figures = buildMap {
    putIf(HeldFigure.UL_POWER, c.ulPower); putIf(HeldFigure.UL_PUCCH, c.ulPucch); putIf(HeldFigure.UL_SRS, c.ulSrs)
    putIf(HeldFigure.UL_MCS, c.ulMcs); putIf(HeldFigure.UL_MODULATION, c.ulModulation); putIf(HeldFigure.UL_LAYERS, c.ulLayers)
    putIf(HeldFigure.UL_TX_MODE, c.ulTxMode); putIf(HeldFigure.UL_HEADROOM, c.ulHeadroom); putIf(HeldFigure.UL_TP_PRB, c.ulTpPrb)
    putIf(HeldFigure.UL_BLER, c.ulBler); putIf(HeldFigure.UL_RBS, c.ulRbs); putIf(HeldFigure.UL_MODS, c.ulMods)
    putIf(HeldFigure.RX_ANTENNAS, c.rxAntennas); putIf(HeldFigure.DL_MCS, c.mcs); putIf(HeldFigure.DL_MODULATION, c.modulation)
    putIf(HeldFigure.DL_LAYERS, c.layers); putIf(HeldFigure.DL_RANK, c.ri); putIf(HeldFigure.CQI, c.cqi); putIf(HeldFigure.DL_TP_PRB, c.dlTpPrb)
    putIf(HeldFigure.DL_BLER, c.bler); putIf(HeldFigure.DL_RBS, c.rbs); putIf(HeldFigure.DL_MODS, c.mods)
}

private fun figuresOf(c: DiagCarrier): Figures = buildMap {
    putIf(HeldFigure.UL_POWER, c.ulPower); putIf(HeldFigure.UL_PUCCH, c.ulPucch); putIf(HeldFigure.UL_MCS, c.ulMcs)
    putIf(HeldFigure.UL_MODULATION, c.ulModulation); putIf(HeldFigure.UL_ANTENNAS, c.ulAntennas); putIf(HeldFigure.UL_HOPPING, c.ulHopping)
    putIf(HeldFigure.UL_BLER, c.ulBler); putIf(HeldFigure.UL_RBS, c.ulRbs); putIf(HeldFigure.UL_MODS, c.ulMods)
    putIf(HeldFigure.RX_ANTENNAS, c.rxAntennas); putIf(HeldFigure.TX_ANTENNAS, c.txAntennas); putIf(HeldFigure.TRANSMISSION_MODE, c.transmissionMode)
    putIf(HeldFigure.DL_MCS, c.mcs); putIf(HeldFigure.DL_MODULATION, c.modulation); putIf(HeldFigure.DL_LAYERS, c.layers)
    putIf(HeldFigure.DL_RANK, c.rank); putIf(HeldFigure.CQI, c.cqi0); putIf(HeldFigure.CQI_1, c.cqi1); putIf(HeldFigure.PMI, c.pmi)
    putIf(HeldFigure.REPORTED_RANK, c.reportedRank); putIf(HeldFigure.CW_MCS, c.cwMcs); putIf(HeldFigure.CW_MODULATION, c.cwModulation)
    putIf(HeldFigure.DL_BLER, c.bler); putIf(HeldFigure.DL_RBS, c.rbs); putIf(HeldFigure.DL_MODS, c.mods); putIf(HeldFigure.DL_RANKS, c.ranks)
}

private fun figuresOf(layers: NrLayerRates?): Figures = buildMap {
    if (layers == null) return@buildMap
    putIf(HeldFigure.PDCP_DOWN, layers.pdcpDown); putIf(HeldFigure.PDCP_UP, layers.pdcpUp); putIf(HeldFigure.RLC_DOWN, layers.rlcDown)
    putIf(HeldFigure.RLC_UP, layers.rlcUp); putIf(HeldFigure.MAC_DOWN, layers.macDown); putIf(HeldFigure.MAC_UP, layers.macUp)
}

/** Per SIM slot: what each carrier lacks in the current reading and last had, for filling in. */
class LinkHeld(val bySim: Map<Int, Map<HeldCarrier, Figures>>) {
    override fun equals(other: Any?) = other is LinkHeld && other.bySim == bySim
    override fun hashCode() = bySim.hashCode()

    companion object {
        val NONE = LinkHeld(emptyMap())
    }
}

/**
 * A carrier in the reading: its figures, whether it is the primary cell, whether nothing went down or up in the window,
 * and whether it has its own uplink ([up]: the primary cell, or an LTE SCell configured with one).
 */
private class Seen(val carrier: HeldCarrier, val figures: Figures, val primary: Boolean, val quietDown: Boolean, val quietUp: Boolean, val up: Boolean = primary)

/** Per-window amounts, down and up: 0 in a window with nothing sent. */
private val DOWN_AMOUNTS = setOf(HeldFigure.DL_BLER, HeldFigure.DL_RBS, HeldFigure.DL_MODS, HeldFigure.DL_RANKS)
private val UP_AMOUNTS = setOf(HeldFigure.UL_BLER, HeldFigure.UL_RBS, HeldFigure.UL_MODS)

/** All of the uplink's figures. */
private val UP_FIGURES = UP_AMOUNTS + setOf(
    HeldFigure.UL_POWER, HeldFigure.UL_PUCCH, HeldFigure.UL_SRS, HeldFigure.UL_MCS, HeldFigure.UL_MODULATION, HeldFigure.UL_LAYERS,
    HeldFigure.UL_TX_MODE, HeldFigure.UL_HEADROOM, HeldFigure.UL_TP_PRB,
)

/** Figures of the uplink's blocks: unknown where it was counted without them ([com.efira.app.modem.qc.DiagStats.lteUpPartial]). */
private val OF_UP_BLOCKS = UP_AMOUNTS + setOf(HeldFigure.UL_MCS, HeldFigure.UL_MODULATION)

/** LTE amounts the source says its modem counts ([com.efira.app.modem.qc.DiagStats.lteDownCounted] …), each as 0. */
private fun lteCounted(diag: com.efira.app.modem.qc.DiagStats): Figures = buildMap {
    if (diag.lteDownCounted) { put(HeldFigure.DL_BLER, 0.0); put(HeldFigure.DL_RBS, 0.0) }
    if (diag.lteDownModsCounted) put(HeldFigure.DL_MODS, List(5) { 0L })
    if (diag.lteUpCounted) { put(HeldFigure.UL_BLER, 0.0); put(HeldFigure.UL_RBS, 0.0) }
    if (diag.lteUpModsCounted) put(HeldFigure.UL_MODS, List(5) { 0L })
}

/**
 * Tracks a session's readings in time order with each carrier's last figures. [on] returns what the reading's carriers
 * lack, when that changes; a session stores only those changes (a transfer's windows carry their own figures, a quiet
 * stretch or idle needs one).
 *
 * Amounts read 0 also for a carrier that has had none yet (an SCell unscheduled since it was added, a new cell after a
 * handover) once the SIM's modem has reported that figure for any carrier: it counts it, so nothing counted means
 * nothing sent. Downlink zeros go to SCells only when the modem counts carriers separately (a group counted as one
 * leaves its SCells nothing of their own); uplink zeros only to the primary cell (an SCell has uplink only when the
 * network configures it, and then it has figures of its own).
 *
 * An NR PCell that becomes an SCell (the network swaps the two carriers) drops its uplink figures: they were the PCell's,
 * and as an SCell it may have no uplink, yet an SCell with figures is listed as one that sends
 * ([com.efira.app.modem.qc.DiagNrCarrier.goesUp]). The figures of the window it changes in are the PCell's too.
 *
 * A source that counts no carrier by itself ([com.efira.app.modem.qc.DiagStats.ratesMeasured] false) gives amounts for
 * some carriers only, so a carrier it never gave one for has none here either, and no rate is ever 0 for want of it.
 *
 * Where the source says its scheduler was read ([com.efira.app.modem.qc.DiagStats.lteDownCounted] …, Shannon LTE), an
 * LTE carrier with nothing reported reads 0 from the session's first second, so a connection that starts quiet does
 * not wait for a first grant. Uplink zeros go to the primary cell and SCells with uplink.
 */
class LinkHold internal constructor(private val pool: ValuePool) {
    constructor() : this(ValuePool())

    /** Each SIM's carriers as they last were. */
    private val last = HashMap<Int, HashMap<HeldCarrier, Figures>>()
    /** Each SIM's NR PCell as last named: the modem doesn't name one in every reading. */
    private val primary = HashMap<Int, HeldCarrier>()
    /** Per SIM and technology (NR = true): the amounts any of its carriers last had, i.e. what the modem counts. */
    private val counted = HashMap<Int, HashMap<Boolean, Figures>>()
    private var told = LinkHeld.NONE

    /** Takes in [snapshot]; returns what its carriers lack and last had, or null when unchanged. */
    fun on(snapshot: RadioSnapshot): LinkHeld? {
        val missing = HashMap<Int, Map<HeldCarrier, Figures>>()
        for (sim in snapshot.sims) {
            // A reading without modem figures (the helper had none this round) releases nothing.
            val diag = sim.diag
            if (diag == null) {
                told.bySim[sim.slot]?.let { missing[sim.slot] = it }
                continue
            }
            val held = last.getOrPut(sim.slot) { HashMap() }
            val now = diag.nr.map { Seen(HeldCarrier.of(it), figuresOf(it), it.pcell == true, it.transportBlocks == 0, it.ulMbps == null && it.ulRbs == null) } +
                diag.carriers.map { Seen(HeldCarrier.of(it), figuresOf(it), it.slot == 0, it.transportBlocks == 0, it.ulMbps == null && it.ulRbs == null, up = it.slot == 0 || it.ulConfigured == true) } +
                listOfNotNull(Seen(HeldCarrier.NR_LAYERS, figuresOf(diag.nrLayers), primary = false, quietDown = false, quietUp = false).takeIf { diag.nr.isNotEmpty() })
            // Carriers no longer listed drop their figures.
            held.keys.retainAll(now.mapTo(HashSet()) { it.carrier })
            val amounts = counted.getOrPut(sim.slot) { HashMap() }
            for (seen in now) {
                if (seen.carrier == HeldCarrier.NR_LAYERS) continue
                val what = seen.figures.filterKeys { it in DOWN_AMOUNTS || it in UP_AMOUNTS }
                if (what.isNotEmpty()) amounts[seen.carrier.nr] = amounts[seen.carrier.nr].orEmpty() + what
            }
            val named = now.firstOrNull { it.carrier.nr && it.primary }?.carrier
            // The PCell until now, listed on as an SCell.
            val demoted = if (named == null) null else primary.put(sim.slot, named)?.takeIf { it != named }
            val sourceCounts = lteCounted(diag)
            val lacking = HashMap<HeldCarrier, Figures>()
            for (seen in now) {
                val (carrier, figures) = seen.carrier to seen.figures
                // Something was sent, but not known how: neither 0 nor the last value, which is out of date from now on.
                val unknown = if (!carrier.nr && diag.lteUpPartial) OF_UP_BLOCKS else emptySet()
                val before = held[carrier]?.let { was ->
                    if (carrier == demoted) was - UP_FIGURES else if (unknown.isEmpty()) was else was.filterKeys { it !in unknown || it.zero }
                }
                val own = if (carrier == demoted) figures - UP_FIGURES else figures
                val kept = if (before == null) own else before + own
                if (kept.isNotEmpty()) held[carrier] = kept else held.remove(carrier)
                // Zero amounts for a carrier that has had none, where the SIM's modem counts them.
                val modem = amounts[carrier.nr].orEmpty()
                val apart = if (carrier.nr) diag.nrDownByCarrier else true
                val zero: Figures = if (!diag.ratesMeasured) emptyMap() else (if (seen.quietDown && (seen.primary || apart)) modem.filterKeys { it in DOWN_AMOUNTS } else emptyMap()) +
                    (if (seen.quietUp && seen.primary) modem.filterKeys { it in UP_AMOUNTS } else emptyMap()) +
                    // Per the source: amounts its modem's report lacks were 0 in the window.
                    (if (carrier.nr) emptyMap() else sourceCounts.filterKeys { it in DOWN_AMOUNTS || seen.up })
                val lack = (zero + before.orEmpty()).filterKeys { it !in figures && it !in unknown }
                if (lack.isNotEmpty()) lacking[carrier] = lack
            }
            if (lacking.isNotEmpty()) missing[sim.slot] = lacking
        }
        if (LinkHeld(missing) == told) return null
        told = compact(missing)
        return told
    }

    /**
     * [bySim] in array maps with pooled parts: a session keeps a LinkHeld per change, nearly one per reading, and most
     * carriers' figures repeat an earlier change.
     */
    private fun compact(bySim: Map<Int, Map<HeldCarrier, Figures>>): LinkHeld {
        val keys = arrayOfNulls<Any?>(bySim.size)
        val sims = arrayOfNulls<Any?>(bySim.size)
        var i = 0
        for ((slot, carriers) in bySim) {
            keys[i] = slot
            // A SIM whose part was carried over from the last change is already compact.
            sims[i] = if (carriers is ArrayMap) carriers else pool.of(ArrayMap.of(carriers, pool) { figures -> ArrayMap.of(figures, pool) })
            i++
        }
        return LinkHeld(ArrayMap(keys, sims))
    }
}

/**
 * The SIM with carriers filled in from [held] (the session's state at the shown moment) where the window has nothing
 * but the carrier had a value before, or the SIM's modem counts the figure: amounts read 0, link state keeps its last
 * value. Also used by efira.app's log viewer.
 */
fun ResolvedSim.withHeld(held: LinkHeld?): ResolvedSim {
    val diag = sim.diag ?: return this
    val fills = held?.bySim?.get(sim.slot)?.takeIf { it.isNotEmpty() } ?: return this
    val nr = diag.nr.map { c -> fills[HeldCarrier.of(c)]?.let { c.filledWith(it, diag.ratesMeasured) } ?: c }
    val lte = diag.carriers.map { c -> fills[HeldCarrier.of(c)]?.let { c.filledWith(it, diag.ratesMeasured) } ?: c }
    val layers = fills[HeldCarrier.NR_LAYERS]?.let { diag.nrLayers.filledWith(it) } ?: diag.nrLayers
    if (nr.indices.all { nr[it] === diag.nr[it] } && lte.indices.all { lte[it] === diag.carriers[it] } && layers === diag.nrLayers) return this
    return ResolvedSim(sim.copy(diag = diag.copy(nr = nr, carriers = lte, nrLayers = layers)), operator, primary, secondary, neighbours)
}

/** The held value, or 0 of its kind where [HeldFigure.zero] (each modulation count 0). */
@Suppress("UNCHECKED_CAST")
private inline fun <reified T> Figures.held(figure: HeldFigure): T? {
    val value = this[figure] ?: return null
    if (!figure.zero) return value as? T
    return when (value) {
        is Double -> 0.0
        is List<*> -> List(value.size) { 0L }
        else -> null
    } as? T
}

private fun DiagNrCarrier.filledWith(f: Figures, rates: Boolean): DiagNrCarrier {
    // Sent or received before, nothing now: rates and grants are 0 (SRS alone does not count as sending), where the
    // source counts them ([rates]).
    val sent = rates && (HeldFigure.UL_RBS in f || HeldFigure.UL_POWER in f)
    val got = rates && HeldFigure.DL_RBS in f
    return copy(
        ulPower = ulPower ?: f.held(HeldFigure.UL_POWER), ulPucch = ulPucch ?: f.held(HeldFigure.UL_PUCCH), ulSrs = ulSrs ?: f.held(HeldFigure.UL_SRS),
        ulMcs = ulMcs ?: f.held(HeldFigure.UL_MCS), ulModulation = ulModulation ?: f.held(HeldFigure.UL_MODULATION),
        ulLayers = ulLayers ?: f.held(HeldFigure.UL_LAYERS), ulTxMode = ulTxMode ?: f.held(HeldFigure.UL_TX_MODE),
        ulHeadroom = ulHeadroom ?: f.held(HeldFigure.UL_HEADROOM), heldUlTpPrb = f.held(HeldFigure.UL_TP_PRB),
        ulBler = ulBler ?: f.held(HeldFigure.UL_BLER), ulRbs = ulRbs ?: f.held(HeldFigure.UL_RBS), ulMods = ulMods ?: f.held(HeldFigure.UL_MODS),
        // ulMbps also stands in for MAC throughput where the modem reports none.
        ulMbps = ulMbps ?: 0.0.takeIf { sent }, ulPhyMbps = ulPhyMbps ?: 0.0.takeIf { sent }, ulGrants = ulGrants ?: 0.0.takeIf { sent },
        rxAntennas = rxAntennas ?: f.held(HeldFigure.RX_ANTENNAS), mcs = mcs ?: f.held(HeldFigure.DL_MCS),
        modulation = modulation ?: f.held(HeldFigure.DL_MODULATION), layers = layers ?: f.held(HeldFigure.DL_LAYERS),
        ri = ri ?: f.held(HeldFigure.DL_RANK), cqi = cqi ?: f.held(HeldFigure.CQI), heldDlTpPrb = f.held(HeldFigure.DL_TP_PRB),
        bler = bler ?: f.held(HeldFigure.DL_BLER), rbs = rbs ?: f.held(HeldFigure.DL_RBS), mods = mods ?: f.held(HeldFigure.DL_MODS),
        dlGrants = dlGrants ?: 0.0.takeIf { got }, dlPhyMbps = dlPhyMbps ?: 0.0.takeIf { got }, dlMacMbps = dlMacMbps ?: 0.0.takeIf { got },
    )
}

private fun DiagCarrier.filledWith(f: Figures, rates: Boolean): DiagCarrier {
    val sent = rates && (HeldFigure.UL_RBS in f || HeldFigure.UL_POWER in f)
    val got = rates && HeldFigure.DL_RBS in f
    return copy(
        ulPower = ulPower ?: f.held(HeldFigure.UL_POWER), ulPucch = ulPucch ?: f.held(HeldFigure.UL_PUCCH), ulMcs = ulMcs ?: f.held(HeldFigure.UL_MCS),
        ulModulation = ulModulation ?: f.held(HeldFigure.UL_MODULATION), ulAntennas = ulAntennas ?: f.held(HeldFigure.UL_ANTENNAS),
        ulHopping = ulHopping ?: f.held(HeldFigure.UL_HOPPING), ulBler = ulBler ?: f.held(HeldFigure.UL_BLER),
        ulRbs = ulRbs ?: f.held(HeldFigure.UL_RBS), ulMods = ulMods ?: f.held(HeldFigure.UL_MODS), ulMbps = ulMbps ?: 0.0.takeIf { sent },
        rxAntennas = rxAntennas ?: f.held(HeldFigure.RX_ANTENNAS), txAntennas = txAntennas ?: f.held(HeldFigure.TX_ANTENNAS),
        transmissionMode = transmissionMode ?: f.held(HeldFigure.TRANSMISSION_MODE), mcs = mcs ?: f.held(HeldFigure.DL_MCS),
        modulation = modulation ?: f.held(HeldFigure.DL_MODULATION), layers = layers ?: f.held(HeldFigure.DL_LAYERS),
        rank = rank ?: f.held(HeldFigure.DL_RANK), cqi0 = cqi0 ?: f.held(HeldFigure.CQI), cqi1 = cqi1 ?: f.held(HeldFigure.CQI_1),
        pmi = pmi ?: f.held(HeldFigure.PMI), reportedRank = reportedRank ?: f.held(HeldFigure.REPORTED_RANK),
        cwMcs = cwMcs ?: f.held(HeldFigure.CW_MCS), cwModulation = cwModulation ?: f.held(HeldFigure.CW_MODULATION),
        bler = bler ?: f.held(HeldFigure.DL_BLER), rbs = rbs ?: f.held(HeldFigure.DL_RBS), mods = mods ?: f.held(HeldFigure.DL_MODS),
        ranks = ranks ?: f.held(HeldFigure.DL_RANKS), cwMbps = cwMbps ?: listOf(0.0, 0.0).takeIf { got },
    )
}

/** The cell group's per-layer rates: 0 for each the modem gave before but not now. */
private fun NrLayerRates?.filledWith(f: Figures): NrLayerRates? {
    fun zero(figure: HeldFigure) = 0.0.takeIf { figure in f }
    if (this == null) {
        if (HeldFigure.MAC_DOWN !in f && HeldFigure.MAC_UP !in f) return null
        return NrLayerRates(0.0, 0.0, zero(HeldFigure.RLC_DOWN), zero(HeldFigure.RLC_UP), zero(HeldFigure.PDCP_DOWN), zero(HeldFigure.PDCP_UP))
    }
    return copy(
        rlcDown = rlcDown ?: zero(HeldFigure.RLC_DOWN), rlcUp = rlcUp ?: zero(HeldFigure.RLC_UP),
        pdcpDown = pdcpDown ?: zero(HeldFigure.PDCP_DOWN), pdcpUp = pdcpUp ?: zero(HeldFigure.PDCP_UP),
    )
}
