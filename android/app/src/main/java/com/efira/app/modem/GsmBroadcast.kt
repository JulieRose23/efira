package com.efira.app.modem

import com.efira.app.modem.qc.L3Layer
import com.efira.app.modem.qc.L3Message

/** Cell selection and access parameters from SI 3 (TS 44.018 §9.1.35, §10.5.2), mostly as raw broadcast values. */
class GsmCellSelection(
    /** Cell Identity (16 bits). */
    val cellId: Int,
    val lac: Int,
    /** CCCH_CONF: 0 = one basic CCCH, 1 = one combined with SDCCHs, 2/4/6 = two, three, four. */
    val ccchConf: Int,
    /** BS_AG_BLKS_RES: CCCH blocks kept for access grants. */
    val agBlocksReserved: Int,
    /** BS_PA_MFRMS: multiframes between blocks of the same paging subgroup (2–9). */
    val paMultiframes: Int,
    /** T3212 in decihours; 0 = no periodic updating. */
    val t3212: Int,
    /** RADIO-LINK-TIMEOUT: SACCH blocks a dedicated channel may lose (4–64). */
    val radioLinkTimeout: Int? = null,
    /** CELL_RESELECT_HYSTERESIS in dB. */
    val hysteresisDb: Int,
    /** MS_TXPWR_MAX_CCH: power control level allowed on the RACH (dBm depends on the band). */
    val txPowerMaxCch: Int,
    val neci: Boolean,
    /** RXLEV_ACCESS_MIN (0–63, −110 dBm and up). */
    val rxLevAccessMin: Int,
    /** MAX_RETRANS: 1, 2, 4 or 7 additional channel requests. */
    val maxRetransmissions: Int,
    /** TX_INTEGER in slots (3–50). */
    val txInteger: Int,
    /** CELL_BAR_ACCESS. */
    val barred: Boolean,
    /** RE: call re-establishment allowed. */
    val reestablishment: Boolean,
    /** CELL_RESELECT_OFFSET in dB, from the optional selection parameters in the rest octets. */
    val reselectOffsetDb: Int? = null,
    /** TEMPORARY_OFFSET in dB; null without the parameters or when 7 (infinite). */
    val temporaryOffsetDb: Int? = null,
    /** PENALTY_TIME code (0–31): (code + 1) × 20 s; 31 = the offset is subtracted with no temporary one. */
    val penaltyTime: Int? = null,
)

/** SI 13's GPRS cell options (TS 44.060 §12.24) and routing area. */
class GsmGprsOptions(
    val rac: Int,
    /** Network mode of operation: 0 = I, 1 = II, 2 = III. */
    val nmo: Int,
    val t3168Ms: Int,
    val t3192Ms: Int,
    /** EGPRS support from the GPRS Cell Options extension; null if the options end before it. */
    val egprs: Boolean? = null,
)

/**
 * GPRS/EDGE transfer state from RLC/MAC acknowledgements, ours and the network's (TS 44.060): downlink quality as the
 * phone reports it (EGPRS: mean BEP and its variation for GMSK and 8PSK, 0–31 and 0–7, higher is better; GPRS: RXQUAL
 * and SIGN_VAR), C_VALUE (0–63), the TBF TFIs, and the uplink coding the network commands (as in 0x5234: 1–4 =
 * CS-1–4, 7–15 = MCS-1–9). Each field is the newest value; null until seen.
 *
 * A modem may log control blocks of other phones on the same timeslots (Shannon does: about one ack in ten on a
 * Exynos 5400). So network messages count only when addressed to a TFI known to be ours: the uplink TFI from the
 * Immediate Assignment that started the transfer and later assignments, the downlink TFI also from our own acks.
 */
