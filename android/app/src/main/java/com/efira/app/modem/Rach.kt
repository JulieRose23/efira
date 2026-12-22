package com.efira.app.modem

import com.efira.app.modem.qc.L3Layer
import com.efira.app.modem.qc.L3Message
import com.efira.app.modem.qc.NrConnectionRnti
import com.efira.app.modem.qc.NrPrachSent
import com.efira.app.modem.qc.NrRachRecord
import com.efira.app.modem.qc.NrRachStep
import com.efira.app.modem.qc.NrRachTrigger
import com.efira.app.modem.qc.NrRachTry
import com.efira.app.modem.qc.RachAttemptEnd
import com.efira.app.modem.qc.RachConfig
import com.efira.app.modem.qc.RachDelay
import com.efira.app.modem.qc.RachGrant
import com.efira.app.modem.qc.RachLog
import com.efira.app.modem.qc.RachMsg1
import com.efira.app.modem.qc.RachMsg2
import com.efira.app.modem.qc.RachMsg3
import com.efira.app.modem.qc.RachMsg4
import com.efira.app.modem.qc.RachTrigger
import com.efira.app.modem.qc.RadioTick

/** Random access trigger. */
enum class RachReason(val label: String) {
    CONNECTION_REQUEST("Connection Request"), RADIO_LINK_FAILURE("Radio Link Failure"), UL_DATA("UL Data Arrival"),
    DL_DATA("DL Data Arrival"), HANDOVER("Handover"),
    /** NR only: resume from RRC inactive, and on-demand system information. */
    RESUME("Resume"), ON_DEMAND_SI("On Demand SI"),
    /** NR only (Qualcomm MAC): beam failure recovery. */
    BEAM_FAILURE("Beam Failure"),
    /** NR only (Qualcomm MAC, later log versions): out-of-service recovery, C-DRX collision, MTTD exceeded. */
    OOS_RECOVERY("OOS Recovery"), CDRX_COLLISION("CDRX Collision"), MTTD_EXCEEDED("MTTD Exceeded");

    /** RRC state the access starts from: only a connection request starts in idle. */
    val rrcState: String get() = if (this == CONNECTION_REQUEST) "Idle Camped" else "Connected"

    companion object {
        /** From the Qualcomm LTE MAC code (RachTrigger.reason); only the first five are defined. */
        fun of(code: Int?): RachReason? = code?.takeIf { it in 0..4 }?.let { entries[it] }

        /** From the Qualcomm NR MAC code (NrRachTrigger.reason). */
        fun ofNr(code: Int?): RachReason? = when (code) {
            0 -> CONNECTION_REQUEST
            1 -> RADIO_LINK_FAILURE
            2 -> HANDOVER
            3 -> UL_DATA
            4 -> DL_DATA
            6 -> BEAM_FAILURE
            7 -> ON_DEMAND_SI
            8 -> RESUME
            9 -> OOS_RECOVERY
            10 -> CDRX_COLLISION
            11 -> MTTD_EXCEEDED
            else -> null
        }
    }
}

enum class RachResult(val label: String) {
    SUCCESS("Success"), NO_RESPONSE("Failure at Msg2"), TIMER_EXPIRED("Failure at Msg4 (timer expired)"),
    CONTENTION_LOST("Failure at Msg4 (contention lost)"), ABORTED("Aborted");

    companion object {
        fun of(code: Int?): RachResult? = code?.let { entries.getOrNull(it) }
    }
}

