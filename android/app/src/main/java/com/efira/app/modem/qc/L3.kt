package com.efira.app.modem.qc

import com.efira.app.modem.asn1.AsnNode
import com.efira.app.modem.asn1.Nas

/** The protocol a signalling message belongs to; [label] is its short tag. */
enum class L3Layer(val label: String) {
    LTE_RRC("LTE"), LTE_EMM("EMM"), LTE_ESM("ESM"), NR_RRC("NR"), NR_MM("MM5G"), NR_SM("SM5G"), SIP("SIP"),
    /** GSM radio resources (with cell broadcast) and GPRS RLC/MAC control, both in [L3Group.GERAN]. */
    GSM_RR("RR"), GSM_RMAC("RMAC"),
    /** 2G/3G NAS: GPRS mobility and sessions, CS mobility and call control, short messages, supplementary services. */
    GMM("GMM"), GSM_SM("SM"), GSM_MM("MM"), GSM_CC("CC"), SMS("SMS"), SS("SS"),
    /** 3G radio resources ([L3Group.UMTS]). */
    UMTS_RRC("UMTS"),
    /** CDMA2000 1x and 1xEV-DO air interface signalling (3GPP2 C.S0005 / C.S0024). */
    CDMA_1X("CDMA"), EVDO("1xEV"),
    /** Positioning (LPP TS 37.355, OMA ULP/SUPL) and PC5/V2X sidelink RRC (TS 36.331 / 38.331). */
    LPP("LPP"), ULP("ULP"), PC5_RRC("PC5"),
}

/**
 * One layer-3 message the modem logged over the air (root, Qualcomm DIAG): time, direction, channel, name and bytes.
 * Held in memory while the page is open; nothing is written to disk.
 */
class L3Message(
    override val number: Long,
    override val at: Long,
    override val sim: Int,
    val layer: L3Layer,
    /** True from the phone, false to it; null if the log doesn't say. */
    val uplink: Boolean?,
    /** "DL-DCCH", "PCCH"…; null for NAS. */
    val channel: String?,
    val name: String,
    /** An extra word where the first bits reveal it (a release's "other" cause). */
    val detail: String?,
    /** The cell the RRC message was on, where the log names it. */
    val pci: Int?,
    val arfcn: Int?,
    /** The message itself (RRC PDU or NAS message), without the log header. */
    val pdu: ByteArray,
    /** ASN.1 type of the bytes ("DL-DCCH-Message", "RadioBearerConfig"); null for NAS and where the log doesn't say. */
    val asnType: String? = null,
    /**
     * What the message carries, written after "//": a NAS message in an RRC one, the NR configuration LTE hands over,
     * a session message in a mobility one ("Protected EPS NAS msg;Radio Bearer Config (PDU)"). Derived from the
     * decoded contents (MessageSummary).
     */
    val inside: String? = null,
    /** The contents' meaning in plain terms rather than fields: "5G icon", "Handover → B7 · PCI 245" (MessageFacts). */
    val facts: List<com.efira.app.modem.asn1.MessageFact> = emptyList(),
    /** The log code it came under (QcLogRaw.code); 0 where not kept. */
    val log: Int = 0,
    /** The log's own bytes before the message, i.e. its header ([MessageHeaders] decodes it); null where not kept. */
    val head: ByteArray? = null,
    /** The system information this piece completed, with the earlier pieces (BroadcastJoiner). */
    val joined: List<com.efira.app.modem.asn1.JoinedBlock> = emptyList(),
    /** The modem's own timestamp where the log gives it ([QcLogRaw.tick]); null elsewhere. */
    val tick: Long? = null,
    /**
     * The NAS security header (MAC and sequence number included) the modem logged the message under, when it wrote the
     * message readable after it: Qualcomm's protected NAS logs, Shannon's NAS items. [pdu] is the message inside.
     */
    val security: ByteArray? = null,
) : ModemLog {
    /** The name with its additions: "Name//Inside : detail". */
    val line: String get() = name + (inside?.let { "//$it" } ?: "") + (detail?.let { " : $it" } ?: "")

    /** A copy with what the contents add to its line; its own detail stays where the contents give none. */
    fun with(
        inside: String?, detail: String?, facts: List<com.efira.app.modem.asn1.MessageFact> = this.facts,
        joined: List<com.efira.app.modem.asn1.JoinedBlock> = this.joined,
    ): L3Message = L3Message(number, at, sim, layer, uplink, channel, name, detail ?: this.detail, pci, arfcn, pdu, asnType, inside ?: this.inside, facts, log, head, joined, tick, security)

    /** A copy with the log code, that log's header and the modem's timestamp. */
    fun from(log: Int, head: ByteArray, tick: Long? = this.tick): L3Message =
        L3Message(number, at, sim, layer, uplink, channel, name, detail, pci, arfcn, pdu, asnType, inside, facts, log, head, joined, tick, security)
}

/**
 * Names the raw over-the-air logs the diagnostics helper passes on (modemd/efira-diagd.c, `l3`): the log header gives
 * channel and cell, the message's first bits its type. Full ASN.1 decoding of the contents is not done here.
 *
 * LTE and NR RRC headers and channel numbers are read per version; LTE version 27 and NR version 12 were checked on a
 * Snapdragon 750G (X52).
 */
object L3 {
    const val LTE_RRC = 0xB0C0
    /** LTE RRC MIB Message: the MIB fields RRC took, as fields ([lteMibLog]). */
    const val LTE_MIB_LOG = 0xB0C1
    /** [L3Message.asnType] of a MIB from 0xB0C1: not ASN.1 but the log's own fields, laid out by [mibLogFields]. */
    const val MIB_LOG_TYPE = "LTE MIB Message"
    const val LTE_ESM_PROT_IN = 0xB0E0
    const val LTE_ESM_PROT_OUT = 0xB0E1
    const val LTE_ESM_IN = 0xB0E2
    const val LTE_ESM_OUT = 0xB0E3
    const val LTE_EMM_PROT_IN = 0xB0EA
    const val LTE_EMM_PROT_OUT = 0xB0EB
    const val LTE_EMM_IN = 0xB0EC
    const val LTE_EMM_OUT = 0xB0ED
    const val NR_RRC = 0xB821
    const val NR_SM_IN = 0xB800
    const val NR_SM_OUT = 0xB801
    const val NR_MM_PROT_IN = 0xB808
    const val NR_MM_PROT_OUT = 0xB809
    const val NR_MM_IN = 0xB80A
    const val NR_MM_OUT = 0xB80B
    /** IMS SIP Message (VoLTE, VoNR): IMS SIP as text. */
    const val IMS_SIP = 0x156E
    /** GSM RR Signaling Message, GPRS MAC Signaling Message, GPRS SM/GMM OTA, UMTS NAS OTA (MM, CC, GMM, SM). */
    const val GSM_RR_LOG = 0x512F
    const val GPRS_MAC_LOG = 0x5226
    const val GPRS_NAS_LOG = 0x5230
    const val UMTS_NAS_LOG = 0x713A
    /** WCDMA RRC Signaling Messages: 3G RRC, including cell broadcast. */
    const val WCDMA_RRC_LOG = 0x412F
    /** CDMA2000 1xRTT air interface signalling (Access, Reverse TC, Sync, Paging, Forward TC). */
    const val CDMA_1X_ACCESS = 0x1004
    const val CDMA_1X_REV_TC = 0x1005
    const val CDMA_1X_SYNC = 0x1006
    const val CDMA_1X_PAGING = 0x1007
    const val CDMA_1X_FWD_TC = 0x1008
    /** 1xEV-DO (HDR) air interface signalling logs. */
    const val EVDO_SIG_FWD = 0x1076
    const val EVDO_SIG_REV = 0x1077
    const val EVDO_SIG_CTRL = 0x1078
    const val EVDO_SIG_ACCESS = 0x1079
    const val EVDO_SIG_TRAFFIC = 0x107C
    /** CGPS Report Server TX/RX (LPP and SUPL ULP positioning payloads). */
    const val CGPS_REP_SVR_TX = 0x1386
    const val CGPS_REP_SVR_RX = 0x1387

    /** RRC and NAS logs keep their header with the message: the header comes first and the message ends the log. */
    fun parse(number: Long, at: Long, sim: Int, code: Int, payload: ByteArray): L3Message? {
        val message = read(number, at, sim, code, payload) ?: return null
        val headed = code == LTE_RRC || code == NR_RRC || code in LTE_ESM_PROT_IN..LTE_ESM_OUT || code in LTE_EMM_PROT_IN..LTE_EMM_OUT ||
            code in NR_SM_IN..NR_SM_OUT || code in NR_MM_PROT_IN..NR_MM_OUT ||
            code == CGPS_REP_SVR_TX || code == CGPS_REP_SVR_RX ||
            code in setOf(EVDO_SIG_FWD, EVDO_SIG_REV, EVDO_SIG_CTRL, EVDO_SIG_ACCESS, EVDO_SIG_TRAFFIC)
        val length = payload.size - message.pdu.size
        return if (headed && length in 1..MAX_HEAD) message.from(code, payload.copyOfRange(0, length)) else message
    }

    private const val MAX_HEAD = 48

    private fun read(number: Long, at: Long, sim: Int, code: Int, payload: ByteArray): L3Message? = when (code) {
        LTE_RRC -> lteRrc(number, at, sim, payload)
        LTE_MIB_LOG -> lteMibLog(number, at, sim, payload)
        NR_RRC -> nrRrc(number, at, sim, payload)
        LTE_EMM_PROT_IN, LTE_EMM_PROT_OUT, LTE_EMM_IN, LTE_EMM_OUT,
        LTE_ESM_PROT_IN, LTE_ESM_PROT_OUT, LTE_ESM_IN, LTE_ESM_OUT -> lteNas(
            number, at, sim, payload,
            uplink = code == LTE_EMM_PROT_OUT || code == LTE_EMM_OUT || code == LTE_ESM_PROT_OUT || code == LTE_ESM_OUT,
            esm = code == LTE_ESM_PROT_IN || code == LTE_ESM_PROT_OUT || code == LTE_ESM_IN || code == LTE_ESM_OUT,
            protected = code == LTE_EMM_PROT_IN || code == LTE_EMM_PROT_OUT || code == LTE_ESM_PROT_IN || code == LTE_ESM_PROT_OUT,
        )
        NR_MM_PROT_IN, NR_MM_PROT_OUT, NR_MM_IN, NR_MM_OUT, NR_SM_IN, NR_SM_OUT -> nrNas(
            number, at, sim, payload,
            uplink = code == NR_MM_PROT_OUT || code == NR_MM_OUT || code == NR_SM_OUT,
            sm = code == NR_SM_IN || code == NR_SM_OUT,
            protected = code == NR_MM_PROT_IN || code == NR_MM_PROT_OUT,
        )
        IMS_SIP -> imsSip(number, at, sim, payload)
        GSM_RR_LOG -> gsmRr(number, at, sim, payload)
        GPRS_MAC_LOG -> gprsMac(number, at, sim, payload)
        GPRS_NAS_LOG -> gprsNas(number, at, sim, payload)
        UMTS_NAS_LOG -> umtsNas(number, at, sim, payload)
        WCDMA_RRC_LOG -> wcdmaRrc(number, at, sim, payload)
        CDMA_1X_ACCESS, CDMA_1X_REV_TC, CDMA_1X_SYNC, CDMA_1X_PAGING, CDMA_1X_FWD_TC -> cdma1x(number, at, sim, code, payload)
        EVDO_SIG_FWD, EVDO_SIG_REV, EVDO_SIG_CTRL, EVDO_SIG_ACCESS, EVDO_SIG_TRAFFIC -> evdoSig(number, at, sim, code, payload)
        CGPS_REP_SVR_TX, CGPS_REP_SVR_RX -> cgpsPositioning(number, at, sim, payload, uplink = code == CGPS_REP_SVR_TX)
        else -> null
    }

    // ── 2G/3G (0x512F, 0x5226, 0x5230, 0x713A, 0x412F) ────────────────────
    // Headers checked on a Snapdragon 750G (X52) on GSM/EDGE: directions matched the message types (RR paging and
    // immediate assignments, EGPRS acks and ack/nacks, attach, PDP context activation). The 3G logs (0x713A, 0x412F)
    // were never seen on a phone.

