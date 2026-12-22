package com.efira.app.modem

import com.efira.app.modem.asn1.AsnNode
import com.efira.app.modem.qc.DiagEvent
import com.efira.app.modem.qc.DiagEvents
import com.efira.app.modem.qc.ImsCallState
import com.efira.app.modem.qc.L3Layer
import com.efira.app.modem.qc.L3Message
import com.efira.app.modem.qc.ModemLog
import com.efira.app.modem.qc.NrConnectionRnti
import com.efira.app.modem.qc.NrPrachSent
import com.efira.app.modem.qc.NrRachRecord
import com.efira.app.modem.qc.NrRachTrigger
import com.efira.app.modem.qc.NrRachTry
import com.efira.app.modem.qc.RachAttemptEnd
import com.efira.app.modem.qc.RachDelay
import com.efira.app.modem.qc.RachLog
import com.efira.app.modem.qc.RachMsg1
import com.efira.app.modem.qc.RachMsg2
import com.efira.app.modem.qc.RachMsg3
import com.efira.app.modem.qc.RachMsg4
import com.efira.app.modem.qc.RachTrigger
import com.efira.app.modem.qc.ShellEvent
import com.efira.app.modem.qc.ShellLinks

/** An event on a SIM's connection, named in the usual style (LTE_RACH_Msg1, ERRC_Connection_Setup_OK, TAU_Attempt…). */
class ModemEvent(
    /** System.currentTimeMillis(). */
    val at: Long,
    /** SIM slot (0-based). */
    val slot: Int,
    val title: String,
    val detail: String?,
)

/**
 * Named events from the modem's logs (root), in the modem's order: RACH, RRC connection, handovers, redirections,
 * EN-DC, CA, measurement gaps and events, registration, bearers, PDP contexts, IMS and calls (VoLTE, VoNR, CSFB,
 * 2G/3G), plus Qualcomm's own event reports. Per SIM it tracks connected state, measurement-to-event mapping, pending
 * procedures and the current call.
 */
class EventTracker(private val decode: (L3Message) -> AsnNode?) {
    /** What the measurement configuration set: measId → reportConfigId, and reportConfigId → the event it reports ("A3"). */
    private class Measurements {
        val reports = HashMap<Int, Int>()
        val triggers = HashMap<Int, String>()

        fun clear() {
            reports.clear()
            triggers.clear()
        }

        /** Applies a measConfig's lists (36.331 and 38.331 name them alike). Periodic reports have no event. */
        fun configure(config: AsnNode) {
            for (item in config.part("measIdToRemoveList")?.children.orEmpty()) item.value?.toIntOrNull()?.let(reports::remove)
            for (item in config.part("reportConfigToRemoveList")?.children.orEmpty()) item.value?.toIntOrNull()?.let(triggers::remove)
            for (item in config.part("reportConfigToAddModList")?.children.orEmpty()) {
                val id = item.part("reportConfigId")?.value?.toIntOrNull() ?: continue
                // "eventA3", "eventB1-NR-r15": the trigger's choice.
                val event = item.find("eventId")?.children?.firstOrNull()?.name?.removePrefix("event")?.replace('-', '_')
                if (event != null) triggers[id] = event else triggers.remove(id)
            }
            for (item in config.part("measIdToAddModList")?.children.orEmpty()) {
                val id = item.part("measId")?.value?.toIntOrNull() ?: continue
                reports[id] = item.part("reportConfigId")?.value?.toIntOrNull() ?: continue
            }
        }

        /** The event a report for [measId] answers, if it was configured for one. */
        fun event(measId: Int): String? = triggers[reports[measId] ?: return null]
    }

    /**
     * A call's progress from its signalling: direction, technology, and how far it got. An IMS call's technology follows
     * the access the phone names in its SIP, which changes at a handover between Wi-Fi and the mobile network.
     * [modem]: an IMS call the modem's own states told of before any SIP of it (MediaTek); its INVITE, if one comes,
     * gives it [sipId].
     */
    private class Call(val outgoing: Boolean, var tech: String, var sipId: String?, val at: Long, val modem: Boolean = false) {
        /** SIP: the INVITE got any response (stopping Timer B). */
        var answered = false
        var setup = false
        var alerting = false
        var connected = false

        /** CSFB: the phone has left LTE for the call. */
        var left = false

        /** The modem said the IMS call is over; its end waits [MODEM_END_MS] for a SIP end, which names more. */
        var ended: Ended? = null

        /** A 2G/3G call (CSFB's too). */
        val cs: Boolean get() = sipId == null && !modem

        val prefix: String get() = if (outgoing) "Outgoing_Call_" else "Incoming_Call_"
    }

    /** An IMS call's end as the modem told it: when, "Drop" / "Failure" / "Complete", who ended it and why, in words. */
    private class Ended(val at: Long, val outcome: String, val side: String?, val why: String?)

    /** A REGISTER awaiting its response; [off]: a deregistration (expires 0). */
    private class Registration(val callId: String?, val off: Boolean) {
        /** The network challenged it (401/407): the REGISTER resent with credentials is the same attempt. */
        var challenged = false
    }

    private class Sim {
        /** RRC connected; null until a message says. */
        var connected: Boolean? = null

        /** When the last 5G registration request was sent. */
        var registering = Long.MIN_VALUE / 2

        /** Pending handovers: within LTE, within NR, and NR to LTE. */
        var handover = false
        var nrHandover = false
        var toLte = false

        val lte = Measurements()
        val nr = Measurements()

        /** The EN-DC leg is up per signalling: the next sync reconfiguration of its SpCell is a change. */
        var scg = false

        /** Pending EN-DC leg change (Addition, Modify, Removal) and its cell. */
        var scgChange: String? = null
        var scgCell: String? = null

        /** SCells ordered (their cells), awaiting completion. */
        var carriers: String? = null

        /** Released with redirection to the other RAT ([LTE_TO_NR], [NR_TO_LTE]), awaiting registration there. */
        var redirect: String? = null

        /** The S-TMSI from the last connection request: a paging for it targets this SIM. */
        var tmsi: String? = null

        /** The last dedicated message was NR (SA): a call now is VoNR. */
        var onNr = false

        /** IMS voice registration as Android reports it, and the access the phone's last REGISTER named. */
        var ims: ImsVoice? = null
        var registeredOver: ImsVoice? = null

        var call: Call? = null
        var registration: Registration? = null

        /** Event reports arrived for this SIM; the last one (a modem may send one twice in a millisecond). */
        var reports = false
        var lastReport: String? = null

        /** The last LTE cell report, listed or not: a legacy report and its _EXT_EARFCN twin are one event. */
        var lastCell: CellReport? = null

        /** Cells the modem's reports named as the new serving cell, newest last: readings leave those changes to them. */
        val named = ArrayDeque<Named>()

        /** LTE RLF cause from the modem's RLF event, and when; when the last reestablishment request was sent. */
        var rlfCause: String? = null
        var rlfAt = Long.MIN_VALUE / 2
        var reestablishedAt = Long.MIN_VALUE / 2

        fun forget() {
            handover = false
            rlfCause = null
            lte.clear()
            scgChange = null
            carriers = null
        }
    }

    private val sims = HashMap<Int, Sim>()

    /** Legacy LTE cell reports of the batch being read whose _EXT_EARFCN twin is the SIM's next cell report ([ahead]). */
    private val legacyAhead: MutableSet<DiagEvent> = java.util.Collections.newSetFromMap(java.util.IdentityHashMap())

    /** Timestamp of the log being processed. */
    private var now = 0L

    /** Whether the SIM is RRC connected, per signalling so far. */
    @Synchronized
    fun connected(slot: Int): Boolean? = sims[slot]?.connected

    /** Whether event reports arrived for the SIM; if so, they name its LTE cell selections and RAT changes. */
    @Synchronized
    fun reported(slot: Int): Boolean = sims[slot]?.reports == true

