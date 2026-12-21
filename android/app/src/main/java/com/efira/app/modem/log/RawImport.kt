package com.efira.app.modem.log

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.io.PrintStream
import java.util.TimeZone

/**
 * A raw modem log made into a modem log on the phone, without root: the desktop viewers' converter (efira.raw.Open,
 * Java, compiled into the app) runs on the calling thread, and its readers — the helpers' own code behind a main each,
 * built by modemd/build-readers.sh — run as programs from the app's native library folder (libefira-qdss.so,
 * libefira-sdmread.so, libefira-muxread.so).
 *
 * In: one log's files, as the converter takes them (shared/engine/raw/README.md): Qualcomm .qmdl, .qmdl2 and .qdss
 * parts, .dlf, .hdf; Shannon .sdmraw with its .idx, .sdm; MediaTek .muxz parts, .muxraw; a .trp; a .log or .log.gz;
 * with a .gpx for places. A file without a clock of its own ends at its modification time, or with its track when that
 * time is far from it.
 *
 * Stopped by interrupting the thread: the converter checks between records and kills its reader, deletes what it wrote,
 * and [convert] throws [InterruptedException].
 */
object RawImport {
    /** Why the files could not be made a log, in the converter's words. */
    class Refused(val reason: String) : IOException(reason)

    /** What came of it: the converter's account of the log ([info]: kind, vendor, readings, messages, places…). */
    class Made(val info: JSONObject)

    /** True when [file] (by its first bytes) is a raw modem log, or a .gpx or .idx that goes with one. */
    fun isRaw(file: File): Boolean = runCatching {
        val kind = efira.raw.Detect.of(file.toPath())
        kind.raw() || kind == efira.raw.Detect.Kind.GPX || kind == efira.raw.Detect.Kind.IDX
    }.getOrDefault(false)

    /** Writes the log made of [inputs] to [out]; [progress] gets 0..1 as it goes. */
    @Throws(IOException::class, InterruptedException::class)
    fun convert(context: Context, inputs: List<File>, out: File, progress: (Float) -> Unit): Made {
        val assets = context.applicationContext.assets
        efira.raw.Open.assets = java.util.function.Function { name -> assets.open(name) }
        var info = JSONObject()
        val said = Lines { line ->
            when {
                line.startsWith("P ") -> line.substring(2).toFloatOrNull()?.let(progress)
                line.startsWith("I ") -> runCatching { JSONObject(line.substring(2)) }.getOrNull()?.let { info = it }
            }
        }
        val args = inputs.map { it.path } + listOf(
            out.path, "--tools", context.applicationInfo.nativeLibraryDir, "--zone", TimeZone.getDefault().id,
        )
        val why = PrintStream(said, true, Charsets.UTF_8.name()).use { efira.raw.Open.make(args.toTypedArray(), it) }
        if (Thread.currentThread().isInterrupted) throw InterruptedException("stopped")
        if (why != null) throw Refused(why)
        if (!out.isFile) throw Refused("the raw log could not be read")
        return Made(info)
    }

    /** The converter's output, a line at a time (UTF-8, \n). */
    private class Lines(private val line: (String) -> Unit) : OutputStream() {
        private val buffer = java.io.ByteArrayOutputStream()

        override fun write(b: Int) {
            if (b == '\n'.code) {
                line(buffer.toString(Charsets.UTF_8.name()))
                buffer.reset()
            } else {
                buffer.write(b)
            }
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            for (i in off until off + len) write(b[i].toInt() and 0xFF)
        }
    }
}