    /** Channels in 0x512F's first byte (top bit: downlink). */
    /** Access requests on the RACH: 8 bits (one octet), or EGPRS's 11 (two octets, high first). */
    const val CHANNEL_REQUEST = "Channel Request"
    const val PACKET_CHANNEL_REQUEST = "EGPRS Packet Channel Request"
    const val PACKET_ACK = "Packet Control Acknowledgement"

    private val GSM_CHANNELS = listOf("DCCH", "BCCH", "RACH", "CCCH", "SACCH", "SDCCH", "FACCH")

    /** RR message types (TS 44.018 §10.4) and their names. */
    val GSM_RR = mapOf(
        0x00 to "System Information Type 13", 0x02 to "System Information Type 2bis", 0x03 to "System Information Type 2ter",
        0x04 to "System Information Type 9", 0x05 to "System Information Type 5bis", 0x06 to "System Information Type 5ter",
        0x07 to "System Information Type 2quater", 0x08 to "RR-Cell Change Order", 0x0A to "Partial Release",
        0x0C to "Uplink Free", 0x0D to "Channel Release", 0x0F to "Partial Release Complete", 0x10 to "Channel Mode Modify",
        0x12 to "RR Status", 0x13 to "Classmark Enquiry", 0x14 to "Frequency Redefination", 0x15 to "Measurement Report",
        0x16 to "Classmark Change", 0x17 to "Channel Mode Modify Acknowledge", 0x18 to "System Information Type 8",
        0x19 to "System Information Type 1", 0x1A to "System Information Type 2", 0x1B to "System Information Type 3",
        0x1C to "System Information Type 4", 0x1D to "System Information Type 5", 0x1E to "System Information Type 6",
        0x1F to "System Information Type 7", 0x20 to "Notification/Nch", 0x21 to "Paging Request Type 1",
        0x22 to "Paging Request Type 2", 0x23 to "PDCH Assignment Command", 0x24 to "Paging Request Type 3",
        0x25 to "Notification/FACCH", 0x26 to "Notification Response", 0x27 to "Paging Response", 0x28 to "Handover Failure",
        0x29 to "Assignment Complete", 0x2B to "Handover Command", 0x2C to "Handover Complete", 0x2D to "Physical Information",
        0x2E to "Assignment Command", 0x2F to "Assignment Failure", 0x30 to "Configuration Change Command",
        0x31 to "Configuration Change Ack", 0x32 to "Ciphering Mode Complete", 0x33 to "Configuration Change Reject",
        0x34 to "GPRS Suspension Request", 0x35 to "Ciphering Mode Command", 0x38 to "Application Information",
        0x39 to "Immediate Assignment Extended", 0x3A to "Immediate Assignment Reject", 0x3B to "Additional Assignment",
        0x3C to "RR Initialisation Request", 0x3F to "Immediate Assignment", 0x48 to "DTM Assignment Failure",
        0x49 to "DTM Reject", 0x4A to "DTM Request", 0x4B to "Packet Assignment", 0x4C to "DTM Assignment Command",
        0x4D to "DTM Information", 0x4E to "Packet Notification", 0x60 to "UTRAN Classmark Change",
        0x62 to "Cdma2000 Classmark Change", 0x63 to "Inter System To Utran Handover Command",
        0x64 to "Inter System To Cdma2000 Handover Command",
    )

    /** GPRS RLC/MAC control messages (TS 44.060 §11.2.0.1), downlink and uplink. */
    val GPRS_DL = mapOf(
        0x01 to "Packet Cell Change Order", 0x02 to "Packet Downlink Assignment", 0x03 to "Packet Measurement Order",
        0x04 to "Packet Polling Request", 0x05 to "Packet Power Control/Timing Advance", 0x06 to "Packet Queueing Notification",
        0x07 to "Packet Timeslot Reconfigure", 0x08 to "Packet TBF Release", 0x09 to "Packet Uplink Ack/Nack",
        0x0A to "Packet Uplink Assignment", 0x0B to "Packet Cell Change Continue", 0x0C to "Packet Neighbour Cell Data",
        0x0D to "Packet Serving Cell Data", 0x15 to "PS Handover Command", 0x16 to "Packet Physical Information",
        0x21 to "Packet Access Reject", 0x22 to "Packet Paging Request", 0x23 to "Packet PDCH Release",
        0x24 to "Packet PRACH Parameters", 0x25 to "Packet Downlink Dummy Control Block", 0x30 to "PSI6", 0x31 to "PSI1",
        0x32 to "PSI2", 0x33 to "PSI3", 0x34 to "PSI3 bis", 0x36 to "PSI5", 0x37 to "PSI13", 0x38 to "PSI7", 0x39 to "PSI8",
        0x3A to "PSI14", 0x3C to "PSI3 ter", 0x3D to "PSI3 quater", 0x3E to "PSI15",
    )
    val GPRS_UL = mapOf(
        0x00 to "Packet Cell Change Failure", 0x01 to "Packet Control Acknowledgement", 0x02 to "Packet Downlink Ack/Nack",
        0x03 to "Packet Uplink Dummy Control Block", 0x04 to "Packet Measurement Report", 0x05 to "Packet Resource Request",
        0x06 to "Packet Mobile TBF Status", 0x07 to "Packet PSI Status", 0x08 to "EGPRS Packet Downlink Ack/Nack",
        0x09 to "Packet Pause", 0x0A to "Packet Enhanced Measurement Report", 0x0B to "Additional MS Radio Access Capabilities",
        0x0C to "Packet Cell Change Notification", 0x0D to "Packet SI Status",
    )

    /** TS 24.008 NAS by protocol discriminator: GPRS mobility (8), sessions (10), CS mobility (5), call control (3). */
    val GMM = mapOf(
        0x01 to "Attach Request", 0x02 to "Attach Accept", 0x03 to "Attach Complete", 0x04 to "Attach Reject", 0x05 to "Detach Request",
        0x06 to "Detach Accept", 0x08 to "Routing Area Update Request", 0x09 to "Routing Area Update Accept",
        0x0A to "Routing Area Update Complete", 0x0B to "Routing Area Update Reject", 0x0C to "Service Request", 0x0D to "Service Accept",
        0x0E to "Service Reject", 0x10 to "P-TMSI Reallocation Command", 0x11 to "P-TMSI Reallocation Complete",
        0x12 to "Authentication and Ciphering Request", 0x13 to "Authentication and Ciphering Response",
        0x14 to "Authentication and Ciphering Reject", 0x1C to "Authentication and Ciphering Failure", 0x15 to "Identity Request",
        0x16 to "Identity Response", 0x20 to "GMM Status", 0x21 to "GMM Information",
    )
    val GSM_SM_TYPES = mapOf(
        0x41 to "Activate PDP Context Request", 0x42 to "Activate PDP Context Accept", 0x43 to "Activate PDP Context Reject",
        0x44 to "Request PDP Context Activation", 0x45 to "Request PDP Context Activation Reject", 0x46 to "Deactivate PDP Context Request",
        0x47 to "Deactivate PDP Context Accept", 0x48 to "Modify PDP Context Request", 0x49 to "Modify PDP Context Accept",
        0x4A to "Modify PDP Context Request", 0x4B to "Modify PDP Context Accept", 0x4C to "Modify PDP Context Reject",
        0x4D to "Activate Secondary PDP Context Request", 0x4E to "Activate Secondary PDP Context Accept",
        0x4F to "Activate Secondary PDP Context Reject", 0x5B to "Request Secondary PDP Context Activation",
        0x5C to "Request Secondary PDP Context Activation Reject", 0x55 to "SM Status",
    )
    val GSM_MM_TYPES = mapOf(
        0x01 to "IMSI Detach Indication", 0x02 to "Location Updating Accept", 0x04 to "Location Updating Reject",
        0x08 to "Location Updating Request", 0x11 to "Authentication Reject", 0x12 to "Authentication Request",
        0x14 to "Authentication Response", 0x1C to "Authentication Failure", 0x18 to "Identity Request", 0x19 to "Identity Response",
        0x1A to "TMSI Reallocation Command", 0x1B to "TMSI Reallocation Complete", 0x21 to "CM Service Accept",
        0x22 to "CM Service Reject", 0x23 to "CM Service Abort", 0x24 to "CM Service Request", 0x25 to "CM Service Prompt",
        0x28 to "CM Re-Establishment Request", 0x29 to "Abort", 0x30 to "MM Null", 0x31 to "MM Status", 0x32 to "MM Information",
    )
    val GSM_CC_TYPES = mapOf(
        0x01 to "Alerting", 0x02 to "Call Proceeding", 0x03 to "Progress", 0x04 to "CC-Establishment", 0x05 to "Setup",
        0x06 to "Cc-Establishment Confirmed", 0x07 to "Connect", 0x08 to "Call Confirmed", 0x09 to "Start CC", 0x0B to "Recall",
        0x0E to "Emergency Setup", 0x0F to "Connect Acknowledge", 0x10 to "User Information", 0x13 to "Modify Reject",
        0x17 to "Modify", 0x18 to "Hold", 0x19 to "Hold Acknowledge", 0x1A to "Hold Reject", 0x1C to "Retrieve",
        0x1D to "Retrieve Acknowledge", 0x1E to "Retrieve Reject", 0x1F to "Modify Complete", 0x25 to "Disconnect",
        0x2A to "Release Complete", 0x2D to "Release", 0x31 to "Stop DTMF", 0x32 to "Stop DTMF Acknowledge",
        0x34 to "Status Enquiry", 0x35 to "Start DTMF", 0x36 to "Start DTMF Acknowledge", 0x37 to "Start DTMF Reject",
        0x39 to "Congestion Control", 0x3A to "Facility", 0x3D to "Status", 0x3E to "Notify",
    )

    /**
     * 0x512F: channel and direction (top bit: downlink), RR message type, length, then the message: after the L2
     * pseudo length on BCCH and CCCH, from the protocol discriminator on the others.
     */
    private fun gsmRr(number: Long, at: Long, sim: Int, p: ByteArray): L3Message? {
        if (p.size < 3) return null
        val head = p[0].toInt() and 0xFF
        val channel = GSM_CHANNELS.getOrNull(head and 0x7F)
        val type = p[1].toInt() and 0xFF
        val length = minOf(p[2].toInt() and 0xFF, p.size - 3)
        val body = p.copyOfRange(3, 3 + length)
        val name = if (channel == "RACH") CHANNEL_REQUEST else GSM_RR[type] ?: "RR message 0x%02X".format(type)
        return L3Message(number, at, sim, L3Layer.GSM_RR, head and 0x80 == 0, channel, name, null, null, null, body)
    }

    /** 0x5226: channel and direction as in 0x512F, RLC/MAC message type (per direction's list), length. */
    private fun gprsMac(number: Long, at: Long, sim: Int, p: ByteArray): L3Message? {
        if (p.size < 3) return null
        val down = p[0].toInt() and 0x80 != 0
        val type = p[1].toInt() and 0xFF
        val length = minOf(p[2].toInt() and 0xFF, p.size - 3)
        val name = (if (down) GPRS_DL else GPRS_UL)[type] ?: (if (down) "Unknown DL RLC/MAC Message" else "Unknown UL RLC/MAC Message")
        return L3Message(number, at, sim, L3Layer.GSM_RMAC, !down, null, name, null, null, null, p.copyOfRange(3, 3 + length))
    }

    /** 0x5230: direction (1 downlink), message type, length (16 bits), then the GMM or SM message. */
    private fun gprsNas(number: Long, at: Long, sim: Int, p: ByteArray): L3Message? {
        if (p.size < 5) return null
        val length = minOf((p[2].toInt() and 0xFF) or ((p[3].toInt() and 0xFF) shl 8), p.size - 4)
        return csNasMessage(number, at, sim, p.copyOfRange(4, 4 + length), uplink = p[0].toInt() == 0)
    }

    /**
     * The GMM or SM message of a 2G/3G NAS log (0x5230, 0x713A); null for other logs or protocols. On 2G both logs
     * carry the packet-side messages ([L3Stream] keeps one).
     */
    internal fun packetNas(code: Int, p: ByteArray): ByteArray? {
        val body = when (code) {
            GPRS_NAS_LOG -> if (p.size < 5) return null else p.copyOfRange(4, 4 + minOf(u16(p, 2), p.size - 4))
            UMTS_NAS_LOG -> if (p.size < 7) return null else u32(p, 1).let { if (it <= 0 || 5 + it > p.size) return null else p.copyOfRange(5, 5 + it) }
            else -> return null
        }
        return body.takeIf { it.isNotEmpty() && (it[0].toInt() and 0x0F).let { pd -> pd == 8 || pd == 10 } }
    }

