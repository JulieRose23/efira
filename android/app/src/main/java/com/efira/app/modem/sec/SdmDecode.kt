package com.efira.app.modem.sec

import com.efira.app.modem.Blocked
import com.efira.app.modem.CellRole
import com.efira.app.modem.GsmRr
import com.efira.app.modem.NetworkMode
import com.efira.app.modem.RadioCell
import com.efira.app.modem.RadioSnapshot
import com.efira.app.modem.Rat
import com.efira.app.modem.Reading
import com.efira.app.modem.SimRadio
import com.efira.app.modem.SourceKind
import com.efira.app.modem.nrArfcnMhz
import com.efira.app.modem.qc.DiagCarrier
import com.efira.app.modem.qc.DiagGprs
import com.efira.app.modem.qc.DiagGsm
import com.efira.app.modem.qc.DiagNrCarrier
import com.efira.app.modem.qc.DiagStats
import com.efira.app.modem.qc.GprsTbf
import com.efira.app.modem.qc.GsmReselection
import com.efira.app.modem.qc.GsmTimeslotChannel
import com.efira.app.modem.qc.L3
import com.efira.app.modem.qc.L3Layer
import com.efira.app.modem.qc.L3Message
import com.efira.app.modem.qc.ModemLog
import com.efira.app.modem.qc.NrConnectionRnti
import com.efira.app.modem.qc.NrLayerRates
import com.efira.app.modem.qc.NrPrachSent
import com.efira.app.modem.qc.NrRachRecord
import com.efira.app.modem.qc.NrRachStep
import com.efira.app.modem.qc.QcLogRaw
import com.efira.app.modem.qc.RachAttemptEnd
import com.efira.app.modem.qc.RachConfig
import com.efira.app.modem.qc.RachTrigger
import kotlin.math.roundToInt

/**
 * Decodes a Shannon modem's diagnostic items, live or from a log.
 *
 * Layouts follow the modem's interface version 9 (Exynos 5400), checked against the phone's own telephony.
 * An item that does not fit its layout is skipped, not guessed.
 *
 * Keeps nothing itself: what a reading or packet leaves for later ones is in its stream's [SdmState].
 */
object SdmDecode {
    // Groups.
    private const val COMMON = 0x01
    private const val LTE = 0x02
    /** 2G (helper v18+): [EDGE_SCELL], [EDGE_NCELL], [EDGE_UMTS_NCELL]; GPRS/EDGE transfer items from v20. */
    private const val EDGE = 0x03
    private const val EDGE_RLC = 0x01
    private const val EDGE_QUALITY = 0x03
    private const val EDGE_CHANNEL = 0x04
    private const val EDGE_SCELL = 0x05
    private const val EDGE_NCELL = 0x06
    private const val EDGE_UMTS_NCELL = 0x07
    private const val EDGE_STATE = 0x0A
    private const val EDGE_MEASUREMENTS = 0x0B
    private const val EDGE_RLC_SECOND = 0x12

    /**
     * 3G (helper v29+), items by number ("WCDMA UL1 UMTS RF Info" is 0x10 …); units from a Tensor G5 log.
     * Transport channels, radio links, RF and HSUPA stats (0x0E, 0x0F, 0x10, 0x35) come without a SIM (radio 0), the
     * rest per SIM. Requested but not decoded: radio links (0x0F), other carriers and 2G (0x18, 0x19, 0x1D), RRC state
     * (0x20), HSDPA/HSUPA stats (0x15, 0x35), uplink power and RLC (0x29, 0x2A, 0x31).
     */
    private const val HSPA = 0x04
    private const val HSPA_TRCH = 0x0E
    private const val HSPA_RF = 0x10
    private const val HSPA_POWER_CONTROL = 0x13
    private const val HSPA_OLPC = 0x14
    private const val HSPA_CELLS = 0x17
    private const val HSPA_SERVING = 0x1B
    private const val HSPA_RESELECTION = 0x1C
    private const val HSPA_RACH = 0x28
    private const val HSPA_MM = 0x3A
    /** "URRC Network Info": uplink and downlink UARFCN of the cell RRC camps on (0: none), MCC, MNC. */
    private const val HSPA_NETWORK = 0x22

    // Common items.
    private const val BASIC_INFO = 0x00
    /** 2G, 3G and IMS signalling (SIP as text) in one item: see [commonSignalling]. */
    private const val SIGNALLING = 0x03
    private const val NR_RRC = 0x08
    private const val NR_NAS = 0x09
    /** NR "metrics" as they come (from v16 the helper forwards the random access ones one by one). */
    private const val METRICS = 0xF1
    private const val METRICS2 = 0xF2

    // LTE items.
    private const val CELL_SEARCH = 0x01
    private const val CELL_INFO = 0x02
    /** Channel quality the phone measures and reports, per carrier: SINR per antenna, CQI, rank. */
    private const val CHANNEL_QUALITY = 0x05
    /** PHY parameters of the PCell and each SCell: bandwidths, cyclic prefixes, eNB and UE antennas. */
    private const val PHY_PARAMETER = 0x06
    private const val RF = 0x10
    private const val CA_INFO = 0x19
    /** LTE downlink and uplink scheduling, per carrier. */
    private const val DOWNLINK_INFO = 0x12
    private const val UPLINK_INFO = 0x13
    /** The modem's summary of one random access attempt ("LTE L1 Random Access Attempt"). */
    private const val RACH_ATTEMPT = 0x17
    /** Random access settings the MAC applied: preambles, power ramping, supervision (timers, preambleTransMax). */
    private const val PREAMBLE_INFO = 0x35
    private const val POWER_RAMPING = 0x36
    private const val RA_SUPERVISION = 0x37
    private const val MSG3_HARQ = 0x38
    /** RLC and PDCP bytes per bearer, once per window (helper v21+). */
    private const val RLC_STATISTICS = 0x4B
    private const val PDCP_STATISTICS = 0x4C
    private const val SERVING_CELL = 0x50
    private const val RRC_OTA = 0x52
    /** An LTE RRC message too long for one 0x52 packet (the UE Capability Information), joined by the helper. */
    private const val RRC_OTA_LONG = 0x54
    /** RRC random access messages: preamble sent (0) and response (1). */
    private const val RACH_MSG = 0x55
    private const val NAS_EMM = 0x5A
    private const val NAS_ESM = 0x5F

    /** The modem's "metrics" (common 0xF1), stored by the helper under this group and the metric number. */
    private const val METRIC = 0x81
    private const val NR_BEST_CELL = 31
    private const val NR_NEIGHBOURS = 32
    /** NR cells measured on non-serving frequencies (same records as 32). */
    private const val NR_OTHER_NEIGHBOURS = 33
    /** Measured SCells: the SCG's in NSA, the MCG's in SA; never the PCell or PSCell. */
    private const val NR_SCG = 35
    /** NR serving cells as configured by RRC, primary first: the SCG in NSA, the MCG in SA. */
    private const val NR_SCG_RRC = 43
    /** NR primary cell configuration (the MCG's, SA): bandwidths, subcarrier spacing, carrier channels. */
    private const val NR_CONFIG = 44
    /** The same for the SCG's PSCell in NSA (44 is not refreshed then and keeps the SA values). */
    private const val NR_SCG_CONFIG = 55
    private const val NR_RACH = 20
    /** PRACH as sent: configuration index, power (no SIM). */
    private const val NR_PRACH = 12
    /** NR throughput counted by the modem, once a second: MAC, RLC, PDCP. */
    private const val NR_MAC = 13
    private const val NR_RLC = 14
    private const val NR_PDCP = 15

    /** Metrics of common 0xF2, stored the same way under this group. */
    private const val METRIC2 = 0x82
    private const val NR_DOWNLINK = 28
    /** C-RNTI of the NR connection. */
    private const val NR_CRNTI = 62
    /** NR RRC state, sent on change. */
    private const val NR_RRC_STATE = 52
    /** SCell configurations, sent on change: 40 for the MCG (SA), 42 for the SCG (NSA). */
    private const val NR_SCELL_CONFIG = 40
    /**
     * Interfaces older than 9.00 number these differently (seen on an Exynos 2200, interface 7.00; helper v33+ stores
     * them): the serving cell list is 0xF1 42 (43 is the primary cell's configuration there, [primaryConfigAt43]),
     * NR RRC state is 0xF2 47, an SCell's configuration 0xF2 173.
     */
    private const val NR_SERVING_OLDER = 42
    private const val NR_RRC_STATE_OLDER = 47
    private const val NR_SCELL_CONFIG_OLDER = 173
    private const val NR_SCG_SCELL_CONFIG = 42

    /**
     * 0xF2 28 comes per cell (byte 7 is the serving cell index, 0 = primary): the helper stores the primary cell's
     * under [METRIC2] and an SCell's under this group and its index (helper v11+).
     */
    private const val SCELL_DOWNLINK = 0x84

    /**
     * Byte of 0xF2 28 holding the SIM slot (from 0) of the NR connection it counts. The modem sends NR PHY metrics
     * without a SIM (radio 0), so only this byte tells the SIMs apart (checked with two SIMs on an Exynos 5400).
     */
    private const val NR_DOWNLINK_SIM = 6

    /** The helper's own items: NR scheduler slot records summed over a second, downlink and uplink. */
    private const val SCHEDULED = 0x83
    private const val NR_SCHEDULED_DOWN = 1
    private const val NR_SCHEDULED_UP = 2
    /** A call's RTP per second (no SIM): received, sent. */
    private const val RTP_DOWN = 3
    private const val RTP_UP = 4
    /** RTP's fixed header, bytes (RFC 3550 5.1). */
    private const val RTP_HEADER = 12
    /** LTE downlink transport blocks by modulation, per carrier, per second. */
    private const val LTE_MODS = 5
    /** LTE 0x75: the modem's own count of a call's received RTP (helper v24+). */
    private const val RTP_STAT_RX = 0x75
    /** LTE downlink 0x12 summed per carrier over a second: blocks, resource blocks, MCS (helper v23+). */
    private const val LTE_DOWN_SECOND = 7
    /** NR uplink transmit power by channel (PUSCH, PUCCH, SRS), per second (helper v14+). */
    private const val NR_POWER = 6
    /** Helper v26: NR downlink slot records summed by carrier (PHY index). */
    private const val NR_SCHEDULED_CARRIERS = 8
    /** Helper v27: CSI-RS SINR (0xF1 10) summed by the number of chains that measured it. */
    private const val NR_CSI_SINR = 9
    /** Helper v31: NR uplink slot records (0xF1 3, 11) and power by channel (0xF1 1), summed by carrier. */
    private const val NR_SCHEDULED_UP_CARRIERS = 10
    /** Helper v35: LTE uplink 0x13 summed per carrier over a second: grants, RBs, MCS, BLER, modulations, power. */
    private const val LTE_UP_SECOND = 11

    /** A periodic item older than this is stale (the modem repeats them every ~200 ms). */
    private const val FRESH_MS = 4_000

    /**
     * Not from the helper: the second-to-last report of metrics 13 and 14, which [ShannonSource] stores under this
     * group and the metric number, aged with that report. [nrCounted] needs it.
     */
    private const val LAST_METRIC = 0x91

    /** Key the app stores the second-to-last report of item [key] under ([LAST_METRIC]); null if not stored. */
    internal fun lastKey(key: Int): Int? =
        if (key shr 8 == METRIC && (key and 0xFF).let { it == NR_MAC || it == NR_RLC }) SdmRaw.key(LAST_METRIC, key and 0xFF) else null

    /**
     * A round of the helper's items as the pages read it. [state]: the stream's decoder state, updated by this round; a
     * past moment read again gets a copy ([SdmState.copy]).
     */
    fun reading(raw: SdmRaw, state: SdmState): Reading {
        val sims = raw.sims.mapNotNull { sim(it, raw.icd, raw.at, state) }
        if (sims.isEmpty()) return Reading.Stopped(Blocked.NO_SIM)
        return Reading.Cells(RadioSnapshot(SourceKind.SHANNON, raw.at, sims), sdm = raw)
    }

    /**
     * A signalling packet from the helper (code from [SdmRaw.signalCode]) as a signalling message, with the item's
     * first bytes and the modem's timestamp attached for its header ([header] lays it out). [state]: the stream's.
     */
    fun log(raw: QcLogRaw, state: SdmState): ModemLog? {
        val log = read(raw, state)
        return if (log is L3Message) log.from(raw.code, raw.payload.copyOfRange(0, minOf(raw.payload.size, HEAD)), raw.tick) else log
    }

    /** The SDM header's time counts 1/32768 s. */
    private const val TICKS_A_SECOND = 32768.0

    /** Longest item header (RRC with its fragments and message id). */
    private const val HEAD = 7

    /**
     * The bytes before a signalling item's message of [length], keeping only what decoding needs (channel, direction,
     * length, a 2G block's MAC header); null for an item not known to have such a header.
     */
    internal fun bareHead(raw: QcLogRaw, layer: L3Layer, length: Int): ByteArray? {
        val p = raw.payload
        val low = length.toByte()
        val high = (length shr 8).toByte()
        return when (raw.code) {
            SdmRaw.signalCode(LTE, RRC_OTA) -> byteArrayOf(p[0], p[1], low, high)
            SdmRaw.signalCode(LTE, RRC_OTA_LONG), SdmRaw.signalCode(COMMON, NR_RRC) -> byteArrayOf(p[0], p[1], 0, p[3], p[4], low, high)
            SdmRaw.signalCode(LTE, NAS_EMM), SdmRaw.signalCode(LTE, NAS_ESM) -> byteArrayOf(p[0], low, high, 0)
            SdmRaw.signalCode(COMMON, NR_NAS) -> byteArrayOf(p[0], low, high, 0, 0)
            SdmRaw.signalCode(COMMON, SIGNALLING) -> {
                // A 2G block's own header lies between.
                val before = if (layer == L3Layer.GSM_RMAC) Bytes(p).u16(3) - length else 0
                if (before !in 0..3 || 5 + before > p.size) return null
                val told = length + before
                byteArrayOf(p[0], p[1], p[2], told.toByte(), (told shr 8).toByte()) + p.copyOfRange(5, 5 + before)
            }
            else -> null
        }
    }

    /**
     * A signalling item's header above the message (direction, channel), from the item's own bytes before it. First
     * "TickTime": the modem's time of the packet in seconds, three decimals (the SDM header's u32 "Raw Tick" / 32768);
     * logs from helpers before v34 have none.
     */
    internal fun header(message: L3Message, head: ByteArray): com.efira.app.modem.asn1.AsnNode? {
        val group = (message.log - 0x6000) shr 8
        val command = message.log and 0xFF
        val p = Bytes(head)
        fun field(name: String, value: Any) = com.efira.app.modem.qc.MessageHeaders.field(name, value)
        fun channel(number: Int) = field("Channel", "$number (${message.channel ?: "?"})")
        val way = com.efira.app.modem.qc.MessageHeaders.direction(message)
        val tick = message.tick?.let { field("TickTime", String.format(java.util.Locale.ROOT, "%.3f", it / TICKS_A_SECOND)) }
        val (title, fields) = when {
            group == LTE && command == RRC_OTA && head.size >= 4 -> "Shannon LTE RRC OTA Packet" to listOfNotNull(way, channel(p.u8(0)), field("Length", p.u16(2)))
            group == LTE && command == RRC_OTA_LONG && head.size >= 7 ->
                "Shannon LTE RRC OTA Packet" to listOfNotNull(way, channel(p.u8(3)), field("Message ID", p.u8(2)), field("Length", p.u16(5)))
            group == LTE && command == NAS_EMM && head.size >= 3 -> "Shannon LTE NAS EMM Message" to listOfNotNull(way, field("Length", p.u16(1)))
            group == LTE && command == NAS_ESM && head.size >= 3 -> "Shannon LTE NAS ESM Message" to listOfNotNull(way, field("Length", p.u16(1)))
            group == COMMON && command == NR_RRC && head.size >= 7 ->
                "Shannon NR RRC OTA Packet" to listOfNotNull(way, channel(p.u8(3)), field("Message ID", p.u8(2)), field("Length", p.u16(5)))
            group == COMMON && command == NR_NAS && head.size >= 3 -> "Shannon NR NAS Message" to listOfNotNull(way, field("Length", p.u16(1)))
            group == COMMON && command == SIGNALLING && head.size >= 5 ->
                "Shannon Common Signaling" to listOfNotNull(field("Channel", "0x%02x".format(p.u8(0))), way, field("Length", p.u16(3)))
            else -> return null
        }
        return com.efira.app.modem.asn1.AsnNode(title, null, listOfNotNull(tick) + fields)
    }

    private fun read(raw: QcLogRaw, state: SdmState): ModemLog? {
        val group = (raw.code - 0x6000) shr 8
        val command = raw.code and 0xFF
        val p = Bytes(raw.payload)
        return when {
            group == LTE && command == RRC_OTA -> {
                // Channel, direction (0 down, 1 up), length, the RRC PDU.
                val length = p.u16(2)
                if (length == 0 || 4 + length > raw.payload.size) return null
                val down = p.u8(1) == 0
                val channel = if (down) LTE_DOWN[p.u8(0)] else LTE_UP[p.u8(0)]
                L3.lteRrcMessage(raw.number, raw.at, raw.sim, channel, raw.payload.copyOfRange(4, 4 + length), null, null)
            }
            group == LTE && command == RRC_OTA_LONG -> {
                // Like NR: fragment count (joined by the helper, so 1), fragment, message id, channel, direction (0
                // down, 1 up), length, RRC PDU. Under 7 bytes: an older modem's RRC version, not a message.
                if (raw.payload.size < 7 || p.u8(0) != 1) return null
                val length = p.u16(5)
                if (length == 0 || 7 + length > raw.payload.size) return null
                val channel = if (p.u8(4) == 0) LTE_DOWN[p.u8(3)] else LTE_UP[p.u8(3)]
                L3.lteRrcMessage(raw.number, raw.at, raw.sim, channel, raw.payload.copyOfRange(7, 7 + length), null, null)
            }
            group == LTE && (command == NAS_EMM || command == NAS_ESM) -> {
                // Direction (1 up, 2 down), length, a byte, the NAS message as sent over the air.
                val length = p.u16(1)
                if (length < 2 || 4 + length > raw.payload.size) return null
                L3.lteNasMessage(raw.number, raw.at, raw.sim, raw.payload.copyOfRange(4, 4 + length), uplink = p.u8(0) == 1, esm = command == NAS_ESM)
            }
            group == COMMON && command == NR_RRC -> {
                // Fragments (joined by the helper), fragment, message id, channel, direction (0 down, 1 up), length.
                val length = p.u16(5)
                if (length == 0 || 7 + length > raw.payload.size) return null
                val down = p.u8(4) == 0
                val type = p.u8(3)
                val channel = if (down) NR_DOWN[type] else NR_UP[type]
                L3.nrRrcMessage(raw.number, raw.at, raw.sim, channel, raw.payload.copyOfRange(7, 7 + length), null, null, unknown = "NR RRC $type")
            }
            group == LTE && command == RACH_MSG -> rachMessage(raw, p, state)
            group == LTE && command == RACH_ATTEMPT -> rachAttempt(raw, p, state)
            group == COMMON && command == METRICS && raw.payload.size >= 4 -> when (p.u32(0)) {
                NR_RACH -> nrRachRecord(raw, p)
                NR_PRACH -> nrPrachSent(raw, p)
                else -> null
            }
            group == COMMON && command == METRICS2 && raw.payload.size >= 4 && p.u32(0) == NR_CRNTI -> nrConnectionRnti(raw, p)
            group == COMMON && command == SIGNALLING -> commonSignalling(raw, p, state)
            group == COMMON && command == NR_NAS -> {
                // Direction, length, two bytes, the 5G NAS message.
                val length = p.u16(1)
                if (length < 3 || 5 + length > raw.payload.size) return null
                L3.nrNasMessage(raw.number, raw.at, raw.sim, raw.payload.copyOfRange(5, 5 + length), uplink = p.u8(0) == 1, sm = false)
            }
            else -> null
        }
    }

    // ── Common signalling (common 0x03): 2G, 3G and the IMS ───────────────

    /**
     * Signalling of everything but LTE and NR, in one item: kind, a kind-specific byte, direction (1 uplink,
     * 2 downlink), length (u16), message. Kinds: 0x01 2G/3G NAS, 0x20 GSM RR, 0x21 GPRS RLC/MAC, 0x30 3G RRC,
     * 0x40 IMS SIP. The 2G and 3G kinds were checked only on sample captures, not on a phone.
     */
    private fun commonSignalling(raw: QcLogRaw, p: Bytes, state: SdmState): ModemLog? {
        if (raw.payload.size < 7) return null
        val kind = p.u8(0)
        val uplink = p.u8(2) == 1
        if (kind == KIND_SIP) return sip(raw, uplink)
        val length = p.u16(3)
        if (length < 1 || 5 + length > raw.payload.size) return null
        val body = raw.payload.copyOfRange(5, 5 + length)
        return when (kind) {
            KIND_NAS -> L3.csNasMessage(raw.number, raw.at, raw.sim, body, uplink)
            KIND_GSM_RR -> gsmRr(raw, body, uplink, state)
            KIND_GPRS_MAC -> gprsMac(raw, body, uplink)
            KIND_UMTS_RRC -> {
                val channel = when (p.u8(1)) {
                    0x30 -> if (uplink) "UL-CCCH" else "DL-CCCH"
                    0x31 -> if (uplink) "UL-DCCH" else "DL-DCCH"
                    UMTS_BCH -> "BCCH-BCH"
                    0x34 -> "PCCH"
                    else -> return null
                }
                L3.umtsRrcMessage(raw.number, raw.at, raw.sim, channel, body, null, null)
            }
            else -> null
        }
    }

    /** The BCH block (BCCH-BCH PDU) a signalling packet carries, null for any other ([UmtsBroadcast] reads it). */
    fun umtsBroadcastBlock(raw: QcLogRaw): ByteArray? {
        val p = raw.payload
        if (raw.code != SdmRaw.signalCode(COMMON, SIGNALLING) || p.size < 6 || p[0].toInt() and 0xFF != KIND_UMTS_RRC || p[1].toInt() and 0xFF != UMTS_BCH) return null
        val length = Bytes(p).u16(3)
        return if (length < 1 || 5 + length > p.size) null else p.copyOfRange(5, 5 + length)
    }

    /** 3G RRC channel byte of the BCH (BCCH-BCH). */
    private const val UMTS_BCH = 0x32

    private const val KIND_NAS = 0x01
    private const val KIND_GSM_RR = 0x20
    private const val KIND_GPRS_MAC = 0x21
    private const val KIND_UMTS_RRC = 0x30
    private const val KIND_SIP = 0x40

