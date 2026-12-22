package com.efira.app.modem

import com.efira.app.modem.asn1.AsnNode
import com.efira.app.modem.asn1.MessageCarriers
import com.efira.app.modem.asn1.MessageDecoder
import com.efira.app.modem.qc.L3Layer
import com.efira.app.modem.qc.L3Message
import com.efira.app.modem.qc.ModemLog
import com.efira.app.modem.qc.RachLog

/**
 * Interprets the modem's logs and readings in order: named events, random access procedures, bearers and GUTI, cell
 * broadcasts. One per session (the live one and each log read back), so a replayed log produces the same state the
 * live modem did.
 */
class ModemProcessor(
    private val decoder: MessageDecoder,
    /** Learns each network's gNB ID length from passing NCIs and SIB1s; null disables learning. */
    private val gnbLengths: GnbLengths? = null,
) {
    /** What one batch of logs changed; unchanged parts are null. */
    class Changes(
        val messages: List<L3Message>,
        val events: List<ModemEvent>,
        val rach: Map<Int, List<RachAccess>>?,
        val sessions: Map<Int, SimSessions>?,
        val prefixes: Map<String, Boolean>?,
        /** Carriers each cell named (SiteCarrierTracker). */
        val carriers: Map<String, List<SiteCarrier>>? = null,
        /** Each SIM's last call, from SIP. */
        val calls: Map<Int, VolteCall>? = null,
        /** NR cells' CSI-RS ports as configured by RRC. */
        val ports: CsiPorts? = null,
        /** Each SIM's GSM cell broadcast parameters. */
        val gsm: Map<Int, GsmCellInfo>? = null,
        /** Without root: each SIM's link stats from Android's telephony (capacity estimate, modem activity time). */
        val shell: Map<Int, ShellStats>? = null,
        /** Without root: each SIM's network and link as Android reports them to any app. */
        val android: Map<Int, AndroidSide>? = null,
        /** Per SIM: bands requested by the network's capability enquiry and bands the phone reported. */
        val bands: Map<Int, CapabilityBands>? = null,
        /** Likely vendor of each eNB seen broadcasting (by VendorTracker.key). */
        val vendors: Map<String, EnbVendor>? = null,
        /** Each SIM's NR serving-cell frame structure from RRC (MIB SSB offset, TDD patterns). */
        val frames: Map<Int, NrFrame>? = null,
        /** Each SIM's 3G RRC state, last connection request and cell uplink parameters. */
        val umts: Map<Int, UmtsCellInfo>? = null,
    )

    /**
     * Per-batch cache so the trackers, the summary and the facts share one decoding per message: the trackers process
     * the batch log by log, then the summary and facts process it again.
     */
    private val decoded = java.util.IdentityHashMap<L3Message, AsnNode?>()
    private fun decodeOnce(message: L3Message): AsnNode? {
        if (decoded.containsKey(message)) return decoded[message]
        return decoder.decode(message).also { decoded[message] = it }
    }

    private val facts = com.efira.app.modem.asn1.MessageFacts()

    /** Reassembles system information segmented over several messages. */
    private val joiner = BroadcastJoiner()
    private val turns = EventTracker(::decodeOnce)
    private val broadcast = BroadcastTracker(::decodeOnce)
    private val siteCarriers = SiteCarrierTracker(::decodeOnce)
    private val csi = CsiPortsTracker(::decodeOnce)
    private val capabilities = CapabilityBandsTracker(::decodeOnce)
    private val vendors = VendorTracker(::decodeOnce)
    private val frames = NrFrameTracker(::decodeOnce)
    private val gsm = GsmBroadcastTracker()
    private val umts = UmtsCellTracker(::decodeOnce)
    /**
     * Broadcast and site-carrier messages whose log doesn't name their cell (Shannon). They wait for the SIM's next reading and take
     * its serving LTE cell: the reading after them, not before, since a cell's broadcast is read right after the phone
     * moves to it. [namedLater], [toldLater]: one of them added something to [siteCarriers] or [broadcast].
     */
    private val waiting = ArrayList<L3Message>()
    private var namedLater = false
    private var toldLater = false
    /** A reading dropped the released connection's ports ([CsiPortsTracker.serving]); the next batch reports them. */
    private var portsMoved = false
    private val accesses = RachTracker()
    private val sessions = SessionTracker(::decodeOnce)
    private val calls = VolteTracker(::decodeOnce)
    private val before = HashMap<Int, SimRadio>()
    private val shell = HashMap<Int, ShellStats>()
    private val androidSides = HashMap<Int, AndroidSide>()

    /** The SIM's random accesses, those whose record names their cell with the settings that cell's signalling gave. */
    private fun accessesOf(slot: Int): List<RachAccess> = accesses.of(slot).map { access ->
        val cell = access.attempts.lastOrNull { it.earfcn != null && it.pci != null } ?: return@map access
        broadcast.accessSettings(slot, cell.earfcn!!, cell.pci!!)?.let(access::on) ?: access
    }

    /** The SIM's bearers and sessions as they stand; slot from 0. */
    fun sessionsOf(slot: Int): SimSessions? = sessions.of(slot)

    @Synchronized
    fun onLogs(fresh: List<ModemLog>): Changes = try {
        logs(fresh)
    } finally {
        decoded.clear()
    }

    private fun logs(fresh: List<ModemLog>): Changes {
        val signalled = fresh.filterIsInstance<L3Message>()
        // Sessions: from NAS and RRC messages (root), or from Android's data connections.
        val linked = fresh.count { it is com.efira.app.modem.qc.ShellLinks && sessions.on(it) }
        val agreed = if (signalled.count { sessions.on(it) } + linked > 0) (0..1).mapNotNull { slot -> sessions.of(slot)?.let { slot to it } }.toMap() else null
        val called = if (signalled.count { calls.on(it) } > 0) (0..1).mapNotNull { slot -> calls.of(slot)?.let { slot to it } }.toMap() else null
        // In the modem's order: an NR access takes its reason from the adjacent RRC request, logged before or after.
        var accessed = false
        for (log in fresh) {
            if (log is RachLog) accesses.on(log).also { accessed = true }
            else if (log is L3Message && accesses.onMessage(log)) accessed = true
        }
        var told = toldLater.also { toldLater = false }
        var named = false
        var configured = portsMoved.also { portsMoved = false }
        var heard = false
        var umtsTold = false
        var asked = false
        var made = false
        var framed = false
        turns.ahead(fresh)
        val marked = fresh.flatMap { log ->
            if (log is L3Message && broadcast.on(log)) told = true
            if (log is L3Message && gsm.on(log)) heard = true
            if (log is L3Message && umts.on(log)) umtsTold = true
            if (log is L3Message && csi.on(log)) configured = true
            if (log is L3Message && capabilities.on(log)) asked = true
            if (log is L3Message && vendors.on(log)) made = true
            if (log is L3Message && frames.on(log)) framed = true
            if (gnbLengths != null && log is L3Message && log.layer == L3Layer.NR_RRC && log.name == "SIB1") decodeOnce(log)?.let(gnbLengths::onSib1)
            if (log is L3Message && (log.arfcn == null || log.pci == null) && (MessageCarriers.isCandidate(log) || broadcast.isCandidate(log))) {
                if (waiting.size >= MAX_WAITING) waiting.removeAt(0)
                waiting += log
            } else if (log is L3Message && siteCarriers.on(log)) {
                named = true
            }
            turns.on(log)
        }
        if (namedLater) named = true.also { namedLater = false }
        val rach = if (accessed || told) (0..1).associateWith(::accessesOf).filterValues { it.isNotEmpty() } else null
        // Summaries and facts per message, after the trackers (they read the messages as originally named).
        val listed = signalled.map { message ->
            val summary = runCatching { com.efira.app.modem.asn1.MessageSummary.of(message, ::decodeOnce) }.getOrNull()
            val joined = runCatching { joiner.on(message) }.getOrDefault(emptyList())
            // A block that ends in this message says its facts here.
            val whole = if (joined.isEmpty()) message else message.with(null, null, emptyList(), joined)
            val found = runCatching { facts.of(whole, ::decodeOnce) }.getOrDefault(emptyList())
            if (summary == null && found.isEmpty() && joined.isEmpty()) message else message.with(summary?.inside, summary?.detail, found, joined)
        }
        val linkStats = fresh.filterIsInstance<com.efira.app.modem.qc.ShellStatsLog>()
        for (log in linkStats) shell[log.sim - 1] = log.stats
        // Android's network and link updates arrive separately (link far more often); each keeps the other's last.
        var fromAndroid = false
        for (log in fresh) when (log) {
            is com.efira.app.modem.qc.AndroidNetLog -> androidSides[log.sim - 1] = (androidSides[log.sim - 1] ?: AndroidSide()).copy(network = log.network).also { fromAndroid = true }
            is com.efira.app.modem.qc.AndroidRatesLog -> androidSides[log.sim - 1] = (androidSides[log.sim - 1] ?: AndroidSide()).copy(rates = log.rates).also { fromAndroid = true }
            is com.efira.app.modem.qc.ImsVoiceLog -> androidSides[log.sim - 1] = (androidSides[log.sim - 1] ?: AndroidSide()).copy(ims = log.voice).also { fromAndroid = true }
            // The data SIM is marked as carrying data, every other known SIM not (none with mobile data off).
            is com.efira.app.modem.qc.DataSimLog -> {
                val carrying = if (log.on) log.sim - 1 else -1
                for (slot in (androidSides.keys + carrying).filter { it >= 0 }) androidSides[slot] = (androidSides[slot] ?: AndroidSide()).copy(data = slot == carrying)
                fromAndroid = true
            }
            else -> Unit
        }
        return Changes(
            listed, marked, rach, agreed, if (told) broadcast.uplinkPrefixes() else null, if (named) siteCarriers.carriers() else null, called,
            if (configured) csi.snapshot() else null, if (heard) gsm.snapshot() else null, if (linkStats.isNotEmpty()) HashMap(shell) else null,
            if (fromAndroid) HashMap(androidSides) else null, if (asked) capabilities.snapshot() else null,
            if (made) vendors.snapshot() else null, if (framed) frames.snapshot() else null, if (umtsTold) umts.snapshot() else null,
        )
    }

    /**
     * What earlier logs told of cells (each under its own key) and of each SIM's bands, for a session starting on a
     * processor already in use: the trackers report changes only, and a cell read again changes nothing. Connection
     * state is left out: it may have ended while nothing was read. Unknown parts are null.
     */
    @Synchronized
    fun known(): Changes {
        fun <K, V> Map<K, V>.told(): Map<K, V>? = takeIf { it.isNotEmpty() }
        return Changes(
            emptyList(), emptyList(), rach = null, sessions = null, prefixes = broadcast.uplinkPrefixes().told(), carriers = siteCarriers.carriers().told(),
            bands = capabilities.snapshot().told(), vendors = vendors.snapshot().told(),
            frames = frames.snapshot().mapValues { (_, frame) -> frame.withoutDedicated().copy(upperLayer = null) }.told(),
        )
    }

    /** Events from changes since the previous reading, per SIM: cell, mode or technology. */
    @Synchronized
    fun onReading(snapshot: RadioSnapshot): List<ModemEvent> = try {
        reading(snapshot)
    } finally {
        decoded.clear()
    }

    private fun reading(snapshot: RadioSnapshot): List<ModemEvent> = snapshot.sims.flatMap { sim ->
        if (gnbLengths != null) learnNcis(sim, gnbLengths)
        sim.diag?.let { diag ->
            val pcell = diag.nr.firstOrNull { it.pcell != false }
            if (csi.serving(sim.slot, sim.mode, pcell?.let { it.pci to it.arfcn })) portsMoved = true
        }
        frames.serving(sim.slot, sim.primary?.takeIf { it.rat == Rat.NR && sim.mode != NetworkMode.NR_NSA })
        if (waiting.isNotEmpty()) {
            val serving = sim.primary?.takeIf { it.rat == Rat.LTE }?.let { cell -> cell.arfcn?.let { arfcn -> cell.pci?.let { arfcn to it } } }
            waiting.removeAll { message ->
                (message.sim - 1 == sim.slot).also { mine ->
                    if (mine && serving != null) {
                        if (siteCarriers.on(message, serving)) namedLater = true
                        if (broadcast.on(message, serving)) toldLater = true
                    }
                }
            }
        }
        // Only signalling tells idle from connected, and only root can read it.
        val connected = if (snapshot.source.rooted) turns.connected(sim.slot) else null
        ModemEvents.between(before.put(sim.subscriptionId, sim), sim, snapshot.takenAt, connected, snapshot.source.rooted, turns.reported(sim.slot)) {
            turns.named(sim.slot, it, snapshot.takenAt)
        }
    }

    /** Feeds the SIM's NR cell NCIs; an NR leg without a PLMN uses the anchor's. */
    private fun learnNcis(sim: SimRadio, lengths: GnbLengths) {
        val anchor = sim.primary
        for (cell in sim.cells) {
            if (cell.rat != Rat.NR) continue
            val nci = cell.cellId ?: continue
            val own = cell.mcc != null && cell.mnc != null
            if (!own && cell.role == CellRole.NEIGHBOUR) continue
            lengths.see(if (own) cell.mcc else anchor?.mcc, if (own) cell.mnc else anchor?.mnc, nci)
        }
    }

    private companion object {
        const val MAX_WAITING = 64
    }
}