    /** 0x713A: direction (0 downlink, 1 uplink), length (32 bits), then the NAS message. */
    private fun umtsNas(number: Long, at: Long, sim: Int, p: ByteArray): L3Message? {
        if (p.size < 7) return null
        val length = u32(p, 1)
        if (length <= 0 || 5 + length > p.size) return null
        return csNasMessage(number, at, sim, p.copyOfRange(5, 5 + length), uplink = p[0].toInt() == 1)
    }

    /**
     * A 2G/3G NAS message by protocol discriminator (TS 24.007): packet-side mobility and sessions, circuit-side
     * mobility and calls, SMS (TS 24.011), supplementary services (TS 24.080). All but GMM and SM carry a sequence
     * number in the type's top bits.
     */
    fun csNasMessage(number: Long, at: Long, sim: Int, body: ByteArray, uplink: Boolean?): L3Message? {
        if (body.size < 2) return null
        val pd = body[0].toInt() and 0x0F
        val type = body[1].toInt() and 0xFF
        val (layer, name) = when (pd) {
            8 -> L3Layer.GMM to (GMM[type] ?: "GMM message")
            10 -> L3Layer.GSM_SM to (GSM_SM_TYPES[type] ?: "SM message")
            5 -> L3Layer.GSM_MM to (GSM_MM_TYPES[type and 0x3F] ?: "MM message")
            3 -> L3Layer.GSM_CC to (GSM_CC_TYPES[type and 0x3F] ?: "CC message")
            9 -> L3Layer.SMS to (SMS_TYPES[type] ?: "SMS message")
            11 -> L3Layer.SS to (SS_TYPES[type and 0x3F] ?: "SS message")
            else -> return null
        }
        return L3Message(number, at, sim, layer, uplink, null, name, null, null, null, body)
    }

    val SMS_TYPES = mapOf(0x01 to "CP-Data", 0x04 to "CP-Ack", 0x10 to "CP-Error")
    val SS_TYPES = mapOf(0x2A to "SS Release Complete", 0x3A to "SS Facility", 0x3B to "SS Register")

    // ── 3G RRC (0x412F) ───────────────────────────────────────────────────

    /** Channels in 0x412F's first byte without its top bit (which says the cell follows the length). */
    private val UMTS_CHANNELS = listOf("UL-CCCH", "UL-DCCH", "DL-CCCH", "DL-DCCH", "BCCH-BCH", "BCCH-FACH", "PCCH", "MCCH", "MSCH")

    /** System information blocks the modem passes on one by one, by the number before each. */
    private val UMTS_SIBS = listOf(
        "MIB", "SysInfoType 1", "SysInfoType 2", "SysInfoType 3", "SysInfoType 4", "SysInfoType 5", "SysInfoType 6", "SysInfoType 7",
        "SysInfoType 8", "SysInfoType 9", "SysInfoType 10", "SysInfoType 11", "SysInfoType 12", "SysInfoType 13", "SysInfoType 13-1",
        "SysInfoType 13-2", "SysInfoType 13-3", "SysInfoType 13-4", "SysInfoType 14", "SysInfoType 15", "SysInfoType 15-1",
        "SysInfoType 15-2", "SysInfoType 15-3", "SysInfoType 16", "SysInfoType 17", "SysInfoType 15-4", "SysInfoType 18", "SysInfoType SB1",
        "SysInfoType SB2", "SysInfoType 15-5", "SysInfoType 5bis",
    )

    /**
     * 0x412F: channel, bearer, message length; in the newer channel form (top bit set, and 0xF0) also the UARFCN and
     * scrambling code; then the message. A system information block the modem assembled itself (types 9, 0xFE, 0xFF;
     * 0x89, 0xF0) is preceded by its block number, counted in the length.
     */
    private fun wcdmaRrc(number: Long, at: Long, sim: Int, p: ByteArray): L3Message? {
        if (p.size < 5) return null
        val type = p[0].toInt() and 0xFF
        val length = u16(p, 2)
        val newer = type in 0x80..0x8A || type == 0xF0
        var start = 4
        var uarfcn: Int? = null
        var psc: Int? = null
        if (newer) {
            if (p.size < 9) return null
            uarfcn = u16(p, 4)
            psc = u16(p, 6)
            start = 8
        }
        val end = start + length
        val block = type == 9 || type == 0x89 || type >= 0xF0
        if (length < (if (block) 2 else 1) || end > p.size) return null
        val sib = if (block) p[start++].toInt() and 0xFF else null
        val pdu = p.copyOfRange(start, end)
        if (sib != null) {
            // 31 is 25.331's extensionType: one of the extension blocks (11bis, 19 …), which the log does not name. An
            // SDX55 sent both an 11bis and a 19 under it; the decoder tells them apart by their contents. 66 and 67
            // name them.
            val name = UMTS_SIBS.getOrNull(sib) ?: when {
                sib == 31 -> UMTS_EXTENSION_SIB
                sib == 66 -> "SysInfoType 11bis"
                sib == 67 -> "SysInfoType 19"
                sib == 68 -> "System Information Container"
                else -> "SysInfoType ($sib)"
            }
            return L3Message(number, at, sim, L3Layer.UMTS_RRC, false, if (type == 0xFF) "BCCH-FACH" else "BCCH-BCH", name, null, psc, uarfcn, pdu)
        }
        val kind = type and 0x7F
        if (kind == 10) {
            // Qualcomm's channel 0x8A leads with block-type byte 68 (0x44), right after 66 (11bis) and 67 (19).
            val body = if (pdu.size >= 2 && (pdu[0].toInt() and 0xFF) == 68) pdu.copyOfRange(1, pdu.size) else pdu
            return L3Message(number, at, sim, L3Layer.UMTS_RRC, false, null, "System Information Container", null, psc, uarfcn, body)
        }
        return umtsRrcMessage(number, at, sim, UMTS_CHANNELS.getOrNull(kind) ?: return null, pdu, psc, uarfcn)
    }

    // ── CDMA2000 1xRTT (0x1004..0x1008) & 1xEV-DO (0x1076..0x1079, 0x107C) ─

    val CDMA_ACCESS_TYPES = mapOf(
        0x01 to "Registration", 0x02 to "Order", 0x03 to "Data Burst", 0x04 to "Origination",
        0x05 to "Page Response", 0x06 to "Authentication Challenge Response", 0x07 to "Status Response",
        0x09 to "SSD Update Confirmation", 0x0A to "Reconnect", 0x0C to "Device Info",
    )
    val CDMA_REV_TC_TYPES = mapOf(
        0x01 to "Order", 0x02 to "Authentication Challenge Response", 0x03 to "Flash With Information",
        0x04 to "Data Burst", 0x05 to "Pilot Strength Measurement", 0x06 to "Power Measurement Report",
        0x07 to "Send Burst DTMF", 0x08 to "Status", 0x09 to "Origination Continuation",
        0x0A to "Handoff Completion", 0x0B to "Parameters Response", 0x0D to "Mobile Station Registered",
        0x10 to "Extended Handoff Completion", 0x14 to "Power Control",
        0x19 to "Periodic Pilot Strength Measurement", 0x1C to "Extended Release",
    )
    val CDMA_PAGING_TYPES = mapOf(
        0x01 to "System Parameters", 0x02 to "Access Parameters", 0x03 to "Neighbor List",
        0x04 to "CDMA Channel List", 0x05 to "Slotted Page", 0x06 to "Page", 0x07 to "Order",
        0x08 to "Channel Assignment", 0x09 to "Data Burst", 0x0A to "Authentication Challenge",
        0x0B to "SSD Update", 0x0C to "Feature Notification", 0x0D to "Extended System Parameters",
        0x0E to "Extended Neighbor List", 0x0F to "Status Request", 0x10 to "Service Redirection",
        0x11 to "General Page", 0x12 to "Global Service Redirection", 0x13 to "TMSI Assignment",
        0x15 to "Extended Channel Assignment", 0x16 to "Extended Neighbor List Update",
        0x17 to "Universal Page",
    )
    val CDMA_FWD_TC_TYPES = mapOf(
        0x01 to "Order", 0x02 to "Authentication Challenge", 0x03 to "Alert With Information",
        0x04 to "Data Burst", 0x05 to "Handoff Direction", 0x06 to "Analog Handoff Direction",
        0x07 to "In-Traffic System Parameters", 0x08 to "Neighbor List Update", 0x09 to "Send Burst DTMF",
        0x0A to "Power Control Parameters", 0x0B to "Retrieve Parameters", 0x0C to "Set Parameters",
        0x0D to "SSD Update", 0x0E to "Flash With Information", 0x0F to "Mobile Station Registered",
        0x10 to "Status Request", 0x11 to "Extended Handoff Direction", 0x12 to "Service Request",
        0x13 to "Service Response", 0x14 to "Service Connect", 0x15 to "Service Option Control",
        0x17 to "General Handoff Direction", 0x1B to "Universal Handoff Direction", 0x22 to "Extended Release",
    )

    private fun cdma1x(number: Long, at: Long, sim: Int, code: Int, p: ByteArray): L3Message? {
        if (p.isEmpty()) return null
        val (uplink, channel) = when (code) {
            CDMA_1X_ACCESS -> true to "R-ACH"
            CDMA_1X_REV_TC -> true to "R-TC"
            CDMA_1X_SYNC -> false to "F-SYNC"
            CDMA_1X_PAGING -> false to "F-PCH"
            CDMA_1X_FWD_TC -> false to "F-TC"
            else -> return null
        }
        val offset = com.efira.app.modem.asn1.Cdma1xTree.messageStartOffset(p, channel)
        val msgId = p[offset].toInt() and 0xFF
        val name = com.efira.app.modem.asn1.Cdma1xTree.messageName(channel, msgId)
        return L3Message(number, at, sim, L3Layer.CDMA_1X, uplink, channel, name, null, null, null, p.copyOf())
    }

    private fun evdoSig(number: Long, at: Long, sim: Int, code: Int, p: ByteArray): L3Message? {
        if (p.isEmpty()) return null
        val (uplink, channel) = when (code) {
            EVDO_SIG_FWD -> true to "1xEV-AC"
            EVDO_SIG_REV -> true to "1xEV-RTC"
            EVDO_SIG_CTRL -> false to "1xEV-CC"
            EVDO_SIG_ACCESS -> false to "1xEV-FTC"
            EVDO_SIG_TRAFFIC -> false to "1xEV-CC-BC"
            else -> return null
        }
        val hasHead = com.efira.app.modem.asn1.EvdoTree.hasIcdHeader(p)
        val arfcn = if (hasHead) u16(p, 1) else null
        val pci = if (hasHead) u16(p, 3) else null
        val pdu = if (hasHead) p.copyOfRange(com.efira.app.modem.asn1.EvdoTree.ICD_HEADER_SIZE, p.size) else p.copyOf()
        val (name, proto) = com.efira.app.modem.asn1.EvdoTree.describe(pdu)
        return L3Message(number, at, sim, L3Layer.EVDO, uplink, channel, name, proto, pci, arfcn, pdu)
    }

    /**
     * A 3G RRC message on [channel], named from its first bits (TS 25.331 classes: on common and dedicated channels a
     * bit says whether a 36-bit integrity check comes first, then the message number).
     */
    fun umtsRrcMessage(number: Long, at: Long, sim: Int, channel: String, pdu: ByteArray, psc: Int?, uarfcn: Int?): L3Message {
        val bits = Bits(pdu)
        fun pastCheck() { if (bits.flag()) { bits.take(18); bits.take(18) } }
        var detail: String? = null
        val name = when (channel) {
            "DL-DCCH" -> { pastCheck(); UMTS_DL_DCCH.getOrNull(bits.take(5))?.also { if (it == "RRC Connection Release") detail = umtsReleaseCause(bits, common = false) } }
            "UL-DCCH" -> { pastCheck(); bits.take(5).let { if (it == 31) UMTS_UL_DCCH_LATER.takeIf { bits.take(4) == 0 } else UMTS_UL_DCCH.getOrNull(it) } }
            "DL-CCCH" -> { pastCheck(); UMTS_DL_CCCH.getOrNull(bits.take(3))?.also { if (it == "RRC Connection Release-CCCH") detail = umtsReleaseCause(bits, common = true) } }
            "UL-CCCH" -> { pastCheck(); bits.take(2).let { if (it == 3) UMTS_UL_CCCH_LATER.takeIf { bits.take(2) == 0 } else UMTS_UL_CCCH.getOrNull(it) } }
            "PCCH" -> if (bits.flag()) null else "Paging Type 1"
            "BCCH-BCH" -> "System Information-BCH"
            "BCCH-FACH" -> UMTS_BCCH_FACH.getOrNull(bits.take(2))
            "MCCH" -> UMTS_MCCH.getOrNull(bits.take(4))
            "MSCH" -> if (bits.take(2) == 0) "MBMS Scheduling Information" else null
            else -> null
        } ?: channel
        return L3Message(number, at, sim, L3Layer.UMTS_RRC, channel.startsWith("UL"), channel, name, detail, psc, uarfcn, pdu)
    }

