package com.efira.app.modem.asn1

import com.efira.app.modem.ImsVoice
import com.efira.app.modem.Rat
import com.efira.app.modem.bwpBlocks
import com.efira.app.modem.singlePanelPorts
import com.efira.app.modem.SipText
import com.efira.app.modem.mtk.MtkSignal
import com.efira.app.modem.qc.L3Layer
import com.efira.app.modem.qc.L3Message
import com.efira.app.modem.qc.gsmBandForArfcn
import com.efira.app.modem.qc.lteBandForEarfcn
import com.efira.app.modem.qc.nrBandLabelForArfcn
import com.efira.app.modem.qc.nrMaxResourceBlocks
import com.efira.app.modem.qc.wcdmaBandForUarfcn

/** A fact's tone: good news, a problem, a limitation or detour, or plain information. */
enum class FactTone { GOOD, BAD, WARN, PLAIN }

/** What a fact says; each kind maps to one UI string, formatted with [MessageFact.args]. */
enum class FactKind(val tone: FactTone) {
    // Cell broadcast.
    CELL(FactTone.PLAIN), SHARED_NETWORK(FactTone.PLAIN), CELL_BARRED(FactTone.BAD), SA_BARRED(FactTone.WARN), OPERATOR_ONLY(FactTone.WARN),
    ICON_5G(FactTone.GOOD), ICON_5G_FOR(FactTone.GOOD),
    BARRING_DATA(FactTone.WARN), BARRING_SIGNALLING(FactTone.WARN), BARRING_VOICE(FactTone.WARN), BARRING_VIDEO(FactTone.WARN),
    BARRING_EMERGENCY(FactTone.BAD), BARRING_ACCESS(FactTone.WARN),
    LTE_CARRIERS(FactTone.PLAIN), NR_CARRIERS(FactTone.PLAIN), NR_SA(FactTone.GOOD), UMTS_CARRIERS(FactTone.PLAIN), GSM_CARRIERS(FactTone.PLAIN),

    // Connection establishment cause.
    CAUSE_DATA(FactTone.PLAIN), CAUSE_SIGNALLING(FactTone.PLAIN), CAUSE_ANSWER(FactTone.PLAIN), CAUSE_VOICE(FactTone.PLAIN),
    CAUSE_VIDEO(FactTone.PLAIN), CAUSE_SMS(FactTone.PLAIN), CAUSE_EMERGENCY(FactTone.WARN), CAUSE_EMERGENCY_FOR(FactTone.WARN), CAUSE_PRIORITY(FactTone.PLAIN),
    CAUSE_DELAY_TOLERANT(FactTone.PLAIN), CAUSE_AREA_UPDATE(FactTone.PLAIN),

    // Connection.
    REJECTED(FactTone.BAD), REJECTED_WAIT(FactTone.BAD), DROP_HANDOVER(FactTone.BAD), DROP_RECONFIGURATION(FactTone.BAD), DROP(FactTone.BAD),
    CIPHERING(FactTone.PLAIN), NO_CIPHERING(FactTone.BAD), NO_INTEGRITY(FactTone.BAD),
    REDIRECT(FactTone.WARN), PRIORITIES(FactTone.PLAIN), LOAD_BALANCING(FactTone.WARN), CSFB(FactTone.WARN), INACTIVE(FactTone.PLAIN), WAIT(FactTone.WARN),
    HANDOVER(FactTone.PLAIN), NR_CELL(FactTone.GOOD), NR_OFF(FactTone.WARN), CA(FactTone.GOOD), CA_RELEASED(FactTone.PLAIN),
    NR_CA(FactTone.GOOD), NR_CA_RELEASED(FactTone.PLAIN), LOOK_FOR_NR(FactTone.PLAIN),
    NR_LOST_SIGNAL(FactTone.BAD), NR_LOST_RACH(FactTone.BAD), NR_LOST_RLC(FactTone.BAD), NR_FAILED_SYNC(FactTone.BAD), NR_FAILED_CONFIG(FactTone.BAD),
    NR_LOST(FactTone.BAD), LINK_LOST(FactTone.BAD),
    REESTABLISHED(FactTone.GOOD), REESTABLISH_REJECTED(FactTone.BAD), SECURITY_FAILED(FactTone.BAD), EPS_FALLBACK(FactTone.WARN),

    // Measurements: configuration and reports.
    MEASURES(FactTone.PLAIN), MEASURES_OFF(FactTone.PLAIN), MEASURES_OFF_ANY(FactTone.PLAIN), GAPS_ON(FactTone.WARN), GAPS_ON_ANY(FactTone.WARN), GAPS_OFF(FactTone.PLAIN),
    MEAS_A1(FactTone.PLAIN), MEAS_A2(FactTone.WARN), MEAS_A3(FactTone.PLAIN), MEAS_A4(FactTone.PLAIN), MEAS_A5(FactTone.PLAIN), MEAS_A6(FactTone.PLAIN),
    MEAS_B1(FactTone.PLAIN), MEAS_B1_NR(FactTone.GOOD), MEAS_B2(FactTone.PLAIN), MEAS_IDENTITY(FactTone.PLAIN), MEAS_STRONGEST(FactTone.PLAIN),
    MEAS(FactTone.PLAIN),
    REPORT_DROP(FactTone.BAD), REPORT_HANDOVER_FAILED(FactTone.BAD), REPORT_RACH(FactTone.PLAIN), REPORT_RACH_CONTENTION(FactTone.WARN),
    REPORT_CONNECT_FAILED(FactTone.BAD),

    // Connection configuration.
    DRX_ON(FactTone.PLAIN), DRX_OFF(FactTone.PLAIN), UPLINK_NR(FactTone.PLAIN), UPLINK_LTE(FactTone.PLAIN), UPLINK_SPLIT(FactTone.PLAIN),
    UPLINK_BOTH(FactTone.PLAIN), POWER_LTE(FactTone.PLAIN), POWER_NR(FactTone.PLAIN), BANDS_ASKED(FactTone.PLAIN), UL_TX_SWITCH_ASKED(FactTone.PLAIN),
    CAPS_ASKED(FactTone.PLAIN), CARRIERS_ASKED(FactTone.PLAIN), CARRIERS_ASKED_DOWN(FactTone.PLAIN), SRS_TIME_ASKED(FactTone.PLAIN), NR_DC_ASKED(FactTone.PLAIN),
    ENDC_ONLY_ASKED(FactTone.PLAIN), ENDC_OMITTED(FactTone.PLAIN), SEGMENTS_ALLOWED(FactTone.PLAIN), CAPS_SENT(FactTone.PLAIN),
    REPORT_ASKED_RACH(FactTone.PLAIN), REPORT_ASKED_DROP(FactTone.PLAIN), REPORT_ASKED_CONNECT(FactTone.PLAIN), REPORT_ASKED_LOGGED(FactTone.PLAIN),
    REPORT_ASKED_HISTORY(FactTone.WARN), REPORT_WAITING_DROP(FactTone.PLAIN), REPORT_WAITING_CONNECT(FactTone.PLAIN), REPORT_WAITING_LOGGED(FactTone.PLAIN),
    LTE_LINK(FactTone.PLAIN), NR_LINK(FactTone.PLAIN), NR_RANK(FactTone.PLAIN), NR_DSS(FactTone.PLAIN), NR_SRS_SWITCHING(FactTone.PLAIN),
    NR_BWPS(FactTone.PLAIN), NR_BWPS_FIRST(FactTone.PLAIN), TDD_PATTERN(FactTone.PLAIN), REFERENCE_POWER(FactTone.PLAIN), REDCAP(FactTone.PLAIN),
    OWN_PRIORITY(FactTone.PLAIN), PRIORITIES_FOR(FactTone.PLAIN),
    CAMP_LEVEL(FactTone.PLAIN), CELL_UPLINK_POWER(FactTone.PLAIN), LTE_M(FactTone.PLAIN), HIGH_SPEED(FactTone.PLAIN), CLOSED_CELL(FactTone.WARN),

    // 2G packet channel and radio; rarer connection events.
    PACKET_CHANNEL(FactTone.PLAIN), UPLINK_CODING(FactTone.PLAIN), TIMING_ADVANCE(FactTone.PLAIN), EDGE(FactTone.GOOD), HANDOVER_FAILED(FactTone.BAD),
    ASSIGNMENT_FAILED(FactTone.BAD), DATA_SUSPENDED(FactTone.WARN), RECONFIGURATION_FAILED(FactTone.BAD), FAST_DORMANCY(FactTone.PLAIN),
    OVERHEATING(FactTone.WARN), POWER_SAVING(FactTone.PLAIN), RELEASE_ASKED(FactTone.PLAIN), COEXISTENCE(FactTone.WARN), COUNTER_CHECK(FactTone.PLAIN),
    RESUMED(FactTone.GOOD), LOGGED_MEASUREMENTS(FactTone.PLAIN), SYSTEM_INFO_ASKED(FactTone.PLAIN), CONDITIONAL_HANDOVER(FactTone.PLAIN),
    DEPRIORITISED_CARRIER(FactTone.WARN), DEPRIORITISED_ALL(FactTone.WARN), IDLE_MEASUREMENTS(FactTone.PLAIN),

    // Paging.
    PAGED(FactTone.PLAIN), PAGED_CS(FactTone.WARN), PAGING_IMSI(FactTone.WARN), SYSTEM_INFO_CHANGES(FactTone.PLAIN), PUBLIC_WARNING(FactTone.WARN),

    // NAS.
    VOLTE(FactTone.GOOD), NO_VOLTE(FactTone.WARN), NETWORK_NAME(FactTone.PLAIN), APN(FactTone.PLAIN), AMBR(FactTone.PLAIN),
    VOICE_BEARER(FactTone.GOOD), VIDEO_BEARER(FactTone.GOOD), BEARER_QCI(FactTone.PLAIN),
    CSFB_OUT(FactTone.WARN), CSFB_IN(FactTone.WARN), CSFB_EMERGENCY(FactTone.WARN), CS_CALL_IN(FactTone.WARN),
    TAU_PERIODIC(FactTone.PLAIN), TAU_NEW_AREA(FactTone.PLAIN),
    PERIODIC_UPDATE(FactTone.PLAIN), PERIODIC_UPDATE_HOURS(FactTone.PLAIN), EMERGENCY_IMS(FactTone.PLAIN), NO_EMERGENCY_IMS(FactTone.WARN),
    EMERGENCY_IMS_LIMITED(FactTone.PLAIN), ECALL_IMS(FactTone.PLAIN),
    EMERGENCY_NUMBERS(FactTone.PLAIN), USAGE_VOICE(FactTone.PLAIN), USAGE_DATA(FactTone.PLAIN), VOICE_IMS_ONLY(FactTone.PLAIN),
    VOICE_IMS_PREFERRED(FactTone.PLAIN), VOICE_CS_PREFERRED(FactTone.PLAIN), VOICE_CS_ONLY(FactTone.PLAIN),
    USER_INTEGRITY(FactTone.GOOD), USER_NO_CIPHERING(FactTone.BAD),
    NR_OFFERED(FactTone.PLAIN), NR_NOT_OFFERED(FactTone.WARN), NSA_RESTRICTED(FactTone.WARN), UL_TX_SWITCH_ON(FactTone.PLAIN), UL_TX_SWITCH_ON_AS(FactTone.PLAIN),
    LOCATION_ASKED(FactTone.WARN), TTI_BUNDLING(FactTone.WARN),

    // 5G NAS, 2G and 3G.
    REGISTRATION(FactTone.PLAIN), DEREGISTER(FactTone.PLAIN), DEREGISTERED_BY_NETWORK(FactTone.WARN), REJECTED_BECAUSE(FactTone.BAD),
    IMSI_ASKED(FactTone.WARN), SUCI_PLAIN(FactTone.WARN), AUTH_REJECTED(FactTone.BAD), VONR(FactTone.GOOD), NO_VONR(FactTone.WARN),
    SLICES(FactTone.PLAIN), DNN(FactTone.PLAIN), VOICE_FLOW(FactTone.GOOD), BEARER_5QI(FactTone.PLAIN),
    CAUSE_REGISTRATION(FactTone.PLAIN), CAUSE_INTER_RAT(FactTone.PLAIN), CAUSE_REESTABLISH(FactTone.WARN), CAUSE_SS(FactTone.PLAIN),
    RRC_STATE(FactTone.PLAIN), HSDPA(FactTone.GOOD), HSUPA(FactTone.GOOD), DC_HSDPA(FactTone.GOOD), SOFT_HANDOVER(FactTone.PLAIN),
    CS_BEARER(FactTone.GOOD), CELL_RESELECTION(FactTone.PLAIN), BACK_IN_SERVICE(FactTone.PLAIN), CONGESTION(FactTone.WARN),
    SMS_OUT(FactTone.PLAIN), SMS_IN(FactTone.PLAIN), SMS_FAILED(FactTone.BAD),
    IMEI_ASKED(FactTone.PLAIN), IMSI_SENT(FactTone.WARN), SWITCH_OFF(FactTone.PLAIN), DEREGISTERED_BECAUSE(FactTone.WARN), REREGISTER(FactTone.WARN),
    AUTH_FAILED(FactTone.WARN), BEARER_RELEASED(FactTone.PLAIN), SESSION_RELEASED(FactTone.PLAIN), SESSION_CLOSING(FactTone.PLAIN),
    CS_REFUSED(FactTone.WARN), SMS_ONLY(FactTone.WARN), IPV4_ONLY(FactTone.PLAIN), IPV6_ONLY(FactTone.PLAIN), EQUIVALENT_NETWORKS(FactTone.PLAIN),
    NETWORK_TIME(FactTone.PLAIN), REREGISTER_ASKED(FactTone.WARN), SMS_OVER_NAS(FactTone.PLAIN), NO_N26(FactTone.PLAIN), SLICES_REJECTED(FactTone.WARN),
    SESSION_REQUEST(FactTone.PLAIN), IMS_FLOW(FactTone.PLAIN), UE_POLICY(FactTone.PLAIN), SMS_ACK(FactTone.PLAIN),
    IMS_BEARER(FactTone.PLAIN), SMS_TO(FactTone.PLAIN), SMS_FROM(FactTone.PLAIN), SMS_REPORT(FactTone.PLAIN),

    // IMS.
    CALL_OUT(FactTone.PLAIN), CALL_IN(FactTone.PLAIN), CALL_OUT_ANY(FactTone.PLAIN), CALL_IN_ANY(FactTone.PLAIN), CALL_UPDATE(FactTone.PLAIN),
    RINGING(FactTone.PLAIN), ANSWERED(FactTone.GOOD), CALL_END(FactTone.PLAIN), CALL_END_REASON(FactTone.PLAIN), CALL_CANCEL(FactTone.WARN),
    BUSY(FactTone.BAD), UNAVAILABLE(FactTone.BAD), CANCELLED(FactTone.WARN), DECLINED(FactTone.BAD), CALL_FAILED(FactTone.BAD),
    CODEC_HD(FactTone.GOOD), CODEC(FactTone.PLAIN),
    IMS_REGISTER(FactTone.PLAIN), IMS_DEREGISTER(FactTone.WARN), IMS_REGISTERED(FactTone.GOOD), IMS_SIGNED_OUT(FactTone.WARN), IMS_FAILED(FactTone.BAD),
    VIA_NR(FactTone.GOOD), VIA_LTE(FactTone.PLAIN), VIA_WIFI(FactTone.PLAIN), SMS_IMS(FactTone.PLAIN),
    IMS_UNENCRYPTED(FactTone.WARN), IMS_ENCRYPTED(FactTone.PLAIN), IMS_CHALLENGE(FactTone.PLAIN), IMS_ENDED(FactTone.BAD), IMS_SUBSCRIBE(FactTone.PLAIN),
    VIDEO_CALL(FactTone.PLAIN), CALL_HOLD(FactTone.PLAIN), CALL_FORWARDED(FactTone.PLAIN), CALL_FORWARDING(FactTone.PLAIN), CALL_PROGRESS(FactTone.PLAIN),
    CONFERENCE(FactTone.PLAIN), CALL_TRANSFER(FactTone.PLAIN), USSD(FactTone.PLAIN), VOICEMAIL(FactTone.PLAIN),
}

/**
 * A cell a message names: by its identity, or by channel and code, as a handover names its target and a report a
 * neighbour. −1 for what the message leaves out.
 */
class NamedCell(
    val rat: Rat,
    /** The downlink channel as cell files have it (NR: the SSB's). */
    val channel: Int = -1,
    /** PCI, PSC or BSIC. */
    val code: Int = -1,
    /** ECI, NCI, UC-Id or CI, with the TAC or LAC and the network (MCC × 1000 + MNC) given beside it. */
    val id: Long = -1,
    val area: Int = -1,
    val network: Int = -1,
    /** The band the message gives. */
    val band: Int = -1,
    /** Reported RSRP, dBm. */
    val level: Int? = null,
    /** All the networks of a SIB1, [network] the first; empty elsewhere. */
    val networks: Set<Int> = emptySet(),
) {
    /** The cell's name in the fact's text, "PCI 429"; null where that has its node and cell already. */
    val named: String? get() = when {
        id >= 0 -> if (rat == Rat.NR) "NCI $id" else null
        code < 0 -> null
        rat == Rat.GSM -> "BSIC ${code shr 3}${code and 7}"
        rat == Rat.WCDMA -> "PSC $code"
        else -> "PCI $code"
    }

    override fun toString(): String = "$rat($channel/$code${if (id >= 0) " id $id" else ""}${level?.let { " $it" }.orEmpty()})"
}

/**
 * A human-readable fact derived from a message's fields (e.g. a SIB2's upperLayerIndication-r15, a reconfiguration's
 * mobilityControlInfo). The wording comes from the UI via [kind]; [args] are language-neutral values: bands, channels,
 * PCIs, PLMN codes, numbers. [cells]: the cells it is about, also those its text leaves out (a report's third neighbour).
 */
class MessageFact(val kind: FactKind, vararg val args: String, val cells: List<NamedCell> = emptyList()) {
    override fun equals(other: Any?): Boolean = other is MessageFact && other.kind == kind && other.args.contentEquals(args)
    override fun hashCode(): Int = 31 * kind.hashCode() + args.contentHashCode()
    override fun toString(): String = if (args.isEmpty()) kind.name else "${kind.name}(${args.joinToString()})"
}

/** Layers named in the ciphering and integrity facts. */
private const val RRC = "RRC"
private const val NAS = "NAS"

/** The carrier of a measurement object; [channel] −1 where its cells are not known by it. */
private class Carrier(val label: String, val nr: Boolean, val channel: Int = -1)

/** A cell in a measurement report: how the fact writes it, and what it was measured as. */
private class Neighbour(val text: String, val rat: Rat, val code: String?, val level: Int? = null, val channel: Int? = null)

/** The NR cell of a sync: how the fact writes it, and the cell itself where the sync names it. */
private class SyncedCell(val text: String, val cell: NamedCell?)

/** What a report configuration reports: an event ("A3"), a neighbour's CGI, or neither (periodic strongest cells). */
private class Trigger(val event: String?, val identity: Boolean)

/** A SIM's measurement configuration on one RAT, as accumulated from its reconfigurations. */
private class Measurements {
    val carriers = HashMap<Int, Carrier>()
    val triggers = HashMap<Int, Trigger>()

    /** measId → (measurement object, report configuration). */
    val ids = HashMap<Int, Pair<Int, Int>>()

    /** Measurement gap period in ms ("" if not a standard one); null while gaps are off. */
    var gaps: String? = null

    fun clear() {
        carriers.clear()
        triggers.clear()
        ids.clear()
        gaps = null
    }
}

/**
 * Derives facts from decoded signalling per 3GPP (36.331, 38.331, 24.301) and RFC 3261, with nothing network-specific.
 * Only the messages handled here are decoded for this.
 *
 * Keeps per-SIM state that later messages need: the PLMNs of the last LTE SIB1 (so a shared cell's SIB2 can name the
 * networks it shows the 5G icon for), and the NR cell last synced to (for a sync that doesn't name it again).
 */
class MessageFacts {
    private val plmns = HashMap<Int, List<String>>()

    /**
     * Per SIM: the NR cell last named by a sync; a sync without common config keeps it (38.331 "Need M"). Cleared on a
     * new connection: SA's RRC Setup names no cell, and the old one would mislabel the new connection's facts.
     */
    private val nrCells = HashMap<Int, SyncedCell>()

    /**
     * Per SIM: the serving NR cell's band from its own carrier's measurement object (servingCellMO, set by SA's first
     * reconfiguration); cleared by a sync naming a cell and by a new connection.
     */
    private val nrOwnBands = HashMap<Int, String>()

    /** Per SIM: measurement configuration on LTE and NR (SA, or the NSA leg). */
    private val lteMeasurements = HashMap<Int, Measurements>()
    private val nrMeasurements = HashMap<Int, Measurements>()

    /** Per SIM: last DRX and power limit of the connection, so a repeated setting produces no fact. */
    private val lteDrx = HashMap<Int, String>()
    private val nrDrx = HashMap<Int, String>()
    private val ltePower = HashMap<Int, String>()
    private val nrPower = HashMap<Int, String>()

    /** Per SIM: LTE and NR SCells by index as added, since a release gives only the index. */
    private val lteCells = HashMap<Int, HashMap<Int, String>>()
    private val nrSecondaries = HashMap<Int, HashMap<Int, String>>()

    /** Per SIM: the phone's latest 2G/3G temporary identities (TMSI, P-TMSI; hex), to recognise its pagings. */
    private val gsmIdentities = HashMap<Int, LinkedHashSet<String>>()

    /** SIM and channel of the current message, for helpers that don't take them as parameters. */
    private var nowSim = 0
    private var nowChannel: Int? = null

    /** Per SIM: the NR cell's last reported TDD pattern. */
    private val nrPattern = HashMap<Int, String>()

    /** Per SIM: the last commanded 2G packet uplink coding scheme. */
    private val uplinkCoding = HashMap<Int, String>()

    /**
     * Per SIM: the phone's last temporary identity: LTE S-TMSI as decoded, or 5G-S-TMSI (48 bits, or the 39 bits
     * in an RRC setup request).
     */
    private val lteIdentity = HashMap<Int, Pair<String, String>>()
    private val nrIdentity = HashMap<Int, Long>()
    private val nrIdentityPart = HashMap<Int, Long>()

