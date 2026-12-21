package com.efira.app.modem.mtk

import com.efira.app.modem.asn1.AsnNode
import com.efira.app.modem.qc.L3
import com.efira.app.modem.qc.L3Layer
import com.efira.app.modem.qc.L3Message
import com.efira.app.modem.qc.QcLogRaw

/**
 * MediaTek signalling from the classic trace (the helper finds the records md1_mdmlayout lists in #OTA_INFO and passes
 * on the message). Stored under own codes (0x9100 + LTE RRC channel, 0x9110–0x9113 NAS) so a log read back decodes as
 * it did live. The channel comes from the trace name. MediaTek logs NAS in the clear (an EMM Attach Request reads
 * "07 41…" even when sent protected over the air).
 *
 * A modem with the logging agent (Dimensity) gives the channel in each record ([OTA]: 700–707 LTE RRC, 1300–1318 NR
 * RRC, 800–804 NAS…) and the cell's channel and PCI before the message. These are stored under one code, 0x9130, with
 * that header ([otaPayload]).
 */
object MtkSignal {
    const val BASE = 0x9100
    private val CHANNELS = listOf("BCCH-BCH", "BCCH-DL-SCH", "PCCH", "DL-CCCH", "DL-DCCH", "UL-CCCH", "UL-DCCH")
    const val EMM_DOWN = 0x9110
    const val EMM_UP = 0x9111
    const val ESM_DOWN = 0x9112
    const val ESM_UP = 0x9113

    fun isSignal(code: Int): Boolean = code in BASE..0x91FF

    /** Uplink EMM messages (trace names carry "UL_" only where both directions have the message). */
    private val EMM_UPLINK = setOf(
        "ATTACH_REQUEST", "ATTACH_COMPLETE", "TAU_REQUEST", "TAU_COMPLETE", "EX_SERVICE_REQUEST", "SERVICE_REQUEST",
        "GUTI_REALLOCATION_COMPLETE", "AUTHENTICATION_RESPONSE", "AUTHENTICATION_FAILURE", "IDENTITY_RESPONSE",
        "SECURITY_MODE_COMPLETE", "SECURITY_MODE_REJECT",
    )

    /** UL-DCCH RRC messages, by the last part of the trace name. */
    private val UL_DCCH = setOf(
        "CONN_CMP", "CONN_REEST_CMP", "COUNT_CHECK_RES", "UL_INFOTRANS", "CONN_RECONF_CMP", "SMC_CMP", "SMC_FAIL",
        "UE_CAPA_INFO", "UE_CAP_INF", "UE_INFO_RES", "MEAS_RPT", "PROXI_IND", "IDC_IND", "UEASSISTANCEINFO",
        "MBMS_CNT_RES", "MBMS_INT_IND", "WLAN_STATUS_REPORT",
    )

    /** Log code for a trace's message by trace name; null if the trace carries nothing the app reads. */
    fun code(name: String): Int? {
        val n = name.uppercase()
        if (n.startsWith("EMM_NASMSG_PEER_")) {
            val what = n.removePrefix("EMM_NASMSG_PEER_")
            return if (what in EMM_UPLINK || what.startsWith("UL_")) EMM_UP else EMM_DOWN
        }
        if (n.startsWith("ESM_TRACE_SEND")) return ESM_UP
        if (n.startsWith("ESM_TRACE_RECV")) return ESM_DOWN
        if (!n.startsWith("ERRC_") || "ASN1_DEC_ERR" in n || "UNDEFINE" in n || "MBSFN" in n) return null
        val what = listOf("ERRC_MSG_RRC_", "ERRC_RRC_", "ERRC_SYS_", "ERRC_RCM_", "ERRC_LCEL_PEER_TRC_", "ERRC_CEL_PEER_TRC_")
            .firstOrNull { n.startsWith(it) }?.let { n.removePrefix(it) }?.removeSuffix("_PEER") ?: return null
        val channel = when {
            what == "MIB" -> "BCCH-BCH"
            what.startsWith("SIB1") || what == "SI" || what.startsWith("SI_") -> "BCCH-DL-SCH"
            "PAGING" in what -> "PCCH"
            what == "CONN_REQ" || what == "CONN_REEST_REQ" -> "UL-CCCH"
            what == "CONN_SETUP" || what == "CONN_REJ" || what == "CONN_REEST" || what == "CONN_REEST_REJ" -> "DL-CCCH"
            what in UL_DCCH -> "UL-DCCH"
            else -> "DL-DCCH"
        }
        return BASE + CHANNELS.indexOf(channel)
    }