    /**
     * The release cause of a 3G RRC Connection Release, after the message number (TS 25.331), in R99 or R4 form (on
     * the common channel the U-RNTI first, and from R5 a group release, which is skipped). R99 and R4 bodies differ
     * only in the transaction number, which R4 puts before its choice.
     */
    private fun umtsReleaseCause(bits: Bits, common: Boolean): String? {
        fun body(transaction: Boolean): String? {
            val n308 = bits.flag()
            bits.flag()
            if (transaction) bits.take(2)
            if (n308) bits.take(3)
            return UMTS_RELEASE_CAUSES.getOrNull(bits.take(3))
        }
        if (!bits.flag()) {
            // r3: later-extensions presence, U-RNTI (CCCH), then the R99 body.
            bits.flag()
            if (common) bits.take(32)
            return body(transaction = true)
        }
        if (common) bits.take(32)
        bits.take(2)
        if (!bits.flag()) {
            // r4: v4d0 extensions presence, then the body.
            bits.flag()
            return body(transaction = false)
        }
        if (!common) return null
        // CCCH R5: a group release (a list, skipped), then r5 with two extension presence bits.
        if (bits.flag()) return null
        if (bits.flag()) return null
        bits.take(2)
        return body(transaction = false)
    }

    /** TS 25.331 ReleaseCause values, with their ASN.1 names. */
    val UMTS_RELEASE_CAUSES = listOf(
        "normalEvent", "unspecified", "pre-emptiveRelease", "congestion", "re-establishmentReject",
        "directedsignallingconnectionre-establishment", "userInactivity", "spare",
    )

    val UMTS_DL_DCCH = listOf(
        "Active Set Update", "Assistance Data Delivery", "Cell Change Order From UTRAN", "Cell Update Confirm", "Counter Check",
        "Downlink Direct Transfer", "Handover From UTRAN Command-GSM", "Handover From UTRAN Command-CDMA2000", "Measurement Control",
        "Paging Type 2", "Physical Channel Reconfiguration", "Physical Shared Channel Allocation", "Radio Bearer Reconfiguration",
        "Radio Bearer Release", "Radio Bearer Setup", "RRC Connection Release", "Security Mode Command", "Signalling Connection Release",
        "Transport Channel Reconfiguration", "Transport Format Combination Control", "UE Capability Enquiry",
        "UE Capability Information Confirm", "Uplink Physical Channel Control", "URA Update Confirm", "UTRAN Mobility Information",
        "Handover From UTRAN Command-GERANIu", "MBMS Modified Services Information", "ETWS Primary Notification With Security",
        "Handover From UTRAN Command-EUTRA", "UE Information Request", "Logging Measurement Configuration",
    )
    val UMTS_UL_DCCH = listOf(
        "Active Set Update Complete", "Active Set Update Failure", "Cell Change Order From UTRAN Failure", "Counter Check Response",
        "Handover To UTRAN Complete", "Initial Direct Transfer", "Handover From UTRAN Failure", "Measurement Control Failure",
        "Measurement Report", "Physical Channel Reconfiguration Complete", "Physical Channel Reconfiguration Failure",
        "Radio Bearer Reconfiguration Complete", "Radio Bearer Reconfiguration Failure", "Radio Bearer Release Complete",
        "Radio Bearer Release Failure", "Radio Bearer Setup Complete", "Radio Bearer Setup Failure", "RRC Connection Release Complete",
        "RRC Connection Setup Complete", "RRC Status", "Security Mode Complete", "Security Mode Failure",
        "Signalling Connection Release Indication", "Transport Channel Reconfiguration Complete", "Transport Channel Reconfiguration Failure",
        "Transport Format Combination Control Failure", "UE Capability Information", "Uplink Direct Transfer",
        "UTRAN Mobility Information Confirm", "UTRAN Mobility Information Failure", "MBMS Modification Request",
    )
    const val UMTS_UL_DCCH_LATER = "UE Information Response"
    val UMTS_DL_CCCH = listOf(
        "Cell Update Confirm-CCCH", "RRC Connection Reject", "RRC Connection Release-CCCH", "RRC Connection Setup", "URA Update Confirm-CCCH",
        "ETWS Primary Notification With Security",
    )
    val UMTS_UL_CCCH = listOf("Cell Update", "RRC Connection Request", "URA Update")
    const val UMTS_UL_CCCH_LATER = "Cell Update FDD-r11"
    val UMTS_BCCH_FACH = listOf("System Information-FACH", "System Information Change Indication")
    val UMTS_MCCH = listOf(
        "MBMS Access Information", "MBMS Common PTMRB Information", "MBMS Current Cell PTMRB Information", "MBMS General Information",
        "MBMS Modified Services Information", "MBMS Neighbouring Cell PTMRB Information", "MBMS Unmodified Services Information",
    )
    /** Every name [UMTS_SIBS] and the extension blocks can get, for the filter list. */
    val UMTS_BROADCAST: List<String> get() = listOf("System Information-BCH") + UMTS_SIBS + listOf("SysInfoType 11bis", "SysInfoType 19", UMTS_EXTENSION_SIB)

    /** A 3G extension block the log does not name (block number 31); [com.efira.app.modem.asn1.MessageDecoder] reads it by its contents. */
    const val UMTS_EXTENSION_SIB = "SysInfoType extension"

    // ── IMS SIP (0x156E) ──────────────────────────────────────────────────

    /**
     * Version 1, as seen on a Snapdragon 750G (X52) registering with IMS: version, direction (0 downlink, 1 uplink), a
     * byte, Call-ID length (byte 3), two 16-bit message lengths (the second its own), message kind and status code (a
     * 200 OK has 200 at byte 10), then from byte 16 the Call-ID and the message text. From there it matches Shannon's
     * (common 0x03); only the text is read.
     */
    private fun imsSip(number: Long, at: Long, sim: Int, p: ByteArray): L3Message? {
        if (p.size < 16 || p[0].toInt() != 1) return null
        val callIdLength = p[3].toInt() and 0xFF
        val length = (p[6].toInt() and 0xFF) or ((p[7].toInt() and 0xFF) shl 8)
        val start = 16 + callIdLength
        if (start >= p.size) return null
        val bytes = com.efira.app.modem.SipText.exact(p.copyOfRange(start, start + minOf(length, p.size - start)))
        val text = String(bytes, Charsets.UTF_8)
        if (text.isBlank()) return null
        val sip = com.efira.app.modem.SipText(text)
        val detail = if (sip.method == null) sip.cseqMethod else null
        return L3Message(number, at, sim, L3Layer.SIP, p[1].toInt() == 1, null, sip.name, detail, null, null, bytes)
    }

    // ── LTE RRC (0xB0C0) and NR RRC (0xB821): the logs' headers ───────────

    /**
     * An RRC log header: log version, PDU number (the channel, or which configuration piece it is), the cell, and the
     * message position. [segmentAt] is the byte marking a message logged in pieces ([L3Segments]); −1 in versions
     * without one. [length] counts the message bytes in the log, fewer than the header says when the helper [cut] the
     * log ([HELPER_CUT]).
     */
    internal class RrcFrame(
        val version: Int, val pdu: Int, val pci: Int, val arfcn: Int,
        val lengthAt: Int, val longLength: Boolean, val segmentAt: Int, val messageAt: Int, val length: Int,
        val cut: Boolean = false,
    ) {
        /**
         * 0 for a message logged whole. Otherwise the message went over the air in RRC dedicated message segments (for
         * messages longer than PDCP carries: 9000 bytes on NR, 8188 on LTE) and this log holds one: bit 0 marks a
         * segment, bit 1 the last, the rest is its number from 0. An X85 logs its NR and LTE capabilities (11 792
         * bytes) as 1 and 7.
         */
        fun mark(p: ByteArray): Int = if (segmentAt < 0) 0 else p[segmentAt].toInt() and 0xFF

        /** A segment that is only part of the message: the first (1) or a later one. 3 (the only segment) is whole. */
        fun piece(p: ByteArray): Boolean = mark(p).let { it == 1 || it shr 2 != 0 }
    }

    /**
     * The DIAG helper up to efira-53 cut longer signalling logs to this size, losing the message's end. A log is at
     * most 64 KB (DIAG's 16-bit length), so a header claiming more is not an RRC log.
     */
    private const val HELPER_CUT = 8192
    private const val LOG_MOST = 0xFFFF

    /** Whether the helper cut a [size]-byte log whose header says [length] bytes at [messageAt]. */
    private fun cutByHelper(size: Int, messageAt: Int, length: Int) = size == HELPER_CUT && messageAt + length > size && length <= LOG_MOST

    /**
     * The 0xB0C0 header. After the version byte: release and bearer (3 bytes; 5 from version 25, with the NR release),
     * PCI, EARFCN (16 bits; 32 from version 8), frame, PDU number, SIB mask (from version 5), length (16 bits; 32 from
     * version 30, followed by the segment byte), the message. Versions newer than known (1–31) are read as the newest.
     * Null when the sizes don't add up.
     */
    internal fun lteFrame(p: ByteArray): RrcFrame? {
        if (p.size < 14) return null
        val version = p[0].toInt() and 0xFF
        val pciAt = if (version >= 25) 6 else 4
        val wide = version >= 8
        val pduAt = pciAt + (if (wide) 6 else 4) + 2
        val lengthAt = pduAt + if (version >= 5) 5 else 1
        val long = version >= 30
        val messageAt = lengthAt + if (long) 5 else 2
        if (p.size < messageAt) return null
        val length = if (long) u32(p, lengthAt) else u16(p, lengthAt)
        // The header length must match the packet (unless the helper cut it); otherwise the layout is unknown.
        val cut = cutByHelper(p.size, messageAt, length)
        if (length <= 0 || messageAt + length != p.size && !cut) return null
        val earfcn = if (wide) u32(p, pciAt + 2) else u16(p, pciAt + 2)
        return RrcFrame(
            version, p[pduAt].toInt() and 0xFF, u16(p, pciAt), earfcn, lengthAt, long, if (long) messageAt - 1 else -1, messageAt,
            if (cut) p.size - messageAt else length, cut,
        )
    }

    /**
     * The 0xB821 header. After the version (32 bits): release and bearer (3 bytes), PCI, cell global identity (8
     * bytes, from version 16), SSB NR-ARFCN, frame (2 bytes; 4 from version 3, 3 from 12), PDU number, SIB mask, length
     * (16 bits; 32 in versions 23, 24 and from 26), then nothing, a byte (from version 18) or, after a 32-bit length,
     * a byte and the segment byte (from version 30 one more byte before them), then the message. Versions newer than
     * known (1–31) are tried as the newest, with whatever number of bytes before the message makes the sizes add up.
     * Null if they don't.
     */
    internal fun nrFrame(p: ByteArray): RrcFrame? {
        if (p.size < 20) return null
        val version = u32(p, 0)
        if (version < 1) return null
        val arfcnAt = if (version >= 16) 17 else 9
        val pduAt = arfcnAt + 4 + when { version >= 12 -> 3; version >= 3 -> 4; else -> 2 }
        val lengthAt = pduAt + 5
        val long = version >= 23 && version != 25
        if (p.size < lengthAt + if (long) 4 else 2) return null
        val length = if (long) u32(p, lengthAt) else u16(p, lengthAt)
        if (length <= 0 || length > p.size && p.size != HELPER_CUT) return null
        val tail = when {
            version > NR_NEWEST -> p.size - length - lengthAt - 4
            long -> if (version >= 30) 3 else 2
            version >= 18 -> 1
            else -> 0
        }
        if (tail !in 0..8) return null
        val messageAt = lengthAt + (if (long) 4 else 2) + tail
        val cut = cutByHelper(p.size, messageAt, length)
        if (messageAt + length != p.size && !cut) return null
        return RrcFrame(
            version, p[pduAt].toInt() and 0xFF, u16(p, 7), u32(p, arfcnAt), lengthAt, long, if (long) messageAt - 1 else -1, messageAt,
            if (cut) p.size - messageAt else length, cut,
        )
    }