    fun of(message: L3Message, decode: (L3Message) -> AsnNode?): List<MessageFact> {
        val out = ArrayList<MessageFact>()
        nowSim = message.sim
        nowChannel = message.arfcn
        when (message.layer) {
            // Facts implied by the message name alone need no decoding.
            L3Layer.LTE_RRC -> when (message.name) {
                "RRC Connection Reestablishment" -> out += MessageFact(FactKind.REESTABLISHED)
                "RRC Connection Reestablishment Reject" -> out += MessageFact(FactKind.REESTABLISH_REJECTED)
                "Security Mode Failure" -> out += MessageFact(FactKind.SECURITY_FAILED)
                "Counter Check" -> out += MessageFact(FactKind.COUNTER_CHECK)
                "RRC Connection Resume" -> out += MessageFact(FactKind.RESUMED)
                "Logged Measurement Configuration" -> out += MessageFact(FactKind.LOGGED_MEASUREMENTS)
                "In-device Coexistence Indication" -> out += MessageFact(FactKind.COEXISTENCE)
                else -> if (message.name in LTE_RRC) decode(message)?.let { lteRrc(message, it, out) }
            }
            L3Layer.NR_RRC -> when (message.name) {
                "RRC Reestablishment" -> out += MessageFact(FactKind.REESTABLISHED)
                "Security Mode Failure" -> out += MessageFact(FactKind.SECURITY_FAILED)
                "Counter Check" -> out += MessageFact(FactKind.COUNTER_CHECK)
                "RRC Resume" -> out += MessageFact(FactKind.RESUMED)
                "Logged Measurement Configuration" -> out += MessageFact(FactKind.LOGGED_MEASUREMENTS)
                "RRC System Info Request" -> out += MessageFact(FactKind.SYSTEM_INFO_ASKED)
                else -> if (message.name in NR_RRC) decode(message)?.let { nrRrc(message, it, out) }
            }
            L3Layer.LTE_EMM, L3Layer.LTE_ESM -> when (message.name) {
                "Authentication Reject" -> out += MessageFact(FactKind.AUTH_REJECTED)
                "PDN Disconnect Request" -> out += MessageFact(FactKind.SESSION_CLOSING)
                else -> if (message.name in LTE_NAS) decode(message)?.let { lteNas(message.name, it, message.uplink, out) }
            }
            L3Layer.SIP -> sip(message, out)
            L3Layer.NR_MM, L3Layer.NR_SM -> decode(message)?.let { nrNas(it, message.sim, out) }
            L3Layer.GSM_RR -> when (message.name) {
                "GPRS Suspension Request" -> out += MessageFact(FactKind.DATA_SUSPENDED)
                else -> if (message.name in GSM_RR) decode(message)?.let { gsmRr(message.name, it, out) }
            }
            L3Layer.GSM_RMAC -> if (message.name in GSM_RMAC) decode(message)?.let { rlcMac(message, it, out) }
            L3Layer.GMM, L3Layer.GSM_SM, L3Layer.GSM_MM, L3Layer.GSM_CC, L3Layer.SMS ->
                if (message.name in GSM_NAS) decode(message)?.let { gsmNas(message.name, it, message.uplink, out) }
            L3Layer.UMTS_RRC -> when (message.name) {
                "Security Mode Failure" -> out += MessageFact(FactKind.SECURITY_FAILED)
                "Counter Check" -> out += MessageFact(FactKind.COUNTER_CHECK)
                else -> if (message.name in UMTS_RRC) decode(message)?.let { umtsRrc(message.name, it, message.uplink, out) }
            }
            else -> Unit
        }
        return out.distinct()
    }

    // ── LTE RRC ─────────────────────────────────────────────────────────

    private fun lteRrc(message: L3Message, tree: AsnNode, out: MutableList<MessageFact>) {
        when (message.name) {
            "System Information Block Type 1" -> tree.find("systemInformationBlockType1")?.let { lteSib1(message, it, out) }
            "System Information" -> {
                tree.find("sib2")?.let { lteSib2(message, it, out) }
                // SIB3: this carrier's reselection priority.
                tree.find("sib3")?.let { sib3 ->
                    val whole = sib3.child("cellReselectionServingFreqInfo")?.child("cellReselectionPriority")?.value?.toIntOrNull() ?: return@let
                    val tenths = sib3.find("cellReselectionSubPriority-r13")?.value?.removePrefix("oDot")?.toIntOrNull() ?: 0
                    out += MessageFact(FactKind.OWN_PRIORITY, if (tenths == 0) whole.toString() else "$whole.$tenths")
                }
                broadcastCarriers(message, tree, out)
            }
            // Carrier bandwidth: from the message, or from Qualcomm's own MIB log.
            "Master Information Block" -> {
                (tree.find("dl-Bandwidth")?.value?.let { LTE_WIDTHS[it] }?.let { "$it MHz" } ?: tree.find("DL Bandwidth")?.value)?.let { cell(listOf(it), out) }
                // A SIB1-BR is scheduled (Rel-13): the cell serves LTE-M.
                if ((tree.find("schedulingInfoSIB1-BR-r13")?.value?.toIntOrNull() ?: 0) > 0) out += MessageFact(FactKind.LTE_M)
            }
            "RRC Connection Request" -> {
                // New connection: no measurements yet, DRX off, and the phone's identity is kept for later pagings.
                lteMeasurements[message.sim]?.clear()
                nrMeasurements[message.sim]?.clear()
                lteCells[message.sim]?.clear()
                nrSecondaries[message.sim]?.clear()
                nrCells.remove(message.sim)
                nrOwnBands.remove(message.sim)
                lteDrx[message.sim] = ""
                tree.find("s-TMSI")?.let { own ->
                    val code = own.child("mmec")?.value
                    val number = own.child("m-TMSI")?.value
                    if (code != null && number != null) lteIdentity[message.sim] = code to number
                }
                tree.find("establishmentCause")?.value?.let { cause(it, out) }
            }
            "Measurement Report" -> tree.find("measResults")?.let { lteReport(message, it, out) }
            // The NSA leg's NR measurement report, carried over LTE.
            "UL Information Transfer MRDC" -> tree.find("ul-DCCH-MessageNR-r15")?.find("measResults")?.let { nrReport(message.sim, it, out) }
            "UE Information Response" -> lteInformation(tree, out)
            "Paging" -> ltePaging(message.sim, tree, out)
            "UE Capability Enquiry" -> capabilityAsked(tree, out)
            "UE Capability Information" -> capabilitySent(tree, out)
            "UE Information Request" -> informationAsked(tree, out)
            "RRC Connection Setup Complete", "RRC Connection Reconfiguration Complete", "RRC Connection Reestablishment Complete", "RRC Connection Resume Complete" -> kept(tree, out)
            "RRC Connection Resume Request" -> (tree.find("resumeCause") ?: tree.find("resumeCause-r13") ?: tree.find("resumeCause-r15"))?.value?.let { cause(it, out) }
            "RRC Connection Reject" -> {
                val wait = tree.find("extendedWaitTime-r10")?.value ?: tree.find("waitTime")?.value
                out += if (wait != null) MessageFact(FactKind.REJECTED_WAIT, wait) else MessageFact(FactKind.REJECTED)
                deprioritised(tree.find("deprioritisationReq-r11"), out)
            }
            "UE Assistance Information" -> assistance(tree, out)
            "Failure Information" -> (tree.find("failureType-r15") ?: tree.find("failureType-r16"))?.value?.let { out += MessageFact(FactKind.LINK_LOST, failureToken(it)) }
            "RRC Connection Reestablishment Request" -> tree.find("reestablishmentCause")?.value?.let { drop(it, out) }
            "Security Mode Command" -> security(RRC, tree.find("cipheringAlgorithm")?.value, tree.find("integrityProtAlgorithm")?.value, out)
            "RRC Connection Release" -> lteRelease(tree, out)
            "RRC Connection Reconfiguration" -> lteReconfiguration(message, tree, out)
            "Mobility From EUTRA Command" -> {
                if (tree.find("cs-FallbackIndicator")?.value == "true") out += MessageFact(FactKind.CSFB)
                val target = tree.find("handover")?.child("targetRAT-Type")?.value
                    ?: tree.find("cellChangeOrder")?.child("targetRAT-Type")?.children?.firstOrNull()?.name
                ratName(target)?.let { out += MessageFact(FactKind.HANDOVER, it) }
            }
            "SCG Failure Information NR" -> (tree.find("failureType-r15") ?: tree.find("failureType-v1610"))?.value?.let { scgFailure(it, out) }
        }
    }

    private fun lteSib1(message: L3Message, sib1: AsnNode, out: MutableList<MessageFact>) {
        val access = sib1.child("cellAccessRelatedInfo") ?: return
        val entries = access.child("plmn-IdentityList")?.children.orEmpty()
        val networks = plmnList(entries.mapNotNull { it.child("plmn-Identity") })
        plmns[message.sim] = networks
        val band = (sib1.find("freqBandIndicator-v9e0") ?: sib1.child("freqBandIndicator"))?.value?.toIntOrNull()
        val identity = access.child("cellIdentity")?.value?.let(ReadableTree::bits)?.takeIf { it.second == 28 }?.first
        val tac = access.child("trackingAreaCode")?.value?.let(ReadableTree::bits)?.first
        cell(
            listOfNotNull(networks.firstOrNull(), band?.let { "B$it" }, identity?.let { "eNB ${it ushr 8}/${it and 0xFF}" }, tac?.let { "TAC $it" }), out,
            identity?.let { NamedCell(Rat.LTE, message.arfcn ?: -1, message.pci ?: -1, it, tac?.toInt() ?: -1, networkOf(networks.firstOrNull()), band ?: -1, networks = networksOf(networks)) },
        )
        if (networks.size > 1) out += MessageFact(FactKind.SHARED_NETWORK, networks.joinToString(", "))
        if (access.child("cellBarred")?.value == "barred") out += MessageFact(FactKind.CELL_BARRED)
        if (entries.any { it.child("cellReservedForOperatorUse")?.value == "reserved" }) out += MessageFact(FactKind.OPERATOR_ONLY)
        // Closed subscriber group: a home or enterprise cell.
        if (access.child("csg-Indication")?.value == "true") out += MessageFact(FactKind.CLOSED_CELL)
        camping(sib1.child("cellSelectionInfo")?.child("q-RxLevMin")?.value, sib1.child("p-Max")?.value, out)
        // LTE TDD: the frame's ten subframes per configuration number (36.211 table 4.2-2).
        sib1.child("tdd-Config")?.child("subframeAssignment")?.value?.removePrefix("sa")?.toIntOrNull()?.let { LTE_TDD.getOrNull(it) }
            ?.let { out += MessageFact(FactKind.TDD_PATTERN, it) }
        imsEmergency(sib1, "ims-EmergencySupport-r9", "eCallOverIMS-Support-r14", out)
    }

    /**
     * IMS emergency support broadcast in SIB1 (36.331, 38.331; use in 38.300 16.5): emergency calls for phones in limited
     * service only (in normal service NAS says it), eCall over IMS for every phone.
     */
    private fun imsEmergency(sib1: AsnNode, limited: String, eCall: String, out: MutableList<MessageFact>) {
        if (sib1.find(limited)?.value == "true") out += MessageFact(FactKind.EMERGENCY_IMS_LIMITED)
        if (sib1.find(eCall)?.value == "true") out += MessageFact(FactKind.ECALL_IMS)
    }

    /**
     * Camping requirements: minimum receive level (q-RxLevMin, 2 dBm steps) and maximum transmit power (p-Max); 26 dBm
     * lets a power class 2 phone use its extra 3 dB.
     */
    private fun camping(level: String?, power: String?, out: MutableList<MessageFact>) {
        level?.toIntOrNull()?.let { out += MessageFact(FactKind.CAMP_LEVEL, (it * 2).toString().replace('-', '−')) }
        power?.toIntOrNull()?.let { out += MessageFact(FactKind.CELL_UPLINK_POWER, it.toString().replace('-', '−')) }
    }

    private fun lteSib2(message: L3Message, sib2: AsnNode, out: MutableList<MessageFact>) {
        // Reference signal power; path loss is this minus RSRP.
        sib2.find("referenceSignalPower")?.value?.let { out += MessageFact(FactKind.REFERENCE_POWER, it) }
        // High-speed random access: a cell along a railway or motorway.
        if (sib2.find("highSpeedFlag")?.value == "true") out += MessageFact(FactKind.HIGH_SPEED)
        // The 5G icon (36.331 upperLayerIndication-r15): one entry per PLMN of the cell's SIB1, in order.
        sib2.find("plmn-InfoList-r15")?.children?.let { entries ->
            val shown = entries.indices.filter { entries[it].child("upperLayerIndication-r15")?.value == "true" }
            when {
                shown.isEmpty() -> Unit
                shown.size == entries.size -> out += MessageFact(FactKind.ICON_5G)
                else -> {
                    val networks = plmns[message.sim]?.takeIf { it.size == entries.size }
                    out += MessageFact(FactKind.ICON_5G_FOR, shown.joinToString(", ") { networks?.get(it) ?: "PLMN ${it + 1}" })
                }
            }
        }
        sib2.child("ac-BarringInfo")?.let { info ->
            if (info.child("ac-BarringForEmergency")?.value == "true") out += MessageFact(FactKind.BARRING_EMERGENCY)
            info.child("ac-BarringForMO-Data")?.let { out += MessageFact(FactKind.BARRING_DATA, pass(it, "ac-BarringFactor")) }
            info.child("ac-BarringForMO-Signalling")?.let { out += MessageFact(FactKind.BARRING_SIGNALLING, pass(it, "ac-BarringFactor")) }
        }
        sib2.find("ssac-BarringForMMTEL-Voice-r9")?.let { out += MessageFact(FactKind.BARRING_VOICE, pass(it, "ac-BarringFactor")) }
        sib2.find("ssac-BarringForMMTEL-Video-r9")?.let { out += MessageFact(FactKind.BARRING_VIDEO, pass(it, "ac-BarringFactor")) }
    }

    /** Other carriers listed in the broadcast for reselection, highest priority first. */
    private fun broadcastCarriers(message: L3Message, tree: AsnNode, out: MutableList<MessageFact>) {
        val carriers = MessageCarriers.all(message, tree)
        carriers.filter { it.source == "SIB5" }.takeIf { it.isNotEmpty() }?.let { list ->
            out += MessageFact(FactKind.LTE_CARRIERS, ordered(list.map { carrierLabel(it) to it.priority }))
        }
        carriers.filter { it.source == "SIB24" }.takeIf { it.isNotEmpty() }?.let { list ->
            out += MessageFact(FactKind.NR_SA, ordered(list.flatMap { carrier -> carrierLabels(carrier).map { it to carrier.priority } }))
        }
        carriers.filter { it.source == "SIB6" }.takeIf { it.isNotEmpty() }?.let { list ->
            out += MessageFact(FactKind.UMTS_CARRIERS, ordered(list.map { carrierLabel(it) to it.priority }))
        }
        tree.find("sib7")?.find("carrierFreqsInfoList")?.children?.takeIf { it.isNotEmpty() }?.let { list ->
            out += MessageFact(FactKind.GSM_CARRIERS, ordered(list.map { item ->
                val freqs = item.child("carrierFreqs")
                gsmLabel(freqs?.child("startingARFCN")?.value?.toIntOrNull(), freqs?.child("bandIndicator")?.value) to
                    item.find("cellReselectionPriority")?.value?.toDoubleOrNull()
            }))
        }
    }

    private fun lteRelease(tree: AsnNode, out: MutableList<MessageFact>) {
        if (tree.find("measIdleConfig-r15") != null) out += MessageFact(FactKind.IDLE_MEASUREMENTS)
        when (tree.find("releaseCause")?.value) {
            "loadBalancingTAUrequired" -> out += MessageFact(FactKind.LOAD_BALANCING)
            "cs-FallbackHighPriority-v1020" -> out += MessageFact(FactKind.CSFB)
        }
        tree.find("redirectedCarrierInfo")?.children?.firstOrNull()?.let { choice ->
            val target = when (choice.name) {
                "eutra", "eutra-v9e0" -> choice.value?.toIntOrNull()?.let { lteCarrier(it) }
                "utra-FDD" -> choice.value?.toIntOrNull()?.let { "3G ${wcdmaBandForUarfcn(it)?.let { band -> "B$band · " } ?: ""}$it" }
                "utra-TDD", "utra-TDD-r10" -> "3G TDD"
                "geran" -> "2G ${gsmLabel(choice.child("startingARFCN")?.value?.toIntOrNull(), choice.child("bandIndicator")?.value)}"
                "nr-r15" -> choice.child("carrierFreq-r15")?.value?.toLongOrNull()?.let { nrCarrier(it) }
                else -> if (choice.name.startsWith("cdma2000")) "CDMA" else null
            }
            target?.let { out += MessageFact(FactKind.REDIRECT, it.trim()) }
        }
        val priorities = ArrayList<Pair<String, Double?>>()
        tree.find("idleModeMobilityControlInfo")?.let { idle ->
            idle.child("freqPriorityListEUTRA")?.children?.forEach { item ->
                val channel = item.child("carrierFreq")?.value?.toIntOrNull() ?: return@forEach
                priorities += lteLabel(channel) to priority(item, "cellReselectionPriority")
            }
            idle.child("freqPriorityListUTRA-FDD")?.children?.forEach { item ->
                val channel = item.child("carrierFreq")?.value?.toIntOrNull() ?: return@forEach
                priorities += (wcdmaBandForUarfcn(channel)?.let { "3G B$it" } ?: "3G") to priority(item, "cellReselectionPriority")
            }
            idle.child("freqPriorityListGERAN")?.children?.forEach { item ->
                val freqs = item.child("carrierFreqs")
                priorities += "2G ${gsmLabel(freqs?.child("startingARFCN")?.value?.toIntOrNull(), freqs?.child("bandIndicator")?.value)}".trim() to
                    priority(item, "cellReselectionPriority")
            }
        }
        tree.find("freqPriorityListNR-r15")?.children?.forEach { item ->
            val channel = item.child("carrierFreq-r15")?.value?.toLongOrNull() ?: return@forEach
            priorities += nrLabel(channel) to priority(item, "cellReselectionPriority-r15")
        }
        if (priorities.isNotEmpty()) {
            out += MessageFact(FactKind.PRIORITIES, ordered(priorities))
            tree.find("idleModeMobilityControlInfo")?.child("t320")?.value?.filter(Char::isDigit)?.takeIf { it.isNotEmpty() }?.let { out += MessageFact(FactKind.PRIORITIES_FOR, it) }
        }
        tree.find("extendedWaitTime-r10")?.value?.let { out += MessageFact(FactKind.WAIT, it) }
    }

    private fun lteReconfiguration(message: L3Message, tree: AsnNode, out: MutableList<MessageFact>) {
        val own = tree.find("rrcConnectionReconfiguration-r8")
        tree.find("mobilityControlInfo")?.let { mobility ->
            val channel = lteTarget(mobility) ?: message.arfcn
            val pci = mobility.child("targetPhysCellId")?.value
            out += MessageFact(
                FactKind.HANDOVER, listOfNotNull(channel?.let(::lteLabel), pci?.let { "PCI $it" }).joinToString(" · ").ifEmpty { "LTE" },
                cells = cellAt(Rat.LTE, channel, pci),
            )
        }
        val nr = tree.find("nr-Config-r15")
        when {
            nr == null -> Unit
            nr.child("release") != null -> {
                out += MessageFact(FactKind.NR_OFF)
                nrMeasurements[message.sim]?.clear()
                nrSecondaries[message.sim]?.clear()
                nrCells.remove(message.sim)
                nrOwnBands.remove(message.sim)
            }
            else -> {
                nr.find("reconfigurationWithSync")?.let {
                    out += nrSync(FactKind.NR_CELL, it, message.sim)
                    pattern(message.sim, it, out)
                }
                link(nr = true, nr.find("spCellConfigDedicated"), out)
            }
        }
        link(nr = false, own?.child("radioResourceConfigDedicated")?.child("physicalConfigDedicated"), out)
        // Uplink path of a split bearer between LTE and NR, and each leg's power limit.
        (tree.find("nr-RadioBearerConfig1-r15") ?: tree.find("nr-RadioBearerConfig2-r15"))?.let { uplinkPath(tree, out) }
        userPlane(tree.find("nr-RadioBearerConfig1-r15"), out)
        userPlane(tree.find("nr-RadioBearerConfig2-r15"), out)
        locationAsked(tree, out)
        // TTI bundling (each UL block sent four times): the network's remedy for a weak uplink.
        if (own?.child("radioResourceConfigDedicated")?.child("mac-MainConfig")?.find("ttiBundling")?.value == "true") out += MessageFact(FactKind.TTI_BUNDLING)
        changed(ltePower, message.sim, nr?.find("p-MaxEUTRA-r15")?.value)?.let { out += MessageFact(FactKind.POWER_LTE, it) }
        changed(nrPower, message.sim, nr?.find("p-NR-FR1")?.value)?.let { out += MessageFact(FactKind.POWER_NR, it) }
        // CA: released cells (by index, with the band remembered from when they were added), then added ones with their
        // bandwidth, 4×4 MIMO if set to four layers, and "UL" if they carry uplink too.
        val cells = lteCells.getOrPut(message.sim) { HashMap() }
        val released = (tree.find("sCellToReleaseList-r10")?.children.orEmpty() + tree.find("sCellToReleaseListExt-r13")?.children.orEmpty())
            .map { item -> item.value?.toIntOrNull()?.let { index -> cells.remove(index) } }
        val addedCells = ArrayList<NamedCell>()
        val added = (tree.find("sCellToAddModList-r10")?.children.orEmpty() + tree.find("sCellToAddModListExt-r13")?.children.orEmpty()).mapNotNull { item ->
            val identity = item.child("cellIdentification-r10") ?: item.child("cellIdentification-r13") ?: return@mapNotNull null
            val channel = (item.find("dl-CarrierFreq-v1090") ?: identity.child("dl-CarrierFreq-r10") ?: identity.child("dl-CarrierFreq-r13"))?.value?.toIntOrNull()
            addedCells += cellAt(Rat.LTE, channel, (identity.child("physCellId-r10") ?: identity.child("physCellId-r13"))?.value)
            val label = channel?.let(::lteLabel) ?: "LTE"
            (item.child("sCellIndex-r10") ?: item.child("sCellIndex-r13"))?.value?.toIntOrNull()?.let { cells[it] = label }
            val common = item.child("radioResourceConfigCommonSCell-r10")
            val more = listOfNotNull(
                common?.child("nonUL-Configuration-r10")?.child("dl-Bandwidth-r10")?.value?.let { LTE_WIDTHS[it] }?.let { "$it MHz" },
                "4×4".takeIf { item.find("maxLayersMIMO-r10")?.value == "fourLayers" },
                "UL".takeIf { common?.child("ul-Configuration-r10") != null },
            )
            "+" + label + if (more.isEmpty()) "" else " (${more.joinToString(", ")})"
        }
        aggregation(FactKind.CA, FactKind.CA_RELEASED, added, released, addedCells, out)
        nr?.let { nrAggregation(it, message.sim, out) }
        nr?.takeIf { it.child("release") == null }?.let { nrServing(it, message.sim, out) }
        // B1 on NR: the network is looking for a 5G cell to add.
        val reports = tree.find("reportConfigToAddModList")
        if (reports?.find("eventB1-NR-r15") != null) {
            val bands = MessageCarriers.all(message, tree).filter { it.rat == Rat.NR }.map { carrierLabel(it) }.distinct()
            // The B1 threshold if all configurations agree (38.133: value − 156 dBm).
            val levels = reports.children.mapNotNull { it.find("b1-ThresholdNR-r15")?.child("nr-RSRP-r15")?.value?.toIntOrNull() }.distinct()
            val from = levels.singleOrNull()?.takeIf { it > 0 }?.let { " ≥ ${it - 156} dBm".replace('-', '−') }.orEmpty()
            out += MessageFact(FactKind.LOOK_FOR_NR, bands.ifEmpty { listOf("NR") }.joinToString(" · ") + from)
        }
        // Other measurements: LTE's own, then the NR leg's (its reports also come over LTE).
        conditional(tree, out)
        if (tree.find("fullConfig-r9") != null) lteMeasurements[message.sim]?.clear()
        own?.child("measConfig")?.let { measuring(lteMeasurements.getOrPut(message.sim) { Measurements() }, it, skipLookingForNr = true, out) }
        // Located by its fixed path in the carried NR reconfiguration: a search would walk the whole tree.
        tree.find("nr-SecondaryCellGroupConfig-r15")?.let { carried -> (carried.child("criticalExtensions")?.child("rrcReconfiguration") ?: carried).child("measConfig") }
            ?.let { measuring(nrMeasurements.getOrPut(message.sim) { Measurements() }, it, skipLookingForNr = false, out) }
        drx(lteDrx, message.sim, own?.child("radioResourceConfigDedicated")?.child("mac-MainConfig")?.find("drx-Config"), out)
    }

