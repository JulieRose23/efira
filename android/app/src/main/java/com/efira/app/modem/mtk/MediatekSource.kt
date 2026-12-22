package com.efira.app.modem.mtk

import android.content.Context
import android.os.Build
import android.telephony.SubscriptionManager
import com.efira.app.modem.AndroidSource
import com.efira.app.modem.CellRole
import com.efira.app.modem.NetworkMode
import com.efira.app.modem.RadioCell
import com.efira.app.modem.Rat
import com.efira.app.modem.SimRadio
import com.efira.app.modem.ordered
import com.efira.app.modem.qc.QcLogRaw
import com.efira.app.modem.Forcing
import com.efira.app.modem.ForcingCommand
import com.efira.app.modem.ModemJournal
import com.efira.app.modem.Reading
import com.efira.app.modem.SourceKind
import com.efira.app.modem.qc.RootHelper
import com.efira.app.modem.qc.hexToBytes
import com.efira.app.modem.qc.soleNrBand
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException

/** What the MediaTek helper reports about itself and the modem log so far. */
data class MediatekStatus(
    /** How the data is reached: "monitor" (MediaTek md_monitor), "pty", "wwan", or "none". */
    val mode: String,
    /** The AT channel's path, empty without one. */
    val at: String,
    /** Why the log isn't read; empty while it is. */
    val error: String,
    val bytes: Long,
    /** Bytes a second over the last five seconds. */
    val rate: Long,
    /** Ms since the log's last bytes; −1 before any came. */
    val ageMs: Long,
    /** The logger's commands and answers, in order. */
    val logger: List<Pair<String, String>>,
    /** True once the log's startup (the logger, the agent's filters) is over. */
    val started: Boolean = false,
    /** The modem's own names for its hardware and software (request 1); empty until it answers. */
    val hardware: String = "",
    val software: String = "",
    /** What startup did with the filters, in one line ("trace: 3 ranges, 3 set, 0 unanswered, 0 on; …"). */
    val start: String = "",
    /** Frames and records split out of the log, and the distinct ICD logcodes kept. */
    val frames: Long = 0,
    val records: Long = 0,
    val codes: Int = 0,
    /** Records by type ("17" = 0x11, ICD). */
    val types: Map<Int, Long> = emptyMap(),
    /** The classic trace (no agent: Helio), read by the modem's own md1_mdmlayout; its messages so far. */
    val classic: Boolean = false,
    val signalling: Long = 0,
    val engineering: Long = 0,
    /**
     * True if the modem's logging agent answered (Dimensity): its records and over-the-air messages come in the log.
     */
    val agent: Boolean = false,
)

/**
 * A phone with a MediaTek modem (Dimensity, Helio), read with root. On Helio the helper first uses MediaTek's own
 * md_monitor service for continuous engineering messages, then falls back to the classic modem trace; on a 5G modem
 * (Dimensity) the phone's modem log comes first, md_monitor only where its agent doesn't answer. The trace and
 * EM_EL1_STATUS decoding were checked on a Helio A22 (MT6761), the Dimensity transport on a Dimensity 8400.
 *
 * Cells start from Android's; a Dimensity's records add the physical layer's view (MtkNr, MtkLte: carriers,
 * neighbours) and over-the-air messages (MtkSignal). The helper starts the phone's logger, tells the modem's logging
 * agent what to send (filters and ID tables), splits the log into records and keeps the last of every measurement
 * plus events as they pass, all of which goes to the debug archive as material for decoders. Forcing goes through the
 * AT channel (MediatekAt). SIM 1 only: the helper's AT channel serves the first SIM's protocol stack.
 *
 * With [rawDiag] on (0 off, 1 standard, 2 everything) the helper's raw stream also goes into the modem log
 * ([onDiag]): the records as they came, or every byte of the logger port.
 *
 * [readings] throws [com.efira.app.modem.qc.RootFailure] when there is no root or the helper cannot start.
 */
class MediatekSource(private val context: Context, private val android: AndroidSource, private val rawDiag: () -> Int = { 0 }) {
    private val helper = RootHelper(
        context,
        asset = if (Build.SUPPORTED_64_BIT_ABIS.isEmpty()) "modem/efira-mtkd-arm" else "modem/efira-mtkd",
        process = "efira-mtkd",
        socketName = "efira_mtk",
        version = HELPER_VERSION,
        // Answers at once (the previous helper releases the socket name as it exits); an older build holds it until it
        // has restored everything (seconds on a Helio).
        startupMs = 20_000,
    )

    @Volatile
    var status: MediatekStatus? = null
        private set

    /** Where the raw stream goes (ModemMonitor: into the log being written). */
    @Volatile
    var onDiag: ((com.efira.app.modem.log.DiagRecord) -> Unit)? = null
    private val rawStream = com.efira.app.modem.qc.RawStream(com.efira.app.modem.log.DiagRecord.MEDIATEK)

    /** When the readings began (wall clock): helper messages from long before are dropped (see BACKLOG_MS). */
    @Volatile
    private var readingSince = 0L

    fun readings(intervalMs: () -> Long = { 1_000 }): Flow<Reading> = flow {
        readingSince = System.currentTimeMillis()
        heldOnly = false
        synchronized(helper) { helper.ensure() }
        atPath = runCatching { request(JSONObject().put("cmd", "version")).optString("at") }.getOrDefault("")
        startSaid = ""
        flowing = null
        poll()
        ModemJournal.add("MediaTek: AT ${atPath.ifEmpty { "none" }}, the modem log is being started")
        try {
            // A Pixel: its modem log is unknown. If none is found, readings are Android's (plus Shizuku's, which has
            // more) and root only drives forcing.
            if (onTensor()) {
                val until = System.currentTimeMillis() + TENSOR_LOG_MS
                while (status?.started != true && System.currentTimeMillis() < until) {
                    kotlinx.coroutines.delay(300)
                    poll()
                }
                status?.takeIf { it.mode == "none" }?.let { none ->
                    heldOnly = atPath.isNotEmpty()
                    throw com.efira.app.modem.qc.RootFailure(
                        com.efira.app.modem.qc.RootFailure.Reason.NO_HELPER,
                        "a Pixel's MediaTek modem: ${none.error.ifEmpty { "no modem log" }}" + if (heldOnly) "; Forcing through $atPath" else "",
                    )
                }
            }
            android.readings(intervalMs).collect { reading ->
                // Polled every round: keeps the helper alive (it exits once nobody asks) and the status current.
                poll()
                // The raw stream, whichever way the helper reads the modem (the agent, md_monitor, the classic trace).
                runCatching {
                    val level = rawDiag()
                    rawStream.pull(helper, level > 0, all = level >= 2, sink = onDiag)
                }
                val tagged = if (reading is Reading.Cells) reading.copy(snapshot = reading.snapshot.copy(source = SourceKind.MEDIATEK)) else reading
                // The agent's data only once it answered: requested earlier, on a Helio its signalling would be taken
                // (and dropped, as it names no channel) in the round its own reading begins.
                emit(
                    when {
                        classic -> runCatching { classicRound(tagged) }.getOrDefault(tagged)
                        status?.agent == true -> runCatching { agentRound(tagged) }.getOrDefault(tagged)
                        else -> tagged
                    },
                )
            }
        } finally {
            synchronized(helper) { helper.close() }
        }
    }.flowOn(Dispatchers.IO)

    /** Root reaches this modem's AT channel but no log (a Pixel): readings come without root, forcing with it. */
    @Volatile
    var heldOnly = false
        private set

    fun shutdown() {
        Thread { runCatching { synchronized(helper) { helper.stop() } } }.start()
    }

    private fun request(body: JSONObject): JSONObject = synchronized(helper) {
        try {
            helper.request(body)
        } catch (_: IOException) {
            // The helper exited (idle timeout, app update): start it again.
            helper.ensure()
            helper.request(body)
        }
    }

    // ── The modem's own messages (Helio: md_monitor, else the classic trace), read by md1_mdmlayout ──

    /** Raw signalling and random access, passed on like the other root sources' (ModemMonitor's log). */
    @Volatile
    var onLogs: ((List<QcLogRaw>) -> Unit)? = null

    /** True if the helper reads the modem through md1_mdmlayout (md_monitor or the classic trace; in its state). */
    @Volatile
    private var classic = false
    @Volatile
    private var layout: MtkLayout? = null
    private var otaSince = 0L
    private var emSince = 0L

    /** The source modules seen in each trace and message family, for a layout that doesn't list SIM 2's. */
    private val familyModules = HashMap<String, HashSet<Int>>()

    /**
     * Recent messages (code, content) → time: two traces of one message (ERRC_RRC_SIB1, ERRC_SYS_SIB1_PEER) go once.
     */
    private val lately = LinkedHashMap<Pair<Int, Int>, Long>()

    /** Each SIM's random access as its steps come, and the TA its last answer gave (cell → TA). */
    private val accesses = HashMap<Int, MtkRach.Builder>()
    private val timingAdvance = HashMap<Int, Triple<Int, Int, Int>>()
    private val lastAnswer = HashMap<Int, Int>()

    /** The sequence number for logs made here (after the helper's own for the signalling). */
    private var rachNumber = 1L shl 40

    /** 1 or 2: the SIM a message of [family] from [module] serves. */
    private fun simOf(layout: MtkLayout, family: String, module: Int): Int {
        if (layout.knowsSims) return layout.simOf(module)
        return simOfFamily(family, module)
    }

    /**
     * Without the layout's list: SIM 2's module is the one right after SIM 1's (a Dimensity 8400's list: 213, 215, 218…
     * beside 212, 214, 217…), so a module whose number less one came in its family serves SIM 2. Other modules of one family
     * are SIM 1's: a Dimensity 1050 with one SIM sends NR RRC's connection from 890 and its broadcast from 902.
     */
    private fun simOfFamily(family: String, module: Int): Int {
        val seen = familyModules.getOrPut(family) { HashSet() }
        seen += module
        return if (module - 1 in seen) 2 else 1
    }

    /**
     * The layout is read once, next to the readings; until then Android's cells pass unchanged. The helper (15+) writes
     * the lines the app reads next to the full layout (about 0.9 MB of 7.4): parsing the full one took a Helio A22 64 s
     * and more at app start. The full one is read only if the helper couldn't write its extract (and not while it may
     * still be extracting it from the partition).
     */
    @Volatile
    private var layoutLoading = false

    /** True once the layout was looked for (it may not exist). */
    @Volatile
    private var layoutTried = false

    private fun layout(): MtkLayout? {
        layout?.let { return it }
        if (!layoutLoading) {
            layoutLoading = true
            Thread {
                val started = System.nanoTime()
                val extract = java.io.File(context.filesDir, "modem/md1_mdmlayout.app.txt")
                val whole = java.io.File(context.filesDir, "modem/md1_mdmlayout.bin")
                val file = when {
                    extract.isFile -> extract
                    System.currentTimeMillis() - whole.lastModified() > WHOLE_LAYOUT_AFTER_MS -> whole
                    else -> null
                }
                layout = file?.let(MtkLayout::read)?.also {
                    ModemJournal.add("MediaTek: ${file.name} read in ${(System.nanoTime() - started) / 1_000_000} ms")
                }
                layoutTried = true
                layoutLoading = false
            }.apply { priority = Thread.NORM_PRIORITY + 2 }.start()
        }
        return null
    }