    /**
     * A minimal header for an RRC log ([LTE_RRC], [NR_RRC]) holding only what reading the message needs: version,
     * channel, PCI as [code] maps it, PDU number, length; null if not such a log. The message is the rest of the log.
     */
    internal fun bareHeader(log: Int, p: ByteArray, code: (Int) -> Int): ByteArray? {
        val lte = log == LTE_RRC
        val frame = (if (lte) lteFrame(p) else nrFrame(p))?.takeIf { !it.cut } ?: return null
        val out = ByteArray(frame.messageAt)
        fun keep(at: Int, count: Int) = p.copyInto(out, at, at, at + count)
        val pciAt = if (lte) (if (frame.version >= 25) 6 else 4) else 7
        if (lte) {
            keep(0, 1)
            keep(pciAt + 2, if (frame.version >= 8) 4 else 2)
            keep(frame.lengthAt - if (frame.version >= 5) 5 else 1, 1)
        } else {
            keep(0, 4)
            keep(if (frame.version >= 16) 17 else 9, 4)
            keep(frame.lengthAt - 5, 1)
        }
        keep(frame.lengthAt, if (frame.longLength) 4 else 2)
        val pci = if (frame.pci == 0xFFFF) 0xFFFF else code(frame.pci)
        out[pciAt] = pci.toByte()
        out[pciAt + 1] = (pci shr 8).toByte()
        return out
    }

    /** A MIB from 0xB0C1 as is, with its PCI as [code] maps it; null if the bytes are not one. */
    internal fun bareMib(p: ByteArray, code: (Int) -> Int): ByteArray? {
        val mib = mibLog(p) ?: return null
        val kept = when (mib.version) {
            1 -> 9
            2 -> 11
            3 -> if (mib.sib1Br != null) 12 else 11
            16 -> 17
            17 -> 18
            18 -> 22
            else -> return null
        }
        val out = p.copyOf(kept)
        val pci = code(mib.pci)
        out[1] = pci.toByte()
        out[2] = (pci shr 8).toByte()
        return out
    }

    /**
     * What 0xB0C0's PDU numbers mean per version: the letter at a number's position (from 1); a dot for anything else
     * (message pieces, positions, standalone capabilities), which is skipped. NB-IoT channels follow from
     * [LteNumbers.narrowAt] on.
     */
    private class LteNumbers(val channels: String, val narrowAt: Int = 0, val narrow: String = "")

    private val LTE_LETTERS = mapOf(
        'M' to "BCCH-BCH", 'B' to "BCCH-DL-SCH", 'b' to "BCCH-DL-SCH-BR", 'm' to "MCCH", 'P' to "PCCH", 'c' to "DL-CCCH", 'd' to "DL-DCCH",
        'C' to "UL-CCCH", 'D' to "UL-DCCH", 's' to "SC-MCCH",
        '1' to "BCCH-BCH-NB", '2' to "BCCH-DL-SCH-NB", '3' to "PCCH-NB", '4' to "DL-CCCH-NB", '5' to "DL-DCCH-NB", '6' to "UL-CCCH-NB",
        '7' to "UL-DCCH-NB", '8' to "SC-MCCH-NB",
    )

    private val LTE_NUMBERS: Map<Int, LteNumbers> = buildMap {
        fun put(numbers: LteNumbers, vararg versions: Int) = versions.forEach { put(it, numbers) }
        put(LteNumbers(".BPcdCD"), 1)
        put(LteNumbers("MBmPcdCD"), 2, 3, 4, 5, 6, 7, 8, 13, 17, 22)
        put(LteNumbers(".......MBmPcdCD"), 9, 10, 11, 12)
        put(LteNumbers("MBbmPcdCD"), 14)
        put(LteNumbers("MBbmPcdCDs", 40, "1234567"), 15, 16)
        put(LteNumbers("MBmP.c.d.C.D"), 18, 21)
        put(LteNumbers("M.Bb.mPcdCDs", 45, "12345687"), 19)
        put(LteNumbers("MBbmPcdCD", 54, "12345687"), 20)
        put(LteNumbers("MBbmPcdCD", 46, "12345687"), 23)
        put(LteNumbers("MBbmPcdCD", 47, "12345687"), 24)
        put(LteNumbers("MBbmPcdCD", 47, "1.2345687"), 25)
        put(LteNumbers("M.Bb.mPcdCDs", 44, "1.2345687"), 26)
        put(LteNumbers("M.Bb.mPcdCDs", 48, "1.2345687"), 27)
        put(LteNumbers("M.Bb.mPcdCDs", 43, "1.2345687"), 28)
        put(LteNumbers("M.Bb.mPcdCDs", 45, "1.2345687"), 29, 30)
        put(LteNumbers("M.Bb.mPcdCDs", 46, "1.2345687"), 31)
    }
    private const val LTE_NEWEST = 31

    /** The channel a 0xB0C0 PDU number names in log [version]; null for anything not a message on a channel. */
    internal fun lteChannel(version: Int, pdu: Int): String? {
        val numbers = LTE_NUMBERS[minOf(version, LTE_NEWEST)] ?: return null
        val letter = numbers.channels.getOrNull(pdu - 1) ?: numbers.narrow.getOrNull(pdu - numbers.narrowAt).takeIf { numbers.narrowAt > 0 }
        return LTE_LETTERS[letter]
    }

    private fun lteRrc(number: Long, at: Long, sim: Int, p: ByteArray): L3Message? {
        val frame = lteFrame(p) ?: return null
        if (frame.piece(p)) return null
        val channel = lteChannel(frame.version, frame.pdu) ?: return null
        return lteRrcMessage(number, at, sim, channel, p.copyOfRange(frame.messageAt, frame.messageAt + frame.length), frame.pci, frame.arfcn)
    }

    /** PRB counts of the LTE bandwidths (1.4 … 20 MHz). */
    private val LTE_BANDWIDTHS = listOf(6, 15, 25, 50, 75, 100)

    /**
     * 0xB0C1, LTE RRC MIB Message: the MIB fields RRC took when it acquired the cell (once, in the same millisecond as
     * its SIB1). Modems don't log the MIB itself in 0xB0C0 (neither a Snapdragon 750G nor an 8+ Gen 1 did). Versions
     * 1–3 carry regular LTE (PCI, EARFCN, frame, antenna ports, bandwidth in PRBs, and in version 3 SIB1-BR
     * scheduling). Versions 16–18 carry NB-IoT MIB (SFN MSB4, HSFN LSB2, SIB1 scheduling, value tag, access barring,
     * operation mode and mode-specific raster/CRS fields, plus TX antennas from v17 and Rel-15/16 flags in v18).
     */
    internal fun lteMibLog(number: Long, at: Long, sim: Int, p: ByteArray): L3Message? {
        val fields = mibLog(p) ?: return null
        val channel = if (fields.nbiot) "BCCH-BCH-NB" else "BCCH-BCH"
        val name = if (fields.nbiot) "Master Information Block-NB" else "Master Information Block"
        return L3Message(number, at, sim, L3Layer.LTE_RRC, false, channel, name, null, fields.pci, fields.earfcn, p, MIB_LOG_TYPE)
    }

    internal class MibLog(
        val version: Int, val pci: Int, val earfcn: Int, val sfn: Int,
        val antennas: Int?, val prbs: Int?, val sib1Br: Int?,
        val nbiot: Boolean = false,
        val sfnMsb4: Int? = null, val hsfnLsb2: Int? = null,
        val sib1SchedInfo: Int? = null, val sysInfoValueTag: Int? = null,
        val accessBarring: Boolean? = null, val opMode: Int? = null,
        val crsSeqInfo: Int? = null, val crsPorts: Int? = null, val rasterOffset: Int? = null,
        val addTxSib1: Boolean? = null, val ab5gc: Boolean? = null,
        val earfcnLsbInd: Boolean? = null, val earfcnLsb: Int? = null,
    )

    internal fun mibLog(p: ByteArray): MibLog? {
        if (p.isEmpty()) return null
        val version = p[0].toInt() and 0xFF
        if (version in 1..3) {
            if (p.size < if (version == 1) 9 else 11) return null
            val wide = version >= 2
            val at = if (wide) 7 else 5
            val prbs = p[at + 3].toInt() and 0xFF
            val pci = u16(p, 1)
            if (prbs !in LTE_BANDWIDTHS || pci > 503) return null
            return MibLog(
                version, pci, if (wide) u32(p, 3) else u16(p, 3), u16(p, at), p[at + 2].toInt() and 0xFF, prbs,
                if (version == 3 && p.size > 11) p[11].toInt() and 0xFF else null,
            )
        }
        val minLen = when (version) {
            16 -> 17
            17 -> 18
            18 -> 22
            else -> return null
        }
        if (p.size < minLen) return null
        val pci = u16(p, 1)
        if (pci > 503) return null
        val earfcn = u32(p, 3)
        val sfn = u16(p, 7) and 0x3FF
        val opMode = p[14].toInt() and 0xFF
        if (opMode > 3) return null
        val crsSeq = if (opMode == 0) p[15].toInt() and 0xFF else null
        val crsPorts = if (opMode == 1) p[15].toInt() and 0xFF else null
        val rasterOffset = when (opMode) {
            1 -> p[16].toInt() and 0xFF
            2 -> p[15].toInt() and 0xFF
            else -> null
        }
        val antennas = if (version >= 17) p[17].toInt() and 0xFF else null
        return MibLog(
            version = version, pci = pci, earfcn = earfcn, sfn = sfn,
            antennas = antennas, prbs = null, sib1Br = null, nbiot = true,
            sfnMsb4 = p[9].toInt() and 0xFF, hsfnLsb2 = p[10].toInt() and 0xFF,
            sib1SchedInfo = p[11].toInt() and 0xFF, sysInfoValueTag = p[12].toInt() and 0xFF,
            accessBarring = (p[13].toInt() and 0xFF) != 0, opMode = opMode,
            crsSeqInfo = crsSeq, crsPorts = crsPorts, rasterOffset = rasterOffset,
            addTxSib1 = if (version >= 18) (p[18].toInt() and 0xFF) != 0 else null,
            ab5gc = if (version >= 18) (p[19].toInt() and 0xFF) != 0 else null,
            earfcnLsbInd = if (version >= 18) (p[20].toInt() and 0xFF) != 0 else null,
            earfcnLsb = if (version >= 18) p[21].toInt() and 0xFF else null,
        )
    }

    private val NBIOT_OP_MODE_NAMES = listOf("In-Band Same-PCI", "In-Band Diff-PCI", "Guard-Band", "Standalone")
    private val NBIOT_RASTER_OFFSETS = listOf("-7.5 kHz", "-2.5 kHz", "+2.5 kHz", "+7.5 kHz")

