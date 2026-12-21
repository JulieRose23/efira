package com.efira.app.modem.log

import com.efira.app.modem.AHEAD_MS
import com.efira.app.modem.CHART_KEEP_MS
import com.efira.app.modem.HISTORY_MOST
import com.efira.app.modem.HISTORY_MS
import com.efira.app.modem.LatLon
import com.efira.app.modem.ModemEvent
import com.efira.app.modem.ModemJournal
import com.efira.app.modem.ModemProcessor
import com.efira.app.modem.RachAccess
import com.efira.app.modem.RadioCell
import com.efira.app.modem.Reading
import com.efira.app.modem.Sample
import com.efira.app.modem.SimSessions
import com.efira.app.modem.asn1.FactKind
import com.efira.app.modem.asn1.MessageDecoder
import com.efira.app.modem.asn1.NamedCell
import com.efira.app.modem.pooled
import com.efira.app.modem.qc.L3Message
import com.efira.app.modem.qc.L3Stream
import com.efira.app.modem.qc.QcDecode
import com.efira.app.modem.qc.QcLogRaw
import com.efira.app.modem.sampleOf
import java.io.File
import java.io.IOException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * What the pages show at one moment of a session: the reading of that second (cells not yet named from the map), the
 * location, and everything up to then: signalling and events (by SIM slot), random access and bearers as they stood,
 * and the charts' last minutes.
 */
class SessionView(
    val at: Long,
    val reading: Reading?,
    val readingAt: Long?,
    val place: LatLon?,
    val messages: Map<Int, List<L3Message>>,
    val events: Map<Int, List<ModemEvent>>,
    val rach: Map<Int, List<RachAccess>>,
    val sessions: Map<Int, SimSessions>,
    val prefixes: Map<String, Boolean>,
    internal val history: Map<Int, List<Sample>>,
    /** Carriers each cell advertised, by BroadcastTracker.key. */
    val carriers: Map<String, List<com.efira.app.modem.SiteCarrier>> = emptyMap(),
    /** Each SIM's last call, from its SIP signalling. */
    val calls: Map<Int, com.efira.app.modem.VolteCall> = emptyMap(),
    /** Readings after the moment that fit at the charts' right edge (none when live). */
    internal val ahead: Map<Int, List<Sample>> = emptyMap(),
    /** NR cells' CSI-RS ports as configured by RRC (for modems that don't report them). */
    val csiPorts: com.efira.app.modem.CsiPorts = com.efira.app.modem.CsiPorts.NONE,
    /** Each SIM's GSM cell broadcasts (SI 3 by cell, SI 13, SI 2quater, page mode). */
    val gsm: Map<Int, com.efira.app.modem.GsmCellInfo> = emptyMap(),
    /** No-root mode: each SIM's link as Android telephony reports it (the estimate, the modem's time). */
    val shell: Map<Int, com.efira.app.modem.ShellStats> = emptyMap(),
    /** No-root mode: what Android tells any app about each SIM's network and link. */
    val android: Map<Int, com.efira.app.modem.AndroidSide> = emptyMap(),
    /** Bands each SIM's network asked about in the capability enquiry, and what the phone reported. */
    val bands: Map<Int, com.efira.app.modem.CapabilityBands> = emptyMap(),
    /** Likely vendor of each eNB seen broadcasting, by VendorTracker.key. */
    val vendors: Map<String, com.efira.app.modem.EnbVendor> = emptyMap(),
    /** Frame structure of each SIM's NR serving cells from RRC: the MIB's SSB offset, the TDD patterns. */
    val frames: Map<Int, com.efira.app.modem.NrFrame> = emptyMap(),
    /** Each SIM's 3G RRC state, last connection request cause, power control and cell uplink. */
    val umts: Map<Int, com.efira.app.modem.UmtsCellInfo> = emptyMap(),
    /** Last known values of figures the reading's carriers lack ([com.efira.app.modem.withHeld]). */
    val linkHeld: com.efira.app.modem.LinkHeld = com.efira.app.modem.LinkHeld.NONE,
)

/**
 * One stretch of modem activity as a timeline: everything it reported, in order, written to a log file as it arrives
 * (live) or read back from one. The pages are drawn from [view] at any moment. Readings stay packed in the file (the
 * open chunk and chunks still being written stay in memory) and are unpacked when the cursor reaches them; what is
 * derived from them (events, signalling, chart numbers) is small and kept in memory.
 */
