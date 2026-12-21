package com.efira.app.modem

import com.efira.app.modem.qc.nrBandsForArfcn
import java.util.IdentityHashMap

/**
 * Names the band of NR cells given none (most neighbours; QMI names none at all) where several bands hold the channel:
 * n77/n78 at 3.3–3.8 GHz, n257/n261 at 27.5–28.35 GHz, n41/n90, n1/n65/n66. Only a band something said, in order: the
 * modem's carrier with the cell's PCI and SSB channel, the band RRC gave the serving cell ([frame]: a sync, SIB1, an
 * SCell's configuration) or the frequency ([NrFrame.ssbCarriers]: measurement objects, SIB4, configured cells), then
 * the band of a serving cell on the same SSB channel (the same carrier). Otherwise the cell keeps none and shows none
 * ([RadioCell.bandName]): no band is picked by country or by use, so Verizon's n261 neighbours never read as n257.
 */
fun ResolvedSim.withNrBands(frame: NrFrame?): ResolvedSim {
    // Called on every reading; most have no band-less NR cell, so nothing is allocated.
    if (sim.cells.none { it.rat == Rat.NR && it.band == null }) return this
    val carriers = sim.diag?.nr.orEmpty()
    val told = frame?.ssbCarriers.orEmpty()
    val sa = isNrSa()
    val configured = frame?.serving(sa) { cell, _ -> cell.band }
    val named = IdentityHashMap<RadioCell, RadioCell>()
    for (cell in sim.cells) {
        if (cell.rat != Rat.NR || cell.band != null) continue
        val arfcn = cell.arfcn?.toLong() ?: continue
        val holding = nrBandsForArfcn(arfcn)
        if (holding.size < 2) continue
        val serving = cell.role != CellRole.NEIGHBOUR
        val isPrimary = sa && cell.role == CellRole.PRIMARY
        val band = sequenceOf(
            { carriers.firstOrNull { it.pci == cell.pci && it.arfcn == arfcn }?.band },
            { if (serving) configured?.invoke(cell.pci, arfcn, null, isPrimary, if (isPrimary) cell.cellId else null) else null },
            { told[arfcn]?.band },
            { sim.cells.firstOrNull { it !== cell && it.rat == Rat.NR && it.role != CellRole.NEIGHBOUR && it.arfcn == cell.arfcn }?.band },
        ).firstNotNullOfOrNull { said -> said()?.takeIf { it in holding } } ?: continue
        named[cell] = cell.copy(band = band)
    }
    if (named.isEmpty()) return this
    fun ResolvedCell.renamed(): ResolvedCell = named[cell]?.let { ResolvedCell(it, azimuth, file) } ?: this
    return ResolvedSim(
        sim.copy(cells = sim.cells.map { named[it] ?: it }), operator, primary?.renamed(), secondary.map { it.renamed() }, neighbours.map { it.renamed() },
    )
}

/**
 * Marks NR-DC's secondary cell group among the SIM's NR carriers on SA ([com.efira.app.modem.qc.DiagNrCarrier.scg],
 * [com.efira.app.modem.qc.DiagNrCarrier.pscell]). A Shannon modem names the group and its PSCell, Qualcomm the group's
 * carriers (B825's second list), MediaTek only its SpCell; so a carrier also counts as the group's where it is a cell of
 * the SCG RRC configured ([NrFrame.secondary]: PSCell, SCells), by PCI and SSB channel where RRC gave one. The PSCell is
 * the group's carrier matching the PCI of the SpCell set by RRC's sync, and its SSB channel where the sync names one (the
 * group's carriers may share a PCI). Without RRC (anonymized logs zero the SCG) only what the modem named stays marked.
 * EN-DC's leg ([NrFrame.nrdc] false) is no second NR group: nothing is marked from it.
 */