    /** A MIB from 0xB0C1 as fields; null if the bytes are not one. */
    fun mibLogFields(p: ByteArray): AsnNode? {
        val mib = mibLog(p) ?: return null
        fun field(name: String, value: Any) = AsnNode(name, value.toString(), emptyList())
        if (mib.nbiot) {
            val opName = mib.opMode?.let { NBIOT_OP_MODE_NAMES.getOrNull(it) ?: it.toString() }
            val raster = mib.rasterOffset?.let { NBIOT_RASTER_OFFSETS.getOrNull(it) ?: it.toString() }
            val ports = mib.crsPorts?.let { if (it == 0) "Same as NRS" else if (it == 1) "4" else it.toString() }
            return AsnNode(MIB_LOG_TYPE, null, listOfNotNull(
                field("Version", mib.version), field("Physical Cell ID", mib.pci), field("E-ARFCN", mib.earfcn), field("SFN", mib.sfn),
                mib.sfnMsb4?.let { field("SFN MSB4", it) }, mib.hsfnLsb2?.let { field("HSFN LSB2", it) },
                mib.sib1SchedInfo?.let { field("SIB1 Scheduling Info", it) }, mib.sysInfoValueTag?.let { field("System Info Value Tag", it) },
                mib.accessBarring?.let { field("Access Barring Enabled", it) },
                opName?.let { field("Operation Mode", it) },
                mib.crsSeqInfo?.let { field("E-UTRA CRS Sequence Info", it) },
                ports?.let { field("CRS Ports", it) },
                raster?.let { field("Channel Raster Offset", it) },
                mib.antennas?.let { field("Num TX Antennas", it) },
                mib.addTxSib1?.let { field("Additional Transmission SIB1", it) },
                mib.ab5gc?.let { field("Access Barring 5GC", it) },
                mib.earfcnLsbInd?.let { field("EARFCN LSB Indicator", it) },
                mib.earfcnLsb?.let { field("EARFCN LSB", it) },
            ))
        }
        val prbs = mib.prbs ?: return null
        val mhz = when (prbs) {
            6 -> "1.4"
            15 -> "3"
            else -> (prbs / 5).toString()
        }
        return AsnNode(MIB_LOG_TYPE, null, listOfNotNull(
            field("Version", mib.version), field("Physical Cell ID", mib.pci), field("E-ARFCN", mib.earfcn), field("SFN", mib.sfn),
            mib.antennas?.let { field("Num TX Antennas", it) }, field("DL Bandwidth", "$mhz MHz"), mib.sib1Br?.let { field("Sib1 BR Sch Info", it) },
        ))
    }

    /** An LTE RRC message on [channel] as the log names it ("DL-DCCH"…; null if not), named from its first bits. */
    fun lteRrcMessage(number: Long, at: Long, sim: Int, channel: String?, pdu: ByteArray, pci: Int?, earfcn: Int?): L3Message {
        val bits = Bits(pdu)
        var detail: String? = null
        val name = when (channel) {
            "BCCH-BCH" -> "Master Information Block"
            "BCCH-DL-SCH" -> if (bits.flag()) null else if (bits.flag()) "System Information Block Type 1" else "System Information"
            "BCCH-DL-SCH-BR" -> if (bits.flag()) null else if (bits.flag()) "SIB1-BR" else "System Information-BR"
            "MCCH" -> if (!bits.flag()) "MBSFN Area Configuration" else if (!bits.flag()) "MBMS Counting Request" else null
            "PCCH" -> if (bits.flag()) null else "Paging"
            "DL-CCCH" -> if (bits.flag()) null else LTE_DL_CCCH.getOrNull(bits.take(2))
            "UL-CCCH" -> if (bits.flag()) {
                // Later requests: resume (c2's only one), then early data request.
                if (!bits.flag()) "RRC Connection Resume Request" else if (!bits.flag() && bits.take(2) == 0) "RRC Early Data Request" else null
            } else {
                LTE_UL_CCCH.getOrNull(bits.take(1))?.also { if (it == "RRC Connection Reestablishment Request") detail = lteReestablishmentCause(bits) }
            }
            "DL-DCCH" -> if (bits.flag()) null else LTE_DL_DCCH.getOrNull(bits.take(4))?.also { if (it == "RRC Connection Release") detail = lteReleaseCause(bits) }
            "UL-DCCH" -> if (bits.flag()) LTE_UL_DCCH_LATER.getOrNull(bits.also { it.flag() }.take(4)) else LTE_UL_DCCH.getOrNull(bits.take(4))
            // NB-IoT channels (TS 36.331 §6.7.2): each outer CHOICE selects c1 (0) or messageClassExtension (1).
            "BCCH-BCH-NB" -> "Master Information Block-NB"
            "BCCH-DL-SCH-NB" -> if (bits.flag()) null else if (bits.flag()) "System Information Block Type 1-NB" else "System Information-NB"
            "PCCH-NB" -> if (bits.flag()) null else "Paging-NB"
            "SC-MCCH-NB" -> if (bits.flag()) null else "SCPTM Configuration-NB"
            "DL-CCCH-NB" -> if (bits.flag()) null else LTE_NB_DL_CCCH.getOrNull(bits.take(3))
            "UL-CCCH-NB" -> if (bits.flag()) null else LTE_NB_UL_CCCH.getOrNull(bits.take(2))
            "DL-DCCH-NB" -> if (bits.flag()) null else LTE_NB_DL_DCCH.getOrNull(bits.take(3))
            "UL-DCCH-NB" -> if (bits.flag()) null else LTE_NB_UL_DCCH.getOrNull(bits.take(4))
            else -> null
        } ?: (channel ?: "RRC")
        val uplink = channel?.startsWith("UL")
        return L3Message(number, at, sim, L3Layer.LTE_RRC, uplink, channel, name, detail, pci, earfcn, pdu, channel?.let(::lteAsnType))
    }

    /**
     * The ASN.1 type of a channel's messages: "DL-DCCH-Message", "BCCH-DL-SCH-Message-BR", "PCCH-Message-NB". Interned:
     * an opened log keeps every message, and a string each took 5 MB of an 8-hour log's heap.
     */
    private fun lteAsnType(channel: String): String = when {
        channel == "SC-MCCH" -> "SC-MCCH-Message-r13"
        channel.endsWith("-BR") -> channel.removeSuffix("-BR") + "-Message-BR"
        channel.endsWith("-NB") -> channel.removeSuffix("-NB") + "-Message-NB"
        else -> "$channel-Message"
    }.intern()

    /** After the message number: transaction (2 bits), the two extension choices, three optional fields, the cause. */
    private fun lteReleaseCause(bits: Bits): String? {
        bits.take(2)
        if (bits.flag()) return null
        if (bits.take(2) != 0) return null
        bits.take(3)
        return listOf("load balancing TAU required", "other", "CS fallback high priority", "RRC suspend").getOrNull(bits.take(2))
    }

    /** After the message number: extension choice, identity (C-RNTI, PCI, short MAC-I), the cause. */
    private fun lteReestablishmentCause(bits: Bits): String? {
        if (bits.flag()) return null
        bits.take(16)
        bits.take(9)
        bits.take(16)
        return listOf("reconfiguration failure", "handover failure", "other failure").getOrNull(bits.take(2))
    }

    internal val LTE_DL_CCCH = listOf("RRC Connection Reestablishment", "RRC Connection Reestablishment Reject", "RRC Connection Reject", "RRC Connection Setup")
    internal val LTE_UL_CCCH = listOf("RRC Connection Reestablishment Request", "RRC Connection Request")
    internal val LTE_UL_CCCH_LATER = listOf("RRC Connection Resume Request", "RRC Early Data Request")
    internal val LTE_MCCH = listOf("MBSFN Area Configuration", "MBMS Counting Request")
    internal val LTE_BR = listOf("SIB1-BR", "System Information-BR")
    internal val LTE_DL_DCCH = listOf(
        "CSFB Parameters Response CDMA2000", "DL Information Transfer", "Handover From EUTRA Preparation Request", "Mobility From EUTRA Command",
        "RRC Connection Reconfiguration", "RRC Connection Release", "Security Mode Command", "UE Capability Enquiry", "Counter Check",
        "UE Information Request", "Logged Measurement Configuration", "RN Reconfiguration", "RRC Connection Resume", "DL Dedicated Message Segment",
    )
    internal val LTE_UL_DCCH = listOf(
        "CSFB Parameters Request CDMA2000", "Measurement Report", "RRC Connection Reconfiguration Complete", "RRC Connection Reestablishment Complete",
        "RRC Connection Setup Complete", "Security Mode Complete", "Security Mode Failure", "UE Capability Information", "UL Handover Preparation Transfer",
        "UL Information Transfer", "Counter Check Response", "UE Information Response", "Proximity Indication", "RN Reconfiguration Complete",
        "MBMS Counting Response", "Inter-frequency RSTD Measurement Indication",
    )
    internal val LTE_UL_DCCH_LATER = listOf(
        "UE Assistance Information", "In-device Coexistence Indication", "MBMS Interest Indication", "SCG Failure Information", "Sidelink UE Information",
        "WLAN Connection Status Report", "RRC Connection Resume Complete", "UL Information Transfer MRDC", "SCG Failure Information NR",
        "Measurement Report App Layer", "Failure Information", "UL Dedicated Message Segment", "PUR Configuration Request", "Failure Information (r16)",
        "MCG Failure Information", "UL Information Transfer IRAT",
    )
    internal val LTE_NB_DL_CCCH = listOf(
        "RRC Connection Reestablishment-NB", "RRC Connection Reestablishment Reject-NB", "RRC Connection Reject-NB",
        "RRC Connection Setup-NB", "RRC Early Data Complete-NB",
    )
    internal val LTE_NB_UL_CCCH = listOf(
        "RRC Connection Reestablishment Request-NB", "RRC Connection Request-NB",
        "RRC Connection Resume Request-NB", "RRC Early Data Request-NB",
    )
    internal val LTE_NB_DL_DCCH = listOf(
        "DL Information Transfer-NB", "RRC Connection Reconfiguration-NB", "RRC Connection Release-NB",
        "Security Mode Command-NB", "UE Capability Enquiry-NB", "RRC Connection Resume-NB", "UE Information Request-NB",
    )
    internal val LTE_NB_UL_DCCH = listOf(
        "RRC Connection Reconfiguration Complete-NB", "RRC Connection Reestablishment Complete-NB", "RRC Connection Setup Complete-NB",
        "Security Mode Complete-NB", "Security Mode Failure-NB", "UE Capability Information-NB", "UL Information Transfer-NB",
        "RRC Connection Resume Complete-NB", "UE Information Response-NB", "PUR Configuration Request-NB",
    )

    // ── NR RRC (0xB821) ───────────────────────────────────────────────────

    /**
     * What 0xB821's PDU numbers mean per version: the letter at a number's position (from 1). Channels: M BCCH-BCH,
     * B BCCH-DL-SCH, c DL-CCCH, d DL-DCCH, P PCCH, C UL-CCCH, Q UL-CCCH1, D UL-DCCH. Pieces the modem logs on their
     * own: R an RRCReconfiguration (the one LTE carried), K its Complete, F a MeasResultSCG-Failure, G a
     * RadioBearerConfig, 2–9 the SIBs of those numbers. A dot is anything else (SIB1 or capabilities again, MCCH, MAC-I
     * inputs), which is skipped.
     */
    private val NR_NUMBERS: Map<Int, String> = buildMap {
        fun put(numbers: String, vararg versions: Int) = versions.forEach { put(it, numbers) }
        put("McdCD", 1)
        put("MdDRK..FG", 2)
        put("MdDRK...F.G", 3)
        put("MBcdPCQD.RK....F.G", 4)
        put("MBcdPCQDRK..23456789..FG", 5, 6, 7)
        put("MBcdPCQDRK...23456789...FG", 8)
        put("MBcdPCQDRK...23456789..FG", 9, 10, 12)
        put("MBcdPCQDRK...23456789....FG", 11, 13, 15, 16)
        put("MBcdPCQDRK....23456789....FG", 14)
        put("MBcdPCQDRK....23456789.....FG", 17, 19, 25)
        put("MBcd.PCQD...........RK.........23456789.......FG", 18)
        put("MBcd.PCQD.RK......23456789.......FG", 20, 24)
        put("MBcd.PCQD.RK......23456789........FG", 21, 22, 23, 26)
        put("MBcd..PCQD..RK......23456789..........FG", 27)
        put("MBcd..PCQD..RK.......23456789...........FG", 28)
        put("MBcd..PCQD..RK........23456789...........FG", 29, 30)
        // 31 adds a reconfiguration piece (its v15t0 extension) before the Complete and SIB12's v16k0 extension (34)
        // after SIB9: numbers from 14 shift by one, from 33 by two. Its header is version 30's.
        put("MBcd..PCQD..R.K........23456789............FG", 31)
    }
    private const val NR_NEWEST = 31

    private val NR_CHANNEL_LETTERS = mapOf(
        'M' to "BCCH-BCH", 'B' to "BCCH-DL-SCH", 'c' to "DL-CCCH", 'd' to "DL-DCCH", 'P' to "PCCH", 'C' to "UL-CCCH", 'Q' to "UL-CCCH1", 'D' to "UL-DCCH",
    )

    /** A piece of NR configuration the modem logs on its own: ASN.1 type, title, direction. */
    internal class NrPiece(val asnType: String, val title: String, val uplink: Boolean)

