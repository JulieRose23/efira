package com.efira.app.modem.shizuku

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * What the `*#0011#` reader and the background window last saw, for the debug archive: the last complete screen as it
 * came, its kind, the figures read and the rows nothing read, why no report came, the window's own view, and the
 * steps of the last open with their times. Only the last of each is kept. Process-wide, so it outlives a reader stopped when Shizuku goes away.
 */
internal object ServiceModeTrace {
    private const val MAX_ROWS = 160
    private const val MAX_ROW_CHARS = 64
    private const val MAX_STEPS = 40

    /** A GUTI's last part is the M-TMSI; a window detail joins rows, so the GUTI need not start the text. */
    private val GUTI = Regex("""\b(GUTI\s*:\s*(?:[0-9A-Fa-f]+-){4})[0-9A-Fa-f]+""", RegexOption.IGNORE_CASE)

    private var readerSince: Long? = null
    private var rows = 0L
    private var firstRowAt: Long? = null
    private var lastRowAt: Long? = null
    private var destroyedAt: Long? = null
    private var frame: List<String>? = null
    private var frameBlank = 0
    private var frameAt: Long? = null
    private var frameKind: ServiceModeKind? = null
    private var fields: List<String> = emptyList()
    private var unmatched: List<String> = emptyList()
    private var reason: String? = null
    private var mergeAt: Long? = null
    private var mergeSlot: Int? = null
    private var mergeReason: String? = null
    private val window = LinkedHashMap<String, String>()
    private val steps = ArrayList<String>()

    @Synchronized
    fun readerStarted(now: Long) {
        readerSince = now
    }

    @Synchronized
    fun rowHeard(now: Long) {
        rows++
        if (firstRowAt == null) firstRowAt = now
        lastRowAt = now
    }

    @Synchronized
    fun destroyed(now: Long) {
        destroyedAt = now
        reason = "closed"
    }

    @Synchronized
    fun frame(screen: ServiceModeScreen, read: ServiceModeRead, why: String?) {
        // A page fills the screen's rows: the blank ones after its last row are only counted.
        val shown = screen.lines.dropLastWhile { it.isBlank() }
        frame = shown.take(MAX_ROWS).map(::masked)
        frameBlank = screen.lines.size - shown.size
        frameAt = screen.atMs
        frameKind = read.kind
        fields = read.fields
        unmatched = read.unmatched.take(MAX_ROWS).map(::masked)
        reason = why
    }

    @Synchronized
    fun merged(slot: Int?, why: String?) {
        mergeAt = System.currentTimeMillis()
        mergeSlot = slot
        mergeReason = why
    }

    /** The background window's view: [key] is one of opened, check, gone (where the task went), error, display. */
    @Synchronized
    fun window(key: String, text: String) {
        window[key] = "${time(System.currentTimeMillis())} ${maskGuti(text)}"
    }

    /** An open for [sim] begins: the steps of the one before are dropped. */
    @Synchronized
    fun openStarted(sim: Int) {
        steps.clear()
        steps += "${time(System.currentTimeMillis())} open SIM $sim"
    }

    /** One step of the open, at [atMs] by the helper's clock. */
    @Synchronized
    fun step(atMs: Long, text: String) {
        if (steps.size < MAX_STEPS) steps += "${time(atMs)} ${maskGuti(text)}"
    }

    @Synchronized
    fun reset() {
        readerSince = null
        rows = 0
        firstRowAt = null
        lastRowAt = null
        destroyedAt = null
        frame = null
        frameBlank = 0
        frameAt = null
        frameKind = null
        fields = emptyList()
        unmatched = emptyList()
        reason = null
        mergeAt = null
        mergeSlot = null
        mergeReason = null
        window.clear()
        steps.clear()
    }

    /** The archive file's text; null when neither the reader nor the window ran. */
    @Synchronized
    fun text(): String? {
        if (readerSince == null && rows == 0L && frame == null && window.isEmpty() && steps.isEmpty()) return null
        return buildString {
            append("== reader ==\n")
            append("started: ").append(readerSince?.let(::time) ?: "-").append('\n')
            append("rows heard: ").append(rows)
            if (firstRowAt != null) append(" (first ").append(time(firstRowAt!!)).append(", last ").append(time(lastRowAt!!)).append(')')
            append('\n')
            destroyedAt?.let { append("last onDestroy: ").append(time(it)).append('\n') }
            append("no report because: ").append(reason ?: if (frame == null) "no rows" else "-").append('\n')
            mergeAt?.let {
                append("last merge: ").append(time(it)).append(' ')
                append(mergeSlot?.let { s -> "into SIM ${s + 1}" } ?: "none: ${mergeReason ?: "-"}").append('\n')
            }
            append("\n== last screen ==\n")
            val rowsSeen = frame
            if (rowsSeen == null) {
                append("none\n")
            } else {
                append("at: ").append(frameAt?.let(::time) ?: "-").append(", kind: ").append(frameKind?.name ?: "-")
                append(", rows: ").append(rowsSeen.size)
                if (frameBlank > 0) append(" and ").append(frameBlank).append(" blank")
                append('\n')
                for (row in rowsSeen) append("| ").append(row).append('\n')
                append("\nread:\n")
                if (fields.isEmpty()) append("  none\n") else for (f in fields) append("  ").append(f).append('\n')
                append("rows read by nothing:\n")
                if (unmatched.isEmpty()) append("  none\n") else for (u in unmatched) append("  ").append(u).append('\n')
            }
            if (window.isNotEmpty()) {
                append("\n== background window ==\n")
                for ((key, value) in window) append(key).append(": ").append(value).append('\n')
            }
            if (steps.isNotEmpty()) {
                append("\n== last open ==\n")
                for (line in steps) append(line).append('\n')
            }
        }
    }

    private fun masked(row: String): String = maskGuti(row.take(MAX_ROW_CHARS))

    private fun maskGuti(text: String): String = GUTI.replace(text, "$1********")

    private fun time(ms: Long): String = SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date(ms))
}