data class GprsLink(
    val dlTfi: Int? = null,
    val gmskMeanBep: Int? = null,
    val gmskCvBep: Int? = null,
    val pskMeanBep: Int? = null,
    val pskCvBep: Int? = null,
    val cValue: Int? = null,
    val rxQual: Int? = null,
    val signVar: Int? = null,
    val ulTfi: Int? = null,
    val ulCommand: Int? = null,
    /** TA (0–63) from the assignment that started the transfer, and its ARFCN (null when hopping): a TA is per cell. */
    val timingAdvance: Int? = null,
    val advanceArfcn: Int? = null,
) {
    fun with(newer: GprsLink) = GprsLink(
        newer.dlTfi ?: dlTfi, newer.gmskMeanBep ?: gmskMeanBep, newer.gmskCvBep ?: gmskCvBep, newer.pskMeanBep ?: pskMeanBep,
        newer.pskCvBep ?: pskCvBep, newer.cValue ?: cValue, newer.rxQual ?: rxQual, newer.signVar ?: signVar,
        newer.ulTfi ?: ulTfi, newer.ulCommand ?: ulCommand,
        newer.timingAdvance ?: timingAdvance, if (newer.timingAdvance != null) newer.advanceArfcn else advanceArfcn,
    )

    /** Fields that count as a change; measurements that move with every acknowledgement are left out. */
    val shown: List<Int?> get() = listOf(dlTfi, gmskMeanBep, gmskCvBep, pskMeanBep, pskCvBep, ulTfi, ulCommand, timingAdvance, advanceArfcn)
}

/**
 * GSM state of one SIM: SI 3 per cell (the modem reads neighbours' too, to rank them; the serving one is found by Cell
 * Identity), plus the newest SI 13, SI 2quater 3G measurement parameters, page mode and channel request cause.
 */
class GsmCellInfo(
    val cells: Map<Int, GsmCellSelection> = emptyMap(),
    val gprs: GsmGprsOptions? = null,
    /** SI 2quater's Qsearch_I (0–15). */
    val qsearchI: Int? = null,
    /** SI 2quater's FDD_Qoffset (0–15). */
    val fddQoffset: Int? = null,
    /** PAGE_MODE: 0 normal, 1 extended, 2 paging reorganisation. */
    val pageMode: Int? = null,
    /** Establishment cause of the last channel request, as text. */
    val cause: String? = null,
    /** GPRS / EDGE from the RLC/MAC acknowledgements (0x5226). */
    val link: GprsLink? = null,
)

/** The GSM band an ARFCN is in (TS 45.005 §2); 512–810 is PCS 1900 in the Americas (MCC 3xx), DCS 1800 elsewhere. */
fun gsmBand(arfcn: Int?, mcc: String?): String? = when (arfcn) {
    null -> null
    in 1..124 -> "GSM 900"
    0, in 975..1023 -> "E-GSM 900"
    in 955..974 -> "R-GSM 900"
    in 128..251 -> "GSM 850"
    in 259..293 -> "GSM 450"
    in 306..340 -> "GSM 480"
    in 512..810 -> if (mcc?.startsWith("3") == true) "PCS 1900" else "DCS 1800"
    in 811..885 -> "DCS 1800"
    else -> null
}

/** Converts a power control level to dBm (TS 45.005 §4.1.1) for the band of [arfcn]. */
fun gsmPowerDbm(level: Int, arfcn: Int?, mcc: String?): Int? {
    val band = gsmBand(arfcn, mcc) ?: return null
    return when {
        band.startsWith("DCS") -> when (level) { in 0..15 -> 30 - 2 * level; 29 -> 36; 30 -> 34; 31 -> 32; else -> 0 }
        band.startsWith("PCS") -> when (level) { in 0..15 -> 30 - 2 * level; 30 -> 33; 31 -> 32; else -> 0 }
        else -> when (level) { in 0..2 -> 39; in 3..19 -> 39 - 2 * (level - 2); else -> 5 }
    }
}

/** Builds [GsmCellInfo] per SIM from a Qualcomm modem's GSM RR signalling (0x512F). */
class GsmBroadcastTracker {
    private class Slot {
        val cells = LinkedHashMap<Int, GsmCellSelection>()
        var gprs: GsmGprsOptions? = null
        var qsearchI: Int? = null
        var fddQoffset: Int? = null
        var pageMode: Int? = null
        var cause: String? = null
        var link: GprsLink? = null
        /** Last packet assignment heard on the CCCH; it is ours once the transfer starts. */
        var assigned: GprsLink? = null
        /** True once a transfer was followed from its assignment; acks to other TFIs are then other phones'. */
        var followed = false
    }

    private val slots = HashMap<Int, Slot>()