    // ── Logging agent OTA messages (Dimensity) ──

    /** Log code for these: version byte, OTA id, cell ([otaPayload]), message. */
    const val OTA = 0x9130
    private const val OTA_HEAD = 9
    private const val NO_ARFCN = 0xFFFFFFFFL
    private const val NO_PCI = 0xFFFF

    private val LTE_OTA = mapOf(700 to "BCCH-BCH", 701 to "BCCH-DL-SCH", 702 to "DL-CCCH", 703 to "DL-DCCH", 704 to "PCCH", 705 to "UL-CCCH", 706 to "UL-DCCH", 707 to "MCCH")
    private val NR_OTA = mapOf(
        1300 to "BCCH-BCH", 1301 to "DL-DCCH", 1302 to "UL-DCCH", 1310 to "BCCH-DL-SCH", 1311 to "PCCH", 1312 to "DL-CCCH", 1313 to "UL-CCCH", 1314 to "UL-CCCH1",
    )

    /** NR PDUs without a channel wrapper (NR side of an LTE connection, a lone SIB): name, ASN.1 type, uplink. */
    private val NR_PIECES = mapOf(
        1303 to Triple("RRC Reconfiguration", "RRCReconfiguration", false), 1304 to Triple("RRC Reconfiguration Complete", "RRCReconfigurationComplete", true),
        1305 to Triple("Measurement Report", "MeasurementReport", true), 1306 to Triple("Radio Bearer Config", "RadioBearerConfig", false),
        1317 to Triple("SIB1", "SIB1", false), 1318 to Triple("System Information", "SystemInformation", false),
    )
    /** A PDU named in the phone's own channel list ([NAMED]), under an app-defined number where modems differ. */
    private class Piece(val name: String, val type: String, val up: Boolean, val lte: Boolean = false)
    private val NAMED_PIECES = mapOf(
        708 to Piece("UE EUTRA Capability", "UE-EUTRA-Capability", true, lte = true), 709 to Piece("UE Capability Enquiry", "UECapabilityEnquiry", false, lte = true),
        1307 to Piece("UE MRDC Capability", "UE-MRDC-Capability", true), 1308 to Piece("UE NR Capability", "UE-NR-Capability", true),
        1316 to Piece("Freq Band List", "FreqBandList", false),
        1390 to Piece("UE Capability Request Filter NR", "UE-CapabilityRequestFilterNR", false),
        1391 to Piece("UE Capability Request Filter Common", "UE-CapabilityRequestFilterCommon", false),
        1392 to Piece("UE Capability Enquiry v1560", "UECapabilityEnquiry-v1560-IEs", false),
    )

    /**
     * The phone's channel names (MtkLayout.channels) → fixed numbers stored in logs, since the phone's own numbers
     * vary by modem build.
     */
    private val NAMED: Map<String, Int> = mapOf(
        "LTE_RRC_BCCH_BCH" to 700, "LTE_RRC_BCCH_DL_SCH" to 701, "LTE_RRC_DL_CCCH" to 702, "LTE_RRC_DL_DCCH" to 703, "LTE_RRC_PCCH" to 704, "LTE_RRC_UL_CCCH" to 705,
        "LTE_RRC_UL_DCCH" to 706, "LTE_RRC_MCCH" to 707, "LTE_RRC_UE_EUTRA_CAP" to 708, "LTE_RRC_UE_CAPABILITY_ENQUIRY_FROM_NR" to 709,
        "NR_RRC_BCCH_BCH" to 1300, "NR_RRC_DL_DCCH" to 1301, "NR_RRC_UL_DCCH" to 1302, "NR_RRC_RRC_RECONFIGURATION" to 1303, "NR_RRC_RRC_RECONFIGURATION_COMPLETE" to 1304,
        "NR_RRC_MEASUREMENT_REPORT" to 1305, "NR_RRC_RADIO_BEARER_CONFIG_IE" to 1306, "NR_RRC_UE_MRDC_CAPABILITY_IE" to 1307, "NR_RRC_UE_NR_CAPABILITY_IE" to 1308,
        "NR_RRC_BCCH_DL_SCH" to 1310, "NR_RRC_PCCH" to 1311, "NR_RRC_DL_CCCH" to 1312, "NR_RRC_UL_CCCH" to 1313, "NR_RRC_UL_CCCH1" to 1314, "NR_RRC_FREQ_BAND_LIST_IE" to 1316,
        "NR_SIB1" to 1317, "NR_SystemInformation" to 1318, "NR_RRC_UE_CAPABILITY_REQUEST_FILTER_NR_IE" to 1390,
        "NR_RRC_CAPABILITY_REQUEST_FILTER_COMMON_IE" to 1391, "NR_RRC_CAPABILITY_ENQUIRY_EXT_IE" to 1392,
        "LTE_RRC_SBCCH_SL_BCH" to 710, "LTE_RRC_SBCCH_SL_BCH_V2X" to 711,
        "NR_RRC_SBCCH_SL_BCH" to 1319, "NR_RRC_SCCH" to 1320,
        "NAS_EPS" to 800, "NAS_EPS_PLAIN" to 801, "NAS_5GS" to 802, "NAS_5GSM" to 803, "NAS_5GS_PLAIN" to 804,
        "LPP" to 810, "SUPL_ULP" to 811,
    )