    /**
     * A modem with the logging agent (Dimensity): its over-the-air messages, and cells as its physical layer and RRC
     * report them ([withRecords]).
     */
    private fun agentRound(reading: Reading): Reading {
        runCatching { agentSignalling() }
        runCatching { agentEvents() }
        if (reading !is Reading.Cells || reading.snapshot.sims.isEmpty()) return reading
        val speech = layout?.let { l -> l.idOf(MtkCall.SPEECH)?.let { id -> id to l.message(id)!! } }
        // The registered cell's, GSM, 3G and C2K engineering messages: the last of each, as the modem sent them (by
        // layout, else MtkEmFallback).
        val gsmMessages = layout?.let { l -> (MtkGsm.MESSAGES + MtkWcdma.MESSAGES + MtkCdma.MESSAGES + MtkPlaces.MESSAGE).mapNotNull { name -> l.idOf(name)?.let { it to l.message(it)!! } }.toMap() }.orEmpty()
        val codes = MtkNr.CODES + MtkLte.CODES + listOfNotNull(speech?.first) + gsmMessages.keys
        val reply = request(
            JSONObject().put("cmd", "records")
                .put("codes", org.json.JSONArray(codes))
                .put("em", org.json.JSONArray(MtkEmFallback.RECORD_EM_INFOS)),
        )
        val list = reply.optJSONArray("records") ?: return reading
        val gsm = HashMap<Int, HashMap<String, Pair<MtkLayout.Message, ByteArray>>>()
        val selectedAt = HashMap<Int, Long>()
        val now = System.currentTimeMillis()
        fun known(bytes: ByteArray): MtkLayout.Message? {
            if (bytes.size < 28) return null
            val msgId = MtkSignal.u32(bytes, 20).toInt()
            return speech?.takeIf { msgId == it.first }?.second ?: gsmMessages[msgId] ?: MtkEmFallback.resolveAgent(bytes)
        }
        val items = (0 until list.length()).mapNotNull { index ->
            val item = list.optJSONObject(index) ?: return@mapNotNull null
            runCatching { hexToBytes(item.optString("hex")) }.getOrNull()?.let { item to it }
        }
        // The stacks' numbering first: the messages that tell it may come after those it is for.
        if (stacks.first == null) for ((_, bytes) in items) if (bytes.firstOrNull()?.toInt() == EM_RECORD) known(bytes)?.let { learn(it, bytes) }
        val records = items.mapNotNull { (item, bytes) ->
            if (bytes.firstOrNull()?.toInt() == EM_RECORD) {
                val resolved = known(bytes) ?: return@mapNotNull null
                if (resolved.name == MtkCall.SPEECH) {
                    for (sim in engineeringSims(bytes)) call(sim).speech(resolved, bytes)
                    return@mapNotNull null
                }
                if (resolved.name == MtkPlaces.MESSAGE) {
                    places.on(resolved, bytes, engineeringSims(bytes), MtkStacks.of(bytes))
                    return@mapNotNull null
                }
                if (resolved.name !in MtkGsm.MESSAGES && resolved.name !in MtkWcdma.MESSAGES && resolved.name !in MtkCdma.MESSAGES) return@mapNotNull null
                // The radio link counter is reported on change: it holds for the call it came in; the cell identity for
                // its cell, while the SIM is on GSM (withGsm).
                val fresh = when (resolved.name) {
                    MtkGsm.RADIO_LINK -> RADIO_LINK_FRESH_MS
                    MtkGsm.LAI, MtkGsm.CELL_SELECT -> Long.MAX_VALUE
                    in MtkWcdma.MESSAGES -> MtkWcdma.freshMs(resolved.name)
                    in MtkCdma.MESSAGES -> MtkCdma.freshMs(resolved.name)
                    else -> EM_FRESH_MS
                }
                if (item.optLong("age") <= fresh) {
                    for (sim in engineeringSims(bytes)) {
                        gsm.getOrPut(sim) { HashMap() }[resolved.name] = resolved to bytes
                        if (resolved.name == MtkGsm.CELL_SELECT) selectedAt[sim] = now - item.optLong("age")
                    }
                }
                return@mapNotNull null
            }
            MtkNr.record(item.optLong("age"), bytes)
        }
        for ((sim, at) in selectedAt) gsm[sim]?.let { selections.getOrPut(sim) { MtkGsm.Selected() }.check(it, at) }
        for (record in records) stacks.measured(record.protocol, record.code)
        val cells = withRecords(reading, records, nrAdvance, timingAdvance, heard, stacksFromZero, ims, calls, now, measured = measurings, legEnded = legEnded, identities = identities)
        return placed(withCdma(withWcdma(withGsm(cells, gsm, calls, now), gsm, calls, now), gsm, calls, now))
    }

    /** [reading] with the serving cells that have no identity named by NAS ([places]). */
    private fun placed(reading: Reading.Cells): Reading.Cells =
        reading.copy(snapshot = reading.snapshot.copy(sims = reading.snapshot.sims.map(places::fill)))

    /** When each protocol stack's SCells were measured, across rounds ([MtkNr.Measurings]). */
    private val measurings = HashMap<Int, MtkNr.Measurings>()

    /** Each protocol stack's LTE primary cell as RRC last named it (reported once per change), across rounds. */
    private val identities = HashMap<Int, Pair<Long, MtkLte.Identity>>()

    /** True if the modem numbers its protocol stacks from 0 ([MtkNr.slotOf]). */
    private val stacksFromZero get() = stacks.recordsFromZero

    /** True if the modem passes NAS messages in the clear: the ciphered copies next to them are then skipped. */
    private var plainNasSeen = false

    /** True if the modem passes NR paging messages themselves: its paging events are then skipped. */
    private var nrPagingTraced = false

    /** The agent's over-the-air messages since the last round (MtkSignal.OTA). */
    private fun agentSignalling() {
        val listener = onLogs ?: return
        // Channel numbers are per modem build: its layout gives them, read shortly (the helper keeps the messages).
        val layout = layout()
        if (layout == null && !layoutTried) return
        val reply = runCatching { request(JSONObject().put("cmd", "ota").put("since", otaSince)) }.getOrNull() ?: return
        val messages = reply.optJSONArray("msgs") ?: return
        // A restarted helper counts from the beginning.
        otaSince = reply.optLong("last", otaSince)
        val fresh = ArrayList<QcLogRaw>()
        val now = System.currentTimeMillis()
        lately.entries.removeAll { now - it.value > DUPLICATE_MS }
        for (index in 0 until messages.length()) {
            val item = messages.optJSONObject(index) ?: continue
            if (item.optLong("t") < readingSince - BACKLOG_MS) continue
            val channel = item.optInt("ch")
            val id = MtkSignal.channel(channel, layout?.channels?.get(channel)) ?: continue
            val pdu = runCatching { hexToBytes(item.optString("hex")) }.getOrNull()?.takeIf { it.isNotEmpty() } ?: continue
            val before = runCatching { hexToBytes(item.optString("pre")) }.getOrNull() ?: ByteArray(0)
            val payload = MtkSignal.otaPayload(id, before, pdu)
            // A fragment that can't be decoded (a GSM RR message cut to its header) is dropped.
            val told = MtkSignal.log(QcLogRaw(0, 0, 1, MtkSignal.OTA, payload)) ?: continue
            val sim = agentSim(id, item.optInt("mod"))
            // The end of an NR leg beside LTE, as signalled: the connection released, the secondary group failed.
            if (told.layer == com.efira.app.modem.qc.L3Layer.LTE_RRC && told.name in LEG_ENDS) legEnded[sim] = maxOf(legEnded[sim] ?: 0, item.optLong("t"))
            if (told.layer == com.efira.app.modem.qc.L3Layer.NR_RRC && told.channel == "PCCH") nrPagingTraced = true
            if (MtkSignal.plainNas(payload)) plainNasSeen = true
            if (plainNasSeen && MtkSignal.ciphered(payload)) continue
            // Broadcast messages may come twice, as two traces; each connection message is its own (even one equal
            // to the one before).
            if (MtkSignal.broadcast(payload)) {
                val key = MtkSignal.OTA to payload.contentHashCode()
                if (key in lately) continue
                lately[key] = now
            }
            fresh += QcLogRaw(item.optLong("n"), item.optLong("t"), sim, MtkSignal.OTA, payload)
        }
        if (fresh.isNotEmpty()) listener(fresh)
    }

    /** When each SIM's (1, 2) NR leg was last ended by the modem's signalling (wall ms; [LEG_ENDS], withModemLeg). */
    private val legEnded = HashMap<Int, Long>()

    private var eventsSince = 0L

    /** Each SIM's random access as its records pass. */
    private val agentAccesses = HashMap<Int, MtkAccess>()

    /** True if SIP comes whole as engineering messages; records with SIP fragments are then skipped. */
    private var wholeSip = false

    /** What each SIM's events last said about NR: RRC state, timing advance, power headroom. */
    private val heard = HashMap<Int, MtkNr.Heard>()

    /** How engineering messages and records number the protocol stacks. */
    private val stacks = MtkStacks()

    /** Where the modem's NAS says each SIM is registered. */
    private val places = MtkPlaces(stacks)

    /** Which GSM channel each SIM's last cell selection parameters belong to. */
    private val selections = HashMap<Int, MtkGsm.Selected>()

    /** Records handled one by one as they pass: random access (MtkAccess) as RACH logs, SIP and NR paging as signalling. */
    private fun agentEvents() {
        val sip = layout?.let { l -> l.idOf(MtkSignal.SIP_MESSAGE)?.let { id -> id to l.message(id)!! } }
        val registrations = layout?.let { l -> MtkDebug.Ims.MESSAGES.mapNotNull { name -> l.idOf(name)?.let { it to l.message(it)!! } }.toMap() }.orEmpty()
        if (registrations.isNotEmpty()) earlierRegistration(registrations)
        val codes = MtkAccess.CODES + MtkSignal.SIP_RECORD + MtkIcdLayouts.NR_PAGING + MtkNr.Heard.CODES + MtkCall.CODES + listOfNotNull(sip?.first) + registrations.keys
        val reply = runCatching {
            request(
                JSONObject().put("cmd", "recent").put("since", eventsSince)
                    .put("codes", org.json.JSONArray(codes))
                    .put("em", org.json.JSONArray(MtkEmFallback.EVENT_EM_INFOS)),
            )
        }.getOrNull() ?: return
        val messages = reply.optJSONArray("msgs") ?: return
        eventsSince = reply.optLong("last", eventsSince)
        val fresh = ArrayList<QcLogRaw>()
        for (index in 0 until messages.length()) {
            val item = messages.optJSONObject(index) ?: continue
            val bytes = runCatching { hexToBytes(item.optString("hex")) }.getOrNull() ?: continue
            if (bytes.firstOrNull()?.toInt() == EM_RECORD) {
                if (registration(registrations, bytes, item.optLong("t"))) continue
                val sipMsg = sip?.takeIf { bytes.size >= 28 && MtkSignal.u32(bytes, 20).toInt() == it.first }?.second
                    ?: MtkEmFallback.resolveAgent(bytes)?.takeIf { it.name == MtkSignal.SIP_MESSAGE }
                    ?: continue
                val (number, payload) = MtkSignal.sipMessage(sipMsg, bytes) ?: continue
                wholeSip = true
                if (item.optLong("t") >= readingSince - BACKLOG_MS) fresh += QcLogRaw(item.optLong("n"), item.optLong("t"), number, MtkSignal.SIP, payload)
                continue
            }
            val record = MtkNr.record(0, bytes) ?: continue
            val sim = if (MtkNr.slotOf(record.protocol, stacksFromZero) == 1) 2 else 1
            // Their values hold until the next one, including from before the reading began.
            if (record.code in MtkNr.Heard.CODES) {
                val state = heard.getOrPut(sim) { MtkNr.Heard() }
                val at = item.optLong("t")
                state.on(record.code, record.body, at, record.timeMs)
                if (record.code == MtkIcdLayouts.NR_SCG_FAILURE) legEnded[sim] = maxOf(legEnded[sim] ?: 0, at)
                continue
            }
            if (record.code in MtkCall.CODES) {
                call(sim).on(record.code, record.body, item.optLong("t"))
                // A call's state changes go to the log too, for its events.
                if (item.optLong("t") >= readingSince - BACKLOG_MS) MtkCall.stateLog(record.code, record.body, item.optLong("n"), item.optLong("t"), sim)?.let { fresh += it }
                continue
            }
            if (item.optLong("t") < readingSince - BACKLOG_MS) continue
            if (record.code == MtkIcdLayouts.NR_PAGING) {
                if (!nrPagingTraced) fresh += QcLogRaw(item.optLong("n"), item.optLong("t"), sim, MtkSignal.NR_PAGING, record.body)
                continue
            }
            if (record.code == MtkSignal.SIP_RECORD) {
                if (!wholeSip) MtkSignal.sipPayload(record.body)?.let { fresh += QcLogRaw(item.optLong("n"), item.optLong("t"), sim, MtkSignal.SIP, it) }
                continue
            }
            for ((code, json) in agentAccesses.getOrPut(sim) { MtkAccess() }.on(record.code, record.body)) fresh += rachLog(sim, item.optLong("t"), code, json)
        }
        if (fresh.isNotEmpty()) onLogs?.invoke(fresh)
        // A call's packets as the helper counts them (bytes the modem's own events don't report during the call).
        val now = System.currentTimeMillis()
        val counted = runCatching { MtkCall.countedOf(request(JSONObject().put("cmd", "rtp"))) }.getOrDefault(emptyMap())
        for ((stack, streams) in counted) call(if (MtkNr.slotOf(stack, stacksFromZero) == 1) 2 else 1).counted(streams, now)
        for ((sim, call) in calls) if (counted.none { (stack, _) -> (if (MtkNr.slotOf(stack, stacksFromZero) == 1) 2 else 1) == sim }) call.counted(emptyList(), now)
    }