    /** Returns true when the message changed something. */
    @Synchronized
    fun on(message: L3Message): Boolean {
        if (message.layer == L3Layer.GSM_RMAC) {
            val slot = slots.getOrPut(message.sim - 1, ::Slot)
            val before = slot.link
            // The transfer has started, so the last assignment heard on the CCCH was ours: while waiting, the modem
            // logs other phones' assignments too and stops listening at its own. New transfer, new TFIs.
            slot.assigned?.let {
                slot.link = it
                slot.followed = true
            }
            slot.assigned = null
            val heard = GsmRr.rlcMac(message.pdu, message.uplink == true, slot.link, slot.followed)
            if (heard != null) slot.link = slot.link?.with(heard) ?: heard
            return slot.link?.shown != before?.shown
        }
        if (message.layer != L3Layer.GSM_RR) return false
        val slot = slots.getOrPut(message.sim - 1, ::Slot)
        if (message.channel == "RACH") {
            val octets = message.pdu.map { it.toInt() and 0xFF }
            val cause = when (octets.size) {
                1 -> GsmRr.establishmentCause(octets[0], slot.cells.values.lastOrNull()?.neci ?: true)
                2 -> GsmRr.packetCause((octets[0] shl 8) or octets[1])
                else -> return false
            }
            return (slot.cause != cause).also { slot.cause = cause }
        }
        val at = GsmRr.start(message) ?: return false
        val pdu = message.pdu
        return when (pdu[at - 1].toInt() and 0xFF) {
            GsmRr.SI3 -> {
                val cell = GsmRr.si3(pdu, at) ?: return false
                slot.cells.remove(cell.cellId)
                if (slot.cells.size >= KEPT) slot.cells.remove(slot.cells.keys.first())
                slot.cells[cell.cellId] = cell
                true
            }
            GsmRr.SI13 -> {
                val options = GsmRr.si13(pdu, at) ?: return false
                slot.gprs = options
                true
            }
            GsmRr.SI2QUATER -> {
                val measured = GsmRr.si2quater(pdu, at) ?: return false
                slot.qsearchI = measured.first
                slot.fddQoffset = measured.second
                true
            }
            in GsmRr.PAGE_MODE_TYPES -> {
                if (pdu[at - 1].toInt() and 0xFF == GsmRr.IMMEDIATE_ASSIGNMENT) GsmRr.packetAssignment(pdu, at)?.let { slot.assigned = it }
                val mode = (pdu.getOrNull(at)?.toInt() ?: return false) and 3
                // 3 = "same as before".
                if (mode == 3 || mode == slot.pageMode) false else true.also { slot.pageMode = mode }
            }
            else -> false
        }
    }

    @Synchronized
    fun snapshot(): Map<Int, GsmCellInfo> = slots.mapValues { (_, s) -> GsmCellInfo(LinkedHashMap(s.cells), s.gprs, s.qsearchI, s.fddQoffset, s.pageMode, s.cause, s.link) }

    private companion object {
        const val KEPT = 32
    }
}

/** Reading GSM RR messages (TS 44.018) and their rest octets (CSN.1). */
object GsmRr {
    const val SI13 = 0x00
    const val SI2QUATER = 0x07
    const val SI3 = 0x1B
    const val IMMEDIATE_ASSIGNMENT = 0x3F
    /** Paging Request 1–3, Immediate Assignment (Extended, Reject): their first octet holds the page mode. */
    val PAGE_MODE_TYPES = setOf(0x21, 0x22, 0x24, 0x3F, 0x39, 0x3A)

    /**
     * Offset of the message contents, after the protocol discriminator and type (the type is the byte before). On
     * BCCH and CCCH, Qualcomm's log keeps the L2 pseudo length in front.
     */
    fun start(message: L3Message): Int? {
        val pdu = message.pdu
        val pd = if (message.channel == "BCCH" || message.channel == "CCCH") 1 else 0
        if (pdu.size < pd + 2 || pdu[pd].toInt() and 0x0F != 6) return null
        return pd + 2
    }

