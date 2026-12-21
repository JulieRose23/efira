package com.efira.app.modem.shizuku

import android.content.Context
import android.content.pm.PackageManager
import android.os.ParcelFileDescriptor
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeoutOrNull
import moe.shizuku.server.IRemoteProcess
import moe.shizuku.server.IShizukuService
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuProvider
import rikka.sui.Sui
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Shizuku's state as this app sees it: installed, running, and whether it has granted the app access. Shizuku is a
 * service started as the shell user (over wireless debugging, or as root) that forwards other apps' calls
 * under its own identity. That is how the app reaches, without root, what Android reserves for the shell: telephony's
 * interface ([ShizukuGate]) and shell commands ([ShizukuShell]). No app code runs in Shizuku's process.
 */
object ShizukuAccess {
    /** Shizuku's manager app package. */
    const val PACKAGE = ShizukuProvider.MANAGER_APPLICATION_ID

    /** Preferences of rootless forcing (the locked cells). */
    const val PREFS = "shizuku_forcing"

    /** Shizuku's library throws until its service has reached the app; [unknown] is returned then. */
    private inline fun <T> asked(unknown: T, question: () -> T): T = try {
        question()
    } catch (_: RuntimeException) {
        unknown
    }

    /** Whether Shizuku's service is reachable. */
    fun running(): Boolean = !hiddenForTests() && asked(false) { Shizuku.pingBinder() }

    /**
     * Debug builds can pretend Shizuku isn't running (`adb shell setprop debug.efira.noshizuku 1`, with
     * debug.efira.noroot), so readings come from Android alone, as for any app.
     */
    private fun hiddenForTests(): Boolean = com.efira.app.BuildConfig.DEBUG && runCatching {
        Class.forName("android.os.SystemProperties").getMethod("get", String::class.java).invoke(null, "debug.efira.noshizuku") == "1"
    }.getOrDefault(false)

    /** Shizuku's app version ("?" when it reports none); null when not installed. */
    fun managerVersion(context: Context): String? = try {
        context.packageManager.getPackageInfo(PACKAGE, 0).versionName ?: "?"
    } catch (_: Exception) {
        // Not installed, or hidden by package visibility.
        null
    }

    /** True when Shizuku runs and has granted this app access. */
    fun allowed(): Boolean = running() && asked(false) { Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED }

    /** Whether Shizuku runs as root (started with root, or Sui) rather than as the shell user (ADB). */
    fun asRoot(): Boolean = asked(-1) { Shizuku.getUid() } == 0

    /** Outcome of a permission request. */
    enum class Asked { ALLOWED, NOT_RUNNING, TOO_OLD, DENIED_FOR_GOOD, DENIED, UNANSWERED }

    /** Unique request codes, so two concurrent requests don't take each other's answer. */
    private val askings = AtomicInteger()

    /**
     * Requests access through Shizuku's own prompt. No prompt when Shizuku isn't running, is too old (before 11),
     * or access was denied permanently. A prompt unanswered for a minute (some phones block it) or one Shizuku stopped
     * under is abandoned. Right after app start it first waits briefly for Shizuku's service to arrive.
     */
    suspend fun request(): Asked {
        if (allowed()) return Asked.ALLOWED
        if (!arrived()) return Asked.NOT_RUNNING
        if (asked(true) { Shizuku.isPreV11() }) return Asked.TOO_OLD
        if (asked(false) { Shizuku.shouldShowRequestPermissionRationale() }) return Asked.DENIED_FOR_GOOD
        val mine = askings.incrementAndGet()
        val outcome = CompletableDeferred<Asked>()
        val onAnswer = Shizuku.OnRequestPermissionResultListener { asking, result ->
            if (asking == mine) outcome.complete(if (result == PackageManager.PERMISSION_GRANTED) Asked.ALLOWED else Asked.DENIED)
        }
        val onStop = Shizuku.OnBinderDeadListener { outcome.complete(Asked.NOT_RUNNING) }
        Shizuku.addRequestPermissionResultListener(onAnswer)
        Shizuku.addBinderDeadListener(onStop)
        try {
            if (!asked(false) { Shizuku.requestPermission(mine); true }) return Asked.NOT_RUNNING
            return withTimeoutOrNull(60.seconds) { outcome.await() } ?: Asked.UNANSWERED
        } finally {
            Shizuku.removeBinderDeadListener(onStop)
            Shizuku.removeRequestPermissionResultListener(onAnswer)
        }
    }

    /**
     * Whether Shizuku's service is there, after a short wait if not: it reaches the app shortly after start, and
     * checking in that gap would wrongly report it as not running.
     */
    private suspend fun arrived(): Boolean {
        if (running()) return true
        val here = CompletableDeferred<Unit>()
        // Sticky: fires at once if the service arrived between the check above and this line.
        val came = Shizuku.OnBinderReceivedListener { here.complete(Unit) }
        Shizuku.addBinderReceivedListenerSticky(came)
        try {
            withTimeoutOrNull(ARRIVAL) { here.await() }
        } finally {
            Shizuku.removeBinderReceivedListener(came)
        }
        return running()
    }

    private val ARRIVAL = 2.seconds

    /** [request]; true when access is granted. */
    suspend fun ask(): Boolean = request() == Asked.ALLOWED