    /**
     * An RR message comes as framed: from RR's protocol discriminator (dedicated channel), after an L2 pseudo length
     * (broadcast and common channels, told apart here by the message), or with SACCH's short header (TS 44.018
     * §10.4.2, a few messages). Bytes are kept as Qualcomm's log has them, so the same readers apply.
     */
    private fun gsmRr(raw: QcLogRaw, body: ByteArray, uplink: Boolean, state: SdmState): ModemLog? {
        if (body.size < 2) return null
        val first = body[0].toInt() and 0xFF
        val second = body[1].toInt() and 0xFF
        val (channel, name) = when {
            first == 0x06 -> null to (L3.GSM_RR[second] ?: "RR message 0x%02X".format(second))
            first and 3 == 1 && second == 0x06 && body.size > 2 -> {
                val type = body[2].toInt() and 0xFF
                val name = L3.GSM_RR[type] ?: "RR message 0x%02X".format(type)
                if (type == GsmRr.SI3) GsmRr.si3(body, 3)?.let { heardSi3(it.lac, it.cellId, state) }
                (if (name.startsWith("System Information")) "BCCH" else "CCCH") to name
            }
            first and 0x80 == 0 -> "SACCH" to (GSM_RR_SHORT[(first shr 2) and 0x1F] ?: return null)
            else -> return null
        }
        return L3Message(raw.number, raw.at, raw.sim, L3Layer.GSM_RR, uplink, channel, name, null, null, null, body)
    }

    private val GSM_RR_SHORT = mapOf(0x00 to "System Information Type 10", 0x04 to "Enhanced Measurement Report", 0x05 to "Measurement Information")

    /**
     * An RLC/MAC control block with its MAC header (plus, downlink with payload type 2, the segmentation octets); the
     * message follows, its type in the first six bits. Kept from the message on, as in Qualcomm's log.
     */
    private fun gprsMac(raw: QcLogRaw, body: ByteArray, uplink: Boolean): ModemLog? {
        var start = 1
        if (!uplink && (body[0].toInt() and 0xC0) == 0x80) start = if (body.size > 1 && body[1].toInt() and 1 == 1) 3 else 2
        if (body.size <= start) return null
        val type = (body[start].toInt() and 0xFF) shr 2
        val name = (if (uplink) L3.GPRS_UL else L3.GPRS_DL)[type] ?: (if (uplink) "Unknown UL RLC/MAC Message" else "Unknown DL RLC/MAC Message")
        return L3Message(raw.number, raw.at, raw.sim, L3Layer.GSM_RMAC, uplink, null, name, null, null, null, body.copyOfRange(start, body.size))
    }

    /**
     * SIP: after the item's five bytes (the kind byte is 0x40 for a request, 0x41 for a response), the method or
     * status class code and a byte, then the message as text. Direction byte, seen on an Exynos 5400 (Vodafone.de): 1
     * for the phone's REGISTER, SUBSCRIBE and NOTIFY responses, 2 for the network's NOTIFY and its responses.
     */
    private fun sip(raw: QcLogRaw, uplink: Boolean): ModemLog? {
        if (raw.payload.size < 8) return null
        val bytes = com.efira.app.modem.SipText.exact(raw.payload.copyOfRange(7, raw.payload.size))
        val text = String(bytes, Charsets.UTF_8)
        if (text.isBlank()) return null
        val sip = com.efira.app.modem.SipText(text)
        if (!sip.firstLine.startsWith("SIP/") && !sip.firstLine.endsWith(" SIP/2.0")) return null
        val detail = if (sip.method == null) sip.cseqMethod else null
        return L3Message(raw.number, raw.at, raw.sim, L3Layer.SIP, uplink, null, sip.name, detail, null, null, bytes)
    }

    // ── NR random access cell ─────────────────────────────────────────────

    /**
     * The NR timing advance [ta] of the access whose record came at [rachAt], or null once the primary cell ([pci] on
     * [arfcn]) is no longer the one it was made on, so a stale TA does not outlive the cell. The record names no cell:
     * an access takes the primary cell of the first round [ACCESS_CELL_MS] after it (a handover's target is primary
     * by then), and until then [ta] passes through. An access first seen long after it came (a log opened midway, the
     * app just started) takes the cell of that round. Known accesses are in the stream's [state].
     */
    internal fun nrTaOfCell(slot: Int, rachAt: Long, now: Long, pci: Int?, arfcn: Int?, ta: Int, state: SdmState): Int? {
        if (pci == null || arfcn == null) return null
        synchronized(state) {
            val known = state.accessCells.getOrPut(slot) { ArrayDeque() }
            known.firstOrNull { kotlin.math.abs(it.at - rachAt) <= SAME_ACCESS_MS }?.let { cell ->
                return ta.takeIf { cell.pci == pci && cell.arfcn == arfcn }
            }
            if (now - rachAt < ACCESS_CELL_MS) return ta
            known.addLast(SdmState.AccessCell(rachAt, arfcn, pci))
            while (known.size > ACCESS_CELLS) known.removeFirst()
            return ta
        }
    }

    /** Delay after an access at which its primary cell is taken as the access's, ms. */
    private const val ACCESS_CELL_MS = 1_500L
    /** Arrival times (round time minus item age) within this of each other mean the same access, ms. */
    private const val SAME_ACCESS_MS = 500L
    /** Accesses kept per SIM. */
    private const val ACCESS_CELLS = 16

    // ── Random access (LTE 0x55, 0x17; settings 0x35–0x38) ─────────────────

    /** The SIM's random-access state in the stream's [state]; call under its lock. */
    private fun rachState(sim: Int, state: SdmState): SdmState.RachState = state.rachStates.getOrPut(sim) { SdmState.RachState() }

    /**
     * Settings the MAC applied at the last connection: 0x35 numberOfRA-Preambles and sizeOfRA-PreamblesGroupA (u16
     * each), 0x36 powerRampingStep (dB) and preambleInitialReceivedTargetPower (i8, dBm), 0x37 preambleTransMax,
     * ra-ResponseWindowSize (subframes) and mac-ContentionResolutionTimer (ms), 0x38 maxHARQ-Msg3Tx. Kept in [state]
     * for the SIM's next random access.
     */
    private fun rachSettings(sim: Int, preambles: Bytes?, ramping: Bytes?, supervision: Bytes?, harq: Bytes?, pathloss: Double?, state: SdmState) {
        synchronized(state) {
            val rach = rachState(sim, state)
            if (pathloss != null) rach.pathloss = pathloss
            // The helper drops trailing zeros ("30 00 18 00" comes as three bytes): missing bytes read as zero.
            if (preambles == null || ramping == null || supervision == null || preambles.size == 0 || ramping.size == 0 || supervision.size == 0) return
            rach.preambles = preambles.u16(0)
            rach.config = RachConfig(
                targetPower = ramping.u8(1).toByte().toInt(), rampingStep = ramping.u8(0),
                groupASize = preambles.u16(2), preambles = preambles.u16(0),
                maxPreambles = supervision.u8(0), contentionTimerMs = supervision.u8(2),
                groupAMessageBytes = null, maxPower = null, msg3Offset = null, prachConfigIndex = null, zeroCorrelationZone = null,
                rootSequence = null, frequencyOffset = null, highSpeed = null,
                maxMsg3Transmissions = harq?.u8(0) ?: 0, responseWindow = supervision.u8(1),
            )
        }
    }

    /**
     * 0x55: kind (0 preamble sent, 1 response), cause, preamble group, preamble (a response also has the timing advance
     * at 7 and the temporary C-RNTI at 11). Cause codes, matched against the modem's 0x15, follow Qualcomm's: 1
     * connection request, 2 handover, 5 uplink data, 7 downlink data. The response's values repeat in 0x17, which
     * closes the attempt, so only the preamble record is used.
     */
    private fun rachMessage(raw: QcLogRaw, p: Bytes, state: SdmState): ModemLog? {
        if (raw.payload.size < 4 || p.u8(0) != 0) return null
        val preamble = p.u8(3)
        val (config, pathloss, preambles) = synchronized(state) {
            val rach = rachState(raw.sim, state)
            rach.preamble = preamble
            Triple(rach.config, rach.pathloss, rach.preambles)
        }
        return RachTrigger(
            raw.number, raw.at, raw.sim, reason = RACH_CAUSES[p.u8(1)],
            // A dedicated preamble (past the cell's random ones) is assigned by the network: no contention.
            contention = preambles?.let { preamble < it }, pathLoss = pathloss?.roundToInt(), config = config,
        )
    }

    /**
     * 0x17, the attempt: EARFCN (u32), PCI (u16), RA-RNTI, a byte, preamble count, transmit power (i8, dBm), three
     * bytes, temporary C-RNTI (u16), timing advance, a byte, result (1 success).
     */
    private fun rachAttempt(raw: QcLogRaw, p: Bytes, state: SdmState): ModemLog? {
        if (raw.payload.size < 19) return null
        // The settings arrive during connection setup, after the trigger: the attempt picks them up if present.
        val (preamble, config, pathloss) = synchronized(state) { rachState(raw.sim, state).let { Triple(it.preamble, it.config, it.pathloss) } }
        val preambles = config?.preambles
        val initial = config?.targetPower?.let { target -> pathloss?.let { (target + it).roundToInt() } }
        return RachAttemptEnd(
            raw.number, raw.at, raw.sim, counter = p.u8(8).takeIf { it > 0 }, result = if (p.u8(18) == 1) 0 else null,
            contention = if (preamble != null && preambles != null) preamble < preambles else null, preamble = preamble, targetPower = null, backoffMs = null,
            temporaryRnti = p.u16(14).takeIf { it != 0 }, timingAdvance = p.u8(16), grant = null, grantBytes = null, uplinkEarfcn = null,
            txPower = initial, actualTxPower = p.u8(9).toByte().toInt(), raRnti = p.u8(6), config = config, pathLoss = pathloss?.roundToInt(),
            earfcn = p.u32(0).takeIf { it in 1..262_143 }, pci = p.u16(4).takeIf { it in 0..503 },
        )
    }

    private val RACH_CAUSES = mapOf(1 to 0, 2 to 4, 5 to 2, 7 to 3)

    // ── NR random access (0xF1 20 and 12, 0xF2 62) ────────────────────────

    /**
     * 0xF1 20, one record per step of an attempt: metric number, a word (1), attempt number within the access,
     * preamble, SSB, SSB RSRP (dBm), a word, the RAR's timing advance, a word that is non-zero once the RAR came (both
     * 0 before), step: 0 preamble sent, 2 no response, 7 RAR, 8 contention resolved, 1 success, 6 given up.
     */
    fun nrRachRecord(raw: QcLogRaw, p: Bytes): ModemLog? {
        // Trailing zeros may be dropped (a step 0 record ends early): missing bytes read as zero.
        if (raw.payload.size < 24) return null
        val step = NR_RACH_STEPS[p.u8(36)] ?: return null
        val answered = p.u32(32) != 0
        return NrRachRecord(
            raw.number, raw.at, raw.sim, step, counter = p.u32(8).takeIf { it in 1..255 }, preamble = p.u32(12).takeIf { it in 0..63 },
            ssb = p.u32(16).takeIf { it in 0..63 }, ssbRsrp = p.u32(20).takeIf { it in -156..-31 },
            timingAdvance = p.u32(28).takeIf { answered && it in 0..3846 },
        )
    }

    private val NR_RACH_STEPS = mapOf(
        0 to NrRachStep.MSG1, 2 to NrRachStep.NO_RESPONSE, 7 to NrRachStep.RESPONSE, 8 to NrRachStep.RESOLVED, 1 to NrRachStep.SUCCESS,
        6 to NrRachStep.FAILURE,
    )

    /**
     * 0xF1 12, one record per preamble sent (no SIM): metric number, slot (u32), attempt number × 64 + preamble (u16),
     * a word, PRACH configuration index (byte), three bytes, eight bytes, eight bytes, then power + 100 dB and power,
     * in 0.1 dBm (u16 each). The power tracks SSB RSRP dB for dB, as path loss compensation implies.
     */
    fun nrPrachSent(raw: QcLogRaw, p: Bytes): ModemLog? {
        if (raw.payload.size < 32) return null
        return NrPrachSent(
            raw.number, raw.at, raw.sim, configIndex = p.u8(12), powerTenths = p.s16(30).takeIf { it in -500..400 },
            counter = (p.u16(8) shr 6).takeIf { it > 0 }, preamble = p.u16(8) and 63,
        )
    }

    /** 0xF2 62: metric number, whether the connection has a C-RNTI (byte), C-RNTI (u16); sent on setup and release. */
    fun nrConnectionRnti(raw: QcLogRaw, p: Bytes): ModemLog? {
        if (raw.payload.size < 5) return null
        val rnti = if (p.u8(4) == 1) p.u16(5).takeIf { it in 1..0xFFEF } else null
        return NrConnectionRnti(raw.number, raw.at, raw.sim, rnti)
    }

    // ── The PCell's and SCells' PHY parameters (0x06) ─────────────────────

    /**
     * 0x06: the PCell's DL bandwidth (code), DL prefix (0 normal), eNB antennas as a code (1 two, 2 four), UE receive
     * antennas (u32 each), PCI (u16), UL bandwidth and UL prefix (u32 each, prefix 0 normal, 1 extended); the SCell
     * count (u32 at 26), then 26 bytes per SCell: DL bandwidth, prefix, eNB antennas as a count, UE antennas, PCI, UL
     * bandwidth and prefix (0xFFFFFFFF when the SCell has no uplink).
     *
     * The UE count is the receive antennas in use right now (1, 2 or 4; fewer under light load). Per-antenna RSRP
     * (0x01) and SINR (0x05) mostly cover only two, so they do not give the count.
     */
    class PhyParams(val pci: Int, val enbAntennas: Int?, val rxAntennas: Int?, val normalPrefix: Boolean, val ulExtendedPrefix: Boolean?)

    fun phyParameters(p: Bytes): List<PhyParams> {
        if (p.size < 20) return emptyList()
        val pcell = PhyParams(p.u16(16), when (p.u32(8)) { 1 -> 2; 2 -> 4; 3 -> 8; else -> null }, p.u32(12).takeIf { it in 1..8 }, p.u32(4) == 0, ulPrefix(p.u32(22)))
        val count = p.u32(26).coerceIn(0, 7)
        return listOf(pcell) + (0 until count).map { index ->
            val at = 30 + index * 26
            PhyParams(p.u16(at + 16), p.u32(at + 8).takeIf { it in 1..8 }, p.u32(at + 12).takeIf { it in 1..8 }, p.u32(at + 4) == 0, ulPrefix(p.u32(at + 22)))
        }
    }

    /**
     * eNB transmit antennas of a carrier: 0x06's [enb] (the PCell's from its code, an SCell's count); where it gives
     * none (PCell code 0), one if the carrier runs TM1, a single antenna port by definition (TS 36.213 7.1). The code
     * is Qualcomm's (0 = one antenna, else 1 << code), but 0 alone does not mean one: it also comes with TM2–4, which
     * need two or more.
     */
    internal fun lteTxAntennas(enb: Int?, transmissionMode: Int?): Int? = enb ?: 1.takeIf { transmissionMode == 1 }

    /** UL prefix code: true for extended; null for none (an SCell without uplink). */
    private fun ulPrefix(code: Int): Boolean? = when (code) {
        0 -> false
        1 -> true
        else -> null
    }

    // ── VoLTE RTP and LTE downlink modulation (helper sums) ───────────────

    /**
     * The helper's per-direction RTP sum (layout as in efira-sdmd.c): span, packets, bytes, lost, SSRC, last packet's
     * size and payload type, jitter (µs), clock (Hz), packets and lost since the stream began, last speech packet's size
     * (v40, 0 before), and the voice bearer's last counted window (v41): PDUs, PDCP bytes, the RTP packets' bytes. The modem's sizes are whole RTP packets: silence descriptors of AMR-WB come as 19 bytes, 7 of
     * payload. Its fixed header is taken off each, CSRCs and extensions not counted (the first byte is not kept).
     */
    private fun rtp(p: Bytes): com.efira.app.modem.RtpStream? {
        if (p.size < 4) return null
        val packets = p.u32(4)
        val last = p.u32(20)
        val pdus = p.u32(48)
        return com.efira.app.modem.RtpStream(
            spanMs = p.u32(0), packets = packets, bytes = maxOf(0, p.u32(8) - RTP_HEADER * packets), lost = p.u32(12),
            ssrc = p.u32(16).toLong() and 0xFFFFFFFFL, payloadBytes = maxOf(0, last - RTP_HEADER), payloadType = p.u32(24),
            jitterMs = p.u32(28) / 1000.0, clockHz = p.u32(32), total = p.u32(36).toLong() and 0xFFFFFFFFL,
            totalLost = p.u32(40).toLong() and 0xFFFFFFFFL,
            speechBytes = (p.u32(44).takeIf { it > 0 } ?: last).let { it - RTP_HEADER }.takeIf { it > 0 },
            headerBytes = if (pdus > 0) (p.u32(52) - p.u32(56)).toDouble() / pdus + RTP_HEADER else null,
        )
    }

    /**
     * LTE 0x75, the modem's count of a call's received RTP ("RX RTP Stat Info", ten u32: duration, packets, bytes,
     * lost, dropped, late, mean and max jitter, max delta, mean packet size). Only dropped and late are used: the
     * jitter and delta units are unknown (not yet seen in a call).
     */
    private fun withModemStats(stream: com.efira.app.modem.RtpStream, p: Bytes): com.efira.app.modem.RtpStream =
        stream.copy(modemDropped = p.u32(16).toLong() and 0xFFFFFFFFL, modemLate = p.u32(20).toLong() and 0xFFFFFFFFL)

    /** A carrier's blocks by QPSK … 1024QAM over the helper's window; null if it saw none for that carrier. */
    private fun lteMods(p: Bytes, index: Int): List<Long>? =
        List(5) { p.u32(4 + 4 * (index * 5 + it)).toLong() and 0xFFFFFFFFL }.takeIf { counts -> counts.any { it > 0 } }

    private val LTE_DOWN = mapOf(0 to "DL-CCCH", 1 to "PCCH", 2 to "BCCH-BCH", 3 to "BCCH-DL-SCH", 4 to "DL-DCCH")
    private val LTE_UP = mapOf(0 to "UL-CCCH", 4 to "UL-DCCH")
    private val NR_DOWN = LTE_DOWN
    private val NR_UP = LTE_UP

    // ── One SIM's reading ─────────────────────────────────────────────────