/** One preamble attempt and its outcome. */
data class RachAttempt(
    /** Attempt number within the access (1-based), once its end is logged. */
    val counter: Int? = null,
    val preamble: Int? = null,
    /** Requested power (from cell settings and path loss) and actual transmit power, dBm. */
    val txPower: Int? = null,
    val actualTxPower: Int? = null,
    val raRnti: Int? = null,
    /** Msg1 sent, Msg2 received, Msg3 sent, Msg4 received, on the cell's clock. */
    val sent: RadioTick? = null,
    val answered: RadioTick? = null,
    val scheduled: RadioTick? = null,
    val resolved: RadioTick? = null,
    val timingAdvance: Int? = null,
    val temporaryRnti: Int? = null,
    val backoffMs: Int? = null,
    val grant: RachGrant? = null,
    val grantBytes: Int? = null,
    val rbStart: Int? = null,
    val rbCount: Int? = null,
    val mcs: Int? = null,
    val contentionPassed: Boolean? = null,
    val result: RachResult? = null,
    /** The attempt's cell where the modem names it (Shannon); the timing advance applies to that cell. */
    val earfcn: Int? = null,
    val pci: Int? = null,
    /** NR: target SSB and its RSRP (dBm), transmit power in tenths of a dBm. */
    val ssb: Int? = null,
    val ssbRsrp: Int? = null,
    val powerTenths: Int? = null,
    /** Cat-M1 / NB-IoT: coverage enhancement level, PRACH / Msg3 repetitions, and RAT markers. */
    val ceLevel: Int? = null,
    val repetitions: Int? = null,
    val msg3Repetitions: Int? = null,
    val catM1: Boolean = false,
    val nbiot: Boolean = false,
    /** The attempt's end was logged; the next message opens a new attempt. */
    val closed: Boolean = false,
    /** How long the access took as the modem measured it, ms (MediaTek); null where it doesn't say. */
    val measuredDelayMs: Int? = null,
) {
    /** Access delay, ms: the modem's own, else from the preamble to the network's response. */
    val accessDelayMs: Int? get() = measuredDelayMs ?: if (sent != null && answered != null) answered.since(sent) else null
}

/** One random access procedure: trigger, cell settings and attempts. */
data class RachAccess(
    /** System.currentTimeMillis() of its first log. */
    val at: Long,
    val reason: RachReason?,
    val contention: Boolean?,
    val pathLoss: Int?,
    val config: RachConfig?,
    val attempts: List<RachAttempt>,
    /** NR (SA) details; null for LTE. */
    val nr: NrAccess? = null,
) {
    val last: RachAttempt? get() = attempts.lastOrNull()

    /** How the access ended; null while ongoing or if its end wasn't logged. */
    val result: RachResult? get() = last?.result

    /** The current attempt number. */
    val tries: Int? get() = last?.counter ?: attempts.size.takeIf { it > 0 }

    /**
     * This access on a cell with [settings]: they fill what the modem's record lacks, the handover command tells whether
     * its preamble was assigned, and the count of random preambles whether an access of no known kind contended. Msg3 and
     * Msg4 are contention's alone.
     */
    fun on(settings: LteAccessSettings): RachAccess {
        val config = (settings.common ?: config)?.let(settings::fill)
        val preamble = last?.preamble
        val random = when {
            preamble == null -> null
            reason == RachReason.HANDOVER -> when (settings.handoverPreamble) {
                0 -> true
                preamble -> false
                else -> null
            }
            contention == null -> settings.common?.let { preamble < it.preambles }
            else -> null
        } ?: return copy(config = config)
        val attempts = attempts.map {
            if (random) it.copy(contentionPassed = it.contentionPassed ?: true.takeIf { _ -> it.result == RachResult.SUCCESS })
            else it.copy(grant = null, grantBytes = null, rbStart = null, rbCount = null, mcs = null)
        }
        return copy(config = config, contention = random, attempts = attempts)
    }

    /** From the first preamble to contention resolution, ms, on the cell's clock. */
    val totalMs: Int? get() {
        val from = attempts.firstOrNull()?.sent ?: return null
        val to = last?.resolved ?: return null
        // Long backoffs could wrap the clock, but an access rarely lasts ten seconds.
        return to.since(from)
    }
}

/** NR access details beyond the attempts. */
data class NrAccess(
    /** The cell's PRACH configuration index. */
    val prachConfig: Int? = null,
    /** The C-RNTI assigned through this access. */
    val cRnti: Int? = null,
    /** The contention kind its trigger named (Qualcomm, [com.efira.app.modem.qc.NrRachTrigger.contentionKind]). */
    val contentionKind: Int? = null,
)

/**
 * Random access procedures built from the modem's RACH logs as they pass (root, Qualcomm): the trigger opens an
 * access, each preamble adds an attempt, and the attempt's end closes it. Shannon's NR accesses arrive as steps
 * numbered within their access; the RRC message before one gives its reason. Recent accesses are kept in memory only.
 */
class RachTracker {
    private val sims = HashMap<Int, ArrayDeque<RachAccess>>()
    private val nrSims = HashMap<Int, ArrayDeque<RachAccess>>()

