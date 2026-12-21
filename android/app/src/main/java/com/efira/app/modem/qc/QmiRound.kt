package com.efira.app.modem.qc

import com.efira.app.modem.CellRole
import com.efira.app.modem.NetworkMode
import com.efira.app.modem.RadioCell
import com.efira.app.modem.Rat
import com.efira.app.modem.SimRadio
import com.efira.app.modem.ordered
import kotlin.math.roundToInt

/** NAS messages read for a SIM each round, as hex message IDs. */
object QmiReads {
    const val SYS = "004d"
    const val SIG = "004f"
    const val LOC = "0043"
    const val RF = "0031"
    const val ARFCN = "00d2"
    const val CA = "00ac"

    val ROUND = listOf(SYS, SIG, LOC, RF, ARFCN, CA)

    /**
     * Not QMI: the SIM's last SIB1 and MIB logs ([HeardCell]), stored with the round so a replayed log decodes the
     * cell as it was live. Keyed by log code, which can't clash with NAS message IDs.
     */
    const val SIB1 = "b0c0"
    const val MIB = "b0c1"
    val HEARD = setOf(SIB1, MIB)
}

/**
 * One SIM's cells from one round of QMI replies: the serving cell with identity and levels, LTE CA carriers (which
 * Android never exposes), the NR leg beside an LTE anchor, and neighbours on the serving and other channels, each with
 * its PCI.
 *
 * [frames] holds the replies by [QmiReads] key; a failed, refused or unparsable read is just absent and the rest of the
 * round still counts. [signalled] is the cell from the SIM's last SIB1, for when QMI doesn't say where it is camped.
 */
class QmiRound(private val frames: Map<String, QmiReply>, private val signalled: HeardCell? = null) {
    private fun answer(key: String): QmiReply? = frames[key]?.takeIf { it.ok }

    private val sys = answer(QmiReads.SYS)?.let(NasSystem::of)
    private val sig = answer(QmiReads.SIG)?.let(NasSignal::of)

    /**
     * Where the SIM is camped, unless the reply belongs to the other SIM. A Snapdragon 8+ Gen 1 (two
     * SIMs on one radio) sometimes answers SIM 1's cell location with SIM 2's cell or a mix of both, while the round's
     * system, signal and band info stay SIM 1's. Such a reply names a different cell than the system info, so it is
     * dropped and the serving cell comes from the rest, without neighbours. Only the cell ID is compared: a shared
     * cell may list another operator's network first.
     */
    private val loc = answer(QmiReads.LOC)?.let(NasLocation::of)?.takeUnless { located ->
        val camped = sys?.camp(Rat.LTE)?.cellId
        val named = located.lte?.cellId
        camped != null && named != null && named != camped
    }
    private val rf = answer(QmiReads.RF)?.let(NasRadioBand::of).orEmpty()
    private val channels = answer(QmiReads.ARFCN)?.let(NasChannels::of)
    private val ca = answer(QmiReads.CA)?.let(NasAggregation::of)

    /** True if the system info came; without it the SIM has nothing to show. */
    val answered: Boolean get() = sys != null

    /** Whether the LTE serving cell is RRC connected, by the cell location's idle flag; null where it gives none. */
    val lteConnected: Boolean? get() = loc?.lte?.idle?.not()

    /**
     * NR beside LTE only while the leg is really up. The modem keeps an NR PCI and RRC state after the leg is gone, so
     * a measured NR level is required too (seen on recordings from several phones).
     */
    private val nrLeg: Boolean = run {
        val measured = sig?.nrRsrp != null || sig?.nrRsrq != null
        val listed = channels?.let { !it.nrServing.isNullOrEmpty() || it.nrState != null } ?: (sys?.nrPci != null)
        measured && listed
    }

    /**
     * Camped without registration (limited service, emergency calls only), e.g. locked to a network that rejects the
     * SIM. The modem still names the cell; some also report it and its neighbours in the cell location. The X52
     * refuses that read, so the cell's details come from its SIB1.
     */
    val limited: Boolean = sys?.let { info -> TECHNOLOGIES.none(info::inService) && TECHNOLOGIES.any(info::limited) } ?: false

