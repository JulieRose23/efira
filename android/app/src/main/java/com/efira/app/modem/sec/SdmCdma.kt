package com.efira.app.modem.sec

import com.efira.app.modem.CellRole
import com.efira.app.modem.NetworkMode
import com.efira.app.modem.RadioCell
import com.efira.app.modem.Rat
import com.efira.app.modem.SimRadio
import com.efira.app.modem.qc.DiagCdma
import com.efira.app.modem.qc.DiagEvdo
import com.efira.app.modem.qc.DiagStats
import com.efira.app.modem.qc.L3Layer
import com.efira.app.modem.qc.L3Message
import com.efira.app.modem.qc.ModemLog
import com.efira.app.modem.qc.QcLogRaw

/**
 * CDMA2000 on a Shannon modem (group 0x0B, selected from helper v54): 1xRTT's and 1xEV-DO's basic information
 * (0x00, 0x01) and their layer 3 messages (0x30, 0x31). Layouts as the modem's field tables give them by interface
 * version; no CDMA network has been read with them, so Ec/Io and SINR are taken as whole dB without confirmation.
 */
internal object SdmCdma {
    const val GROUP = 0x0B
    const val ONE_X = 0x00
    const val EVDO = 0x01
    const val ONE_X_L3 = 0x30
    const val EVDO_L3 = 0x31

    /** The LTE cell item this long fresh means the SIM is on LTE, whatever CDMA items it still holds. */
    private const val LTE_GONE_MS = 2_000

    /** A periodic item older than this is stale ([SdmDecode]'s too). */
    private const val FRESH_MS = 4_000

    /** Interface versions from 5.31 carry the long layouts; 0 (not said yet) reads as new, as elsewhere. */
    private fun long(icd: Int): Boolean = icd == 0 || icd >= 531

    /**
     * 1x basic information: state (u8, call processing per C.S0005: [ONE_X_STATES]), then RSSI (i16, dBm), from 5.31 a
     * second RSSI, Ec/Io (i16, dB), from 5.31 SINR (i16), the reference pilot's PN (i32), and from 5.31 transmit power
     * (i16, dBm) and forward FER (i32, % × 100). 19 bytes, 9 before 5.31.
     */
    class OneX(val state: Int, val rssi: Int, val rssi1: Int?, val ecio: Int, val pn: Int, val txPower: Int?, val ferHundredths: Int?)

    fun oneX(p: SdmDecode.Bytes, icd: Int): OneX? {
        if (p.size < 1) return null
        return if (long(icd)) OneX(p.u8(0), p.s16(1), p.s16(3), p.s16(5), p.u32(9), p.s16(13), p.u32(15))
        else OneX(p.u8(0), p.s16(1), null, p.s16(3), p.u32(5), null, null)
    }

    /**
     * 1xEV-DO basic information: state (u8: [EVDO_STATES]), RSSI (i16, dBm), from 5.31 a second RSSI, Ec/Io (i16, dB),
     * from 5.31 SINR (i16, dB), the serving pilot's PN (i32), DRC (i16, the index), PER (i32, % × 100), then the rake
     * fingers (count, 8 × SINR and Ec/Io, without their PNs). 52 bytes, 48 before 5.31.
     */
    class Evdo(val state: Int, val rssi: Int, val rssi1: Int?, val ecio: Int, val sinr: Int?, val pn: Int, val drc: Int, val perHundredths: Int)

    fun evdo(p: SdmDecode.Bytes, icd: Int): Evdo? {
        if (p.size < 1) return null
        return if (long(icd)) Evdo(p.u8(0), p.s16(1), p.s16(3), p.s16(5), p.s16(7), p.u32(9), p.s16(13), p.u32(15))
        else Evdo(p.u8(0), p.s16(1), null, p.s16(3), null, p.u32(5), p.s16(9), p.u32(11))
    }

    val ONE_X_STATES = listOf(
        "System Determination", "Pilot Acquisition", "Sync Acquisition", "Timing Change", "Idle", "Update Overhead",
        "Page Response", "Order Response", "Origination", "Registration", "Traffic Init", "Wait Order", "Wait Answer",
        "Conversation", "Release",
    )
    val EVDO_STATES = listOf("Inactive", "Searching", "Idle", "Active", "Traffic", "Sleep")