    /** An LTE measurement report: serving cell level and reported neighbours. */
    private fun lteReport(message: L3Message, results: AsnNode, out: MutableList<MessageFact>) {
        val serving = results.child("measResultPCell") ?: results.child("measResultServCell")
        val level = serving?.child("rsrpResult")?.value?.toIntOrNull()?.let(::lteRsrp)
        val quality = serving?.child("rsrqResult")?.value?.toIntOrNull()?.let { decibels(it - 40) }
        val list = results.child("measResultNeighCells")?.children?.firstOrNull()
        val cells = list?.children.orEmpty()
        val neighbours = when {
            list == null -> emptyList()
            list.name.startsWith("measResultListEUTRA") -> cells.map { neighbour(Rat.LTE, it.child("physCellId")?.value, it.child("measResult")?.child("rsrpResult")?.value?.toIntOrNull()?.let(::lteDbm)) }
            list.name.startsWith("measResultNeighCellListNR") -> cells.map { neighbour(Rat.NR, it.child("pci-r15")?.value, it.child("measResultCell-r15")?.child("rsrpResult-r15")?.value?.toIntOrNull()?.let(::nrDbm)) }
            list.name.startsWith("measResultListUTRA") -> cells.map { item ->
                item.child("physCellId")?.children?.firstOrNull().let { code -> Neighbour("PSC ${code?.value ?: "?"}", Rat.WCDMA, code?.takeIf { it.name == "fdd" }?.value) }
            }
            list.name.startsWith("measResultListGERAN") -> cells.map { item ->
                val arfcn = item.child("carrierFreq")?.child("arfcn")?.value
                Neighbour("ARFCN ${arfcn ?: "?"}", Rat.GSM, item.child("physCellId")?.let(::stationCode)?.toString(), channel = arfcn?.toIntOrNull())
            }
            else -> cells.map { Neighbour("", Rat.LTE, null) }
        }
        // A neighbour's CGI read from its broadcast for the network (ANR).
        val identity = cells.firstOrNull()?.let { cell ->
            val global = cell.child("cgi-Info")?.child("cellGlobalId") ?: return@let null
            val pci = cell.child("physCellId")?.value
            globalCell(global)?.let { MessageFact(FactKind.MEAS_IDENTITY, "PCI $pci = $it", cells = listOfNotNull(globalNamed(global, pci = pci?.toIntOrNull()))) }
        }
        reported(lteMeasurements[message.sim], results.child("measId")?.value?.toIntOrNull(), level, quality, message.arfcn?.let(::lteLabel), neighbours, identity, out)
    }

    /** An NR measurement report (SA, or the NSA leg's carried over LTE). */
    private fun nrReport(sim: Int, results: AsnNode, out: MutableList<MessageFact>) {
        fun level(cell: AsnNode?, field: String) = cell?.child("measResult")?.child("cellResults")?.children?.firstOrNull()?.child(field)?.value?.toIntOrNull()
        val serving = results.child("measResultServingMOList")?.children?.firstOrNull()?.child("measResultServingCell")
        val list = results.child("measResultNeighCells")?.children?.firstOrNull()
        val neighbours = when {
            list == null -> emptyList()
            list.name.startsWith("measResultListNR") -> list.children.map { neighbour(Rat.NR, it.child("physCellId")?.value, level(it, "rsrp")?.let(::nrDbm)) }
            list.name.startsWith("measResultListEUTRA") -> list.children.map { neighbour(Rat.LTE, it.child("eutra-PhysCellId")?.value, it.child("measResult")?.child("rsrp")?.value?.toIntOrNull()?.let(::lteDbm)) }
            else -> list.children.map { Neighbour("", Rat.NR, null) }
        }
        reported(nrMeasurements[sim], results.child("measId")?.value?.toIntOrNull(), level(serving, "rsrp")?.let(::nrRsrp), level(serving, "rsrq")?.let { decibels(it - 87) }, null, neighbours, null, out)
    }

    /**
     * A report as the event it answers, if its configuration was seen: the serving level for A1/A2, the cells found for
     * A3–A6, B1, B2, on the measured carrier. [servingCarrier]: the carrier of the reported serving level, if known; a
     * measurement on another carrier doesn't show it.
     */
    private fun reported(
        state: Measurements?, id: Int?, level: String?, quality: String?, servingCarrier: String?, neighbours: List<Neighbour>, identity: MessageFact?,
        out: MutableList<MessageFact>,
    ) {
        val entry = id?.let { state?.ids?.get(it) }
        val trigger = entry?.let { state?.triggers?.get(it.second) }
        val carrier = entry?.let { state?.carriers?.get(it.first) }
        val named = neighbours.map { it.text }.filter { it.isNotEmpty() }
        val listed = named.take(2).joinToString(", ") + if (neighbours.size > 2) " +${neighbours.size - 2}" else ""
        val cells = neighbours.flatMap { cellAt(it.rat, it.channel ?: carrier?.channel, it.code, it.level) }
        val found = listOfNotNull(carrier?.label, listed.ifEmpty { null }).joinToString(" · ")
        val here = listOfNotNull(level, quality).joinToString(" · ")
        val elsewhere = carrier != null && servingCarrier != null && carrier.label != servingCarrier
        val its = listOfNotNull(carrier?.label, here.takeIf { !elsewhere && it.isNotEmpty() }).joinToString(" · ")
        val now = level ?: "?"
        out += when {
            identity != null -> identity
            trigger?.event == "A1" && its.isNotEmpty() -> MessageFact(FactKind.MEAS_A1, its)
            trigger?.event == "A2" && its.isNotEmpty() -> MessageFact(FactKind.MEAS_A2, its)
            named.isEmpty() -> MessageFact(FactKind.MEAS, listOfNotNull(trigger?.event, carrier?.label, here.ifEmpty { null }).joinToString(" · ").ifEmpty { return })
            trigger?.event == "A3" -> MessageFact(FactKind.MEAS_A3, found, now, cells = cells)
            trigger?.event == "A4" -> MessageFact(FactKind.MEAS_A4, found, cells = cells)
            trigger?.event == "A5" -> MessageFact(FactKind.MEAS_A5, found, now, cells = cells)
            trigger?.event == "A6" -> MessageFact(FactKind.MEAS_A6, found, cells = cells)
            trigger?.event == "B1" -> MessageFact(if (carrier?.nr == true) FactKind.MEAS_B1_NR else FactKind.MEAS_B1, found, cells = cells)
            trigger?.event == "B2" -> MessageFact(FactKind.MEAS_B2, found, now, cells = cells)
            // Periodic report regardless of levels: the carrier's strongest cells.
            trigger != null && trigger.event == null -> MessageFact(FactKind.MEAS_STRONGEST, found, cells = cells)
            else -> MessageFact(FactKind.MEAS, listOfNotNull(trigger?.event, here.ifEmpty { null }, found).joinToString(" · "), cells = cells)
        }
    }

    /**
     * Applies a measConfig to [state] and reports what it adds, grouped by event with carriers ("A2 B3 · A3 B3 · A5
     * B7/B20"), what it removes in the same form, and whether it turns gaps on or off. 36.331 and 38.331 use the same
     * list names.
     */
    private fun measuring(state: Measurements, config: AsnNode, skipLookingForNr: Boolean, out: MutableList<MessageFact>) {
        fun numbers(list: String) = config.child(list)?.children.orEmpty().mapNotNull { it.value?.toIntOrNull() }
        // Removed measurements, named while still known: removed directly, or with their object or report
        // configuration. One set up before the log began has no name.
        val gone = LinkedHashSet(numbers("measIdToRemoveList"))
        val objectsGone = numbers("measObjectToRemoveList").toSet()
        val triggersGone = numbers("reportConfigToRemoveList").toSet()
        state.ids.forEach { (id, entry) -> if (entry.first in objectsGone || entry.second in triggersGone) gone += id }
        val stopped = LinkedHashSet<Pair<String, String?>>()
        for (id in gone) {
            val entry = state.ids[id] ?: continue
            val trigger = state.triggers[entry.second] ?: continue
            stopped += (trigger.event ?: if (trigger.identity) "CGI" else continue) to state.carriers[entry.first]?.label
        }
        val unnamed = stopped.isEmpty() && (gone.isNotEmpty() || objectsGone.isNotEmpty() || triggersGone.isNotEmpty())
        numbers("measIdToRemoveList").forEach { state.ids.remove(it) }
        // Removing an object or report configuration also removes its measurements.
        numbers("measObjectToRemoveList").forEach { gone ->
            state.carriers.remove(gone)
            state.ids.values.removeAll { it.first == gone }
        }
        numbers("reportConfigToRemoveList").forEach { gone ->
            state.triggers.remove(gone)
            state.ids.values.removeAll { it.second == gone }
        }
        for (item in config.child("measObjectToAddModList")?.children.orEmpty()) {
            val id = item.child("measObjectId")?.value?.toIntOrNull() ?: continue
            val carrier = item.child("measObject")?.children?.firstOrNull()?.let(::measuredCarrier)
            if (carrier != null) state.carriers[id] = carrier else state.carriers.remove(id)
        }
        for (item in config.child("reportConfigToAddModList")?.children.orEmpty()) {
            val id = item.child("reportConfigId")?.value?.toIntOrNull() ?: continue
            // "eventA3", "eventA6-r10", "eventB1-NR-r15": the trigger's chosen event.
            val event = item.find("eventId")?.children?.firstOrNull()?.name?.removePrefix("event")?.substringBefore('-')
            state.triggers[id] = Trigger(event, identity = item.find("purpose")?.value == "reportCGI" || item.find("reportCGI") != null)
        }
        val asked = LinkedHashSet<Pair<String, String?>>()
        val again = HashSet<Pair<String, String?>>()
        for (item in config.child("measIdToAddModList")?.children.orEmpty()) {
            val id = item.child("measId")?.value?.toIntOrNull() ?: continue
            val carrierId = item.child("measObjectId")?.value?.toIntOrNull() ?: continue
            val triggerId = item.child("reportConfigId")?.value?.toIntOrNull() ?: continue
            state.ids[id] = carrierId to triggerId
            val trigger = state.triggers[triggerId] ?: continue
            val carrier = state.carriers[carrierId]
            val named = (trigger.event ?: if (trigger.identity) "CGI" else continue) to carrier?.label
            again += named
            // An NR B1 is already reported as LOOK_FOR_NR; a periodic strongest-cells report is not an event.
            if (skipLookingForNr && trigger.event == "B1" && carrier?.nr == true) continue
            asked += named
        }
        // Grouped by event with carriers: "A2 B3 · A3 B3 · A5 B7/B20".
        fun listed(pairs: Collection<Pair<String, String?>>) = pairs.groupBy({ it.first }, { it.second }).entries.sortedBy { it.key }
            .joinToString(" · ") { (event, carriers) -> carriers.filterNotNull().distinct().let { if (it.isEmpty()) event else "$event ${it.joinToString("/")}" } }
        // Removed and re-added in the same message is a renumbering, not a stop.
        (stopped - again).takeIf { it.isNotEmpty() }?.let { out += MessageFact(FactKind.MEASURES_OFF, listed(it)) }
        if (unnamed && again.isEmpty()) out += MessageFact(FactKind.MEASURES_OFF_ANY)
        if (asked.isNotEmpty()) out += MessageFact(FactKind.MEASURES, listed(asked))
        // Gaps: LTE has setup/release directly; NR has one per UE or one per frequency range.
        val gap = config.child("measGapConfig")?.children?.firstOrNull()?.let { if (it.name == "setup" || it.name == "release") it else it.children.firstOrNull() }
        when (gap?.name) {
            "setup" -> {
                val period = gap.child("mgrp")?.value?.removePrefix("ms") ?: when (gap.child("gapOffset")?.children?.firstOrNull()?.name) {
                    "gp0" -> "40"
                    "gp1" -> "80"
                    else -> ""
                }
                if (state.gaps != period) out += if (period.isEmpty()) MessageFact(FactKind.GAPS_ON_ANY) else MessageFact(FactKind.GAPS_ON, period)
                state.gaps = period
            }
            "release" -> {
                if (state.gaps != null) out += MessageFact(FactKind.GAPS_OFF)
                state.gaps = null
            }
        }
    }

    /** Carrier of a measurement object: LTE and NR by band, older RATs by name. */
    private fun measuredCarrier(kind: AsnNode): Carrier? = when {
        kind.name.startsWith("measObjectEUTRA") -> kind.child("carrierFreq")?.value?.toIntOrNull()?.let { Carrier(lteLabel(it), nr = false, it) }
        kind.name.startsWith("measObjectNR") -> (kind.child("carrierFreq-r15") ?: kind.child("ssbFrequency") ?: kind.child("refFreqCSI-RS"))?.value?.toLongOrNull()
            ?.let {
                // A CSI-RS reference is no SSB, which cells are known by.
                val ssb = kind.child("carrierFreq-r15") != null || kind.child("ssbFrequency") != null
                Carrier(nrLabel(it, (kind.child("freqBandIndicatorNR") ?: kind.child("bandNR-r15")?.children?.firstOrNull())?.value?.toIntOrNull()), nr = true, if (ssb) it.toInt() else -1)
            }
        kind.name.startsWith("measObjectUTRA") -> Carrier("3G", nr = false, kind.child("carrierFreq")?.value?.toIntOrNull() ?: -1)
        kind.name.startsWith("measObjectGERAN") -> Carrier("2G", nr = false)
        kind.name.startsWith("measObjectCDMA2000") -> Carrier("CDMA", nr = false)
        else -> null
    }

    /** Stored failure reports the phone hands over on request: RLF, failed handover or connection, random access. */
    private fun lteInformation(tree: AsnNode, out: MutableList<MessageFact>) {
        tree.find("rlf-Report-r9")?.let { report ->
            val failed = report.child("failedPCellId-r10")
            val global = failed?.child("cellGlobalId-r10")
            val local = failed?.child("pci-arfcn-r10")
            val pci = local?.child("physCellId-r10")?.value
            val channel = local?.child("carrierFreq-r10")?.value?.toIntOrNull()
            val cell = global?.let(::globalCell) ?: local?.let { listOfNotNull(channel?.let(::lteLabel), pci?.let { "PCI $it" }).joinToString(" ") }
            val level = report.child("measResultLastServCell-r9")?.child("rsrpResult-r9")?.value?.toIntOrNull()?.let(::lteRsrp)
            val text = listOfNotNull(report.find("rlf-Cause-r11")?.value?.let(::failureToken), cell, level).joinToString(" · ").ifEmpty { "RLF" }
            out += MessageFact(
                if (report.child("connectionFailureType-r10")?.value == "hof") FactKind.REPORT_HANDOVER_FAILED else FactKind.REPORT_DROP, text,
                cells = global?.let { listOfNotNull(globalNamed(it)) } ?: cellAt(Rat.LTE, channel, pci),
            )
        }
        tree.find("rach-Report-r9")?.let { report ->
            val sent = report.children.firstOrNull { it.name.startsWith("numberOfPreamblesSent") }?.value ?: return@let
            val contention = report.children.firstOrNull { it.name.startsWith("contentionDetected") }?.value == "true"
            out += MessageFact(if (contention) FactKind.REPORT_RACH_CONTENTION else FactKind.REPORT_RACH, sent)
        }
        tree.find("connEstFailReport-r11")?.let { report ->
            val level = report.child("measResultFailedCell-r11")?.child("rsrpResult-r11")?.value?.toIntOrNull()?.let(::lteRsrp)
            val global = report.child("failedCellId-r11")
            out += MessageFact(
                FactKind.REPORT_CONNECT_FAILED, listOfNotNull(global?.let(::globalCell), level).joinToString(" · ").ifEmpty { "?" },
                cells = listOfNotNull(global?.let { globalNamed(it) }),
            )
        }
    }

    /** An LTE paging: SI change, public warning, and whether a record is for this phone. */
    private fun ltePaging(sim: Int, tree: AsnNode, out: MutableList<MessageFact>) {
        // Logs hold tens of thousands of pagings, so the few fields are read by fixed path.
        val paging = tree.find("paging") ?: return
        if (paging.child("systemInfoModification") != null) out += MessageFact(FactKind.SYSTEM_INFO_CHANGES)
        if (paging.child("etws-Indication") != null) out += MessageFact(FactKind.PUBLIC_WARNING, "ETWS")
        if (paging.child("nonCriticalExtension")?.find("cmas-Indication-r9") != null) out += MessageFact(FactKind.PUBLIC_WARNING, "CMAS")
        val records = paging.child("pagingRecordList")?.children ?: return
        val own = lteIdentity[sim]
        var mine: AsnNode? = null
        var permanent = false
        for (record in records) {
            val identity = record.child("ue-Identity")?.children?.firstOrNull() ?: continue
            if (identity.name == "imsi") permanent = true
            if (own != null && mine == null && identity.name == "s-TMSI" && identity.child("m-TMSI")?.value == own.second && identity.child("mmec")?.value == own.first) mine = record
        }
        if (mine != null) out += MessageFact(if (mine.child("cn-Domain")?.value == "cs") FactKind.PAGED_CS else FactKind.PAGED)
        // Paging by IMSI: the network lost the temporary identity, and the IMSI is exposed to any listener.
        if (permanent) out += MessageFact(FactKind.PAGING_IMSI)
    }

    /** An NR paging: whether a record carries this phone's 5G-S-TMSI, or as the modem's own event says. */
    private fun nrPaging(sim: Int, tree: AsnNode, out: MutableList<MessageFact>) {
        tree.child("pagingRecordMatch")?.let { match ->
            if (match.value == MtkSignal.PAGING_MATCHED) out += MessageFact(FactKind.PAGED)
            return
        }
        val whole = nrIdentity[sim]
        val part = nrIdentityPart[sim]
        if (whole == null && part == null) return
        val paged = tree.find("pagingRecordList")?.children.orEmpty().any { record ->
            val identity = record.child("ue-Identity")?.child("ng-5G-S-TMSI")?.value?.let(ReadableTree::bits)?.takeIf { it.second == 48 }?.first ?: return@any false
            identity == whole || (part != null && (identity and PART_MASK) == part)
        }
        if (paged) out += MessageFact(FactKind.PAGED)
    }

    /**
     * What a capability enquiry requests: RATs, bands of interest and max carriers, and other inclusions or omissions:
     * UL Tx switching (38.331 uplinkTxSwitchRequest-r16, in the NR filter carried by both an NR enquiry and LTE's
     * requestedCapabilityCommon-r15), SRS carrier switching time, NR-DC, EN-DC only or none, and segmentation.
     */
    private fun capabilityAsked(tree: AsnNode, out: MutableList<MessageFact>) {
        val lte = java.util.TreeSet<Int>()
        val nr = java.util.TreeSet<Int>()
        val kinds = LinkedHashSet<String>()
        var down = 0
        var up = 0
        val asked = HashSet<String>()
        fun kind(type: String?) = when (type) {
            "eutra" -> "LTE"
            "nr" -> "5G"
            "eutra-nr" -> "EN-DC"
            "utra", "utra-fdd" -> "3G"
            "geran-cs", "geran-ps" -> "2G"
            else -> null
        }?.let(kinds::add)
        tree.walk { node ->
            when (node.name) {
                "bandEUTRA" -> node.value?.toIntOrNull()?.let(lte::add)
                "bandNR" -> node.value?.toIntOrNull()?.let(nr::add)
                "requestedFrequencyBands-r11" -> node.children.forEach { it.value?.toIntOrNull()?.let(lte::add) }
                "rat-Type" -> kind(node.value)
                // LTE's enquiry lists the RATs as a sequence.
                "ue-CapabilityRequest" -> node.children.forEach { kind(it.value) }
                "maxCarriersRequestedDL", "requestedMaxCCsDL-r13" -> node.value?.toIntOrNull()?.let { down = maxOf(down, it) }
                "maxCarriersRequestedUL", "requestedMaxCCsUL-r13" -> node.value?.toIntOrNull()?.let { up = maxOf(up, it) }
                "uplinkTxSwitchRequest-r16", "srs-SwitchingTimeRequest", "includeNR-DC", "eutra-nr-only", "eutra-nr-only-r15", "omitEN-DC" ->
                    if (node.value == "true") asked += node.name
                "rrc-SegAllowed-r16" -> asked += node.name
            }
            true
        }
        if (kinds.isNotEmpty()) out += MessageFact(FactKind.CAPS_ASKED, kinds.joinToString(" · "))
        val bands = listOfNotNull(lte.takeIf { it.isNotEmpty() }?.joinToString(" ") { "B$it" }, nr.takeIf { it.isNotEmpty() }?.joinToString(" ") { "n$it" })
        if (bands.isNotEmpty()) out += MessageFact(FactKind.BANDS_ASKED, bands.joinToString(" · "))
        if (down > 0) out += if (up > 0) MessageFact(FactKind.CARRIERS_ASKED, down.toString(), up.toString()) else MessageFact(FactKind.CARRIERS_ASKED_DOWN, down.toString())
        if ("uplinkTxSwitchRequest-r16" in asked) out += MessageFact(FactKind.UL_TX_SWITCH_ASKED)
        if ("srs-SwitchingTimeRequest" in asked) out += MessageFact(FactKind.SRS_TIME_ASKED)
        if ("includeNR-DC" in asked) out += MessageFact(FactKind.NR_DC_ASKED)
        if ("eutra-nr-only" in asked || "eutra-nr-only-r15" in asked) out += MessageFact(FactKind.ENDC_ONLY_ASKED)
        if ("omitEN-DC" in asked) out += MessageFact(FactKind.ENDC_OMITTED)
        if ("rrc-SegAllowed-r16" in asked) out += MessageFact(FactKind.SEGMENTS_ALLOWED)
    }

    /**
     * One-line summary of UE Capability Information per RAT: LTE with DL/UL category (highest across release fields),
     * NR with its release and high-power bands (power class 2, 1.5), EN-DC by name; "↓1024QAM" after LTE or NR where
     * some band has it (LTE dl-1024QAM-r15, NR pdsch-1024QAM-FR1-r17 or its two-layer form).
     */
    private fun capabilitySent(tree: AsnNode, out: MutableList<MessageFact>) {
        val parts = ArrayList<String>()
        for (item in tree.find("ue-CapabilityRAT-ContainerList")?.children.orEmpty()) {
            val body = item.child("ue-CapabilityRAT-Container") ?: item.child("ueCapabilityRAT-Container")
            when (item.child("rat-Type")?.value) {
                "eutra" -> {
                    fun most(names: List<String>) = names.mapNotNull { body?.find(it)?.value?.filter(Char::isDigit)?.toIntOrNull() }.maxOrNull()
                    val down = most(CATEGORY_DOWN)
                    val up = most(CATEGORY_UP)
                    val qam = if (body?.find("dl-1024QAM-r15") != null) " ↓1024QAM" else ""
                    parts += (if (down != null) "LTE Cat $down" + (up?.let { "/$it" } ?: "") else "LTE") + qam
                }
                "nr" -> {
                    val bands = body?.find("supportedBandListNR")?.children.orEmpty()
                    val qam = if (bands.any { it.child("pdsch-1024QAM-FR1-r17") != null || it.child("pdsch-1024QAM-2MIMO-FR1-r17") != null }) " ↓1024QAM" else ""
                    parts += "5G" + (body?.find("accessStratumRelease")?.value?.removePrefix("rel")?.toIntOrNull()?.let { " Rel-$it" } ?: "") + qam
                    fun powered(field: String, value: String) = bands.filter { it.child(field)?.value == value }.mapNotNull { it.child("bandNR")?.value }.distinct()
                    powered("ue-PowerClass", "pc2").takeIf { it.isNotEmpty() }?.let { list -> parts += "PC2 " + list.joinToString("/") { "n$it" } }
                    powered("ue-PowerClass-v1610", "pc1dot5").takeIf { it.isNotEmpty() }?.let { list -> parts += "PC1.5 " + list.joinToString("/") { "n$it" } }
                }
                "eutra-nr" -> parts += "EN-DC"
                // Older RATs are only named.
                "utra", "utra-fdd" -> parts += "3G"
                "geran-cs", "geran-ps" -> parts += "2G"
            }
        }
        if (parts.isNotEmpty()) out += MessageFact(FactKind.CAPS_SENT, parts.distinct().joinToString(" · "))
    }

