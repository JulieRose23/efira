package com.efira.app.modem.sec

import com.efira.app.modem.qc.RachConfig

/**
 * What [SdmDecode] carries from a Shannon modem's readings and signalling to the ones after them, one per stream: the
 * live modem's ([ShannonSource]; its log decodes the signalling with the same state), a log read back
 * ([com.efira.app.modem.log.ModemSession.load]), an anonymous copy being made. A past moment decoded again uses a
 * [copy], so it cannot change what the live stream decodes next.
 *
 * Guarded by its own lock: a [copy] may be taken on another thread than the one decoding into it.
 */
class SdmState {
    /** Each SIM's last NR accesses and their cells, oldest dropped first ([SdmDecode.nrTaOfCell]). */
    internal val accessCells = HashMap<Int, ArrayDeque<AccessCell>>()

    /** Per SIM: what its LTE random access needs from its readings. */
    internal val rachStates = HashMap<Int, RachState>()

    /** LTE preamble records (0x55) come from this modem, for either SIM. */
    internal var preamblesLogged = false

    /** The CID each 2G serving cell was read with, for readings that carry none of their own. */
    internal val cellIdOf = HashMap<GsmCellKey, Int>()

    /** LAC and CID (packed) of cells whose own SI 3 gave a padding-like CID. */
    internal val paddingLikeCells = HashSet<Int>()

    /** The PHY carrier each SCell was last paired with by RBs, keyed by the SCell's SSB channel and PCI. */
    internal val carrierOf = HashMap<Long, Int>()

    /** The MCS table the NR uplink last used, as its block sizes showed (true: up to 256QAM); null until known. */
    internal var uplinkTo256: Boolean? = null

    /** When the receiver's latest 3G RLC statistics record was made (ms) and how long after the one before it. */
    internal var rlcAt = 0L
    internal var rlcAfter = 0L

    /** Per SIM: its 3G acknowledged RLC counters as last read ([SdmDecode.rlcAmChange]). */
    internal val rlcAm = HashMap<Int, RlcAm>()

    /** Per SIM (1-based): dedicated 2G channel assignment and ciphering seen in GSM RR signalling. */
    internal val gsmDedicated = HashMap<Int, GsmDedicated>()

    /** Per SIM (1-based): the CDMA sector its 1x and EV-DO overhead messages named ([SdmCdma]). */
    internal val cdmaHeard = HashMap<Int, CdmaHeard>()

    /** Per SIM slot: arrival time (ms) and preceding gap (ms) of the latest raw LTE 0x12 record, for the raw-path gap bound. */
    internal val lteDlAt = HashMap<Int, Pair<Long, Long>>()

    /** Per SIM (1-based): latest LTE RRC state from 0x02:0x51 when delivered as a signalling message (older recordings). */
    internal val lteRrcState = HashMap<Int, String>()

    /** A snapshot: decoding into it leaves this one unchanged. */
    fun copy(): SdmState = synchronized(this) {
        val copy = SdmState()
        for ((slot, cells) in accessCells) copy.accessCells[slot] = cells.mapTo(ArrayDeque()) { it.copy() }
        for ((sim, rach) in rachStates) copy.rachStates[sim] = rach.copy()
        copy.preamblesLogged = preamblesLogged
        copy.cellIdOf.putAll(cellIdOf)
        copy.paddingLikeCells.addAll(paddingLikeCells)
        copy.carrierOf.putAll(carrierOf)
        copy.uplinkTo256 = uplinkTo256
        copy.rlcAt = rlcAt
        copy.rlcAfter = rlcAfter
        copy.rlcAm.putAll(rlcAm)
        for ((sim, ch) in gsmDedicated) copy.gsmDedicated[sim] = ch.copy()
        for ((sim, heard) in cdmaHeard) copy.cdmaHeard[sim] = heard.copy()
        copy.lteDlAt.putAll(lteDlAt)
        copy.lteRrcState.putAll(lteRrcState)
        copy
    }

    /**
     * An NR random access (record arrival, ms) and the primary cell it was made on (SSB NR-ARFCN and PCI; [settled]: for
     * good) with its timing advance, or [onPscell]: NR-DC's PSCell's, then without them.
     */
    internal class AccessCell(
        val at: Long, var arfcn: Int? = null, var pci: Int? = null, var ta: Int? = null, var settled: Boolean = false, var onPscell: Boolean = false,
    ) {
        fun copy() = AccessCell(at, arfcn, pci, ta, settled, onPscell)
    }

    /** What a SIM's random access needs from its readings: cell settings, path loss, last preamble and L1 failure event. */
    internal class RachState(
        var config: RachConfig? = null, var preambles: Int? = null, var pathloss: Double? = null, var preamble: Int? = null,
        var lastTriggerAt: Long = Long.MIN_VALUE,
        /** A preamble is out and its attempt has not ended. */
        var open: Boolean = false,
        /** The access's cause code and preambles so far. */
        var cause: Int? = null, var tries: Int = 0,
        /** The last answered attempt's temporary C-RNTI and time, and the last failure's time (ms, [SdmDecode.clock]). */
        var answeredRnti: Int? = null, var answeredAt: Long? = null, var failedAt: Long? = null,
        /** Uplink width in resource blocks by PCI (0x06). */
        val uplinkBlocks: HashMap<Int, Int> = HashMap(),
    ) {
        fun copy() = RachState(
            config, preambles, pathloss, preamble, lastTriggerAt, open, cause, tries, answeredRnti, answeredAt, failedAt, HashMap(uplinkBlocks),
        )
    }

    /**
     * A SIM's 3G acknowledged RLC counters of a record made at [at] (ms): by data bearer, PDUs sent (those sent again
     * included), sent again, received, received in error; and the change since the record before. Not changed once made.
     */
    internal class RlcAm(val at: Long, val counts: Map<Int, IntArray>, val round: SdmDecode.RlcAmRound?)

    /** A 2G cell without its CID. */
    internal data class GsmCellKey(val mcc: String, val mnc: String, val lac: Int, val arfcn: Int, val bsic: Int?)

    /**
     * A CDMA sector as its overhead messages named it: pilot PN, SID, NID (Sync Channel, System Parameters), CDMA channel
     * (Sync Channel), base station id (System Parameters), EV-DO color code (QuickConfig).
     */
    internal data class CdmaHeard(
        var pn: Int? = null, var sid: Int? = null, var nid: Int? = null, var channel: Int? = null, var baseId: Int? = null, var color: Int? = null,
    )

    /** Dedicated 2G channel assignment and ciphering tracked from GSM RR signalling (TS 44.018). */
    internal data class GsmDedicated(
        var type: Int? = null,
        var subchannel: Int? = null,
        var timeslot: Int? = null,
        var tsc: Int? = null,
        var hopping: Boolean? = null,
        var maio: Int? = null,
        var hsn: Int? = null,
        var arfcn: Int? = null,
        var frequencies: Int? = null,
        var cipher: Int? = null,
        var mode: Int? = null,
    )
}