    /** Each SIM's call, from what the modem reports about its speech. */
    private val calls = HashMap<Int, MtkCall>()

    private fun call(sim: Int): MtkCall = calls.getOrPut(sim) { MtkCall().also { it.note = { text -> ModemJournal.add("MediaTek: $text", sim - 1) } } }

    /** 1 or 2: the SIMs an engineering message serves ([MtkStacks]). */
    private fun engineeringSims(record: ByteArray): List<Int> = stacks.sims(MtkStacks.of(record), stacksFromZero)

    /** Learns the stacks' numbering from [record]; what was kept across rounds for SIM 2 before it was known moves to SIM 1. */
    private fun learn(message: MtkLayout.Message, record: ByteArray) {
        val registered = message.name == MtkPlaces.MESSAGE
        val sim = layout?.takeIf { registered && it.knowsSims }?.simOf(MtkStacks.moduleOf(record))
        if (stacksFromZero || !stacks.heard(MtkStacks.of(record), registered, sim)) return
        ims.remove(2)?.let { ims[1] = it }
        selections.remove(2)?.let { selections[1] = it }
        ModemJournal.add("MediaTek: engineering messages number the SIMs' stacks from 2")
    }

    /** Each SIM's IMS registration, from the engineering messages that report it. */
    private val ims = HashMap<Int, MtkDebug.Ims>()
    private var earlierRegistrationRead = false

    /** True if engineering message [bytes] is one of [registrations]' (number → fields); it is then consumed. */
    private fun registration(registrations: Map<Int, MtkLayout.Message>, bytes: ByteArray, at: Long): Boolean {
        if (bytes.size < 28) return false
        val message = registrations[MtkSignal.u32(bytes, 20).toInt()] ?: return false
        learn(message, bytes)
        for (sim in engineeringSims(bytes)) ims.getOrPut(sim) { MtkDebug.Ims() }.on(message, bytes, at)
        return true
    }

    /**
     * The modem reports registration on change: its state from before the reading began, as the helper kept it (the
     * last of each kind).
     */
    private fun earlierRegistration(registrations: Map<Int, MtkLayout.Message>) {
        if (earlierRegistrationRead) return
        val list = request(JSONObject().put("cmd", "records").put("codes", org.json.JSONArray(registrations.keys))).optJSONArray("records") ?: return
        earlierRegistrationRead = true
        for (k in 0 until list.length()) {
            val item = list.optJSONObject(k) ?: continue
            val bytes = runCatching { hexToBytes(item.optString("hex")) }.getOrNull() ?: continue
            if (bytes.firstOrNull()?.toInt() == EM_RECORD) registration(registrations, bytes, System.currentTimeMillis() - item.optLong("age"))
        }
    }

    /**
     * Each SIM's last NR timing advance (last successful attempt): the cell's PCI (an SCell has its own) and the TA.
     */
    private val nrAdvance = HashMap<Int, Pair<Int?, Int>>()

    /** 1 or 2: the SIM a message of OTA [id] from source module [module] serves, by the modem's own list if any. */
    private fun agentSim(id: Int, module: Int): Int {
        layout()?.takeIf { it.knowsSims }?.let { return it.simOf(module) }
        return simOfFamily("OTA ${id / 100}", module)
    }

    private fun classicRound(reading: Reading): Reading {
        val layout = layout() ?: return reading
        signalling(layout)
        rach(layout)
        if (reading !is Reading.Cells) return reading
        val names = (MtkEm.STATE + MtkGsm.MESSAGES + MtkWcdma.MESSAGES + MtkCdma.MESSAGES + MtkCall.SPEECH + MtkPlaces.MESSAGE).mapNotNull { name -> layout.idOf(name)?.let { it to name } }.toMap()
        if (names.isEmpty()) return reading
        val reply = runCatching { request(JSONObject().put("cmd", "em").put("ids", org.json.JSONArray(names.keys.toList()))) }.getOrNull() ?: return reading
        val list = reply.optJSONArray("em") ?: return reading
        // SIM (1, 2) → message → its bytes, the freshest of each.
        val got = HashMap<Int, HashMap<String, ByteArray>>()
        val whole = HashSet<Pair<Int, String>>()
        val selectedAt = HashMap<Int, Long>()
        val now = System.currentTimeMillis()
        for (index in 0 until list.length()) {
            val item = list.optJSONObject(index) ?: continue
            val name = names[item.optInt("m")] ?: continue
            val bytes = runCatching { hexToBytes(item.optString("hex")) }.getOrNull() ?: continue
            val module = item.optInt("mod")
            val sim = simOf(layout, name, module)
            if (name == MtkCall.SPEECH) {
                layout.idOf(name)?.let(layout::message)?.let { call(sim).speech(it, bytes) }
                continue
            }
            if (name == MtkPlaces.MESSAGE) {
                layout.idOf(name)?.let(layout::message)?.let { places.on(it, bytes, listOf(sim)) }
                continue
            }
            // What the modem hasn't repeated for a while no longer holds (a carrier dropped, the SIM's radio off).
            val fresh = FRESH_MS[name] ?: when (name) {
                MtkGsm.RADIO_LINK -> RADIO_LINK_FRESH_MS
                MtkGsm.LAI, MtkGsm.CELL_SELECT -> Long.MAX_VALUE
                in MtkWcdma.MESSAGES -> MtkWcdma.freshMs(name)
                in MtkCdma.MESSAGES -> MtkCdma.freshMs(name)
                else -> EM_FRESH_MS
            }
            if (item.optLong("age") > fresh) continue
            // Module 0: the helper's truncated copy from the RIL's log; md_monitor's own, where present, is complete.
            if (module == 0 && (sim to name) in whole) continue
            if (module != 0) whole += sim to name
            got.getOrPut(sim) { HashMap() }[name] = bytes
            if (name == MtkGsm.CELL_SELECT) selectedAt[sim] = now - item.optLong("age")
        }
        if (got.isEmpty()) return placed(reading)
        // 2G, 3G and C2K by the same layout, like the agent's (withGsm, withWcdma, withCdma).
        val legacy = got.mapValues { (_, mine) ->
            mine.filterKeys { it in MtkGsm.MESSAGES || it in MtkWcdma.MESSAGES || it in MtkCdma.MESSAGES }
                .mapNotNull { (name, bytes) -> layout.idOf(name)?.let(layout::message)?.let { name to (it to bytes) } }.toMap(HashMap())
        }
        for ((sim, at) in selectedAt) legacy[sim]?.let { selections.getOrPut(sim) { MtkGsm.Selected() }.check(it, at) }
        return placed(withCdma(withWcdma(withGsm(withEm(reading, layout, got, timingAdvance), legacy, calls, now), legacy, calls, now), legacy, calls, now))
    }

    /**
     * Cells as the modem's engineering messages report them, Android's where they don't ([merged]). Also without root
     * (modem/shizuku/ShellMtk), where the messages come through the RIL.
     */
    fun withEm(reading: Reading.Cells, layout: MtkLayout, got: Map<Int, Map<String, ByteArray>>, timingAdvance: Map<Int, Triple<Int, Int, Int>> = emptyMap()): Reading.Cells =
        merged(reading, layout, got, timingAdvance)

    private fun signalling(layout: MtkLayout) {
        val listener = onLogs ?: return
        val reply = runCatching { request(JSONObject().put("cmd", "ota").put("since", otaSince)) }.getOrNull() ?: return
        val messages = reply.optJSONArray("msgs") ?: return
        val fresh = ArrayList<QcLogRaw>()
        val now = System.currentTimeMillis()
        lately.entries.removeAll { now - it.value > DUPLICATE_MS }
        var skipped = 0
        for (index in 0 until messages.length()) {
            val item = messages.optJSONObject(index) ?: continue
            // A helper that ran before the app (app restarted or updated) holds up to 512 earlier messages; decoding
            // each took a minute on a Helio before the first measurement. Anything older than the reading's start minus
            // BACKLOG_MS is skipped.
            if (item.optLong("t") < readingSince - BACKLOG_MS) { skipped++; continue }
            val name = layout.ota[item.optLong("id").toInt()] ?: continue
            val pdu = runCatching { hexToBytes(item.optString("hex")) }.getOrNull()?.takeIf { it.isNotEmpty() } ?: continue
            // 2G by the channel the record names, as the agent's: a trace has messages of several channels.
            val channel = item.optInt("ch").let { MtkSignal.channel(it, layout.channels[it]) }?.takeIf(MtkSignal::gsm)
            if (channel != null) {
                val payload = MtkSignal.otaPayload(channel, ByteArray(0), pdu)
                if (MtkSignal.log(QcLogRaw(0, 0, 1, MtkSignal.OTA, payload)) == null) continue
                fresh += QcLogRaw(item.optLong("n"), item.optLong("t"), simOf(layout, "OTA ${channel / 100}", item.optInt("mod")), MtkSignal.OTA, payload)
                continue
            }
            val code = MtkSignal.code(name) ?: continue
            val key = code to pdu.contentHashCode()
            if (key in lately) continue
            lately[key] = now
            val sim = simOf(layout, name.split('_').take(2).joinToString("_"), item.optInt("mod"))
            fresh += QcLogRaw(item.optLong("n"), item.optLong("t"), sim, code, pdu)
        }
        otaSince = reply.optLong("last", otaSince)
        if (skipped > 0) ModemJournal.add("MediaTek: $skipped signalling messages from before the reading left out")
        if (fresh.isNotEmpty()) listener(fresh)
    }