    /**
     * Whether the modem's reports named [cell] as the SIM's new serving cell (selection, reselection, redirection)
     * within [NAMED_MS] of [at]: the change seen in readings is then that event's.
     */
    @Synchronized
    fun named(slot: Int, cell: RadioCell, at: Long): Boolean {
        val channel = cell.arfcn ?: return false
        return sims[slot]?.named?.any {
            it.rat == cell.rat && it.channel and 0xFFFF == channel and 0xFFFF && (it.code == null || cell.pci == null || it.code == cell.pci) &&
                kotlin.math.abs(at - it.at) <= NAMED_MS
        } == true
    }

    /**
     * Looks over a batch of logs before they are read one by one: the modem sends a legacy LTE cell report (16-bit
     * EARFCN) and its _EXT_EARFCN twin together, mostly legacy first; the twin's 32-bit EARFCN is the right one above
     * 65535 (bands 66, 71…), so a legacy report that pairs with nothing before it is not listed when its twin is the
     * SIM's next cell report in the batch. Pairs as [listed] does, from each SIM's last report.
     */
    @Synchronized
    fun ahead(batch: List<ModemLog>) {
        legacyAhead.clear()
        val reports = batch.mapNotNull { log -> (log as? DiagEvent)?.let { event -> cellReport(event)?.let { event to it } } }
        val last = HashMap<Int, Pair<CellReport, Boolean>>()
        for ((i, item) in reports.withIndex()) {
            val (event, report) = item
            val (before, paired) = last[report.sim] ?: sims[report.sim - 1]?.lastCell?.let { it to it.paired } ?: (null to false)
            val pairs = before != null && !paired && before.twin(report)
            last[report.sim] = report to pairs
            if (pairs || report.ext) continue
            val next = reports.subList(i + 1, reports.size).firstOrNull { it.second.sim == report.sim }?.second
            if (next != null && next.ext && report.twin(next)) legacyAhead.add(event)
        }
    }

    @Synchronized
    fun on(log: ModemLog): List<ModemEvent> {
        val out = ArrayList<ModemEvent>(1)
        now = log.at
        expire(out)
        val add = { title: String, detail: String? -> out.add(ModemEvent(log.at, log.sim - 1, title, detail?.ifEmpty { null })); Unit }
        when (log) {
            is RachLog -> access(log, add)
            is L3Message -> message(sim(log.sim), log, add)
            is DiagEvent -> eventReport(sim(log.sim), log, add)
            // Without root: the event from the radio interface's log.
            is ShellEvent -> add(log.title, log.detail)
            is ImsCallState -> imsState(sim(log.sim), log, add)
            is com.efira.app.modem.qc.ImsVoiceLog -> sim(log.sim).ims = log.voice
            is ShellLinks, is com.efira.app.modem.qc.ShellStatsLog, is com.efira.app.modem.qc.AndroidNetLog, is com.efira.app.modem.qc.AndroidRatesLog, is com.efira.app.modem.qc.DataSimLog -> Unit
        }
        return out
    }

    private fun sim(number: Int): Sim = sims.getOrPut(number - 1) { Sim() }

    /** Call timers: an unanswered INVITE (SIP Timer B), a CSFB that never left LTE (T3417ext). */
    private fun expire(out: MutableList<ModemEvent>) {
        for ((slot, sim) in sims) {
            val call = sim.call ?: continue
            val end = call.ended
            if (end != null) {
                if (now - end.at >= MODEM_END_MS) {
                    out.add(ModemEvent(end.at, slot, call.prefix + end.outcome, join(call.tech, end.side, end.why)))
                    sim.call = null
                }
                continue
            }
            val (limit, why) = when {
                call.sipId != null && call.outgoing && !call.answered -> SIP_TIMER_B_MS to "SIP Timer B expired"
                call.tech == CSFB && !call.left && !call.connected -> CSFB_TIMER_MS to "T3417ext expired"
                else -> continue
            }
            if (now - call.at < limit) continue
            out.add(ModemEvent(call.at + limit, slot, call.prefix + "Failure", "${call.tech}, $why"))
            sim.call = null
        }
    }

    private fun access(log: RachLog, add: (String, String?) -> Unit) {
        when (log) {
            is RachTrigger -> add("LTE_RACH_Attempt", RachReason.of(log.reason)?.label)
            is RachMsg1 -> add("LTE_RACH_Msg1", join(log.preamble?.let { "Preamble $it" }, log.actualTxPower?.let { "$it dBm" }))
            is RachMsg2 -> add("LTE_RACH_Msg2", log.timingAdvance?.let { "TA $it" })
            is RachMsg3 -> add("LTE_RACH_Msg3", join(log.rbCount?.let { "$it RB" }, log.mcs?.let { "MCS $it" }))
            is RachMsg4 -> add("LTE_RACH_Msg4", if (log.passed == false) "contention lost" else null)
            is RachAttemptEnd -> when (val result = RachResult.of(log.result)) {
                null -> Unit
                RachResult.SUCCESS -> if (log.early) add("LTE_RACH_Msg2", log.timingAdvance?.let { "TA $it" }) else add("LTE_RACH_Attempt_OK", log.counter?.takeIf { it > 1 }?.let { "try $it" })
                else -> add("LTE_RACH_Attempt_Failure", join(result.label, log.counter?.let { "try $it" }))
            }
            // Qualcomm NR MAC random access as events; Shannon's NR RACH records (the other kinds) are not events.
            is NrRachTrigger -> {
                if (log.reason == NR_BEAM_FAILURE) add("NR_Beam_Failure", null)
                add("NR_RACH_Attempt", RachReason.ofNr(log.reason)?.label)
            }
            is NrRachTry -> {
                add("NR_RACH_Msg1", join(log.preamble?.let { "Preamble $it" }, log.ssb?.let { "SSB $it" }, log.counter?.takeIf { it > 1 }?.let { "try $it" }))
                if (log.answered) add("NR_RACH_Msg2", log.timingAdvance?.let { "TA $it" })
                // Contention: Msg3 sent after the response; Msg4 resolved it for this phone or another.
                val contended = log.answered && log.contentionFree == false
                if (contended && log.result in CONTENDED) add("NR_RACH_Msg3", null)
                if (log.resolved || (contended && log.result == 6)) add("NR_RACH_Msg4", if (log.result == 6) "contention lost" else null)
                when (log.result) {
                    0 -> add("NR_RACH_Success", log.counter?.takeIf { it > 1 }?.let { "try $it" })
                    5, 6 -> add("NR_RACH_Failure", if (log.result == 5) "contention timer expired" else "contention lost")
                    7 -> add("NR_RACH_Aborted", null)
                }
            }
            is NrRachRecord, is NrPrachSent, is NrConnectionRnti, is RachDelay -> Unit
        }
    }

    private fun message(sim: Sim, message: L3Message, add: (String, String?) -> Unit) {
        when (message.layer) {
            L3Layer.LTE_RRC -> lteRrc(sim, message, add)
            L3Layer.NR_RRC -> nrRrc(sim, message, add)
            L3Layer.SIP -> sip(sim, message, add)
            L3Layer.UMTS_RRC -> {
                sim.call?.left = true
                umts(message, add)
            }
            L3Layer.GSM_RR -> {
                sim.call?.left = true
                GSM_TURNS[message.name]?.let { add(it, null) }
            }
            L3Layer.GSM_MM, L3Layer.GSM_CC -> {
                sim.call?.left = true
                NAS_TURNS[message.name]?.let { add(it, message.detail) }
                csCall(sim, message, add)
            }
            else -> {
                // MediaTek logs the registration request both as sent and whole: one attempt.
                val again = message.name == REGISTRATION && message.at - sim.registering in 0..REGISTRATION_TWIN_MS
                if (message.name == REGISTRATION) sim.registering = message.at
                if (!again) NAS_TURNS[message.name]?.let { add(it, message.detail) }
                nas(sim, message, add)
            }
        }
    }

    // ── LTE RRC ──────────────────────────────────────────────────────────