fun ResolvedSim.withPscell(frame: NrFrame?): ResolvedSim {
    val diag = sim.diag ?: return this
    val group = frame?.secondary?.takeIf { it.nrdc } ?: return this
    if (sim.mode != NetworkMode.NR_SA && primary?.cell?.rat != Rat.NR) return this
    if (diag.nr.any { it.pscell }) return this
    fun com.efira.app.modem.qc.DiagNrCarrier.isCell(pci: Int?, ssb: Long?) = pci != null && this.pci == pci && (ssb == null || arfcn == ssb)
    val cells = listOf(group.pci to group.ssbArfcn) + group.scells.values.map { it.pci to it.ssbArfcn }
    val grouped = diag.nr.map { c -> if (c.scg || c.pcell == true || cells.none { (pci, ssb) -> c.isCell(pci, ssb) }) c else c.copy(scg = true) }
    if (grouped.none { it.scg }) withCountedGroup(group)?.let { return it }
    val at = grouped.indexOfFirst { it.scg && it.isCell(group.pci, group.ssbArfcn) }
    val nr = if (at < 0 || grouped[at].pscell) grouped else grouped.mapIndexed { index, carrier -> if (index == at) carrier.copy(pscell = true) else carrier }
    if (nr.indices.all { nr[it] === diag.nr[it] }) return this
    return ResolvedSim(sim.copy(diag = diag.copy(nr = nr)), operator, primary, secondary, neighbours)
}

/**
 * Adds NR-DC's secondary group as RRC configured it ([group]) where the modem's records of it are missing but its MAC
 * counts the group's cells ([com.efira.app.modem.qc.DiagStats.nrUnnamed], by the serving-cell indices RRC gave): logs of
 * Shannon helpers before v47. Their levels are those the modem gave them as neighbours, where it did. Null if the MAC
 * counts none of them.
 */
private fun ResolvedSim.withCountedGroup(group: NrFrame): ResolvedSim? {
    val diag = sim.diag ?: return null
    val rates = diag.nrUnnamed.associateBy { it.index }
    val cells = listOfNotNull(group.servCellIndex?.let { index -> group.pcell?.let { index to it.copy(pci = group.pci, ssbArfcn = group.ssbArfcn) } }) +
        group.scells.entries.sortedBy { it.key }.map { it.key to it.value }
    if (cells.none { it.first in rates }) return null
    val heard = neighbours.associateBy { it.cell.pci to it.cell.arfcn }
    val first = (diag.nr.maxOfOrNull { it.cc } ?: -1) + 1
    val added = cells.mapNotNull { (index, cell) ->
        val pci = cell.pci ?: return@mapNotNull null
        val ssb = cell.ssbArfcn ?: return@mapNotNull null
        Triple(index, cell, heard[pci to ssb.toInt()]) to (pci to ssb)
    }
    if (added.isEmpty()) return null
    val carriers = added.mapIndexed { n, (told, cell) ->
        val (index, configured, match) = told
        val level = match?.cell
        val rate = rates[index]
        com.efira.app.modem.qc.DiagNrCarrier(
            cc = first + n, pcell = false, pci = cell.first, arfcn = cell.second, dlArfcn = null, band = configured.band, bandwidthMhz = configured.widthMhz,
            scsKhz = null, maxLayers = null, rsrp = level?.rsrp, rsrq = level?.rsrq, sinr = level?.sinr, cqi = null, ri = null, transportBlocks = 0,
            mbps = rate?.downMbps ?: 0.0, ulMbps = rate?.upMbps?.takeIf { it > 0 }, bler = null, mcs = null, rbs = null, layers = null, modulation = null, rxAntennas = null,
            ulMacMbps = rate?.upMbps?.takeIf { it > 0 }, dlMacMbps = rate?.downMbps, ssb = level?.beam, scg = true, pscell = index == group.servCellIndex,
        )
    }
    val serving = added.map { (told, cell) ->
        val (_, configured, match) = told
        val known = match?.cell ?: RadioCell(rat = Rat.NR, role = CellRole.SECONDARY, pci = cell.first, arfcn = cell.second.toInt())
        ResolvedCell(
            known.copy(role = CellRole.SECONDARY, band = configured.band ?: known.band, bandwidthKhz = configured.widthMhz?.times(1000)), match?.azimuth, match?.file,
        )
    }
    val moved = added.mapNotNull { (told, _) -> told.third }
    val left = neighbours.filter { n -> moved.none { it === n } }
    return ResolvedSim(
        sim.copy(cells = sim.cells.filter { it.role != CellRole.NEIGHBOUR } + serving.map { it.cell } + left.map { it.cell }, diag = diag.copy(nr = diag.nr + carriers)),
        operator, primary, secondary + serving, left,
    )
}