    /**
     * Number a message on modem channel [id] is stored under: by the phone's channel name ([names]), else the table's;
     * null if not stored. 2G and 3G channels use the table (many names, numbers never seen to change).
     */
    fun channel(id: Int, names: Set<String>?): Int? {
        names?.firstNotNullOfOrNull { NAMED[it] }?.let { return it }
        return id.takeIf { knows(it) && (names == null || it in UMTS_OTA || it in CS_OTA || it in GSM_OTA) }
    }

    // ── GSM: RR (TS 44.018) and GPRS RLC/MAC control (TS 44.060), as a Dimensity 8400 sends them ──

    /**
     * RR ids: plain (from the protocol discriminator); with L2 pseudo length (BCCH, SACCH SI 5/6, CCCH), of which an uplink one
     * is an access request, its 8 or 11 bits as a u16; short PD (SACCH); access burst.
     */
    private const val RR = 500
    private const val RR_PSEUDO = 501
    private const val RR_SHORT = 502
    private const val RR_DOWN = 503
    private const val RR_ACCESS = 504
    /** RLC/MAC control block per direction, MAC header first. */
    private const val RLC_MAC_DOWN = 200
    private const val RLC_MAC_UP = 201
    private val GSM_OTA = setOf(RR, RR_PSEUDO, RR_SHORT, RR_DOWN, RR_ACCESS, RLC_MAC_DOWN, RLC_MAC_UP)

    /** A Packet Control Acknowledgement as an 8-bit access burst: 0111 11, then CTRL_ACK (TS 44.060 §11.2.2). */
    private const val ACK_BURST = 0b011111

    /** Whether channel [id] is one of 2G's: RR, RLC/MAC control, or the NAS it shares with 3G. */
    fun gsm(id: Int): Boolean = id in GSM_OTA || id in CS_OTA

    /** SACCH system information (5, 5bis, 5ter, 6); the rest are BCCH. */
    private val SACCH_SI = setOf(0x05, 0x06, 0x1D, 0x1E)

    /** Uplink RR messages (TS 44.018 table 10.4.1): measurement, classmark, completions, failures, paging response. */
    private val RR_UP = setOf(0x0F, 0x15, 0x16, 0x17, 0x27, 0x28, 0x29, 0x2C, 0x2F, 0x31, 0x32, 0x33, 0x34, 0x4A, 0x60, 0x62, 0x63)

