package com.efira.app.modem.shizuku

import com.efira.app.BuildConfig
import com.efira.app.modem.DataLink
import com.efira.app.modem.ModemJournal
import com.efira.app.modem.Reading
import com.efira.app.modem.ShellStats
import com.efira.app.modem.SourceKind
import com.efira.app.modem.qc.QcLogRaw
import com.efira.app.modem.qc.ShellLogs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

/** Runs commands as the shell user, through Shizuku or through `su` on a rooted test phone (debug builds). */
internal interface ShellRunner {
    /** True when commands can run now without a permission prompt. */
    val available: Boolean

    /** Runs one command and returns its output. */
    suspend fun run(command: String): String

    /** Starts a long-running command whose output is read as it arrives; [Running.stop] ends it. */
    fun start(command: Array<String>): Running
}

private object ShizukuRunner : ShellRunner {
    override val available: Boolean get() = ShizukuAccess.allowed()

    override suspend fun run(command: String): String = ShizukuShell.run(command)

    override fun start(command: Array<String>): Running = ShizukuShell.start(command)
}

/**
 * Runs the same commands as the shell user through su, to test without Shizuku on a rooted phone. Debug builds only:
 * `adb shell setprop debug.efira.shellsu 1` together with debug.efira.noroot.
 */
private object SuShellRunner : ShellRunner {
    override val available: Boolean get() = true

    override suspend fun run(command: String): String = runInterruptible(Dispatchers.IO) {
        val process = ProcessBuilder("su", "2000", "-c", command).redirectErrorStream(true).start()
        try {
            process.inputStream.bufferedReader().readText().trim()
        } finally {
            process.destroy()
        }
    }

    override fun start(command: Array<String>): Running {
        val process = ProcessBuilder("su", "2000", "-c", command.joinToString(" ") { it.asShellWord() }).start()
        return Running(process.inputStream, process::isAlive, process::destroy)
    }
}

/**
 * What telephony tells the shell user beyond the cells any app gets (no root; commands run through Shizuku): CA
 * carriers and data connections from telephony's registry, and events from the radio log, followed live. The log
 * announces carrier and connection changes, so the registry is polled on those and otherwise rarely; where the log is
 * silent it is polled as often as the cells. Never prompts: reads only while Shizuku runs and has granted access.
 */