    /** Failure reports the network requests (36.331 and 38.331 UEInformationRequest), each a field set to true. */
    private fun informationAsked(tree: AsnNode, out: MutableList<MessageFact>) {
        fun asked(vararg fields: String) = fields.any { tree.find(it)?.value == "true" }
        if (asked("rach-ReportReq-r9", "ra-ReportReq-r16")) out += MessageFact(FactKind.REPORT_ASKED_RACH)
        if (asked("rlf-ReportReq-r9", "rlf-ReportReq-r16")) out += MessageFact(FactKind.REPORT_ASKED_DROP)
        if (asked("connEstFailReportReq-r11", "connEstFailReportReq-r16")) out += MessageFact(FactKind.REPORT_ASKED_CONNECT)
        if (asked("logMeasReportReq-r10", "logMeasReportReq-r16")) out += MessageFact(FactKind.REPORT_ASKED_LOGGED)
        // Mobility history: recent cells and time spent in each.
        if (asked("mobilityHistoryReportReq-r12", "mobilityHistoryReportReq-r16")) out += MessageFact(FactKind.REPORT_ASKED_HISTORY)
    }

    /**
     * Stored reports the phone announces when completing a setup or reconfiguration: RLF, connection failure, or
     * logged measurements.
     */
    private fun kept(tree: AsnNode, out: MutableList<MessageFact>) {
        fun has(vararg fields: String) = fields.any { tree.find(it)?.value == "true" }
        if (has("rlf-InfoAvailable-r10", "rlf-InfoAvailable-r9", "rlf-InfoAvailable-r13", "rlf-InfoAvailable-r16")) out += MessageFact(FactKind.REPORT_WAITING_DROP)
        if (has("connEstFailInfoAvailable-r11", "connEstFailInfoAvailable-r13", "connEstFailInfoAvailable-r16")) out += MessageFact(FactKind.REPORT_WAITING_CONNECT)
        if (has("logMeasAvailable-r10", "logMeasAvailable-r13", "logMeasAvailable-r16")) out += MessageFact(FactKind.REPORT_WAITING_LOGGED)
    }

    /** Uplink leg of a split bearer (38.323 primaryPath), and the data threshold above which both legs are used. */
    private fun uplinkPath(tree: AsnNode, out: MutableList<MessageFact>) {
        val split = tree.find("moreThanOneRLC") ?: return
        when (split.child("primaryPath")?.child("cellGroup")?.value) {
            "0" -> out += MessageFact(FactKind.UPLINK_LTE)
            "1" -> out += MessageFact(FactKind.UPLINK_NR)
        }
        when (val threshold = split.child("ul-DataSplitThreshold")?.value) {
            null, "infinity" -> Unit
            "b0" -> out += MessageFact(FactKind.UPLINK_BOTH)
            else -> threshold.removePrefix("b").toIntOrNull()?.let { out += MessageFact(FactKind.UPLINK_SPLIT, it.toString()) }
        }
    }

    /** DRX set by a reconfiguration, reported when it changes: cycle and inactivity timer. */
    private fun drx(known: HashMap<Int, String>, sim: Int, config: AsnNode?, out: MutableList<MessageFact>) {
        val setting = config?.children?.firstOrNull() ?: return
        val now = when (setting.name) {
            "release" -> ""
            "setup" -> {
                val cycle = (setting.child("longDRX-CycleStartOffset") ?: setting.child("drx-LongCycleStartOffset"))?.children?.firstOrNull()?.name ?: return
                val awake = setting.child("drx-InactivityTimer")?.value ?: return
                "${cycle.filter(Char::isDigit)}/${awake.substringBefore('-').filter(Char::isDigit)}"
            }
            else -> return
        }
        val before = known.put(sim, now)
        if (before == now || (before == null && now.isEmpty())) return
        out += if (now.isEmpty()) MessageFact(FactKind.DRX_OFF) else MessageFact(FactKind.DRX_ON, now.substringBefore('/'), now.substringAfter('/'))
    }

    /** [value] if it differs from what [known] holds for the SIM, which is then updated. */
    private fun changed(known: HashMap<Int, String>, sim: Int, value: String?): String? = value?.takeIf { known.put(sim, it) != it }

    // ── NR RRC ──────────────────────────────────────────────────────────

    private fun nrRrc(message: L3Message, tree: AsnNode, out: MutableList<MessageFact>) {
        when (message.name) {
            // cellBarred in the MIB blocks camping (SA), but EN-DC can still add the cell: an NSA-only cell.
            "MIB" -> if (tree.find("cellBarred")?.value == "barred") out += MessageFact(FactKind.SA_BARRED)
            "SIB1" -> nrSib1(message, tree, out)
            "System Information", "SIB2", "SIB4", "SIB5" -> {
                // Qualcomm also logs each SIB of a System Information separately; the tree is then the SIB itself.
                fun sib(number: Int) = tree.find("sib$number") ?: tree.takeIf { message.name == "SIB$number" }
                sib(2)?.child("cellReselectionServingFreqInfo")?.let { serving ->
                    priority(serving, "cellReselectionPriority")?.let { out += MessageFact(FactKind.OWN_PRIORITY, if (it % 1.0 == 0.0) it.toInt().toString() else it.toString()) }
                }
                // A channel in nested bands is listed under each (n77 and n78): every band at the carrier's priority.
                sib(4)?.find("interFreqCarrierFreqList")?.children?.takeIf { it.isNotEmpty() }?.let { list ->
                    out += MessageFact(FactKind.NR_CARRIERS, ordered(list.flatMap { item ->
                        val channel = item.child("dl-CarrierFreq")?.value?.toLongOrNull() ?: return@flatMap emptyList()
                        val bands = item.child("frequencyBandList")?.children.orEmpty().mapNotNull(::bandOf)
                        val rank = priority(item, "cellReselectionPriority")
                        bands.map { "n$it" }.ifEmpty { listOf(nrLabel(channel)) }.map { it to rank }
                    }))
                }
                sib(5)?.find("carrierFreqListEUTRA")?.children?.takeIf { it.isNotEmpty() }?.let { list ->
                    out += MessageFact(FactKind.LTE_CARRIERS, ordered(list.mapNotNull { item ->
                        val channel = item.child("carrierFreq")?.value?.toIntOrNull() ?: return@mapNotNull null
                        lteLabel(channel) to priority(item, "cellReselectionPriority")
                    }))
                }
            }
            "RRC Setup Request" -> {
                nrMeasurements[message.sim]?.clear()
                nrSecondaries[message.sim]?.clear()
                nrCells.remove(message.sim)
                nrOwnBands.remove(message.sim)
                nrDrx[message.sim] = ""
                // The 39 bits of 5G-S-TMSI the phone identifies with, enough to match its pagings.
                tree.find("ng-5G-S-TMSI-Part1")?.value?.let(ReadableTree::bits)?.takeIf { it.second == 39 }?.let { nrIdentityPart[message.sim] = it.first }
                tree.find("establishmentCause")?.value?.let { cause(it, out) }
            }
            "Measurement Report" -> tree.find("measResults")?.let { nrReport(message.sim, it, out) }
            "Paging" -> nrPaging(message.sim, tree, out)
            "UE Capability Enquiry" -> capabilityAsked(tree, out)
            "UE Capability Information" -> capabilitySent(tree, out)
            "UE Information Request" -> informationAsked(tree, out)
            "RRC Setup Complete", "RRC Reconfiguration Complete", "RRC Reconfiguration Complete (PDU)", "RRC Reestablishment Complete", "RRC Resume Complete" -> kept(tree, out)
            "Radio Bearer Config (PDU)" -> {
                uplinkPath(tree, out)
                userPlane(tree, out)
            }
            "UE Information Response" -> nrInformation(tree, out)
            "UE Assistance Information" -> assistance(tree, out)
            "Failure Information" -> tree.find("failureType")?.value?.let { out += MessageFact(FactKind.LINK_LOST, failureToken(it)) }
            "RRC Resume Request", "RRC Resume Request 1" -> tree.find("resumeCause")?.value?.let { cause(it, out) }
            "RRC Reject" -> out += tree.find("waitTime")?.value?.let { MessageFact(FactKind.REJECTED_WAIT, it) } ?: MessageFact(FactKind.REJECTED)
            "RRC Reestablishment Request" -> tree.find("reestablishmentCause")?.value?.let { drop(it, out) }
            "Security Mode Command" -> security(RRC, tree.find("cipheringAlgorithm")?.value, tree.find("integrityProtAlgorithm")?.value, out)
            "RRC Release" -> nrRelease(tree, out)
            // SA's initial cell configuration: the link as the connection starts.
            "RRC Setup" -> {
                link(nr = true, tree.find("spCellConfigDedicated"), out)
                nrServing(tree, message.sim, out)
            }
            "RRC Reconfiguration", "RRC Reconfiguration (PDU)" -> nrReconfiguration(tree, message.sim, out)
            "SCG Failure Information" -> tree.find("failureType")?.value?.let { scgFailure(it, out) }
            "MCG Failure Information" -> tree.find("failureType")?.value?.let { out += MessageFact(FactKind.LINK_LOST, failureToken(it)) }
            "Mobility From NR Command" -> {
                if (tree.find("voiceFallbackIndication-r16") != null) out += MessageFact(FactKind.EPS_FALLBACK)
                // The carried LTE reconfiguration names the cell; without it, only the RAT.
                val mobility = tree.find("mobilityControlInfo")
                val channel = mobility?.let(::lteTarget)
                val pci = mobility?.child("targetPhysCellId")?.value
                val target = if (mobility != null) {
                    listOfNotNull(channel?.let(::lteLabel) ?: "LTE", pci?.let { "PCI $it" }).joinToString(" · ")
                } else {
                    when (tree.find("targetRAT-Type")?.value) {
                        "eutra" -> "LTE"
                        "utra-fdd-r16" -> "3G"
                        else -> null
                    }
                }
                target?.let { out += MessageFact(FactKind.HANDOVER, it, cells = cellAt(Rat.LTE, channel, pci)) }
            }
        }
    }

    private fun nrSib1(message: L3Message, tree: AsnNode, out: MutableList<MessageFact>) {
        val sib1 = tree.find("sib1") ?: tree
        val access = sib1.find("cellAccessRelatedInfo")
        val infos = access?.child("plmn-IdentityInfoList")?.children.orEmpty()
        val networks = plmnList(infos.flatMap { it.child("plmn-IdentityList")?.children.orEmpty() }).distinct()
        val first = infos.firstOrNull()
        val tac = first?.child("trackingAreaCode")?.value?.let(ReadableTree::bits)?.first
        val downlink = sib1.find("frequencyInfoDL-SIB") ?: sib1.find("frequencyInfoDL")
        val band = downlink?.child("frequencyBandList")?.children?.firstOrNull()?.let { bandOf(it) }
        val width = downlink?.child("scs-SpecificCarrierList")?.children?.firstOrNull()?.let { widthMhz(band, it) }
        // Cell ID: split into gNB and cell if the cell gives its gNB ID length (Rel-17), else whole.
        val nci = first?.child("cellIdentity")?.value?.let(ReadableTree::bits)?.takeIf { it.second == 36 }?.first
        val gnbBits = first?.child("gNB-ID-Length-r17")?.value?.toIntOrNull()?.takeIf { it in 22..32 }
        val identity = nci?.let { if (gnbBits != null) "gNB ${it ushr (36 - gnbBits)}/${it and ((1L shl (36 - gnbBits)) - 1)}" else "NCI $it" }
        cell(
            listOfNotNull(networks.firstOrNull(), band?.let { "n$it" }, identity, width?.let { "$it MHz" }, tac?.let { "TAC $it" }), out,
            nci?.let { NamedCell(Rat.NR, message.arfcn ?: -1, message.pci ?: -1, it, tac?.toInt() ?: -1, networkOf(networks.firstOrNull()), band ?: -1, networks = networksOf(networks)) },
        )
        if (networks.size > 1) out += MessageFact(FactKind.SHARED_NETWORK, networks.joinToString(", "))
        if (infos.any { it.child("cellReservedForOperatorUse")?.value == "reserved" }) out += MessageFact(FactKind.OPERATOR_ONLY)
        tddPattern(sib1)?.let { out += MessageFact(FactKind.TDD_PATTERN, it) }
        sib1.find("ss-PBCH-BlockPower")?.value?.let { out += MessageFact(FactKind.REFERENCE_POWER, it) }
        if (sib1.find("redCap-ConfigCommon-r17") != null) out += MessageFact(FactKind.REDCAP)
        sharedWithLte(sib1)?.let { out += MessageFact(FactKind.NR_DSS, it) }
        camping(sib1.find("cellSelectionInfo")?.child("q-RxLevMin")?.value, sib1.find("frequencyInfoUL")?.child("p-Max")?.value, out)
        // Unified access control: the lowest pass rate of any access category.
        sib1.find("uac-BarringInfo")?.find("uac-BarringInfoSetList")?.children
            ?.mapNotNull { it.child("uac-BarringFactor")?.value?.removePrefix("p")?.toIntOrNull() }?.minOrNull()
            ?.let { out += MessageFact(FactKind.BARRING_ACCESS, it.toString()) }
        imsEmergency(sib1, "ims-EmergencySupport", "eCallOverIMS-Support", out)
    }

    private fun nrRelease(tree: AsnNode, out: MutableList<MessageFact>) {
        tree.find("redirectedCarrierInfo")?.children?.firstOrNull()?.let { choice ->
            val target = when (choice.name) {
                "nr" -> choice.child("carrierFreq")?.value?.toLongOrNull()?.let { nrCarrier(it) }
                "eutra" -> choice.child("eutraFrequency")?.value?.toIntOrNull()?.let { lteCarrier(it) }
                else -> null
            }
            target?.let { out += MessageFact(FactKind.REDIRECT, it) }
        }
        tree.find("cellReselectionPriorities")?.let { lists ->
            val priorities = ArrayList<Pair<String, Double?>>()
            lists.child("freqPriorityListNR")?.children?.forEach { item ->
                val channel = item.child("carrierFreq")?.value?.toLongOrNull() ?: return@forEach
                priorities += nrLabel(channel) to priority(item, "cellReselectionPriority")
            }
            lists.child("freqPriorityListEUTRA")?.children?.forEach { item ->
                val channel = item.child("carrierFreq")?.value?.toIntOrNull() ?: return@forEach
                priorities += lteLabel(channel) to priority(item, "cellReselectionPriority")
            }
            if (priorities.isNotEmpty()) {
                out += MessageFact(FactKind.PRIORITIES, ordered(priorities))
                lists.child("t320")?.value?.filter(Char::isDigit)?.takeIf { it.isNotEmpty() }?.let { out += MessageFact(FactKind.PRIORITIES_FOR, it) }
            }
        }
        if (tree.find("suspendConfig") != null) out += MessageFact(FactKind.INACTIVE)
        if (tree.find("voiceFallbackIndication-r16") != null) out += MessageFact(FactKind.EPS_FALLBACK)
        deprioritised(tree.find("deprioritisationReq"), out)
        if (tree.find("measIdleConfig-r16")?.child("setup") != null) out += MessageFact(FactKind.IDLE_MEASUREMENTS)
    }

    /** A carrier or whole RAT deprioritised for a while (network load). */
    private fun deprioritised(request: AsnNode?, out: MutableList<MessageFact>) {
        request ?: return
        val minutes = request.children.firstOrNull { it.name.startsWith("deprioritisationTimer") }?.value?.filter(Char::isDigit).orEmpty().ifEmpty { "?" }
        val whole = request.children.firstOrNull { it.name.startsWith("deprioritisationType") }?.value != "frequency"
        out += MessageFact(if (whole) FactKind.DEPRIORITISED_ALL else FactKind.DEPRIORITISED_CARRIER, minutes)
    }

    /** UEAssistanceInformation (36.331, 38.331): overheating, power saving preferences, or a release request. */
    private fun assistance(tree: AsnNode, out: MutableList<MessageFact>) {
        var hot = false
        var saving = tree.find("powerPrefIndication-r11")?.value == "lowPowerConsumption"
        var release = false
        var interference = false
        tree.walk { node ->
            when {
                node.name.startsWith("overheatingAssistance") -> hot = true
                node.name.startsWith("releasePreference") -> release = true
                node.name.startsWith("idc-Assistance") -> interference = true
                node.name.startsWith("drx-Preference") || node.name.startsWith("maxBW-Preference") || node.name.startsWith("maxCC-Preference") ||
                    node.name.startsWith("maxMIMO-LayerPreference") || node.name.startsWith("minSchedulingOffsetPreference") -> saving = true
                else -> return@walk true
            }
            false
        }
        if (hot) out += MessageFact(FactKind.OVERHEATING)
        if (saving) out += MessageFact(FactKind.POWER_SAVING)
        if (release) out += MessageFact(FactKind.RELEASE_ASKED)
        if (interference) out += MessageFact(FactKind.COEXISTENCE)
    }

    /**
     * Conditional handover (Rel-16), executed by the phone once a cell meets its condition: the number of candidates.
     */
    private fun conditional(tree: AsnNode, out: MutableList<MessageFact>) {
        val cells = tree.find("conditionalReconfiguration-r16")?.children?.firstOrNull { it.name.contains("ToAddModList") }?.children?.size ?: return
        if (cells > 0) out += MessageFact(FactKind.CONDITIONAL_HANDOVER, cells.toString())
    }

    /** An NR reconfiguration: SA (master cell group) or the NSA leg (secondary cell group). */
    private fun nrReconfiguration(tree: AsnNode, sim: Int, out: MutableList<MessageFact>) {
        tree.find("masterCellGroup")?.find("reconfigurationWithSync")?.let { out += nrSync(FactKind.HANDOVER, it, sim) }
        tree.find("secondaryCellGroup")?.find("reconfigurationWithSync")?.let { out += nrSync(FactKind.NR_CELL, it, sim) }
        tree.find("reconfigurationWithSync")?.let { pattern(sim, it, out) }
        conditional(tree, out)
        link(nr = true, tree.find("spCellConfigDedicated"), out)
        // A bare CellGroupConfig (unnamed in the log) carries its sync at the top level.
        if (tree.find("masterCellGroup") == null && tree.find("secondaryCellGroup") == null) {
            tree.find("reconfigurationWithSync")?.let { out += nrSync(FactKind.NR_CELL, it, sim) }
        }
        nrAggregation(tree, sim, out)
        nrServing(tree, sim, out)
        userPlane(tree.find("radioBearerConfig"), out)
        locationAsked(tree, out)
        tree.find("measConfig")?.let { measuring(nrMeasurements.getOrPut(sim) { Measurements() }, it, skipLookingForNr = false, out) }
        val group = tree.find("masterCellGroup")
        drx(nrDrx, sim, group?.child("mac-CellGroupConfig")?.child("drx-Config"), out)
        changed(nrPower, sim, group?.child("physicalCellGroupConfig")?.child("p-NR-FR1")?.value)?.let { out += MessageFact(FactKind.POWER_NR, it) }
    }

    /** NR stored failure reports (38.331 UEInformationResponse-r16). */
    private fun nrInformation(tree: AsnNode, out: MutableList<MessageFact>) {
        tree.find("rlf-Report-r16")?.let { report ->
            val level = report.find("measResultLastServCell-r16")?.find("rsrp")?.value?.toIntOrNull()?.let(::nrRsrp)
            val text = listOfNotNull(report.find("rlf-Cause-r16")?.value?.let(::failureToken), level).joinToString(" · ").ifEmpty { "RLF" }
            out += MessageFact(if (report.find("connectionFailureType-r16")?.value == "hof") FactKind.REPORT_HANDOVER_FAILED else FactKind.REPORT_DROP, text)
        }
        tree.find("connEstFailReport-r16")?.let { report ->
            out += MessageFact(FactKind.REPORT_CONNECT_FAILED, report.find("measResultFailedCell-r16")?.find("rsrp")?.value?.toIntOrNull()?.let(::nrRsrp) ?: "?")
        }
    }

    // ── LTE NAS ─────────────────────────────────────────────────────────

    private fun lteNas(name: String, root: AsnNode, uplink: Boolean?, out: MutableList<MessageFact>) {
        if (root.children.any { it.name == "ciphered" }) return
        val body = root.child("message") ?: root
        fun value(field: String) = body.child(field)?.value
        when (name) {
            "Attach Request" -> {
                out += MessageFact(if (code(value("epsAttachType")) == 6) FactKind.CAUSE_EMERGENCY else FactKind.REGISTRATION)
                // Without a temporary identity the phone sends its IMSI, unprotected.
                if (body.child("epsMobileIdentity")?.child("type")?.value == "IMSI") out += MessageFact(FactKind.IMSI_SENT)
                usage(body, out)
                nrOffered(body, out)
            }
            "Attach Reject", "Tracking Area Update Reject", "Service Reject", "Security Mode Reject" -> value("emmCause")?.let { cause ->
                // EMM cause "ESM failure" defers to the nested ESM message's cause.
                val session = body.child("esmMessageContainer")?.child("esmCause")?.value?.takeIf { code(cause) == 19 }
                out += MessageFact(FactKind.REJECTED_BECAUSE, words(session ?: cause))
            }
            "Authentication Failure" -> value("emmCause")?.let { out += MessageFact(FactKind.AUTH_FAILED, words(it)) }
            "Detach Request" -> {
                val type = value("detachType").orEmpty()
                val cause = value("emmCause")?.let(::words)
                out += when {
                    uplink != false -> MessageFact(if ("switch off" in type) FactKind.SWITCH_OFF else FactKind.DEREGISTER)
                    code(type) == 1 -> MessageFact(FactKind.REREGISTER)
                    cause != null -> MessageFact(FactKind.DEREGISTERED_BECAUSE, cause)
                    else -> MessageFact(FactKind.DEREGISTERED_BY_NETWORK)
                }
            }
            "PDN Connectivity Reject", "PDN Disconnect Reject", "Bearer Resource Allocation Reject", "Bearer Resource Modification Reject",
            "Activate Default EPS Bearer Context Reject", "Activate Dedicated EPS Bearer Context Reject", "Modify EPS Bearer Context Reject",
            -> value("esmCause")?.let { out += MessageFact(FactKind.REJECTED_BECAUSE, words(it)) }
            "Deactivate EPS Bearer Context Request" -> value("esmCause")?.let { out += MessageFact(FactKind.BEARER_RELEASED, words(it)) }
            "Attach Accept", "Tracking Area Update Accept" -> {
                when (body.child("epsNetworkFeatureSupport")?.child("imsVoiceOverPs")?.value) {
                    "supported" -> out += MessageFact(FactKind.VOLTE)
                    "not supported" -> out += MessageFact(FactKind.NO_VOLTE)
                }
                when (body.child("epsNetworkFeatureSupport")?.child("emergencyBearerServices")?.value) {
                    "supported" -> out += MessageFact(FactKind.EMERGENCY_IMS)
                    "not supported" -> out += MessageFact(FactKind.NO_EMERGENCY_IMS)
                }
                // The subscription is barred from EN-DC: no NSA on this SIM, regardless of cell and phone.
                if (body.child("epsNetworkFeatureSupport")?.child("restrictDcnr")?.value == "restricted") out += MessageFact(FactKind.NSA_RESTRICTED)
                // Combined attach: CS was refused, or granted for SMS only.
                value("emmCause")?.let { out += MessageFact(FactKind.CS_REFUSED, words(it)) }
                if (value("additionalUpdateResult") == "2") out += MessageFact(FactKind.SMS_ONLY)
                // The attach's default bearer: APN and AMBR from the nested ESM message.
                body.child("esmMessageContainer")?.takeIf { it.children.isNotEmpty() }?.let { defaultBearer(it, out) }
                body.child("equivalentPlmns")?.children?.mapNotNull { it.value }?.takeIf { it.isNotEmpty() }?.let {
                    out += MessageFact(FactKind.EQUIVALENT_NETWORKS, it.joinToString(", "))
                }
                emergencyNumbers(body.child("emergencyNumberList"))?.let { out += MessageFact(FactKind.EMERGENCY_NUMBERS, it) }
                periodic(value("t3412Value"), out)
            }
            "EMM Information" -> {
                (value("fullNameForNetwork") ?: value("shortNameForNetwork"))?.trim()?.takeIf { it.isNotEmpty() }?.let { out += MessageFact(FactKind.NETWORK_NAME, it) }
                value("universalTimeAndLocalTimeZone")?.let { out += MessageFact(FactKind.NETWORK_TIME, it) }
            }
            "Activate Default EPS Bearer Context Request" -> defaultBearer(body, out)
            "Modify EPS Bearer Context Request" -> {
                apnLimit(body, out)
                body.child("newEpsQos")?.child("qci")?.value?.let { out += MessageFact(FactKind.BEARER_QCI, it) }
            }
            "PDN Connectivity Request" -> {
                if (code(value("requestType")) == 4) out += MessageFact(FactKind.CAUSE_EMERGENCY)
                val asked = listOfNotNull(value("accessPointName")?.let(::shortApn), value("pdnType")?.let(::words)).joinToString(" · ")
                if (asked.isNotEmpty()) out += MessageFact(FactKind.SESSION_REQUEST, asked)
            }
            // The APN the phone withholds until ciphering is active.
            "ESM Information Response" -> value("accessPointName")?.let { out += MessageFact(FactKind.APN, shortApn(it)) }
            "Activate Dedicated EPS Bearer Context Request" -> body.child("epsQos")?.child("qci")?.value?.toIntOrNull()?.let { qci ->
                out += when (qci) {
                    1 -> MessageFact(FactKind.VOICE_BEARER)
                    2 -> MessageFact(FactKind.VIDEO_BEARER)
                    else -> MessageFact(FactKind.BEARER_QCI, qci.toString())
                }
            }
            "Extended Service Request" -> when (value("serviceType")?.substringBefore(' ')?.toIntOrNull()) {
                0 -> out += MessageFact(FactKind.CSFB_OUT)
                1 -> out += MessageFact(FactKind.CSFB_IN)
                2 -> out += MessageFact(FactKind.CSFB_EMERGENCY)
            }
            "CS Service Notification" -> out += MessageFact(FactKind.CS_CALL_IN)
            "Identity Request" -> identityAsked(value("identityType"), out)
            "Tracking Area Update Request" -> {
                value("epsUpdateType")?.let { out += MessageFact(if (it.startsWith("periodic")) FactKind.TAU_PERIODIC else FactKind.TAU_NEW_AREA) }
                usage(body, out)
                nrOffered(body, out)
            }
            "Security Mode Command" -> body.child("selectedNasSecurityAlgorithms")?.let { algorithms ->
                security(NAS, algorithms.child("ciphering")?.value?.lowercase(), algorithms.child("integrity")?.value?.lowercase(), out)
            }
            "Uplink NAS Transport", "Downlink NAS Transport" -> body.child("nasMessageContainer")?.let { nestedSms(it, uplink, out) }
        }
    }