    /**
     * The CA info, if it is this SIM's. The X52 gives both SIMs the same reply (SIM 2's PCell on SIM 1 while
     * SIM 1 is in limited service), so it counts only when its PCell is the serving cell, or, with no serving cell,
     * while in service (limited service has no connection, hence no CA).
     */
    private val ownCa: NasAggregation? = ca?.takeIf { info ->
        val serving = loc?.lte
        val pcell = info.primary
        if (serving != null) pcell != null && pcell.pci == serving.pci && pcell.earfcn == serving.earfcn else !limited
    }

    val mode: NetworkMode = run {
        val info = sys ?: return@run NetworkMode.NONE
        when {
            info.inService(Rat.LTE) && nrLeg -> NetworkMode.NR_NSA
            info.inService(Rat.LTE) -> if (ownCa?.secondary.orEmpty().any { it.active }) NetworkMode.LTE_CA else NetworkMode.LTE
            info.inService(Rat.NR) -> NetworkMode.NR_SA
            info.inService(Rat.WCDMA) -> NetworkMode.WCDMA
            info.inService(Rat.EVDO) -> NetworkMode.EVDO
            info.inService(Rat.CDMA) -> NetworkMode.CDMA
            info.inService(Rat.GSM) -> NetworkMode.GSM
            // Limited service: the technology of the camped cell.
            info.limited(Rat.LTE) -> NetworkMode.LTE
            info.limited(Rat.NR) -> NetworkMode.NR_SA
            info.limited(Rat.WCDMA) -> NetworkMode.WCDMA
            info.limited(Rat.EVDO) -> NetworkMode.EVDO
            info.limited(Rat.CDMA) -> NetworkMode.CDMA
            info.limited(Rat.GSM) -> NetworkMode.GSM
            else -> NetworkMode.NONE
        }
    }

    fun cells(): List<RadioCell> {
        val out = ArrayList<RadioCell>()
        when (mode) {
            NetworkMode.LTE, NetworkMode.LTE_CA, NetworkMode.NR_NSA -> {
                lte(out)
                if (mode == NetworkMode.NR_NSA) nrLeg(out)
            }
            NetworkMode.NR_SA -> nrAlone(out)
            NetworkMode.WCDMA -> wcdma(out)
            NetworkMode.EVDO -> evdo(out)
            NetworkMode.CDMA -> cdma(out)
            NetworkMode.GSM -> gsm(out)
            NetworkMode.NONE -> Unit
        }
        return out.ordered()
    }

    fun sim(subscriptionId: Int, slot: Int, carrier: String): SimRadio {
        // GSM: whether registered for packet data (domain packet or both), and whether the cell has EDGE.
        val gsm = sys?.camp(Rat.GSM)?.takeIf { mode == NetworkMode.GSM }
        return SimRadio(
            subscriptionId, slot, carrier, mode, cells(), limited = limited,
            packet = gsm?.domain?.let { it == DOMAIN_PACKET || it == DOMAIN_BOTH }, egprs = gsm?.egprs,
        )
    }