    /** Forward rate of each DRC index, kbit/s (C.S0024 table 9.2.1.2.4.2-1; 0 is the null rate). */
    private val DRC_KBPS = listOf(0.0, 38.4, 76.8, 153.6, 307.2, 307.2, 614.4, 614.4, 921.6, 1228.8, 1228.8, 1843.2, 2457.6, 1536.0, 3072.0)

    private fun dbm(value: Int?): Double? = value?.takeIf { it in -120..-10 }?.toDouble()
    private fun ecio(value: Int): Double? = value.takeIf { it in -40..0 }?.toDouble()
    private fun pn(value: Int): Int? = value.takeIf { it in 0..511 }

    /**
     * The SIM on CDMA2000, from its own fresh basic information while LTE's cell item is not fresh: the modem's
     * technology byte has no value of its own for it. 1x counts in states 1…14 except registration (9), EV-DO in 1…4;
     * with both, EV-DO is the network mode (a hybrid phone's data) and 1x's figures stay beside it. Null if neither.
     */
    fun radio(raw: SdmSimRaw, icd: Int, state: SdmState, lteCells: SdmItem?): SimRadio? {
        if (lteCells != null && lteCells.ageMs <= LTE_GONE_MS) return null
        fun item(command: Int) = raw.items[SdmRaw.key(GROUP, command)]?.takeIf { it.ageMs <= FRESH_MS }?.let { SdmDecode.Bytes(it.bytes) }
        val oneX = item(ONE_X)?.let { oneX(it, icd) }?.takeIf { it.state in 1..14 && it.state != 9 }
        val evdo = item(EVDO)?.let { evdo(it, icd) }?.takeIf { it.state in 1..4 }
        if (oneX == null && evdo == null) return null
        val heard = synchronized(state) { state.cdmaHeard[raw.slot + 1]?.copy() }
        val cdma = oneX?.let { x ->
            DiagCdma(
                pn = pn(x.pn), state = ONE_X_STATES.getOrNull(x.state), rssi = dbm(x.rssi), ecio = ecio(x.ecio),
                txPower = x.txPower?.takeIf { it in -60..33 }?.toDouble(), fer = x.ferHundredths?.takeIf { it in 0..10_000 }?.div(100.0),
                channel = heard?.takeIf { it.pn == pn(x.pn) }?.channel,
            )
        }
        val hdr = evdo?.let { e ->
            DiagEvdo(
                pn = pn(e.pn), state = EVDO_STATES.getOrNull(e.state), rssi = dbm(e.rssi), ecio = ecio(e.ecio),
                sinr = e.sinr?.takeIf { it > -20 && it <= 20 }?.toDouble(), drc = e.drc.takeIf { it in DRC_KBPS.indices },
                dlKbps = DRC_KBPS.getOrNull(e.drc)?.takeIf { e.state == 4 }, per = e.perHundredths.takeIf { it in 0..10_000 }?.div(100.0),
                colorCode = heard?.color,
            )
        }
        // The identity of the 1x sector the overhead messages came from, while its pilot is the one measured.
        val pilot = cdma?.pn ?: hdr?.pn
        val known = heard?.takeIf { it.pn != null && it.pn == pilot }
        val cell = if (hdr != null) {
            RadioCell(
                rat = Rat.EVDO, role = CellRole.PRIMARY, mnc = known?.sid?.toString(), tac = known?.nid, cellId = known?.baseId?.toLong(),
                pci = hdr.pn, arfcn = known?.channel, rssi = hdr.rssi, rsrq = hdr.ecio, sinr = hdr.sinr,
            )
        } else {
            RadioCell(
                rat = Rat.CDMA, role = CellRole.PRIMARY, mnc = known?.sid?.toString(), tac = known?.nid, cellId = known?.baseId?.toLong(),
                pci = cdma?.pn, arfcn = known?.channel, rssi = cdma?.rssi, rsrq = cdma?.ecio,
            )
        }
        val diag = DiagStats(windowMs = 1000, carriers = emptyList(), cdma = cdma, evdo = hdr)
        return SimRadio(raw.subscriptionId, raw.slot, raw.carrier, if (hdr != null) NetworkMode.EVDO else NetworkMode.CDMA, listOf(cell), diag)
    }