    private fun lteRrc(sim: Sim, message: L3Message, add: (String, String?) -> Unit) {
        val cell = message.arfcn?.let { cell(it, message.pci) }
        // Any dedicated-channel message implies a connection.
        if (message.channel == "DL-DCCH" || message.channel == "UL-DCCH") {
            sim.connected = true
            sim.onNr = false
        }
        when (message.name) {
            "RRC Connection Request" -> {
                decode(message)?.find("s-TMSI")?.let { sim.tmsi = it.text() }
                add("ERRC_Connection_Attempt", cell)
            }
            "RRC Connection Setup Complete" -> {
                sim.forget()
                add("ERRC_Connection_Setup_OK", cell)
            }
            "RRC Connection Reject" -> add("ERRC_Connection_Setup_Failure", cell)
            "RRC Connection Release" -> {
                sim.connected = false
                sim.forget()
                sim.scg = false
                add("ERRC_Connection_Complete", message.detail)
                decode(message)?.find("redirectedCarrierInfo")?.children?.firstOrNull()?.let { lteRedirect(sim, it, add) }
            }
            "RRC Connection Reestablishment Request" -> {
                if (sim.handover) add("LTE_Handover_Failure", cell)
                if (sim.toLte) add("IRAT_NR_to_LTE_HO_Failure", cell)
                sim.scgChange?.let { add("NR_SCG_${it}_Failure", sim.scgCell) }
                sim.handover = false
                sim.toLte = false
                sim.scgChange = null
                sim.scg = false
                sim.reestablishedAt = message.at
                // The request has three causes, with "other failure" for a lost link; the modem's RLF event, if it
                // came for this failure, gives the reason.
                val cause = sim.rlfCause?.takeIf { (message.detail ?: OTHER_FAILURE) == OTHER_FAILURE && message.at - sim.rlfAt in 0..RLF_CAUSE_MS }
                sim.rlfCause = null
                add("LTE_Radio_Link_Failure", join(cause ?: message.detail, cell))
            }
            "RRC Connection Reestablishment Complete" -> add("ERRC_Reestablishment_OK", cell)
            "RRC Connection Reestablishment Reject" -> {
                sim.connected = false
                sim.forget()
                add("ERRC_Reestablishment_Failure", cell)
            }
            "Security Mode Failure" -> add("ERRC_Security_Mode_Failure", null)
            // EN-DC leg failure, with its type.
            "SCG Failure Information NR" -> scgFailure(sim, message, add)
            "Mobility From EUTRA Command" -> sim.call?.takeIf { it.tech == CSFB }?.left = true
            "RRC Connection Reconfiguration" -> reconfiguration(sim, message, add)
            "RRC Connection Reconfiguration Complete" -> {
                if (sim.handover) add("LTE_Handover_Complete", cell)
                if (sim.toLte) add("IRAT_NR_to_LTE_HO_Success", cell)
                sim.carriers?.let { add("LTE_CA_Success", it) }
                sim.scgChange?.let { change ->
                    add("NR_SCG_${change}_Success", sim.scgCell)
                    sim.scg = change != REMOVAL
                }
                sim.handover = false
                sim.toLte = false
                sim.carriers = null
                sim.scgChange = null
            }
            "Measurement Report" -> lteReport(sim, message, add)
            "Paging" -> paging(sim, message, add)
        }
    }

    /**
     * Reconfiguration contents that are events themselves or set up later ones: gaps, handover, measurements, SCells
     * added, EN-DC leg setup, change or release.
     */
    private fun reconfiguration(sim: Sim, message: L3Message, add: (String, String?) -> Unit) {
        val tree = decode(message) ?: return
        tree.find("measConfig")?.let { config ->
            sim.lte.configure(config)
            when (config.part("measGapConfig")?.children?.firstOrNull()?.name) {
                "setup" -> add("LTE_MeasGap_Setup", config.find("gapOffset")?.children?.firstOrNull()?.let { "${it.name} ${it.value.orEmpty()}".trim() })
                "release" -> add("LTE_MeasGap_Release", null)
            }
        }
        tree.find("mobilityControlInfo")?.let { target ->
            sim.handover = true
            add("LTE_Handover_Attempt", lteTarget(target) ?: message.arfcn?.let { cell(it, target.part("targetPhysCellId")?.value?.toIntOrNull()) })
        }
        tree.find("sCellToAddModList-r10")?.children?.takeIf { it.isNotEmpty() }?.let { added ->
            val cells = added.mapNotNull { scell ->
                val earfcn = (scell.find("dl-CarrierFreq-v1090") ?: scell.find("dl-CarrierFreq-r10"))?.value?.toIntOrNull() ?: return@mapNotNull null
                cell(earfcn, scell.find("physCellId-r10")?.value?.toIntOrNull())
            }.joinToString("; ")
            sim.carriers = cells
            add("LTE_CA_Init", cells)
        }
        val nr = tree.find("nr-Config-r15") ?: return
        when (nr.children.firstOrNull()?.name) {
            "release" -> {
                sim.scgChange = REMOVAL
                sim.scgCell = null
                add("NR_SCG_Removal_Attempt", null)
            }
            "setup" -> {
                // Sync reconfiguration of the SCG's SpCell: leg added (or re-added), or its cell changed.
                val sync = nr.find("secondaryCellGroup")?.find("reconfigurationWithSync") ?: return
                val change = if (!sim.scg || nr.find("endc-ReleaseAndAdd-r15")?.value == "true") ADDITION else MODIFY
                sim.scgChange = change
                sim.scgCell = nrCell(sync)
                add("NR_SCG_${change}_Attempt", sim.scgCell)
            }
        }
    }

    /** The EN-DC leg failed: any pending leg change failed with it. */
    private fun scgFailure(sim: Sim, message: L3Message, add: (String, String?) -> Unit) {
        sim.scgChange?.takeIf { it != REMOVAL }?.let { add("NR_SCG_${it}_Failure", sim.scgCell) }
        sim.scgChange = null
        sim.scg = false
        val tree = decode(message)
        add("NR_Radio_Link_Failure", (tree?.find("failureType-r15") ?: tree?.find("failureType"))?.value)
    }

    /** Release with redirection: to NR (followed until registration there), LTE, or 2G/3G for a call. */
    private fun lteRedirect(sim: Sim, target: AsnNode, add: (String, String?) -> Unit) {
        when {
            target.name.startsWith("nr") -> {
                sim.redirect = LTE_TO_NR
                add("IRAT_LTE_to_NR_Redirect_Request", target.find("carrierFreq-r15")?.value?.let { "ARFCN:$it" })
            }
            // With event reports, the redirection is named when the phone takes the cell.
            target.name.startsWith("eutra") -> if (!sim.reports) add("LTE_Cell_Redirection", target.value?.let { "EARFCN:$it" })
            target.name.startsWith("utra") || target.name.startsWith("geran") -> sim.call?.takeIf { it.tech == CSFB }?.left = true
        }
    }

    /** A measurement report is an event if its measurement was configured for one (A3, B1…). */
    private fun lteReport(sim: Sim, message: L3Message, add: (String, String?) -> Unit) {
        if (sim.lte.reports.isEmpty()) return
        val results = decode(message)?.find("measResults") ?: return
        val event = sim.lte.event(results.part("measId")?.value?.toIntOrNull() ?: return) ?: return
        val serving = results.children.firstOrNull { it.name.startsWith("measResultPCell") || it.name.startsWith("measResultServCell") }
        val neighbours = results.find("measResultListEUTRA")?.children.orEmpty().take(3).mapNotNull { neighbour ->
            val pci = neighbour.part("physCellId")?.value ?: return@mapNotNull null
            listOfNotNull("PCI $pci", neighbour.find("rsrpResult")?.value?.toIntOrNull()?.let(::rsrp)).joinToString(" ")
        }
        add("ERRC_Meas_Event_$event", join(serving?.part("rsrpResult")?.value?.toIntOrNull()?.let { "PCell ${rsrp(it)}" }, neighbours.joinToString(", ")))
    }

