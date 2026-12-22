package com.efira.app.modem.shizuku

import android.content.Context
import android.os.Build
import com.efira.app.BuildConfig
import com.efira.app.modem.ModemJournal
import com.efira.app.modem.Reading
import kotlin.concurrent.thread

/** What the service mode reader has now, for the background window's state. */
internal data class ServiceModeReading(
    /** A report from a complete screen within [ShellSamsung.FRESH_MS]. */
    val fresh: Boolean,
    /** 0-based SIM slot the report was merged into, else the one its screen names; null if neither. */
    val slot: Int?,
    /** Kind of the last complete screen; null before the first. */
    val kind: ServiceModeKind?,
    /** The fresh report reached a reading: one SIM's serving cell matched it. */
    val merged: Boolean = false,
    /** When the menu last logged a row, wall clock ms: it logs only while it is on a screen. 0: never. */
    val rowAt: Long = 0L,
) {
    companion object {
        val NONE = ServiceModeReading(fresh = false, slot = null, kind = null)
    }
}

/**
 * Samsung `*#0011#` reader without root: follows `logcat -b main -s ModemServiceMode:I` as the shell user (through
 * Shizuku) and merges the last complete screen into [Reading.Cells]. Works whenever the service mode activity is
 * resumed: on screen, in split screen or a pop-up window, or on the background window's virtual display.
 * [onLine] runs on the follower's thread, the rest on the reading thread: state changes are synchronized.
 */