    private fun sim(raw: SdmSimRaw, icd: Int, at: Long, state: SdmState): SimRadio? {
        fun item(group: Int, command: Int, fresh: Boolean = true): Bytes? =
            raw.items[SdmRaw.key(group, command)]?.takeIf { !fresh || it.ageMs <= FRESH_MS }?.let { Bytes(it.bytes) }

        val basic = item(COMMON, BASIC_INFO)
        val rat = basic?.u8(0)
        // 2G: its own items (leftover LTE items are not the current cells).
        if (rat == RAT_GSM || rat == RAT_GPRS) return gsm(raw, packet = rat == RAT_GPRS, state) { command, fresh -> item(EDGE, command, fresh) }
        // 3G likewise.
        if (rat == RAT_WCDMA || rat == RAT_HSDPA) {
            // This RF item layout is from interface version 5 on; earlier ones had no PSC.
            val rf = item(HSPA, HSPA_RF)?.takeIf { rfWithPsc(icd) }
            val carrier = umtsCarrier(raw.items, icd)
            // The receiver's own items (radio 0) belong to this SIM while the RF item names its carrier.
            val shared = rf != null && rf.u16(0) == carrier
            return wcdma(raw, carrier, umtsConnected(raw.items), rf, item(HSPA, HSPA_NETWORK, fresh = false),
                raw.items[umtsHeardKey]?.let { Bytes(it.bytes) }, { command, fresh -> item(HSPA, command, fresh) }, shared)
        }
        fun report(group: Int, command: Int): SdmItem? = raw.items[SdmRaw.key(group, command)]?.takeIf { it.ageMs <= FRESH_MS }
        // An older interface stores 13's cells differently ([macCellsApart]): converted to the newer layout here and
        // read as such. It lists no primary cell among them, in NSA either.
        val macApart = listOfNotNull(report(METRIC, NR_MAC), report(LAST_METRIC, NR_MAC)).any { macCellsApart(icd, Bytes(it.bytes)) }
        fun flagged(item: SdmItem?): SdmItem? = if (macApart && item != null) SdmItem(item.ageMs, macAsFlagged(Bytes(item.bytes))) else item
        val nsa = rat != RAT_NR_SA
        val counted = flagged(report(METRIC, NR_MAC))?.let { mac ->
            nrCounted(mac, report(METRIC, NR_RLC), report(METRIC, NR_PDCP), flagged(report(LAST_METRIC, NR_MAC)), report(LAST_METRIC, NR_RLC), nsa, primaryListed = nsa && !macApart)
        }
        val mac = counted?.mac
        val layers = counted?.let { layerRates(it.mac, it.rlc, it.pdcp) }
        // NR PHY numbers come without a SIM and are given to each SIM (ShannonSource): 28 names the SIM whose
        // connection it counts, and only that SIM reads it.
        fun own(record: Bytes) = record.u8(NR_DOWNLINK_SIM) == raw.slot
        // Helpers before v11 stored whichever cell's 28 came last under one key, an SCell's too.
        val shared = item(METRIC2, NR_DOWNLINK)?.takeIf(::own)
        val downlink = shared?.takeIf { it.u8(7) == 0 }?.let(::nrDownlink)
        val scellDownlinks = HashMap<Int, NrDownlink>()
        if (shared != null && shared.u8(7) != 0) scellDownlinks[shared.u8(7)] = nrDownlink(shared)
        for ((key, value) in raw.items) {
            if (key shr 8 != SCELL_DOWNLINK || value.ageMs > FRESH_MS) continue
            val record = Bytes(value.bytes)
            if (own(record)) scellDownlinks[key and 0xFF] = nrDownlink(record)
        }
        // The scheduler's slot records name no SIM. The modem has one NR PHY, so they belong to the SIM whose
        // connection 28 counts (it comes ten times a second while NR is connected).
        // An older interface numbers the primary cell's configuration 43 ([primaryConfigAt43]) and the serving cell
        // list 42 (stored by helpers v33+). The list is used in SA only, for cell identities; in NSA the group is
        // still derived from measurements ([scg]), as the list can say "no cells" while the group is up (Exynos 2200).
        val at43 = item(METRIC, NR_SCG_RRC, fresh = false)
        val configAt43 = at43?.takeIf { primaryConfigAt43(icd, it) }
        val older = configAt43 != null
        val olderList = item(METRIC, NR_SERVING_OLDER, fresh = false)?.takeIf { older && servingListAt42(it) }
        val olderScells = if (older) item(METRIC2, NR_SCELL_CONFIG_OLDER, fresh = false)?.let(::olderScellConfigs).orEmpty() else emptyList()
        // That interface has no 28 to name the SIM: slot records belong to the SIM whose NR MAC counts (13 comes with
        // the SIM's own radio). Only helpers v33+ read its records correctly and flag that in the power item (word at
        // 44); older helpers took them for interface 9 records, and their sums stay unused.
        val olderRead = older && item(SCHEDULED, NR_POWER)?.u32(44) == 1
        val nrOwn = shared != null || scellDownlinks.isNotEmpty() || (olderRead && counted != null)
        val counts = CellCounts(mac, layers, downlink, scellDownlinks, primaryListed = !macApart)
        // Uplink over the helper's last second (v35) where granted in it; else 0x13's last grant (older helper).
        val upSecond = item(SCHEDULED, LTE_UP_SECOND)?.let(::lteUpSecond)
        val scheduled = Scheduled(
            nrDown = item(SCHEDULED, NR_SCHEDULED_DOWN)?.takeIf { nrOwn }?.let(::nrScheduledDown),
            nrUp = item(SCHEDULED, NR_SCHEDULED_UP)?.takeIf { nrOwn }?.let { nrScheduledUp(it, state) },
            lteDown = lteDown(item(SCHEDULED, LTE_DOWN_SECOND), item(LTE, DOWNLINK_INFO)),
            lteUp = upSecond?.getOrNull(0) ?: item(LTE, UPLINK_INFO)?.let(::lteUplink),
            lteUpScells = item(LTE, UPLINK_INFO)?.let(::lteUplinkScells).orEmpty().let { last ->
                List(maxOf(last.size, (upSecond?.size ?: 1) - 1)) { upSecond?.getOrNull(it + 1) ?: last.getOrNull(it) }
            },
            nrPower = item(SCHEDULED, NR_POWER)?.takeIf { nrOwn }?.let(::nrPower),
            nrCarriers = item(SCHEDULED, NR_SCHEDULED_CARRIERS)?.takeIf { nrOwn }?.let(::nrScheduledCarriers).orEmpty(),
            nrRanks = item(SCHEDULED, NR_SCHEDULED_CARRIERS)?.takeIf { nrOwn }?.let(::nrCarrierRanks).orEmpty(),
            nrCsiSinr = item(SCHEDULED, NR_CSI_SINR)?.takeIf { nrOwn }?.let(::nrCsiSinr),
            nrUpCarriers = item(SCHEDULED, NR_SCHEDULED_UP_CARRIERS)?.takeIf { nrOwn }?.let { nrScheduledUpCarriers(it, state) }.orEmpty(),
        )
        // The NR primary cell's timing advance: the last NR random access's, held.
        val nrTa = item(METRIC, NR_RACH, fresh = false)?.let(::nrTimingAdvance)
        if (rat == RAT_NR_SA) {
            // SA: no LTE items are sent (leftover ones are not the current cells).
            val sa = standalone(
                rrc = if (older) olderList else at43, best = item(METRIC, NR_BEST_CELL), scells = item(METRIC, NR_SCG),
                neighbours = listOfNotNull(item(METRIC, NR_NEIGHBOURS), item(METRIC, NR_OTHER_NEIGHBOURS)),
                config = configAt43 ?: item(METRIC, NR_CONFIG, fresh = false),
                scellConfig = item(METRIC2, NR_SCELL_CONFIG, fresh = false).takeIf { !older }, olderScells = olderScells, lenient = older,
            )
            if (sa == null && !raw.known) return null
            // The access's timing advance only while on the cell it was made on.
            val pcell = sa?.cells?.firstOrNull { it.role == CellRole.PRIMARY }
            val rachAt = raw.items[SdmRaw.key(METRIC, NR_RACH)]?.let { at - it.ageMs }
            val cellTa = if (nrTa == null || rachAt == null) null else nrTaOfCell(raw.slot, rachAt, at, pcell?.pci, pcell?.arfcn, nrTa, state)
            return SimRadio(
                raw.subscriptionId, raw.slot, raw.carrier, if (sa != null) NetworkMode.NR_SA else NetworkMode.NONE, sa?.cells.orEmpty(),
                sa?.let { standaloneDiag(it, counts, scheduled, state).copy(nrTimingAdvance = cellTa, nrRrcState = item(METRIC2, if (older) NR_RRC_STATE_OLDER else NR_RRC_STATE, fresh = false)?.let(::nrRrcState)) },
            )
        }
        val cells = ArrayList<RadioCell>()
        var nrLegs: List<NrLeg> = emptyList()
        val serving = item(LTE, CELL_INFO)?.let { cellInfo(it, icd) }
        val carriers = item(LTE, CA_INFO)?.let(::caInfo)
        val quality = item(LTE, CHANNEL_QUALITY)?.let(::channelQuality).orEmpty()
        // CQI of the last report; the CA item keeps the old one after reports stop.
        fun cqi(carrier: Carrier): Int? = quality.getOrNull(carrier.index).let { if (it != null) it.cqi.firstOrNull() else carrier.cqi }
        val lteOn = rat == null || rat == RAT_LTE || rat == RAT_NR_NSA
        if (serving != null && lteOn) {
            val identity = item(LTE, SERVING_CELL, fresh = false)?.let(::servingCell)
            val pcell = carriers?.firstOrNull()?.takeIf { it.pci == serving.pci && it.earfcn == serving.earfcn }
            // The band follows from the channel: an LTE EARFCN belongs to one band.
            val channelBand = com.efira.app.modem.qc.lteBandForEarfcn(serving.earfcn)
            // The serving cell identity is sent only on change and describes the last SIB1 the modem read, not always
            // the measured cell (on a weak cell it may read neighbours' SIB1; around a handover it names the other
            // cell). So it is used only while its PLMN matches and its band holds the measured channel: a matching
            // band does not prove it, a different band disproves it.
            val id = identity?.takeIf { (serving.plmn == null || it.plmn == serving.plmn) && (it.band == null || channelBand == null || it.band == channelBand) }
            val plmn = id?.plmn ?: serving.plmn
            cells += RadioCell(
                rat = Rat.LTE, role = CellRole.PRIMARY,
                mcc = plmn?.let(::mccOf), mnc = plmn?.let(::mncOf),
                tac = id?.tac, cellId = id?.eci,
                pci = serving.pci, arfcn = serving.earfcn,
                band = channelBand ?: id?.band ?: pcell?.band,
                bandwidthKhz = pcell?.bandwidthKhz,
                rsrp = serving.rsrp, rsrq = serving.rsrq, rssi = serving.rssi,
                sinr = pcell?.sinr?.toDouble(), cqi = pcell?.let(::cqi),
            )
            for (carrier in carriers.orEmpty().drop(1)) {
                cells += RadioCell(
                    rat = Rat.LTE, role = CellRole.SECONDARY, pci = carrier.pci, arfcn = carrier.earfcn, band = carrier.band,
                    bandwidthKhz = carrier.bandwidthKhz, rsrp = carrier.rsrp?.toDouble(), rsrq = carrier.rsrq?.toDouble(),
                    rssi = carrier.rssi?.toDouble(), sinr = carrier.sinr?.toDouble(), cqi = cqi(carrier),
                )
            }
            // NR beside the LTE anchor (EN-DC): the SCG, PSCell first, then its SCells. Only these metrics tell whether
            // NR is up: the basic info's RAT byte reads LTE while the group is up and NR NSA in idle (Exynos 5400).
            // Cell configuration: the PSCell from 55 (from 44 only with helpers before v12, while it holds the SSB),
            // the SCells from 0xF2 42.
            val primaryConfigs = configAt43?.let { listOf(nrConfig(it)) }
                ?: listOfNotNull(item(METRIC, NR_SCG_CONFIG, fresh = false), item(METRIC, NR_CONFIG, fresh = false)).map(::nrConfig)
            val scellConfigs = if (older) olderScells else item(METRIC2, NR_SCG_SCELL_CONFIG, fresh = false)?.let(::scellConfigs).orEmpty()
            val scg = scg(at43.takeIf { !older }, item(METRIC, NR_BEST_CELL), item(METRIC, NR_SCG), older = configAt43?.let(::nrConfig), counting = counted != null)
                ?.let { Scg(it.primary?.asPrimary(primaryConfigs), it.scells.map { scell -> scell.asScell(scellConfigs) }) }
            for (carrier in scg?.carriers.orEmpty()) {
                cells += RadioCell(
                    rat = Rat.NR, role = CellRole.SECONDARY, pci = carrier.pci, arfcn = carrier.arfcn, band = carrier.band,
                    bandwidthKhz = carrier.config?.downMhz?.times(1000),
                    rsrp = carrier.rsrp, rsrq = carrier.rsrq, rssi = carrier.rssi, sinr = carrier.sinr, beam = carrier.beam,
                )
            }
            val taken = cells.map { Triple(it.rat, it.arfcn, it.pci) }.toMutableSet()
            // NR cells the modem measures (with SINR) go before the same cells as listed by the LTE layer.
            val nrMeasured = item(METRIC, NR_BEST_CELL)?.let(::nrBestCell).orEmpty() + item(METRIC, NR_NEIGHBOURS)?.let(::nrNeighbours).orEmpty()
            for (n in nrMeasured + serving.neighbours) {
                if (!taken.add(Triple(n.rat, n.arfcn, n.pci))) continue
                cells += RadioCell(rat = n.rat, role = CellRole.NEIGHBOUR, pci = n.pci, arfcn = n.arfcn, band = n.band, rsrp = n.rsrp, rsrq = n.rsrq, rssi = n.rssi, sinr = n.sinr, beam = n.beam)
            }
            nrLegs = scg?.let { counts.legs(it.primary, it.scells, nsa = true) }.orEmpty()
        }
        if (!raw.known && cells.isEmpty()) return null
        val mode = when {
            cells.none { it.role == CellRole.PRIMARY } -> NetworkMode.NONE
            nrLegs.isNotEmpty() -> NetworkMode.NR_NSA
            // As Qualcomm's QMI reports it: CA once an SCell is activated, not merely configured.
            carriers.orEmpty().drop(1).any { it.activated } -> NetworkMode.LTE_CA
            else -> NetworkMode.LTE
        }
        val power = item(LTE, UPLINK_INFO)?.let(::uplinkPower)
        rachSettings(
            raw.slot + 1, item(LTE, PREAMBLE_INFO, fresh = false), item(LTE, POWER_RAMPING, fresh = false), item(LTE, RA_SUPERVISION, fresh = false),
            item(LTE, MSG3_HARQ, fresh = false), power?.pathloss, state,
        )
        val extra = Extra(
            phy = item(LTE, PHY_PARAMETER, fresh = false)?.let(::phyParameters).orEmpty(), power = power, mods = item(SCHEDULED, LTE_MODS),
            rtpDown = item(SCHEDULED, RTP_DOWN)?.let(::rtp)?.let { stream -> item(LTE, RTP_STAT_RX)?.let { withModemStats(stream, it) } ?: stream },
            rtpUp = item(SCHEDULED, RTP_UP)?.let(::rtp),
        )
        val stats = carriers?.let {
            diag(it, item(LTE, CELL_SEARCH)?.let(::antennas).orEmpty(), quality, item(LTE, RF)?.let(::txPower), nrLegs, layers, scheduled, extra, state)
                .copy(
                    nrTimingAdvance = nrTa, lteLayers = lteLayerRates(it, item(LTE, RLC_STATISTICS), item(LTE, PDCP_STATISTICS)),
                    // The scheduler's items came: a carrier they show nothing on carried nothing.
                    lteDownCounted = item(SCHEDULED, LTE_DOWN_SECOND) != null || item(LTE, DOWNLINK_INFO) != null,
                    // The helper counts every 0x12 by modulation but reports the sum only after the first block it
                    // saw: a SIM quiet since the helper started has 0x12 and no sum.
                    lteDownModsCounted = extra.mods != null || item(LTE, DOWNLINK_INFO) != null, lteUpCounted = item(LTE, UPLINK_INFO) != null,
                    lteUpModsCounted = item(SCHEDULED, LTE_UP_SECOND) != null,
                )
        }
        return SimRadio(raw.subscriptionId, raw.slot, raw.carrier, mode, cells, stats)
    }

    private const val RAT_GSM = 0x10
    private const val RAT_WCDMA = 0x12
    private const val RAT_GPRS = 0x13
    private const val RAT_HSDPA = 0x14
    private const val RAT_LTE = 0x17
    private const val RAT_NR_NSA = 0x20
    private const val RAT_NR_SA = 0x21

    // ── 2G (the EDGE group) ─────────────────────────────────────────────────────────────────────────
    // Layouts checked on an Exynos 5400 (Telekom.de GSM 900) against the modem's engineering menu and Android.

    /** A SIM on 2G. [packet]: also registered for packet data (the modem's RAT is GPRS, not GSM). */
    private fun gsm(raw: SdmSimRaw, packet: Boolean, state: SdmState, item: (command: Int, fresh: Boolean) -> Bytes?): SimRadio? {
        val serving = item(EDGE_SCELL, true)
        val neighbours = item(EDGE_NCELL, true)
        val primary = serving?.let { gsmServing(it, state) }
        val others = (neighbours?.let(::gsmNeighbours).orEmpty().filter { it.arfcn != primary?.arfcn } + item(EDGE_UMTS_NCELL, true)?.let(::gsmUmtsNeighbours).orEmpty())
            .sortedByDescending { it.rssi ?: it.rsrp ?: -999.0 }
        val cells = listOfNotNull(primary) + others
        if (!raw.known && cells.isEmpty()) return null
        val stats = if (primary != null && serving != null) gsmStats(primary, serving, neighbours, item) else null
        return SimRadio(
            raw.subscriptionId, raw.slot, raw.carrier, if (primary != null) NetworkMode.GSM else NetworkMode.NONE, cells, stats,
            packet = packet.takeIf { primary != null },
        )
    }

    /**
     * 2G stats in the shape Qualcomm's diagnostics give them: C1/C2 of the serving cell and of the neighbours the
     * modem has identified, plus the GPRS/EDGE transfer while one runs (the state item says so several times a
     * second). Layouts from an Exynos 5400 (Telekom.de EDGE), checked against signalling and the data interface's IP
     * octets. The modem has no item for timing advance, LLC rates or C/I, and names no TFI: TFIs come from signalling.
     */
    private fun gsmStats(primary: RadioCell, serving: Bytes, neighbours: Bytes?, item: (command: Int, fresh: Boolean) -> Bytes?): DiagStats {
        val reselection = ArrayList<GsmReselection>()
        primary.arfcn?.let { reselection += GsmReselection(it, serving.u8(3), serving.s8(30), serving.s8(31)) }
        if (neighbours != null) {
            for (index in 0 until minOf(neighbours.u8(0), 6)) {
                val at = 1 + index * 18
                val arfcn = neighbours.u16(at)
                // Without a BSIC the modem has not read the cell's broadcast and has no C1 for it (it writes −7).
                if (arfcn > 1023 || neighbours.u8(at + 2) == 0xFF) continue
                reselection += GsmReselection(arfcn, neighbours.u8(at + 3), neighbours.s8(at + 4), neighbours.s8(at + 5))
            }
        }
        val state = item(EDGE_STATE, true)
        val transfer = state != null && state.u8(0) == EDGE_TRANSFER
        val gprs = if (transfer && state != null) gprs(primary, state, item) else null
        val channels = if (gprs != null && state != null) {
            // The channel's own ARFCN (the serving cell's unless the modem gives another), level as the transfer
            // measures it (the C value, RxLev scale).
            val arfcn = item(EDGE_CHANNEL, false)?.u32(4)?.takeIf { it in 0..1023 } ?: primary.arfcn
            val level = item(EDGE_QUALITY, true)?.u32(0)?.takeIf { it in 0..63 }?.let { it - 110.0 } ?: primary.rssi
            if (arfcn != null && level != null) (0..7).filter { state.u8(4) shr (7 - it) and 1 == 1 }.map { GsmTimeslotChannel(arfcn, it, level, null) } else emptyList()
        } else {
            emptyList()
        }
        return DiagStats(windowMs = 1000, carriers = emptyList(), gprs = gprs, gsm = DiagGsm(ci = null, dedicated = null, reselection = reselection, channels = channels))
    }

    /**
     * A GPRS/EDGE transfer:
     * - state (0x0A): 4 while a TBF is up (1 in packet idle), the first timeslot, then the downlink and uplink
     *   timeslots as in TS 44.060 TIMESLOT_ALLOCATION (top bit is TN 0);
     * - RLC (0x01, on change): current downlink coding (MCS number, 0xFF none) at 1, uplink window (u16) at 3,
     *   downlink window at 5; 192 and 384 until the network sets others (seen: 256, 512);
     * - measurements (0x0B): transmit power in dBm (u16) at 14 while sending, 33 with GMSK down to 27 with 8PSK; the
     *   serving cell item has the same at 28;
     * - RLC per second (0x12, while a TBF is up): uplink octets, data blocks and retransmitted blocks (u32 each),
     *   downlink octets and data blocks received whole, then failed blocks; at 26 and 27 the coding each way at the
     *   second's end (1–4 CS-1–4, 5–13 MCS-1–9, 0 none).
     */
    private fun gprs(primary: RadioCell, state: Bytes, item: (command: Int, fresh: Boolean) -> Bytes?): DiagGprs {
        val downSlots = state.u8(4)
        val upSlots = state.u8(5)
        val rlc = item(EDGE_RLC, false)
        val second = item(EDGE_RLC_SECOND, true)
        fun coding(code: Int?): Int? = when (code) {
            in 1..4 -> code
            in 5..13 -> code!! + 2
            else -> null
        }
        val upCoding = coding(second?.u8(26))
        // Between per-second counts the RLC item still gives the downlink coding.
        val downCoding = coding(second?.u8(27)) ?: rlc?.u8(1)?.takeIf { it in 1..9 }?.let { it + 6 }
        fun tbf(slots: Int, window: Int?, code: Int?): GprsTbf? {
            if (slots == 0) return null
            val size = window?.takeIf { it > 0 }
            return GprsTbf(null, slots, egprs = (code != null && code >= MCS_1) || (size != null && size > GPRS_WINDOW), window = size)
        }
        val upBlocks = second?.u32(4)
        return DiagGprs(
            dlTimeslots = Integer.bitCount(downSlots), ulTimeslots = Integer.bitCount(upSlots),
            rxDbm = primary.rssi?.roundToInt() ?: -110,
            txDbm = item(EDGE_MEASUREMENTS, true)?.u16(14)?.takeIf { it in 1..39 },
            timingAdvance = null, dlKbps = null, ulKbps = null,
            dlBlocks = second?.u32(16)?.toDouble(), ulBlocks = upBlocks?.toDouble(),
            rlcRetx = second?.takeIf { upBlocks != null && upBlocks > 0 }?.let { (100.0 * it.u32(8) / upBlocks!!).coerceAtMost(100.0) },
            llcRetx = null, llcBler = null,
            ulCodingScheme = upCoding, dlTbf = tbf(downSlots, rlc?.u16(5), downCoding), ulTbf = tbf(upSlots, rlc?.u16(3), upCoding),
            dlCodingScheme = downCoding,
            dlRlcKbps = second?.let { it.u32(12) * 8 / 1000.0 }, ulRlcKbps = second?.let { it.u32(0) * 8 / 1000.0 },
        )
    }

    /** First byte of the 2G state item during a packet transfer. */
    private const val EDGE_TRANSFER = 4

    /** MCS-1 in DiagGprs's coding scheme numbering, and GPRS's only window size (EGPRS ones are larger). */
    private const val MCS_1 = 7
    private const val GPRS_WINDOW = 64

    /**
     * The 2G serving cell (EDGE 0x05): ARFCN, BSIC, RxLev, NCO, CRH, NMO, LAI (MCC and MNC in BCD, LAC big-endian),
     * RAC, CID big-endian ([gsmCellId]: not always the cell's). An ARFCN above 1023 (65535) means none: the SIM is on
     * another RAT.
     */
    fun gsmServing(p: Bytes, state: SdmState): RadioCell? {
        val arfcn = p.u16(0)
        if (arfcn > 1023) return null
        val plmn = bcdPlmn(p, 7)
        val bsic = p.u8(2).takeIf { it < 64 }
        val lac = (p.u8(10) shl 8) or p.u8(11)
        return RadioCell(
            rat = Rat.GSM, role = CellRole.PRIMARY, mcc = plmn?.first, mnc = plmn?.second, tac = lac.takeIf { plmn != null },
            cellId = plmn?.let { (mcc, mnc) -> gsmCellId(SdmState.GsmCellKey(mcc, mnc, lac, arfcn, bsic), (p.u8(13) shl 8) or p.u8(14), state)?.toLong() },
            pci = bsic, arfcn = arfcn, band = com.efira.app.modem.qc.gsmBandForArfcn(arfcn), rssi = rxLevel(p.u8(3)),
        )
    }

    /**
     * The CID of serving cell [cell] when the item holds [told]; null if unknown.
     *
     * The modem takes the CID from SI 3 and also from SI 4, whose rest octets may repeat it (TS 44.018 §10.5.2.35).
     * A cell may flag the CID there but send padding instead (a Telekom.de cell's SI 4 during packet transfer: rest
     * octets 4E 2B 2B 2B…), and the item then holds 0x2B2B until the cell is left. So a padding-like CID is ignored
     * and the earlier one stands, unless the cell's SI 3 gives exactly that CID. Both are kept in the stream's state
     * ([SdmState.cellIdOf], [SdmState.paddingLikeCells]).
     */
    private fun gsmCellId(cell: SdmState.GsmCellKey, told: Int, state: SdmState): Int? = synchronized(state) {
        if (isPadding(told) && pack(cell.lac, told) !in state.paddingLikeCells) {
            state.cellIdOf[cell]
        } else {
            state.cellIdOf[cell] = told
            told
        }
    }

    /** An SI 3 seen in signalling (the serving cell's or a neighbour's). */
    private fun heardSi3(lac: Int, cellId: Int, state: SdmState) {
        if (isPadding(cellId)) synchronized(state) { state.paddingLikeCells += pack(lac, cellId) }
    }

    private fun pack(lac: Int, cellId: Int): Int = (lac shl 16) or cellId

    /**
     * True for 16 bits taken from 2G padding octets (0x2B) at any bit offset: what precedes the CID in SI 4 rest
     * octets has a different bit length in each cell.
     */
    private fun isPadding(cellId: Int): Boolean = (0..7).any { shift -> (0x2B2B2B shr shift) and 0xFFFF == cellId }

