package com.efira.app.modem

import android.Manifest
import android.annotation.SuppressLint
import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import androidx.core.content.ContextCompat
import com.efira.app.BuildConfig
import com.efira.app.modem.qc.RootAccess
import com.efira.app.modem.qc.RootShell
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Builds the debug archive: one zip for diagnosing why modem reading, forcing or the app fails on a phone.
 * Without root it holds what the app itself can see (its state, journal, settings, logcat, exits, [CrashLog] records,
 * helper files, modem logs); with root also system logs, properties, processes, modem device nodes, SELinux denials
 * and telephony dumps.
 *
 * Identifying numbers (IMEI, IMSI, ICCID, phone and serial numbers), e-mail and MAC addresses are masked in text
 * files; the modem log goes as is, like a shared log.
 */
class DebugArchive(private val context: Context, private val modem: ModemMonitor) {
    class Result(val file: File, val name: String, val size: Long, val root: Boolean)

    private val dir get() = File(context.cacheDir, DIR)

    /** Collects everything and zips it; blocks a few seconds (up to a minute with root). [progress] gets each step. */
    fun build(progress: (String) -> Unit): Result {
        val started = System.currentTimeMillis()
        dir.deleteRecursively()
        val work = File(dir, "work").apply { mkdirs() }
        val problems = StringBuilder()
        val timings = StringBuilder()

        fun step(name: String, block: () -> Unit) {
            progress(name)
            val at = SystemClock.elapsedRealtime()
            try {
                block()
            } catch (failure: Throwable) {
                if (failure is InterruptedException) throw failure
                problems.append(name).append(": ").append(failure.javaClass.simpleName).append(": ").append(failure.message).append('\n')
            }
            timings.append(String.format(Locale.US, "  %-20s %6d ms\n", name, SystemClock.elapsedRealtime() - at))
        }

        fun write(path: String, text: String) = File(work, path).apply { parentFile?.mkdirs() }.writeText(text)

        fun run(path: String, command: List<String>, timeoutMs: Long = 20_000, maxBytes: Long = 16L shl 20) {
            capture(command, File(work, path), timeoutMs, maxBytes)?.let { problems.append(path).append(": ").append(it).append('\n') }
        }

        fun su(path: String, script: String, timeoutMs: Long = 30_000, maxBytes: Long = 16L shl 20) = run(path, listOf("su", "-c", script), timeoutMs, maxBytes)

        // Modem state first, before the longer steps can change it.
        var modemText = ""
        step("modem") { modemText = modemState() }
        var root = false
        step("root") { root = RootShell.ask() == RootAccess.GRANTED }

        step("journal") { write("journal.txt", journal()) }
        step("telephony") { write("telephony.txt", telephony()) }
        step("settings") { write("settings.txt", settings()) }
        step("crashes") { for (crash in CrashLog.records(context)) crash.record?.let { it.copyTo(File(work, "crashes/${it.name}")) } }
        step("exits") { write("exits.txt", exits(work)) }
        step("files") { write("files.txt", files()) }
        step("covers") { write("screenshots.txt", com.efira.app.ui.settings.ScreenshotCover.report()) }
        step("shizuku") { write("shizuku.txt", modem.shellForcingDiagnostics() + "\nStatus: ${modem.shellStatus ?: "not tried"}\n") }
        // Samsung's *#0011# without root: the last screen the reader saw and what it read of it.
        step("servicemode") { com.efira.app.modem.shizuku.ServiceModeTrace.text()?.let { write("modem-log/samsung-servicemode.txt", it) } }
        step("modem log") { modemLog(work) }
        step("crash log") { crashLog(work) }
        // Qualcomm: the newest raw payload of each log code (versions differ between modems).
        step("diag raw") { modem.diagRaws()?.let { write("modem-log/diag-raw.json", it) } }
        // MediaTek (untested): the last 4 MB of the phone logger's modem log, raw material for decoders, and the
        // helper's view of the logger and the AT channel.
        step("mediatek") {
            modem.mediatekState()?.let { write("modem-log/mtk-state.json", it) }
            modem.mediatekAnswers()?.let { write("modem-log/mtk-at.txt", it) }
            modem.mediatekRecords()?.let { write("modem-log/mtk-records.json", it) }
            modem.mediatekRaw()?.takeIf { it.isNotEmpty() }?.let { File(work, "modem-log/mtk-stream.bin").apply { parentFile?.mkdirs() }.writeBytes(it) }
            // The helper's last status, even after readings fell back to Android.
            modem.mediatekStatus?.let { write("modem-log/mtk-status.txt", it.toString()) }
            modem.unisocStatus?.let { write("modem-log/unisoc-status.txt", it.toString()) }
            modem.unisocState()?.let { write("modem-log/unisoc-state.json", it) }
            // The modem's description of its trace and engineering messages (no SIM or network data): decodes fields
            // of other MediaTek modems, such as Dimensity 5G.
            val layout = File(context.filesDir, "modem/md1_mdmlayout.bin")
            if (layout.isFile) layout.copyTo(File(work, "modem-log/md1_mdmlayout.bin").apply { parentFile?.mkdirs() }, overwrite = true)
            // The modem's own database (firmware, no SIM or network data), where the app found no way to read NVRAM in it.
            val read = File(context.filesDir, "modem/mtk_nvram.json")
            val found = if (read.isFile) runCatching { org.json.JSONObject(read.readText()) }.getOrNull() else null
            if (found != null && !found.has("protocol")) {
                write("modem-log/mtk-nvram.txt", found.optString("missing"))
                val database = File(context.filesDir, "modem/md1_mddb.edb")
                if (database.isFile) database.copyTo(File(work, "modem-log/md1_mddb.edb").apply { parentFile?.mkdirs() }, overwrite = true)
            }
        }
        // Every CA combination packet received (the raw payloads above are truncated): hardware capabilities only, no
        // SIM or network data.
        step("combos") {
            for (sim in 1..2) {
                val kept = File(context.filesDir, "modem/ca_combos_sim$sim.bin")
                if (kept.isFile) kept.copyTo(File(work, "modem-log/ca_combos_sim$sim.bin").apply { parentFile?.mkdirs() }, overwrite = true)
            }
        }
        if (root) {
            step("getprop") { su("getprop.txt", "getprop") }
            step("logcat") { su("logcat.txt", "logcat -d -v threadtime -b main,system,crash -t 60000") }
            // Separately: the 60 000-line tail above often starts after the crash.
            step("logcat crash") { su("logcat-crash.txt", "logcat -d -v threadtime -b crash") }
            step("logcat radio") { su("logcat-radio.txt", "logcat -d -v threadtime -b radio -t 40000") }
            step("logcat events") { su("logcat-events.txt", "logcat -d -v threadtime -b events -t 20000") }
            step("dmesg") { su("root/dmesg.txt", "dmesg") }
            step("root manager") { su("root/root.txt", shell(ROOT_COMMANDS)) }
            step("processes") { su("root/processes.txt", shell(PROCESS_COMMANDS)) }
            step("devices") { su("root/devices.txt", shell(DEVICE_COMMANDS)) }
            step("diag driver") { su("root/diag-driver.txt", DIAG_DRIVER_SCRIPT) }
            if (com.efira.app.modem.mtk.MediatekSource.likely()) step("mediatek devices") { su("root/mediatek.txt", shell(MEDIATEK_COMMANDS)) }
            step("selinux") { su("root/selinux.txt", shell(SELINUX_COMMANDS)) }
            step("modules") { su("root/modules.txt", shell(MODULE_COMMANDS)) }
            step("telephony.registry") { su("root/dumpsys-telephony-registry.txt", "dumpsys telephony.registry", maxBytes = 4L shl 20) }
            step("dumpsys phone") { su("root/dumpsys-phone.txt", "dumpsys phone", timeoutMs = 40_000, maxBytes = 8L shl 20) }
            step("carrier_config") { su("root/dumpsys-carrier-config.txt", "dumpsys carrier_config", maxBytes = 4L shl 20) }
            step("app dumps") { su("root/dumpsys-app.txt", shell(appCommands()), maxBytes = 4L shl 20) }
            step("screen") { su("root/dumpsys-screen.txt", shell(screenCommands()), maxBytes = 6L shl 20) }
        } else {
            // Without root an app can read only its own log lines.
            step("getprop") { run("getprop.txt", listOf("getprop")) }
            step("logcat") { run("logcat.txt", listOf("logcat", "-d", "-v", "threadtime", "-b", "main,system,crash")) }
        }

        progress("zip")
        write("summary.txt", summary(started, root, modemText, timings.toString(), problems.toString()))
        val stamp = SimpleDateFormat("yyyy-MM-dd_HHmmss", Locale.US).format(Date(started))
        val name = "efira-debug_${Build.MODEL.replace(Regex("[^A-Za-z0-9]+"), "-").trim('-')}_$stamp.zip"
        val zip = File(dir, name)
        pack(work, zip)
        work.deleteRecursively()
        return Result(zip, name, zip.length(), root)
    }