class ModemSession private constructor(
    file: File,
    val meta: LogMeta,
    private val processor: ModemProcessor,
    private val writer: LogWriter?,
    shannon: com.efira.app.modem.sec.SdmState,
    private val preset: Int = org.tukaani.xz.LZMA2Options.PRESET_DEFAULT,
) {
    /** The log file; it moves when the session is saved, and writing continues into it. */
    @Volatile
    var file: File = file
        internal set

    private val lock = Any()

    private class ReadingRef(val at: Long, val chunk: Int, val index: Int) {
        /** As [store] returns it. */
        val key: Long get() = (chunk.toLong() shl 32) or index.toLong()
    }

    private val readings = Track<ReadingRef> { it.at }
    private val places = Track<Timed<LatLon>> { it.at }
    private val indoor = Track<Timed<IndoorStep>> { it.at }
    private val messages = Array(SLOTS) { Track<L3Message> { it.at } }
    private val events = Array(SLOTS) { Track<ModemEvent> { it.at } }
    private val rach = Track<Timed<Map<Int, List<RachAccess>>>> { it.at }
    private val agreed = Track<Timed<Map<Int, SimSessions>>> { it.at }
    private val prefixes = Track<Timed<Map<String, Boolean>>> { it.at }
    private val siteCarriers = Track<Timed<Map<String, List<com.efira.app.modem.SiteCarrier>>>> { it.at }
    private val calls = Track<Timed<Map<Int, com.efira.app.modem.VolteCall>>> { it.at }
    private val gsm = Track<Timed<Map<Int, com.efira.app.modem.GsmCellInfo>>> { it.at }
    private val shell = Track<Timed<Map<Int, com.efira.app.modem.ShellStats>>> { it.at }
    private val androidSides = Track<Timed<Map<Int, com.efira.app.modem.AndroidSide>>> { it.at }
    private val ports = Track<Timed<com.efira.app.modem.CsiPorts>> { it.at }
    private val bands = Track<Timed<Map<Int, com.efira.app.modem.CapabilityBands>>> { it.at }
    private val vendors = Track<Timed<Map<String, com.efira.app.modem.EnbVendor>>> { it.at }
    private val frames = Track<Timed<Map<Int, com.efira.app.modem.NrFrame>>> { it.at }
    private val umts = Track<Timed<Map<Int, com.efira.app.modem.UmtsCellInfo>>> { it.at }
    private val linkHelds = Track<Timed<com.efira.app.modem.LinkHeld>> { it.at }

    /**
     * Marked moments in time order: app lines named [ModemJournal.MARK] less those taken back ([UnmarkRecord]). Written
     * under the lock, read without it.
     */
    @Volatile
    private var markTimes: List<Long> = emptyList()

    /** Marks taken back; their lines leave the events too. */
    @Volatile
    private var unmarked: Set<Long> = emptySet()

    /** Android's word on each SIM's data, network, links and IMS voice ([LEAD_CODES]), by code and SIM, as it changed. */
    private val androidStates = HashMap<Int, Track<QcLogRaw>>()

    /** Shares the repeating values of what is kept per reading: samples and held figures. */
    private val pool = com.efira.app.modem.ValuePool()
    private val linkHold = com.efira.app.modem.LinkHold(pool)
    private val samples = Array(SLOTS) { Track<Sample> { it.at } }

    /** Each SIM's serving cell as it changed: what it is known by, without levels. */
    private val served = Array(SLOTS) { Track<Timed<RadioCell>> { it.at } }

    /** An identity that stayed as the serving cell's PCI or channel changed, and since when ([ingestServed]). */
    private val leftBehind = arrayOfNulls<Timed<Long>>(SLOTS)

    /**
     * Names the cells of Shannon readings, and of Android's on a Shannon phone ([com.efira.app.modem.sec.SdmIdentity]);
     * what it changed, by reading ref.
     */
    private val identity = com.efira.app.modem.sec.SdmIdentity(android = com.efira.app.modem.sec.ShannonSource.likely(meta.chip, meta.baseband))
    private val identities = HashMap<Long, Map<Int, com.efira.app.modem.sec.SdmIdentity.Identity>>()

    /**
     * Signalling reassembly state: segmented messages, messages split across two logs, and the Shannon decoder state
     * ([L3Stream.shannon]; in a live session, the live modem's own).
     */
    private val stream = L3Stream(shannon)

    /** Signalling the modem kept from before the session, timed by its own clock. */
    private val tickTimes = TickTimes()

    /** Chunks by number: each one's location in the file, once written. */
    private val chunks = ArrayList<ChunkInfo?>()

    /** Records of sealed chunks, by number, until they are on disk. */
    private val pending = HashMap<Int, List<LogRecord>>()

    /** The chunk being filled (live sessions). */
    private val builder = ChunkBuilder()
    private var open = Track<LogRecord> { it.at }
    private val io: ExecutorService? = writer?.let { Executors.newSingleThreadExecutor { task -> Thread(task, "modem-log").apply { isDaemon = true } } }

    /** Recently unpacked chunks (LRU). */
    private val cache = object : LinkedHashMap<Int, List<LogRecord>>(4, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, List<LogRecord>>?) = size > CACHED_CHUNKS
    }
    @Volatile
    private var lastDecoded: Pair<ReadingRef, Reading>? = null

    /** True after a write failed (e.g. the disk is full); later data stays in memory only. */
    @Volatile
    var writeFailed = false
        private set

    /** Times of the first and last record of any kind. */
    @Volatile
    var firstAt = 0L
        private set

    @Volatile
    var lastAt = 0L
        private set

    val readingCount: Int get() = readings.size

    val firstReadingAt: Long? get() = readings.size.takeIf { it > 0 }?.let { readings.keyAt(0) }
    val lastReadingAt: Long? get() = readings.size.takeIf { it > 0 }?.let { readings.keyAt(it - 1) }

    /** How many readings came from [from] to [to]. */
    fun readingsIn(from: Long, to: Long): Int = readings.count(to) - readings.count(from - 1)

    /** The reading after (+1) or before (−1) the one shown at [at]; null at the ends. */
    fun stepFrom(at: Long, direction: Int): Long? {
        val shown = readings.count(at) - 1
        val index = if (direction > 0) shown + 1 else shown - 1
        return index.takeIf { it in 0 until readings.size }?.let { readings.keyAt(it) }
    }

    /** Events of all SIMs for the timeline marks; app events, stored under each SIM, appear once. */
    fun allEvents(): List<ModemEvent> = events.flatMap { it.all() }.distinct().sortedBy { it.at }.let(::withoutUnmarked)

    /** Marked moments, in time order ([mark]; car mode's marks too). */
    fun marks(): List<Long> = markTimes

    /**
     * Marks the moment [at] (the moment on screen) with a [ModemJournal.MARK] line; not within [MARK_NEAR_MS] of
     * another mark. False if nothing was written: a log read back, or ended.
     */
    fun mark(at: Long): Boolean = synchronized(lock) {
        if (writer == null || closed || markTimes.any { kotlin.math.abs(it - at) < MARK_NEAR_MS }) return@synchronized false
        val line = AppRecord(at, -1, ModemJournal.MARK)
        store(line)
        ingestApp(line)
        true
    }

    /** Takes back the mark at [mark]; false if there is none, or the log can't be written. */
    fun unmark(mark: Long): Boolean = synchronized(lock) {
        if (writer == null || closed || mark !in markTimes) return@synchronized false
        val record = UnmarkRecord(maxOf(lastAt, mark), mark)
        store(record)
        ingestUnmark(record)
        true
    }

    private fun withoutUnmarked(list: List<ModemEvent>): List<ModemEvent> {
        val gone = unmarked
        return if (gone.isEmpty()) list else list.filter { !(it.title == ModemJournal.MARK && it.at in gone) }
    }

    // ── Input ─────────────────────────────────────────────────────────────

    /**
     * Adds a reading ([record] is what the log keeps) and returns it as the session shows it, which the live page
     * should show too (Shannon: each cell with its own identity, [com.efira.app.modem.sec.SdmIdentity]).
     */
    fun addReading(record: LogRecord, reading: Reading): Reading = synchronized(lock) {
        val shown = ingestReading(record.at, store(record), reading)
        maybeSeal(record.at)
        shown
    }

    /**
     * Adds a live cells reading. Every one is kept, however close to the previous (readings are stamped when a slow
     * round ends): its DIAG statistics cover the helper's window since the last request, handed out once, and dropping
     * it loses that window (logs then covered only 92–97 % of their time).
     */
    fun addReading(reading: Reading.Cells): Reading = addReading(reading.record(), reading)

    /** Adds the raw logs of one diagnostics-helper round. */
    fun addSignals(raws: List<QcLogRaw>) = synchronized(lock) {
        if (raws.isEmpty()) return@synchronized
        for (raw in raws) store(SignalRecord(raw))
        ingestSignals(raws)
        maybeSeal(raws.last().at)
    }

    fun addPlace(at: Long, place: LatLon) = synchronized(lock) {
        // An unmoved fix isn't written again for a while; then it is, so a phone standing still keeps a place to draw
        // its readings at (ModemTrack takes a fix up to a minute old).
        val previous = places.last(Long.MAX_VALUE)
        if (previous != null && previous.value.lat == place.lat && previous.value.lon == place.lon && at - previous.at < SAME_PLACE_MS) return@synchronized
        store(PlaceRecord(at, place.lat, place.lon))
        places.add(Timed(at, place))
        touch(at)
    }

    fun addNote(at: Long, slot: Int, text: String) = synchronized(lock) {
        store(NoteRecord(at, slot, text))
        ingestNote(NoteRecord(at, slot, text))
    }

    /** Adds an indoor floor-plan walk step: the plan, a pin, an undone pin, or the end of the walk. */
    fun addIndoor(at: Long, step: IndoorStep) = synchronized(lock) {
        store(IndoorRecord(at, step))
        indoor.add(Timed(at, step))
        touch(at)
        // A plan's image fills a chunk by itself, so it is sealed now with what came before it.
        maybeSeal(at)
    }

    /** Adds an app event line ([AppRecord]); [slot] is −1 when it concerns no single SIM. */
    fun addApp(at: Long, slot: Int, text: String) = synchronized(lock) {
        val record = AppRecord(at, slot, text)
        store(record)
        ingestApp(record)
    }

    /** Tracks which raw DIAG logs this log already has. */
    private val sampler = RawSampler()
    private var sampleAskedAt = 0L
    private var sampleFrom = 0L

    /**
     * True when the DIAG helper is due for a sample ([addRaws]): once per [SAMPLE_EVERY_MS], more often in a log's
     * first minute so short logs still get samples (the helper has little at start).
     */
    fun sampleDue(at: Long): Boolean = synchronized(lock) {
        if (writer == null || closed) return@synchronized false
        if (sampleFrom == 0L) sampleFrom = at
        val every = if (at - sampleFrom < SAMPLE_EVERY_MS) SAMPLE_EARLY_MS else SAMPLE_EVERY_MS
        if (sampleAskedAt != 0L && at - sampleAskedAt < every) return@synchronized false
        sampleAskedAt = at
        true
    }

    /** True once [sampleDue] was called: the modem is read through the DIAG helper, so the log gets raw samples. */
    val sampled: Boolean get() = synchronized(lock) { sampleFrom != 0L }

    /**
     * Adds a raw DIAG sample taken at [at]: what the log lacks ([RawsRecord]), or with [all] everything since the last
     * one (saving or ending). Not a timeline moment: [lastAt] doesn't move.
     */
    fun addRaws(at: Long, sample: RawSample, all: Boolean = false) = synchronized(lock) {
        if (writer == null || closed) return@synchronized
        val logs = sampler.pick(sample, at, all)
        if (logs.isEmpty()) return@synchronized
        store(RawsRecord(at, sample.helper, sample.extra, logs))
        maybeSeal(at)
    }

    private fun touch(at: Long) {
        if (firstAt == 0L) firstAt = at
        lastAt = maxOf(lastAt, at)
    }

    private fun ingestReading(at: Long, ref: Long, given: Reading): Reading {
        process(tickTimes.reading(at))
        readings.add(ReadingRef(at, (ref ushr 32).toInt(), ref.toInt()))
        touch(at)
        if (given !is Reading.Cells) return given
        // Now, and whenever the reading is unpacked again.
        val named = identity.of(given)
        if (named.isNotEmpty()) identities[ref] = named
        val reading = com.efira.app.modem.sec.SdmIdentity.with(given, named)
        for (event in processor.onReading(reading.snapshot)) slot(event.slot)?.let { events[it].add(event) }
        linkHold.on(reading.snapshot)?.let { linkHelds.add(Timed(at, it)) }
        for (sim in reading.snapshot.sims) {
            val sample = sampleOf(at, sim)?.pooled(pool) ?: continue
            slot(sim.slot)?.let { samples[it].add(sample) }
            sim.primary?.let { cell -> slot(sim.slot)?.let { ingestServed(it, at, cell) } }
        }
        return reading
    }

    private fun ingestServed(slot: Int, at: Long, cell: RadioCell) {
        val track = served[slot]
        val last = if (track.size > 0) track[track.size - 1].value else null
        val sameRadio = last != null && last.rat == cell.rat && last.pci == cell.pci && last.arfcn == cell.arfcn
        // Past a handover some modems give the new PCI with the last cell's identity for up to a quarter of a second.
        val left = leftBehind[slot]
        val stale = cell.cellId != null && if (sameRadio) left != null && left.value == cell.cellId && at - left.at < IDENTITY_SETTLE_MS else (last?.cellId ?: left?.value) == cell.cellId
        if (!stale) leftBehind[slot] = null else if (!sameRadio) leftBehind[slot] = Timed(at, cell.cellId!!)
        val id = cell.cellId.takeUnless { stale }
        if (sameRadio && last!!.cellId == id && last.tac == cell.tac && last.mcc == cell.mcc && last.mnc == cell.mnc) return
        track.add(Timed(at, RadioCell(cell.rat, cell.role, cell.mcc, cell.mnc, cell.tac, id, cell.pci, cell.arfcn)))
    }

    private fun ingestSignals(raws: List<QcLogRaw>) {
        touch(raws.maxOf { it.at })
        for (raw in raws) {
            if (raw.code !in LEAD_CODES) continue
            val track = androidStates.getOrPut((raw.code shl 8) or (raw.sim and 0xFF)) { Track { it.at } }
            if (track.size == 0 || !track[track.size - 1].payload.contentEquals(raw.payload)) track.add(raw)
        }
        process(tickTimes.signals(raws))
    }

    private fun process(raws: List<QcLogRaw>) {
        if (raws.isEmpty()) return
        val parsed = raws.mapNotNull { runCatching { QcDecode.log(it, stream) }.getOrNull() }
        val at = raws.maxOf { it.at }
        if (parsed.isEmpty()) return
        val changes = processor.onLogs(parsed)
        for (message in changes.messages) {
            slot(message.sim - 1)?.let { messages[it].add(message) }
            identity.on(message)
        }
        for (event in changes.events) slot(event.slot)?.let { events[it].add(event) }
        keep(at, changes)
    }

    /** Files under [at] what [changes] say of the state: accesses, bearers, cells, bands. */
    private fun keep(at: Long, changes: ModemProcessor.Changes) {
        changes.rach?.let { rach.add(Timed(at, it)) }
        changes.sessions?.let { agreed.add(Timed(at, it)) }
        changes.prefixes?.let { prefixes.add(Timed(at, it)) }
        changes.carriers?.let { siteCarriers.add(Timed(at, it)) }
        changes.calls?.let { calls.add(Timed(at, it)) }
        changes.ports?.let { ports.add(Timed(at, it)) }
        changes.gsm?.let { gsm.add(Timed(at, it)) }
        changes.shell?.let { shell.add(Timed(at, it)) }
        changes.android?.let { androidSides.add(Timed(at, it)) }
        changes.bands?.let { bands.add(Timed(at, it)) }
        changes.vendors?.let { vendors.add(Timed(at, it)) }
        changes.frames?.let { frames.add(Timed(at, it)) }
        changes.umts?.let { umts.add(Timed(at, it)) }
    }

    private fun ingestNote(note: NoteRecord) {
        touch(note.at)
        slot(note.slot)?.let { events[it].add(ModemEvent(note.at, note.slot, NOTE_TITLE, note.text)) }
    }

    /**
     * Files an app line under its SIM, or under every SIM if it has none (the timeline marks it once). Script steps
     * (Http_Get_Start…) keep their own name.
     */
    private fun ingestApp(line: AppRecord) {
        // A mark put on an earlier moment (a held page) comes after later events; it stays out of their list.
        val late = line.at + LATE_EVENT_MS < lastAt
        touch(line.at)
        val named = ModemJournal.SCRIPT_EVENT.matchEntire(line.text)
        if (named?.groupValues?.get(1) == ModemJournal.MARK) {
            if (line.at !in markTimes) markTimes = (markTimes + line.at).sorted()
            unmarked = unmarked - line.at
            if (late) return
        }
        val event = if (named != null) ModemEvent(line.at, line.slot, named.groupValues[1], named.groupValues[2].ifEmpty { null })
        else ModemEvent(line.at, line.slot, APP_TITLE, line.text)
        val target = slot(line.slot)
        if (target != null) events[target].add(event) else for (track in events) track.add(event)
    }

    private fun ingestUnmark(record: UnmarkRecord) {
        touch(record.at)
        markTimes = markTimes - record.mark
        unmarked = unmarked + record.mark
    }

    private fun slot(slot: Int): Int? = slot.takeIf { it in 0 until SLOTS }

    // ── The log ───────────────────────────────────────────────────────────

    /** Set by [close]: nothing more is written, and a reading still in flight is dropped. */
    private var closed = false

    /** Writes a record into the open chunk; returns its ref (chunk × 2³² + index), or 0 for a log read back. */
    private fun store(record: LogRecord): Long {
        val target = writer?.takeIf { !closed } ?: return 0
        val bytes = builder.add(record)
        open.add(record)
        // Appended to the file's open end right away; the single writing thread keeps the order.
        io?.execute {
            if (writeFailed) return@execute
            try {
                target.append(bytes)
            } catch (_: IOException) {
                writeFailed = true
            }
        }
        return (chunks.size.toLong() shl 32) or (open.size - 1).toLong()
    }

    private fun maybeSeal(at: Long) {
        if (writer == null || closed) return
        if (builder.rawSize >= CHUNK_BYTES || at - builder.startedAt >= CHUNK_MS) seal()
    }

    /** Seals the open chunk (packed and written on the writing thread) and starts the next. */
    private fun seal() {
        val sealed = builder.seal() ?: return
        val number = chunks.size
        chunks.add(null)
        pending[number] = open.all()
        open = Track { it.at }
        val target = writer ?: return
        io?.execute {
            val info = try {
                if (writeFailed) null else {
                    val packed = sealed.pack(preset = preset)
                    val offset = target.seal(packed)
                    ChunkInfo(offset, packed.codec, packed.dictionary, packed.rawLength, packed.packed.size, packed.records, packed.firstAt, packed.lastAt, packed.crc)
                }
            } catch (_: IOException) {
                writeFailed = true
                null
            }
            // A chunk that never reached the disk stays in memory, so the session can still be browsed.
            if (info != null) synchronized(lock) {
                chunks[number] = info
                pending.remove(number)
            }
        }
    }

    /** Called when reading pauses: syncs the log's buffered data to disk. */
    fun flush() = synchronized(lock) {
        val target = writer ?: return@synchronized
        if (!closed) io?.execute { if (!writeFailed) target.sync() }
    }

    // ── Raw DIAG ──────────────────────────────────────────────────────────

    /** The open raw-DIAG chunk, separate from the records'; inserted before the open end when full ([sealDiag]). */
    private val diagBuilder = ChunkBuilder()

    /** Raw DIAG bytes waiting to be packed and written. */
    private val diagWaiting = java.util.concurrent.atomic.AtomicLong()

    /** Packs raw DIAG off the writing thread, which keeps appending records meanwhile. */
    private val diagPacker: ExecutorService? = writer?.let { Executors.newSingleThreadExecutor { task -> Thread(task, "modem-log-diag").apply { isDaemon = true } } }

    /** Raw DIAG bytes dropped since the last note in the log, because packing couldn't keep up. */
    private var diagLeftOut = 0L

    /**
     * Adds a root helper's raw stream reply (no-op for a log read back), packed in its own chunk at [DIAG_CHUNK_BYTES]
     * or [DIAG_CHUNK_MS] or at the end. Above [DIAG_WAITING_MOST] bytes waiting, replies are dropped and the log notes
     * how much.
     */
    fun addDiag(record: DiagRecord) = synchronized(lock) {
        if (writer == null || closed || writeFailed) return@synchronized
        if (diagWaiting.get() > DIAG_WAITING_MOST) {
            diagLeftOut += record.entries.size
            return@synchronized
        }
        if (diagLeftOut > 0) {
            val note = AppRecord(record.at, -1, "Raw DIAG: ${diagLeftOut / 1024} KB left out of the log (the phone could not pack them in time)")
            diagLeftOut = 0
            store(note)
            ingestApp(note)
        }
        diagBuilder.put(record)
        if (diagBuilder.rawSize >= DIAG_CHUNK_BYTES || record.at - diagBuilder.startedAt >= DIAG_CHUNK_MS) sealDiag()
    }

    /** Packs the raw-DIAG chunk on [diagPacker], then inserts it before the open end, which is rewritten after it. */
    private fun sealDiag() {
        val sealed = diagBuilder.seal() ?: return
        val target = writer ?: return
        val size = sealed.raw.size.toLong()
        diagWaiting.addAndGet(size)
        diagPacker?.execute {
            // When behind (a modem asked for everything sends megabytes a second): fastest DEFLATE, which runs in the
            // system's zlib and keeps up where LZMA2 can't, so nothing is dropped and the log still shrinks.
            val behind = diagWaiting.get() > DIAG_BEHIND
            val packed = runCatching {
                if (behind) sealed.pack(LogFormat.DEFLATE, kind = LogFormat.DIAG, preset = DIAG_BEHIND_LEVEL)
                else sealed.pack(LogFormat.LZMA2, kind = LogFormat.DIAG, preset = DIAG_PRESET)
            }.getOrNull()
            synchronized(lock) {
                // The open end as it will be when the writing thread gets to this: every write is queued under the
                // lock, and the thread keeps their order.
                val open = builder.openBytes()
                io?.execute {
                    try {
                        if (packed != null && !writeFailed) target.insert(packed, open)
                    } catch (_: IOException) {
                        writeFailed = true
                    } finally {
                        diagWaiting.addAndGet(-size)
                    }
                }
            }
        }
    }

    /** Ends the session: writes the last chunks and closes the file. Blocks until writing finishes. */
    fun close() {
        synchronized(lock) {
            if (closed) return
            process(tickTimes.rest())
            sealDiag()
            seal()
            closed = true
        }
        // The packer hands its last raw-DIAG chunks to the writing thread before that one shuts down.
        diagPacker?.shutdown()
        runCatching { diagPacker?.awaitTermination(30, TimeUnit.SECONDS) }
        io?.shutdown()
        runCatching { io?.awaitTermination(30, TimeUnit.SECONDS) }
        writer?.close()
    }

    /**
     * Seals the open chunks and waits until they are on disk: the file then holds all but the newest records
     * ([LogCut] of a log being written). Returns the time of the earliest record that did not get there (the disk is
     * full), null if all did. Blocking.
     */
    fun checkpoint(): Long? {
        val sealed = synchronized(lock) {
            if (writer == null) return null
            if (!closed) {
                sealDiag()
                seal()
            }
            chunks.size
        }
        // Shut down meanwhile (the log ended): close() writes everything, and is waited for.
        if (runCatching { drain() }.isFailure) runCatching {
            if (diagPacker?.isShutdown == true) diagPacker.awaitTermination(30, TimeUnit.SECONDS)
            if (io?.isShutdown == true) io.awaitTermination(30, TimeUnit.SECONDS)
        }
        return synchronized(lock) { pending.filterKeys { it < sealed }.values.minOfOrNull { records -> records.minOf { it.at } } }
    }

    /**
     * What a part of this log from [from] to [to] needs ahead of its first record ([LogCut]), each at its own time:
     * the last fix if at most [LEAD_PLACE_MS] old; Android's last word on each SIM's data, network, links and IMS voice;
     * the signalling that named the cells of [from] ([namedBy]); an indoor walk going on at [from] (its plan and pins so
     * far) and the plans of the part's own pins.
     */
    fun lead(from: Long, to: Long): List<LogRecord> = synchronized(lock) {
        val out = ArrayList<LogRecord>()
        places.last(from - 1)?.takeIf { from - it.at <= LEAD_PLACE_MS }?.let { out += PlaceRecord(it.at, it.value.lat, it.value.lon) }
        for (track in androidStates.values) track.last(from - 1)?.takeIf { it.at < from }?.let { out += SignalRecord(it) }
        for (slot in 0 until SLOTS) out += namedBy(slot, from)
        val steps = indoor.all()
        val before = steps.filter { it.at < from }
        val plans = HashMap<Long, Timed<IndoorStep>>()
        for (step in before) (step.value as? IndoorStep.Plan)?.let { plans[it.id] = step }
        val going = IndoorWalk.of(before).lastOrNull()?.takeIf { it.endAt == null }
        val wanted = LinkedHashSet<Long>()
        going?.let { wanted += it.plan.id }
        for (step in steps) if (step.at in from..to) (step.value as? IndoorStep.Pin)?.let { wanted += it.plan }
        for (id in wanted) plans[id]?.let { out += IndoorRecord(it.at, it.value) }
        // Unpin counts the walk's pins from its start, so the walk goes whole.
        if (going != null) for (step in before) if (step.at >= going.startAt && step.value !is IndoorStep.Plan) out += IndoorRecord(step.at, step.value)
        out.sortedBy { it.at }
    }

    /**
     * The handover command and the SIB1 that named the cell the SIM in [slot] was on before [at], where the modem's record
     * named another ([com.efira.app.modem.sec.SdmIdentity]): without them a log beginning at [at] has only that record.
     */
    private fun namedBy(slot: Int, at: Long): List<LogRecord> {
        val ref = readings.last(at - 1) ?: return emptyList()
        val own = identities[ref.key]?.get(slot)?.cellId ?: return emptyList()
        val heard = messages[slot].upTo(at - 1)
        fun L3Message.names(kind: FactKind, cell: (NamedCell) -> Boolean) = facts.any { fact -> fact.kind == kind && fact.cells.any(cell) }
        val sib1 = heard.indexOfLast { message -> message.names(FactKind.CELL) { it.id == own } }
        val command = heard.subList(0, sib1.coerceAtLeast(0)).indexOfLast { message -> message.names(FactKind.HANDOVER) { it.code >= 0 } }
        if (command < 0 || heard[sib1].at - heard[command].at > COMMANDED_MS) return emptyList()
        return listOf(heard[command], heard[sib1]).mapNotNull(com.efira.app.modem.sec.SdmDecode::rawOf).map(::SignalRecord)
    }

    /** Waits for the writing thread to catch up (tests read the file meanwhile). */
    internal fun drain() {
        diagPacker?.submit {}?.get(30, TimeUnit.SECONDS)
        io?.submit {}?.get(30, TimeUnit.SECONDS)
    }

    val bytesOnDisk: Long get() = file.length()

    // ── Views ─────────────────────────────────────────────────────────────

    /*
     * The tracks are read without the session's lock (a Track is safe to read while it grows): processing a batch of
     * signalling holds the lock for a while, and page frames must not wait for it.
     */

    fun view(at: Long): SessionView {
        val ref = readings.last(at)
        return snapshot(at)(ref?.let(::readingOf), ref?.at)
    }

    /** The serving cell of the SIM in [slot] at [at], or its last one before: only what it is known by. */
    fun servedAt(slot: Int, at: Long): RadioCell? = slot(slot)?.let { served[it].last(at)?.value }

    /** The serving cells of the SIM in [slot] up to [at], as they changed: only what they are known by. */
    fun servedUpTo(slot: Int, at: Long): List<Timed<RadioCell>> = slot(slot)?.let { served[it].upTo(at) }.orEmpty()

    /**
     * The cell with this channel (any for −1) and code that served the SIM in [slot] at [at], or at the nearest moment to it
     * within [SAME_CELL_MS], with its identity: a report or a handover has only channel and code, the phone on the cell
     * knows which it is. Null if the phone was on none.
     */
    fun servedAs(slot: Int, at: Long, rat: com.efira.app.modem.Rat, channel: Int, code: Int): RadioCell? {
        val track = served[slot(slot) ?: return null]
        fun known(index: Int): RadioCell? =
            track[index].value.takeIf { it.cellId != null && it.rat == rat && it.pci == code && (channel < 0 || it.arfcn == channel) }
        val now = track.count(at) - 1
        if (now >= 0) known(now)?.let { return it }
        // Each served from its own time to the next one's.
        var before = now - 1
        while (before >= 0 && known(before) == null && at - track.keyAt(before + 1) <= SAME_CELL_MS) before--
        val past = if (before >= 0) known(before)?.let { at - track.keyAt(before + 1) }?.takeIf { it <= SAME_CELL_MS } else null
        var after = now + 1
        while (after < track.size && known(after) == null && track.keyAt(after) - at <= SAME_CELL_MS) after++
        val next = if (after < track.size) known(after)?.let { track.keyAt(after) - at }?.takeIf { it <= SAME_CELL_MS } else null
        return when {
            next != null && (past == null || next <= past) -> known(after)
            past != null -> known(before)
            else -> null
        }
    }

    /** When the SIM in [slot] last had a serving cell, at or before [at]; null if never. */
    fun lastServedAt(slot: Int, at: Long): Long? = slot(slot)?.let { samples[it].last(at)?.at }

    /**
     * Where a replay starts: the first reading, or the first with a serving cell on any SIM if one follows within
     * [OPENING_SETTLE_MS]. A source's first round can come before the modem's first answer (Shannon: no items at all),
     * and a replay paused there shows no service.
     */
    fun openingAt(): Long? {
        val first = firstReadingAt ?: return null
        val served = (0 until SLOTS).mapNotNull { slot -> samples[slot].takeIf { it.size > 0 }?.keyAt(0) }.minOrNull() ?: return first
        return served.takeIf { it - first <= OPENING_SETTLE_MS } ?: first
    }

    /** The reading shown at [at], unpacked, and the location then. */
    fun readingAt(at: Long): Pair<Reading?, LatLon?> = readings.last(at)?.let(::readingOf) to places.last(at)?.value

    /** Every fix up to [at] in time order, for the map's track. */
    fun placesUpTo(at: Long = Long.MAX_VALUE): List<Timed<LatLon>> = places.upTo(at)

    /** Indoor steps up to [at] (floor plans with their images, and pins), in order. */
    fun indoorUpTo(at: Long = Long.MAX_VALUE): List<Timed<IndoorStep>> = indoor.upTo(at)

    /** Number of indoor steps; it only grows, so a change means a new step. */
    val indoorCount: Int get() = indoor.size

    /** Signalling messages of the SIM in [slot] up to [at], in the order they came. */
    fun messagesUpTo(slot: Int, at: Long = Long.MAX_VALUE): List<L3Message> = slot(slot)?.let { messages[it].upTo(at) }.orEmpty()

    /** Samples of the SIM in [slot] up to [at]: they colour the track and give the cells it was on. */
    fun samplesUpTo(slot: Int, at: Long = Long.MAX_VALUE): List<Sample> = slot(slot)?.let { samples[it].upTo(at) }.orEmpty()

    /** The latest state without unpacking a reading (the live page has its own). */
    fun latest(): SessionView = snapshot(Long.MAX_VALUE)(null, lastReadingAt)

    /** The random accesses of the SIM in [slot] known at [at], the recent ones, newest last. */
    fun accessesAt(slot: Int, at: Long): List<RachAccess> = rach.last(at)?.value?.get(slot).orEmpty()

    /** Latest NR frame info per SIM ([com.efira.app.modem.NrFrame]); a cell lock takes the SSB spacing and band. */
    fun framesNow(): Map<Int, com.efira.app.modem.NrFrame> = frames.last(Long.MAX_VALUE)?.value.orEmpty()

    /** The view at [at] minus the reading: the tracks as they stood. */
    private fun snapshot(at: Long): (Reading?, Long?) -> SessionView {
        val place = places.last(at)?.value
        val shownMessages = (0 until SLOTS).associateWith { messages[it].upTo(at) }
        val shownEvents = (0 until SLOTS).associateWith { withoutUnmarked(events[it].upTo(at)) }
        val accesses = rach.last(at)?.value.orEmpty()
        val bearers = agreed.last(at)?.value.orEmpty()
        val cyclic = prefixes.last(at)?.value.orEmpty()
        val named = siteCarriers.last(at)?.value.orEmpty()
        val called = calls.last(at)?.value.orEmpty()
        val configured = ports.last(at)?.value ?: com.efira.app.modem.CsiPorts.NONE
        val broadcast = gsm.last(at)?.value.orEmpty()
        val link = shell.last(at)?.value.orEmpty()
        val told = androidSides.last(at)?.value.orEmpty()
        val capable = bands.last(at)?.value.orEmpty()
        val made = vendors.last(at)?.value.orEmpty()
        val framed = frames.last(at)?.value.orEmpty()
        val umtsTold = umts.last(at)?.value.orEmpty()
        val held = linkHelds.last(at)?.value ?: com.efira.app.modem.LinkHeld.NONE
        // The span up to the newest reading shown, as far as a chart zooms out. A view into the track (no copy of up to
        // HISTORY_MOST samples twice per reading); its start is found by track keys, then by sample times (an early
        // sample has a later key).
        val charts = (0 until SLOTS).associateWith { slot ->
            val track = samples[slot]
            val upTo = track.count(at)
            if (upTo == 0) return@associateWith emptyList()
            val end = track[upTo - 1].at
            var from = maxOf(upTo - HISTORY_MOST, track.count(end - CHART_KEEP_MS))
            while (from < upTo && track[from].at <= end - CHART_KEEP_MS) from++
            track.upTo(at).subList(from, upTo)
        }
        val ahead = (0 until SLOTS).associateWith { slot -> after(samples[slot], at, charts.getValue(slot)) }
        return { reading, readingAt -> SessionView(at, reading, readingAt, place, shownMessages, shownEvents, accesses, bearers, cyclic, charts, named, called, ahead, configured, broadcast, link, told, capable, made, framed, umtsTold, held) }
    }

    /**
     * Samples after the moment (the newest of [past]) that fit on the charts, doubled for lines running under the
     * right-hand labels, plus one to reach the edge. None when live.
     */
    private fun after(track: Track<Sample>, at: Long, past: List<Sample>): List<Sample> {
        val moment = past.lastOrNull()?.at ?: return emptyList()
        val all = track.all()
        val from = track.count(at).coerceAtMost(all.size)
        // The room after the moment scales with the span: take the widest, at full zoom-out.
        val until = (track.count(moment + 2 * AHEAD_MS * CHART_KEEP_MS / HISTORY_MS) + 1).coerceAtMost(all.size)
        return if (until > from) all.subList(from, until) else emptyList()
    }

    /**
     * The reading [ref] unpacked again. A Shannon reading is decoded with a copy of the decoder state, so a past moment
     * cannot leave its path loss to what is decoded next (in a live session, the next random access).
     */
    private fun readingOf(ref: ReadingRef): Reading? {
        lastDecoded?.takeIf { it.first === ref }?.let { return it.second }
        val record = recordsOf(ref.chunk)?.getOrNull(ref.index) ?: return null
        val decoded = when (record) {
            is RoundRecord -> QcDecode.reading(record.raw)
            is SdmRoundRecord -> com.efira.app.modem.sec.SdmDecode.reading(record.raw, stream.shannon.copy())
            is CellsRecord -> Reading.Cells(record.snapshot, stats = record.stats)
            is StoppedRecord -> Reading.Stopped(record.reason)
            else -> return null
        }
        // Its cells as ingestReading named them.
        val named = synchronized(lock) { identities[ref.key] }
        val reading = if (named != null && decoded is Reading.Cells) com.efira.app.modem.sec.SdmIdentity.with(decoded, named) else decoded
        lastDecoded = ref to reading
        return reading
    }

    private fun recordsOf(chunk: Int): List<LogRecord>? {
        val info = synchronized(lock) {
            if (chunk == chunks.size && writer != null) return open.all()
            pending[chunk]?.let { return it }
            cache[chunk]?.let { return it }
            chunks.getOrNull(chunk)
        } ?: return null
        val records = try {
            LogFormat.records(file, info)
        } catch (_: IOException) {
            return null
        }
        synchronized(lock) { cache[chunk] = records }
        return records
    }

    companion object {
        private const val SLOTS = 2

        /** The modem's first answer comes within 0.5–0.8 s of a source's start (Shannon); later is a real lack of service. */
        private const val OPENING_SETTLE_MS = 10_000L

        /** Longer than that, an identity with another PCI is the cell's own: it has changed its PCI. */
        private const val IDENTITY_SETTLE_MS = 2_000L

        /** A cell with the same channel and code this near in time is the same one: they repeat 4 km apart and more. */
        private const val SAME_CELL_MS = 60_000L

        /** A chunk is sealed at this size or age, so little is lost if the app is killed. */
        private const val CHUNK_BYTES = 512 * 1024
        private const val CHUNK_MS = 3 * 60_000L
        private const val DIAG_CHUNK_BYTES = 1024 * 1024
        private const val DIAG_CHUNK_MS = 10_000L
        private const val DIAG_WAITING_MOST = 32L shl 20

        /**
         * Above this many bytes waiting, raw DIAG is packed with DEFLATE at [DIAG_BEHIND_LEVEL]. Full raw DIAG on a
         * desktop CPU: X52 5.0× at 400 MB/s vs LZMA2's 7.1× at 85; Exynos 5400 9.8× at 730 vs 19× at 150. Stored
         * unpacked instead, full raw DIAG on a connection left 30.7 of 35 MB unpacked (debug APK).
         */
        private const val DIAG_BEHIND = 4L shl 20
        private const val DIAG_BEHIND_LEVEL = 1

        /**
         * LZMA2 preset for raw DIAG: a megabyte a second and more must keep up on a phone. X52 full raw DIAG on a
         * desktop CPU: presets 0–3 pack 6.2× at 66–79 MB/s, preset 6 6.8× at 11.
         */
        private const val DIAG_PRESET = 1
        private const val CACHED_CHUNKS = 3

        /** How often the DIAG helper is asked for a raw-log sample ([RawSampler] drops most of it). */
        private const val SAMPLE_EVERY_MS = 60_000L
        private const val SAMPLE_EARLY_MS = 15_000L

        /** An unchanged fix is written again after this long ([addPlace]). */
        private const val SAME_PLACE_MS = 20_000L

        /** Marks closer than this to another are not made: the lock pressed twice. */
        internal const val MARK_NEAR_MS = 2_000L

        /** An app line this much older than the log's newest record came late ([ingestApp]). */
        private const val LATE_EVENT_MS = 5_000L

        /** A fix older than this before a part's start is not the place it starts at ([lead]). */
        private const val LEAD_PLACE_MS = 60_000L

        /** A SIB1 later than that after a handover command is not told by it ([namedBy]). */
        private const val COMMANDED_MS = 1_500L

        /** Android's state lines ([com.efira.app.modem.qc.ShellLogs]) a part keeps from before its start ([lead]). */
        private val LEAD_CODES = setOf(
            com.efira.app.modem.qc.ShellLogs.CODE_LINKS, com.efira.app.modem.qc.ShellLogs.CODE_NETWORK,
            com.efira.app.modem.qc.ShellLogs.CODE_DATA_SIM, com.efira.app.modem.qc.ShellLogs.CODE_IMS_VOICE,
        )

        /** Event title for a note. */
        const val NOTE_TITLE = "Forcing"

        /** Event title for an app line ([AppRecord]). */
        const val APP_TITLE = "App"

        /**
         * A live session that writes [file] as data arrives. [shannon]: the Shannon decoder state the live readings are
         * decoded with ([com.efira.app.modem.sec.ShannonSource.decoding]); the log's signalling continues from it.
         * It starts with what [processor] knows from the logs before ([ModemProcessor.known]).
         * [preset]: the LZMA2 preset its record chunks are packed with.
         */
        @JvmOverloads
        fun live(
            file: File, meta: LogMeta, processor: ModemProcessor, shannon: com.efira.app.modem.sec.SdmState,
            preset: Int = org.tukaani.xz.LZMA2Options.PRESET_DEFAULT,
        ): ModemSession = ModemSession(file, meta, processor, LogWriter(file, meta), shannon, preset).apply {
            // Before the log's first moment, so that every moment of it has them.
            keep(0, processor.known())
        }

        /**
         * The preset for a log written from a file at full speed (a raw log made one). Preset 6 packs records at about
         * 1.2 MB/s on a phone, slower than a raw log's records are made; preset 1 packs them 8× as fast, 10–26 % bigger.
         */
        const val FAST_PRESET = 1

        /**
         * Reads a log back, unpacking every chunk once, in order, to build the timeline ([progress] 0 to 1); readings
         * are unpacked again on demand. Throws if it is not a modem log. The next few chunks are unpacked on other
     * threads meanwhile (unpacking is about a fifth of the time). [gnbLengths] learns from the log unless it is
         * anonymous (its gNBs are made up).
         */
        fun load(file: File, decoder: MessageDecoder, gnbLengths: com.efira.app.modem.GnbLengths? = null, progress: (Float) -> Unit = {}): ModemSession {
            val opened = LogFormat.open(file)
            // The log's own decoder state: neither the live modem's nor another log's.
            val session = ModemSession(file, opened.meta, ModemProcessor(decoder, gnbLengths.takeUnless { opened.meta.anonymous }), writer = null, shannon = com.efira.app.modem.sec.SdmState())
            val threads = (Runtime.getRuntime().availableProcessors() - 1).coerceIn(1, UNPACKING_THREADS)
            val unpacking = Executors.newFixedThreadPool(threads) { task -> Thread(task, "modem-log-unpack").apply { isDaemon = true } }
            try {
                val ahead = ArrayDeque<java.util.concurrent.Future<List<LogRecord>>>()
                var asked = 0
                opened.chunks.forEachIndexed { number, chunk ->
                    // Only a few chunks ahead: each is several megabytes unpacked.
                    while (asked < opened.chunks.size && asked <= number + threads) {
                        val next = opened.chunks[asked++]
                        ahead += unpacking.submit<List<LogRecord>> {
                            try {
                                LogFormat.records(file, next)
                            } catch (_: IOException) {
                                emptyList()
                            }
                        }
                    }
                    session.chunks.add(chunk)
                    val records = try {
                        ahead.removeFirst().get()
                    } catch (failure: java.util.concurrent.ExecutionException) {
                        throw failure.cause ?: failure
                    }
                    session.loadChunk(number, records)
                    progress((number + 1f) / opened.chunks.size)
                }
            } finally {
                unpacking.shutdownNow()
            }
            // A log read back gets no more readings.
            synchronized(session.lock) {
                session.process(session.tickTimes.rest())
                session.pool.release()
            }
            return session
        }

        /** Most threads unpacking chunks ahead while a log is read back. */
        private const val UNPACKING_THREADS = 3
    }

    /** Ingests a chunk of a log read back; consecutive signalling logs form one batch, as one round did live. */
    private fun loadChunk(number: Int, records: List<LogRecord>) = synchronized(lock) {
        val batch = ArrayList<QcLogRaw>()
        fun flushBatch() {
            if (batch.isEmpty()) return
            ingestSignals(batch)
            batch.clear()
        }
        records.forEachIndexed { index, record ->
            if (record !is SignalRecord) flushBatch()
            val ref = (number.toLong() shl 32) or index.toLong()
            when (record) {
                is SignalRecord -> batch += record.raw
                is RoundRecord -> ingestReading(record.at, ref, runCatching { QcDecode.reading(record.raw) }.getOrElse { Reading.Stopped(com.efira.app.modem.Blocked.NO_SIM) })
                is SdmRoundRecord -> ingestReading(record.at, ref, runCatching { com.efira.app.modem.sec.SdmDecode.reading(record.raw, stream.shannon) }.getOrElse { Reading.Stopped(com.efira.app.modem.Blocked.NO_SIM) })
                is CellsRecord -> ingestReading(record.at, ref, Reading.Cells(record.snapshot, stats = record.stats))
                is StoppedRecord -> ingestReading(record.at, ref, Reading.Stopped(record.reason))
                is PlaceRecord -> {
                    places.add(Timed(record.at, LatLon(record.lat, record.lon)))
                    touch(record.at)
                }
                is NoteRecord -> ingestNote(record)
                is AppRecord -> ingestApp(record)
                is IndoorRecord -> {
                    indoor.add(Timed(record.at, record.step))
                    touch(record.at)
                }
                is UnmarkRecord -> ingestUnmark(record)
                // Not part of the timeline; kept for tools that read the file.
                is RawsRecord, is DiagRecord -> Unit
            }
        }
        flushBatch()
    }
}