    internal val NR_PIECES = mapOf(
        'R' to NrPiece("RRCReconfiguration", "RRC Reconfiguration (PDU)", false),
        'K' to NrPiece("RRCReconfigurationComplete", "RRC Reconfiguration Complete (PDU)", true),
        'F' to NrPiece("MeasResultSCG-Failure", "Meas Result SCG-Failure (PDU)", true),
        'G' to NrPiece("RadioBearerConfig", "Radio Bearer Config (PDU)", false),
    )

    /** The [NR_NUMBERS] letter for a PDU number in log [version] (versions newer than known use the newest). */
    internal fun nrLetter(version: Int, pdu: Int): Char? = NR_NUMBERS[minOf(version, NR_NEWEST)]?.getOrNull(pdu - 1)?.takeIf { it != '.' }

    private fun nrRrc(number: Long, at: Long, sim: Int, p: ByteArray): L3Message? {
        val frame = nrFrame(p) ?: return null
        if (frame.piece(p)) return null
        val letter = nrLetter(frame.version, frame.pdu) ?: return null
        val pdu = p.copyOfRange(frame.messageAt, frame.messageAt + frame.length)
        // All ones means the piece belongs to no cell.
        val pci = frame.pci.takeIf { it != 0xFFFF }
        val arfcn = frame.arfcn.takeIf { it != -1 }
        NR_CHANNEL_LETTERS[letter]?.let { return nrRrcMessage(number, at, sim, it, pdu, pci, arfcn) }
        NR_PIECES[letter]?.let { return L3Message(number, at, sim, L3Layer.NR_RRC, it.uplink, null, it.title, null, pci, arfcn, pdu, it.asnType) }
        // A standalone SIB, as broadcast inside a System Information.
        return L3Message(number, at, sim, L3Layer.NR_RRC, false, "BCCH-DL-SCH", "SIB$letter", null, pci, arfcn, pdu, "SIB$letter")
    }

    /** An NR RRC message on [channel] as the log names it (if null, named [unknown]), named from its first bits. */
    fun nrRrcMessage(number: Long, at: Long, sim: Int, channel: String?, pdu: ByteArray, pci: Int?, arfcn: Int?, unknown: String = "NR RRC"): L3Message {
        val bits = Bits(pdu)
        val name = when (channel) {
            "BCCH-BCH" -> "MIB"
            "BCCH-DL-SCH" -> if (bits.flag()) null else if (bits.flag()) "SIB1" else "System Information"
            "PCCH" -> if (bits.flag()) null else "Paging"
            "DL-CCCH" -> if (bits.flag()) null else NR_DL_CCCH.getOrNull(bits.take(2))
            "UL-CCCH" -> if (bits.flag()) null else NR_UL_CCCH.getOrNull(bits.take(2))
            // UL-CCCH1 (64-bit messages) carries only the resume request.
            "UL-CCCH1" -> if (bits.flag() || bits.take(2) != 0) null else NR_UL_CCCH1
            "DL-DCCH" -> if (bits.flag()) null else NR_DL_DCCH.getOrNull(bits.take(4))
            "UL-DCCH" -> if (bits.flag()) nrLaterUplink(bits) else NR_UL_DCCH.getOrNull(bits.take(4))
            else -> null
        } ?: channel ?: unknown
        return L3Message(number, at, sim, L3Layer.NR_RRC, channel?.startsWith("UL"), channel, name, null, pci, arfcn, pdu, channel?.let { "$it-Message".intern() })
    }

    /** UL-DCCH's second message set (Release 16+): past the first set's extension bit, c2 with its sixteen messages. */
    private fun nrLaterUplink(bits: Bits): String? = if (bits.flag()) null else NR_UL_DCCH_LATER.getOrNull(bits.take(4))

    internal val NR_DL_CCCH = listOf("RRC Reject", "RRC Setup")
    internal val NR_UL_CCCH = listOf("RRC Setup Request", "RRC Resume Request", "RRC Reestablishment Request", "RRC System Info Request")
    internal const val NR_UL_CCCH1 = "RRC Resume Request 1"
    internal val NR_DL_DCCH = listOf(
        "RRC Reconfiguration", "RRC Resume", "RRC Release", "RRC Reestablishment", "Security Mode Command", "DL Information Transfer",
        "UE Capability Enquiry", "Counter Check", "Mobility From NR Command", "DL Dedicated Message Segment", "UE Information Request",
        "DL Information Transfer MRDC", "Logged Measurement Configuration",
    )
    internal val NR_UL_DCCH = listOf(
        "Measurement Report", "RRC Reconfiguration Complete", "RRC Setup Complete", "RRC Reestablishment Complete", "RRC Resume Complete",
        "Security Mode Complete", "Security Mode Failure", "UL Information Transfer", "Location Measurement Indication", "UE Capability Information",
        "Counter Check Response", "UE Assistance Information", "Failure Information", "UL Information Transfer MRDC", "SCG Failure Information",
        "SCG Failure Information EUTRA",
    )
    internal val NR_UL_DCCH_LATER = listOf(
        "UL Dedicated Message Segment", "Dedicated SIB Request", "MCG Failure Information", "UE Information Response", "Sidelink UE Information NR",
        "UL Information Transfer IRAT", "IAB Other Information", "MBS Interest Indication", "UE Positioning Assistance Info",
        "Measurement Report App Layer", "Indirect Path Failure Information",
    )

    // ── NAS: the log header, then the message per TS 24.301 / 24.501 ──
    // Header: log version (a byte for LTE, 32 bits for 5G), then the protocol release the modem uses (three bytes).

    internal const val LTE_NAS_HEAD = 4
    internal const val NR_NAS_HEAD = 7

    private fun lteNas(number: Long, at: Long, sim: Int, p: ByteArray, uplink: Boolean, esm: Boolean, protected: Boolean): L3Message? {
        if (p.size < LTE_NAS_HEAD + 2) return null
        val message = p.copyOfRange(LTE_NAS_HEAD, p.size)
        if (!protected) return lteNasMessage(number, at, sim, message, uplink, esm)
        val head = deciphered(message, lte = true, uplink) ?: return null
        return lteNasMessage(number, at, sim, message.copyOfRange(head, message.size), uplink, esm, security = message.copyOf(head))
    }

    /**
     * The length of the security header [message] starts with (6 LTE, 7 NR) when what follows it is a whole plain
     * message the decoder reads to its end; null for a message not under one, ciphertext, zeros or a body that only
     * starts like a message. A modem may write a protected message's body deciphered (Qualcomm's protected NAS logs,
     * Shannon's NAS items, under any header type), and so log one message twice, protected and plain.
     */
    internal fun deciphered(message: ByteArray, lte: Boolean, uplink: Boolean?): Int? {
        if (message.size < 2) return null
        val head = if (lte) 6 else 7
        val type = if (lte) (message[0].toInt() and 0xFF).takeIf { it and 0x0F == 0x07 }?.shr(4)
        else (message[1].toInt() and 0x0F).takeIf { message[0].toInt() and 0xFF == 0x7E }
        if (type == null || type !in 1..4 || message.size <= head) return null
        val inner = message.copyOfRange(head, message.size)
        val whole = if (lte) Nas.lteWhole(inner, uplink) else Nas.nrWhole(inner)
        return head.takeIf { whole }
    }

    /** An LTE NAS message per TS 24.301 ([esm] when the log says it is ESM), named by its type. */
    fun lteNasMessage(number: Long, at: Long, sim: Int, message: ByteArray, uplink: Boolean?, esm: Boolean, security: ByteArray? = null): L3Message? {
        if (message.size < 2) return null
        val first = message[0].toInt() and 0xFF
        val pd = first and 0x0F
        val sec = first shr 4
        val (layer, name) = when {
            pd == 0x07 && sec in 1..4 -> when (sec) {
                1, 3 -> {
                    val innerPd = message.getOrNull(6)?.toInt()?.and(0x0F)
                    if (innerPd == 0x02) L3Layer.LTE_ESM to (LTE_ESM[message.getOrNull(8)?.toInt()?.and(0xFF)] ?: "ESM message")
                    else L3Layer.LTE_EMM to (LTE_EMM[message.getOrNull(7)?.toInt()?.and(0xFF)] ?: "EMM message (protected)")
                }
                else -> if (esm) L3Layer.LTE_ESM to "ESM message (protected)" else L3Layer.LTE_EMM to "EMM message (protected)"
            }
            esm || pd == 0x02 -> L3Layer.LTE_ESM to (LTE_ESM[message.getOrNull(2)?.toInt()?.and(0xFF)] ?: "ESM message")
            // A service request has no message type; its security header identifies it.
            sec == 12 -> L3Layer.LTE_EMM to "Service Request"
            sec == 0 -> L3Layer.LTE_EMM to (LTE_EMM[message.getOrNull(1)?.toInt()?.and(0xFF)] ?: "EMM message")
            else -> L3Layer.LTE_EMM to "EMM message (protected)"
        }
        return L3Message(number, at, sim, layer, uplink, null, name, null, null, null, message, security = security)
    }

    internal val LTE_EMM = mapOf(
        0x41 to "Attach Request", 0x42 to "Attach Accept", 0x43 to "Attach Complete", 0x44 to "Attach Reject", 0x45 to "Detach Request",
        0x46 to "Detach Accept", 0x48 to "Tracking Area Update Request", 0x49 to "Tracking Area Update Accept", 0x4A to "Tracking Area Update Complete",
        0x4B to "Tracking Area Update Reject", 0x4C to "Extended Service Request", 0x4D to "Control Plane Service Request", 0x4E to "Service Reject",
        0x4F to "Service Accept", 0x50 to "GUTI Reallocation Command", 0x51 to "GUTI Reallocation Complete", 0x52 to "Authentication Request",
        0x53 to "Authentication Response", 0x54 to "Authentication Reject", 0x5C to "Authentication Failure", 0x55 to "Identity Request",
        0x56 to "Identity Response", 0x5D to "Security Mode Command", 0x5E to "Security Mode Complete", 0x5F to "Security Mode Reject",
        0x60 to "EMM Status", 0x61 to "EMM Information", 0x62 to "Downlink NAS Transport", 0x63 to "Uplink NAS Transport",
        0x64 to "CS Service Notification", 0x68 to "Downlink Generic NAS Transport", 0x69 to "Uplink Generic NAS Transport",
    )
    internal val LTE_ESM = mapOf(
        0xC1 to "Activate Default EPS Bearer Context Request", 0xC2 to "Activate Default EPS Bearer Context Accept",
        0xC3 to "Activate Default EPS Bearer Context Reject", 0xC5 to "Activate Dedicated EPS Bearer Context Request",
        0xC6 to "Activate Dedicated EPS Bearer Context Accept", 0xC7 to "Activate Dedicated EPS Bearer Context Reject",
        0xC9 to "Modify EPS Bearer Context Request", 0xCA to "Modify EPS Bearer Context Accept", 0xCB to "Modify EPS Bearer Context Reject",
        0xCD to "Deactivate EPS Bearer Context Request", 0xCE to "Deactivate EPS Bearer Context Accept", 0xD0 to "PDN Connectivity Request",
        0xD1 to "PDN Connectivity Reject", 0xD2 to "PDN Disconnect Request", 0xD3 to "PDN Disconnect Reject",
        0xD4 to "Bearer Resource Allocation Request", 0xD5 to "Bearer Resource Allocation Reject", 0xD6 to "Bearer Resource Modification Request",
        0xD7 to "Bearer Resource Modification Reject", 0xD9 to "ESM Information Request", 0xDA to "ESM Information Response",
        0xDB to "Notification", 0xDC to "ESM Dummy Message", 0xE8 to "ESM Status", 0xE9 to "Remote UE Report", 0xEA to "Remote UE Report Response",
        0xEB to "ESM Data Transport",
    )

    // ── LPP (TS 37.355), ULP/SUPL (OMA), PC5/V2X Sidelink RRC ────────────

    internal val LPP_MESSAGES = listOf(
        "Request Capabilities", "Provide Capabilities", "Request Assistance Data", "Provide Assistance Data",
        "Request Location Information", "Provide Location Information", "Abort", "Error",
    )

    internal val ULP_ROOT_MESSAGES = listOf(
        "SUPL INIT", "SUPL START", "SUPL RESPONSE", "SUPL POS INIT",
        "SUPL POS", "SUPL END", "SUPL AUTH REQ", "SUPL AUTH RESP",
    )