    /**
     * 2G neighbours (EDGE 0x06): the number identified (6 at most), 18 bytes each: ARFCN, BSIC (0xFF: not read yet),
     * RxLev, C1, C2, C31, C32, a half, LAI, RA colour; then at 109 the number measured (10 at most), 3 bytes each from
     * 110: ARFCN, RxLev. An identified cell is not listed twice.
     */
    fun gsmNeighbours(p: Bytes): List<RadioCell> {
        val cells = LinkedHashMap<Int, RadioCell>()
        fun add(arfcn: Int, bsic: Int?, rxLev: Int) {
            if (arfcn > 1023 || arfcn in cells) return
            cells[arfcn] = RadioCell(
                rat = Rat.GSM, role = CellRole.NEIGHBOUR, pci = bsic?.takeIf { it < 64 }, arfcn = arfcn,
                band = com.efira.app.modem.qc.gsmBandForArfcn(arfcn), rssi = rxLevel(rxLev),
            )
        }
        for (index in 0 until minOf(p.u8(0), 6)) {
            val at = 1 + index * 18
            add(p.u16(at), p.u8(at + 2), p.u8(at + 3))
        }
        for (index in 0 until minOf(p.u8(109), 10)) {
            val at = 110 + index * 3
            add(p.u16(at), null, p.u8(at + 2))
        }
        return cells.values.toList()
    }

    /**
     * 3G neighbours the modem measures on 2G (EDGE 0x07): the count (10 at most), 7 bytes each: UARFCN, PSC, RSSI,
     * RSCP and Ec/No as positive numbers (−dBm, −0.1 dB). Not yet seen with a cell (tested where there is no 3G).
     */
    fun gsmUmtsNeighbours(p: Bytes): List<RadioCell> = (0 until minOf(p.u8(0), 10)).mapNotNull { index ->
        val at = 1 + index * 7
        val uarfcn = p.u16(at)
        if (uarfcn == 0 || uarfcn == 0xFFFF) return@mapNotNull null
        RadioCell(
            rat = Rat.WCDMA, role = CellRole.NEIGHBOUR, pci = p.u16(at + 2).takeIf { it < 512 }, arfcn = uarfcn,
            band = com.efira.app.modem.qc.wcdmaBandForUarfcn(uarfcn), rsrp = p.u8(at + 5).takeIf { it > 0 }?.let { -it.toDouble() },
        )
    }

    /** RxLev: 1 dB steps from −110 dBm (0: below it, 63: above −48). */
    private fun rxLevel(rxLev: Int): Double? = rxLev.takeIf { it in 0..63 }?.let { it - 110.0 }

    // ── 3G ──────────────────────────────────────────────────────────────────────────────────────────────

    /** Key of the round item with the 3G broadcast its SIM heard ([UmtsBroadcast]); the app's own, not the helper's. */
    val umtsHeardKey: Int = SdmRaw.key(0x86, 0x00)

    /**
     * The 3G carrier (downlink UARFCN) of [items]' SIM; null off 3G. From the basic info's downlink frequency in Hz
     * at 3 (the uplink word holds the uplink UARFCN × 100 000). While searching for a network the modem also reports
     * 3G here, the frequency changing every second; [wcdma] decides whether it camps. For bands that number one
     * frequency differently (1 and 4…) the RF item's own number wins. With DC-HSDPA the frequency is the midpoint of
     * the two carriers, off the 200 kHz raster: then the carrier paired with the uplink is taken, as is the RF item's
     * (within 2.5 MHz).
     */
    fun umtsCarrier(items: Map<Int, SdmItem>, icd: Int = 900): Int? {
        val basic = items[SdmRaw.key(COMMON, BASIC_INFO)]?.takeIf { it.ageMs <= FRESH_MS }?.let { Bytes(it.bytes) } ?: return null
        if (basic.u8(0) != RAT_WCDMA && basic.u8(0) != RAT_HSDPA) return null
        val mhz = (basic.u32(3).toLong() and 0xFFFFFFFFL) / 1_000_000.0
        val onRaster = Math.abs(mhz * 5 - Math.round(mhz * 5)) < 0.05
        val near = if (onRaster) 0.05 else 2.6
        fun near(uarfcn: Int) = com.efira.app.modem.qc.wcdmaDownlinkMhz(uarfcn)?.let { Math.abs(it - mhz) < near } == true
        val rf = items[SdmRaw.key(HSPA, HSPA_RF)]?.takeIf { it.ageMs <= FRESH_MS && rfWithPsc(icd) }?.let { Bytes(it.bytes) }
        rf?.u16(0)?.takeIf(::near)?.let { return it }
        if (!onRaster) com.efira.app.modem.qc.wcdmaDownlinkForUplink(((basic.u32(7).toLong() and 0xFFFFFFFFL) / 100_000).toInt())?.takeIf(::near)?.let { return it }
        return com.efira.app.modem.qc.wcdmaUarfcnForMhz(mhz)
    }

    /**
     * Whether [items]' SIM has an RRC connection on 3G: the basic info's state at 1 is 2 idle, 3 and 4 connected (3
     * from the RRC connection request or a cell update, 4 with a radio bearer; back to 2 on release), 5 while the
     * other SIM's connection holds the radio, 0 and 1 briefly in between. Seen on a Tensor G5; it stays 2 while
     * searching for a network.
     */
    fun umtsConnected(items: Map<Int, SdmItem>): Boolean {
        val basic = items[SdmRaw.key(COMMON, BASIC_INFO)]?.takeIf { it.ageMs <= FRESH_MS }?.let { Bytes(it.bytes) } ?: return false
        return (basic.u8(0) == RAT_WCDMA || basic.u8(0) == RAT_HSDPA) && basic.u8(1) in 3..4
    }

    /**
     * Whether the RF item has its PSC (interface version 5+). An unknown version (0) counts as new, as in [cellInfo]:
     * a Tensor G5's modem answers the session start only after the helper is asked for the version.
     */
    private fun rfWithPsc(icd: Int): Boolean = icd == 0 || icd >= 500

    /**
     * A SIM on 3G (basic info RAT 0x12 WCDMA, 0x14 HSDPA): its serving cell on [uarfcn] ([umtsCarrier]) while the SIM
     * camps there, that is while [connected], while RRC's network item names the carrier, or once the SIM has heard
     * its own network's MIB on it ([heard], [UmtsBroadcast]); otherwise it is searching: no service. From a Tensor G5
     * log:
     * - Network, LAC and cell identity: from the cell broadcast the SIM heard ([heard]); before that (the app started
     *   on the cell), the network and LAC MM registered in ([umtsRegistered]).
     * - PSC and levels: [rf] while its UARFCN is the carrier's: UARFCN, PSC, then RSSI, Ec/No, RSCP and transmit power
     *   in TS 25.133 reporting steps (−101 dBm + n, n / 2 − 24.5 dB, −116 dBm + n, −71 dBm + n; 0 below range, 0xFF
     *   none). The modem has one 3G receiver for both SIMs: with both on 3G the item alternates between their
     *   carriers, a second or two each. For the other SIM's turn, [serving] ("UL1 Serving Cell Measurement Info", per
     *   SIM): PSC, RSCP, ΔRSCP, Ec/No in whole dB, DRX cycle; RSSI is RSCP − Ec/No.
     * - Neighbours: at most [UMTS_ROWS] − 1, best Ec/No first.
     * - The modem's measurements ([umtsStats]).
     */
    private fun wcdma(
        raw: SdmSimRaw, uarfcn: Int?, connected: Boolean, rf: Bytes?, network: Bytes?, heard: Bytes?,
        item: (command: Int, fresh: Boolean) -> Bytes?, shared: Boolean,
    ): SimRadio? {
        val camped = uarfcn != null && (connected || heard?.let { it.u8(0) and 1 != 0 } == true || network?.u16(2) == uarfcn)
        if (!camped || uarfcn == null) return if (raw.known) SimRadio(raw.subscriptionId, raw.slot, raw.carrier, NetworkMode.NONE, emptyList(), null) else null
        val measured = rf?.takeIf { it.u16(0) == uarfcn }
        fun level(at: Int, step: Double, offset: Double): Double? = measured?.u8(at)?.takeIf { it in 1..254 }?.let { it * step + offset }
        val serving = if (measured == null) item(HSPA_SERVING, true)?.let(::umtsServing) else null
        val registered = item(HSPA_MM, true)?.let(::umtsRegistered)
        val plmn = heard?.takeIf { it.u8(0) and 1 != 0 }?.let { bcdPlmn(it, 1) } ?: registered?.plmn
        val band = com.efira.app.modem.qc.wcdmaBandForUarfcn(uarfcn)
        val psc = measured?.u16(2)?.takeIf { it < 512 } ?: serving?.psc
        val cell = RadioCell(
            rat = Rat.WCDMA, role = CellRole.PRIMARY, mcc = plmn?.first, mnc = plmn?.second,
            tac = heard?.takeIf { it.u8(0) and 2 != 0 }?.let { (it.u8(4) shl 8) or it.u8(5) } ?: registered?.lac,
            cellId = heard?.takeIf { it.u8(0) and 4 != 0 }?.let { it.u32(6).toLong() and 0xFFFFFFFL },
            pci = psc, arfcn = uarfcn, band = band,
            rsrp = level(6, 1.0, -116.0) ?: serving?.rscp?.toDouble(),
            rsrq = level(5, 0.5, -24.5) ?: serving?.ecno?.toDouble(),
            rssi = level(4, 1.0, -101.0) ?: serving?.let { (it.rscp - it.ecno).toDouble() },
        )
        // Neighbours: in a connection the sets measured for handover, in idle those measured for reselection.
        val around = (if (connected) item(HSPA_CELLS, true)?.let(::umtsCellSets) else item(HSPA_RESELECTION, true)?.let(::umtsReselection))
            .orEmpty().filter { it.psc != psc }.distinctBy { it.psc }
            .sortedWith(compareByDescending<UmtsCell> { it.ecno }.thenByDescending { it.rscp })
            .take(UMTS_ROWS - 1)
            .map { RadioCell(rat = Rat.WCDMA, role = CellRole.NEIGHBOUR, pci = it.psc, arfcn = uarfcn, band = band, rsrp = it.rscp.toDouble(), rsrq = it.ecno.toDouble()) }
        val stats = umtsStats(level(7, 1.0, -71.0), connected, item, shared)
        val diag = stats?.let { DiagStats(windowMs = 1000, carriers = emptyList(), wcdma = it) }
        return SimRadio(raw.subscriptionId, raw.slot, raw.carrier, NetworkMode.WCDMA, listOf(cell) + around, diag)
    }

    /** A 3G cell the modem measured: PSC, RSCP (dBm), Ec/No (dB). */
    class UmtsCell(val psc: Int, val rscp: Int, val ecno: Int)

    private const val UMTS_ROWS = 8

    private fun umtsCell(p: Bytes, at: Int): UmtsCell? {
        val psc = p.u16(at)
        val rscp = p.s16(at + 2)
        val ecno = p.s16(at + 4)
        return if (psc < 512 && rscp in -125..-20 && ecno in -30..0) UmtsCell(psc, rscp, ecno) else null
    }

    /** "UL1 Serving Cell Measurement Info" (0x1B): PSC, RSCP, ΔRSCP, Ec/No (whole dB, signed words), DRX cycle. */
    fun umtsServing(p: Bytes): UmtsCell? {
        val psc = p.u16(0)
        val rscp = p.s16(2)
        val ecno = p.s16(6)
        return if (psc < 512 && rscp in -125..-20 && ecno in -30..0) UmtsCell(psc, rscp, ecno) else null
    }

    /**
     * "UL1 Cell Measurement Info" (0x17), connected: counts of active (serving cell first), identified, unidentified
     * and detected cells (four words), then the cells in that order, 12 bytes each: PSC, RSCP, Ec/No (whole dB), path
     * loss, two more words; 32 slots. Unmeasured values (−116 dBm, −24 dB) are passed through as they are.
     */
    fun umtsCellSets(p: Bytes): List<UmtsCell> {
        val count = minOf((0 until 4).sumOf { p.u16(it * 2) }, 32)
        return (0 until count).mapNotNull { umtsCell(p, 8 + it * 12) }
    }

    /** "UL1 Intrafreq Cell Reselection Info" (0x1C), idle: cell count (word), then 6 bytes each: PSC, RSCP, Ec/No. */
    fun umtsReselection(p: Bytes): List<UmtsCell> = (0 until minOf(p.u16(0), 32)).mapNotNull { umtsCell(p, 2 + it * 6) }

    /** Where MM registered (0x3A), while in service: network and location area. */
    class UmtsRegistration(val plmn: Pair<String, String>?, val lac: Int?)

    /**
     * "HSPA MM GMM Info" (0x3A): registered network in three bytes (MNC 1 | MNC 2, MCC 3 | MNC 3, MCC 1 | MCC 2), the
     * home network, then at 9 GMM and MM states, P-TMSI, service state at 15 (0: in service), RAC, LAC (word at 17).
     * Null out of service (5, 6).
     */
    fun umtsRegistered(p: Bytes): UmtsRegistration? {
        if (p.size < 19 || p.u8(15) != 0) return null
        val digits = listOf(p.u8(2) shr 4, p.u8(2) and 0xF, p.u8(1) shr 4, p.u8(0) shr 4, p.u8(0) and 0xF, p.u8(1) and 0xF)
        val plmn = if (digits.take(5).all { it <= 9 } && !digits.take(3).all { it == 0 }) {
            digits.take(3).joinToString("") to (digits.subList(3, 5).joinToString("") + (digits[5].takeIf { it <= 9 }?.toString() ?: ""))
        } else null
        return UmtsRegistration(plmn, p.u16(17).takeIf { it in 1..0xFFFD })
    }

    /**
     * The modem's 3G measurements:
     * - SIR: "UL1 OLPC Info" (0x14), measured SIR in 0.1 dB, then the target and a BLER figure.
     * - TrCH BLER: "UL1 Transport Channel" (0x0E, receiver-wide, so only when [shared], i.e. for the SIM with the
     *   connection): channel count, a byte, then 6 bytes each: id, type, blocks and erroneous blocks in the last
     *   second; total errors over total blocks.
     * - Downlink TPC: "UL1 Power Control Info" (0x13): 16 uplink TPC bits, three words, then 16 downlink TPC commands
     *   of 2 bits; the non-zero share. The uplink share could not be confirmed and is left out.
     * - Last random access (0x28, kept): PRACH max power, signature and subchannel masks, SF, scrambling code,
     *   puncturing, transport channel, power offset (dB), max preambles; then message length, a preamble number,
     *   AICH, signature, access slot, SFN, AICH timing and transmit power (0.1 dBm).
     */
    private fun umtsStats(txPower: Double?, connected: Boolean, item: (command: Int, fresh: Boolean) -> Bytes?, shared: Boolean): com.efira.app.modem.qc.DiagWcdma? {
        val sir = item(HSPA_OLPC, true)?.takeIf { connected }?.s16(0)?.takeIf { it in -100..300 }?.let { it / 10.0 }
        val bler = item(HSPA_TRCH, true)?.takeIf { connected && shared }?.let { p ->
            var blocks = 0
            var errors = 0
            for (k in 0 until minOf(p.u8(0), 8)) {
                val at = 2 + k * 6
                val count = p.u16(at + 2)
                val bad = p.u16(at + 4)
                if (count > 1000 || bad > count) continue
                blocks += count
                errors += bad
            }
            if (blocks > 0) errors * 100.0 / blocks else null
        }
        val tpcDown = item(HSPA_POWER_CONTROL, true)?.takeIf { connected && it.size >= 9 }?.let { p ->
            val commands = p.u16(8).toLong() or (p.u16(10).toLong() shl 16)
            (0 until 16).count { (commands shr (2 * it)) and 3L != 0L } * 100.0 / 16
        }
        val rach = item(HSPA_RACH, false)?.takeIf { it.u8(11) in 1..64 && it.u8(14) <= 3 }
        val stats = com.efira.app.modem.qc.DiagWcdma(
            txPower = txPower, sir = sir, bler = bler, tpcDown = tpcDown,
            rachMaxPreambles = rach?.u8(11), rachPowerOffset = rach?.s8(10),
            rachTxPower = rach?.s16(26)?.takeIf { it in -500..330 }?.let { it / 10.0 },
            rachMaxTxPower = rach?.s16(0)?.takeIf { it in -50..33 },
        )
        return stats.takeIf { it != com.efira.app.modem.qc.DiagWcdma() }
    }

    /** MCC and MNC in BCD per TS 24.008: MCC 2 | MCC 1, MNC 3 | MCC 3, MNC 2 | MNC 1; 0xF means no digit. */
    private fun bcdPlmn(p: Bytes, at: Int): Pair<String, String>? {
        val digits = listOf(p.u8(at) and 0xF, p.u8(at) shr 4, p.u8(at + 1) and 0xF, p.u8(at + 2) and 0xF, p.u8(at + 2) shr 4, p.u8(at + 1) shr 4)
        if (digits.take(5).any { it > 9 } || digits.take(3).all { it == 0 }) return null
        val mnc = digits.subList(3, 5).joinToString("") + (digits[5].takeIf { it <= 9 }?.toString() ?: "")
        return digits.take(3).joinToString("") to mnc
    }

    // ── NR alone (SA) ───────────────────────────────────────────────────────────────────────────────
    // Layouts from an Exynos 5400 (SA n28 + n3).

    /** An NR serving cell as metric 43 identifies it; its levels come from 31 and 35. */
    class NrServing(val pci: Int, val arfcn: Int, val band: Int?, val mcc: String?, val mnc: String?, val nci: Long?, val tac: Int?)

    /**
     * Metric 43, the NR serving cells (sent on change): metric number, cell count, then 27 bytes each: PCI, SSB ARFCN,
     * band (a half), PLMN as six digits (0x0F: none), NCI in five bytes (all 0xFF: unknown), three bytes, TAC in three
     * bytes big-endian. Records past the count are stale and not read.
     */
    fun nrServing(p: Bytes): List<NrServing> = (0 until minOf(p.u32(4), 8)).mapNotNull { index ->
        val at = 8 + index * 27
        val arfcn = p.u32(at + 4)
        val pci = p.u32(at)
        if (arfcn <= 0 || pci !in 0..1007) return@mapNotNull null
        val digits = (0 until 6).map { p.u8(at + 10 + it) }
        val mcc = digits.take(3).takeIf { d -> d.all { it in 0..9 } }?.joinToString("")
        val mnc = digits.drop(3).takeWhile { it in 0..9 }.takeIf { mcc != null && it.size >= 2 }?.joinToString("")
        val nci = (0 until 5).fold(0L) { sum, byte -> sum or (p.u8(at + 16 + byte).toLong() shl (8 * byte)) }
        val tac = (p.u8(at + 24) shl 16) or (p.u8(at + 25) shl 8) or p.u8(at + 26)
        NrServing(
            pci, arfcn, p.u16(at + 8).takeIf { it in 1..512 }, mcc, mnc,
            nci = nci.takeIf { it != 0xFF_FFFF_FFFFL && it != 0L }?.and(0xF_FFFF_FFFFL),
            tac = tac.takeIf { it != 0xFFFFFF && mcc != null },
        )
    }

    /**
     * Metric 20, NR random access (the SA PCell, or the PSCell in NSA), one record per step: the RAR's timing advance
     * at 28 (u32, TS 38.213 index), valid where 32 is set (0 in the preamble record, before the response).
     */
    fun nrTimingAdvance(p: Bytes): Int? = p.u32(28).takeIf { p.u32(32) != 0 && it in 0..3846 }

    /**
     * 0xF2 52, NR RRC state: 1 idle (not camped yet), 2 idle, 3 connecting, 4 connected (in SA: 3 at RRC Setup
     * Request, 4 with RRC Setup, 1 and 2 after release).
     */
    fun nrRrcState(p: Bytes): String? = when (p.u8(4)) {
        1, 2 -> "IDLE"
        3 -> "CONNECTING"
        4 -> "CONNECTED"
        else -> null
    }

    /** The NR subcarrier spacings, kHz. */
    private val NR_SCS = setOf(15, 30, 60, 120, 240)

    /** Metric 44, the NR primary cell configuration: DL and UL bandwidth (MHz), SCS (kHz), UL and DL channels. */
    class NrConfig(val downMhz: Int?, val upMhz: Int?, val scsKhz: Int?, val upArfcn: Int?, val downArfcn: Int?)

    /** Metric number, DL and UL bandwidth, a word, SCS, a word, UL and DL NR-ARFCN (not the SSB's). */
    fun nrConfig(p: Bytes): NrConfig = NrConfig(
        downMhz = p.u32(4).takeIf { it in 1..400 }, upMhz = p.u32(8).takeIf { it in 1..400 },
        scsKhz = p.u32(16).takeIf { it in NR_SCS },
        upArfcn = p.u32(24).takeIf { it in 1..3_279_165 }, downArfcn = p.u32(28).takeIf { it in 1..3_279_165 },
    )

    /** NR carrier bandwidths, MHz (TS 38.101-1 and -2). */
    private val NR_WIDTHS = setOf(5, 10, 15, 20, 25, 30, 35, 40, 45, 50, 60, 70, 80, 90, 100, 200, 400)

    /**
     * Whether metric 43 is the primary cell configuration rather than the serving cell list, as on interfaces older
     * than 9.00 (seen on an Exynos 2200, Shannon 5133, ICD 7.00). There 43 has the layout of "NR L1 Channel Info" (44
     * on interface 9) and is sent on each PCell change in both NSA and SA; metrics up to 35 match interface 9's
     * numbering, so one between 36 and 42 was added later. Checked by both version and content: a cell list
     * has a count, a PCI and an SSB ARFCN where the configuration has bandwidths and a small word.
     */
    internal fun primaryConfigAt43(icd: Int, p: Bytes): Boolean =
        icd in 1 until 900 && p.u32(4) in NR_WIDTHS && p.u32(8).let { it == 0 || it in NR_WIDTHS } && p.u32(12) in 0..8 &&
            p.u32(16) in NR_SCS && p.u32(28) in 1..3_279_165

    /** Whether a configuration belongs to the carrier an SSB is on: the SSB lies within the carrier's bandwidth. */
    private fun NrConfig.holds(ssbArfcn: Int): Boolean {
        val down = downArfcn ?: return false
        val width = downMhz ?: return false
        return kotlin.math.abs(nrArfcnMhz(ssbArfcn) - nrArfcnMhz(down)) <= width / 2.0
    }