    /** A paging for this SIM's S-TMSI (from its connection request), with its domain. */
    private fun paging(sim: Sim, message: L3Message, add: (String, String?) -> Unit) {
        val mine = sim.tmsi ?: return
        val records = decode(message)?.find("pagingRecordList") ?: return
        val record = records.children.firstOrNull { it.find("s-TMSI")?.text() == mine } ?: return
        add("Paging", record.find("cn-Domain")?.value?.uppercase())
    }

    // ── NR RRC ───────────────────────────────────────────────────────────

    private fun nrRrc(sim: Sim, message: L3Message, add: (String, String?) -> Unit) {
        val cell = message.arfcn?.let { arfcn -> "ARFCN:$arfcn, PCI: ${message.pci}" }
        if (message.channel == "DL-DCCH" || message.channel == "UL-DCCH") sim.onNr = true
        // The network's dedicated messages mean a connection, as in LTE; the phone's alone do not (a log may hold its
        // reports without the network's side), and RRC Release ends it.
        if (message.channel == "DL-DCCH") sim.connected = true
        when (message.name) {
            "RRC Setup Request" -> add("NRRC_Connection_Attempt", cell)
            "RRC Setup Complete" -> {
                sim.nr.clear()
                sim.nrHandover = false
                add("NRRC_Connection_Setup_OK", cell)
            }
            "RRC Reject" -> add("NRRC_Connection_Setup_Failure", cell)
            "RRC Release" -> {
                sim.connected = false
                sim.nr.clear()
                sim.nrHandover = false
                add("NRRC_Connection_Complete", cell)
                decode(message)?.find("redirectedCarrierInfo")?.children?.firstOrNull()?.takeIf { it.name == "eutra" }?.let { target ->
                    sim.redirect = NR_TO_LTE
                    add("IRAT_NR_to_LTE_Redirect_Request", target.find("eutraFrequency")?.value?.let { "EARFCN:$it" })
                }
            }
            "RRC Reestablishment Request" -> {
                if (sim.nrHandover) add("NR_Handover_Failure", cell)
                if (sim.toLte) add("IRAT_NR_to_LTE_HO_Failure", cell)
                sim.nrHandover = false
                sim.toLte = false
                add("NR_Radio_Link_Failure", cell)
            }
            "SCG Failure Information" -> scgFailure(sim, message, add)
            "RRC Reconfiguration" -> {
                val tree = decode(message) ?: return
                tree.find("measConfig")?.let(sim.nr::configure)
                tree.find("masterCellGroup")?.find("reconfigurationWithSync")?.let { sync ->
                    sim.nrHandover = true
                    add("NR_Handover_Request", nrCell(sync))
                }
            }
            "RRC Reconfiguration Complete" -> if (sim.nrHandover) {
                sim.nrHandover = false
                add("NR_Handover_Success", cell)
            }
            "Mobility From NR Command" -> mobilityFromNr(sim, message, add)
            "Measurement Report" -> nrReport(sim, message, add)
        }
    }

    /** NR-to-LTE handover: the target comes from the LTE reconfiguration inside the command. */
    private fun mobilityFromNr(sim: Sim, message: L3Message, add: (String, String?) -> Unit) {
        val tree = decode(message) ?: return
        if (tree.find("targetRAT-Type")?.value != "eutra") return
        sim.toLte = true
        // The decoder expands the embedded LTE reconfiguration in place.
        add("IRAT_NR_to_LTE_HO_Request", tree.find("targetRAT-MessageContainer")?.find("mobilityControlInfo")?.let(::lteTarget))
    }

    private fun nrReport(sim: Sim, message: L3Message, add: (String, String?) -> Unit) {
        if (sim.nr.reports.isEmpty()) return
        val results = decode(message)?.find("measResults") ?: return
        val event = sim.nr.event(results.part("measId")?.value?.toIntOrNull() ?: return) ?: return
        val serving = results.find("measResultServingMOList")?.children?.firstOrNull()?.find("rsrp")?.value?.toIntOrNull()
        val neighbours = results.find("measResultListNR")?.children.orEmpty().take(3).mapNotNull { neighbour ->
            val pci = neighbour.part("physCellId")?.value ?: return@mapNotNull null
            listOfNotNull("PCI $pci", neighbour.find("rsrp")?.value?.toIntOrNull()?.let(::nrRsrp)).joinToString(" ")
        }
        add("NRRC_Meas_Event_$event", join(serving?.let { "SpCell ${nrRsrp(it)}" }, neighbours.joinToString(", ")))
    }

    // ── 3G RRC ───────────────────────────────────────────────────────────

    private fun umts(message: L3Message, add: (String, String?) -> Unit) {
        val cell = message.arfcn?.let { if (message.pci != null) "UARFCN:$it, PSC: ${message.pci}" else "UARFCN:$it" }
        when (message.name) {
            "RRC Connection Setup Complete" -> add("RRC_Connection_Established", cell)
            // Normal or abnormal by the release cause (L3 reads it); an unreadable cause is neither.
            "RRC Connection Release", "RRC Connection Release-CCCH" -> when (val cause = message.detail) {
                null -> Unit
                in UMTS_ABNORMAL -> add("RRC_Connection_Abnormal_Release", cause)
                else -> add("RRC_Connection_Normal_Release", cause)
            }
            "Radio Bearer Setup Complete" -> add("RRC_RB_Setup", cell)
            "Radio Bearer Setup Failure" -> add("RRC_RB_Setup_Failure", cell)
            "Active Set Update Complete" -> add("WCDMA_AS_Update", cell)
            "Active Set Update Failure" -> add("WCDMA_AS_Update_Failure", cell)
        }
    }

    // ── NAS ──────────────────────────────────────────────────────────────

    /** Events NAS adds beyond its own: CSFB calls, the end of a redirection, deregistration. */
    private fun nas(sim: Sim, message: L3Message, add: (String, String?) -> Unit) {
        when (message.name) {
            // Service type (TS 24.301 §9.9.3.27): a CSFB call, outgoing or incoming.
            "Extended Service Request" -> if (message.layer == L3Layer.LTE_EMM) {
                val sec = (message.pdu.getOrNull(0)?.toInt()?.and(0xFF) ?: 0) shr 4
                val at = if (sec == 1 || sec == 3) 8 else 2
                when (message.pdu.getOrNull(at)?.toInt()?.and(0x0F)) {
                    0, 2 -> csfb(sim, outgoing = true, add)
                    1 -> csfb(sim, outgoing = false, add)
                }
            }
            "Service Reject" -> if (message.layer == L3Layer.LTE_EMM) sim.call?.takeIf { it.tech == CSFB && !it.left }?.let { call ->
                add(call.prefix + "Failure", "CSFB, Service Reject")
                sim.call = null
            }
            "Deregistration Request (UE)" -> add("NR_Deregistration", "by the phone")
            "Deregistration Request (network)" -> add("NR_Deregistration", "by the network")
            "Registration Accept" -> redirected(sim, LTE_TO_NR, NR_TO_LTE, add)
            "Registration Reject" -> if (sim.redirect == LTE_TO_NR) {
                sim.redirect = null
                add("IRAT_LTE_to_NR_Redirect_Failure", null)
            }
            "Tracking Area Update Accept" -> redirected(sim, NR_TO_LTE, LTE_TO_NR, add)
            "Tracking Area Update Reject" -> if (sim.redirect == NR_TO_LTE) {
                sim.redirect = null
                add("IRAT_NR_to_LTE_Redirect_Failure", null)
            }
        }
    }

    /** Registration on a RAT: a redirection to it succeeded, one away from it failed. */
    private fun redirected(sim: Sim, worked: String, failed: String, add: (String, String?) -> Unit) {
        when (sim.redirect) {
            worked -> add("IRAT_${worked}_Redirect_Success", null)
            failed -> add("IRAT_${failed}_Redirect_Failure", null)
            else -> return
        }
        sim.redirect = null
    }

    private fun csfb(sim: Sim, outgoing: Boolean, add: (String, String?) -> Unit) {
        if (sim.call?.tech == CSFB) return
        settle(sim, add)
        val call = Call(outgoing, CSFB, null, now)
        sim.call = call
        add(call.prefix + "Attempt", CSFB)
    }