    /** Each SIM's last NR RRC request on a common channel; the next access is for it. */
    private val nrRequests = HashMap<Int, L3Message>()

    /** PRACH records that arrived before their attempt's first step (the logs race); matched by number and preamble. */
    private val prachWaiting = ArrayDeque<NrPrachSent>()

    /** The SIM's LTE and NR accesses, newest last. */
    @Synchronized
    fun of(slot: Int): List<RachAccess> {
        val lte = sims[slot]?.toList().orEmpty()
        val nr = nrSims[slot]?.toList().orEmpty()
        return if (nr.isEmpty()) lte else (lte + nr).sortedBy { it.at }
    }

    /** Takes an NR UL-CCCH RRC message as the next access's reason; true if it named an access already open. */
    @Synchronized
    fun onMessage(message: L3Message): Boolean {
        if (message.layer != L3Layer.NR_RRC || message.channel?.startsWith("UL-CCCH") != true) return false
        val slot = message.sim - 1
        nrRequests[slot] = message
        // The modem may log the preamble a moment before the request it is for.
        val list = nrSims[slot] ?: return false
        val access = list.lastOrNull() ?: return false
        if (access.reason != null || access.result != null || message.at - access.at !in 0..REQUEST_MS) return false
        nrRequests.remove(slot)
        list[list.lastIndex] = access.copy(reason = reasonOf(message))
        return true
    }

    @Synchronized
    fun on(log: RachLog) {
        when (log) {
            is NrRachRecord -> return nrStep(log)
            is NrPrachSent -> return nrPrach(log)
            is NrConnectionRnti -> return nrRnti(log)
            is NrRachTrigger -> return nrTrigger(log)
            is NrRachTry -> return nrTry(log)
            is RachDelay -> return delay(log)
            else -> Unit
        }
        val list = sims.getOrPut(log.sim - 1) { ArrayDeque() }
        when (log) {
            is RachTrigger -> {
                val failed = list.lastOrNull()?.takeIf { it.reason == RachReason.of(log.reason) }?.last?.let { it.closed && it.result in RETRIED } ?: false
                if (log.retry && failed) return
                list.addLast(RachAccess(log.at, RachReason.of(log.reason), log.contention, log.pathLoss, log.config, emptyList()))
                while (list.size > KEPT) list.removeFirst()
            }
            is RachMsg1 -> attempt(list, log.at, opens = true) {
                it.copy(
                    preamble = log.preamble ?: it.preamble, txPower = log.txPower, actualTxPower = log.actualTxPower,
                    raRnti = log.raRnti, sent = log.sent, powerTenths = log.powerTenths ?: it.powerTenths,
                    ceLevel = log.ceLevel ?: it.ceLevel, repetitions = log.repetitions ?: it.repetitions,
                    catM1 = log.catM1 || it.catM1, nbiot = log.nbiot || it.nbiot,
                )
            }
            is RachMsg2 -> attempt(list, log.at) { it.copy(answered = log.received, timingAdvance = log.timingAdvance, temporaryRnti = log.temporaryRnti) }
            is RachMsg3 -> attempt(list, log.at) {
                it.copy(
                    scheduled = log.sent, rbStart = log.rbStart, rbCount = log.rbCount, mcs = log.mcs,
                    msg3Repetitions = log.repetitions ?: it.msg3Repetitions, nbiot = log.nbiot || it.nbiot,
                )
            }
            is RachMsg4 -> attempt(list, log.at) {
                if (it.nbiot) {
                    val outcome = when (log.passed) {
                        true -> RachResult.SUCCESS
                        false -> RachResult.CONTENTION_LOST
                        null -> it.result
                    }
                    it.copy(resolved = log.received, contentionPassed = log.passed, result = outcome, closed = true)
                } else {
                    it.copy(resolved = log.received, contentionPassed = log.passed)
                }
            }
            is RachAttemptEnd -> {
                // Contention resolution failed after the response had closed the attempt.
                val over = list.lastOrNull()
                val told = over?.last
                if (told != null && told.closed && told.result == RachResult.SUCCESS && log.temporaryRnti != null && told.temporaryRnti == log.temporaryRnti &&
                    (log.result ?: 0) >= RachResult.TIMER_EXPIRED.ordinal && log.at - over.at in 0..ACCESS_MS) {
                    val passed = if (log.result == RachResult.CONTENTION_LOST.ordinal) false else null
                    list[list.lastIndex] = over.copy(attempts = over.attempts.dropLast(1) + told.copy(result = RachResult.of(log.result), contentionPassed = passed))
                    return
                }
                attempt(list, log.at) {
                    it.copy(
                        txPower = it.txPower ?: log.txPower, actualTxPower = it.actualTxPower ?: log.actualTxPower, raRnti = it.raRnti ?: log.raRnti,
                        counter = log.counter, preamble = it.preamble ?: log.preamble, backoffMs = log.backoffMs,
                        temporaryRnti = it.temporaryRnti ?: log.temporaryRnti, timingAdvance = it.timingAdvance ?: log.timingAdvance,
                        grant = log.grant, grantBytes = log.grantBytes, mcs = it.mcs ?: log.grant?.mcs,
                        rbStart = it.rbStart ?: log.rbStart, rbCount = it.rbCount ?: log.rbCount,
                        // A contention-based access that stands has won it.
                        contentionPassed = it.contentionPassed ?: true.takeIf { log.early && log.result == 0 && log.contention == true },
                        result = RachResult.of(log.result), closed = true, earfcn = log.earfcn ?: it.earfcn, pci = log.pci ?: it.pci,
                    )
                }
                // An access that began before the app listened has no trigger to give its kind.
                val access = list.last()
                list[list.lastIndex] = access.copy(
                    contention = access.contention ?: log.contention, config = access.config ?: log.config, pathLoss = access.pathLoss ?: log.pathLoss,
                )
            }
        }
    }