    /** An SMS carried by LTE or 5G NAS (over SGs, over NAS): the facts of its CP message, as on 2G/3G. */
    private fun nestedSms(container: AsnNode, uplink: Boolean?, out: MutableList<MessageFact>) {
        if (container.child("protocolDiscriminator")?.value != "short message service") return
        if (container.child("messageType")?.value?.endsWith("(CP-Data)") == true) gsmNas("CP-Data", container, uplink, out)
    }

    /** A default bearer set up by the network: APN, PDN type, AMBR, and any refused address family. */
    private fun defaultBearer(body: AsnNode, out: MutableList<MessageFact>) {
        body.child("accessPointName")?.value?.let { apn ->
            out += MessageFact(FactKind.APN, listOfNotNull(shortApn(apn), body.child("pdnAddress")?.child("type")?.value).joinToString(" · "))
        }
        apnLimit(body, out)
        if (body.child("epsQos")?.child("qci")?.value == "5") out += MessageFact(FactKind.IMS_BEARER)
        addressFamily(body.child("esmCause")?.value, out)
    }

    /** An aggregate rate limit (session AMBR), both directions. */
    private fun limit(ambr: AsnNode?, out: MutableList<MessageFact>) {
        val down = ambr?.child("downlink")?.value ?: return
        val up = ambr.child("uplink")?.value ?: return
        out += MessageFact(FactKind.AMBR, down, up)
    }

    /** An ESM message's APN-AMBR, the extended one where it applies. */
    private fun apnLimit(body: AsnNode, out: MutableList<MessageFact>) {
        val (down, up) = NasLte.apnAmbr(body) ?: return
        out += MessageFact(FactKind.AMBR, down ?: return, up ?: return)
    }

    /** Causes 50 and 51 on an accepted session (24.301, 24.501): dual-stack requested, one family granted. */
    private fun addressFamily(cause: String?, out: MutableList<MessageFact>) {
        when (code(cause)) {
            50 -> out += MessageFact(FactKind.IPV4_ONLY)
            51 -> out += MessageFact(FactKind.IPV6_ONLY)
        }
    }

    // ── 5G NAS (NasNr) ──────────────────────────────────────────────────

    private fun nrNas(root: AsnNode, sim: Int, out: MutableList<MessageFact>) {
        if (root.children.any { it.name == "ciphered" }) return
        val body = root.child("message") ?: root
        fun value(field: String) = body.child(field)?.value
        val type = value("messageType")?.removePrefix("0x")?.toIntOrNull(16) ?: return
        val session = value("extendedProtocolDiscriminator") == "5GS session management"
        if (session) {
            nrSession(type, body, out)
            return
        }
        when (type) {
            0x41 -> {
                when (code(value("registrationType"))) {
                    1 -> out += MessageFact(FactKind.REGISTRATION)
                    2 -> out += MessageFact(FactKind.TAU_NEW_AREA)
                    3 -> out += MessageFact(FactKind.TAU_PERIODIC)
                    4 -> out += MessageFact(FactKind.CAUSE_EMERGENCY)
                }
                if (body.child("mobileIdentity")?.child("protectionScheme")?.value == "null scheme") out += MessageFact(FactKind.SUCI_PLAIN)
                slices(body.child("requestedNssai"), out)
                usage(body, out)
            }
            0x42 -> {
                val features = body.child("networkFeatureSupport")
                when (features?.child("imsVoiceOverPs3gpp")?.value) {
                    "supported" -> out += MessageFact(FactKind.VONR)
                    "not supported" -> out += MessageFact(FactKind.NO_VONR)
                }
                when (features?.child("emergencyServices")?.value) {
                    null -> Unit
                    "not supported" -> out += MessageFact(FactKind.NO_EMERGENCY_IMS)
                    else -> out += MessageFact(FactKind.EMERGENCY_IMS)
                }
                slices(body.child("allowedNssai"), out)
                if (body.child("rejectedNssai") != null) out += MessageFact(FactKind.SLICES_REJECTED)
                if (value("registrationResult")?.contains("SMS over NAS allowed") == true) out += MessageFact(FactKind.SMS_OVER_NAS)
                // Without N26 between the cores, moving to LTE and back means re-registration, not handover.
                if (features?.child("interworkingWithoutN26")?.value == "supported") out += MessageFact(FactKind.NO_N26)
                body.child("equivalentPlmns")?.children?.mapNotNull { it.value }?.takeIf { it.isNotEmpty() }?.let {
                    out += MessageFact(FactKind.EQUIVALENT_NETWORKS, it.joinToString(", "))
                }
                emergencyNumbers(body.child("emergencyNumberList"))?.let { out += MessageFact(FactKind.EMERGENCY_NUMBERS, it) }
                ownIdentity(sim, body.child("guti"))
                periodic(value("t3512Value"), out)
            }
            0x44, 0x4D, 0x5F -> value("mmCause")?.let { out += MessageFact(FactKind.REJECTED_BECAUSE, words(it)) }
            0x59 -> value("mmCause")?.let { out += MessageFact(FactKind.AUTH_FAILED, words(it)) }
            0x45 -> out += MessageFact(if ("switch off" in value("deregistrationType").orEmpty()) FactKind.SWITCH_OFF else FactKind.DEREGISTER)
            0x47 -> {
                val cause = value("mmCause")?.let(::words)
                out += when {
                    "re-registration required" in value("deregistrationType").orEmpty() -> MessageFact(FactKind.REREGISTER)
                    cause != null -> MessageFact(FactKind.DEREGISTERED_BECAUSE, cause)
                    else -> MessageFact(FactKind.DEREGISTERED_BY_NETWORK)
                }
            }
            0x4C -> {
                when (code(value("serviceType"))) {
                    0, 6 -> out += MessageFact(FactKind.CAUSE_SIGNALLING)
                    1 -> out += MessageFact(FactKind.CAUSE_DATA)
                    2 -> out += MessageFact(FactKind.CAUSE_ANSWER)
                    3, 4 -> out += MessageFact(FactKind.CAUSE_EMERGENCY)
                    5 -> out += MessageFact(FactKind.CAUSE_PRIORITY)
                }
                ownIdentity(sim, body.child("sTmsi"))
            }
            0x54 -> {
                (value("fullNameForNetwork") ?: value("shortNameForNetwork"))?.trim()?.takeIf { it.isNotEmpty() }?.let { out += MessageFact(FactKind.NETWORK_NAME, it) }
                value("universalTimeAndLocalTimeZone")?.let { out += MessageFact(FactKind.NETWORK_TIME, it) }
                slices(body.child("allowedNssai"), out)
                // Bit 2 of the indication: the phone must re-register for the change to take effect.
                if ((value("configurationUpdateIndication")?.toIntOrNull() ?: 0) and 2 != 0) out += MessageFact(FactKind.REREGISTER_ASKED)
                ownIdentity(sim, body.child("guti"))
            }
            0x58 -> out += MessageFact(FactKind.AUTH_REJECTED)
            0x5B -> identityAsked(value("identityType")?.replace("SUCI", "IMSI"), out)
            0x5D -> body.child("selectedNasSecurityAlgorithms")?.let { algorithms ->
                cipherByNumber(algorithms.child("ciphering")?.value?.lastOrNull()?.digitToIntOrNull(), out)
                if (algorithms.child("integrity")?.value?.endsWith("IA0") == true) out += MessageFact(FactKind.NO_INTEGRITY, NAS)
            }
            0x67, 0x68 -> {
                // Nested session message: its facts, then the transport's DNN and slice.
                body.child("payloadContainer")?.takeIf { it.children.isNotEmpty() && code(value("payloadContainerType")) == 1 }?.let { inner ->
                    inner.child("messageType")?.value?.removePrefix("0x")?.toIntOrNull(16)?.let { nrSession(it, inner, out) }
                }
                body.child("payloadContainer")?.takeIf { code(value("payloadContainerType")) == 2 }?.let { nestedSms(it, type == 0x67, out) }
                value("dnn")?.let { out += MessageFact(FactKind.DNN, shortApn(it)) }
                value("sNssai")?.let { out += MessageFact(FactKind.SLICES, it) }
                // URSP: rules mapping app traffic to slice and DNN.
                if (code(value("payloadContainerType")) == 5) out += MessageFact(FactKind.UE_POLICY)
            }
        }
    }

    /** The 5G-S-TMSI of a 5G-GUTI or service request, as in a paging: AMF set ID, AMF pointer, then 5G-TMSI. */
    private fun ownIdentity(sim: Int, identity: AsnNode?) {
        val set = identity?.child("amfSetId")?.value?.toLongOrNull() ?: return
        val pointer = identity.child("amfPointer")?.value?.toLongOrNull() ?: return
        val tmsi = identity.child("tmsi")?.value?.toLongOrNull(16) ?: return
        nrIdentity[sim] = (set shl 38) or (pointer shl 32) or tmsi
    }

    /** A 5G session message: DNN and type, AMBR, 5QI (voice flow by 5QI 1), rejection. */
    private fun nrSession(type: Int, body: AsnNode, out: MutableList<MessageFact>) {
        fun value(field: String) = body.child(field)?.value
        when (type) {
            0xC2 -> {
                val dnn = value("dnn")?.let(::shortApn)
                val kind = value("selectedPduSessionType")
                if (dnn != null) out += MessageFact(FactKind.DNN, listOfNotNull(dnn, kind).joinToString(" · "))
                value("sNssai")?.let { out += MessageFact(FactKind.SLICES, it) }
                limit(body.child("sessionAmbr"), out)
                fiveQi(body, out)
                addressFamily(value("smCause"), out)
            }
            0xC1 -> SESSION_TYPES[value("pduSessionType")?.toIntOrNull()]?.let { out += MessageFact(FactKind.SESSION_REQUEST, it) }
            0xCB -> {
                limit(body.child("sessionAmbr"), out)
                fiveQi(body, out)
            }
            0xC3, 0xCA, 0xD2 -> value("smCause")?.let { out += MessageFact(FactKind.REJECTED_BECAUSE, words(it)) }
            0xD1 -> out += MessageFact(FactKind.SESSION_CLOSING)
            0xD3 -> value("smCause")?.let { out += MessageFact(FactKind.SESSION_RELEASED, words(it)) }
        }
    }

    /**
     * Whether the phone offers 5G when registering on LTE (UE network capability, 24.301 9.9.3.34): EN-DC ("NSA") and
     * N1 mode ("SA"). With neither, the network won't add 5G regardless of the cell.
     */
    private fun nrOffered(body: AsnNode, out: MutableList<MessageFact>) {
        val capability = body.child("ueNetworkCapability") ?: return
        val ways = listOfNotNull("NSA".takeIf { capability.child("dcnr")?.value == "supported" }, "SA".takeIf { capability.child("n1Mode")?.value == "supported" })
        out += if (ways.isEmpty()) MessageFact(FactKind.NR_NOT_OFFERED) else MessageFact(FactKind.NR_OFFERED, ways.joinToString(" · "))
    }

    /** The network requests the phone's location with its reports (MDT), via LTE or NR fields. */
    private fun locationAsked(tree: AsnNode, out: MutableList<MessageFact>) {
        val asked = tree.find("obtainLocation-r11") != null ||
            listOf("includeLocationInfo-r10", "includeLocationInfo-r11", "includeCommonLocationInfo-r16", "obtainCommonLocation-r16").any { tree.find(it)?.value == "true" }
        if (asked) out += MessageFact(FactKind.LOCATION_ASKED)
    }

    /**
     * UE usage setting at registration (24.301 9.9.3.21, 24.501 9.11.3.55): voice or data centric (a voice-centric
     * phone leaves a network without voice) and, on LTE, its voice domain preference.
     */
    private fun usage(body: AsnNode, out: MutableList<MessageFact>) {
        when (body.find("ueUsageSetting")?.value) {
            "voice centric" -> out += MessageFact(FactKind.USAGE_VOICE)
            "data centric" -> out += MessageFact(FactKind.USAGE_DATA)
        }
        when (body.child("voiceDomainPreference")?.child("voiceDomainPreference")?.value) {
            "IMS PS voice only" -> out += MessageFact(FactKind.VOICE_IMS_ONLY)
            "IMS PS voice preferred" -> out += MessageFact(FactKind.VOICE_IMS_PREFERRED)
            "CS voice preferred" -> out += MessageFact(FactKind.VOICE_CS_PREFERRED)
            "CS voice only" -> out += MessageFact(FactKind.VOICE_CS_ONLY)
        }
    }

    /** Periodic update timer (T3412, T3512) as the decoder formats it: "54 min", "3 h". */
    private fun periodic(timer: String?, out: MutableList<MessageFact>) {
        val number = timer?.substringBefore(' ')?.toIntOrNull() ?: return
        when (timer.substringAfter(' ')) {
            "min" -> out += MessageFact(FactKind.PERIODIC_UPDATE, number.toString())
            "h" -> out += MessageFact(FactKind.PERIODIC_UPDATE_HOURS, number.toString())
        }
    }

    /**
     * Numbers of an emergency number list as NasLte.emergencyNumbers formats them ("112 (police)"), without services.
     */
    private fun emergencyNumbers(list: AsnNode?): String? =
        list?.children?.mapNotNull { number -> number.value?.substringBefore(' ')?.takeIf { it.isNotEmpty() && it.all(Char::isDigit) } }
            ?.distinct()?.joinToString(", ")?.ifEmpty { null }

    /**
     * User-plane protection of configured bearers (38.331 PDCP-Config): integrity protection where on (rare) and
     * bearers without ciphering.
     */
    private fun userPlane(config: AsnNode?, out: MutableList<MessageFact>) {
        val bearers = config?.find("drb-ToAddModList")?.children.orEmpty()
        if (bearers.any { it.find("integrityProtection")?.value == "enabled" }) out += MessageFact(FactKind.USER_INTEGRITY)
        if (bearers.any { it.find("cipheringDisabled")?.value == "true" }) out += MessageFact(FactKind.USER_NO_CIPHERING)
    }

    private fun identityAsked(type: String?, out: MutableList<MessageFact>) {
        type ?: return
        if ("IMSI" in type) out += MessageFact(FactKind.IMSI_ASKED) else if ("IMEI" in type) out += MessageFact(FactKind.IMEI_ASKED)
    }

    private fun fiveQi(body: AsnNode, out: MutableList<MessageFact>) {
        val values = body.child("qosFlowDescriptions")?.children.orEmpty().mapNotNull { it.child("fiveQi")?.value?.toIntOrNull() }.distinct()
        for (value in values) {
            out += when (value) {
                1 -> MessageFact(FactKind.VOICE_FLOW)
                5 -> MessageFact(FactKind.IMS_FLOW)
                else -> MessageFact(FactKind.BEARER_5QI, value.toString())
            }
        }
    }

    private fun slices(nssai: AsnNode?, out: MutableList<MessageFact>) {
        val list = nssai?.children?.mapNotNull { it.value }?.distinct().orEmpty()
        if (list.isNotEmpty()) out += MessageFact(FactKind.SLICES, list.joinToString(", "))
    }

    /** 5G NAS's 5G-EA0…3, as in LTE: none, SNOW 3G, AES, ZUC. */
    private fun cipherByNumber(number: Int?, out: MutableList<MessageFact>) {
        when (number) {
            0 -> out += MessageFact(FactKind.NO_CIPHERING, NAS)
            1 -> out += MessageFact(FactKind.CIPHERING, NAS, "SNOW 3G")
            2 -> out += MessageFact(FactKind.CIPHERING, NAS, "AES")
            3 -> out += MessageFact(FactKind.CIPHERING, NAS, "ZUC")
        }
    }

    // ── 2G RR (GsmRrTree) ───────────────────────────────────────────────

    private fun gsmRr(name: String, tree: AsnNode, out: MutableList<MessageFact>) {
        fun value(field: String) = tree.find(field)?.value
        when (name) {
            "System Information Type 3", "System Information Type 6" -> {
                // "262-01 LAC 4660", and with the cell "262-01 · LAC 4660 · CI 1234".
                val area = value("locationAreaIdentification")
                val cell = value("cellIdentity")
                val parts = listOfNotNull(area?.substringBefore(" LAC"), area?.substringAfter(" LAC ", "")?.takeIf { it.isNotEmpty() }?.let { "LAC $it" }, cell?.let { "CI $it" })
                val number = cell?.toLongOrNull()
                val lac = area?.substringAfter(" LAC ", "")?.toIntOrNull()
                cell(parts, out, number?.let { NamedCell(Rat.GSM, nowChannel ?: -1, id = it, area = lac ?: -1, network = networkOf(area?.substringBefore(" LAC"))) })
                if (value("cellBarAccess") == "barred") out += MessageFact(FactKind.CELL_BARRED)
            }
            "System Information Type 1", "System Information Type 2", "System Information Type 4" -> if (value("cellBarAccess") == "barred") out += MessageFact(FactKind.CELL_BARRED)
            "System Information Type 13" -> if (value("egprs") == "supported") out += MessageFact(FactKind.EDGE)
            // Immediate assignment: for packet data, direction and coding; and the distance from the timing advance.
            "Immediate Assignment" -> {
                val up = tree.find("egprsPacketUplinkAssignment") ?: tree.find("packetUplinkAssignment")
                val down = tree.find("packetDownlinkAssignment")
                when {
                    up != null -> packetChannel("↑", (up.child("egprsChannelCodingCommand") ?: up.child("channelCodingCommand"))?.value, up.name.startsWith("egprs"), null, out)
                    down != null -> packetChannel("↓", null, down.child("egprsWindowSize") != null, null, out)
                }
                timingAdvance(value("timingAdvance"), out)
            }
            "Physical Information" -> timingAdvance(value("timingAdvance"), out)
            "Paging Request Type 1", "Paging Request Type 2", "Paging Request Type 3" -> {
                if (tree.children.any { it.name.startsWith("mobileIdentity") && it.child("type")?.value == "IMSI" }) out += MessageFact(FactKind.PAGING_IMSI)
                // One of the paged identities is the phone's ("tmsi" inside an identity, "tmsi1"… in later types).
                val own = gsmIdentities[nowSim]
                if (!own.isNullOrEmpty()) {
                    var mine = false
                    tree.walk { node ->
                        if (node.name.startsWith("tmsi") && node.value?.lowercase() in own) mine = true
                        !mine
                    }
                    if (mine) out += MessageFact(FactKind.PAGED)
                }
            }
            "Handover Failure" -> value("rrCause")?.let { out += MessageFact(FactKind.HANDOVER_FAILED, words(it)) }
            "Assignment Failure" -> value("rrCause")?.let { out += MessageFact(FactKind.ASSIGNMENT_FAILED, words(it)) }
            "Channel Request", "EGPRS Packet Channel Request" -> when (value("establishmentCause")?.substringBefore(" (")) {
                "Emergency Call" -> out += MessageFact(FactKind.CAUSE_EMERGENCY)
                "Call Re-establishment" -> out += MessageFact(FactKind.CAUSE_REESTABLISH)
                "Answer to Paging" -> out += MessageFact(FactKind.CAUSE_ANSWER)
                "Originating Call" -> out += MessageFact(FactKind.CAUSE_VOICE)
                "Location Updating" -> out += MessageFact(FactKind.CAUSE_REGISTRATION)
                "One Phase Packet Access", "Two Phase Packet Access", "Single Block Packet Access" -> out += MessageFact(FactKind.CAUSE_DATA)
                "Other Procedures", "Signalling" -> out += MessageFact(FactKind.CAUSE_SIGNALLING)
            }
            "Immediate Assignment Reject" -> value("waitIndication")?.removeSuffix(" s")?.let { out += MessageFact(FactKind.REJECTED_WAIT, it) }
            "Channel Release" -> value("rrCause")?.let { cause ->
                when (code(cause)) {
                    0 -> Unit
                    5 -> out += MessageFact(FactKind.CONGESTION)
                    else -> out += MessageFact(FactKind.LINK_LOST, words(cause))
                }
            }
            "Ciphering Mode Command" -> value("cipherModeSetting")?.let { setting ->
                out += if (setting == "no ciphering") MessageFact(FactKind.NO_CIPHERING, "RR") else MessageFact(FactKind.CIPHERING, "RR", setting.substringAfterLast(", "))
            }
            "Assignment Command", "Channel Mode Modify" -> value("channelMode")?.let { gsmCodec(it, out) }
            "Handover Command" -> {
                val cell = tree.find("cellDescription")
                val arfcn = cell?.child("bcchArfcn")?.value?.toIntOrNull()
                val bsic = cell?.let { "${it.child("ncc")?.value}${it.child("bcc")?.value}" }
                out += MessageFact(
                    FactKind.HANDOVER, listOfNotNull(arfcn?.let { "2G ${gsmLabel(it, null)}".trim() } ?: "2G", arfcn?.let { "ARFCN $it" }, bsic?.let { "BSIC $it" }).joinToString(" · "),
                    cells = cellAt(Rat.GSM, arfcn, cell?.let(::stationCode)?.toString()),
                )
                value("channelMode")?.let { gsmCodec(it, out) }
            }
            "Inter System To Utran Handover Command" -> out += MessageFact(FactKind.HANDOVER, "3G")
        }
    }