    // ── Calls ────────────────────────────────────────────────────────────

    /** A 2G/3G call from its MM and CC messages (TS 24.008); a CSFB call keeps that label. */
    private fun csCall(sim: Sim, message: L3Message, add: (String, String?) -> Unit) {
        val body = message.pdu
        val up = message.uplink == true
        when (message.name) {
            "CM Service Request" -> if (up && body.getOrNull(2)?.toInt()?.and(0x0F) in CS_CALL_SERVICES) csCallOf(sim, outgoing = true, add)
            "CM Service Reject" -> sim.call?.takeIf { it.cs && !it.connected }?.let { call ->
                add(call.prefix + "Failure", join(call.tech, "CM Service Reject", body.getOrNull(2)?.let { "cause ${it.toInt() and 0xFF}" }))
                sim.call = null
            }
            "Setup" -> {
                val call = csCallOf(sim, outgoing = up, add)
                if (!call.setup) {
                    call.setup = true
                    add(call.prefix + "Setup", call.tech)
                }
            }
            // From the other side: to the phone for an outgoing call, from it for an incoming one.
            "Alerting" -> sim.call?.takeIf { it.cs && it.outgoing != up && !it.alerting }?.let {
                it.alerting = true
                add(it.prefix + "Alerting", it.tech)
            }
            "Connect" -> sim.call?.takeIf { it.cs && it.outgoing != up && !it.connected }?.let {
                it.connected = true
                add(it.prefix + "Connected", it.tech)
            }
            "Disconnect", "Release", "Release Complete" -> sim.call?.takeIf { it.cs }?.let { call ->
                val cause = clearingCause(message.name, body)
                val outcome = if (!call.connected) "Failure" else if (cause != null && cause !in NORMAL_CLEARING) "Drop" else "Complete"
                add(call.prefix + outcome, join(call.tech, if (up) "by the phone" else "by the network", cause?.let { "cause $it" }))
                sim.call = null
            }
        }
    }

    /** The 2G/3G call under way, or a new one. */
    private fun csCallOf(sim: Sim, outgoing: Boolean, add: (String, String?) -> Unit): Call {
        sim.call?.takeIf { it.cs }?.let { return it }
        settle(sim, add)
        return Call(outgoing, CS, null, now).also {
            sim.call = it
            add(it.prefix + "Attempt", CS)
        }
    }

    /** IMS registration and calls from SIP messages, as every modem's IMS logs them. */
    private fun sip(sim: Sim, message: L3Message, add: (String, String?) -> Unit) {
        val text = SipText(String(message.pdu, Charsets.UTF_8))
        val up = message.uplink == true
        val status = text.status
        // The phone's own access in this message; one in a message to it need not be its own.
        val access = text.access?.takeIf { up }
        when {
            text.method == "REGISTER" -> if (up) {
                access?.let { sim.registeredOver = it }
                register(sim, text, add)
            }
            status != null && text.cseqMethod == "REGISTER" -> if (!up) registered(sim, text, status, add)
            text.method == "INVITE" -> {
                // Resent with credentials, or a re-INVITE within the call (after a handover, with the new access).
                sim.call?.takeIf { it.sipId != null && it.sipId == text.callId }?.let { same ->
                    if (access != null) same.tech = technology(sim, access)
                    return
                }
                // The modem told of the call before its SIP showed: this is its INVITE.
                sim.call?.takeIf { it.modem && it.sipId == null && it.outgoing == up && it.ended == null }?.let { told ->
                    told.sipId = text.callId
                    if (access != null) told.tech = technology(sim, access)
                    return
                }
                settle(sim, add)
                val call = Call(up, technology(sim, access), text.callId, now)
                sim.call = call
                add(call.prefix + "Attempt", call.tech)
            }
            status != null && text.cseqMethod == "INVITE" -> {
                val call = sim.call?.takeIf { it.sipId != null && it.sipId == text.callId && up != it.outgoing } ?: return
                call.answered = true
                // An incoming INVITE names no access of the phone's; its answers do.
                if (access != null) call.tech = technology(sim, access)
                when {
                    status == 183 -> if (!call.setup) {
                        call.setup = true
                        add(call.prefix + "Setup", call.tech)
                    }
                    status == 180 -> if (!call.alerting) {
                        call.alerting = true
                        add(call.prefix + "Alerting", call.tech)
                    }
                    status in 200..299 -> if (!call.connected) {
                        call.connected = true
                        add(call.prefix + "Connected", call.tech)
                    }
                    status >= 300 && status != 401 && status != 407 && !call.connected -> {
                        add(call.prefix + "Failure", join(call.tech, text.statusText))
                        sim.call = null
                    }
                }
            }
            text.method == "BYE" -> {
                val call = sim.call?.takeIf { it.sipId != null && it.sipId == text.callId } ?: return
                val reason = text.header("Reason")
                // A fault the modem already told of, which the BYE need not name (one sent for a call with no RTP).
                val fault = call.ended?.takeIf { it.outcome != "Complete" }
                val outcome = if (!call.connected) "Failure" else if (dropped(reason) || fault != null) "Drop" else "Complete"
                add(call.prefix + outcome, join(call.tech, if (up) "by the phone" else "by the network", reason?.let(::reasonText), fault?.why))
                sim.call = null
            }
            text.method == "CANCEL" -> {
                val call = sim.call?.takeIf { it.sipId != null && it.sipId == text.callId && !it.connected } ?: return
                add(call.prefix + "Failure", join(call.tech, if (up) "cancelled by the phone" else "cancelled by the network"))
                sim.call = null
            }
        }
    }

    /**
     * The modem's own word on an IMS call (MediaTek): where SIP shows none of the call, its states make it; its end
     * ends a call SIP leaves open, such as one dropped without a BYE when coverage is lost. A SIP end within
     * [MODEM_END_MS] still takes it, with the modem's fault added.
     */
    private fun imsState(sim: Sim, state: ImsCallState, add: (String, String?) -> Unit) {
        when (state.status) {
            ImsCallState.ATTEMPTING, ImsCallState.RINGING, ImsCallState.ACTIVE -> {
                // A new call: one the modem ended before it ends now.
                if (state.status != ImsCallState.ACTIVE && sim.call?.ended != null) settle(sim, add)
                // A call already up when the reading began is not made from its middle.
                if (sim.call == null && state.status != ImsCallState.ACTIVE) {
                    val call = Call(state.outgoing ?: return, technology(sim, state.access), null, now, modem = true)
                    sim.call = call
                    add(call.prefix + "Attempt", call.tech)
                }
                val call = sim.call?.takeIf { it.modem && it.ended == null } ?: return
                if (state.status != ImsCallState.ATTEMPTING) call.answered = true
                if (state.status == ImsCallState.RINGING && !call.alerting) {
                    call.alerting = true
                    add(call.prefix + "Alerting", call.tech)
                }
                if (state.status == ImsCallState.ACTIVE && !call.connected) {
                    call.connected = true
                    add(call.prefix + "Connected", call.tech)
                }
            }
            ImsCallState.INACTIVE -> {
                val call = sim.call?.takeIf { !it.cs && it.ended == null } ?: return
                val fault = state.cause == ImsCallState.DROPPED || state.cause == ImsCallState.FAILED
                val outcome = if (!call.connected) "Failure" else if (fault) "Drop" else "Complete"
                val why = join("retried".takeIf { state.cause == ImsCallState.RETRIED }, *state.why.toTypedArray())
                if (call.sipId == null) {
                    // No SIP of it: nothing else will end it.
                    add(call.prefix + outcome, join(call.tech, state.side, why))
                    sim.call = null
                } else {
                    call.ended = Ended(now, outcome, state.side, why)
                }
            }
        }
    }

    /** An IMS call the modem ended and SIP has not: ended now, as a new call begins. */
    private fun settle(sim: Sim, add: (String, String?) -> Unit) {
        val call = sim.call ?: return
        val end = call.ended ?: return
        add(call.prefix + end.outcome, join(call.tech, end.side, end.why))
        sim.call = null
    }