    /**
     * Metric 31 in SA, the measured serving cell: band, SSB ARFCN, SCS, PCI, RSRP, RSRQ, SINR, RSSI, beam, then
     * (after a word) RSRP, RSRQ, SINR per receive antenna, four each.
     */
    private fun nrServingMeasured(p: Bytes): NrCarrier? {
        val arfcn = p.u32(8)
        val rsrp = hundredths(p, 20)?.takeIf { it > -200 } ?: return null
        if (arfcn <= 0) return null
        fun rx(from: Int) = (0 until 4).map { signedHundredths(p, from + it * 4)?.takeIf { v -> v > -200 } }.dropLastWhile { it == null }
        return NrCarrier(
            arfcn = arfcn, pci = p.u32(16), band = p.u32(4).takeIf { it in 1..512 }, beam = p.u8(36).takeIf { it < 64 },
            rsrp = rsrp, rsrq = hundredths(p, 24)?.takeIf { it > -200 }, sinr = signedHundredths(p, 28)?.takeIf { it > -200 },
            rssi = hundredths(p, 32)?.takeIf { it > -200 }, rsrpRx = rx(41), sinrRx = rx(73),
        )
    }

    /** The phone's cells in SA: serving ones first (primary, then SCells), then the neighbours. */
    class Standalone(val cells: List<RadioCell>, val carriers: List<NrCarrier>)

    /**
     * The primary cell is the measured one (31); RRC's view of it (43) is used while it is that cell, along with its
     * SCells. 35 keeps measuring an SCell after release, so only the SCells of the current 43 list count. 43 comes only
     * on change: with none at all (helper started mid-connection) the SCells come from 35. Neighbours: 32 on the
     * serving frequency, 33 on others.
     */
    fun standalone(
        rrc: Bytes?, best: Bytes?, scells: Bytes?, neighbours: List<Bytes>, config: Bytes?, scellConfig: Bytes? = null,
        olderScells: List<ScellConfig> = emptyList(),
        /**
         * An older interface's list ([NR_SERVING_OLDER]): briefly after a PCell change it names the new cell with the
         * previous cell's band and identity (seen on an Exynos 2200 for about a second). It is used only while its band
         * matches the measured cell's; otherwise it counts as none and the SCells come from 35.
         */
        lenient: Boolean = false,
    ): Standalone? {
        val measured = best?.let(::nrServingMeasured) ?: return null
        val serving = rrc?.let(::nrServing).orEmpty()
        val named = serving.firstOrNull()?.takeIf { it.arfcn == measured.arfcn && it.pci == measured.pci }
            ?.takeIf { !lenient || it.band == null || measured.band == null || it.band == measured.band }
        val conf = config?.let(::nrConfig)?.takeIf { it.holds(measured.arfcn) }
        val primary = NrCarrier(
            measured.arfcn, measured.pci, named?.band ?: measured.band, measured.beam, measured.rsrp, measured.rsrq, measured.sinr,
            measured.rssi, measured.rsrpRx, measured.sinrRx, config = conf,
        )
        val scellConfigs = scellConfig?.let(::scellConfigs).orEmpty() + olderScells
        val cells = arrayListOf(
            RadioCell(
                rat = Rat.NR, role = CellRole.PRIMARY, mcc = named?.mcc, mnc = named?.mnc, tac = named?.tac, cellId = named?.nci,
                pci = primary.pci, arfcn = primary.arfcn, band = primary.band, bandwidthKhz = conf?.downMhz?.times(1000),
                rsrp = primary.rsrp, rsrq = primary.rsrq, rssi = primary.rssi, sinr = primary.sinr, beam = primary.beam,
            ),
        )
        val carriers = arrayListOf(primary)
        val heard = scells?.let(::nrCarriers).orEmpty()
        val secondary = when {
            named != null -> serving.drop(1).map { scell ->
                val m = heard.firstOrNull { it.arfcn == scell.arfcn && it.pci == scell.pci }
                NrCarrier(
                    scell.arfcn, scell.pci, scell.band ?: m?.band, m?.beam, m?.rsrp, m?.rsrq, m?.sinr, m?.rssi, m?.rsrpRx.orEmpty(), m?.sinrRx.orEmpty(), m?.index,
                )
            }
            rrc == null || lenient -> heard.filterNot { it.arfcn == primary.arfcn && it.pci == primary.pci }
            else -> emptyList()
        }
        for (scell in secondary) {
            val carrier = scell.asScell(scellConfigs)
            carriers += carrier
            cells += RadioCell(
                rat = Rat.NR, role = CellRole.SECONDARY, pci = carrier.pci, arfcn = carrier.arfcn, band = carrier.band,
                bandwidthKhz = carrier.config?.downMhz?.times(1000),
                rsrp = carrier.rsrp, rsrq = carrier.rsrq, rssi = carrier.rssi, sinr = carrier.sinr, beam = carrier.beam,
            )
        }
        val taken = cells.map { it.arfcn to it.pci }.toMutableSet()
        for (n in neighbours.flatMap(::nrNeighbours)) {
            if (!taken.add(n.arfcn to n.pci)) continue
            cells += RadioCell(rat = Rat.NR, role = CellRole.NEIGHBOUR, pci = n.pci, arfcn = n.arfcn, band = n.band, rsrp = n.rsrp, rsrq = n.rsrq, rssi = n.rssi, sinr = n.sinr, beam = n.beam)
        }
        return Standalone(cells, carriers)
    }

    /** SA carriers: the primary cell and its SCells, each with what the modem counts for it. */
    private fun standaloneDiag(sa: Standalone, counts: CellCounts, scheduled: Scheduled, state: SdmState): DiagStats = DiagStats(
        windowMs = 1_000,
        carriers = emptyList(),
        nrLayers = counts.layers?.copy(phyDown = scheduled.nrDown?.mbps),
        nr = nrDiag(counts.legs(sa.carriers.first(), sa.carriers.drop(1), nsa = false), scheduled, state),
        nrDownByCarrier = scheduled.nrCarriers.isNotEmpty(),
        nrUpByCarrier = scheduled.nrUpCarriers.isNotEmpty(),
    )

    // ── Per NR serving cell ─────────────────────────────────────────────────────────────────────────

    /**
     * An NR serving carrier with the modem's per-carrier counts: MAC rate (Mbit/s) and downlink statistics.
     * [primary]: the cell group's primary cell (the PCell in SA, the PSCell in NSA).
     */
    class NrLeg(val carrier: NrCarrier, val primary: Boolean, val upMbps: Double?, val downMbps: Double?, val downlink: NrDownlink?)

    /** An SCell's MAC throughput from metric 13, by the modem's serving-cell index. */
    class CellRate(val index: Int, val upMbps: Double, val downMbps: Double)

    private fun kbps(p: Bytes, at: Int): Double = (p.u32(at).toLong() and 0xFFFFFFFFL).toDouble()

    /**
     * Metric 13 per cell: after the group totals (up at 4, down at 8), the primary cell's kbps up and down (12, 16),
     * then serving cells by index i from 20 + 9i: a byte (1 once the cell was set up; it stays after release), kbps
     * up, kbps down. SCell indices are 1…15 in SA. In NSA the network numbers the SCG's cells freely, PSCell first
     * (set up, its rates at 12), SCells after it (Vodafone.de from 16, O2.de from 8).
     */
    fun macScells(p: Bytes, nsa: Boolean, primaryListed: Boolean = nsa): List<CellRate> {
        val set = (if (nsa) 1..31 else 1..15).filter { index -> p.u8(20 + 9 * index) == 1 }
        // In NSA the first cell set up is the PSCell itself (absent from an older interface's list: [macCellsApart]).
        return (if (primaryListed) set.drop(1) else set).map { index ->
            val at = 20 + 9 * index
            CellRate(index, kbps(p, at + 1) / 1000.0, kbps(p, at + 5) / 1000.0)
        }
    }

    /**
     * Whether metric 13 uses the older per-cell layout: after the totals (4, 8) and the primary cell's (12, 16),
     * uplink rates by cell index, a word each from 20, then downlink rates from 148 (32 cells each), with no set-up
     * byte. Seen on an Exynos 2200 (ICD 7.00): an n78 SCell of index 8 had its downlink rate at 180 = 148 + 4 × 8,
     * adding up with the primary cell's to the total. Checked by both version and content: in the newer layout a rate
     * appears only in a record whose first byte is 1.
     */
    internal fun macCellsApart(icd: Int, p: Bytes): Boolean {
        if (icd !in 1 until 900) return false
        return (0..31).any { index ->
            val at = 20 + 9 * index
            p.u8(at) > 1 || (p.u8(at) == 0 && (1..8).any { p.u8(at + it) != 0 })
        }
    }

    /** Metric 13 in the older layout ([macCellsApart]) converted to the newer one: a cell with a rate is set up. */
    internal fun macAsFlagged(p: Bytes): ByteArray {
        val out = ByteArray(20 + 9 * 32)
        for (at in 0 until 20) out[at] = p.u8(at).toByte()
        fun put(at: Int, value: Int) { for (k in 0 until 4) out[at + k] = (value ushr (8 * k)).toByte() }
        for (index in 1..31) {
            val up = p.u32(20 + 4 * index)
            val down = p.u32(148 + 4 * index)
            if (up == 0 && down == 0) continue
            out[20 + 9 * index] = 1
            put(21 + 9 * index, up)
            put(25 + 9 * index, down)
        }
        return out
    }

    /**
     * The modem's per-cell counts this round: metric 13 (MAC) and 0xF2 28 for the primary cell and the SCells by
     * index. RRC (43) gives SCells no index; 35 does. An index is not reused when another SCell goes, and 13 keeps a
     * released index marked as set up. Only an SCell 35 does not measure yet takes the leftover indices, in order.
     */
    class CellCounts(
        private val mac: Bytes?, val layers: NrLayerRates?, private val downlink: NrDownlink?, private val scellDownlinks: Map<Int, NrDownlink>,
        /** In NSA the PSCell is among the cells 13 marks as set up (not on an older interface). */
        private val primaryListed: Boolean = true,
    ) {
        fun legs(primary: NrCarrier?, scells: List<NrCarrier>, nsa: Boolean): List<NrLeg> {
            val rates = mac?.let { macScells(it, nsa, nsa && primaryListed) }.orEmpty()
            val known = scells.mapNotNull { it.index }.toSet()
            val spare = rates.map { it.index }.ifEmpty { scellDownlinks.keys.sorted() }.filter { it !in known }.iterator()
            val secondary = scells.map { carrier ->
                val index = carrier.index ?: if (spare.hasNext()) spare.next() else null
                val rate = rates.firstOrNull { it.index == index }
                NrLeg(carrier, primary = false, rate?.upMbps, rate?.downMbps, index?.let { scellDownlinks[it] })
            }
            if (primary == null) return secondary
            // The primary cell's own rates (12, 16), not totals minus SCells: the second of 13 in which RRC releases
            // an SCell still counts it.
            val down = mac?.let { kbps(it, 16) / 1000.0 }
            val up = mac?.let { kbps(it, 12) / 1000.0 }
            return listOf(NrLeg(primary, primary = true, up, down, downlink)) + secondary
        }
    }

    /**
     * NR carriers for the diag view. Scheduled amounts (the slot records the helper sums) are per carrier from
     * helper v26 ([pairCarriers]); before that the whole group sat on the primary cell, with each cell's own RBs (28)
     * once there are SCells. Uplink likewise from helper v31 ([upCarriers]): with UL CA each carrier has its own
     * PUSCH, grants and power; before that the group's sat on the primary cell.
     */
    private fun nrDiag(legs: List<NrLeg>, scheduled: Scheduled, state: SdmState): List<DiagNrCarrier> {
        val several = legs.size > 1
        val paired = pairCarriers(legs, scheduled.nrCarriers, lastCarriers(legs, state))
        val ranked = rankedCarriers(legs, paired, scheduled.nrRanks, state)
        val byCarrierUp = scheduled.nrUpCarriers.isNotEmpty()
        val upOf = if (byCarrierUp) upCarriers(legs, ranked, scheduled.nrUpCarriers) else emptyMap()
        return legs.mapIndexed { index, leg ->
            val c = leg.carrier
            val first = leg.primary
            val mine = paired[index]?.let { scheduled.nrCarriers.getOrNull(it) }
            val down = mine ?: scheduled.nrDown.takeIf { first && scheduled.nrCarriers.isEmpty() }
            val mineUp = upOf[index]?.let { scheduled.nrUpCarriers.getOrNull(it) }
            val up = if (byCarrierUp) mineUp?.up else scheduled.nrUp.takeIf { first }
            // Channel power: the carrier's own (v31); before that, all carriers' records together on the primary cell.
            val power = if (byCarrierUp) mineUp?.power else scheduled.nrPower.takeIf { first }
            // The primary cell's last downlink rank, for helpers before item 8 (v25).
            val rank = scheduled.nrPower.takeIf { first }?.rank
            val own = leg.downlink
            val config = c.config
            DiagNrCarrier(
                cc = index, pcell = first, pci = c.pci, arfcn = c.arfcn.toLong(),
                dlArfcn = config?.downArfcn?.toLong(), band = c.band,
                bandwidthMhz = config?.downMhz, scsKhz = config?.scsKhz, maxLayers = null,
                rsrp = c.rsrp, rsrq = c.rsrq, sinr = c.sinr,
                cqi = own?.cqi, ri = ranked[index]?.let { scheduled.nrRanks.getOrNull(it) } ?: rank, transportBlocks = down?.blocks ?: 0,
                mbps = leg.downMbps ?: 0.0, ulMbps = leg.upMbps?.takeIf { first || it > 0 },
                bler = own?.bler ?: down?.bler, mcs = down?.mcs,
                rbs = mine?.rbs ?: if (several) own?.rbs ?: down?.rbs else down?.rbs ?: own?.rbs, layers = down?.layers,
                modulation = down?.modulation, rxAntennas = c.rsrpRx.count { it != null }.takeIf { it > 0 },
                rsrpRx = c.rsrpRx.takeIf { it.isNotEmpty() }, sinrRx = c.sinrRx.takeIf { it.isNotEmpty() },
                ulRbs = up?.rbs, ulMcs = up?.mcs, ulModulation = up?.modulation, ulBler = up?.bler,
                // Uplink rank: the most layers a PUSCH used over the window (helper v28).
                ulLayers = up?.layers,
                // PUSCH by each transmission's own power (0xF1 11, 0.1 dB) where the scheduler's records came.
                ulPower = up?.power ?: power?.pusch, ulPucch = power?.pucch, ulSrs = power?.srs,
                mods = down?.mods, ulMods = up?.mods,
                ulArfcn = config?.upArfcn?.toLong(),
                dlGrants = down?.grants, ulGrants = up?.grants, ssb = c.beam,
                ulMacMbps = leg.upMbps?.takeIf { first || it > 0 }, ulPhyMbps = up?.mbps,
                dlPhyMbps = down?.mbps, dlMacMbps = leg.downMbps,
                csiSinr = scheduled.nrCsiSinr?.let { csiSinr(legs, index, it) },
                csiRsrp = c.rsrpRx.filterNotNull().filter { it > NO_ANTENNA_DBM }.takeIf { it.isNotEmpty() }?.average(),
            )
        }
    }

    /** A receive antenna at or below this is not counted, dBm. */
    private const val NO_ANTENNA_DBM = -140.0

    /** RBs of an NR carrier bandwidth at its SCS (TS 38.101-1 table 5.3.2-1); null for a pair not listed. */
    internal fun nrRbs(mhz: Int, scsKhz: Int): Int? = when (scsKhz) {
        15 -> mapOf(5 to 25, 10 to 52, 15 to 79, 20 to 106, 25 to 133, 30 to 160, 35 to 188, 40 to 216, 45 to 242, 50 to 270)
        30 -> mapOf(5 to 11, 10 to 24, 15 to 38, 20 to 51, 25 to 65, 30 to 78, 35 to 92, 40 to 106, 45 to 119, 50 to 133, 60 to 162,
            70 to 189, 80 to 217, 90 to 245, 100 to 273)
        60 -> mapOf(10 to 11, 15 to 18, 20 to 24, 25 to 31, 30 to 38, 35 to 44, 40 to 51, 45 to 58, 50 to 65, 60 to 79, 70 to 93,
            80 to 107, 90 to 121, 100 to 135)
        else -> emptyMap()
    }[mhz]

    /**
     * Maps the PHY's carriers (helper v26: [carriers] by index, 0 = primary cell) to [legs], by leg position. The slot
     * records number SCells their own way, not by the RRC index that metric 13 and 0xF2 28 use, and the firmware
     * sends no mapping (metric 70). So an SCell gets the carrier whose mean RBs are closest to what 28 counted over
     * the same second, never one with more RBs than the SCell's bandwidth allows. An SCell without RBs from 28 keeps
     * the carrier it was last paired with ([last], by leg position) and avoids one remembered for another SCell; with
     * nothing remembered carriers go in order, after the SCells 28 counted. An SCell left without a carrier had
     * nothing scheduled. Order alone is not enough: it can put 67 uplink RBs on a 10 MHz n28 that has 52.
     */
    internal fun pairCarriers(legs: List<NrLeg>, carriers: List<Granted?>, last: Map<Int, Int> = emptyMap()): Map<Int, Int> {
        val paired = HashMap<Int, Int>()
        val primary = legs.indexOfFirst { it.primary }
        if (primary >= 0 && carriers.getOrNull(0) != null) paired[primary] = 0
        val scells = legs.indices.filter { !legs[it].primary }
        val free = (1 until carriers.size).filter { carriers[it] != null }
        if (scells.isEmpty() || free.isEmpty()) return paired
        fun fits(leg: NrLeg, carrier: Granted): Boolean {
            val config = leg.carrier.config ?: return true
            val most = config.downMhz?.let { mhz -> config.scsKhz?.let { nrRbs(mhz, it) } } ?: return true
            return (carrier.rbs ?: 0.0) <= most + 1
        }
        // Without 28's RBs: the carrier remembered for this SCell costs nothing, an unremembered one a guess, one
        // remembered for another SCell (or while this SCell's is elsewhere) more.
        fun remembered(scell: Int, k: Int): Double = when (last[scell]) {
            k -> 0.0
            null -> if (last.any { (leg, carrier) -> carrier == k && leg != scell }) ELSEWHERE else GUESS
            else -> ELSEWHERE
        }
        // Try every assignment (a carrier per SCell, or none: -1) and keep the cheapest; there are few carriers.
        var best: List<Int>? = null
        var bestCost = Double.MAX_VALUE
        fun walk(at: Int, chosen: List<Int>, cost: Double) {
            if (cost >= bestCost) return
            if (at == scells.size) { best = chosen; bestCost = cost; return }
            val leg = legs[scells[at]]
            val own = leg.downlink?.rbs
            for (k in free) {
                if (k in chosen) continue
                val carrier = carriers[k]!!
                if (!fits(leg, carrier)) continue
                // RB difference where 28 counted them, else the memory cost; a tiny order cost only breaks ties.
                val apart = if (own != null && carrier.rbs != null) Math.abs(carrier.rbs - own) else remembered(scells[at], k)
                walk(at + 1, chosen + k, cost + apart + 0.001 * Math.abs(free.indexOf(k) - at))
            }
            walk(at + 1, chosen + -1, cost + 1000.0)
        }
        walk(0, emptyList(), 0.0)
        best?.forEachIndexed { n, k -> if (k >= 0) paired[scells[n]] = k }
        return paired
    }

    /**
     * Cost, in RBs, of a carrier for an SCell without RBs from 28 ([pairCarriers]): [GUESS] with nothing remembered,
     * [ELSEWHERE] against a memory. Above the gap between 28 and the right carrier over the same second (up to about
     * 20), so an SCell 28 counted gets its carrier first instead of an uncounted SCell taking it for free. Below the
     * gap between carriers of different bandwidths, so 28's counts still decide.
     */
    private const val GUESS = 10.0
    private const val ELSEWHERE = 20.0

    /**
     * Maps each leg to the PHY carrier it transmits on (helper v31, [carriers] by that index): the primary cell to
     * carrier 0, an SCell to its downlink carrier ([rankedCarriers]: a serving cell is one carrier both ways, named
     * alike in the records). Metric 13 counts by RRC index, so it tells which SCell sent: one it counted whose
     * carrier sent nothing swaps with an SCell it counted no uplink for whose carrier did send (while an SCell's
     * downlink is idle the downlink pairing has only memory or order to go by), and one it counted with no carrier
     * takes unused sending carriers in order. The primary cell is always carrier 0, not the first carrier that sent
     * in the window (that may be an SCell's when the PCell sent nothing).
     */
    internal fun upCarriers(legs: List<NrLeg>, ranked: Map<Int, Int>, carriers: List<UpCarrier?>): Map<Int, Int> {
        val of = HashMap<Int, Int>()
        legs.forEachIndexed { i, leg -> (if (leg.primary) 0 else ranked[i])?.let { of[i] = it } }
        fun sent(k: Int?) = k != null && carriers.getOrNull(k)?.up != null
        fun counted(i: Int) = !legs[i].primary && (legs[i].upMbps ?: 0.0) > 0
        for (i in legs.indices) {
            if (!counted(i) || sent(of[i])) continue
            val other = legs.indices.firstOrNull { j -> !legs[j].primary && !counted(j) && sent(of[j]) } ?: continue
            val mine = of[i]
            of[i] = of.getValue(other)
            if (mine != null) of[other] = mine else of.remove(other)
        }
        val left = (1 until carriers.size).filter { k -> sent(k) && k !in of.values }.toMutableList()
        for (i in legs.indices) if (i !in of && counted(i) && left.isNotEmpty()) of[i] = left.removeAt(0)
        return of
    }

    private fun cellKey(leg: NrLeg): Long = (leg.carrier.arfcn.toLong() shl 16) or (leg.carrier.pci.toLong() and 0xFFFF)

    /** SCells' remembered carriers ([SdmState.carrierOf], the stream's) by position in [legs], for [pairCarriers]. */
    private fun lastCarriers(legs: List<NrLeg>, state: SdmState): Map<Int, Int> = synchronized(state) {
        legs.indices.filter { !legs[it].primary }.mapNotNull { i -> state.carrierOf[cellKey(legs[i])]?.let { i to it } }.toMap()
    }