class ShellReading(
    /** Merges MediaTek engineering messages into Android's cells (MediatekSource.withEm); null skips them. */
    private val withEm: ((Reading.Cells, com.efira.app.modem.mtk.MtkLayout, Map<Int, Map<String, ByteArray>>) -> Reading.Cells)? = null,
) {
    /** Receives events and data connections as raw logs under ShellLogs' codes, for the session log. */
    var onLogs: (List<QcLogRaw>) -> Unit = {}

    /** On a Samsung: told true at each round while the service mode's log is followed, false once it no longer is. */
    var onSamsung: (Boolean) -> Unit = {}

    /** The SIM slot the background window has the service mode open on; null when it has it on none. */
    var samsungSlot: () -> Int? = { null }

    /** True while the registry answers, so readings carry the shell-user data. */
    val active: Boolean get() = answeredAt != 0L && System.currentTimeMillis() - answeredAt < FRESH_MS

    /** One-line status for the checks and the debug archive; null before the first try. */
    @Volatile
    var status: String? = null
        private set

    /** Latest carriers per phone, from the registry or the log. */
    private val carriers = ConcurrentHashMap<Int, List<ShellCarrier>>()

    /** When the registry last answered; 0 until it does. */
    @Volatile
    private var answeredAt = 0L

    /** Change lines (carriers, data calls) the log follower has read since it started. */
    @Volatile
    private var heard = 0L

    /** MediaTek L1 reader through the RIL, while running. */
    @Volatile
    private var mtk: ShellMtk? = null

    /** One-line status of the rootless MediaTek L1 read; null when not tried. */
    val mtkStatus: String? get() = mtk?.status

    /** True while MediaTek L1 data is being read. */
    val mtkOn: Boolean get() = mtk?.layout != null

    /** Passive Samsung `*#0011#` reader via `ModemServiceMode:I`, while running. */
    @Volatile
    private var samsung: ShellSamsung? = null

    /** One-line summary while Samsung service mode reports fresh data; null when idle. */
    val samsungStatus: String? get() = samsung?.status

    /** What the Samsung service mode reader has now, for the background window. */
    internal fun samsungReading(): ServiceModeReading = samsung?.reading() ?: ServiceModeReading.NONE

    /** Passive OPPO / OnePlus / Realme telemetry follower (`RadioAtomTracker`, `OplusSignalSmooth`), while running. */
    @Volatile
    private var oplus: ShellOplus? = null

    /** One-line summary while OPlus telemetry reports fresh data; null when idle. */
    val oplusStatus: String? get() = oplus?.status

    /** UNISOC AT reader through vendor radio tools (`OemAt`), while running. */
    @Volatile
    private var unisoc: ShellUnisoc? = null

    /** One-line status of the rootless UNISOC AT read; null when not tried. */
    val unisocStatus: String? get() = unisoc?.status

    /** True while UNISOC AT reports fresh L1 carrier data. */
    val unisocOn: Boolean get() = unisoc?.active == true

    /** Latest Qualcomm RIL 5G properties (`ril.5ginfo_<slot>.*`) per SIM slot. */
    @Volatile
    private var rilNr: Map<Int, RilNrInfo> = emptyMap()

    /** One-line summary while Qualcomm RIL 5G properties report NR cell parameters; null otherwise. */
    val rilNrStatus: String? get() = if (active) ShellRilNr.describe(rilNr) else null

    /** Signalled when the log reports a change, so the registry is polled at once. */
    private val nudges = Channel<Unit>(Channel.CONFLATED)
    private val numbers = AtomicLong()

    /** QoS per data call for each phone, as the log last reported it. */
    private val qos = ConcurrentHashMap<Int, Map<Int, DataCallQos.Call>>()

    /** Per-phone link estimates and the modem's latest activity counters. */
    private val capacities = LinkEstimates()

    @Volatile
    private var span: ModemActivity.Counters? = null

    /** Wall-clock time of [span], ms. */
    @Volatile
    private var spanWallMs: Long? = null

    /** Lock and per-phone state last logged, so only changes are logged again. */
    private val published = Any()
    private val linksShown = HashMap<Int, List<DataLink>>()
    private val statsShown = HashMap<Int, ShellStats>()

    /** Logs the phones' data connections, each with its QoS from the radio log. */
    private fun publishLinks(phones: Map<Int, ShellPhone>, at: Long) {
        val changed = synchronized(published) {
            phones.mapNotNull { (phone, state) ->
                val named = qos[phone].orEmpty()
                val links = (state.links ?: return@mapNotNull null).map { link -> named[link.id]?.let { link.copy(qci = link.qci ?: it.qci, nrQos = if (link.qci != null) link.nrQos else it.nrQos, flows = it.flows) } ?: link }
                if (linksShown.put(phone, links) == links) null else ShellLogs.links(numbers.incrementAndGet(), at, phone + 1, links)
            }
        }
        if (changed.isNotEmpty()) onLogs(changed)
    }

    /** Logs each phone's link estimate (per SIM) and the modem activity counters (modem-wide). */
    private fun publishStats(phones: Set<Int>, at: Long) {
        val time = span
        val changed = synchronized(published) {
            phones.mapNotNull { phone ->
                val capacity = capacities[phone]
                // Nothing new, and nothing previously logged has gone.
                if (capacity == null && time == null && phone !in statsShown) return@mapNotNull null
                val stats = ShellStats(capacity?.first, capacity?.second, time?.txMs.orEmpty(), time?.rxMs, time?.idleMs, time?.sleepMs, spanWallMs.takeIf { time != null })
                if (statsShown.put(phone, stats) == stats) null else ShellLogs.stats(numbers.incrementAndGet(), at, phone + 1, stats)
            }
        }
        if (changed.isNotEmpty()) onLogs(changed)
    }

    /** [base] (Android's readings) enriched with the shell-user data while collected. */
    fun readings(base: Flow<Reading>): Flow<Reading> = flow {
        coroutineScope {
            val watcher = launch(Dispatchers.IO) { watch() }
            try {
                var first = true
                base.collect { reading ->
                    // The first reading waits briefly for the registry, so a fuller one doesn't follow a second later.
                    if (first && runner().available) withTimeoutOrNull(FIRST_WAIT_MS) { while (answeredAt == 0L) delay(50) }
                    first = false
                    emit(enriched(reading))
                }
            } finally {
                watcher.cancel()
            }
        }
    }

    private fun runner(): ShellRunner = if (BuildConfig.DEBUG && property("debug.efira.shellsu") == "1") SuShellRunner else ShizukuRunner

    private fun property(name: String): String? = runCatching {
        Class.forName("android.os.SystemProperties").getMethod("get", String::class.java).invoke(null, name) as? String
    }.getOrNull()

    private fun enriched(reading: Reading): Reading {
        if (reading !is Reading.Cells) return reading
        val now = reading.snapshot.takenAt
        val freshRegistry = now - answeredAt < FRESH_MS
        val sec = samsung
        val freshSamsung = sec?.fresh(now) != null
        val op = oplus
        val freshOplus = op?.hasFresh(now) == true
        val uni = unisoc
        uni?.observe(reading)
        val freshUnisoc = uni?.hasFresh(now) == true
        if (!freshRegistry && !freshSamsung && !freshOplus && !freshUnisoc) return reading
        val sims = if (freshRegistry) reading.snapshot.sims.map { sim -> sim.withCarriers(carriers[sim.slot]) } else reading.snapshot.sims
        var shown = reading.copy(snapshot = reading.snapshot.copy(source = SourceKind.SHIZUKU, sims = sims))
        // MediaTek figures, when its L1 is read through the RIL.
        val reader = mtk
        val layout = reader?.layout
        val apply = withEm
        if (reader != null && layout != null && apply != null) {
            val fresh = reader.fresh().takeIf { it.isNotEmpty() }
            if (fresh != null) shown = runCatching { apply(shown, layout, fresh) }.getOrDefault(shown)
        }
        // Samsung service mode figures, when `*#0011#` is open and logging.
        if (sec != null && freshSamsung) {
            shown = runCatching { sec.apply(shown) }.getOrDefault(shown)
        }
        // OPPO / OnePlus / Realme telemetry (BLER, Tx power, raw SINR) from logcat.
        if (op != null && freshOplus) {
            shown = runCatching { op.apply(shown) }.getOrDefault(shown)
        }
        // UNISOC engineering AT figures, when queried through its radio tools.
        if (uni != null && freshUnisoc) {
            shown = runCatching { uni.apply(shown) }.getOrDefault(shown)
        }
        // Qualcomm RIL 5G properties (NR-ARFCN, PCI, band, width, SCS) on active NR legs.
        val nrProps = if (freshRegistry) rilNr else emptyMap()
        if (nrProps.isNotEmpty()) {
            shown = runCatching { ShellRilNr.mergeInto(shown, nrProps) }.getOrDefault(shown)
        }
        return shown
    }

    /** Keeps the log follower alive and polls the registry until cancelled. */
    private suspend fun watch() = coroutineScope {
        var tail: Running? = null
        var followedAt = 0L
        var said: String? = null
        fun say(line: String) {
            status = line
            if (line != said) ModemJournal.add(line)
            said = line
        }
        fun forget() {
            answeredAt = 0
            carriers.clear()
            capacities.clear()
            rilNr = emptyMap()
        }
        // A new watch may write to a new log, so everything is logged again.
        synchronized(published) {
            linksShown.clear()
            statsShown.clear()
        }
        span = null
        spanWallMs = null
        var phonesKnown = emptySet<Int>()
        var registryHadCarriers = false
        var mtkJob: kotlinx.coroutines.Job? = null
        var unisocJob: kotlinx.coroutines.Job? = null
        // Modem activity comes from a telephony call, not a shell command, so only through Shizuku.
        launch {
            var before: ModemActivity.Counters? = null
            var beforeAt = 0L
            while (isActive) {
                delay(ACTIVITY_MS)
                if (runner() !== ShizukuRunner || !ShellCalls.available) continue
                val now = runCatching { ShellCalls.activity()?.let(ModemActivity::parse) }.getOrNull() ?: continue
                val at = android.os.SystemClock.elapsedRealtime()
                ModemActivity.between(before, now)?.let {
                    span = it
                    spanWallMs = (at - beforeAt).takeIf { beforeAt > 0 }
                    publishStats(phonesKnown, System.currentTimeMillis())
                }
                before = now
                beforeAt = at
            }
        }
        try {
            while (isActive) {
                val started = System.currentTimeMillis()
                val runner = runner()
                if (!runner.available) {
                    if (answeredAt != 0L || tail != null) say("Shizuku reading off: Shizuku is not running or has not allowed the app")
                    forget()
                    tail?.stop()
                    tail = null
                    if (samsung != null) onSamsung(false)
                    samsung?.stop()
                    samsung = null
                    oplus?.stop()
                    oplus = null
                    unisocJob?.cancel()
                    unisocJob = null
                    unisoc?.stop()
                    unisoc = null
                    registryHadCarriers = false
                    delay(IDLE_MS)
                    continue
                }
                if (tail?.alive != true) {
                    heard = 0
                    followedAt = started
                    tail = runCatching { follow(runner) }.getOrNull()
                }
                if (ShellSamsung.likely()) {
                    (samsung ?: ShellSamsung(opened = { samsungSlot() }).also { samsung = it }).ensure(runner)
                    onSamsung(true)
                }
                if (ShellOplus.likely()) {
                    (oplus ?: ShellOplus().also { oplus = it }).ensure(runner)
                }
                try {
                    // grep exits 1 when nothing matches: an empty answer, not a failure.
                    val combined = withTimeoutOrNull(POLL_TIMEOUT_MS) {
                        runner.run("${RegistryDump.COMMAND}; echo $RIL_NR_MARK; ${ShellRilNr.COMMAND}; true")
                    } ?: throw IOException("telephony's registry did not answer")
                    val text = combined.substringBefore(RIL_NR_MARK)
                    val rilText = combined.substringAfter(RIL_NR_MARK, "")
                    val phones = RegistryDump.parse(text)
                    if (phones.isEmpty()) throw IOException("telephony's registry is not in the dump: ${text.take(120)}")
                    val now = System.currentTimeMillis()
                    if (phones.values.any { !it.carriers.isNullOrEmpty() }) registryHadCarriers = true
                    // Android 11 and some OEM builds omit carriers from telephony.registry; fall back to dumpsys phone.
                    val needPhoneFallback = phones.values.any { it.carriers == null } ||
                        (!registryHadCarriers && phones.values.all { it.carriers.isNullOrEmpty() })
                    val fallbackCarriers = if (needPhoneFallback) {
                        runCatching {
                            withTimeoutOrNull(POLL_TIMEOUT_MS) { runner.run("${PhoneDump.COMMAND}; true") }
                                ?.let(PhoneDump::parseCarriers)
                        }.getOrNull().orEmpty()
                    } else {
                        emptyMap()
                    }
                    for ((phone, state) in phones) {
                        val list = state.carriers?.takeIf { it.isNotEmpty() } ?: fallbackCarriers[phone] ?: state.carriers
                        list?.let { carriers[phone] = it }
                        capacities.registry(phone, state)
                    }
                    rilNr = ShellRilNr.parse(rilText)
                    answeredAt = now
                    phonesKnown = phones.keys
                    say(if (runner === SuShellRunner) "Shell-user reading on (su, for testing): $WHAT" else "Shizuku reading on: $WHAT")
                    publishLinks(phones, now)
                    publishStats(phones.keys, now)
                    // MediaTek: start the L1 read once per watch (an OEM request through telephony: Shizuku only).
                    if (mtkJob == null && runner === ShizukuRunner && com.efira.app.modem.mtk.MediatekSource.likely() && ShellCalls.mtkAtAvailable) {
                        val reader = ShellMtk(runner).also { mtk = it }
                        mtkJob = launch { reader.run(phones.keys.sorted()) }
                    }
                    // UNISOC: start the AT reader once per watch (vendor Binder radio tools: Shizuku only).
                    if (unisocJob == null && runner === ShizukuRunner && com.efira.app.modem.unisoc.UnisocSource.likely()) {
                        val reader = ShellUnisoc().also { unisoc = it }
                        unisocJob = launch { reader.run(phones.keys.sorted()) }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    say("Shizuku reading failed: ${failure.message ?: failure.javaClass.simpleName}")
                    if (System.currentTimeMillis() - answeredAt >= FRESH_MS) forget()
                }
                // A log still silent this long after opening never reports changes.
                val silent = heard == 0L && System.currentTimeMillis() - followedAt > SILENT_MS
                val pause = (if (silent) POLL_MS else SLOW_POLL_MS) - (System.currentTimeMillis() - started)
                // The registry reflects a change shortly after its log line.
                if (withTimeoutOrNull(pause.coerceAtLeast(POLL_GAP_MS)) { nudges.receive() } != null) delay(SETTLE_MS)
                delay((POLL_GAP_MS - (System.currentTimeMillis() - started)).coerceAtLeast(0))
            }
        } finally {
            tail?.stop()
            if (samsung != null) onSamsung(false)
            samsung?.stop()
            samsung = null
            oplus?.stop()
            oplus = null
            unisocJob?.cancel()
            unisoc?.stop()
            unisoc = null
            forget()
            mtk = null
        }
    }

    /** Follows the radio log from now on, on its own thread until the process ends. */
    private fun follow(runner: ShellRunner): Running {
        // On MediaTek also rild's AT-tagged lines, which carry the modem's engineering messages.
        val process = runner.start(if (com.efira.app.modem.mtk.MediatekSource.likely()) RadioLog.COMMAND_WITH_AT else RadioLog.COMMAND)
        val events = RadioLogEvents()
        thread(name = "efira-shell-radio-log", isDaemon = true) {
            runCatching {
                process.output.bufferedReader().forEachLine { line ->
                    if (ENWINFO in line) {
                        mtk?.onLine(line)
                        return@forEachLine
                    }
                    // Most lines are long cell lists and signal levels; only the few needed kinds are parsed.
                    if (CARRIERS in line) {
                        heard++
                        RadioLog.parse(line)?.let { carriers[it.phone] = RegistryDump.carriers(it.rest) }
                        nudges.trySend(Unit)
                        return@forEachLine
                    }
                    if (ESTIMATE in line) {
                        heard++
                        RadioLog.parse(line)?.takeIf { !it.request }?.let { estimate ->
                            capacities.log(estimate.phone, estimate.rest)
                            publishStats(setOf(estimate.phone), estimate.at)
                        }
                        return@forEachLine
                    }
                    if (DATA_CALL in line) {
                        heard++
                        // Responses and unsolicited lists (not requests) carry each call's QoS.
                        RadioLog.parse(line)?.takeIf { !it.request }?.let { calls ->
                            val named = DataCallQos.parse(calls.rest).associateBy { it.cid }
                            // A call-list update replaces all; a setup response adds one call.
                            if (calls.name == CALL_LIST) qos[calls.phone] = named else if (named.isNotEmpty()) qos[calls.phone] = qos[calls.phone].orEmpty() + named
                        }
                        nudges.trySend(Unit)
                    }
                    if (RadioLogEvents.NAMES.none { it in line }) return@forEachLine
                    val parsed = RadioLog.parse(line) ?: return@forEachLine
                    val raws = events.on(parsed).map { ShellLogs.event(numbers.incrementAndGet(), it.at, it.phone + 1, it.title, it.detail) }
                    if (raws.isNotEmpty()) onLogs(raws)
                }
            }
        }
        return process
    }

    private companion object {
        /** Poll period matching Android's readings, for phones whose radio log is silent. */
        const val POLL_MS = 1_400L

        /** Fallback poll period while the log reports changes, in case a line was missed. */
        const val SLOW_POLL_MS = 10_000L
        const val POLL_TIMEOUT_MS = 8_000L

        /** Minimum gap between two polls, however fast changes come. */
        const val POLL_GAP_MS = 1_000L

        /** Delay from a change's log line until the registry reflects it. */
        const val SETTLE_MS = 250L

        /** A log with no change lines this long after opening never has any (MediaTek's RIL on Android 8). */
        const val SILENT_MS = 15_000L

        /** How long the first reading waits for the registry's first answer. */
        const val FIRST_WAIT_MS = 2_000L

        /** How often Shizuku is checked again while unavailable. */
        const val IDLE_MS = 3_000L

        /** Registry answers older than this are not merged into readings (the registry stopped answering). */
        const val FRESH_MS = 25_000L

        const val CARRIERS = "UNSOL_PHYSICAL_CHANNEL_CONFIG"
        const val DATA_CALL = "DATA_CALL"
        const val CALL_LIST = "UNSOL_DATA_CALL_LIST_CHANGED"
        const val ENWINFO = "+ENWINFO:"

        /** A line with the modem's estimate of the link (UNSOL_LCE_INFO_RECV). */
        const val ESTIMATE = "mDownlinkCapacityKbps="

        /** Name of the shell-user data in the checks and the journal. */
        const val WHAT = "carriers, data calls, events"

        /** Delimiter separating `telephony.registry` and `ril.5ginfo_` in one shell poll. */
        const val RIL_NR_MARK = "===EFIRA_RIL_NR==="

        /** How often modem activity counters are requested. */
        const val ACTIVITY_MS = 5_000L
    }
}