    /** An IMS call's technology name ([callTechnology]) from the [access] the phone's SIP named, if it did. */
    private fun technology(sim: Sim, access: ImsVoice?): String = callTechnology(null, access, sim.ims ?: sim.registeredOver, sim.onNr).label

    private fun register(sim: Sim, text: SipText, add: (String, String?) -> Unit) {
        val off = text.header("Expires")?.trim() == "0" || text.header("Contact", "m")?.let { EXPIRES_ZERO.containsMatchIn(it) } == true
        val before = sim.registration
        if (before != null && before.challenged && before.callId == text.callId && before.off == off) {
            before.challenged = false
            return
        }
        sim.registration = Registration(text.callId, off)
        add(if (off) "SIP_Deregistration_Attempt" else "SIP_Registration_Attempt", null)
    }

    private fun registered(sim: Sim, text: SipText, status: Int, add: (String, String?) -> Unit) {
        val pending = sim.registration?.takeIf { it.callId == null || it.callId == text.callId }
        when {
            status < 200 -> Unit
            status == 401 || status == 407 -> pending?.challenged = true
            status < 300 -> {
                add(if (pending?.off == true) "SIP_Deregistration" else "SIP_Registration_OK", null)
                sim.registration = null
            }
            else -> {
                if (pending?.off != true) add("SIP_Registration_Failure", text.statusText)
                sim.registration = null
            }
        }
    }

    // ── The modem's event reports (Qualcomm) ─────────────────────────────

    private fun eventReport(sim: Sim, event: DiagEvent, add: (String, String?) -> Unit) {
        sim.reports = true
        // The X52 sends some reports (SIM 2 cell selection) twice in one millisecond: one event.
        val key = "${event.at} ${event.id} ${event.payload.joinToString("") { "%02x".format(it) }}"
        if (key == sim.lastReport) return
        sim.lastReport = key
        /** LTE cell at [at]: EARFCN (32 bits in _EXT_EARFCN events, else 16), then PCI; plus the next offset. */
        fun lteCell(at: Int, wide: Boolean): Pair<String, Int>? {
            val earfcn = (if (wide) event.u32(at) else event.u16(at)?.toLong()) ?: return null
            val after = at + if (wide) 4 else 2
            return cell(earfcn.toInt(), event.u16(after)) to after + 2
        }
        when (event.id) {
            DiagEvents.LTE_NEW_CELL, DiagEvents.LTE_NEW_CELL_EXT -> {
                // Handovers are named from the signalling.
                val title = when (event.u8(0)) {
                    0 -> "LTE_Cell_Selection"
                    1 -> "LTE_Cell_Reselection"
                    3 -> "LTE_Cell_Redirection"
                    else -> return
                }
                val report = cellReport(event)
                if (!listed(sim, event, report)) return
                // Listed even when readings named a change to this cell just before: a report of the same cell may be a
                // new event (another selection after a detach or a handover), and its kind is more exact than theirs.
                report?.let { sim.name(Named(Rat.LTE, it.earfcn, it.pci, event.at)) }
                add(title, lteCell(1, event.id == DiagEvents.LTE_NEW_CELL_EXT)?.first)
            }
            DiagEvents.LTE_RESELECTION_STARTED, DiagEvents.LTE_RESELECTION_STARTED_EXT -> {
                if (!listed(sim, event, cellReport(event))) return
                add("LTE_Cell_Reselection_Attempt", lteCell(0, event.id == DiagEvents.LTE_RESELECTION_STARTED_EXT)?.first)
            }
            DiagEvents.LTE_RESELECTION_FAILURE, DiagEvents.LTE_RESELECTION_FAILURE_EXT -> {
                if (!listed(sim, event, cellReport(event))) return
                val (cell, after) = lteCell(0, event.id == DiagEvents.LTE_RESELECTION_FAILURE_EXT) ?: (null to -1)
                add("LTE_Reselection_Failure", join(cell, event.u8(after)?.let { DiagEvents.RESELECTION_FAILURES.getOrNull(it) }))
            }
            DiagEvents.RAT_CHANGE -> {
                val both = event.u8(0)
                val now = both?.let { DiagEvents.RATS.getOrNull(it and 0x0F) }
                val before = both?.let { DiagEvents.RATS.getOrNull(it shr 4) }
                add("RAT_Change", if (now != null && before != null) "$before → $now" else null)
            }
            DiagEvents.WCDMA_CELL_SELECTED -> {
                event.u16(0)?.let { sim.name(Named(Rat.WCDMA, it, event.u16(2), event.at)) }
                add("WCDMA_Cell_Reselection", event.u16(0)?.let { uarfcn -> event.u16(2)?.let { "UARFCN:$uarfcn, PSC: $it" } ?: "UARFCN:$uarfcn" })
            }
            DiagEvents.HS_SERVING_CELL_CHANGE -> {
                val psc = event.u16(4)?.let { before -> event.u16(6)?.let { "PSC: $before → $it" } }
                add("HS_ServCell_Handoff", join(psc, event.u16(2)?.let { "UARFCN:$it" }))
            }
            DiagEvents.EVS_PARAMS -> {
                fun bandwidth(at: Int) = event.u8(at)?.let { DiagEvents.EVS_BANDWIDTHS.getOrNull(it) }
                add("EVS_Codec_Detected", join(bandwidth(4)?.let { "Encoder $it" }, bandwidth(5)?.let { "Decoder $it" }))
            }
            DiagEvents.LTE_ESM_TIMER_EXPIRY -> add("LTE_ESM_Timer_Expiry", event.u8(0)?.let { DiagEvents.ESM_TIMERS[it] })
            // No event of its own: the cause goes into the reestablishment request's LTE_Radio_Link_Failure. One right
            // after a request belongs to that request and arrived too late for it.
            DiagEvents.LTE_RLF_STAT, DiagEvents.LTE_RLF_STAT_V2 -> {
                if (event.at - sim.reestablishedAt in 0..RLF_LATE_MS) return
                sim.rlfCause = DiagEvents.rlfCause(event) ?: return
                sim.rlfAt = event.at
            }
        }
    }

    /** An LTE cell report's kind, cell and time: [earfcn] modulo 2^16, as the legacy reports carry it. */
    private class CellReport(val sim: Int, val kind: Int, val earfcn: Int, val pci: Int?, val at: Long, val ext: Boolean) {
        /** Paired with its twin already; [held]: not listed itself, its twin is. */
        var paired = false
        var held = false

        /** The other of a legacy and _EXT_EARFCN pair; two reports of one form are two events (a selection redone). */
        fun twin(other: CellReport): Boolean = ext != other.ext && sim == other.sim && kind == other.kind && earfcn == other.earfcn &&
            pci == other.pci && kotlin.math.abs(at - other.at) <= TWIN_REPORT_MS
    }

    private fun cellReport(event: DiagEvent): CellReport? {
        val (kind, at, ext) = when (event.id) {
            DiagEvents.LTE_NEW_CELL -> Triple(event.u8(0) ?: return null, 1, false)
            DiagEvents.LTE_NEW_CELL_EXT -> Triple(event.u8(0) ?: return null, 1, true)
            DiagEvents.LTE_RESELECTION_STARTED -> Triple(RESELECTION_STARTED, 0, false)
            DiagEvents.LTE_RESELECTION_STARTED_EXT -> Triple(RESELECTION_STARTED, 0, true)
            DiagEvents.LTE_RESELECTION_FAILURE -> Triple(RESELECTION_FAILED, 0, false)
            DiagEvents.LTE_RESELECTION_FAILURE_EXT -> Triple(RESELECTION_FAILED, 0, true)
            else -> return null
        }
        val earfcn = event.u16(at) ?: return null
        return CellReport(event.sim, kind, earfcn, event.u16(at + if (ext) 4 else 2), event.at, ext)
    }