    // ---- what the app knows ----

    private fun summary(started: Long, root: Boolean, modemText: String, timings: String, problems: String): String = buildString {
        val pm = context.packageManager
        val info = runCatching { pm.getPackageInfo(context.packageName, 0) }.getOrNull()
        val app = context.applicationInfo
        line("Efira debug archive", time(started) + " (" + TimeZone.getDefault().id + "), " + if (root) "with root" else "without root")
        line("Masked", "IMEI/IMSI/ICCID (first 5 digits kept), phone numbers, serial numbers, e-mails, MAC addresses (vendor part kept)")
        append('\n')
        section("App")
        line("Package", context.packageName)
        line("Version", "${BuildConfig.VERSION_NAME} (${info?.let { if (Build.VERSION.SDK_INT >= 28) it.longVersionCode else @Suppress("DEPRECATION") it.versionCode.toLong() }})")
        line("Commit", BuildConfig.COMMIT)
        line("Build", BuildConfig.BUILD_TYPE + if (app.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0) ", debuggable" else "")
        line("Target / min SDK", "${app.targetSdkVersion} / ${if (Build.VERSION.SDK_INT >= 24) app.minSdkVersion else "?"}")
        info?.let { line("Installed / updated", time(it.firstInstallTime) + " / " + time(it.lastUpdateTime)) }
        line("Installer", runCatching { if (Build.VERSION.SDK_INT >= 30) pm.getInstallSourceInfo(context.packageName).installingPackageName else @Suppress("DEPRECATION") pm.getInstallerPackageName(context.packageName) }.getOrNull() ?: "—")
        line("Last crash", CrashLog.all(context).firstOrNull()?.let { "${time(it.at)} ${it.kind.name}" + (it.what?.let { what -> " $what" } ?: "") } ?: "—")
        line("Process uptime", seconds(SystemClock.elapsedRealtime() - Process.getStartElapsedRealtime()))
        append('\n')

        section("Phone")
        line("Device", "${Build.MANUFACTURER} ${Build.MODEL} (${Build.DEVICE}, ${Build.PRODUCT})")
        line("Board / hardware", "${Build.BOARD} / ${Build.HARDWARE}")
        if (Build.VERSION.SDK_INT >= 31) line("SoC", "${Build.SOC_MANUFACTURER} ${Build.SOC_MODEL}")
        line("Android", "${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT}), patch ${Build.VERSION.SECURITY_PATCH}")
        line("Build", Build.DISPLAY)
        line("Fingerprint", Build.FINGERPRINT)
        line("Baseband", Build.getRadioVersion() ?: "—")
        line("Kernel", System.getProperty("os.version") ?: "—")
        line("ABIs", Build.SUPPORTED_ABIS.joinToString(", "))
        line("Uptime", seconds(SystemClock.elapsedRealtime()))
        line("Locale", Locale.getDefault().toLanguageTag() + ", app " + context.resources.configuration.locales.toLanguageTags())
        runCatching {
            val memory = ActivityManager.MemoryInfo().also { context.getSystemService(ActivityManager::class.java).getMemoryInfo(it) }
            line("Memory", "${memory.availMem shr 20} MB free of ${memory.totalMem shr 20} MB" + if (memory.lowMemory) ", LOW" else "")
        }
        line("Storage", "${context.filesDir.usableSpace shr 20} MB free")
        append('\n')

        section("Permissions and limits")
        val permissions = buildList {
            add(Manifest.permission.ACCESS_FINE_LOCATION)
            add(Manifest.permission.ACCESS_COARSE_LOCATION)
            add(Manifest.permission.READ_PHONE_STATE)
            if (Build.VERSION.SDK_INT >= 29) add(Manifest.permission.ACCESS_MEDIA_LOCATION)
            if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
        }
        for (permission in permissions) line(permission.substringAfterLast('.'), if (granted(permission)) "granted" else "NOT granted")
        runCatching {
            val power = context.getSystemService(PowerManager::class.java)
            line("Battery optimisation", if (power.isIgnoringBatteryOptimizations(context.packageName)) "off for the app" else "on")
            line("Power saver", if (power.isPowerSaveMode) "ON" else "off")
        }
        if (Build.VERSION.SDK_INT >= 28) runCatching {
            line("Background restricted", if (context.getSystemService(ActivityManager::class.java).isBackgroundRestricted) "YES" else "no")
            line("Location", if (context.getSystemService(LocationManager::class.java).isLocationEnabled) "on" else "OFF")
        }
        runCatching {
            line("Airplane mode", if (android.provider.Settings.Global.getInt(context.contentResolver, android.provider.Settings.Global.AIRPLANE_MODE_ON, 0) == 1) "ON" else "off")
            val connectivity = context.getSystemService(ConnectivityManager::class.java)
            val caps = connectivity.getNetworkCapabilities(connectivity.activeNetwork)
            line("Network", when {
                caps == null -> "none"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
                else -> "other"
            } + if (caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true) " + VPN" else "")
        }
        append('\n')

        section("Modem")
        append(modemText)
        append('\n')

        section("Steps")
        append(timings)
        line("Total", seconds(System.currentTimeMillis() - started))
        if (problems.isNotEmpty()) {
            append('\n')
            section("What could not be collected")
            append(problems)
        }
    }