    /** The random access steps since the last round, as RACH logs (MtkRach), each SIM's in arrival order. */
    private fun rach(layout: MtkLayout) {
        val listener = onLogs ?: return
        val reply = runCatching { request(JSONObject().put("cmd", "emlog").put("since", emSince)) }.getOrNull() ?: return
        val messages = reply.optJSONArray("msgs") ?: return
        emSince = reply.optLong("last", emSince)
        val fresh = ArrayList<QcLogRaw>()
        for (index in 0 until messages.length()) {
            val item = messages.optJSONObject(index) ?: continue
            if (item.optLong("t") < readingSince - BACKLOG_MS) continue
            val message = layout.message(item.optInt("m"))?.takeIf { it.name in MtkRach.NAMES } ?: continue
            val bytes = runCatching { hexToBytes(item.optString("hex")) }.getOrNull() ?: continue
            val sim = simOf(layout, "EMAC", item.optInt("mod"))
            for ((code, json) in accesses.getOrPut(sim) { MtkRach.Builder() }.on(message.name, message, bytes)) fresh += rachLog(sim, item.optLong("t"), code, json)
        }
        // An end without its Msg4 goes as is.
        val now = System.currentTimeMillis()
        for ((sim, builder) in accesses) for ((code, json) in builder.flush()) fresh += rachLog(sim, now, code, json)
        if (fresh.isNotEmpty()) listener(fresh)
    }

    private fun rachLog(sim: Int, at: Long, code: Int, json: JSONObject): QcLogRaw {
        if (code == MtkRach.CODE_MSG2 && json.has("ta")) lastAnswer[sim] = json.getInt("ta")
        if (code == MtkRach.CODE_NR_TRY && json.optInt("result", -1) == 0 && json.has("ta")) {
            nrAdvance[sim] = (if (json.has("pci")) json.getInt("pci") else null) to json.getInt("ta")
            heard[sim]?.resetMacTaDelta()
        }
        if (code == MtkRach.CODE_END && json.has("ta")) lastAnswer[sim] = json.getInt("ta")
        // A successful access's cell keeps the TA its answer gave.
        if (code == MtkRach.CODE_END && json.optInt("result", -1) == 0 && json.has("earfcn") && json.has("pci")) {
            lastAnswer[sim]?.let { timingAdvance[sim] = Triple(json.getInt("earfcn"), json.getInt("pci"), it) }
        }
        return QcLogRaw(rachNumber++, at, sim, code, json.toString().toByteArray(Charsets.UTF_8))
    }

    /** The helper's AT channel, as reported at its start. */
    @Volatile
    private var atPath = ""

    private fun poll() {
        val reply = runCatching { request(JSONObject().put("cmd", "state")) }.getOrNull() ?: return
        val at = atPath
        val logger = ArrayList<Pair<String, String>>()
        reply.optJSONArray("emd")?.let { list -> for (index in 0 until list.length()) list.optJSONObject(index)?.let { logger += it.optString("cmd") to it.optString("reply") } }
        classic = reply.optBoolean("classic")
        val types = HashMap<Int, Long>()
        reply.optJSONObject("types")?.let { counts -> counts.keys().forEach { key -> key.toIntOrNull()?.let { types[it] = counts.optLong(key) } } }
        status = MediatekStatus(
            reply.optString("mode", "?"), at, reply.optString("error"), reply.optLong("bytes"), reply.optLong("rate"), reply.optLong("age", -1), logger,
            started = reply.optBoolean("started"),
            // The helper names them in the answer's order, but the software comes first there ("MOLY.NR15…", then "MT6853").
            hardware = reply.optString("sw").trim(), software = reply.optString("hw").trim(),
            start = reply.optString("start"), frames = reply.optLong("frames"), records = reply.optLong("records"), codes = reply.optInt("codes"),
            types = types, classic = classic, signalling = reply.optLong("ota"), engineering = reply.optLong("em"), agent = reply.optBoolean("agent"),
        )
        status?.let(::journal)
    }

    /** The startup outcome last written to the log (written again on change, as the helper restarts the log). */
    private var startSaid = ""

    /** True if the modem's log was flowing when last checked; null until startup is over. */
    private var flowing: Boolean? = null

    /**
     * Writes how the log's startup went into the log once it is over (up to a minute), so a shared log or the debug
     * archive's journal shows which step failed: the logger's answers, the filters, md_monitor's refusal.
     */
    private fun journal(now: MediatekStatus) {
        if (!now.started) return
        val said = listOfNotNull(
            "MediaTek: log ${now.mode}" + if (now.agent) ", the modem's agent answers" else "",
            listOf(now.software, now.hardware).filter { it.isNotEmpty() }.joinToString(" ").ifEmpty { null },
            now.start.ifEmpty { null },
            now.logger.joinToString(", ") { (command, answer) -> if (answer.startsWith("$command,")) answer else "$command: $answer" }.ifEmpty { null }?.let { "logger: $it" },
            now.error.ifEmpty { null }?.let { "problem: $it" },
        ).joinToString(" · ")
        if (said != startSaid) {
            startSaid = said
            ModemJournal.add(said)
        }
        val comes = now.ageMs in 0..QUIET_MS
        if (comes != flowing && (comes || flowing != null || now.mode == "pty")) {
            flowing = comes
            ModemJournal.add(if (comes) "MediaTek: the modem log comes in" else "MediaTek: nothing in the modem log" + if (now.ageMs >= 0) " for ${now.ageMs / 1000} s" else "")
        }
    }

    /** The modem log the helper keeps (up to [maxBytes], newest), for the debug archive; null without the helper. */
    fun raw(maxBytes: Int = 4 shl 20): ByteArray? {
        val total = runCatching { request(JSONObject().put("cmd", "state")).optLong("bytes") }.getOrNull() ?: return null
        val out = ByteArrayOutputStream()
        var next = (total - maxBytes).coerceAtLeast(0)
        while (next < total && out.size() < maxBytes) {
            val reply = request(JSONObject().put("cmd", "raw").put("since", next).put("max", 256 * 1024))
            val bytes = hexToBytes(reply.optString("hex"))
            if (bytes.isEmpty()) break
            out.write(bytes)
            next = reply.optLong("next", next + bytes.size)
        }
        return out.toByteArray()
    }

    /**
     * The modem's records as the helper split them from the log, for the debug archive: the last of every ICD logcode
     * (measurements) and event / OTA ones as they passed, the material decoders are built from.
     */
    fun records(): String? = runCatching {
        val latest = request(JSONObject().put("cmd", "records"))
        val recent = request(JSONObject().put("cmd", "recent").put("since", 0))
        JSONObject().put("records", latest.optJSONArray("records")).put("recent", recent.optJSONArray("msgs")).toString(1)
    }.getOrNull()

    /** The helper's own account of itself as JSON, for the debug archive. */
    fun stateJson(): String? = runCatching {
        val version = request(JSONObject().put("cmd", "version"))
        val state = request(JSONObject().put("cmd", "state"))
        // "rtp": the call's counted packets, and the last such record whole, to verify the count against.
        val rtp = runCatching { request(JSONObject().put("cmd", "rtp")) }.getOrNull()
        JSONObject().put("version", version).put("state", state).put("rtp", rtp ?: JSONObject.NULL).put("props", props()).toString(2)
    }.getOrNull()

    /** One AT command through the modem's channel: the answer's lines, or why none came. */
    fun at(command: String): String = at(command, 0)

    /**
     * One AT command to a protocol stack of the modem: 0 is the first, the main SIM's ([mainSlot]) that the channel
     * serves by default, 1 the other SIM's. The helper switches the channel to the stack a command names and leaves it
     * there until another is named, so commands for the other SIM end with [home].
     */
    fun at(command: String, stack: Int): String {
        val body = JSONObject().put("cmd", "at").put("line", command)
        if (stack > 0) body.put("sim", stack)
        val reply = request(body)
        if (!reply.optBoolean("ok")) throw IOException(reply.optString("error").ifEmpty { "no answer" })
        val final = reply.optString("final")
        if (final != "OK") throw IOException("$command: " + listOf(reply.optString("reply"), final).filter { it.isNotEmpty() }.joinToString(" "))
        return reply.optString("reply")
    }

    // ── NVRAM (MtkNvram) ──

    /** The modem's database, restored by the helper beside itself from the modem's partition. */
    fun database(): java.io.File {
        val reply = request(JSONObject().put("cmd", "mddb"))
        if (!reply.optBoolean("ok")) throw IOException(reply.optString("error").ifEmpty { "no database" })
        return java.io.File(reply.getString("path"))
    }

    /** Injects [message] by [protocol] and returns the log record of its confirm, message [confirm] tagged [access]. */
    fun nvramExchange(protocol: MtkNvramProtocol, message: ByteArray, access: Int, confirm: Int): ByteArray {
        val reply = request(
            JSONObject().put("cmd", "nvram").put("dhl", protocol.inject).put("hex", message.joinToString("") { "%02x".format(it) })
                .put("cnf", confirm).put("module", protocol.module).put("access", access)
                .put("modfilter", protocol.moduleFilter).put("sapfilter", protocol.sapFilter).put("sap", protocol.sap),
        )
        if (!reply.optBoolean("ok")) throw IOException(reply.optString("error").ifEmpty { "no answer" })
        return com.efira.app.modem.qc.hexToBytes(reply.getString("hex"))
    }

    /** Switches the channel back to the main SIM after commands for the other (any first-stack command does it). */
    private fun home() {
        runCatching { at("AT+ESUO?") }
    }

    // ── Forcing ──

    /** The modem's own commands through the helper's AT channel (MediatekForcing). */
    private val forcing by lazy { MediatekForcing(if (onTensor()) TensorBands(::at, KeptMasks(context), ::subscription) else null, ::at) }

    /** The same for the other SIM's side, with the channel switched to it for each command. */
    private val otherForcing by lazy { MediatekForcing { command -> at(command, 1) } }

    /** The masks a Pixel's modem had before the app's first change (TensorBands), kept until restored. */
    private class KeptMasks(context: Context) : TensorBands.Kept {
        private val prefs = context.getSharedPreferences("mtk_masks", Context.MODE_PRIVATE)
        override fun get(key: String): String? = prefs.getString(key, null)

        // Written immediately: the modem changes right after.
        override fun set(key: String, value: String?) {
            prefs.edit().apply { if (value == null) remove(key) else putString(key, value) }.commit()
        }
    }

    /** The SIM the AT channel serves, which names the kept masks. */
    private fun subscription(): String =
        if (Build.VERSION.SDK_INT >= 34) runCatching { "sub" + SubscriptionManager.getSubscriptionId(mainSlot()) }.getOrDefault("slot${mainSlot()}") else "slot${mainSlot()}"

    /** Query-only commands and the modem's answers, for the debug archive. */
    fun answers(): String = buildString {
        runCatching { synchronized(helper) { helper.ensure() } }
        val version = runCatching { request(JSONObject().put("cmd", "version")) }.getOrNull()
        append("AT ").append(version?.optString("at")).append(", SIM ").append(version?.optString("atsim")).append("\n")
        for (command in listOf("+EPBSE?", "+EPBSE=?", "+EPBSEH?", "+EPBSEH=?", "+ERAT?", "+ERAT=?", "+EMMCHLCK?", "+EMMCHLCK=?", "+ECASW?", "+ESUO?")) {
            append("AT").append(command).append(" → ").append(runCatching { at("AT$command").ifEmpty { "OK" } }.getOrElse { it.message ?: it.javaClass.simpleName }).append("\n")
        }
        // The other SIM's side (channel switched for each): queries only.
        append("The other SIM's side (not SIM ").append(mainSlot() + 1).append("):\n")
        for (command in listOf("+COPS?", "+ERAT?", "+EPBSEH?", "+EPBSE?", "+EMMCHLCK?", "+EMMCHLCK=?")) {
            append("AT").append(command).append(" → ").append(runCatching { at("AT$command", 1).ifEmpty { "OK" } }.getOrElse { it.message ?: it.javaClass.simpleName }).append("\n")
        }
        home()
    }