    /** Speech codec of a channel mode (TS 44.018 §10.5.2.6): FR/HR, EFR, AMR, AMR-WB. */
    private fun gsmCodec(mode: String, out: MutableList<MessageFact>) {
        out += when (mode) {
            "speech version 1" -> MessageFact(FactKind.CODEC, "FR")
            "speech version 2" -> MessageFact(FactKind.CODEC, "EFR")
            "speech version 3" -> MessageFact(FactKind.CODEC, "AMR")
            "speech version 5" -> MessageFact(FactKind.CODEC_HD, "AMR-WB")
            else -> return
        }
    }

    /** A packet channel assignment: direction, EDGE or GPRS, initial uplink coding, timeslot count ("4 TS"). */
    private fun packetChannel(way: String, coding: String?, edge: Boolean, slots: Int?, out: MutableList<MessageFact>) {
        val technology = if (edge || coding?.startsWith("MCS") == true) "EDGE" else "GPRS"
        out += MessageFact(FactKind.PACKET_CHANNEL, listOfNotNull("$way $technology", coding, slots?.takeIf { it > 0 }?.let { "$it TS" }).joinToString(" "))
    }

    /** Timing advance in bit periods and as distance: 554 m per step (TS 45.010). */
    private fun timingAdvance(value: String?, out: MutableList<MessageFact>) {
        val steps = value?.toIntOrNull() ?: return
        out += MessageFact(FactKind.TIMING_ADVANCE, steps.toString(), String.format(java.util.Locale.US, "%.1f", steps * 0.554))
    }

    // ── 2G RLC/MAC (RlcMacTree) ─────────────────────────────────────────

    private fun rlcMac(message: L3Message, tree: AsnNode, out: MutableList<MessageFact>) {
        fun value(field: String) = tree.find(field)?.value
        fun slots(list: String?) = list?.split(',')?.count { it.trim().toIntOrNull() != null }
        val coding = value("egprsChannelCodingCommand") ?: value("channelCodingCommand")
        when (message.name) {
            "Packet Uplink Assignment" -> {
                packetChannel("↑", coding, value("egprsWindowSize") != null, tree.find("dynamicAllocation")?.children?.count { it.name.startsWith("usfTn") }, out)
                coding?.let { uplinkCoding[message.sim] = it }
            }
            "Packet Downlink Assignment" -> packetChannel("↓", null, value("egprsWindowSize") != null, slots(value("timeslotAllocation")), out)
            "Packet Timeslot Reconfigure" -> {
                packetChannel("↓", null, value("downlinkEgprsWindowSize") != null, slots(value("downlinkTimeslotAllocation")), out)
                coding?.let { uplinkCoding[message.sim] = it }
            }
            // Ack/Nacks repeat the uplink coding; reported only when the network changes it.
            "Packet Uplink Ack/Nack" -> changed(uplinkCoding, message.sim, coding)?.let { out += MessageFact(FactKind.UPLINK_CODING, it) }
            "Packet Access Reject" -> out += MessageFact(FactKind.REJECTED)
        }
        if (message.name != "Packet Timeslot Reconfigure") timingAdvance(value("timingAdvanceValue"), out)
    }

    // ── 2G/3G NAS (NasGsm) ──────────────────────────────────────────────

    private fun gsmNas(name: String, root: AsnNode, uplink: Boolean?, out: MutableList<MessageFact>) {
        fun value(field: String) = root.find(field)?.value
        // The phone's temporary identities: those it sends and those the network assigns.
        if (uplink == true || name in GIVES_TMSI) {
            val known = gsmIdentities.getOrPut(nowSim) { LinkedHashSet() }
            root.walk { node ->
                if (node.name == "tmsi") node.value?.lowercase()?.let { known.remove(it); known += it }
                true
            }
            while (known.size > 6) known.remove(known.first())
        }
        when (name) {
            "Location Updating Request" -> when (code(value("locationUpdatingType"))) {
                0 -> out += MessageFact(FactKind.TAU_NEW_AREA)
                1 -> out += MessageFact(FactKind.TAU_PERIODIC)
                2 -> out += MessageFact(FactKind.REGISTRATION)
            }
            "Location Updating Reject", "CM Service Reject" -> value("rejectCause")?.let { out += MessageFact(FactKind.REJECTED_BECAUSE, words(it)) }
            "CM Service Request" -> when (code(value("cmServiceType"))) {
                1 -> out += MessageFact(FactKind.CAUSE_VOICE)
                2 -> out += MessageFact(FactKind.CAUSE_EMERGENCY)
                4 -> out += MessageFact(FactKind.CAUSE_SMS)
                8 -> out += MessageFact(FactKind.CAUSE_SS)
            }
            "Identity Request" -> identityAsked(value("identityType"), out)
            "Authentication Reject", "Authentication and Ciphering Reject" -> out += MessageFact(FactKind.AUTH_REJECTED)
            "MM Information", "GMM Information" -> {
                (value("fullNameForNetwork") ?: value("shortNameForNetwork"))?.trim()?.takeIf { it.isNotEmpty() }?.let { out += MessageFact(FactKind.NETWORK_NAME, it) }
                value("universalTimeAndLocalTimeZone")?.let { out += MessageFact(FactKind.NETWORK_TIME, it) }
            }
            "IMSI Detach Indication" -> out += MessageFact(FactKind.DEREGISTER)
            // Calls: called and calling party, alerting, connect, release cause.
            "Setup" -> {
                val number = if (uplink == true) root.find("calledPartyBcdNumber")?.child("digits")?.value else root.find("callingPartyBcdNumber")?.child("digits")?.value
                out += when {
                    uplink == true -> number?.let { MessageFact(FactKind.CALL_OUT, it) } ?: MessageFact(FactKind.CALL_OUT_ANY)
                    else -> number?.let { MessageFact(FactKind.CALL_IN, it) } ?: MessageFact(FactKind.CALL_IN_ANY)
                }
            }
            "Emergency Setup" -> out += value("emergencyCategory")?.takeIf { '(' in it }?.let(::words)?.takeIf { it != "no category" }
                ?.let { MessageFact(FactKind.CAUSE_EMERGENCY_FOR, it) } ?: MessageFact(FactKind.CAUSE_EMERGENCY)
            "Alerting" -> out += MessageFact(FactKind.RINGING)
            "Connect" -> out += MessageFact(FactKind.ANSWERED)
            "Disconnect", "Release", "Release Complete" -> value("causeValue")?.let { cause ->
                out += when (code(cause)) {
                    17 -> MessageFact(FactKind.BUSY)
                    18, 19, 20 -> MessageFact(FactKind.UNAVAILABLE)
                    21 -> MessageFact(FactKind.DECLINED)
                    16, 31 -> MessageFact(FactKind.CALL_END_REASON, words(cause))
                    else -> MessageFact(FactKind.CALL_FAILED, words(cause))
                }
            }
            // GPRS.
            "Attach Request" -> out += MessageFact(FactKind.REGISTRATION)
            "Attach Reject", "Routing Area Update Reject", "Service Reject" -> value("gmmCause")?.let { out += MessageFact(FactKind.REJECTED_BECAUSE, words(it)) }
            "Routing Area Update Request" -> out += MessageFact(if (code(value("updateType")) == 3) FactKind.TAU_PERIODIC else FactKind.TAU_NEW_AREA)
            "Detach Request" -> out += MessageFact(if (uplink == false) FactKind.DEREGISTERED_BY_NETWORK else FactKind.DEREGISTER)
            "Authentication and Ciphering Request" -> value("cipheringAlgorithm")?.let { algorithm ->
                // GEA ciphers LLC, below GMM.
                out += if (code(algorithm) == 0) MessageFact(FactKind.NO_CIPHERING, "GPRS") else MessageFact(FactKind.CIPHERING, "GPRS", words(algorithm))
            }
            "Activate PDP Context Request" -> value("accessPointName")?.let { out += MessageFact(FactKind.APN, shortApn(it)) }
            "Activate PDP Context Accept" -> {
                val qos = root.find("negotiatedQos")
                val down = qos?.child("maximumBitRateDownlink")?.value
                val up = qos?.child("maximumBitRateUplink")?.value
                if (down != null && up != null && down.any(Char::isDigit) && up.any(Char::isDigit)) out += MessageFact(FactKind.AMBR, down, up)
            }
            "Activate PDP Context Reject" -> value("smCause")?.let { out += MessageFact(FactKind.REJECTED_BECAUSE, words(it)) }
            "Deactivate PDP Context Request" -> value("smCause")?.let { out += MessageFact(FactKind.SESSION_RELEASED, words(it)) }
            // SMS: the RP message gives the direction and any failure.
            "CP-Data" -> root.find("cpUserData")?.let(::relay)?.let { out += it }
        }
    }

    // ── 3G RRC (TS 25.331) ──────────────────────────────────────────────

    private fun umtsRrc(name: String, tree: AsnNode, uplink: Boolean?, out: MutableList<MessageFact>) {
        fun value(field: String) = tree.find(field)?.value
        when (name) {
            "RRC Connection Request" -> value("establishmentCause")?.let { umtsCause(it, out) }
            "RRC Connection Reject" -> {
                if (value("rejectionCause") == "congestion") out += MessageFact(FactKind.CONGESTION)
                out += value("waitTime")?.takeIf { it != "0" }?.let { MessageFact(FactKind.REJECTED_WAIT, it) } ?: MessageFact(FactKind.REJECTED)
            }
            "RRC Connection Release", "RRC Connection Release-CCCH" -> {
                when (value("releaseCause")) {
                    "congestion" -> out += MessageFact(FactKind.CONGESTION)
                    "pre-emptiveRelease" -> out += MessageFact(FactKind.LOAD_BALANCING)
                }
                umtsRedirect(tree, out)
            }
            "Security Mode Command" -> {
                // CipheringModeCommand's startRestart: the algorithm ciphering (re)starts with.
                when (tree.find("cipheringModeCommand")?.find("startRestart")?.value) {
                    "uea0" -> out += MessageFact(FactKind.NO_CIPHERING, RRC)
                    "uea1" -> out += MessageFact(FactKind.CIPHERING, RRC, "KASUMI")
                    "uea2" -> out += MessageFact(FactKind.CIPHERING, RRC, "SNOW 3G")
                }
            }
            "Cell Update" -> when (value("cellUpdateCause")) {
                "radiolinkFailure", "rlc-unrecoverableError" -> out += MessageFact(FactKind.DROP)
                "utran-pagingResponse" -> out += MessageFact(FactKind.CAUSE_ANSWER)
                "uplinkDataTransmission" -> out += MessageFact(FactKind.CAUSE_DATA)
                "periodicalCellUpdate" -> out += MessageFact(FactKind.TAU_PERIODIC)
                "cellReselection" -> out += MessageFact(FactKind.CELL_RESELECTION)
                "re-enteredServiceArea" -> out += MessageFact(FactKind.BACK_IN_SERVICE)
            }
            "Active Set Update" -> {
                val added = tree.find("rl-AdditionInformationList")?.children.orEmpty().mapNotNull { it.find("primaryScramblingCode")?.value }
                val removed = tree.find("rl-RemovalInformationList")?.children.orEmpty().mapNotNull { it.find("primaryScramblingCode")?.value }
                if (added.isNotEmpty() || removed.isNotEmpty()) {
                    out += MessageFact(
                        FactKind.SOFT_HANDOVER, (added.map { "+PSC $it" } + removed.map { "−PSC $it" }).joinToString(" "),
                        cells = (added + removed).flatMap { cellAt(Rat.WCDMA, nowChannel, it) },
                    )
                }
            }
            // The failure cause in the spec's own term ("physicalChannelFailure").
            "Handover From UTRAN Failure", "Cell Change Order From UTRAN Failure" ->
                out += MessageFact(FactKind.HANDOVER_FAILED, (tree.find("interRAT-HO-FailureCause") ?: tree.find("failureCause"))?.children?.firstOrNull()?.name ?: "?")
            "Radio Bearer Setup Failure", "Radio Bearer Reconfiguration Failure", "Radio Bearer Release Failure", "Physical Channel Reconfiguration Failure",
            "Transport Channel Reconfiguration Failure", "Active Set Update Failure", "UTRAN Mobility Information Failure",
            -> out += MessageFact(FactKind.RECONFIGURATION_FAILED, tree.find("failureCause")?.children?.firstOrNull()?.name ?: "?")
            // Signalling connection release indication: the phone ends its PS session to save power.
            "Signalling Connection Release Indication" -> if (value("signallingConnectionReleaseIndicationCause") == "uERequestedPSDataSessionEnd") out += MessageFact(FactKind.FAST_DORMANCY)
            "Paging Type 1" -> {
                if (tree.find("imsi-GSM-MAP") != null) out += MessageFact(FactKind.PAGING_IMSI)
                // A record with the phone's TMSI or P-TMSI: for this phone, and for a call if the CS domain pages.
                val own = gsmIdentities[nowSim]
                val mine = if (own.isNullOrEmpty()) null else tree.find("pagingRecordList")?.children?.firstOrNull { record ->
                    (record.find("tmsi-GSM-MAP") ?: record.find("p-TMSI-GSM-MAP"))?.value?.let(ReadableTree::bits)?.takeIf { it.second == 32 }
                        ?.let { String.format("%08x", it.first) in own } == true
                }
                if (mine != null) out += MessageFact(if (mine.find("cn-DomainIdentity")?.value == "cs-domain") FactKind.PAGED_CS else FactKind.PAGED)
            }
            // On the phone's dedicated channel: for this phone, and for a call if the CS domain pages.
            "Paging Type 2" -> out += MessageFact(if (value("cn-DomainIdentity") == "cs-domain") FactKind.PAGED_CS else FactKind.PAGED)
            "Handover From UTRAN Command-GSM", "Cell Change Order From UTRAN" -> out += MessageFact(FactKind.HANDOVER, "2G")
            "Handover From UTRAN Command-EUTRA" -> out += MessageFact(FactKind.HANDOVER, "LTE")
            "Initial Direct Transfer", "Uplink Direct Transfer", "Downlink Direct Transfer" -> tree.find("nas-Message")?.takeIf { it.children.isNotEmpty() }?.let { nas ->
                // Nested NAS message: its own facts (call, location update, SMS).
                val inner = nas.child("messageType")?.value?.substringAfter('(', "")?.substringBefore(')')
                if (inner != null && inner in GSM_NAS) gsmNas(inner, nas, uplink, out)
            }
            "MIB" -> tree.find("plmn-Identity")?.let { plmnList(listOf(it)).firstOrNull() }?.let { out += MessageFact(FactKind.CELL, it) }
            "SysInfoType 3" -> umtsSib3(tree, out)
            "SysInfoType 19" -> umtsSib19(tree, out)
            // An unnamed extension block: a 19 by its decoded type.
            com.efira.app.modem.qc.L3.UMTS_EXTENSION_SIB -> if (tree.name == "SysInfoType19") umtsSib19(tree, out)
            "System Information-BCH" -> {
                // Whole SI blocks inside: SIB3 and SIB19 are informative.
                tree.find("completeSIB-List")?.children.orEmpty().forEach { item ->
                    when (item.child("sib-Type")?.value) {
                        "systemInformationBlockType3" -> item.child("sib-Data-variable")?.let { umtsSib3(it, out) }
                        "systemInformationBlockType19" -> item.child("sib-Data-variable")?.let { umtsSib19(it, out) }
                    }
                }
            }
            else -> {
                // Bearers and the resulting RRC state, HSPA, CS (voice) bearer.
                umtsState(tree, out)
                if (name == "Radio Bearer Setup" && tree.find("cn-DomainIdentity")?.value == "cs-domain") out += MessageFact(FactKind.CS_BEARER)
                umtsHspa(tree, out)
            }
        }
        if (name == "RRC Connection Setup" || name.startsWith("Cell Update Confirm")) umtsState(tree, out)
    }

    private fun umtsCause(value: String, out: MutableList<MessageFact>) {
        out += MessageFact(
            when {
                value == "originatingConversationalCall" -> FactKind.CAUSE_VOICE
                value == "terminatingConversationalCall" -> FactKind.CAUSE_ANSWER
                value == "emergencyCall" -> FactKind.CAUSE_EMERGENCY
                value == "registration" -> FactKind.CAUSE_REGISTRATION
                value == "detach" -> FactKind.DEREGISTER
                value.startsWith("interRAT") -> FactKind.CAUSE_INTER_RAT
                value == "callRe-establishment" -> FactKind.CAUSE_REESTABLISH
                value.startsWith("originating") && value.endsWith("Signalling") -> FactKind.CAUSE_SIGNALLING
                value.startsWith("terminating") -> FactKind.CAUSE_ANSWER
                value.startsWith("originating") -> FactKind.CAUSE_DATA
                else -> return
            },
        )
    }

    /** Redirection in a 3G release: another UARFCN, 2G, or LTE carriers (v690 and later). */
    private fun umtsRedirect(tree: AsnNode, out: MutableList<MessageFact>) {
        // LTE carriers are in a later extension (v860), beside the release's own redirection.
        val lte = tree.find("eutra-TargetFreqInfoList")?.children.orEmpty().mapNotNull { it.find("dlEUTRACarrierFreq")?.value?.toIntOrNull() }
        if (lte.isNotEmpty()) {
            out += MessageFact(FactKind.REDIRECT, "LTE " + lte.map(::lteLabel).distinct().joinToString(", "))
            return
        }
        val redirection = tree.find("redirectionInfo") ?: tree.find("redirectionInfo-v690ext") ?: return
        val choice = redirection.children.firstOrNull() ?: return
        val target = when (choice.name) {
            "frequencyInfo" -> choice.find("uarfcn-DL")?.value?.toIntOrNull()?.let { "3G ${wcdmaBandForUarfcn(it)?.let { band -> "B$band · " } ?: ""}$it" } ?: "3G"
            "interRATInfo" -> "2G"
            else -> null
        }
        target?.let { out += MessageFact(FactKind.REDIRECT, it) }
    }

    private fun umtsState(tree: AsnNode, out: MutableList<MessageFact>) {
        val state = tree.find("rrc-StateIndicator")?.value ?: return
        out += MessageFact(FactKind.RRC_STATE, state.uppercase().replace('-', '_'))
    }

    private fun umtsHspa(tree: AsnNode, out: MutableList<MessageFact>) {
        var hsdpa = false
        var hsupa = false
        var dual = false
        tree.walk { node ->
            when {
                node.name.startsWith("dl-HSPDSCH-Information") -> hsdpa = true
                node.name.startsWith("ul-EDCH-Information") || node.name.startsWith("e-DCH-ReconfigurationInfo") -> hsupa = true
                node.name.startsWith("dl-SecondaryCellInfoFDD") && node.children.any { it.name == "newConfiguration" } -> dual = true
            }
            true
        }
        if (dual) out += MessageFact(FactKind.DC_HSDPA) else if (hsdpa) out += MessageFact(FactKind.HSDPA)
        if (hsupa) out += MessageFact(FactKind.HSUPA)
    }

    /** SIB3: cell ID (RNC and CID of its 28 bits) and barring. */
    private fun umtsSib3(sib: AsnNode, out: MutableList<MessageFact>) {
        sib.find("cellIdentity")?.value?.let(ReadableTree::bits)?.takeIf { it.second == 28 }?.first?.let { id ->
            out += MessageFact(FactKind.CELL, "RNC ${id ushr 16} · CID ${id and 0xFFFF}", cells = listOf(NamedCell(Rat.WCDMA, nowChannel ?: -1, id = id)))
        }
        if (sib.find("cellBarred")?.children?.firstOrNull()?.name == "barred") out += MessageFact(FactKind.CELL_BARRED)
    }

    /** SIB19: LTE reselection carriers, highest priority first. */
    private fun umtsSib19(sib: AsnNode, out: MutableList<MessageFact>) {
        val list = sib.find("eutra-FrequencyAndPriorityInfoList")?.children.orEmpty().mapNotNull { item ->
            val channel = item.find("earfcn")?.value?.toIntOrNull() ?: return@mapNotNull null
            lteLabel(channel) to item.find("priority")?.value?.toDoubleOrNull()
        }
        if (list.isNotEmpty()) out += MessageFact(FactKind.LTE_CARRIERS, ordered(list))
    }

    /** The code of a "16 (normal call clearing)" value: 16. */
    private fun code(value: String?): Int? = value?.substringBefore(' ')?.toIntOrNull()

    /** The text of a "16 (normal call clearing)" value: "normal call clearing"; the value itself if it has none. */
    private fun words(value: String): String = value.substringAfter('(', "").substringBeforeLast(')').ifEmpty { value }

    /** Visits fields top-down; [visit] returns whether to descend into a field's children. */
    private fun AsnNode.walk(visit: (AsnNode) -> Boolean) {
        if (visit(this)) for (child in children) child.walk(visit)
    }

    // ── IMS (SIP) ───────────────────────────────────────────────────────