    // ── Layer 3 ─────────────────────────────────────────────────────────────

    /** The 1x layer 3 item's header: direction (0 forward), channel (0 common, 1 dedicated), message tag, four bytes, bits, bytes. */
    const val ONE_X_HEAD = 11

    /** The 1xEV-DO layer 3 item's header: direction, protocol type (C.S0024), protocol subtype (u16), two bytes, bytes. */
    const val EVDO_HEAD = 8

    private val ONE_X_CHANNELS = listOf("F-CSCH", "F-DSCH", "R-CSCH", "R-DSCH")

    /**
     * The modem's own message tags per channel (not C.S0005's MSG_TYPE, which the message leaves out): the forward
     * common channel's, the forward dedicated one's, the reverse common one's, the reverse dedicated one's.
     */
    private val ONE_X_NAMES: List<Map<Int, String>> = listOf(
        mapOf(
            0 to "Sync Channel", 1 to "Order", 84 to "General Page", 90 to "System Parameters", 91 to "Access Parameters",
            92 to "Neighbor List", 93 to "CDMA Channel List", 94 to "Extended System Parameters",
            203 to "MEID Extended Channel Assignment",
        ),
        mapOf(
            1 to "Order", 2 to "Data Burst", 32 to "Flash With Information", 34 to "Service Request", 36 to "Service Option Control",
            42 to "Alert With Information", 44 to "In-Traffic System Parameters", 46 to "Power Control Parameters",
            51 to "Service Connect", 53 to "Power Control", 54 to "Extended Neighbor List Update",
            62 to "Extended Supplemental Channel Assignment", 74 to "Authentication Challenge", 75 to "SSD Update",
            76 to "Status Request", 204 to "MEID Universal Handoff Direction",
        ),
        mapOf(1 to "Order", 3 to "Registration", 4 to "Origination", 5 to "Page Response"),
        mapOf(
            1 to "Order", 2 to "Data Burst", 10 to "Authentication Challenge Response", 11 to "Status Response",
            19 to "Pilot Strength Measurement", 20 to "Power Measurement Report", 23 to "Handoff Completion",
            25 to "Service Connect Completion", 26 to "Supplemental Channel Request", 29 to "Periodic Pilot Strength Measurement",
            33 to "Send Burst DTMF", 34 to "Service Request", 35 to "Service Response",
        ),
    )

    /**
     * Maps Shannon's per-channel 1x message tags to standard 3GPP2 C.S0005 `(channel, MSG_TYPE)` so [com.efira.app.modem.asn1.Cdma1xTree]
     * can decode the full bit-level message fields after prepending MSG_TYPE.
     */
    private val ONE_X_CS0005: List<Map<Int, Pair<String, Int>>> = listOf(
        // 0: F-CSCH (Sync + Paging)
        mapOf(
            0 to ("F-SYNC" to 0x01), 1 to ("F-PCH" to 0x07), 84 to ("F-PCH" to 0x11),
            90 to ("F-PCH" to 0x01), 91 to ("F-PCH" to 0x02), 92 to ("F-PCH" to 0x03),
            93 to ("F-PCH" to 0x04), 94 to ("F-PCH" to 0x0D), 203 to ("F-PCH" to 0x15),
        ),
        // 1: F-DSCH (Forward Traffic Channel)
        mapOf(
            1 to ("F-TC" to 0x01), 2 to ("F-TC" to 0x04), 32 to ("F-TC" to 0x0E),
            34 to ("F-TC" to 0x12), 36 to ("F-TC" to 0x15), 42 to ("F-TC" to 0x03),
            44 to ("F-TC" to 0x07), 46 to ("F-TC" to 0x0A), 51 to ("F-TC" to 0x14),
            54 to ("F-TC" to 0x08), 74 to ("F-TC" to 0x02), 75 to ("F-TC" to 0x0D),
            76 to ("F-TC" to 0x10), 204 to ("F-TC" to 0x1B),
        ),
        // 2: R-CSCH (Access Channel)
        mapOf(
            1 to ("R-ACH" to 0x02), 3 to ("R-ACH" to 0x01), 4 to ("R-ACH" to 0x04), 5 to ("R-ACH" to 0x05),
        ),
        // 3: R-DSCH (Reverse Traffic Channel)
        mapOf(
            1 to ("R-TC" to 0x01), 2 to ("R-TC" to 0x04), 10 to ("R-TC" to 0x02),
            11 to ("R-TC" to 0x08), 19 to ("R-TC" to 0x05), 20 to ("R-TC" to 0x06),
            23 to ("R-TC" to 0x0A), 29 to ("R-TC" to 0x19), 33 to ("R-TC" to 0x07),
        ),
    )