    /**
     * Each leg's carrier for its rank, which the phone reports for an idle SCell too (rank 1 then): the [paired] one;
     * for an SCell with nothing scheduled, the carrier its RBs last paired it with, else the remaining carriers in
     * order. A pairing by RBs (0xF2 28 counted the SCell's) is remembered for this, in the stream's [state].
     */
    internal fun rankedCarriers(legs: List<NrLeg>, paired: Map<Int, Int>, ranks: List<Int?>, state: SdmState): Map<Int, Int> = synchronized(state) {
        val carrierOf = state.carrierOf
        val ranked = HashMap(paired)
        legs.forEachIndexed { i, leg -> paired[i]?.let { if (!leg.primary && leg.downlink?.rbs != null) carrierOf[cellKey(leg)] = it } }
        val primary = legs.indexOfFirst { it.primary }
        if (primary >= 0 && primary !in ranked && ranks.getOrNull(0) != null) ranked[primary] = 0
        val left = (1 until ranks.size).filter { ranks[it] != null && it !in paired.values }.toMutableList()
        for (i in legs.indices) {
            if (legs[i].primary || i in ranked) continue
            val k = carrierOf[cellKey(legs[i])]?.takeIf { it in left } ?: left.firstOrNull() ?: continue
            ranked[i] = k
            left.remove(k)
        }
        ranked
    }

    /** Helper item 9 (v27): CSI-RS SINR measurements by number of chains (1…4): count and sum (dB). */
    class CsiSinrs(val counts: List<Int>, val sums: List<Int>) {
        fun mean(chains: Int): Double? = counts.getOrNull(chains - 1)?.takeIf { it > 0 }?.let { sums[chains - 1].toDouble() / it }
        fun all(): Double? = counts.sum().takeIf { it > 0 }?.let { sums.sum().toDouble() / it }
    }

    fun nrCsiSinr(p: Bytes): CsiSinrs? = CsiSinrs(List(4) { p.u32(4 + 8 * it) }, List(4) { p.u32(8 + 8 * it) }).takeIf { it.all() != null }

    /**
     * A leg's CSI-SINR (0xF1 10, the best chain's). The records name no carrier, so only with a single carrier, which
     * owns them all; chain counts do not tell carriers apart either. With SCells: none.
     */
    internal fun csiSinr(legs: List<NrLeg>, index: Int, sums: CsiSinrs): Double? = if (legs.size == 1 && index == 0) sums.all() else null

    /** The rank each PHY carrier last reported (item 8's thirteenth word), scheduled or not. */
    fun nrCarrierRanks(p: Bytes): List<Int?> = (0 until 4).map { k -> p.u32(4 + 52 * k + 48).takeIf { it in 1..8 } }

    // ── LTE PHY cell info (0x02): serving cell levels and measured neighbours ───────────────────────

    private class Neighbour(
        val rat: Rat, val arfcn: Int, val pci: Int, val rsrp: Double?, val rsrq: Double?, val rssi: Double?,
        val sinr: Double? = null, val band: Int? = null, val beam: Int? = null,
    )
    private class Serving(val plmn: Int?, val earfcn: Int, val pci: Int, val rsrp: Double?, val rsrq: Double?, val rssi: Double?, val neighbours: List<Neighbour>)

    /** PLMN, a word, EARFCN, PCI, a half, RSSI, a half, RSRP, RSRQ, neighbour count, then each (ICD 5.40+). */
    private fun cellInfo(p: Bytes, icd: Int): Serving? {
        if (icd in 1 until 540 || p.size < 20) return null
        val earfcn = p.u32(8)
        if (earfcn <= 0) return null
        val count = p.u8(28)
        val neighbours = ArrayList<Neighbour>()
        for (index in 0 until minOf(count, 32)) {
            val at = 29 + index * 21
            if (at >= p.size) break
            val type = p.u8(at)
            // Neighbour type numbers by interface version, three generations. The oldest was also seen on an Exynos
            // 2200 (ICD 7.00), where type 0 rows were the LTE cells Android listed on the same channels.
            val rat = when {
                icd == 0 || icd >= 900 -> when (type) { 0 -> Rat.LTE; 6 -> Rat.NR; else -> null }
                icd >= 703 -> when (type) { 0 -> Rat.GSM; 1 -> Rat.WCDMA; 2 -> Rat.LTE; 6 -> Rat.NR; else -> null }
                else -> when (type) { 0, 2 -> Rat.LTE; 1 -> Rat.WCDMA; 3 -> Rat.GSM; 6 -> Rat.NR; else -> null }
            } ?: continue
            neighbours += Neighbour(
                rat, p.u32(at + 1), p.u16(at + 5),
                rsrp = level(p.u32(at + 11)), rsrq = level(p.u32(at + 15)), rssi = level(p.u16(at + 9)),
            )
        }
        // Not measured yet (a cell just taken, a lock): RSRP and RSSI both −141.00, RSRQ −20.00. RSRP −141 alone is a
        // real reading of a weak cell at the modem's floor.
        val measured = !(p.u32(20) == SERVING_NOT_MEASURED && p.s16(16) == -SERVING_NOT_MEASURED)
        return Serving(
            plmn = p.u32(0).takeIf { it in 1000..999999 }, earfcn = earfcn, pci = p.u16(12),
            rsrp = level(p.u32(20)).takeIf { measured }, rsrq = level(p.u32(24)).takeIf { measured },
            rssi = p.s16(16).takeIf { it < 0 && measured }?.let { it / 100.0 },
            neighbours = neighbours,
        )
    }

    /** Serving RSRP and RSSI while the modem has no measurement: −141.00 dB. */
    private const val SERVING_NOT_MEASURED = 14_100

    /** Levels are hundredths of a dB below zero; 0 means nothing, and "none" goes down to −200. */
    private fun level(hundredths: Int): Double? = hundredths.takeIf { it in 1 until 20_000 }?.let { -it / 100.0 }

    // ── NR metrics (common 0xF1): the SCG and measured NR cells ────────────────────────────────────
    // Levels are signed hundredths of a dB; −204 dB means "none". Layouts from an Exynos 5400.

    class NrCarrier(
        val arfcn: Int, val pci: Int, val band: Int?, val beam: Int?,
        val rsrp: Double?, val rsrq: Double?, val sinr: Double?, val rssi: Double?,
        val rsrpRx: List<Double?>, val sinrRx: List<Double?>,
        /** An SCell's serving-cell index (from 35): metric 13 and 0xF2 28 number the cell by it. */
        val index: Int? = null,
        /** Carrier configuration (bandwidth, channels): primary cell's from 44 / 55, an SCell's from 0xF2 40 / 42. */
        val config: NrConfig? = null,
    ) {
        fun with(config: NrConfig?) = NrCarrier(arfcn, pci, band, beam, rsrp, rsrq, sinr, rssi, rsrpRx, sinrRx, index, config)

        /** As the primary cell: the first configuration whose carrier holds its SSB. */
        fun asPrimary(options: List<NrConfig>): NrCarrier = with(options.firstOrNull { it.holds(arfcn) })

        /** As an SCell: its own record, by index when 35 gave one and by PCI, with the SSB inside the carrier. */
        fun asScell(scells: List<ScellConfig>): NrCarrier =
            with(scells.firstOrNull { it.fits(index, pci) && it.config.holds(arfcn) }?.config)
    }

    /** An SCell's configuration from 0xF2 40 / 42. */
    class ScellConfig(val index: Int?, val pci: Int, val config: NrConfig) {
        /** Whether it is SCell [cell]'s ([cellPci]) by index and PCI; older interfaces: no index, PCI's low byte. */
        fun fits(cell: Int?, cellPci: Int): Boolean =
            if (index == null) pci == (cellPci and 0xFF) else (cell == null || index == cell) && pci == cellPci
    }

    /**
     * Whether 42 is an older interface's serving cell list ([NR_SERVING_OLDER]), laid out like interface 9's 43
     * ([nrServing]): its first cell has a PCI and an SSB channel, or it holds none (group released).
     */
    internal fun servingListAt42(p: Bytes): Boolean {
        val count = p.u32(4)
        return count == 0 || (count in 1..16 && p.u32(8) in 0..1007 && p.u32(12) in 1..3_279_165 && p.u16(16) in 1..512)
    }

    /**
     * 0xF2 173 on an older interface, an SCell's configuration (Exynos 2200, ICD 7.00): metric number, count, then
     * words: one, band, PCI, DL bandwidth (MHz), two, SCS (kHz), two, DL NR-ARFCN. It has no serving-cell index and
     * keeps only the PCI's low byte (146 for 914), so matching goes by that byte and the carrier holding the SSB.
     * Only ever seen with one SCell: where a second would sit is unknown, so it is not read.
     */
    internal fun olderScellConfigs(p: Bytes): List<ScellConfig> {
        val pci = p.u32(16)
        if (p.u32(4) !in 1..16 || pci !in 0..255 || p.u32(12) !in 1..512) return emptyList()
        val config = NrConfig(p.u32(20).takeIf { it in NR_WIDTHS }, null, p.u32(32).takeIf { it in NR_SCS }, null, p.u32(44).takeIf { it in 1..3_279_165 })
        return listOf(ScellConfig(index = null, pci, config))
    }

    /**
     * 0xF2 40 (the MCG's SCells, SA) and 42 (the SCG's, NSA): metric number, count (a half), then 24 bytes each:
     * serving-cell index, band, PCI, DL bandwidth (MHz; halves), two halves, SCS (kHz), a half, a word, DL NR-ARFCN
     * (not the SSB's). The bandwidth bounds an SCell's RBs in [pairCarriers].
     */
    fun scellConfigs(p: Bytes): List<ScellConfig> = (0 until minOf(p.u16(4), 16)).mapNotNull { k ->
        val at = 6 + k * 24
        val index = p.u16(at)
        val pci = p.u16(at + 4)
        if (index !in 1..31 || pci !in 0..1007) return@mapNotNull null
        ScellConfig(
            index, pci,
            NrConfig(p.u16(at + 6).takeIf { it in 1..400 }, null, p.u16(at + 12).takeIf { it in NR_SCS }, null, p.u32(at + 20).takeIf { it in 1..3_279_165 }),
        )
    }

    private fun hundredths(p: Bytes, at: Int): Double? = p.u32(at).takeIf { it > -20_000 && it < 10_000 && it != 0 }?.let { it / 100.0 }
    private fun signedHundredths(p: Bytes, at: Int): Double? = p.u32(at).takeIf { it > -20_000 && it < 10_000 }?.let { it / 100.0 }

    /**
     * Metric 35, the SCG's carriers: metric number, count, then 180 bytes each: serving-cell index (a half: 1, 2 … in
     * SA, 17, 18 … in NSA), SSB ARFCN, a word, PCI, band, a byte, best beam, RSRP, RSRQ, SINR, RSSI, four words, then
     * RSRP, RSRQ, SINR, RSSI per antenna. An SCell the modem does not measure has every level at −204 dB and beam 0:
     * then no beam either (0 is a valid beam).
     */
    fun nrCarriers(p: Bytes): List<NrCarrier> {
        val count = p.u32(4)
        return (0 until minOf(count, 8)).mapNotNull { index ->
            val at = 8 + index * 180
            val arfcn = p.u32(at + 2)
            if (arfcn <= 0 || at >= p.size) return@mapNotNull null
            fun rx(from: Int) = (0 until 4).map { signedHundredths(p, at + from + it * 4)?.takeIf { v -> v > -200 } }.dropLastWhile { it == null }
            val rsrp = hundredths(p, at + 20)?.takeIf { it > -200 }
            NrCarrier(
                arfcn = arfcn, pci = p.u32(at + 10), band = p.u32(at + 14).takeIf { it in 1..512 },
                beam = p.u8(at + 19).takeIf { rsrp != null && it < 64 },
                rsrp = rsrp, rsrq = hundredths(p, at + 24)?.takeIf { it > -200 },
                sinr = signedHundredths(p, at + 28)?.takeIf { it > -200 }, rssi = hundredths(p, at + 32)?.takeIf { it > -200 },
                rsrpRx = rx(52), sinrRx = rx(84), index = p.u16(at).takeIf { it in 1..31 },
            )
        }
    }

    /**
     * Metrics 13, 14, 15 (MAC, RLC, PDCP): metric number, then uplink and downlink kbps over the modem's last second
     * (MAC continues per carrier).
     */
    fun layerRates(mac: Bytes, rlc: Bytes?, pdcp: Bytes?): NrLayerRates {
        fun up(p: Bytes) = (p.u32(4).toLong() and 0xFFFFFFFFL) / 1000.0
        fun down(p: Bytes) = (p.u32(8).toLong() and 0xFFFFFFFFL) / 1000.0
        return NrLayerRates(down(mac), up(mac), rlc?.let(::down), rlc?.let(::up), pdcp?.let(::down), pdcp?.let(::up))
    }

    /** Metrics 13, 14 and 15 as corrected by [nrCounted]. */
    class NrCounted(val mac: Bytes, val rlc: Bytes?, val pdcp: Bytes?)

    /** How far 13's and 14's totals may differ before one is taken as counting a second twice: a tenth plus this. */
    private const val SLACK_KBPS = 5_000L

    /** 14 and 15 belong to 13's report when they came this close (usually within 1 ms; sometimes not at all). */
    private const val SAME_REPORT_MS = 150

    /**
     * Metrics 13, 14 and 15 corrected so each reads one second's worth.
     *
     * Sometimes the modem does not reset a counter at the second boundary, and that report includes the previous one
     * too (a second at double speed, more if it repeats). Each counter misses on its own seconds: 13's total, one of
     * 13's cells, 14's total. Otherwise 13's and 14's downlink totals agree to the Mbit/s (MAC SDUs are RLC PDUs) and
     * 13's cells add up to its total. So a total well above the other, or cells summing well above the total, lose
     * what the counter kept: its value in the previous report ([lastMac], [lastRlc]), which then matches the excess
     * within a tenth; otherwise (no previous report from the last second) the excess itself, a total taking the
     * other's value and the cells taking it from the largest cell. 14 is compared only when it came with 13
     * (sometimes it is the second before's). Uplinks are not compared: they agree less well and stay small.
     *
     * Sometimes, too, the modem skips a second's report (about one in a hundred, mostly at low traffic) and the next
     * one counts both seconds for all three metrics: a report two or three seconds after the previous one is divided
     * per second.
     */
    fun nrCounted(mac: SdmItem, rlc: SdmItem?, pdcp: SdmItem?, lastMac: SdmItem?, lastRlc: SdmItem?, nsa: Boolean, primaryListed: Boolean = nsa): NrCounted {
        fun kbps(p: Bytes, at: Int) = p.u32(at).toLong() and 0xFFFFFFFFL
        fun above(value: Long, other: Long) = value > other + other / 10 + SLACK_KBPS
        fun near(a: Long, b: Long) = Math.abs(a - b) <= maxOf(a, b) / 10 + SLACK_KBPS
        fun same(item: SdmItem?) = item?.takeIf { Math.abs(it.ageMs - mac.ageMs) <= SAME_REPORT_MS }
        // The previous report, if it is from one second earlier.
        fun before(last: SdmItem?, now: SdmItem) = last?.takeIf { it.ageMs - now.ageMs in 500..1_500 }?.let { Bytes(it.bytes) }
        // 2–3 s after the previous report: the modem skipped one or two, and this one counts their seconds too.
        val seconds = lastMac?.let { it.ageMs - mac.ageMs }?.takeIf { it in 1_501..3_500 }?.let { Math.round(it / 1000.0).toInt() } ?: 1
        fun perSecond(p: Bytes, words: List<Int>): Bytes =
            if (seconds == 1) p else words.fold(p) { out, at -> out.withU32(at, kbps(p, at) / seconds) }
        val raw = Bytes(mac.bytes)
        // 13's words: totals up and down, the primary cell's, then each set-up cell's (from 20 + 9 × index).
        val cellWords = (1..31).filter { raw.u8(20 + 9 * it) == 1 }.flatMap { listOf(21 + 9 * it, 25 + 9 * it) }
        val m = perSecond(raw, listOf(4, 8, 12, 16) + cellWords)
        val sameRlc = same(rlc)
        var outRlc = rlc?.let { Bytes(it.bytes) }?.let { if (sameRlc != null) perSecond(it, listOf(4, 8)) else it }
        val outPdcp = pdcp?.let { Bytes(it.bytes) }?.let { if (same(pdcp) != null) perSecond(it, listOf(4, 8)) else it }
        val lastM = before(lastMac, mac)
        // The corrected total for [value] next to [other]; null if it is right or the overshoot is not its last report.
        fun counted(value: Long, other: Long, last: Long?): Long? = when {
            !above(value, other) -> null
            last == null -> other
            near(last, value - other) && value >= last -> value - last
            else -> null
        }
        var outMac = m
        var total = kbps(m, 8)
        if (sameRlc != null && outRlc != null) {
            val ofRlc = kbps(outRlc, 8)
            val fixed = counted(total, ofRlc, lastM?.let { kbps(it, 8) })
            val fixedRlc = if (fixed == null) counted(ofRlc, total, before(lastRlc, sameRlc)?.let { kbps(it, 8) }) else null
            if (fixed != null) {
                total = fixed
                outMac = outMac.withU32(8, fixed)
            }
            if (fixedRlc != null) outRlc = outRlc.withU32(8, fixedRlc)
        }
        // Cell downlinks: the primary cell's at 16, an SCell's at 25 + 9 × index ([macScells]).
        val at = listOf(16) + macScells(m, nsa, primaryListed).map { 25 + 9 * it.index }
        val values = at.map { kbps(m, it) }
        val sum = values.sum()
        if (above(sum, total)) {
            val excess = sum - total
            val k = if (lastM != null) {
                at.indices.filter { values[it] >= kbps(lastM, at[it]) }.minByOrNull { Math.abs(kbps(lastM, at[it]) - excess) }
                    ?.takeIf { near(kbps(lastM, at[it]), excess) }
            } else {
                values.indices.maxByOrNull { values[it] }?.takeIf { values[it] >= excess }
            }
            if (k != null) outMac = outMac.withU32(at[k], values[k] - (lastM?.let { kbps(it, at[k]) } ?: excess))
        }
        return NrCounted(outMac, outRlc, outPdcp)
    }

    // ── LTE above the PHY: RLC (0x4B) and PDCP (0x4C) bytes per window ─────────────────────────────
    // Both arrive in the same millisecond every 0.96 s. A bearer's PDCP bytes equal its RLC bytes, which tells the
    // directions apart (seen on an Exynos 5400 in NSA).

    /** A layer's bytes over the modem's window, data bearers up and down. */
    class LayerBytes(val up: Long, val down: Long)

    /**
     * 0x4B, RLC: signalling bearer counts up and down, data bearer counts up and down (a byte each); then each
     * signalling bearer up, then down (10 bytes: id, 0xFF, PDUs and bytes as halves, two halves), each data bearer up
     * (28 bytes) and down (40): id, two bytes, RLC mode (2 acknowledged), PDUs (u32), bytes (u32), unread words. A
     * split bearer's LTE leg is among them.
     */
    fun rlcBytes(p: Bytes): LayerBytes? {
        if (p.size < 4 || (0 until 4).any { p.u8(it) > 8 }) return null
        val up = p.u8(2)
        val from = 4 + 10 * (p.u8(0) + p.u8(1))
        fun bytes(at: Int, count: Int, size: Int) = (0 until count).sumOf { p.u32(at + it * size + 8).toLong() and 0xFFFFFFFFL }
        return LayerBytes(up = bytes(from, up, 28), down = bytes(from + 28 * up, p.u8(3), 40))
    }

    /** PDCP bytes and the window they were counted over, up and down (ms). */
    class PdcpBytes(val bytes: LayerBytes, val upMs: Int, val downMs: Int)

    /**
     * 0x4C, PDCP: window up and down (ms: 960, sometimes 959), data bearer counts up and down (a byte each), two
     * bytes, then each bearer up, then down (20 bytes: id, three bytes, PDUs, bytes, two words). In NSA a split
     * bearer's PDCP is NR's, so LTE's records count only LTE-only traffic (mostly nothing).
     */
    fun pdcpBytes(p: Bytes): PdcpBytes? {
        if (p.size < 10 || p.u8(8) > 8 || p.u8(9) > 8) return null
        val up = p.u8(8)
        fun bytes(at: Int, count: Int) = (0 until count).sumOf { p.u32(at + it * 20 + 8).toLong() and 0xFFFFFFFFL }
        fun window(at: Int) = p.u32(at).takeIf { it in 100..5_000 } ?: WINDOW_MS
        return PdcpBytes(LayerBytes(up = bytes(12, up), down = bytes(12 + 20 * up, p.u8(9))), window(0), window(4))
    }

    /** Window of 0x4B and 0x4C when 0x4C does not give it (as on an Exynos 5400). */
    private const val WINDOW_MS = 960

    /**
     * LTE throughput by layer, Mbit/s: MAC from the carriers' own rates (0x19, the same counter as the PHY's on
     * Shannon), RLC and PDCP from 0x4B and 0x4C bytes over the window 0x4C gives. Null without the RLC item (helper
     * before v21).
     */
    fun lteLayerRates(carriers: List<Carrier>, rlc: Bytes?, pdcp: Bytes?): NrLayerRates? {
        val ofRlc = rlc?.let { rlcBytes(it) } ?: return null
        val ofPdcp = pdcp?.let { pdcpBytes(it) }
        val upMs = ofPdcp?.upMs ?: WINDOW_MS
        val downMs = ofPdcp?.downMs ?: WINDOW_MS
        fun mbps(bytes: Long, ms: Int) = bytes * 8.0 / ms / 1000.0
        return NrLayerRates(
            macDown = carriers.sumOf { it.dlKbps } / 1000.0, macUp = carriers.sumOf { it.ulKbps } / 1000.0,
            rlcDown = mbps(ofRlc.down, downMs), rlcUp = mbps(ofRlc.up, upMs),
            pdcpDown = ofPdcp?.let { mbps(it.bytes.down, downMs) }, pdcpUp = ofPdcp?.let { mbps(it.bytes.up, upMs) },
        )
    }

    /** NR downlink of the last report: BLER (%), RBs per slot, wideband CQI. */
    class NrDownlink(val bler: Double?, val rbs: Double?, val cqi: Int?)

    /**
     * Metric 28 of 0xF2, several times a second: metric number, two bytes, SIM slot ([NR_DOWNLINK_SIM]), serving cell
     * index, a byte, BLER %, a word, RBs, three words, CQI. BLER is not given without RBs.
     */
    fun nrDownlink(p: Bytes): NrDownlink {
        val rbs = p.u32(17).takeIf { it in 1..275 }
        return NrDownlink(
            bler = p.u32(9).takeIf { rbs != null && it in 0..100 }?.toDouble(),
            rbs = rbs?.toDouble(),
            cqi = p.u16(33).takeIf { it in 1..15 },
        )
    }

    // ── What the schedulers gave: resource blocks, MCS, modulation ─────────────────────────────────

    private val ORDERS = mapOf(2 to "QPSK", 4 to "16QAM", 6 to "64QAM", 8 to "256QAM", 10 to "1024QAM")