    private fun lte(out: MutableList<RadioCell>) {
        val serving = loc?.lte
        val common = sys?.camp(Rat.LTE)
        val pcell = ownCa?.primary
        // The SIM's last SIB1, if it is of the camped cell named by the system info.
        val camped = signalled?.takeIf { serving == null && common?.cellId != null && it.cellId == common.cellId }
        val pci = serving?.pci ?: camped?.pci ?: pcell?.pci
        val channel = serving?.earfcn ?: camped?.earfcn ?: pcell?.earfcn
        // The serving cell's entry among its channel's cells has 0.1 dB; the signal info rounds to whole dB.
        val itself = serving?.cells?.firstOrNull { it.pci == serving.pci }
        val plmn = serving?.network ?: common?.network ?: sys?.network
        // RF band info keeps the last in-service band through limited service (B7 on a B1 cell), so it is used only
        // for the cell's own channel, or without a channel while in service.
        val radio = rf.firstOrNull { it.radio == NasRadioBand.LTE }?.takeIf { if (channel != null) it.channel == channel.toLong() else !limited }
        val band = pcell?.band ?: radio?.band?.let(::nasLteBand) ?: channel?.let(::lteBandForEarfcn)
        val width = pcell?.widthKhz ?: radio?.widthKhz ?: camped?.bandwidthMhz?.let { (it * 1000).roundToInt() }
        out += RadioCell(
            rat = Rat.LTE, role = CellRole.PRIMARY, mcc = plmn?.mcc, mnc = plmn?.mnc,
            tac = serving?.tac ?: common?.tac ?: camped?.tac, cellId = serving?.cellId ?: common?.cellId,
            pci = pci, arfcn = channel, band = band, bandwidthKhz = width,
            rsrp = itself?.rsrp ?: sig?.lteRsrp?.toDouble(), rsrq = itself?.rsrq ?: sig?.lteRsrq?.toDouble(),
            rssi = itself?.rssi ?: sig?.lteRssi?.toDouble(), sinr = sig?.lteSnr,
            // Round trip in µs; one timing advance step is 16 Ts = 0.5208 µs.
            timingAdvance = loc?.lteTimingAdvanceUs?.takeIf { it >= 0 }?.let { (it / TA_STEP_US).roundToInt() },
        )

        // CA carriers, configured or active. QMI gives no levels for them (DIAG does).
        for (carrier in ownCa?.secondary.orEmpty()) {
            if (!carrier.configured) continue
            out += RadioCell(
                rat = Rat.LTE, role = CellRole.SECONDARY, pci = carrier.pci, arfcn = carrier.earfcn,
                band = carrier.band ?: lteBandForEarfcn(carrier.earfcn), bandwidthKhz = carrier.widthKhz,
            )
        }

        // Neighbours: other cells on the serving channel, then every other measured channel. A CA carrier is measured
        // as a neighbour too; its levels go to the carrier instead of a second row.
        fun heard(measured: NasLocation.LteCell, earfcn: Int) {
            val carrier = out.indexOfFirst { it.role == CellRole.SECONDARY && it.rat == Rat.LTE && it.pci == measured.pci && it.arfcn == earfcn }
            if (carrier >= 0) {
                out[carrier] = out[carrier].copy(rsrp = measured.rsrp, rsrq = measured.rsrq, rssi = measured.rssi)
                return
            }
            out += RadioCell(
                rat = Rat.LTE, role = CellRole.NEIGHBOUR, pci = measured.pci, arfcn = earfcn, band = lteBandForEarfcn(earfcn),
                rsrp = measured.rsrp, rsrq = measured.rsrq, rssi = measured.rssi,
            )
        }
        if (serving != null) for (measured in serving.cells) if (measured.pci != serving.pci) heard(measured, serving.earfcn)
        for (other in loc?.lteElsewhere.orEmpty()) for (measured in other.cells) heard(measured, other.earfcn)
    }

    /** The NR leg beside an LTE anchor, from the system and signal info (NSA gives no identity). */
    private fun nrLeg(out: MutableList<RadioCell>) {
        val channel = sys?.nrArfcn ?: channels?.nrServing?.firstOrNull() ?: loc?.nrArfcn
        out += RadioCell(
            rat = Rat.NR, role = CellRole.SECONDARY, pci = sys?.nrPci, arfcn = channel?.toInt(), band = channel?.let { soleNrBand(it) },
            rsrp = sig?.nrRsrp?.toDouble(), rsrq = sig?.nrRsrq?.toDouble(), sinr = sig?.nrSnr,
        )
    }

    private fun nrAlone(out: MutableList<RadioCell>) {
        val serving = loc?.nr
        val channel = sys?.nrArfcn ?: channels?.nrServing?.firstOrNull() ?: loc?.nrArfcn
        val plmn = serving?.network ?: sys?.camp(Rat.NR)?.network ?: sys?.network
        out += RadioCell(
            rat = Rat.NR, role = CellRole.PRIMARY, mcc = plmn?.mcc, mnc = plmn?.mnc, tac = serving?.tac ?: sys?.nrTac,
            cellId = serving?.cellId ?: sys?.nrCellId, pci = serving?.pci ?: sys?.nrPci, arfcn = channel?.toInt(),
            band = channel?.let { soleNrBand(it) },
            rsrp = serving?.rsrp ?: sig?.nrRsrp?.toDouble(), rsrq = serving?.rsrq ?: sig?.nrRsrq?.toDouble(), sinr = serving?.snr ?: sig?.nrSnr,
        )
        // Further serving channels are NR CA; QMI gives only their frequencies.
        for (other in channels?.nrServing.orEmpty().drop(1)) {
            if (other == channel) continue
            out += RadioCell(rat = Rat.NR, role = CellRole.SECONDARY, arfcn = other.toInt(), band = soleNrBand(other))
        }
    }