    /** Big-endian bits of [p] from bit [from], [count] of them; null past the message's [limit] bits. */
    private fun bits(p: ByteArray, from: Int, count: Int, limit: Int): Int? {
        if (from + count > limit || (from + count + 7) / 8 > p.size) return null
        var value = 0
        for (k in from until from + count) value = (value shl 1) or ((p[k / 8].toInt() shr (7 - k % 8)) and 1)
        return value
    }

    /**
     * A 1x layer 3 item (0x30) as a message: the header above, then the message's fields per C.S0005, big-endian bits
     * without MSG_TYPE and without layer 2's fields. The common channel's Sync Channel and System Parameters name the
     * sector ([SdmState.cdmaHeard]): SID, NID and pilot PN, the CDMA channel (Sync Channel), the base station's id.
     */
    fun oneXMessage(raw: QcLogRaw, state: SdmState): ModemLog? {
        val p = raw.payload
        if (p.size < ONE_X_HEAD) return null
        val b = SdmDecode.Bytes(p)
        val way = b.u8(0)
        val kind = b.u8(1)
        if (way > 1 || kind > 1) return null
        val length = b.u16(9)
        if (length == 0 || ONE_X_HEAD + length > p.size) return null
        val pdu = p.copyOfRange(ONE_X_HEAD, ONE_X_HEAD + length)
        val bits = b.u16(7).takeIf { it in 1..length * 8 } ?: (length * 8)
        val tag = b.u8(2)
        val channel = way * 2 + kind
        if (channel == 0 && (tag == 0 || tag == 90)) {
            // Sync Channel: P_REV, MIN_P_REV, SID, NID, PILOT_PN, …, CDMA_FREQ at 151. System Parameters: PILOT_PN,
            // CONFIG_MSG_SEQ, SID, NID, REG_ZONE, TOTAL_ZONES, ZONE_TIMER, MULT_SIDS, MULT_NIDS, BASE_ID at 66.
            val sync = tag == 0
            val sid = bits(pdu, if (sync) 16 else 15, 15, bits)
            val nid = bits(pdu, if (sync) 31 else 30, 16, bits)
            val pilot = bits(pdu, if (sync) 47 else 0, 9, bits)
            if (sid != null && pilot != null) synchronized(state) {
                val heard = state.cdmaHeard.getOrPut(raw.sim) { SdmState.CdmaHeard() }
                if (heard.pn != pilot) { heard.baseId = null; heard.channel = null }
                heard.pn = pilot
                heard.sid = sid
                heard.nid = nid
                if (sync) bits(pdu, 151, 11, bits)?.let { heard.channel = it }
                else heard.baseId = bits(pdu, 66, 16, bits)
            }
        }
        val name = ONE_X_NAMES[channel][tag] ?: "1x Message $tag"
        val asnType = ONE_X_CS0005[channel][tag]?.let { (stdCh, msgType) -> "$stdCh:$msgType" }
        return L3Message(raw.number, raw.at, raw.sim, L3Layer.CDMA_1X, way == 1, ONE_X_CHANNELS[channel], name, null, null, null, pdu, asnType)
    }