    /** Parses SI 3 from [at] (its Cell Identity). */
    fun si3(p: ByteArray, at: Int): GsmCellSelection? {
        if (p.size < at + 16) return null
        fun u(i: Int) = p[at + i].toInt() and 0xFF
        val control = u(7)
        val selection = u(11)
        val access = u(12)
        val rach = u(13)
        // The rest octets' optional selection parameters: CBQ, CELL_RESELECT_OFFSET, TEMPORARY_OFFSET, PENALTY_TIME.
        val rest = runCatching { Csn(p, at + 16).let { r -> if (r.lh()) intArrayOf(r.bits(1), r.bits(6), r.bits(3), r.bits(5)) else null } }.getOrNull()
        return GsmCellSelection(
            cellId = (u(0) shl 8) or u(1),
            lac = (u(5) shl 8) or u(6),
            ccchConf = control and 7,
            agBlocksReserved = (control shr 3) and 7,
            paMultiframes = (u(8) and 7) + 2,
            t3212 = u(9),
            radioLinkTimeout = ((u(10) and 0x0F) + 1) * 4,
            hysteresisDb = ((selection shr 5) and 7) * 2,
            txPowerMaxCch = selection and 0x1F,
            neci = access and 0x40 != 0,
            rxLevAccessMin = access and 0x3F,
            maxRetransmissions = intArrayOf(1, 2, 4, 7)[(rach shr 6) and 3],
            txInteger = TX_INTEGER[(rach shr 2) and 0xF],
            barred = rach and 2 != 0,
            reestablishment = rach and 1 == 0,
            reselectOffsetDb = rest?.let { it[1] * 2 },
            temporaryOffsetDb = rest?.let { it[2] }?.takeIf { it != 7 }?.let { it * 10 },
            penaltyTime = rest?.get(3),
        )
    }

    /** Parses SI 13 rest octets from [at]; null without them or with a PBCCH (no longer deployed). */
    fun si13(p: ByteArray, at: Int): GsmGprsOptions? = runCatching {
        val r = Csn(p, at)
        if (!r.lh()) return null
        r.skip(3 + 4)                                    // BCCH_CHANGE_MARK, SI_CHANGE_FIELD
        if (r.bit() == 1) {
            r.skip(2)                                    // SI13_CHANGE_MARK
            r.skip(6)                                    // GPRS Mobile Allocation: HSN
            while (r.bit() == 1) r.skip(4)               // RFL_NUMBERs
            if (r.bit() == 0) r.skip(r.bits(6) + 1)      // MA_LENGTH, MA_BITMAP
            else while (r.bit() == 1) r.skip(6)          // ARFCN_INDEXes
        }
        if (r.bit() == 1) return null                    // PBCCH present
        val rac = r.bits(8)
        r.skip(1 + 3 + 2)                                // SPGC_CCCH_SUP, PRIORITY_ACCESS_THR, NETWORK_CONTROL_ORDER
        val nmo = r.bits(2)
        val t3168 = r.bits(3)
        val t3192 = r.bits(3)
        // Rest of the GPRS Cell Options: DRX_TIMER_MAX, ACCESS_BURST_TYPE, CONTROL_ACK_TYPE, BS_CV_MAX, PAN counters,
        // then the extension, whose first bit is EGPRS (no extension = no EGPRS).
        val egprs = runCatching {
            r.skip(3 + 1 + 1 + 4)
            if (r.bit() == 1) r.skip(9)
            if (r.bit() == 0) false else { r.skip(6); r.bit() == 1 }
        }.getOrNull()
        GsmGprsOptions(rac, nmo, (t3168 + 1) * 500, T3192_MS[t3192], egprs)
    }.getOrNull()