    /** A downlink or uplink over the last window; null fields where nothing was scheduled. */
    class Granted(
        val rbs: Double?, val mcs: Double?, val modulation: String?, val bler: Double?, val blocks: Int,
        val layers: Double? = null, val mods: List<Long>? = null, val power: Double? = null,
        /** Bits of transport blocks received (down) or sent including repeats (up), Mbit/s: every slot is logged, so
         *  this is the PHY rate. */
        val mbps: Double? = null,
        /** LTE down: the codewords the carrier got in the window (none, one at rank 1, or two). */
        val codewords: List<Codeword> = emptyList(),
        /** LTE down: how many of the modem's records (0x12) over the window the carrier was scheduled in. */
        val records: Int = 0,
        /** LTE down: the most ms (1 ms TTIs) those records' block counts can cover; 0 if unknown. */
        val window: Int = 0,
        /** NR: the scheduler's assignments (down) or grants (up) per second. */
        val grants: Double? = null,
        /** NR down per carrier (helper v26): the rank the phone last reported for the carrier (0xF1 1). */
        val rank: Int? = null,
    )

    /**
     * One codeword of an LTE downlink (0x12): index 0 or 1, MCS (29…31 request a retransmission), modulation order,
     * all of one TTI. Over a second ([lteDownSecond]): mean MCS ([meanMcs], [mcs] rounded; 31 when every block was
     * retransmitted), the most frequent order, and how many of the second's records named the codeword ([records]).
     */
    class Codeword(val index: Int, val mcs: Int, val order: Int, val meanMcs: Double? = null, val records: Int = 1)

    /** TS 36.213 table 7.1.7.1-1 (up to 64QAM): TBS index for MCS 0…28. */
    private val ITBS_64 = intArrayOf(0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 9, 10, 11, 12, 13, 14, 15, 15, 16, 17, 18, 19, 20, 21, 22, 23, 24, 25, 26)

    /** TS 36.213 table 7.1.7.1-1A (up to 256QAM): TBS index for MCS 0…27 (TBS index 26 does not occur). */
    private val ITBS_256 = intArrayOf(0, 2, 4, 6, 8, 10, 11, 12, 13, 14, 15, 16, 17, 18, 19, 20, 21, 22, 23, 24, 25, 27, 28, 29, 30, 31, 32, 33)

    /**
     * TS 36.213 table 7.1.7.2.1-1, the 100-RB column, by TBS index 0…33. Both codewords get the same RBs, so one
     * column suffices for their shares of a carrier's rate: within 3 points of the full table from 6 RBs on.
     */
    private val TBS_100 = intArrayOf(
        2792, 3624, 4584, 5736, 7224, 8760, 10296, 12216, 14112, 15840, 17568, 19848, 22920, 25456, 28336, 30576, 32856,
        36696, 39232, 43816, 46888, 51024, 55056, 57336, 61664, 63776, 75376, 66592, 71112, 73712, 78704, 81176, 84760, 97896,
    )

    private fun order64(mcs: Int): Int = when (mcs) { in 0..9 -> 2; in 10..16 -> 4; in 17..28 -> 6; else -> 0 }
    private fun order256(mcs: Int): Int = when (mcs) { in 0..4 -> 2; in 5..10 -> 4; in 11..19 -> 6; in 20..27 -> 8; else -> 0 }

    /**
     * Splits a carrier's downlink rate between codewords 0 and 1. Shannon counts the rate per carrier only, so each
     * codeword's share follows its transport block size: TBS index from its MCS (in the table the modulation orders
     * fit; 64QAM when both fit), times its layers at ranks 3 and 4 (codeword 1 takes two at rank 3, both at rank 4);
     * codeword 1's also times [second], the share of the TTIs it came in ([secondShare]). A retransmitted codeword
     * (MCS 29…31) gets the other's size. Null without a codeword.
     */
    fun codewordShares(words: List<Codeword>, rank: Int?, second: Double = 1.0): List<Double>? {
        if (words.isEmpty()) return null
        if (words.size == 1) return List(2) { if (it == words[0].index) 1.0 else 0.0 }
        val to256 = words.any { order256(it.mcs) == it.order && order64(it.mcs) != it.order }
        fun size(word: Codeword): Int? = (if (to256) ITBS_256 else ITBS_64).getOrNull(word.mcs)?.let { TBS_100[it] }
        val sizes = words.map(::size)
        val known = sizes.filterNotNull()
        val layers = { index: Int -> when (rank) { 3 -> if (index == 0) 1 else 2; 4 -> 2; else -> 1 } }
        val weights = DoubleArray(2)
        words.forEachIndexed { n, word ->
            weights[word.index] = (sizes[n] ?: known.firstOrNull() ?: 1).toDouble() * layers(word.index) * (if (word.index == 1) second else 1.0)
        }
        val sum = weights.sum()
        return weights.map { it / sum }
    }

    /**
     * The longest a 0x12 record's block counts were seen to cover, ms: firmware sends the record every 200 ms or every
     * second, each counting since the one before.
     */
    private const val RECORD_MS_MAX = 1_000

    /**
     * The most ms [records] 0x12 records of a [span] ms second can cover, for helpers that do not measure it (before
     * v37): n records a period apart fit in a span only with a period up to span / (n − 1).
     */
    internal fun recordsWindow(records: Long, span: Long): Long =
        if (records >= 2 && span > 0) minOf(records * RECORD_MS_MAX, (records * span + records - 2) / (records - 1)) else records * RECORD_MS_MAX

    /**
     * The share of an LTE carrier's scheduled TTIs that carried codeword 1, 0…1; null without a codeword. A 0x12
     * record names the codewords of one TTI only, so the records naming codeword 1 are a sample of one to five a
     * second. Its block count covers every TTI since the record before, at most two a TTI, so blocks beyond one a TTI
     * over the [Granted.window] came in pairs: a floor the sample is raised to, as one TTI misses pairs on a busy
     * carrier. More than two a TTI is no real count (an SCell's counter while the CA list is reordered): no floor.
     */
    fun secondShare(down: Granted): Double? {
        if (down.codewords.isEmpty() || down.records <= 0) return null
        val named = (down.codewords.firstOrNull { it.index == 1 }?.records ?: 0).toDouble() / down.records
        val window = down.window
        val floor = if (window > 0 && down.blocks <= 2L * window) down.blocks.toDouble() / window - 1 else 0.0
        return maxOf(named, floor).coerceIn(0.0, 1.0)
    }

    /**
     * An LTE carrier's mean layers over its scheduled TTIs. The modem counts none: one codeword maps to one layer, two
     * to as many as the rank (TS 36.211 6.3.3.2: 1 + 1, 1 + 2 at rank 3, 2 + 2 at rank 4), the second one in
     * [secondShare] of the TTIs. Null without a codeword.
     */
    fun lteLayers(down: Granted, rank: Int?): Double? {
        val second = secondShare(down) ?: return null
        return 1 + second * (maxOf(2, rank ?: 2) - 1)
    }

    class Scheduled(
        val nrDown: Granted?, val nrUp: Granted?, val lteDown: List<Granted?>, val lteUp: Granted?, val nrPower: NrPower? = null,
        /** LTE up on the SCells with an uplink (UL CA), in 0x13's order. */
        val lteUpScells: List<Granted?> = emptyList(),
        /** NR downlink per PHY carrier (helper v26), 0 = primary cell; empty from older helpers. */
        val nrCarriers: List<Granted?> = emptyList(),
        /** The rank each of those carriers last reported, scheduled or not (v26). */
        val nrRanks: List<Int?> = emptyList(),
        /** CSI-RS SINR by chains (helper v27). */
        val nrCsiSinr: CsiSinrs? = null,
        /** NR uplink per PHY carrier (helper v31), 0 = primary cell; empty from older helpers. */
        val nrUpCarriers: List<UpCarrier?> = emptyList(),
    )

    /** A carrier's uplink over about a second (helper v31): what it sent (null: nothing) and its channel power. */
    class UpCarrier(val up: Granted?, val power: NrPower?)

    /** NR uplink transmit power by channel over about a second, dBm (mean of the records); primary cell's last rank. */
    class NrPower(val pusch: Double?, val pucch: Double?, val srs: Double?, val rank: Int? = null)

    /**
     * The helper's sum of 0xF1 1 ("NR PHY Debug Statistics") over about a second: span in ms, then for PUSCH, PUCCH
     * and SRS the number of records with that channel's power, their sum and the last value, whole dBm. The modem
     * writes 0 for a channel not sent; those are not counted. Layout from an Exynos 5400 (SA n28).
     */
    fun nrPower(p: Bytes): NrPower? {
        fun mean(channel: Int): Double? {
            val count = p.u32(4 + 12 * channel)
            return if (count > 0) p.u32(8 + 12 * channel).toDouble() / count else null
        }
        // The primary cell's rank (0xF1 1 byte 16, an enum: 0 = rank 1 … 7 = rank 8) from helper v25. The helper drops
        // trailing zeros (the modem's padding), so the word may be cut short; missing bytes read as 0.
        val rank = if (p.size > 40) p.u32(40).takeIf { it in 1..8 } else null
        return NrPower(mean(0), mean(1), mean(2), rank).takeIf { it.pusch != null || it.pucch != null || it.srs != null || it.rank != null }
    }

    /**
     * The helper's sum of NR downlink slot records (0xF1 5 and 6) over about a second: span in ms, assignment count,
     * their RB and MCS sums, counts by modulation order (QPSK … 1024QAM), then transport block count, their layer
     * sum, failed count, kbit received, and (helper v14+) how many assignments were the primary cell's (per-carrier
     * grants). The MCS mean includes the retransmission indices (28…31).
     */
    fun nrScheduledDown(p: Bytes): Granted? = nrDownAt(p, 4, p.u32(0), grantsAt = 52)

    /**
     * The helper's item 8 (v26): span in ms, then for each of four PHY carriers (0 = primary cell) item 1's first
     * twelve words (its own assignments, RBs, MCS, modulations, blocks, layers, failures, kbit) and the rank the phone
     * last reported for it (0xF1 1 byte 16 + 1; 0: none). A carrier with nothing scheduled is null. Grants are the
     * carrier's own assignments per second.
     */
    fun nrScheduledCarriers(p: Bytes): List<Granted?> {
        val span = p.u32(0)
        return (0 until 4).map { k -> nrDownAt(p, 4 + 52 * k, span, rankAt = 4 + 52 * k + 48) }
    }

    /** Item 1's downlink words from [at]: assignments, RB sum, MCS sum, 5 modulations, blocks, layers, failed, kbit. */
    private fun nrDownAt(p: Bytes, at: Int, span: Int, grantsAt: Int? = null, rankAt: Int? = null): Granted? {
        val count = p.u32(at)
        if (count <= 0) return null
        val mods = (0 until 5).map { p.u32(at + 12 + it * 4).toLong() }
        val blocks = p.u32(at + 32)
        return Granted(
            rbs = p.u32(at + 4).toDouble() / count,
            mcs = p.u32(at + 8).toDouble() / count,
            modulation = majority(mods, listOf("QPSK", "16QAM", "64QAM", "256QAM", "1024QAM")),
            bler = if (blocks > 0) p.u32(at + 40) * 100.0 / blocks else null,
            blocks = blocks,
            layers = if (blocks > 0) p.u32(at + 36).toDouble() / blocks else null,
            mods = mods,
            mbps = span.takeIf { it > 0 }?.let { (p.u32(at + 44).toLong() and 0xFFFFFFFFL).toDouble() / it },
            grants = span.takeIf { it > 0 }?.let { (if (grantsAt != null) p.u32(grantsAt) else count) * 1000.0 / it },
            rank = rankAt?.let { p.u32(it).takeIf { rank -> rank in 1..8 } },
        )
    }

    private fun majority(counts: List<Long>, names: List<String>): String? =
        counts.withIndex().filter { it.value > 0 }.maxByOrNull { it.value }?.let { names.getOrNull(it.index) }

    /** Modulation order by MCS (TS 38.214 tables 5.1.3.1-1 and 5.1.3.1-2 for [to256]); 0 for retransmission indices. */
    private fun order(mcs: Int, to256: Boolean): Int = when {
        to256 -> when (mcs) { in 0..4 -> 2; in 5..10 -> 4; in 11..19 -> 6; in 20..27 -> 8; else -> 0 }
        else -> when (mcs) { in 0..9 -> 2; in 10..16 -> 4; in 17..28 -> 6; else -> 0 }
    }

    /**
     * The helper's sum of NR uplink slot records (0xF1 3 grants, 11 transmissions): span, grant count, three words of
     * the helper's own counts, transmission count, their RB sum, how many gave their power, how many blocks fit only
     * the 64QAM table / only the 256QAM table, power sum (dBm × 10), then grants by MCS (32 halves), (helper v22+)
     * kbit of blocks sent including repeats (the uplink PHY rate), and (v28+) the most layers a primary cell PUSCH
     * used (0xF1 11 "UL Layer"; 0 none), i.e. the uplink rank. The modulation needs the table: taken from block
     * sizes, or from the last window where they showed it ([SdmState.uplinkTo256], the stream's).
     */
    fun nrScheduledUp(p: Bytes, state: SdmState): Granted? {
        val grants = p.u32(4)
        val sent = p.u32(20)
        if (grants <= 0 && sent <= 0) return null
        val by64 = p.u32(32)
        val by256 = p.u32(36)
        val table = synchronized(state) {
            if (by64 != by256) state.uplinkTo256 = by256 > by64
            state.uplinkTo256
        }
        val byMcs = (0 until 32).map { p.u16(44 + it * 2).toLong() }
        // Retransmission indices: 28…31 in the 256QAM table, 29…31 in the other (also when the table is unknown).
        val firstRepeat = if (table == true) 28 else 29
        val fresh = byMcs.take(firstRepeat)
        val freshCount = fresh.sum()
        val repeats = byMcs.drop(firstRepeat).sum()
        val mods = table?.let { to256 ->
            // Uplink modulation counts start at BPSK.
            val counts = LongArray(5)
            fresh.forEachIndexed { mcs, n -> order(mcs, to256).takeIf { it > 0 }?.let { counts[it / 2] += n } }
            counts.toList()
        }
        val powers = p.u32(28)
        return Granted(
            rbs = if (sent > 0) p.u32(24).toDouble() / sent else null,
            mcs = if (freshCount > 0) fresh.withIndex().sumOf { it.index * it.value }.toDouble() / freshCount else null,
            modulation = mods?.let { majority(it, listOf("BPSK", "QPSK", "16QAM", "64QAM", "256QAM")) },
            bler = if (freshCount + repeats > 0) repeats * 100.0 / (freshCount + repeats) else null,
            blocks = grants, mods = mods,
            power = if (powers > 0) p.u32(40) / 10.0 / powers else null,
            grants = p.u32(0).takeIf { it > 0 }?.let { span -> grants * 1000.0 / span },
            // Before v22 (logs) the item ends at 108; trailing zeros are dropped, so under 1 kbit also reads as none.
            mbps = p.u32(0).takeIf { it > 0 && sent > 0 && p.size > 108 }?.let { span -> (p.u32(108).toLong() and 0xFFFFFFFFL).toDouble() / span },
            // Before v28 the item ends at 112; a 0 there (dropped as trailing) means the primary cell sent nothing.
            layers = p.u32(112).takeIf { it in 1..8 }?.toDouble(),
        )
    }

    /**
     * The helper's item 10 (v31): span in ms, then for each of four PHY carriers (0 = primary cell) 36 words: grant
     * count (0xF1 3), transmission count (0xF1 11), how many carried new data, their RB sum, kbit sent (with repeats)
     * and of new data, how many gave the PUSCH power and its sum (dBm × 10), max layers, transmissions by modulation
     * (BPSK, QPSK, 16QAM, 64QAM, 256QAM), then 0xF1 1's PUSCH, PUCCH and SRS power for the carrier (count, sum in
     * whole dBm), then grants by MCS (32 halves). BLER is the share of transmissions that were repeats (no new data);
     * MCS is the fresh grants' mean, as in [nrScheduledUp]. Always four entries; a carrier that sent nothing and gave
     * no power is null. v32 appends each carrier's exact bytes sent (with repeats) and of new data, since whole kbit
     * round a sparse SCell uplink to 0; v31 logs lack them and use the kbit.
     */
    fun nrScheduledUpCarriers(p: Bytes, state: SdmState): List<UpCarrier?> {
        val span = p.u32(0)
        val firstRepeat = if (synchronized(state) { state.uplinkTo256 } == true) 28 else 29
        return (0 until 4).map { k ->
            val at = 4 + 144 * k
            val grants = p.u32(at)
            val sent = p.u32(at + 4)
            val fresh = (0 until firstRepeat).map { p.u16(at + 80 + it * 2).toLong() }
            val freshCount = fresh.sum()
            val mods = (0 until 5).map { p.u32(at + 36 + it * 4).toLong() }
            val powers = p.u32(at + 24)
            val bytes = p.u32(4 + 144 * 4 + 8 * k).toLong() and 0xFFFFFFFFL
            val kbit = if (bytes > 0) bytes * 8 / 1000.0 else (p.u32(at + 16).toLong() and 0xFFFFFFFFL).toDouble()
            val up = if (grants <= 0 && sent <= 0) null else Granted(
                rbs = if (sent > 0) p.u32(at + 12).toDouble() / sent else null,
                mcs = if (freshCount > 0) fresh.withIndex().sumOf { it.index * it.value }.toDouble() / freshCount else null,
                modulation = majority(mods, listOf("BPSK", "QPSK", "16QAM", "64QAM", "256QAM")),
                bler = if (sent > 0) (sent - p.u32(at + 8)).coerceAtLeast(0) * 100.0 / sent else null,
                blocks = grants, mods = mods.takeIf { it.any { n -> n > 0 } },
                power = if (powers > 0) p.u32(at + 28) / 10.0 / powers else null,
                grants = span.takeIf { it > 0 && grants > 0 }?.let { grants * 1000.0 / it },
                mbps = span.takeIf { it > 0 && sent > 0 }?.let { kbit / it },
                layers = p.u32(at + 32).takeIf { it in 1..8 }?.toDouble(),
            )
            fun mean(channel: Int): Double? {
                val count = p.u32(at + 56 + 8 * channel)
                return if (count > 0) p.u32(at + 60 + 8 * channel).toDouble() / count else null
            }
            val power = NrPower(mean(0), mean(1), mean(2)).takeIf { it.pusch != null || it.pucch != null || it.srs != null }
            if (up == null && power == null) null else UpCarrier(up, power)
        }
    }

    /**
     * LTE L1 downlink info (0x12): the PCell's block, SCell count, then each SCell's (43 bytes each; the n-th SCell
     * block is the n-th of the CA list). A block: two words, RBs, MCS per codeword, their modulation orders, two
     * bytes, then transport blocks received and failed over the modem's last 200 ms (all 0xFF: not scheduled). This
     * is what the carrier actually got, not what its bandwidth allows.
     */
    fun lteDownlink(p: Bytes): List<Granted?> = (0 until 8).map { index ->
        val at = if (index == 0) 0 else 47 + (index - 1) * 43
        if (at + 18 > p.size) return@map null
        val taken = p.u16(at + 15)
        val failed = p.u8(at + 17)
        val rbs = p.u8(at + 8)
        // Nothing in the window: the block keeps its old values.
        if (taken + failed <= 0 || rbs !in 1..110) return@map null
        // A codeword is present when it has a modulation order (only one at rank 1); MCS 29…31 mean retransmission.
        val words = (0..1).mapNotNull { word -> p.u8(at + 11 + word).takeIf { it in ORDERS }?.let { Codeword(word, p.u8(at + 9 + word), it) } }
        Granted(
            rbs = rbs.toDouble(), mcs = words.map { it.mcs }.filter { it in 0..28 }.takeIf { it.isNotEmpty() }?.average(),
            modulation = words.map { ORDERS.getValue(it.order) }.distinct().joinToString(" / ").ifEmpty { null },
            bler = failed * 100.0 / (taken + failed), blocks = taken + failed, codewords = words, records = 1, window = RECORD_MS_MAX,
        )
    }

    /**
     * Each LTE carrier's downlink: over the helper's last second if scheduled in it (the second 0x19 counts), else
     * the modem's last 200 ms (helpers before v23 and their logs); null if neither.
     */
    private fun lteDown(second: Bytes?, record: Bytes?): List<Granted?> {
        val summed = second?.let(::lteDownSecond).orEmpty()
        val last = record?.let(::lteDownlink).orEmpty()
        return List(maxOf(summed.size, last.size)) { summed.getOrNull(it) ?: last.getOrNull(it) }
    }