    private fun wcdma(out: MutableList<RadioCell>) {
        val serving = loc?.wcdma ?: return
        out += RadioCell(
            rat = Rat.WCDMA, role = CellRole.PRIMARY, mcc = serving.network?.mcc, mnc = serving.network?.mnc, tac = serving.lac,
            cellId = serving.cellId, pci = serving.cell.psc, arfcn = serving.cell.uarfcn, band = wcdmaBandForUarfcn(serving.cell.uarfcn),
            rsrp = serving.cell.rscp.toDouble(), rsrq = ecio(serving.cell),
        )
        for (cell in serving.neighbours) {
            out += RadioCell(rat = Rat.WCDMA, role = CellRole.NEIGHBOUR, pci = cell.psc, arfcn = cell.uarfcn, band = wcdmaBandForUarfcn(cell.uarfcn), rsrp = cell.rscp.toDouble(), rsrq = ecio(cell))
        }
    }

    /** A cell's Ec/Io; 0 and above or below −40 dB means the modem had none. */
    private fun ecio(cell: NasLocation.WcdmaCell): Double? = cell.ecio.takeIf { it in -40..-1 }?.toDouble()

    private fun gsm(out: MutableList<RadioCell>) {
        val serving = loc?.gsm ?: return
        fun cell(from: NasLocation.GsmCell, role: CellRole) = RadioCell(
            rat = Rat.GSM, role = role, mcc = from.network?.mcc, mnc = from.network?.mnc, tac = from.lac, cellId = from.cellId,
            pci = from.bsic, arfcn = from.arfcn, rssi = from.rssi,
        )
        // At the ends of the RxLev scale the cell has no level of its own; use the signal info's.
        out += cell(serving.cell, CellRole.PRIMARY).copy(rssi = serving.cell.rssi ?: sig?.gsmRssi?.toDouble())
        for (other in serving.neighbours) out += cell(other, CellRole.NEIGHBOUR)
    }

    private fun cdma(out: MutableList<RadioCell>) {
        val serving = loc?.cdma
        val camp = sys?.camp(Rat.CDMA)
        val radio = rf.firstOrNull { it.radio == NasRadioBand.CDMA }
        val sid = serving?.sid ?: camp?.sid
        val nid = serving?.nid ?: camp?.tac
        val bid = serving?.baseId?.toLong() ?: camp?.cellId
        val plmn = camp?.network ?: sys?.network
        if (serving == null && camp == null && sig?.cdmaRssi == null) return
        out += RadioCell(
            rat = Rat.CDMA, role = CellRole.PRIMARY,
            mcc = plmn?.mcc, mnc = plmn?.mnc ?: sid?.toString(),
            tac = nid, cellId = bid, pci = serving?.refPn,
            arfcn = radio?.channel?.toInt(), band = radio?.band?.let(::nasCdmaBand),
            rssi = sig?.cdmaRssi?.toDouble(), rsrq = sig?.cdmaEcio,
        )
    }

    private fun evdo(out: MutableList<RadioCell>) {
        val serving = loc?.cdma
        val camp = sys?.camp(Rat.CDMA)
        val radio = rf.firstOrNull { it.radio == NasRadioBand.EVDO } ?: rf.firstOrNull { it.radio == NasRadioBand.CDMA }
        val sid = serving?.sid ?: camp?.sid
        val nid = serving?.nid ?: camp?.tac
        val bid = serving?.baseId?.toLong() ?: camp?.cellId
        val plmn = camp?.network ?: sys?.network
        out += RadioCell(
            rat = Rat.EVDO, role = CellRole.PRIMARY,
            mcc = plmn?.mcc, mnc = plmn?.mnc ?: sid?.toString(),
            tac = nid, cellId = bid, pci = serving?.refPn,
            arfcn = radio?.channel?.toInt(), band = radio?.band?.let(::nasCdmaBand),
            rssi = (sig?.evdoRssi ?: sig?.evdoIo)?.toDouble(), rsrq = sig?.evdoEcio, sinr = sig?.evdoSinr,
        )
    }

    private companion object {
        const val TA_STEP_US = 0.5208
        const val DOMAIN_PACKET = 2
        const val DOMAIN_BOTH = 3
        val TECHNOLOGIES = listOf(Rat.LTE, Rat.NR, Rat.WCDMA, Rat.EVDO, Rat.CDMA, Rat.GSM)
    }
}