    /** SI 2quater's 3G Measurement Parameters (Qsearch_I, FDD_Qoffset) from [at]; null if absent or truncated. */
    fun si2quater(p: ByteArray, at: Int): Pair<Int, Int?>? = runCatching {
        val r = Csn(p, at)
        r.skip(1 + 1 + 1 + 4 + 4)                        // BA_IND, 3G_BA_IND, MP_CHANGE_MARK, SI2quater_INDEX, _COUNT
        if (r.bit() == 1) r.skip(3)                      // Measurement Parameters
        if (r.bit() == 1) {                              // GPRS Real Time Difference
            if (r.bit() == 1) r.rtd(6)
            if (r.bit() == 1) r.rtd(12)
        }
        if (r.bit() == 1) {                              // GPRS BSIC
            if (r.bit() == 1) r.skip(5)
            r.skip(6)
            r.skip(r.bits(7) * 7)
        }
        if (r.bit() == 1) r.skip(r.bits(7))              // GPRS Report Priority
        if (r.bit() == 1) {                              // GPRS Measurement Parameters
            r.skip(3)
            if (r.bit() == 1) r.skip(2)
            if (r.bit() == 1) r.skip(2)
            r.skip(2)
            repeat(5) { if (r.bit() == 1) r.skip(6) }    // 900, 1800, 400, 1900, 850 reporting
        }
        if (r.bit() == 1) {                              // NC Measurement Parameters
            r.skip(2)
            if (r.bit() == 1) r.skip(9)
        }
        if (r.bit() == 1) r.skip(r.bits(8) + 1)          // extension
        if (r.bit() == 1) {                              // 3G Neighbour Cell Description
            if (r.bit() == 1) r.skip(7)
            if (r.bit() == 1) r.skip(7)
            if (r.bit() == 1) {                          // UTRAN FDD
                if (r.bit() == 1) r.skip(3)
                while (r.bit() == 1) {
                    if (r.bit() == 1) return null        // the old FDD-ARFCN-INDEX form
                    r.skip(14 + 1)
                    r.skip(FDD_CELL_BITS.getOrElse(r.bits(5)) { 0 })
                }
            }
            if (r.bit() == 1) {                          // UTRAN TDD
                if (r.bit() == 1) r.skip(1)
                while (r.bit() == 1) {
                    if (r.bit() == 1) return null
                    r.skip(14 + 1)
                    r.skip(TDD_CELL_BITS.getOrElse(r.bits(5)) { 0 })
                }
            }
        }
        if (r.bit() == 0) return null                    // no 3G Measurement Parameters here
        val qsearch = r.bits(4)
        if (r.bit() == 1) r.skip(1)                      // Qsearch_C_Initial
        val offset = if (r.bit() == 1) r.bits(4) else null
        qsearch to offset
    }.getOrNull()

    /**
     * Parses an Immediate Assignment of a packet channel (TS 44.018 §9.1.18, contents from [at]): the timing advance
     * and, for an uplink TBF, the TFI and initial coding from the rest octets (§10.5.2.16), EGPRS or plain Packet
     * Uplink Assignment. Null for a dedicated channel.
     */
    fun packetAssignment(p: ByteArray, at: Int): GprsLink? = runCatching {
        fun u(i: Int) = p[at + i].toInt() and 0xFF
        if (u(0) and 0x10 == 0) return null                  // a dedicated channel, not a TBF
        // Packet Channel Description: the timeslot, then the ARFCN unless hopping.
        val arfcn = if (u(2) and 0x10 == 0) ((u(2) and 3) shl 8) or u(3) else null
        val advance = u(7) and 0x3F
        val r = Csn(p, at + 9 + u(8))                         // after the request reference, the advance, the mobile allocation
        var tfi: Int? = null
        var command: Int? = null
        // A dynamic allocation's TFI: TFI_ASSIGNMENT, POLLING, then USF, USF_GRANULARITY and P0 with PR_MODE.
        fun dynamic(): Int? {
            val assigned = r.bits(5)
            r.skip(1)
            if (r.bit() == 1) return null                    // a fixed allocation (removed from the standard)
            r.skip(3 + 1)
            if (r.bit() == 1) r.skip(4 + 1)
            return assigned
        }
        val first = r.lh()
        val second = r.lh()
        if (!first && second && r.bits(2) == 0) {
            // EGPRS Packet Uplink Assignment: Extended RA, the access technologies asked for, then the allocation.
            r.skip(5)
            if (r.bit() == 1) do r.skip(4) while (r.bit() == 1)
            if (r.bit() == 1) {
                tfi = dynamic()
                if (tfi != null) command = r.bits(4).takeIf { it <= 8 }?.let { it + 7 }
            }
        } else if (first && second && r.bits(2) == 0) {
            // Packet Uplink Assignment.
            if (r.bit() == 1) {
                tfi = dynamic()
                if (tfi != null) command = r.bits(2) + 1
            }
        }
        GprsLink(ulTfi = tfi, ulCommand = command, timingAdvance = advance, advanceArfcn = arfcn)
    }.getOrNull()