    /**
     * One line for the logs and the debug archive: Shizuku's app, its service (or Sui, its built-in form on rooted
     * systems), the service's user, and whether it grants this app access.
     */
    fun summary(context: Context): String {
        val parts = ArrayList<String>()
        parts += managerVersion(context)?.let { "app $it" } ?: "no app"
        if (!running()) return (parts + "service not reached").joinToString("; ")
        val name = if (asked(false) { Sui.isSui() }) "Sui" else "service"
        parts += asked("$name of unknown version") { "$name ${Shizuku.getVersion()}.${Shizuku.getServerPatchVersion()}" }
        parts += when (val uid = asked(-1) { Shizuku.getUid() }) {
            0 -> "as root"
            2000 -> "as the shell"
            -1 -> "as nobody known"
            else -> "as uid $uid"
        } + asked(null) { Shizuku.getSELinuxContext() }?.let { " ($it)" }.orEmpty()
        parts += if (allowed()) "lets this app in" else "does not let this app in"
        return parts.joinToString("; ")
    }

    /** Calls [changed] whenever Shizuku's service arrives or goes, with whether it is there now; returns the undo. */
    fun watch(changed: (running: Boolean) -> Unit): () -> Unit {
        val came = Shizuku.OnBinderReceivedListener { changed(true) }
        val went = Shizuku.OnBinderDeadListener { changed(false) }
        Shizuku.addBinderReceivedListener(came)
        Shizuku.addBinderDeadListener(went)
        return {
            Shizuku.removeBinderReceivedListener(came)
            Shizuku.removeBinderDeadListener(went)
        }
    }
}

/** A long-running command: [output] streams what it prints; [stop] ends it. */
internal class Running(val output: InputStream, private val stillRuns: () -> Boolean, private val end: () -> Unit) {
    val alive: Boolean get() = runCatching(stillRuns).getOrDefault(false)

    fun stop() {
        runCatching(end)
        runCatching { output.close() }
    }
}

/** A long-running command with both stdin and stdout open; closing stdin or [stop] ends it. */
internal class ShellSession(
    val input: OutputStream,
    val output: InputStream,
    private val stillRuns: () -> Boolean,
    private val end: () -> Unit,
) {
    val alive: Boolean get() = runCatching(stillRuns).getOrDefault(false)

    fun stop() {
        runCatching { input.close() }
        runCatching(end)
        runCatching { output.close() }
    }
}

/** Runs commands through Shizuku, as its user. */
internal object ShizukuShell {
    private val PATIENCE = 10.seconds

    /** Shizuku's library can't start a process; its service's interface can. */
    private fun started(vararg command: String): IRemoteProcess = try {
        val service = Shizuku.getBinder()?.let(IShizukuService.Stub::asInterface) ?: throw IOException("Shizuku is not running")
        service.newProcess(command, null, null)
    } catch (failure: IOException) {
        throw failure
    } catch (failure: Exception) {
        throw IOException(failure.message ?: "Shizuku did not start the command", failure)
    }

    /**
     * Runs a command and returns its output, stderr included. Throws [IOException] with that output on a non-zero exit,
     * after [timeout] (the command is killed), and when Shizuku isn't running. Cancelling the caller ends the command.
     */
    suspend fun run(command: String, timeout: Duration = PATIENCE): String = runInterruptible(Dispatchers.IO) { exec(command, timeout.inWholeMilliseconds) }

    /** [run] for a caller that has a thread to block. */
    fun exec(command: String, timeoutMs: Long = PATIENCE.inWholeMilliseconds): String {
        // Redirect stderr for the whole script: one after the command would cover only its last part ("a; b").
        val process = started("/system/bin/sh", "-c", "exec 2>&1\n$command")
        // Close stdin so a command waiting for input sees EOF at once.
        runCatching { process.outputStream.close() }
        // Reading can't be interrupted, so it runs on its own thread; ending the command releases it.
        val whole = FutureTask { ParcelFileDescriptor.AutoCloseInputStream(process.inputStream).use { it.reader().readText() }.trim() to process.waitFor() }
        thread(name = "efira-shizuku-sh", isDaemon = true) { whole.run() }
        try {
            val (said, status) = whole.get(timeoutMs, TimeUnit.MILLISECONDS)
            if (status != 0) throw IOException(said.ifEmpty { "`$command` ended with $status" })
            return said
        } catch (_: TimeoutException) {
            throw IOException("`$command` was still running after ${timeoutMs / 1000} s")
        } catch (failure: ExecutionException) {
            throw IOException(failure.cause?.message ?: "Shizuku stopped under `$command`", failure.cause)
        } finally {
            runCatching { process.destroy() }
        }
    }

    /** Starts a command that runs until stopped. Only stdout is read; stderr stays in its pipe. */
    fun start(command: Array<String>): Running {
        val process = started(*command)
        runCatching { process.outputStream.close() }
        // Keep stderr open and unread until the end: closed now, the first write to it would end the command.
        val errors = process.errorStream
        // Ask Shizuku whether it still runs: another user's process can't be inspected from here.
        return Running(ParcelFileDescriptor.AutoCloseInputStream(process.inputStream), { process.alive() }) {
            process.destroy()
            errors.close()
        }
    }
    /** Starts a command with stdin and stdout open for line-by-line control; stderr stays in its pipe. */
    fun open(command: Array<String>): ShellSession {
        val process = started(*command)
        val errors = process.errorStream
        return ShellSession(
            ParcelFileDescriptor.AutoCloseOutputStream(process.outputStream),
            ParcelFileDescriptor.AutoCloseInputStream(process.inputStream),
            { process.alive() },
        ) {
            process.destroy()
            errors.close()
        }
    }
}

/**
 * [this] as one shell word: unchanged when no character is special to the shell (so logged commands read as typed),
 * else single-quoted, where only the quote itself needs escaping.
 */
internal fun String.asShellWord(): String =
    if (isNotEmpty() && all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it in "_-./:=,+@%" }) this else "'" + replace("'", "'\\''") + "'"