    /**
     * A GSM RR message shaped like Qualcomm's 0x512F: channel, direction and message, which starts with the L2 pseudo
     * length on BCCH and CCCH and with the protocol discriminator elsewhere.
     */
    private fun gsmRr(n: Long, at: Long, sim: Int, id: Int, pdu: ByteArray): L3Message? {
        fun request(name: String, bits: ByteArray) = L3Message(n, at, sim, L3Layer.GSM_RR, true, "RACH", name, null, null, null, bits)
        if (id == RR_ACCESS) return when {
            pdu.size != 1 -> null
            u8(pdu, 0) shr 2 == ACK_BURST -> L3Message(n, at, sim, L3Layer.GSM_RMAC, true, null, L3.PACKET_ACK, null, null, null, pdu)
            else -> request(L3.CHANNEL_REQUEST, pdu)
        }
        if (id == RR_DOWN && pdu.size == 2) {
            return if (u8(pdu, 1) == 0) request(L3.CHANNEL_REQUEST, pdu.copyOf(1)) else request(L3.PACKET_CHANNEL_REQUEST, pdu.reversedArray())
        }
        if (id == RR_SHORT) {
            // Short header: 0, the discriminator bit, type (5 bits), 2 bits of L2 header.
            val type = u8(pdu, 0).takeIf { it >= 0 && it and 0x80 == 0 }?.let { (it shr 2) and 0x1F } ?: return null
            val name = SHORT_PD[type] ?: "RR short PD message"
            return L3Message(n, at, sim, L3Layer.GSM_RR, type == ENHANCED_REPORT, "SACCH", name, null, null, null, pdu)
        }
        val pseudo = id == RR_PSEUDO || id == RR_DOWN
        val from = if (pseudo) 1 else 0
        if (pdu.size < from + 2 || u8(pdu, from) and 0x0F != 6) return null
        val type = u8(pdu, from + 1)
        val channel = when {
            id == RR_DOWN -> "CCCH"
            id == RR_PSEUDO -> if (type in SACCH_SI) "SACCH" else "BCCH"
            type == MEASUREMENT_REPORT -> "SACCH"
            else -> "DCCH"
        }
        // Qualcomm keeps the pseudo length on BCCH and CCCH only.
        val body = if (pseudo && channel == "SACCH") pdu.copyOfRange(1, pdu.size) else pdu
        val name = L3.GSM_RR[type] ?: "RR message 0x%02X".format(type)
        return L3Message(n, at, sim, L3Layer.GSM_RR, id == RR && type in RR_UP, channel, name, null, null, null, body)
    }

    private const val MEASUREMENT_REPORT = 0x15
    private const val ENHANCED_REPORT = 4
    private val SHORT_PD = mapOf(0 to "System Information Type 10", 1 to "Notification/FACCH", 2 to "Uplink Free", ENHANCED_REPORT to "Enhanced Measurement Report", 5 to "Measurement Information")

    /**
     * An RLC/MAC control message as Qualcomm's 0x5226 gives it, from its type on. The MAC header before it is one octet
     * on UL; on DL one, or two with the optional octets (payload type 2), three if they carry a TFI (AC bit).
     */
    private fun rlcMac(n: Long, at: Long, sim: Int, up: Boolean, pdu: ByteArray): L3Message? {
        val head = u8(pdu, 0).takeIf { it >= 0 } ?: return null
        val skip = when {
            up -> 1
            head shr 6 == 1 -> 1
            head shr 6 == 2 -> if (u8(pdu, 1) and 1 == 1) 3 else 2
            else -> return null
        }
        if (pdu.size <= skip) return null
        val body = pdu.copyOfRange(skip, pdu.size)
        val type = u8(body, 0) shr 2
        val name = (if (up) L3.GPRS_UL else L3.GPRS_DL)[type] ?: (if (up) "Unknown UL RLC/MAC Message" else "Unknown DL RLC/MAC Message")
        return L3Message(n, at, sim, L3Layer.GSM_RMAC, up, null, name, null, null, null, body)
    }

    private val UMTS_OTA = mapOf(900 to "BCCH-BCH", 901 to "BCCH-FACH", 902 to "DL-CCCH", 903 to "DL-DCCH", 907 to "PCCH", 908 to "UL-CCCH", 909 to "UL-DCCH")

    /** 2G / 3G NAS: the id gives the direction where it is direction-specific. */
    private val CS_OTA: Map<Int, Boolean?> = mapOf(400 to null, 401 to true, 402 to false, 403 to true, 404 to false, 414 to true, 415 to false, 416 to true, 417 to false, 418 to null)
    private const val EPS = 800
    private const val EPS_PLAIN = 801
    private const val NR_NAS = 802
    private const val NR_SM = 803
    private const val NR_NAS_PLAIN = 804