    /**
     * Reads the GPRS link from an RLC/MAC control message (bits from the message type on). Uplink: the phone's EGPRS
     * Packet Downlink Ack/Nack (8) and Packet Downlink Ack/Nack (2), which name and measure the downlink TBF. Downlink,
     * only when addressed to a TFI of [own]: Packet Uplink Ack/Nack (9, the commanded coding; see [GprsLink] for
     * [followed]), Packet Downlink Assignment (2), Packet Timeslot Reconfigure (7) and Packet Uplink Assignment (10),
     * which assign TFIs, and Packet Power Control/Timing Advance (5).
     */
    fun rlcMac(p: ByteArray, uplink: Boolean, own: GprsLink? = null, followed: Boolean = false): GprsLink? = runCatching {
        val r = Csn(p, 0)
        val type = r.bits(6)
        /** Reads a Global TFI (direction bit, TFI); true if it is ours. */
        fun mine(): Boolean {
            val downlink = r.bit() == 1
            val tfi = r.bits(5)
            return tfi == (if (downlink) own?.dlTfi else own?.ulTfi)
        }
        when {
            uplink && type == 8 -> {
                val tfi = r.bits(5)
                r.skip(1)                                    // MS_OUT_OF_MEMORY
                if (r.bit() == 0) return GprsLink(dlTfi = tfi)
                val gmsk = if (r.bit() == 1) r.bits(5) to r.bits(3) else null
                val psk = if (r.bit() == 1) r.bits(5) to r.bits(3) else null
                GprsLink(dlTfi = tfi, gmskMeanBep = gmsk?.first, gmskCvBep = gmsk?.second, pskMeanBep = psk?.first, pskCvBep = psk?.second, cValue = r.bits(6))
            }
            uplink && type == 2 -> {
                val tfi = r.bits(5)
                r.skip(1 + 7 + 64)                           // Ack/Nack Description
                if (r.bit() == 1) r.skip(4 + 2 + 1 + 1 + 16) // Channel Request Description
                val c = r.bits(6)
                val q = r.bits(3)
                GprsLink(dlTfi = tfi, cValue = c, rxQual = q, signVar = r.bits(6))
            }
            !uplink && type == 9 -> {
                r.skip(2)                                    // PAGE_MODE
                if (r.bits(2) != 0) return null              // not addressed by its TFI
                val tfi = r.bits(5)
                // Another phone's. Until a transfer was followed from its assignment, any TFI is taken as ours.
                if (followed && tfi != own?.ulTfi) return null
                if (r.bit() == 0) return GprsLink(ulTfi = tfi, ulCommand = r.bits(2) + 1)
                if (r.bits(2) != 0) return null
                val command = r.bits(4).takeIf { it <= 8 }?.let { it + 7 }
                // For our own TBF: the timing advance, after RESEGMENT, PRE_EMPTIVE_TRANSMISSION, two retransmission
                // requests, the contention resolution TLLI and TBF_EST.
                val advance = if (followed) runCatching {
                    r.skip(4)
                    if (r.bit() == 1) r.skip(32)
                    r.skip(1)
                    if (r.bit() == 1 && r.bit() == 1) r.bits(6) else null
                }.getOrNull() else null
                GprsLink(ulTfi = tfi, ulCommand = command, timingAdvance = advance, advanceArfcn = own?.advanceArfcn)
            }
            !uplink && type == 5 -> {
                // Packet Power Control/Timing Advance to our TFI: the network's updated timing advance.
                r.skip(2)                                    // PAGE_MODE
                if (r.bit() == 1 || !mine()) return null     // by a TQI or a request reference, or another phone's
                if (r.bit() == 1) return null                // message escape
                if (r.bit() == 1) r.skip(4 + 5 + 5 + 4 + 1 + 1 + 4) // Global Power Control Parameters
                if (r.bit() == 1 && r.bit() == 1) return null        // power control parameters only
                if (r.bit() == 1) GprsLink(timingAdvance = r.bits(6), advanceArfcn = own?.advanceArfcn) else null
            }
            !uplink && type == 2 -> {
                r.skip(2)                                    // PAGE_MODE
                if (r.bit() == 1) r.skip(16)                 // PERSISTENCE_LEVEL
                if (r.bit() == 1 || !mine()) return null     // by a TLLI, or to another phone
                if (r.bit() == 1) return null                // message escape
                r.skip(2 + 1 + 1 + 8)                        // MAC_MODE, RLC_MODE, CONTROL_ACK, TIMESLOT_ALLOCATION
                r.timingAdvance()
                if (r.bit() == 1) r.skip(4 + 1 + 1)          // P0, BTS_PWR_CTRL_MODE, PR_MODE
                if (r.bit() == 1) r.frequencyParameters()
                if (r.bit() == 1) GprsLink(dlTfi = r.bits(5)) else null
            }
            !uplink && type == 7 -> {
                r.skip(2 + 1)                                // PAGE_MODE, the Global TFI's prefix
                if (!mine()) return null
                var command: Int? = null
                if (r.bit() == 0) {
                    command = r.bits(2) + 1
                    r.globalTimingAdvance()
                } else {
                    if (r.bits(2) != 0) return null
                    if (r.bit() == 1) return null            // COMPACT's reduced MA
                    command = r.bits(4).takeIf { it <= 8 }?.let { it + 7 }
                    r.skip(1)                                // RESEGMENT
                    if (r.bit() == 1) r.skip(5)              // the downlink's EGPRS window
                    if (r.bit() == 1) r.skip(5)              // the uplink's
                    r.skip(2)                                // LINK_QUALITY_MEASUREMENT_MODE
                    r.globalTimingAdvance()
                    if (r.bit() == 1) r.skip(2)              // Packet Extended Timing Advance
                }
                r.skip(1 + 1)                                // DOWNLINK_RLC_MODE, CONTROL_ACK
                val down = if (r.bit() == 1) r.bits(5) else null
                val up = if (r.bit() == 1) r.bits(5) else null
                GprsLink(dlTfi = down, ulTfi = up, ulCommand = command)
            }
            !uplink && type == 10 -> {
                r.skip(2)                                    // PAGE_MODE
                if (r.bit() == 1) r.skip(16)                 // PERSISTENCE_LEVEL
                if (r.bit() == 1 || !mine()) return null     // by a TLLI, a TQI or a request reference; or another phone's
                val command: Int?
                if (r.bit() == 0) {
                    command = r.bits(2) + 1
                    r.skip(1)                                // TLLI_BLOCK_CHANNEL_CODING
                    r.timingAdvance()
                } else {
                    if (r.bits(2) != 0) return null
                    if (r.bit() == 1) r.skip(32)             // CONTENTION_RESOLUTION_TLLI
                    if (r.bit() == 1) return null            // COMPACT's reduced MA
                    command = r.bits(4).takeIf { it <= 8 }?.let { it + 7 }
                    r.skip(1 + 5)                            // RESEGMENT, EGPRS_WINDOW_SIZE
                    if (r.bit() == 1) do r.skip(4) while (r.bit() == 1) // the access technologies asked for
                    r.skip(1 + 1)                            // ARAC RETRANSMISSION REQUEST, TLLI_BLOCK_CHANNEL_CODING
                    if (r.bit() == 1) r.skip(4)              // BEP_PERIOD2
                    r.timingAdvance()
                    if (r.bit() == 1) r.skip(2)              // Packet Extended Timing Advance
                }
                if (r.bit() == 1) r.frequencyParameters()
                if (r.bits(2) != 1) return null              // only a dynamic allocation carries a TFI here
                r.skip(1)                                    // EXTENDED_DYNAMIC_ALLOCATION
                if (r.bit() == 1) r.skip(4 + 1)              // P0, PR_MODE
                r.skip(1)                                    // USF_GRANULARITY
                if (r.bit() == 1) GprsLink(ulTfi = r.bits(5), ulCommand = command) else null
            }
            else -> null
        }
    }.getOrNull()