    private fun sip(message: L3Message, out: MutableList<MessageFact>) {
        val text = String(message.pdu, Charsets.UTF_8)
        val sip = SipText(text)
        when (val method = sip.method) {
            null -> {
                val status = sip.status ?: return
                when (sip.cseqMethod) {
                    "INVITE" -> {
                        when (status) {
                            181 -> out += MessageFact(FactKind.CALL_FORWARDING)
                            183 -> out += MessageFact(FactKind.CALL_PROGRESS)
                            180 -> out += MessageFact(FactKind.RINGING)
                            200 -> out += MessageFact(FactKind.ANSWERED)
                            486, 600 -> out += MessageFact(FactKind.BUSY)
                            480 -> out += MessageFact(FactKind.UNAVAILABLE)
                            487 -> out += MessageFact(FactKind.CANCELLED)
                            603 -> out += MessageFact(FactKind.DECLINED)
                            else -> if (status >= 300) out += MessageFact(FactKind.CALL_FAILED, sip.statusText ?: status.toString())
                        }
                        if (status in 180..299) codec(text)?.let { out += it }
                    }
                    "REGISTER" -> when {
                        status == 200 -> {
                            val seconds = Regex(";\\s*expires=(\\d+)", RegexOption.IGNORE_CASE).find(sip.header("Contact", "m").orEmpty())?.groupValues?.get(1)?.toIntOrNull()
                                ?: sip.header("Expires")?.toIntOrNull()
                            out += if (seconds == 0) MessageFact(FactKind.IMS_SIGNED_OUT)
                            else seconds?.let { MessageFact(FactKind.IMS_REGISTERED, ((it + 30) / 60).toString()) } ?: MessageFact(FactKind.IMS_REGISTERED, "?")
                        }
                        // The usual first response: the network's challenge, answered by a new REGISTER.
                        status == 401 || status == 407 -> out += MessageFact(FactKind.IMS_CHALLENGE)
                        status >= 300 -> out += MessageFact(FactKind.IMS_FAILED, sip.statusText ?: status.toString())
                    }
                }
            }
            "INVITE" -> {
                val held = Regex("(?m)^a=(sendonly|inactive)\\s*$").containsMatchIn(text)
                when {
                    ussd(text) != null -> Unit
                    // Within a call: hold if media stops in one or both directions, else another change.
                    sip.header("To", "t")?.contains(";tag=") == true -> out += MessageFact(if (held) FactKind.CALL_HOLD else FactKind.CALL_UPDATE)
                    sip.firstLine.contains("urn:service:sos", ignoreCase = true) -> out += SOS_SERVICE.find(sip.firstLine)?.groupValues?.get(1)?.lowercase()
                        ?.let { MessageFact(FactKind.CAUSE_EMERGENCY_FOR, SOS_NAMES[it] ?: it) } ?: MessageFact(FactKind.CAUSE_EMERGENCY)
                    sip.firstLine.contains("conf", ignoreCase = true) && sip.firstLine.contains("factory", ignoreCase = true) -> out += MessageFact(FactKind.CONFERENCE)
                    message.uplink == true -> out += number(sip.header("To", "t"))?.let { MessageFact(FactKind.CALL_OUT, it) } ?: MessageFact(FactKind.CALL_OUT_ANY)
                    else -> {
                        out += number(sip.header("P-Asserted-Identity") ?: sip.header("From", "f"))?.let { MessageFact(FactKind.CALL_IN, it) } ?: MessageFact(FactKind.CALL_IN_ANY)
                        // The call was forwarded by the originally dialled party.
                        if (sip.header("History-Info") != null || sip.header("Diversion") != null) out += MessageFact(FactKind.CALL_FORWARDED)
                    }
                }
                ussd(text)?.let { out += MessageFact(FactKind.USSD, it) }
                if (Regex("(?m)^m=video [1-9]").containsMatchIn(text)) out += MessageFact(FactKind.VIDEO_CALL)
                access(sip)?.let { out += it }
                codec(text)?.takeIf { message.uplink == false }?.let { out += it }
            }
            "BYE" -> out += reason(sip.header("Reason"))?.let { MessageFact(FactKind.CALL_END_REASON, it) } ?: MessageFact(FactKind.CALL_END)
            "CANCEL" -> out += MessageFact(FactKind.CALL_CANCEL)
            "REGISTER" -> {
                out += MessageFact(if (sip.header("Expires")?.trim() == "0") FactKind.IMS_DEREGISTER else FactKind.IMS_REGISTER)
                access(sip)?.let { out += it }
                protection(sip.header("Security-Verify"))?.let { out += it }
            }
            "MESSAGE" -> {
                out += MessageFact(FactKind.SMS_IMS)
                relayed(message.pdu)?.let { out += it }
            }
            "SUBSCRIBE" -> sip.header("Event", "o")?.substringBefore(';')?.trim()?.takeIf { it.isNotEmpty() }?.let { out += MessageFact(FactKind.IMS_SUBSCRIBE, it) }
            // Registration state from the network: "terminated" means the network ended it.
            "NOTIFY" -> {
                if (text.contains("<registration") && text.contains("state=\"terminated\"")) out += MessageFact(FactKind.IMS_ENDED)
                if (Regex("(?im)^Messages-Waiting:\\s*yes").containsMatchIn(text)) out += MessageFact(FactKind.VOICEMAIL)
            }
            "REFER" -> out += MessageFact(FactKind.CALL_TRANSFER)
            "INFO" -> ussd(text)?.let { out += MessageFact(FactKind.USSD, it) }
            else -> if (method == "UPDATE" || method == "PRACK") {
                if (method == "UPDATE" && Regex("(?m)^a=(sendonly|inactive)\\s*$").containsMatchIn(text)) out += MessageFact(FactKind.CALL_HOLD)
                codec(text)?.let { out += it }
            }
        }
    }

    /** USSD code or response over IMS (TS 24.390), from the XML body. */
    private fun ussd(text: String): String? =
        Regex("<ussd-string>([^<]*)</ussd-string>").find(text)?.groupValues?.get(1)?.trim()?.replace(Regex("\\s+"), " ")?.take(60)?.ifEmpty { null }

    /** The phone's access network as reported to IMS (P-Access-Network-Info, TS 24.229). */
    private fun access(sip: SipText): MessageFact? = when (sip.access) {
        ImsVoice.NR -> MessageFact(FactKind.VIA_NR)
        ImsVoice.LTE -> MessageFact(FactKind.VIA_LTE)
        ImsVoice.WIFI -> MessageFact(FactKind.VIA_WIFI)
        else -> null
    }

    /**
     * IMS IPsec protection of SIP (TS 33.203): the preferred mechanism among those the network offered and the phone
     * echoes (Security-Verify); with no encryption algorithm or "null", SIP is sent in clear.
     */
    private fun protection(header: String?): MessageFact? {
        val mechanisms = header?.split(',')?.map { it.trim() }?.filter { it.startsWith("ipsec-3gpp", ignoreCase = true) }.orEmpty()
        val chosen = mechanisms.maxByOrNull { mechanism -> parameter(mechanism, "q")?.toDoubleOrNull() ?: 1.0 } ?: return null
        val encryption = parameter(chosen, "ealg")?.lowercase()
        return if (encryption == null || encryption == "null") MessageFact(FactKind.IMS_UNENCRYPTED) else MessageFact(FactKind.IMS_ENCRYPTED, encryption)
    }

    private fun parameter(mechanism: String, name: String): String? =
        mechanism.split(';').map { it.trim() }.firstOrNull { it.startsWith("$name=", ignoreCase = true) }?.substringAfter('=')?.trim()

    /** SMS in a SIP MESSAGE: the body is an RP message (TS 24.341 §7.3.1). */
    private fun relayed(pdu: ByteArray): MessageFact? {
        val at = SipText.bodyAt(pdu)
        if (at < 0 || at >= pdu.size) return null
        // A log that kept SIP only as text has lost every octet above 0x7F (now U+FFFD): then only the type is read.
        val body = pdu.copyOfRange(at, pdu.size)
        return relay(NasGsm.relay("", if (lossy(pdu, at)) body.copyOf(minOf(2, body.size)) else body, null))
    }

    /** An RP message (TS 24.011 §7.3) with its TPDU: direction, recipient or sender, acknowledgement, error. */
    private fun relay(rp: AsnNode): MessageFact? {
        val unit = rp.child("tpdu")
        return when (code(rp.child("rpMessageType")?.value)) {
            0 -> shortMessage(unit) ?: MessageFact(FactKind.SMS_OUT)
            1 -> shortMessage(unit) ?: MessageFact(FactKind.SMS_IN)
            2, 3 -> MessageFact(FactKind.SMS_ACK)
            4, 5 -> MessageFact(FactKind.SMS_FAILED, rp.child("rpCause")?.value?.let(::words) ?: "RP-ERROR")
            else -> null
        }
    }

    /** An SMS by its TPDU (TS 23.040 §9.2): SMS-SUBMIT gives the recipient, SMS-DELIVER the sender; a status report is named. */
    private fun shortMessage(unit: AsnNode?): MessageFact? = when (unit?.child("tpMessageType")?.value?.substringAfter('(')?.substringBefore(')')) {
        "SMS-SUBMIT" -> party(unit.child("tpDestinationAddress"))?.let { MessageFact(FactKind.SMS_TO, it) }
        "SMS-DELIVER" -> party(unit.child("tpOriginatingAddress"))?.let { MessageFact(FactKind.SMS_FROM, it) }
        "SMS-STATUS-REPORT" -> MessageFact(FactKind.SMS_REPORT)
        else -> null
    }

    /** A TPDU address as shown: an alphanumeric sender's name, else its digits, an international number with "+". */
    private fun party(address: AsnNode?): String? {
        address?.child("name")?.value?.ifEmpty { null }?.let { return it }
        val digits = address?.child("digits")?.value?.filter(Char::isDigit)?.ifEmpty { null } ?: return null
        return if (code(address.child("typeOfNumber")?.value) == 1) "+$digits" else digits
    }

    /** Whether bytes from [from] contain U+FFFD (EF BF BD), the sign of a binary body that passed through a string. */
    private fun lossy(bytes: ByteArray, from: Int): Boolean {
        for (index in from..bytes.size - 3) {
            if (bytes[index] == 0xEF.toByte() && bytes[index + 1] == 0xBF.toByte() && bytes[index + 2] == 0xBD.toByte()) return true
        }
        return false
    }

    /** The first voice codec in an SDP; in an answer, the one the call uses. */
    private fun codec(text: String): MessageFact? {
        val lines = text.split("\r\n", "\n")
        val audio = lines.firstOrNull { it.startsWith("m=audio") } ?: return null
        val types = audio.split(' ').drop(3).mapNotNull { it.trim().toIntOrNull() }
        val maps = lines.filter { it.startsWith("a=rtpmap:") }.associate { line ->
            line.removePrefix("a=rtpmap:").substringBefore(' ').toIntOrNull() to line.substringAfter(' ').substringBefore('/').trim()
        }
        val name = types.firstNotNullOfOrNull { type -> maps[type]?.takeIf { !it.equals("telephone-event", ignoreCase = true) } } ?: return null
        return if (name.equals("EVS", true) || name.equals("AMR-WB", true)) MessageFact(FactKind.CODEC_HD, name) else MessageFact(FactKind.CODEC, name)
    }

    /** "+4915112345678" from "<sip:+4915112345678@ims…>" or "<tel:+49…>"; null if anonymous. */
    private fun number(header: String?): String? = header?.let { Regex("(?:sip:|tel:)(\\+?\\d{3,})").find(it)?.groupValues?.get(1) }

    /** A BYE's Reason (RFC 3326): its text, else the Q.850 cause. */
    private fun reason(header: String?): String? {
        header ?: return null
        Regex("text=\"([^\"]+)\"").find(header)?.groupValues?.get(1)?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
        return Regex("cause=(\\d+)").find(header)?.groupValues?.get(1)?.let { "Q.850 #$it" }
    }

    // ── Shared helpers ──────────────────────────────────────────────────

    /** An LTE cell by its global ID: "eNB 105005/208". */
    private fun globalCell(global: AsnNode): String? =
        global.child("cellIdentity")?.value?.let(ReadableTree::bits)?.takeIf { it.second == 28 }?.first?.let { "eNB ${it ushr 8}/${it and 0xFF}" }

    /** [globalCell]'s cell; [pci] where the message gives it too. */
    private fun globalNamed(global: AsnNode, pci: Int? = null): NamedCell? {
        val identity = global.child("cellIdentity")?.value?.let(ReadableTree::bits)?.takeIf { it.second == 28 }?.first ?: return null
        return NamedCell(Rat.LTE, code = pci ?: -1, id = identity, network = networkOf(plmnList(listOfNotNull(global.child("plmn-Identity"))).firstOrNull()))
    }

    /** A cell by [channel] and [code] as a list for [MessageFact.cells], empty if the message lacks either. */
    private fun cellAt(rat: Rat, channel: Int?, code: String?, level: Int? = null, band: Int? = null): List<NamedCell> {
        val number = code?.toIntOrNull() ?: return emptyList()
        return listOf(NamedCell(rat, channel ?: -1, number, band = band ?: -1, level = level))
    }

    private fun neighbour(rat: Rat, pci: String?, level: Int?): Neighbour =
        Neighbour(listOfNotNull(pci?.let { "PCI $it" }, level?.let(::dbm)).joinToString(" "), rat, pci, level)

    /** A BSIC as one number, NCC × 8 + BCC. */
    private fun stationCode(cell: AsnNode): Int? {
        val network = (cell.child("ncc") ?: cell.child("networkColourCode"))?.value?.let(::small) ?: return null
        val station = (cell.child("bcc") ?: cell.child("baseStationColourCode"))?.value?.let(::small) ?: return null
        return network * 8 + station
    }

    /** A number or bit string of up to three bits. */
    private fun small(value: String): Int? = (value.toIntOrNull()?.takeIf { it in 0..7 } ?: ReadableTree.bits(value)?.takeIf { it.second == 3 }?.first?.toInt())

    /** "262-02" as MCC × 1000 + MNC; −1 for none. */
    private fun networkOf(plmn: String?): Int {
        val country = plmn?.substringBefore('-')?.trim()?.toIntOrNull() ?: return -1
        return plmn.substringAfter('-', "").trim().toIntOrNull()?.let { country * 1000 + it } ?: -1
    }

    private fun networksOf(plmns: List<String>): Set<Int> = plmns.mapTo(LinkedHashSet(2), ::networkOf).apply { remove(-1) }

    /** The channel a mobilityControlInfo names; EARFCNs past 65535 have a field of their own. */
    private fun lteTarget(mobility: AsnNode): Int? =
        (mobility.child("carrierFreq-v9e0")?.child("dl-CarrierFreq-v9e0") ?: mobility.child("carrierFreq")?.child("dl-CarrierFreq"))?.value?.toIntOrNull()

    /**
     * Reported RSRP (TS 36.133 table 9.1.4-1, 38.133 table 10.1.6.1-1): the lower edge of its 1 dB step, as events use.
     */
    private fun lteDbm(reported: Int): Int = reported - 141

    private fun nrDbm(reported: Int): Int = reported - 157

    private fun lteRsrp(reported: Int): String = dbm(lteDbm(reported))

    private fun nrRsrp(reported: Int): String = dbm(nrDbm(reported))

    private fun dbm(level: Int): String = "$level dBm".replace('-', '−')

    /** A quality in half dB: "−9 dB", "−13.5 dB". */
    private fun decibels(halves: Int): String = ((if (halves % 2 == 0) (halves / 2).toString() else (halves / 2.0).toString()) + " dB").replace('-', '−')

    private fun cell(parts: List<String>, out: MutableList<MessageFact>, named: NamedCell? = null) {
        if (parts.isNotEmpty()) out += MessageFact(FactKind.CELL, parts.joinToString(" · "), cells = listOfNotNull(named))
    }

    private fun cause(value: String, out: MutableList<MessageFact>) {
        val kind = when {
            value == "emergency" -> FactKind.CAUSE_EMERGENCY
            value == "highPriorityAccess" || value.startsWith("mps-") || value.startsWith("mcs-") -> FactKind.CAUSE_PRIORITY
            value == "mt-Access" -> FactKind.CAUSE_ANSWER
            value == "mo-Signalling" -> FactKind.CAUSE_SIGNALLING
            value == "mo-Data" -> FactKind.CAUSE_DATA
            value.startsWith("delayTolerantAccess") -> FactKind.CAUSE_DELAY_TOLERANT
            value.startsWith("mo-VoiceCall") -> FactKind.CAUSE_VOICE
            value.startsWith("mo-VideoCall") -> FactKind.CAUSE_VIDEO
            value.startsWith("mo-SMS") -> FactKind.CAUSE_SMS
            value == "rna-Update" -> FactKind.CAUSE_AREA_UPDATE
            else -> return
        }
        out += MessageFact(kind)
    }

    private fun drop(value: String, out: MutableList<MessageFact>) {
        out += MessageFact(
            when (value) {
                "handoverFailure" -> FactKind.DROP_HANDOVER
                "reconfigurationFailure" -> FactKind.DROP_RECONFIGURATION
                else -> FactKind.DROP
            },
        )
    }

    /**
     * eea0…eea3 / nea0…nea3 and eia0…eia3 / nia0…nia3 as RRC and NAS name them (NAS "EEA2" lowercased). [layer] goes
     * into the fact: an attach shows both commands with the same algorithm, RRC's for the radio link, NAS's end to end.
     */
    private fun security(layer: String, ciphering: String?, integrity: String?, out: MutableList<MessageFact>) {
        when (ciphering?.take(4)?.lastOrNull()) {
            '0' -> out += MessageFact(FactKind.NO_CIPHERING, layer)
            '1' -> out += MessageFact(FactKind.CIPHERING, layer, "SNOW 3G")
            '2' -> out += MessageFact(FactKind.CIPHERING, layer, "AES")
            '3' -> out += MessageFact(FactKind.CIPHERING, layer, "ZUC")
        }
        if (integrity?.take(4)?.lastOrNull() == '0') out += MessageFact(FactKind.NO_INTEGRITY, layer)
    }

    private fun scgFailure(value: String, out: MutableList<MessageFact>) {
        out += when (value) {
            "t310-Expiry" -> MessageFact(FactKind.NR_LOST_SIGNAL)
            "randomAccessProblem" -> MessageFact(FactKind.NR_LOST_RACH)
            "rlc-MaxNumRetx" -> MessageFact(FactKind.NR_LOST_RLC)
            "synchReconfigFailureSCG", "synchReconfigFailure-SCG" -> MessageFact(FactKind.NR_FAILED_SYNC)
            "scg-reconfigFailure", "scg-ReconfigFailure" -> MessageFact(FactKind.NR_FAILED_CONFIG)
            else -> MessageFact(FactKind.NR_LOST, failureToken(value))
        }
    }

    /** A failure type as a short token: "T310", "RACH", "RLC", else the field's value. */
    private fun failureToken(value: String): String = when (value) {
        "t310-Expiry" -> "T310"
        "t312-Expiry", "t312-Expiry-r16" -> "T312"
        "randomAccessProblem" -> "RACH"
        "rlc-MaxNumRetx" -> "RLC"
        else -> value
    }

    /** Target of a reconfigurationWithSync: "n78 · PCI 748 · 90 MHz"; without common config, the previous cell. */
    private fun nrSync(kind: FactKind, sync: AsnNode, sim: Int): MessageFact =
        synced(sync, sim).let { MessageFact(kind, it?.text ?: "NR", cells = listOfNotNull(it?.cell)) }

    private fun synced(sync: AsnNode, sim: Int): SyncedCell? {
        val common = sync.child("spCellConfigCommon") ?: return nrCells[sim]
        nrOwnBands.remove(sim)
        val downlink = common.find("frequencyInfoDL")
        val band = downlink?.child("frequencyBandList")?.children?.firstOrNull()?.let { bandOf(it) }
        val ssb = downlink?.child("absoluteFrequencySSB")?.value?.toLongOrNull()
        val width = downlink?.child("scs-SpecificCarrierList")?.children?.firstOrNull()?.let { widthMhz(band, it) }
        val pci = common.child("physCellId")?.value
        val text = listOfNotNull(band?.let { "n$it" } ?: ssb?.let { nrBandLabelForArfcn(it) }, pci?.let { "PCI $it" }, width?.let { "$it MHz" }).joinToString(" · ")
        return SyncedCell(text.ifEmpty { "NR" }, cellAt(Rat.NR, ssb?.toInt(), pci, band = band).firstOrNull()).also { nrCells[sim] = it }
    }

    /** NR CA in a cell group: added cells (with band) and released ones. */
    private fun nrAggregation(tree: AsnNode, sim: Int, out: MutableList<MessageFact>) {
        val cells = nrSecondaries.getOrPut(sim) { HashMap() }
        val released = tree.find("sCellToReleaseList")?.children.orEmpty().map { item -> item.value?.toIntOrNull()?.let { index -> cells.remove(index) } }
        val addedCells = ArrayList<NamedCell>()
        val added = tree.find("sCellToAddModList")?.children.orEmpty().mapNotNull { item ->
            val common = item.find("sCellConfigCommon") ?: return@mapNotNull null
            val downlink = common.find("frequencyInfoDL")
            val band = downlink?.child("frequencyBandList")?.children?.firstOrNull()?.let { bandOf(it) }
            val ssb = downlink?.child("absoluteFrequencySSB")?.value?.toLongOrNull()
            val label = band?.let { "n$it" } ?: ssb?.let { nrBandLabelForArfcn(it) } ?: "NR"
            addedCells += cellAt(Rat.NR, ssb?.toInt(), common.child("physCellId")?.value, band = band)
            item.child("sCellIndex")?.value?.toIntOrNull()?.let { cells[it] = label }
            val width = downlink?.child("scs-SpecificCarrierList")?.children?.firstOrNull()?.let { widthMhz(band, it) }
            // "DSS": the carrier is shared with LTE, and the cell tells the phone to rate-match around LTE CRS.
            val more = listOfNotNull(width?.let { "$it MHz" }, "DSS".takeIf { sharedWithLte(item) != null })
            "+" + label + if (more.isEmpty()) "" else " (${more.joinToString(", ")})"
        }
        aggregation(FactKind.NR_CA, FactKind.NR_CA_RELEASED, added, released, addedCells, out)
    }

    /**
     * Released cells (by the band they were added with, or as a count if added before the log began), then added ones.
     */
    private fun aggregation(kind: FactKind, releasedKind: FactKind, added: List<String>, released: List<String?>, cells: List<NamedCell>, out: MutableList<MessageFact>) {
        if (released.isNotEmpty()) out += MessageFact(releasedKind, if (released.all { it != null }) released.joinToString(" ") { "−$it" } else "−${released.size}")
        if (added.isNotEmpty()) out += MessageFact(kind, added.joinToString(" "), cells = cells)
    }

    /**
     * Speed-limiting settings in a PCell's dedicated configuration (DL/UL 256QAM tables, DL layers, UL MIMO, NR UL
     * waveform), reported on every message that sets them: a fact shown only once would look missing on later
     * connections. Stateless: only what the message itself carries.
     */
    private fun link(nr: Boolean, dedicated: AsnNode?, out: MutableList<MessageFact>) {
        dedicated ?: return
        val parts = ArrayList<String>(3)
        if (nr) {
            // Each BWP has its own PDSCH/PUSCH configuration (the initial one often lacks the table); read by fixed
            // path, as the configuration is large and searching it per message is costly.
            fun shared(holder: AsnNode?, initial: String, added: String, config: String): List<AsnNode> =
                (listOfNotNull(holder?.child(initial)) + holder?.child(added)?.children.orEmpty().mapNotNull { it.child("bwp-Dedicated") })
                    .mapNotNull { part -> part.child(config)?.let { it.child("setup") ?: it } }
            val down = shared(dedicated, "initialDownlinkBWP", "downlinkBWP-ToAddModList", "pdsch-Config")
            val up = shared(dedicated.child("uplinkConfig"), "initialUplinkBWP", "uplinkBWP-ToAddModList", "pusch-Config")
            if (down.any { it.child("mcs-Table-r17")?.value == "qam1024" }) parts += "↓1024QAM"
            else if (down.any { it.child("mcs-Table")?.value == "qam256" }) parts += "↓256QAM"
            // Max DL MIMO layers where the cell gives them (Rel-16): "4×4", as for CA.
            dedicated.child("pdsch-ServingCellConfig")?.let { it.child("setup") ?: it }?.child("maxMIMO-Layers")?.value?.toIntOrNull()
                ?.takeIf { it > 1 }?.let { parts += "↓$it×$it" }
            // The UL MCS table depends on the waveform: mcs-TableTransformPrecoder with the transform precoder on
            // (DFT-s-OFDM), mcs-Table with it off; if unspecified, the RACH configuration's choice applies.
            fun to256(config: AsnNode): Boolean {
                val plain = config.child("mcs-Table")?.value == "qam256"
                val precoded = config.child("mcs-TableTransformPrecoder")?.value == "qam256"
                return when (config.child("transformPrecoder")?.value) {
                    "enabled" -> precoded
                    "disabled" -> plain
                    else -> plain || precoded
                }
            }
            if (up.any(::to256)) parts += "↑256QAM"
            if (up.any { (it.child("maxRank")?.value?.toIntOrNull() ?: 1) > 1 }) parts += "↑MIMO"
            // UL waveform: DFT-s-OFDM (transform precoder on) reaches further, CP-OFDM carries more. Networks switch
            // with signal conditions, using a message that carries nothing else.
            when (up.mapNotNull { it.child("transformPrecoder")?.value }.toSet()) {
                setOf("enabled") -> parts += "↑DFT-s-OFDM"
                setOf("disabled") -> parts += "↑CP-OFDM"
            }
        } else {
            // LTE: DL 256QAM CQI table (Rel-12) or 1024QAM (Rel-15); UL 256QAM setup or release (Rel-14).
            if (dedicated.find("altCQI-Table-1024QAM-r15") != null) parts += "↓1024QAM"
            else if (dedicated.find("altCQI-Table-r12") != null) parts += "↓256QAM"
            dedicated.find("enable256QAM-r14")?.children?.firstOrNull()?.let { parts += if (it.name == "setup") "↑256QAM" else "↑256QAM off" }
        }
        if (parts.isNotEmpty()) out += MessageFact(if (nr) FactKind.NR_LINK else FactKind.LTE_LINK, parts.joinToString(" · "))
    }