    /** Updates the last access's open attempt; a closed one (or [opens] after Msg1 was sent) starts a new attempt. */
    private fun attempt(list: ArrayDeque<RachAccess>, at: Long, opens: Boolean = false, change: (RachAttempt) -> RachAttempt) {
        // A finished access takes no more attempts: this one's trigger was missed.
        val over = list.lastOrNull()?.attempts?.lastOrNull()?.let { it.closed && (it.result == RachResult.SUCCESS || it.result == RachResult.ABORTED) } ?: false
        if (list.isEmpty() || over) list.addLast(RachAccess(at, null, null, null, null, emptyList()))
        while (list.size > KEPT) list.removeFirst()
        val access = list.last()
        val open = access.attempts.lastOrNull()?.takeIf { !it.closed && !(opens && it.sent != null) }
        val attempts = if (open != null) access.attempts.dropLast(1) + change(open) else access.attempts + change(RachAttempt())
        list[list.lastIndex] = access.copy(attempts = attempts)
    }

    /** A step of an NR attempt: the first attempt's preamble opens an access, a later one adds an attempt. */
    private fun nrStep(log: NrRachRecord) {
        val slot = log.sim - 1
        val list = nrSims.getOrPut(slot) { ArrayDeque() }
        if (log.step == NrRachStep.MSG1) {
            val open = list.lastOrNull()?.takeIf { (log.counter ?: 1) > 1 && it.result != RachResult.SUCCESS }
            val prach = prachWaiting.lastOrNull { it.matches(log.counter, log.preamble) && log.at - it.at in 0..PRACH_MS }?.also { prachWaiting.remove(it) }
            val attempt = RachAttempt(
                counter = log.counter, preamble = log.preamble, ssb = log.ssb, ssbRsrp = log.ssbRsrp,
                powerTenths = prach?.powerTenths, actualTxPower = prach?.powerTenths?.let { Math.floorDiv(it, 10) },
            )
            if (open != null) {
                list[list.lastIndex] = open.copy(attempts = open.attempts + attempt)
            } else {
                // The reason is the RRC request just before it on a common channel (none: connected, reason unknown).
                val request = nrRequests[slot]?.takeIf { log.at - it.at in 0..REQUEST_MS }
                if (request != null) nrRequests.remove(slot)
                list.addLast(RachAccess(log.at, request?.let(::reasonOf), null, null, null, listOf(attempt), NrAccess(prachConfig = prach?.configIndex)))
                while (list.size > KEPT) list.removeFirst()
            }
            return
        }
        val access = list.lastOrNull() ?: return
        val last = access.last ?: return
        if (log.counter != null && last.counter != null && log.counter != last.counter) return
        val changed = when (log.step) {
            NrRachStep.NO_RESPONSE -> last.copy(result = RachResult.NO_RESPONSE, closed = true)
            NrRachStep.RESPONSE -> last.copy(timingAdvance = log.timingAdvance ?: last.timingAdvance)
            NrRachStep.RESOLVED -> last.copy(contentionPassed = true, timingAdvance = log.timingAdvance ?: last.timingAdvance)
            NrRachStep.SUCCESS -> last.copy(result = RachResult.SUCCESS, closed = true, timingAdvance = log.timingAdvance ?: last.timingAdvance)
            // Gave up: the last attempt got no response either.
            NrRachStep.FAILURE -> last.copy(result = last.result ?: RachResult.NO_RESPONSE, closed = true)
            NrRachStep.MSG1 -> last
        }
        list[list.lastIndex] = access.copy(attempts = access.attempts.dropLast(1) + changed)
    }

