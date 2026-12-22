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
import com.efira.app.modem.qc.GsmDedicatedChannel
import com.efira.app.modem.qc.GsmReselection
import com.efira.app.modem.qc.GsmTimeslotChannel
import com.efira.app.modem.qc.L3
import com.efira.app.modem.qc.L3Layer
import com.efira.app.modem.qc.L3Message
import com.efira.app.modem.qc.ModemLog
import com.efira.app.modem.qc.Msg3Blocks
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
 * Layouts follow the modem's interface version 9 (Exynos 5400).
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
     * Transport channels, radio links, RF, HSUPA and RLC statistics (0x0E, 0x0F, 0x10, 0x35, 0x3B) come without a SIM
     * (radio 0), the rest per SIM. Requested but not read: radio links (0x0F: count, a byte, then per link u16 PSC, u8
     * TPC combination index, u8 T313 status; its cells are the active set 0x17 already gives), other carriers and 2G
     * measured in a connection (0x18, 0x19: not seen yet).
     */
    private const val HSPA = 0x04
    private const val HSPA_POWER = 0x00
    private const val HSPA_TRCH = 0x0E
    private const val HSPA_RF = 0x10
    private const val HSPA_POWER_CONTROL = 0x13
    private const val HSPA_OLPC = 0x14
    private const val HSPA_HSDPA = 0x15
    private const val HSPA_CELLS = 0x17
    private const val HSPA_SERVING = 0x1B
    private const val HSPA_RESELECTION = 0x1C
    private const val HSPA_INTERFREQ = 0x1D
    private const val HSPA_RRC = 0x20
    private const val HSPA_RACH = 0x28
    private const val HSPA_DPCH = 0x29
    private const val HSPA_UL_POWER = 0x2A
    private const val HSPA_RLC_AM = 0x31
    private const val HSPA_HSUPA = 0x35
    private const val HSPA_RLC = 0x3B
    private const val HSPA_MM = 0x3A
    /** "URRC Network Info": uplink and downlink UARFCN of the cell RRC camps on (0: none), MCC, MNC. */
    private const val HSPA_NETWORK = 0x22
    /** A call's speech frames by codec mode, received and sent (helper v54+, [umtsSpeech]). */
    private const val HSPA_VOCODER_RX = 0x60
    private const val HSPA_VOCODER_TX = 0x61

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
    /** LTE L1 event (0x15): RACH attempt cause (0) and RACH failure point (1). */
    private const val L1_EVENT = 0x15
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
    /** LTE RRC status variable (0x51): 1-byte (0–2) or 2-byte (second byte 1–5) RRC state. */
    private const val RRC_STATUS = 0x51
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
    /** The same for the PSCell, in NSA (44 is not refreshed then and keeps the SA values) and in NR-DC. */
    private const val NR_SCG_CONFIG = 55
    /**
     * NR-DC's secondary group on SA (helper v47+): its PSCell, the neighbours measured with it and its SCells, laid out
     * as 31, 32, 33 and 35, which are the master group's then. Ten a second while the group is up, never otherwise
     * (Exynos 5400, n78 + n79 beside four n257 carriers).
     */
    private const val NRDC_PSCELL = 49
    private const val NRDC_NEIGHBOURS = 50
    private const val NRDC_OTHER_NEIGHBOURS = 51
    private const val NRDC_SCELLS = 53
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
    /** [NR_DOWNLINK] is 37 bytes; 9.00's firmware of mid-2025 sends another record under 28, of 584 bytes. */
    private const val NR_DOWNLINK_MOST = 64
    /**
     * C-RNTI of the NR connection: its number on interface 9.00 (62; 60 on firmware of mid-2025, helper v48+), 7.00 and
     * 7.03, seven bytes on each.
     */
    private val NR_CRNTI = setOf(62, 60, 55, 75)
    private const val NR_CRNTI_BYTES = 7
    /** NR RRC state, sent on change. */
    private const val NR_RRC_STATE = 52
    /** The same on 9.00's firmware of mid-2025 (a Pixel 9's g5400c-250605; helper v48+ stores it only there). */
    private const val NR_RRC_STATE_2025 = 50
    /** SCell configurations, sent on change: 40 for the MCG (SA), 42 for the SCG (NSA, NR-DC). */
    private const val NR_SCELL_CONFIG = 40
    /**
     * Interfaces older than 9.00 number these differently (seen on an Exynos 2200, interface 7.00; helper v33+ stores
     * them): the serving cell list is 0xF1 42 (43 is the primary cell's configuration there, [primaryConfigAt43]),
     * NR RRC state is 0xF2 47, an SCell's configuration 0xF2 173.
     */
    private const val NR_SERVING_OLDER = 42
    private const val NR_RRC_STATE_OLDER = 47
    private const val NR_SCELL_CONFIG_OLDER = 173
    /**
     * NR RRC state on interface 7.03 (Exynos 5300; helper v44+ stores it). 0xF2's 28, 40, 42, 52 and 62 there are not
     * what interface 9.00 sends under these numbers; helpers before v44 stored them all the same, so they are not read.
     */
    private const val NR_RRC_STATE_703 = 66

    /** The SCells' configurations on interface 7.02 (helper v52+ stores them): laid out as 7.00's 173 (low-byte PCIs). */
    private const val NR_SCELL_CONFIG_702 = 176
    /** The SCells' configurations on interface 7.03 (helper v45+ stores 183, v52+ stores 56): laid out as 7.00's 173. */
    private const val NR_SCELL_CONFIG_703 = 183
    private const val NR_SCELL_CONFIG_703_ALT = 56
    private const val NR_SCG_SCELL_CONFIG = 42
    /**
     * Interface 6.22 (Exynos 5123, Pixel 6a; helper v50+ stores them): NR RRC state (5 B), serving cell list (872 B,
     * laid out like 9.00's 0xF1 43) and primary cell configuration (44 B, like 0xF1 44 / 55) all sit under 0xF2.
     */
    private const val NR_RRC_STATE_622 = 123
    private const val NR_SERVING_622 = 126
    private const val NR_CONFIG_622 = 141

    /**
     * 0xF2 28 comes per cell (byte 7 is the serving cell index, 0 = primary): the helper stores the primary cell's
     * under [METRIC2] and an SCell's under this group and its index (helper v11+). NR-DC's PSCell is index 0 too, on a
     * PHY carrier other than 0: under this group and 0 (v47+).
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
    /** Helper v26–v46: NR downlink slot records summed by carrier, four of them by half their PHY number. */
    private const val NR_SCHEDULED_CARRIERS_HALVED = 8
    /** Helper v27: CSI-RS SINR (0xF1 10) summed by the number of chains that measured it. */
    private const val NR_CSI_SINR = 9
    /** Helper v31–v46: NR uplink slot records (0xF1 3, 11) and power by channel (0xF1 1), summed by carrier likewise. */
    private const val NR_SCHEDULED_UP_CARRIERS_HALVED = 10
    /** Helper v35: LTE uplink 0x13 summed per carrier over a second: grants, RBs, MCS, BLER, modulations, power. */
    private const val LTE_UP_SECOND = 11
    /** Helper v47: 8 and 10 for any number of carriers, each under its PHY number. */
    private const val NR_SCHEDULED_CARRIERS = 12
    private const val NR_SCHEDULED_UP_CARRIERS = 13
    /**
     * Helper v55: NR PHY SSB SINR (0xF1 8), best + per-RX sums over a second: at most 44 B (trailing zero bytes
     * dropped; v55 wrote up to 84 B, with PDSCH sums after it that are not read).
     */
    private const val NR_PHY_SINR = 14
    /** WCDMA UL1 Power Control Info (0x04:0x13) summed per SIM over a second: span, records, UL bits, DL commands. */
    private const val HSPA_TPC_SECOND = 15
    /** PHY carrier numbers (0…15). */
    private const val PHY_CARRIERS = 16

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
        val peerScells = if (raw.sims.size > 1) peerMeasuredScells(raw) else emptyMap()
        // HSDPA statistics come tagged with the first SIM's radio whichever SIM the receiver serves: see [wcdma].
        val hsdpa = raw.sims.firstOrNull { it.slot == 0 }?.items?.get(SdmRaw.key(HSPA, HSPA_HSDPA))
        val umtsConnected = raw.sims.filter { umtsConnected(it.items) }.map { it.slot }
        val sims = raw.sims.mapNotNull {
            sim(it, raw.icd, raw.at, state, peerScells[it.slot].orEmpty(), hsdpa, onlyUmtsConnection = umtsConnected == listOf(it.slot))
        }
        if (sims.isEmpty()) return Reading.Stopped(Blocked.NO_SIM)
        return Reading.Cells(RadioSnapshot(SourceKind.SHANNON, raw.at, sims), sdm = raw)
    }

    /**
     * For each SIM slot in a multi-SIM reading, the (EARFCN, PCI) pairs of LTE SCells that another SIM actively uses
     * or measures in the same round. On dual-SIM Exynos 5300 (DSDS), the modem's LTE CA_INFO shares its SCell list
     * across stacks: the other SIM's configured SCells leak in as unactivated with an all-zero measurement block.
     */
    private fun peerMeasuredScells(raw: SdmRaw): Map<Int, Set<Pair<Int, Int>>> {
        val caKey = SdmRaw.key(LTE, CA_INFO)
        val own = HashMap<Int, Set<Pair<Int, Int>>>(raw.sims.size)
        for (s in raw.sims) {
            val item = s.items[caKey]?.takeIf { it.ageMs <= FRESH_MS } ?: continue
            val scells = caInfo(Bytes(item.bytes))?.drop(1).orEmpty()
                .filter { it.activated || it.rsrp != null || it.rsrq != null || it.rssi != null || it.sinr != null }
                .mapTo(HashSet()) { it.earfcn to it.pci }
            if (scells.isNotEmpty()) own[s.slot] = scells
        }
        if (own.isEmpty()) return emptyMap()
        val peers = HashMap<Int, Set<Pair<Int, Int>>>(raw.sims.size)
        for (s in raw.sims) {
            val other = HashSet<Pair<Int, Int>>()
            for ((slot, cells) in own) if (slot != s.slot) other.addAll(cells)
            if (other.isNotEmpty()) peers[s.slot] = other
        }
        return peers
    }

    /**
     * A signalling packet from the helper (code from [SdmRaw.signalCode]) as a signalling message, with the item's
     * first bytes and the modem's timestamp attached for its header ([header] lays it out). [state]: the stream's.
     */
    fun log(raw: QcLogRaw, state: SdmState): ModemLog? {
        val log = read(raw, state)
        val head = when (raw.code) {
            SdmRaw.signalCode(SdmCdma.GROUP, SdmCdma.ONE_X_L3) -> SdmCdma.ONE_X_HEAD
            SdmRaw.signalCode(SdmCdma.GROUP, SdmCdma.EVDO_L3) -> SdmCdma.EVDO_HEAD
            else -> HEAD
        }
        return if (log is L3Message) log.from(raw.code, raw.payload.copyOfRange(0, minOf(raw.payload.size, head)), raw.tick) else log
    }

    /** The SDM header's time counts 1/32768 s. */
    private const val TICKS_A_SECOND = 32768.0

    /** Longest item header (RRC with its fragments and message id) but CDMA's ([SdmCdma.ONE_X_HEAD], [SdmCdma.EVDO_HEAD]). */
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
            SdmRaw.signalCode(SdmCdma.GROUP, SdmCdma.ONE_X_L3) -> if (p.size < SdmCdma.ONE_X_HEAD) null else byteArrayOf(p[0], p[1], p[2], 0, 0, 0, 0, p[7], p[8], low, high)
            SdmRaw.signalCode(SdmCdma.GROUP, SdmCdma.EVDO_L3) -> if (p.size < SdmCdma.EVDO_HEAD) null else byteArrayOf(p[0], p[1], p[2], p[3], 0, 0, low, high)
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

    /** The log [message] came in, as one item even if it came in several; null where its header is not kept. */
    internal fun rawOf(message: L3Message): QcLogRaw? {
        val head = message.head ?: return null
        val body = (message.security ?: ByteArray(0)) + message.pdu
        val bare = bareHead(QcLogRaw(message.number, message.at, message.sim, message.log, head), message.layer, body.size) ?: return null
        return QcLogRaw(message.number, message.at, message.sim, message.log, bare + body, message.tick)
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
            group == SdmCdma.GROUP && command == SdmCdma.ONE_X_L3 && head.size >= SdmCdma.ONE_X_HEAD ->
                "Shannon CDMA L3 Message" to listOfNotNull(way, channel(p.u8(1)), field("Message Tag", p.u8(2)), field("Bits", p.u16(7)), field("Length", p.u16(9)))
            group == SdmCdma.GROUP && command == SdmCdma.EVDO_L3 && head.size >= SdmCdma.EVDO_HEAD ->
                "Shannon 1xEV L3 Message" to listOfNotNull(way, field("Protocol Type", p.u8(1)), field("Protocol Subtype", p.u16(2)), field("Length", p.u16(6)))
            else -> return null
        }
        return com.efira.app.modem.asn1.AsnNode(title, null, listOfNotNull(tick) + fields)
    }

    /**
     * An LTE RRC packet whose stated length is not its size: bytes of something else under its header, whose time
     * (0, or one from seconds to hours off) is as wrong as the rest.
     */
    internal fun torn(raw: QcLogRaw): Boolean =
        raw.code == SdmRaw.signalCode(LTE, RRC_OTA) && (raw.payload.size < 4 || 4 + Bytes(raw.payload).u16(2) != raw.payload.size)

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
                nas(raw, raw.payload.copyOfRange(4, 4 + length), lte = true, uplink = p.u8(0) == 1, esm = command == NAS_ESM)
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
            group == LTE && command == L1_EVENT -> rachEvent(raw, p, state)
            group == LTE && command == RACH_ATTEMPT -> rachAttempt(raw, p, state)
            group == LTE && command == RRC_STATUS -> {
                lteRrcState(p)?.let { s -> synchronized(state) { state.lteRrcState[raw.sim] = s } }
                null
            }
            group == COMMON && command == METRICS && raw.payload.size >= 4 -> when (p.u32(0)) {
                NR_RACH -> nrRachRecord(raw, p)
                NR_PRACH -> nrPrachSent(raw, p)
                else -> null
            }
            group == COMMON && command == METRICS2 && raw.payload.size >= 4 && p.u32(0) in NR_CRNTI -> nrConnectionRnti(raw, p)
            group == COMMON && command == SIGNALLING -> commonSignalling(raw, p, state)
            group == SdmCdma.GROUP && command == SdmCdma.ONE_X_L3 -> SdmCdma.oneXMessage(raw, state)
            group == SdmCdma.GROUP && command == SdmCdma.EVDO_L3 -> SdmCdma.evdoMessage(raw, state)
            group == COMMON && command == NR_NAS -> {
                // Direction, length, two bytes, the 5G NAS message.
                val length = p.u16(1)
                if (length < 3 || 5 + length > raw.payload.size) return null
                nas(raw, raw.payload.copyOfRange(5, 5 + length), lte = false, uplink = p.u8(0) == 1, esm = false)
            }
            else -> null
        }
    }

    /**
     * A NAS item's message. Under a security header the modem writes the body deciphered (the plain copy follows or
     * precedes it as an item of its own) or as ciphertext: the message inside when it reads whole, else nothing.
     */
    private fun nas(raw: QcLogRaw, message: ByteArray, lte: Boolean, uplink: Boolean, esm: Boolean): L3Message? {
        val protected = if (lte) message[0].toInt() and 0x0F == 0x07 && (message[0].toInt() and 0xFF) shr 4 in 1..4
        else message[0].toInt() and 0xFF == 0x7E && message[1].toInt() and 0x0F in 1..4
        val head = if (protected) L3.deciphered(message, lte, uplink) ?: return null else 0
        val inner = if (head > 0) message.copyOfRange(head, message.size) else message
        val security = if (head > 0) message.copyOf(head) else null
        return if (lte) L3.lteNasMessage(raw.number, raw.at, raw.sim, inner, uplink, esm, security)
        else L3.nrNasMessage(raw.number, raw.at, raw.sim, inner, uplink, sm = false, security = security)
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
            first == 0x06 -> {
                if (!uplink) heardGsmDedicated(raw.sim, second, body, 2, state)
                null to (L3.GSM_RR[second] ?: "RR message 0x%02X".format(second))
            }
            first and 3 == 1 && second == 0x06 && body.size > 2 -> {
                val type = body[2].toInt() and 0xFF
                val name = L3.GSM_RR[type] ?: "RR message 0x%02X".format(type)
                if (type == GsmRr.SI3) GsmRr.si3(body, 3)?.let { heardSi3(it.lac, it.cellId, state) }
                else if (type == 0x3F && !uplink) heardGsmImmediateAssignment(raw.sim, body, 3, state)
                (if (name.startsWith("System Information")) "BCCH" else "CCCH") to name
            }
            first and 0x80 == 0 -> "SACCH" to (GSM_RR_SHORT[(first shr 2) and 0x1F] ?: return null)
            else -> return null
        }
        return L3Message(raw.number, raw.at, raw.sim, L3Layer.GSM_RR, uplink, channel, name, null, null, null, body)
    }

    /** TS 44.018 §10.5.2.5 3-byte Channel Description decoded into channel type, subchannel, timeslot, TSC and frequency/hopping. */
    private fun parseGsmChannelDescription(b0: Int, b1: Int, b2: Int): SdmState.GsmDedicated? {
        val kind = (b0 and 0xFF) ushr 3
        val (type, subchannel) = when {
            kind == 1 -> 0 to null
            kind in 2..3 -> 1 to (kind and 1)
            kind in 4..7 -> 2 to (kind and 3)
            kind in 8..15 -> 3 to (kind and 7)
            else -> return null
        }
        val timeslot = b0 and 7
        val tsc = (b1 and 0xFF) ushr 5
        val hopping = (b1 and 0x10) != 0
        val maio = if (hopping) ((b1 and 0x0F) shl 2) or ((b2 and 0xFF) ushr 6) else null
        val hsn = if (hopping) b2 and 0x3F else null
        val arfcn = if (!hopping) (((b1 and 3) shl 8) or (b2 and 0xFF)).takeIf { it in 0..1023 } else null
        return SdmState.GsmDedicated(type, subchannel, timeslot, tsc, hopping, maio, hsn, arfcn)
    }

    /** TS 44.018 §10.5.2.9 Cipher Mode Setting (low nibble): null = no ciphering, 0..6 = A5/1..A5/7. */
    private fun parseGsmCipherSetting(nibble: Int): Int? =
        if (nibble and 1 == 0) null else ((nibble shr 1) and 7).takeIf { it in 0..6 }

    /** Counts frequencies marked in a TS 44.018 §10.5.2.21 Mobile Allocation bitmap. */
    private fun mobileAllocationCount(body: ByteArray, offset: Int, len: Int): Int? {
        if (len <= 0 || offset + len > body.size) return null
        var bits = 0
        for (i in 0 until len) bits += Integer.bitCount(body[offset + i].toInt() and 0xFF)
        return bits.takeIf { it > 0 }
    }

    /** Fixed-length optional IE value sizes in GSM RR Assignment / Handover Command (TS 44.018 §9.1.2, §9.1.15). */
    private val GSM_RR_FIXED_IE = mapOf(
        0x7C to 2, 0x62 to 16, 0x63 to 1, 0x64 to 3, 0x66 to 1,
        0x1C to 3, 0x1D to 3, 0x1E to 9, 0x69 to 9, 0x12 to 9, 0x02 to 9,
    )

    /** Walks optional IEs of Assignment / Handover Command to extract Channel Mode, Mobile Allocation and Ciphering. */
    private fun parseGsmDedicatedOptions(body: ByteArray, from: Int, dst: SdmState.GsmDedicated) {
        var at = from
        while (at < body.size) {
            val iei = body[at++].toInt() and 0xFF
            if (iei == 0x2B && (at until body.size).all { body[it].toInt() and 0xFF == 0x2B }) return
            if (iei and 0x80 != 0) {
                if (iei ushr 4 == 0x9) dst.cipher = parseGsmCipherSetting(iei and 0x0F)
                continue
            }
            val fixed = GSM_RR_FIXED_IE[iei]
            if (fixed != null) {
                if (at + fixed > body.size) return
                if (iei == 0x63) dst.mode = body[at].toInt() and 0xFF
                at += fixed
                continue
            }
            if (at >= body.size) return
            val len = body[at++].toInt() and 0xFF
            if (at + len > body.size) return
            if (iei == 0x72) dst.frequencies = mobileAllocationCount(body, at, len)
            at += len
        }
    }

    /** Updates [SdmState.gsmDedicated] from downlink dedicated-channel GSM RR messages. */
    private fun heardGsmDedicated(sim: Int, type: Int, body: ByteArray, from: Int, state: SdmState) {
        when (type) {
            0x2E -> { // Assignment Command: 3B Channel Description, 1B Power Command, optional IEs
                if (body.size < from + 4) return
                val desc = parseGsmChannelDescription(body[from].toInt(), body[from + 1].toInt(), body[from + 2].toInt()) ?: return
                synchronized(state) {
                    val prev = state.gsmDedicated[sim]
                    desc.cipher = prev?.cipher
                    desc.mode = prev?.mode
                    if (body.size > from + 4) parseGsmDedicatedOptions(body, from + 4, desc)
                    state.gsmDedicated[sim] = desc
                }
            }
            0x2B -> { // Handover Command: 2B Cell Description, 3B Channel Description, 1B HO Ref, 1B Power, optional IEs
                if (body.size < from + 7) return
                val desc = parseGsmChannelDescription(body[from + 2].toInt(), body[from + 3].toInt(), body[from + 4].toInt()) ?: return
                synchronized(state) {
                    val prev = state.gsmDedicated[sim]
                    desc.cipher = prev?.cipher
                    desc.mode = prev?.mode
                    if (body.size > from + 7) parseGsmDedicatedOptions(body, from + 7, desc)
                    state.gsmDedicated[sim] = desc
                }
            }
            0x10 -> { // Channel Mode Modify: 3B Channel Description, 1B Channel Mode
                if (body.size < from + 4) return
                val desc = parseGsmChannelDescription(body[from].toInt(), body[from + 1].toInt(), body[from + 2].toInt()) ?: return
                val mode = body[from + 3].toInt() and 0xFF
                synchronized(state) {
                    val prev = state.gsmDedicated[sim]
                    desc.cipher = prev?.cipher
                    desc.frequencies = prev?.frequencies
                    desc.mode = mode
                    state.gsmDedicated[sim] = desc
                }
            }
            0x35 -> { // Ciphering Mode Command: 1B (low nibble = Cipher Mode Setting)
                if (body.size <= from) return
                val cipher = parseGsmCipherSetting(body[from].toInt() and 0x0F)
                synchronized(state) {
                    state.gsmDedicated.getOrPut(sim) { SdmState.GsmDedicated() }.cipher = cipher
                }
            }
            0x0D -> synchronized(state) { state.gsmDedicated.remove(sim) } // Channel Release
        }
    }

    /** Updates [SdmState.gsmDedicated] from a CS Immediate Assignment (0x3F on CCCH; TBF assignments ignored). */
    private fun heardGsmImmediateAssignment(sim: Int, body: ByteArray, from: Int, state: SdmState) {
        if (body.size < from + 9) return
        val modeOctet = body[from].toInt() and 0xFF
        // Bit 4 (Dedicated mode or TBF, TS 44.018 §10.5.2.25b): 0 = dedicated CS channel, 1 = packet TBF.
        if (modeOctet and 0x10 != 0) return
        val desc = parseGsmChannelDescription(body[from + 1].toInt(), body[from + 2].toInt(), body[from + 3].toInt()) ?: return
        val maLen = body[from + 8].toInt() and 0xFF
        desc.frequencies = mobileAllocationCount(body, from + 9, maLen)
        synchronized(state) { state.gsmDedicated[sim] = desc }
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
     * [onPscell]: the access was NR-DC's PSCell's ([accessOnPscell]); its TA is not the primary cell's, which keeps
     * that of its own last access.
     */
    internal fun nrTaOfCell(slot: Int, rachAt: Long, now: Long, pci: Int?, arfcn: Int?, ta: Int, state: SdmState, onPscell: Boolean = false): Int? {
        if (pci == null || arfcn == null) return null
        synchronized(state) {
            val known = state.accessCells.getOrPut(slot) { ArrayDeque() }
            val access = known.firstOrNull { kotlin.math.abs(it.at - rachAt) <= SAME_ACCESS_MS }
                ?: SdmState.AccessCell(rachAt).also {
                    known.addLast(it)
                    while (known.size > ACCESS_CELLS) known.removeFirst()
                }
            if (onPscell) access.onPscell = true
            if (access.onPscell) {
                // A past moment of a log is read with the accesses after it known too.
                val own = known.filter { !it.onPscell && it.at < access.at }.maxByOrNull { it.at }
                return own?.takeIf { it.pci == pci && it.arfcn == arfcn }?.ta
            }
            if (!access.settled) {
                access.pci = pci
                access.arfcn = arfcn
                access.settled = now - rachAt >= ACCESS_CELL_MS
            }
            access.ta = ta
            return ta.takeIf { access.pci == pci && access.arfcn == arfcn }
        }
    }

    /**
     * Whether an NR access (0xF1 20, [ssb] the SSB index it was made on) was NR-DC's PSCell's. The record is the same for
     * both groups and names no cell. In FR1 a cell has at most eight SSBs (TS 38.213 4.1), so a higher index beside an FR1
     * [primary] is the FR2 group's; otherwise the index tells where it is the PSCell's beam and not the primary cell's.
     */
    internal fun accessOnPscell(ssb: Int, primary: NrCarrier?, pscell: NrCarrier?): Boolean =
        (ssb >= FR1_SSBS && (primary?.band ?: FR2_BANDS) < FR2_BANDS) || (pscell?.beam == ssb && primary?.beam != ssb)

    private const val FR1_SSBS = 8
    /** NR bands from here on are FR2. */
    private const val FR2_BANDS = 257

    /** Delay after an access at which its primary cell is taken as the access's, ms. */
    private const val ACCESS_CELL_MS = 1_500L
    /** Arrival times (round time minus item age) within this of each other mean the same access, ms. */
    private const val SAME_ACCESS_MS = 500L
    /** Accesses kept per SIM: hours of a drive, so that a log's past moments have theirs. */
    private const val ACCESS_CELLS = 512

    // ── Random access (LTE 0x55, 0x17; settings 0x35–0x38) ─────────────────

    /** The SIM's random-access state in the stream's [state]; call under its lock. */
    private fun rachState(sim: Int, state: SdmState): SdmState.RachState = state.rachStates.getOrPut(sim) { SdmState.RachState() }

    /**
     * Settings the MAC applied at the last connection: 0x35 numberOfRA-Preambles and sizeOfRA-PreamblesGroupA (u16
     * each), 0x36 powerRampingStep (dB) and preambleInitialReceivedTargetPower (i8, dBm), 0x37 preambleTransMax,
     * ra-ResponseWindowSize (subframes) and mac-ContentionResolutionTimer (ms), 0x38 maxHARQ-Msg3Tx. Kept in [state]
     * for the SIM's next random access, with the PCell's [uplink]: its PCI and width in resource blocks.
     */
    private fun rachSettings(
        sim: Int, preambles: Bytes?, ramping: Bytes?, supervision: Bytes?, harq: Bytes?, pathloss: Double?, uplink: Pair<Int, Int>?, state: SdmState,
    ) {
        synchronized(state) {
            val rach = rachState(sim, state)
            uplink?.let { (pci, blocks) -> rach.uplinkBlocks[pci] = blocks }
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
     * connection request, 2 handover, 5 uplink data, 7 downlink data. The first SIM's response repeats in 0x17, which
     * closes the attempt; the second SIM has no 0x17 of its own ([rachAttempt]), so its response closes it.
     */
    private fun rachMessage(raw: QcLogRaw, p: Bytes, state: SdmState): ModemLog? {
        if (raw.payload.size < 4) return null
        return when (p.u8(0)) {
            0 -> synchronized(state) {
                val rach = rachState(raw.sim, state)
                val cause = p.u8(1)
                val retry = rach.failedAt?.let { clock(raw) - it in 0..RACH_BACKOFF_MS } == true && rach.cause == cause
                rach.preamble = p.u8(3)
                rach.lastTriggerAt = raw.at
                state.preamblesLogged = true
                rach.open = true
                rach.cause = cause
                rach.tries = if (retry) rach.tries + 1 else 1
                rach.failedAt = null
                RachTrigger(
                    raw.number, raw.at, raw.sim, reason = RACH_CAUSES[cause], contention = contention(rach), pathLoss = pathLoss(rach)?.roundToInt(),
                    config = config(rach), retry = retry,
                )
            }
            1 -> synchronized(state) {
                val rach = rachState(raw.sim, state)
                if (raw.sim < 2 || !rach.open || raw.payload.size < 13) null
                else answered(raw, rach, rnti = p.u16(11).takeIf { it != 0 }, timingAdvance = p.u16(7).takeIf { it <= LTE_TA_MAX })
            }
            else -> null
        }
    }

    /** The modem's clock where the record has it (ticks of 1/32768 s), else the arrival, ms: arrivals come in bursts. */
    private fun clock(raw: QcLogRaw): Long = raw.tick?.let { it * 1000 / 32_768 } ?: raw.at

    /**
     * Whether the SIM's access contends: a connection request always does, a dedicated preamble (past the cell's random
     * ones) is assigned by the network. In a handover the settings read are still the cell's before: null where they
     * would make the preamble a random one.
     */
    private fun contention(rach: SdmState.RachState): Boolean? = when {
        rach.cause == CAUSE_CONNECTION -> true
        else -> rach.preamble?.let { preamble -> rach.preambles?.let { preamble < it } }?.takeIf { !it || rach.cause != CAUSE_HANDOVER }
    }

    /** The settings and the path loss of the accessed cell; null in a handover, when those read are the last cell's. */
    private fun config(rach: SdmState.RachState): RachConfig? = rach.config.takeIf { rach.cause != CAUSE_HANDOVER }

    private fun pathLoss(rach: SdmState.RachState): Double? = rach.pathloss.takeIf { rach.cause != CAUSE_HANDOVER }

    /**
     * The response of the SIM's open attempt, as its end: a contention-based access still has to win the contention,
     * whose failure 0x15 tells later ([rachEvent]).
     */
    private fun answered(raw: QcLogRaw, rach: SdmState.RachState, rnti: Int?, timingAdvance: Int?): RachAttemptEnd {
        rach.open = false
        rach.answeredRnti = rnti
        rach.answeredAt = clock(raw)
        return RachAttemptEnd(
            raw.number, raw.at, raw.sim, counter = rach.tries.takeIf { it > 0 }, result = 0, contention = contention(rach), preamble = rach.preamble,
            targetPower = null, backoffMs = null, temporaryRnti = rnti, timingAdvance = timingAdvance, grant = null, grantBytes = null, uplinkEarfcn = null,
            txPower = initialPower(rach), config = config(rach), pathLoss = pathLoss(rach)?.roundToInt(), early = contention(rach) != false,
        )
    }

    /** A failed attempt of the SIM that no 0x17 will tell of; [result] as [RachAttemptEnd.result]. */
    private fun failed(raw: QcLogRaw, rach: SdmState.RachState, result: Int): RachAttemptEnd = RachAttemptEnd(
        raw.number, raw.at, raw.sim, counter = rach.tries.takeIf { it > 0 }, result = result, contention = contention(rach), preamble = rach.preamble,
        targetPower = null, backoffMs = null, temporaryRnti = null, timingAdvance = null, grant = null, grantBytes = null, uplinkEarfcn = null,
        txPower = initialPower(rach), config = config(rach), pathLoss = pathLoss(rach)?.roundToInt(),
    )

    /** The first preamble's power by the cell's target and the path loss, dBm. */
    private fun initialPower(rach: SdmState.RachState): Int? = config(rach)?.targetPower?.let { target -> pathLoss(rach)?.let { (target + it).roundToInt() } }

    /**
     * 0x15, LTE L1 Event: byte 0 is event type (0 RACH_ATTEMPT, 1 RACH_FAILURE), byte 1 is cause (0..4, matching
     * [RachTrigger.reason]) or failure note (0 Msg2, 1 Msg4 timer expiry, 2 Msg4 resolution failed, 3 aborted ->
     * [RachAttemptEnd.result] 1..4). Attempts only emit [RachTrigger] when 0x55 did not already trigger within 200 ms.
     *
     * A failure at Msg2 comes with the 0x17 of the same attempt, which says as much; the second SIM has none, so the note
     * ends its attempt. A later note comes when the contention timer has run out, 6 ms after its 64 or
     * 96 ms, long after the 0x17 that told of the response: it is an end of its own, by the attempt's temporary C-RNTI.
     */
    private fun rachEvent(raw: QcLogRaw, p: Bytes, state: SdmState): ModemLog? {
        if (raw.payload.size < 2) return null
        val event = p.u8(0)
        val note = p.u8(1)
        return when (event) {
            0 -> synchronized(state) {
                val rach = rachState(raw.sim, state)
                if (rach.lastTriggerAt != Long.MIN_VALUE && kotlin.math.abs(raw.at - rach.lastTriggerAt) <= 200L) null
                else {
                    rach.lastTriggerAt = raw.at
                    RachTrigger(raw.number, raw.at, raw.sim, reason = note.takeIf { it in 0..4 }, contention = null, pathLoss = rach.pathloss?.roundToInt(), config = rach.config)
                }
            }
            1 -> synchronized(state) {
                val rach = rachState(raw.sim, state)
                val result = (note + 1).takeIf { it in 1..4 }
                val now = clock(raw)
                val rnti = rach.answeredRnti
                when {
                    result == null -> null
                    result == 1 && raw.sim < 2 -> null
                    result == 1 && rach.open -> {
                        rach.open = false
                        rach.failedAt = now
                        failed(raw, rach, result)
                    }
                    result == 1 -> null
                    !rach.open && rnti != null && rach.answeredAt?.let { now - it in 0..(rach.config?.contentionTimerMs ?: 64) + RACH_NOTE_MS } == true -> {
                        rach.answeredRnti = null
                        if (result < 4) rach.failedAt = now
                        RachAttemptEnd(
                            raw.number, raw.at, raw.sim, counter = null, result = result, contention = true, preamble = null, targetPower = null, backoffMs = null,
                            temporaryRnti = rnti, timingAdvance = null, grant = null, grantBytes = null, uplinkEarfcn = null,
                        )
                    }
                    rach.open -> {
                        rach.open = false
                        failed(raw, rach, result)
                    }
                    else -> null
                }
            }
            else -> null
        }
    }

    /**
     * 0x17, the attempt: EARFCN (u32), PCI (u16), RA-RNTI (u16), preamble count, transmit power (i8, dBm), the response's
     * UL grant (u32, its low 20 bits as TS 36.213 §6.2 packs them), temporary C-RNTI (u16), timing advance (u16; 0xFFFF
     * without a response), result (1: answered). Up to ICD 6.06 the EARFCN is 16 bits, so everything after it sits two
     * bytes earlier (17 bytes in all, against 19).
     *
     * It is the first SIM's only: at the second SIM's response the modem writes the first SIM's last record once more,
     * under the first SIM. Such a copy has no preamble of its own before it, or an already ended attempt's C-RNTI; it is
     * all zeros, with no preamble counted, while the first SIM has made no access.
     */
    private fun rachAttempt(raw: QcLogRaw, p: Bytes, state: SdmState): ModemLog? {
        if (raw.payload.size < 17) return null
        val shift = if (raw.payload.size < 19) -2 else 0
        val counter = p.u8(8 + shift)
        if (counter == 0 && p.u16(0) == 0) return null
        val success = p.u8(18 + shift) == 1
        val rnti = p.u16(14 + shift).takeIf { it != 0 }
        val pci = p.u16(4 + shift).takeIf { it in 0..503 }
        return synchronized(state) {
            val rach = rachState(raw.sim, state)
            if (state.preamblesLogged && !rach.open || success && rnti != null && rnti == rach.answeredRnti) return@synchronized null
            // The settings arrive during connection setup, after the trigger: the attempt picks them up if present.
            val base = if (success) answered(raw, rach, rnti, null) else {
                rach.open = false
                rach.failedAt = clock(raw)
                failed(raw, rach, 1)
            }
            // Msg3 is contention's: after a dedicated preamble the grant is an ordinary one.
            val bits = p.u32(10 + shift).takeIf { success && base.contention != false && it in 1..0xFFFFF }
            val blocks = bits?.let { value -> pci?.let(rach.uplinkBlocks::get)?.let { Msg3Blocks.of(value, it) } }
            RachAttemptEnd(
                raw.number, raw.at, raw.sim, counter = counter.takeIf { it > 0 }, result = base.result, contention = base.contention,
                preamble = base.preamble, targetPower = null, backoffMs = null, temporaryRnti = rnti, timingAdvance = p.u16(16 + shift).takeIf { it <= LTE_TA_MAX },
                grant = bits?.let(com.efira.app.modem.qc.RachLogs::grant), grantBytes = blocks?.bytes, uplinkEarfcn = null, txPower = base.txPower,
                actualTxPower = p.u8(9 + shift).toByte().toInt(), raRnti = p.u16(6 + shift), config = base.config, pathLoss = base.pathLoss,
                earfcn = (if (shift < 0) p.u16(0) else p.u32(0)).takeIf { it in 1..262_143 }, pci = pci, rbStart = blocks?.start, rbCount = blocks?.count,
                early = base.early,
            )
        }
    }

    /** How long after a failed try the next preamble may come (the largest backoff, TS 36.321 7.2), ms. */
    private const val RACH_BACKOFF_MS = 1_000L

    /** The contention timer's end to the note about it, with a margin, ms. */
    private const val RACH_NOTE_MS = 60

    /** The largest LTE timing advance a random access response gives (11 bits, TS 36.321 6.1.3.3). */
    private const val LTE_TA_MAX = 1282

    private const val CAUSE_CONNECTION = 1
    private const val CAUSE_HANDOVER = 2
    private val RACH_CAUSES = mapOf(CAUSE_CONNECTION to 0, CAUSE_HANDOVER to 4, 5 to 2, 7 to 3)

    // ── NR random access (0xF1 20 and 12, 0xF2 62) ────────────────────────

    /**
     * 0xF1 20, one record per step of an attempt: metric number, a word (1), attempt number within the access,
     * preamble, SSB, SSB RSRP (dBm), a word, the RAR's timing advance, a word that is non-zero once the RAR came (both
     * 0 before), step: 0 preamble sent, 2 no response, 7 RAR, 8 contention resolved, 1 success, 6 given up. Interfaces
     * older than 9.00 (the step is a word there, 40 bytes in all) have 0 in the RAR's record too: the word before tells
     * it from the preamble's. On 9.00 (37 bytes) that word may be left over from the access before.
     */
    fun nrRachRecord(raw: QcLogRaw, p: Bytes): ModemLog? {
        // Trailing zeros may be dropped (a step 0 record ends early): missing bytes read as zero.
        if (raw.payload.size < 24) return null
        val answered = p.u32(32) != 0
        val rar = raw.payload.size >= 40 && answered && p.u8(36) == 0
        val step = if (rar) NrRachStep.RESPONSE else NR_RACH_STEPS[p.u8(36)] ?: return null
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

    /**
     * 0xF2's [NR_CRNTI]: metric number, whether the connection has a C-RNTI (byte), C-RNTI (u16); sent on setup and
     * release. A longer record is another one under the same number on an older interface (logs of helpers before v44).
     */
    fun nrConnectionRnti(raw: QcLogRaw, p: Bytes): ModemLog? {
        if (raw.payload.size !in 5..NR_CRNTI_BYTES) return null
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

    /** 0x06's PCell: its PCI and uplink width in resource blocks (the bandwidth's code: 0 1.4 MHz … 5 20 MHz). */
    internal fun uplinkWidth(p: Bytes): Pair<Int, Int>? =
        if (p.size < 22) null else listOf(6, 15, 25, 50, 75, 100).getOrNull(p.u32(18))?.let { blocks -> p.u16(16).takeIf { it in 0..503 }?.let { it to blocks } }

    fun phyParameters(p: Bytes, icd: Int = 0): List<PhyParams> {
        if (p.size < 20) return emptyList()
        // Up to ICD 4.99 the UE's antennas are a code too (0 one, 1 two, 2 four).
        fun ue(value: Int): Int? = if (icd in 1..499) mapOf(0 to 1, 1 to 2, 2 to 4)[value] else value.takeIf { it in 1..8 }
        val pcell = PhyParams(p.u16(16), when (p.u32(8)) { 1 -> 2; 2 -> 4; 3 -> 8; else -> null }, ue(p.u32(12)), p.u32(4) == 0, ulPrefix(p.u32(22)))
        val count = p.u32(26).coerceIn(0, 7)
        return listOf(pcell) + (0 until count).map { index ->
            val at = 30 + index * 26
            PhyParams(p.u16(at + 16), p.u32(at + 8).takeIf { it in 1..8 }, ue(p.u32(at + 12)), p.u32(at + 4) == 0, ulPrefix(p.u32(at + 22)))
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
     * lost, dropped, late, mean and max jitter, max delta, mean packet size). Mean/max jitter and max delta are in
     * 1/8 ms (125 µs) ticks. Supplies dropped/late counts and falls back for jitter when per-packet jitter is absent.
     */
    private fun withModemStats(stream: com.efira.app.modem.RtpStream, p: Bytes): com.efira.app.modem.RtpStream {
        val jitter = if (stream.jitterMs > 0.0) stream.jitterMs else p.u32(24) / 8.0
        return stream.copy(
            jitterMs = jitter,
            modemDropped = p.u32(16).toLong() and 0xFFFFFFFFL,
            modemLate = p.u32(20).toLong() and 0xFFFFFFFFL,
        )
    }

    /** Fallback received RTP summary from LTE 0x75 alone when per-packet RTP records (0x71) are absent. */
    internal fun rtpFromModemStats(p: Bytes): com.efira.app.modem.RtpStream? {
        if (p.size < 8) return null
        val packets = p.u32(4)
        if (packets <= 0) return null
        val lost = p.u32(12)
        return com.efira.app.modem.RtpStream(
            spanMs = p.u32(0), packets = packets, bytes = p.u32(8), lost = lost,
            ssrc = 0L, payloadBytes = p.u32(36), payloadType = -1,
            jitterMs = p.u32(24) / 8.0, clockHz = 0,
            total = packets.toLong() and 0xFFFFFFFFL, totalLost = lost.toLong() and 0xFFFFFFFFL,
            modemDropped = p.u32(16).toLong() and 0xFFFFFFFFL, modemLate = p.u32(20).toLong() and 0xFFFFFFFFL,
        )
    }

    /** A carrier's blocks by QPSK … 1024QAM over the helper's window; null if it saw none for that carrier. */
    private fun lteMods(p: Bytes, index: Int): List<Long>? =
        List(5) { p.u32(4 + 4 * (index * 5 + it)).toLong() and 0xFFFFFFFFL }.takeIf { counts -> counts.any { it > 0 } }

    private val LTE_DOWN = mapOf(0 to "DL-CCCH", 1 to "PCCH", 2 to "BCCH-BCH", 3 to "BCCH-DL-SCH", 4 to "DL-DCCH")
    private val LTE_UP = mapOf(0 to "UL-CCCH", 4 to "UL-DCCH")
    private val NR_DOWN = LTE_DOWN
    private val NR_UP = LTE_UP

    // ── One SIM's reading ─────────────────────────────────────────────────

    private fun sim(
        raw: SdmSimRaw, icd: Int, at: Long, state: SdmState, peerScells: Set<Pair<Int, Int>> = emptySet(), hsdpa: SdmItem? = null,
        onlyUmtsConnection: Boolean = false,
    ): SimRadio? {
        fun item(group: Int, command: Int, fresh: Boolean = true): Bytes? =
            raw.items[SdmRaw.key(group, command)]?.takeIf { !fresh || it.ageMs <= FRESH_MS }?.let { Bytes(it.bytes) }

        val basic = item(COMMON, BASIC_INFO)
        val rat = basic?.let(::technology)
        // 2G: its own items (leftover LTE items are not the current cells).
        if (rat == RAT_GSM || rat == RAT_GPRS) return gsm(raw, packet = rat == RAT_GPRS, state) { command, fresh -> item(EDGE, command, fresh) }
        // 3G likewise.
        if (rat == RAT_WCDMA || rat == RAT_HSDPA) {
            // This RF item layout is from interface version 5 on; earlier ones had no PSC.
            val rf = item(HSPA, HSPA_RF)?.takeIf { rfWithPsc(icd) }
            val carrier = umtsCarrier(raw.items, icd)
            // The receiver's own items (radio 0) belong to this SIM while the RF item names its carrier, or while it alone
            // has a 3G connection: in a connection's gaps the RF item reports the other SIM's carrier (seen on a
            // Tensor G5, for part of the seconds on a dedicated channel) while the statistics stay this SIM's.
            val shared = rf != null && rf.u16(0) == carrier || onlyUmtsConnection
            // The receiver's statistics, within about two of their periods: HSDPA (200 ms), HSUPA and RLC (1 s).
            fun recent(item: SdmItem?, ms: Long) = item?.takeIf { it.ageMs <= ms }?.let { Bytes(it.bytes) }
            val rlcItem = raw.items[SdmRaw.key(HSPA, HSPA_RLC)]
            val rlc = rlcItem?.takeIf { it.ageMs <= 2_200 && rlcFollows(state, at - it.ageMs) }
            // This SIM's own acknowledged RLC counters (every 200 ms in a connection), against those of the last round.
            val rlcAm = raw.items[SdmRaw.key(HSPA, HSPA_RLC_AM)]?.takeIf { it.ageMs <= 1_000 }
                ?.let { rlcAmChange(state, raw.slot, at - it.ageMs, Bytes(it.bytes)) }
            val hspa = UmtsHspa(recent(hsdpa, 600), recent(raw.items[SdmRaw.key(HSPA, HSPA_HSUPA)], 2_200), rlc?.let { Bytes(it.bytes) }, rlcAm, rlcItem != null)
            return wcdma(raw, carrier, umtsConnected(raw.items), rf, item(HSPA, HSPA_NETWORK, fresh = false),
                raw.items[umtsHeardKey]?.let { Bytes(it.bytes) }, { command, fresh -> item(HSPA, command, fresh) }, shared, hspa, item(SCHEDULED, HSPA_TPC_SECOND))
        }
        // CDMA2000 has no technology code of its own: its fresh items decide, unless LTE's cells are fresh too.
        if (rat != RAT_NR_NSA && rat != RAT_NR_SA) SdmCdma.radio(raw, icd, state, raw.items[SdmRaw.key(LTE, CELL_INFO)])?.let { return it }
        fun report(group: Int, command: Int): SdmItem? = raw.items[SdmRaw.key(group, command)]?.takeIf { it.ageMs <= FRESH_MS }
        // Interface 6.22 sends a 12-byte totals-only metric 13 (no per-cell rates) and places NR RRC/config under 0xF2.
        val icd6 = icd in 1 until 700
        // An older interface stores 13's cells differently ([macCellsApart]): converted to the newer layout here and
        // read as such. It lists no primary cell among them, in NSA either.
        val macApart = !icd6 && listOfNotNull(report(METRIC, NR_MAC), report(LAST_METRIC, NR_MAC)).any { macCellsApart(icd, Bytes(it.bytes)) }
        fun flagged(item: SdmItem?): SdmItem? = if (macApart && item != null) SdmItem(item.ageMs, macAsFlagged(Bytes(item.bytes))) else item
        val nsa = rat != RAT_NR_SA
        val counted = flagged(report(METRIC, NR_MAC))?.let { mac ->
            nrCounted(mac, report(METRIC, NR_RLC), report(METRIC, NR_PDCP), flagged(report(LAST_METRIC, NR_MAC)), report(LAST_METRIC, NR_RLC), nsa, primaryListed = nsa && !macApart, totalsOnly = icd6)
        }
        val mac = counted?.mac
        val layers = counted?.let { layerRates(it.mac, it.rlc, it.pdcp) }
        // Interfaces older than 9.00 number 0xF2 differently ([NR_RRC_STATE_703]).
        val numbered = icd !in 1 until 900
        // NR PHY numbers come without a SIM and are given to each SIM (ShannonSource): 28 names the SIM whose
        // connection it counts, and only that SIM reads it.
        fun own(record: Bytes) = record.u8(NR_DOWNLINK_SIM) == raw.slot
        // Helpers before v11 stored whichever cell's 28 came last under one key, an SCell's too.
        // Before v47 NR-DC's PSCell, index 0 as well but not on PHY carrier 0, took turns with the primary cell.
        val shared = item(METRIC2, NR_DOWNLINK)?.takeIf { numbered && it.size <= NR_DOWNLINK_MOST && own(it) }
        val ofPrimary = shared != null && shared.u8(7) == 0 && phyCarrier(shared) == 0
        val downlink = shared?.takeIf { ofPrimary }?.let(::nrDownlink)
        val scellDownlinks = HashMap<Int, NrDownlink>()
        if (shared != null && !ofPrimary) scellDownlinks[shared.u8(7)] = nrDownlink(shared)
        for ((key, value) in raw.items) {
            if (!numbered || key shr 8 != SCELL_DOWNLINK || value.ageMs > FRESH_MS) continue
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
        val serving622 = item(METRIC2, NR_SERVING_622, fresh = false)?.takeIf { icd6 }
        val config622 = item(METRIC2, NR_CONFIG_622, fresh = false)?.takeIf { icd6 }
        // Interfaces older than 9.00 list the configurations of the SCells, the MCG's or the SCG's, in one record.
        val olderScells = when {
            older -> (item(METRIC2, NR_SCELL_CONFIG_OLDER, fresh = false) ?: item(METRIC2, NR_SCELL_CONFIG_702, fresh = false))
                ?.let { olderScellConfigs(it, lowPci = true) }
            icd == 702 -> (item(METRIC2, NR_SCELL_CONFIG_702, fresh = false) ?: item(METRIC2, NR_SCELL_CONFIG_OLDER, fresh = false))
                ?.let { olderScellConfigs(it, lowPci = true) }
            !numbered -> (item(METRIC2, NR_SCELL_CONFIG_703, fresh = false) ?: item(METRIC2, NR_SCELL_CONFIG_703_ALT, fresh = false))
                ?.let { olderScellConfigs(it, lowPci = false) }
            else -> null
        }.orEmpty()
        // Interfaces older than 9.00 have no 28 to name the SIM: slot records belong to the SIM whose NR MAC counts (13
        // comes with the SIM's own radio). On 7.00 only helpers v33+ read its records correctly and flag that in the power
        // item (word at 44); older helpers took them for interface 9 records, and their sums stay unused.
        val layout = item(SCHEDULED, NR_POWER)?.u32(44) ?: 0
        // A log from another recorder may hold no 0xF2 at all (its message mask left it out): then, too, the SIM whose NR
        // MAC counts. The modem answers for both SIMs, so a 28 of any age naming the other one still rules this one out.
        val named = raw.items.any { (key, value) ->
            key == SdmRaw.key(METRIC2, NR_DOWNLINK) && value.bytes.size <= NR_DOWNLINK_MOST || key shr 8 == SCELL_DOWNLINK
        }
        val nrOwn = if (numbered && named) shared != null || scellDownlinks.isNotEmpty() else counted != null && (!older || layout != 0)
        // Interface 7.03 lays 0xF1 1 out differently: helpers before v43 took the third receiver's SINR for the rank.
        // v43 marks the records it reads by their own layout (the same word at 44).
        val rankRead = numbered || layout != 0
        val counts = CellCounts(mac, layers, downlink, scellDownlinks, primaryListed = !macApart, totalsOnly = icd6)
        // By PHY carrier number; from helpers before v47 by half of it.
        val byCarrier = item(SCHEDULED, NR_SCHEDULED_CARRIERS)?.takeIf { nrOwn }
        val byCarrierUp = item(SCHEDULED, NR_SCHEDULED_UP_CARRIERS)?.takeIf { nrOwn }
        val halved = if (byCarrier == null) item(SCHEDULED, NR_SCHEDULED_CARRIERS_HALVED)?.takeIf { nrOwn } else null
        val halvedUp = if (byCarrierUp == null) item(SCHEDULED, NR_SCHEDULED_UP_CARRIERS_HALVED)?.takeIf { nrOwn } else null
        // Uplink over the helper's last second (v35) where granted in it; else 0x13's last grant (older helper).
        val upSecond = item(SCHEDULED, LTE_UP_SECOND)?.let(::lteUpSecond)
        val dlGapMs = raw.items[SdmRaw.key(LTE, DOWNLINK_INFO)]?.takeIf { it.ageMs <= FRESH_MS }?.let { dl ->
            val recordAt = at - dl.ageMs
            synchronized(state) {
                val prev = state.lteDlAt[raw.slot]
                when {
                    prev == null -> { state.lteDlAt[raw.slot] = recordAt to 0L; 0L }
                    Math.abs(recordAt - prev.first) <= 50 -> prev.second
                    recordAt > prev.first -> (recordAt - prev.first).also { state.lteDlAt[raw.slot] = recordAt to it }
                    else -> { state.lteDlAt[raw.slot] = recordAt to 0L; 0L }
                }
            }
        } ?: 0L
        val scheduled = Scheduled(
            nrDown = item(SCHEDULED, NR_SCHEDULED_DOWN)?.takeIf { nrOwn }?.let(::nrScheduledDown),
            nrUp = item(SCHEDULED, NR_SCHEDULED_UP)?.takeIf { nrOwn }?.let { nrScheduledUp(it, state) },
            lteDown = lteDown(item(SCHEDULED, LTE_DOWN_SECOND), item(LTE, DOWNLINK_INFO), icd, dlGapMs),
            lteUp = upSecond?.getOrNull(0) ?: item(LTE, UPLINK_INFO)?.let { lteUplink(it, icd) },
            lteUpScells = item(LTE, UPLINK_INFO)?.let { lteUplinkScells(it, icd) }.orEmpty().let { last ->
                List(maxOf(last.size, (upSecond?.size ?: 1) - 1)) { upSecond?.getOrNull(it + 1) ?: last.getOrNull(it) }
            },
            nrPower = item(SCHEDULED, NR_POWER)?.takeIf { nrOwn }?.let { nrPower(it, rankRead) },
            nrCarriers = (byCarrier?.let(::nrScheduledByCarrier) ?: halved?.let(::nrScheduledCarriers)).orEmpty(),
            nrRanks = (byCarrier?.let(::nrRanksByCarrier) ?: halved?.let(::nrCarrierRanks)).orEmpty().takeIf { rankRead }.orEmpty(),
            nrCqis = (byCarrier?.let(::nrCqisByCarrier) ?: halved?.let(::nrCarrierCqis)).orEmpty(),
            // Helpers before v44 misread an older interface's records; v44 ends the item with a word of 1.
            nrCsiSinr = item(SCHEDULED, NR_CSI_SINR)?.takeIf { nrOwn && (numbered || it.u32(36) != 0) }?.let(::nrCsiSinr),
            nrPhySinr = item(SCHEDULED, NR_PHY_SINR)?.takeIf { nrOwn }?.let(::nrPhySinr),
            nrUpCarriers = (byCarrierUp?.let { nrScheduledUpByCarrier(it, state) } ?: halvedUp?.let { nrScheduledUpCarriers(it, state) }).orEmpty(),
            halved = halved != null || halvedUp != null,
            nrBwps = byCarrier?.let(::nrBwpsByCarrier).orEmpty(),
        )
        // Voice RTP and IMS codec details apply on both LTE (VoLTE) and NR SA (VoNR).
        val told = raw.items[imsCodecKey]?.let { Bytes(it.bytes) }
        val bandwidth = told?.u32(0)?.takeIf { it > 0 }
        val rtpDown = (item(SCHEDULED, RTP_DOWN)?.let(::rtp)?.let { stream -> item(LTE, RTP_STAT_RX)?.let { withModemStats(stream, it) } ?: stream }
            ?: item(LTE, RTP_STAT_RX)?.let(::rtpFromModemStats))?.copy(bandwidthHz = bandwidth)
        val rtpUp = item(SCHEDULED, RTP_UP)?.let(::rtp)?.copy(bandwidthHz = bandwidth)
        val callLink = told?.u32(8)?.takeIf { it > 0 }?.let { com.efira.app.modem.CallLink(it, null, null) }
        // The NR primary cell's timing advance: the last NR random access's, held.
        val nrTa = item(METRIC, NR_RACH, fresh = false)?.let(::nrTimingAdvance)
        if (rat == RAT_NR_SA) {
            // SA: no LTE items are sent (leftover ones are not the current cells).
            val rrcState = when {
                icd6 -> NR_RRC_STATE_622
                older || icd in 700..702 -> NR_RRC_STATE_OLDER
                numbered -> NR_RRC_STATE
                else -> NR_RRC_STATE_703
            }
            val connection = (item(METRIC2, rrcState, fresh = false)?.takeIf { rrcState != NR_RRC_STATE_OLDER || it.size in 5..6 }
                ?: item(METRIC2, NR_RRC_STATE_2025, fresh = false).takeIf { numbered })?.let(::nrRrcState)
            val configs = item(METRIC2, NR_SCG_SCELL_CONFIG, fresh = false)?.takeIf { numbered }?.let(::scellConfigs).orEmpty()
            val group = secondaryGroup(report(METRIC, NRDC_PSCELL), report(METRIC, NRDC_SCELLS), report(METRIC, NR_BEST_CELL), icd)?.takeIf { connection != "IDLE" }?.let { found ->
                Scg(found.primary?.asPrimary(listOfNotNull(item(METRIC, NR_SCG_CONFIG, fresh = false)?.let(::nrConfig))), found.scells.map { it.asScell(configs) })
            }
            val sa = standalone(
                rrc = when { icd6 -> serving622; older -> olderList; else -> at43 }, best = item(METRIC, NR_BEST_CELL), scells = item(METRIC, NR_SCG),
                neighbours = listOfNotNull(item(METRIC, NR_NEIGHBOURS), item(METRIC, NR_OTHER_NEIGHBOURS)) +
                    (if (group == null) emptyList() else listOfNotNull(item(METRIC, NRDC_NEIGHBOURS), item(METRIC, NRDC_OTHER_NEIGHBOURS))),
                config = config622 ?: configAt43 ?: item(METRIC, NR_CONFIG, fresh = false),
                scellConfig = item(METRIC2, NR_SCELL_CONFIG, fresh = false).takeIf { numbered }, olderScells = olderScells, lenient = older, group = group, icd = icd,
            )
            if (sa == null && !raw.known) return null
            // The access's timing advance only while on the cell it was made on.
            val pcell = sa?.cells?.firstOrNull { it.role == CellRole.PRIMARY }
            val rachAt = raw.items[SdmRaw.key(METRIC, NR_RACH)]?.let { at - it.ageMs }
            val onPscell = item(METRIC, NR_RACH, fresh = false)?.let { accessOnPscell(it.u32(16), sa?.carriers?.firstOrNull(), group?.primary) } == true
            val cellTa = if (nrTa == null || rachAt == null) null else nrTaOfCell(raw.slot, rachAt, at, pcell?.pci, pcell?.arfcn, nrTa, state, onPscell)
            return SimRadio(
                raw.subscriptionId, raw.slot, raw.carrier, if (sa != null) NetworkMode.NR_SA else NetworkMode.NONE, sa?.cells.orEmpty(),
                sa?.let {
                    standaloneDiag(it, counts, scheduled, configs.mapNotNull { scell -> scell.index }, state)
                        .copy(nrTimingAdvance = cellTa, nrRrcState = connection, rtpDown = rtpDown, rtpUp = rtpUp, callLink = callLink)
                },
            )
        }
        val cells = ArrayList<RadioCell>()
        var nrLegs: List<NrLeg> = emptyList()
        val serving = item(LTE, CELL_INFO)?.let { cellInfo(it, icd) }
        val rawCarriers = item(LTE, CA_INFO)?.let { caInfo(it, icd) }
        val carriers = if (rawCarriers == null || peerScells.isEmpty()) rawCarriers else {
            rawCarriers.take(1) + rawCarriers.drop(1).filterNot { c ->
                !c.activated && c.rsrp == null && c.rsrq == null && c.rssi == null && c.sinr == null && (c.earfcn to c.pci) in peerScells
            }
        }
        val quality = item(LTE, CHANNEL_QUALITY)?.let { channelQuality(it, icd) }.orEmpty()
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
            val primaryConfigs = when {
                config622 != null -> listOf(nrConfig(config622))
                configAt43 != null -> listOf(nrConfig(configAt43))
                else -> listOfNotNull(item(METRIC, NR_SCG_CONFIG, fresh = false), item(METRIC, NR_CONFIG, fresh = false)).map(::nrConfig)
            }
            val scellConfigs = if (numbered) item(METRIC2, NR_SCG_SCELL_CONFIG, fresh = false)?.let(::scellConfigs).orEmpty() else olderScells
            val scg = scg(serving622 ?: at43.takeIf { !older }, item(METRIC, NR_BEST_CELL), item(METRIC, NR_SCG), older = configAt43?.let(::nrConfig), counting = counted != null, icd = icd)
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
            val nrMeasured = item(METRIC, NR_BEST_CELL)?.let { nrBestCell(it, icd) }.orEmpty() + item(METRIC, NR_NEIGHBOURS)?.let(::nrNeighbours).orEmpty()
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
        val power = item(LTE, UPLINK_INFO)?.let { uplinkPower(it, icd) }
        rachSettings(
            raw.slot + 1, item(LTE, PREAMBLE_INFO, fresh = false), item(LTE, POWER_RAMPING, fresh = false), item(LTE, RA_SUPERVISION, fresh = false),
            item(LTE, MSG3_HARQ, fresh = false), power?.pathloss, item(LTE, PHY_PARAMETER, fresh = false)?.let(::uplinkWidth), state,
        )
        val extra = Extra(
            phy = item(LTE, PHY_PARAMETER, fresh = false)?.let { phyParameters(it, icd) }.orEmpty(), power = power, mods = item(SCHEDULED, LTE_MODS),
            rtpDown = rtpDown, rtpUp = rtpUp, link = callLink,
        )
        val lteRrc = item(LTE, RRC_STATUS, fresh = false)?.let(::lteRrcState) ?: synchronized(state) { state.lteRrcState[raw.slot + 1] }
        val stats = carriers?.let {
            diag(it, item(LTE, CELL_SEARCH)?.let(::antennas).orEmpty(), quality, item(LTE, RF)?.let { rf -> txPower(rf, icd) }, nrLegs, layers, scheduled, extra, state)
                .copy(
                    nrTimingAdvance = nrTa, lteRrcState = lteRrc, lteLayers = lteLayerRates(it, item(LTE, RLC_STATISTICS), item(LTE, PDCP_STATISTICS)),
                    // Only treat downlink as counted when a 0x12 record arrived in this window.
                    lteDownCounted = lteDownCame(
                        raw.items[SdmRaw.key(SCHEDULED, LTE_DOWN_SECOND)]?.takeIf { it.ageMs <= FRESH_MS },
                        raw.items[SdmRaw.key(LTE, DOWNLINK_INFO)],
                    ),
                    lteDownModsCounted = if (raw.items[SdmRaw.key(SCHEDULED, LTE_DOWN_SECOND)]?.takeIf { it.ageMs <= FRESH_MS } != null) {
                        extra.mods != null && lteDownCame(
                            raw.items[SdmRaw.key(SCHEDULED, LTE_DOWN_SECOND)]?.takeIf { it.ageMs <= FRESH_MS },
                            raw.items[SdmRaw.key(LTE, DOWNLINK_INFO)],
                        )
                    } else {
                        extra.mods != null || item(LTE, DOWNLINK_INFO) != null
                    },
                    lteUpCounted = item(LTE, UPLINK_INFO) != null,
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

    /**
     * The basic info's technology (byte 0) in the numbers above. The modem has two numberings: 0x10 GERAN, 0x11 GERAN
     * compact, 0x12 UTRAN, 0x13 GERAN with EGPRS, 0x14 / 0x15 / 0x16 UTRAN with HSDPA / HSUPA / both, 0x17 E-UTRAN,
     * 0x19 LTE of unknown kind, 0x20 / 0x21 NR; and the older 1 GSM, 2 GPRS, 3 UMTS, 4 EDGE, 5 HSPA, 6 LTE.
     */
    private fun technology(basic: Bytes): Int = when (val code = basic.u8(0)) {
        1, 0x11 -> RAT_GSM
        2, 4 -> RAT_GPRS
        3 -> RAT_WCDMA
        5, 0x15, 0x16 -> RAT_HSDPA
        6, 0x19 -> RAT_LTE
        else -> code
    }

    // ── 2G (the EDGE group) ─────────────────────────────────────────────────────────────────────────
    // Layouts as an Exynos 5400 sends them.

    /** A SIM on 2G. [packet]: also registered for packet data (the modem's RAT is GPRS, not GSM). */
    private fun gsm(raw: SdmSimRaw, packet: Boolean, state: SdmState, item: (command: Int, fresh: Boolean) -> Bytes?): SimRadio? {
        val serving = item(EDGE_SCELL, true)
        val neighbours = item(EDGE_NCELL, true)
        val primary = serving?.let { gsmServing(it, state) }
        val others = (neighbours?.let(::gsmNeighbours).orEmpty().filter { it.arfcn != primary?.arfcn } + item(EDGE_UMTS_NCELL, true)?.let(::gsmUmtsNeighbours).orEmpty())
            .sortedByDescending { it.rssi ?: it.rsrp ?: -999.0 }
        val cells = listOfNotNull(primary) + others
        if (!raw.known && cells.isEmpty()) return null
        val stats = if (primary != null && serving != null) gsmStats(raw.slot + 1, primary, serving, neighbours, state, item) else null
        return SimRadio(
            raw.subscriptionId, raw.slot, raw.carrier, if (primary != null) NetworkMode.GSM else NetworkMode.NONE, cells, stats,
            packet = packet.takeIf { primary != null },
        )
    }

    /** EDGE 0x05 byte 25 (channel mode enum) mapped to TS 44.018 §10.5.2.6 channel mode octets. */
    private val GSM_CHANNEL_MODES = intArrayOf(0x00, 0x01, 0x03, 0x0B, 0x13, 0x0F, 0x21, 0x41)

    /**
     * 2G stats in the shape Qualcomm's diagnostics give them: C1/C2 of the serving cell and of the neighbours the
     * modem has identified, the dedicated channel when active (EDGE 0x05 byte 26 in 1..5, with RxLev/RxQual from
     * EDGE 0x0B), plus the GPRS/EDGE transfer while one runs (the state item says so several times a second).
     * Layouts as an Exynos 5400 sends them in EDGE.
     * In packet mode byte 29 stays 0 (not valid for GPRS TA); timing advance is taken only on an active dedicated
     * channel. Transmit power (0x05 byte 28, 0x0B u16 at 14) is direct dBm, not GSM PCL.
     */
    private fun gsmStats(sim: Int, primary: RadioCell, serving: Bytes, neighbours: Bytes?, sdmState: SdmState, item: (command: Int, fresh: Boolean) -> Bytes?): DiagStats {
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
        val meas = item(EDGE_MEASUREMENTS, true)
        val chType = serving.u8(26)
        val dedicated = if (chType in 1..5) {
            val ota = synchronized(sdmState) { sdmState.gsmDedicated[sim]?.copy() }
            val fallback = if (serving.size >= 25) parseGsmChannelDescription(serving.u8(22), serving.u8(23), serving.u8(24)) else null
            val ch = ota?.takeIf { it.timeslot != null } ?: fallback
            val cipherInd = serving.u8(27)
            GsmDedicatedChannel(
                type = when (chType) { 1 -> 0; 2, 5 -> 1; 3 -> 2; 4 -> 3; else -> ch?.type },
                subchannel = ch?.subchannel,
                timeslot = ch?.timeslot,
                tsc = ch?.tsc,
                hopping = ch?.hopping,
                maio = ch?.maio,
                hsn = ch?.hsn,
                arfcn = ch?.arfcn,
                frequencies = ota?.frequencies,
                cipher = if (cipherInd == 0) null else ota?.cipher,
                mode = GSM_CHANNEL_MODES.getOrNull(serving.u8(25)) ?: ota?.mode,
                dtx = serving.u8(18).takeIf { it in 0..1 }?.let { it == 1 },
                txLevel = null,
                timingAdvance = serving.u8(29).takeIf { it in 0..63 },
                radioLinkCounter = null,
                rxLevFull = meas?.u16(6)?.takeIf { it in 0..63 },
                rxLevSub = meas?.u16(10)?.takeIf { it in 0..63 },
                rxQualFull = meas?.u16(8)?.takeIf { it in 0..7 },
                rxQualSub = meas?.u16(12)?.takeIf { it in 0..7 },
            )
        } else {
            if (chType == 0) synchronized(sdmState) { sdmState.gsmDedicated.remove(sim) }
            null
        }
        val txDbm = gprs?.txDbm ?: if (dedicated != null) meas?.u16(14)?.takeIf { it in 1..39 } ?: serving.u8(28).takeIf { it in 1..39 } else null
        return DiagStats(
            windowMs = 1000, carriers = emptyList(), gprs = gprs,
            gsm = DiagGsm(ci = null, dedicated = dedicated, reselection = reselection, channels = channels, txDbm = txDbm, timingAdvance = dedicated?.timingAdvance),
        )
    }

    /**
     * A GPRS/EDGE transfer:
     * - state (0x0A): 4 while a TBF is up (1 in packet idle), the first timeslot, then the downlink and uplink
     *   timeslots as in TS 44.060 TIMESLOT_ALLOCATION (top bit is TN 0);
     * - RLC (0x01, on change): current downlink coding (MCS number, 0xFF none) at 1, uplink window (u16) at 3,
     *   downlink window at 5; 192 and 384 until the network sets others (seen: 256, 512);
     * - quality (0x03): C value at 0 (0..63), GMSK mean BEP at 4 (0..31) and 8PSK mean BEP at 12 (0..31), s32 each (-1 absent);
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
        val quality = item(EDGE_QUALITY, true)?.takeIf { it.size >= 5 }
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
        val gmskMean = quality?.u32(4)?.takeIf { it in 0..31 }
        val gmskCv = if (gmskMean != null) quality.u32(8).takeIf { it in 0..7 } else null
        val psk8Mean = quality?.u32(12)?.takeIf { it in 0..31 }
        val psk8Cv = if (psk8Mean != null) quality.u32(16).takeIf { it in 0..7 } else null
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
            gmskMeanBep = gmskMean, psk8MeanBep = psk8Mean, gmskCvBep = gmskCv, psk8CvBep = psk8Cv,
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

    /** Key of the round item with a call's codec bandwidth, rate and round trip ([ImsCodecLog]); the app's own too. */
    val imsCodecKey: Int = SdmRaw.key(0x86, 0x01)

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
        if (technology(basic) != RAT_WCDMA && technology(basic) != RAT_HSDPA) return null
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
        return (technology(basic) == RAT_WCDMA || technology(basic) == RAT_HSDPA) && basic.u8(1) in 3..4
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
        item: (command: Int, fresh: Boolean) -> Bytes?, shared: Boolean, hspa: UmtsHspa = UmtsHspa(null, null),
        tpcSum: Bytes? = null,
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
        // Neighbours: in a connection the sets measured for handover, in idle those measured for reselection, on the
        // carrier and on others.
        val around = (if (connected) item(HSPA_CELLS, true)?.let(::umtsCellSets) else item(HSPA_RESELECTION, true)?.let(::umtsReselection))
            .orEmpty().filter { it.psc != psc }.map { it to uarfcn }
            .plus(if (connected) emptyList() else item(HSPA_INTERFREQ, true)?.let(::umtsInterFrequency).orEmpty())
            .distinctBy { (cell, channel) -> cell.psc to channel }
            .sortedWith(compareByDescending<Pair<UmtsCell, Int>> { it.first.ecno }.thenByDescending { it.first.rscp })
            .take(UMTS_ROWS - 1)
            .map { (cell, channel) ->
                RadioCell(
                    rat = Rat.WCDMA, role = CellRole.NEIGHBOUR, pci = cell.psc, arfcn = channel,
                    band = if (channel == uarfcn) band else com.efira.app.modem.qc.wcdmaBandForUarfcn(channel),
                    rsrp = cell.rscp.toDouble(), rsrq = cell.ecno.toDouble(),
                )
            }
        // Transmit power: the RF item's; in a connection's gaps, when it reports the other SIM's carrier, this SIM's own
        // uplink power item's (0x2A, [umtsStats]), every 200 ms while it transmits.
        val txPower = level(7, 1.0, -71.0) ?: raw.items[SdmRaw.key(HSPA, HSPA_UL_POWER)]?.takeIf { connected && it.ageMs <= 1_000 }
            ?.let { Bytes(it.bytes).u32(31) }?.takeIf { it in -60..40 }?.toDouble()
        val speechDown = item(HSPA_VOCODER_RX, true)?.takeIf { connected }?.let { umtsSpeech(it, sent = false) }
        val speechUp = item(HSPA_VOCODER_TX, true)?.takeIf { connected }?.let { umtsSpeech(it, sent = true) }
        val stats = umtsStats(txPower, connected, item, shared, hspa, psc, speechDown?.frame, speechUp?.frame, tpcSum)
        val codecs = if (speechDown != null || speechUp != null) com.efira.app.modem.SpeechCodecs(speechDown?.codec, speechUp?.codec) else null
        val diag = if (stats != null || codecs != null) DiagStats(windowMs = 1000, carriers = emptyList(), wcdma = stats, speech = codecs) else null
        return SimRadio(raw.subscriptionId, raw.slot, raw.carrier, NetworkMode.WCDMA, listOf(cell) + around, diag)
    }

    /** A call's codec ("AMR-WB 12.65") and commonest frame type one way ([DiagWcdma.speechFrameDown] numbering). */
    class UmtsSpeech(val codec: String, val frame: Int)

    /**
     * A call's speech frames one way, counted over the modem's last 200 ms for each of 18 codec modes in turn: AMR
     * 4.75…12.2 (0–7), AMR-WB 6.60…23.85 (8–16) and an AMR-WB one without a rate (17). Received (0x60), 8 bytes a mode:
     * the count of each receive frame type of TS 26.093 (good, degraded, onset, bad, SID first, SID update, SID bad, no
     * data); sent (0x61), 4 bytes a mode: speech, SID first, SID update, no data. All zero outside a call. The mode with
     * the most frames is the one in use: on a Tensor G5 in a 3G call only AMR-WB 12.65 counted, ten frames a record
     * (speech, or one or two SID updates and no data in silence).
     */
    internal fun umtsSpeech(p: Bytes, sent: Boolean): UmtsSpeech? {
        val size = if (sent) 4 else 8
        val counts = (0 until UMTS_CODEC_MODES).map { mode -> (0 until size).sumOf { p.u8(mode * size + it) } }
        val mode = counts.indices.maxByOrNull { counts[it] }?.takeIf { counts[it] > 0 } ?: return null
        val type = (0 until size).maxByOrNull { p.u8(mode * size + it) } ?: return null
        val codec = when (mode) {
            in 0..7 -> "AMR " + AMR_KBPS[mode]
            in 8..16 -> "AMR-WB " + AMR_WB_KBPS[mode - 8]
            else -> "AMR-WB"
        }
        return UmtsSpeech(codec, if (sent) SENT_AS_RECEIVED[type] else type)
    }

    private const val UMTS_CODEC_MODES = 18
    private val AMR_KBPS = listOf("4.75", "5.15", "5.90", "6.70", "7.40", "7.95", "10.20", "12.20")
    private val AMR_WB_KBPS = listOf("6.60", "8.85", "12.65", "14.25", "15.85", "18.25", "19.85", "23.05", "23.85")
    /** A sent frame type (speech, SID first, SID update, no data) as the receive type of the same name. */
    private val SENT_AS_RECEIVED = listOf(0, 4, 5, 7)

    /**
     * The receiver's HSDPA (0x15), HSUPA (0x35) and RLC (0x3B, [umtsRlc]) statistics of the moment. They come for
     * whichever SIM's connection the receiver serves: HSUPA and RLC without a SIM (radio 0), HSDPA under the first SIM's
     * radio even while only the second is connected (seen on a Tensor G5). [rlcAm]: the SIM's
     * own acknowledged RLC PDUs since the last round ([rlcAmChange]). [rlcSent]: the modem has sent RLC statistics since
     * the helper started (helper v51 on).
     */
    class UmtsHspa(val hsdpa: Bytes?, val hsupa: Bytes?, val rlc: Bytes? = null, val rlcAm: RlcAmRound? = null, val rlcSent: Boolean = false)

    /** A SIM's acknowledged RLC data PDUs over a round: sent (those sent again included), sent again, received, in error. */
    class RlcAmRound(val sent: Long, val again: Long, val received: Long, val bad: Long)

    /**
     * Whether the receiver's RLC statistics record made at [madeAt] (0x3B) follows the one before within 2.5 s. Each
     * record counts from the one before, and after a pause one can hold minutes: on a Tensor G5, 165 s of the second
     * SIM's bearer came in one record once the first SIM's connection had ended. The first record seen is not read.
     */
    private fun rlcFollows(state: SdmState, madeAt: Long): Boolean = synchronized(state) {
        // The same record is read again in later rounds and for the other SIM: its age moves with the round.
        if (Math.abs(madeAt - state.rlcAt) > 50) {
            state.rlcAfter = madeAt - state.rlcAt
            state.rlcAt = madeAt
        }
        state.rlcAfter in 1..2_500
    }

    /**
     * "UL2 RLC Statistics" (0x3B, radio 0, requested from helper v51): u32 uplink and downlink periods (ms, 1000), the
     * uplink and downlink bearer counts, two bytes, then 16 bytes per bearer, uplink ones first: id, RLC mode (2
     * acknowledged, 3 a call's AMR bearers), two bytes, u32 bytes, u32 blocks, u32 blocks sent again, since the
     * modem's previous record. It comes about every second while a bearer carries data, once more with zeros, then
     * not until the next. Down and up rates of the acknowledged bearers, Mbit/s; null if the record lists none. Blocks
     * and those sent again add up to the PDUs 0x31 counts ([rlcAmChange]) over the same time.
     */
    internal fun umtsRlc(p: Bytes): Pair<Double, Double>? {
        val ups = p.u8(8)
        val downs = p.u8(9)
        val upMs = p.u32(0).takeIf { it in 100..10_000 } ?: return null
        val downMs = p.u32(4).takeIf { it in 100..10_000 } ?: return null
        if (ups + downs !in 1..32) return null
        var up = 0L
        var down = 0L
        var acknowledged = false
        for (k in 0 until ups + downs) {
            val at = 12 + 16 * k
            if (p.u8(at + 1) != 2) continue
            acknowledged = true
            val bytes = p.u32(at + 4).toLong() and 0xFFFFFFFFL
            if (k < ups) up += bytes else down += bytes
        }
        return if (acknowledged) down * 8.0 / downMs / 1000.0 to up * 8.0 / upMs / 1000.0 else null
    }

    /**
     * A SIM's acknowledged RLC PDUs since its last round ([SdmState.rlcAm]), from "UL2 RLC AM Channel Statics Info"
     * (0x31, per SIM, every 200 ms in a connection): the bearer count, then 65 bytes per bearer going up: id, u32
     * resets, a u32 (0 on data bearers), u32 and u32 data PDUs sent (those sent again included), u32 sent again, u32
     * NACKed, u32 status PDUs, u16 window, u32 buffer, six u32 by times sent, u16 VT(S), VT(A), HFN; then 33 bytes per
     * bearer coming down: id, u32 data PDUs, a u32, u32 erroneous, u32 data PDUs, u32 status PDUs, u32 NACKed, u16
     * VR(R), VR(H), VR(MR), HFN. The counters run from the bearer's setup and count PDUs, not bytes: the fields named
     * PDU bytes equal the PDU counts (Tensor G5). Data bearers only (id 5 and up); one set
     * up again starts from 0 and is skipped that round. Null without a data bearer or a round to compare with.
     */
    private fun rlcAmChange(state: SdmState, slot: Int, madeAt: Long, p: Bytes): RlcAmRound? {
        val bearers = p.u8(0)
        if (bearers !in 1..32) return null
        val now = HashMap<Int, IntArray>()
        for (k in 0 until bearers) {
            val up = 1 + k * 65
            val down = 1 + bearers * 65 + k * 33
            val id = p.u8(up)
            if (id < 5 || p.u8(down) != id) continue
            now[id] = intArrayOf(p.u32(up + 13), p.u32(up + 17), p.u32(down + 13), p.u32(down + 9))
        }
        return synchronized(state) {
            val last = state.rlcAm[slot]
            // The same record read again (a round without a new one): the same counts.
            if (last != null && Math.abs(madeAt - last.at) <= 50) return@synchronized last.round
            val round = last?.takeIf { now.isNotEmpty() && madeAt - it.at in 150..3_000 }?.let { before ->
                var sent = 0L
                var again = 0L
                var received = 0L
                var bad = 0L
                for ((id, counts) in now) {
                    val was = before.counts[id] ?: continue
                    val change = IntArray(4) { counts[it] - was[it] }
                    if (change.any { it < 0 }) continue
                    sent += change[0]; again += change[1]; received += change[2]; bad += change[3]
                }
                RlcAmRound(sent, again, received, bad)
            }
            state.rlcAm[slot] = SdmState.RlcAm(madeAt, now, round)
            round
        }
    }

    /**
     * "UUL DPCH Config Info" (0x29, per SIM, on a new dedicated channel): s8 max transmit power (dBm), s16 DPCCH power
     * offset (dB), u16 PCP length, then the power control algorithm and TPC step as RRC codes them (0: algorithm 1,
     * 1 dB; as in the SIM's own RRC messages on a Tensor G5), puncturing limit, DPCCH slot format, scrambling
     * code type, u32 code, minimum SF, s16 initial power. Algorithm (1 or 2) and step (dB, algorithm 1 only).
     */
    internal fun umtsDpch(p: Bytes): Pair<Int, Int?>? {
        val algorithm = p.u8(5).takeIf { it <= 1 }?.plus(1) ?: return null
        return algorithm to if (algorithm == 1) p.u8(6).takeIf { it <= 1 }?.plus(1) else null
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

    /**
     * "UL1 Interfreq Cell Reselection Info" (0x1D), idle: cell count (word), then 8 bytes each: UARFCN, PSC, RSCP,
     * Ec/No. With its UARFCN.
     */
    fun umtsInterFrequency(p: Bytes): List<Pair<UmtsCell, Int>> = (0 until minOf(p.u16(0), 32)).mapNotNull { k ->
        val at = 2 + k * 8
        p.u16(at).takeIf { it in 1..16383 }?.let { channel -> umtsCell(p, at + 2)?.let { it to channel } }
    }

    /**
     * "URRC Status Info" (0x20, per SIM, sent on change): RRC state (0 none, 1 CELL_DCH, 2 CELL_FACH, 3 CELL_PCH,
     * 4 URA_PCH), CN domain, release, HS-DSCH and E-DCH. While the basic info already calls the SIM [connected] and the
     * item still says none, the connection is being set up. DCH or FACH while the basic info says idle is a state
     * left from before (the item comes only on a change): not shown.
     */
    internal fun umtsRrcState(p: Bytes, connected: Boolean): String? = when (p.u8(0)) {
        0 -> if (connected) "CONNECTING" else "IDLE"
        1 -> "CELL_DCH".takeIf { connected }
        2 -> "CELL_FACH".takeIf { connected }
        3 -> "CELL_PCH"
        4 -> "URA_PCH"
        else -> null
    }

    private const val HSDPA_TTI_MS = 2
    private const val HSDPA_CARRIER = 236
    private val HSDPA_MODS = listOf("QPSK", "16QAM", "64QAM")

    /**
     * "UL1 HSDPA Statistics" (0x15, every 200 ms on HS-DSCH; see [UmtsHspa]): u32 bytes received correctly, the
     * carrier count, three bytes, then each carrier: blocks by QPSK, 16QAM, 64QAM, HS-SCCH decode attempts (one per
     * TTI), HS-SCCH decoded, a word; for CQI 0–30 the TTIs answered ACK, NACK and DTX (three words each); TTIs by codes allocated
     * 0–15 (words); MIMO CQI reports; primary and secondary block counts; then those blocks' sizes (bits, a word each).
     * The modem counts received bytes for all carriers together: a carrier's share follows its block sizes. On a Tensor
     * G5 CQI and codes counts add up to the attempts, ACK + NACK to the decoded HS-SCCH and to the blocks, the sizes
     * end the record, and the bytes are the sizes of the blocks ACKed.
     */
    internal fun umtsHsdpa(p: Bytes): com.efira.app.modem.qc.WcdmaHsdpa? {
        val count = p.u8(4)
        if (count !in 1..2) return null
        class Carrier(val mods: List<Long>, val ttis: Int, val ack: Int, val nack: Int, val cqi: Double?, val codes: Double?, val bits: Long)
        val carriers = ArrayList<Carrier>()
        var at = 8
        repeat(count) {
            var ack = 0; var nack = 0; var reports = 0; var cqiSum = 0L
            for (cqi in 0..30) {
                val e = at + 12 + 6 * cqi
                val n = p.u16(e) + p.u16(e + 2) + p.u16(e + 4)
                ack += p.u16(e); nack += p.u16(e + 2); reports += n; cqiSum += cqi.toLong() * n
            }
            var coded = 0; var codeSum = 0L
            for (codes in 1..15) { val n = p.u16(at + 198 + 2 * codes); coded += n; codeSum += codes.toLong() * n }
            val blocks = p.u16(at + 232) + p.u16(at + 234)
            var bits = 0L
            for (k in 0 until blocks) bits += p.u16(at + HSDPA_CARRIER + 2 * k)
            carriers += Carrier(
                List(3) { p.u16(at + 2 * it).toLong() }, p.u16(at + 6), ack, nack,
                if (reports > 0) cqiSum.toDouble() / reports else null, if (coded > 0) codeSum.toDouble() / coded else null, bits,
            )
            at += HSDPA_CARRIER + 2 * blocks
        }
        val ms = (carriers.maxOf { it.ttis } * HSDPA_TTI_MS).takeIf { it > 0 } ?: return null
        val received = (p.u32(0).toLong() and 0xFFFFFFFFL) * 8
        val scheduled = carriers.sumOf { it.bits }
        fun mbps(bits: Double) = bits / ms / 1000.0
        fun bler(ack: Int, nack: Int) = if (ack + nack > 0) nack * 100.0 / (ack + nack) else null
        fun modulation(mods: List<Long>) = mods.indices.maxByOrNull { mods[it] }?.takeIf { mods[it] > 0 }?.let(HSDPA_MODS::get)
        val mods = List(3) { k -> carriers.sumOf { it.mods[k] } }
        val ack = carriers.sumOf { it.ack }
        val nack = carriers.sumOf { it.nack }
        val reported = carriers.filter { it.cqi != null }
        val coded = carriers.filter { it.codes != null }
        return com.efira.app.modem.qc.WcdmaHsdpa(
            mbps = mbps(received.toDouble()), mbpsScheduled = mbps(scheduled.toDouble()), bler = bler(ack, nack),
            cqi = reported.takeIf { it.isNotEmpty() }?.let { r -> r.sumOf { it.cqi!! } / r.size },
            codes = coded.takeIf { it.isNotEmpty() }?.let { c -> c.sumOf { it.codes!! } / c.size },
            modulation = modulation(mods), mods = mods, dualCarrier = count == 2,
            ack = if (ack + nack > 0) ack * 100.0 / (ack + nack) else null, nack = bler(ack, nack),
            carriers = if (count < 2) emptyList() else carriers.mapIndexed { index, c ->
                com.efira.app.modem.qc.WcdmaHsdpaCarrier(
                    index = index, transportBlocks = c.mods.sum().toInt(),
                    mbps = mbps(if (scheduled > 0) received.toDouble() * c.bits / scheduled else 0.0), mbpsScheduled = mbps(c.bits.toDouble()),
                    bler = bler(c.ack, c.nack), cqi = c.cqi, codes = c.codes, modulation = modulation(c.mods), mods = c.mods,
                )
            },
        )
    }

    /**
     * "UL2 HSUPA Statistics" (0x35, receiver-wide, once a second): u32 the period (ms), u32 bytes sent, ACK and NACK
     * blocks, 32 bytes, serving cell's PSC, TTIs with the happy bit set and not set, E-TFCI samples, QPSK and 16QAM
     * blocks (words), then one E-TFCI a block (a byte each). The TTI is the period over all TTIs (2 or 10 ms). On a
     * Tensor G5 the samples are the ACKed and NACKed blocks and end the record.
     */
    internal fun umtsHsupa(p: Bytes): com.efira.app.modem.qc.WcdmaHsupa? {
        val ms = p.u32(0).takeIf { it in 100..10_000 } ?: return null
        val ack = p.u16(8)
        val nack = p.u16(10)
        val ttis = p.u16(46) + p.u16(48)
        val samples = p.u16(50)
        val qpsk = p.u16(52)
        val qam16 = p.u16(54)
        val etfci = if (samples > 0) (0 until samples).sumOf { p.u8(56 + it) }.toDouble() / samples else null
        return com.efira.app.modem.qc.WcdmaHsupa(
            mbps = (p.u32(4).toLong() and 0xFFFFFFFFL) * 8.0 / ms / 1000.0,
            ttiMs = (ms / ttis).takeIf { ttis > 0 && it in listOf(2, 10) },
            retx = if (ack + nack > 0) nack * 100.0 / (ack + nack) else null,
            etfci = etfci, happy = if (ttis > 0) p.u16(46) * 100.0 / ttis else null,
            ack = if (ack + nack > 0) ack * 100.0 / (ack + nack) else null, nack = if (ack + nack > 0) nack * 100.0 / (ack + nack) else null,
            modulation = when { qam16 > 0 -> "16QAM"; qpsk > 0 -> "QPSK"; else -> null },
        )
    }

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
     * LTE RRC Status Variable (0x02:0x51): 1-byte layout (0 Idle, 1 Connecting, 2 Connected) on older interfaces and
     * 2-byte layout (byte 1: 1 Idle Not Camped, 2 Idle Camped, 3 Connecting, 4 Connected, 5 Suspended) on newer ones.
     */
    internal fun lteRrcState(p: Bytes): String? {
        if (p.size == 0) return null
        if (p.size >= 2) {
            when (p.u8(1)) {
                1 -> return "Idle Not Camped"
                2 -> return "Idle Camped"
                3 -> return "Connecting"
                4 -> return "Connected"
                5 -> return "Suspended"
            }
            if (p.u8(1) != 0) return null
        }
        return when (p.u8(0)) {
            0 -> "Idle"
            1 -> "Connecting"
            2 -> "Connected"
            else -> null
        }
    }

    /**
     * The modem's 3G measurements:
     * - SIR: "UL1 OLPC Info" (0x14), measured SIR in 0.1 dB, then the target and a BLER figure; fallback "Power Control
     *   Info" (0x00), non-zero s16 at 8 in 0.1 dB (0 is the modem's unmeasured placeholder).
     * - TrCH BLER: "UL1 Transport Channel" (0x0E, receiver-wide, so only when [shared], i.e. for the SIM with the
     *   receiver's connection): channel count, a byte, then 6 bytes each: id, type, blocks and erroneous blocks in the last
     *   second; total errors over total blocks.
     * - TPC: per-second helper sum 0x83 15 of all "UL1 Power Control Info" (0x13) records (span, records, UL set bits,
     *   DL non-zero 2-bit commands; divided by 16 * records). Falls back to the single 0x13 item only on older
     *   recordings without 0x83 15 (missing trailing DL bytes count as 0 commands).
     * - Last random access (0x28, kept): PRACH max power, signature and subchannel masks, SF, scrambling code,
     *   puncturing, transport channel, power offset (dB), max preambles; then message length, a preamble number,
     *   AICH, signature, access slot, SFN, AICH timing and transmit power (0.1 dBm).
     * - RRC state ([umtsRrcState], kept); HSDPA ([umtsHsdpa]), HSUPA ([umtsHsupa]) and RLC rates ([umtsRlc]) while
     *   connected and the receiver serves this SIM ([shared]); HSUPA also only for the serving cell it names
     *   ([psc]). RLC retransmission and error shares: of the SIM's own PDUs ([RlcAmRound]), while connected. A round
     *   without them had no RLC traffic: rates 0 then, once the modem sends RLC statistics at all (it stops after a zero
     *   record).
     * - DPCCH power with HSUPA: "UUL Power Info" (0x2A, per SIM, every 200 ms on a dedicated channel): u32 βc, u32 βd,
     *   u8 βhs for ACK, NACK and CQI, u32 βec, four u32 βed, then six s32 in whole dBm: transmit power, DPCCH, DPDCH,
     *   HS-DPCCH, E-DPCCH and E-DPDCH. The transmit power is the RF item's within ±2 dB (Tensor G5);
     *   with E-DCH the DPCCH is 2–11 dB under it. Without E-DCH its fields keep their last values.
     * - Power control algorithm and TPC step on a dedicated channel ([umtsDpch], kept).
     */
    private fun umtsStats(
        txPower: Double?, connected: Boolean, item: (command: Int, fresh: Boolean) -> Bytes?, shared: Boolean,
        hspa: UmtsHspa = UmtsHspa(null, null), psc: Int? = null, speechDown: Int? = null, speechUp: Int? = null,
        tpcSum: Bytes? = null,
    ): com.efira.app.modem.qc.DiagWcdma? {
        val sir = (item(HSPA_OLPC, true)?.takeIf { connected }?.s16(0)?.takeIf { it in -100..300 }
            ?: item(HSPA_POWER, true)?.takeIf { connected && it.size > 0 }?.s16(8)?.takeIf { it != 0 && it in -100..300 })
            ?.let { it / 10.0 }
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
        val (tpcUp, tpcDown) = when {
            !connected -> null to null
            tpcSum != null && tpcSum.size > 0 -> {
                val records = tpcSum.u32(4)
                if (records > 0) {
                    (tpcSum.u32(8) * 100.0 / (records * 16.0)) to (tpcSum.u32(12) * 100.0 / (records * 16.0))
                } else {
                    null to null
                }
            }
            else -> {
                val pc = item(HSPA_POWER_CONTROL, true)?.takeIf { it.size > 0 }
                val up = pc?.let { Integer.bitCount(it.u16(0)) * 100.0 / 16 }
                val down = pc?.let { p ->
                    val commands = p.u16(8).toLong() or (p.u16(10).toLong() shl 16)
                    (0 until 16).count { (commands shr (2 * it)) and 3L != 0L } * 100.0 / 16
                }
                up to down
            }
        }
        val rach = item(HSPA_RACH, false)?.takeIf { it.u8(11) in 1..64 && it.u8(14) <= 3 }
        val rrcState = item(HSPA_RRC, false)?.let { umtsRrcState(it, connected) }
        val dpch = item(HSPA_DPCH, false)?.takeIf { rrcState == "CELL_DCH" }?.let(::umtsDpch)
        val am = hspa.rlcAm?.takeIf { connected }
        val rlc = hspa.rlc?.takeIf { connected && shared }?.let(::umtsRlc)
            ?: am?.takeIf { hspa.rlcSent && it.sent == 0L && it.received + it.bad == 0L }?.let { 0.0 to 0.0 }
        val dpcch = item(HSPA_UL_POWER, true)?.u32(35)?.takeIf { it in -60..40 }?.toDouble()
        val stats = com.efira.app.modem.qc.DiagWcdma(
            txPower = txPower, sir = sir, bler = bler, tpcUp = tpcUp, tpcDown = tpcDown,
            rachMaxPreambles = rach?.u8(11), rachPowerOffset = rach?.s8(10),
            rachTxPower = rach?.s16(26)?.takeIf { it in -500..330 }?.let { it / 10.0 },
            rachMaxTxPower = rach?.s16(0)?.takeIf { it in -50..33 },
            rrcState = rrcState, powerControlAlgorithm = dpch?.first, tpcStepDb = dpch?.second,
            hsdpa = hspa.hsdpa?.takeIf { connected && shared }?.let(::umtsHsdpa),
            hsupa = hspa.hsupa?.takeIf { connected && shared && (psc == null || it.u16(44) == psc) }?.let(::umtsHsupa)
                ?.let { up -> if (dpcch != null) up.copy(dpcchPower = dpcch) else up },
            rlcDownMbps = rlc?.first, rlcUpMbps = rlc?.second,
            rlcDownError = am?.let { if (it.received + it.bad > 0) it.bad * 100.0 / (it.received + it.bad) else 0.0 },
            rlcUpRetx = am?.let { if (it.sent > 0) it.again * 100.0 / it.sent else 0.0 },
            speechFrameDown = speechDown, speechFrameUp = speechUp,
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
     * bytes big-endian. Records past the count are stale and not read. Big-endian on interfaces 7.02, 7.03 and 9.00;
     * the
     * bytes match the cell's over-the-air SIB1, while some launch firmware's Android RIL byte-swaps
     * CellIdentityNr.getTac().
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
    private val NR_SCS = setOf(15, 30, 60, 120, 240, 480)

    /** NR subcarrier spacing enum in metrics 31 and 35 (0=15, 1=30, 2=60, 4=120, 5=240, 6=480 kHz; 3=unknown). */
    private fun nrScsEnum(code: Int): Int? = when (code) {
        0 -> 15
        1 -> 30
        2 -> 60
        4 -> 120
        5 -> 240
        6 -> 480
        else -> null
    }

    /** Metric 44, the NR primary cell configuration: DL and UL bandwidth (MHz), SCS (kHz), UL and DL channels, active BWP. */
    class NrConfig(val downMhz: Int?, val upMhz: Int?, val scsKhz: Int?, val upArfcn: Int?, val downArfcn: Int?, val bwp: Int? = null)

    /** Metric number, DL and UL bandwidth, active BWP, SCS, RX mode, UL and DL NR-ARFCN (not the SSB's). */
    fun nrConfig(p: Bytes): NrConfig = NrConfig(
        downMhz = p.u32(4).takeIf { it in 1..400 }, upMhz = p.u32(8).takeIf { it in 1..400 },
        scsKhz = p.u32(16).takeIf { it in NR_SCS },
        upArfcn = p.u32(24).takeIf { it in 1..3_279_165 }, downArfcn = p.u32(28).takeIf { it in 1..3_279_165 },
        bwp = p.u32(12).takeIf { it in 0..4 },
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
     * Metric 31 in SA, the measured serving cell: band, SSB ARFCN, SCS enum, PCI, RSRP, RSRQ, SINR, RSSI, beam (from
     * interface 6.06), then (after a word) RSRP, RSRQ, SINR per receive antenna, four each (before 6.06: only per-RX
     * RSRP immediately at offset 36). Null without a level, or with [unheard] only without a cell.
     */
    private fun nrServingMeasured(p: Bytes, unheard: Boolean = false, icd: Int = 0): NrCarrier? {
        val arfcn = p.u32(8)
        val rsrp = hundredths(p, 20)?.takeIf { it > -200 }
        if (arfcn <= 0 || (rsrp == null && !unheard)) return null
        fun rx(from: Int) = (0 until 4).map { signedHundredths(p, from + it * 4)?.takeIf { v -> v > -200 } }.dropLastWhile { it == null }
        val pre606 = icd in 1..605
        return NrCarrier(
            arfcn = arfcn, pci = p.u32(16), band = p.u32(4).takeIf { it in 1..512 },
            beam = if (pre606) null else p.u8(36).takeIf { rsrp != null && it < 64 },
            rsrp = rsrp, rsrq = hundredths(p, 24)?.takeIf { it > -200 }, sinr = signedHundredths(p, 28)?.takeIf { it > -200 },
            rssi = hundredths(p, 32)?.takeIf { it > -200 },
            rsrpRx = rx(if (pre606) 36 else 41), sinrRx = if (pre606) emptyList() else rx(73),
            scsKhz = nrScsEnum(p.u32(12)),
        )
    }

    /**
     * The phone's cells in SA: serving ones first (primary, its SCells, then NR-DC's secondary [group]), then the
     * neighbours. [carriers]: the master group's.
     */
    class Standalone(val cells: List<RadioCell>, val carriers: List<NrCarrier>, val group: Scg? = null)

    /**
     * NR-DC's secondary group on SA ([NRDC_PSCELL], [NRDC_SCELLS]), or null without one. Both come ten times a second
     * while the group is up, like the primary cell's 31 ([best]); on its release [NRDC_SCELLS] may come once more with no
     * cells, and both stop. So the group is gone once its PSCell falls [GROUP_GONE_MS] behind 31, with no SCells already at
     * [PSCELL_GONE_MS]; while the modem pauses them all it stays.
     */
    internal fun secondaryGroup(pscell: SdmItem?, scells: SdmItem?, best: SdmItem?, icd: Int = 0): Scg? {
        val primary = pscell?.let { nrServingMeasured(Bytes(it.bytes), unheard = true, icd = icd) } ?: return null
        val others = scells?.let { nrCarriers(Bytes(it.bytes), icd) }.orEmpty()
        if (pscell.ageMs - (best?.ageMs ?: 0) > (if (others.isEmpty()) PSCELL_GONE_MS else GROUP_GONE_MS)) return null
        return Scg(primary, others.filterNot { it.arfcn == primary.arfcn && it.pci == primary.pci })
    }

    private const val GROUP_GONE_MS = 1_000
    private const val PSCELL_GONE_MS = 300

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
        /** NR-DC's secondary group ([secondaryGroup]). */
        group: Scg? = null,
        icd: Int = 0,
    ): Standalone? {
        val measured = best?.let { nrServingMeasured(it, icd = icd) } ?: return null
        val serving = rrc?.let(::nrServing).orEmpty()
        val named = serving.firstOrNull()?.takeIf { it.arfcn == measured.arfcn && it.pci == measured.pci }
            ?.takeIf { !lenient || it.band == null || measured.band == null || it.band == measured.band }
        val conf = config?.let(::nrConfig)?.takeIf { it.holds(measured.arfcn) }
        val primary = NrCarrier(
            measured.arfcn, measured.pci, named?.band ?: measured.band, measured.beam, measured.rsrp, measured.rsrq, measured.sinr,
            measured.rssi, measured.rsrpRx, measured.sinrRx, config = conf, scsKhz = measured.scsKhz,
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
        val heard = scells?.let { nrCarriers(it, icd) }.orEmpty()
        val secondary = when {
            named != null -> serving.drop(1).map { scell ->
                val m = heard.firstOrNull { it.arfcn == scell.arfcn && it.pci == scell.pci }
                NrCarrier(
                    scell.arfcn, scell.pci, scell.band ?: m?.band, m?.beam, m?.rsrp, m?.rsrq, m?.sinr, m?.rssi, m?.rsrpRx.orEmpty(), m?.sinrRx.orEmpty(), m?.index,
                    scsKhz = m?.scsKhz,
                )
            }
            rrc == null || lenient -> heard.filterNot { it.arfcn == primary.arfcn && it.pci == primary.pci }
            else -> emptyList()
        }
        secondary.mapTo(carriers) { it.asScell(scellConfigs) }
        (carriers.drop(1) + group?.carriers.orEmpty()).mapTo(cells) { carrier ->
            RadioCell(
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
        return Standalone(cells, carriers, group)
    }

    /**
     * SA carriers: the primary cell and its SCells, then NR-DC's secondary group, each with what the modem counts for it.
     * Helpers before v47 gave no [Standalone.group] ([Scheduled.halved]): the rates of its cells go out by serving-cell
     * index for [com.efira.app.modem.withPscell], and the slot records, which they counted by half the PHY number (its
     * PSCell's 3 as an SCell's 2), are left out but for the primary cell's. The group shows by 13 counting one of its
     * SCells ([scgScells], the indices 0xF2 42 named last): any other index may be a released SCell's of the master group.
     */
    private fun standaloneDiag(sa: Standalone, counts: CellCounts, scheduled: Scheduled, scgScells: List<Int>, state: SdmState): DiagStats {
        val legs = counts.legs(sa.carriers.first(), sa.carriers.drop(1), nsa = false, sa.group)
        val unnamed = if (scheduled.halved) counts.unnamed(legs) else emptyList()
        val apart = if (unnamed.any { it.index in scgScells }) scheduled.primaryOnly() else scheduled
        return DiagStats(
            windowMs = 1_000,
            carriers = emptyList(),
            nrLayers = counts.layers?.copy(phyDown = scheduled.nrDown?.mbps),
            nr = nrDiag(legs, apart, state, counts.layers.takeIf { sa.group != null }),
            nrDownByCarrier = scheduled.nrCarriers.isNotEmpty(),
            nrUpByCarrier = scheduled.nrUpCarriers.isNotEmpty(),
            nrUnnamed = unnamed.map { com.efira.app.modem.qc.NrCellRate(it.index, it.downMbps, it.upMbps) },
        )
    }

    // ── Per NR serving cell ─────────────────────────────────────────────────────────────────────────

    /**
     * An NR serving carrier with the modem's per-carrier counts: MAC rate (Mbit/s) and downlink statistics.
     * [primary]: the cell group's primary cell (the PCell in SA, the PSCell in NSA). [scg]: of NR-DC's secondary group,
     * [pscell] its primary cell (then not [primary]). [index]: the serving-cell index 13 counted it under.
     */
    class NrLeg(
        val carrier: NrCarrier, val primary: Boolean, val upMbps: Double?, val downMbps: Double?, val downlink: NrDownlink?,
        val scg: Boolean = false, val pscell: Boolean = false, val index: Int? = null,
    )

    /** An SCell's MAC throughput from metric 13, by the modem's serving-cell index. */
    class CellRate(val index: Int, val upMbps: Double, val downMbps: Double)

    private fun kbps(p: Bytes, at: Int): Double = (p.u32(at).toLong() and 0xFFFFFFFFL).toDouble()

    /**
     * Metric 13 per cell: after the group totals (up at 4, down at 8), the primary cell's kbps up and down (12, 16),
     * then serving cells by index i from 20 + 9i: a byte (1 once the cell was set up; it stays after release), kbps
     * up, kbps down. In NSA the network numbers the SCG's cells freely, PSCell first (set up, its rates at 12), SCells
     * after it (Vodafone.de from 16, O2.de from 8). In NR-DC the SCG's follow the MCG's SCells, the PSCell with rates of
     * its own (docomo: n79 SCell 1, n257 PSCell 8, its SCells 9…11).
     */
    fun macScells(p: Bytes, nsa: Boolean, primaryListed: Boolean = nsa): List<CellRate> {
        val set = (1..31).filter { index -> p.u8(20 + 9 * index) == 1 }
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
        /** Interface 6.22's 12-byte metric 13 carries only group totals (at 4 and 8), no per-cell breakdown. */
        private val totalsOnly: Boolean = false,
    ) {
        fun legs(primary: NrCarrier?, scells: List<NrCarrier>, nsa: Boolean, group: Scg? = null): List<NrLeg> {
            val rates = if (totalsOnly) emptyList() else mac?.let { macScells(it, nsa, nsa && primaryListed) }.orEmpty()
            val known = (scells + group?.scells.orEmpty()).mapNotNull { it.index }.toSet()
            val free = rates.map { it.index }.ifEmpty { scellDownlinks.keys.filter { it > 0 }.sorted() }.filter { it !in known }
            val pscell = group?.primary?.let { pscellIndex(free, group.scells.mapNotNull { it.index }) }
            val spare = free.filter { it != pscell }.iterator()
            fun leg(carrier: NrCarrier, scg: Boolean): NrLeg {
                val index = carrier.index ?: if (spare.hasNext()) spare.next() else null
                val rate = rates.firstOrNull { it.index == index }
                return NrLeg(carrier, primary = false, rate?.upMbps, rate?.downMbps, index?.let { scellDownlinks[it] }, scg, index = index)
            }
            val secondary = scells.map { leg(it, scg = false) } + listOfNotNull(
                group?.primary?.let { carrier ->
                    val rate = rates.firstOrNull { it.index == pscell }
                    NrLeg(carrier, primary = false, rate?.upMbps, rate?.downMbps, scellDownlinks[0], scg = true, pscell = true, index = pscell)
                },
            ) + group?.scells.orEmpty().map { leg(it, scg = true) }
            if (primary == null) return secondary
            // The primary cell's own rates (12, 16), not totals minus SCells: the second of 13 in which RRC releases
            // an SCell still counts it. A totals-only 13 (ICD 6.22) carries only group totals (4, 8), which belong to
            // the primary cell while it is the only NR carrier.
            val down = mac?.takeIf { !totalsOnly || secondary.isEmpty() }?.let { kbps(it, if (totalsOnly) 8 else 16) / 1000.0 }
            val up = mac?.takeIf { !totalsOnly || secondary.isEmpty() }?.let { kbps(it, if (totalsOnly) 4 else 12) / 1000.0 }
            return listOf(NrLeg(primary, primary = true, up, down, downlink)) + secondary
        }

        /** In SA, the cells 13 counts that none of [legs] is. */
        fun unnamed(legs: List<NrLeg>): List<CellRate> {
            val named = legs.mapNotNull { it.index }.toSet()
            return mac?.let { macScells(it, nsa = false) }.orEmpty().filter { it.index !in named }
        }

        /**
         * The PSCell's serving-cell index, which no record names: of the indices no SCell has ([free]), the last before its
         * group's SCells ([scells]), as 13 may still list an SCell of the master group released since; with none before
         * them, the last.
         */
        private fun pscellIndex(free: List<Int>, scells: List<Int>): Int? {
            val first = scells.minOrNull()
            return free.lastOrNull { first == null || it < first } ?: free.lastOrNull()
        }
    }

    /**
     * NR carriers for the diag view. Scheduled amounts (the slot records the helper sums) are per carrier from
     * helper v26 ([pairCarriers]); before that the whole group sat on the primary cell, with each cell's own RBs (28)
     * once there are SCells. Uplink likewise from helper v31 ([upCarriers]): with UL CA each carrier has its own
     * PUSCH, grants and power; before that the group's sat on the primary cell. Where 28 names a leg's PHY carrier, it
     * is that one; the rest is paired by RBs, memory and order.
     *
     * [split]: the MAC's totals, in NR-DC. There 13 gives cells each other's bytes: for seconds at a time the primary cell
     * gets the whole secondary group's (2.3 Gbit/s on a 100 MHz n78 whose blocks made 92 Mbit/s, with four n257 carriers
     * of 450 Mbit/s each counted as 0). The totals hold, so the cells share them by their own blocks' bits.
     */
    private fun nrDiag(legs: List<NrLeg>, scheduled: Scheduled, state: SdmState, split: NrLayerRates? = null): List<DiagNrCarrier> {
        val several = legs.size > 1
        val told = toldCarriers(legs, scheduled)
        val paired = pairCarriers(legs, scheduled.nrCarriers, lastCarriers(legs, state), told)
        val ranked = rankedCarriers(legs, paired, scheduled.nrRanks, state, told)
        val byCarrierUp = scheduled.nrUpCarriers.isNotEmpty()
        val upOf = if (byCarrierUp) upCarriers(legs, ranked, scheduled.nrUpCarriers, told.keys) else emptyMap()
        val downs = split?.let { total -> shares(total.macDown, legs.indices.map { i -> paired[i]?.let { scheduled.nrCarriers.getOrNull(it) }?.mbps }) }
        // Up, the MAC counts new data only.
        val ups = split?.let { total ->
            shares(total.macUp, legs.indices.map { i -> upOf[i]?.let { scheduled.nrUpCarriers.getOrNull(it) }?.up?.let { up -> up.mbps?.times(1 - (up.bler ?: 0.0) / 100) } })
        }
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
            // The CQI where 28 has none: the carrier's own (v46), or the primary cell's (interface 7.03, helper v43).
            val cqi = ranked[index]?.let { scheduled.nrCqis.getOrNull(it) } ?: scheduled.nrPower.takeIf { first }?.cqi
            val own = leg.downlink
            val config = c.config
            val downMbps = downs?.get(index) ?: leg.downMbps
            // An SCell that sent nothing may have no uplink at all.
            val upMbps = (ups?.get(index) ?: leg.upMbps)?.takeIf { first || leg.pscell || it > 0 }
            val phySinr = scheduled.nrPhySinr.takeIf { legs.size == 1 && index == 0 }
            DiagNrCarrier(
                cc = index, pcell = first, pci = c.pci, arfcn = c.arfcn.toLong(),
                dlArfcn = config?.downArfcn?.toLong(), band = c.band,
                bandwidthMhz = config?.downMhz, scsKhz = config?.scsKhz ?: c.scsKhz, maxLayers = null,
                rsrp = c.rsrp, rsrq = c.rsrq, sinr = c.sinr ?: phySinr?.ssb,
                cqi = own?.cqi ?: cqi, ri = ranked[index]?.let { scheduled.nrRanks.getOrNull(it) } ?: rank, transportBlocks = down?.blocks ?: 0,
                mbps = downMbps ?: 0.0, ulMbps = upMbps,
                bler = own?.bler ?: down?.bler, mcs = down?.mcs,
                rbs = mine?.rbs ?: if (several) own?.rbs ?: down?.rbs else down?.rbs ?: own?.rbs, layers = down?.layers,
                modulation = down?.modulation, rxAntennas = c.rsrpRx.count { it != null }.takeIf { it > 0 },
                bwp = (paired[index] ?: ranked[index])?.let { scheduled.nrBwps.getOrNull(it) } ?: config?.bwp,
                rsrpRx = c.rsrpRx.takeIf { it.isNotEmpty() }, sinrRx = c.sinrRx.takeIf { it.isNotEmpty() } ?: phySinr?.ssbRx,
                csiSinrRx = scheduled.nrCsiSinr?.let { csiSinrRx(legs, index, it) },
                ulRbs = up?.rbs, ulMcs = up?.mcs, ulModulation = up?.modulation, ulBler = up?.bler,
                // Uplink rank: the most layers a PUSCH used over the window (helper v28).
                ulLayers = up?.layers,
                // PUSCH by each transmission's own power (0xF1 11, 0.1 dB) where the scheduler's records came.
                ulPower = up?.power ?: power?.pusch, ulPucch = power?.pucch, ulSrs = power?.srs,
                mods = down?.mods, ulMods = up?.mods,
                ulArfcn = config?.upArfcn?.toLong(),
                dlGrants = down?.grants, ulGrants = up?.grants, ssb = c.beam,
                ulMacMbps = upMbps, ulPhyMbps = up?.mbps,
                dlPhyMbps = down?.mbps, dlMacMbps = downMbps,
                csiSinr = scheduled.nrCsiSinr?.let { csiSinr(legs, index, it) },
                csiRsrp = c.rsrpRx.filterNotNull().filter { it > NO_ANTENNA_DBM }.takeIf { it.isNotEmpty() }?.average(),
                scg = leg.scg, pscell = leg.pscell,
            )
        }
    }

    /** [total] shared in proportion to [parts]; null where they come to nothing. */
    private fun shares(total: Double, parts: List<Double?>): List<Double>? {
        val sum = parts.sumOf { it ?: 0.0 }
        return if (sum > 0) parts.map { total * (it ?: 0.0) / sum } else null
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
        // FR2 (TS 38.101-2 table 5.3.2-1).
        120 -> mapOf(50 to 32, 100 to 66, 200 to 132, 400 to 264)
        else -> emptyMap()
    }[mhz]

    /**
     * The PHY carrier of each SCell 28 named it for, by leg position: its place in [scheduled]'s lists. The primary cell
     * is always 0. Not for an SCell 35 gave no index, whose 28 is a guess ([CellCounts.legs]), and not for two in one
     * place (halved numbers).
     */
    private fun toldCarriers(legs: List<NrLeg>, scheduled: Scheduled): Map<Int, Int> {
        val told = legs.indices.filter { i -> legs[i].let { !it.primary && (it.pscell || it.carrier.index != null) } }.mapNotNull { i -> legs[i].downlink?.phy?.let { i to scheduled.placeOf(it) } }
        return told.filter { (_, place) -> place > 0 && told.count { it.second == place } == 1 }.toMap()
    }

    /**
     * Maps the PHY's carriers (helper v26: [carriers] by number, 0 = primary cell) to [legs], by leg position. The slot
     * records number SCells their own way, not by the RRC index that metric 13 and 0xF2 28 use; 28 gives both, where the
     * modem sends it ([told]: interface 9.00). Any other SCell gets the carrier whose mean RBs are closest to what 28 counted over
     * the same second, never one with more RBs than the SCell's bandwidth allows. An SCell without RBs from 28 keeps
     * the carrier it was last paired with ([last], by leg position) and avoids one remembered for another SCell; with
     * nothing remembered carriers go in order, after the SCells 28 counted. An SCell left without a carrier had
     * nothing scheduled. Order alone is not enough: it can put 67 uplink RBs on a 10 MHz n28 that has 52.
     */
    internal fun pairCarriers(
        legs: List<NrLeg>, carriers: List<Granted?>, last: Map<Int, Int> = emptyMap(), told: Map<Int, Int> = emptyMap(),
    ): Map<Int, Int> {
        val paired = HashMap(told.filterValues { carriers.getOrNull(it) != null })
        val primary = legs.indexOfFirst { it.primary }
        if (primary >= 0 && carriers.getOrNull(0) != null) paired[primary] = 0
        val scells = legs.indices.filter { !legs[it].primary && it !in told }
        val free = (1 until carriers.size).filter { carriers[it] != null && it !in told.values }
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
     * in the window (that may be an SCell's when the PCell sent nothing). Legs in [told] keep the carrier 28 named.
     */
    internal fun upCarriers(legs: List<NrLeg>, ranked: Map<Int, Int>, carriers: List<UpCarrier?>, told: Set<Int> = emptySet()): Map<Int, Int> {
        val of = HashMap<Int, Int>()
        legs.forEachIndexed { i, leg -> (if (leg.primary) 0 else ranked[i])?.let { of[i] = it } }
        fun sent(k: Int?) = k != null && carriers.getOrNull(k)?.up != null
        fun counted(i: Int) = !legs[i].primary && (legs[i].upMbps ?: 0.0) > 0
        for (i in legs.indices) {
            if (i in told || !counted(i) || sent(of[i])) continue
            val other = legs.indices.firstOrNull { j -> !legs[j].primary && j !in told && !counted(j) && sent(of[j]) } ?: continue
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
    internal fun rankedCarriers(
        legs: List<NrLeg>, paired: Map<Int, Int>, ranks: List<Int?>, state: SdmState, told: Map<Int, Int> = emptyMap(),
    ): Map<Int, Int> = synchronized(state) {
        val carrierOf = state.carrierOf
        val ranked = HashMap(paired + told)
        legs.forEachIndexed { i, leg -> (told[i] ?: paired[i]?.takeIf { leg.downlink?.rbs != null })?.let { if (!leg.primary) carrierOf[cellKey(leg)] = it } }
        val primary = legs.indexOfFirst { it.primary }
        if (primary >= 0 && primary !in ranked && ranks.getOrNull(0) != null) ranked[primary] = 0
        val left = (1 until ranks.size).filter { ranks[it] != null && it !in ranked.values }.toMutableList()
        for (i in legs.indices) {
            if (legs[i].primary || i in ranked) continue
            val k = carrierOf[cellKey(legs[i])]?.takeIf { it in left } ?: left.firstOrNull() ?: continue
            ranked[i] = k
            left.remove(k)
        }
        ranked
    }

    /** Helper item 9 (v27): CSI-RS SINR measurements by number of chains (1…4) and (v52) per antenna (RX 0…3). */
    class CsiSinrs(
        val counts: List<Int>, val sums: List<Int>,
        val rxCounts: List<Int> = emptyList(), val rxSums: List<Int> = emptyList(),
    ) {
        fun mean(chains: Int): Double? = counts.getOrNull(chains - 1)?.takeIf { it > 0 }?.let { sums[chains - 1].toDouble() / it }
        fun all(): Double? = counts.sum().takeIf { it > 0 }?.let { sums.sum().toDouble() / it }
        fun perRx(): List<Double?>? {
            if (rxCounts.size < 4 || rxSums.size < 4) return null
            val list = (0 until 4).map { i -> rxCounts[i].takeIf { it > 0 }?.let { rxSums[i].toDouble() / it } }.dropLastWhile { it == null }
            return list.takeIf { it.isNotEmpty() }
        }
    }

    fun nrCsiSinr(p: Bytes): CsiSinrs? {
        val rxCounts = if (p.size > 40) List(4) { p.u32(40 + 8 * it) } else emptyList()
        val rxSums = if (p.size > 40) List(4) { p.u32(44 + 8 * it) } else emptyList()
        return CsiSinrs(List(4) { p.u32(4 + 8 * it) }, List(4) { p.u32(8 + 8 * it) }, rxCounts, rxSums).takeIf { it.all() != null }
    }

    /**
     * A leg's CSI-SINR (0xF1 10, the best chain's). The records name no carrier, so only with a single carrier, which
     * owns them all; chain counts do not tell carriers apart either. With SCells: none.
     */
    internal fun csiSinr(legs: List<NrLeg>, index: Int, sums: CsiSinrs): Double? = if (legs.size == 1 && index == 0) sums.all() else null

    /** Helper item 14 (v55): NR PHY SSB SINR (0xF1 8), best and per-RX means (dB). */
    class NrPhySinrs(val ssb: Double?, val ssbRx: List<Double?>?)

    fun nrPhySinr(p: Bytes): NrPhySinrs? {
        fun mean(at: Int): Double? = p.u32(at).takeIf { it > 0 }?.let { p.u32(at + 4).toDouble() / it }
        fun perRx(at: Int): List<Double?>? =
            (0 until 4).map { i -> mean(at + 8 * i) }.dropLastWhile { it == null }.takeIf { it.isNotEmpty() }
        val ssb = mean(4)
        val ssbRx = perRx(12)
        return NrPhySinrs(ssb, ssbRx).takeIf { ssb != null || ssbRx != null }
    }

    /** Per-antenna CSI-RS SINR (helper v52); same single-carrier guard as [csiSinr]. */
    internal fun csiSinrRx(legs: List<NrLeg>, index: Int, sums: CsiSinrs): List<Double?>? = if (legs.size == 1 && index == 0) sums.perRx() else null

    /** The rank each PHY carrier last reported (item 8's thirteenth word), scheduled or not. */
    fun nrCarrierRanks(p: Bytes): List<Int?> = (0 until 4).map { k -> p.u32(4 + 52 * k + 48).takeIf { it in 1..8 } }

    /** The CQI each PHY carrier last reported (item 8's words after the carriers, helper v46). */
    fun nrCarrierCqis(p: Bytes): List<Int?> = (0 until 4).map { k -> p.u32(4 + 52 * 4 + 4 * k).takeIf { it in 1..15 } }

    /** The ranks and CQIs from item 12, by PHY number. */
    fun nrRanksByCarrier(p: Bytes): List<Int?> = byPhyNumber(p, 60) { at -> p.u32(at + 48).takeIf { it in 1..8 } }
    fun nrCqisByCarrier(p: Bytes): List<Int?> = byPhyNumber(p, 60) { at -> p.u32(at + 52).takeIf { it in 1..15 } }

    /** Active DL BWP from item 12's tail (helper v52: 0 unseen, 1…5 -> BWP 0…4), by PHY number. */
    fun nrBwpsByCarrier(p: Bytes): List<Int?> {
        val list = arrayOfNulls<Int>(PHY_CARRIERS)
        val listed = minOf(p.u32(4), PHY_CARRIERS)
        val tail = 8 + 60 * listed
        if (p.size <= tail) return list.asList()
        for (n in 0 until listed) {
            val phy = p.u32(8 + 60 * n)
            val v = p.u32(tail + 4 * n)
            if (phy in list.indices && v in 1..5) list[phy] = v - 1
        }
        return list.asList()
    }

    /**
     * Items 12 and 13 (helper v47): span in ms, how many carriers follow, then [size] bytes each, the PHY number first.
     * A list by that number; [read] takes a carrier's words from the one after it.
     */
    private fun <T : Any> byPhyNumber(p: Bytes, size: Int, read: (at: Int) -> T?): List<T?> {
        val list = arrayOfNulls<Any>(PHY_CARRIERS)
        for (n in 0 until minOf(p.u32(4), PHY_CARRIERS)) {
            val at = 8 + size * n
            val phy = p.u32(at)
            if (phy in list.indices) list[phy] = read(at + 4)
        }
        @Suppress("UNCHECKED_CAST")
        return list.asList() as List<T?>
    }

    // ── LTE PHY cell info (0x02): serving cell levels and measured neighbours ───────────────────────

    private class Neighbour(
        val rat: Rat, val arfcn: Int, val pci: Int, val rsrp: Double?, val rsrq: Double?, val rssi: Double?,
        val sinr: Double? = null, val band: Int? = null, val beam: Int? = null,
    )
    private class Serving(val plmn: Int?, val earfcn: Int, val pci: Int, val rsrp: Double?, val rsrq: Double?, val rssi: Double?, val neighbours: List<Neighbour>)

    /**
     * PLMN, a word, EARFCN (u16 up to ICD 6.06, u32 from 6.07), PCI, a half, RSSI, a half, RSRP, RSRQ, neighbour
     * count, then each neighbour (19 B with u16 EARFCN before 6.07, 21 B from 6.07).
     */
    private fun cellInfo(p: Bytes, icd: Int): Serving? {
        if (p.size < 18) return null
        val narrow = icd in 1..606
        val earfcn = if (narrow) p.u16(8) else p.u32(8)
        if (earfcn <= 0) return null
        val shift = if (narrow) -2 else 0
        val count = p.u8(28 + shift)
        val stride = if (narrow) 19 else 21
        val neighbours = ArrayList<Neighbour>()
        for (index in 0 until minOf(count, 32)) {
            val at = 29 + shift + index * stride
            if (at >= p.size) break
            val type = p.u8(at)
            // Neighbour type numbers by interface version, three generations. The oldest was also seen on an Exynos
            // 2200 (ICD 7.00), where type 0 rows were the LTE cells Android listed on the same channels.
            val rat = when {
                icd == 0 || icd >= 900 -> when (type) { 0 -> Rat.LTE; 6 -> Rat.NR; else -> null }
                icd >= 703 -> when (type) { 0 -> Rat.GSM; 1 -> Rat.WCDMA; 2 -> Rat.LTE; 6 -> Rat.NR; else -> null }
                // Type 2 is UTRA TDD before 6.22.
                else -> when (type) { 0 -> Rat.LTE; 2 -> Rat.LTE.takeIf { icd >= 622 }; 1 -> Rat.WCDMA; 3 -> Rat.GSM; 6 -> Rat.NR; else -> null }
            } ?: continue
            val nArfcn = if (narrow) p.u16(at + 1) else p.u32(at + 1)
            neighbours += Neighbour(
                rat, nArfcn, p.u16(at + 5 + shift),
                rsrp = level(p.u32(at + 11 + shift)), rsrq = level(p.u32(at + 15 + shift)), rssi = level(p.u16(at + 9 + shift)),
            )
        }
        // Not measured yet (a cell just taken, a lock): RSRP and RSSI both −141.00, RSRQ −20.00. RSRP −141 alone is a
        // real reading of a weak cell at the modem's floor.
        val measured = !(p.u32(20 + shift) == SERVING_NOT_MEASURED && p.s16(16 + shift) == -SERVING_NOT_MEASURED)
        return Serving(
            plmn = p.u32(0).takeIf { it in 1000..999999 }, earfcn = earfcn, pci = p.u16(12 + shift),
            rsrp = level(p.u32(20 + shift)).takeIf { measured }, rsrq = level(p.u32(24 + shift)).takeIf { measured },
            rssi = p.s16(16 + shift).takeIf { it < 0 && measured }?.let { it / 100.0 },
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
        /** Carrier configuration (bandwidth, channels): primary cell's from 44 / 55, an SCell's from 0xF2 40 / 42 / 56 / 173 / 176 / 183. */
        val config: NrConfig? = null,
        /** Subcarrier spacing reported directly in 31 / 35, used as a fallback when no carrier configuration is held. */
        val scsKhz: Int? = null,
    ) {
        fun with(config: NrConfig?) = NrCarrier(arfcn, pci, band, beam, rsrp, rsrq, sinr, rssi, rsrpRx, sinrRx, index, config, scsKhz)

        /** As the primary cell: the first configuration whose carrier holds its SSB. */
        fun asPrimary(options: List<NrConfig>): NrCarrier = with(options.firstOrNull { it.holds(arfcn) })

        /** As an SCell: its own record, by index when 35 gave one and by PCI, with the SSB inside the carrier. */
        fun asScell(scells: List<ScellConfig>): NrCarrier =
            with(scells.firstOrNull { it.fits(index, pci) && it.config.holds(arfcn) }?.config)
    }

    /**
     * An SCell's configuration from 0xF2 40 / 42, or from an older interface's record (173, 183), which has no index.
     * [lowPci]: [pci] is the PCI's low byte only (interface 7.00).
     */
    class ScellConfig(val index: Int?, val pci: Int, val config: NrConfig, private val lowPci: Boolean = false) {
        /** Whether it is SCell [cell]'s ([cellPci]), by the index where both have one and by the PCI. */
        fun fits(cell: Int?, cellPci: Int): Boolean =
            (index == null || cell == null || index == cell) && pci == (if (lowPci) cellPci and 0xFF else cellPci)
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
     * 0xF2 173 (ICD 7.00, Exynos 2200) and 183 (7.03, Exynos 5300), the SCells' configurations: metric number, count, a
     * word, then 36 bytes for each of up to 16: band, PCI, DL bandwidth (MHz), two words, SCS (kHz), two words, DL
     * NR-ARFCN (the carrier's centre). No serving-cell index, so matching goes by the PCI and the carrier holding the
     * SSB. 7.00 keeps only the PCI's low byte ([lowPci]: 146 for 914), 7.03 all of it. On 7.00 seen with one
     * SCell only.
     */
    internal fun olderScellConfigs(p: Bytes, lowPci: Boolean): List<ScellConfig> {
        val count = p.u32(4)
        if (count !in 1..16) return emptyList()
        return (0 until count).mapNotNull { k ->
            val at = 12 + k * 36
            val pci = p.u32(at + 4)
            if (p.u32(at) !in 1..512 || pci !in 0..(if (lowPci) 255 else 1007)) return@mapNotNull null
            val config = NrConfig(
                downMhz = p.u32(at + 8).takeIf { it in NR_WIDTHS },
                upMhz = p.u32(at + 12).takeIf { it in NR_WIDTHS },
                scsKhz = p.u32(at + 20).takeIf { it in NR_SCS },
                upArfcn = p.u32(at + 28).takeIf { it in 1..3_279_165 },
                downArfcn = p.u32(at + 32).takeIf { it in 1..3_279_165 },
                bwp = p.u32(at + 16).takeIf { it in 0..4 },
            )
            ScellConfig(index = null, pci, config, lowPci)
        }
    }

    /**
     * 0xF2 40 (the MCG's SCells, SA) and 42 (the SCG's, NSA and NR-DC): metric number, count and cell group (a byte
     * each), then 24 bytes each:
     * serving-cell index, band, PCI, DL bandwidth, UL bandwidth, active BWP, SCS (kHz), RX mode (halves), UL NR-ARFCN,
     * DL NR-ARFCN (words; not the SSB's). The bandwidth bounds an SCell's RBs in [pairCarriers].
     */
    fun scellConfigs(p: Bytes): List<ScellConfig> = (0 until minOf(p.u8(4), 16)).mapNotNull { k ->
        val at = 6 + k * 24
        val index = p.u16(at)
        val pci = p.u16(at + 4)
        if (index !in 1..31 || pci !in 0..1007) return@mapNotNull null
        ScellConfig(
            index, pci,
            NrConfig(
                downMhz = p.u16(at + 6).takeIf { it in 1..400 },
                upMhz = p.u16(at + 8).takeIf { it in 1..400 },
                scsKhz = p.u16(at + 12).takeIf { it in NR_SCS },
                upArfcn = p.u32(at + 16).takeIf { it in 1..3_279_165 },
                downArfcn = p.u32(at + 20).takeIf { it in 1..3_279_165 },
                bwp = p.u16(at + 10).takeIf { it in 0..4 },
            ),
        )
    }

    private fun hundredths(p: Bytes, at: Int): Double? = p.u32(at).takeIf { it > -20_000 && it < 10_000 && it != 0 }?.let { it / 100.0 }
    private fun signedHundredths(p: Bytes, at: Int): Double? = p.u32(at).takeIf { it > -20_000 && it < 10_000 }?.let { it / 100.0 }

    /**
     * Metric 35, the SCG's / SCells' measured carriers: metric number, count, then one record per cell:
     * - ICD 7.03 / 9.00: 180 bytes each (serving-cell index, SSB ARFCN, SCS enum, PCI, band, status, best beam, RSRP,
     *   RSRQ, SINR, RSSI, four CSI-RSRP words, then per-antenna RSRP/RSRQ/SINR/RSSI arrays).
     * - ICD 6.22–7.02: 52 bytes each (same through the four CSI-RSRP words, no per-antenna RX arrays).
     * - ICD < 6.22: 48 bytes each (same as 52-byte without the 4-byte band word).
     * An SCell the modem does not measure has every level at −204 dB and beam 0: then no beam either (0 is a valid beam).
     */
    fun nrCarriers(p: Bytes, icd: Int = 0): List<NrCarrier> {
        val count = p.u32(4)
        val pre622 = icd in 1..621
        val compact52 = !pre622 && (icd in 622..702 ||
            (icd == 0 && count > 1 && p.size <= 8 + count * 52 && p.u32(8 + 52 + 2) in 1..3_279_165 && p.u32(8 + 52 + 10) in 0..1007))
        val stride = when { pre622 -> 48; compact52 -> 52; else -> 180 }
        val shift = if (pre622) -4 else 0
        return (0 until minOf(count, 8)).mapNotNull { index ->
            val at = 8 + index * stride
            val arfcn = p.u32(at + 2)
            if (arfcn <= 0 || at >= p.size) return@mapNotNull null
            fun rx(from: Int) = (0 until 4).map { signedHundredths(p, at + from + it * 4)?.takeIf { v -> v > -200 } }.dropLastWhile { it == null }
            val rsrp = hundredths(p, at + 20 + shift)?.takeIf { it > -200 }
            NrCarrier(
                arfcn = arfcn, pci = p.u32(at + 10),
                band = if (pre622) null else p.u32(at + 14).takeIf { it in 1..512 },
                beam = p.u8(at + 19 + shift).takeIf { rsrp != null && it < 64 },
                rsrp = rsrp, rsrq = hundredths(p, at + 24 + shift)?.takeIf { it > -200 },
                sinr = signedHundredths(p, at + 28 + shift)?.takeIf { it > -200 },
                rssi = hundredths(p, at + 32 + shift)?.takeIf { it > -200 },
                rsrpRx = if (stride == 180) rx(52) else emptyList(),
                sinrRx = if (stride == 180) rx(84) else emptyList(),
                index = p.u16(at).takeIf { it in 1..31 },
                scsKhz = nrScsEnum(p.u32(at + 6)),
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
    fun nrCounted(mac: SdmItem, rlc: SdmItem?, pdcp: SdmItem?, lastMac: SdmItem?, lastRlc: SdmItem?, nsa: Boolean, primaryListed: Boolean = nsa, totalsOnly: Boolean = false): NrCounted {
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
        // 13's words: totals up and down, and (when present) the primary cell's and each set-up cell's (from 20 + 9 × index).
        val cellWords = if (totalsOnly) emptyList() else (1..31).filter { raw.u8(20 + 9 * it) == 1 }.flatMap { listOf(21 + 9 * it, 25 + 9 * it) }
        val m = perSecond(raw, (if (totalsOnly) listOf(4, 8) else listOf(4, 8, 12, 16)) + cellWords)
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
        if (!totalsOnly) {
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
     * bytes, then each bearer up, then down (20 bytes: id, three bytes, PDUs, bytes, two words). On ICD 7.03 (Exynos
     * 5300) bytes 4..7 are 0 and bytes 8..11 hold the downlink window (ms), without explicit bearer counts: the N UL
     * and N DL entries (same DRB IDs) follow directly from offset 12. In NSA a split bearer's PDCP is NR's, so LTE's
     * records count only LTE-only traffic (mostly nothing).
     */
    fun pdcpBytes(p: Bytes): PdcpBytes? {
        if (p.size < 10) return null
        fun bytes(at: Int, count: Int) = (0 until count).sumOf { p.u32(at + it * 20 + 8).toLong() and 0xFFFFFFFFL }
        fun window(at: Int) = p.u32(at).takeIf { it in 100..5_000 } ?: WINDOW_MS
        if (p.u8(8) <= 8 && p.u8(9) <= 8) {
            val up = p.u8(8)
            return PdcpBytes(LayerBytes(up = bytes(12, up), down = bytes(12 + 20 * up, p.u8(9))), window(0), window(4))
        }
        // ICD 7.03 layout: [u32 upMs][u32 0][u32 downMs] followed by N UL + N DL 20-byte DRB records (each starts with DRB ID 1..32).
        if (p.size >= 12 && p.u32(4) == 0 && p.u32(0) in 100..5_000 && p.u32(8) in 100..5_000) {
            var count = 0
            while (count < 16 && 12 + count * 20 < p.size && p.u8(12 + count * 20) in 1..32) count++
            if (count == 0) return PdcpBytes(LayerBytes(0L, 0L), p.u32(0), p.u32(8))
            if (count % 2 == 0) {
                val half = count / 2
                return PdcpBytes(LayerBytes(up = bytes(12, half), down = bytes(12 + 20 * half, half)), p.u32(0), p.u32(8))
            }
        }
        return null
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

    /** NR downlink of the last report: BLER (%), RBs per slot, wideband CQI, and the cell's PHY carrier number. */
    class NrDownlink(val bler: Double?, val rbs: Double?, val cqi: Int?, val phy: Int? = null)

    /** 28's PHY carrier number, as the slot records have it: 0 the primary cell. */
    private fun phyCarrier(p: Bytes): Int = p.u8(4)

    /**
     * Metric 28 of 0xF2, several times a second: metric number, PHY carrier number ([phyCarrier]), cell group (1 the SCG),
     * SIM slot ([NR_DOWNLINK_SIM]), serving cell index, a byte, BLER %, a word, RBs, three words, CQI. BLER is not given
     * without RBs, and FR2 cells give neither.
     */
    fun nrDownlink(p: Bytes): NrDownlink {
        val rbs = p.u32(17).takeIf { it in 1..275 }
        return NrDownlink(
            bler = p.u32(9).takeIf { rbs != null && it in 0..100 }?.toDouble(),
            rbs = rbs?.toDouble(),
            cqi = p.u16(33).takeIf { it in 1..15 },
            phy = phyCarrier(p).takeIf { it < PHY_CARRIERS },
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
    private const val DL_BLOCKS_PER_TTI = 2L
    private const val LTE_DOWN_TALLY = 4 + 4 * (8 * 18 + 8)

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
        /** NR downlink per PHY carrier (helper v26) by [placeOf] its number, 0 = primary cell; empty from older helpers. */
        val nrCarriers: List<Granted?> = emptyList(),
        /** The rank each of those carriers last reported, scheduled or not (v26). */
        val nrRanks: List<Int?> = emptyList(),
        /** The CQI each of those carriers last reported (v46). */
        val nrCqis: List<Int?> = emptyList(),
        /** CSI-RS SINR by chains (helper v27). */
        val nrCsiSinr: CsiSinrs? = null,
        /** SSB SINR (helper v55, 0xF1 8). */
        val nrPhySinr: NrPhySinrs? = null,
        /** NR uplink per PHY carrier (helper v31) likewise; empty from older helpers. */
        val nrUpCarriers: List<UpCarrier?> = emptyList(),
        /** The lists go by half the PHY number (helpers before v47), four carriers at most. */
        val halved: Boolean = false,
        /** Active DL BWP per PHY carrier from 0xF1 5 (helper v52). */
        val nrBwps: List<Int?> = emptyList(),
    ) {
        /** A PHY carrier's place in the lists. */
        fun placeOf(phy: Int): Int = if (halved) phy shr 1 else phy

        /** With the primary cell alone in the lists. */
        fun primaryOnly() = Scheduled(
            nrDown, nrUp, lteDown, lteUp, nrPower, lteUpScells, nrCarriers.take(1), nrRanks.take(1), nrCqis.take(1), nrCsiSinr, nrPhySinr, nrUpCarriers.take(1), halved, nrBwps.take(1),
        )
    }

    /** A carrier's uplink over about a second (helper v31): what it sent (null: nothing) and its channel power. */
    class UpCarrier(val up: Granted?, val power: NrPower?)

    /** NR uplink transmit power by channel over about a second, dBm (mean of the records); primary cell's last rank and CQI. */
    class NrPower(val pusch: Double?, val pucch: Double?, val srs: Double?, val rank: Int? = null, val cqi: Int? = null)

    /**
     * The helper's sum of 0xF1 1 ("NR PHY Debug Statistics") over about a second: span in ms, then for PUSCH, PUCCH
     * and SRS the number of records with that channel's power, their sum and the last value, whole dBm. The modem
     * writes 0 for a channel not sent; those are not counted. Then the primary cell's rank, the records' layout (0 for
     * interface 9.00's) and, from helper v43 on interface 7.03, its CQI. The rank only with [rankRead].
     */
    fun nrPower(p: Bytes, rankRead: Boolean = true): NrPower? {
        fun mean(channel: Int): Double? {
            val count = p.u32(4 + 12 * channel)
            return if (count > 0) p.u32(8 + 12 * channel).toDouble() / count else null
        }
        // The primary cell's rank (0xF1 1 byte 16, an enum: 0 = rank 1 … 7 = rank 8) from helper v25. The helper drops
        // trailing zeros (the modem's padding), so the word may be cut short; missing bytes read as 0.
        val rank = if (rankRead && p.size > 40) p.u32(40).takeIf { it in 1..8 } else null
        val cqi = p.u32(48).takeIf { it in 1..15 }
        return NrPower(mean(0), mean(1), mean(2), rank, cqi).takeIf { it.pusch != null || it.pucch != null || it.srs != null || it.rank != null || it.cqi != null }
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
     * last reported for it (0xF1 1's, 0: none). A carrier with nothing scheduled is null. Grants are the
     * carrier's own assignments per second.
     */
    fun nrScheduledCarriers(p: Bytes): List<Granted?> {
        val span = p.u32(0)
        return (0 until 4).map { k -> nrDownAt(p, 4 + 52 * k, span, rankAt = 4 + 52 * k + 48) }
    }

    /** The helper's item 12 (v47): the same words for each carrier that had any, under its PHY number. */
    fun nrScheduledByCarrier(p: Bytes): List<Granted?> = byPhyNumber(p, 60) { at -> nrDownAt(p, at, p.u32(0), rankAt = at + 48) }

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
            layers = if (blocks > 0) p.u32(at + 36).takeIf { it > 0 }?.let { it.toDouble() / blocks } else null,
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
    fun nrScheduledUpCarriers(p: Bytes, state: SdmState): List<UpCarrier?> =
        (0 until 4).map { k -> upCarrierAt(p, 4 + 144 * k, bytesAt = 4 + 144 * 4 + 8 * k, state) }

    /** The helper's item 13 (v47): the same words, its bytes right after them, for each carrier that had any. */
    fun nrScheduledUpByCarrier(p: Bytes, state: SdmState): List<UpCarrier?> = byPhyNumber(p, 156) { at -> upCarrierAt(p, at, bytesAt = at + 144, state) }

    /** A carrier's 36 uplink words at [at], its exact bytes at [bytesAt]. */
    private fun upCarrierAt(p: Bytes, at: Int, bytesAt: Int, state: SdmState): UpCarrier? {
        val span = p.u32(0)
        val firstRepeat = if (synchronized(state) { state.uplinkTo256 } == true) 28 else 29
        val grants = p.u32(at)
        val sent = p.u32(at + 4)
        val fresh = (0 until firstRepeat).map { p.u16(at + 80 + it * 2).toLong() }
        val freshCount = fresh.sum()
        val mods = (0 until 5).map { p.u32(at + 36 + it * 4).toLong() }
        val powers = p.u32(at + 24)
        val bytes = p.u32(bytesAt).toLong() and 0xFFFFFFFFL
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
        return if (up == null && power == null) null else UpCarrier(up, power)
    }

    /**
     * LTE L1 downlink info (0x12): the PCell's block, SCell count, then each SCell's (43 bytes each; the n-th SCell
     * block is the n-th of the CA list). Block counts (u16 ACK and u16 NACK) cover the period since the previous
     * record even when the one-TTI snapshot (RBs, MCS, modulation orders) was unscheduled. The physical 2 blocks/ms
     * bound uses [gapMs] (1000 ms floor, 10000 ms cap); on the raw path [gapMs] is estimated between 1 s snapshots
     * because [SdmRaw] carries only the latest 0x12 per reading.
     */
    fun lteDownlink(p: Bytes, icd: Int = 0, gapMs: Long = 0L): List<Granted?> {
        val pcell = dlBlock(icd, primary = true)
        val scell = dlBlock(icd, primary = false)
        val scells = if (p.size >= pcell.size + 4) p.u32(pcell.size).coerceIn(0, 7) else 0
        val ms = if (gapMs in (RECORD_MS_MAX + 1L)..10_000L) gapMs else RECORD_MS_MAX.toLong()
        return (0 until 8).map { index ->
            if (index > scells) return@map null
            val block = if (index == 0) pcell else scell
            val at = if (index == 0) 0 else pcell.size + 4 + (index - 1) * scell.size
            val need = if (block.acks >= 0) block.acks + 4 else if (block.order >= 0) block.order + 2 else block.rbs + 1
            if (at + need > p.size) return@map null
            val rbs = p.u8(at + block.rbs)
            val scheduled = rbs in 1..110
            val counted = if (block.acks < 0) null else p.u16(at + block.acks) to p.u16(at + block.acks + 2)
            if (counted != null) {
                val sum = counted.first + counted.second
                if (sum <= 0 || counted.first == 0xFFFF) return@map null
                if (sum > DL_BLOCKS_PER_TTI * ms) return@map null
            } else if (!scheduled) {
                return@map null
            }
            // A codeword is present when it has a modulation order (only one at rank 1); MCS 29…31 mean retransmission.
            // Up to 5.12 there is no MCS index (−1), and up to 5.02 no order either.
            val words = if (!scheduled || block.order < 0) emptyList() else (0..1).mapNotNull { word ->
                p.u8(at + block.order + word).takeIf { it in ORDERS }?.let { Codeword(word, if (block.mcs < 0) -1 else p.u8(at + block.mcs + word), it) }
            }
            Granted(
                rbs = if (scheduled) rbs.toDouble() else null,
                mcs = words.map { it.mcs }.filter { it in 0..28 }.takeIf { it.isNotEmpty() }?.average(),
                modulation = words.map { ORDERS.getValue(it.order) }.distinct().joinToString(" / ").ifEmpty { null },
                bler = counted?.let { (taken, failed) -> failed * 100.0 / (taken + failed) } ?: p.u32(at).takeIf { it in 0..10_000 }?.div(100.0),
                blocks = counted?.let { it.first + it.second } ?: 0,
                codewords = words,
                records = if (scheduled) 1 else 0,
                window = RECORD_MS_MAX,
            )
        }
    }

    /**
     * Where a carrier's fields sit in 0x12, by interface version: RBs, MCS index of codeword 0 (1 after it), modulation
     * order likewise, ACK count (u16, NACK after it; −1 where absent) and the block's size. 5.14's SCell blocks keep
     * 5.13's layout, its PCell's has a 32-bit RB counter. Up to 5.02 bytes 5 and 6 hold an "MCS level" of unknown
     * meaning: not read.
     */
    private class DlBlock(val rbs: Int, val mcs: Int, val order: Int, val acks: Int, val size: Int)

    private fun dlBlock(icd: Int, primary: Boolean): DlBlock = when {
        icd == 0 || icd >= 533 -> DlBlock(rbs = 8, mcs = 9, order = 11, acks = 15, size = 43)
        icd >= 515 -> DlBlock(rbs = 8, mcs = 9, order = 11, acks = 15, size = 41)
        icd == 514 && primary -> DlBlock(rbs = 8, mcs = 9, order = 11, acks = -1, size = 37)
        icd >= 513 -> DlBlock(rbs = 6, mcs = 7, order = 9, acks = -1, size = 35)
        icd >= 503 -> DlBlock(rbs = 4, mcs = -1, order = 5, acks = -1, size = 31)
        else -> DlBlock(rbs = 4, mcs = -1, order = -1, acks = -1, size = 31)
    }

    /**
     * Each LTE carrier's downlink: over the helper's last second when 0x83 7 is present (never falling back to a stale
     * raw 0x12), preserving 0x12's window BLER on ICD < 5.15 where 0x83 7 carries no block counts; otherwise falls back
     * to raw 0x12 for helpers without 0x83 7.
     */
    private fun lteDown(second: Bytes?, record: Bytes?, icd: Int = 0, gapMs: Long = 0L): List<Granted?> {
        val last = record?.let { lteDownlink(it, icd, gapMs) }.orEmpty()
        if (second == null) return last
        val summed = lteDownSecond(second)
        return List(summed.size) { i ->
            val s = summed[i] ?: return@List null
            val l = last.getOrNull(i)
            if (s.bler == null && l?.bler != null) Granted(
                rbs = s.rbs, mcs = s.mcs, modulation = s.modulation, bler = l.bler, blocks = s.blocks,
                layers = s.layers, mods = s.mods, power = s.power, mbps = s.mbps, codewords = s.codewords,
                records = s.records, window = s.window, grants = s.grants, rank = s.rank,
            ) else s
        }
    }

    /**
     * True when at least one 0x12 record arrived in the reading's window. Uses the tally word at offset 612 when bit 0
     * is set; for older sums without a tally word, a non-empty sum counts directly and an empty sum checks whether raw
     * 0x12 is recent enough for the sum's span.
     */
    internal fun lteDownCame(sum: SdmItem?, record: SdmItem?): Boolean {
        if (sum != null) {
            val b = Bytes(sum.bytes)
            val tally = b.u32(LTE_DOWN_TALLY).toLong() and 0xFFFFFFFFL
            if ((tally and 1L) != 0L) return (tally ushr 1) > 0L
            if (sum.bytes.size > 4) return true
            val span = (b.u32(0).toLong() and 0xFFFFFFFFL).coerceAtLeast(1_000L)
            return record != null && record.ageMs.toLong() <= sum.ageMs.toLong() + span
        }
        return record != null && record.ageMs <= FRESH_MS
    }

    /**
     * The helper's 0x12 records summed over a second (0x83 7, layout as in efira-sdmd.c): after the span, 18 words
     * for each of 8 carriers in CA list order: scheduled records, RBs, blocks received and failed, each codeword's MCS
     * sum and count, then each codeword's scheduled records by QPSK … 1024QAM. After the 8 carriers, a word per carrier
     * gives the ms its counts cover, followed at offset 612 by the record tally word.
     */
    fun lteDownSecond(p: Bytes): List<Granted?> = (0 until 8).map { index ->
        fun word(k: Int): Long = p.u32(4 + 4 * (index * 18 + k)).toLong() and 0xFFFFFFFFL
        val records = word(0)
        val blocks = word(2) + word(3)
        if (records <= 0L && blocks <= 0L) return@map null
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
            rbs = if (records > 0L) word(1).toDouble() / records else null,
            mcs = if (mcsCount > 0) (word(4) + word(6)).toDouble() / mcsCount else null,
            modulation = words.map { ORDERS.getValue(it.order) }.distinct().joinToString(" / ").ifEmpty { null },
            bler = if (blocks > 0) word(3) * 100.0 / blocks else null, blocks = blocks.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
            codewords = words, records = records.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
            window = (covered.takeIf { it > 0 } ?: recordsWindow(records.coerceAtLeast(1L), p.u32(0).toLong() and 0xFFFFFFFFL)).coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
        )
    }

    /**
     * LTE L1 uplink info (0x13), the PCell's: BLER (% × 100), a word that is 0 when nothing was sent (u16 on ICD 5.13),
     * RBs, MCS (29…31 mean retransmission), modulation order, PUSCH power (dBm × 100).
     */
    fun lteUplink(p: Bytes, icd: Int = 0): Granted? = lteUplinkCell(p, 0, icd)

    /**
     * SCell uplinks from the same item (UL CA): after the PCell's block ([ulBlock]), the SCell count (u32), then blocks
     * of the same size laid out like the PCell's, one per SCell with an uplink, in CA order. Seen on an Exynos 5400 with
     * a B3 uplink SCell.
     */
    fun lteUplinkScells(p: Bytes, icd: Int = 0): List<Granted?> {
        val block = ulBlock(icd).size
        return List(minOf(p.u32(block), UL_SCELLS)) { lteUplinkCell(p, block + 4 + it * block, icd) }
    }

    /**
     * Where a carrier's fields sit in 0x13, by interface version: the word that is 0 when nothing was sent (u16 on 5.13,
     * none before: then RBs tell), RBs, MCS index (none before 5.13), modulation order (none up to 5.02, where byte 5 is
     * an "MCS level" of unknown meaning), PUSCH and PUCCH power (dBm × 100), path loss (dB × 100), reference signal
     * power (dBm × 100), the block's size (57 B from 5.33, 53 on 5.14–5.32, 51 on 5.13, 48 before).
     */
    private class UlBlock(val sent: Int, val rbs: Int, val mcs: Int, val order: Int, val power: Int, val pucch: Int, val pathloss: Int, val rsPower: Int, val size: Int)

    private fun ulBlock(icd: Int): UlBlock = when {
        icd in 1..502 -> UlBlock(sent = -1, rbs = 4, mcs = -1, order = -1, power = 6, pucch = 8, pathloss = 14, rsPower = 16, size = 48)
        icd in 503..512 -> UlBlock(sent = -1, rbs = 4, mcs = -1, order = 5, power = 6, pucch = 8, pathloss = 14, rsPower = 16, size = 48)
        icd == 513 -> UlBlock(sent = 4, rbs = 6, mcs = 7, order = 8, power = 9, pucch = 11, pathloss = 17, rsPower = 19, size = 51)
        icd in 514..532 -> UlBlock(sent = 4, rbs = 8, mcs = 9, order = 10, power = 11, pucch = 13, pathloss = 19, rsPower = 21, size = 53)
        else -> UlBlock(sent = 4, rbs = 8, mcs = 9, order = 10, power = 11, pucch = 13, pathloss = 19, rsPower = 21, size = UL_PCELL_BLOCK)
    }

    private fun lteUplinkCell(p: Bytes, at: Int, icd: Int = 0): Granted? {
        val block = ulBlock(icd)
        val order = if (block.order < 0) null else ORDERS[p.u8(at + block.order)] ?: return null
        val rbs = p.u8(at + block.rbs)
        val sent = when {
            block.sent < 0 -> 1
            icd == 513 -> p.u16(at + block.sent)
            else -> p.u32(at + block.sent)
        }
        if (sent == 0 || rbs !in 1..110) return null
        return Granted(
            rbs = rbs.toDouble(), mcs = if (block.mcs < 0) null else p.u8(at + block.mcs).takeIf { it in 0..28 }?.toDouble(), modulation = order,
            bler = p.u32(at).takeIf { it in 0..10_000 }?.div(100.0), blocks = 0,
            power = p.s16(at + block.power).takeIf { it in -5_000..3_300 }?.div(100.0),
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
     * added), its PSCell is the cell 31 measures on the configured carrier, its SCells are 35's (seen on an Exynos
     * 2200).
     */
    fun scg(rrc: Bytes?, best: Bytes?, scells: Bytes?, older: NrConfig? = null, counting: Boolean = false, icd: Int = 0): Scg? {
        val measured = best?.let { nrServingMeasured(it, icd = icd) }
        val heard = scells?.let { nrCarriers(it, icd) }.orEmpty()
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
            scsKhz = m?.scsKhz,
        )
        val first = named.first()
        return Scg(
            primary = carrier(first, measured?.takeIf { it.isCell(first.arfcn, first.pci) }),
            scells = named.drop(1).map { cell -> carrier(cell, heard.firstOrNull { it.isCell(cell.arfcn, cell.pci) }) },
        )
    }

    /** Metric 31, strongest cell on the measured NR frequency: band, SSB ARFCN, SCS, PCI, RSRP, RSRQ, SINR, RSSI. */
    private fun nrBestCell(p: Bytes, icd: Int = 0): List<Neighbour> {
        val arfcn = p.u32(8)
        val rsrp = hundredths(p, 20)?.takeIf { it > -200 } ?: return emptyList()
        if (arfcn <= 0) return emptyList()
        val beam = if (icd in 1..605) null else p.u8(36).takeIf { it < 64 }
        return listOf(Neighbour(Rat.NR, arfcn, p.u32(16), rsrp, hundredths(p, 24), hundredths(p, 32), signedHundredths(p, 28), p.u32(4).takeIf { it in 1..512 }, beam))
    }

    /**
     * Metrics 32 and 33, measured NR cells: count, then a record each: a byte, SSB ARFCN, SCS, PCI, RSRP, RSRQ, SINR,
     * RSSI, beam, five words, and the band, which only interface 9.00 has (54 bytes; 50 without it on 7.00 and 7.03).
     * Told apart by length, as a round may come without the interface version: the last word before the band is a level,
     * never zero, so the helper's trimming of trailing zeros cuts into the band at most.
     */
    private fun nrNeighbours(p: Bytes): List<Neighbour> {
        val count = p.u32(4)
        val banded = p.size > 8 + count * 50
        val length = if (banded) 54 else 50
        return (0 until minOf(count, 16)).mapNotNull { index ->
            val at = 8 + index * length
            val arfcn = p.u32(at + 1)
            val pci = p.u32(at + 9)
            val rsrp = hundredths(p, at + 13)?.takeIf { it > -200 } ?: return@mapNotNull null
            if (arfcn <= 0 || pci !in 0..1007) return@mapNotNull null
            Neighbour(
                Rat.NR, arfcn, pci, rsrp, hundredths(p, at + 17), hundredths(p, at + 25), signedHundredths(p, at + 21),
                if (banded) p.u32(at + 50).takeIf { it in 1..512 } else null, p.u8(at + 29).takeIf { it < 64 },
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

    /** A SIM's [SERVING_CELL] record as the modem sent it, and how long before the round. [network]: MCC × 1000 + MNC. */
    internal class LteRecord(val eci: Long, val tac: Int, val network: Int, val band: Int?, val ageMs: Int)

    internal fun lteRecord(sim: SdmSimRaw): LteRecord? {
        val item = sim.items[SdmRaw.key(LTE, SERVING_CELL)] ?: return null
        val identity = servingCell(Bytes(item.bytes)) ?: return null
        return LteRecord(identity.eci, identity.tac, mccOf(identity.plmn).toInt() * 1000 + mncOf(identity.plmn).toInt(), identity.band, item.ageMs)
    }

    /** The modem looks for a network: [CELL_INFO] names none, and its PCI may be any cell's. */
    internal fun searching(sim: SdmSimRaw): Boolean = sim.items[SdmRaw.key(LTE, CELL_INFO)]?.let { Bytes(it.bytes).u32(0) == 0 } == true

    /** How long before the round the modem last reported the cell a SIM is on (LTE [CELL_INFO], NR [NR_BEST_CELL]). */
    internal fun cellAge(sim: SdmSimRaw, rat: Rat): Int? =
        sim.items[if (rat == Rat.LTE) SdmRaw.key(LTE, CELL_INFO) else SdmRaw.key(METRIC, NR_BEST_CELL)]?.ageMs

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
     * A byte, SCell count, total downlink and uplink kbps; the PCell (33 bytes); each SCell (36 B from ICD 5.16, 35 B
     * on 5.01–5.15: configuration, bit 0 down, bit 1 also up, i.e. RRC gave it ul-Configuration-r10, and whether it is
     * activated, then as the PCell). A carrier: PCI, DL EARFCN, DL bandwidth code, DL band, UL EARFCN, UL bandwidth,
     * UL band (the three zero on an SCell without uplink), transmission mode, RSRP, RSRQ, RSSI, SINR (whole dB), rank,
     * CQI, DL and UL kbps.
     */
    fun caInfo(p: Bytes, icd: Int = 0): List<Carrier>? {
        // Up to 4.99 no carrier has its uplink fields and the PCell's EARFCN is 16 bits; 5.00 is laid out ambiguously.
        if (icd == 500 || p.size < 12) return null
        val older = icd in 1..499
        val count = p.u8(1)
        val scellStride = when (icd) { in 1..499 -> 29; in 501..515 -> 35; else -> 36 }
        val list = ArrayList<Carrier>()
        list += carrier(p, 10, 0, activated = true, uplink = true, shortEarfcn = older, ulFields = !older) ?: return null
        for (index in 0 until minOf(count, 7)) {
            val at = (if (older) 35 else 43) + index * scellStride
            if (at >= p.size || p.u8(at) == 0) continue
            carrier(p, at + 2, index + 1, activated = p.u8(at + 1) != 0, uplink = (p.u8(at) and 2) != 0, ulFields = !older)?.let { list += it }
        }
        return list
    }

    /** One carrier of 0x19 at [at]: with a 16-bit EARFCN ([shortEarfcn]) and without the uplink's fields before 5.01. */
    private fun carrier(p: Bytes, at: Int, index: Int, activated: Boolean, uplink: Boolean, shortEarfcn: Boolean = false, ulFields: Boolean = true): Carrier? {
        val earfcn = if (shortEarfcn) p.u16(at + 2) else p.u32(at + 2)
        if (earfcn <= 0) return null
        val width = at + (if (shortEarfcn) 4 else 6)
        // The fields after the bands: read at the offsets they have from [at] when the uplink's are there.
        val rest = width + (if (ulFields) 8 else 2) - 14
        // Not measured yet: RSRP −141, RSRQ −20, RSSI −141 and SINR −30, or all four 0 (seen on DSDS peer-leaked
        // SCells). SINR −30 also comes alone next to real levels (nothing between −27 and −30): no SINR then. RSRP −141
        // alone is a weak cell at the modem's floor.
        val zeroed = p.s16(rest + 15) == 0 && p.s16(rest + 17) == 0 && p.s16(rest + 19) == 0 && p.s16(rest + 21) == 0
        val measured = !zeroed && !(p.s16(rest + 15) == -141 && p.s16(rest + 19) == -141)
        fun dB(offset: Int) = p.s16(rest + offset).takeIf { it != 0 && measured }
        // A configured SCell the network has not activated carries nothing, yet the modem keeps reporting its last
        // kbps (for minutes on an Exynos 5400). Its rates are 0. An SCell teardown / handover on an Exynos 5300 can
        // also emit a single-packet counter spike (e.g. 12.34 Gbps on a 15 MHz carrier with 0 TBs); anything above a
        // single 20 MHz LTE carrier's physical ceiling (TS 36.213: ~509 Mbps DL 4x4 1024QAM, ~196 Mbps UL 2x2 256QAM)
        // is discarded as 0.
        fun kbps(base: Int, offset: Int, max: Long) =
            if (activated) (p.u32(base + offset).toLong() and 0xFFFFFFFFL).takeIf { it <= max } ?: 0L else 0L
        return Carrier(
            index = index, activated = activated, uplink = uplink, pci = p.u16(at), earfcn = earfcn,
            bandwidthKhz = BANDWIDTHS_KHZ.getOrNull(p.u8(width)), band = p.u8(width + 1).takeIf { it > 0 },
            ulEarfcn = if (ulFields) p.u32(width + 2).takeIf { it > 0 && uplink } else null, transmissionMode = p.u8(rest + 14).takeIf { it > 0 },
            rsrp = dB(15), rsrq = dB(17), rssi = dB(19), sinr = p.s16(rest + 21).takeIf { it > -30 && measured },
            rank = p.u8(rest + 23).takeIf { it in 1..8 }, cqi = p.u8(rest + 24).takeIf { it in 1..15 },
            dlKbps = kbps(rest, 25, MAX_LTE_CARRIER_DL_KBPS), ulKbps = kbps(rest, 29, MAX_LTE_CARRIER_UL_KBPS),
        )
    }

    private const val MAX_LTE_CARRIER_DL_KBPS = 1_000_000L
    private const val MAX_LTE_CARRIER_UL_KBPS = 500_000L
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
     * The PCell's record (13 bytes from ICD 5.13 with 4 antennas; 9 bytes up to 5.12 with 2 antennas), SCell count,
     * then each SCell's in CA order: SINR per antenna (hundredths of a dB, though the modem labels it whole dB;
     * −30 dB: no such antenna), CQI of codewords 0 and 1, rank, precoding matrix (0…3 at rank 1, 0…1 at rank 2 with
     * two ports, per TS 36.213's codebook; inferred from the values, not cross-checked). Without a connection the modem
     * still measures SINR and writes 0xFF for reported values; at rank 1 the second CQI is 0 or 0xFF. An SCell record
     * with rank 0 holds nothing measured (SINR 0 or −30, CQI 0; an Exynos 5300's deactivated SCells): left empty.
     */
    fun channelQuality(p: Bytes, icd: Int = 0): List<Quality> {
        val antennas = if (icd in 1..512) 2 else 4
        val stride = antennas * 2 + 5
        val tail = antennas * 2
        fun record(at: Int): Quality {
            if (at > 0 && p.u8(at + tail + 2) == 0) return Quality(emptyList(), emptyList(), null, null)
            val rank = p.u8(at + tail + 2).takeIf { it in 1..8 }
            val first = p.u8(at + tail).takeIf { it in 1..15 }
            val second = p.u8(at + tail + 1).takeIf { it in 1..15 && rank != null && rank >= 2 }
            return Quality(
                sinrRx = (0 until antennas).map { antenna -> p.s16(at + antenna * 2).takeIf { it > -3_000 }?.let { it / 100.0 } }.dropLastWhile { it == null },
                cqi = if (first == null) emptyList() else listOfNotNull(first, second),
                rank = rank, pmi = p.u8(at + tail + 3).takeIf { rank != null && it < 16 },
            )
        }
        if (p.size < tail) return emptyList()
        return listOf(record(0)) + (0 until minOf(p.u32(stride), 7)).map { record(stride + 4 + it * stride) }
    }

    /** Inputs of LTE uplink power control (0x13): PUCCH power, path loss and the cell's reference signal power. */
    class UplinkPower(val pucch: Double?, val pathloss: Double?, val rsPower: Double?)

    /**
     * LTE L1 uplink info (0x13), the PCell's power control ([ulBlock]): PUCCH power at 13 (i16, dBm × 100), path loss
     * at 19 (u16, dB × 100) and reference signal power at 21 (i16, dBm × 100) from ICD 5.14; RS power − RSRP = path
     * loss. −48 dBm means no PUCCH sent, as for transmit power in 0x10.
     */
    fun uplinkPower(p: Bytes, icd: Int = 0): UplinkPower? {
        val block = ulBlock(icd)
        val pathloss = p.u16(block.pathloss).takeIf { it in 3_000..20_000 }?.div(100.0) ?: return null
        return UplinkPower(
            pucch = p.s16(block.pucch).takeIf { it in -4_799..3_300 && it != 0 }?.div(100.0),
            pathloss = pathloss,
            rsPower = p.s16(block.rsPower).takeIf { it in -6_000..5_000 }?.div(100.0),
        )
    }

    /** Items read alongside the carriers for CA, uplink and VoLTE stats only. */
    private class Extra(val phy: List<PhyParams>, val power: UplinkPower?, val mods: Bytes?, val rtpDown: com.efira.app.modem.RtpStream?, val rtpUp: com.efira.app.modem.RtpStream?, val link: com.efira.app.modem.CallLink? = null)

    /** LTE L1 RF (0x10): four antennas' RSSI (two up to ICD 5.12), then transmit power (dBm; −48 when not sending). */
    private fun txPower(p: Bytes, icd: Int = 0): Double? = p.s16(if (icd in 1..512) 4 else 8).takeIf { it > -48 && it < 40 }?.toDouble()

    /**
     * [c]'s entry in a per-carrier list of another item (the PCell, then the SCells by the modem's number, as in 0x19).
     * Carriers of one site often share a PCI, so it only confirms the number; it finds the entry by itself where the
     * lists differ (around an SCell change) and no other carrier or entry has it. Else null, not another carrier's.
     */
    internal fun <T> ofCarrier(entries: List<T>, c: Carrier, carriers: List<Carrier>, pci: (T) -> Int): T? =
        entries.getOrNull(c.index)?.takeIf { pci(it) == c.pci }
            ?: entries.singleOrNull { pci(it) == c.pci }?.takeIf { carriers.count { it.pci == c.pci } == 1 }

    /** The carriers in DiagStats form (Qualcomm's diagnostics fill in more fields). */
    private fun diag(
        carriers: List<Carrier>, antennas: List<Antennas>, quality: List<Quality>, tx: Double?, nr: List<NrLeg>, layers: NrLayerRates?,
        scheduled: Scheduled, extra: Extra, state: SdmState,
    ): DiagStats = DiagStats(
        windowMs = 1_000,
        rtpDown = extra.rtpDown, rtpUp = extra.rtpUp, callLink = extra.link,
        nrLayers = layers?.takeIf { nr.isNotEmpty() }?.copy(phyDown = scheduled.nrDown?.mbps),
        nr = nrDiag(nr, scheduled, state),
        nrDownByCarrier = scheduled.nrCarriers.isNotEmpty(),
        nrUpByCarrier = scheduled.nrUpCarriers.isNotEmpty(),
        carriers = carriers.mapIndexed { slot, c ->
            val rx = ofCarrier(antennas, c, carriers) { it.pci }
            val chains = rx?.rsrp?.dropLastWhile { it == null }
            val phy = ofCarrier(extra.phy, c, carriers) { it.pci }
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