    /**
     * Other link settings in a cell group configuration, each reported on the message that sets it: DSS on the PCell
     * carrier, SRS antenna switching, multiple BWPs, and the max rank of each carrier's CSI reports. [group] is the
     * message's NR part: an NR reconfiguration or setup, or LTE's nr-Config-r15.
     */
    private fun nrServing(group: AsnNode, sim: Int, out: MutableList<MessageFact>) {
        val primary = group.find("spCellConfig")
        val dedicated = primary?.child("spCellConfigDedicated")
        (dedicated?.let(::sharedWithLte) ?: primary?.child("reconfigurationWithSync")?.child("spCellConfigCommon")?.let(::sharedWithLte))
            ?.let { out += MessageFact(FactKind.NR_DSS, it) }
        val uplink = dedicated?.child("uplinkConfig")
        (listOfNotNull(uplink?.child("initialUplinkBWP")) + uplink?.child("uplinkBWP-ToAddModList")?.children.orEmpty().mapNotNull { it.child("bwp-Dedicated") })
            .firstNotNullOfOrNull { part -> part.child("srs-Config")?.let { it.child("setup") ?: it }?.let(::antennaSwitching) }
            ?.let { out += MessageFact(FactKind.NR_SRS_SWITCHING, it) }
        // UL Tx switching between two carriers (Rel-16): configured for a cell, with the group's mode
        // (38.331 uplinkTxSwitchingOption-r16: switchedUL or dualUL).
        val switching = group.find("uplinkTxSwitching-r16")?.let { it.child("release") == null } == true
        val way = group.find("uplinkTxSwitchingOption-r16")?.value
        if (switching || way != null) out += way?.let { MessageFact(FactKind.UL_TX_SWITCH_ON_AS, it) } ?: MessageFact(FactKind.UL_TX_SWITCH_ON)
        // More than one BWP besides the initial one: each with its bandwidth, and the first active one.
        val parts = dedicated?.child("downlinkBWP-ToAddModList")?.children.orEmpty()
        if (parts.size > 1) {
            val listed = parts.mapNotNull { part ->
                val id = part.child("bwp-Id")?.value ?: return@mapNotNull null
                val generic = part.child("bwp-Common")?.child("genericParameters")
                val blocks = generic?.child("locationAndBandwidth")?.value?.toIntOrNull()?.let(::bwpBlocks)
                val spacing = generic?.child("subcarrierSpacing")?.value?.removePrefix("kHz")?.toIntOrNull()
                val width = if (blocks != null && spacing != null) WIDTHS_MHZ.firstOrNull { nrMaxResourceBlocks(if (spacing >= 120) 2 else 1, spacing, it) == blocks } else null
                id + (width?.let { ": $it MHz" } ?: blocks?.let { ": $it RB" }.orEmpty())
            }.joinToString(" · ")
            val first = dedicated?.child("firstActiveDownlinkBWP-Id")?.value
            if (listed.isNotEmpty()) out += if (first != null) MessageFact(FactKind.NR_BWPS_FIRST, listed, first) else MessageFact(FactKind.NR_BWPS, listed)
        }
        // Rank: the codebook restricts reportable ranks (38.331 typeI-SinglePanel-ri-Restriction, one bit per rank,
        // lowest = one layer), and the network sends no more layers than reported. The bitmap has 8 bits regardless of
        // ports, so the port count also caps it (38.214 5.2.2.2.1): Telekom.de allows all four ranks on its two-port n1
        // cells, which carry two. A report gives its carrier, else the cell holding it; carriers are named by band
        // where the log saw them added.
        val own = primary?.child("servCellIndex")?.value?.toIntOrNull() ?: 0
        // The cell's band: from its carrier's measurement object (servingCellMO, in this or an earlier message), else
        // from the last sync naming the cell.
        dedicated?.child("servingCellMO")?.value?.toIntOrNull()?.let { id ->
            val listed = group.find("measConfig")?.child("measObjectToAddModList")?.children?.firstOrNull { it.child("measObjectId")?.value?.toIntOrNull() == id }
            (listed?.child("measObject")?.children?.firstOrNull()?.let(::measuredCarrier) ?: nrMeasurements[sim]?.carriers?.get(id))
                ?.label?.takeIf { it.startsWith("n") }?.let { nrOwnBands[sim] = it }
        }
        val ownBand = nrOwnBands[sim] ?: nrCells[sim]?.text?.substringBefore(" · ")?.takeIf { it.startsWith("n") }
        val limits = java.util.TreeMap<Int, Int>()
        fun reports(config: AsnNode?, owner: Int) {
            config?.child("csi-MeasConfig")?.let { it.child("setup") ?: it }?.child("csi-ReportConfigToAddModList")?.children?.forEach { report ->
                val allowed = report.find("typeI-SinglePanel-ri-Restriction")?.value?.let(ReadableTree::bits)?.first ?: return@forEach
                val ports = singlePanelPorts(report.child("codebookConfig"))
                val rank = (64 - java.lang.Long.numberOfLeadingZeros(allowed)).let { if (ports > 0) minOf(it, ports) else it }
                val cell = report.child("carrier")?.value?.toIntOrNull() ?: owner
                if (rank > 0 && rank > (limits[cell] ?: 0)) limits[cell] = rank
            }
        }
        reports(dedicated, own)
        group.find("sCellToAddModList")?.children?.forEach { item -> item.child("sCellIndex")?.value?.toIntOrNull()?.let { reports(item.child("sCellConfigDedicated"), it) } }
        if (limits.isNotEmpty()) {
            val alone = limits.size == 1
            val text = (listOfNotNull(limits[own]?.let { own to it }) + limits.entries.filter { it.key != own }.map { it.key to it.value }).joinToString(" · ") { (cell, rank) ->
                val label = if (cell == own) ownBand ?: "SpCell".takeUnless { alone }
                else nrSecondaries[sim]?.get(cell) ?: "SCell $cell"
                listOfNotNull(label, "≤$rank").joinToString(" ")
            }
            out += MessageFact(FactKind.NR_RANK, text)
        }
    }

    /**
     * Bandwidth (MHz) of the LTE carrier an NR cell shares (DSS), from the LTE CRS pattern to rate-match around
     * (38.331 lte-CRS-ToMatchAround, or Rel-16's list of patterns).
     */
    private fun sharedWithLte(config: AsnNode): String? =
        (config.find("lte-CRS-ToMatchAround") ?: config.find("lte-CRS-PatternList1-r16"))?.find("carrierBandwidthDL")?.value?.let { LTE_WIDTHS[it] }

    /**
     * SRS antenna switching as "1T4R": the phone sounds from each receive antenna in turn so the cell learns the DL
     * channel (38.214 6.2.1.2). A resource set of one type (periodic, aperiodic…) has one resource per turn, each
     * sounding from as many ports as the phone transmits with. Null if there is no switching (as many Tx as Rx) or the
     * message has the sets without their resources.
     */
    private fun antennaSwitching(srs: AsnNode): String? {
        val sets = srs.child("srs-ResourceSetToAddModList")?.children.orEmpty().filter { it.child("usage")?.value == "antennaSwitching" }
        val turns = sets.groupBy { it.child("resourceType")?.children?.firstOrNull()?.name }
            .values.map { kind -> kind.flatMap { set -> set.child("srs-ResourceIdList")?.children.orEmpty().mapNotNull { it.value } }.toSet() }
            .maxByOrNull { it.size } ?: return null
        val ports = srs.child("srs-ResourceToAddModList")?.children.orEmpty().filter { it.child("srs-ResourceId")?.value in turns }
            .mapNotNull { it.child("nrofSRS-Ports")?.value?.filter(Char::isDigit)?.toIntOrNull() }.maxOrNull() ?: return null
        val receive = ports * turns.size
        return if (receive > ports) "${ports}T${receive}R" else null
    }

    /** A sync's TDD pattern, reported when it differs from the SIM's previous NR cell. */
    private fun pattern(sim: Int, sync: AsnNode, out: MutableList<MessageFact>) {
        changed(nrPattern, sim, tddPattern(sync.child("spCellConfigCommon")))?.let { out += MessageFact(FactKind.TDD_PATTERN, it) }
    }

    /**
     * A TDD carrier's slots as letters ("DDDSU": downlink, special, uplink) from tdd-UL-DL-ConfigurationCommon: a
     * pattern's period has as many slots as its SCS gives, DL first and UL last; a second pattern follows the first.
     * Long patterns are shown as counts.
     */
    private fun tddPattern(config: AsnNode?): String? {
        val tdd = config?.find("tdd-UL-DL-ConfigurationCommon") ?: return null
        val spacing = tdd.child("referenceSubcarrierSpacing")?.value?.removePrefix("kHz")?.toIntOrNull() ?: return null
        val patterns = listOfNotNull(tdd.child("pattern1"), tdd.child("pattern2")).mapNotNull { pattern ->
            val period = (pattern.child("dl-UL-TransmissionPeriodicity-v1530") ?: pattern.child("dl-UL-TransmissionPeriodicity"))
                ?.value?.removePrefix("ms")?.replace('p', '.')?.toDoubleOrNull() ?: return@mapNotNull null
            val slots = Math.round(period * spacing / 15).toInt()
            val down = pattern.child("nrofDownlinkSlots")?.value?.toIntOrNull() ?: return@mapNotNull null
            val up = pattern.child("nrofUplinkSlots")?.value?.toIntOrNull() ?: return@mapNotNull null
            val shared = slots - down - up
            if (shared < 0) return@mapNotNull null
            if (slots <= 10) "D".repeat(down) + "S".repeat(shared) + "U".repeat(up) else "${down}D ${shared}S ${up}U"
        }
        return patterns.joinToString(" + ").ifEmpty { null }
    }

    /** A band list entry: the band itself (MultiFrequencyBandListNR) or an NR-MultiBandInfo containing it. */
    private fun bandOf(entry: AsnNode): Int? = (entry.value ?: entry.child("freqBandIndicatorNR")?.value)?.toIntOrNull()

    /** Carrier bandwidth in MHz from RBs and SCS (TS 38.101 tables). */
    private fun widthMhz(band: Int?, carrier: AsnNode): Int? {
        val blocks = carrier.child("carrierBandwidth")?.value?.toIntOrNull() ?: return null
        val spacing = carrier.child("subcarrierSpacing")?.value?.removePrefix("kHz")?.toIntOrNull() ?: return null
        val range = if (band != null && band >= 257) 2 else 1
        return WIDTHS_MHZ.firstOrNull { nrMaxResourceBlocks(range, spacing, it) == blocks }
    }

    private fun lteLabel(earfcn: Int): String = lteBandForEarfcn(earfcn)?.let { "B$it" } ?: "LTE $earfcn"

    private fun lteCarrier(earfcn: Int): String = lteBandForEarfcn(earfcn)?.let { "B$it · $earfcn" } ?: "LTE $earfcn"

    private fun nrLabel(arfcn: Long, band: Int? = null): String = band?.let { "n$it" } ?: nrBandLabelForArfcn(arfcn) ?: "NR $arfcn"

    private fun nrCarrier(arfcn: Long): String = "${nrLabel(arfcn)} · $arfcn"

    /** Every band the message lists for the carrier's channel, else its one label. */
    private fun carrierLabels(carrier: NamedCarrier): List<String> =
        if (carrier.rat == Rat.NR && carrier.bands.size > 1) carrier.bands.map { "n$it" } else listOf(carrierLabel(carrier))

    private fun carrierLabel(carrier: NamedCarrier): String = when (carrier.rat) {
        Rat.NR -> carrier.band?.let { "n$it" } ?: nrLabel(carrier.channel.toLong())
        Rat.LTE -> carrier.band?.let { "B$it" } ?: "LTE ${carrier.channel}"
        Rat.WCDMA -> wcdmaBandForUarfcn(carrier.channel)?.let { "B$it" } ?: carrier.channel.toString()
        else -> carrier.channel.toString()
    }

    /** A GSM ARFCN's band: "900", "1800"; 512–810 is 1800 or 1900 per the band indicator. */
    private fun gsmLabel(arfcn: Int?, indicator: String?): String {
        arfcn ?: return ""
        if (arfcn in 512..810) return if (indicator == "pcs1900") "1900" else "1800"
        return gsmBandForArfcn(arfcn)?.toString() ?: arfcn.toString()
    }

    private fun ratName(target: String?): String? = when (target) {
        "utra" -> "3G"
        "geran" -> "2G"
        "nr" -> "5G"
        "eutra" -> "LTE"
        null -> null
        else -> if (target.startsWith("cdma2000")) "CDMA" else null
    }

    private fun priority(item: AsnNode, field: String): Double? {
        val whole = item.child(field)?.value?.toIntOrNull() ?: return null
        val tenths = item.children.firstOrNull { it.name.startsWith("cellReselectionSubPriority") }?.value?.removePrefix("oDot")?.toIntOrNull() ?: 0
        return whole + tenths / 10.0
    }

    /** "0.95" from p95: the pass rate in percent. */
    private fun pass(node: AsnNode, field: String): String = node.child(field)?.value?.removePrefix("p")?.toIntOrNull()?.toString() ?: "?"

    private fun plmnList(identities: List<AsnNode>): List<String> {
        var mcc: String? = null
        return identities.mapNotNull { identity ->
            // An omitted MCC repeats the previous one (36.331 PLMN-Identity).
            mcc = digits(identity.child("mcc")) ?: mcc
            val mnc = digits(identity.child("mnc")) ?: return@mapNotNull null
            mcc?.let { "$it-$mnc" }
        }
    }

    private fun digits(node: AsnNode?): String? = node?.children?.takeIf { it.isNotEmpty() }?.joinToString("") { it.value.orEmpty() }?.takeIf { it.all(Char::isDigit) }

    private fun shortApn(apn: String): String = apn.replace(Regex("\\.mnc\\d+\\.mcc\\d+\\.gprs$", RegexOption.IGNORE_CASE), "")

    private fun AsnNode.child(name: String): AsnNode? = children.firstOrNull { it.name == name }

    companion object {
        private val LTE_RRC = setOf(
            "System Information Block Type 1", "System Information", "RRC Connection Request", "RRC Connection Resume Request", "RRC Connection Reject",
            "RRC Connection Reestablishment Request", "Security Mode Command", "RRC Connection Release", "RRC Connection Reconfiguration",
            "Mobility From EUTRA Command", "SCG Failure Information NR", "Measurement Report", "UL Information Transfer MRDC", "Master Information Block",
            "UE Assistance Information", "Failure Information",
            "UE Information Response", "Paging", "UE Capability Enquiry", "UE Capability Information", "UE Information Request",
            "RRC Connection Setup Complete", "RRC Connection Reconfiguration Complete", "RRC Connection Reestablishment Complete", "RRC Connection Resume Complete",
        )
        private val NR_RRC = setOf(
            "MIB", "SIB1", "System Information", "SIB2", "SIB4", "SIB5", "RRC Setup Request", "RRC Setup", "RRC Resume Request", "RRC Resume Request 1", "RRC Reject",
            "RRC Reestablishment Request", "Security Mode Command", "RRC Release", "RRC Reconfiguration", "RRC Reconfiguration (PDU)",
            "SCG Failure Information", "MCG Failure Information", "Mobility From NR Command", "Measurement Report", "Paging",
            "UE Capability Enquiry", "Radio Bearer Config (PDU)", "UE Information Response", "UE Assistance Information", "Failure Information",
            "UE Capability Information", "UE Information Request",
            "RRC Setup Complete", "RRC Reconfiguration Complete", "RRC Reconfiguration Complete (PDU)", "RRC Reestablishment Complete", "RRC Resume Complete",
        )
        private val LTE_NAS = setOf(
            "Attach Accept", "Tracking Area Update Accept", "EMM Information", "Activate Default EPS Bearer Context Request",
            "Activate Dedicated EPS Bearer Context Request", "Extended Service Request", "CS Service Notification", "Tracking Area Update Request",
            "Security Mode Command", "Identity Request",
            "Attach Request", "Attach Reject", "Tracking Area Update Reject", "Service Reject", "Security Mode Reject", "Authentication Failure",
            "Detach Request", "PDN Connectivity Reject", "PDN Disconnect Reject", "Bearer Resource Allocation Reject",
            "Bearer Resource Modification Reject", "Activate Default EPS Bearer Context Reject", "Activate Dedicated EPS Bearer Context Reject",
            "Modify EPS Bearer Context Reject", "Deactivate EPS Bearer Context Request", "Modify EPS Bearer Context Request",
            "PDN Connectivity Request", "ESM Information Response", "Uplink NAS Transport", "Downlink NAS Transport",
        )
        private val GSM_RR = setOf(
            "System Information Type 3", "System Information Type 6", "Channel Request", "EGPRS Packet Channel Request",
            "Immediate Assignment Reject", "Channel Release",
            "Ciphering Mode Command", "Assignment Command", "Channel Mode Modify", "Handover Command", "Inter System To Utran Handover Command",
            "System Information Type 1", "System Information Type 2", "System Information Type 4", "System Information Type 13", "Immediate Assignment",
            "Physical Information", "Paging Request Type 1", "Paging Request Type 2", "Paging Request Type 3", "Handover Failure", "Assignment Failure",
        )
        /** The emergency service of an IMS emergency call: "urn:service:sos.ambulance" (RFC 5031, eCall per TS 24.229). */
        private val SOS_SERVICE = Regex("urn:service:sos\\.([a-z][a-z.-]*)", RegexOption.IGNORE_CASE)

        /** Services that 24.008's emergency category also has, under its names; the rest are shown as the URN says. */
        private val SOS_NAMES = mapOf(
            "police" to "police", "ambulance" to "ambulance", "fire" to "fire brigade", "marine" to "marine guard", "mountain" to "mountain rescue",
            "ecall.manual" to "manually initiated eCall", "ecall.automatic" to "automatically initiated eCall",
        )

        /** 2G/3G NAS messages that assign a new temporary identity. */
        private val GIVES_TMSI = setOf("Location Updating Accept", "TMSI Reallocation Command", "Attach Accept", "Routing Area Update Accept", "P-TMSI Reallocation Command")
        private val GSM_RMAC = setOf(
            "Packet Uplink Assignment", "Packet Downlink Assignment", "Packet Timeslot Reconfigure", "Packet Uplink Ack/Nack", "Packet Access Reject",
            "Packet Power Control/Timing Advance",
        )
        private val GSM_NAS = setOf(
            // MM
            "Location Updating Request", "Location Updating Reject", "CM Service Request", "CM Service Reject", "Identity Request",
            "Location Updating Accept", "TMSI Reallocation Command", "Attach Accept", "Routing Area Update Accept", "P-TMSI Reallocation Command", "Service Request",
            "Authentication Reject", "MM Information", "IMSI Detach Indication",
            // CC
            "Setup", "Emergency Setup", "Alerting", "Connect", "Disconnect", "Release", "Release Complete",
            // GMM
            "Attach Request", "Attach Reject", "Routing Area Update Request", "Routing Area Update Reject", "Detach Request",
            "Authentication and Ciphering Request", "Authentication and Ciphering Reject", "GMM Information", "Service Reject",
            // SM
            "Activate PDP Context Request", "Activate PDP Context Accept", "Activate PDP Context Reject", "Deactivate PDP Context Request",
            // SMS
            "CP-Data",
        )
        private val UMTS_RRC = setOf(
            "RRC Connection Request", "RRC Connection Reject", "RRC Connection Setup", "RRC Connection Release", "RRC Connection Release-CCCH",
            "Security Mode Command", "Cell Update", "Cell Update Confirm", "Cell Update Confirm-CCCH", "Radio Bearer Setup",
            "Radio Bearer Reconfiguration", "Radio Bearer Release", "Physical Channel Reconfiguration", "Transport Channel Reconfiguration",
            "Active Set Update", "Handover From UTRAN Command-GSM", "Handover From UTRAN Command-EUTRA", "Cell Change Order From UTRAN",
            "Initial Direct Transfer", "Uplink Direct Transfer", "Downlink Direct Transfer", "MIB", "SysInfoType 3", "SysInfoType 19",
            com.efira.app.modem.qc.L3.UMTS_EXTENSION_SIB,
            "System Information-BCH", "Handover From UTRAN Failure", "Cell Change Order From UTRAN Failure", "Radio Bearer Setup Failure",
            "Radio Bearer Reconfiguration Failure", "Radio Bearer Release Failure", "Physical Channel Reconfiguration Failure",
            "Transport Channel Reconfiguration Failure", "Active Set Update Failure", "UTRAN Mobility Information Failure",
            "Signalling Connection Release Indication", "Paging Type 1", "Paging Type 2",
        )

        /** LTE category fields, one per release; the phone's category is the highest given (36.306 4.1A). */
        private val CATEGORY_DOWN = listOf(
            "ue-Category", "ue-Category-v1020", "ue-Category-v1170", "ue-Category-v11a0", "ue-Category-v1250", "ue-CategoryDL-r12", "ue-CategoryDL-v1260",
            "ue-CategoryDL-v1310", "ue-CategoryDL-v1330", "ue-CategoryDL-v1350", "ue-CategoryDL-v1450", "ue-CategoryDL-v1460", "ue-CategoryDL-v1530", "ue-CategoryDL-v1610",
        )
        private val CATEGORY_UP = listOf(
            "ue-CategoryUL-r12", "ue-CategoryUL-v1310", "ue-CategoryUL-v1340", "ue-CategoryUL-v1350", "ue-CategoryUL-v1430", "ue-CategoryUL-v1430b", "ue-CategoryUL-v1530",
        )
        /** LTE TDD UL/DL configurations 0…6: one letter per subframe, "S" for special. */
        private val LTE_TDD = listOf("DSUUUDSUUU", "DSUUDDSUUD", "DSUDDDSUDD", "DSUUUDDDDD", "DSUUDDDDDD", "DSUDDDDDDD", "DSUUUDSUUD")
        private val LTE_WIDTHS = mapOf("n6" to "1.4", "n15" to "3", "n25" to "5", "n50" to "10", "n75" to "15", "n100" to "20")

        /** PDU session type names (24.501 §9.11.4.11). */
        private val SESSION_TYPES = mapOf(1 to "IPv4", 2 to "IPv6", 3 to "IPv4v6", 4 to "Unstructured", 5 to "Ethernet")

        /** The 39 bits of a 5G-S-TMSI in an RRC setup request (its rightmost). */
        private const val PART_MASK = (1L shl 39) - 1

        /** NR channel bandwidths, MHz. */
        private val WIDTHS_MHZ = listOf(5, 10, 15, 20, 25, 30, 35, 40, 45, 50, 60, 70, 80, 90, 100, 200, 400)

        /** Carriers ordered by priority on one line: "B7 › B3 › B1/B8". */
        internal fun ordered(items: List<Pair<String, Double?>>): String {
            if (items.all { it.second == null }) return items.map { it.first }.distinct().joinToString(" · ")
            val seen = HashSet<String>()
            return items.withIndex().sortedWith(compareByDescending<IndexedValue<Pair<String, Double?>>> { it.value.second ?: -1.0 }.thenBy { it.index })
                .groupBy { it.value.second }
                .values.mapNotNull { group -> group.map { it.value.first }.filter { seen.add(it) }.takeIf { it.isNotEmpty() }?.joinToString("/") }
                .joinToString(" › ")
        }
    }
}