    private fun modemState(): String = buildString {
        val state = modem.state.value
        line("Root access", modem.rootAccess.value.name)
        line("Root problem", modem.rootProblem.value?.let { "${it.reason}: ${it.message}" } ?: "—")
        line("Shannon expected", com.efira.app.modem.sec.ShannonSource.likely().toString())
        line("UNISOC expected", com.efira.app.modem.unisoc.UnisocSource.likely().toString())
        line("Source", state.source?.name ?: "—")
        line("DIAG problem", modem.diagProblem ?: "—")
        line("Shannon firmware", modem.shannonFirmware ?: "—")
        line("Helpers (this build)", modem.helperVersions.entries.joinToString(", ") { "${it.key} ${it.value}" })
        line("Reading", when {
            state.blocked != null -> "blocked: ${state.blocked}"
            state.waiting -> "waiting for the first reading"
            else -> "last at ${time(state.takenAt)}"
        })
        line("Recording in background", modem.recording.value.toString())
        val bands = modem.hardwareBands.filterValues { it.isNotEmpty() }
        line("Hardware bands", if (bands.isEmpty()) "—" else bands.entries.joinToString("; ") { "${it.key} " + it.value.joinToString(",") })
        val forcing = modem.forcing.value
        if (forcing.isEmpty()) line("Forcing", "not read")
        for ((slot, held) in forcing.toSortedMap()) line("Forcing SIM ${slot + 1}", held.summary().ifEmpty { "nothing forced" } + "\n      $held")
        line("Log folder", modem.logs.folderName() ?: "app's own")
        line("Unsaved logs", (modem.logs.unsavedName() ?: "app's own") + if (modem.logs.othersHidden()) ", another install's in ${modem.logs.othersPlace}" else "")
        for (sim in state.sims) {
            append('\n')
            line("SIM ${sim.sim.slot + 1}", "${sim.sim.carrier}, ${sim.sim.mode.label}, operator ${sim.operator?.title ?: "—"}" + if (sim.sim.limited) ", LIMITED SERVICE" else "")
            sim.primary?.let { line("  Serving site", it.file?.let { file -> "${file.site.name} (${file.fileName})" } ?: "not named") }
            for (cell in sim.sim.cells) append("    ").append(cell).append('\n')
            sim.sim.diag?.let { append("    diag: ").append(it).append('\n') }
        }
    }