/**
 * Marks each NR SCell's uplink as RRC configured it ([com.efira.app.modem.qc.DiagNrCarrier.ulConfigured] from
 * [NrDuplexing.uplink]), matched by PCI and SSB channel in either cell group. The modem's logs only say what a carrier
 * sent in a window, and held figures stay with a carrier while it is listed. A carrier RRC says nothing about keeps
 * null.
 */
fun ResolvedSim.withNrUplinks(frame: NrFrame?): ResolvedSim {
    val diag = sim.diag ?: return this
    val told = frame?.scells?.values.orEmpty() + frame?.secondary?.scells?.values.orEmpty()
    if (told.none { it.uplink != null }) return this
    val nr = diag.nr.map { c ->
        if (c.pcell == true || c.pscell) return@map c
        val uplink = told.firstOrNull { it.uplink != null && it.pci == c.pci && (it.ssbArfcn == null || it.ssbArfcn == c.arfcn) }?.uplink
        if (uplink == null || uplink == c.ulConfigured) c else c.copy(ulConfigured = uplink)
    }
    if (nr.indices.all { nr[it] === diag.nr[it] }) return this
    return ResolvedSim(sim.copy(diag = diag.copy(nr = nr)), operator, primary, secondary, neighbours)
}

/**
 * Gives each NR carrier the phone's maximum output power on its band from the SIM's last UE Capability Information
 * ([CapabilityBands.nrMaxPower]), which the power headroom is counted from. A band the capability left out keeps null.
 */
fun ResolvedSim.withNrMaxPower(bands: CapabilityBands?): ResolvedSim {
    val diag = sim.diag ?: return this
    val powers = bands?.nrMaxPower?.takeIf { it.isNotEmpty() } ?: return this
    val nr = diag.nr.map { c ->
        val power = (c.band ?: com.efira.app.modem.qc.nrBandForArfcn(c.arfcn))?.let(powers::get)
        if (power == null || power == c.ulMaxPower) c else c.copy(ulMaxPower = power)
    }
    if (nr.indices.all { nr[it] === diag.nr[it] }) return this
    return ResolvedSim(sim.copy(diag = diag.copy(nr = nr)), operator, primary, secondary, neighbours)
}

/**
 * Gives each NR carrier the network's limit on its transmit power ([com.efira.app.modem.qc.DiagNrCarrier.ulPowerLimit]):
 * the smaller of its cell's p-Max ([NrDuplexing.pMax]) and its cell group's ([NrFrame.groupPMax]), the cell matched as
 * in [withNrWidths]. A carrier RRC says nothing about keeps null.
 */
fun ResolvedSim.withNrPowerLimit(frame: NrFrame?): ResolvedSim {
    val diag = sim.diag ?: return this
    val sa = isNrSa()
    val limit = frame?.serving(sa, blocksSib1 = { it.ulInfo }) { cell, group -> listOfNotNull(cell.pMax, group.groupPMax).minOrNull() } ?: return this
    val nr = diag.nr.map { c ->
        val band = c.band ?: com.efira.app.modem.qc.nrBandForArfcn(c.arfcn)
        val dbm = limit(c.pci, c.arfcn, band, c.isMcgPcell(sa), primaryNciFor(c))?.toDouble()
        if (dbm == null || dbm == c.ulPowerLimit) c else c.copy(ulPowerLimit = dbm)
    }
    if (nr.indices.all { nr[it] === diag.nr[it] }) return this
    return ResolvedSim(sim.copy(diag = diag.copy(nr = nr)), operator, primary, secondary, neighbours)
}

/** True when the SIM is not on EN-DC beside an LTE anchor (covers SA and NONE-mode readings with MCG carriers). */
private fun ResolvedSim.isNrSa(): Boolean =
    sim.mode != NetworkMode.NR_NSA && primary?.cell?.rat != Rat.LTE && sim.primary?.rat != Rat.LTE