    /**
     * Whether [report] of [event] is listed: not a legacy report whose _EXT_EARFCN twin follows in the batch, nor the
     * second of a pair. A pair is the SIM's next cell report of the other form; each report pairs once.
     */
    private fun listed(sim: Sim, event: DiagEvent, report: CellReport?): Boolean {
        if (report == null) return true
        val last = sim.lastCell
        sim.lastCell = report
        if (event in legacyAhead) {
            report.held = true
            return false
        }
        if (last == null || last.paired || !last.twin(report)) return true
        last.paired = true
        report.paired = true
        return last.held
    }

    /** A serving cell a report named: technology, channel number, PCI or PSC, time. */
    private class Named(val rat: Rat, val channel: Int, val code: Int?, val at: Long)

    private fun Sim.name(cell: Named) {
        if (named.size >= NAMED_KEPT) named.removeFirst()
        named.addLast(cell)
    }

    private companion object {
        const val ADDITION = "Addition"
        const val MODIFY = "Modify"
        const val REMOVAL = "Removal"
        const val LTE_TO_NR = "LTE_to_NR"
        const val NR_TO_LTE = "NR_to_LTE"
        const val CSFB = "CSFB"
        const val CS = "CS"

        /** Reestablishment cause for a lost link (TS 36.331 ReestablishmentCause otherFailure). */
        const val OTHER_FAILURE = "other failure"

        /** [CellReport.kind]s of the reselection reports; cell reports use their cause (0 to 3). */
        const val RESELECTION_STARTED = 10
        const val RESELECTION_FAILED = 11

        /**
         * A legacy cell report and its _EXT_EARFCN twin carry one modem time stamp, but a 0x1FFB log may end between
         * them: the ring times both halves by their 0x1FFB logs, which come up to about a second apart.
         */
        const val TWIN_REPORT_MS = 1_500L

        /**
         * A reported cell change and the reading that shows it: readings come once a second and lag the modem's
         * report by up to a second.
         */
        const val NAMED_MS = 2_000L
        const val NAMED_KEPT = 4

        /** An RLF event's cause applies to the next reestablishment request within T311's maximum (30 s). */
        const val RLF_CAUSE_MS = 30_000L
        /**
         * An RLF event at most this long after a request belongs to it: a new failure takes longer (reestablishment
         * first, then N310 out-of-sync indications and T310, or a RACH or RLC failure).
         */
        const val RLF_LATE_MS = 500L

        /** SIP Timer B (64 × T1 of 500 ms): an INVITE with no response at all fails. */
        const val SIP_TIMER_B_MS = 32_000L

        /** How long an IMS call the modem said is over waits for a SIP end, which names more. */
        const val MODEM_END_MS = 3_000L

        /** T3417ext (TS 24.301): a CSFB Extended Service Request that doesn't leave LTE fails. */
        const val CSFB_TIMER_MS = 10_000L

        /** Qualcomm NR MAC reason code: beam failure recovery. */
        const val NR_BEAM_FAILURE = 6

        /** NR attempt results after Msg3 was sent: success, contention timer expired, contention lost. */
        val CONTENDED = setOf(0, 5, 6)

        /** CM service types of a call (TS 24.008 §10.5.3.3): originating, emergency. */
        val CS_CALL_SERVICES = setOf(1, 2)

        /** Normal clearing causes (TS 24.008 §10.5.4.11): normal call clearing, normal unspecified. */
        val NORMAL_CLEARING = setOf(16, 31)

        /** 3G releases that are not normal (TS 25.331 ReleaseCause). */
        val UMTS_ABNORMAL = setOf("unspecified", "pre-emptiveRelease", "congestion", "re-establishmentReject")

        val EXPIRES_ZERO = Regex("expires\\s*=\\s*0(?![0-9])", RegexOption.IGNORE_CASE)

        /** A BYE ends a call by fault if its Reason has these words, or a Q.850 cause other than normal clearing. */
        val DROP_WORDS = Regex("timeout|time out|rtp|rtcp|radio|lost|loss|fail|error", RegexOption.IGNORE_CASE)
        val Q850 = Regex("q\\.850\\s*;\\s*cause\\s*=\\s*(\\d+)", RegexOption.IGNORE_CASE)

        fun dropped(reason: String?): Boolean {
            if (reason == null) return false
            if (DROP_WORDS.containsMatchIn(reason)) return true
            val cause = Q850.find(reason)?.groupValues?.get(1)?.toIntOrNull() ?: return false
            return cause !in NORMAL_CLEARING
        }

        /** A Reason header's text (text="…"), else the whole header. */
        fun reasonText(reason: String): String = Regex("text\\s*=\\s*\"([^\"]*)\"").find(reason)?.groupValues?.get(1)?.ifEmpty { null } ?: reason

        /** The clearing cause of Disconnect (mandatory) or Release / Release Complete (optional, IEI 0x08). */
        fun clearingCause(name: String, body: ByteArray): Int? {
            val at = if (name == "Disconnect") 2 else if (body.getOrNull(2)?.toInt()?.and(0xFF) == 0x08) 3 else return null
            val length = body.getOrNull(at)?.toInt()?.and(0xFF) ?: return null
            if (length < 2) return null
            val octet3 = body.getOrNull(at + 1)?.toInt() ?: return null
            return body.getOrNull(if (octet3 and 0x80 != 0) at + 2 else at + 3)?.toInt()?.and(0x7F)
        }

        fun join(vararg parts: String?): String? = parts.filterNot { it.isNullOrEmpty() }.joinToString(", ").ifEmpty { null }

        fun cell(earfcn: Int, pci: Int?): String = if (pci != null) "EARFCN:$earfcn, PCI: $pci" else "EARFCN:$earfcn"

        /** An LTE handover target: EARFCN (or the current one) and PCI. */
        fun lteTarget(info: AsnNode): String? {
            val earfcn = (info.find("dl-CarrierFreq-v9e0") ?: info.find("dl-CarrierFreq"))?.value?.toIntOrNull() ?: return null
            return cell(earfcn, info.part("targetPhysCellId")?.value?.toIntOrNull())
        }

        /** The NR SpCell a sync reconfiguration moves to: SSB ARFCN and PCI. */
        fun nrCell(sync: AsnNode): String? {
            val pci = sync.find("physCellId")?.value?.toIntOrNull()
            val arfcn = sync.find("absoluteFrequencySSB")?.value?.toIntOrNull() ?: return pci?.let { "PCI: $it" }
            return if (pci != null) "ARFCN:$arfcn, PCI: $pci" else "ARFCN:$arfcn"
        }

        /** RSRP as reported (0–97) in dBm: TS 36.133 table 9.1.4-1. */
        fun rsrp(reported: Int): String = "${reported - 141} dBm".replace('-', '−')

        /** NR SS-RSRP as reported (0–127) in dBm: TS 38.133 table 10.1.6.1-1. */
        fun nrRsrp(reported: Int): String = "${reported - 157} dBm".replace('-', '−')

        val GSM_TURNS = mapOf("Handover Command" to "GSM_Handover_Attempt", "Handover Complete" to "GSM_Handover", "Handover Failure" to "GSM_Handover_Failure")

        private const val REGISTRATION = "Registration Request"
        private const val REGISTRATION_TWIN_MS = 500L

        val NAS_TURNS = mapOf(
            "Attach Request" to "Attach_Attempt", "Attach Accept" to "Attach", "Attach Reject" to "Attach_Failure", "Detach Request" to "Detach",
            "Tracking Area Update Request" to "TAU_Attempt", "Tracking Area Update Accept" to "TAU_Complete", "Tracking Area Update Reject" to "TAU_Failure",
            "Service Request" to "Service_Request", "Extended Service Request" to "Extended_Service_Request", "Service Reject" to "Service_Reject",
            "Authentication Reject" to "Authentication_Reject",
            "Activate Default EPS Bearer Context Request" to "Default_EPS_Bearer_Activation_Attempt",
            "Activate Default EPS Bearer Context Accept" to "Default_EPS_Bearer_Activation",
            "Activate Default EPS Bearer Context Reject" to "Default_EPS_Bearer_Activation_Failure",
            "Activate Dedicated EPS Bearer Context Request" to "Dedicated_EPS_Bearer_Activation_Attempt",
            "Activate Dedicated EPS Bearer Context Accept" to "Dedicated_EPS_Bearer_Activation",
            "Activate Dedicated EPS Bearer Context Reject" to "Dedicated_EPS_Bearer_Activation_Failure",
            "Deactivate EPS Bearer Context Request" to "EPS_Bearer_Deactivation_Attempt", "Deactivate EPS Bearer Context Accept" to "EPS_Bearer_Deactivation",
            "Modify EPS Bearer Context Request" to "EPS_Bearer_Modify_Attempt", "Modify EPS Bearer Context Accept" to "EPS_Bearer_Modify",
            "Modify EPS Bearer Context Reject" to "EPS_Bearer_Modify_Failure",
            "Registration Request" to "NR_Registration_Attempt", "Registration Accept" to "NR_Registration_Success", "Registration Reject" to "NR_Registration_Failure",
            "PDU Session Establishment Request" to "NR_PDU_Session_Establishment_Attempt", "PDU Session Establishment Accept" to "NR_PDU_Session_Establishment_Success",
            "PDU Session Establishment Reject" to "NR_PDU_Session_Establishment_Failure", "PDU Session Release Request" to "NR_PDU_Session_Release_Attempt",
            "PDU Session Release Complete" to "NR_PDU_Session_Release_Success", "PDU Session Release Reject" to "NR_PDU_Session_Release_Failure",
            "Location Updating Request" to "LAU_Attempt", "Location Updating Accept" to "LAU_Complete", "Location Updating Reject" to "LAU_Failure",
            "Routing Area Update Request" to "RAU_Attempt", "Routing Area Update Accept" to "RAU_Complete", "Routing Area Update Reject" to "RAU_Failure",
            "Activate PDP Context Accept" to "PDP_Context_Activation", "Activate PDP Context Reject" to "PDP_Context_Activation_Failure",
            "Deactivate PDP Context Accept" to "PDP_Context_Deactivation", "Modify PDP Context Accept" to "PDP_Context_Modify",
        )
    }
}