    private fun journal(): String = buildString {
        val format = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
        val lines = ModemJournal.recent()
        if (lines.isEmpty()) append("(nothing in this run)\n")
        for (line in lines) {
            append(format.format(Date(line.at)))
            if (line.slot >= 0) append(" [SIM ").append(line.slot + 1).append(']')
            append("  ").append(line.text).append('\n')
        }
    }

    /** Android's view of the SIMs and the network, readable without root. */
    @SuppressLint("MissingPermission")
    private fun telephony(): String = buildString {
        val telephony = context.getSystemService(TelephonyManager::class.java)
        val phone = granted(Manifest.permission.READ_PHONE_STATE)
        val location = granted(Manifest.permission.ACCESS_FINE_LOCATION)
        line("Phone count", if (Build.VERSION.SDK_INT >= 30) "${telephony.activeModemCount} active of ${telephony.supportedModemCount}" else @Suppress("DEPRECATION") telephony.phoneCount.toString())
        line("Default data / voice sub", "${SubscriptionManager.getDefaultDataSubscriptionId()} / ${SubscriptionManager.getDefaultVoiceSubscriptionId()}")
        if (!phone) {
            line("Subscriptions", "READ_PHONE_STATE not granted")
            return@buildString
        }
        val subscriptions = runCatching { context.getSystemService(SubscriptionManager::class.java).activeSubscriptionInfoList.orEmpty() }
            .getOrElse { line("Subscriptions", "failed: ${it.message}"); emptyList() }
        for (sub in subscriptions.sortedBy { it.simSlotIndex }) {
            append('\n')
            val mccMnc = if (Build.VERSION.SDK_INT >= 29) "${sub.mccString}-${sub.mncString}" else @Suppress("DEPRECATION") "${sub.mcc}-${sub.mnc}"
            line("Slot ${sub.simSlotIndex + 1}", "sub ${sub.subscriptionId}, ${sub.carrierName} / ${sub.displayName}, $mccMnc" +
                (if (Build.VERSION.SDK_INT >= 28 && sub.isEmbedded) ", eSIM" else "") + (if (Build.VERSION.SDK_INT >= 29 && sub.isOpportunistic) ", opportunistic" else ""))
            val tm = telephony.createForSubscriptionId(sub.subscriptionId)
            runCatching { line("  SIM", "${tm.simOperator} ${tm.simOperatorName}, state ${if (Build.VERSION.SDK_INT >= 26) telephony.getSimState(sub.simSlotIndex) else tm.simState}") }
            runCatching { line("  Network", "${tm.networkOperator} ${tm.networkOperatorName}, data ${networkType(tm.dataNetworkType)}, voice ${networkType(tm.voiceNetworkType)}, roaming ${tm.isNetworkRoaming}") }
            if (Build.VERSION.SDK_INT >= 26) runCatching { line("  Data enabled", tm.isDataEnabled.toString()) }
            if (Build.VERSION.SDK_INT >= 26) runCatching { line("  Service state", tm.serviceState?.toString() ?: "—") }
            if (Build.VERSION.SDK_INT >= 28) runCatching { line("  Signal", tm.signalStrength?.toString() ?: "—") }
        }
        append('\n')
        if (location) {
            runCatching {
                val cells = telephony.allCellInfo.orEmpty()
                line("All cell info", "${cells.size} cells")
                for (cell in cells) append("  ").append(cell).append('\n')
            }.onFailure { line("All cell info", "failed: ${it.message}") }
        } else {
            line("All cell info", "ACCESS_FINE_LOCATION not granted")
        }
    }

    /** Settings that shape the modem and the map; never the sign-in, cookies or photos. */
    private fun settings(): String = buildString {
        for (file in listOf("settings", "modem_logs", "modem_shannon", "gnb_lengths", "speedtest", "gnss_gain")) {
            val all = runCatching { context.getSharedPreferences(file, Context.MODE_PRIVATE).all }.getOrNull().orEmpty()
            append("[").append(file).append("]\n")
            // The last map position is skipped: it is a location, not a setting.
            for ((key, value) in all.toSortedMap()) {
                if (key == "cameraLat" || key == "cameraLon") continue
                append("  ").append(key).append(" = ").append(value.toString().take(2_000)).append('\n')
            }
            append('\n')
        }
    }