internal class ShellSamsung(
    private val clock: () -> Long = System::currentTimeMillis,
    /** The SIM slot the background window opened the menu on; null without the window. */
    private val opened: () -> Int? = { null },
) {
    private val log = ServiceModeLog()

    @Volatile
    private var latest: ServiceModeReport? = null

    @Volatile
    private var heardAt = 0L

    @Volatile
    private var lastKind: ServiceModeKind? = null

    @Volatile
    private var mergedSlot: Int? = null

    /** Technology of the page last journaled; null while the menu gives none. */
    private var journaled: String? = null

    @Volatile
    private var tail: Running? = null

    /** Latest report if fresh at [now]; null when the menu is closed, shows no readable page, or is silent. */
    fun fresh(now: Long = clock()): ServiceModeReport? {
        // The screen's completion goes by the wall clock: a reading may be taken before its last row.
        settle(clock())
        val report = latest ?: return null
        if (now - heardAt >= FRESH_MS) return null
        if (now - report.atMs !in -CLOCK_SKEW_MS..FRESH_MS) return null
        return report
    }

    /** True while fresh service mode readings are arriving. */
    val active: Boolean get() = fresh() != null

    /** One-line summary while active, for checks and the debug archive; null when idle. */
    val status: String?
        get() = fresh()?.let(::describe)

    fun reading(now: Long = clock()): ServiceModeReading {
        val report = fresh(now)
        return ServiceModeReading(report != null, report?.let { mergedSlot ?: it.simSlot }, lastKind, merged = report != null && mergedSlot != null, rowAt = log.rowAtMs)
    }

    /** Starts following `ModemServiceMode:I` if not already running. */
    fun ensure(runner: ShellRunner) {
        if (tail?.alive == true) return
        tail?.stop()
        val process = runCatching { runner.start(COMMAND) }.getOrNull() ?: return
        tail = process
        ServiceModeTrace.readerStarted(clock())
        thread(name = "efira-shell-sec-mode", isDaemon = true) {
            runCatching {
                process.output.bufferedReader().forEachLine(::onLine)
            }
        }
    }

    /** Feeds one raw `logcat -b main -v epoch -s ModemServiceMode:I` line. */
    @Synchronized
    internal fun onLine(raw: String) {
        val done = log.onLine(raw, clock())
        if (log.destroyedNow) {
            ServiceModeTrace.destroyed(clock())
            drop()
            // The closed screen's kind no longer describes what is on screen.
            lastKind = null
            if (journaled != null) {
                journaled = null
                ModemJournal.add("Samsung ServiceMode closed")
            }
            return
        }
        if (!log.rowNow) return
        ServiceModeTrace.rowHeard(clock())
        done?.let(::consume)
    }

    /** Enriches [reading] with the freshest service mode report when exactly one SIM's serving cell matches it. */
    fun apply(reading: Reading.Cells): Reading.Cells {
        val report = fresh(reading.snapshot.takenAt) ?: return reading
        val merge = report.mergeInto(reading, opened())
        mergedSlot = merge.slot
        ServiceModeTrace.merged(merge.slot, merge.reason)
        return merge.reading
    }

    fun stop() {
        tail?.stop()
        tail = null
        synchronized(this) {
            log.reset()
            latest = null
            heardAt = 0L
            lastKind = null
            mergedSlot = null
            journaled = null
        }
    }

    @Synchronized
    private fun settle(now: Long) {
        log.settle(now)?.let(::consume)
    }

    /** One complete screen: the report it gives replaces the last; a screen without one ends the last. */
    private fun consume(screen: ServiceModeScreen) {
        val read = ServiceModeParser.read(screen)
        lastKind = read.kind
        val now = clock()
        val reason = when {
            read.kind == ServiceModeKind.MENU -> "menu"
            read.report == null && (read.kind == ServiceModeKind.UNKNOWN || read.kind.name.endsWith("OTHER")) -> "kind not read"
            read.report == null -> "no serving-cell fields"
            now - read.report.atMs !in -CLOCK_SKEW_MS..FRESH_MS -> "stale"
            else -> null
        }
        ServiceModeTrace.frame(screen, read, reason)
        val report = read.report
        if (reason != null || report == null) {
            // Lines replayed from the log buffer on start are old: they neither set nor end a report.
            if (reason != "stale") drop()
            return
        }
        latest = report
        heardAt = now
        // One line per technology; the figures of the last screen are in [ServiceModeTrace].
        val technology = when {
            report.gsm != null -> "GSM"
            report.primary == null -> "NR SA"
            report.nr != null -> "LTE + NR"
            else -> "LTE"
        }
        if (technology != journaled) {
            journaled = technology
            ModemJournal.add("Samsung ServiceMode: $technology")
        }
    }

    private fun drop() {
        latest = null
        heardAt = 0L
        mergedSlot = null
    }

    /** "Samsung ServiceMode: n3 · RSRP RSRQ SINR width SCS": bands and the kinds of figure read. */
    private fun describe(report: ServiceModeReport): String {
        val bands = ArrayList<String>()
        report.gsm?.let { g -> g.bandMhz?.let { bands += "GSM $it" } ?: run { bands += "GSM" } }
        report.primary?.band?.let { bands += "B$it" }
        for ((_, sc) in report.secondaries.toSortedMap()) sc.band?.let { bands += "B$it" }
        report.nr?.let { nr -> bands += nr.band?.let { "n$it" } ?: "NR" }
        for (sc in report.nrSecondaries) sc.band?.let { bands += "n$it" }
        val what = LinkedHashSet<String>()
        listOfNotNull(report.primary, report.secondaries.values.firstOrNull()).forEach { c ->
            if (c.rsrp != null) what += "RSRP"
            if (c.rsrq != null) what += "RSRQ"
            if (c.sinr != null) what += "SINR"
            if (c.bandwidthKhz != null) what += "width"
        }
        report.nr?.let { nr ->
            if (nr.rsrp != null) what += "RSRP"
            if (nr.rsrq != null) what += "RSRQ"
            if (nr.sinr != null) what += "SINR"
            if (nr.bandwidthKhz != null) what += "width"
            if (nr.scsKhz != null) what += "SCS"
            if (nr.puschDbm != null || nr.pucchDbm != null) what += "Tx"
        }
        report.nr?.let { nr ->
            if (nr.cqi != null) what += "CQI"
            if (nr.ri != null) what += "rank"
            if (nr.mcs != null || nr.ulMcs != null) what += "MCS"
            if (nr.layers != null || nr.ulLayers != null) what += "layers"
        }
        if (report.rank != null) what += "rank"
        if (report.cqi != null) what += "CQI"
        if (report.dlModulation != null || report.ulModulation != null) what += "modulation"
        if (report.rbDl != null || report.rbUl != null) what += "RB"
        report.totals?.let { t ->
            if (listOf(t.lteDown, t.lteUp, t.nrDown, t.nrUp).any { it != null }) what += "Thput"
            if (t.lteTxPower != null || t.nrTxPower != null) what += "Tx"
        }
        report.gsm?.let { g -> if (g.rssiDbm != null) what += "RSSI" }
        when {
            report.secondaries.values.any { it.active } || report.nrSecondaries.any { it.active } -> what += "CA"
            report.secondaries.isNotEmpty() || report.nrSecondaries.isNotEmpty() -> what += "CA configured"
        }
        val head = if (bands.isEmpty()) "Samsung ServiceMode" else "Samsung ServiceMode: ${bands.joinToString("+")}"
        return if (what.isEmpty()) head else "$head · ${what.joinToString(" ")}"
    }

    companion object {
        const val SERVICE_MODE_PACKAGE = "com.sec.android.RilServiceModeApp"

        /** Recent buffer lines kept on attach so an already-open screen is parsed immediately. */
        val COMMAND = arrayOf("logcat", "-b", "main", "-v", "epoch", "-T", "60", "-s", "ModemServiceMode:I")

        /** Reports older than this are dropped (the menu refreshes about every second while resumed). */
        const val FRESH_MS = 10_000L

        /** Tolerance for minor wall-clock differences between logcat epoch and System.currentTimeMillis(). */
        private const val CLOCK_SKEW_MS = 5_000L

        /** True on Samsung phones (or in debug builds with `debug.efira.samsung=1`). */
        fun likely(): Boolean =
            Build.MANUFACTURER.equals("samsung", ignoreCase = true) ||
                Build.BRAND.equals("samsung", ignoreCase = true) ||
                debugForced()

        /** True on Android 10+ Samsung phones where Samsung's service mode package is installed. */
        fun windowSupported(context: Context): Boolean {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false
            if (debugForced()) return true
            if (!likely()) return false
            return runCatching { context.packageManager.getPackageInfo(SERVICE_MODE_PACKAGE, 0) }.isSuccess
        }

        internal fun debugForced(): Boolean = BuildConfig.DEBUG && runCatching {
            Class.forName("android.os.SystemProperties").getMethod("get", String::class.java).invoke(null, "debug.efira.samsung") == "1"
        }.getOrDefault(false)
    }
}