    /** Uplink message types (TS 24.301, 24.501); those both sides send (EMM_EITHER) get no direction. */
    private val EMM_UP_TYPES = setOf(0x41, 0x43, 0x48, 0x4A, 0x4C, 0x4D, 0x51, 0x53, 0x56, 0x5C, 0x5E, 0x5F, 0x63, 0x69)
    private val EMM_EITHER = setOf(0x45, 0x46, 0x60)
    private val ESM_UP_TYPES = setOf(0xC2, 0xC3, 0xC6, 0xC7, 0xCA, 0xCB, 0xCE, 0xD0, 0xD2, 0xD4, 0xD6, 0xDA)
    private val MM_UP_TYPES = setOf(0x41, 0x43, 0x45, 0x48, 0x4C, 0x4F, 0x55, 0x57, 0x59, 0x5C, 0x5E, 0x5F, 0x66, 0x67)
    private val SM_UP_TYPES = setOf(0xC1, 0xC6, 0xC9, 0xCC, 0xCD, 0xD1, 0xD4)
    private const val ESM_STATUS = 0xE8
    private const val MM_STATUS = 0x64
    private const val SM_STATUS = 0xD6

    private fun u8(b: ByteArray, at: Int): Int = b.getOrNull(at)?.toInt()?.and(0xFF) ?: -1
    private fun u16(b: ByteArray, at: Int): Int = u8(b, at) or (u8(b, at + 1) shl 8)
    internal fun u32(b: ByteArray, at: Int): Long = u16(b, at).toLong() or (u16(b, at + 2).toLong() shl 16)

    /** Whether messages with OTA [id] are decoded. */
    fun knows(id: Int): Boolean = id in LTE_OTA || id in NR_OTA || id in NR_PIECES || id in UMTS_OTA || id in CS_OTA || id in GSM_OTA || id in EPS..NR_NAS_PLAIN

    /**
     * The cell given before a record's message ([before]: trace parameters up to the "peer" mark). LTE: EARFCN (u32)
     * and PCI (u16); on BCCH-DL-SCH after one byte when there are 7, unknown for other lengths. NR: the same on
     * DCCH/CCCH; on BCH and PCCH after the band (u32); on BCCH-DL-SCH after 4 or 5 bytes, by length.
     */
    fun cell(id: Int, before: ByteArray): Pair<Long, Int>? {
        val at = when (id) {
            in 700..706 -> if (id != 701) 0.takeIf { before.size >= 6 } else when (before.size) { 6 -> 0; 7 -> 1; else -> null }
            1301, 1302, 1312, 1313 -> 0.takeIf { before.size >= 6 }
            1310 -> when (before.size) { 14, 13 -> 5; 11 -> 4; else -> null }
            1300, 1311 -> 4.takeIf { before.size >= 10 }
            else -> null
        } ?: return null
        val arfcn = u32(before, at)
        val pci = u16(before, at + 4)
        if (arfcn !in 0..3_279_165 || pci !in 0..1007) return null
        return arfcn to pci
    }

    /**
     * A message as stored in the log: 1, OTA [id], the cell's channel and PCI (all ones if unknown), the message. A
     * protected NAS message with readable contents (integrity only, or null cipher) is stored as the plain message it
     * carries: the modem passes that on too, and both are one message.
     */
    fun otaPayload(id: Int, before: ByteArray, message: ByteArray): ByteArray {
        val (plainId, plain) = plain(id, message)
        val cell = cell(id, before)
        val arfcn = cell?.first ?: NO_ARFCN
        val pci = cell?.second ?: NO_PCI
        val head = ByteArray(OTA_HEAD)
        head[0] = 1
        head[1] = plainId.toByte()
        head[2] = (plainId shr 8).toByte()
        for (k in 0 until 4) head[3 + k] = (arfcn shr (8 * k)).toByte()
        head[7] = pci.toByte()
        head[8] = (pci shr 8).toByte()
        return head + plain
    }