    /** Channel request cause (TS 44.018 Table 9.1.8.1) from the 8-bit RA; some codes depend on the cell's [neci]. */
    fun establishmentCause(ra: Int, neci: Boolean): String = when {
        ra shr 5 == 0b101 -> "Emergency Call"
        ra shr 5 == 0b110 -> "Call Re-establishment"
        ra shr 2 == 0b011010 || ra shr 2 == 0b011011 -> "Call Re-establishment"
        ra shr 5 == 0b100 || ra shr 4 == 0b0010 || ra shr 4 == 0b0011 -> "Answer to Paging"
        ra shr 5 == 0b111 -> "Originating Call"
        neci && (ra shr 4 == 0b0100 || ra shr 4 == 0b0101) -> "Originating Call"
        ra shr 3 == 0b01110 -> "One Phase Packet Access"
        ra shr 3 == 0b01111 -> "Single Block Packet Access"
        neci && ra shr 4 == 0b0000 -> "Location Updating"
        neci && ra shr 4 == 0b0001 -> "Other Procedures"
        !neci && ra shr 5 == 0b000 -> "Location Updating"
        else -> "Reserved"
    }

    /** What an EGPRS packet channel request's 11 bits ask for (TS 44.060 §11.2.5a). */
    fun packetCause(request: Int): String = when {
        request shr 10 == 0 || request shr 8 == 0b101 || request shr 5 == 0b110101 -> "One Phase Packet Access"
        request shr 5 == 0b110000 || request shr 5 == 0b111000 -> "Two Phase Packet Access"
        request shr 5 == 0b110011 || request shr 5 == 0b111001 -> "Signalling"
        request shr 5 == 0b110110 -> "Dedicated Channel"
        request shr 5 == 0b110111 -> "Emergency Call"
        else -> "Reserved"
    }