private fun AsnNode.part(name: String): AsnNode? = children.firstOrNull { it.name == name }

/**
 * Events derived from readings, with or without root: differences between consecutive readings (coverage lost or
 * found, cell or RAT change, carriers or EN-DC leg added or removed, SSB beam change).
 */
object ModemEvents {
    /**
     * Events for changes from [before] to [now]. [connected]: RRC state per signalling (null without it); a cell change
     * while connected is left to the signalling. [signalled]: LTE signalling names EN-DC leg and SCell changes itself.
     * [reported]: event reports name LTE cell selections, reselections and RAT changes. [named]: an event report named
     * this cell as the new serving cell ([EventTracker.named]); the change is that event's.
     */
    fun between(
        before: SimRadio?, now: SimRadio, at: Long, connected: Boolean? = null, signalled: Boolean = false, reported: Boolean = false,
        named: (RadioCell) -> Boolean = { false },
    ): List<ModemEvent> {
        if (before == null) return emptyList()
        val out = ArrayList<ModemEvent>()
        fun add(title: String, detail: String?) = out.add(ModemEvent(at, now.slot, title, detail))
        val was = before.primary
        val isNow = now.primary
        val lteReported = reported && isNow?.rat == Rat.LTE
        // A source of carriers that came or went between the two (a text screen: opened, closed, turned to the other SIM)
        // makes the carriers known or unknown, it does not add or remove any.
        val sourceTurned = (before.diag == null) != (now.diag == null) && (before.diag ?: now.diag)?.ratesMeasured == false
        when {
            was != null && isNow == null -> add("No_Service_Mode", describe(was))
            was == null && isNow != null -> if (!lteReported && !named(isNow)) add("${family(isNow.rat)}_Cell_Selection", describe(isNow))
            was != null && isNow != null && was.rat != isNow.rat -> if (!reported) add("RAT_Change", "${was.rat.label} → ${isNow.rat.label}, ${describe(isNow)}")
            // An identity that comes later, or is lost, is the same cell's.
            was != null && isNow != null && (was.pci != isNow.pci || was.arfcn != isNow.arfcn || was.cellId != null && isNow.cellId != null && was.cellId != isNow.cellId) -> when {
                connected == true || named(isNow) -> Unit
                connected == false -> if (!lteReported) add("${family(isNow.rat)}_Cell_Reselection", "${describe(was)} → ${describe(isNow)}")
                // Idle or connected is unknown: neither reselection nor handover can be claimed.
                else -> add("${family(isNow.rat)}_Cell_Change", "${describe(was)} → ${describe(isNow)}")
            }
        }
        if (was != null && isNow != null && was.rat == isNow.rat && before.mode != now.mode && !sourceTurned) {
            when {
                now.mode == NetworkMode.NR_NSA -> if (!signalled) add("NR_SCG_Addition_Success", now.secondary.firstOrNull { it.rat == Rat.NR }?.let(::describe))
                before.mode == NetworkMode.NR_NSA -> if (!signalled) add("NR_SCG_Removal_Success", null)
                now.mode == NetworkMode.LTE_CA -> add("LTE_CA_Activation", null)
                before.mode == NetworkMode.LTE_CA -> add("LTE_CA_Deactivation", null)
            }
        }
        // SCells of the serving RAT: LTE's (unless signalling names them: LTE_CA_Init), or NR's in SA (the EN-DC leg is
        // the SCG, handled above).
        val rat = isNow?.rat ?: was?.rat ?: Rat.LTE
        if (!(signalled && rat == Rat.LTE) && !sourceTurned) {
            val scells = now.secondary.filter { it.rat == rat }
            val carriers = scells.size - before.secondary.count { it.rat == rat }
            if (carriers > 0) add("${family(rat)}_SCell_Added", scells.joinToString("; ") { describe(it) })
            if (carriers < 0) add("${family(rat)}_SCell_Removed", if (scells.isEmpty()) null else scells.joinToString("; ") { describe(it) })
        }
        // The NR serving cell (SA, or the EN-DC leg) measured on another SSB beam.
        val nrBefore = before.nrServing
        val nrNow = now.nrServing
        if (nrBefore != null && nrNow != null && nrBefore.pci == nrNow.pci && nrBefore.arfcn == nrNow.arfcn &&
            nrBefore.beam != null && nrNow.beam != null && nrBefore.beam != nrNow.beam
        ) {
            add("NR_Beam_Changed", "SSB ${nrBefore.beam} → ${nrNow.beam}, ${describe(nrNow)}")
        }
        return out
    }

    /** The SIM's NR serving cell: the PCell in SA, else the EN-DC leg. */
    private val SimRadio.nrServing: RadioCell?
        get() = primary?.takeIf { it.rat == Rat.NR } ?: secondary.firstOrNull { it.rat == Rat.NR }

    private fun family(rat: Rat): String = when (rat) {
        Rat.GSM -> "GSM"
        Rat.WCDMA -> "WCDMA"
        Rat.LTE -> "LTE"
        Rat.NR -> "NR"
        Rat.CDMA -> "CDMA"
        Rat.EVDO -> "1xEV"
    }

    /** Cell description for an event: "EARFCN:1600, PCI: 72". */
    private fun describe(cell: RadioCell): String {
        val channel = when (cell.rat) {
            Rat.LTE -> "EARFCN"
            Rat.WCDMA -> "UARFCN"
            Rat.CDMA, Rat.EVDO -> "CH"
            else -> "ARFCN"
        }
        val code = when (cell.rat) {
            Rat.GSM -> "BSIC"
            Rat.WCDMA -> "PSC"
            Rat.CDMA, Rat.EVDO -> "PN"
            else -> "PCI"
        }
        // BSIC written as NCC and BCC, one digit each ("37", not 31).
        val id = cell.pci?.let { if (cell.rat == Rat.GSM) "${(it shr 3) and 7}${it and 7}" else "$it" }
        return listOfNotNull(cell.arfcn?.let { "$channel:$it" }, id?.let { "$code: $it" }).joinToString(", ").ifEmpty { cell.bandName.orEmpty() }
    }
}