/**
 * The NCI of the MCG PCell carrier [c] in SA, taken from [ResolvedSim.primary] only when its PCI and SSB channel are
 * known and match [c]; null for SCells, in NSA, or when the reading lacks a matching PCI/channel or NCI.
 */
private fun ResolvedSim.primaryNciFor(c: com.efira.app.modem.qc.DiagNrCarrier): Long? {
    if (c.scg || c.pcell == false) return null
    val p = primary?.cell?.takeIf { it.rat == Rat.NR } ?: return null
    if (p.pci == null || p.pci != c.pci) return null
    if (p.arfcn == null || p.arfcn.toLong() != c.arfcn) return null
    return p.cellId
}

/** Whether a carrier is the MCG PCell: false in NSA or SCG; null where the modem did not say. */
private fun com.efira.app.modem.qc.DiagNrCarrier.isMcgPcell(sa: Boolean): Boolean? = if (!sa || scg) false else pcell

/**
 * What [pick] gives for the serving cell of the frame (MCG and NR-DC SCG in SA; EN-DC SCG only in NSA) matching PCI,
 * SSB channel and band ([fitsNrBand]). When no active dedicated cell gives a value and the cell is not blocked by
 * [blocksSib1], falls back in SA to the cell's own SIB1 via [NrFrame.sib1For] (named `(ssb, pci)` or NCI).
 * Null when none gives anything.
 */
private fun <T : Any> NrFrame.serving(
    sa: Boolean,
    blocksSib1: (NrDuplexing) -> Boolean = { false },
    pick: (cell: NrDuplexing, group: NrFrame) -> T?,
): ((pci: Int?, ssb: Long?, band: Int?, primary: Boolean?, nci: Long?) -> T?)? {
    class Told(val pci: Int, val ssb: Long?, val band: Int?, val cell: NrDuplexing, val value: T?, val primary: Boolean)
    val told = buildList {
        fun group(group: NrFrame, master: Boolean) {
            val gPci = group.pci
            if (gPci != null) {
                group.pcell?.let { cell -> add(Told(gPci, group.ssbArfcn, cell.band, cell, pick(cell, group), primary = master)) }
            }
            for (cell in group.scells.values) {
                val pci = cell.pci ?: continue
                add(Told(pci, cell.ssbArfcn, cell.band, cell, pick(cell, group), primary = false))
            }
        }
        if (sa) {
            group(this@serving, master = true)
            secondary?.takeIf { it.nrdc }?.let { group(it, master = false) }
        } else {
            secondary?.takeIf { !it.nrdc }?.let { group(it, master = false) }
        }
    }
    val hasSib1 = sa && (nrSib1.isNotEmpty() || nrSib1ByNci.isNotEmpty())
    if (told.none { it.value != null } && !hasSib1) return null
    return lookup@{ pci, ssb, band, primary, nci ->
        val hit = told.firstOrNull { t -> t.value != null && fitsNrBand(t.band, ssb, band) && t.pci == pci && t.ssb != null && t.ssb == ssb }
            ?: told.firstOrNull { t ->
                t.value != null && fitsNrBand(t.band, ssb, band) && t.pci == pci && t.ssb == null && !(t.primary && primary == false)
            }
        if (hit != null) return@lookup hit.value
        if (!hasSib1 || primary == false) return@lookup null
        val blocked = told.any { t ->
            t.primary && fitsNrBand(t.band, ssb, band) && t.pci == pci && (t.ssb == null || t.ssb == ssb) && blocksSib1(t.cell)
        }
        if (blocked) return@lookup null
        val sib = sib1For(pci, ssb, band, nci) ?: return@lookup null
        val group = if (this@serving.pci == null || this@serving.pci == pci) this@serving else NrFrame()
        pick(sib, group)
    }
}