    /** Preamble power: goes to the newest attempt with that number and preamble, else waits for the attempt. */
    private fun nrPrach(log: NrPrachSent) {
        for (list in nrSims.values) {
            val access = list.lastOrNull() ?: continue
            val last = access.last ?: continue
            if (last.powerTenths != null || !log.matches(last.counter, last.preamble) || log.at - access.at !in 0..ACCESS_MS) continue
            list[list.lastIndex] = access.copy(
                attempts = access.attempts.dropLast(1) + last.copy(powerTenths = log.powerTenths, actualTxPower = log.powerTenths?.let { Math.floorDiv(it, 10) }),
                nr = (access.nr ?: NrAccess()).copy(prachConfig = access.nr?.prachConfig ?: log.configIndex),
            )
            return
        }
        prachWaiting.addLast(log)
        while (prachWaiting.size > 4) prachWaiting.removeFirst()
    }

    /** The connection's C-RNTI, assigned to the SIM's access that just succeeded. */
    private fun nrRnti(log: NrConnectionRnti) {
        val rnti = log.rnti ?: return
        val list = nrSims[log.sim - 1] ?: return
        val access = list.lastOrNull()?.takeIf { it.result == RachResult.SUCCESS && log.at - it.at in 0..ACCESS_MS } ?: return
        list[list.lastIndex] = access.copy(nr = (access.nr ?: NrAccess()).copy(cRnti = rnti))
    }

    /**
     * Qualcomm NR MAC access start (0xB889): reason, preamble kind and C-RNTI. Opens the access that the attempts
     * (0xB88A) then join.
     */
    private fun nrTrigger(log: NrRachTrigger) {
        val list = nrSims.getOrPut(log.sim - 1) { ArrayDeque() }
        val reason = RachReason.ofNr(log.reason)
        list.addLast(RachAccess(log.at, reason, log.contentionFree?.not(), null, null, emptyList(), NrAccess(cRnti = log.cRnti, contentionKind = log.contentionKind)))
        while (list.size > KEPT) list.removeFirst()
    }

    /**
     * One NR attempt as Qualcomm's MAC summarizes it when done (0xB88A). The first attempt joins the access its trigger
     * just opened (or opens one); later ones join their access. A successful contention-based access keeps its
     * temporary C-RNTI as the connection's.
     */
    private fun nrTry(log: NrRachTry) {
        val list = nrSims.getOrPut(log.sim - 1) { ArrayDeque() }
        val result = when (log.result) {
            null -> null
            0 -> RachResult.SUCCESS
            1, 2, 3, 4 -> RachResult.NO_RESPONSE
            5 -> RachResult.TIMER_EXPIRED
            6 -> RachResult.CONTENTION_LOST
            7 -> RachResult.ABORTED
            else -> null
        }
        val attempt = RachAttempt(
            counter = log.counter, preamble = log.preamble, raRnti = log.raRnti, sent = log.sentAt, answered = log.answeredAt,
            timingAdvance = log.timingAdvance, temporaryRnti = log.temporaryRnti, ssb = log.ssb, actualTxPower = log.txPower, pci = log.pci,
            contentionPassed = if (log.resolved) result == RachResult.SUCCESS else null, result = result, closed = true,
        )
        val last = list.lastOrNull()?.takeIf {
            log.at - it.at in 0..ACCESS_MS && it.result != RachResult.SUCCESS && it.result != RachResult.ABORTED &&
                ((log.counter ?: 1) > 1 || it.attempts.isEmpty())
        }
        val rnti = log.temporaryRnti?.takeIf { result == RachResult.SUCCESS && log.contentionFree == false }
        if (last != null) {
            val nr = last.nr ?: NrAccess()
            list[list.lastIndex] = last.copy(
                attempts = last.attempts + attempt, contention = last.contention ?: log.contentionFree?.not(),
                nr = nr.copy(prachConfig = nr.prachConfig ?: log.prachConfig, cRnti = nr.cRnti ?: rnti),
            )
        } else {
            list.addLast(RachAccess(log.at, null, log.contentionFree?.not(), null, null, listOf(attempt), NrAccess(prachConfig = log.prachConfig, cRnti = rnti)))
            while (list.size > KEPT) list.removeFirst()
        }
    }