    fun control(slot: Int, command: ForcingCommand?): Pair<Forcing?, String?> {
        // The channel serves the main SIM; the other is reached by switching the channel to its side.
        val main = slot == mainSlot()
        return try {
            synchronized(helper) { helper.ensure() }
            val version = runCatching { request(JSONObject().put("cmd", "version")) }.getOrNull()
            // The RIL's socket serves the first SIM unless told otherwise: a change must not reach that side.
            val other = version?.optString("atsim").orEmpty()
            if (other.isNotEmpty() && other != "0") return null to "MediaTek: the AT channel is set to another SIM (persist.vendor.service.atci.sim = $other)"
            // The RIL's sockets (atcid's, a Pixel's) pick the SIM themselves: only the modem's own channel is switched.
            if (!main && version?.optString("at").orEmpty().startsWith("/dev/socket/")) {
                return null to "MediaTek: SIM ${slot + 1} is not held from the app on this phone (its AT channel speaks for SIM ${mainSlot() + 1} alone)"
            }
            val side = if (main) forcing else otherForcing
            try {
                val failure = command?.let { runCatching { side.apply(it) }.exceptionOrNull()?.let { problem -> problem.message ?: problem.javaClass.simpleName } }
                side.read() to failure
            } finally {
                if (!main) home()
            }
        } catch (failure: Exception) {
            null to (failure.message ?: failure.javaClass.simpleName)
        }
    }

    // ── The SIM's card ──

    /**
     * The card of the SIM the helper's AT channel serves ([mainSlot]), read by `+CRSM` (MediatekSim): the same files as
     * the rootless read. Throws when the helper can't be reached.
     */
    fun sim(): com.efira.app.modem.qc.SimFiles? {
        synchronized(helper) { helper.ensure() }
        return com.efira.app.modem.shizuku.ShellSim.read(MediatekSim(::at))
    }

    /** The other SIM's card (not [mainSlot]'s), read by [otherCard]. */
    fun otherSim(): com.efira.app.modem.qc.SimFiles? {
        synchronized(helper) { helper.ensure() }
        return otherCard(::at, ::home)
    }

    /** The MediaTek properties read for the archive and status. */
    private fun props(): JSONObject {
        val out = JSONObject()
        for (name in PROPS) runCatching { out.put(name, systemProperty(name)) }
        return out
    }