    internal val ULP_EXT_MESSAGES = listOf(
        "SUPL TRIGGERED START", "SUPL TRIGGERED RESPONSE", "SUPL TRIGGERED STOP",
        "SUPL NOTIFY", "SUPL NOTIFY RESPONSE", "SUPL SET INIT", "SUPL REPORT",
    )

    internal val NR_SCCH_C1 = listOf(
        "Measurement Report Sidelink", "RRC Reconfiguration Sidelink",
        "RRC Reconfiguration Complete Sidelink", "RRC Reconfiguration Failure Sidelink",
        "UE Capability Enquiry Sidelink", "UE Capability Information Sidelink",
        "Uu Message Transfer Sidelink", "Remote UE Information Sidelink",
    )

    internal val NR_SCCH_C2 = listOf(
        "Notification Message Sidelink", "UE Assistance Information Sidelink",
        "UE Information Request Sidelink", "UE Information Response Sidelink",
    )

    /** Names an LPP-Message UPER PDU from its header presence bits and c1 choice. */
    fun lppMessageName(pdu: ByteArray): String {
        if (pdu.isEmpty()) return "LPP Message"
        val bits = Bits(pdu)
        val hasTx = bits.flag()
        val hasSeq = bits.flag()
        val hasAck = bits.flag()
        val hasBody = bits.flag()
        if (hasTx) {
            if (bits.flag()) return "LPP Message" // LPP-TransactionID extension marker
            if (bits.flag()) return "LPP Message" // Initiator extension marker
            bits.take(1) // initiator (locationServer / targetDevice)
            bits.take(8) // transactionNumber
        }
        bits.take(1) // endTransaction
        if (hasSeq) bits.take(8)
        if (hasAck) {
            val hasInd = bits.flag()
            bits.take(1) // ackRequested
            if (hasInd) bits.take(8)
        }
        if (!hasBody) return if (hasAck) "LPP Acknowledgement" else "LPP Message"
        if (bits.flag()) return "LPP Message" // messageClassExtension
        return LPP_MESSAGES.getOrNull(bits.take(4)) ?: "LPP Message"
    }

    /** Names a ULP-PDU (SUPL) from its SessionID-skipped UlpMessage choice. */
    fun ulpMessageName(pdu: ByteArray): String {
        if (pdu.size < 6) return "ULP PDU"
        val bits = Bits(pdu)
        bits.take(16) // length
        bits.take(24) // version (maj, min, servind)
        val hasSet = bits.flag()
        val hasSlp = bits.flag()
        if (hasSet) {
            bits.take(16) // sessionId
            val ext = bits.flag()
            if (ext) {
                val n = if (!bits.flag()) bits.take(6) else return "ULP PDU"
                val len = bits.take(8)
                if (n < 0 || len < 0) return "ULP PDU"
                repeat(len) { bits.take(8) }
            } else when (bits.take(3)) {
                0, 1, 3 -> repeat(8) { bits.take(8) } // msisdn, mdn, imsi
                2 -> { bits.take(32); bits.take(2) } // min (34b)
                4 -> {
                    val len = bits.take(10) + 1 // IA5String(SIZE(1..1000))
                    repeat(len) { bits.take(7) }
                }
                5 -> repeat(if (bits.flag()) 16 else 4) { bits.take(8) } // IPAddress
                else -> return "ULP PDU"
            }
        }
        if (hasSlp) {
            repeat(4) { bits.take(8) } // slpSessionID.sessionID
            if (bits.flag()) return "ULP PDU" // SLPAddress ext
            if (!bits.flag()) {
                repeat(if (bits.flag()) 16 else 4) { bits.take(8) } // IPAddress
            } else {
                val len = bits.take(8) + 1 // FQDN(SIZE(1..255))
                repeat(len) { bits.take(6) }
            }
        }
        if (!bits.flag()) return ULP_ROOT_MESSAGES.getOrNull(bits.take(3)) ?: "ULP PDU"
        val idx = if (!bits.flag()) bits.take(6) else return "ULP PDU"
        return ULP_EXT_MESSAGES.getOrNull(idx) ?: "ULP PDU"
    }

    fun lppMessage(number: Long, at: Long, sim: Int, pdu: ByteArray, uplink: Boolean?, channel: String? = null): L3Message =
        L3Message(number, at, sim, L3Layer.LPP, uplink, channel ?: if (uplink == true) "LPP-UL" else "LPP-DL", lppMessageName(pdu), null, null, null, pdu.copyOf(), "LPP-Message")

    fun ulpMessage(number: Long, at: Long, sim: Int, pdu: ByteArray, uplink: Boolean?, channel: String? = null): L3Message =
        L3Message(number, at, sim, L3Layer.ULP, uplink, channel ?: "SUPL", ulpMessageName(pdu), null, null, null, pdu.copyOf(), "ULP-PDU")

    fun pc5RrcMessage(number: Long, at: Long, sim: Int, channel: String, pdu: ByteArray, uplink: Boolean? = null, pci: Int? = null, arfcn: Int? = null): L3Message {
        val (asnType, name) = when (channel) {
            "SBCCH-SL-BCH" -> "SBCCH-SL-BCH-Message" to "Master Information Block-SL"
            "SBCCH-SL-BCH-V2X" -> "SBCCH-SL-BCH-Message-V2X-r14" to "Master Information Block-SL-V2X"
            "SBCCH-SL-BCH-NR" -> "SBCCH-SL-BCH-Message" to "MIB Sidelink"
            "SCCH-NR" -> {
                val bits = Bits(pdu)
                val msg = if (!bits.flag()) {
                    NR_SCCH_C1.getOrNull(bits.take(3))
                } else if (!bits.flag()) {
                    NR_SCCH_C2.getOrNull(bits.take(3))
                } else null
                "SCCH-Message" to (msg ?: "SCCH Message")
            }
            else -> channel to channel
        }
        return L3Message(number, at, sim, L3Layer.PC5_RRC, uplink, channel, name, null, pci, arfcn, pdu.copyOf(), asnType)
    }

    private fun cgpsPositioning(number: Long, at: Long, sim: Int, p: ByteArray, uplink: Boolean): L3Message? {
        val pdu = when {
            p.size > 16 && u32(p, 12) == p.size - 16 -> p.copyOfRange(16, p.size)
            p.size > 4 && u16(p, 2) == p.size - 4 -> p.copyOfRange(4, p.size)
            else -> return null
        }
        val beLen = if (pdu.size >= 6) ((pdu[0].toInt() and 0xFF) shl 8) or (pdu[1].toInt() and 0xFF) else -1
        val isUlp = pdu.size >= 6 && beLen == pdu.size && (pdu[2].toInt() and 0xFF) in 1..2
        return if (isUlp) ulpMessage(number, at, sim, pdu, uplink) else lppMessage(number, at, sim, pdu, uplink)
    }

    /** Only version 1 is known; other versions' message position is not guessed. */
    private fun nrNas(number: Long, at: Long, sim: Int, p: ByteArray, uplink: Boolean, sm: Boolean, protected: Boolean): L3Message? {
        if (p.size < NR_NAS_HEAD + 3 || u32(p, 0) != 1) return null
        val message = p.copyOfRange(NR_NAS_HEAD, p.size)
        if (!protected) return nrNasMessage(number, at, sim, message, uplink, sm)
        val head = deciphered(message, lte = false, uplink) ?: return null
        return nrNasMessage(number, at, sim, message.copyOfRange(head, message.size), uplink, sm, security = message.copyOf(head))
    }

    /** A 5G NAS message per TS 24.501 ([sm] when the log says it is 5GSM), named by its type. */
    fun nrNasMessage(number: Long, at: Long, sim: Int, message: ByteArray, uplink: Boolean?, sm: Boolean, security: ByteArray? = null): L3Message? {
        if (message.size < 3) return null
        val discriminator = message[0].toInt() and 0xFF
        val isSm = sm || discriminator == 0x2E
        val sec = message[1].toInt() and 0x0F
        val (layer, name) = when {
            discriminator == 0x7E && sec in 1..4 -> when (sec) {
                1, 3 -> {
                    val innerEpd = message.getOrNull(7)?.toInt()?.and(0xFF)
                    if (innerEpd == 0x2E) L3Layer.NR_SM to (NR_SM[message.getOrNull(10)?.toInt()?.and(0xFF)] ?: "5GSM message")
                    else L3Layer.NR_MM to (NR_MM[message.getOrNull(9)?.toInt()?.and(0xFF)] ?: "5GMM message (protected)")
                }
                else -> if (sm) L3Layer.NR_SM to "5GSM message (protected)" else L3Layer.NR_MM to "5GMM message (protected)"
            }
            isSm -> L3Layer.NR_SM to (NR_SM[message.getOrNull(3)?.toInt()?.and(0xFF)] ?: "5GSM message")
            sec == 0 -> L3Layer.NR_MM to (NR_MM[message.getOrNull(2)?.toInt()?.and(0xFF)] ?: "5GMM message")
            else -> L3Layer.NR_MM to "5GMM message (protected)"
        }
        return L3Message(number, at, sim, layer, uplink, null, name, null, null, null, message, security = security)
    }

    internal val NR_MM = mapOf(
        0x41 to "Registration Request", 0x42 to "Registration Accept", 0x43 to "Registration Complete", 0x44 to "Registration Reject",
        0x45 to "Deregistration Request (UE)", 0x46 to "Deregistration Accept (UE)", 0x47 to "Deregistration Request (network)",
        0x48 to "Deregistration Accept (network)", 0x4C to "Service Request", 0x4D to "Service Reject", 0x4E to "Service Accept",
        0x4F to "Control Plane Service Request", 0x50 to "Network Slice-Specific Authentication Command",
        0x51 to "Network Slice-Specific Authentication Complete", 0x52 to "Network Slice-Specific Authentication Result",
        0x54 to "Configuration Update Command", 0x55 to "Configuration Update Complete",
        0x56 to "Authentication Request", 0x57 to "Authentication Response", 0x58 to "Authentication Reject", 0x59 to "Authentication Failure",
        0x5A to "Authentication Result", 0x5B to "Identity Request", 0x5C to "Identity Response", 0x5D to "Security Mode Command",
        0x5E to "Security Mode Complete", 0x5F to "Security Mode Reject", 0x64 to "5GMM Status", 0x65 to "Notification",
        0x66 to "Notification Response", 0x67 to "UL NAS Transport", 0x68 to "DL NAS Transport", 0x69 to "Relay Key Request",
        0x6A to "Relay Key Accept", 0x6B to "Relay Key Reject", 0x6C to "Relay Authentication Request", 0x6D to "Relay Authentication Response",
    )
    internal val NR_SM = mapOf(
        0xC1 to "PDU Session Establishment Request", 0xC2 to "PDU Session Establishment Accept", 0xC3 to "PDU Session Establishment Reject",
        0xC5 to "PDU Session Authentication Command", 0xC6 to "PDU Session Authentication Complete", 0xC7 to "PDU Session Authentication Result",
        0xC9 to "PDU Session Modification Request", 0xCA to "PDU Session Modification Reject", 0xCB to "PDU Session Modification Command",
        0xCC to "PDU Session Modification Complete", 0xCD to "PDU Session Modification Command Reject", 0xD1 to "PDU Session Release Request",
        0xD2 to "PDU Session Release Reject", 0xD3 to "PDU Session Release Command", 0xD4 to "PDU Session Release Complete", 0xD6 to "5GSM Status",
        0xD8 to "Service-Level Authentication Command", 0xD9 to "Service-Level Authentication Complete", 0xDA to "Remote UE Report",
        0xDB to "Remote UE Report Response",
    )

    private fun u16(b: ByteArray, at: Int) = (b[at].toInt() and 0xFF) or ((b[at + 1].toInt() and 0xFF) shl 8)
    private fun u32(b: ByteArray, at: Int) = u16(b, at) or (u16(b, at + 2) shl 16)

    /** The message's bits from the start, as unaligned PER packs them. Reads past the end return zeros. */
    private class Bits(private val bytes: ByteArray) {
        private var at = 0
        fun flag(): Boolean = take(1) == 1
        fun take(count: Int): Int {
            var value = 0
            repeat(count) {
                val byte = bytes.getOrNull(at ushr 3)?.toInt() ?: 0
                value = (value shl 1) or ((byte shr (7 - (at and 7))) and 1)
                at++
            }
            return value
        }
    }
}