    private fun plain(id: Int, message: ByteArray): Pair<Int, ByteArray> {
        if (id == EPS) {
            val first = u8(message, 0)
            // A plain message, or a service request (its security header type marks it).
            if (first and 0x0F == 2 || first == 0x07 || first shr 4 == 12) return EPS_PLAIN to message
            val inner = u8(message, 6)
            val known = if (inner and 0x0F == 2) u8(message, 8) in L3.LTE_ESM else inner == 0x07 && u8(message, 7) in L3.LTE_EMM
            if (first and 0x0F == 7 && first shr 4 in 1..4 && message.size >= 8 && known) return EPS_PLAIN to message.copyOfRange(6, message.size)
        }
        if (id == NR_NAS) {
            if (u8(message, 0) == 0x2E) return NR_SM to message
            if (u8(message, 0) == 0x7E && u8(message, 1) and 0x0F == 0) return NR_NAS_PLAIN to message
            if (u8(message, 0) == 0x7E && u8(message, 1) and 0x0F in 1..4 && message.size >= 10 && u8(message, 7) == 0x7E && u8(message, 8) == 0 && u8(message, 9) in L3.NR_MM) {
                return NR_NAS_PLAIN to message.copyOfRange(7, message.size)
            }
        }
        return id to message
    }

    /** Whether [payload] is a ciphered NAS message, which the modem also passes on in the clear. */
    fun ciphered(payload: ByteArray): Boolean = u16(payload, 1) == EPS || u16(payload, 1) == NR_NAS

    /** Whether [payload] is broadcast (or part of the capability exchange, which two modem parts both report). */
    fun broadcast(payload: ByteArray): Boolean = u16(payload, 1) in BROADCAST
    private val BROADCAST = setOf(700, 701, 704, 1300, 1310, 1311, 1316, 1317, 1318)

    /** Whether [payload] is a plain NAS message. */
    fun plainNas(payload: ByteArray): Boolean = u16(payload, 1).let { it == EPS_PLAIN || it == NR_NAS_PLAIN || it == NR_SM }

    private fun ota(raw: QcLogRaw): L3Message? {
        val b = raw.payload
        if (b.size <= OTA_HEAD || u8(b, 0) != 1) return null
        val id = u16(b, 1)
        val arfcn = u32(b, 3).takeIf { it != NO_ARFCN }?.toInt()
        val pci = u16(b, 7).takeIf { it != NO_PCI }
        val pdu = b.copyOfRange(OTA_HEAD, b.size)
        val (n, at, sim) = Triple(raw.number, raw.at, raw.sim)
        LTE_OTA[id]?.let { return L3.lteRrcMessage(n, at, sim, it, pdu, pci, arfcn) }
        NR_OTA[id]?.let { return L3.nrRrcMessage(n, at, sim, it, pdu, pci, arfcn) }
        NR_PIECES[id]?.let { (name, type, up) -> return L3Message(n, at, sim, L3Layer.NR_RRC, up, null, name, null, pci, arfcn, pdu, type) }
        NAMED_PIECES[id]?.let { return L3Message(n, at, sim, if (it.lte) L3Layer.LTE_RRC else L3Layer.NR_RRC, it.up, null, it.name, null, pci, arfcn, pdu, it.type) }
        UMTS_OTA[id]?.let { return L3.umtsRrcMessage(n, at, sim, it, pdu, null, null) }
        if (id in CS_OTA) return L3.csNasMessage(n, at, sim, pdu, CS_OTA[id])
        if (id == RLC_MAC_DOWN || id == RLC_MAC_UP) return rlcMac(n, at, sim, id == RLC_MAC_UP, pdu)
        if (id in GSM_OTA) return gsmRr(n, at, sim, id, pdu)
        return when (id) {
            710 -> L3.pc5RrcMessage(n, at, sim, "SBCCH-SL-BCH", pdu, uplink = null, pci = pci, arfcn = arfcn)
            711 -> L3.pc5RrcMessage(n, at, sim, "SBCCH-SL-BCH-V2X", pdu, uplink = null, pci = pci, arfcn = arfcn)
            1319 -> L3.pc5RrcMessage(n, at, sim, "SBCCH-SL-BCH-NR", pdu, uplink = null, pci = pci, arfcn = arfcn)
            1320 -> L3.pc5RrcMessage(n, at, sim, "SCCH-NR", pdu, uplink = null, pci = pci, arfcn = arfcn)
            810 -> L3.lppMessage(n, at, sim, pdu, uplink = null)
            811 -> L3.ulpMessage(n, at, sim, pdu, uplink = null)
            EPS_PLAIN -> {
                val esm = u8(pdu, 0) and 0x0F == 2
                val type = if (esm) u8(pdu, 2) else u8(pdu, 1)
                val up = when {
                    !esm && u8(pdu, 0) shr 4 == 12 -> true
                    esm -> if (type == ESM_STATUS) null else type in ESM_UP_TYPES
                    type in EMM_EITHER -> null
                    else -> type in EMM_UP_TYPES
                }
                L3.lteNasMessage(n, at, sim, pdu, up, esm)
            }
            EPS -> L3.lteNasMessage(n, at, sim, pdu, null, esm = false)
            NR_NAS_PLAIN, NR_SM -> {
                val sm = id == NR_SM || u8(pdu, 0) == 0x2E
                val type = if (sm) u8(pdu, 3) else u8(pdu, 2)
                val up = if (sm) (if (type == SM_STATUS) null else type in SM_UP_TYPES) else if (type == MM_STATUS) null else type in MM_UP_TYPES
                L3.nrNasMessage(n, at, sim, pdu, up, sm)
            }
            NR_NAS -> L3.nrNasMessage(n, at, sim, pdu, null, sm = false)
            else -> null
        }
    }