    companion object {
        /** modemd/efira-mtkd.c's VERSION. */
        const val HELPER_VERSION = "39"

        /** An engineering message older than this is a carrier the L1 no longer reports. */
        private const val EM_FRESH_MS = 5_000L

        /**
         * A call's radio link counter as last reported (on change; the measurement report shows the call continues).
         */
        private const val RADIO_LINK_FRESH_MS = 120_000L

        /**
         * How long each kind stays valid without a repeat: RRC measurements come every 5 s, the serving cell's identity
         * only on change.
         */
        private val FRESH_MS = mapOf(MtkEm.MOB_MEAS to 12_000L, MtkEm.SERVING to Long.MAX_VALUE, MtkEm.MAC_500 to 3_000L, MtkEm.PS_RATE to 3_000L, MtkEm.DL_TBS to 2_000L, MtkEm.CIQ_PUSCH to 3_000L, MtkEm.UL_TPUT to 3_000L, MtkEm.PUSCH_RPT to 2_000L)

        /**
         * A Dimensity's cells and carriers from its physical layer's ICD records (MtkNr, MtkLte) and RRC's: the
         * helper's last records of those logcodes, converted to the Qualcomm helper's JSON and kept as the SIM's
         * diagnostics. Serving cell, technology, neighbours and levels are the modem's ([withModemPrimary],
         * [withModemLeg]); Android's cells only fill in what the modem hasn't reported (a cell's identity until RRC
         * names it again, a reading without records). Records go to the SIM in the protocol stack's slot
         * ([MtkNr.slotOf]) where that SIM is on the technology; else to the SIM Android has on it, else to that slot's,
         * else the first.
         */
        internal fun withRecords(
            reading: Reading.Cells, records: List<MtkNr.Record>, nrAdvance: Map<Int, Pair<Int?, Int>> = emptyMap(), lteAdvance: Map<Int, Triple<Int, Int, Int>> = emptyMap(),
            heard: Map<Int, MtkNr.Heard> = emptyMap(), stacksFromZero: Boolean = false, ims: Map<Int, MtkDebug.Ims> = emptyMap(),
            calls: Map<Int, MtkCall> = emptyMap(), now: Long = System.currentTimeMillis(),
            /** Each protocol stack's SCell measurings from earlier rounds, updated here; null: records alone. */
            measured: MutableMap<Int, MtkNr.Measurings>? = null,
            /** When each SIM's (1, 2) leg beside LTE was last ended by the modem's signalling, wall ms. */
            legEnded: Map<Int, Long> = emptyMap(),
            /**
             * Each stack's LTE primary cell as RRC last named it (MtkLte.identityOf), updated here; null: records
             * alone.
             */
            identities: MutableMap<Int, Pair<Long, MtkLte.Identity>>? = null,
        ): Reading.Cells {
            val sims = reading.snapshot.sims.toMutableList()
            val stats = HashMap<Int, String>()
            // Counted from 1, a record of stack 0 is no SIM's: beside numbered ones it must not take a SIM.
            val owned = if (stacksFromZero || records.none { it.protocol > 0 }) records else records.filter { it.protocol > 0 }
            for ((protocol, mine) in owned.groupBy { it.protocol }) {
                val seen = measured?.getOrPut(protocol) { MtkNr.Measurings() }?.also { it.on(mine, now) } ?: MtkNr.Measurings.of(mine, now)
                val named = MtkLte.identityOf(mine, identities?.get(protocol))?.also { identities?.put(protocol, it) }?.second
                val nr = MtkNr.statistics(mine, seen)
                val lte = MtkLte.statistics(mine, seen)
                fun on(rat: Rat, sim: SimRadio) = sim.cells.any { it.role == CellRole.PRIMARY && it.rat == rat }
                // The SIM's technology per the modem's own measurements: LTE if it measures an LTE cell it is on (with
                // or without NR), NR if it measures only NR. Android reported it 1–2 s late.
                val rat = if (lte == null) Rat.NR else Rat.LTE
                // 5G with an LTE anchor: one SIM's figures, LTE and NR carriers together; LTE alone: NR beams heard.
                val json = when {
                    lte == null -> nr ?: continue
                    nr == null -> lte.apply { MtkNr.beams(mine)?.let { put("nr_nb", it) } }
                    else -> lte.apply {
                        put("nr", nr.getJSONArray("nr"))
                        nr.optJSONArray("nr_nb")?.let { put("nr_nb", it) }
                        nr.optJSONObject("layers")?.let { put("layers", (optJSONObject("layers") ?: JSONObject()).put("nr", it.get("nr"))) }
                    }
                }
                val slot = MtkNr.slotOf(protocol, stacksFromZero)
                // Only unclaimed SIMs: a previous stack in this loop already gave its SIM modem cells, which must not
                // pull the next stack onto the same slot when Android had no cells on either.
                val target = sims.indexOfFirst { it.diag == null && it.slot == slot && on(rat, it) }.takeIf { it >= 0 }
                    ?: sims.indexOfFirst { it.diag == null && on(rat, it) }.takeIf { it >= 0 }
                    ?: sims.indexOfFirst { it.diag == null && it.slot == slot }.takeIf { it >= 0 }
                    ?: sims.indexOfFirst { it.diag == null }.takeIf { it >= 0 } ?: continue
                val number = sims[target].slot.takeIf { it in 0..1 }?.plus(1) ?: 1
                val said = heard[number]
                val cells = json.optJSONArray("nr")
                val primary = cells?.optJSONObject(0)
                // NR's TA as the modem last set it, else from its last access to this cell (an SCell's access gives
                // another); LTE's from the last access while its cell is the serving one.
                (said?.advance(primary?.optInt("scs", 15))
                    ?: nrAdvance[number]?.takeIf { (pci, _) -> pci == null || pci == primary?.optInt("pci") }?.second?.let { (it + (said?.macTaDelta() ?: 0)).coerceIn(0, 4095) })
                    ?.takeIf { primary != null }?.let { json.put("nr_ta", it) }
                if (primary != null) said?.rrc?.let { json.put("nr_rrc", it) }
                if (rat == Rat.LTE) said?.lteRrc?.let { json.put("lte_rrc", it) }
                for (k in 0 until (cells?.length() ?: 0)) cells!!.getJSONObject(k).let { c -> said?.headroom(c.optInt("cc"), now)?.let { c.put("ul_phr", it) } }
                // NR-DC's PSCell as the modem names it.
                if (rat == Rat.NR && cells != null) said?.nrdcCell?.let { MtkNr.markNrdc(cells, it) }
                val debug = (if (cells != null) MtkDebug.nr(mine, cells) else null) ?: JSONObject()
                if (primary != null) said?.drx(now)?.let { debug.put("drx", it) }
                ims[number]?.json(now)?.let { debug.put("ims", it) }
                // Always present on NR, so the debug values don't appear and disappear.
                if (primary != null || debug.length() > 0) json.put("dbg", debug)
                calls[number]?.put(json, now)
                val csiRsrp = primary?.takeIf { it.has("csi_rsrp") }?.optDouble("csi_rsrp")
                var lteTa: Int? = null
                lteAdvance[number]?.let { (earfcn, pci, ta) ->
                    val served = json.optJSONArray("carriers")?.optJSONObject(0)
                    if (served != null && served.optInt("earfcn") == earfcn && served.optInt("pci") == pci) {
                        json.put("lte_ta", ta)
                        lteTa = ta
                    }
                }
                val line = json.toString()
                val diag = runCatching { com.efira.app.modem.qc.DiagStats.parse(JSONObject(line)) }.getOrNull() ?: continue
                val nrRssi = MtkNr.rssi(mine)
                val lteRssi = MtkLte.rssi(mine)
                var radio = sims[target].withModemPrimary(rat, diag, named, said?.nrCell, if (rat == Rat.LTE) lteRssi[0] else nrRssi, csiRsrp, lteTa)
                // The NR leg beside LTE as the modem reports it, where its log has NR at all (NR serving cell records
                // of any age).
                val ended = listOfNotNull(legEnded[number], said?.scgFailedAt?.takeIf { it > 0 }).maxOrNull()
                if (rat == Rat.LTE && mine.any { it.code == MtkNrLayouts.SERVING }) radio = radio.withModemLeg(seen.leg(ended), diag)
                // LTE-A with an active SCell; 5G NSA as the leg says ([withModemLeg]), or as Android says where the log
                // has no NR.
                radio = radio.copy(mode = when {
                    rat == Rat.NR -> NetworkMode.NR_SA
                    radio.mode == NetworkMode.NR_NSA -> NetworkMode.NR_NSA
                    diag.carriers.any { it.slot > 0 && it.state == 2 } -> NetworkMode.LTE_CA
                    else -> NetworkMode.LTE
                })
                val known = radio.cells
                // LTE carriers aggregated beside the primary cell, which Android doesn't list (a neighbour that is the
                // same cell no longer counts as one): active and configured-but-inactive ones, as other modems' cells
                // have them. A Dimensity 8400's second B3 carrier was active for seconds at a time, absent in between.
                val aggregated = diag.carriers.filter { it.slot > 0 && (it.state ?: 0) > 0 && it.earfcn != null && it.pci != null }
                fun aggregated(cell: RadioCell) = cell.rat == Rat.LTE && aggregated.any { it.earfcn?.toInt() == cell.arfcn && it.pci == cell.pci }
                val scells = aggregated.filter { c -> known.none { it.rat == Rat.LTE && it.role != CellRole.NEIGHBOUR && it.arfcn == c.earfcn?.toInt() && it.pci == c.pci } }.map { c ->
                    RadioCell(
                        rat = Rat.LTE, role = CellRole.SECONDARY, pci = c.pci, arfcn = c.earfcn?.toInt(), band = c.band, bandwidthKhz = c.bandwidthMhz?.let { (it * 1000).toInt() },
                        rsrp = c.rsrp, rsrq = c.rsrq, sinr = c.sinr, rssi = lteRssi[c.slot],
                    )
                }
                // NR alone: its SCells as the modem measures them (Android names only the primary cell).
                val nrScells = if (rat != Rat.NR) emptyList() else diag.nr.filter { c -> c.pcell != true && known.none { it.rat == Rat.NR && it.role != CellRole.NEIGHBOUR && it.pci == c.pci && it.arfcn?.toLong() == c.arfcn } }.map { c ->
                    RadioCell(
                        rat = Rat.NR, role = CellRole.SECONDARY, pci = c.pci, arfcn = c.arfcn.toInt(), band = c.band ?: soleNrBand(c.arfcn),
                        bandwidthKhz = c.bandwidthMhz?.let { it * 1000 }, rsrp = c.rsrp, rsrq = c.rsrq, sinr = c.sinr, beam = c.ssb,
                    )
                }
                // Neighbours come from the modem only: Android on this modem listed no LTE neighbour in a connection
                // and NR ones without beams (Dimensity 8400, Telekom.de). LTE's as LTE measures them, or as NR does on
                // NR alone; NR's one row per beam (MtkNr.beams), with its SSB index.
                val lteNeighbours = if (rat == Rat.LTE) diag.lteNeighbours.map { c ->
                    RadioCell(rat = Rat.LTE, role = CellRole.NEIGHBOUR, pci = c.pci, arfcn = c.earfcn.toInt(), rsrp = c.rsrp, rsrq = c.rsrq, sinr = c.sinr)
                } else MtkNr.lteCells(mine).map { c ->
                    RadioCell(rat = Rat.LTE, role = CellRole.NEIGHBOUR, pci = c.pci, arfcn = c.earfcn.toInt(), rsrp = c.rsrp, rsrq = c.rsrq, sinr = c.sinr)
                }
                val beamRows = diag.nrNeighbours.orEmpty().map { b ->
                    RadioCell(rat = Rat.NR, role = CellRole.NEIGHBOUR, pci = b.pci, arfcn = b.arfcn.toInt(), rsrp = b.rsrp, rsrq = b.rsrq, sinr = b.sinr, beam = b.beam)
                }
                // An NR cell beside an LTE anchor that Android gives without band or width takes them from the modem's
                // carrier, plus its levels and beam, as Qualcomm's cells use the measured ones: on Telekom.de's B3
                // anchor Android's leg lacked SS-SINR half the time (always under load) and its RSRQ stuck at −11
                // (Dimensity 8400). The first carrier's RSSI and CSI-RSRP are the modem's as well.
                fun named(cell: RadioCell): RadioCell {
                    val carrier = diag.nr.firstOrNull { it.pci == cell.pci && (cell.arfcn == null || it.arfcn == cell.arfcn.toLong()) } ?: return cell
                    val first = primary?.takeIf { it.optInt("pci", -1) == carrier.pci && it.optLong("arfcn") == carrier.arfcn }
                    return cell.copy(
                        band = carrier.band ?: cell.band, bandwidthKhz = carrier.bandwidthMhz?.let { it * 1000 } ?: cell.bandwidthKhz,
                        rsrp = carrier.rsrp ?: cell.rsrp, rsrq = carrier.rsrq ?: cell.rsrq, sinr = carrier.sinr ?: cell.sinr, beam = carrier.ssb ?: cell.beam,
                        rssi = (if (first != null) nrRssi else null) ?: cell.rssi, csiRsrp = (if (first != null) csiRsrp else null) ?: cell.csiRsrp,
                    )
                }
                val listed = known.filter { it.role != CellRole.NEIGHBOUR || (it.rat != Rat.LTE && it.rat != Rat.NR) }
                    .map { cell -> if (cell.rat == Rat.NR && cell.role == CellRole.SECONDARY) named(cell) else cell }
                sims[target] = radio.copy(diag = diag, cells = (listed + scells + nrScells + lteNeighbours.filter { !aggregated(it) } + beamRows).ordered())
                stats[sims[target].slot] = line
            }
            if (stats.isEmpty()) return reading
            return reading.copy(snapshot = reading.snapshot.copy(sims = sims), stats = reading.stats + stats)
        }

        /**
         * The SIM's serving cell as the modem measures it, replacing Android's ([rat]: LTE's primary carrier of [diag],
         * else NR's): channel, PCI, levels, band and width ([rssi] the carrier's), and, where RRC last named that cell
         * ([lteCell], [nrCell]), its network, tracking area and identity; [ta] is LTE's TA from the last access to it.
         * Android's cell with the same channel and PCI fills in what the modem hasn't reported (the identity until RRC
         * names the cell again, NR's CSI levels). Android's primary cell on another channel, PCI or technology is no
         * longer the SIM's (Android reports handovers and technology changes 1–2 s late), nor is its NR leg on NR
         * alone.
         */
        private fun SimRadio.withModemPrimary(
            rat: Rat, diag: com.efira.app.modem.qc.DiagStats, lteCell: MtkLte.Identity?, nrCell: MtkNr.NrIdentity?, rssi: Double?, csiRsrp: Double?, ta: Int?,
        ): SimRadio {
            val before = primary
            val made = when (rat) {
                Rat.LTE -> {
                    val c = diag.carriers.firstOrNull { it.slot == 0 } ?: return this
                    val earfcn = c.earfcn?.toInt() ?: return this
                    val pci = c.pci ?: return this
                    val same = before?.takeIf { it.rat == Rat.LTE && it.arfcn == earfcn && it.pci == pci }
                    val told = lteCell?.takeIf { it.earfcn == earfcn.toLong() && (it.pci == null || it.pci == pci) }
                    (same ?: RadioCell(rat = Rat.LTE, role = CellRole.PRIMARY, pci = pci, arfcn = earfcn)).copy(
                        mcc = told?.mcc ?: same?.mcc, mnc = told?.mnc ?: same?.mnc, tac = told?.tac ?: same?.tac, cellId = told?.cellId ?: same?.cellId,
                        band = c.band ?: told?.band ?: same?.band, bandwidthKhz = c.bandwidthMhz?.let { (it * 1000).toInt() } ?: told?.bandwidthKhz ?: same?.bandwidthKhz,
                        rsrp = c.rsrp ?: same?.rsrp, rsrq = c.rsrq ?: same?.rsrq, sinr = c.sinr ?: same?.sinr, rssi = rssi ?: same?.rssi,
                        timingAdvance = ta ?: same?.timingAdvance,
                    )
                }
                else -> {
                    val c = diag.nr.firstOrNull { it.pcell == true } ?: diag.nr.firstOrNull() ?: return this
                    val same = before?.takeIf { it.rat == Rat.NR && it.pci == c.pci && (it.arfcn == null || it.arfcn.toLong() == c.arfcn || it.arfcn.toLong() == c.dlArfcn) }
                    val told = nrCell?.takeIf { it.arfcn == c.arfcn && (it.pci == null || it.pci == c.pci) }
                    (same ?: RadioCell(rat = Rat.NR, role = CellRole.PRIMARY, pci = c.pci, arfcn = c.arfcn.toInt())).copy(
                        arfcn = c.arfcn.toInt(),
                        mcc = told?.mcc ?: same?.mcc, mnc = told?.mnc ?: same?.mnc, tac = told?.tac ?: same?.tac, cellId = told?.nci ?: same?.cellId,
                        band = c.band ?: told?.band ?: same?.band ?: soleNrBand(c.arfcn),
                        bandwidthKhz = c.bandwidthMhz?.let { it * 1000 } ?: told?.bandwidthMhz?.let { it * 1000 } ?: same?.bandwidthKhz,
                        rsrp = c.rsrp ?: same?.rsrp, rsrq = c.rsrq ?: same?.rsrq, sinr = c.sinr ?: same?.sinr, beam = c.ssb ?: same?.beam,
                        rssi = rssi ?: same?.rssi, csiRsrp = csiRsrp ?: same?.csiRsrp,
                    )
                }
            }
            // Android's primary cell goes (a handover's old cell, another technology's); on NR alone so do the carriers
            // it names beside it (a leg beside LTE it still reports): NR's own SCells come from the modem there.
            val kept = cells.filter { cell -> cell.role == CellRole.NEIGHBOUR || (cell.role == CellRole.SECONDARY && rat == Rat.LTE) }
            return copy(cells = (listOf(made) + kept).ordered())
        }

        /**
         * The NR leg beside an LTE primary cell as the modem reports it: the NR cells it measures as serving now
         * ([measured], by rhythm: every 0.1–0.4 s while the leg is up, none after the modem's signalling ended it;
         * [MtkNr.Measurings.leg]). Those form the leg (Android's NR cell of that identity, else one built from the
         * modem's carrier) and the SIM is on 5G NSA; with none the leg is gone, its cells are neighbours, the SIM on
         * LTE. Android's nrState (AndroidSource.withNrLeg) lagged the leg's end by 1.2–1.6 s. On a
         * Dimensity 8400 these measurements come only with the leg or on NR alone (from 0.1 s after the secondary group
         * was added to 0.2 s before release, none in an LTE connection without it). Counting any NR record of a second
         * as the leg would include NR cells LTE merely measures.
         */
        private fun SimRadio.withModemLeg(measured: Set<MtkNr.Measurings.Cell>, diag: com.efira.app.modem.qc.DiagStats): SimRadio {
            if (primary?.rat != Rat.LTE) return this
            val legs = measured.map { it.pci to it.channel }
            fun leg(cell: RadioCell) = cell.rat == Rat.NR && cell.pci != null && legs.any { (pci, channel) -> pci == cell.pci && (cell.arfcn == null || cell.arfcn.toLong() == channel) }
            if (legs.isEmpty()) {
                if (mode != NetworkMode.NR_NSA && cells.none { it.rat == Rat.NR && it.role == CellRole.SECONDARY }) return this
                val kept = cells.mapNotNull { cell ->
                    when {
                        cell.rat != Rat.NR || cell.role != CellRole.SECONDARY -> cell
                        cell.pci == null && cell.arfcn == null -> null
                        else -> cell.copy(role = CellRole.NEIGHBOUR)
                    }
                }
                return copy(mode = if (mode == NetworkMode.NR_NSA) NetworkMode.LTE else mode, cells = kept.ordered())
            }
            // Android's NR cells: the leg's are carriers; one it still calls the leg (the leg moved) is a neighbour.
            val listed = cells.map { cell ->
                when {
                    cell.rat != Rat.NR || cell.pci == null -> cell
                    leg(cell) -> if (cell.role == CellRole.SECONDARY) cell else cell.copy(role = CellRole.SECONDARY)
                    cell.role == CellRole.SECONDARY -> cell.copy(role = CellRole.NEIGHBOUR)
                    else -> cell
                }
            }
            val added = legs.filter { (pci, channel) -> listed.none { it.rat == Rat.NR && it.role == CellRole.SECONDARY && it.pci == pci && (it.arfcn == null || it.arfcn.toLong() == channel) } }.map { (pci, channel) ->
                val carrier = diag.nr.firstOrNull { it.pci == pci && it.arfcn == channel }
                RadioCell(
                    rat = Rat.NR, role = CellRole.SECONDARY, pci = pci, arfcn = channel.toInt(), band = carrier?.band, bandwidthKhz = carrier?.bandwidthMhz?.let { it * 1000 },
                    rsrp = carrier?.rsrp, rsrq = carrier?.rsrq, sinr = carrier?.sinr, beam = carrier?.ssb,
                )
            }
            return copy(mode = NetworkMode.NR_NSA, cells = (listed + added).ordered())
        }

        /**
         * The modem's engineering messages over Android's cells: per SIM (1, 2), each message's freshest bytes ([got]),
         * read by [layout]. The L1's cell and levels, its aggregated carriers, RRC's neighbours and the cell identity
         * replace Android's where they differ; the L1's figures become each SIM's diagnostics (kept in the log as
         * [Reading.Cells.stats]). [timingAdvance]: each SIM's last random access's (cell → TA).
         */
        internal fun merged(reading: Reading.Cells, layout: MtkLayout, got: Map<Int, Map<String, ByteArray>>, timingAdvance: Map<Int, Triple<Int, Int, Int>> = emptyMap()): Reading.Cells {
            val stats = HashMap<Int, String>()
            val sims = reading.snapshot.sims.mapIndexed { index, sim ->
                val number = (sim.slot.takeIf { it in 0..1 } ?: index) + 1
                val mine = got[number] ?: return@mapIndexed sim
                fun message(name: String) = mine[name]?.let { bytes -> layout.idOf(name)?.let(layout::message)?.let { it to bytes } }
                val measured = message(MtkEm.MOB_MEAS)?.let { (m, b) -> MtkEm.mobMeas(m, b) }
                val serving = message(MtkEm.SERVING)?.let { (m, b) -> MtkEm.serving(m, b) }
                // Without L1 status (the SIM whose radio isn't active), the serving cell as RRC measures it.
                val l1 = message(MtkEm.EL1_STATUS)?.let { (m, b) -> MtkEm.el1Status(m, b) }.orEmpty()
                val carriers = l1.ifEmpty { listOfNotNull(measured?.asCarrier(serving)) }
                val mac = message(MtkEm.MAC_500)?.let { (m, b) -> MtkEm.mac(m, b) }
                val data = message(MtkEm.PS_RATE)?.let { (m, b) -> MtkEm.dataRates(m, b) }
                val blocks = message(MtkEm.DL_TBS)?.let { (m, b) -> MtkEm.dlBlocks(m, b) }
                val ciq = message(MtkEm.CIQ_PUSCH)?.let { (m, b) -> MtkEm.ciq(m, b) }
                val ulRate = message(MtkEm.UL_TPUT)?.let { (m, b) -> MtkEm.ulRate(m, b) }
                val pusch = message(MtkEm.PUSCH_RPT)?.let { (m, b) -> MtkEm.puschReport(m, b) }
                var radio = sim.withCarriers(carriers, l1.isNotEmpty()).withMeasured(measured, l1.isNotEmpty()).withServing(serving)
                val primary = radio.primary?.takeIf { it.rat == Rat.LTE }
                val ta = timingAdvance[number]?.takeIf { (earfcn, pci, _) -> primary?.arfcn == earfcn && primary.pci == pci }?.third
                if (primary != null && (carriers.isNotEmpty() || measured != null || mac != null || data != null)) {
                    val json = MtkEm.statistics(carriers.takeIf { it.firstOrNull()?.let { c -> c.earfcn == primary.arfcn && c.pci == primary.pci } == true }.orEmpty(), measured, mac, data, ta, blocks, ciq, ulRate, pusch).toString()
                    val diag = runCatching { com.efira.app.modem.qc.DiagStats.parse(JSONObject(json)) }.getOrNull()
                    if (diag != null) {
                        // The TA of the last access to this cell, else Android's.
                        radio = radio.copy(diag = diag, cells = radio.cells.map { cell -> if (cell === primary && ta != null) cell.copy(timingAdvance = ta) else cell })
                        stats[sim.slot] = json
                    }
                }
                radio
            }
            return reading.copy(snapshot = reading.snapshot.copy(sims = sims), stats = stats)
        }

        /**
         * The L1's own levels on the cells, and the aggregated carriers Android doesn't list. Its primary carrier wins
         * where Android names another LTE cell ([l1]: the L1 status, about once a second), since Android reports
         * handovers 1–2 s late; not where Android has the SIM on another technology (the last L1 status lingers for
         * seconds after leaving LTE). LTE-A by the carriers it serves on.
         */
        private fun SimRadio.withCarriers(carriers: List<MtkEm.Carrier>, l1: Boolean): SimRadio {
            if (carriers.isEmpty()) return this
            val cells = this.cells.toMutableList()
            carriers.forEachIndexed { k, carrier ->
                val at = cells.indexOfFirst { cell ->
                    cell.rat == Rat.LTE && cell.pci == carrier.pci && cell.arfcn == carrier.earfcn &&
                        (if (k == 0) cell.role == CellRole.PRIMARY else cell.role != CellRole.NEIGHBOUR)
                }
                // The cell's RSSI: receive antenna powers summed.
                val rssi = carrier.rssiRx.takeIf { it.isNotEmpty() }?.let { list -> 10 * Math.log10(list.sumOf { Math.pow(10.0, it / 10) }) }?.let { Math.round(it * 10) / 10.0 }
                val left = cells.indexOfFirst { it.role == CellRole.PRIMARY }.takeIf { k == 0 && at < 0 && l1 && it >= 0 && cells[it].rat == Rat.LTE }
                when {
                    at >= 0 -> cells[at] = cells[at].copy(
                        rsrp = carrier.rsrp ?: cells[at].rsrp, rsrq = carrier.rsrq ?: cells[at].rsrq, sinr = carrier.sinr ?: cells[at].sinr,
                        rssi = rssi ?: cells[at].rssi, cqi = carrier.cqi ?: cells[at].cqi, band = carrier.band ?: cells[at].band,
                        bandwidthKhz = carrier.bandwidthKhz ?: cells[at].bandwidthKhz,
                    )
                    // The network of Android's cell stays (this modem's messages name none); the identity is its own.
                    left != null -> cells[left] = RadioCell(
                        rat = Rat.LTE, role = CellRole.PRIMARY, mcc = cells[left].mcc, mnc = cells[left].mnc, pci = carrier.pci, arfcn = carrier.earfcn,
                        band = carrier.band, bandwidthKhz = carrier.bandwidthKhz, rsrp = carrier.rsrp, rsrq = carrier.rsrq, sinr = carrier.sinr, cqi = carrier.cqi, rssi = rssi,
                    )
                    k > 0 -> cells += RadioCell(
                        rat = Rat.LTE, role = CellRole.SECONDARY, pci = carrier.pci, arfcn = carrier.earfcn, band = carrier.band,
                        bandwidthKhz = carrier.bandwidthKhz, rsrp = carrier.rsrp, rsrq = carrier.rsrq, sinr = carrier.sinr, cqi = carrier.cqi, rssi = rssi,
                    )
                }
            }
            val aggregated = l1 && cells.firstOrNull { it.role == CellRole.PRIMARY }?.rat == Rat.LTE && (mode == NetworkMode.LTE || mode == NetworkMode.LTE_CA)
            return copy(mode = if (aggregated) (if (carriers.size > 1) NetworkMode.LTE_CA else NetworkMode.LTE) else mode, cells = cells.ordered())
        }

        /**
         * RRC's measured neighbours, replacing Android's LTE ones where measured around the SIM's cell; the serving
         * cell takes RRC's levels where the L1's are missing ([l1]: the other SIM, whose radio isn't active, sends no
         * EL1 status).
         */
        private fun SimRadio.withMeasured(measured: MtkEm.Measured?, l1: Boolean): SimRadio {
            if (measured == null) return this
            val cells = this.cells.toMutableList()
            val primary = cells.indexOfFirst { it.role == CellRole.PRIMARY && it.rat == Rat.LTE && it.arfcn == measured.earfcn && it.pci == measured.pci }
            if (primary >= 0) {
                val cell = cells[primary]
                cells[primary] = if (l1) cell.copy(band = cell.band ?: measured.band)
                else cell.copy(rsrp = measured.rsrp ?: cell.rsrp, rsrq = measured.rsrq ?: cell.rsrq, sinr = measured.snr ?: cell.sinr, band = measured.band ?: cell.band)
                cells.removeAll { it.rat == Rat.LTE && it.role == CellRole.NEIGHBOUR }
                for (n in measured.neighbours) {
                    if (cells.none { it.rat == Rat.LTE && it.arfcn == n.earfcn && it.pci == n.pci }) cells += RadioCell(rat = Rat.LTE, role = CellRole.NEIGHBOUR, pci = n.pci, arfcn = n.earfcn, rsrp = n.rsrp, rsrq = n.rsrq)
                }
                return copy(cells = cells.ordered())
            }
            // RRC measured around another cell (it just moved): its neighbours wait.
            return this
        }

        /**
         * The serving cell's identity and TAC as RRC names them (Android 8 often omits them and names a new cell late).
         */
        private fun SimRadio.withServing(serving: MtkEm.Serving?): SimRadio {
            if (serving == null) return this
            return copy(cells = cells.map { cell ->
                if (cell.role != CellRole.PRIMARY || cell.rat != Rat.LTE || cell.arfcn != serving.earfcn || cell.pci != serving.pci) cell
                else cell.copy(cellId = serving.cellId ?: cell.cellId, tac = serving.tac ?: cell.tac, band = serving.band ?: cell.band, bandwidthKhz = serving.bandwidthKhz ?: cell.bandwidthKhz)
            })
        }

        /**
         * For offline logs without Android's cells: seeds a GSM or WCDMA primary placeholder on a SIM that had no
         * LTE/NR records so [withGsm] and [withWcdma] can populate it from engineering messages.
         */
        internal fun seedLegacy(
            reading: Reading.Cells,
            messages: Map<Int, Map<String, Pair<MtkLayout.Message, ByteArray>>>,
        ): Reading.Cells {
            if (messages.isEmpty()) return reading
            val sims = reading.snapshot.sims.map { sim ->
                if (sim.cells.isNotEmpty()) return@map sim
                val number = sim.slot.takeIf { it in 0..1 }?.plus(1) ?: 1
                val mine = messages[number] ?: return@map sim
                when {
                    MtkGsm.MEASUREMENT in mine -> sim.copy(mode = NetworkMode.GSM, cells = listOf(RadioCell(rat = Rat.GSM, role = CellRole.PRIMARY)))
                    mine.keys.any { it in MtkWcdma.MESSAGES } -> sim.copy(mode = NetworkMode.WCDMA, cells = listOf(RadioCell(rat = Rat.WCDMA, role = CellRole.PRIMARY)))
                    MtkCdma.EVL3_SERVING in mine && mine.keys.none { it in setOf(MtkCdma.XL1_TAS_V2, MtkCdma.XL1_RXAGC) } ->
                        sim.copy(mode = NetworkMode.EVDO, cells = listOf(RadioCell(rat = Rat.EVDO, role = CellRole.PRIMARY)))
                    mine.keys.any { it in MtkCdma.MESSAGES } -> sim.copy(mode = NetworkMode.CDMA, cells = listOf(RadioCell(rat = Rat.CDMA, role = CellRole.PRIMARY)))
                    else -> sim
                }
            }
            return reading.copy(snapshot = reading.snapshot.copy(sims = sims))
        }

        /**
         * GSM from the modem's engineering messages ([MtkGsm]; each SIM's, 1 or 2, by name): the statistics' "gsm"
         * (with a 2G call's codec, [calls]), the serving cell's level, BSIC and, as RR last named it, network, LAC and
         * CI, and the measured neighbours in place of Android's. Only on a SIM Android has on GSM: the report lingers
         * for seconds after leaving it.
         */
        internal fun withGsm(
            reading: Reading.Cells, messages: Map<Int, Map<String, Pair<MtkLayout.Message, ByteArray>>>, calls: Map<Int, MtkCall> = emptyMap(),
            now: Long = System.currentTimeMillis(),
        ): Reading.Cells {
            if (messages.isEmpty()) return reading
            val stats = HashMap<Int, String>()
            val sims = reading.snapshot.sims.map { sim ->
                val primary = sim.cells.firstOrNull { it.role == CellRole.PRIMARY && it.rat == Rat.GSM } ?: return@map sim
                val number = sim.slot.takeIf { it in 0..1 }?.plus(1) ?: 1
                val mine = messages[number] ?: return@map sim
                val told = mine[MtkGsm.MEASUREMENT]?.let {
                    MtkGsm.read(it, mine[MtkGsm.RADIO_LINK], mine[MtkGsm.BLK_INFO], mine[MtkGsm.TBF_INFO], mine[MtkGsm.L1_RX], mine[MtkGsm.L1_TAS])
                } ?: return@map sim
                // A report for another cell (Android's is a moment behind, or ahead): not this one's.
                if (primary.arfcn != null && primary.arfcn != told.arfcn) return@map sim
                mine[MtkGsm.CELL_SELECT]?.let(MtkGsm::selection)?.let { told.gsm.put("select", it) }
                val json = JSONObject().put("ms", 1_000).put("carriers", org.json.JSONArray()).put("gsm", told.gsm)
                told.gprs?.let { json.put("gprs", it) }
                calls[number]?.put(json, now)
                val line = json.toString()
                val diag = runCatching { com.efira.app.modem.qc.DiagStats.parse(JSONObject(line)) }.getOrNull() ?: return@map sim
                stats[sim.slot] = line
                val cells = sim.cells.filter { it.rat != Rat.GSM || it.role != CellRole.NEIGHBOUR }.toMutableList()
                val named = mine[MtkGsm.LAI]?.let { MtkGsm.identity(it) }
                cells[cells.indexOf(primary)] = primary.copy(
                    arfcn = told.arfcn, pci = told.bsic ?: primary.pci, rssi = told.rxDbm ?: primary.rssi,
                    mcc = named?.mcc ?: primary.mcc, mnc = named?.mnc ?: primary.mnc, tac = named?.lac ?: primary.tac, cellId = named?.cellId?.toLong() ?: primary.cellId,
                )
                cells += told.neighbours
                sim.copy(diag = diag, cells = cells.ordered())
            }
            if (stats.isEmpty()) return reading
            return reading.copy(snapshot = reading.snapshot.copy(sims = sims), stats = reading.stats + stats)
        }

        /**
         * 3G from the modem's engineering messages ([MtkWcdma]; each SIM's, 1 or 2, by name): the SIM's cell and, in a
         * connection, the pilot set as neighbours; the statistics' "wcdma" (RRC state, transmit power). Only on a SIM
         * Android has on WCDMA: on this modem the technology comes from Android where no LTE or NR measurements arrive.
         */
        @JvmOverloads
        internal fun withWcdma(
            reading: Reading.Cells,
            messages: Map<Int, Map<String, Pair<MtkLayout.Message, ByteArray>>>,
            calls: Map<Int, MtkCall> = emptyMap(),
            now: Long = System.currentTimeMillis(),
        ): Reading.Cells {
            if (messages.isEmpty()) return reading
            val stats = HashMap<Int, String>()
            val sims = reading.snapshot.sims.map { sim ->
                val primary = sim.cells.firstOrNull { it.role == CellRole.PRIMARY && it.rat == Rat.WCDMA } ?: return@map sim
                val number = sim.slot.takeIf { it in 0..1 }?.plus(1) ?: 1
                val told = messages[number]?.let(MtkWcdma::read) ?: return@map sim
                val json = JSONObject().put("ms", 1_000).put("carriers", org.json.JSONArray()).put("wcdma", told.wcdma)
                calls[number]?.put(json, now)
                val line = json.toString()
                val diag = runCatching { com.efira.app.modem.qc.DiagStats.parse(JSONObject(line)) }.getOrNull() ?: return@map sim
                stats[sim.slot] = line
                sim.copy(diag = diag, cells = MtkWcdma.cells(sim.cells, primary, told).ordered())
            }
            if (stats.isEmpty()) return reading
            return reading.copy(snapshot = reading.snapshot.copy(sims = sims), stats = reading.stats + stats)
        }

        /**
         * CDMA2000 1xRTT / 1xEV-DO from MediaTek C2K engineering messages ([MtkCdma]; each SIM's, 1 or 2): the
         * statistics' `"cdma"` / `"evdo"` and serving/neighbour pilot cells. Only on a SIM on CDMA or EV-DO.
         */
        @JvmOverloads
        internal fun withCdma(
            reading: Reading.Cells,
            messages: Map<Int, Map<String, Pair<MtkLayout.Message, ByteArray>>>,
            calls: Map<Int, MtkCall> = emptyMap(),
            now: Long = System.currentTimeMillis(),
        ): Reading.Cells {
            if (messages.isEmpty()) return reading
            val stats = HashMap<Int, String>()
            val sims = reading.snapshot.sims.map { sim ->
                val primary = sim.cells.firstOrNull { it.role == CellRole.PRIMARY && (it.rat == Rat.CDMA || it.rat == Rat.EVDO) } ?: return@map sim
                val number = sim.slot.takeIf { it in 0..1 }?.plus(1) ?: 1
                val told = messages[number]?.let(MtkCdma::read) ?: return@map sim
                val json = JSONObject().put("ms", 1_000).put("carriers", org.json.JSONArray())
                told.cdma?.let { json.put("cdma", it) }
                told.evdo?.let { json.put("evdo", it) }
                calls[number]?.put(json, now)
                val line = json.toString()
                val diag = runCatching { com.efira.app.modem.qc.DiagStats.parse(JSONObject(line)) }.getOrNull() ?: return@map sim
                stats[sim.slot] = line
                val cells = sim.cells.filter { (it.rat != Rat.CDMA && it.rat != Rat.EVDO) || it.role != CellRole.NEIGHBOUR }.toMutableList()
                told.serving?.let { s ->
                    cells[cells.indexOf(primary)] = primary.copy(
                        rat = s.rat, pci = s.pci ?: primary.pci, arfcn = s.arfcn ?: primary.arfcn,
                        band = s.band ?: primary.band, rssi = s.rssi ?: primary.rssi, rsrq = s.rsrq ?: primary.rsrq,
                    )
                }
                cells += told.neighbours
                sim.copy(diag = diag, cells = cells.ordered())
            }
            if (stats.isEmpty()) return reading
            return reading.copy(snapshot = reading.snapshot.copy(sims = sims), stats = reading.stats + stats)
        }

        /**
         * LTE messages that end an NR leg at once: connection release (0.2 s after the leg's last measurement in one
         * log), secondary group failure. A leg released by reconfiguration ends by its measurement rhythm.
         */
        private val LEG_ENDS = setOf("RRC Connection Release", "SCG Failure Information NR")

        /** How long to wait for a Pixel's modem log: the helper looks for md_monitor for five seconds first. */
        private const val TENSOR_LOG_MS = 9_000L

        /** The type of a record that holds an engineering message. */
        private const val EM_RECORD = 0x13

        /** Two traces of one message come within this. */
        private const val DUPLICATE_MS = 1_500L

        /** How old the full layout must be to be read when the helper's extract is missing. */
        private const val WHOLE_LAYOUT_AFTER_MS = 30_000L

        /** The modem log counts as quiet after this long. */
        private const val QUIET_MS = 10_000L

        /** How long before the readings began a helper message is still accepted. */
        private const val BACKLOG_MS = 30_000L

        val PROPS = listOf(
            "vendor.ril.mtk", "vendor.ril.mtkversion", "ro.vendor.mtk_protocol1_rat_config", "ro.vendor.mediatek.version.release",
            "vendor.mtk.md1.status", "init.svc.emdlogger1", "init.svc.mdl_coll", "init.svc.atcid-daemon-u", "gsm.version.ril-impl",
        )

        /**
         * The other SIM's card: [sim]'s commands on the second protocol stack through [at] (command, stack), then [home]
         * turns the channel back. A bare `AT` there first, so a channel that doesn't turn fails at once rather than file
         * by file: the RIL's sockets speak for one SIM, and a modem with one protocol stack has no other side.
         */
        internal fun otherCard(at: (String, Int) -> String, home: () -> Unit): com.efira.app.modem.qc.SimFiles? {
            try {
                at("AT", 1)
                return com.efira.app.modem.shizuku.ShellSim.read(MediatekSim { command -> at(command, 1) })
            } finally {
                home()
            }
        }

        /**
         * The slot (0-based) the main AT channels serve (the helper's pttynwcmd, and telephony's OEM request without a
         * SIM number): MediaTek's SIM switch names it, 1-based.
         */
        fun mainSlot(): Int =
            (systemProperty("persist.vendor.radio.simswitch").ifEmpty { systemProperty("persist.radio.simswitch") }.toIntOrNull() ?: 1).coerceAtLeast(1) - 1

        /** A system property as `getprop` gives it (no root needed for these); empty when unset. */
        fun systemProperty(name: String): String = runCatching {
            val process = ProcessBuilder("getprop", name).redirectErrorStream(true).start()
            process.inputStream.bufferedReader().readText().trim().also { process.waitFor() }
        }.getOrDefault("")

        /**
         * True if the phone's modem is most likely MediaTek's: Android names the chip maker from 12 on; before that,
         * the board name ("mt6893") gives it away.
         */
        fun likely(): Boolean {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val maker = Build.SOC_MANUFACTURER.lowercase()
                if (maker.contains("mediatek") || maker == "mtk") return true
                if (maker.contains("google")) return onTensor()
                if (maker.contains("qti") || maker.contains("qualcomm") || maker.contains("samsung")) return false
            }
            val board = (Build.HARDWARE + " " + Build.BOARD).lowercase()
            return board.startsWith("mt6") || board.startsWith("mt8") || board.contains(" mt6") || board.contains("mediatek")
        }