    /**
     * The modem's delay goes to the last attempt that ended; on LTE, where it comes up to a second after a successful
     * one, to the last that succeeded: another access may have begun meanwhile.
     */
    private fun delay(log: RachDelay) {
        val list = (if (log.nr) nrSims else sims)[log.sim - 1] ?: return
        val at = list.indexOfLast { it.last?.closed == true && (log.nr || it.result == RachResult.SUCCESS) }
        val access = list.getOrNull(at)?.takeIf { log.at - it.at in 0..ACCESS_MS } ?: return
        val last = access.last?.takeIf { it.measuredDelayMs == null } ?: return
        list[at] = access.copy(attempts = access.attempts.dropLast(1) + last.copy(measuredDelayMs = log.ms))
    }

    private fun NrPrachSent.matches(counter: Int?, preamble: Int?): Boolean =
        this.preamble == preamble && (this.counter == null || counter == null || this.counter == counter)

    private fun reasonOf(request: L3Message): RachReason? = when (request.name) {
        "RRC Setup Request" -> RachReason.CONNECTION_REQUEST
        "RRC Resume Request" -> RachReason.RESUME
        "RRC Reestablishment Request" -> RachReason.RADIO_LINK_FAILURE
        "RRC System Info Request" -> RachReason.ON_DEMAND_SI
        else -> if (request.channel == "UL-CCCH1") RachReason.RESUME else null
    }

    private companion object {
        const val KEPT = 30
        /** Outcomes after which the modem sends another preamble within the same access. */
        val RETRIED = setOf(RachResult.NO_RESPONSE, RachResult.TIMER_EXPIRED, RachResult.CONTENTION_LOST)
        /** Max time between an RRC request and the access's first preamble (either order), ms. */
        const val REQUEST_MS = 3_000L
        /** Max time between a PRACH record and its attempt's preamble (either order), ms. */
        const val PRACH_MS = 1_000L
        /** Max time after an access starts for its PRACH record, C-RNTI and measured delay to be matched, ms. */
        const val ACCESS_MS = 10_000L
    }
}

/**
 * Fills the LTE serving cell's timing advance from its last random access (the RAR's) when the readings lack one. Only
 * accesses where the modem names the cell count, and only for this cell. Shared with the efira.app log viewer.
 */
fun ResolvedSim.withAccessTa(rach: Map<Int, List<RachAccess>>?): ResolvedSim {
    val serving = primary ?: return this
    val cell = serving.cell
    if (cell.rat != Rat.LTE || cell.timingAdvance != null || rach == null) return this
    // The newest LTE attempt that named its cell; no access on another cell happened since.
    val last = rach[sim.slot].orEmpty().asReversed()
        .firstNotNullOfOrNull { access -> if (access.nr != null) null else access.attempts.lastOrNull { it.timingAdvance != null && it.earfcn != null } }
        ?: return this
    if (last.earfcn != cell.arfcn || last.pci != cell.pci) return this
    val timed = cell.copy(timingAdvance = last.timingAdvance ?: return this)
    return ResolvedSim(
        sim.copy(cells = sim.cells.map { if (it == cell) timed else it }), operator, ResolvedCell(timed, serving.azimuth, serving.file),
        secondary, neighbours,
    )
}