    // ── SIP (whole engineering message; or "IMS SIP Message", ICD record 0x2000, where it has the text) ──

    /**
     * Engineering message carrying each SIP message on a Dimensity 8400; its ICD record 0x2000 has only the first
     * line and the addresses.
     */
    const val SIP_MESSAGE = "MSG_ID_EM_IMC_SIP_INFO_IND"

    /** SIM (1, 2) and log payload from such a [message]'s [record] (0x13, whole); null without a SIP message in it. */
    fun sipMessage(message: MtkLayout.Message, record: ByteArray): Pair<Int, ByteArray>? {
        val at = message.fields["PEER_OFFSET"]?.offset ?: return null
        if (record.size <= at) return null
        var end = record.size
        while (end > at && record[end - 1].toInt() == 0) end--
        val text = record.copyOfRange(at, end)
        if (SIP_LINE.find(String(text, Charsets.ISO_8859_1))?.range?.first != 0) return null
        val way = message.int(record, "direction")?.takeIf { it in 0..1 } ?: return null
        val sim = message.int(record, "sim_slot_id")?.takeIf { it in 0..1 } ?: 0
        return sim + 1 to byteArrayOf(1, way.toByte()) + text
    }

    /** A SIP log: byte 1, direction (0 uplink, 1 downlink, as in the record), the text. */
    const val SIP = 0x9132
    const val SIP_RECORD = 0x2000

    /**
     * Request or status line with its CRLF: the message's first line (the record repeats the request line earlier
     * without one).
     */
    private val SIP_LINE = Regex("(?:SIP/2\\.0 \\d{3}[^\r\n]*|[A-Z]{3,12} [^\r\n ]+ SIP/2\\.0)\r\n")

    /**
     * Log payload from a SIP record's [body] (from its version byte); null without a message. The strings before the
     * message vary in length, so it is found by its first line; the two bytes before that are its length.
     */
    fun sipPayload(body: ByteArray): ByteArray? {
        if (body.size < 24) return null
        val text = String(body, Charsets.ISO_8859_1)
        val at = SIP_LINE.find(text)?.range?.first ?: return null
        val told = if (at >= 2) u16(body, at - 2) else 0
        val end = if (told in 16..(body.size - at)) at + told else body.size
        return byteArrayOf(1, body[1]) + com.efira.app.modem.SipText.exact(body.copyOfRange(at, end))
    }

    private fun sip(raw: QcLogRaw): L3Message? {
        if (raw.payload.size < 18 || u8(raw.payload, 0) != 1) return null
        val bytes = com.efira.app.modem.SipText.exact(raw.payload.copyOfRange(2, raw.payload.size))
        val sip = com.efira.app.modem.SipText(String(bytes, Charsets.UTF_8))
        val detail = if (sip.method == null) sip.cseqMethod else null
        return L3Message(raw.number, raw.at, raw.sim, L3Layer.SIP, u8(raw.payload, 1) == 0, null, sip.name, detail, null, null, bytes)
    }

    // ── NR paging (the modem passes the event on, not the message) ──

    /** Log code for it: the event's body, from its version byte. */
    const val NR_PAGING = 0x9133

    /** What such a message's bytes are, in place of an ASN.1 type. */
    const val PAGING_EVENT = "NR Paging Event"

