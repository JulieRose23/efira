package com.efira.app.modem.qc

import com.efira.app.modem.SearchWords
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Sort order of a directory listing. */
enum class EfsOrder { NAME, SIZE, DATE }

/** Saves an EFS directory as a zip; filters and sorts directory listings. */
object EfsExport {
    /** Result of a save: files written, and those that could not be read (also listed in the zip). */
    class Saved(val files: Int, val unread: List<String>)

    private const val MAX_DEPTH = 24

    /** Largest file saved whole, bytes; longer ones are cut and listed as unread. */
    const val FILE_MAX = 8 * 1024 * 1024

    /**
     * Writes everything under [path] to a zip on [out], paths relative to [path]. A link becomes a text file
     * "name.link" holding its target. Unreadable files and directories that could not be listed fully are named in
     * "unread.txt". [progress] gets the number of files written so far.
     */
    fun zip(store: EfsStore, path: String, out: OutputStream, progress: (Int) -> Unit): Saved {
        val root = path.trimEnd('/')
        val unread = ArrayList<String>()
        var files = 0
        ZipOutputStream(out).use { zip ->
            fun put(name: String, content: ByteArray, modified: Long) {
                val entry = ZipEntry(name)
                if (modified > EfsEntry.UNDATED) entry.time = modified * 1000
                zip.putNextEntry(entry)
                zip.write(content)
                zip.closeEntry()
            }
            fun walk(folder: String, depth: Int) {
                val listing = runCatching { store.list(folder.ifEmpty { "/" }) }.getOrNull()
                if (listing == null || listing.cut || depth > MAX_DEPTH) unread += "$folder/"
                for (entry in listing?.entries.orEmpty()) {
                    if (entry.name == "." || entry.name == "..") continue
                    val full = "$folder/${entry.name}"
                    val name = full.removePrefix("$root/")
                    when {
                        entry.linked -> put("$name.link", (entry.link ?: "").toByteArray(), entry.modified)
                        entry.directory -> {
                            if (depth < MAX_DEPTH) walk(full, depth + 1)
                        }
                        else -> {
                            val content = runCatching { store.read(full, FILE_MAX, entry.size) }.getOrNull()
                            if (content == null || content.size < entry.size) unread += full
                            if (content != null) {
                                put(name, content, entry.modified)
                                progress(++files)
                            }
                        }
                    }
                }
            }
            walk(root, 0)
            if (unread.isNotEmpty()) put("unread.txt", unread.joinToString("\n", postfix = "\n").toByteArray(), 0)
        }
        return Saved(files, unread)
    }

    /**
     * Entries whose name contains every word of [query], sorted by name (directories first), size (largest first) or date (newest
     * first, undated last).
     */
    fun shown(entries: List<EfsEntry>, query: String, order: EfsOrder): List<EfsEntry> {
        val wanted = query.trim()
        val found = if (wanted.isEmpty()) entries else entries.filter { SearchWords.inAny(wanted, it.name) }
        return when (order) {
            EfsOrder.NAME -> found.sortedWith(compareBy({ !it.directory }, { it.name.lowercase() }))
            EfsOrder.SIZE -> found.sortedWith(compareBy<EfsEntry>({ it.directory }, { -it.size }).thenBy { it.name.lowercase() })
            EfsOrder.DATE -> found.sortedWith(compareBy<EfsEntry>({ -dated(it) }).thenBy { it.name.lowercase() })
        }
    }

    /** When the entry was written; 0 if the modem keeps no time for it. */
    fun dated(entry: EfsEntry): Long = entry.modified.takeIf { it > EfsEntry.UNDATED } ?: 0
}