    /** Recent exits of the app's processes (crashes, ANRs, system kills), with ANR traces and native tombstones. */
    private fun exits(work: File): String = buildString {
        if (Build.VERSION.SDK_INT < 30) {
            append("Android before 11 keeps no exit history.\n")
            return@buildString
        }
        val list = context.getSystemService(ActivityManager::class.java).getHistoricalProcessExitReasons(context.packageName, 0, 24)
        if (list.isEmpty()) append("(none)\n")
        val records = CrashLog.records(context)
        var traces = 0
        for (exit in list) {
            append(time(exit.timestamp)).append("  ").append(exitReason(exit.reason))
            append("  pid ").append(exit.pid).append(' ').append(exit.processName)
            append("  status ").append(exit.status).append("  importance ").append(exit.importance)
            append("  pss ").append(exit.pss shr 10).append(" MB  rss ").append(exit.rss shr 10).append(" MB")
            exit.description?.let { append("\n    ").append(it) }
            records.firstOrNull { it.pid == exit.pid }?.record?.let { append("\n    record: crashes/").append(it.name) }
            append('\n')
            val kind = when (exit.reason) {
                ApplicationExitInfo.REASON_ANR -> "anr" to "txt"
                ApplicationExitInfo.REASON_CRASH_NATIVE -> "tombstone" to "pb"
                else -> null
            }
            if (kind != null && traces < 6) runCatching {
                exit.traceInputStream?.use { input ->
                    val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date(exit.timestamp))
                    val out = File(work, "exits/${kind.first}-$stamp.${kind.second}").apply { parentFile?.mkdirs() }
                    out.outputStream().use { copyLimited(input, it, 4L shl 20) }
                    append("    trace: exits/").append(out.name).append('\n')
                    traces++
                }
            }
        }
    }

    /** The app's modem files (helpers, their stamps and errors) and the cache contents. */
    private fun files(): String = buildString {
        val modemDir = File(context.filesDir, "modem")
        append("[").append(modemDir.path).append("]\n")
        val all = modemDir.walkTopDown().maxDepth(3).filter { it.isFile }.take(400).toList()
        if (all.isEmpty()) append("  (empty or absent)\n")
        for (file in all) {
            append(String.format(Locale.US, "  %10d  %s  %s%s\n", file.length(), time(file.lastModified()), file.relativeTo(modemDir).path, if (file.canExecute()) "  x" else ""))
        }
        // Other files and the cache by folder: sizes, not every map tile.
        for (root in listOf(context.filesDir, context.cacheDir)) {
            append("\n[").append(root.path).append("]\n")
            for (entry in root.listFiles().orEmpty().filter { it != dir }.sortedBy { it.name }) {
                val files = entry.walkTopDown().filter { it.isFile }.toList()
                append(String.format(Locale.US, "  %10d  %5d  %s  %s%s\n", files.sumOf { it.length() }, files.size, time(entry.lastModified()), entry.name, if (entry.isDirectory) "/" else ""))
            }
        }
        append('\n')
        // Helper stderr and install stamps, without tokens.
        val notes = File(context.filesDir, "modem").listFiles().orEmpty().filter { it.name.endsWith(".stamp") } +
            context.cacheDir.listFiles().orEmpty().filter { it.name.endsWith(".err") }
        for (file in notes.sortedBy { it.name }) {
            append("== ").append(file.name).append(" ==\n")
            append(runCatching { file.readText().takeLast(64_000) }.getOrElse { "(${it.message})" }.ifEmpty { "(empty)" }).append("\n\n")
        }
        line("Script source", if (File(context.filesDir, ScriptSource.FILE).isFile) "present" else "absent")
    }

    /** The current modem log (else the newest unsaved one), without raw diagnostics, as a shared log. */
    private fun modemLog(work: File) {
        val live = modem.session.value
        val file = live?.let { it.flush(); it.file } ?: modem.logs.list().firstOrNull { !it.saved && it.file != null }?.file ?: return
        if (!file.isFile) return
        val out = File(work, "modem-log/${file.name}").apply { parentFile?.mkdirs() }
        java.io.RandomAccessFile(file, "r").use { input -> out.outputStream().use { com.efira.app.modem.log.LogFormat.withoutDiag(input.channel, it) } }
        if (out.length() > LOG_MAX) {
            out.delete()
            throw IllegalStateException("${file.name} is ${file.length() shr 20} MB, over ${LOG_MAX shr 20} MB: not taken")
        }
    }

    /** The modem log of the last crashed run, unless [modemLog] took it (a new start begins a new log). */
    private fun crashLog(work: File) {
        val crash = CrashLog.all(context).firstOrNull() ?: return
        val live = modem.session.value?.file
        val log = CrashLog.logOf(crash.at, modem.logs.list().filter { !it.others && (it.file == null || it.file != live) }) ?: return
        val out = File(work, "modem-log/crash/${log.name}.mlog")
        if (File(work, "modem-log/${out.name}").exists()) return
        if (log.size > LOG_MAX) throw IllegalStateException("${out.name} is ${log.size shr 20} MB, over ${LOG_MAX shr 20} MB: not taken")
        out.parentFile?.mkdirs()
        val input = log.file?.inputStream() ?: log.document?.let { context.contentResolver.openInputStream(it) } ?: return
        input.use { from -> out.outputStream().use { from.copyTo(it) } }
    }

    private fun appCommands() = listOf(
        "dumpsys meminfo ${context.packageName}",
        "dumpsys package ${context.packageName}",
        "dumpsys activity processes ${context.packageName}",
    )

    private fun screenCommands() = listOf(
        "dumpsys gfxinfo ${context.packageName}",
        "dumpsys SurfaceFlinger",
        "dumpsys window windows",
        "dumpsys display",
    )

    // ---- running, packing, masking ----

    /** Writes a command's stdout and stderr to [out]; returns the problem (timeout, truncation) or null. */
    private fun capture(command: List<String>, out: File, timeoutMs: Long, maxBytes: Long): String? {
        out.parentFile?.mkdirs()
        val process = ProcessBuilder(command).redirectErrorStream(true).start()
        process.outputStream.close()
        val total = AtomicLong()
        val done = AtomicBoolean(false)
        // Read on a separate thread, like RootShell: a root shell may keep the pipe open after it exits.
        val reader = Thread {
            runCatching {
                out.outputStream().buffered().use { sink ->
                    val buffer = ByteArray(64 * 1024)
                    val input = process.inputStream
                    while (!done.get()) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        val room = maxBytes - total.get()
                        if (room > 0) sink.write(buffer, 0, minOf(read.toLong(), room).toInt())
                        total.addAndGet(read.toLong())
                    }
                }
            }
        }
        reader.isDaemon = true
        reader.start()
        val finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
        if (!finished) process.destroyForcibly()
        reader.join(3_000)
        done.set(true)
        val code = if (finished) process.exitValue() else null
        return listOfNotNull(
            if (!finished) "no end after ${timeoutMs / 1000} s" else null,
            if (total.get() > maxBytes) "cut at ${maxBytes shr 20} MB of ${total.get() shr 20} MB" else null,
            if (code != null && code != 0 && total.get() == 0L) "exit $code, no output" else null,
        ).joinToString("; ").ifEmpty { null }
    }

    /** Several commands in one root shell, each under its own header. */
    private fun shell(commands: List<String>): String = commands.joinToString("; ") { command ->
        "echo; echo '\$ " + command.replace("'", "'\\''") + "'; ( $command ) 2>&1"
    }

    private fun pack(work: File, zip: File) {
        val files = work.walkTopDown().filter { it.isFile }.map { it.relativeTo(work).path }.toMutableList()
        files.sortWith(compareBy<String> { it != "summary.txt" }.thenBy { '/' in it }.thenBy { it })
        ZipOutputStream(zip.outputStream().buffered()).use { out ->
            for (path in files) {
                val file = File(work, path)
                val text = path.endsWith(".txt")
                val entry = ZipEntry(path).apply { time = file.lastModified() }
                // Modem logs are already compressed: STORED. Not by changing the deflater level between entries:
                // Android 12's zlib then writes a broken entry.
                if (path.endsWith(".mlog")) {
                    val crc = CRC32()
                    file.inputStream().use { input ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            crc.update(buffer, 0, read)
                        }
                    }
                    entry.method = ZipEntry.STORED
                    entry.size = file.length()
                    entry.compressedSize = file.length()
                    entry.crc = crc.value
                }
                out.putNextEntry(entry)
                if (text) {
                    val writer = out.bufferedWriter()
                    file.bufferedReader().useLines { lines -> for (line in lines) writer.append(mask(line)).append('\n') }
                    writer.flush()
                } else {
                    file.inputStream().use { it.copyTo(out) }
                }
                out.closeEntry()
            }
        }
    }

    /**
     * Masks identifying data in [line]. Each pattern runs only after a cheap check: rooted logs run to 250 000 lines,
     * and all five patterns on every line take 18 s on a Snapdragon 750G.
     */
    private fun mask(line: String): String {
        var out = line
        if (longDigits(out)) out = LONG_NUMBER.replace(out, "$1*********")
        if ('+' in out) out = PHONE.replace(out, "+$1*******")
        if (out.contains("serial", ignoreCase = true)) out = SERIAL.replace(out, "$1****")
        if ('@' in out) out = EMAIL.replace(out, "***@$1")
        if (out.count { it == ':' } >= 5) out = MAC.replace(out, "$1:**:**:**")
        return out
    }

    /** Whether [text] has 14 digits in a row: [LONG_NUMBER]'s shortest match. */
    private fun longDigits(text: String): Boolean {
        var run = 0
        for (char in text) {
            if (char in '0'..'9') {
                if (++run >= 14) return true
            } else {
                run = 0
            }
        }
        return false
    }

    // ---- small helpers ----

    private fun granted(permission: String) = ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

    private fun StringBuilder.section(title: String) {
        append("== ").append(title).append(" ==\n")
    }

    private fun StringBuilder.line(key: String, value: String) {
        append(key).append(": ").append(value).append('\n')
    }

    private fun time(at: Long): String = if (at <= 0) "—" else SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(at))

    private fun seconds(ms: Long): String {
        val s = ms / 1000
        return if (s >= 3600) String.format(Locale.US, "%d h %02d min", s / 3600, s % 3600 / 60) else if (s >= 60) "${s / 60} min ${s % 60} s" else "$s.${ms % 1000 / 100} s"
    }

    private fun copyLimited(input: java.io.InputStream, output: java.io.OutputStream, max: Long) {
        val buffer = ByteArray(64 * 1024)
        var left = max
        while (left > 0) {
            val read = input.read(buffer, 0, minOf(buffer.size.toLong(), left).toInt())
            if (read < 0) break
            output.write(buffer, 0, read)
            left -= read
        }
    }

    private fun exitReason(reason: Int): String = when (reason) {
        ApplicationExitInfo.REASON_EXIT_SELF -> "EXIT_SELF"
        ApplicationExitInfo.REASON_SIGNALED -> "SIGNALED"
        ApplicationExitInfo.REASON_LOW_MEMORY -> "LOW_MEMORY"
        ApplicationExitInfo.REASON_CRASH -> "CRASH"
        ApplicationExitInfo.REASON_CRASH_NATIVE -> "CRASH_NATIVE"
        ApplicationExitInfo.REASON_ANR -> "ANR"
        ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "INITIALIZATION_FAILURE"
        ApplicationExitInfo.REASON_PERMISSION_CHANGE -> "PERMISSION_CHANGE"
        ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "EXCESSIVE_RESOURCE_USAGE"
        ApplicationExitInfo.REASON_USER_REQUESTED -> "USER_REQUESTED"
        ApplicationExitInfo.REASON_USER_STOPPED -> "USER_STOPPED"
        ApplicationExitInfo.REASON_DEPENDENCY_DIED -> "DEPENDENCY_DIED"
        ApplicationExitInfo.REASON_OTHER -> "OTHER"
        14 -> "FREEZER"
        15 -> "PACKAGE_STATE_CHANGE"
        16 -> "PACKAGE_UPDATED"
        else -> "REASON_$reason"
    }

    private fun networkType(type: Int): String = when (type) {
        TelephonyManager.NETWORK_TYPE_GPRS -> "GPRS"
        TelephonyManager.NETWORK_TYPE_EDGE -> "EDGE"
        TelephonyManager.NETWORK_TYPE_UMTS -> "UMTS"
        TelephonyManager.NETWORK_TYPE_HSDPA -> "HSDPA"
        TelephonyManager.NETWORK_TYPE_HSUPA -> "HSUPA"
        TelephonyManager.NETWORK_TYPE_HSPA -> "HSPA"
        TelephonyManager.NETWORK_TYPE_HSPAP -> "HSPA+"
        TelephonyManager.NETWORK_TYPE_LTE -> "LTE"
        TelephonyManager.NETWORK_TYPE_NR -> "NR"
        TelephonyManager.NETWORK_TYPE_GSM -> "GSM"
        TelephonyManager.NETWORK_TYPE_TD_SCDMA -> "TD-SCDMA"
        TelephonyManager.NETWORK_TYPE_IWLAN -> "IWLAN"
        TelephonyManager.NETWORK_TYPE_UNKNOWN -> "unknown"
        else -> "type $type"
    }

    companion object {
        /** Directory for the archive, kept until the next one (FileProvider path `debug`). */
        const val DIR = "debug"

        /** Larger modem logs are left out (too big to send through a messenger). */
        private const val LOG_MAX = 40L shl 20

        private val ROOT_COMMANDS = listOf(
            "id", "getenforce", "uname -a", "cat /proc/version",
            "su -v", "su -V", "magisk -v", "magisk -V", "ksud -V || /data/adb/ksud -V", "/data/adb/apd -V",
            "ls -la /data/adb",
        )
        private val PROCESS_COMMANDS = listOf(
            "ps -A -o PID,PPID,USER,STIME,ARGS | grep -E 'efira-|rild|qmux|diag|cbd|cpboot|rfs|modem' | grep -v grep",
            "grep -E 'efira|qmux|diag|rild|cbd|mdlogger|mdmonitor|atci' /proc/net/unix",
            "ps -A -o LABEL,USER,PID,PPID,RSS,STIME,TIME,NAME",
        )
        private val DEVICE_COMMANDS = listOf(
            "ls -laZ /dev/diag /dev/umts_* /dev/nr_* /dev/smd* /dev/at_* /dev/ttyGS* 2>&1 | grep -v 'No such'",
            "ls -laZ /vendor/lib64/libdiag.so /vendor/lib/libdiag.so",
            "for d in /sys/bus/msm_subsys/devices/*; do [ -e \"\$d\" ] || continue; echo \"\$d name=\$(cat \$d/name) state=\$(cat \$d/state) restart_level=\$(cat \$d/restart_level) crash_count=\$(cat \$d/crash_count)\"; done",
            "for d in /sys/class/remoteproc/*; do [ -e \"\$d\" ] || continue; echo \"\$d name=\$(cat \$d/name) state=\$(cat \$d/state) recovery=\$(cat \$d/recovery)\"; done",
            "for f in \$(find /sys/devices/platform -maxdepth 3 -name modem_state 2>/dev/null); do echo \"\$f: \$(cat \$f)\"; done",
            "ls -laZR /vendor/firmware/uecapconfig | head -n 200",
            "ls -laZ /data/vendor/radio | head -n 200",
            "ls -laZR /data/vendor/radio/ota_uecap | head -n 200",
        )
        /**
         * The kernel's DIAG driver as it sees itself, from its debugfs files: per peripheral whether its feature mask
         * came (status), the commands each one registered (table), its channels (socketinfo, rpmsginfo). A modem
         * missing there gives no log to any reader (modemd/efira-diagd.c modem_probe). Where debugfs is not mounted,
         * it is mounted for the read and unmounted again; phones without /dev/diag (diag-router) have no such files.
         * Without debugfs at all, the rpmsg devices still show whether the modem opened its DIAG channels to the
         * driver (DIAG_CTRL, DIAG_DATA, DIAG_CMD, DIAG_DCI_* on its edge, kernel 4.14).
         */
        private val DIAG_DRIVER_SCRIPT = listOf(
            "[ -e /dev/diag ] || { echo 'no /dev/diag: the kernel has no DIAG driver'; exit 0; }",
            "echo '== rpmsg devices'; ls /sys/bus/rpmsg/devices 2>&1; echo; echo '== rpmsg drivers'; ls /sys/bus/rpmsg/drivers 2>&1; echo",
            "d=/sys/kernel/debug; m=0",
            "[ -d \$d/diag ] || { mount -t debugfs debugfs \$d && m=1; }",
            "if [ -d \$d/diag ]; then",
            "  ls -la \$d/diag",
            "  for f in status table socketinfo rpmsginfo dci_stats power; do",
            "    [ -r \$d/diag/\$f ] && { echo; echo \"== \$f\"; cat \$d/diag/\$f | head -c 262144; }",
            "  done",
            "else echo 'no diag in debugfs'; fi",
            "if [ \$m = 1 ]; then umount \$d; u=\$?; echo; echo \"(debugfs was mounted for this read; umount exit \$u)\"; fi",
        ).joinToString("\n")

        /** MediaTek: the modem log service and its ports, AT channel holders, and the services' init files. */
        private val MEDIATEK_COMMANDS = listOf(
            "cat /sys/kernel/ccci/version /sys/kernel/ccci/boot",
            "ls -laZ /dev/ttyGS* /dev/ttyC* /dev/ttyCMIPC* /dev/ccci* /dev/wwan* /dev/radio /dev/socket /dev/efira-mtkd.lock 2>&1 | grep -v 'No such'",
            "for p in \$(pidof emdlogger emdlogger1 md_monitor mdl_coll efira-mtkd); do echo \"== pid \$p \$(tr '\\0' ' ' < /proc/\$p/cmdline) \$(cat /proc/\$p/attr/current)\"; grep -E '^(Uid|Gid|Groups|State)' /proc/\$p/status; ls -la /proc/\$p/fd; done",
            // Port holders from one full listing: a readlink per descriptor took over 30 s on a Dimensity 8400.
            "ls -l /proc/[0-9]*/fd 2>/dev/null | grep -E '^/proc/|-> /dev/ttyC[0-2]$' | while read -r l; do case \"\$l\" in /proc/*) d=\${l%/fd:};; *) echo \"\${l##*-> } \${d##*/} \$(tr '\\0' ' ' < \$d/cmdline)\";; esac; done",
            "grep -rlE 'emdlogger|md_monitor|mdl_coll|atcid' /system/etc/init /system_ext/etc/init /vendor/etc/init /odm/etc/init 2>/dev/null | while read f; do echo \"== \$f\"; cat \$f; done",
            "ls -la /dev/block/by-name 2>/dev/null | grep -iE 'md1|modem'",
            "logcat -d -v threadtime -b main,system | grep -iE 'mdlogger|md_monitor|mdmonitor|efira-mtkd' | tail -n 400",
        )
        private val SELINUX_COMMANDS = listOf(
            "getenforce",
            "dmesg | grep -F 'avc:' | tail -n 400",
            "logcat -d -b main,events | grep -F 'avc:' | tail -n 400",
        )
        private val MODULE_COMMANDS = listOf(
            "for m in /data/adb/modules/*; do [ -e \"\$m\" ] || continue; echo \"== \$m\"; ls \"\$m\"; cat \"\$m/module.prop\"; echo; done",
            "ls -la /data/adb/modules_update",
        )

        // Patterns for [mask]: hide what identifies the subscriber or the phone, keep the network's and vendor's.

        /** IMEI, IMSI, ICCID and other long numbers: the first five digits (MCC + MNC, or the maker) stay. */
        private val LONG_NUMBER = Regex("(?<![0-9A-Za-z-])([0-9]{5})[0-9]{9,15}(?![0-9A-Za-z])")

        /** International phone numbers: the country code stays. */
        private val PHONE = Regex("(?<![0-9A-Za-z+])\\+([0-9]{3})[0-9]{6,12}(?![0-9])")

        /** Serial numbers (system properties, the kernel's command line). */
        private val SERIAL = Regex("(?i)(serial[a-z_]*\\]?\\s*[=:]\\s*\\[?)[A-Za-z0-9]{4,}")

        /** E-mail addresses: the domain stays. */
        private val EMAIL = Regex("[A-Za-z0-9._%+-]+@((?:[A-Za-z0-9-]+\\.)+[A-Za-z]{2,})")

        /** MAC addresses: the vendor half stays. */
        private val MAC = Regex("(?i)(?<![0-9a-f:])([0-9a-f]{2}:[0-9a-f]{2}:[0-9a-f]{2})(:[0-9a-f]{2}){3}(?![0-9a-f:])")
    }
}