    /** The value of [pagingFields]' "pagingRecordMatch" when a record named this phone. */
    const val PAGING_MATCHED = "matched"
    private val PAGED_BY = listOf("ng-5G-S-TMSI", "i-RNTI")

    private fun paging(raw: QcLogRaw): L3Message? {
        if (MtkNr.read(MtkIcdLayouts.NR_PAGING, raw.payload) == null) return null
        return L3Message(raw.number, raw.at, raw.sim, L3Layer.NR_RRC, false, "PCCH", "Paging", null, null, null, raw.payload, PAGING_EVENT)
    }

    /**
     * The event as fields: whether a paging record named this phone, by which kind of identity each that did (the
     * identities themselves are not in it), and from version 2 when the paging came.
     */
    fun pagingFields(body: ByteArray): AsnNode? {
        val r = MtkNr.read(MtkIcdLayouts.NR_PAGING, body) ?: return null
        fun number(name: String, field: String, most: Int) = r.once[field]?.takeIf { it <= most }?.let { AsnNode(name, "$it", emptyList()) }
        val matches = r.records.mapNotNull { one -> one["Paging UE Identity"]?.toInt()?.let(PAGED_BY::getOrNull) }
        return AsnNode(
            PAGING_EVENT, null,
            listOfNotNull(
                r.once["Paging Record Match"]?.let { AsnNode("pagingRecordMatch", if (it == 1L) PAGING_MATCHED else "not matched", emptyList()) },
                matches.takeIf { it.isNotEmpty() }?.let { list -> AsnNode("matchedRecords", null, list.map { AsnNode("ue-Identity", it, emptyList()) }) },
                number("systemFrameNumber", "sfn", 1023), number("subframe", "sf", 9), number("slot", "slot", 15),
            ),
        )
    }

    /**
     * The event's body with the bytes [pagingFields] reads and no other: of a paging record only its first byte is laid
     * out, so the rest of it and of the head is zeroed and what follows the records is dropped. Null for a body that is
     * not the event's.
     */
    internal fun barePaging(body: ByteArray): ByteArray? {
        val two = when (body.firstOrNull()?.toInt()) { 1 -> false; 2 -> true; else -> return null }
        val head = if (two) 8 else 4
        if (body.size < head) return null
        val size = minOf(body.size, head + 4 * (body[if (two) 7 else 2].toInt() and 0xFF))
        val out = ByteArray(size)
        body.copyInto(out, 0, 0, head)
        out[if (two) 1 else 3] = 0
        for (at in head until size step 4) out[at] = body[at]
        return out
    }

    /** Bytes a log keeps before the message itself (the OTA header). */
    fun head(raw: QcLogRaw): ByteArray = if (raw.code == OTA && raw.payload.size > OTA_HEAD) raw.payload.copyOf(OTA_HEAD) else ByteArray(0)

    /** A [head] with its PCI replaced by [code]'s result (given the message's RAT). */
    internal fun bareHead(head: ByteArray, code: (lte: Boolean, pci: Int) -> Int): ByteArray {
        if (head.size != OTA_HEAD) return head
        val pci = u16(head, 7)
        if (pci == NO_PCI) return head
        val bare = code(u16(head, 1) in LTE_OTA, pci)
        return head.copyOf().also {
            it[7] = bare.toByte()
            it[8] = (bare shr 8).toByte()
        }
    }

    /** OTA id of a [head]; null for classic trace logs, which have none. */
    fun otaId(head: ByteArray): Int? = if (head.size == OTA_HEAD) u16(head, 1) else null

    /** Decodes one of these logs into a signalling message. */
    fun log(raw: QcLogRaw): L3Message? = when (raw.code) {
        OTA -> ota(raw)
        SIP -> sip(raw)
        NR_PAGING -> paging(raw)
        in BASE until BASE + CHANNELS.size -> L3.lteRrcMessage(raw.number, raw.at, raw.sim, CHANNELS[raw.code - BASE], raw.payload, null, null)
        EMM_DOWN, EMM_UP -> L3.lteNasMessage(raw.number, raw.at, raw.sim, raw.payload, uplink = raw.code == EMM_UP, esm = false)
        ESM_DOWN, ESM_UP -> L3.lteNasMessage(raw.number, raw.at, raw.sim, raw.payload, uplink = raw.code == ESM_UP, esm = true)
        else -> null
    }
}