/**
 * Replaces each NR serving carrier's width with the one RRC gave its cell ([frame]: SIB1, a sync, an SCell's
 * sCellConfigCommon): the carrier's width, not the BWP the phone is in. Active dedicated cells match by PCI and SSB
 * channel (and band via [fitsNrBand]); SIB1 fallback in SA matches by `(ssb, pci)` or NCI only ([serving]). The
 * modem's width stays where RRC gave none; with neither, the serving cell's of the same PCI and SSB channel.
 *
 * Also fills in a carrier's band the modem left out ([carrierBand]): Qualcomm names it only for a carrier it saw
 * configured (B825), so a recording begun with the NR leg up has none.
 */
fun ResolvedSim.withNrWidths(frame: NrFrame?): ResolvedSim {
    val diag = sim.diag
    val sa = isNrSa()
    val width = frame?.serving(sa) { cell, _ -> cell.widthMhz }
    // Called on every reading; without RRC most have nothing to fill in.
    if (width == null && diag?.nr.orEmpty().none { (it.band ?: 0) == 0 || it.bandwidthMhz == null }) return this
    val told = frame?.ssbCarriers.orEmpty()
    val nr = diag?.nr?.map { c ->
        val band = c.band?.takeIf { it > 0 } ?: carrierBand(c.arfcn, told)
        val mhz = width?.invoke(c.pci, c.arfcn, band ?: com.efira.app.modem.qc.nrBandForArfcn(c.arfcn), c.isMcgPcell(sa), primaryNciFor(c))
            ?: c.bandwidthMhz ?: servingWidth(c)
        if (band == c.band && mhz == c.bandwidthMhz) c else c.copy(band = band, bandwidthMhz = mhz)
    }
    val renamed = IdentityHashMap<RadioCell, RadioCell>()
    if (width != null) for (cell in sim.cells) {
        if (cell.rat != Rat.NR || cell.role == CellRole.NEIGHBOUR) continue
        val band = cell.band ?: cell.arfcn?.let { com.efira.app.modem.qc.nrBandForArfcn(it.toLong()) }
        // In SA the PCell is PRIMARY and its SCells SECONDARY; beside LTE the leg is SECONDARY, matched in its own group.
        val isPrimary = sa && cell.role == CellRole.PRIMARY
        val mhz = width(cell.pci, cell.arfcn?.toLong(), band, isPrimary, if (isPrimary) cell.cellId else null) ?: continue
        if (cell.bandwidthKhz != mhz * 1000) renamed[cell] = cell.copy(bandwidthKhz = mhz * 1000)
    }
    val carriersSame = nr == null || nr.indices.all { nr[it] === diag.nr[it] }
    if (carriersSame && renamed.isEmpty()) return this
    fun ResolvedCell.renamed(): ResolvedCell = renamed[cell]?.let { ResolvedCell(it, azimuth, file) } ?: this
    return ResolvedSim(
        sim.copy(cells = sim.cells.map { renamed[it] ?: it }, diag = if (carriersSame) diag else diag!!.copy(nr = nr!!)),
        operator, primary?.renamed(), secondary.map { it.renamed() }, neighbours.map { it.renamed() },
    )
}

/**
 * The band of an NR carrier on SSB channel [arfcn] that the modem named none for: the one RRC gave the frequency
 * ([told], [NrFrame.ssbCarriers]), else the only band holding the channel (38.101-1 Table 5.4.2.3-1). Null on a
 * channel several bands hold (n77/n78, n41/n90, n1/n65/n66) that RRC did not name: no band is guessed.
 */
private fun carrierBand(arfcn: Long, told: Map<Long, SsbCarrier>): Int? {
    val holding = nrBandsForArfcn(arfcn)
    return told[arfcn]?.band?.takeIf { it in holding } ?: holding.singleOrNull()
}

/** Width, MHz, of the serving NR cell with [c]'s PCI and SSB channel, as the source gave it; null if none is listed. */
private fun ResolvedSim.servingWidth(c: com.efira.app.modem.qc.DiagNrCarrier): Int? =
    sim.cells.firstOrNull { it.rat == Rat.NR && it.role != CellRole.NEIGHBOUR && it.pci == c.pci && it.arfcn?.toLong() == c.arfcn }
        ?.bandwidthKhz?.takeIf { it > 0 }?.let { it / 1000 }