    /** C.S0024's messages by protocol type, for protocol subtype 0 (and the configuration messages of every protocol). */
    private val EVDO_NAMES: Map<Int, Map<Int, String>> = mapOf(
        2 to mapOf(0x00 to "ACAck", 0x01 to "AccessParameters"),
        3 to mapOf(0x00 to "FixedModeEnable", 0x01 to "FixedModeXoff"),
        4 to mapOf(0x00 to "RTCAck", 0x02 to "UnicastReverseRateLimit"),
        10 to mapOf(0x00 to "Redirect", 0x01 to "ConnectionFailureReport", 0x02 to "ConnectionFailureReportAck"),
        12 to mapOf(0x00 to "Page", 0x01 to "ConnectionRequest", 0x02 to "ConnectionDeny", 0x03 to "QuickPage"),
        13 to mapOf(0x00 to "ConnectionClose"),
        14 to mapOf(
            0x00 to "RouteUpdate", 0x01 to "TrafficChannelAssignment", 0x02 to "TrafficChannelComplete", 0x03 to "ResetReport",
            0x04 to "NeighborList", 0x05 to "AttributeOverride", 0x06 to "AttributeOverrideResponse", 0x07 to "RouteUpdateRequest",
        ),
        15 to mapOf(0x00 to "QuickConfig", 0x01 to "SectorParameters", 0x02 to "HRPDSilenceParameters", 0x03 to "OtherRATNeighborList"),
        16 to mapOf(0x01 to "SessionClose", 0x02 to "KeepAliveRequest", 0x03 to "KeepAliveResponse"),
        17 to mapOf(0x00 to "UATIRequest", 0x01 to "UATIAssignment", 0x02 to "UATIComplete", 0x03 to "HardwareIDRequest", 0x04 to "HardwareIDResponse"),
        18 to mapOf(
            0x00 to "ConfigurationComplete", 0x01 to "ConfigurationStart", 0x02 to "SoftConfigurationComplete", 0x03 to "LockConfiguration",
            0x04 to "LockConfigurationAck", 0x05 to "UnLockConfiguration", 0x06 to "UnLockConfigurationAck", 0x07 to "DeletePersonality",
            0x08 to "DeletePersonalityAck",
        ),
        20 to mapOf(0x00 to "Reset", 0x01 to "ResetAck"),
        21 to mapOf(
            0x00 to "Reset", 0x01 to "ResetAck", 0x02 to "RLPNak", 0x03 to "LocationRequest", 0x04 to "LocationNotification",
            0x05 to "LocationAssignment", 0x06 to "LocationComplete", 0x07 to "XonRequest", 0x08 to "XonResponse", 0x09 to "XoffRequest",
            0x0A to "XoffResponse", 0x0B to "DataReady", 0x0C to "DataReadyAck",
        ),
    )
    private val EVDO_CONFIGURATION = mapOf(
        0x50 to "ConfigurationRequest", 0x51 to "ConfigurationResponse", 0x52 to "AttributeUpdateRequest", 0x53 to "AttributeUpdateAccept",
        0x54 to "AttributeUpdateReject",
    )

    /**
     * A 1xEV-DO layer 3 item (0x31) as a message: the header above, then the whole C.S0024 message, MessageID first. The
     * overhead protocol's QuickConfig (type 15, MessageID 0) gives the sector's color code.
     */
    fun evdoMessage(raw: QcLogRaw, state: SdmState): ModemLog? {
        val p = raw.payload
        if (p.size < EVDO_HEAD + 1) return null
        val b = SdmDecode.Bytes(p)
        val way = b.u8(0)
        if (way > 1) return null
        val length = b.u16(6)
        if (length == 0 || EVDO_HEAD + length > p.size) return null
        val protocol = b.u8(1)
        val subtype = b.u16(2)
        val pdu = p.copyOfRange(EVDO_HEAD, EVDO_HEAD + length)
        val id = pdu[0].toInt() and 0xFF
        if (protocol == 15 && subtype == 0 && id == 0 && pdu.size >= 2) synchronized(state) {
            state.cdmaHeard.getOrPut(raw.sim) { SdmState.CdmaHeard() }.color = pdu[1].toInt() and 0xFF
        }
        val name = when {
            protocol == 11 -> "Sync"
            protocol == 4 && subtype == 3 && id in 2..3 -> if (id == 2) "Request" else "Grant"
            else -> EVDO_NAMES[protocol]?.get(id) ?: EVDO_CONFIGURATION[id] ?: "1xEV Message %d/0x%02X".format(protocol, id)
        }
        return L3Message(raw.number, raw.at, raw.sim, L3Layer.EVDO, way == 1, if (way == 1) "1xEV-REV" else "1xEV-FWD", name, null, null, null, pdu)
    }
}