        /** [onTensor] once the radio software has reported. */
        @Volatile
        private var tensor: Boolean? = null

        /**
         * A Pixel with MediaTek's modem beside Google's own chip: the Pixel 11 (Tensor G6, T900 modem). Its chip
         * reports "Google" like the Shannon Pixels; the radio software tells them apart ([mediatekRadio]).
         */
        fun onTensor(): Boolean {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || !Build.SOC_MANUFACTURER.contains("google", ignoreCase = true)) return false
            tensor?.let { return it }
            val ril = runCatching { Class.forName("android.os.SystemProperties").getMethod("get", String::class.java).invoke(null, "gsm.version.ril-impl") as? String }.getOrNull()
                ?: systemProperty("gsm.version.ril-impl")
            val baseband = runCatching { Build.getRadioVersion() }.getOrNull().orEmpty()
            val found = mediatekRadio(ril, baseband, Build.SOC_MODEL)
            // Retried until the radio has started (its software has no name before).
            if (ril.isNotEmpty() || baseband.isNotEmpty()) tensor = found
            return found
        }

        /**
         * True if a Pixel's radio is MediaTek's, by what its RIL calls itself ("MTK-t900-…"; Shannon's is "Samsung
         * S.LSI Vendor RIL 5400 …"), else its modem software ("a900a-…" vs Shannon's "g5400c-…"), else its chip.
         */
        internal fun mediatekRadio(ril: String, baseband: String, soc: String): Boolean {
            val said = ril.lowercase()
            if ("mtk" in said || "mediatek" in said) return true
            if ("samsung" in said || "s.lsi" in said) return false
            val modem = baseband.trim().lowercase()
            if (modem.startsWith("g5")) return false
            if (modem.startsWith("moly") || Regex("a9\\d\\d.*").matches(modem)) return true
            return soc.trim().equals("Tensor G6", ignoreCase = true)
        }
    }
}