    /**
     * The helper's 0x12 records summed over a second (0x83 7, layout as in efira-sdmd.c): after the span, 18 words
     * for each of 8 carriers in CA list order: records it was scheduled in, RBs, blocks received and failed, each
     * codeword's MCS sum and count, then each codeword's records by QPSK … 1024QAM. Null for a carrier not scheduled
     * in the second. RBs are the records' mean, MCS the codewords' mean, errors over the second's blocks, modulation
     * each codeword's most frequent one. From v37 a word per carrier after the 8: the ms its records' counts cover.
     */
    fun lteDownSecond(p: Bytes): List<Granted?> = (0 until 8).map { index ->
        fun word(k: Int): Long = p.u32(4 + 4 * (index * 18 + k)).toLong() and 0xFFFFFFFFL
        val records = word(0)
        if (records <= 0) return@map null
        val blocks = word(2) + word(3)
        val covered = p.u32(4 + 4 * (8 * 18 + index)).toLong() and 0xFFFFFFFFL
        val words = (0..1).mapNotNull { w ->
            val orders = (0 until 5).map { word(8 + 5 * w + it) }
            val most = orders.indices.maxBy { orders[it] }.takeIf { orders[it] > 0 } ?: return@mapNotNull null
            val count = word(5 + 2 * w)
            val mean = if (count > 0) word(4 + 2 * w).toDouble() / count else null
            Codeword(w, mean?.roundToInt() ?: 31, (most + 1) * 2, meanMcs = mean, records = orders.sum().coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
        }
        val mcsCount = word(5) + word(7)
        Granted(
            rbs = word(1).toDouble() / records,
            mcs = if (mcsCount > 0) (word(4) + word(6)).toDouble() / mcsCount else null,
            modulation = words.map { ORDERS.getValue(it.order) }.distinct().joinToString(" / ").ifEmpty { null },
            bler = if (blocks > 0) word(3) * 100.0 / blocks else null, blocks = blocks.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
            codewords = words, records = records.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
            window = (covered.takeIf { it > 0 } ?: recordsWindow(records, p.u32(0).toLong() and 0xFFFFFFFFL)).coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
        )
    }

    /**
     * LTE L1 uplink info (0x13), the PCell's: BLER (% × 100), a word that is 0 when nothing was sent, RBs, MCS
     * (29…31 mean retransmission), modulation order, PUSCH power (dBm × 100).
     */
    fun lteUplink(p: Bytes): Granted? = lteUplinkCell(p, 0)

    /**
     * SCell uplinks from the same item (UL CA): after the PCell's 57-byte block, the SCell count (u32 at 57), then
     * 57-byte blocks from 61 laid out like the PCell's (room for 31 in the item's 1828 bytes), one per SCell with an
     * uplink, in CA order. Seen on an Exynos 5400 with a B3 uplink SCell.
     */
    fun lteUplinkScells(p: Bytes): List<Granted?> = List(minOf(p.u32(UL_PCELL_BLOCK), UL_SCELLS)) { lteUplinkCell(p, UL_PCELL_BLOCK + 4 + it * UL_PCELL_BLOCK) }

    private fun lteUplinkCell(p: Bytes, at: Int): Granted? {
        val order = ORDERS[p.u8(at + 10)] ?: return null
        val rbs = p.u8(at + 8)
        if (p.u32(at + 4) == 0 || rbs !in 1..110) return null
        return Granted(
            rbs = rbs.toDouble(), mcs = p.u8(at + 9).takeIf { it in 0..28 }?.toDouble(), modulation = order,
            bler = p.u32(at).takeIf { it in 0..10_000 }?.div(100.0), blocks = 0,
            power = p.s16(at + 11).takeIf { it in -5_000..3_300 }?.div(100.0),
        )
    }

    /**
     * The helper's 0x13 records summed over a second (0x83 11, v35; layout as in efira-sdmd.c): after the span, 12
     * words for each of 8 carriers (the PCell, then the SCell blocks in 0x13's order): records with a grant, their
     * RBs, MCS (0…28) sum and count, BLER (% × 100) sum and count, new transmissions by QPSK, 16QAM, 64QAM, 256QAM,
     * PUSCH power (dBm × 100, signed) sum and count. Null for a carrier with no grant in the second. Modulation
     * counts start at BPSK like other uplink counts (none in LTE); the modulation is the second's most frequent one.
     */
    fun lteUpSecond(p: Bytes): List<Granted?> = (0 until 8).map { index ->
        fun word(k: Int): Long = p.u32(4 + 4 * (index * 12 + k)).toLong() and 0xFFFFFFFFL
        val records = word(0)
        if (records <= 0) return@map null
        val orders = (0 until 4).map { word(6 + it) }
        val most = orders.indices.maxBy { orders[it] }.takeIf { orders[it] > 0 }
        Granted(
            rbs = word(1).toDouble() / records,
            mcs = if (word(3) > 0) word(2).toDouble() / word(3) else null,
            modulation = most?.let { ORDERS[(it + 1) * 2] },
            bler = if (word(5) > 0) word(4) / 100.0 / word(5) else null, blocks = 0,
            mods = listOf(0L) + orders,
            power = if (word(11) > 0) word(10).toInt() / 100.0 / word(11) else null,
        )
    }

    /** 0x13: size of the PCell's block (and each SCell's), and how many SCell blocks the item has room for. */
    private const val UL_PCELL_BLOCK = 57
    private const val UL_SCELLS = 31

    /** The SCG in NSA: its PSCell (when known) and its SCells. */
    class Scg(val primary: NrCarrier?, val scells: List<NrCarrier>) {
        val carriers: List<NrCarrier> get() = listOfNotNull(primary) + scells
    }

    /**
     * The SCG as the modem reports it. RRC (43, sent on change; 0 cells once the group is released) names its cells,
     * PSCell first; 31 measures the PSCell, 35 only the SCells, as in SA. Without a fresh 31 or 35 the phone measures
     * no NR (idle), and a leftover 43 is ignored. A 43 whose cells carry a PLMN is the SA cell group left over from
     * before the phone moved to LTE (the SCG's have none). With no 43 at all (helper started while the group was up)
     * 35's carriers are the SCells and 31's cell the PSCell.
     *
     * An older interface sends no such list and numbers the PSCell's configuration 43 ([primaryConfigAt43], [older]).
     * There the group is up while its MAC counts ([counting]: 13 comes every second then, never before the group is
     * added), its PSCell is the cell 31 measures on the configured carrier, its SCells are 35's (checked on an Exynos
     * 2200 against Android's NR cell).
     */
    fun scg(rrc: Bytes?, best: Bytes?, scells: Bytes?, older: NrConfig? = null, counting: Boolean = false): Scg? {
        val measured = best?.let(::nrServingMeasured)
        val heard = scells?.let(::nrCarriers).orEmpty()
        fun NrCarrier.isCell(arfcn: Int, pci: Int) = this.arfcn == arfcn && this.pci == pci
        if (rrc == null && older != null) {
            val primary = measured?.takeIf { counting && older.holds(it.arfcn) } ?: return null
            return Scg(primary, heard.filterNot { it.isCell(primary.arfcn, primary.pci) })
        }
        if (rrc == null) {
            if (heard.isEmpty()) return null
            return Scg(measured?.takeIf { m -> heard.none { it.isCell(m.arfcn, m.pci) } }, heard)
        }
        val named = nrServing(rrc)
        if (named.isEmpty() || named.any { it.mcc != null }) return null
        if (measured == null && heard.isEmpty()) return null
        fun carrier(cell: NrServing, m: NrCarrier?) = NrCarrier(
            cell.arfcn, cell.pci, cell.band ?: m?.band, m?.beam, m?.rsrp, m?.rsrq, m?.sinr, m?.rssi, m?.rsrpRx.orEmpty(), m?.sinrRx.orEmpty(), m?.index,
        )
        val first = named.first()
        return Scg(
            primary = carrier(first, measured?.takeIf { it.isCell(first.arfcn, first.pci) }),
            scells = named.drop(1).map { cell -> carrier(cell, heard.firstOrNull { it.isCell(cell.arfcn, cell.pci) }) },
        )
    }

    /** Metric 31, strongest cell on the measured NR frequency: band, SSB ARFCN, SCS, PCI, RSRP, RSRQ, SINR, RSSI. */
    private fun nrBestCell(p: Bytes): List<Neighbour> {
        val arfcn = p.u32(8)
        val rsrp = hundredths(p, 20)?.takeIf { it > -200 } ?: return emptyList()
        if (arfcn <= 0) return emptyList()
        return listOf(Neighbour(Rat.NR, arfcn, p.u32(16), rsrp, hundredths(p, 24), hundredths(p, 32), signedHundredths(p, 28), p.u32(4).takeIf { it in 1..512 }, p.u8(36).takeIf { it < 64 }))
    }

    /**
     * Metrics 32 and 33, measured NR cells: count, then 54 bytes each: a byte, SSB ARFCN, SCS, PCI, RSRP, RSRQ, SINR,
     * RSSI, beam, …, band.
     */
    private fun nrNeighbours(p: Bytes): List<Neighbour> {
        val count = p.u32(4)
        return (0 until minOf(count, 16)).mapNotNull { index ->
            val at = 8 + index * 54
            val arfcn = p.u32(at + 1)
            val rsrp = hundredths(p, at + 13)?.takeIf { it > -200 } ?: return@mapNotNull null
            if (arfcn <= 0) return@mapNotNull null
            Neighbour(
                Rat.NR, arfcn, p.u32(at + 9), rsrp, hundredths(p, at + 17), hundredths(p, at + 25), signedHundredths(p, at + 21),
                p.u32(at + 50).takeIf { it in 1..512 }, p.u8(at + 29).takeIf { it < 64 },
            )
        }
    }

    // ── LTE RRC serving cell (0x50): cell identity, sent on change ──────────────────────────────────

    private class Identity(val eci: Long, val plmn: Int, val tac: Int, val band: Int?)

    /** ECI, eight bytes of band bits, PLMN, TAC (big-endian), band (ICD 5.41+). */
    private fun servingCell(p: Bytes): Identity? {
        val plmn = p.u32(12)
        if (plmn !in 1000..999999) return null
        val tac = (p.u8(16) shl 8) or p.u8(17)
        return Identity(p.u32(0).toLong() and 0xFFFFFFFFL, plmn, tac, p.u16(18).takeIf { it in 1..255 })
    }

    // ── LTE L1 CA cell info (0x19): all CA carriers ─────────────────────────────────────────────────

    class Carrier(
        /** 0 for the PCell, n for the n-th SCell in the modem's list (the scheduler items use it). */
        val index: Int,
        val activated: Boolean,
        /** The network gave the carrier an uplink (SCell ul-Configuration-r10, UL CA); always true for the PCell. */
        val uplink: Boolean,
        val pci: Int, val earfcn: Int, val bandwidthKhz: Int?, val band: Int?,
        /** Only with [uplink]: shortly after RRC removes the SCell's uplink the modem may still report its channel. */
        val ulEarfcn: Int?, val transmissionMode: Int?,
        val rsrp: Int?, val rsrq: Int?, val rssi: Int?, val sinr: Int?, val rank: Int?, val cqi: Int?,
        val dlKbps: Long, val ulKbps: Long,
    )

    /**
     * A byte, SCell count, total downlink and uplink kbps; the PCell (33 bytes); each SCell (36: configuration, bit 0
     * down, bit 1 also up, i.e. RRC gave it ul-Configuration-r10, and whether it is activated, then as the PCell). A
     * carrier: PCI, DL EARFCN, DL bandwidth code, DL band, UL EARFCN, UL bandwidth, UL band (the three zero on an
     * SCell without uplink), transmission mode, RSRP, RSRQ, RSSI, SINR (whole dB), rank, CQI, DL and UL kbps.
     */
    fun caInfo(p: Bytes): List<Carrier>? {
        if (p.size < 12) return null
        val count = p.u8(1)
        val list = ArrayList<Carrier>()
        list += carrier(p, 10, 0, activated = true, uplink = true) ?: return null
        for (index in 0 until minOf(count, 7)) {
            val at = 43 + index * 36
            if (at >= p.size || p.u8(at) == 0) continue
            carrier(p, at + 2, index + 1, activated = p.u8(at + 1) != 0, uplink = (p.u8(at) and 2) != 0)?.let { list += it }
        }
        return list
    }

    private fun carrier(p: Bytes, at: Int, index: Int, activated: Boolean, uplink: Boolean): Carrier? {
        val earfcn = p.u32(at + 2)
        if (earfcn <= 0) return null
        // Not measured yet: RSRP −141, RSRQ −20, RSSI −141 and SINR −30. SINR −30 also comes alone next to real
        // levels (nothing between −27 and −30): no SINR then. RSRP −141 alone is a weak cell at the modem's floor.
        val measured = !(p.s16(at + 15) == -141 && p.s16(at + 19) == -141)
        fun dB(offset: Int) = p.s16(at + offset).takeIf { it != 0 && measured }
        // A configured SCell the network has not activated carries nothing, yet the modem keeps reporting its last
        // kbps (for minutes on an Exynos 5400). Its rates are 0.
        fun kbps(offset: Int) = if (activated) p.u32(at + offset).toLong() and 0xFFFFFFFFL else 0L
        return Carrier(
            index = index, activated = activated, uplink = uplink, pci = p.u16(at), earfcn = earfcn,
            bandwidthKhz = BANDWIDTHS_KHZ.getOrNull(p.u8(at + 6)), band = p.u8(at + 7).takeIf { it > 0 },
            ulEarfcn = p.u32(at + 8).takeIf { it > 0 && uplink }, transmissionMode = p.u8(at + 14).takeIf { it > 0 },
            rsrp = dB(15), rsrq = dB(17), rssi = dB(19), sinr = p.s16(at + 21).takeIf { it > -30 && measured },
            rank = p.u8(at + 23).takeIf { it in 1..8 }, cqi = p.u8(at + 24).takeIf { it in 1..15 },
            dlKbps = kbps(25), ulKbps = kbps(29),
        )
    }

    private val BANDWIDTHS_KHZ = listOf(1400, 3000, 5000, 10000, 15000, 20000)

    // ── LTE PHY cell search (0x01): levels by receive antenna ───────────────────────────────────────

    private class Antennas(val pci: Int, val rsrp: List<Double?>, val rsrq: List<Double?>)

    /** The PCell: PCI, a word, then RSRP, RSRQ, RSSI for each of four antennas; SCell count at 54, then each alike. */
    private fun antennas(p: Bytes): List<Antennas> {
        fun cell(at: Int) = Antennas(
            p.u16(at),
            rsrp = (0 until 4).map { level(p.u32(at + 6 + it * 12)) },
            rsrq = (0 until 4).map { level(p.u32(at + 10 + it * 12)) },
        )
        val list = arrayListOf(cell(0))
        val count = p.u32(54)
        for (index in 0 until minOf(count, 7)) list += cell(58 + index * 54)
        return list
    }

    // ── LTE PHY channel quality (0x05): measured and reported, per carrier ──────────────────────────

    /**
     * A carrier's channel as the phone last reported it: SINR per receive antenna, wideband CQI per codeword (one at
     * rank 1), the requested rank and precoding matrix.
     */
    class Quality(val sinrRx: List<Double?>, val cqi: List<Int>, val rank: Int?, val pmi: Int?)

    /**
     * The PCell's record (13 bytes), SCell count, then each SCell's in CA order: SINR of four antennas (hundredths of
     * a dB, though the modem labels it whole dB; −30 dB: no such antenna), CQI of codewords 0 and 1, rank, precoding
     * matrix (0…3 at rank 1, 0…1 at rank 2 with two ports, per TS 36.213's codebook; inferred from the values, not
     * cross-checked). Without a connection the modem still measures SINR and writes 0xFF for reported values; at
     * rank 1 the second CQI is 0 or 0xFF. Layout from an Exynos 5400.
     */
    fun channelQuality(p: Bytes): List<Quality> {
        fun record(at: Int): Quality {
            val rank = p.u8(at + 10).takeIf { it in 1..8 }
            val first = p.u8(at + 8).takeIf { it in 1..15 }
            val second = p.u8(at + 9).takeIf { it in 1..15 && rank != null && rank >= 2 }
            return Quality(
                sinrRx = (0 until 4).map { antenna -> p.s16(at + antenna * 2).takeIf { it > -3_000 }?.let { it / 100.0 } }.dropLastWhile { it == null },
                cqi = if (first == null) emptyList() else listOfNotNull(first, second),
                rank = rank, pmi = p.u8(at + 11).takeIf { rank != null && it < 16 },
            )
        }
        if (p.size < 8) return emptyList()
        return listOf(record(0)) + (0 until minOf(p.u32(13), 7)).map { record(17 + it * 13) }
    }

    /** Inputs of LTE uplink power control (0x13): PUCCH power, path loss and the cell's reference signal power. */
    class UplinkPower(val pucch: Double?, val pathloss: Double?, val rsPower: Double?)

    /**
     * LTE L1 uplink info (0x13), the PCell's power control: PUCCH power at 13 (i16, dBm × 100), path loss at 19 (u16,
     * dB × 100) and reference signal power at 21 (i16, dBm × 100); RS power − RSRP = path loss. −48 dBm means no
     * PUCCH sent, as for transmit power in 0x10.
     */
    fun uplinkPower(p: Bytes): UplinkPower? {
        val pathloss = p.u16(19).takeIf { it in 3_000..20_000 }?.div(100.0) ?: return null
        return UplinkPower(
            pucch = p.s16(13).takeIf { it in -4_799..3_300 && it != 0 }?.div(100.0),
            pathloss = pathloss,
            rsPower = p.s16(21).takeIf { it in -6_000..5_000 }?.div(100.0),
        )
    }

    /** Items read alongside the carriers for CA, uplink and VoLTE stats only. */
    private class Extra(val phy: List<PhyParams>, val power: UplinkPower?, val mods: Bytes?, val rtpDown: com.efira.app.modem.RtpStream?, val rtpUp: com.efira.app.modem.RtpStream?)

    /** LTE L1 RF (0x10): four antennas' RSSI, then transmit power (dBm; −48 when the modem sends nothing). */
    private fun txPower(p: Bytes): Double? = p.s16(8).takeIf { it > -48 && it < 40 }?.toDouble()

    /** The carriers in DiagStats form (Qualcomm's diagnostics fill in more fields). */
    private fun diag(
        carriers: List<Carrier>, antennas: List<Antennas>, quality: List<Quality>, tx: Double?, nr: List<NrLeg>, layers: NrLayerRates?,
        scheduled: Scheduled, extra: Extra, state: SdmState,
    ): DiagStats = DiagStats(
        windowMs = 1_000,
        rtpDown = extra.rtpDown, rtpUp = extra.rtpUp,
        nrLayers = layers?.takeIf { nr.isNotEmpty() }?.copy(phyDown = scheduled.nrDown?.mbps),
        nr = nrDiag(nr, scheduled, state),
        nrDownByCarrier = scheduled.nrCarriers.isNotEmpty(),
        nrUpByCarrier = scheduled.nrUpCarriers.isNotEmpty(),
        carriers = carriers.mapIndexed { slot, c ->
            val rx = antennas.getOrNull(c.index)?.takeIf { it.pci == c.pci } ?: antennas.getOrNull(slot)?.takeIf { it.pci == c.pci } ?: antennas.firstOrNull { it.pci == c.pci }
            val chains = rx?.rsrp?.dropLastWhile { it == null }
            val phy = extra.phy.getOrNull(c.index)?.takeIf { it.pci == c.pci } ?: extra.phy.getOrNull(slot)?.takeIf { it.pci == c.pci } ?: extra.phy.firstOrNull { it.pci == c.pci }
            val down = scheduled.lteDown.getOrNull(c.index)
            // An SCell's uplink is the n-th SCell block of 0x13 for the n-th SCell with an uplink.
            val up = if (slot == 0) scheduled.lteUp else c.takeIf { it.uplink }?.let { scheduled.lteUpScells.getOrNull(carriers.filter { o -> o.index > 0 && o.uplink }.indexOf(it)) }
            val told = quality.getOrNull(c.index)
            DiagCarrier(
                slot = slot, earfcn = c.earfcn.toLong(), pci = c.pci, band = c.band, bandwidthMhz = c.bandwidthKhz?.div(1000.0),
                state = if (slot == 0 || c.activated) 2 else 1,
                rsrp = c.rsrp?.toDouble(), rsrq = c.rsrq?.toDouble(), sinr = c.sinr?.toDouble(),
                transportBlocks = down?.blocks ?: 0, mbps = c.dlKbps / 1000.0, ulMbps = (c.ulKbps / 1000.0).takeIf { c.ulKbps > 0 },
                bler = down?.bler, mcs = down?.mcs, rbs = down?.rbs, modulation = down?.modulation,
                rank = c.rank, transmissionMode = c.transmissionMode,
                layers = down?.let { lteLayers(it, c.rank) },
                // Receive antennas as the modem reports them (0x06); in a log without that item, antennas with an RSRP.
                txAntennas = lteTxAntennas(phy?.enbAntennas, c.transmissionMode), rxAntennas = phy?.rxAntennas ?: chains?.count { it != null }?.takeIf { it > 0 },
                mods = extra.mods?.let { lteMods(it, c.index) },
                // The PCell's cyclic prefix as the modem configured it (Qualcomm counts its search results instead).
                prefixes = phy?.takeIf { slot == 0 }?.let { if (it.normalPrefix) listOf(1L, 0L) else listOf(0L, 1L) },
                ulExtendedPrefix = phy?.ulExtendedPrefix,
                ulPucch = if (slot == 0) extra.power?.pucch else null,
                pathloss = if (slot == 0) extra.power?.pathloss else null, rsPower = if (slot == 0) extra.power?.rsPower else null,
                rsrpRx = chains, rsrqRx = rx?.rsrq?.take(chains?.size ?: 0), sinrRx = told?.sinrRx?.takeIf { it.isNotEmpty() },
                ulRbs = up?.rbs, ulMcs = up?.mcs, ulModulation = up?.modulation, ulBler = up?.bler, ulMods = up?.mods,
                ulPower = if (slot == 0) tx ?: up?.power else up?.power,
                // Codeword CQI, rank and precoding the phone last reported (0x05); logs from before that item was read
                // have the CA item's single CQI.
                cqi0 = (if (told != null) told.cqi.getOrNull(0) else c.cqi)?.toDouble(), cqi1 = told?.cqi?.getOrNull(1)?.toDouble(),
                pmi = told?.pmi, reportedRank = told?.rank,
                // The modem counts no blocks by rank: the last reported rank stands for the whole window.
                ranks = told?.rank?.takeIf { it in 1..4 }?.let { rank -> List(4) { if (it == rank - 1) 1L else 0L } },
                cwMbps = down?.let { codewordShares(it.codewords, c.rank, secondShare(it) ?: 1.0) }?.map { it * c.dlKbps / 1000.0 },
                cwMcs = down?.codewords?.takeIf { it.isNotEmpty() }?.let { words ->
                    List(2) { index -> words.firstOrNull { it.index == index }?.let { word -> word.meanMcs ?: word.mcs.takeIf { it in 0..28 }?.toDouble() } }
                },
                cwModulation = down?.codewords?.takeIf { it.isNotEmpty() }?.let { words ->
                    List(2) { index -> words.firstOrNull { it.index == index }?.let { ORDERS[it.order] } }
                },
                ulConfigured = c.uplink, ulEarfcn = c.ulEarfcn?.toLong(),
            )
        },
    )

    // ── PLMN as the modem writes it: MCC × 100 + a two-digit MNC, or × 1000 + a three-digit one ─────

    private fun mccOf(plmn: Int): String = if (plmn >= 100_000) (plmn / 1000).toString() else (plmn / 100).toString()
    private fun mncOf(plmn: Int): String = if (plmn >= 100_000) "%03d".format(plmn % 1000) else "%02d".format(plmn % 100)

    /** Little-endian reads; reads past the end (the helper drops the modem's zero padding) return 0. */
    class Bytes(private val b: ByteArray) {
        val size: Int get() = b.size
        fun u8(at: Int): Int = if (at in b.indices) b[at].toInt() and 0xFF else 0
        fun s8(at: Int): Int = u8(at).toByte().toInt()
        fun u16(at: Int): Int = u8(at) or (u8(at + 1) shl 8)
        fun s16(at: Int): Int = u16(at).toShort().toInt()
        fun u32(at: Int): Int = u16(at) or (u16(at + 2) shl 16)

        /** A copy with [value] as the word at [at], grown to fit. */
        fun withU32(at: Int, value: Long): Bytes {
            val out = b.copyOf(maxOf(b.size, at + 4))
            for (k in 0 until 4) out[at + k] = (value shr (8 * k)).toByte()
            return Bytes(out)
        }
    }
}