    private val TX_INTEGER = intArrayOf(3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 14, 16, 20, 25, 32, 50)
    private val T3192_MS = intArrayOf(500, 1000, 1500, 0, 80, 120, 160, 200)
    /** p(n) and q(n) of TS 44.018 §9.1.54: bit lengths of n FDD or TDD cells' information. */
    private val FDD_CELL_BITS = intArrayOf(0, 10, 19, 28, 36, 44, 52, 60, 67, 74, 81, 88, 95, 102, 109, 116, 122)
    private val TDD_CELL_BITS = intArrayOf(0, 9, 17, 25, 32, 39, 46, 53, 59, 65, 71, 77, 83, 89, 95, 101, 106, 111, 116, 121, 126)
}

/** A CSN.1 bit reader over rest octets; reading past the end throws. */
private class Csn(private val p: ByteArray, octet: Int) {
    private var at = octet * 8

    fun bit(): Int {
        val byte = p[at shr 3].toInt()
        return (byte shr (7 - (at++ and 7))) and 1
    }

    fun bits(n: Int): Int {
        var value = 0
        repeat(n) { value = (value shl 1) or bit() }
        return value
    }

    fun skip(n: Int) {
        require(at + n <= p.size * 8)
        at += n
    }

    /** Packet Timing Advance (TS 44.060 §12.12): the value, then the index with its timeslot. */
    fun timingAdvance() {
        if (bit() == 1) skip(6)
        if (bit() == 1) skip(4 + 3)
    }

    /** Global Packet Timing Advance (§12.12a): the value, then the uplink and downlink indexes with timeslots. */
    fun globalTimingAdvance() {
        if (bit() == 1) skip(6)
        if (bit() == 1) skip(4 + 3)
        if (bit() == 1) skip(4 + 3)
    }

    /** Skips Frequency Parameters (§12.8); direct encoding 1 (a whole GPRS Mobile Allocation) is not parsed. */
    fun frequencyParameters() {
        skip(3)
        when (bits(2)) {
            0 -> skip(10)
            1 -> {
                skip(6 + 4)
                if (bit() == 1) {
                    skip(2)
                    if (bit() == 1) skip(2)
                }
            }
            3 -> {
                skip(6 + 6)
                skip(8 * (bits(4) + 3))
            }
            else -> error("direct encoding 1")
        }
    }

    /** An L/H bit: H (true) when it differs from the spare padding 0x2B's bit at its place. */
    fun lh(): Boolean {
        val padding = (0x2B shr (7 - (at and 7))) and 1
        return bit() != padding
    }

    /** GPRS Real Time Difference's RTD6 or RTD12 structs: { 0|1 BA_Index_Start_RTD } <struct> { 0 <struct> } ** 1. */
    fun rtd(width: Int) {
        if (bit() == 1) skip(5)
        do { while (bit() == 0) skip(width) } while (bit() == 0)
    }
}
